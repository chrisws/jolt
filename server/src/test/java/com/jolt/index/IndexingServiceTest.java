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

package com.jolt.index;

import com.jolt.model.ClassSymbol;
import com.jolt.model.MethodSymbol;
import com.jolt.nav.SymbolResolver;
import com.jolt.nav.SymbolTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression test for right-click navigation on Java files.
 *
 * <p>The client sends project-relative paths (from {@code /api/file/tree}), so the
 * symbol table must be keyed by relative paths. {@link IndexingService} normalizes
 * each parsed {@link ClassSymbol#filePath} to {@code homeDir.relativize(file)}. If
 * that normalization regresses to absolute paths, {@code findClassesInFile(relative)}
 * returns nothing and navigation resolves to {@code Kind.NONE}.</p>
 */
class IndexingServiceTest {

  @TempDir Path tempDir;

  @Test
  void symbolTableResolvesClassesByRelativePath() throws Exception {
    Path srcDir = tempDir.resolve("src/com/example");
    Files.createDirectories(srcDir);
    Path javaFile = srcDir.resolve("Sample.java");
    Files.writeString(javaFile, """
      package com.example;

      public class Sample {
        private int count;

        public int getCount() {
          return count;
        }
      }
      """);

    Path indexPath = tempDir.resolve("index");
    IndexingService.Result result = IndexingService.build(tempDir, indexPath);
    try {
      SymbolTable table = result.symbols();
      String relPath = "src/com/example/Sample.java";

      // Core regression: relative-path lookup must resolve the class.
      List<ClassSymbol> inFile = table.findClassesInFile(relPath);
      assertFalse(inFile.isEmpty(), "findClassesInFile must resolve by relative path");
      ClassSymbol cs = inFile.get(0);
      assertEquals("com.example.Sample", cs.fqn);

      // filePath must be the relative form, never absolute.
      assertEquals(relPath, cs.filePath);
      assertFalse(Path.of(cs.filePath).isAbsolute(), "filePath must be relative");

      // Resolver must find the enclosing method via the relative path.
      SymbolResolver resolver = new SymbolResolver(table);
      MethodSymbol method = cs.methods.values().iterator().next();
      assertTrue(resolver.enclosingMethod(relPath, method.lineStart()).isPresent(),
          "enclosingMethod must resolve via relative path");
    } finally {
      result.indexer().close();
    }
  }
}