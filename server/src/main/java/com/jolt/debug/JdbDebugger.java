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

    // If JDB exited (e.g. the target died before the agent came up), report it
    // clearly instead of failing later with a generic I/O error.
    if (!isJdbAlive()) {
      String targetExited = (targetProcess != null && !targetProcess.isAlive())
          ? " (target process exited)" : "";
      throw new DebuggeeUnavailableException(
          "Debuggee failed to start — the debugger could not connect to the target JVM"
              + targetExited);
    }

    status.set("paused"); // suspended on start
  }

  @Override
  public void attachRemote(String host, int port) throws Exception {
    log.info("[JDB] Attaching to remote JVM at {}:{}", host, port);
    // Connect JDB to an already-running JVM; no target process is spawned.
    spawnJdb(socketConnector(host, port));
    Thread.sleep(500);
    // If JDB exited (e.g. nothing listening on the JDWP port), report it clearly
    // instead of letting a later command fail with a generic I/O error.
    if (!isJdbAlive()) {
      throw new DebuggeeUnavailableException(
          "Could not connect to debuggee at " + host + ":" + port
              + " — is it running with a JDWP agent listening on that port?");
    }
    // JDB suspends the target VM on attach; resume it so breakpoints can be hit.
    log.info("[JDB] Sending 'cont' to resume suspended JVM");
    List<String> resp;
    try {
      resp = sendCommand("cont");
    } catch (IOException e) {
      throw new DebuggeeUnavailableException(
          "Could not connect to debuggee at " + host + ":" + port
              + " — the debugger could not talk to the target (" + e.getMessage() + ")", e);
    }
    log.info("[JDB] 'cont' acknowledged with {} response line(s)", resp.size());
    status.set("running");
    log.info("[JDB] Attach complete, status=running");
  }

  /** Spawn the JDB subprocess, wire its I/O, and start the reader thread. */
  protected void spawnJdb(String connector) throws IOException {
    jdbProcess = new ProcessBuilder(jdbPath, "-connect", connector)
        .directory(new File(workingDir))
        .redirectErrorStream(false)
        .start();

    jdbIn = new BufferedWriter(new OutputStreamWriter(jdbProcess.getOutputStream()));
    jdbOut = new BufferedReader(new InputStreamReader(jdbProcess.getInputStream()));

    readerThread = new Thread(this::readLoop, "jdb-reader");
    readerThread.setDaemon(true);
    readerThread.start();

    // Tell JDB where sources live so "stop at File.java:N" can be resolved.
    // Without this JDB searches only its own working directory and defers
    // every breakpoint whose source is not there. Use an absolute path so a
    // relative workingDir is not re-interpreted against JDB's own cwd.
    if (workingDir != null && !workingDir.isBlank()) {
      sendCommandNoWait("use sourcepath " + new File(workingDir).getAbsolutePath());
    }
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
    log.info("[JDB] Reader thread started");
    try {
      String line;
      while ((line = jdbOut.readLine()) != null) {
        log.info("[JDB] <<< {}", line);
        BlockingQueue<String> q = responseQueue;
        if (q != null) q.offer(line);
        handleJdbLine(line);
      }
    } catch (IOException e) {
      log.info("JDB reader loop ended with I/O error: {}", e.getMessage());
    }
    // Normal EOF (JDB exited cleanly) or a reader I/O error: the session is over.
    log.info("[JDB] Reader thread ended (EOF or error)");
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
      log.info("[JDB] BREAKPOINT HIT: {}", line);
      parsePosition(line);
      status.set("paused");
      clearPendingStepOut();
      log.info("[JDB] Emitting breakpointHit event: file={}, line={}, thread={}",
          currentFile.get(), currentLine.get(), currentThread.get());
      emit(DebugEvent.breakpointHit(sessionId(), currentFile.get(), currentLine.get(), currentThread.get()));
    } else if (line.contains("Step completed") || line.contains("Stepping resumed")) {
      log.info("[JDB] STEP COMPLETED: {}", line);
      parsePosition(line);
      status.set("paused");
      emit(DebugEvent.stepComplete(sessionId(), currentFile.get(), currentLine.get(), currentThread.get()));
    } else if (line.contains("VM terminated") || line.contains("Disconnected from the target VM")) {
      log.info("[JDB] VM TERMINATED: {}", line);
      status.set("terminated");
      emit(DebugEvent.terminated(sessionId(), 0));
    } else if (line.startsWith("main:")) {
      // Thread info line — extract thread name
      String thread = line.substring(6).trim();
      currentThread.set(thread);
      log.debug("[JDB] Thread changed to: {}", thread);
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
    log.info("[JDB] >>> {}", cmd);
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
      log.info("[JDB] <<< {} response line(s) for '{}'", responses.size(), cmd);
      return responses;
    }
  }

  /** Write a command without waiting for a response (avoids reader-thread races). */
  protected void sendCommandNoWait(String cmd) {
    log.info("[JDB] >>> (no-wait) {}", cmd);
    try {
      jdbIn.write(cmd + "\n");
      jdbIn.flush();
    } catch (IOException e) {
      log.warn("[JDB] Failed to send no-wait command '{}': {}", cmd, e.getMessage());
    }
  }

  // ─── Breakpoints ──────────────────────────────────────────────

  @Override
  public boolean setBreakpoint(String filePath, int line) throws Exception {
    String cmd = "stop at " + filePath + ":" + line;
    log.info("[JDB] Setting breakpoint: {}", cmd);
    List<String> resp = sendCommand(cmd);

    for (String r : resp) {
      String low = r.toLowerCase();
      // JDB confirms a breakpoint with "Breakpoint set at ...", "Added breakpoint ...",
      // or — when the class is not loaded yet — "Deferring breakpoint X:Y. It will be
      // set after the class is loaded."
      if (low.contains("breakpoint set") || low.contains("set breakpoint")
          || low.contains("added")) {
        String bpId = "bp-" + (++bpCounter);
        breakpoints.put(bpId, cmd);
        log.info("[JDB] Breakpoint {} set ok: {}", bpId, r);
        return true;
      }
      if (low.contains("deferring")) {
        // JDB could not resolve the source line — typically because the class is
        // already loaded (attach mode), so it defers the request forever and it
        // never fires. Fall back to a method-level breakpoint, which resolves
        // against loaded classes and fires reliably at method entry.
        String methodCmd = methodBreakpointCommand(filePath, line);
        if (methodCmd != null && tryMethodBreakpoint(methodCmd)) {
          String bpId = "bp-" + (++bpCounter);
          breakpoints.put(bpId, methodCmd);
          log.info("[JDB] Breakpoint {} set via method fallback: {}", bpId, methodCmd);
          return true;
        }
        // No usable method fallback. In attach mode JDB only sets a deferred line
        // breakpoint once the class loads — which already happened — so it will
        // never fire. Report failure rather than arming a silent, dead gutter
        // marker the user believes is live.
        log.warn("[JDB] Breakpoint at {}:{} cannot be armed: line deferred and no "
            + "enclosing method resolved: {}", filePath, line, r);
        return false;
      }
      if (low.contains("error") || low.contains("not found") || low.contains("unable to")
          || low.contains("no such") || low.contains("cannot")) {
        log.warn("[JDB] Breakpoint failed: {}", r);
        return false;
      }
    }
    log.warn("[JDB] Breakpoint '{}' produced no recognised response: {}", cmd, resp);
    return false;
  }

  /**
   * Build a {@code stop in Class.method} command for the method containing the given
   * source line, or {@code null} if no enclosing method can be resolved. The source
   * file is interpreted relative to {@code workingDir} unless it is already absolute.
   */
  private String methodBreakpointCommand(String filePath, int line) {
    File f = new File(filePath);
    if (!f.isAbsolute()) {
      f = new File(workingDir, filePath);
    }
    String name = JavaMethodResolver.resolveMethod(f, line);
    if (name == null) {
      log.info("[JDB] No enclosing method resolved for {}:{} — method fallback unavailable",
          filePath, line);
      return null;
    }
    return "stop in " + name;
  }

  /** Send a method-level breakpoint command; true if JDB accepted it (not deferred/errored). */
  private boolean tryMethodBreakpoint(String cmd) throws Exception {
    List<String> resp = sendCommand(cmd);
    for (String r : resp) {
      String low = r.toLowerCase();
      if (low.contains("breakpoint set") || low.contains("set breakpoint")
          || low.contains("added")) {
        return true;
      }
    }
    return false;
  }

  /** Whether the JDB subprocess is still running. */
  protected boolean isJdbAlive() {
    return jdbProcess != null && jdbProcess.isAlive();
  }

  @Override
  public void removeBreakpoint(String backendId) throws Exception {
    String cmd = breakpoints.remove(backendId);
    if (cmd != null) {
      String location = stripStopPrefix(cmd);
      if (location != null) {
        sendCommand("clear " + location);
      }
    }
  }

  /** Strip the leading {@code stop at }/{@code stop in } prefix, returning the location. */
  private static String stripStopPrefix(String cmd) {
    if (cmd.startsWith("stop at ")) {
      return cmd.substring("stop at ".length()).trim();
    }
    if (cmd.startsWith("stop in ")) {
      return cmd.substring("stop in ".length()).trim();
    }
    return null;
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