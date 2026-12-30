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

import com.sun.jdi.Bootstrap;
import com.sun.jdi.connect.AttachingConnector;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Probe: is the jdk.jdi module usable in this environment? */
class JdiProbeTest {

  @Test void jdiAvailable() {
    var vmm = Bootstrap.virtualMachineManager();
    assertNotNull(vmm);
    boolean hasSocketAttach = vmm.attachingConnectors().stream()
        .anyMatch(c -> "com.sun.jdi.SocketAttach".equals(c.name()));
    assertTrue(hasSocketAttach, "SocketAttach connector available");
  }
}