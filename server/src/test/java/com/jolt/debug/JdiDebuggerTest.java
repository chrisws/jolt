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

import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.ThreadReference;
import java.lang.reflect.Proxy;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure-logic tests for {@link JdiDebugger} static helpers (no live VM required). */
class JdiDebuggerTest {

  @Test void socketConnectorBuildsJdiString() {
    assertEquals("com.sun.jdi.SocketAttach:hostname=localhost,port=5005",
        JdiDebugger.socketConnector("localhost", 5005));
    assertEquals("com.sun.jdi.SocketAttach:hostname=10.0.0.2,port=9000",
        JdiDebugger.socketConnector("10.0.0.2", 9000));
  }

  @Test void sourceBasenameExtractsFileName() {
    assertEquals("Foo.java", JdiDebugger.sourceBasename("/a/b/c/Foo.java"));
    assertEquals("Foo.java", JdiDebugger.sourceBasename("Foo.java"));
    assertEquals("Foo.java", JdiDebugger.sourceBasename("a\\b\\c\\Foo.java"));
  }

  @Test void sourceBasenameHandlesNull() {
    assertEquals(null, JdiDebugger.sourceBasename(null));
  }

  @Test void matchesSourceComparesBasename() {
    assertTrue(JdiDebugger.matchesSource("/x/y/Foo.java", "/a/b/Foo.java"));
    assertTrue(JdiDebugger.matchesSource("Foo.java", "Foo.java"));
    assertFalse(JdiDebugger.matchesSource("Foo.java", "Bar.java"));
    assertFalse(JdiDebugger.matchesSource(null, "Foo.java"));
    assertFalse(JdiDebugger.matchesSource("Foo.java", null));
  }

  @Test void framesOfReturnsEmptyForNullThread() {
    assertTrue(JdiDebugger.framesOf(null).isEmpty());
  }

  /** A thread resumed since the last stop event must not blow up the inspect request. */
  @Test void framesOfToleratesNonSuspendedThread() {
    ThreadReference thread = stub(ThreadReference.class, "frames", null,
        new IncompatibleThreadStateException("thread not suspended"));
    assertTrue(JdiDebugger.framesOf(thread).isEmpty());
  }

  @Test void framesOfReturnsThreadFrames() {
    com.sun.jdi.StackFrame frame = stub(com.sun.jdi.StackFrame.class, "location", null, null);
    ThreadReference thread = stub(ThreadReference.class, "frames", List.of(frame), null);
    assertEquals(1, JdiDebugger.framesOf(thread).size());
  }

  /** Proxy answering a single method with a fixed result or a thrown exception. */
  @SuppressWarnings("unchecked")
  private static <T> T stub(Class<T> iface, String method, Object result, Throwable boom) {
    return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface},
        (proxy, m, args) -> {
          if (!m.getName().equals(method)) {
            throw new UnsupportedOperationException(m.getName());
          }
          if (boom != null) {
            throw boom;
          }
          return result;
        });
  }
}