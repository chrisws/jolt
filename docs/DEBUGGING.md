# Debugging System

This document describes the architecture, data flow, and file map of Jolt's debugging
system so that future changes can be scoped quickly.

## Architecture Overview

The debugging system follows a **backend abstraction** pattern: a common
`DebuggerBackend` interface is implemented by two concrete backends — **JDB** (Java)
and **GDB/MI** (C/C++). Sessions are managed by `DebugManager`, state is tracked in
`DebugSession`, and events flow from the backend subprocess through WebSocket to the
browser UI.

```
┌─────────────────────────────────────────────────────────────────┐
│  Browser (debug.js)                                            │
│  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌────────────────┐ │
│  │ Sidebar  │  │ Toolbar  │  │ Variables│  │ Breakpoint     │ │
│  │ Setup    │  │ Controls │  │ / Stack  │  │ Gutter Marks   │ │
│  └────┬─────┘  └────┬─────┘  └────┬─────┘  └───────┬────────┘ │
│       │             │             │                │           │
│       └─────────────┴─────────────┴────────────────┘           │
│                         │ REST / WS                            │
└─────────────────────────┼───────────────────────────────────────┘
                          │
┌─────────────────────────┼───────────────────────────────────────┐
│  Server (Javalin)       │                                       │
│  ┌──────────────────────┴──────────────────────────────────┐    │
│  │  ApiRoutes  (/api/debug/*)                              │    │
│  │  WsHub  (broadcastDebugEvent)                           │    │
│  └──────────────────────┬──────────────────────────────────┘    │
│                         │                                       │
│  ┌──────────────────────┴──────────────────────────────────┐    │
│  │  DebugManager  (session registry, pending breakpoints)  │    │
│  │  DebugSession  (backend wrapper, isAlive detection)     │    │
│  │  DebugConfigService  (named configurations CRUD)        │    │
│  │  DebuggerBackend  (interface)                           │    │
│  │    ├── JdbDebugger   (subprocess: jdb)                  │    │
│  │    └── GdbDebugger   (subprocess: gdb --interpreter=mi) │    │
│  └─────────────────────────────────────────────────────────┘    │
└─────────────────────────────────────────────────────────────────┘
```

## Data Flow

### Command flow (user → target)

1. User clicks a debug button or presses a keybinding.
2. `debug.js` sends a REST request to `/api/debug/*`.
3. `ApiRoutes` looks up the `DebugSession` via `DebugManager`.
4. `DebugSession` delegates to the `DebuggerBackend`.
5. The backend writes a command to the subprocess stdin (JDB or GDB).

**Session start:** For attach mode, `DebugManager.startSession()` validates the connection
before creating the session. If connection fails, the backend is cleaned up and the error
is propagated to the frontend without creating a dead session.

### Event flow (target → user)

1. The backend subprocess emits output (breakpoint hit, step complete, etc.).
2. The backend's reader thread parses the output and creates a `DebugEvent`.
3. The event callback fires → `DebugSession` → `WsHub.broadcastDebugEvent()`.
4. WebSocket message `{type: "debug_event", ...}` reaches `app.js`.
5. `app.js` dispatches to `debug.js handleDebugEvent()`.
6. `debug.js` updates the UI: opens the file at the current line, refreshes
   variables/stack, updates toolbar state.

### Breakpoint behavior

**Pending breakpoints:** Breakpoints can be set before a session starts. They are stored
in `DebugManager.pendingBreakpoints` and applied when a session begins.

**Dead session fallback:** If a session terminates unexpectedly, `DebugSession.isAlive()`
returns false. The `/api/debug/breakpoint` endpoint detects this and falls back to adding
the breakpoint as a pending breakpoint instead of failing.

**Visual distinction:** Pending breakpoints use `.bp-marker.pending` (grey outline) while
active breakpoints use `.bp-marker` (filled red).

## File Map

### Core (server/src/main/java/com/jolt/debug/)

| File | Role |
|------|------|
| `DebuggerBackend.java` | Interface: start, attach, breakpoints, stepping, variables, frames, evaluate, events |
| `DebugManager.java` | Session registry, backend factory, pending breakpoints, settings resolution, connection validation |
| `DebugSession.java` | Wraps a backend; tracks breakpoints, wires event callbacks, builds stateMap, `isAlive()` for dead session detection |
| `DebugConfigService.java` | Manages named debug configurations in `.jolt/debug-configs.json`; CRUD operations |
| `DebugEvent.java` | Record: sessionId, type, filePath, line, threadName, payload |
| `Breakpoint.java` | Record: id, filePath, line, enabled, hitCount |
| `StackFrame.java` | Record: index, className, methodName, filePath, lineNumber |
| `VariableInfo.java` | Record: name, type, value, frameIndex |

### Backends

| File | Role |
|------|------|
| `JdbDebugger.java` | Drives `jdb` subprocess; launch/attach modes; parses JDB text output |
| `GdbDebugger.java` | Drives `gdb --interpreter=mi`; tokened MI protocol; launch/attach/remote modes |
| `GdbMiParser.java` | Static utilities: field extraction, stopped events, variable/stack parsing |

### API & WebSocket

| File | Role |
|------|------|
| `ApiRoutes.java` | REST endpoints: start, stop, breakpoint, step, continue, pause, variables, frames, evaluate, state |
| `WsHub.java` | `broadcastDebugEvent()` — serialises DebugEvent to JSON and broadcasts to all WS clients |

### Frontend (server/src/main/resources/static/)

| File | Role |
|------|------|
| `modules/debug.js` | Session state, REST actions, breakpoint gutter, variables/stack panel, eval, toolbar, configuration management (dropdown, modal) |
| `modules/keybindings.js` | Maps keybindings (F7–F9, Ctrl+F8, etc.) to debug.js actions |
| `app.js` | WS message dispatch: `debug_event` → `debug.js handleDebugEvent()` |
| `index.html` | Sidebar debug setup form (language, mode, target/host/port, start/stop buttons, configuration dropdown, edit/new buttons) |
| `style.css` | Debug UI styles: setup form, controls, breakpoint markers (`.bp-marker`, `.bp-marker.pending`), panel, variables/stack, configuration modal |

### Configuration

| File | Role |
|------|------|
| `SettingsService.java` | Default settings: `debug.java.basePort`, `debug.gdb.path`, `debug.jdb.path`, `debug.attach.host/port` |
| `DefaultKeybindings.java` | Default key bindings for debug actions |

### Tests (server/src/test/java/com/jolt/debug/)

| File | Role |
|------|------|
| `DebugRecordsTest.java` | Unit tests for Breakpoint, DebugEvent, VariableInfo, DebugSession, DebugManager |
| `GdbMiParserTest.java` | Unit tests for GDB MI parsing: fields, stopped events, variables, stack frames |
| `GdbDebuggerTest.java` | Unit tests for GdbDebugger using RecordingGdb test double |
| `JdbDebuggerTest.java` | Unit tests for JdbDebugger: connector, stepping, breakpoints, EOF handling, pending breakpoints |

## REST API Endpoints

| Method | Path | Purpose |
|--------|------|---------|
| POST | `/api/debug/start` | Start a session (launch/attach mode); validates connection before session creation |
| POST | `/api/debug/stop` | Stop and close a session |
| POST | `/api/debug/breakpoint` | Set breakpoint in active session; falls back to pending if session is dead |
| POST | `/api/debug/breakpoint/remove` | Remove breakpoint by id |
| POST | `/api/debug/breakpoint/pending` | Add pending breakpoint (no session yet) |
| POST | `/api/debug/breakpoint/pending/remove` | Remove pending breakpoint |
| GET | `/api/debug/breakpoint/pending` | List pending breakpoints |
| POST | `/api/debug/step` | Step (mode: over/into/out) |
| POST | `/api/debug/continue` | Resume execution |
| POST | `/api/debug/pause` | Pause execution |
| GET | `/api/debug/variables` | Get variables at frame (query: sessionId, frame) |
| GET | `/api/debug/frames` | Get stack frames (query: sessionId) |
| GET | `/api/debug/evaluate` | Evaluate expression (query: sessionId, expr) |
| GET | `/api/debug/state` | Get session state (query: sessionId) |
| GET | `/api/debug/configs` | List saved debug configurations |
| POST | `/api/debug/configs` | Create or update a debug configuration |
| GET | `/api/debug/configs/{id}` | Get a specific configuration by id |
| DELETE | `/api/debug/configs/{id}` | Delete a configuration by id |

## Settings

| Key | Default | Purpose |
|-----|---------|---------|
| `debug.java.basePort` | 5005 | Base JDWP port (auto-increments per session) |
| `debug.gdb.path` | gdb | Path to GDB binary |
| `debug.jdb.path` | jdb | Path to JDB binary |
| `debug.attach.host` | localhost | Remote JVM host for attach mode |
| `debug.attach.port` | 5005 | Remote JVM JDWP port for attach mode |
| `debug.defaultStepMode` | over | Default step mode |

## Debug Configurations

Named debug configurations can be saved and reused (similar to IntelliJ run configurations).
Configurations are stored in `.jolt/debug-configs.json`.

### Configuration Structure

```json
[
  {
    "id": "uuid",
    "name": "My Java App",
    "language": "java",
    "mode": "attach",
    "target": "",
    "host": "localhost",
    "port": 5005,
    "args": []
  }
]
```

### UI

The debug sidebar includes:
- **Configuration dropdown** — select a saved configuration to populate the form
- **Edit button (✎)** — modify the selected configuration
- **New button (+)** — create a new configuration via modal dialog

### Service

`DebugConfigService` provides CRUD operations:
- `list()` — return all configurations
- `get(id)` — return a specific configuration
- `save(config)` — create or update a configuration
- `delete(id)` — remove a configuration

## Keybindings

| Key | Action |
|-----|--------|
| Ctrl+F8 | Toggle breakpoint |
| F8 | Step over |
| F7 | Step into |
| Shift+F8 | Step out |
| F9 | Resume |
| Ctrl+F9 | Pause |
| Shift+F10 | Run (open debug panel) |
| Shift+F9 | Stop |

## Change Impact Guide

When modifying the debugging system, here are the files to touch for each type of change:

| Change Type | Files to Modify |
|-------------|-----------------|
| Add new debug command | `DebuggerBackend.java`, `JdbDebugger.java`, `GdbDebugger.java`, `DebugSession.java`, `ApiRoutes.java`, `debug.js` |
| Add new event type | `DebugEvent.java`, backend(s), `WsHub.java`, `debug.js` |
| Add new REST endpoint | `ApiRoutes.java`, `debug.js` |
| Add new setting | `SettingsService.java`, `DebugManager.java` (if used), `index.html` (if UI) |
| Add new keybinding | `DefaultKeybindings.java`, `keybindings.js`, `debug.js` |
| Modify breakpoint behavior | `Breakpoint.java`, `DebugSession.java`, `DebugManager.java`, backend(s), `debug.js`, `style.css` |
| Modify GDB MI parsing | `GdbMiParser.java`, `GdbDebugger.java` |
| Modify JDB parsing | `JdbDebugger.java` |
| Modify debug panel UI | `debug.js`, `style.css`, `index.html` |
| Modify debug setup form | `index.html`, `debug.js`, `style.css` |
| Modify debug configurations | `DebugConfigService.java`, `ApiRoutes.java`, `debug.js`, `index.html`, `style.css` |
| Modify session lifecycle | `DebugManager.java`, `DebugSession.java`, `ApiRoutes.java` |

## Testing Approach

- **Unit tests** use test doubles (RecordingGdb, RecordingJdb, MockBackend, TrackingBackend)
  that override `sendCommand`/`launchGdb` to avoid real subprocess I/O.
- **Parser tests** feed canned MI/JDB output strings and verify parsed results.
- **Session tests** use MockBackend to verify event callback wiring and breakpoint tracking.
- **Manager tests** verify pending breakpoint lifecycle and session registry.

Run tests: `TOOL:BUILD test` (Maven surefire).