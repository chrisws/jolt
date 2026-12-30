# Debugging System

This document describes the architecture, data flow, and file map of Jolt's debugging
system so that future changes can be scoped quickly.

## Architecture Overview

The debugging system follows a **backend abstraction** pattern: a common
`DebuggerBackend` interface is implemented by concrete backends — **JDI** (Java, default),
**JDB** (Java, alternative), and **GDB/MI** (C/C++). Sessions are managed by `DebugManager`,
state is tracked in `DebugSession`, and events flow from the backend through WebSocket to the
browser UI.

```
┌────────────────────────────────────────────────────────────────┐
│  Browser (debug.js)                                            │
│  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌────────────────┐  │
│  │ Sidebar  │  │ Toolbar  │  │ Variables│  │ Breakpoint     │  │ 
│  │ Setup    │  │ Controls │  │ / Stack  │  │ Gutter Marks   │  │
│  └────┬─────┘  └────┬─────┘  └────┬─────┘  └───────┬────────┘  │
│       │             │             │                │           │
│       └─────────────┴─────────────┴────────────────┘           │
│                         │ REST / WS                            │
└─────────────────────────┼──────────────────────────────────────┘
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
│  │    ├── JdiDebugger   (in-process JDI, default)          │    │
│  │    ├── JdbDebugger   (subprocess: jdb, alternative)     │    │
│  │    └── GdbDebugger   (subprocess: gdb --interpreter=mi) │    │
│  └─────────────────────────────────────────────────────────┘    │
└─────────────────────────────────────────────────────────────────┘
```

## Backend Decision: JDI over JDB

Jolt drives Java debugging through the **Java Debug Interface (JDI, `com.sun.jdi`)** as the
default backend, with the `jdb` text CLI available as an alternative. This decision was made
after evaluating both approaches.

**Why JDI was chosen.** JDI offers true *line* breakpoints and line/instruction stepping in
all modes (launch and attach). JDB resolves `stop at File.java:N` only against classes as they
load; for an attach target the class is usually already loaded, so JDB defers the request
forever and it never fires. JDI sets line breakpoints on already-loaded classes via
`createBreakpointRequest` and supports `StepRequest` stepping (LINE OVER/INTO/OUT).

**JDI implementation.** `JdiDebugger` connects to the debuggee via JDWP (launch mode uses
`JDWP suspend=y` + `SocketAttach`; attach mode uses `SocketAttach` to a remote host/port).
A daemon thread consumes `vm.eventQueue()` for breakpoint hits, step completions, and class
prepare events. Line breakpoints are resolved by source basename + `locationsOfLine`; pending
breakpoints (set before classes load) are armed on `ClassPrepareEvent`. Variable inspection
uses `visibleVariables()` + `frame.getValue(local)` with `JdiValueFormatter` for display.

**JDB as fallback.** The `debug.java.backend` setting selects the implementation: `jdi`
(default) uses the in-process JDI backend; `jdb` shells out to the JDK's `jdb` tool. The JDB
backend remains available for environments where JDI is not available or for debugging
scenarios that benefit from the text CLI. `JdbDebugger` falls back from a deferred line
breakpoint to a method-level breakpoint (`stop in Class.method`) resolved by
`JavaMethodResolver`, which maps a source line to its enclosing method via a lexical scan.

**When to use JDB.** Set `debug.java.backend=jdb` if JDI is unavailable in your environment,
or if you need JDB-specific behavior. The JDB backend has the line-breakpoint limitation
described above.

## Data Flow

### Command flow (user → target)

1. User clicks a debug button or presses a keybinding.
2. `debug.js` sends a REST request to `/api/debug/*`.
3. `ApiRoutes` looks up the `DebugSession` via `DebugManager`.
4. `DebugSession` delegates to the `DebuggerBackend`.
5. The backend executes the command (JDI API call, JDB/GDB subprocess command).

**Session start:** For attach mode, `DebugManager.startSession()` validates the connection
before creating the session. If connection fails, the backend is cleaned up and the error
is propagated to the frontend without creating a dead session.

### Event flow (target → user)

1. The backend detects an event (breakpoint hit, step complete, etc.).
2. The backend creates a `DebugEvent` (JDI: event queue thread; JDB/GDB: reader thread).
3. The event callback fires → `DebugSession` → `WsHub.broadcastDebugEvent()`.
4. WebSocket message `{type: "debug_event", ...}` reaches `app.js`.
5. `app.js` dispatches to `debug.js handleDebugEvent()`.
6. `debug.js` updates the UI: opens the file at the current line, refreshes
   variables/stack, updates toolbar state.

**Two invariants this path depends on.** Both have broken before, and both fail
*silently* — the backend logs a correct "Breakpoint hit" while the UI shows nothing.

1. **Session id must be the `DebugSession` id.** Backends tag events with their own
   synthetic id (`JdiDebugger.sessionId()` → `"jdi-<port>"`, `JdbDebugger` → `"jdb-<port>"`),
   which is not the UUID the UI stored from `/api/debug/start`. `debug.js` drops any event
   whose `sessionId !== activeSessionId`, so `DebugSession.forward()` re-stamps every event
   with `DebugEvent.withSessionId(id)` before forwarding. New backends do not need to know
   the session id — stamping is centralised in `DebugSession`.
2. **The WS client registry must be non-empty.** `WsHub.broadcast()` iterates `sessions`,
   populated in `ws.onConnect` via `findSession()`. Javalin 6/7 exposes `WsContext.session`
   as a `@JvmField` (not an accessor) and `WsContext` itself implements `send(String)`, so
   `findSession()` must test the context as its own handle *first*. The legacy accessor
   patterns threw `NoSuchMethodException`, which `onConnect` swallowed at DEBUG — leaving
   `sessions` empty while still logging `WS client connected (total=1)`. A raw Jetty
   `Session` is never a valid handle: it exposes `sendString`, not `send(String)`.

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

| File                      | Role                                                                                                                |
|---------------------------|---------------------------------------------------------------------------------------------------------------------|
| `DebuggerBackend.java`    | Interface: start, attach, breakpoints, stepping, variables, frames, evaluate, events                                |
| `DebugManager.java`       | Session registry, backend factory, pending breakpoints, settings resolution, connection validation                  |
| `DebugSession.java`       | Wraps a backend; tracks breakpoints, wires event callbacks, builds stateMap, `isAlive()` for dead session detection |
| `DebugConfigService.java` | Manages named debug configurations in `.jolt/debug-configs.json`; CRUD operations                                   |
| `DebugEvent.java`         | Record: sessionId, type, filePath, line, threadName, payload                                                        |
| `Breakpoint.java`         | Record: id, filePath, line, enabled, hitCount                                                                       |
| `StackFrame.java`         | Record: index, className, methodName, filePath, lineNumber                                                          |
| `VariableInfo.java`       | Record: name, type, value, frameIndex                                                                               |

### Backends

| File                      | Role                                                                                                                                                                                           |
|---------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `JdiDebugger.java`        | In-process JDI backend (default): JDWP launch/attach, event queue daemon, line breakpoints via `createBreakpointRequest`, `StepRequest` stepping, variable inspection via `visibleVariables()` |
| `JdiValueFormatter.java`  | Formats JDI `Value` objects for display (primitives, objects, arrays, collections)                                                                                                             |
| `JdbDebugger.java`        | Drives `jdb` subprocess (alternative): launch/attach modes; parses JDB text output                                                                                                             |
| `GdbDebugger.java`        | Drives `gdb --interpreter=mi`; tokened MI protocol; launch/attach/remote modes                                                                                                                 |
| `GdbMiParser.java`        | Static utilities: field extraction, stopped events, variable/stack parsing                                                                                                                     |
| `JavaMethodResolver.java` | Maps a source line to its enclosing method (`Class.method`) so JDB can fall back from a deferred line breakpoint to a method-level `stop in`                                                   |

### API & WebSocket

| File | Role |
|------|------|
| `ApiRoutes.java` | REST endpoints: start, stop, breakpoint, step, continue, pause, variables, frames, evaluate, state |
| `WsHub.java` | `broadcastDebugEvent()` — serialises DebugEvent to JSON and broadcasts to all WS clients |

### Frontend (server/src/main/resources/static/)

| File                     | Role                                                                                                                                        |
|--------------------------|---------------------------------------------------------------------------------------------------------------------------------------------|
| `modules/debug.js`       | Session state, REST actions, breakpoint gutter, variables/stack panel, eval, toolbar, configuration management (dropdown, modal)            |
| `modules/keybindings.js` | Maps keybindings (F7–F9, Ctrl+F8, etc.) to debug.js actions                                                                                 |
| `app.js`                 | WS message dispatch: `debug_event` → `debug.js handleDebugEvent()`                                                                          |
| `index.html`             | Sidebar debug setup form (language, mode, target/host/port, start/stop buttons, configuration dropdown, edit/new buttons)                   |
| `style.css`              | Debug UI styles: setup form, controls, breakpoint markers (`.bp-marker`, `.bp-marker.pending`), panel, variables/stack, configuration modal |

### Configuration

| File                      | Role                                                                                                                        |
|---------------------------|-----------------------------------------------------------------------------------------------------------------------------|
| `SettingsService.java`    | Default settings: `debug.java.basePort`, `debug.java.backend`, `debug.gdb.path`, `debug.jdb.path`, `debug.attach.host/port` |
| `DefaultKeybindings.java` | Default key bindings for debug actions                                                                                      |

### Tests (server/src/test/java/com/jolt/debug/)

| File                    | Role                                                                                            |
|-------------------------|-------------------------------------------------------------------------------------------------|
| `DebugRecordsTest.java` | Unit tests for Breakpoint, DebugEvent, VariableInfo, DebugSession, DebugManager                 |
| `GdbMiParserTest.java`  | Unit tests for GDB MI parsing: fields, stopped events, variables, stack frames                  |
| `GdbDebuggerTest.java`  | Unit tests for GdbDebugger using RecordingGdb test double                                       |
| `JdbDebuggerTest.java`  | Unit tests for JdbDebugger: connector, stepping, breakpoints, EOF handling, pending breakpoints |
| `JdiDebuggerTest.java`  | Unit tests for JdiDebugger: socketConnector, sourceBasename, matchesSource                      |
| `JdiProbeTest.java`     | Integration probe: verifies JDI connectivity and basic operations                               |

## REST API Endpoints

| Method | Path                                   | Purpose                                                                            |
|--------|----------------------------------------|------------------------------------------------------------------------------------|
| POST   | `/api/debug/start`                     | Start a session (launch/attach mode); validates connection before session creation |
| POST   | `/api/debug/stop`                      | Stop and close a session                                                           |
| POST   | `/api/debug/breakpoint`                | Set breakpoint in active session; falls back to pending if session is dead         |
| POST   | `/api/debug/breakpoint/remove`         | Remove breakpoint by id                                                            |
| POST   | `/api/debug/breakpoint/pending`        | Add pending breakpoint (no session yet)                                            |
| POST   | `/api/debug/breakpoint/pending/remove` | Remove pending breakpoint                                                          |
| GET    | `/api/debug/breakpoint/pending`        | List pending breakpoints                                                           |
| POST   | `/api/debug/step`                      | Step (mode: over/into/out)                                                         |
| POST   | `/api/debug/continue`                  | Resume execution                                                                   |
| POST   | `/api/debug/pause`                     | Pause execution                                                                    |
| GET    | `/api/debug/variables`                 | Get variables at frame (query: sessionId, frame)                                   |
| GET    | `/api/debug/frames`                    | Get stack frames (query: sessionId)                                                |
| GET    | `/api/debug/evaluate`                  | Evaluate expression (query: sessionId, expr)                                       |
| GET    | `/api/debug/state`                     | Get session state (query: sessionId)                                               |
| GET    | `/api/debug/configs`                   | List saved debug configurations                                                    |
| POST   | `/api/debug/configs`                   | Create or update a debug configuration                                             |
| GET    | `/api/debug/configs/{id}`              | Get a specific configuration by id                                                 |
| DELETE | `/api/debug/configs/{id}`              | Delete a configuration by id                                                       |

## Settings

| Key                     | Default   | Purpose                                                                      |
|-------------------------|-----------|------------------------------------------------------------------------------|
| `debug.java.basePort`   | 5005      | Base JDWP port (auto-increments per session)                                 |
| `debug.java.backend`    | jdi       | Java backend: `jdi` (in-process JDI, default) or `jdb` (subprocess jdb tool) |
| `debug.gdb.path`        | gdb       | Path to GDB binary                                                           |
| `debug.jdb.path`        | jdb       | Path to JDB binary                                                           |
| `debug.attach.host`     | localhost | Remote JVM host for attach mode                                              |
| `debug.attach.port`     | 5005      | Remote JVM JDWP port for attach mode                                         |
| `debug.defaultStepMode` | over      | Default step mode                                                            |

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

| Key       | Action                 |
|-----------|------------------------|
| Ctrl+F8   | Toggle breakpoint      |
| F8        | Step over              |
| F7        | Step into              |
| Shift+F8  | Step out               |
| F9        | Resume                 |
| Ctrl+F9   | Pause                  |
| Shift+F10 | Run (open debug panel) |
| Shift+F9  | Stop                   |

## Change Impact Guide

When modifying the debugging system, here are the files to touch for each type of change:

| Change Type                 | Files to Modify                                                                                                                       |
|-----------------------------|---------------------------------------------------------------------------------------------------------------------------------------|
| Add new debug command       | `DebuggerBackend.java`, `JdiDebugger.java`, `JdbDebugger.java`, `GdbDebugger.java`, `DebugSession.java`, `ApiRoutes.java`, `debug.js` |
| Add new event type          | `DebugEvent.java`, backend(s), `WsHub.java`, `debug.js`                                                                               |
| Add new REST endpoint       | `ApiRoutes.java`, `debug.js`                                                                                                          |
| Add new setting             | `SettingsService.java`, `DebugManager.java` (if used), `index.html` (if UI)                                                           |
| Add new keybinding          | `DefaultKeybindings.java`, `keybindings.js`, `debug.js`                                                                               |
| Modify breakpoint behavior  | `Breakpoint.java`, `DebugSession.java`, `DebugManager.java`, backend(s), `debug.js`, `style.css`                                      |
| Modify JDI behavior         | `JdiDebugger.java`, `JdiValueFormatter.java`                                                                                          |
| Modify JDB parsing          | `JdbDebugger.java`                                                                                                                    |
| Modify GDB MI parsing       | `GdbMiParser.java`, `GdbDebugger.java`                                                                                                |
| Modify debug panel UI       | `debug.js`, `style.css`, `index.html`                                                                                                 |
| Modify debug setup form     | `index.html`, `debug.js`, `style.css`                                                                                                 |
| Modify debug configurations | `DebugConfigService.java`, `ApiRoutes.java`, `debug.js`, `index.html`, `style.css`                                                    |
| Modify session lifecycle    | `DebugManager.java`, `DebugSession.java`, `ApiRoutes.java`                                                                            |

## Testing Approach

- **Unit tests** use test doubles (RecordingGdb, RecordingJdb, MockBackend, TrackingBackend)
  that override `sendCommand`/`launchGdb` to avoid real subprocess I/O.
- **Parser tests** feed canned MI/JDB output strings and verify parsed results.
- **Session tests** use MockBackend to verify event callback wiring and breakpoint tracking.
- **Manager tests** verify pending breakpoint lifecycle and session registry.
- **JDI tests** verify pure-logic helpers (socketConnector, sourceBasename, matchesSource)
  without requiring a live debuggee.

Run tests: `TOOL:BUILD test` (Maven surefire).
