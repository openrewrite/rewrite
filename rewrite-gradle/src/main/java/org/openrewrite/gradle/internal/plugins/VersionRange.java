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
package org.openrewrite.gradle.internal.plugins;

import org.jspecify.annotations.Nullable;
import org.openrewrite.semver.LatestRelease;

/**
 * Tells apart the versions of a plugin that declare different things.
 */
final class VersionRange {
    private static final LatestRelease BY_VERSION = new LatestRelease(null);

    private VersionRange() {
    }

    static boolean isAtLeast(String version, String from) {
        return BY_VERSION.compare(null, version, from) >= 0;
    }

    /**
     * @param until The first version that is not in the range.
     */
    static boolean isBetween(String version, String from, String until) {
        return isAtLeast(version, from) && !isAtLeast(version, until);
    }

    /**
     * @param last The last version that was looked at.
     * @return Whether what a version declares was found out. A pre-release can still be different.
     */
    static boolean isKnown(@Nullable String version, String first, String last) {
        return version != null && !version.contains("-") && isAtLeast(version, first) && isAtLeast(last, version);
    }
}
