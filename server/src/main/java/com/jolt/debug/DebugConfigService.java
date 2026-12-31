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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.type.CollectionType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages debug configurations stored in .jolt/debug-configs.json.
 * Configurations can be created, edited, deleted, and selected.
 */
public class DebugConfigService {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String CONFIG_FILE = "debug-configs.json";

  private final Path configPath;
  private final Map<String, DebugConfig> configs = new ConcurrentHashMap<>();

  public DebugConfigService(Path projectRoot) {
    this.configPath = projectRoot.resolve(".jolt").resolve(CONFIG_FILE);
    load();
  }

  /** Load configurations from disk. */
  private void load() {
    if (!Files.exists(configPath)) return;
    
    try {
      String json = Files.readString(configPath);
      CollectionType listType = MAPPER.getTypeFactory().constructCollectionType(List.class, DebugConfig.class);
      List<DebugConfig> list = MAPPER.readValue(json, listType);
      configs.clear();
      for (DebugConfig config : list) {
        configs.put(config.id(), config);
      }
    } catch (IOException e) {
      // Log but don't fail - start with empty configs
    }
  }

  /** Save configurations to disk. */
  private void save() {
    try {
      Files.createDirectories(configPath.getParent());
      String json = MAPPER.writerWithDefaultPrettyPrinter()
          .writeValueAsString(new ArrayList<>(configs.values()));
      Files.writeString(configPath, json);
    } catch (IOException e) {
      // Log error
    }
  }

  /** List all configurations. */
  public List<DebugConfig> list() {
    return new ArrayList<>(configs.values());
  }

  /** Get a configuration by id. */
  public DebugConfig get(String id) {
    return configs.get(id);
  }

  /** Create or update a configuration. */
  public DebugConfig save(DebugConfig config) {
    configs.put(config.id(), config);
    save();
    return config;
  }

  /** Delete a configuration. */
  public boolean delete(String id) {
    DebugConfig removed = configs.remove(id);
    if (removed != null) {
      save();
      return true;
    }
    return false;
  }

  /**
   * Debug configuration record.
   *
   * <p>{@code breakpoints} are stored with the configuration so a setup can be
   * re-run with the same breakpoints already in place. Configurations written
   * before this field existed deserialize with {@code null}; the compact
   * constructor normalises that to an empty list so callers never null-check.
   */
  public record DebugConfig(
      String id,
      String name,
      String language,
      String mode,
      String target,
      String host,
      int port,
      List<String> args,
      List<Breakpoint> breakpoints
  ) {
    public DebugConfig {
      if (args == null) {
        args = List.of();
      }
      if (breakpoints == null) {
        breakpoints = List.of();
      }
    }

    /** Create a new configuration with a generated id. */
    public static DebugConfig create(String name, String language, String mode) {
      return new DebugConfig(
          UUID.randomUUID().toString(),
          name,
          language,
          mode,
          "",
          "localhost",
          5005,
          List.of(),
          List.of()
      );
    }
  }
}