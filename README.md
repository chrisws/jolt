# Jolt

[![Jolt](.hali/badge.svg)](.hali/badge.svg) [![Tests](.hali/test_badge.svg)](.hali/test_badge.svg)

A server-side code explorer with IntelliJ-like navigation, accessible from a browser. Supports Java, C/C++, and JavaScript/TypeScript codebases (100K–500K+ files). Provides fast search, go-to-definition, find-references, class hierarchy, call graphs, debug sessions, lint/vulnerability scanning, git blame/log/diff review — all shareable via URL.

**80% of the navigation value at 20% of the complexity.** Not a full IDE — a fast, shareable, server-hosted code browser.

---

## Features

- **Multi-language support**: Java (JDT AST), C/C++ (clang AST dump), JavaScript/TypeScript (regex) — unified symbol model
- **Full-text & symbol search** across hundreds of thousands of source files (Lucene 9.x)
- **Semantic search** via ONNX embeddings (all-MiniLM-L6-v2) — optional, model file required
- **Go-to-definition**, **find references**, **class hierarchy**, **call graph** (depth-capped traversal + who-calls-me)
- **Debug sessions**: GDB (MI protocol) for C/C++, `jdb` for Java — breakpoints, step-through, variable inspection, call stack
- **Lint & vulnerability scanning**: `javac` lint, `clang -fsyntax-only`, Maven dependency OSV checks
- **Authentication**: bootstrap-token → session-cookie flow; optional open mode for trusted networks
- **Tool detection**: automatic probing of clang, gdb, jdb, cmake, git with version reporting
- **Browser-based UI** with plain ES6 + highlight.js — modularized into 20 JS modules; no local install, no npm
- **Multi-tab editor** with live file-change indicators (WebSocket push)
- **File tree browser** with directory navigation
- **Breadcrumbs** for package/class context
- **Quick Open** (Ctrl+P) — fuzzy file/symbol jump dialog with keyboard navigation
- **Shareable links**: open any file at a specific line/symbol via URL
- **Git integration**: commit log with author/prefix filtering, multi-mode diffs (unified, side-by-side, inline, word-level), branch listing, per-line blame gutter
- **JSP parsing**: element extraction, include resolution, taglib URIs
- **Spring XML parsing**: bean definitions, component-scan paths, imports
- **J2EE wiring**: web.xml servlet/filter mapping, persistence.xml entities, EJB/DI annotation scanning, DI wiring graph (nodes + edges)
- **Live file watching**: UI updates automatically when files change on disk (WatchService + debounce)
- **Syntax highlighting** for Java, C/C++, JS/TS, XML, JSP, SQL, YAML, properties, shell, Kotlin, Groovy, Markdown and more
- **Bookmarks**: save/restore file+line positions with labels; recent-files tracking; search history
- **Dashboard**: at-a-glance stats (classes indexed, methods count)
- **User settings**: theme and preferences persisted to `.jolt/settings.json`
- **Keybinding modes**: Default, Emacs, Vim — configurable sets served via API
- **Feedback button**: in-app feedback logging to `.jolt/feedback.jsonl`

### Non-goals (v1)

No code editing/refactoring in the browser, compilation/build integration, or attempt to match IntelliJ's full feature set. Debug and lint are read-only analysis (no fix-it).

---

## Technology Stack

| Layer            | Choice                                                        | Version               |
|------------------|---------------------------------------------------------------|-----------------------|
| Language         | Java (LTS)                                                    | 21                    |
| Parser (Java)    | Eclipse JDT Core                                              | 3.38.0                |
| Parser (C/C++)   | clang `-Xclang -ast-dump=json` + `compile_commands.json`      | clang 14+ (external)  |
| Parser (JS/TS)   | Regex-based symbol extractor (built-in)                       | —                     |
| Parser (XML/JSP) | Jackson XML / custom tokenizer                                | 2.17.0                |
| Index & Search   | Apache Lucene + in-memory symbol table                        | 9.10.0                |
| Semantic Search  | ONNX Runtime (all-MiniLM-L6-v2)                               | 1.18.0                |
| Debug (C/C++)    | GDB MI protocol (external process)                            | gdb 10+ (optional)    |
| Debug (Java)     | `jdb` (JDK-bundled)                                           | JDK 21 (optional)     |
| Lint / Vuln Scan | `javac -Xlint`, `clang -fsyntax-only`, OSV API via Maven deps | —                     |
| HTTP Server      | Javalin + WebSocket hub                                       | 6.x                   |
| Frontend         | Plain ES6 modules + highlight.js (no build step)              | —                     |
| Build & Test     | Maven + JUnit 5 + Checkstyle                                  | 3.9.x / 5.10.x / 10.x |

---

## Repository Structure

```
jolt/
├── server/
│   ├── src/main/java/com/jolt/
│   │   ├── JoltApp.java              # Javalin app wiring, route registration
│   │   ├── ServerBootstrap.java      # Entry point: index, serve, start WS hub
│   │   ├── api/                      # REST endpoints & services
│   │   │   ├── ApiRoutes.java        # Central route table (all /api/* paths)
│   │   │   ├── AuthService.java      # Bootstrap-token → session-cookie auth
│   │   │   ├── AuthConfig.java       # Auth mode configuration (open / token)
│   │   │   ├── UnauthorizedException # 401 handler helper
│   │   │   ├── GitAuditLog.java      # Append-only audit trail for git ops
│   │   │   ├── PrefsStore.java       # Per-user preferences persistence
│   │   │   ├── ToolDetector.java     # Probes clang, gdb, jdb, cmake, git
│   │   │   ├── WsHub.java            # WebSocket broadcast hub (file changes)
│   │   │   ├── KeybindingsService.java  # Serves keybinding sets via API
│   │   │   ├── DefaultKeybindings.java
│   │   │   ├── EmacsKeybindings.java
│   │   │   ├── VimKeybindings.java
│   │   │   ├── SearchHistoryService.java  # Recent search queries
│   │   │   ├── RecentFilesService.java    # Recently opened files
│   │   │   ├── BookmarksService.java      # Save/restore file+line bookmarks
│   │   │   ├── FeedbackService.java       # In-app feedback logging
│   │   │   ├── SettingsService.java       # User settings (theme, prefs)
│   │   │   ├── DashboardService.java      # At-a-glance index stats
│   │   ├── nav/                      # Symbol navigation & call graphs
│   │   │   ├── SymbolTable.java        # In-memory symbol index (classes, methods, fields)
│   │   │   └── CallGraph.java          # Depth-capped call graph + who-calls-me
│   │   ├── util/                     # Shared utilities
│   │   │   └── ApiError.java           # Standard JSON error response helper
│   │   ├── index/                    # Indexing & search backend
│   │   │   ├── IndexingService.java    # Orchestrates multi-language indexing
│   │   │   ├── LuceneIndexer.java      # Lucene full-text index builder
│   │   │   └── EmbeddingService.java   # ONNX semantic embeddings (optional)
│   │   ├── git/                      # Git integration
│   │   │   ├── GitService.java         # Log, diff, branch operations
│   │   │   ├── GitStatusPoller.java    # Background git status polling
│   │   │   └── BlameService.java       # Per-line git blame
│   │   ├── model/                    # Shared data models
│   │   │   ├── ClassSymbol.java        # Class/interface/enum symbol record
│   │   │   ├── MethodSymbol.java       # Method symbol record
│   │   │   ├── FieldSymbol.java        # Field symbol record
│   │   ├── parse/                    # Language parsers & file walking
│   │   │   ├── JavaParser.java         # JDT-based Java AST parser
│   │   │   ├── JavaParserService.java  # Parser facade (language dispatch)
│   │   │   ├── CppParser.java          # clang AST JSON parser for C/C++
│   │   │   ├── JsParser.java           # Regex-based JS/TS symbol extractor
│   │   │   ├── CompileDb.java          # compile_commands.json reader for C/C++
│   │   │   ├── JspParser.java          # JSP element/include/taglib extraction
│   │   │   ├── SpringXmlParser.java    # Spring bean/component-scan/imports parsing
│   │   │   ├── J2eeService.java        # web.xml/persistence.xml/DI wiring graph
│   │   │   ├── ParseUtils.java         # Shared parsing helpers (bracket matching, etc.)
│   │   │   └── FileWalker.java         # Recursive source file discovery & filtering
│   │   └── watch/                    # Live file change detection
│   │       ├── FileWatcher.java      # Java WatchService with debounce
│   │       └── FileChangeEvent.java  # Change event record (path, type)
│   ├── src/main/resources/static/    # Browser frontend (no build step)
│   │   ├── index.html                # Main SPA entry point
│   │   ├── login.html                # Auth login page
│   │   ├── app.js                    # Frontend bootstrap & module loader
│   │   ├── style.css                 # Main stylesheet (dark/light themes)
│   │   ├── favicon.svg               # Site icon
│   │   ├── modules/                  # 20 ES6 frontend modules
│   │   │   ├── router.js, tabs.js, file-viewer.js, file-tree.js
│   │   │   ├── sidebar.js, search.js, quick-open.js, inspector.js
│   │   │   ├── git-pages.js, diff-panel.js, diff-utils.js
│   │   │   ├── context-menu.js, branch-selector.js, nav-history.js
│   │   │   ├── url-utils.js, divider.js, focus-manager.js
│   │   │   ├── settings.js, keybindings.js, user-data.js
│   │   └── hljs/                     # highlight.js (bundled, no CDN dependency)
│   ├── src/test/java/com/jolt/       # JUnit 5 test suites (31 test classes)
│   │   ├── api/          # 10 tests: auth, prefs, keybindings, bookmarks, etc.
│   │   ├── nav/          # 3 tests: SymbolTable, CallGraph, CallHierarchy
│   │   ├── index/        # 2 tests: LuceneIndexer, EmbeddingService
│   │   ├── git/          # 3 tests: GitService, GitStatusPoller, BlameService
│   │   ├── lint/         # 5 tests: JavaLinter, CppLinter, MavenLinter, LintService, CachingOsvClient
│   │   ├── debug/        # 1 test: DebugRecords
│   │   ├── parse/        # 6 tests: JavaParserService, CppParser, JsParser, CompileDb, JspParser, SpringXmlParser
│   │   └── watch/        # 1 test: FileWatcher
│   ├── scripts/check-js.sh         # Frontend JS syntax check (node --check)
│   ├── pom.xml                     # Maven build config
│   └── checkstyle.xml                # Code style rules
├── USER_GUIDE.md                     # End-user documentation
├── LICENSE                           # MIT License
├── build.sh                          # Convenience build script
├── AGENTS.md                         # AI agent guidelines
└── GUIDELINES.md                     # Development guidelines
```

---

## API Endpoints
All routes are prefixed with `/api` and return JSON. Authentication requires a valid session cookie (see [Authentication](#authentication)) unless running in open mode.

| Method            | Path                            | Description                                                      |
|-------------------|---------------------------------|------------------------------------------------------------------|
| `GET`             | `/api/search?q=&type=`          | Full-text and/or symbol search (Lucene + symbol table)           |
| `GET`             | `/api/semantic?q=`              | Semantic search via ONNX embeddings (optional)                   |
| `GET`             | `/api/file?path=&line=`         | Read file content with line numbers                              |
| `GET`             | `/api/tree?path=`               | Directory listing for file tree browser                          |
| `GET`             | `/api/define?symbol=&file=`     | Go-to-definition lookup                                          |
| `GET`             | `/api/references?symbol=&file=` | Find all references to a symbol                                  |
| `GET`             | `/api/hierarchy?symbol=&file=`   | Class hierarchy (superclasses, interfaces, subclasses)           |
| `GET`             | `/api/calls?symbol=&file=`      | Outgoing call graph (depth-capped)                               |
| `GET`             | `/api/called-by?symbol=&file=`  | Incoming call graph (who-calls-me)                               |
| `POST`            | `/api/debug/start`              | Start debug session (GDB for C/C++, jdb for Java)                |
| `POST`            | `/api/debug/breakpoint`         | Set/remove breakpoint                                            |
| `POST`            | `/api/debug/step`               | Step over/into/out                                               |
| `GET`             | `/api/debug/stack`              | Get call stack frames                                            |
| `GET`             | `/api/debug/vars?frame=`        | Inspect variables in a stack frame                               |
| `POST`            | `/api/debug/stop`               | Stop and clean up debug session                                  |
| `POST`            | `/api/lint/run?path=`           | Run linter on file or directory (Java, C/C++, Maven deps)        |
| `GET`             | `/api/lint/results?path=`       | Get cached lint results                                          |
| `GET`             | `/api/auth/status`              | Check auth mode (open / token) and session state                 |
| `POST`            | `/api/auth/login`               | Exchange bootstrap token for session cookie                      |
| `POST`            | `/api/auth/logout`              | Invalidate current session                                       |
| `GET`             | `/api/tools`                    | Detected external tools (clang, gdb, jdb, cmake, git) + versions |
| `GET`             | `/api/dashboard`                | Index stats (file count, class count, method count)              |
| `GET`             | `/api/keybindings?mode=`        | Get keybinding set (default, emacs, vim)                         |
| `GET`             | `/api/git/log?author=&prefix=`   | Commit log with author/prefix filtering                          |
| `GET`             | `/api/git/diff?ref=&path=`      | Multi-mode diff (unified, side-by-side, inline, word)            |
| `GET`             | `/api/git/blame?path=`          | Per-line git blame                                                 |
| `GET`             | `/api/git/branches`             | List repository branches                                           |
| `POST`            | `/api/feedback`                 | Submit in-app feedback                                             |
| `GET/POST/DELETE` | `/api/bookmarks`                | List / create / delete bookmarks                                 |
| `GET/PUT`         | `/api/settings`                 | Get / update user preferences (theme, etc.)                      |
---

## Indexing Pipeline

When Jolt starts (or re-indexes), it walks the target source tree and dispatches each file to the appropriate parser based on file extension:

1. **File discovery** — `FileWalker` recursively scans the source root, filtering by extension (`.java`, `.c`, `.cpp`, `.h`, `.hpp`, `.js`, `.ts`, `.xml`, `.jsp`) and respecting `.gitignore`-style exclusion patterns.
2. **Language dispatch** — `JavaParserService` routes each file to the correct parser:
   - **Java** → `JavaParser` (Eclipse JDT AST) extracts classes, interfaces, enums, methods, fields with full signature and Javadoc.
   - **C/C++** → `CppParser` invokes `clang -Xclang -ast-dump=json` per translation unit (compile flags from `compile_commands.json` via `CompileDb`). Extracts functions, classes, structs, namespaces.
   - **JS/TS** → `JsParser` uses regex patterns to extract function declarations, class definitions, imports/exports, and arrow-function assignments.
   - **XML/JSP** → `SpringXmlParser`, `JspParser`, `J2eeService` extract bean definitions, JSP elements, servlet mappings, and DI wiring edges.
3. **Symbol registration** — All extracted symbols are registered in the in-memory `SymbolTable` (classes, methods, fields indexed by name and qualified name).
4. **Full-text index** — File contents are indexed into Lucene for fast full-text search across the entire codebase.
5. **Embeddings (optional)** — If an ONNX model file is present, `EmbeddingService` generates all-MiniLM-L6-v2 embeddings for semantic search.
6. **Call graph** — `CallGraph` builds directed edges between methods for call-hierarchy and who-calls-me queries (depth-capped at 10 by default).

The entire pipeline is single-threaded per file but processes files sequentially to keep memory bounded. For a 500K-file repository, initial indexing typically completes in 2–5 minutes depending on hardware.

---

## Testing

31 JUnit 5 test classes across 8 packages:

| Package   | Test Classes                                                                                                                                                                                                     | Count  |
|-----------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|--------|
| `api/`    | RecentFilesServiceTest, DetectLanguageTest, KeybindingsServiceTest, PathTraversalTest, PrefsStoreTest, GitAuditLogTest, BookmarksServiceTest, FeedbackServiceTest, SettingsServiceTest, SearchHistoryServiceTest | 10     |
| `nav/`    | SymbolTableTest, CallGraphTest, CallHierarchyTest                                                                                                                                                                | 3      |
| `index/`  | LuceneIndexerTest, EmbeddingServiceTest                                                                                                                                                                          | 2      |
| `git/`    | GitServiceTest, GitStatusPollerTest, BlameServiceTest                                                                                                                                                            | 3      |
| `lint/`   | JavaLinterTest, CppLinterTest, MavenLinterTest, LintServiceTest, CachingOsvClientTest                                                                                                                            | 5      |
| `debug/`  | DebugRecordsTest                                                                                                                                                                                                 | 1      |
| `parse/`  | JavaParserServiceTest, CppParserTest, JsParserTest, CompileDbTest, JspParserTest, SpringXmlParserTest                                                                                                            | 6      |
| `watch/`  | FileWatcherTest                                                                                                                                                                                                  | 1      |
| **Total** |                                                                                                                                                                                                                  | **31** |
---

## Getting Started

### Prerequisites

- **Java 21** (LTS) — JDK, not just JRE
- **Maven 3.9+**
- Optional external tools (auto-detected at startup):
  - `clang` 14+ — for C/C++ parsing
  - `gdb` 10+ — for C/C++ debug sessions
  - `cmake` — for C/C++ project detection
  - `git` — for git integration features

### Build & Run

```bash
cd server
mvn clean package -DskipTests   # build fat JAR
java -jar target/jolt-*.jar /path/to/your/source/tree
```

The server starts on **port 8080** by default. Open `http://localhost:8080` in your browser.

#### Configuration (environment variables)

| Variable               | Default | Description                                        |
|------------------------|---------|----------------------------------------------------|
| `JOLT_PORT`            | `8080`  | HTTP listen port                                   |
| `JOLT_AUTH_MODE`       | `open`  | `open` (no auth) or `token` (bootstrap-token flow) |
| `JOLT_BOOTSTRAP_TOKEN` | —       | Required when `JOLT_AUTH_MODE=token`               |
| `JOLT_EMBEDDING_MODEL` | —       | Path to ONNX model file (enables semantic search)  |
| `JOLT_MAX_CALL_DEPTH`  | `10`    | Max call-graph traversal depth                     |

### Running Tests

```bash
cd server
mvn test                    # all 31 test classes
mvn test -pl . -Dtest=CppParserTest   # single test class
```

### Frontend Development

The frontend is plain ES6 with no build step. Edit files in `server/src/main/resources/static/` directly and refresh the browser. Run `scripts/check-js.sh` to syntax-check all JS modules with Node.

---

## Status

**Current version:** 0.x (pre-1.0)

| Area                       | Status          | Notes                                                 |
|----------------------------|-----------------|-------------------------------------------------------|
| Java parsing & navigation  | ✅ Stable       | JDT AST, full symbol model, call graph                |
| C/C++ parsing              | ✅ Stable       | clang AST dump, compile_commands.json support         |
| JS/TS parsing              | ✅ Functional   | Regex-based; covers common patterns, not full grammar |
| Full-text search           | ✅ Stable       | Lucene 9.x, sub-second on 500K files                  |
| Semantic search            | ✅ Optional     | Requires ONNX model file download                     |
| Debug (GDB / jdb)          | ✅ Functional   | Breakpoints, step-through, variables, stack           |
| Lint / Vuln scan           | ✅ Functional   | javac lint, clang syntax, Maven OSV checks            |
| Git integration            | ✅ Stable       | Log, diff (4 modes), blame, branches                  |
| Frontend / UI              | ✅ Stable       | 20 ES6 modules, multi-tab, dark/light themes          |
| Authentication             | ✅ Stable       | Token → cookie flow; open mode for dev                |
| File watching              | ✅ Stable       | WatchService + WebSocket push + debounce              |
| J2EE / Spring wiring       | ✅ Functional   | Bean scan, DI graph, web.xml mapping                  |
| Code editing / refactoring | ❌ Out of scope | v1 is read-only navigation                            |

---

*Jolt is licensed under the [MIT License](LICENSE).*
