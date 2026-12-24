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

import com.jolt.model.ClassSymbol;
import com.jolt.model.FieldSymbol;
import com.jolt.model.MethodSymbol;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Resolves a cursor position (file, line, column) to a navigation target using
 * the {@link SymbolTable}. This backs Ctrl+Click go-to-definition and the
 * right-click navigation menu.
 *
 * <p>Resolution order for {@link #resolve}: a method declared in the same file,
 * then a field in the same file, then a class/interface/enum by simple name,
 * then the enclosing method, and finally {@link Kind#NONE}.</p>
 */
public class SymbolResolver {

  /** What kind of symbol a {@link NavTarget} points at. */
  public enum Kind { METHOD, FIELD, CLASS, NONE }

  /**
   * A resolved navigation target.
   *
   * @param kind       what the target is
   * @param fqn        fully-qualified name ("" when unresolved/ambiguous)
   * @param name       simple name as seen at the cursor
   * @param filePath   relative path of the declaration ("" when unresolved)
   * @param line       1-based declaration line (-1 when unresolved)
   * @param ambiguous  true when a simple name matched multiple classes
   * @param candidates FQNs when {@code ambiguous} is true, else empty
   */
  public record NavTarget(
      Kind kind,
      String fqn,
      String name,
      String filePath,
      int line,
      boolean ambiguous,
      List<String> candidates
  ) {
    /** An unresolved target carrying only the raw name seen at the cursor. */
    public static NavTarget none(String name) {
      return new NavTarget(Kind.NONE, "", name, "", -1, false, List.of());
    }
  }

  private final SymbolTable table;

  public SymbolResolver(SymbolTable table) {
    this.table = table;
  }

  /**
   * Resolve the symbol under the cursor.
   *
   * @param filePath relative path of the file being viewed
   * @param line     1-based cursor line
   * @param column   1-based cursor column
   * @param lineText the full text of {@code line}
   */
  public NavTarget resolve(String filePath, int line, int column, String lineText) {
    String identifier = identifierAt(lineText, column);
    if (identifier.isEmpty()) {
      return NavTarget.none("");
    }

    // 1. Method declared in the same file.
    for (ClassSymbol cs : table.findClassesInFile(filePath)) {
      MethodSymbol ms = cs.methods.get(identifier);
      if (ms != null) {
        return new NavTarget(Kind.METHOD, ms.fqn(), identifier, cs.filePath, ms.lineStart(), false, List.of());
      }
    }

    // 2. Field declared in the same file.
    for (ClassSymbol cs : table.findClassesInFile(filePath)) {
      FieldSymbol fs = cs.fields.get(identifier);
      if (fs != null) {
        return new NavTarget(Kind.FIELD, cs.fqn + "#" + identifier, identifier, cs.filePath, fs.lineStart(), false, List.of());
      }
    }

    // 3. Class / interface / enum by simple name.
    List<String> fqns = table.findBySimpleName(identifier);
    if (fqns.size() == 1) {
      ClassSymbol cs = table.findDefinition(fqns.get(0)).orElse(null);
      if (cs != null) {
        return new NavTarget(Kind.CLASS, cs.fqn, identifier, cs.filePath, cs.lineStart, false, List.of());
      }
    } else if (fqns.size() > 1) {
      return new NavTarget(Kind.CLASS, "", identifier, "", -1, true, fqns);
    }

    // 4. Fall back to the enclosing method.
    Optional<NavTarget> enclosing = enclosingMethod(filePath, line);
    if (enclosing.isPresent()) {
      return enclosing.get();
    }

    // 5. Nothing resolved.
    return NavTarget.none(identifier);
  }

  /** The innermost method in {@code filePath} whose body contains {@code line}. */
  public Optional<NavTarget> enclosingMethod(String filePath, int line) {
    NavTarget best = null;
    for (ClassSymbol cs : table.findClassesInFile(filePath)) {
      for (MethodSymbol ms : cs.methods.values()) {
        if (ms.lineStart() <= line && line <= ms.lineEnd()) {
          NavTarget candidate = new NavTarget(Kind.METHOD, ms.fqn(), ms.name(), cs.filePath, ms.lineStart(), false, List.of());
          if (best == null || ms.lineStart() > best.line()) {
            best = candidate;
          }
        }
      }
    }
    return Optional.ofNullable(best);
  }

  /** Every method declared in {@code filePath}, in declaration order. */
  public List<NavTarget> methodsInFile(String filePath) {
    List<NavTarget> out = new ArrayList<>();
    for (ClassSymbol cs : table.findClassesInFile(filePath)) {
      for (MethodSymbol ms : cs.methods.values()) {
        out.add(new NavTarget(Kind.METHOD, ms.fqn(), ms.name(), cs.filePath, ms.lineStart(), false, List.of()));
      }
    }
    return out;
  }

  /**
   * Extract the identifier token at a 1-based column, expanding to the full
   * token boundaries. Returns "" when the column is past the end of the line or
   * lands on whitespace / a non-identifier character.
   */
  static String identifierAt(String lineText, int column) {
    if (lineText == null || lineText.isEmpty()) {
      return "";
    }
    int idx = column - 1;
    if (idx < 0 || idx >= lineText.length()) {
      return "";
    }
    if (!isIdentifierChar(lineText.charAt(idx))) {
      return "";
    }
    int start = idx;
    while (start > 0 && isIdentifierChar(lineText.charAt(start - 1))) {
      start--;
    }
    int end = idx;
    while (end < lineText.length() - 1 && isIdentifierChar(lineText.charAt(end + 1))) {
      end++;
    }
    return lineText.substring(start, end + 1);
  }

  private static boolean isIdentifierChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == '$';
  }
}