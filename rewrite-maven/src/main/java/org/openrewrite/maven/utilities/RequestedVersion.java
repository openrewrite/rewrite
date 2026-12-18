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
package org.openrewrite.maven.utilities;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Validated;
import org.openrewrite.semver.ExactVersion;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;

/**
 * How a version or selector a recipe asks for relates to a version a build already has, whether declared on the
 * dependency itself or supplied by dependency management or a platform.
 */
public final class RequestedVersion {
    private RequestedVersion() {
    }

    /**
     * Whether the requested version or selector accepts the given version. A {@code latest.*} selector accepts any
     * release, as Maven takes a managed version for a dependency without one.
     *
     * @param version          the version the build has
     * @param requestedVersion the requested version or selector
     * @param versionPattern   the version pattern that goes with the selector, if any
     */
    public static boolean accepts(@Nullable String version, String requestedVersion, @Nullable String versionPattern) {
        if (version == null || version.isEmpty() || version.contains("${")) {
            return false;
        }
        Validated<VersionComparator> comparator = Semver.validate(requestedVersion, versionPattern);
        if (!comparator.isValid() || comparator.getValue() == null) {
            return version.equals(requestedVersion);
        }
        return comparator.getValue().isValid(version, version);
    }

    /**
     * Whether an existing declaration keeps the version it has rather than taking the requested one, because the
     * requested version or selector accepts it. A {@code latest.*} selector asks for the newest, which an existing
     * version is not taken to be.
     */
    public static boolean keepsExisting(@Nullable String existingVersion, String requestedVersion, @Nullable String versionPattern) {
        return !requestedVersion.startsWith("latest.") && accepts(existingVersion, requestedVersion, versionPattern);
    }

    /**
     * Whether a managed version is at least a declared exact version, so that a declaration giving up its own version
     * for the managed one is not downgraded. A declared range, dynamic version or unresolved property is never taken
     * to be covered.
     */
    public static boolean isAtLeast(@Nullable String managedVersion, @Nullable String declaredVersion) {
        if (managedVersion == null || declaredVersion == null || managedVersion.contains("${") ||
            declaredVersion.contains("${") || !(Semver.validate(declaredVersion, null).getValue() instanceof ExactVersion)) {
            return false;
        }
        return Semver.compare(managedVersion, declaredVersion, Semver.Ecosystem.MAVEN) >= 0;
    }
}
