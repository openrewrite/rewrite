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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Port of @pnpm/pkg-manifest.utils src/nodeVersionFromEnginesRuntime.ts (pnpm 11.28.13), which both dependency groups
 * are included in: {@code engines.runtime} belongs to {@code dependencies} and {@code devEngines.runtime} to
 * {@code devDependencies}.
 */
final class NodeVersionFromEnginesRuntime {

    private static final String[][] GROUPS = {{"engines", "dependencies"}, {"devEngines", "devDependencies"}};

    private NodeVersionFromEnginesRuntime() {
    }

    /**
     * A {@code node} runtime an engines field names, {@code downloaded} where pnpm installs it.
     */
    @Value
    private static class DeclaredNodeRuntime {
        @Nullable
        String version;

        boolean downloaded;
        String specifier;
    }

    @Value
    static class DownloadedNodeRuntime {
        String specifier;
        String version;
    }

    /**
     * {@code getDownloadedNodeVersionFromEnginesRuntime} of 11.28.12: the first usable of {@code devEngines.runtime} and
     * {@code engines.runtime}, where pnpm downloads it.
     */
    static @Nullable String getDownloadedNodeVersionFromEnginesRuntime(Map<String, @Nullable Object> manifest,
                                                                       @Nullable Object onFailOverride,
                                                                       PnpmRelease release) {
        for (String enginesFieldName : new String[]{"devEngines", "engines"}) {
            DeclaredNodeRuntime declared = declaredNodeRuntime(manifest, enginesFieldName, onFailOverride, release);
            if (declared != null) {
                return declared.isDownloaded() ? declared.getVersion() : null;
            }
        }
        return null;
    }

    /**
     * finalizeConfig.ts {@code getIncludedNodeVersionFromEnginesRuntime}: the runtime pnpm downloads for the first
     * group that has one, else the exact version of the first group that names one. The manifest's runtimes are
     * overridden already where {@code onFailOverride} is set.
     */
    static @Nullable String getIncludedNodeVersionFromEnginesRuntime(Map<String, @Nullable Object> manifest,
                                                                     @Nullable Object onFailOverride,
                                                                     PnpmRelease release) {
        DownloadedNodeRuntime downloaded = findDownloadedNodeRuntimeFromEngines(manifest, onFailOverride, release);
        if (downloaded != null) {
            return downloaded.getVersion();
        }
        for (String[] group : GROUPS) {
            DeclaredNodeRuntime declared = declaredNodeRuntime(manifest, group[0], onFailOverride, release);
            if (declared != null && declared.getVersion() != null) {
                return declared.getVersion();
            }
        }
        return null;
    }

    /**
     * {@code findDownloadedNodeRuntime}: a {@code runtime:} dependency on {@code node}, else the runtime of an engines
     * field.
     */
    static @Nullable DownloadedNodeRuntime findDownloadedNodeRuntime(Map<String, @Nullable Object> manifest,
                                                                     @Nullable Object onFailOverride,
                                                                     PnpmRelease release) {
        for (String[] group : GROUPS) {
            Object specifier = ResolveDependencies.asMap(manifest.get(group[1])).get("node");
            if (!(specifier instanceof String) ||
                isRuntimeDependencyDisabledByOverride(manifest, group[0], (String) specifier, onFailOverride, release)) {
                continue;
            }
            String version = downloadedRuntimeVersion((String) specifier, release);
            if (version != null) {
                return new DownloadedNodeRuntime((String) specifier, version);
            }
        }
        return findDownloadedNodeRuntimeFromEngines(manifest, onFailOverride, release);
    }

    private static boolean isRuntimeDependencyDisabledByOverride(Map<String, @Nullable Object> manifest,
                                                                 String enginesFieldName, String specifier,
                                                                 @Nullable Object onFailOverride,
                                                                 PnpmRelease release) {
        if (onFailOverride == null || "download".equals(onFailOverride)) {
            return false;
        }
        DeclaredNodeRuntime runtime = declaredNodeRuntime(manifest, enginesFieldName, null, release);
        return runtime != null && specifier.equals("runtime:" + runtime.getSpecifier());
    }

    private static @Nullable DownloadedNodeRuntime findDownloadedNodeRuntimeFromEngines(
            Map<String, @Nullable Object> manifest, @Nullable Object onFailOverride, PnpmRelease release) {
        for (String[] group : GROUPS) {
            DeclaredNodeRuntime runtime = declaredNodeRuntime(manifest, group[0], onFailOverride, release);
            if (runtime != null && runtime.isDownloaded() && runtime.getVersion() != null) {
                return new DownloadedNodeRuntime("runtime:" + runtime.getSpecifier(), runtime.getVersion());
            }
        }
        return null;
    }

    private static @Nullable String downloadedRuntimeVersion(String specifier, PnpmRelease release) {
        String version = specifier.startsWith("runtime:") ? specifier.substring("runtime:".length()) :
                specifier.startsWith("tool:") ? specifier.substring("tool:".length()) : null;
        return version == null || ResolveDependencies.validRange(version, release) == null ? null :
                minVersion(version, release);
    }

    @SuppressWarnings("unchecked")
    private static @Nullable DeclaredNodeRuntime declaredNodeRuntime(Map<String, @Nullable Object> manifest,
                                                                     String enginesFieldName,
                                                                     @Nullable Object onFailOverride,
                                                                     PnpmRelease release) {
        Object enginesRuntime = ResolveDependencies.asMap(manifest.get(enginesFieldName)).get("runtime");
        List<@Nullable Object> runtimes = enginesRuntime instanceof List ? (List<@Nullable Object>) enginesRuntime :
                Collections.singletonList(enginesRuntime);
        Map<String, @Nullable Object> nodeRuntime = null;
        for (Object runtime : runtimes) {
            if (runtime instanceof Map && "node".equals(((Map<String, @Nullable Object>) runtime).get("name"))) {
                nodeRuntime = (Map<String, @Nullable Object>) runtime;
                break;
            }
        }
        if (nodeRuntime == null || !(nodeRuntime.get("version") instanceof String)) {
            return null;
        }
        String version = Js.trim((String) nodeRuntime.get("version"));
        if (ResolveDependencies.validRange(version, release) == null) {
            return null;
        }
        if (!"download".equals(onFailOverride != null ? onFailOverride : nodeRuntime.get("onFail"))) {
            return new DeclaredNodeRuntime(release.underSemver(semver -> NodeSemver.valid(version,
                    NodeSemver.Options.DEFAULT.release(semver))), false, version);
        }
        String minVersion = minVersion(version, release);
        return minVersion == null ? null : new DeclaredNodeRuntime(minVersion, true, version);
    }

    private static @Nullable String minVersion(String range, PnpmRelease release) {
        return release.underSemver(semver -> NodeSemver.minVersion(range, NodeSemver.Options.DEFAULT.release(semver)));
    }
}
