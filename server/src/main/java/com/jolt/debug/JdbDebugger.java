/*
 * This file is part of Jolt
 *
 * Copyright (C) 2026 Chris Warren-Smith. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.jolt.debug;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Java debugger backend that drives JDB (the JDK's built-in debugger) as a subprocess.
 *
 * <p>Two modes are supported:
 * <ul>
 *   <li><b>launch</b> — spawn the target JVM with a JDWP agent, then connect JDB.</li>
 *   <li><b>attach</b> — connect JDB to an already-running JVM at {@code host:port}.</li>
 * </ul>
 * Commands are sent via stdin; responses are parsed from stdout.
 */
public class JdbDebugger implements DebuggerBackend {

  private static final Logger log = LoggerFactory.getLogger(JdbDebugger.class);

  /** Matches a JDB stack-frame location: {@code com.foo.Bar.method(File.java:42)}. */
  private static final Pattern FRAME_PATTERN = Pattern.compile(
      "([A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*)\\.([A-Za-z_$][\\w$]*)"
          + "\\(([^():]+):(\\d+)\\)");

  private Process targetProcess;   // the JVM running the user's code (null in attach mode)
  private Process jdbProcess;      // the JDB debugger process

  private BufferedWriter jdbIn;
  private BufferedReader jdbOut;

  private final int port;
  private final String workingDir;
  private final String jdbPath;

  private final AtomicReference<String> status = new AtomicReference<>("idle");
  private final AtomicReference<String> currentFile = new AtomicReference<>(null);
  private final AtomicReference<Integer> currentLine = new AtomicReference<>(0);
  private final AtomicReference<String> currentThread = new AtomicReference<>("main");

  private final Map<String, String> breakpoints = new ConcurrentHashMap<>(); // bpId -> jdb command
  private int bpCounter = 0;

  /** Location of a temporary breakpoint used to implement step-out; cleared when hit. */
  private volatile String pendingStepOutLocation;

  private volatile Consumer<DebugEvent> eventCallback;
  private Thread readerThread;

  public JdbDebugger(int port, String workingDir, String jdbPath) {
    this.port = port;
    this.workingDir = workingDir;
    this.jdbPath = jdbPath != null ? jdbPath : "jdb";
  }

  /** Build the JDB socket connector string for a JDWP target. */
  static String socketConnector(String host, int port) {
    return "com.sun.jdi.SocketAttach:hostname=" + host + ",port=" + port;
  }

  // ─── Lifecycle ────────────────────────────────────────────────

  @Override
  public void start(String target, List<String> args) throws Exception {
    // Launch target JVM with JDWP agent (suspend on start)
    String agentArg = String.format(
        "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=%d", port);

    List<String> targetCmd = new ArrayList<>();
    targetCmd.add("java");
    targetCmd.add(agentArg);
    targetCmd.addAll(args);
    targetCmd.add(target);

    targetProcess = new ProcessBuilder(targetCmd)
        .directory(new File(workingDir))
        .redirectErrorStream(true)
        .start();

    // Pump target stdout to events
    Thread outputThread = new Thread(this::pumpTargetOutput, "jdb-target-output");
    outputThread.setDaemon(true);
    outputThread.start();

    // Connect JDB to the target via socket
    spawnJdb(socketConnector("localhost", port));

    // Give JDB a moment to connect and show the initial prompt
    Thread.sleep(500);

    status.set("paused"); // suspended on start
  }

  @Override
  public void attachRemote(String host, int port) throws Exception {
    // Connect JDB to an already-running JVM; no target process is spawned.
    spawnJdb(socketConnector(host, port));
    Thread.sleep(500);
    status.set("running"); // target is already running
  }

  /** Spawn the JDB subprocess, wire its I/O, and start the reader thread. */
  private void spawnJdb(String connector) throws IOException {
    jdbProcess = new ProcessBuilder(jdbPath, "-connect", connector)
        .directory(new File(workingDir))
        .redirectErrorStream(false)
        .start();

    jdbIn = new BufferedWriter(new OutputStreamWriter(jdbProcess.getOutputStream()));
    jdbOut = new BufferedReader(new InputStreamReader(jdbProcess.getInputStream()));

    readerThread = new Thread(this::readLoop, "jdb-reader");
    readerThread.setDaemon(true);
    readerThread.start();
  }

  private void pumpTargetOutput() {
    try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(targetProcess.getInputStream()))) {
      String line;
      while ((line = reader.readLine()) != null) {
        emit(DebugEvent.output(sessionId(), line));
      }
    } catch (IOException ignored) {}
  }

  /** Response lines for the in-flight {@link #sendCommand}, offered by the reader thread. */
  private volatile BlockingQueue<String> responseQueue;
  /** Serialises command/response exchanges so only one sendCommand runs at a time. */
  private final Object commandLock = new Object();

  private void readLoop() {
    try {
      String line;
      while ((line = jdbOut.readLine()) != null) {
        BlockingQueue<String> q = responseQueue;
        if (q != null) q.offer(line);
        handleJdbLine(line);
      }
    } catch (IOException e) {
      log.debug("JDB reader loop ended with I/O error: {}", e.getMessage());
    }
    // Normal EOF (JDB exited cleanly) or a reader I/O error: the session is over.
    onJdbExited();
  }

  /**
   * Mark the session terminated when the JDB process exits. Invoked on normal EOF
   * and on reader I/O errors, so a dead JDB never leaves the session looking alive
   * (which previously caused stale-session retries and "Stream closed" 500s).
   */
  private void onJdbExited() {
    if (!"terminated".equals(status.get())) {
      status.set("terminated");
      emit(DebugEvent.terminated(sessionId(), -1));
    }
  }

  private void handleJdbLine(String line) {
    // JDB prints "Breakpoint hit: ..." or "Step completed: ..." etc.
    if (line.contains("Breakpoint hit")) {
      parsePosition(line);
      status.set("paused");
      clearPendingStepOut();
      emit(DebugEvent.breakpointHit(sessionId(), currentFile.get(), currentLine.get(), currentThread.get()));
    } else if (line.contains("Step completed") || line.contains("Stepping resumed")) {
      parsePosition(line);
      status.set("paused");
      emit(DebugEvent.stepComplete(sessionId(), currentFile.get(), currentLine.get(), currentThread.get()));
    } else if (line.contains("VM terminated") || line.contains("Disconnected from the target VM")) {
      status.set("terminated");
      emit(DebugEvent.terminated(sessionId(), 0));
    } else if (line.startsWith("main:")) {
      // Thread info line — extract thread name
      String thread = line.substring(6).trim();
      currentThread.set(thread);
    }
  }

  /** If a step-out temporary breakpoint was just hit, remove it (fire-and-forget). */
  private void clearPendingStepOut() {
    String loc = pendingStepOutLocation;
    if (loc != null) {
      pendingStepOutLocation = null;
      sendCommandNoWait("clear " + loc);
    }
  }

  private void parsePosition(String line) {
    // JDB format: "at com.foo.Bar.method(File.java:42)"
    int atIdx = line.indexOf("at ");
    if (atIdx < 0) return;

    String rest = line.substring(atIdx + 3);

    // Extract file:line from parentheses
    int parenStart = rest.lastIndexOf('(');
    int parenEnd = rest.lastIndexOf(')');
    if (parenStart >= 0 && parenEnd > parenStart) {
      String fileLine = rest.substring(parenStart + 1, parenEnd);
      int colon = fileLine.lastIndexOf(':');
      if (colon > 0) {
        currentFile.set(fileLine.substring(0, colon));
        try { currentLine.set(Integer.parseInt(fileLine.substring(colon + 1))); } catch (Exception ignored) {}
      }
    }
  }

  // ─── Command helpers ──────────────────────────────────────────

  /**
   * Send a JDB command and collect response lines until the prompt.
   *
   * <p>The reader thread owns {@code jdbOut}; response lines are offered to the
   * queue registered here, so this method never reads the stream directly (which
   * would race with the reader thread).
   */
  protected List<String> sendCommand(String cmd) throws IOException, InterruptedException {
    if (jdbIn == null) throw new IOException("Debugger not connected");
    if (jdbProcess == null || !jdbProcess.isAlive()) {
      throw new IOException("JDB debugger process is not running (session terminated)");
    }
    synchronized (commandLock) {
      List<String> responses = new ArrayList<>();
      BlockingQueue<String> q = new LinkedBlockingQueue<>();
      responseQueue = q;
      try {
        jdbIn.write(cmd + "\n");
        jdbIn.flush();
        String line;
        int timeout = 50; // max lines to collect
        while (timeout-- > 0 && (line = q.poll(3, TimeUnit.SECONDS)) != null) {
          responses.add(line);
          if (line.startsWith("> ") || line.matches("^\\w+:.*>$")) break;
        }
      } finally {
        responseQueue = null;
      }
      return responses;
    }
  }

  /** Write a command without waiting for a response (avoids reader-thread races). */
  protected void sendCommandNoWait(String cmd) {
    try {
      jdbIn.write(cmd + "\n");
      jdbIn.flush();
    } catch (IOException ignored) {}
  }

  // ─── Breakpoints ──────────────────────────────────────────────

  @Override
  public boolean setBreakpoint(String filePath, int line) throws Exception {
    String cmd = "stop at " + filePath + ":" + line;
    List<String> resp = sendCommand(cmd);

    // Diagnostic: capture the raw JDB response so the success/error phrasing
    // (and the source path JDB actually sees) can be verified against real output.
    log.debug("JDB breakpoint '{}' -> {}", cmd, resp);

    for (String r : resp) {
      String low = r.toLowerCase();
      // JDB confirms a breakpoint with "Breakpoint set at ...", "Added breakpoint ...",
      // or — when the class is not loaded yet — "Deferring breakpoint X:Y. It will be
      // set after the class is loaded." All three mean the breakpoint was accepted.
      if (low.contains("breakpoint set") || low.contains("set breakpoint")
          || low.contains("added") || low.contains("deferring")) {
        String bpId = "bp-" + (++bpCounter);
        breakpoints.put(bpId, cmd);
        log.debug("JDB breakpoint set ok: {}", r);
        return true;
      }
      if (low.contains("error") || low.contains("not found") || low.contains("unable to")
          || low.contains("no such") || low.contains("cannot")) {
        log.warn("JDB breakpoint failed: {}", r);
        return false;
      }
    }
    log.warn("JDB breakpoint '{}' produced no recognised response: {}", cmd, resp);
    return false;
  }

  @Override
  public void removeBreakpoint(String backendId) throws Exception {
    String cmd = breakpoints.remove(backendId);
    if (cmd != null) {
      String location = cmd.replace("stop at ", "").trim();
      sendCommand("clear " + location);
    }
  }

  // ─── Stepping ─────────────────────────────────────────────────

  /** Step over the current line (JDB: {@code next}). */
  @Override
  public void stepOver() throws Exception {
    sendCommand("next");
    status.set("stepping");
  }

  /** Step into the current line (JDB: {@code step}). */
  @Override
  public void stepInto() throws Exception {
    sendCommand("step");
    status.set("stepping");
  }

  /**
   * Step out to the caller. JDB has no direct step-out, so we set a temporary
   * breakpoint at the caller's return location and continue until it is hit.
   */
  @Override
  public void stepOut() throws Exception {
    List<StackFrame> frames = frames();
    if (frames.size() > 1) {
      StackFrame caller = frames.get(1);
      String loc = callerLocation(caller);
      if (loc != null) {
        sendCommandNoWait("stop at " + loc);
        pendingStepOutLocation = loc;
        sendCommand("cont");
        status.set("stepping");
        return;
      }
    }
    // Fallback: caller location unknown — resume execution.
    sendCommand("cont");
    status.set("stepping");
  }

  private static String callerLocation(StackFrame frame) {
    if (frame.filePath() == null || frame.lineNumber() <= 0) return null;
    return frame.filePath() + ":" + frame.lineNumber();
  }

  // ─── Run control ──────────────────────────────────────────────

  @Override
  public void continueExecution() throws Exception {
    sendCommand("cont");
    status.set("running");
    emit(DebugEvent.resumed(sessionId()));
  }

  @Override
  public void pause() throws Exception {
    sendCommand("suspend all");
    status.set("paused");
    emit(DebugEvent.paused(sessionId()));
  }

  // ─── Variables / frames / evaluation ──────────────────────────

  @Override
  public List<VariableInfo> getVariables(int frameIndex) throws Exception {
    String cmd = frameIndex == 0 ? "locals" : "locals " + (frameIndex + 1);
    List<String> resp = sendCommand(cmd);

    List<VariableInfo> vars = new ArrayList<>();
    for (String line : resp) {
      parseLocalVar(line, frameIndex, vars);
    }
    return vars;
  }

  @Override
  public List<StackFrame> frames() throws Exception {
    List<String> resp = sendCommand("where");
    List<StackFrame> frames = new ArrayList<>();
    int index = 0;
    for (String line : resp) {
      StackFrame frame = parseFrameLine(line, index);
      if (frame != null) {
        frames.add(frame);
        index++;
      }
    }
    return frames;
  }

  @Override
  public String evaluate(String expr) throws Exception {
    List<String> resp = sendCommand("print " + expr);
    StringBuilder sb = new StringBuilder();
    for (String line : resp) {
      String trimmed = line.trim();
      if (trimmed.isEmpty() || trimmed.startsWith(">") || trimmed.startsWith("main:")) continue;
      if (sb.length() > 0) sb.append('\n');
      sb.append(trimmed);
    }
    return sb.toString();
  }

  private static StackFrame parseFrameLine(String line, int index) {
    Matcher m = FRAME_PATTERN.matcher(line);
    if (!m.find()) return null;
    String className = m.group(1);
    String methodName = m.group(2);
    String filePath = m.group(3);
    int lineNumber;
    try { lineNumber = Integer.parseInt(m.group(4)); } catch (NumberFormatException e) { lineNumber = 0; }
    return new StackFrame(index, className, methodName, filePath, lineNumber);
  }

  private void parseLocalVar(String line, int frameIndex, List<VariableInfo> vars) {
    String trimmed = line.trim();
    if (trimmed.isEmpty() || trimmed.startsWith(">") || trimmed.startsWith("main:")) return;

    int eqIdx = trimmed.indexOf(" = ");
    if (eqIdx < 0) return;

    String leftPart = trimmed.substring(0, eqIdx).trim();
    String value = trimmed.substring(eqIdx + 3).trim();

    int lastSpace = leftPart.lastIndexOf(' ');
    if (lastSpace <= 0) return;

    String type = leftPart.substring(0, lastSpace).trim();
    String name = leftPart.substring(lastSpace + 1).trim();

    vars.add(new VariableInfo(name, type, value, frameIndex));
  }

  // ─── State queries ────────────────────────────────────────────

  @Override public String status() { return status.get(); }

  @Override public String currentFile() { return currentFile.get(); }

  @Override public int currentLine() { return currentLine.get(); }

  @Override public String currentThread() { return currentThread.get(); }

  @Override public void setEventCallback(Consumer<DebugEvent> callback) { this.eventCallback = callback; }

  // ─── Helpers ──────────────────────────────────────────────────

  private String sessionId() { return "jdb-" + port; }

  private void emit(DebugEvent event) {
    Consumer<DebugEvent> cb = eventCallback;
    if (cb != null) cb.accept(event);
  }

  @Override
  public void close() {
    try {
      if (jdbIn != null) jdbIn.close();
      if (jdbProcess != null && jdbProcess.isAlive()) jdbProcess.destroyForcibly();
      if (targetProcess != null && targetProcess.isAlive()) targetProcess.destroyForcibly();
      if (readerThread != null) readerThread.interrupt();
    } catch (Exception e) { /* best effort */ }
    status.set("terminated");
  }

  /** Expose the target process (null in attach mode). */
  public Process targetProcess() { return targetProcess; }

  /** Expose the JDB process. */
  public Process jdbProcess() { return jdbProcess; }

  /** Expose the launch port. */
  public int port() { return port; }
}