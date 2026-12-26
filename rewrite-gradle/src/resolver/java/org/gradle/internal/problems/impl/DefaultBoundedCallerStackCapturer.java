/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.gradle.internal.problems.impl;

import org.gradle.internal.problems.BoundedCallerStackCapturer;
import org.jspecify.annotations.Nullable;

/**
 * Replaces Gradle's class of this name in rewrite's bundle of Gradle's resolver. Gradle's walks the stack with
 * {@code StackWalker}, which Java 8 lacks, to find the build script line a problem comes from. No build script runs in
 * the bundled resolver, so there is never such a line.
 */
class DefaultBoundedCallerStackCapturer implements BoundedCallerStackCapturer {

    @SuppressWarnings("unused")
    DefaultBoundedCallerStackCapturer(RegisteredScripts registeredScripts) {
    }

    @Override
    public @Nullable Throwable captureCallerStack() {
        return null;
    }
}
