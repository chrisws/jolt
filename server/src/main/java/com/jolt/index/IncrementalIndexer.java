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
import com.jolt.nav.SymbolTable;
import com.jolt.parse.JavaParser;
import com.jolt.watch.FileChangeEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Applies debounced file-change events to the live index so that search and
 * navigation stay current without a server restart.
 *
 * <p>Java files are re-parsed and their symbols replaced; every other file type
 * only refreshes its raw full-text document.
 *
 * <p>Limitation: {@link com.jolt.model.CallEdge} carries no file path, so call
 * edges belonging to a deleted file linger until a full re-index runs.
 */
public final class IncrementalIndexer {

  private static final Logger log = LoggerFactory.getLogger(IncrementalIndexer.class);

  private final Path homeDir;
  private final SymbolTable symbols;
  private final LuceneIndexer indexer;
  private final JavaParser parser;

  public IncrementalIndexer(Path homeDir, SymbolTable symbols, LuceneIndexer indexer) {
    this.homeDir = homeDir.toAbsolutePath().normalize();
    this.symbols = symbols;
    this.indexer = indexer;
    this.parser = new JavaParser();
  }

  /** Apply one debounced batch of change events, then commit once. */
  public synchronized void apply(List<FileChangeEvent> events) {
    if (events == null || events.isEmpty()) {
      return;
    }

    int changed = 0;
    for (FileChangeEvent evt : events) {
      if (applyOne(evt)) {
        changed++;
      }
    }

    try {
      indexer.commit();
      log.info("Incremental index applied: {} of {} event(s)", changed, events.size());
    } catch (Exception e) {
      log.warn("Incremental commit failed: {}", e.getMessage());
    }
  }

  /** Apply a single event. Returns true when the index was touched. */
  private boolean applyOne(FileChangeEvent evt) {
    Path abs = homeDir.resolve(evt.path()).normalize();
    if (!abs.startsWith(homeDir)) {
      log.debug("Ignoring event outside project root: {}", evt.path());
      return false;
    }

    String rel = homeDir.relativize(abs).toString();
    Set<String> forms = Set.of(abs.toString(), rel);

    try {
      if ("delete".equals(evt.eventType())) {
        return removeFile(forms, abs.toString(), rel);
      }
      if (!Files.isRegularFile(abs)) {
        return false;
      }
      return reindexFile(abs, rel, forms);
    } catch (Exception e) {
      log.warn("Incremental update failed for {}: {}", rel, e.getMessage());
      return false;
    }
  }

  private boolean removeFile(Set<String> forms, String absForm, String relForm) throws Exception {
    int classes = symbols.removeFile(forms);
    indexer.removeFile(absForm);
    indexer.removeFile(relForm);
    log.info("Evicted {} symbol(s) and file doc for deleted path", classes);
    return true;
  }

  private boolean reindexFile(Path abs, String rel, Set<String> forms) throws Exception {
    if (!rel.endsWith(".java")) {
      indexer.indexFile(rel, Files.readString(abs));
      return true;
    }

    // Drop the previous version first so renamed or removed classes disappear.
    symbols.removeFile(forms);

    List<ClassSymbol> parsed = parser.parse(abs);
    for (ClassSymbol cs : parsed) {
      // Keep symbol-table keys in the project-relative form the client uses.
      cs.filePath = rel;
      symbols.addClass(cs);
      indexer.indexClass(cs);
    }
    indexer.indexFile(rel, Files.readString(abs));

    log.debug("Re-indexed {} ({} symbol(s))", rel, parsed.size());
    return true;
  }
}