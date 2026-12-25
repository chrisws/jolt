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

package com.jolt;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.scene.Scene;
import javafx.scene.layout.StackPane;
import javafx.scene.web.WebView;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Option;

import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Desktop wrapper for Jolt: starts the Javalin server in a background thread,
 * waits for it to be ready, then opens a JavaFX WebView window.
 */
@CommandLine.Command(name = "jolt-desktop", description = "Jolt desktop wrapper (JavaFX WebView)")
public class JoltDesktop extends Application implements Callable<Integer> {

  private static final Logger log = LoggerFactory.getLogger(JoltDesktop.class);

  @Option(names = "--home", description = "Codebase root (default: CWD)")
  Path homeDir = Paths.get(".");

  @Option(names = "--port", description = "Listen port (default: 9000)")
  int port = 9000;

  @Option(names = "--host", description = "Bind address (default: localhost)")
  String host = "localhost";

  @Option(names = "--index", description = "Lucene index dir")
  Path indexPath;

  @Option(names = "--log-level", description = "Log level")
  String logLevel = "INFO";

  @Option(names = "--reindex", description = "Force re-index")
  boolean reindex;

  @Option(names = "--readonly", description = "Read-only mode (default: true for desktop)")
  boolean readonly = true;

  private static volatile boolean serverReady = false;
  private static volatile Exception serverError = null;

  public static void main(String[] args) {
    JoltDesktop app = new JoltDesktop();
    CommandLine.ParseResult parseResult = new CommandLine(app).parseArgs(args);

    // Start server in background thread
    Thread serverThread = new Thread(() -> {
      try {
        applyLogLevel(app.logLevel);
        
        Path idxPath = (app.indexPath != null)
            ? app.indexPath
            : app.homeDir.toAbsolutePath().resolve(".jolt").resolve("index");

        log.info("Jolt desktop starting | home={} | port={} | host={} | index={}",
            app.homeDir, app.port, app.host, idxPath);

        ServerBootstrap.start(app.homeDir, app.port, app.host, idxPath, app.readonly);
      } catch (Exception e) {
        log.error("Server failed to start: {}", e.getMessage(), e);
        serverError = e;
        serverReady = false;
        Platform.runLater(() -> Platform.exit());
      }
    }, "jolt-server");
    serverThread.setDaemon(true);
    serverThread.start();

    // Launch JavaFX
    launch(args);
  }

  @Override
  public Integer call() throws Exception {
    return 0;
  }

  @Override
  public void start(Stage stage) {
    // Background task to wait for server readiness
    Task<Void> waitTask = new Task<>() {
      @Override
      protected Void call() throws Exception {
        return waitForServer();
      }
    };

    waitTask.setOnSucceeded(evt -> {
      if (serverError != null) {
        log.error("Server error: {}", serverError.getMessage());
        Platform.exit();
        return;
      }

      String url = String.format("http://%s:%d/", host, port);
      log.info("Opening WebView: {}", url);

      WebView webView = new WebView();
      
      // Enable JavaScript and configure for web app
      webView.getEngine().setJavaScriptEnabled(true);
      webView.getEngine().setUserAgent("JoltDesktop/1.0");
      
      // Disable default WebView context menu to allow web app's custom menu
      webView.setOnContextMenuRequested(menuEvt -> menuEvt.consume());
      
      webView.getEngine().load(url);

      StackPane root = new StackPane(webView);
      Scene scene = new Scene(root, 1280, 800);
      stage.setScene(scene);
      stage.setTitle("Jolt");
      
      // Load app icon from favicon
      try {
        var iconUrl = getClass().getResource("/static/favicon.svg");
        if (iconUrl != null) {
          javafx.scene.image.Image icon = new javafx.scene.image.Image(iconUrl.toExternalForm());
          stage.getIcons().add(icon);
        }
      } catch (Exception e) {
        log.warn("Failed to load app icon: {}", e.getMessage());
      }
      
      stage.show();

      // Handle window close → exit JVM
      stage.setOnCloseRequest(closeEvt -> {
        log.info("Window closed, shutting down");
        Platform.exit();
        System.exit(0);
      });
    });

    waitTask.setOnFailed(failEvt -> {
      Throwable ex = waitTask.getException();
      log.error("Failed to wait for server: {}", ex.getMessage(), ex);
      Platform.exit();
    });

    Thread waitThread = new Thread(waitTask, "jolt-wait");
    waitThread.setDaemon(true);
    waitThread.start();
  }

  private Void waitForServer() throws Exception {
    String url = String.format("http://%s:%d/", host, port);
    int maxAttempts = 60; // 30 seconds total
    int attempt = 0;

    while (attempt < maxAttempts) {
      if (serverError != null) {
        throw new Exception("Server failed: " + serverError.getMessage(), serverError);
      }

      try {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(500);
        conn.setReadTimeout(500);
        conn.setRequestMethod("GET");
        int code = conn.getResponseCode();
        conn.disconnect();

        if (code > 0) {
          log.info("Server ready (HTTP {})", code);
          serverReady = true;
          return null;
        }
      } catch (Exception e) {
        // Server not ready yet, keep trying
      }

      attempt++;
      Thread.sleep(500);
    }

    throw new Exception("Server did not become ready within 30 seconds");
  }

  @Override
  public void stop() {
    log.info("JavaFX stopping");
    Platform.exit();
  }

  private static void applyLogLevel(String level) {
    ch.qos.logback.classic.Logger rootLogger =
        (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);

    switch (level.toUpperCase()) {
      case "TRACE" -> rootLogger.setLevel(ch.qos.logback.classic.Level.TRACE);
      case "DEBUG" -> rootLogger.setLevel(ch.qos.logback.classic.Level.DEBUG);
      case "INFO" -> rootLogger.setLevel(ch.qos.logback.classic.Level.INFO);
      case "WARN" -> rootLogger.setLevel(ch.qos.logback.classic.Level.WARN);
      case "ERROR" -> rootLogger.setLevel(ch.qos.logback.classic.Level.ERROR);
      default -> {
        log.warn("Unknown log level '{}', defaulting to INFO", level);
        rootLogger.setLevel(ch.qos.logback.classic.Level.INFO);
      }
    }
  }
}