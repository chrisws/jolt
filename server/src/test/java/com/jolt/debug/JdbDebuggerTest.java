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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class JdbDebuggerTest {

  // ─── Connector string ─────────────────────────────────────────

  @Test void socketConnectorFormat() {
    assertEquals("com.sun.jdi.SocketAttach:hostname=10.0.0.5,port=5005",
        JdbDebugger.socketConnector("10.0.0.5", 5005));
  }

  // ─── Step command mapping ─────────────────────────────────────

  @Test void stepOverSendsNext() throws Exception {
    var jdb = new RecordingJdb();
    jdb.stepOver();
    assertTrue(jdb.commands.contains("next"));
  }

  @Test void stepIntoSendsStep() throws Exception {
    var jdb = new RecordingJdb();
    jdb.stepInto();
    assertTrue(jdb.commands.contains("step"));
  }

  @Test void stepOutUsesCallerBreakpoint() throws Exception {
    var jdb = new RecordingJdb();
    jdb.fakeFrames = List.of(
        new StackFrame(0, "com.foo.Bar", "run", "Bar.java", 10),
        new StackFrame(1, "com.foo.Main", "main", "Main.java", 20));
    jdb.stepOut();
    assertTrue(jdb.commands.contains("stop at Main.java:20"));
    assertTrue(jdb.commands.contains("cont"));
  }

  @Test void stepOutFallsBackToContWithoutCaller() throws Exception {
    var jdb = new RecordingJdb();
    jdb.fakeFrames = List.of(
        new StackFrame(0, "com.foo.Bar", "run", "Bar.java", 10));
    jdb.stepOut();
    assertTrue(jdb.commands.contains("cont"));
    assertFalse(jdb.commands.stream().anyMatch(c -> c.startsWith("stop at")));
  }

  // ─── Breakpoint response matching ─────────────────────────────

  @Test void setBreakpointMatchesSuccessResponse() throws Exception {
    var jdb = new ResponseJdb(List.of("Breakpoint set at Foo.java:10"));
    assertTrue(jdb.setBreakpoint("Foo.java", 10));
  }

  @Test void setBreakpointMatchesAddedPhrasing() throws Exception {
    var jdb = new ResponseJdb(List.of("Added breakpoint Foo.java:10"));
    assertTrue(jdb.setBreakpoint("Foo.java", 10));
  }

  @Test void setBreakpointMatchesDeferringPhrasing() throws Exception {
    var jdb = new ResponseJdb(List.of(
        "main[1] main[1] Deferring breakpoint Debuggee.java:20., It will be set after the class is loaded."));
    assertTrue(jdb.setBreakpoint("Debuggee.java", 20));
  }

  @Test void setBreakpointReturnsFalseOnError() throws Exception {
    var jdb = new ResponseJdb(List.of("Unable to find source for Foo.java"));
    assertFalse(jdb.setBreakpoint("Foo.java", 10));
  }

  @Test void setBreakpointReturnsFalseOnEmptyResponse() throws Exception {
    var jdb = new ResponseJdb(List.of());
    assertFalse(jdb.setBreakpoint("Foo.java", 10));
  }

  // ─── DebugSession.removeBreakpoint fix ────────────────────────

  @Test void removeBreakpointRemovesFromSessionList() throws Exception {
    var session = new DebugSession("s1", "java", new TrackingBackend());
    session.setBreakpoint("src/Foo.java", 42);
    assertEquals(1, session.breakpoints().size());

    session.removeBreakpoint(session.breakpoints().get(0).id());
    assertTrue(session.breakpoints().isEmpty());
  }

  // ─── Test doubles ─────────────────────────────────────────────

  /** JdbDebugger that records commands instead of doing I/O. */
  static class RecordingJdb extends JdbDebugger {
    final List<String> commands = new ArrayList<>();
    List<StackFrame> fakeFrames = List.of();

    RecordingJdb() { super(5005, "/tmp", "jdb"); }

    @Override protected List<String> sendCommand(String cmd) {
      commands.add(cmd);
      return List.of();
    }

    @Override protected void sendCommandNoWait(String cmd) {
      commands.add(cmd);
    }

    @Override public List<StackFrame> frames() { return fakeFrames; }
  }

  /** JdbDebugger that returns a fixed response list from sendCommand. */
  static class ResponseJdb extends JdbDebugger {
    final List<String> response;

    ResponseJdb(List<String> response) { super(5005, "/tmp", "jdb"); this.response = response; }

    @Override protected List<String> sendCommand(String cmd) { return response; }
    @Override protected void sendCommandNoWait(String cmd) {}
  }

  /** Minimal backend that tracks breakpoint removal. */
  static class TrackingBackend implements DebuggerBackend {
    final List<String> removed = new ArrayList<>();

    @Override public void start(String target, List<String> args) {}
    @Override public boolean setBreakpoint(String filePath, int line) { return true; }
    @Override public void removeBreakpoint(String backendId) { removed.add(backendId); }
    @Override public void stepOver() {}
    @Override public void stepInto() {}
    @Override public void stepOut() {}
    @Override public void continueExecution() {}
    @Override public void pause() {}
    @Override public List<VariableInfo> getVariables(int frameIndex) { return List.of(); }
    @Override public String status() { return "idle"; }
    @Override public String currentFile() { return null; }
    @Override public int currentLine() { return 0; }
    @Override public String currentThread() { return null; }
    @Override public void setEventCallback(Consumer<DebugEvent> cb) {}
    @Override public void close() {}
  }
}