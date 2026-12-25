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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GdbDebuggerTest {

  // ─── Step command mapping ─────────────────────────────────────

  @Test void stepOverSendsExecNext() throws Exception {
    var gdb = new RecordingGdb();
    gdb.stepOver();
    assertTrue(gdb.commands.contains("-exec-next"));
  }

  @Test void stepIntoSendsExecStep() throws Exception {
    var gdb = new RecordingGdb();
    gdb.stepInto();
    assertTrue(gdb.commands.contains("-exec-step"));
  }

  @Test void stepOutSendsExecFinish() throws Exception {
    var gdb = new RecordingGdb();
    gdb.stepOut();
    assertTrue(gdb.commands.contains("-exec-finish"));
  }

  // ─── Remote attach ────────────────────────────────────────────

  @Test void attachRemoteSendsTargetSelect() throws Exception {
    var gdb = new RecordingGdb();
    gdb.canned.put("-target-select remote 10.0.0.5:5005",
        List.of("^done,connected=\"10.0.0.5:5005\""));
    gdb.attachRemote("10.0.0.5", 5005);
    assertTrue(gdb.commands.contains("-target-select remote 10.0.0.5:5005"));
    assertEquals("running", gdb.status());
  }

  @Test void attachRemoteThrowsOnError() {
    var gdb = new RecordingGdb();
    gdb.canned.put("-target-select remote bad:1",
        List.of("^error,msg=\"Connection refused\""));
    assertThrows(RuntimeException.class, () -> gdb.attachRemote("bad", 1));
  }

  // ─── Frames ───────────────────────────────────────────────────

  @Test void framesParsesStackList() throws Exception {
    var gdb = new RecordingGdb();
    gdb.canned.put("-stack-list-frames", List.of(
        "^done,stack=[frame={level=\"0\",addr=\"0x1\",func=\"main\",args=[],"
            + "file=\"/src/main.c\",line=\"10\"},"
            + "frame={level=\"1\",addr=\"0x2\",func=\"Foo::bar\",args=[],"
            + "file=\"/src/foo.cpp\",line=\"20\"}]"));
    List<StackFrame> frames = gdb.frames();
    assertEquals(2, frames.size());
    assertEquals("main", frames.get(0).methodName());
    assertEquals("/src/main.c", frames.get(0).filePath());
    assertEquals(10, frames.get(0).lineNumber());
    assertEquals("Foo", frames.get(1).className());
    assertEquals("bar", frames.get(1).methodName());
  }

  // ─── Evaluate ─────────────────────────────────────────────────

  @Test void evaluateExtractsValue() throws Exception {
    var gdb = new RecordingGdb();
    gdb.canned.put("-data-evaluate-expression x", List.of("^done,value=\"42\""));
    assertEquals("42", gdb.evaluate("x"));
  }

  // ─── Variables ────────────────────────────────────────────────

  @Test void variablesSelectFrameThenList() throws Exception {
    var gdb = new RecordingGdb();
    gdb.canned.put("-stack-list-variables",
        List.of("^done,variables=[{name=\"i\",type=\"int\",value=\"5\"}]"));
    List<VariableInfo> vars = gdb.getVariables(0);
    assertTrue(gdb.commands.contains("-stack-select-frame 0"));
    assertEquals(1, vars.size());
    assertEquals("i", vars.get(0).name());
    assertEquals("5", vars.get(0).value());
  }

  // ─── Test double ──────────────────────────────────────────────

  /** GdbDebugger that records commands and returns canned responses (no real I/O). */
  static class RecordingGdb extends GdbDebugger {
    final List<String> commands = new ArrayList<>();
    final Map<String, List<String>> canned = new HashMap<>();

    RecordingGdb() { super("gdb", "/tmp"); }

    @Override protected void launchGdb() {}

    @Override protected List<String> sendCommand(String cmd) {
      commands.add(cmd);
      return canned.getOrDefault(cmd, List.of());
    }
  }
}