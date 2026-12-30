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

/**
 * Thrown when the debuggee cannot be reached: JDB could not connect to the
 * JDWP socket in attach mode, or the target process failed to start / died
 * before the debugger could attach in launch mode. The API layer maps this to
 * HTTP 502 (Bad Gateway) with a helpful message instead of a generic 500.
 */
public class DebuggeeUnavailableException extends Exception {

  public DebuggeeUnavailableException(String message) {
    super(message);
  }

  public DebuggeeUnavailableException(String message, Throwable cause) {
    super(message, cause);
  }
}