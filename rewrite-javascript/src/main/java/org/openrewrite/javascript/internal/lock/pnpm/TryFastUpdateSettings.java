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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of pnpm11/installing/deps-installer/src/install/tryFastUpdateSettings.ts (pnpm 11.22.0): a changed lockfile
 * setting the lock proves cannot affect its graph, peer settings where nothing declares a peer and the link and
 * injection settings where nothing depends on a directory, recorded without resolving.
 */
final class TryFastUpdateSettings {

    private TryFastUpdateSettings() {
    }

    @Value
    static class Options {
        List<String> changedSettings;
        List<Verification.Project> projects;
        Map<String, @Nullable Object> settings;
        @Nullable Map<String, Map<String, Verification.Project>> workspacePackages;
    }

    static boolean tryFastUpdateSettings(LockfileObject lockfile, Options opts) {
        if (opts.getChangedSettings().isEmpty()) {
            return false;
        }
        for (String setting : opts.getChangedSettings()) {
            if (!settingCannotAffectLockfile(setting, lockfile, opts)) {
                return false;
            }
        }
        lockfile.set("settings", new LinkedHashMap<>(opts.getSettings()));
        return true;
    }

    private static boolean settingCannotAffectLockfile(String setting, LockfileObject lockfile, Options opts) {
        switch (setting) {
            case "settings.autoInstallPeers":
            case "settings.dedupePeers":
            case "settings.peersSuffixMaxLength":
                return hasNoPeerDependencies(lockfile, opts.getProjects());
            case "settings.excludeLinksFromLockfile":
                return hasNoLinkedDependencies(lockfile, opts.getProjects(), opts.getWorkspacePackages());
            case "settings.injectWorkspacePackages":
                return hasNoInjectableDependencies(lockfile, opts.getProjects(), opts.getWorkspacePackages());
            default:
                return false;
        }
    }

    private static boolean hasNoPeerDependencies(LockfileObject lockfile, List<Verification.Project> projects) {
        if (lockfile.getPackages() != null) {
            for (Map.Entry<String, PackageSnapshot> entry : lockfile.getPackages().entrySet()) {
                PackageSnapshot pkg = entry.getValue();
                if (DepPath.indexOfDepPathSuffix(entry.getKey()).getPeersIndex() != -1 ||
                    !isEmpty(pkg.getPeerDependencies()) || !isEmpty(pkg.getPeerDependenciesMeta()) ||
                    pkg.getTransitivePeerDependencies() != null && !pkg.getTransitivePeerDependencies().isEmpty()) {
                    return false;
                }
            }
        }
        for (Verification.Project project : projects) {
            if (!isEmpty(project.getManifest().get("peerDependencies"))) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasNoLinkedDependencies(
            LockfileObject lockfile, List<Verification.Project> projects,
            @Nullable Map<String, Map<String, Verification.Project>> workspacePackages) {
        for (ProjectSnapshot importer : lockfile.getImporters().values()) {
            if (hasDirectoryReference(importer)) {
                return false;
            }
        }
        for (Verification.Project project : projects) {
            for (String[] dependency : manifestDependencies(project.getManifest())) {
                if (!dependency[1].startsWith("workspace:") &&
                    isDirectoryDependency(dependency[0], dependency[1], workspacePackages)) {
                    return false;
                }
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static boolean hasNoInjectableDependencies(
            LockfileObject lockfile, List<Verification.Project> projects,
            @Nullable Map<String, Map<String, Verification.Project>> workspacePackages) {
        for (ProjectSnapshot importer : lockfile.getImporters().values()) {
            if (hasDirectoryReference(importer)) {
                return false;
            }
        }
        for (Verification.Project project : projects) {
            Object dependenciesMeta = project.getManifest().get("dependenciesMeta");
            if (dependenciesMeta instanceof Map) {
                for (Object meta : ((Map<String, @Nullable Object>) dependenciesMeta).values()) {
                    if (meta instanceof Map && Js.truthy(((Map<String, @Nullable Object>) meta).get("injected"))) {
                        return false;
                    }
                }
            }
            for (String[] dependency : manifestDependencies(project.getManifest())) {
                if (isDirectoryDependency(dependency[0], dependency[1], workspacePackages)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * {@code isDirectoryDependency}: the alias resolves to a directory, by a protocol naming one or as a workspace
     * project's name {@code linkWorkspacePackages} links.
     */
    static boolean isDirectoryDependency(String alias, String bareSpecifier,
                                         @Nullable Map<String, Map<String, Verification.Project>> workspacePackages) {
        return bareSpecifier.startsWith("workspace:") || bareSpecifier.startsWith("link:") ||
               bareSpecifier.startsWith("file:") || workspacePackages != null && workspacePackages.containsKey(alias);
    }

    private static boolean hasDirectoryReference(ProjectSnapshot importer) {
        for (String depField : new String[]{"dependencies", "devDependencies", "optionalDependencies"}) {
            Map<String, @Nullable String> refs = importer.field(depField);
            if (refs == null) {
                continue;
            }
            for (String ref : refs.values()) {
                if (ref != null && (ref.startsWith("link:") || ref.startsWith("file:"))) {
                    return true;
                }
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static List<String[]> manifestDependencies(Map<String, @Nullable Object> manifest) {
        List<String[]> dependencies = new ArrayList<>();
        for (String depField : new String[]{"devDependencies", "dependencies", "optionalDependencies"}) {
            Object deps = manifest.get(depField);
            if (deps instanceof Map) {
                for (Map.Entry<String, @Nullable Object> dep : ((Map<String, @Nullable Object>) deps).entrySet()) {
                    dependencies.add(new String[]{dep.getKey(), Js.string(dep.getValue())});
                }
            }
        }
        return dependencies;
    }

    // record == null || Object.keys(record).length === 0
    private static boolean isEmpty(@Nullable Object record) {
        if (record instanceof Map) {
            return ((Map<?, ?>) record).isEmpty();
        }
        if (record instanceof String) {
            return ((String) record).isEmpty();
        }
        return !(record instanceof List) || ((List<?>) record).isEmpty();
    }
}
