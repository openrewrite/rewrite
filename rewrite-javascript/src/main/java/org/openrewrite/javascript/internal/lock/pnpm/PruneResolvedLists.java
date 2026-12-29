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
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.semver.NodeSemver;
import org.openrewrite.yaml.YamlParser;
import org.openrewrite.yaml.tree.Yaml;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Port of @pnpm/workspace.workspace-manifest-writer src/pruneResolvedLists.ts and @pnpm/installing.commands
 * src/resolvedPackageVersionsForPrune.ts (pnpm 11.28.7): what an install drops from pnpm-workspace.yaml's
 * {@code minimumReleaseAgeExclude}, {@code trustPolicyExclude} and undecided {@code allowBuilds} once its lock no
 * longer holds the packages they name.
 */
final class PruneResolvedLists {

    private static final String MINIMUM_RELEASE_AGE_EXCLUDE = "minimumReleaseAgeExclude";
    private static final String TRUST_POLICY_EXCLUDE = "trustPolicyExclude";
    private static final String ALLOW_BUILDS = "allowBuilds";
    private static final String MINIMUM_RELEASE_AGE_EXCLUDE_PRUNE = "minimumReleaseAgeExcludePrune";
    private static final String TRUST_POLICY_EXCLUDE_PRUNE = "trustPolicyExcludePrune";
    private static final String UNDECIDED_ALLOW_BUILD = "set this to true or false";

    private final PnpmOptions opts;
    private final PnpmRelease release;

    private PruneResolvedLists(PnpmOptions opts) {
        this.opts = opts;
        this.release = opts.getRelease();
    }

    /**
     * Whether an install may prune the pnpm-workspace.yaml {@code text}: it holds a setting or a value that asks for
     * it.
     */
    static boolean mayPrune(String text) {
        return text.contains(MINIMUM_RELEASE_AGE_EXCLUDE_PRUNE) || text.contains(TRUST_POLICY_EXCLUDE_PRUNE) ||
               text.contains(UNDECIDED_ALLOW_BUILD);
    }

    /**
     * updateWorkspaceManifest of the install under {@code opts} that leaves {@code locks}, the lock its projects share
     * or {@code unshared} one for each, and {@code envLockfile}: {@code text}, the pnpm-workspace.yaml it read,
     * without what it prunes; null where it prunes nothing.
     */
    static @Nullable String updateWorkspaceManifest(@Nullable String text, PnpmOptions opts, List<String> locks,
                                                    boolean unshared, Supplier<@Nullable EnvLockfile> envLockfile) {
        PruneResolvedLists prune = new PruneResolvedLists(opts);
        if (text == null || Boolean.FALSE.equals(opts.get("save")) || !opts.isTrue("useLockfile") ||
            Install.dryRun(opts) || !prune.needsResolvedPackageVersions()) {
            return null;
        }
        Map<String, Set<String>> resolved = prune.resolvedPackageVersions(text, locks, envLockfile);
        if (!prune.pruneResolvedPackageLists(prune.read(text), resolved) ||
            unshared && !prune.release.prunesTheListsByEveryProjectsLock()) {
            return null;
        }
        try {
            SourceFile file = YamlParser.builder().build().parse(new InMemoryExecutionContext(), text).findFirst()
                    .orElseThrow(IllegalStateException::new);
            if (!(file instanceof Yaml.Documents)) {
                throw new IllegalArgumentException("it is not YAML the engine reads");
            }
            return new WorkspaceManifestWriter(11, opts.getRelease()).update((Yaml.Documents) file,
                    manifest -> prune.pruneResolvedPackageLists(manifest, resolved));
        } catch (IllegalArgumentException e) {
            throw new CannotKnow("the pnpm-workspace.yaml pnpm writes beside the lock, without the entries of the " +
                                 "packages the lock no longer holds (" + e.getMessage() + ")");
        }
    }

    private Map<String, @Nullable Object> read(String text) {
        Map<String, @Nullable Object> manifest = WorkspaceManifest.readWorkspaceManifest(text, release);
        return manifest == null ? new HashMap<>() : manifest;
    }

    // installEachProject.ts' updateWorkspaceManifestAfterInstalls
    private boolean needsResolvedPackageVersions() {
        Object allowBuilds = opts.get(ALLOW_BUILDS);
        return prunesExcludes() || allowBuilds instanceof Map &&
                                   ((Map<?, ?>) allowBuilds).containsValue(UNDECIDED_ALLOW_BUILD);
    }

    private boolean prunesExcludes() {
        return Js.truthy(opts.get(MINIMUM_RELEASE_AGE_EXCLUDE_PRUNE)) ||
               Js.truthy(opts.get(TRUST_POLICY_EXCLUDE_PRUNE));
    }

    private Map<String, Set<String>> resolvedPackageVersions(String text, List<String> locks,
                                                             Supplier<@Nullable EnvLockfile> envLockfiles) {
        Map<String, Set<String>> resolved = new HashMap<>();
        for (String lock : locks) {
            mergeResolvedPackageVersions(resolved, LockfileReader.read(lock, release).getLockfile());
        }
        EnvLockfile envLockfile = prunesExcludes() ? envLockfiles.get() : null;
        if (envLockfile == null) {
            return resolved;
        }
        Map<String, Set<String>> withEnv = new HashMap<>();
        resolved.forEach((name, versions) -> withEnv.put(name, new HashSet<>(versions)));
        Object declared = opts.get("configDependencies");
        PruneEnvLockfile.retainConfigDependencies(envLockfile, name -> declared instanceof Map &&
                                                                       ((Map<?, ?>) declared).get(name) != null);
        PruneEnvLockfile.pruneEnvLockfile(envLockfile, release);
        mergeResolvedPackageVersions(withEnv, PruneEnvLockfile.convertToLockfileEnvObject(envLockfile, release));
        Map<String, @Nullable Object> byLock = read(text);
        Map<String, @Nullable Object> byBoth = read(text);
        pruneResolvedPackageLists(byLock, resolved);
        pruneResolvedPackageLists(byBoth, withEnv);
        return !byLock.equals(byBoth) && release.countsTheEnvDocumentsPackagesAsResolved() ? withEnv : resolved;
    }

    // resolvedPackageVersionsFromLockfile: a package of no semver version registers its name alone
    private void mergeResolvedPackageVersions(Map<String, Set<String>> resolved, LockfileObject lockfile) {
        if (lockfile.getPackages() == null) {
            return;
        }
        lockfile.getPackages().forEach((depPath, snapshot) -> {
            String[] nameVer = ResolveDependencies.nameVerFromPkgSnapshot(depPath, snapshot, release);
            Set<String> versions = resolved.computeIfAbsent(nameVer[0], name -> new HashSet<>());
            if (nameVer[2] == null && nameVer[1] != null) {
                versions.add(nameVer[1]);
            }
        });
    }

    private boolean pruneResolvedPackageLists(Map<String, @Nullable Object> manifest,
                                              Map<String, Set<String>> resolved) {
        boolean shouldBeUpdated = false;
        if (Js.truthy(opts.get(MINIMUM_RELEASE_AGE_EXCLUDE_PRUNE))) {
            shouldBeUpdated = pruneExcludeList(manifest, MINIMUM_RELEASE_AGE_EXCLUDE, resolved,
                    release::prunesTheMinimumReleaseAgeExcludes);
        }
        if (Js.truthy(opts.get(TRUST_POLICY_EXCLUDE_PRUNE))) {
            shouldBeUpdated |= pruneExcludeList(manifest, TRUST_POLICY_EXCLUDE, resolved,
                    release::prunesTheTrustPolicyExcludes);
        }
        return pruneAllowBuilds(manifest, resolved) || shouldBeUpdated;
    }

    private static boolean pruneExcludeList(Map<String, @Nullable Object> manifest, String field,
                                            Map<String, Set<String>> resolved, BooleanSupplier prunes) {
        List<@Nullable Object> survivingSpecs = new ArrayList<>();
        boolean changed = false;
        for (Object entry : entries(manifest.get(field))) {
            List<?> surviving = entry instanceof String ? pruneExcludeEntry((String) entry, resolved) : null;
            if (surviving == null) {
                survivingSpecs.add(entry);
            } else {
                survivingSpecs.addAll(surviving);
                changed = true;
            }
        }
        if (!changed || !prunes.getAsBoolean()) {
            return false;
        }
        if (survivingSpecs.isEmpty()) {
            manifest.remove(field);
        } else {
            manifest.put(field, survivingSpecs);
        }
        return true;
    }

    // for...of over the list, a string's characters where it is one
    private static List<?> entries(@Nullable Object excludes) {
        if (excludes instanceof String) {
            List<String> characters = new ArrayList<>();
            ((String) excludes).codePoints().forEach(c -> characters.add(new String(Character.toChars(c))));
            return characters;
        }
        if (excludes != null && !(excludes instanceof List)) {
            throw new JsError(JsError.TYPE_ERROR, "excludes is not iterable");
        }
        return excludes == null ? new ArrayList<>() : (List<?>) excludes;
    }

    // what the entry leaves, null where it stays as it is
    private static @Nullable List<String> pruneExcludeEntry(String entry, Map<String, Set<String>> resolved) {
        PackageVersionPolicy.ParsedVersionPolicyRule rule;
        try {
            rule = PackageVersionPolicy.parseVersionPolicyRule(entry);
        } catch (PnpmError e) {
            return null;
        }
        Set<String> versions = resolved.get(rule.packageName);
        if (rule.exactVersions.isEmpty()) {
            return rule.packageName.contains("*") || versions != null ? null : new ArrayList<>();
        }
        List<String> surviving = new ArrayList<>(rule.exactVersions);
        surviving.removeIf(version -> versions == null || !versions.contains(version));
        if (surviving.size() == rule.exactVersions.size()) {
            return null;
        }
        // mergePackageVersionSpecs of the one spec
        List<String> merged = new ArrayList<>();
        if (!surviving.isEmpty()) {
            List<String> sorted = new ArrayList<>(new LinkedHashSet<>(surviving));
            sorted.sort((a, b) -> NodeSemver.compare(a, b, NodeSemver.Options.DEFAULT));
            merged.add(rule.packageName + "@" + String.join(" || ", sorted));
        }
        return merged;
    }

    private boolean pruneAllowBuilds(Map<String, @Nullable Object> manifest, Map<String, Set<String>> resolved) {
        Object allowBuilds = manifest.get(ALLOW_BUILDS);
        if (!(allowBuilds instanceof Map)) {
            return false;
        }
        List<Object> stale = new ArrayList<>();
        ((Map<?, ?>) allowBuilds).forEach((key, value) -> {
            String packageName = UNDECIDED_ALLOW_BUILD.equals(value) ? packageNameFromAllowBuildKey((String) key) :
                    null;
            if (packageName != null && !resolved.containsKey(packageName)) {
                stale.add(key);
            }
        });
        if (stale.isEmpty() || !release.prunesTheUndecidedBuilds()) {
            return false;
        }
        ((Map<?, ?>) allowBuilds).keySet().removeAll(stale);
        if (((Map<?, ?>) allowBuilds).isEmpty()) {
            manifest.remove(ALLOW_BUILDS);
        }
        return true;
    }

    // @pnpm/building.policy: null for a git repo's key, and one that names no single package
    private @Nullable String packageNameFromAllowBuildKey(String key) {
        if (!key.contains("#") && (key.startsWith("git+") || key.contains("@git+"))) {
            return null;
        }
        String name = key.indexOf('@', 1) == -1 ? key : DepPath.parse(key, release).getName();
        return name == null || name.isEmpty() || name.contains(":") ? null : name;
    }
}
