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

import com.sun.jdi.Bootstrap;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.AttachingConnector;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.StepEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.event.VMStartEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.StepRequest;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Java debugger backend built on the JDK's own Debug Interface (JDI, {@code com.sun.jdi}).
 *
 * <p>Unlike {@link JdbDebugger}, which shells out to the {@code jdb} tool and parses its
 * text output, this backend talks to the target JVM directly over the JDWP wire protocol
 * via JDI. That gives structured access to stack frames, local variables, and precise
 * line-level breakpoints without depending on an external process or fragile text parsing.
 *
 * <p>Two modes are supported:
 * <ul>
 *   <li><b>launch</b> — spawn the target JVM with a JDWP agent ({@code suspend=y}), then
 *       attach over a socket.</li>
 *   <li><b>attach</b> — connect to an already-running JVM listening on {@code host:port}.</li>
 * </ul>
 *
 * <p>A dedicated daemon thread drains {@link VirtualMachine#eventQueue()} and translates
 * JDI events into {@link DebugEvent}s for the session callback.
 */
public class JdiDebugger implements DebuggerBackend {

  private static final Logger log = LoggerFactory.getLogger(JdiDebugger.class);

  private final int port;
  private final String workingDir;

  private VirtualMachine vm;
  private Process targetProcess;          // the JVM running the user's code (null in attach mode)
  private Thread eventThread;             // drains the JDI event queue
  private volatile boolean running = true;
  private volatile boolean attachMode = false; // true when connecting to an already-running VM

  private final AtomicReference<String> status = new AtomicReference<>("idle");
  private final AtomicReference<String> currentFile = new AtomicReference<>(null);
  private final AtomicReference<Integer> currentLine = new AtomicReference<>(0);
  private final AtomicReference<String> currentThread = new AtomicReference<>("main");

  /** backendId -> the JDI breakpoint requests that implement it. */
  private final Map<String, List<BreakpointRequest>> requests = new ConcurrentHashMap<>();
  private final AtomicInteger bpCounter = new AtomicInteger();

  /** Breakpoints requested before their class was loaded; armed on ClassPrepare. */
  private final List<PendingBreakpoint> pending = new CopyOnWriteArrayList<>();

  /** The thread that last stopped (breakpoint/step); used for stepping and inspection. */
  private volatile ThreadReference stoppedThread;

  private volatile Consumer<DebugEvent> eventCallback;

  public JdiDebugger(int port, String workingDir) {
    this.port = port;
    this.workingDir = workingDir;
  }

  /** Build the JDI socket-attach connector name for a JDWP target. */
  static String socketConnector(String host, int port) {
    return "com.sun.jdi.SocketAttach:hostname=" + host + ",port=" + port;
  }

  /** Extract the file name (basename) from a path, normalising separators. */
  static String sourceBasename(String path) {
    if (path == null) {
      return null;
    }
    String normalized = path.replace('\\', '/');
    int slash = normalized.lastIndexOf('/');
    return slash >= 0 ? normalized.substring(slash + 1) : normalized;
  }

  /** True if a JDI source name refers to the same file as the given path (basename match). */
  static boolean matchesSource(String sourceName, String filePath) {
    if (sourceName == null || filePath == null) {
      return false;
    }
    return sourceBasename(sourceName).equalsIgnoreCase(sourceBasename(filePath));
  }

  // ─── Lifecycle ────────────────────────────────────────────────

  @Override
  public void start(String target, List<String> args) throws Exception {
    String agentArg = String.format(
        "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=%d", port);

    List<String> cmd = new ArrayList<>();
    cmd.add("java");
    cmd.add(agentArg);
    cmd.addAll(args);
    cmd.add(target);

    targetProcess = new ProcessBuilder(cmd)
        .directory(new File(workingDir))
        .redirectErrorStream(true)
        .start();

    pumpTargetOutput();

    attach("localhost", port);
    status.set("paused"); // suspended at startup until we resume
  }

  @Override
  public void attachRemote(String host, int port) throws Exception {
    log.info("[JDI] Attaching to remote JVM at {}:{}", host, port);
    attach(host, port, true);
  }

  /** Connect to the target VM over JDWP and start the event loop. */
  private void attach(String host, int targetPort) throws Exception {
    attach(host, targetPort, false);
  }

  /**
   * Connect to the target VM over JDWP and start the event loop.
   *
   * @param isAttach true when connecting to an already-running VM (the VM is
   *                 not suspended); false when launching a new VM with suspend=y.
   */
  private void attach(String host, int targetPort, boolean isAttach) throws Exception {
    AttachingConnector connector = findSocketAttachConnector();
    Map<String, Connector.Argument> args = connector.defaultArguments();
    args.get("hostname").setValue(host);
    args.get("port").setValue(String.valueOf(targetPort));

    try {
      vm = connector.attach(args);
    } catch (Exception e) {
      throw new DebuggeeUnavailableException(
          "Could not connect to debuggee at " + host + ":" + targetPort
              + " — is it running with a JDWP agent listening on that port?", e);
    }
    log.info("[JDI] Connected to VM: {}", vm.description());

    // Set the status BEFORE starting the event thread so that any initial
    // events processed by the thread cannot race with the status assignment.
    attachMode = isAttach;
    if (isAttach) {
      status.set("running");
    }

    eventThread = new Thread(this::eventLoop, "jdi-event-loop");
    eventThread.setDaemon(true);
    eventThread.start();
  }

  private AttachingConnector findSocketAttachConnector() throws Exception {
    return Bootstrap.virtualMachineManager().attachingConnectors().stream()
        .filter(c -> "com.sun.jdi.SocketAttach".equals(c.name()))
        .findFirst()
        .orElseThrow(() -> new DebuggeeUnavailableException(
            "No com.sun.jdi.SocketAttach connector available (jdk.jdi module missing?)"));
  }

  private void pumpTargetOutput() {
    Thread t = new Thread(() -> {
      try (var reader = new java.io.BufferedReader(
              new java.io.InputStreamReader(targetProcess.getInputStream()))) {
        String line;
        while ((line = reader.readLine()) != null) {
          emit(DebugEvent.output(sessionId(), line));
        }
      } catch (java.io.IOException ignored) {}
    }, "jdi-target-output");
    t.setDaemon(true);
    t.start();
  }

  // ─── Event loop ───────────────────────────────────────────────

  private void eventLoop() {
    try {
      while (running) {
        EventSet events = vm.eventQueue().remove();
        boolean shouldPause = false;
        for (Event event : events) {
          handleEvent(event);
          if (event instanceof BreakpointEvent || event instanceof StepEvent) {
            shouldPause = true;
          }
        }
        // Only resume for non-interactive events (ClassPrepare, VMStart, etc.)
        // Breakpoint and step events leave the VM suspended for user interaction
        if (!shouldPause) {
          vm.resume();
        }
      }
    } catch (Exception e) {
      log.info("[JDI] Event loop ended: {}", e.getMessage());
    }
    running = false;
    if (!"terminated".equals(status.get())) {
      status.set("terminated");
      emit(DebugEvent.terminated(sessionId(), -1));
    }
  }

  private void handleEvent(Event event) throws Exception {
    if (event instanceof VMStartEvent) {
      // In launch mode the VM is suspended at startup (suspend=y), so "paused"
      // is correct. In attach mode the VM was already running; some JDI
      // implementations still emit a VMStartEvent on connect, but the VM is
      // not actually suspended, so we must not flip the status.
      if (!attachMode) {
        log.info("[JDI] VM started (suspended)");
        status.set("paused");
      } else {
        log.info("[JDI] VMStartEvent received in attach mode — VM already running, ignoring");
      }
    } else if (event instanceof ClassPrepareEvent prepare) {
      armPending(prepare.referenceType());
    } else if (event instanceof BreakpointEvent bp) {
      onBreakpoint(bp);
    } else if (event instanceof StepEvent step) {
      onStep(step);
    } else if (event instanceof VMDisconnectEvent) {
      log.info("[JDI] VM disconnected");
      stoppedThread = null;
      status.set("terminated");
      emit(DebugEvent.terminated(sessionId(), 0));
    }
  }

  private void onBreakpoint(BreakpointEvent bp) throws Exception {
    stoppedThread = bp.thread();
    var location = bp.location();
    currentFile.set(location.sourceName());
    currentLine.set(location.lineNumber());
    currentThread.set(stoppedThread != null ? stoppedThread.name() : "main");
    status.set("paused");
    log.info("[JDI] Breakpoint hit: {}:{} thread={}",
        currentFile.get(), currentLine.get(), currentThread.get());
    emit(DebugEvent.breakpointHit(sessionId(), currentFile.get(), currentLine.get(),
        currentThread.get()));
  }

  private void onStep(StepEvent step) throws Exception {
    stoppedThread = step.thread();
    var location = step.location();
    currentFile.set(location.sourceName());
    currentLine.set(location.lineNumber());
    currentThread.set(stoppedThread != null ? stoppedThread.name() : "main");
    status.set("paused");
    emit(DebugEvent.stepComplete(sessionId(), currentFile.get(), currentLine.get(),
        currentThread.get()));
  }

  // ─── Breakpoints ──────────────────────────────────────────────

  @Override
  public boolean setBreakpoint(String filePath, int line) throws Exception {
    String basename = sourceBasename(filePath);
    List<BreakpointRequest> created = armLineBreakpoints(basename, line);
    if (!created.isEmpty()) {
      String bpId = "bp-" + bpCounter.incrementAndGet();
      requests.put(bpId, created);
      log.info("[JDI] Breakpoint {} set at {}:{}", bpId, filePath, line);
      return true;
    }
    // Class not loaded yet — defer until ClassPrepare.
    pending.add(new PendingBreakpoint(basename, line));
    log.info("[JDI] Breakpoint deferred (class not loaded): {}:{}", filePath, line);
    return true;
  }

  /**
   * Create line breakpoint requests for every loaded type whose source matches.
   *
   * <p>Types compiled without debug info, or loaded without a line number table, throw
   * {@link com.sun.jdi.AbsentInformationException} from {@code sourceName()} and
   * {@code locationsOfLine()}. Those types are skipped individually so that one such class
   * cannot abort arming for the rest — otherwise the whole request fails and the caller
   * falls back to a pending breakpoint that may never arm.
   */
  private List<BreakpointRequest> armLineBreakpoints(String basename, int line) throws Exception {
    List<BreakpointRequest> created = new ArrayList<>();
    if (vm == null) {
      return created;
    }
    for (ReferenceType type : vm.allClasses()) {
      String sourceName;
      try {
        sourceName = type.sourceName();
      } catch (com.sun.jdi.AbsentInformationException e) {
        // Class has no source debug info — skip it
        continue;
      }
      if (!matchesSource(sourceName, basename)) {
        continue;
      }
      List<com.sun.jdi.Location> locations;
      try {
        locations = type.locationsOfLine(line);
      } catch (com.sun.jdi.AbsentInformationException e) {
        log.debug("[JDI] No line info for {} at line {} — skipping type", type.name(), line);
        continue;
      }
      for (var location : locations) {
        BreakpointRequest req = vm.eventRequestManager().createBreakpointRequest(location);
        req.setSuspendPolicy(EventRequest.SUSPEND_ALL);
        req.enable();
        created.add(req);
      }
    }
    return created;
  }

  /**
   * Arm any pending breakpoints whose source matches a newly-prepared class.
   *
   * <p>Runs on every {@code ClassPrepare} event, so missing debug info must not escape:
   * a type without source or line information is skipped and its pending breakpoints are
   * left in place to be retried against a later class preparation.
   */
  private void armPending(ReferenceType type) throws Exception {
    String sourceName;
    try {
      sourceName = type.sourceName();
    } catch (com.sun.jdi.AbsentInformationException e) {
      log.debug("[JDI] ClassPrepare for {} has no source info — skipping", type.name());
      return;
    }
    String basename = sourceBasename(sourceName);
    if (basename == null) {
      return;
    }
    List<PendingBreakpoint> toRemove = new ArrayList<>();
    for (PendingBreakpoint pb : pending) {
      if (!pb.basename().equalsIgnoreCase(basename)) {
        continue;
      }
      List<com.sun.jdi.Location> locations;
      try {
        locations = type.locationsOfLine(pb.line());
      } catch (com.sun.jdi.AbsentInformationException e) {
        log.debug("[JDI] No line info for {} at line {} — leaving pending", type.name(), pb.line());
        continue;
      }
      List<BreakpointRequest> created = new ArrayList<>();
      for (var location : locations) {
        BreakpointRequest req = vm.eventRequestManager().createBreakpointRequest(location);
        req.setSuspendPolicy(EventRequest.SUSPEND_ALL);
        req.enable();
        created.add(req);
      }
      if (!created.isEmpty()) {
        String bpId = "bp-" + bpCounter.incrementAndGet();
        requests.put(bpId, created);
        log.info("[JDI] Armed pending breakpoint {} at {}:{}", bpId, basename, pb.line());
      }
      toRemove.add(pb);
    }
    pending.removeAll(toRemove);
  }

  @Override
  public void removeBreakpoint(String backendId) throws Exception {
    List<BreakpointRequest> reqs = requests.remove(backendId);
    if (reqs != null) {
      for (BreakpointRequest req : reqs) {
        req.disable();
        vm.eventRequestManager().deleteEventRequest(req);
      }
    }
  }

  @Override
  public void toggleBreakpoint(String backendId, boolean enabled) throws Exception {
    List<BreakpointRequest> reqs = requests.get(backendId);
    if (reqs == null) {
      return;
    }
    for (BreakpointRequest req : reqs) {
      if (enabled) {
        req.enable();
      } else {
        req.disable();
      }
    }
    log.info("[JDI] Breakpoint {} {}", backendId, enabled ? "enabled" : "disabled");
  }

  // ─── Stepping ─────────────────────────────────────────────────

  @Override
  public void stepOver() throws Exception {
    startStep(StepRequest.STEP_OVER);
  }

  @Override
  public void stepInto() throws Exception {
    startStep(StepRequest.STEP_INTO);
  }

  @Override
  public void stepOut() throws Exception {
    startStep(StepRequest.STEP_OUT);
  }

  /** Create a one-shot line step request on the stopped thread and resume it. */
  private void startStep(int depth) throws Exception {
    ThreadReference thread = requireStoppedThread();
    StepRequest req = vm.eventRequestManager()
        .createStepRequest(thread, StepRequest.STEP_LINE, depth);
    req.addCountFilter(1);
    req.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
    req.enable();
    stoppedThread = null; // clear before resume; the step event repopulates it
    thread.resume();
    status.set("stepping");
  }

  private ThreadReference requireStoppedThread() {
    ThreadReference thread = stoppedThread;
    if (thread == null) {
      throw new IllegalStateException("No stopped thread available for stepping");
    }
    return thread;
  }

  // ─── Run control ──────────────────────────────────────────────

  @Override
  public void continueExecution() throws Exception {
    stoppedThread = null; // clear before resume; inspection is invalid once running
    if (vm != null) {
      vm.resume();
    }
    status.set("running");
    emit(DebugEvent.resumed(sessionId()));
  }

  @Override
  public void pause() throws Exception {
    if (vm != null) {
      vm.suspend();
    }
    status.set("paused");
    emit(DebugEvent.paused(sessionId()));
  }

  // ─── Variables / frames / evaluation ──────────────────────────

  /**
   * Fetch a thread's stack frames, tolerating a thread that has been resumed since the
   * last stop event. JDI throws {@link IncompatibleThreadStateException} when the thread
   * is not suspended, which would otherwise surface as an API 500; treat it as "no frames".
   */
  static List<com.sun.jdi.StackFrame> framesOf(ThreadReference thread) {
    if (thread == null) {
      return List.of();
    }
    try {
      return thread.frames();
    } catch (IncompatibleThreadStateException e) {
      log.debug("[JDI] Thread not suspended; inspection request ignored");
      return List.of();
    }
  }

  @Override
  public List<VariableInfo> getVariables(int frameIndex) throws Exception {
    List<com.sun.jdi.StackFrame> frames = framesOf(stoppedThread);
    if (frameIndex < 0 || frameIndex >= frames.size()) {
      return List.of();
    }
    com.sun.jdi.StackFrame frame = frames.get(frameIndex);

    // Locals exist only when the debuggee carries variable debug info
    // (javac -g:vars). Without it JDI throws AbsentInformationException rather
    // than returning an empty set, so degrade to "no variables" instead of
    // failing the inspect request with a 500.
    List<com.sun.jdi.LocalVariable> locals;
    try {
      locals = frame.visibleVariables();
    } catch (com.sun.jdi.AbsentInformationException e) {
      log.debug("[JDI] Frame {} has no local variable info (debuggee compiled without -g:vars)",
          frameIndex);
      return List.of();
    }

    List<VariableInfo> vars = new ArrayList<>();
    for (com.sun.jdi.LocalVariable local : locals) {
      String value = JdiValueFormatter.format(frame.getValue(local));
      vars.add(new VariableInfo(local.name(), local.type().name(), value, frameIndex));
    }
    return vars;
  }

  @Override
  public List<StackFrame> frames() throws Exception {
    List<com.sun.jdi.StackFrame> jdiFrames = framesOf(stoppedThread);
    List<StackFrame> result = new ArrayList<>();
    int index = 0;
    for (var frame : jdiFrames) {
      var location = frame.location();
      var type = location.method().declaringType();
      result.add(new StackFrame(index, type.name(), location.method().name(),
          location.sourceName(), location.lineNumber()));
      index++;
    }
    return result;
  }

  @Override
  public String evaluate(String expr) throws Exception {
    List<com.sun.jdi.StackFrame> frames = framesOf(stoppedThread);
    if (frames.isEmpty()) {
      return "<debugger not paused>";
    }
    com.sun.jdi.StackFrame frame = frames.get(0);

    // Same missing-debug-info caveat as getVariables: without -g:vars there are
    // no locals to resolve, so report that instead of throwing.
    List<com.sun.jdi.LocalVariable> locals;
    try {
      locals = frame.visibleVariables();
    } catch (com.sun.jdi.AbsentInformationException e) {
      return "<no variable info: debuggee compiled without -g:vars>";
    }

    for (var local : locals) {
      if (local.name().equals(expr)) {
        return JdiValueFormatter.format(frame.getValue(local));
      }
    }
    return "<undefined: " + expr + ">";
  }

  // ─── State queries ────────────────────────────────────────────

  @Override public String status() { return status.get(); }
  @Override public String currentFile() { return currentFile.get(); }
  @Override public int currentLine() { return currentLine.get(); }
  @Override public String currentThread() { return currentThread.get(); }
  @Override public void setEventCallback(Consumer<DebugEvent> callback) { this.eventCallback = callback; }

  private String sessionId() { return "jdi-" + port; }

  private void emit(DebugEvent event) {
    Consumer<DebugEvent> cb = eventCallback;
    if (cb != null) {
      cb.accept(event);
    }
  }

  @Override
  public void close() {
    running = false;
    try {
      if (vm != null) {
        vm.exit(0);
      }
    } catch (Exception ignored) {}
    try {
      if (targetProcess != null && targetProcess.isAlive()) {
        targetProcess.destroyForcibly();
      }
    } catch (Exception ignored) {}
    if (eventThread != null) {
      eventThread.interrupt();
    }
    status.set("terminated");
  }

  /** Expose the launch port. */
  public int port() { return port; }

  /** A breakpoint requested before its class was loaded. */
  private record PendingBreakpoint(String basename, int line) {}
}
