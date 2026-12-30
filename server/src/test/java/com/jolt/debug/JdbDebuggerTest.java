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

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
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

  @Test void setBreakpointFailsWhenDeferredAndNoMethodFallback() throws Exception {
    // No source file exists, so the method fallback cannot resolve; a deferred
    // line breakpoint that can never fire must be reported as failure.
    var jdb = new ResponseJdb(List.of(
        "main[1] main[1] Deferring breakpoint Debuggee.java:20., It will be set after the class is loaded."));
    assertFalse(jdb.setBreakpoint("Debuggee.java", 20));
  }

  @Test void deferredLineBreakpointFallsBackToEnclosingMethod() throws Exception {
    Path dir = Files.createTempDirectory("jdb-fallback");
    Path src = dir.resolve("Test.java");
    Files.writeString(src,
        "package com.example;\n"
        + "public class Test {\n"
        + "  public void hello() {\n"
        + "    int x = 1;\n"
        + "  }\n"
        + "}\n");
    var jdb = new MethodFallbackJdb(dir.toString());
    assertTrue(jdb.setBreakpoint("Test.java", 4));
    assertTrue(jdb.commands.contains("stop at Test.java:4"),
        "the line breakpoint must be attempted first");
    assertTrue(jdb.commands.contains("stop in com.example.Test.hello"),
        "a deferred line breakpoint must fall back to the enclosing method");
  }

  @Test void deferredLineBreakpointFailsWhenNoMethodResolves() throws Exception {
    // No source file exists, so the method fallback cannot resolve; the deferred
    // line breakpoint can never fire, so it must be reported as failure.
    var jdb = new MethodFallbackJdb("/no/such/dir");
    assertFalse(jdb.setBreakpoint("Missing.java", 10));
    assertTrue(jdb.commands.stream().noneMatch(c -> c.startsWith("stop in")),
        "no method fallback command should be sent when the method cannot be resolved");
  }

  @Test void setBreakpointReturnsFalseOnError() throws Exception {
    var jdb = new ResponseJdb(List.of("Unable to find source for Foo.java"));
    assertFalse(jdb.setBreakpoint("Foo.java", 10));
  }

  @Test void setBreakpointReturnsFalseOnEmptyResponse() throws Exception {
    var jdb = new ResponseJdb(List.of());
    assertFalse(jdb.setBreakpoint("Foo.java", 10));
  }

  // ─── Dead-process / EOF handling ──────────────────────────────

  @Test void sendCommandThrowsWhenJdbProcessDead() throws Exception {
    var jdb = new JdbDebugger(5005, "/tmp", "jdb");
    Field inField = JdbDebugger.class.getDeclaredField("jdbIn");
    inField.setAccessible(true);
    inField.set(jdb, new BufferedWriter(new StringWriter()));
    // jdbProcess is left null, so the liveness guard must reject the command
    // instead of writing to a closed stream.
    IOException e = assertThrows(IOException.class, () -> jdb.sendCommand("stop at Foo.java:1"));
    assertTrue(e.getMessage().contains("not running"));
  }

  @Test void readLoopMarksTerminatedOnEof() throws Exception {
    var jdb = new JdbDebugger(5005, "/tmp", "jdb");
    List<DebugEvent> events = new ArrayList<>();
    jdb.setEventCallback(events::add);
    BufferedReader emptyOut = new BufferedReader(new StringReader(""));
    Field outField = JdbDebugger.class.getDeclaredField("jdbOut");
    outField.setAccessible(true);
    outField.set(jdb, emptyOut);
    Method readLoop = JdbDebugger.class.getDeclaredMethod("readLoop");
    readLoop.setAccessible(true);
    readLoop.invoke(jdb);
    assertEquals("terminated", jdb.status());
    assertTrue(events.stream().anyMatch(e -> "terminated".equals(e.type())));
  }

  // ─── DebugSession.removeBreakpoint fix ────────────────────────

  @Test void removeBreakpointRemovesFromSessionList() throws Exception {
    var session = new DebugSession("s1", "java", new TrackingBackend());
    session.setBreakpoint("src/Foo.java", 42);
    assertEquals(1, session.breakpoints().size());

    session.removeBreakpoint(session.breakpoints().get(0).id());
    assertTrue(session.breakpoints().isEmpty());
  }

  // ─── Pending breakpoints ──────────────────────────────────────

  @Test void addPendingBreakpointStoresInList() {
    var mgr = new DebugManager(Path.of("/tmp"), null);
    Breakpoint bp = mgr.addPendingBreakpoint("src/Foo.java", 10);
    assertEquals("src/Foo.java", bp.filePath());
    assertEquals(10, bp.line());
    assertEquals(1, mgr.pendingBreakpoints().size());
  }

  @Test void removePendingBreakpointRemovesFromList() {
    var mgr = new DebugManager(Path.of("/tmp"), null);
    Breakpoint bp = mgr.addPendingBreakpoint("src/Foo.java", 10);
    assertTrue(mgr.removePendingBreakpoint(bp.id()));
    assertTrue(mgr.pendingBreakpoints().isEmpty());
  }

  @Test void clearPendingBreakpointsEmptiesList() {
    var mgr = new DebugManager(Path.of("/tmp"), null);
    mgr.addPendingBreakpoint("src/Foo.java", 10);
    mgr.addPendingBreakpoint("src/Bar.java", 20);
    mgr.clearPendingBreakpoints();
    assertTrue(mgr.pendingBreakpoints().isEmpty());
  }

  @Test void pendingBreakpointsAppliedOnSessionStart() throws Exception {
    var mgr = new DebugManager(Path.of("/tmp"), null);
    mgr.addPendingBreakpoint("src/Foo.java", 10);
    mgr.addPendingBreakpoint("src/Bar.java", 20);

    // Use a TrackingBackend to verify breakpoints are set
    TrackingBackend backend = new TrackingBackend();
    DebugSession session = new DebugSession("s1", "java", backend);
    // Simulate what DebugManager does: apply pending breakpoints
    for (Breakpoint bp : mgr.pendingBreakpoints()) {
      session.setBreakpoint(bp.filePath(), bp.line());
    }
    mgr.clearPendingBreakpoints();

    assertEquals(2, session.breakpoints().size());
    assertTrue(backend.setBpCalls.contains("src/Foo.java:10"));
    assertTrue(backend.setBpCalls.contains("src/Bar.java:20"));
  }

  // ─── Attach mode ──────────────────────────────────────────────

  @Test void attachRemoteSendsContToResumeJvm() throws Exception {
    var jdb = new AttachTestJdb();
    jdb.attachRemote("localhost", 5005);
    assertTrue(jdb.commands.contains("cont"), "attachRemote must send cont to resume the suspended JVM");
    assertEquals("running", jdb.status());
  }

  @Test void attachRemoteUsesAcknowledgedCont() throws Exception {
    var jdb = new AckContJdb();
    jdb.attachRemote("localhost", 5005);
    assertTrue(jdb.ackedCommands.contains("cont"),
        "cont must be sent via sendCommand so JDB acknowledges it");
    assertTrue(jdb.noWaitCommands.isEmpty(),
        "no blind no-wait commands should be sent during attach");
  }

  @Test void attachRemoteThrowsWhenDebuggeeUnreachable() {
    var jdb = new UnreachableJdb();
    DebuggeeUnavailableException e = assertThrows(DebuggeeUnavailableException.class,
        () -> jdb.attachRemote("localhost", 5005));
    assertTrue(e.getMessage().contains("localhost:5005"),
        "message must name the unreachable target");
  }

  // ─── DebugManager cwd → backend working directory ─────────────

  @Test void createBackendUsesCwdAsWorkingDir() throws Exception {
    var mgr = new DebugManager(Path.of("/home"), null);
    Method createBackend = DebugManager.class.getDeclaredMethod(
        "createBackend", String.class, String.class);
    createBackend.setAccessible(true);
    Object backend = createBackend.invoke(mgr, "java", "/tmp/debug-demos/java");
    assertEquals("/tmp/debug-demos/java", workingDirOf(backend));
  }

  @Test void createBackendFallsBackToHomeDirWhenCwdBlank() throws Exception {
    var mgr = new DebugManager(Path.of("/home/proj"), null);
    Method createBackend = DebugManager.class.getDeclaredMethod(
        "createBackend", String.class, String.class);
    createBackend.setAccessible(true);
    Object backend = createBackend.invoke(mgr, "java", "");
    assertEquals("/home/proj", workingDirOf(backend));
  }

  private static String workingDirOf(Object backend) throws Exception {
    Field wdField = backend.getClass().getDeclaredField("workingDir");
    wdField.setAccessible(true);
    return (String) wdField.get(backend);
  }

  // ─── Test doubles ─────────────────────────────────────────────

  /** JdbDebugger that overrides spawnJdb and records commands for attach-mode testing. */
  static class AttachTestJdb extends JdbDebugger {
    final List<String> commands = new ArrayList<>();

    AttachTestJdb() { super(5005, "/tmp", "jdb"); }

    @Override protected void spawnJdb(String connector) {}
    @Override protected boolean isJdbAlive() { return true; }
    @Override protected void sendCommandNoWait(String cmd) { commands.add(cmd); }
    @Override protected List<String> sendCommand(String cmd) { commands.add(cmd); return List.of(); }
  }

  /**
   * JdbDebugger that defers every {@code stop at} request (as an attach target would
   * for an already-loaded class) but accepts {@code stop in} method breakpoints.
   */
  static class MethodFallbackJdb extends JdbDebugger {
    final List<String> commands = new ArrayList<>();

    MethodFallbackJdb(String workingDir) { super(5005, workingDir, "jdb"); }

    @Override protected List<String> sendCommand(String cmd) {
      commands.add(cmd);
      if (cmd.startsWith("stop at ")) {
        return List.of("Deferring breakpoint " + cmd.substring("stop at ".length())
            + ". It will be set after the class is loaded.");
      }
      return List.of("Breakpoint set at " + cmd);
    }

    @Override protected void sendCommandNoWait(String cmd) {}
    @Override protected boolean isJdbAlive() { return true; }
  }

  /** JdbDebugger that separates acknowledged and no-wait commands. */
  static class AckContJdb extends JdbDebugger {
    final List<String> ackedCommands = new ArrayList<>();
    final List<String> noWaitCommands = new ArrayList<>();

    AckContJdb() { super(5005, "/tmp", "jdb"); }

    @Override protected void spawnJdb(String connector) {}
    @Override protected boolean isJdbAlive() { return true; }
    @Override protected void sendCommandNoWait(String cmd) { noWaitCommands.add(cmd); }
    @Override protected List<String> sendCommand(String cmd) { ackedCommands.add(cmd); return List.of(); }
  }

  /** JdbDebugger whose JDB process never comes up (debuggee unreachable). */
  static class UnreachableJdb extends JdbDebugger {
    UnreachableJdb() { super(5005, "/tmp", "jdb"); }

    @Override protected void spawnJdb(String connector) {}
    @Override protected boolean isJdbAlive() { return false; }
  }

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

  /** Minimal backend that tracks breakpoint set/remove calls. */
  static class TrackingBackend implements DebuggerBackend {
    final List<String> removed = new ArrayList<>();
    final List<String> setBpCalls = new ArrayList<>();

    @Override public void start(String target, List<String> args) {}
    @Override public boolean setBreakpoint(String filePath, int line) {
      setBpCalls.add(filePath + ":" + line);
      return true;
    }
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