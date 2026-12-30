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

import com.jolt.api.SettingsService;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Registry and factory for debug sessions. Thread-safe.
 */
public class DebugManager {

  private final Map<String, DebugSession> sessions = new ConcurrentHashMap<>();
  private final List<Breakpoint> pendingBreakpoints = new CopyOnWriteArrayList<>();
  private final Path homeDir;
  private final SettingsService settings;
  private final AtomicInteger portCounter;

  public DebugManager(Path homeDir, SettingsService settings) {
    this.homeDir = homeDir.toAbsolutePath().normalize();
    this.settings = settings;

    int basePort = 5005; // default fallback
    if (settings != null) {
      Object val = settings.getSetting("debug.java.basePort");
      if (val instanceof Number n) basePort = n.intValue();
    }
    this.portCounter = new AtomicInteger(basePort);
  }

  /** Create a new debug session and start it (launch mode). */
  public DebugSession startSession(String language, String target, List<String> args) throws Exception {
    return startSession(language, target, args, -1);
  }

  /** Create a new debug session. If pid > 0, attach to that process; otherwise launch target. */
  public DebugSession startSession(String language, String target, List<String> args, int pid) throws Exception {
    return startSession(language, target, args, pid, null, -1);
  }

  /**
   * Create a new debug session. Resolution order:
   * remote attach (host+port) &gt; pid attach &gt; launch target.
   */
  public DebugSession startSession(String language, String target, List<String> args, int pid,
                                   String host, int port) throws Exception {
    return startSession(language, target, args, pid, host, port, null);
  }

  /**
   * Create a new debug session, optionally rooted at {@code cwd}. The working
   * directory becomes the debugger's source path so breakpoints like
   * "stop at File.java:N" resolve against the debuggee's sources.
   */
  public DebugSession startSession(String language, String target, List<String> args, int pid,
                                   String host, int port, String cwd) throws Exception {
    String id = UUID.randomUUID().toString();
    DebuggerBackend backend = createBackend(language, cwd);

    // Attempt connection first - only create session on success
    try {
      if (host != null && !host.isBlank() && port > 0) {
        backend.attachRemote(host, port);
      } else if (pid > 0) {
        backend.attach(pid);
      } else {
        // For launch mode, we need to start the target process
        // Create a temporary session to call start(), then register it
        DebugSession tempSession = new DebugSession(id, language.toLowerCase(), backend);
        tempSession.start(target, args);
        
        // Connection successful - register the session
        DebugSession session = new DebugSession(id, language.toLowerCase(), backend);
        sessions.put(id, session);
        
        // Apply any breakpoints that were set before this session existed
        applyPendingBreakpoints(session);
        
        return session;
      }
    } catch (Exception e) {
      // Connection failed - clean up backend and rethrow
      backend.close();
      throw e;
    }

    // For attach modes (remote/pid), connection succeeded
    DebugSession session = new DebugSession(id, language.toLowerCase(), backend);
    sessions.put(id, session);

    // Apply any breakpoints that were set before this session existed
    applyPendingBreakpoints(session);

    return session;
  }

  /**
   * Build the backend for a language, reading tool paths from settings. When
   * {@code cwd} is provided it becomes the debugger's working directory (and
   * source path); otherwise the project home directory is used.
   */
  private DebuggerBackend createBackend(String language, String cwd) {
    String workDir = (cwd != null && !cwd.isBlank()) ? cwd : homeDir.toString();
    if ("java".equalsIgnoreCase(language)) {
      int port = portCounter.getAndIncrement();
      String jdbPath = resolveSetting("debug.jdb.path", "jdb");
      return new JdbDebugger(port, workDir, jdbPath);
    }
    if ("cpp".equalsIgnoreCase(language) || "c".equalsIgnoreCase(language)) {
      String gdbPath = resolveSetting("debug.gdb.path", "gdb");
      return new GdbDebugger(gdbPath, workDir);
    }
    throw new IllegalArgumentException("Unsupported language: " + language);
  }

  /** Look up a session by id. Returns null if not found or if session is dead. */
  public DebugSession getSession(String id) {
    DebugSession session = sessions.get(id);
    if (session != null && !session.isAlive()) {
      // Clean up dead session
      sessions.remove(id);
      session.close();
    }
    return session;
  }

  /** Remove and close a session. */
  public void stopSession(String id) {
    DebugSession session = sessions.remove(id);
    if (session != null) session.close();
  }

  /** List all active session ids. */
  public Set<String> activeSessions() {
    return Set.copyOf(sessions.keySet());
  }

  // ─── Pending breakpoints (set before any session exists) ─────

  /**
   * Add a breakpoint to the pending list. These will be applied
   * to the next session that starts.
   * @return the pending breakpoint that was added
   */
  public Breakpoint addPendingBreakpoint(String filePath, int line) {
    String bpId = "pending-" + (pendingBreakpoints.size() + 1);
    Breakpoint bp = Breakpoint.create(bpId, filePath, line);
    pendingBreakpoints.add(bp);
    return bp;
  }

  /** Remove a pending breakpoint by id. Returns true if removed. */
  public boolean removePendingBreakpoint(String bpId) {
    return pendingBreakpoints.removeIf(bp -> bp.id().equals(bpId));
  }

  /** List all pending breakpoints. */
  public List<Breakpoint> pendingBreakpoints() {
    return List.copyOf(pendingBreakpoints);
  }

  /** Clear all pending breakpoints. */
  public void clearPendingBreakpoints() {
    pendingBreakpoints.clear();
  }

  /**
   * Apply all pending breakpoints to a session and clear the pending list.
   * Called internally when a new session starts.
   */
  private void applyPendingBreakpoints(DebugSession session) {
    if (pendingBreakpoints.isEmpty()) return;
    List<Breakpoint> toApply = List.copyOf(pendingBreakpoints);
    for (Breakpoint bp : toApply) {
      try {
        session.setBreakpoint(bp.filePath(), bp.line());
      } catch (Exception e) {
        // Log but continue — don't fail the session start for a single breakpoint
      }
    }
    pendingBreakpoints.removeAll(toApply);
  }

  /** Close all sessions (called on server shutdown). */
  public void shutdown() {
    for (var entry : sessions.entrySet()) {
      entry.getValue().close();
    }
    sessions.clear();
    pendingBreakpoints.clear();
  }

  // ─── Helpers ──────────────────────────────────────────────────

  /** Read a string setting from SettingsService, falling back to a default. */
  private String resolveSetting(String key, String fallback) {
    if (settings == null) return fallback;
    Object val = settings.getSetting(key);
    return val instanceof String s ? s : fallback;
  }

  /** Resolve a relative file path against the project root. */
  public Path resolvePath(String relativePath) {
    return homeDir.resolve(relativePath).normalize();
  }

  /** The project root directory. */
  public Path homeDir() { return homeDir; }
}