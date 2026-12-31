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

import com.jolt.debug.DebugConfigService.DebugConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DebugConfigServiceTest {

  @TempDir
  Path tmp;

  /** Configurations written before {@code breakpoints} existed must still load. */
  @Test
  void configWithoutBreakpointsFieldLoadsAsEmptyList() throws Exception {
    Path root = tmp.resolve("proj");
    Files.createDirectories(root.resolve(".jolt"));
    Files.writeString(root.resolve(".jolt").resolve("debug-configs.json"),
        "[{\"id\":\"a\",\"name\":\"legacy\",\"language\":\"java\",\"mode\":\"attach\","
        + "\"target\":\"\",\"host\":\"localhost\",\"port\":5005,\"args\":[]}]");

    DebugConfig config = new DebugConfigService(root).get("a");

    assertNotNull(config);
    assertNotNull(config.breakpoints());
    assertTrue(config.breakpoints().isEmpty());
  }

  /** Stored breakpoints must survive a save/load cycle. */
  @Test
  void breakpointsSurviveRoundTrip() throws Exception {
    Path root = tmp.resolve("proj");
    Files.createDirectories(root.resolve(".jolt"));

    DebugConfig config = new DebugConfig("b", "rt", "java", "attach", "", "localhost", 5005,
        List.of(), List.of(new Breakpoint("bp-1", "Debuggee.java", 20, true, 0)));
    new DebugConfigService(root).save(config);

    DebugConfig reloaded = new DebugConfigService(root).get("b");

    assertNotNull(reloaded);
    assertEquals(1, reloaded.breakpoints().size());
    assertEquals("Debuggee.java", reloaded.breakpoints().get(0).filePath());
    assertEquals(20, reloaded.breakpoints().get(0).line());
  }
}