/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.javascript.internal.lock.pnpm;

import lombok.Getter;
import lombok.Setter;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of @pnpm/lockfile.types {@code LockfileObject} (pnpm 11.2.2), every top-level key but the
 * importers and packages held as the value read.
 */
@Getter
@Setter
final class LockfileObject {

    static final String LOCKFILE_VERSION = "9.0";
    static final String LOCKFILE_MAJOR_VERSION = "9";

    static final String LOCKFILE_VERSION_V6 = "6.0";
    static final String LOCKFILE_MAJOR_VERSION_V6 = "6";

    /**
     * The lockfileVersion {@code release} writes: LOCKFILE_VERSION, or pnpm 8's LOCKFILE_VERSION_V6
     * ({@link PnpmRelease#writesALockfileV6}, {@link PnpmRelease#writesLockfileVersion61}).
     */
    static String lockfileVersion(PnpmRelease release) {
        if (!release.writesALockfileV6()) {
            return LOCKFILE_VERSION;
        }
        return release.writesLockfileVersion61() ? "6.1" : LOCKFILE_VERSION_V6;
    }

    /**
     * The major of a lock {@code release} resolves over without resolving in full.
     */
    static String lockfileMajorVersion(PnpmRelease release) {
        return release.writesALockfileV6() ? LOCKFILE_MAJOR_VERSION_V6 : LOCKFILE_MAJOR_VERSION;
    }

    /**
     * Whether {@code release} takes a lock of {@code lockfileVersion} as one it may leave as it is: pnpm 8 takes
     * its LOCKFILE_VERSION_V6, and {@code '6.1'} from 8.6.2 ({@link PnpmRelease#takesALockfileV61AsUpToDate}).
     */
    static boolean isUpToDateLockfileVersion(@Nullable Object lockfileVersion, PnpmRelease release) {
        if (lockfileVersion(release).equals(lockfileVersion)) {
            return true;
        }
        return release.writesALockfileV6() && "6.1".equals(lockfileVersion) && release.takesALockfileV61AsUpToDate();
    }

    private Map<String, ProjectSnapshot> importers = new LinkedHashMap<>();

    private @Nullable Map<String, PackageSnapshot> packages;

    private Map<String, @Nullable Object> rest = new LinkedHashMap<>();

    @Nullable
    Object get(String key) {
        return rest.get(key);
    }

    void set(String key, @Nullable Object value) {
        rest.put(key, value);
    }

    /**
     * The top-level keys besides importers and packages, as read.
     */
    Map<String, @Nullable Object> rest() {
        return rest;
    }

    @Nullable
    Object getLockfileVersion() {
        return rest.get("lockfileVersion");
    }

    @Nullable
    Object getSettings() {
        return rest.get("settings");
    }

    @Nullable
    Object getCatalogs() {
        return rest.get("catalogs");
    }

    @Nullable
    Object getOverrides() {
        return rest.get("overrides");
    }

    @Nullable
    Object getPackageExtensionsChecksum() {
        return rest.get("packageExtensionsChecksum");
    }

    @Nullable
    Object getPnpmfileChecksum() {
        return rest.get("pnpmfileChecksum");
    }

    @Nullable
    Object getPatchedDependencies() {
        return rest.get("patchedDependencies");
    }

    @Nullable
    Object getIgnoredOptionalDependencies() {
        return rest.get("ignoredOptionalDependencies");
    }

    @Nullable
    Object getTime() {
        return rest.get("time");
    }

    /**
     * ramda's {@code clone}: a deep copy.
     */
    LockfileObject copy() {
        LockfileObject copy = new LockfileObject();
        for (Map.Entry<String, ProjectSnapshot> importer : importers.entrySet()) {
            copy.importers.put(importer.getKey(), importer.getValue().copy());
        }
        if (packages != null) {
            Map<String, PackageSnapshot> packagesCopy = new LinkedHashMap<>();
            for (Map.Entry<String, PackageSnapshot> snapshot : packages.entrySet()) {
                packagesCopy.put(snapshot.getKey(), snapshot.getValue().deepCopy());
            }
            copy.packages = packagesCopy;
        }
        copy.rest = ReadPackageHook.deepCopy(rest);
        return copy;
    }
}
