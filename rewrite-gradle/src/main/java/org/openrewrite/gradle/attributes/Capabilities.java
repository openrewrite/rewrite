/*
 * Copyright 2027 the original author or authors.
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
 * Attribute key for the <a href="https://docs.gradle.org/current/userguide/component_capabilities.html">capabilities</a>
 * that a dependency requests, such as the test fixtures of a project, or that a configuration provides.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class Capabilities {

    /**
     * Each capability as {@code group:name}, followed by {@code :version} where there is one, separated by semicolons. The
     * group of a project can be empty. A dependency can also request a feature, such as {@code test-fixtures}, of
     * whatever it resolves to.
     */
    public static final String KEY = "org.gradle.api.capabilities.Capability";
}
