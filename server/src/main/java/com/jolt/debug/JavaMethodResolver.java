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

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Set;

/**
 * Resolves a source line to the enclosing method's binary name, so JDB can set a
 * method-level breakpoint ({@code stop in Class.method}) when a line-level
 * breakpoint ({@code stop at File.java:N}) is deferred.
 *
 * <p>JDB only resolves {@code stop at} against classes as they are loaded; for an
 * attach target the class is usually already loaded, so the request defers forever
 * and never fires. A {@code stop in} request resolves against already-loaded classes
 * and fires reliably (at method entry). This resolver maps a line back to the method
 * that contains it by a lightweight lexical scan of the source file.
 *
 * <p>The scan strips comments and string/char literals, tracks brace depth with a
 * stack of blocks, and classifies each {@code&#123;} by the declaration text that
 * precedes it (class / method / other). At the target line the innermost method
 * block and the enclosing class names are combined into a JDB-ready binary name.
 */
public final class JavaMethodResolver {

  /** Keywords that introduce a control-flow block, never a method. */
  private static final Set<String> CONTROL_KEYWORDS = Set.of(
      "if", "while", "for", "switch", "catch", "synchronized", "do", "else", "try", "finally");

  private enum BlockKind { CLASS, METHOD, OTHER }

  private static final class Block {
    final BlockKind kind;
    final String name;

    Block(BlockKind kind, String name) {
      this.kind = kind;
      this.name = name;
    }
  }

  private JavaMethodResolver() {}

  /**
   * Resolve the method containing {@code line} in {@code sourceFile}.
   *
   * @return a JDB binary name of the form {@code BinaryClass.method}, or {@code null}
   *         if the line cannot be mapped to a method (no enclosing method, unreadable
   *         file, or line out of range).
   */
  public static String resolveMethod(File sourceFile, int line) {
    if (sourceFile == null || !sourceFile.isFile()) {
      return null;
    }
    try {
      return new JavaMethodResolver().parse(sourceFile, line);
    } catch (IOException e) {
      return null;
    }
  }

  private String parse(File sourceFile, int targetLine) throws IOException {
    List<String> lines = Files.readAllLines(sourceFile.toPath());

    StringBuilder decl = new StringBuilder();
    Deque<Block> stack = new ArrayDeque<>();
    List<String> classNames = new ArrayList<>();
    String packageName = "";
    String resultMethod = null;
    String resultClass = null;

    boolean inLineComment = false;
    boolean inBlockComment = false;
    boolean inString = false;
    boolean inChar = false;
    boolean escaped = false;
    int line = 1;

    for (String text : lines) {
      for (int j = 0; j < text.length(); j++) {
        char c = text.charAt(j);

        if (escaped) {
          escaped = false;
          continue;
        }
        if (inLineComment) {
          continue;
        }
        if (inBlockComment) {
          if (c == '*' && j + 1 < text.length() && text.charAt(j + 1) == '/') {
            inBlockComment = false;
            j++;
          }
          continue;
        }
        if (inString) {
          if (c == '\\') {
            escaped = true;
          } else if (c == '"') {
            inString = false;
          }
          continue;
        }
        if (inChar) {
          if (c == '\\') {
            escaped = true;
          } else if (c == '\'') {
            inChar = false;
          }
          continue;
        }

        // Normal code.
        if (c == '/' && j + 1 < text.length() && text.charAt(j + 1) == '/') {
          inLineComment = true;
          j++;
          continue;
        }
        if (c == '/' && j + 1 < text.length() && text.charAt(j + 1) == '*') {
          inBlockComment = true;
          j++;
          continue;
        }
        if (c == '"') {
          inString = true;
          continue;
        }
        if (c == '\'') {
          inChar = true;
          continue;
        }
        if (c == '{') {
          String[] holder = new String[1];
          BlockKind kind = classify(decl.toString(), holder);
          stack.push(new Block(kind, holder[0]));
          if (kind == BlockKind.CLASS) {
            classNames.add(holder[0]);
          }
          decl.setLength(0);
          continue;
        }
        if (c == '}') {
          if (!stack.isEmpty()) {
            Block b = stack.pop();
            if (b.kind == BlockKind.CLASS && !classNames.isEmpty()) {
              classNames.remove(classNames.size() - 1);
            }
          }
          decl.setLength(0);
          continue;
        }
        if (c == ';') {
          String d = decl.toString().trim();
          if (d.startsWith("package")) {
            packageName = extractPackage(d);
          }
          decl.setLength(0);
          continue;
        }
        decl.append(c);
      }

      inLineComment = false; // line comments do not span lines

      if (line == targetLine) {
        resultMethod = innermostMethod(stack);
        resultClass = classFqn(packageName, classNames);
      }
      line++;
    }

    if (resultMethod == null || resultClass == null) {
      return null;
    }
    return resultClass + "." + resultMethod;
  }

  /** Classify the declaration text preceding a {@code&#123;}, storing the name in holder[0]. */
  static BlockKind classify(String decl, String[] holder) {
    String d = decl.trim();
    if (d.isEmpty()) {
      return BlockKind.OTHER;
    }

    String kw = firstKeyword(d, "class", "interface", "enum", "record");
    if (kw != null) {
      holder[0] = identifierAfter(d, kw);
      return BlockKind.CLASS;
    }

    int paren = methodParenIndex(d);
    if (paren > 0) {
      String before = d.substring(0, paren).trim();
      String[] toks = before.split("\\s+");
      String cand = stripLeadingIdentifier(toks[toks.length - 1]);
      if (!cand.isEmpty() && !CONTROL_KEYWORDS.contains(cand) && !containsWord(d, "new")) {
        holder[0] = cand;
        return BlockKind.METHOD;
      }
    }
    return BlockKind.OTHER;
  }

  /**
   * Index of the opening paren of the method parameter list, or -1 if there is none.
   * The parameter list is the parenthesised group whose closing {@code )} is followed
   * only by whitespace or a {@code throws} clause. Skipping parenthesised annotation
   * arguments (e.g. {@code @GetMapping("/x")}) that precede the method name is what
   * lets annotated methods resolve, which a naive first-paren search misses.
   */
  static int methodParenIndex(String d) {
    for (int i = 0; i < d.length(); i++) {
      if (d.charAt(i) != '(') {
        continue;
      }
      int depth = 1;
      int j = i + 1;
      while (j < d.length() && depth > 0) {
        char c = d.charAt(j);
        if (c == '(') {
          depth++;
        } else if (c == ')') {
          depth--;
        }
        j++;
      }
      if (depth != 0) {
        continue;
      }
      String after = d.substring(j).trim();
      if (after.isEmpty() || wordIndex(after, "throws") == 0) {
        return i;
      }
    }
    return -1;
  }

  /** The innermost METHOD block name on the stack, or null. */
  static String innermostMethod(Deque<Block> stack) {
    for (Block b : stack) {
      if (b.kind == BlockKind.METHOD) {
        return b.name;
      }
    }
    return null;
  }

  /** Build the binary class name from package + nested class names, or null. */
  static String classFqn(String pkg, List<String> classNames) {
    if (classNames.isEmpty()) {
      return null;
    }
    String joined = String.join("$", classNames);
    return pkg.isEmpty() ? joined : pkg + "." + joined;
  }

  static String extractPackage(String d) {
    String rest = d.substring("package".length()).trim();
    String tok = rest.split("\\s+")[0];
    return tok;
  }

  /** First of the given keywords that appears as a whole word, or null. */
  static String firstKeyword(String d, String... kws) {
    for (String kw : kws) {
      if (wordIndex(d, kw) >= 0) {
        return kw;
      }
    }
    return null;
  }

  /** The identifier token immediately following a keyword. */
  static String identifierAfter(String d, String kw) {
    int idx = wordIndex(d, kw);
    if (idx < 0) {
      return null;
    }
    String rest = d.substring(idx + kw.length()).trim();
    String tok = rest.split("\\s+")[0];
    int lt = tok.indexOf('<');
    if (lt >= 0) {
      tok = tok.substring(0, lt);
    }
    return stripLeadingIdentifier(tok);
  }

  static boolean containsWord(String s, String word) {
    return wordIndex(s, word) >= 0;
  }

  /** Index of a whole-word occurrence, or -1. */
  static int wordIndex(String s, String word) {
    int i = 0;
    while (i < s.length()) {
      int idx = s.indexOf(word, i);
      if (idx < 0) {
        return -1;
      }
      boolean leftOk = idx == 0 || !Character.isJavaIdentifierPart(s.charAt(idx - 1));
      int end = idx + word.length();
      boolean rightOk = end >= s.length() || !Character.isJavaIdentifierPart(s.charAt(end));
      if (leftOk && rightOk) {
        return idx;
      }
      i = idx + 1;
    }
    return -1;
  }

  /** The leading run of Java identifier characters. */
  static String stripLeadingIdentifier(String s) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (Character.isJavaIdentifierPart(c)) {
        sb.append(c);
      } else {
        break;
      }
    }
    return sb.toString();
  }
}