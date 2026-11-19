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

package com.jolt.nav;

import com.jolt.model.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Tests the call hierarchy data flow: CallGraph + SymbolTable integration. */
class CallHierarchyTest {

  private CallGraph graph;
  private SymbolTable table;

  @BeforeEach
  void setUp() {
    graph = new CallGraph();
    table = new SymbolTable();

    // Set up a class with methods
    ClassSymbol cls = new ClassSymbol("com.foo.Bar", "Bar", SymbolKind.CLASS, "src/Bar.java");
    cls.lineStart = 10;
    cls.lineEnd = 50;

    MethodSymbol m1 = new MethodSymbol("com.foo.Bar#doWork", "doWork",
        "public void doWork()", "void", List.of(), 15, 30, "public");
    MethodSymbol m2 = new MethodSymbol("com.foo.Bar#helper", "helper",
        "private void helper()", "void", List.of(), 32, 48, "private");

    cls.methods.put("doWork", m1);
    cls.methods.put("helper", m2);
    table.addClass(cls);

    // Second class (caller)
    ClassSymbol caller = new ClassSymbol("com.foo.Baz", "Baz", SymbolKind.CLASS, "src/Baz.java");
    caller.lineStart = 5;
    caller.lineEnd = 25;

    MethodSymbol cm1 = new MethodSymbol("com.foo.Baz#run", "run",
        "public void run()", "void", List.of(), 8, 20, "public");
    caller.methods.put("run", cm1);
    table.addClass(caller);

    // Call edges: Baz#run calls Bar#doWork, Bar#doWork calls Bar#helper
    graph.addEdge(new CallEdge("com.foo.Baz#run", "doWork", "com.foo.Bar", 12));
    graph.addEdge(new CallEdge("com.foo.Bar#doWork", "helper", "", 18));
  }

  @Test
  void callersOfMethodAreResolved() {
    Set<String> callers = graph.getCallers("doWork");
    assertEquals(1, callers.size());
    assertTrue(callers.contains("com.foo.Baz#run"));

    // Resolve caller to file/line via SymbolTable
    var clsOpt = table.findDefinition("com.foo.Baz");
    assertTrue(clsOpt.isPresent());
    ClassSymbol cls = clsOpt.get();
    MethodSymbol ms = cls.methods.get("run");
    assertNotNull(ms);
    assertEquals("src/Baz.java", cls.filePath);
    assertEquals(8, ms.lineStart());
    assertEquals(20, ms.lineEnd());
  }

  @Test
  void calleesOfMethodAreResolved() {
    List<CallEdge> callees = graph.getCallees("com.foo.Bar#doWork");
    assertEquals(1, callees.size());
    assertEquals("helper", callees.get(0).calleeName());

    // Resolve callee: no receiver, so we can't get full FQN from edge alone.
    // But we know it's in the same class: com.foo.Bar#helper
    String resolvedFqn = "com.foo.Bar#helper";
    var clsOpt = table.findDefinition("com.foo.Bar");
    assertTrue(clsOpt.isPresent());
    MethodSymbol ms = clsOpt.get().methods.get("helper");
    assertNotNull(ms);
    assertEquals(32, ms.lineStart());
    assertEquals(48, ms.lineEnd());
  }

  @Test
  void calleeWithReceiverResolvesToFullFqn() {
    // Edge with receiver can be resolved: receiver + "#" + name
    CallEdge edge = new CallEdge("com.foo.Baz#run", "doWork", "com.foo.Bar", 12);
    String resolvedFqn = edge.calleeReceiver() + "#" + edge.calleeName();
    assertEquals("com.foo.Bar#doWork", resolvedFqn);

    var clsOpt = table.findDefinition("com.foo.Bar");
    assertTrue(clsOpt.isPresent());
    MethodSymbol ms = clsOpt.get().methods.get("doWork");
    assertNotNull(ms);
    assertEquals("src/Bar.java", clsOpt.get().filePath);
  }

  @Test
  void unknownMethodReturnsEmptyInfo() {
    var opt = table.findDefinition("com.unknown.Missing");
    assertTrue(opt.isEmpty());

    // No callers for unknown method
    Set<String> callers = graph.getCallers("nonexistent");
    assertTrue(callers.isEmpty());

    // No callees for unknown method
    List<CallEdge> callees = graph.getCallees("com.unknown.Missing#gone");
    assertTrue(callees.isEmpty());
  }

  @Test
  void traversalFromCallerReachesCallees() {
    List<CallEdge> edges = graph.traverse("com.foo.Baz#run", 3);
    // Should find: Baz#run → Bar#doWork, and Bar#doWork → Bar#helper
    assertTrue(edges.size() >= 2);

    boolean hasDoWork = edges.stream().anyMatch(e -> e.calleeName().equals("doWork"));
    boolean hasHelper = edges.stream().anyMatch(e -> e.calleeName().equals("helper"));
    assertTrue(hasDoWork);
    assertTrue(hasHelper);
  }

  @Test
  void methodFqnParsing() {
    // Simulate the FQN split logic used in resolveMethodInfo
    String fqn = "com.foo.Bar#doWork";
    int hashIdx = fqn.lastIndexOf('#');
    String classFqn = fqn.substring(0, hashIdx);
    String methodName = fqn.substring(hashIdx + 1);

    assertEquals("com.foo.Bar", classFqn);
    assertEquals("doWork", methodName);

    var clsOpt = table.findDefinition(classFqn);
    assertTrue(clsOpt.isPresent());
    assertNotNull(clsOpt.get().methods.get(methodName));
  }

  @Test
  void classOnlyFqnResolvesToClassLevel() {
    // When no # is present, we resolve to class level
    String fqn = "com.foo.Bar";
    var clsOpt = table.findDefinition(fqn);
    assertTrue(clsOpt.isPresent());
    assertEquals(10, clsOpt.get().lineStart);
    assertEquals(50, clsOpt.get().lineEnd);
  }
}
