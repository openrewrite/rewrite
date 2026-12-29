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

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileLocalPolicy.Parent;

import java.util.Collections;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Port of @pnpm/installing.deps-installer src/install/verifyLockfilePristineManifests.ts (pnpm 11.29.0): what a package
 * of the lock declares itself, which tells whether an override of a range applies to it.
 */
final class VerifyLockfilePristineManifests {

    private final Map<String, PackageSnapshot> packages;
    private final PnpmRelease release;
    private final BiFunction<String, String, PackageRequester.PackageResponse> requestPackage;

    /**
     * {@code requestPackage}: what the registry gives for a name and an exact version.
     */
    VerifyLockfilePristineManifests(LockfileObject lockfile, PnpmRelease release,
                                    BiFunction<String, String, PackageRequester.PackageResponse> requestPackage) {
        this.packages = lockfile.getPackages() == null ? Collections.emptyMap() : lockfile.getPackages();
        this.release = release;
        this.requestPackage = requestPackage;
    }

    /**
     * {@code loadPristineCandidateManifest}: the manifest of a package, empty for a local one, which pnpm does not
     * look at, and null where only its tarball or repository tells.
     */
    @Nullable
    Map<String, @Nullable Object> load(Parent parent) {
        for (Map.Entry<String, PackageSnapshot> entry : packages.entrySet()) {
            if (!DepPath.removeSuffix(entry.getKey()).equals(parent.getBaseKey())) {
                continue;
            }
            Map<String, @Nullable Object> resolution = entry.getValue().getResolution();
            String nonSemverVersion = DepPath.parse(entry.getKey(), release).getNonSemverVersion();
            if (VerifyLockfileShape.hasLocalFilesystemResolution(resolution) ||
                VerifyLockfileShape.isLocalGitPackage(nonSemverVersion, resolution)) {
                return Collections.emptyMap();
            }
            return nonSemverVersion != null || parent.getVersion() == null || resolution == null ||
                   resolution.get("type") != null || !(resolution.get("integrity") instanceof String) ? null :
                    requestManifest(parent.getName(), parent.getVersion(), resolution.get("integrity"));
        }
        return Collections.emptyMap();
    }

    // the registry's manifest only for the very tarball the lock names
    private @Nullable Map<String, @Nullable Object> requestManifest(String name, String version, Object integrity) {
        try {
            PackageRequester.PackageResponse response = requestPackage.apply(name, version);
            return integrity.equals(response.getResolution().get("integrity")) ? response.getManifest() : null;
        } catch (PnpmError | JsError | CannotKnow e) {
            return null;
        }
    }
}
