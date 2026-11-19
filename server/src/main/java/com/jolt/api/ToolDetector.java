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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Detects availability of external tools required by Jolt's shell-out features.
 * Results are cached after first detection (tools don't appear/disappear mid-session).
 */
public class ToolDetector {

  private static final Logger log = LoggerFactory.getLogger(ToolDetector.class);

  /** Tool name → detected version string (or null if not found). */
  private final Map<String, String> detected = new LinkedHashMap<>();

  private boolean initialized = false;

  /** Tools to detect: name → command to run for version check. */
  private static final String[][] TOOLS = {
    {"clang", "clang", "--version"},
    {"gdb", "gdb", "--version"},
    {"jdb", "jdb", "-version"},
    {"cmake", "cmake", "--version"},
    {"git", "git", "--version"},
  };

  /** Run detection for all known tools. Thread-safe (synchronized). */
  public synchronized Map<String, Object> detectAll() {
    if (initialized) {
      return buildResult();
    }

    for (String[] tool : TOOLS) {
      String name = tool[0];
      String cmd = tool[1];
      String versionFlag = tool[2];

      String version = probe(cmd, versionFlag);
      detected.put(name, version);

      if (version != null) {
        log.info("Tool detected: {} ({})", name, version);
      } else {
        log.info("Tool NOT found: {}", name);
      }
    }

    initialized = true;
    return buildResult();
  }

  /** Check if a specific tool is available. Triggers full detection if not yet run. */
  public boolean isAvailable(String toolName) {
    detectAll();
    return detected.get(toolName) != null;
  }

  /** Get the version string for a tool, or null if not detected. */
  public String getVersion(String toolName) {
    detectAll();
    return detected.get(toolName);
  }

  /** Build the API response map: toolName → {available: bool, version: string|null} */
  private Map<String, Object> buildResult() {
    Map<String, Object> result = new LinkedHashMap<>();
    for (Map.Entry<String, String> entry : detected.entrySet()) {
      Map<String, Object> info = new LinkedHashMap<>();
      info.put("available", entry.getValue() != null);
      info.put("version", entry.getValue());
      result.put(entry.getKey(), info);
    }
    return result;
  }

  /** Probe a command and return its first version line, or null on failure. */
  private static String probe(String cmd, String versionFlag) {
    try {
      ProcessBuilder pb = new ProcessBuilder(cmd, versionFlag);
      pb.redirectErrorStream(true);
      Process p = pb.start();

      boolean finished = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
      if (!finished) {
        p.destroyForcibly();
        return null;
      }

      if (p.exitValue() != 0) return null;

      String output = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
      // Return first line only (e.g. "clang version 17.0.6")
      int newline = output.indexOf('\n');
      return newline > 0 ? output.substring(0, newline) : output;

    } catch (Exception e) {
      return null;
    }
  }
}