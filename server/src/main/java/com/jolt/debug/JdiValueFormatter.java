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

import com.sun.jdi.ObjectReference;
import com.sun.jdi.PrimitiveValue;
import com.sun.jdi.StringReference;
import com.sun.jdi.Value;

/** Formats JDI {@link Value} instances into display strings for the variables panel. */
final class JdiValueFormatter {

  private JdiValueFormatter() {}

  /**
   * Render a value: strings show their contents, primitives show their literal,
   * and objects show {@code Type@hexId} (no target-side {@code toString} invocation,
   * which could be slow or throw).
   */
  static String format(Value value) {
    if (value == null) {
      return "null";
    }
    if (value instanceof StringReference string) {
      return string.value();
    }
    if (value instanceof PrimitiveValue) {
      return value.toString();
    }
    if (value instanceof ObjectReference object) {
      return object.type().name() + "@" + Long.toHexString(object.uniqueID());
    }
    return value.toString();
  }
}