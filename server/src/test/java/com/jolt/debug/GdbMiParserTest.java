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

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GdbMiParserTest {

  // ─── Field extraction ─────────────────────────────────────────

  @Test void extractFieldQuoted() {
    assertEquals("42", GdbMiParser.extractField("^done,value=\"42\"", "value"));
    assertNull(GdbMiParser.extractField("^done,value=\"42\"", "missing"));
  }

  @Test void parseIntFieldQuotedAndBare() {
    assertEquals(10, GdbMiParser.parseIntField("line=\"10\"", "line"));
    assertEquals(7, GdbMiParser.parseIntField("line=7", "line"));
    assertEquals(0, GdbMiParser.parseIntField("line=abc", "line"));
  }

  // ─── Stopped event ────────────────────────────────────────────

  @Test void parseStoppedEvent() {
    var info = GdbMiParser.parseStoppedEvent(
        "*stopped,reason=\"breakpoint-hit\",frame={addr=\"0x1\",func=\"main\","
            + "args=[],file=\"/src/main.c\",line=\"12\"}");
    assertEquals("breakpoint-hit", info.reason());
    assertEquals("/src/main.c", info.file());
    assertEquals(12, info.line());
  }

  // ─── Variable list ────────────────────────────────────────────

  @Test void parseVariableList() {
    List<VariableInfo> vars = GdbMiParser.parseVariableList(
        "^done,variables=[{name=\"i\",type=\"int\",value=\"5\"},"
            + "{name=\"p\",type=\"char*\",value=\"0x0\"}]", 0);
    assertEquals(2, vars.size());
    assertEquals("i", vars.get(0).name());
    assertEquals("int", vars.get(0).type());
    assertEquals("5", vars.get(0).value());
    assertEquals(0, vars.get(0).frameIndex());
  }

  // ─── Stack frames ─────────────────────────────────────────────

  @Test void parseStackFramesSplitsCppFunction() {
    List<StackFrame> frames = GdbMiParser.parseStackFrames(
        "^done,stack=[frame={level=\"0\",addr=\"0x1\",func=\"Foo::bar\",args=[],"
            + "file=\"/src/foo.cpp\",line=\"20\"}]");
    assertEquals(1, frames.size());
    assertEquals(0, frames.get(0).index());
    assertEquals("Foo", frames.get(0).className());
    assertEquals("bar", frames.get(0).methodName());
    assertEquals("/src/foo.cpp", frames.get(0).filePath());
    assertEquals(20, frames.get(0).lineNumber());
  }

  @Test void parseStackFramesPlainFunction() {
    List<StackFrame> frames = GdbMiParser.parseStackFrames(
        "^done,stack=[frame={level=\"0\",addr=\"0x1\",func=\"main\",args=[]}]");
    assertEquals(1, frames.size());
    assertEquals("main", frames.get(0).className());
    assertEquals("main", frames.get(0).methodName());
    assertEquals(0, frames.get(0).lineNumber());
  }

  @Test void parseStackFramesEmpty() {
    assertTrue(GdbMiParser.parseStackFrames("^done,stack=[]").isEmpty());
    assertTrue(GdbMiParser.parseStackFrames("^done").isEmpty());
  }

  // ─── Value + function split ───────────────────────────────────

  @Test void extractValue() {
    assertEquals("42", GdbMiParser.extractValue("^done,value=\"42\""));
    assertNull(GdbMiParser.extractValue("^done"));
  }

  @Test void splitFunction() {
    assertArrayEquals(new String[]{"Foo", "bar"}, GdbMiParser.splitFunction("Foo::bar"));
    assertArrayEquals(new String[]{"main", "main"}, GdbMiParser.splitFunction("main"));
    assertArrayEquals(new String[]{"?", "?"}, GdbMiParser.splitFunction(null));
  }
}