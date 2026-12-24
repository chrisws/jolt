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

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SymbolResolverTest {

  private SymbolTable table;
  private SymbolResolver resolver;

  @BeforeEach
  void setUp() {
    table = new SymbolTable();
    resolver = new SymbolResolver(table);
  }

  private ClassSymbol makeClass(String fqn, String filePath) {
    String simpleName = fqn.substring(fqn.lastIndexOf('.') + 1);
    return new ClassSymbol(fqn, simpleName, SymbolKind.CLASS, filePath);
  }

  private MethodSymbol makeMethod(String classFqn, String name, int lineStart, int lineEnd) {
    return new MethodSymbol(classFqn + "#" + name, name, "", "void", List.of(), lineStart, lineEnd, "public");
  }

  private FieldSymbol makeField(String name, int lineStart, int lineEnd) {
    return new FieldSymbol(name, "String", lineStart, lineEnd, "private");
  }

  // ---- identifierAt ----

  @Test
  void identifierAtExtractsToken() {
    assertEquals("doWork", SymbolResolver.identifierAt("void doWork() {", 6));
  }

  @Test
  void identifierAtPastEndReturnsEmpty() {
    assertEquals("", SymbolResolver.identifierAt("abc", 10));
  }

  @Test
  void identifierAtWhitespaceReturnsEmpty() {
    assertEquals("", SymbolResolver.identifierAt("abc def", 4));
  }

  // ---- resolve ----

  @Test
  void resolveMethodInSameFile() {
    ClassSymbol cs = makeClass("com.foo.Bar", "src/Bar.java");
    cs.methods.put("doWork", makeMethod("com.foo.Bar", "doWork", 10, 20));
    table.addClass(cs);

    var target = resolver.resolve("src/Bar.java", 12, 6, "    doWork();");
    assertEquals(SymbolResolver.Kind.METHOD, target.kind());
    assertEquals("doWork", target.name());
    assertEquals(10, target.line());
    assertFalse(target.ambiguous());
  }

  @Test
  void resolveFieldInSameFile() {
    ClassSymbol cs = makeClass("com.foo.Bar", "src/Bar.java");
    cs.fields.put("count", makeField("count", 5, 5));
    table.addClass(cs);

    var target = resolver.resolve("src/Bar.java", 8, 9, "    count++;");
    assertEquals(SymbolResolver.Kind.FIELD, target.kind());
    assertEquals("count", target.name());
    assertEquals(5, target.line());
  }

  @Test
  void resolveClassBySimpleName() {
    ClassSymbol cs = makeClass("com.foo.Bar", "src/Bar.java");
    table.addClass(cs);

    var target = resolver.resolve("src/Other.java", 3, 5, "  Bar b;");
    assertEquals(SymbolResolver.Kind.CLASS, target.kind());
    assertEquals("com.foo.Bar", target.fqn());
    assertEquals("src/Bar.java", target.filePath());
  }

  @Test
  void resolveAmbiguousSimpleName() {
    table.addClass(makeClass("com.a.Bar", "src/a/Bar.java"));
    table.addClass(makeClass("com.b.Bar", "src/b/Bar.java"));

    var target = resolver.resolve("src/x.java", 1, 2, "Bar");
    assertEquals(SymbolResolver.Kind.CLASS, target.kind());
    assertTrue(target.ambiguous());
    assertEquals(2, target.candidates().size());
  }

  @Test
  void resolveFallsBackToEnclosingMethod() {
    ClassSymbol cs = makeClass("com.foo.Bar", "src/Bar.java");
    cs.methods.put("run", makeMethod("com.foo.Bar", "run", 10, 30));
    table.addClass(cs);

    var target = resolver.resolve("src/Bar.java", 15, 9, "    mystery();");
    assertEquals(SymbolResolver.Kind.METHOD, target.kind());
    assertEquals("run", target.name());
    assertEquals(10, target.line());
  }

  @Test
  void resolvePrefersInnermostEnclosingMethod() {
    ClassSymbol cs = makeClass("com.foo.Bar", "src/Bar.java");
    cs.methods.put("outer", makeMethod("com.foo.Bar", "outer", 10, 50));
    cs.methods.put("inner", makeMethod("com.foo.Bar", "inner", 20, 30));
    table.addClass(cs);

    var target = resolver.resolve("src/Bar.java", 25, 9, "    mystery();");
    assertEquals("inner", target.name());
  }

  @Test
  void resolveReturnsNoneWhenNothingMatches() {
    var target = resolver.resolve("src/Empty.java", 1, 2, "zzz");
    assertEquals(SymbolResolver.Kind.NONE, target.kind());
    assertEquals("zzz", target.name());
  }

  @Test
  void resolveIgnoresMethodInOtherFile() {
    ClassSymbol cs = makeClass("com.foo.Bar", "src/Bar.java");
    cs.methods.put("doWork", makeMethod("com.foo.Bar", "doWork", 10, 20));
    table.addClass(cs);

    var target = resolver.resolve("src/Other.java", 5, 4, "  doWork();");
    assertEquals(SymbolResolver.Kind.NONE, target.kind());
  }

  // ---- enclosingMethod / methodsInFile ----

  @Test
  void enclosingMethodEmptyOutsideBody() {
    ClassSymbol cs = makeClass("com.foo.Bar", "src/Bar.java");
    cs.methods.put("run", makeMethod("com.foo.Bar", "run", 10, 20));
    table.addClass(cs);

    assertTrue(resolver.enclosingMethod("src/Bar.java", 5).isEmpty());
    assertTrue(resolver.enclosingMethod("src/Bar.java", 25).isEmpty());
  }

  @Test
  void methodsInFileCountsMethods() {
    ClassSymbol cs = makeClass("com.foo.Bar", "src/Bar.java");
    cs.methods.put("a", makeMethod("com.foo.Bar", "a", 5, 6));
    cs.methods.put("b", makeMethod("com.foo.Bar", "b", 8, 9));
    table.addClass(cs);

    assertEquals(2, resolver.methodsInFile("src/Bar.java").size());
    assertEquals(0, resolver.methodsInFile("src/None.java").size());
  }
}