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

/**
 * Launcher for JoltDesktop that avoids JavaFX module system warnings.
 * This class does not extend Application, so it can be loaded from the classpath
 * without triggering the "Unsupported JavaFX configuration" warning.
 */
public final class JoltDesktopLauncher {
  private JoltDesktopLauncher() {}

  public static void main(String[] args) {
    // Launch the actual Application class
    JoltDesktop.main(args);
  }
}