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

/** A single stack frame captured while the target is paused. */
public record StackFrame(
    int index,           // frame depth (0 = top / current)
    String className,    // fully qualified class (e.g. "com.foo.Bar")
    String methodName,   // method name (e.g. "run")
    String filePath,     // source file (nullable if unknown)
    int lineNumber       // 1-based line (0 if unknown)
) {}