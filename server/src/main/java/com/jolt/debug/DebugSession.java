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

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/** Wraps a {@link DebuggerBackend} with session-level state. */
public class DebugSession {

  private final String id;
  private final String language;   // "java" or "cpp"
  private final DebuggerBackend backend;
  private final List<Breakpoint> breakpoints = new CopyOnWriteArrayList<>();

  private volatile java.util.function.Consumer<DebugEvent> eventCallback = e -> {};

  public DebugSession(String id, String language, DebuggerBackend backend) {
    this.id = id;
    this.language = language;
    this.backend = backend;
    backend.setEventCallback(this::forward);
  }

  /** Set the callback that receives all debug events (typically a WS broadcaster). */
  public void setEventCallback(java.util.function.Consumer<DebugEvent> cb) {
    this.eventCallback = cb;
  }

  /**
   * Handle one backend event: count the hit, then forward it tagged with this
   * session's id. Backends tag events with their own synthetic id (e.g.
   * "jdi-5005"), which clients cannot match to a session, so re-stamping here is
   * what makes breakpoint hits reach the UI.
   */
  private void forward(DebugEvent event) {
    if ("breakpoint_hit".equals(event.type())) {
      recordHit(event.filePath(), event.line());
    }
    eventCallback.accept(event.withSessionId(id));
  }

  /** Increment the hit count of the breakpoint matching file and line, if any. */
  private void recordHit(String filePath, int line) {
    for (int i = 0; i < breakpoints.size(); i++) {
      Breakpoint bp = breakpoints.get(i);
      if (bp.line() == line && filePath != null && filePath.equals(bp.filePath())) {
        breakpoints.set(i, bp.incrementHit());
        return;
      }
    }
  }

  // ─── Delegation to backend ────────────────────────────────────

  public void start(String target, List<String> args) throws Exception { backend.start(target, args); }

  public boolean setBreakpoint(String filePath, int line) throws Exception {
    boolean ok = backend.setBreakpoint(filePath, line);
    if (ok) {
      String bpId = "bp-" + (breakpoints.size() + 1);
      breakpoints.add(Breakpoint.create(bpId, filePath, line));
    }
    return ok;
  }

  public void removeBreakpoint(String bpId) throws Exception {
    backend.removeBreakpoint(bpId);
    breakpoints.removeIf(bp -> bp.id().equals(bpId));
  }

  /** Enable or disable a breakpoint without removing it. */
  public Breakpoint toggleBreakpoint(String bpId, boolean enabled) throws Exception {
    backend.toggleBreakpoint(bpId, enabled);
    for (int i = 0; i < breakpoints.size(); i++) {
      Breakpoint bp = breakpoints.get(i);
      if (bp.id().equals(bpId)) {
        Breakpoint updated = new Breakpoint(bp.id(), bp.filePath(), bp.line(), enabled, bp.hitCount());
        breakpoints.set(i, updated);
        return updated;
      }
    }
    return null;
  }

  public void stepOver() throws Exception { backend.stepOver(); }

  public void stepInto() throws Exception { backend.stepInto(); }

  public void stepOut() throws Exception { backend.stepOut(); }

  public void continueExecution() throws Exception { backend.continueExecution(); }

  public void pause() throws Exception { backend.pause(); }

  public List<VariableInfo> getVariables(int frameIndex) throws Exception { return backend.getVariables(frameIndex); }

  public List<StackFrame> frames() throws Exception { return backend.frames(); }

  public String evaluate(String expr) throws Exception { return backend.evaluate(expr); }

  // ─── State ────────────────────────────────────────────────────

  public String id() { return id; }
  public String language() { return language; }
  public String status() { return backend.status(); }
  public String currentFile() { return backend.currentFile(); }
  public int currentLine() { return backend.currentLine(); }
  public String currentThread() { return backend.currentThread(); }
  public List<Breakpoint> breakpoints() { return List.copyOf(breakpoints); }

  /** Check if the backend is alive and responsive. */
  public boolean isAlive() {
    String status = backend.status();
    return !"terminated".equals(status);
  }

  /** Build a JSON-serialisable state map for the REST API. */
  public Map<String, Object> stateMap() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("sessionId", id);
    map.put("language", language);
    map.put("status", status());
    map.put("currentFile", currentFile());
    map.put("currentLine", currentLine());
    map.put("currentThread", currentThread());
    map.put("breakpoints", breakpoints());
    return map;
  }

  public void close() { backend.close(); }
}