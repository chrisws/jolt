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

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class JavaMethodResolverTest {

  private static File write(String content) throws Exception {
    Path p = Files.createTempFile("resolver", ".java");
    Files.writeString(p, content);
    return p.toFile();
  }

  @Test void resolvesMethodInSimpleClass() throws Exception {
    File f = write(
        "public class Foo {\n"
        + "  void bar() {\n"
        + "    int x = 1;\n"
        + "  }\n"
        + "}\n");
    assertEquals("Foo.bar", JavaMethodResolver.resolveMethod(f, 3));
  }

  @Test void resolvesWithPackagePrefix() throws Exception {
    File f = write(
        "package com.example;\n"
        + "public class Foo {\n"
        + "  void bar() {\n"
        + "    int x = 1;\n"
        + "  }\n"
        + "}\n");
    assertEquals("com.example.Foo.bar", JavaMethodResolver.resolveMethod(f, 4));
  }

  @Test void resolvesNestedClassWithDollar() throws Exception {
    File f = write(
        "public class Outer {\n"
        + "  static class Inner {\n"
        + "    void go() {\n"
        + "      int x = 1;\n"
        + "    }\n"
        + "  }\n"
        + "}\n");
    assertEquals("Outer$Inner.go", JavaMethodResolver.resolveMethod(f, 4));
  }

  @Test void controlBlockNotTreatedAsMethod() throws Exception {
    File f = write(
        "public class Foo {\n"
        + "  void bar() {\n"
        + "    if (true) {\n"
        + "      int x = 1;\n"
        + "    }\n"
        + "  }\n"
        + "}\n");
    assertEquals("Foo.bar", JavaMethodResolver.resolveMethod(f, 4));
  }

  @Test void lambdaBlockNotTreatedAsMethod() throws Exception {
    File f = write(
        "public class Foo {\n"
        + "  void bar() {\n"
        + "    Runnable r = () -> {\n"
        + "      int x = 1;\n"
        + "    };\n"
        + "  }\n"
        + "}\n");
    assertEquals("Foo.bar", JavaMethodResolver.resolveMethod(f, 4));
  }

  @Test void anonymousClassNotTreatedAsMethod() throws Exception {
    File f = write(
        "public class Foo {\n"
        + "  void bar() {\n"
        + "    Runnable r = new Runnable() {\n"
        + "      int x = 1;\n"
        + "    };\n"
        + "  }\n"
        + "}\n");
    assertEquals("Foo.bar", JavaMethodResolver.resolveMethod(f, 4));
  }

  @Test void ignoresCommentsAndStringLiterals() throws Exception {
    File f = write(
        "public class Foo {\n"
        + "  void bar() {\n"
        + "    // int fake = 1;\n"
        + "    String s = \"} {\";\n"
        + "    int x = 1;\n"
        + "  }\n"
        + "}\n");
    assertEquals("Foo.bar", JavaMethodResolver.resolveMethod(f, 5));
  }

  @Test void resolvesStaticMethod() throws Exception {
    File f = write(
        "public class Foo {\n"
        + "  static int compute(int[] data) {\n"
        + "    int sum = 0;\n"
        + "    return sum;\n"
        + "  }\n"
        + "}\n");
    assertEquals("Foo.compute", JavaMethodResolver.resolveMethod(f, 3));
  }

  @Test void returnsNullForLineOutsideAnyMethod() throws Exception {
    File f = write(
        "public class Foo {\n"
        + "  int x = 1;\n"
        + "}\n");
    assertNull(JavaMethodResolver.resolveMethod(f, 2));
  }

  @Test void returnsNullForMissingFile() {
    assertNull(JavaMethodResolver.resolveMethod(new File("/no/such/File.java"), 1));
  }

  @Test void returnsNullForLineOutOfRange() throws Exception {
    File f = write(
        "public class Foo {\n"
        + "  void bar() {\n"
        + "    int x = 1;\n"
        + "  }\n"
        + "}\n");
    assertNull(JavaMethodResolver.resolveMethod(f, 999));
  }

  @Test void resolvesMethodWithAnnotationArgument() throws Exception {
    File f = write(
        "public class Foo {\n"
        + "  @GetMapping(\"/x\")\n"
        + "  public void bar() {\n"
        + "    int x = 1;\n"
        + "  }\n"
        + "}\n");
    assertEquals("Foo.bar", JavaMethodResolver.resolveMethod(f, 4));
  }

  @Test void resolvesMethodWithThrowsClause() throws Exception {
    File f = write(
        "public class Foo {\n"
        + "  public void bar() throws IOException {\n"
        + "    int x = 1;\n"
        + "  }\n"
        + "}\n");
    assertEquals("Foo.bar", JavaMethodResolver.resolveMethod(f, 3));
  }

  @Test void resolvesMethodWithAnnotationArgumentAndThrows() throws Exception {
    File f = write(
        "public class Foo {\n"
        + "  @Anno(x = 1)\n"
        + "  public void bar(@B(y = 2) String s) throws IOException {\n"
        + "    int x = 1;\n"
        + "  }\n"
        + "}\n");
    assertEquals("Foo.bar", JavaMethodResolver.resolveMethod(f, 4));
  }
}