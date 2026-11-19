# Jolt User Guide

A practical guide to setting up, running, and using Jolt — the server-side Java/C++/JS code explorer.

---

## 1. Prerequisites

| Requirement                      | Minimum Version                            | Notes                                          |
|----------------------------------|--------------------------------------------|------------------------------------------------|
| JDK                              | 21 (LTS)                                   | `java -version` must report 21+                |
| Maven                            | 3.8+                                       | Only needed for building from source           |
| Browser                          | Any modern (Chrome, Firefox, Safari, Edge) | No extensions required                         |
| clang (optional)                 | 14+                                        | Required for C++ parsing                       |
| compile_commands.json (optional) | —                                          | CMake-generated; enables C++ symbol extraction |
| GDB (optional)                   | 10+                                        | Required for C/C++ debug sessions              |
| jdb (optional)                   | JDK-bundled                                | Required for Java debug sessions               |

> **Note:** Jolt works fully for Java codebases with just JDK + Maven. C++ support requires `clang` on PATH and a `compile_commands.json` in the project root. Debug and lint features are optional extras.

---

## 2. Building from Source

```bash
# Clone the repo
git clone <repo-url> jolt
cd jolt/server

# Build the fat JAR (skips tests for speed)
mvn clean package -DskipTests

# The JAR is at:
ls target/jolt-server-*.jar
```

For a development workflow with tests:

```bash
mvn clean package    # builds + runs all test suites
```

---

## 3. Running Jolt

### Minimal Start

```bash
java -jar jolt-server-0.1.0-SNAPSHOT.jar --home /path/to/your/codebase
```

This indexes the codebase and serves the web UI at `http://localhost:9000`.

### Common Options

```bash
# Custom port and bind address (e.g., for team access)
java -jar jolt.jar --home ~/code/app --port 8080 --host 0.0.0.0

# Force a full re-index (after major code changes)
java -jar jolt.jar --home ~/code/app --reindex

# Verbose logging (useful for troubleshooting)
java -jar jolt.jar --home ~/code/app --log-level DEBUG

# Custom index location (e.g., on a faster disk)
java -jar jolt.jar --home ~/code/app --index /tmp/jolt-index

# Large codebase: increase heap
java -Xmx8g -jar jolt.jar --home /path/to/huge/codebase
```

### Full CLI Reference

| Flag | Default | Description |
|---|---|---|
| `--home=<path>` | CWD | Root directory to index |
| `--port=<n>` | 9000 | TCP port to listen on |
| `--host=<addr>` | localhost | Bind address |
| `--index=<path>` | `<home>/.jolt/index` | Lucene index directory |
| `--log-level=<level>` | INFO | TRACE, DEBUG, INFO, WARN, ERROR |
| `--reindex` | false | Force full re-index on start |
| `--version` | — | Print version and exit |
| `--help` | — | Print usage and exit |

### What Happens at Startup

1. **Auth token generated** — a one-time bootstrap token is printed to the console. You'll need it to log in via the browser.
2. **File discovery** — all `.java`, `.cpp`, `.cc`, `.c`, `.h`, `.hpp`, `.js`, `.ts` files are found recursively.
3. **Parsing & indexing** — Java (JDT AST), C++ (clang AST), JS/TS (regex) parsers extract symbols; Lucene index is built; in-memory symbol table and call graph are populated.
4. **Tool detection** — clang, gdb, jdb, cmake, git are probed for availability.
5. **Server starts** — Javalin (embedded Jetty) serves REST API + WebSocket + static frontend.
6. **File watcher starts** — monitors the codebase for changes (300 ms debounce).

Startup log example:

```
INFO  Auth: bootstrap token generated
INFO  Found 12345 Java files under /home/user/project
INFO  Found 678 C/C++ files under /home/user/project
INFO  Found 234 JS/TS files under /home/user/project
INFO  Tool detected: clang (clang version 17.0.6)
INFO  Tool detected: git (git version 2.43.0)
INFO  Tool NOT found: gdb
INFO  Indexing complete: 15237 classes, 45678 call edges
INFO  Jolt server started on http://localhost:9000
```

---

## 4. First Login

1. Open your browser to `http://localhost:9000` (or your configured host/port).
2. You'll see a **login page** asking for the bootstrap token.
3. Copy the token from the server console output and paste it in.
4. Click **Login**. A session cookie is set; subsequent page loads are automatic.

> The bootstrap token is **single-use**. Once exchanged, it's invalidated. The session cookie persists until you clear browser cookies or restart the server.

---

## 5. Using the Web UI

### Layout

The UI has three main areas:

| Area | Purpose |
|---|---|
| **Left sidebar** | File tree, search panel, git log, bookmarks, settings |
| **Center** | Multi-tab file editor with syntax highlighting |
| **Right panel** | Inspector (class members, hierarchy, call graph, references) |

Panels are resizable via draggable dividers. You can toggle panels open/closed from the sidebar tabs.

### Search

- **Text search**: type in the search bar → full-text + symbol results appear. Filter by kind (CLASS, METHOD, FIELD).
- **Semantic search**: toggle to semantic mode (if ONNX model is loaded) → natural-language queries work ("find the method that handles user authentication").
- **Quick Open** (`Ctrl+P`): fuzzy file/symbol jump dialog with keyboard navigation. Type a filename or symbol name and press Enter to jump.

### Navigation

| Action               | How                                                                                                         |
|----------------------|-------------------------------------------------------------------------------------------------------------|
| **Go to definition** | Click a symbol in search results, or use `F12` on a selected symbol in the editor                           |
| **Find references**  | Right-click a symbol → "Find References", or use the Inspector panel's References tab                       |
| **Class hierarchy**  | Open a class → Inspector panel shows super-classes, interfaces, sub-types                                   |
| **Call graph**       | Select a method → Inspector panel shows outgoing calls (depth-capped) and incoming callers ("who calls me") |
| **File tree**        | Navigate directories in the left sidebar; click files to open them in tabs                                  |
| **Breadcrumbs**      | Top of editor shows package → class → method context; click any segment to jump up                          |

### Editor Features

- **Multi-tab**: open multiple files; tabs show filename + modified indicator (dot).
- **Syntax highlighting**: Java, C/C++, JS/TS, XML, JSP, SQL, YAML, properties, shell, Kotlin, Groovy, Markdown.
- **Line numbers**: always visible; current line highlighted.
- **Blame gutter**: toggle to show per-line git author/commit on the left margin.
- **Live change indicator**: if a file changes on disk (detected by the file watcher), the tab shows a "modified" badge within ~300 ms. Click to reload.
- **Bookmarks**: right-click a line → "Bookmark" → add a label. Bookmarks appear in the sidebar for quick jump.

### Git Integration

Open the **Git** tab in the sidebar:

- **Commit log**: paginated list with author/message filtering. Filter by author name or message prefix (e.g., `[agent:claude]`).
- **Diff viewer**: click a commit → see changed files → click a file for the diff. Toggle between:
  - **Unified** — traditional `+`/`-` lines
  - **Side-by-side** — old | new columns
  - **Inline** — paired lines with word-level `<ins>`/`<del>` highlights
- **Branch selector**: dropdown to switch which branch's history you're viewing.
- **Blame**: open any file → toggle blame gutter for per-line attribution.
- **Activity heatmap**: annual commit activity at-a-glance.

### Debug (Optional)

If `gdb` or `jdb` is detected, the **Debug** panel becomes available:

1. Open a source file and set breakpoints (click the gutter).
2. Start a debug session (select program + arguments).
3. Step through code: step-over, step-into, step-out, continue.
4. Inspect variables in the watch panel.
5. View call stack and navigate frames.

> C/C++ debugging uses GDB's MI protocol. Java debugging uses `jdb`. Both are optional — Jolt works fully without them.

### Lint (Optional)

The **Lint** panel provides on-demand code analysis:

- **Java**: runs `javac` in lint mode for compile errors/warnings.
- **C/C++**: runs `clang -fsyntax-only` for syntax/type errors.
- **Maven dependencies**: checks for known vulnerabilities via OSV (Open Source Vulnerabilities) database.

Click "Lint" on a file or project to see results inline.

### Settings & Preferences

Open **Settings** in the sidebar:

- **Theme**: light / dark / system
- **Keybinding mode**: Default, Emacs, Vim — changes keyboard shortcuts throughout the UI
- **Editor options**: tab size, word wrap, etc.

Settings persist to `.jolt/settings.json` and survive page reloads and server restarts.

### Shareable Links

Every file view has a canonical URL:

```
http://localhost:9000/?file=src/com/foo/Bar.java&line=42&symbol=doWork
```

- Click the 🔗 button in the breadcrumb bar to copy the current view's URL.
- Paste the URL in Slack, commit messages, or code review comments.
- Opening the URL in any browser (with a valid session) loads that exact file/line/symbol.

### Dashboard

The **Dashboard** tab shows at-a-glance stats: total classes indexed, method count, file count, and recently opened files.

---

## 6. Using the REST API (No Browser)

All endpoints are under `/api/`. Most require a valid session cookie (obtained via login). A few read-only endpoints may be open depending on `AuthConfig`.

### Quick Examples

```bash
# Get a session cookie (replace TOKEN with your bootstrap token)
COOKIE=$(curl -s -c - -X POST http://localhost:9000/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"token":"YOUR_BOOTSTRAP_TOKEN"}' | grep jolt_session | awk '{print $NF}')

# Search
curl -b "jolt_session=$COOKIE" "http://localhost:9000/api/search?q=Service&limit=10"

# Go to definition
curl -b "jolt_session=$COOKIE" "http://localhost:9000/api/definition?symbol=com.example.MyService"

# Call graph (depth 3)
curl -b "jolt_session=$COOKIE" "http://localhost:9000/api/call-graph?method=com.example.MyService#doWork&depth=3"

# Who calls me
curl -b "jolt_session=$COOKIE" "http://localhost:9000/api/call-graph/callers?method=com.example.MyService#doWork"

# File content (lines 1–50)
curl -b "jolt_session=$COOKIE" "http://localhost:9000/api/file?path=src/main/java/com/example/MyService.java&start=1&end=50"

# Git commits (page 0, 25 per page)
curl -b "jolt_session=$COOKIE" "http://localhost:9000/api/git/commits?page=0&size=25"

# Blame (lines 1–20)
curl -b "jolt_session=$COOKIE" "http://localhost:9000/api/blame?path=src/main/java/com/example/MyService.java&start=1&end=20"

# Tool availability
curl -b "jolt_session=$COOKIE" "http://localhost:9000/api/tools"

# Dashboard stats
curl -b "jolt_session=$COOKIE" "http://localhost:9000/api/dashboard"
```

### WebSocket (Live Updates)

```javascript
// Browser DevTools console or wscat:
const ws = new WebSocket('ws://localhost:9000/ws');
ws.onmessage = (e) => console.log(JSON.parse(e.data));
// Modify a file on disk → receive: {"type":"file_changed","path":"...","event":"modify"}
```

---

## 7. C++ Project Setup

For C/C++ codebases, Jolt needs two things:

### 1. clang on PATH

```bash
# Verify
clang --version
```

### 2. compile_commands.json

Generate it with CMake:

```bash
mkdir build && cd build
cmake .. -DCMAKE_EXPORT_COMPILE_COMMANDS=ON
# This creates build/compile_commands.json
# Symlink or copy to project root:
ln -s build/compile_commands.json ../compile_commands.json
```

Jolt looks for `compile_commands.json` at the `--home` root. If found, C++ files are parsed with their exact compiler flags (includes, defines, std version). If not found, C++ files are indexed as raw text only (searchable but no symbol extraction).

---

## 8. Semantic Search Setup (Optional)

Semantic search uses an ONNX embedding model (all-MiniLM-L6-v2). It's **disabled by default**.

To enable:

```bash
# Download the model (~90 MB)
mkdir -p /path/to/codebase/.jolt/models
wget -O /path/to/codebase/.jolt/models/all-MiniLM-L6-v2.onnx \
  https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/resolve/main/onnx/model.onnx
```

Restart Jolt. The log will show `Semantic search enabled`. The `/api/search/semantic` endpoint and the UI's semantic search toggle become active.

---

## 9. Data Files & Persistence

Jolt creates a `.jolt/` directory under `--home`:

```
<home>/.jolt/
├── index/              # Lucene index (auto-managed; delete + --reindex to rebuild)
├── models/             # Optional: ONNX model files
├── prefs.json          # Bookmarks, recent files, search history (versioned schema)
├── settings.json       # User settings (theme, keybindings, editor prefs)
├── feedback.jsonl      # In-app feedback log (append-only)
└── git-audit.log       # Git write-operation audit trail (append-only)
```

- All files are safe to delete; Jolt recreates them as needed.
- `prefs.json` uses atomic writes (temp file + rename) — never corrupted by crashes.
- Schema versioning: future upgrades migrate automatically.
- Read-only filesystem: if `.jolt/` isn't writable, Jolt runs in degraded mode (reads work, saves are skipped).

---

## 10. Troubleshooting

| Symptom                     | Cause / Fix                                                                                                 |
|-----------------------------|-------------------------------------------------------------------------------------------------------------|
| "Connection refused"        | Server not running, or wrong port. Check `--port` and that the process is alive.                            |
| Login page loops            | Bootstrap token was already used (single-use). Restart the server to get a new token.                       |
| C++ files show no symbols   | `clang` not on PATH, or `compile_commands.json` missing. See §7.                                            |
| Slow initial startup        | Large codebase. First index takes 5–15 min for 500K files. Subsequent starts are <10 s (warm Lucene index). |
| Out of memory               | Increase heap: `java -Xmx8g -jar ...`                                                                       |
| File changes not reflected  | File watcher has 300 ms debounce. If changes still don't appear, check that the file is under `--home`.     |
| Semantic search returns 503 | ONNX model file not found at `.jolt/models/all-MiniLM-L6-v2.onnx`. See §8.                                  |
| Debug panel missing         | `gdb`/`jdb` not detected on PATH. Install the tool and restart Jolt.                                        |

---

## 11. Keybindings Reference

Three modes are available (switch in Settings):

### Default Mode

| Key                           | Action                                |
|-------------------------------|---------------------------------------|
| `Ctrl+P`                      | Quick Open (fuzzy file/symbol jump)   |
| `Ctrl+F`                      | Focus search bar                      |
| `F12`                         | Go to definition (on selected symbol) |
| `Shift+F12`                   | Find references                       |
| `Ctrl+B`                      | Toggle sidebar                        |
| `Ctrl+Tab` / `Ctrl+Shift+Tab` | Next / previous tab                   |
| `Ctrl+W`                      | Close current tab                     |
| `Esc`                         | Close dialog / dismiss panel          |

### Emacs Mode

Adds: `Ctrl+Space` (set mark), `Ctrl+W` (kill region), `Alt+F` (forward word), `Alt+B` (backward word), `Ctrl+V` / `Alt+V` (page down/up).

### Vim Mode

Normal-mode keys: `h/j/k/l` (navigate), `d w` (delete word), `/` (search), `:` (command palette), `gg` / `G` (top/bottom), `cw` (change word).

---

## 12. Running as a Service (Linux)

For always-on team access:

```ini
# /etc/systemd/system/jolt.service
[Unit]
Description=Jolt Code Explorer
After=network.target

[Service]
Type=simple
User=youruser
ExecStart=/usr/bin/java -Xmx4g -jar /opt/jolt/jolt.jar --home /srv/codebase --host 0.0.0.0 --port 9000
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable jolt
sudo systemctl start jolt
journalctl -u jolt -f    # watch logs
```

---

## See Also

- **[README.md](README.md)** — project overview, architecture, full API reference, repository structure
- **[AGENTS.md](AGENTS.md)** — conventions for AI-assisted development
- **[plans/java-code-explorer.md](plans/java-code-explorer.md)** — original design document
