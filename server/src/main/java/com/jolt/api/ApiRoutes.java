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

package com.jolt.api;

import com.jolt.debug.Breakpoint;
import com.jolt.debug.DebugManager;
import com.jolt.debug.DebuggeeUnavailableException;
import com.jolt.debug.DebugSession;
import com.jolt.git.BlameService;
import com.jolt.git.GitService;
import com.jolt.index.EmbeddingService;
import com.jolt.index.LuceneIndexer;
import com.jolt.model.*;
import com.jolt.nav.CallGraph;
import com.jolt.nav.SymbolTable;
import com.jolt.nav.SymbolResolver;
import com.jolt.parse.FileWalker;
import com.jolt.parse.JavaParser;
import com.jolt.util.ApiError;
import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Wires up all REST endpoints on the Javalin instance. */
public class ApiRoutes {

  private static final Logger log = LoggerFactory.getLogger(ApiRoutes.class);

  private final SymbolTable symbolTable;
  private final SymbolResolver symbolResolver;
  private final LuceneIndexer indexer;
  private final Path homeDir;
  private final FeedbackService feedback;
  private final BlameService blameSvc;
  private final DashboardService dashboard;
  private EmbeddingService embedder; // nullable — null if model file missing
  private final CallGraph callGraph;
  private final GitService gitSvc;
  private final SettingsService settingsSvc;
  private final KeybindingsService keybindingsSvc;
  private final RecentFilesService recentSvc;
  private final ToolDetector toolDetector = new ToolDetector();
  private DebugManager debugMgr; // nullable — set via setDebugManager()
  private com.jolt.debug.DebugConfigService configSvc; // nullable — set via setDebugConfigService()
  private com.jolt.lint.LintService lintSvc; // lazy-init
  private WsHub wsHub; // nullable — set via setWsHub()

  public void setDebugManager(DebugManager mgr) { this.debugMgr = mgr; }
  public void setDebugConfigService(com.jolt.debug.DebugConfigService svc) { this.configSvc = svc; }

  public void setLintService(com.jolt.lint.LintService svc) { this.lintSvc = svc; }

  public void setWsHub(WsHub hub) { this.wsHub = hub; }

  private final boolean readonly;

  public ApiRoutes(SymbolTable symbolTable, LuceneIndexer indexer, Path homeDir, CallGraph callGraph, EmbeddingService embedder, boolean readonly) {
    this.symbolTable = symbolTable;
    this.indexer = indexer;
    this.homeDir = homeDir.toAbsolutePath().normalize();
    this.feedback = new FeedbackService(this.homeDir);
    this.blameSvc = new BlameService(this.homeDir);
    this.dashboard = new DashboardService(this.homeDir);
    this.callGraph = callGraph;
    this.symbolResolver = new SymbolResolver(symbolTable);
    this.gitSvc = new GitService(this.homeDir);
    this.settingsSvc = new SettingsService(this.homeDir);
    this.keybindingsSvc = new KeybindingsService();
    var store = new PrefsStore(this.homeDir);
    this.recentSvc = new RecentFilesService(store);
    this.embedder = embedder; // nullable — passed from ServerBootstrap
    this.readonly = readonly;
  }

  /** Register all routes on the given Javalin app. */
  public void register(Javalin app) {
    registerCoreRoutes(app);
    registerSearchRoutes(app);
    registerFileRoutes(app);
    registerNavigationRoutes(app);
    registerParseRoutes(app);
    registerGitReadRoutes(app);
    registerGitWriteRoutes(app);
    registerModelRoutes(app);
    registerBookmarkRoutes(app);
    registerFeedbackRoutes(app);
    registerSettingsRoutes(app);
    registerToolRoutes(app);
    registerDebugRoutes(app);
    registerLintRoutes(app);

    log.info("API routes registered");
  }

  // --- Core: Status & Dashboard ---

  private void registerCoreRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/status", ctx -> {
      Map<String, Object> status = Map.of(
          "classesIndexed", symbolTable.size(),
          "status", "ok"
      );
      ctx.json(status);
    });

    routes.get("/api/dashboard", ctx -> {
      int classes = symbolTable.size();
      int methods = 0;
      for (var cs : symbolTable.allClassSymbols()) {
        methods += cs.methods.size();
      }
      Map<String, Object> dash = dashboard.buildDashboard(classes, methods, classes);
      ctx.json(dash);
    });

    routes.get("/api/health", ctx -> {
      Map<String, Object> health = new LinkedHashMap<>();
      health.put("status", "ok");
      health.put("indexOpen", indexer.isOpen());
      health.put("gitAccessible", gitSvc.isAvailable());
      health.put("timestamp", System.currentTimeMillis());
      ctx.json(health);
    });

    routes.get("/api/index/stats", ctx -> {
      Map<String, Object> stats = new LinkedHashMap<>();
      stats.put("docCount", indexer.docCount());
      stats.put("classCount", symbolTable.size());
      stats.put("lastUpdate", indexer.lastUpdate());
      ctx.json(stats);
    });
  }

  // --- Search: Fuzzy, Suggest, Semantic ---

  private void registerSearchRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/search", ctx -> {
      String q = ctx.queryParam("q");
      if (q == null || q.isBlank()) { ctx.status(400).result("Missing 'q' parameter"); return; }

      SymbolKind kindFilter = null;
      String kindStr = ctx.queryParam("kind");
      if (kindStr != null && !kindStr.isBlank()) {
        try { kindFilter = SymbolKind.valueOf(kindStr.toUpperCase()); }
        catch (IllegalArgumentException e) { /* ignore invalid kind */ }
      }

      int maxResults = 50;
      try { maxResults = Integer.parseInt(ctx.queryParam("limit")); } catch (Exception ignored) {}

      // Read fuzzy maxEdits from settings (default 2)
      int maxEdits = 2;
      Object cfgEdits = settingsSvc.getSetting("search.fuzzy.maxEdits");
      if (cfgEdits instanceof Number n) { maxEdits = Math.max(0, Math.min(3, n.intValue())); }

      boolean caseSensitive = "1".equals(ctx.queryParam("cs"));
      boolean wholeWord = "1".equals(ctx.queryParam("ww"));

      List<SearchHit> hits;
      try {
        hits = indexer.search(q, kindFilter, maxResults, maxEdits, caseSensitive, wholeWord);
      } catch (Exception e) {
        log.error("Search failed: {}", e.getMessage());
        ApiError.internal(ctx, e);
        return;
      }

      // Relativize absolute filePaths against homeDir for consistent tab matching
      List<SearchHit> relativized = hits.stream().map(h -> {
        Path fp = Path.of(h.filePath());
        if (fp.isAbsolute() && fp.startsWith(homeDir)) {
          String rel = homeDir.relativize(fp).toString();
          return new SearchHit(h.id(), h.kind(), h.name(), h.qualifiedName(), rel, h.lineStart(), h.score());
        }
        return h;
      }).toList();

      ctx.json(relativized);
    });

    routes.get("/api/search/suggest", ctx -> {
      String q = ctx.queryParam("q");
      if (q == null || q.isBlank()) { ctx.json(List.of()); return; }

      int limit = 10; // default, overridable via settings
      try { limit = Integer.parseInt(ctx.queryParam("limit")); } catch (Exception ignored) {}

      // Read limit from settings if no explicit param
      if (ctx.queryParam("limit") == null) {
        Object cfgLimit = settingsSvc.getSetting("search.suggest.limit");
        if (cfgLimit instanceof Number n) { limit = n.intValue(); }
      }

      try {
        List<SearchHit> hits = indexer.suggest(q, limit);
        ctx.json(hits);
      } catch (Exception e) {
        log.error("Suggest failed: {}", e.getMessage());
        ApiError.internal(ctx, e);
      }
    });

    routes.get("/api/search/semantic", ctx -> {
      String q = ctx.queryParam("q");
      if (q == null || q.isBlank()) { ctx.status(400).result("Missing 'q' parameter"); return; }

      if (embedder == null) {
        ApiError.send(ctx, 503, "UNAVAILABLE",
            "Semantic search unavailable — embedding model not loaded",
            "Place all-MiniLM-L6-v2.onnx in .jolt/models/");
        return;
      }

      int limit = 20;
      try { limit = Integer.parseInt(ctx.queryParam("limit")); } catch (Exception ignored) {}

      try {
        float[] queryVec = embedder.embed(q);
        List<SearchHit> hits = indexer.searchSemantic(queryVec, limit);
        ctx.json(hits);
      } catch (Exception e) {
        log.error("Semantic search failed: {}", e.getMessage());
        ApiError.internal(ctx, e);
      }
    });
  }

  // --- File: Content, Structure, Tree ---

  private void registerFileRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/file", ctx -> {
      String path = ctx.queryParam("path");
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }

      Path filePath = homeDir.resolve(path).normalize();

      if (!filePath.startsWith(homeDir)) { ctx.status(403).result("Access denied"); return; }

      if (!Files.exists(filePath)) { ctx.status(404).result("File not found: " + path); return; }
      if (!Files.isRegularFile(filePath)) { ctx.status(400).result("Not a file: " + path); return; }

      int startLine = 1;
      int endLine = Integer.MAX_VALUE;
      String startStr = ctx.queryParam("start");
      if (startStr != null) { try { startLine = Math.max(1, Integer.parseInt(startStr)); } catch (NumberFormatException ignored) {} }
      String endStr = ctx.queryParam("end");
      if (endStr != null) { try { endLine = Integer.parseInt(endStr); } catch (NumberFormatException ignored) {} }

      List<String> allLines = Files.readAllLines(filePath);

      int fromIdx = Math.min(startLine - 1, allLines.size());
      int toIdx = Math.min(endLine, allLines.size());

      recentSvc.recordRecentFile(path);

      Map<String, Object> response = Map.of(
          "path", path,
          "totalLines", allLines.size(),
          "content", String.join("\n", allLines.subList(fromIdx, toIdx)),
          "language", detectLanguage(path)
      );

      ctx.json(response);
    });

    routes.get("/api/file/structure", ctx -> {
      String path = ctx.queryParam("path");
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }

      Path filePath = homeDir.resolve(path).normalize();
      if (!filePath.startsWith(homeDir)) { ctx.status(403).result("Access denied"); return; }
      if (!Files.exists(filePath)) { ctx.status(404).result("File not found: " + path); return; }

      try {
        var svc = new com.jolt.parse.JavaParserService(filePath);
        var types = svc.parseFile();

        List<Map<String, Object>> outline = new ArrayList<>();
        for (var cs : types) {
          Map<String, Object> cls = new LinkedHashMap<>();
          cls.put("name", cs.name);
          cls.put("kind", cs.kind.name());
          cls.put("line", cs.lineStart);

          List<Map<String, Object>> members = new ArrayList<>();
          for (var fs : cs.fields.values()) {
            members.add(Map.of("name", fs.name(), "kind", "FIELD", "line", 0));
          }
          for (var ms : cs.methods.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", ms.name() + "()");
            m.put("kind", "METHOD");
            m.put("line", ms.lineStart());
            m.put("lineEnd", ms.lineEnd());
            m.put("fqn", ms.fqn());
            members.add(m);
          }
          cls.put("members", members);
          outline.add(cls);
        }

        ctx.json(outline);
      } catch (Exception e) {
        log.error("File structure failed: {}", e.getMessage());
        ApiError.internal(ctx, e);
      }
    });

    routes.get("/api/file/tree", ctx -> {
      String path = ctx.queryParam("path");
      Path dirPath = homeDir.resolve(path != null ? path : "").normalize();

      if (!dirPath.startsWith(homeDir)) { ctx.status(403).result("Access denied"); return; }

      if (!Files.exists(dirPath) || !Files.isDirectory(dirPath)) {
        ctx.status(404).json(Map.of("error", "Directory not found")); return;
      }

      try (var stream = Files.list(dirPath)) {
        var entries = stream.sorted((a, b) -> {
          boolean aDir = Files.isDirectory(a);
          boolean bDir = Files.isDirectory(b);
          if (aDir && !bDir) return -1;
          if (!aDir && bDir) return 1;
          return a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString());
        }).map(p -> Map.<String, Object>of(
            "name", p.getFileName().toString(),
            "type", Files.isDirectory(p) ? "directory" : "file",
            "path", homeDir.relativize(p).toString()
        )).toList();

        ctx.json(entries);
      } catch (Exception e) {
        log.error("File tree failed for {}: {}", path, e.getMessage());
        ApiError.internal(ctx, e);
      }
    });
  }

  // --- Navigation: Definition, Hierarchy, References, Call Graph ---

  private void registerNavigationRoutes(Javalin app) {
    var routes = app.unsafe.routes;
    routes.get("/api/nav/target", ctx -> {
      String path = ctx.queryParam("path");
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }
      int line = 1;
      try { line = Integer.parseInt(ctx.queryParam("line")); } catch (Exception ignored) {}
      int col = 1;
      try { col = Integer.parseInt(ctx.queryParam("col")); } catch (Exception ignored) {}

      String lineText = "";
      try {
        var all = Files.readAllLines(homeDir.resolve(path));
        if (line >= 1 && line <= all.size()) { lineText = all.get(line - 1); }
      } catch (IOException e) {
        log.debug("Could not read line text for {}: {}", path, e.getMessage());
      }

      var target = symbolResolver.resolve(path, line, col, lineText);
      Map<String, Object> response = new LinkedHashMap<>();
      response.put("kind", target.kind().name());
      response.put("fqn", target.fqn());
      response.put("name", target.name());
      response.put("filePath", target.filePath());
      response.put("line", target.line());
      response.put("ambiguous", target.ambiguous());
      response.put("candidates", target.candidates());
      ctx.json(response);
    });

    routes.get("/api/definition", ctx -> {
      String symbol = ctx.queryParam("symbol");
      if (symbol == null || symbol.isBlank()) { ctx.status(400).result("Missing 'symbol' parameter"); return; }

      var optCs = symbolTable.findDefinition(symbol);
      if (optCs.isEmpty()) { ctx.status(404).json(Map.of("error", "Symbol not found: " + symbol)); return; }

      ClassSymbol cs = optCs.get();

      List<Map<String, Object>> members = new java.util.ArrayList<>();
      for (var entry : cs.methods.entrySet()) {
        MethodSymbol ms = entry.getValue();
        members.add(Map.of(
            "name", ms.name(), "kind", "METHOD",
            "lineStart", ms.lineStart(), "signature", ms.signature()
        ));
      }
      for (var entry : cs.fields.entrySet()) {
        FieldSymbol fs = entry.getValue();
        members.add(Map.of(
            "name", fs.name(), "kind", "FIELD",
            "lineStart", fs.lineStart(), "type", fs.type()
        ));
      }

      Map<String, Object> response = Map.of(
          "symbol", cs.fqn,
          "kind", cs.kind.name(),
          "filePath", cs.filePath,
          "lineStart", cs.lineStart,
          "superClass", cs.superClass != null ? cs.superClass : "",
          "members", members
      );

      ctx.json(response);
    });

    routes.get("/api/hierarchy", ctx -> {
      String cls = ctx.queryParam("class");
      if (cls == null || cls.isBlank()) { ctx.status(400).result("Missing 'class' parameter"); return; }

      var optCs = symbolTable.findDefinition(cls);
      if (optCs.isEmpty()) { ctx.status(404).json(Map.of("error", "Class not found: " + cls)); return; }

      ClassSymbol target = optCs.get();

      List<String> superChain = symbolTable.getSuperChain(cls);
      List<ClassSymbol> subTypes = symbolTable.getSubTypes(cls);

      Map<String, Object> response = Map.of(
          "class", cls,
          "superClasses", superChain,
          "interfaces", target.interfaces,
          "subTypes", subTypes.stream().map(cs -> cs.fqn).toList()
      );

      ctx.json(response);
    });

    routes.get("/api/references", ctx -> {
      String symbol = ctx.queryParam("symbol");
      if (symbol == null || symbol.isBlank()) { ctx.status(400).result("Missing 'symbol' parameter"); return; }

      var refs = symbolTable.findReferences(symbol);

      List<Map<String, Object>> refList = refs.stream()
          .map(r -> Map.<String, Object>of("filePath", r.filePath(), "line", r.line()))
          .toList();

      ctx.json(refList);
    });

    routes.get("/api/call-graph", ctx -> {
      String method = ctx.queryParam("method");
      if (method == null || method.isBlank()) { ctx.status(400).result("Missing 'method' parameter"); return; }

      int depth = 3; // default depth limit
      try { depth = Integer.parseInt(ctx.queryParam("depth")); } catch (Exception ignored) {}
      depth = Math.min(depth, 10); // cap at 10 to prevent runaway traversal

      List<CallEdge> edges = callGraph.traverse(method, depth);

      List<Map<String, Object>> edgeList = edges.stream()
          .map(e -> Map.<String, Object>of(
              "caller", e.callerFqn(),
              "callee", e.calleeName(),
              "receiver", e.calleeReceiver(),
              "line", e.line()
          ))
          .toList();

      Map<String, Object> response = Map.of(
          "method", method,
          "depth", depth,
          "edgeCount", edgeList.size(),
          "edges", edgeList
      );

      ctx.json(response);
    });

    routes.get("/api/call-graph/callers", ctx -> {
      String method = ctx.queryParam("method");
      if (method == null || method.isBlank()) { ctx.status(400).result("Missing 'method' parameter"); return; }

      // Extract just the method name (after # if present)
      String methodName = method.contains("#") ? method.substring(method.indexOf('#') + 1) : method;

      Set<String> callers = callGraph.getCallers(methodName);

      ctx.json(Map.of(
          "method", method,
          "callers", callers.stream().toList()
      ));
    });

    routes.get("/api/call-hierarchy", ctx -> {
      String method = ctx.queryParam("method");
      if (method == null || method.isBlank()) { ctx.status(400).result("Missing 'method' parameter"); return; }

      int depth = 3;
      try { depth = Integer.parseInt(ctx.queryParam("depth")); } catch (Exception ignored) {}
      depth = Math.min(depth, 10);

      // Resolve root method info
      Map<String, Object> rootInfo = resolveMethodInfo(method);

      // Get direct callers
      String methodName = method.contains("#") ? method.substring(method.indexOf('#') + 1) : method;
      Set<String> callerFqns = callGraph.getCallers(methodName);

      List<Map<String, Object>> callers = new ArrayList<>();
      for (String cfqn : callerFqns) {
        Map<String, Object> ci = resolveMethodInfo(cfqn);
        ci.put("fqn", cfqn);
        callers.add(ci);
      }

      // Get direct callees (depth-1 traversal)
      List<CallEdge> callees = callGraph.getCallees(method);

      List<Map<String, Object>> calleeList = new ArrayList<>();
      for (CallEdge edge : callees) {
        String calleeFqn = resolveCalleeFqn(edge);
        Map<String, Object> ci = resolveMethodInfo(calleeFqn != null ? calleeFqn : edge.calleeName());
        ci.put("fqn", calleeFqn != null ? calleeFqn : edge.calleeName());
        ci.put("callLine", edge.line());
        ci.put("receiver", edge.calleeReceiver());
        calleeList.add(ci);
      }

      Map<String, Object> response = new LinkedHashMap<>();
      response.put("method", method);
      response.put("root", rootInfo);
      response.put("callers", callers);
      response.put("callees", calleeList);
      response.put("depth", depth);

      ctx.json(response);
    });
  }

  /** Resolve a method FQN (e.g. "com.foo.Bar#doWork") to file/line info. */
  private Map<String, Object> resolveMethodInfo(String methodFqn) {
    Map<String, Object> info = new LinkedHashMap<>();
    info.put("fqn", methodFqn);
    info.put("filePath", "");
    info.put("line", 0);
    info.put("lineEnd", 0);

    if (methodFqn == null || methodFqn.isBlank()) return info;

    // Split into class FQN and method name
    String classFqn;
    String methodName;
    int hashIdx = methodFqn.lastIndexOf('#');
    if (hashIdx > 0) {
      classFqn = methodFqn.substring(0, hashIdx);
      methodName = methodFqn.substring(hashIdx + 1);
    } else {
      classFqn = methodFqn;
      methodName = null;
    }

    var clsOpt = symbolTable.findDefinition(classFqn);
    if (clsOpt.isEmpty()) return info;

    ClassSymbol cls = clsOpt.get();
    info.put("filePath", cls.filePath);

    if (methodName != null) {
      // Try to find the method in the class
      MethodSymbol ms = cls.methods.get(methodName);
      if (ms != null) {
        info.put("line", ms.lineStart());
        info.put("lineEnd", ms.lineEnd());
        info.put("signature", ms.signature());
        return info;
      }
      // Try with parentheses suffix (overloads stored as "name(params)")
      for (var entry : cls.methods.entrySet()) {
        if (entry.getKey().startsWith(methodName)) {
          MethodSymbol m = entry.getValue();
          info.put("line", m.lineStart());
          info.put("lineEnd", m.lineEnd());
          info.put("signature", m.signature());
          return info;
        }
      }
    }

    // Fallback: class-level line
    info.put("line", cls.lineStart);
    info.put("lineEnd", cls.lineEnd);
    return info;
  }

  /** Try to resolve a CallEdge's callee to a full method FQN. */
  private String resolveCalleeFqn(CallEdge edge) {
    if (edge.calleeReceiver() != null && !edge.calleeReceiver().isEmpty()) {
      return edge.calleeReceiver() + "#" + edge.calleeName();
    }
    return null;
  }

  // --- Parse: JSP, Spring XML ---

  private void registerParseRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/jsp/parse", ctx -> {
      String path = ctx.queryParam("path");
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }

      Path filePath = homeDir.resolve(path).normalize();
      if (!filePath.startsWith(homeDir)) { ctx.status(403).result("Access denied"); return; }
      if (!Files.exists(filePath)) { ctx.status(404).result("File not found: " + path); return; }

      var jspParser = new com.jolt.parse.JspParser();
      var result = jspParser.parse(filePath);

      List<Map<String, Object>> elemList = result.elements().stream()
          .map(e -> Map.<String, Object>of(
              "type", e.type(), "content", e.content(), "line", e.line(), "name", e.name()
          ))
          .toList();

      Map<String, Object> response = Map.of(
          "path", path,
          "elements", elemList,
          "includedFiles", result.includedFiles(),
          "tagLibUris", result.tagLibUris()
      );

      ctx.json(response);
    });

    routes.get("/api/spring/beans", ctx -> {
      String path = ctx.queryParam("path");
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }

      Path filePath = homeDir.resolve(path).normalize();
      if (!filePath.startsWith(homeDir)) { ctx.status(403).result("Access denied"); return; }
      if (!Files.exists(filePath)) { ctx.status(404).result("File not found: " + path); return; }

      var springParser = new com.jolt.parse.SpringXmlParser();
      var config = springParser.parse(filePath);

      List<Map<String, Object>> beanList = config.beans().stream()
          .map(b -> Map.<String, Object>of(
              "id", b.id(), "class", b.className(), "scope", b.scope(),
              "dependsOn", b.dependsOn()
          ))
          .toList();

      Map<String, Object> response = Map.of(
          "path", path,
          "beans", beanList,
          "componentScanPaths", config.componentScanPaths(),
          "imports", config.importedFiles()
      );

      ctx.json(response);
    });
  }

  // --- Git Read: Blame, Diff, Branches, Stats, Commits ---

  private void registerGitReadRoutes(Javalin app) {
    registerBlameRoute(app);
    registerGitDiffRoutes(app);
    registerGitBranchRoutes(app);
    registerGitStatusRoutes(app);
    registerGitCommitRoutes(app);
  }

  private void registerBlameRoute(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/blame", ctx -> {
      String path = ctx.queryParam("path");
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }

      int startLine = 1;
      int endLine = Integer.MAX_VALUE;
      String startStr = ctx.queryParam("start");
      if (startStr != null) { try { startLine = Math.max(1, Integer.parseInt(startStr)); } catch (NumberFormatException ignored) {} }
      String endStr = ctx.queryParam("end");
      if (endStr != null) { try { endLine = Integer.parseInt(endStr); } catch (NumberFormatException ignored) {} }

      Path filePath = homeDir.resolve(path).normalize();
      if (!filePath.startsWith(homeDir)) { ctx.status(403).result("Access denied"); return; }
      if (!Files.exists(filePath)) { ctx.status(404).result("File not found: " + path); return; }

      try {
        List<BlameLine> lines = blameSvc.blame(path, startLine, endLine);
        ctx.json(lines);
      } catch (IOException e) {
        log.error("Blame failed for {}: {}", path, e.getMessage());
        ApiError.internal(ctx, e);
      }
    });
  }

  private void registerGitDiffRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/git/diff", ctx -> {
      String from = ctx.queryParam("from"); // optional — if null, diff commit vs parent
      String to = ctx.queryParam("to");     // required — the commit to diff at

      if (to == null || to.isBlank()) { ctx.status(400).result("Missing 'to' parameter"); return; }

      List<Map<String, Object>> diffs = gitSvc.diff(from, to);
      ctx.json(diffs);
    });

    routes.get("/api/git/file-diff", ctx -> {
      String from = ctx.queryParam("from");
      String to = ctx.queryParam("to");
      String path = ctx.queryParam("path");

      if (to == null || to.isBlank()) { ctx.status(400).result("Missing 'to' parameter"); return; }
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }

      String diffContent = gitSvc.fileDiff(from, to, path);
      ctx.json(Map.of("path", path, "diff", diffContent));
    });
  }

  private void registerGitBranchRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/git/branches", ctx -> {
      List<Map<String, Object>> branches = gitSvc.branches();
      ctx.json(branches);
    });

    routes.post("/api/git/checkout", ctx -> {
      String branch = ctx.body();
      if (branch == null || branch.isBlank()) { ctx.status(400).result("Missing branch name"); return; }
      try {
        String current = gitSvc.checkoutBranch(branch);
        ctx.json(Map.of("branch", current));
      } catch (Exception e) {
        ctx.status(409).json(Map.of("error", e.getMessage()));
      }
    });
  }

  private void registerGitStatusRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/git/stats", ctx -> {
      Map<String, Object> stats = gitSvc.stats();
      ctx.json(stats);
    });

    routes.get("/api/git/status", ctx -> {
      boolean includeUntracked = "true".equals(ctx.queryParam("untracked"));
      List<Map<String, String>> status = gitSvc.workingTreeStatus(includeUntracked);
      ctx.json(status);
    });

    routes.get("/api/git/config", ctx -> {
      Map<String, String> config = gitSvc.gitUserConfig();
      ctx.json(config);
    });

    routes.get("/api/git/dirty-diff", ctx -> {
      String path = ctx.queryParam("path");
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }
      String diff = gitSvc.workingTreeDiff(path);
      ctx.contentType("text/plain").result(diff);
    });

    routes.post("/api/git/add", ctx -> {
      String path = ctx.queryParam("path");
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }
      boolean ok = gitSvc.stageFile(path);
      ctx.status(ok ? 200 : 500).json(Map.of("ok", ok));
    });
  }

  private void registerGitCommitRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/git/commits", ctx -> {
      String branch = ctx.queryParam("branch");
      String author = ctx.queryParam("author");
      String from = ctx.queryParam("from");
      String to = ctx.queryParam("to");

      int page = 0, size = 25;
      try { page = Math.max(0, Integer.parseInt(ctx.queryParam("page"))); } catch (Exception ignored) {}
      try { size = Math.min(100, Math.max(1, Integer.parseInt(ctx.queryParam("size")))); } catch (Exception ignored) {}

      Map<String, Object> result = gitSvc.commitsPaginated(branch, author, from, to, page, size);
      ctx.json(result);
    });

    routes.get("/api/git/activity", ctx -> {
      int year = java.time.Year.now().getValue();
      try { year = Integer.parseInt(ctx.queryParam("year")); } catch (Exception ignored) {}

      List<Map<String, Object>> cells = gitSvc.activity(year);
      ctx.json(Map.of("year", year, "cells", cells));
    });

    routes.get("/api/git/commit/enhanced", ctx -> {
      String hash = ctx.queryParam("hash");
      if (hash == null || hash.isBlank()) { ctx.status(400).result("Missing 'hash' parameter"); return; }

      Map<String, Object> detail = gitSvc.commitDetailEnhanced(hash);
      if (detail.containsKey("error")) { ctx.status(404).json(detail); return; }
      ctx.json(detail);
    });

    routes.get("/api/git/commit/raw", ctx -> {
      String hash = ctx.queryParam("hash");
      String path = ctx.queryParam("path");

      if (hash == null || hash.isBlank()) { ctx.status(400).result("Missing 'hash' parameter"); return; }
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }

      String content = gitSvc.rawFileAtCommit(hash, path);
      if (content == null) { ctx.status(404).result("File not found at commit: " + path); return; }

      // Set content type based on extension
      String ct = "text/plain";
      String lower = path.toLowerCase();
      if (lower.endsWith(".png")) ct = "image/png";
      else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) ct = "image/jpeg";
      else if (lower.endsWith(".gif")) ct = "image/gif";
      else if (lower.endsWith(".svg")) ct = "image/svg+xml";

      ctx.contentType(ct);
      ctx.result(content);
    });

    routes.get("/api/git/commit/patch", ctx -> {
      String hash = ctx.queryParam("hash");
      if (hash == null || hash.isBlank()) { ctx.status(400).result("Missing 'hash' parameter"); return; }

      String patch = gitSvc.generatePatch(hash);
      ctx.contentType("text/plain");
      ctx.header("Content-Disposition", "attachment; filename=" + hash.substring(0, Math.min(8, hash.length())) + ".patch");
      ctx.result(patch);
    });
  }

  // --- Git Write: Stage, Commit, Push, Pull (disabled in readonly mode) ---

  private void registerGitWriteRoutes(Javalin app) {
    if (readonly) return;

    var routes = app.unsafe.routes;
    var audit = new GitAuditLog(homeDir);

    routes.post("/api/git/stage-all", ctx -> {
      boolean trackedOnly = "true".equals(ctx.queryParam("trackedOnly"));
      boolean ok = trackedOnly ? gitSvc.stageAllTracked() : gitSvc.stageAll();
      if (ok) audit.log(trackedOnly ? "STAGE_ALL_TRACKED" : "STAGE_ALL", null);
      ctx.status(ok ? 200 : 500).json(Map.of("ok", ok));
    });

    routes.post("/api/git/unstage", ctx -> {
      String path = ctx.queryParam("path");
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }
      boolean ok = gitSvc.unstageFile(path);
      if (ok) audit.log("UNSTAGE", path);
      ctx.status(ok ? 200 : 500).json(Map.of("ok", ok));
    });

    routes.post("/api/git/commit", ctx -> {
      String body = ctx.body();
      String message = null, authorName = null, authorEmail = null;

      try {
        var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
        message = node.has("message") ? node.get("message").asText() : null;
        authorName = node.has("authorName") ? node.get("authorName").asText() : null;
        authorEmail = node.has("authorEmail") ? node.get("authorEmail").asText() : null;
      } catch (Exception e) { /* fall through */ }

      if (message == null || message.isBlank()) { ctx.status(400).result("Missing 'message' field"); return; }

      String hash = gitSvc.commit(message, authorName, authorEmail);
      if (hash == null) { ApiError.send(ctx, 500, "INTERNAL", "Commit failed"); return; }

      audit.log("COMMIT", hash);
      ctx.json(Map.of("hash", hash));
    });

    routes.get("/api/git/remotes", ctx -> {
      List<String> remotes = gitSvc.remotes();
      ctx.json(remotes);
    });

    routes.post("/api/git/push", ctx -> {
      String body = ctx.body();
      String remote = null, branch = null;

      try {
        var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
        remote = node.has("remote") ? node.get("remote").asText() : null;
        branch = node.has("branch") ? node.get("branch").asText() : null;
      } catch (Exception e) { /* fall through */ }

      if (remote == null || remote.isBlank()) { ctx.status(400).result("Missing 'remote' field"); return; }

      boolean ok = gitSvc.push(remote, branch);
      if (ok) audit.log("PUSH", remote + (branch != null ? "/" + branch : ""));
      ctx.status(ok ? 200 : 500).json(Map.of("ok", ok));
    });

    routes.post("/api/git/pull", ctx -> {
      String body = ctx.body();
      String remote = null, branch = null;

      try {
        var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
        remote = node.has("remote") ? node.get("remote").asText() : null;
        branch = node.has("branch") ? node.get("branch").asText() : null;
      } catch (Exception e) { /* fall through */ }

      if (remote == null || remote.isBlank()) { ctx.status(400).result("Missing 'remote' field"); return; }

      boolean ok = gitSvc.pull(remote, branch);
      if (ok) audit.log("PULL", remote + (branch != null ? "/" + branch : ""));
      ctx.status(ok ? 200 : 500).json(Map.of("ok", ok));
    });
  }

  // --- Model Management ---

  private void registerModelRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/models", ctx -> {
      try {
        Path joltDir = homeDir.resolve(".jolt");
        if (!Files.exists(joltDir)) { ctx.json(List.of()); return; }
        List<String> models = new ArrayList<>();
        Files.walk(joltDir, 3).filter(p -> p.toString().endsWith(".onnx"))
          .forEach(p -> models.add(joltDir.relativize(p).toString()));
        ctx.json(models);
      } catch (Exception e) { ApiError.internal(ctx, e); }
    });

    routes.post("/api/models/select", ctx -> {
      String file = ctx.body();
      if (file == null || file.isBlank()) { ctx.status(400).result("Missing model path"); return; }
      try {
        Path joltBase = homeDir.resolve(".jolt").normalize();
        Path modelPath = joltBase.resolve(file).normalize();
        if (!modelPath.startsWith(joltBase)) { ctx.status(403).result("Access denied"); return; }
        if (!Files.exists(modelPath)) { ctx.status(404).json(Map.of("error", "File not found: " + file)); return; }
        if (embedder != null) embedder.close();
        this.embedder = new EmbeddingService(modelPath);

        // Trigger async re-index so the HTTP response returns immediately
        Thread reindexThread = new Thread(() -> {
          try {
            log.info("Re-indexing all files with model: {}", file);
            reindexAll();
            log.info("Re-index complete");
          } catch (Exception e) {
            log.error("Re-index failed: {}", e.getMessage(), e);
          }
        }, "jolt-reindex");
        reindexThread.setDaemon(true);
        reindexThread.start();

        ctx.json(Map.of("model", file, "status", "loaded", "reindexing", true));
      } catch (Exception e) { ApiError.internal(ctx, e); }
    });
  }

  // --- Bookmarks, Recent Files, Search History ---

  private void registerBookmarkRoutes(Javalin app) {
    var routes = app.unsafe.routes;
    var store = new PrefsStore(homeDir);
    var bookmarksSvc = new BookmarksService(store);
    var searchSvc = new SearchHistoryService(store);

    routes.get("/api/bookmarks", ctx -> {
      ctx.json(bookmarksSvc.getBookmarks());
    });

    routes.post("/api/bookmarks", ctx -> {
      try {
        var body = ctx.bodyAsClass(Map.class);
        String path = (String) body.get("path");
        int line = ((Number) body.getOrDefault("line", 0)).intValue();
        String label = (String) body.get("label");

        if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path'"); return; }

        Map<String, Object> bm = bookmarksSvc.addBookmark(path, line, label);
        ctx.status(201).json(bm);
      } catch (Exception e) {
        log.error("[BOOKMARKS] POST failed: {}", e.getMessage(), e);
        ApiError.internal(ctx, e);
      }
    });

    routes.delete("/api/bookmarks", ctx -> {
      try {
        String path = ctx.queryParam("path");
        int line = 0;
        try { line = Integer.parseInt(ctx.queryParam("line")); } catch (Exception ignored) {}

        if (path == null) { ctx.status(400).result("Missing 'path'"); return; }

        boolean removed = bookmarksSvc.removeBookmark(path, line);
        if (removed) { ctx.json(Map.of("ok", true)); }
        else { ctx.status(404).json(Map.of("ok", false)); }
      } catch (Exception e) {
        log.error("[BOOKMARKS] DELETE failed: {}", e.getMessage(), e);
        ApiError.internal(ctx, e);
      }
    });

    routes.get("/api/recent", ctx -> {
      ctx.json(recentSvc.getRecentFiles());
    });

    routes.get("/api/search/history", ctx -> {
      ctx.json(searchSvc.getSearchHistory());
    });
  }

  // --- Feedback ---

  private void registerFeedbackRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.post("/api/feedback", ctx -> {
      try {
        var body = ctx.bodyAsClass(Map.class);
        String page = (String) body.getOrDefault("page", "unknown");
        String file = (String) body.get("file");
        String message = (String) body.get("message");

        if (message == null || message.isBlank()) {
          ctx.status(400).json(Map.of("error", "Message is required")); return;
        }

        Map<String, Object> entry = feedback.record(page, file, message);
        ctx.status(201).json(entry);

      } catch (Exception e) {
        log.error("Feedback write failed: {}", e.getMessage());
        ApiError.internal(ctx, e);
      }
    });

    routes.post("/api/feedback/complete", ctx -> {
      try {
        var body = ctx.bodyAsClass(Map.class);
        String page = (String) body.getOrDefault("page", "unknown");
        String file = (String) body.get("file");
        String message = (String) body.get("message");

        if (message == null || message.isBlank()) {
          ctx.status(400).json(Map.of("error", "Message is required")); return;
        }

        Map<String, Object> entry = feedback.markCompleted(page, file, message);
        ctx.status(201).json(entry);

      } catch (Exception e) {
        log.error("Feedback complete write failed: {}", e.getMessage());
        ApiError.internal(ctx, e);
      }
    });
  }

  // --- Settings & Keybindings ---

  private void registerSettingsRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/settings", ctx -> {
      ctx.json(settingsSvc.getSettings());
    });

    routes.put("/api/settings", ctx -> {
      try {
        @SuppressWarnings("unchecked")
        Map<String, Object> body = ctx.bodyAsClass(Map.class);
        Map<String, Object> updated = settingsSvc.updateSettings(body);
        ctx.json(updated);
      } catch (Exception e) {
        log.error("Settings update failed: {}", e.getMessage());
        ApiError.internal(ctx, e);
      }
    });

    routes.get("/api/keybindings", ctx -> {
      String mode = ctx.queryParam("mode");
      if (mode == null || mode.isBlank()) { mode = "default"; }

      Map<String, Object> result = keybindingsSvc.getKeybindings(mode);

      // Check for error response (unknown mode)
      if (result.containsKey("error")) {
        ctx.status(400).json(result);
        return;
      }

      // Include available modes for convenience
      Map<String, Object> response = new java.util.LinkedHashMap<>(result);
      response.put("availableModes", keybindingsSvc.availableModes());
      ctx.json(response);
    });
  }

  // --- Tools ---

  private void registerToolRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/tools", ctx -> {
      ctx.json(toolDetector.detectAll());
    });
  }

  // --- Debug ---

  private void registerDebugRoutes(Javalin app) {
    registerDebugSessionRoutes(app);
    registerDebugControlRoutes(app);
    registerDebugInspectRoutes(app);
  }

  private void registerDebugSessionRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.post("/api/debug/start", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      Map<String, Object> body = ctx.bodyAsClass(Map.class);
      String language = body.getOrDefault("language", "java").toString();
      String target = body.getOrDefault("target", "").toString();
      String mode = body.getOrDefault("mode", "launch").toString();
      String host = body.getOrDefault("host", "").toString();
      int port = body.get("port") instanceof Number n ? n.intValue() : -1;
      int pid = body.get("pid") instanceof Number n ? n.intValue() : -1;
      String cwd = body.getOrDefault("cwd", "").toString();
      @SuppressWarnings("unchecked")
      List<String> args = (List<String>) body.getOrDefault("args", List.of());

      boolean attachMode = "attach".equalsIgnoreCase(mode);
      if (attachMode) {
        if (host.isBlank() || port <= 0) {
          ctx.status(400).json(Map.of("error", "Missing 'host'/'port' for attach mode"));
          return;
        }
      } else if (pid <= 0 && target.isBlank()) {
        ctx.status(400).json(Map.of("error", "Missing 'target' (or 'pid'/'host'+'port' for attach mode)"));
        return;
      }

      try {
        DebugSession session = debugMgr.startSession(language, target, args, pid, host, port, cwd);
        // Seed the session with the configuration's stored breakpoints so a saved
        // setup re-runs with the breakpoints it was defined with.
        String configId = body.getOrDefault("configId", "").toString();
        if (!configId.isBlank() && configSvc != null) {
          var cfg = configSvc.get(configId);
          if (cfg != null) {
            for (var bp : cfg.breakpoints()) {
              try {
                session.setBreakpoint(bp.filePath(), bp.line());
              } catch (Exception ignored) {
                // A breakpoint that cannot be armed must not abort the session start.
              }
            }
          }
        }
        // Push debug events (breakpoint hits, step completions, termination) to
        // connected UI clients over the WebSocket. Without this the session's
        // event callback stays a no-op and the UI never learns the debuggee stopped.
        if (wsHub != null) {
          session.setEventCallback(wsHub::broadcastDebugEvent);
        }
        ctx.json(session.stateMap());
      } catch (Exception e) {
        if (isDebuggeeUnavailable(e)) {
          // The debuggee isn't running/listening (attach) or couldn't start (launch).
          // Surface a clear 502 instead of a generic 500 so the UI can explain it.
          String message = attachMode
              ? "Could not connect to debuggee at " + host + ":" + port
              : "Debuggee failed to start";
          ApiError.badGateway(ctx, message, e.getMessage());
        } else {
          log.error("Debug start failed: {}", e.getMessage(), e);
          ApiError.internal(ctx, e);
        }
      }
    });
  }

  /** Whether a failure indicates the debuggee is unreachable (mapped to 502). */
  private static boolean isDebuggeeUnavailable(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof DebuggeeUnavailableException) {
        return true;
      }
      if (t.getCause() == t) {
        break; // guard against a self-referential cause chain
      }
    }
    return false;
  }

  private void registerDebugControlRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.post("/api/debug/breakpoint", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      Map<String, Object> body = ctx.bodyAsClass(Map.class);
      String sessionId = body.getOrDefault("sessionId", "").toString();
      String filePath = body.getOrDefault("filePath", "").toString();
      int line = ((Number) body.getOrDefault("line", 0)).intValue();

      log.debug("[BREAKPOINT] Setting breakpoint at {}:{} for session {}", filePath, line, sessionId);
      DebugSession session = debugMgr.getSession(sessionId);
      if (session == null) {
        log.warn("[BREAKPOINT] Session {} not found - adding as pending", sessionId);
        // Session is dead or doesn't exist - add as pending breakpoint instead
        Breakpoint bp = debugMgr.addPendingBreakpoint(filePath, line);
        ctx.json(Map.of("ok", true, "breakpoint", bp, "pending", debugMgr.pendingBreakpoints()));
        return;
      }

      try {
        log.debug("[BREAKPOINT] Session found, calling setBreakpoint");
        boolean ok = session.setBreakpoint(filePath, line);
        log.debug("[BREAKPOINT] setBreakpoint returned {}, {} breakpoints in session", ok, session.breakpoints().size());
        ctx.json(Map.of("ok", ok, "breakpoints", session.breakpoints()));
      } catch (Exception e) {
        log.error("[BREAKPOINT] setBreakpoint failed", e);
        // Backend failed - add as pending breakpoint
        Breakpoint bp = debugMgr.addPendingBreakpoint(filePath, line);
        ctx.json(Map.of("ok", true, "breakpoint", bp, "pending", debugMgr.pendingBreakpoints()));
      }
    });

    routes.post("/api/debug/breakpoint/toggle", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }
      Map<String, Object> body = ctx.bodyAsClass(Map.class);
      String sessionId = body.getOrDefault("sessionId", "").toString();
      String bpId = body.getOrDefault("id", "").toString();
      boolean enabled = Boolean.parseBoolean(body.getOrDefault("enabled", "true").toString());
      DebugSession session = debugMgr.getSession(sessionId);
      if (session == null) { ctx.status(404).json(Map.of("error", "Session not found")); return; }
      try {
        Breakpoint bp = session.toggleBreakpoint(bpId, enabled);
        ctx.json(Map.of("ok", bp != null, "breakpoint", bp, "breakpoints", session.breakpoints()));
      } catch (Exception e) {
        ApiError.internal(ctx, e);
      }
    });

    routes.post("/api/debug/breakpoint/remove", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      Map<String, Object> body = ctx.bodyAsClass(Map.class);
      String sessionId = body.getOrDefault("sessionId", "").toString();
      String bpId = body.getOrDefault("id", "").toString();

      DebugSession session = debugMgr.getSession(sessionId);
      if (session == null) { ctx.status(404).json(Map.of("error", "Session not found")); return; }

      try {
        session.removeBreakpoint(bpId);
        ctx.json(Map.of("ok", true, "breakpoints", session.breakpoints()));
      } catch (Exception e) {
        ApiError.internal(ctx, e);
      }
    });

    // ─── Pending breakpoints (set before session exists) ─────────

    routes.post("/api/debug/breakpoint/pending", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      Map<String, Object> body = ctx.bodyAsClass(Map.class);
      String filePath = body.getOrDefault("filePath", "").toString();
      int line = ((Number) body.getOrDefault("line", 0)).intValue();

      if (filePath.isBlank() || line <= 0) {
        ctx.status(400).json(Map.of("error", "filePath and line are required"));
        return;
      }

      Breakpoint bp = debugMgr.addPendingBreakpoint(filePath, line);
      ctx.json(Map.of("ok", true, "breakpoint", bp, "pending", debugMgr.pendingBreakpoints()));
    });

    routes.post("/api/debug/breakpoint/pending/remove", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      Map<String, Object> body = ctx.bodyAsClass(Map.class);
      String bpId = body.getOrDefault("id", "").toString();

      boolean removed = debugMgr.removePendingBreakpoint(bpId);
      ctx.json(Map.of("ok", removed, "pending", debugMgr.pendingBreakpoints()));
    });

    routes.get("/api/debug/breakpoint/pending", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }
      ctx.json(Map.of("pending", debugMgr.pendingBreakpoints()));
    });

    routes.post("/api/debug/step", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      Map<String, Object> body = ctx.bodyAsClass(Map.class);
      String sessionId = body.getOrDefault("sessionId", "").toString();
      String mode = body.getOrDefault("mode", "over").toString();

      DebugSession session = debugMgr.getSession(sessionId);
      if (session == null) { ctx.status(404).json(Map.of("error", "Session not found")); return; }

      try {
        switch (mode) {
          case "into" -> session.stepInto();
          case "out" -> session.stepOut();
          default -> session.stepOver();
        }
        ctx.json(Map.of("ok", true));
      } catch (Exception e) {
        ApiError.internal(ctx, e);
      }
    });

    routes.post("/api/debug/continue", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      String sessionId = ctx.bodyAsClass(Map.class).getOrDefault("sessionId", "").toString();
      DebugSession session = debugMgr.getSession(sessionId);
      if (session == null) { ctx.status(404).json(Map.of("error", "Session not found")); return; }

      try {
        session.continueExecution();
        ctx.json(Map.of("ok", true));
      } catch (Exception e) {
        ApiError.internal(ctx, e);
      }
    });

    routes.post("/api/debug/pause", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      String sessionId = ctx.bodyAsClass(Map.class).getOrDefault("sessionId", "").toString();
      DebugSession session = debugMgr.getSession(sessionId);
      if (session == null) { ctx.status(404).json(Map.of("error", "Session not found")); return; }

      try {
        session.pause();
        ctx.json(Map.of("ok", true));
      } catch (Exception e) {
        ApiError.internal(ctx, e);
      }
    });
  }

  private void registerDebugInspectRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/debug/variables", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      String sessionId = ctx.queryParam("sessionId");
      int frame = 0;
      try { frame = Integer.parseInt(ctx.queryParam("frame")); } catch (Exception ignored) {}

      DebugSession session = debugMgr.getSession(sessionId);
      if (session == null) { ctx.status(404).json(Map.of("error", "Session not found")); return; }

      try {
        ctx.json(session.getVariables(frame));
      } catch (Exception e) {
        ApiError.internal(ctx, e);
      }
    });

    routes.get("/api/debug/frames", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      String sessionId = ctx.queryParam("sessionId");
      DebugSession session = debugMgr.getSession(sessionId);
      if (session == null) { ctx.status(404).json(Map.of("error", "Session not found")); return; }

      try {
        ctx.json(session.frames());
      } catch (Exception e) {
        ApiError.internal(ctx, e);
      }
    });

    routes.get("/api/debug/evaluate", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      String sessionId = ctx.queryParam("sessionId");
      String expr = ctx.queryParam("expr");
      DebugSession session = debugMgr.getSession(sessionId);
      if (session == null) { ctx.status(404).json(Map.of("error", "Session not found")); return; }

      try {
        ctx.json(Map.of("expr", expr == null ? "" : expr, "result", session.evaluate(expr)));
      } catch (Exception e) {
        ApiError.internal(ctx, e);
      }
    });

    routes.get("/api/debug/state", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      String sessionId = ctx.queryParam("sessionId");
      DebugSession session = debugMgr.getSession(sessionId);
      if (session == null) { ctx.status(404).json(Map.of("error", "Session not found")); return; }

      ctx.json(session.stateMap());
    });

    routes.post("/api/debug/stop", ctx -> {
      if (debugMgr == null) { ApiError.unavailable(ctx, "Debug"); return; }

      String sessionId = ctx.bodyAsClass(Map.class).getOrDefault("sessionId", "").toString();
      debugMgr.stopSession(sessionId);
      ctx.json(Map.of("ok", true));
    });

    // ─── Debug configurations ───────────────────────────────────

    routes.get("/api/debug/configs", ctx -> {
      if (configSvc == null) { ApiError.unavailable(ctx, "Debug configs"); return; }
      ctx.json(configSvc.list());
    });

    routes.get("/api/debug/configs/{id}", ctx -> {
      if (configSvc == null) { ApiError.unavailable(ctx, "Debug configs"); return; }
      String id = ctx.pathParam("id");
      var config = configSvc.get(id);
      if (config == null) { ctx.status(404).json(Map.of("error", "Config not found")); return; }
      ctx.json(config);
    });

    routes.post("/api/debug/configs", ctx -> {
      if (configSvc == null) { ApiError.unavailable(ctx, "Debug configs"); return; }
      try {
        var config = ctx.bodyAsClass(com.jolt.debug.DebugConfigService.DebugConfig.class);
        var saved = configSvc.save(config);
        ctx.json(saved);
      } catch (Exception e) {
        ApiError.internal(ctx, e);
      }
    });

    routes.delete("/api/debug/configs/{id}", ctx -> {
      if (configSvc == null) { ApiError.unavailable(ctx, "Debug configs"); return; }
      String id = ctx.pathParam("id");
      boolean deleted = configSvc.delete(id);
      ctx.json(Map.of("ok", deleted));
    });
  }

  // --- Utility ---

  static String detectLanguage(String path) {
    if (path.endsWith(".java")) return "java";
    if (path.endsWith(".xml")) return "xml";
    if (path.endsWith(".jsp")) return "jsp";
    if (path.endsWith(".sql")) return "sql";
    if (path.endsWith(".yml") || path.endsWith(".yaml")) return "yaml";
    if (path.endsWith(".properties")) return "properties";
    if (path.endsWith(".sh") || path.endsWith(".bash")) return "shell";
    if (path.endsWith(".kt") || path.endsWith(".kts")) return "kotlin";
    if (path.endsWith(".groovy") || path.endsWith(".gvy")) return "groovy";
    if (path.endsWith(".md")) return "markdown";
    if (path.endsWith(".cpp") || path.endsWith(".cc") || path.endsWith(".cxx")
        || path.endsWith(".hpp") || path.endsWith(".hxx")) {
      return "cpp";
    }
    if (path.endsWith(".h")) return "cpp";
    if (path.endsWith(".c")) return "c";
    if (path.endsWith(".py")) return "python";
    if (path.endsWith(".js") || path.endsWith(".mjs")) return "javascript";
    if (path.endsWith(".ts") || path.endsWith(".tsx")) return "typescript";
    if (path.endsWith(".html") || path.endsWith(".htm")) return "html";
    if (path.endsWith(".css")) return "css";
    if (path.endsWith(".json")) return "json";
    if (path.endsWith(".toml")) return "toml";
    String fileName = path.substring(path.lastIndexOf('/') + 1).toLowerCase();
    if (fileName.startsWith("dockerfile")) return "dockerfile";
    return "";
  }

  /** Re-index all Java files under homeDir (mirrors ServerBootstrap indexing loop). */
  private void reindexAll() throws Exception {
    log.info("Re-index starting under {}", homeDir);

    List<Path> javaFiles = FileWalker.findJavaFiles(homeDir);
    int total = javaFiles.size();
    log.info("Re-index: found {} Java files", total);

    broadcastIndexProgress(0, total, 0);

    JavaParser parser = new JavaParser();
    parser.setCallGraph(callGraph);

    List<ClassSymbol> allSymbols = new ArrayList<>();

    for (int i = 0; i < total; i++) {
      Path file = javaFiles.get(i);

      List<ClassSymbol> symbols = parser.parse(file);
      for (ClassSymbol cs : symbols) {
        allSymbols.add(cs);
        indexer.indexClass(cs);
      }

      String relPath = homeDir.relativize(file).toString();
      try {
        String content = Files.readString(file);
        indexer.indexFile(relPath, content);
      } catch (Exception e) {
        log.debug("Re-index: skipping raw index for {}: {}", relPath, e.getMessage());
      }

      if ((i + 1) % 50 == 0 || (i + 1) == total) {
        int pct = (int) ((i + 1) * 100L / total);
        log.info("Re-index: {}/{} files ({}%)", i + 1, total, pct);
        broadcastIndexProgress(i + 1, total, pct);
      }
    }

    symbolTable.addAll(allSymbols);
    indexer.commit();

    broadcastIndexProgress(total, total, 100);
    log.info("Re-index complete: {} classes", allSymbols.size());
  }

  /** Push an index-progress message to all connected WS clients. */
  private void broadcastIndexProgress(int current, int total, int percent) {
    if (wsHub == null) return;
    String msg = String.format(
      "{\"type\":\"index_progress\",\"current\":%d,\"total\":%d,\"percent\":%d}",
      current, total, percent);
    wsHub.broadcast(msg);
  }

  private void registerLintRoutes(Javalin app) {
    var routes = app.unsafe.routes;

    routes.get("/api/file/lint", ctx -> {
      String path = ctx.queryParam("path");
      if (path == null || path.isBlank()) { ctx.status(400).result("Missing 'path' parameter"); return; }

      Path filePath = homeDir.resolve(path).normalize();

      if (!filePath.startsWith(homeDir)) { ctx.status(403).result("Access denied"); return; }

      if (!Files.exists(filePath)) { ctx.status(404).result("File not found: " + path); return; }
      if (!Files.isRegularFile(filePath)) { ctx.status(400).result("Not a file: " + path); return; }

      if (lintSvc == null) { ApiError.unavailable(ctx, "Lint service"); return; }

      List<Problem> problems = lintSvc.lint(filePath);
      ctx.json(problems);
    });
  }
}
