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
package org.openrewrite.gradle.attributes;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * Attribute keys for the parts of a dependency's
 * <a href="https://docs.gradle.org/current/userguide/dependency_versions.html">rich version</a> that its version
 * alone doesn't say. They stay with the dependency when a recipe changes its version.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class RichVersion {

    /**
     * "true" when the dependency's version is strict, as {@code version { strictly '1.0' }} declares.
     */
    public static final String STRICTLY = "org.gradle.version.strictly";

    /**
     * The preferred version, when it differs from the dependency's version.
     */
    public static final String PREFER = "org.gradle.version.prefer";

    /**
     * The rejected versions, separated by semicolons.
     */
    public static final String REJECT = "org.gradle.version.reject";
}
