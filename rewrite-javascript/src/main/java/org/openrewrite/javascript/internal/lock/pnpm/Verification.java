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

import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.internal.lock.RootRelativePath;
import org.openrewrite.javascript.internal.lock.UriComponent;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Port of @pnpm/lockfile.verification (pnpm 11.2.2), with @pnpm/lockfile.utils' refIsLocalDirectory
 * and refIsLocalTarball and version-selector-type 3.0.0.
 */
final class Verification {

    private Verification() {
    }

    /**
     * One project of the workspace: where it is (relative to the lock's directory), its importer id and its
     * manifest as parsed.
     */
    @Value
    static class Project {
        String rootDir;

        String id;

        Map<String, @Nullable Object> manifest;
    }

    @Value
    static class Satisfies {
        boolean satisfies;

        @Nullable
        String detailedReason;
    }

    static boolean allCatalogsAreUpToDate(Map<String, @Nullable Map<String, @Nullable Object>> catalogsConfig,
                                          @Nullable Object snapshot) {
        return allCatalogsAreUpToDate(catalogsConfig, snapshot, PnpmRelease.PORTED);
    }

    /**
     * {@link #allCatalogsAreUpToDate(Map, Object)} as {@code release} compares the specifiers
     * ({@link #specifiersAreEqual}).
     */
    @SuppressWarnings("unchecked")
    static boolean allCatalogsAreUpToDate(Map<String, @Nullable Map<String, @Nullable Object>> catalogsConfig,
                                          @Nullable Object snapshot, PnpmRelease release) {
        if (!(snapshot instanceof Map)) {
            return true;
        }
        for (Map.Entry<String, @Nullable Object> catalog : ((Map<String, @Nullable Object>) snapshot).entrySet()) {
            if (!(catalog.getValue() instanceof Map)) {
                continue;
            }
            Map<String, @Nullable Object> entries = (Map<String, @Nullable Object>) catalog.getValue();
            for (Map.Entry<String, @Nullable Object> entry : entries.entrySet()) {
                Object specifier = entry.getValue() instanceof Map ?
                        ((Map<String, @Nullable Object>) entry.getValue()).get("specifier") : null;
                Map<String, @Nullable Object> config = catalogsConfig.get(catalog.getKey());
                Object configured = config == null ? null : config.get(entry.getKey());
                if (!specifiersAreEqual(specifier, configured, release)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Whether a specifier the lock records is the manifest's: the same, or from 11.14.0 one of
     * {@link #dependencySpecifiersAreEqual}'s equivalent git specifiers
     * ({@link PnpmRelease#takesEquivalentGitSpecifiersAsEqual}), asked only where that makes them equal, or where
     * comparing them so throws.
     */
    static boolean specifiersAreEqual(@Nullable Object lockfileSpecifier, @Nullable Object manifestSpecifier,
                                      PnpmRelease release) {
        if (Js.strictEquals(lockfileSpecifier, manifestSpecifier)) {
            return true;
        }
        boolean equivalent;
        try {
            equivalent = dependencySpecifiersAreEqual(lockfileSpecifier, manifestSpecifier);
        } catch (JsError e) {
            if (release.takesEquivalentGitSpecifiersAsEqual()) {
                throw e;
            }
            return false;
        }
        return equivalent && release.takesEquivalentGitSpecifiersAsEqual();
    }

    private static final List<String> KNOWN_GIT_HOSTS = Arrays.asList("github.com", "gitlab.com", "bitbucket.org");

    /**
     * lockfile/verification gitSpecifiersAreEquivalent.ts' dependencySpecifiersAreEqual (11.14.0): the same, or git
     * specifiers of one repository and committish ({@code github:o/r#x}, {@code o/r#x} and
     * {@code git+https://github.com/o/r.git#x}; gitlab: and bitbucket: alike; git://, git+https:// and https:// URLs,
     * an https one of another host ending in {@code .git}).
     */
    static boolean dependencySpecifiersAreEqual(@Nullable Object lockfileSpecifier,
                                                @Nullable Object manifestSpecifier) {
        if (Js.strictEquals(lockfileSpecifier, manifestSpecifier)) {
            return true;
        }
        if (lockfileSpecifier == null || lockfileSpecifier == Js.UNDEFINED || manifestSpecifier == null ||
            manifestSpecifier == Js.UNDEFINED) {
            return false;
        }
        String normalizedLeft = normalizeGitSpecifier(lockfileSpecifier);
        if (normalizedLeft == null) {
            return false;
        }
        String normalizedRight = normalizeGitSpecifier(manifestSpecifier);
        return normalizedRight != null && normalizedLeft.equals(normalizedRight);
    }

    private static @Nullable String normalizeGitSpecifier(Object specifier) {
        if (!(specifier instanceof String)) {
            return normalizeNoString(specifier);
        }
        String shortcut = normalizeShortcut((String) specifier);
        return shortcut != null ? shortcut : normalizeUrl((String) specifier);
    }

    // splitCommittish and normalizeShortcut over a specifier that is no string, as V8 runs them: an array has indexOf
    // and splits, but has no startsWith, unless a second "#" leaves it unsplit; anything else has no indexOf
    private static @Nullable String normalizeNoString(Object specifier) {
        if (specifier instanceof List) {
            List<?> items = (List<?>) specifier;
            int hashIndex = items.indexOf("#");
            if (hashIndex != -1 && items.subList(hashIndex + 1, items.size()).contains("#")) {
                return null;
            }
            throw new JsError(JsError.TYPE_ERROR, "repository.startsWith is not a function");
        }
        throw new JsError(JsError.TYPE_ERROR, "specifier.indexOf is not a function");
    }

    private static @Nullable String normalizeShortcut(String specifier) {
        String[] split = splitCommittish(specifier);
        if (split == null) {
            return null;
        }
        String repository = split[0];
        String host;
        String path;
        if (repository.startsWith("github:")) {
            host = "github.com";
            path = repository.substring("github:".length());
        } else if (repository.startsWith("gitlab:")) {
            host = "gitlab.com";
            path = repository.substring("gitlab:".length());
        } else if (repository.startsWith("bitbucket:")) {
            host = "bitbucket.org";
            path = repository.substring("bitbucket:".length());
        } else if (isGithubShorthand(repository)) {
            host = "github.com";
            path = repository;
        } else {
            return null;
        }
        return normalizeParts(host, path, split[1]);
    }

    private static @Nullable String normalizeUrl(String specifier) {
        String[] split = splitCommittish(specifier);
        if (split == null) {
            return null;
        }
        String repository = split[0];
        int schemeEnd = repository.indexOf("://");
        if (schemeEnd == -1) {
            return null;
        }
        String scheme = repository.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        if (!"git".equals(scheme) && !"git+https".equals(scheme) && !"https".equals(scheme)) {
            return null;
        }
        String location = repository.substring(schemeEnd + "://".length());
        int slash = location.indexOf('/');
        if (slash == -1) {
            return null;
        }
        String host = location.substring(0, slash).toLowerCase(Locale.ROOT);
        String path = location.substring(slash + 1);
        if (host.isEmpty() || host.contains("@") || host.contains("?") || hasWhiteSpace(host)) {
            return null;
        }
        if ("https".equals(scheme) && !KNOWN_GIT_HOSTS.contains(host) && !path.endsWith(".git")) {
            return null;
        }
        return normalizeParts(host, path, split[1]);
    }

    private static @Nullable String normalizeParts(String host, String path, @Nullable String committish) {
        if (path.isEmpty() || path.startsWith("/") || path.endsWith("/") || path.contains("//") ||
            path.contains("@") || path.contains("?") || hasWhiteSpace(path) ||
            Arrays.asList(path.split("/", -1)).contains("")) {
            return null;
        }
        String repositoryPath = path.endsWith(".git") ? path.substring(0, path.length() - ".git".length()) : path;
        if (repositoryPath.isEmpty() || repositoryPath.endsWith("/")) {
            return null;
        }
        return committish != null && !committish.isEmpty() ?
                "git+https://" + host + "/" + repositoryPath + ".git#" + committish :
                "git+https://" + host + "/" + repositoryPath + ".git";
    }

    // the repository and the committish after its #, null for one with a second #
    private static String @Nullable [] splitCommittish(String specifier) {
        int hashIndex = specifier.indexOf('#');
        if (hashIndex == -1) {
            return new String[]{specifier, null};
        }
        String committish = specifier.substring(hashIndex + 1);
        if (committish.indexOf('#') != -1) {
            return null;
        }
        return new String[]{specifier.substring(0, hashIndex), committish};
    }

    private static boolean isGithubShorthand(String repository) {
        return !repository.startsWith(".") && !hasWhiteSpace(repository) && !repository.contains(":") &&
               !repository.contains("@") && repository.split("/", -1).length == 2;
    }

    // /\s/.test(s)
    private static boolean hasWhiteSpace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Js.isWhiteSpace(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    static boolean allProjectsAreUpToDate(List<Project> projects,
                                          Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
                                          boolean autoInstallPeers, boolean excludeLinksFromLockfile,
                                          boolean linkWorkspacePackages, LockfileObject wantedLockfile,
                                          @Nullable Map<String, Map<String, Project>> workspacePackages,
                                          Map<String, String> files, String lockfileDir) {
        return allProjectsAreUpToDate(projects, catalogs, autoInstallPeers, excludeLinksFromLockfile,
                linkWorkspacePackages, wantedLockfile, workspacePackages, files, lockfileDir, PnpmRelease.PORTED);
    }

    /**
     * {@link #allProjectsAreUpToDate(List, Map, boolean, boolean, boolean, LockfileObject, Map, Map, String)} with
     * the version ranges read by the node-semver {@code release} bundles.
     */
    static boolean allProjectsAreUpToDate(List<Project> projects,
                                          Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
                                          boolean autoInstallPeers, boolean excludeLinksFromLockfile,
                                          boolean linkWorkspacePackages, LockfileObject wantedLockfile,
                                          @Nullable Map<String, Map<String, Project>> workspacePackages,
                                          Map<String, String> files, String lockfileDir, PnpmRelease release) {
        return allProjectsAreUpToDate(projects, catalogs, autoInstallPeers, excludeLinksFromLockfile,
                linkWorkspacePackages, wantedLockfile, workspacePackages, files, lockfileDir, null, release);
    }

    /**
     * {@link #allProjectsAreUpToDate(List, Map, boolean, boolean, boolean, LockfileObject, Map, Map, String,
     * PnpmRelease)} with the {@code ignoredOptionalDependencies} the importers' check leaves out from 11.21.0.
     */
    static boolean allProjectsAreUpToDate(List<Project> projects,
                                          Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
                                          boolean autoInstallPeers, boolean excludeLinksFromLockfile,
                                          boolean linkWorkspacePackages, LockfileObject wantedLockfile,
                                          @Nullable Map<String, Map<String, Project>> workspacePackages,
                                          Map<String, String> files, String lockfileDir,
                                          @Nullable List<@Nullable Object> ignoredOptionalDependencies,
                                          PnpmRelease release) {
        return allProjectsAreUpToDate(projects, catalogs, autoInstallPeers, excludeLinksFromLockfile,
                linkWorkspacePackages, wantedLockfile, workspacePackages, files, lockfileDir,
                ignoredOptionalDependencies, null, RegistryKeys.defaults(release));
    }

    /**
     * {@link #allProjectsAreUpToDate(List, Map, boolean, boolean, boolean, LockfileObject, Map, Map, String, List,
     * PnpmRelease)} with the read-package hook the lock was resolved with, which from 11.28.7 a local directory
     * dependency's manifest goes through ({@link PnpmRelease#judgesALocalDirectoryByTheResolversRules}), and the
     * registries a locked child of one must share with its specifier.
     */
    static boolean allProjectsAreUpToDate(List<Project> projects,
                                          Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
                                          boolean autoInstallPeers, boolean excludeLinksFromLockfile,
                                          boolean linkWorkspacePackages, LockfileObject wantedLockfile,
                                          @Nullable Map<String, Map<String, Project>> workspacePackages,
                                          Map<String, String> files, String lockfileDir,
                                          @Nullable List<@Nullable Object> ignoredOptionalDependencies,
                                          @Nullable ReadPackageHook readPackageHook, RegistryKeys registryKeys) {
        PnpmRelease release = registryKeys.getRelease();
        if (!allCatalogsAreUpToDate(catalogs, wantedLockfile.getCatalogs(), release)) {
            return false;
        }
        ManifestsByDir manifestsByDir = new ManifestsByDir(workspacePackages, files, release);
        for (Project project : projects) {
            ProjectSnapshot importer = wantedLockfile.getImporters().get(project.getId());
            if (importer == null) {
                for (String depType : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                    Object deps = project.getManifest().get(depType);
                    if (deps != null && !LockfileFormatConverters.isEmpty(deps)) {
                        return false;
                    }
                }
                continue;
            }
            if (!satisfiesPackageManifest(autoInstallPeers, excludeLinksFromLockfile, ignoredOptionalDependencies,
                    linkWorkspacePackages ? workspacePackages : null, catalogs, importer, project.getManifest(),
                    release).isSatisfies() ||
                !catalogResolutionsAreUpToDate(importer, wantedLockfile.getCatalogs(), release) ||
                !localTarballDepsAreUpToDate(wantedLockfile.getPackages(), importer, release) ||
                !(release.rechecksLocalAndWorkspaceDependencies() ?
                        new LinkedPackagesCheck(linkWorkspacePackages, manifestsByDir, workspacePackages,
                                wantedLockfile.getPackages(), files, lockfileDir,
                                Js.truthy(asMap(wantedLockfile.getSettings()).get("injectWorkspacePackages")),
                                catalogs, autoInstallPeers, readPackageHook, registryKeys, release)
                                .areUpToDate(project, importer) :
                        linkedPackagesAreUpToDate(linkWorkspacePackages, manifestsByDir.byRootDir, workspacePackages,
                                wantedLockfile.getPackages(), project, importer, files, lockfileDir, release))) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code catalogResolutionsAreUpToDate} (11.22.0): no {@code catalog:} dependency of the importer records another
     * version than its catalog entry resolved to ({@link PnpmRelease#reResolvesAProjectTheCatalogEntryMovedPast}).
     */
    static boolean catalogResolutionsAreUpToDate(ProjectSnapshot importer, @Nullable Object catalogs,
                                                 PnpmRelease release) {
        for (Map.Entry<String, @Nullable String> specifier : importer.getSpecifiers().entrySet()) {
            if (catalogResolutionIsStale(importer, catalogs, specifier.getKey(), specifier.getValue(), release)) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code catalogResolutionIsStale} (11.22.0): the importer's {@code catalog:} dependency records a version other
     * than its catalog entry's; asked of the release where that is so.
     */
    static boolean catalogResolutionIsStale(ProjectSnapshot importer, @Nullable Object catalogs, String alias,
                                            @Nullable String specifier, PnpmRelease release) {
        if (specifier == null) {
            return false;
        }
        String catalogName = Catalogs.parseCatalogProtocol(specifier);
        if (catalogName == null) {
            return false;
        }
        Object catalog = catalogs instanceof Map ? ((Map<?, ?>) catalogs).get(catalogName) : null;
        Object entry = catalog instanceof Map ? ((Map<?, ?>) catalog).get(alias) : null;
        Object catalogVersion = entry instanceof Map ? ((Map<?, ?>) entry).get("version") : null;
        if (catalogVersion == null || catalogVersion == Js.UNDEFINED) {
            return false;
        }
        String ref = null;
        for (String depField : new String[]{"dependencies", "devDependencies", "optionalDependencies"}) {
            Map<String, @Nullable String> refs = importer.field(depField);
            if (refs != null && refs.get(alias) != null) {
                ref = refs.get(alias);
                break;
            }
        }
        if (ref == null) {
            return false;
        }
        String resolvedVersion = DepPath.removeSuffix(ref);
        if (NodeSemver.valid(resolvedVersion, NodeSemver.Options.DEFAULT) == null) {
            return false;
        }
        return !resolvedVersion.equals(catalogVersion) && release.reResolvesAProjectTheCatalogEntryMovedPast();
    }

    @SuppressWarnings("unchecked")
    static Satisfies satisfiesPackageManifest(boolean autoInstallPeers, boolean excludeLinksFromLockfile,
                                              @Nullable ProjectSnapshot importer, Map<String, @Nullable Object> pkg) {
        return satisfiesPackageManifest(autoInstallPeers, excludeLinksFromLockfile, importer, pkg,
                PnpmRelease.PORTED);
    }

    static Satisfies satisfiesPackageManifest(boolean autoInstallPeers, boolean excludeLinksFromLockfile,
                                              @Nullable ProjectSnapshot importer, Map<String, @Nullable Object> pkg,
                                              PnpmRelease release) {
        return satisfiesPackageManifest(autoInstallPeers, excludeLinksFromLockfile, null, importer, pkg, release);
    }

    /**
     * {@code satisfiesPackageManifest}: the importer records the manifest's specifiers and dependencies; from 11.21.0
     * the manifest's optional dependencies {@code ignoredOptionalDependencies} names left out
     * ({@link PnpmRelease#leavesIgnoredOptionalDependenciesOutOfTheImportersCheck}).
     */
    static Satisfies satisfiesPackageManifest(boolean autoInstallPeers, boolean excludeLinksFromLockfile,
                                              @Nullable List<@Nullable Object> ignoredOptionalDependencies,
                                              @Nullable ProjectSnapshot importer, Map<String, @Nullable Object> pkg,
                                              PnpmRelease release) {
        return satisfiesPackageManifest(autoInstallPeers, excludeLinksFromLockfile, ignoredOptionalDependencies,
                null, Collections.emptyMap(), importer, pkg, release);
    }

    /**
     * {@link #satisfiesPackageManifest(boolean, boolean, List, ProjectSnapshot, Map, PnpmRelease)} where
     * {@code excludeLinksFromLockfile} also leaves out a dependency that links a package of {@code workspacePackages},
     * set where {@code linkWorkspacePackages} is, and that the importer does not record, from 11.28.11
     * ({@link PnpmRelease#acceptsALockWithoutItsWorkspaceLinks}).
     */
    static Satisfies satisfiesPackageManifest(boolean autoInstallPeers, boolean excludeLinksFromLockfile,
                                              @Nullable List<@Nullable Object> ignoredOptionalDependencies,
                                              @Nullable Map<String, Map<String, Project>> workspacePackages,
                                              Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
                                              @Nullable ProjectSnapshot importer, Map<String, @Nullable Object> pkg,
                                              PnpmRelease release) {
        if (excludeLinksFromLockfile && workspacePackages != null && importer != null) {
            boolean[] excludes = new boolean[1];
            Satisfies satisfies = satisfiesPackageManifest(autoInstallPeers, (depName, spec) -> {
                boolean excluded = isLink(spec) || isWorkspaceLink(workspacePackages, catalogs, importer, depName, spec,
                        release);
                excludes[0] |= excluded && !isLink(spec);
                return excluded;
            }, ignoredOptionalDependencies, importer, pkg, release);
            if (!excludes[0] || !satisfies.isSatisfies() || release.acceptsALockWithoutItsWorkspaceLinks()) {
                return satisfies;
            }
        }
        return satisfiesPackageManifest(autoInstallPeers,
                excludeLinksFromLockfile ? (depName, spec) -> isLink(spec) : (depName, spec) -> false,
                ignoredOptionalDependencies, importer, pkg, release);
    }

    private static boolean isLink(@Nullable Object spec) {
        return spec instanceof String && ((String) spec).startsWith("link:");
    }

    // isExcludedLink (11.28.11) of a specifier that is no link: itself: the importer has none for it, and
    // findWorkspaceLinkTarget picks a workspace package by its version selector, a catalog:'s from the catalog
    private static boolean isWorkspaceLink(Map<String, Map<String, Project>> workspacePackages,
                                           Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
                                           ProjectSnapshot importer, String depName, @Nullable Object spec,
                                           PnpmRelease release) {
        if (!(spec instanceof String) || importer.getSpecifiers().get(depName) != null) {
            return false;
        }
        Catalogs.Resolution catalogResult = Catalogs.resolveFromCatalog(catalogs, depName, (String) spec, release);
        String versionSelector = "found".equals(catalogResult.getType()) ? catalogResult.getSpecifier() :
                "unused".equals(catalogResult.getType()) ? (String) spec : null;
        PickPackageFromMeta.RegistryPackageSpec selected = versionSelector == null ? null :
                PickPackageFromMeta.parseBareSpecifier(versionSelector, depName, "latest", "", release);
        Map<String, Project> versions = selected == null ? null : workspacePackages.get(selected.getName());
        return versions != null &&
               NpmResolver.pickMatchingLocalVersionOrNull(versions, selected, release) != null;
    }

    @SuppressWarnings("unchecked")
    private static Satisfies satisfiesPackageManifest(boolean autoInstallPeers,
                                                      BiPredicate<String, @Nullable Object> isExcluded,
                                                      @Nullable List<@Nullable Object> ignoredOptionalDependencies,
                                                      @Nullable ProjectSnapshot importer,
                                                      Map<String, @Nullable Object> pkg, PnpmRelease release) {
        if (importer == null) {
            return new Satisfies(false, "no importer");
        }
        Set<String> ignored = new LinkedHashSet<>();
        if (ignoredOptionalDependencies != null && !ignoredOptionalDependencies.isEmpty()) {
            List<String> patterns = new ArrayList<>();
            for (Object pattern : ignoredOptionalDependencies) {
                patterns.add(Js.string(pattern));
            }
            Predicate<String> matcher = Matcher.createMatcher(patterns, release);
            for (String name : Js.keys(field(pkg, "optionalDependencies"))) {
                if (matcher.test(name)) {
                    ignored.add(name);
                }
            }
            if (!ignored.isEmpty() && !release.leavesIgnoredOptionalDependenciesOutOfTheImportersCheck()) {
                ignored.clear();
            }
        }
        Map<String, @Nullable Object> existingDeps = new LinkedHashMap<>();
        existingDeps.putAll(field(pkg, "devDependencies"));
        existingDeps.putAll(field(pkg, "dependencies"));
        existingDeps.putAll(field(pkg, "optionalDependencies"));
        existingDeps.keySet().removeAll(ignored);
        if (autoInstallPeers) {
            Map<String, @Nullable Object> dependencies = new LinkedHashMap<>();
            for (Map.Entry<String, @Nullable Object> peer : field(pkg, "peerDependencies").entrySet()) {
                if (!existingDeps.containsKey(peer.getKey())) {
                    dependencies.put(peer.getKey(), peer.getValue());
                }
            }
            dependencies.putAll(field(pkg, "dependencies"));
            pkg = new LinkedHashMap<>(pkg);
            pkg.put("dependencies", dependencies);
            Map<String, @Nullable Object> withPeers = new LinkedHashMap<>(field(pkg, "peerDependencies"));
            withPeers.putAll(existingDeps);
            existingDeps = withPeers;
        }
        Map<String, @Nullable Object> specs = pickLockedDeps(importer.getSpecifiers(), isExcluded);
        existingDeps = pickLockedDeps(existingDeps, isExcluded);
        Diff specsDiff = diffFlatRecords(specs, existingDeps, (lockfileSpecifier, manifestSpecifier) ->
                specifiersAreEqual(lockfileSpecifier, manifestSpecifier, release));
        if (!specsDiff.isEqual()) {
            return new Satisfies(false, "specifiers in the lockfile don't match specifiers in package.json:\n" +
                                        specsDiff.display());
        }
        Object publishConfig = pkg.get("publishConfig");
        Object directory = publishConfig instanceof Map ?
                ((Map<String, @Nullable Object>) publishConfig).get("directory") : null;
        if (!Js.strictEquals(importer.getPublishDirectory(), directory)) {
            return new Satisfies(false, "\"publishDirectory\" in the lockfile (" +
                                        orUndefined(importer.getPublishDirectory()) +
                                        ") doesn't match \"publishConfig.directory\" in package.json (" +
                                        orUndefined(directory) + ")");
        }
        // from 11.26.0 (PnpmRelease#recordsALinkDirectory)
        boolean lockfileLinksPublishDirectory = importer.getPublishDirectory() != null &&
                                                importer.getPublishDirectory() != Js.UNDEFINED &&
                                                !Boolean.FALSE.equals(importer.getLinkDirectory());
        boolean manifestLinksPublishDirectory = directory != null && directory != Js.UNDEFINED &&
                                                !Boolean.FALSE.equals(((Map<String, @Nullable Object>) publishConfig)
                                                        .get("linkDirectory"));
        if (lockfileLinksPublishDirectory != manifestLinksPublishDirectory && release.recordsALinkDirectory()) {
            return new Satisfies(false, "\"linkDirectory\" in the lockfile (" + lockfileLinksPublishDirectory +
                                        ") doesn't match \"publishConfig.linkDirectory\" in package.json (" +
                                        manifestLinksPublishDirectory + ")");
        }
        Object dependenciesMeta = pkg.get("dependenciesMeta");
        if (!Js.equals(dependenciesMeta == null ? new LinkedHashMap<>() : dependenciesMeta,
                importer.getDependenciesMeta() == null ? new LinkedHashMap<>() : importer.getDependenciesMeta())) {
            return new Satisfies(false, "importer dependencies meta (" + Js.jsonStringify(
                    importer.getDependenciesMeta() == null ? Js.UNDEFINED : importer.getDependenciesMeta()) +
                    ") doesn't match package manifest dependencies meta (" +
                    Js.jsonStringify(dependenciesMeta == null ? Js.UNDEFINED : dependenciesMeta) + ")");
        }
        for (String depField : ProjectSnapshot.DEPENDENCIES_FIELDS) {
            Map<String, @Nullable String> importerDeps = importer.field(depField) == null ? new LinkedHashMap<>() :
                    importer.field(depField);
            Map<String, @Nullable Object> pkgDeps = field(pkg, depField);
            if (!"devDependencies".equals(depField) && !ignored.isEmpty()) {
                pkgDeps = new LinkedHashMap<>(pkgDeps);
                pkgDeps.keySet().removeAll(ignored);
            }
            pkgDeps = pickLockedDeps(pkgDeps, isExcluded);
            List<String> pkgDepNames = new ArrayList<>();
            for (String depName : Js.keys(pkgDeps)) {
                if ("devDependencies".equals(depField) &&
                    (Js.truthy(field(pkg, "optionalDependencies").get(depName)) ||
                     Js.truthy(field(pkg, "dependencies").get(depName)))) {
                    continue;
                }
                if ("dependencies".equals(depField) && Js.truthy(field(pkg, "optionalDependencies").get(depName))) {
                    continue;
                }
                pkgDepNames.add(depName);
            }
            if (pkgDepNames.size() != importerDeps.size() && pkgDepNames.size() != countOfNonLinkedDeps(importerDeps)) {
                return new Satisfies(false, "\"" + depField + "\" in the lockfile (" + Js.jsonStringify(importerDeps) +
                                            ") doesn't match the same field in package.json (" +
                                            Js.jsonStringify(pkgDeps) + ")");
            }
            for (String depName : pkgDepNames) {
                String specifier = importer.getSpecifiers().get(depName);
                if (!Js.truthy(importerDeps.get(depName)) ||
                    !specifiersAreEqual(specifier, pkgDeps.get(depName), release)) {
                    return new Satisfies(false, "importer " + depField + "." + depName + " specifier " +
                                                orUndefined(specifier) + " don't match package manifest specifier (" +
                                                Js.string(pkgDeps.get(depName)) + ")");
                }
                if (specifier == null || !release.checksTheLockedVersionOfAnImporter()) {
                    continue;
                }
                String range = release.underSemver(semver -> NodeSemver.validRange(specifier,
                        NodeSemver.Options.DEFAULT.release(semver)));
                if (range == null) {
                    continue;
                }
                String lockedVersion = DepPath.removeSuffix(importerDeps.get(depName));
                DepPath.RegistryQualifiedVersion qualified = DepPath.parseRegistryQualifiedVersion(lockedVersion);
                String version = qualified == null ? lockedVersion : qualified.getVersion();
                if (NodeSemver.valid(version, NodeSemver.Options.DEFAULT) != null &&
                    !release.underSemver(semver -> NodeSemver.satisfies(version, specifier,
                            NodeSemver.Options.DEFAULT.release(semver))) &&
                    (qualified == null || release.checksTheRegistryQualifiedVersionOfAnImporter()) &&
                    !("*".equals(range) && release.acceptsAnyVersionOfAStarRange())) {
                    return new Satisfies(false, "The importer resolution is broken at dependency \"" + depName +
                                                "\": version \"" + version + "\" doesn't satisfy range \"" +
                                                specifier + "\"");
                }
            }
        }
        return new Satisfies(true, null);
    }

    private static String orUndefined(@Nullable Object value) {
        return value == null ? "undefined" : Js.string(value);
    }

    private static int countOfNonLinkedDeps(Map<String, @Nullable String> lockfileDeps) {
        int count = 0;
        for (String ref : lockfileDeps.values()) {
            if (ref == null || !ref.contains("link:") && !ref.contains("file:")) {
                count++;
            }
        }
        return count;
    }

    private static Map<String, @Nullable Object> pickLockedDeps(Map<String, @Nullable ?> deps,
                                                                BiPredicate<String, @Nullable Object> isExcluded) {
        Map<String, @Nullable Object> out = new LinkedHashMap<>();
        for (String key : Js.keys(deps)) {
            Object spec = deps.get(key);
            if (!isExcluded.test(key, spec)) {
                out.put(key, spec);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static Map<String, @Nullable Object> field(Map<String, @Nullable Object> pkg, String field) {
        Object value = pkg.get(field);
        if (value instanceof Map) {
            return (Map<String, @Nullable Object>) value;
        }
        return new LinkedHashMap<>();
    }

    /**
     * {@code diffFlatRecords}: what {@code right} adds, removes and changes from {@code left}.
     */
    @Value
    static class Diff {
        List<String[]> added;
        List<String[]> removed;
        List<String[]> modified;

        boolean isEqual() {
            return added.isEmpty() && removed.isEmpty() && modified.isEmpty();
        }

        String display() {
            StringBuilder result = new StringBuilder();
            if (!added.isEmpty()) {
                result.append("* ").append(added.size()).append(" dependencies were added: ");
                List<String> items = new ArrayList<>();
                for (String[] a : added) {
                    items.add(a[0] + "@" + a[1]);
                }
                result.append(String.join(", ", items)).append('\n');
            }
            if (!removed.isEmpty()) {
                result.append("* ").append(removed.size()).append(" dependencies were removed: ");
                List<String> items = new ArrayList<>();
                for (String[] r : removed) {
                    items.add(r[0] + "@" + r[1]);
                }
                result.append(String.join(", ", items)).append('\n');
            }
            if (!modified.isEmpty()) {
                result.append("* ").append(modified.size()).append(" dependencies are mismatched:\n");
                for (String[] m : modified) {
                    result.append("  - ").append(m[0]).append(" (lockfile: ").append(m[1]).append(", manifest: ")
                            .append(m[2]).append(")\n");
                }
            }
            return result.toString();
        }
    }

    static Diff diffFlatRecords(Map<String, @Nullable ?> left, Map<String, @Nullable ?> right) {
        return diffFlatRecords(left, right, Js::strictEquals);
    }

    /**
     * {@link #diffFlatRecords(Map, Map)} with the values compared by {@code areValuesEqual} (11.14.0's parameter).
     */
    static Diff diffFlatRecords(Map<String, @Nullable ?> left, Map<String, @Nullable ?> right,
                                BiPredicate<@Nullable Object, @Nullable Object> areValuesEqual) {
        Diff result = new Diff(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        for (String key : Js.keys(left)) {
            Object value = left.get(key);
            if (!right.containsKey(key)) {
                result.getRemoved().add(new String[]{key, Js.string(value)});
            } else if (!areValuesEqual.test(value, right.get(key))) {
                result.getModified().add(new String[]{key, Js.string(value), Js.string(right.get(key))});
            }
        }
        for (String key : Js.keys(right)) {
            if (!left.containsKey(key)) {
                result.getAdded().add(new String[]{key, Js.string(right.get(key))});
            }
        }
        return result;
    }

    /**
     * {@code localTarballDepsAreUpToDate}: a local tarball's integrity is the hash of its bytes, which the engine is
     * not given.
     */
    static boolean localTarballDepsAreUpToDate(@Nullable Map<String, PackageSnapshot> lockfilePackages,
                                               ProjectSnapshot snapshot, PnpmRelease release) {
        for (String depField : ProjectSnapshot.DEPENDENCIES_FIELDS) {
            Map<String, @Nullable String> lockfileDeps = snapshot.field(depField);
            if (lockfileDeps == null) {
                continue;
            }
            for (Map.Entry<String, @Nullable String> dep : lockfileDeps.entrySet()) {
                String ref = dep.getValue();
                if (ref == null || !ref.startsWith("file:")) {
                    continue;
                }
                String depPath = DepPath.refToRelative(ref, dep.getKey());
                if (depPath == null) {
                    continue;
                }
                String tarballRefWithoutPeersSuffix = DepPath.parse(depPath).getNonSemverVersion();
                if (tarballRefWithoutPeersSuffix == null ||
                    !refIsLocalTarball(tarballRefWithoutPeersSuffix, false, release)) {
                    continue;
                }
                if (lockfilePackages == null || lockfilePackages.get(depPath) == null) {
                    return false;
                }
                throw new CannotKnow("the integrity of the local tarball " + tarballRefWithoutPeersSuffix +
                                     " (pnpm hashes the file on every install)");
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static boolean linkedPackagesAreUpToDate(boolean linkWorkspacePackages,
                                                     Map<String, Map<String, @Nullable Object>> manifestsByDir,
                                                     @Nullable Map<String, Map<String, Project>> workspacePackages,
                                                     @Nullable Map<String, PackageSnapshot> lockfilePackages,
                                                     Project project, ProjectSnapshot snapshot,
                                                     Map<String, String> files, String lockfileDir,
                                                     PnpmRelease release) {
        for (String depField : ProjectSnapshot.DEPENDENCIES_FIELDS) {
            Map<String, @Nullable String> lockfileDeps = snapshot.field(depField);
            Object manifestDeps = project.getManifest().get(depField);
            if (lockfileDeps == null || !(manifestDeps instanceof Map)) {
                continue;
            }
            for (String depName : Js.keys(lockfileDeps)) {
                Object currentSpecValue = ((Map<String, @Nullable Object>) manifestDeps).get(depName);
                if (!Js.truthy(currentSpecValue)) {
                    continue;
                }
                String currentSpec = Js.string(currentSpecValue);
                String lockfileRef = lockfileDeps.get(depName);
                if (lockfileRef == null) {
                    throw new LockfileFormatConverters.TypeError(
                            "Cannot read properties of undefined (reading 'startsWith')");
                }
                String specifier = snapshot.getSpecifiers().get(depName);
                if (specifier != null && refIsLocalDirectory(specifier, false, release)) {
                    if (lockfileRef.startsWith("link:")) {
                        continue;
                    }
                    String depPath = DepPath.refToRelative(lockfileRef, depName);
                    if (depPath == null || !isLocalFileDepUpdated(lockfilePackages == null ? null :
                            lockfilePackages.get(depPath), files, lockfileDir, release)) {
                        return false;
                    }
                    continue;
                }
                boolean isLinked = lockfileRef.startsWith("link:");
                if (isLinked && (currentSpec.startsWith("link:") || currentSpec.startsWith("file:") ||
                                 currentSpec.startsWith("workspace:."))) {
                    continue;
                }
                if (isLinked && "tag".equals(versionSelectorType(currentSpec, release))) {
                    continue;
                }
                String linkedDir;
                if (isLinked) {
                    linkedDir = RootRelativePath.join(project.getRootDir(), lockfileRef.substring(5));
                } else {
                    Map<String, Project> versions = workspacePackages == null ? null : workspacePackages.get(depName);
                    Project linked = versions == null ? null : versions.get(lockfileRef);
                    linkedDir = linked == null ? null : linked.getRootDir();
                }
                if (linkedDir == null) {
                    continue;
                }
                if (!linkWorkspacePackages && !currentSpec.startsWith("workspace:")) {
                    continue;
                }
                Map<String, @Nullable Object> linkedPkg = manifestsByDir.get(linkedDir);
                if (linkedPkg == null) {
                    linkedPkg = readPackageJson(files, linkedDir);
                }
                String availableRange = getVersionRange(currentSpec);
                String linkedVersion = linkedPkg == null ? null : Js.string(linkedPkg.get("version"));
                boolean localPackageSatisfiesRange = "*".equals(availableRange) || "^".equals(availableRange) ||
                                                     "~".equals(availableRange) ||
                                                     linkedVersion != null && release.underSemver(semver ->
                                                             NodeSemver.satisfies(linkedVersion, availableRange,
                                                                     NodeSemver.Options.LOOSE.release(semver)));
                if (isLinked != localPackageSatisfiesRange) {
                    return false;
                }
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> asMap(@Nullable Object value) {
        return value instanceof Map ? (Map<String, @Nullable Object>) value : new LinkedHashMap<>();
    }

    // the aliases a project depends on, which supply the peers of its dependencies
    private static Map<String, Object> dependencyAliases(Map<String, @Nullable Object> manifest) {
        Map<String, Object> aliases = new LinkedHashMap<>();
        for (String depField : ProjectSnapshot.DEPENDENCIES_FIELDS) {
            for (String alias : Js.ownKeys(manifest.get(depField))) {
                aliases.put(alias, true);
            }
        }
        return aliases;
    }

    /**
     * {@code getWorkspacePackagesByDirectory}: the manifest of a project by its directory, from 11.28.1 by the
     * {@code publishConfig.directory} it links from too, which a project listed later takes over, from 11.28.12 never
     * the directory of another project; else the directory's own package.json.
     */
    private static final class ManifestsByDir {
        private final Map<String, Map<String, @Nullable Object>> byRootDir = new LinkedHashMap<>();
        private final Map<String, Map<String, @Nullable Object>> byLastLinkedDir = new LinkedHashMap<>();
        private final Map<String, Map<String, @Nullable Object>> byFirstLinkedDir = new LinkedHashMap<>();
        private final Map<String, String> files;
        private final PnpmRelease release;

        private ManifestsByDir(@Nullable Map<String, Map<String, Project>> workspacePackages,
                               Map<String, String> files, PnpmRelease release) {
            this.files = files;
            this.release = release;
            if (workspacePackages == null) {
                return;
            }
            for (Map<String, Project> versions : workspacePackages.values()) {
                for (Project project : versions.values()) {
                    Map<String, @Nullable Object> manifest = project.getManifest();
                    byRootDir.put(project.getRootDir(), manifest);
                    byLastLinkedDir.put(project.getRootDir(), manifest);
                    String linkedDir = NpmResolver.resolveLocalPackageDir(project);
                    byLastLinkedDir.put(linkedDir, manifest);
                    byFirstLinkedDir.putIfAbsent(linkedDir, manifest);
                }
            }
            byFirstLinkedDir.putAll(byRootDir);
        }

        private @Nullable Map<String, @Nullable Object> read(String dir) {
            Map<String, @Nullable Object> byRoot = byRootDir.get(dir);
            Map<String, @Nullable Object> byLast = byLastLinkedDir.get(dir);
            Map<String, @Nullable Object> byFirst = byFirstLinkedDir.get(dir);
            if (byLast != byFirst && release.keepsAProjectsManifestInItsOwnDirectory()) {
                byLast = byFirst;
            }
            Map<String, @Nullable Object> manifest = byRoot == byLast ||
                                                     !release.readsTheManifestOfALinkedPublishDirectory() ? byRoot :
                    byLast;
            return manifest != null ? manifest : readPackageJson(files, dir);
        }

        // asked of the release where the manifests it may read are judged differently
        private boolean judge(String dir, Predicate<@Nullable Map<String, @Nullable Object>> judge) {
            boolean byRoot = judge.test(manifest(byRootDir, dir));
            boolean byLast = judge.test(manifest(byLastLinkedDir, dir));
            boolean byFirst = judge.test(manifest(byFirstLinkedDir, dir));
            boolean byLinkedDir = byLast == byFirst ||
                                  !release.keepsAProjectsManifestInItsOwnDirectory() ? byLast : byFirst;
            return byRoot == byLinkedDir || !release.readsTheManifestOfALinkedPublishDirectory() ? byRoot :
                    byLinkedDir;
        }

        private @Nullable Map<String, @Nullable Object> manifest(Map<String, Map<String, @Nullable Object>> byDir,
                                                                 String dir) {
            Map<String, @Nullable Object> manifest = byDir.get(dir);
            return manifest != null ? manifest : readPackageJson(files, dir);
        }
    }

    /**
     * A walk of {@code localDirectoryDepIsUpToDate} (11.28.7): the aliases of every ancestor, which supply the
     * package's peers; the peer scopes each snapshot was checked in; every peer the lock records for a package,
     * which bounds the part of a scope a package's descendants can take; and whether a path specifier declared the
     * package, whose {@code catalog:} children the resolver leaves as they are written.
     */
    @RequiredArgsConstructor
    private static final class DirectoryWalk {
        private final Map<String, ?> parentPkgAliases;
        private final IdentityHashMap<PackageSnapshot, Set<String>> visited;
        private final List<String> recordedPeers;
        private final boolean declaredByPath;
    }

    /**
     * nestedDirectoryPackages.ts (11.28.10), {@code findNestedDirectoryPackages} with {@code includesOptional}: a
     * directory package that a package other than a directory depends on, such as one an override gives a registry
     * package, with the reference a parent records it by, every package that depends on it, directly or not, and their
     * aliases, which supply its peers.
     */
    @Value
    private static class NestedDirectoryPackage {
        String depPath;
        PackageSnapshot snapshot;
        String ref;
        Set<String> ancestors;
        Map<String, Object> ancestorAliases;

        private static List<NestedDirectoryPackage> find(@Nullable Map<String, PackageSnapshot> packages) {
            List<NestedDirectoryPackage> nested = new ArrayList<>();
            if (packages == null || packages.values().stream().noneMatch(NestedDirectoryPackage::isDirectoryPackage)) {
                return nested;
            }
            Map<String, String> refs = new LinkedHashMap<>();
            for (PackageSnapshot parent : packages.values()) {
                if (!isDirectoryPackage(parent)) {
                    forEachChild(parent, (alias, ref) -> {
                        String depPath = ref.contains("file:") ? DepPath.refToRelative(ref, alias) : null;
                        if (depPath != null && isDirectoryPackage(packages.get(depPath))) {
                            refs.putIfAbsent(depPath, ref);
                        }
                    });
                }
            }
            if (refs.isEmpty()) {
                return nested;
            }
            Map<String, Set<String>> parents = new LinkedHashMap<>();
            packages.forEach((parentDepPath, parent) -> forEachChild(parent, (alias, ref) -> {
                String depPath = DepPath.refToRelative(ref, alias);
                if (depPath != null) {
                    parents.computeIfAbsent(depPath, d -> new LinkedHashSet<>()).add(parentDepPath);
                }
            }));
            refs.forEach((depPath, ref) -> {
                Set<String> ancestors = ancestorsOf(parents, depPath);
                Map<String, Object> ancestorAliases = new LinkedHashMap<>();
                for (String ancestor : ancestors) {
                    forEachChild(packages.get(ancestor), (alias, childRef) -> {
                        if (DepPath.refToRelative(childRef, alias) != null) {
                            ancestorAliases.put(alias, true);
                        }
                    });
                }
                nested.add(new NestedDirectoryPackage(depPath, packages.get(depPath), ref, ancestors,
                        ancestorAliases));
            });
            return nested;
        }

        private static boolean isDirectoryPackage(@Nullable PackageSnapshot snapshot) {
            return snapshot != null && snapshot.getResolution() != null &&
                   snapshot.getResolution().containsKey("directory");
        }

        private static void forEachChild(PackageSnapshot snapshot, BiConsumer<String, String> child) {
            for (Map<String, @Nullable String> deps : Arrays.asList(snapshot.getDependencies(),
                    snapshot.getOptionalDependencies())) {
                for (String alias : Js.ownKeys(deps)) {
                    child.accept(alias, Js.string(deps.get(alias)));
                }
            }
        }

        private static Set<String> ancestorsOf(Map<String, Set<String>> parents, String depPath) {
            Set<String> ancestors = new LinkedHashSet<>();
            Deque<String> queue = new ArrayDeque<>(Collections.singletonList(depPath));
            while (!queue.isEmpty()) {
                for (String parent : parents.getOrDefault(queue.removeLast(), Collections.emptySet())) {
                    if (!parent.equals(depPath) && ancestors.add(parent)) {
                        queue.addLast(parent);
                    }
                }
            }
            return ancestors;
        }
    }

    /**
     * {@code checkLinkedPackagesAreUpToDate} from 11.28.0 ({@link PnpmRelease#rechecksLocalAndWorkspaceDependencies}),
     * with {@code skipLocalDirectoryDependencies} unset, as a lock-only install calls it.
     */
    @RequiredArgsConstructor
    private static final class LinkedPackagesCheck {
        private final boolean linkWorkspacePackages;
        private final ManifestsByDir manifestsByDir;
        private final @Nullable Map<String, Map<String, Project>> workspacePackages;
        private final @Nullable Map<String, PackageSnapshot> lockfilePackages;
        private final Map<String, String> files;
        private final String lockfileDir;
        private final boolean injectWorkspacePackages;
        private final Map<String, @Nullable Map<String, @Nullable Object>> catalogs;
        private final boolean autoInstallPeers;
        private final @Nullable ReadPackageHook readPackageHook;
        private final RegistryKeys registryKeys;
        private final PnpmRelease release;
        private final Map<String, @Nullable Map<String, @Nullable Object>> hookedManifests = new LinkedHashMap<>();
        private @Nullable List<String> recordedPeers;
        private @Nullable List<NestedDirectoryPackage> nestedDirectoryPackages;

        @SuppressWarnings("unchecked")
        boolean areUpToDate(Project project, ProjectSnapshot snapshot) {
            for (String depField : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                Map<String, @Nullable String> lockfileDeps = snapshot.field(depField);
                Object manifestDeps = project.getManifest().get(depField);
                if (lockfileDeps == null || !(manifestDeps instanceof Map)) {
                    continue;
                }
                for (String depName : Js.keys(lockfileDeps)) {
                    Object currentSpec = ((Map<String, @Nullable Object>) manifestDeps).get(depName);
                    if (!Js.truthy(currentSpec)) {
                        continue;
                    }
                    String lockfileRef = lockfileDeps.get(depName);
                    if (lockfileRef == null) {
                        throw new LockfileFormatConverters.TypeError(
                                "Cannot read properties of undefined (reading 'startsWith')");
                    }
                    if (!checkDependency(project, snapshot, depName, Js.string(currentSpec), lockfileRef)) {
                        return false;
                    }
                }
            }
            return nestedDirectoryPackagesAreUpToDate(project, snapshot);
        }

        // from 11.28.10 (PnpmRelease#checksTheDirectoriesBeneathARegistryPackage), asked where one is outdated or its
        // check throws
        private boolean nestedDirectoryPackagesAreUpToDate(Project project, ProjectSnapshot snapshot) {
            boolean upToDate;
            try {
                upToDate = checkNestedDirectoryPackages(project, snapshot);
            } catch (CannotKnow | JsError | PnpmError e) {
                if (release.checksTheDirectoriesBeneathARegistryPackage()) {
                    throw e;
                }
                return true;
            }
            return upToDate || !release.checksTheDirectoriesBeneathARegistryPackage();
        }

        private boolean checkNestedDirectoryPackages(Project project, ProjectSnapshot snapshot) {
            if (nestedDirectoryPackages == null) {
                nestedDirectoryPackages = NestedDirectoryPackage.find(lockfilePackages);
            }
            if (nestedDirectoryPackages.isEmpty()) {
                return true;
            }
            Set<String> reached = new LinkedHashSet<>();
            for (String depField : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                Map<String, @Nullable String> refs = snapshot.field(depField);
                for (String alias : Js.ownKeys(refs)) {
                    reached.add(DepPath.refToRelative(Js.string(refs.get(alias)), alias));
                }
            }
            for (NestedDirectoryPackage nested : nestedDirectoryPackages) {
                if (isDeployDirectoryRef(nested.getRef(), nested.getSnapshot()) ||
                    !reached.contains(nested.getDepPath()) &&
                    Collections.disjoint(reached, nested.getAncestors())) {
                    continue;
                }
                Map<String, Object> parentPkgAliases = new LinkedHashMap<>(nested.getAncestorAliases());
                parentPkgAliases.putAll(dependencyAliases(project.getManifest()));
                if (!localDirectoryDepIsUpToDate(nested.getSnapshot(), parentPkgAliases, false)) {
                    return false;
                }
            }
            return true;
        }

        // a directory pnpm deploy wrote, its dependencies converted from the lock it deployed
        private boolean isDeployDirectoryRef(String ref, PackageSnapshot pkgSnapshot) {
            String refWithoutSuffix = DepPath.removeSuffix(ref);
            int aliasEnd = refWithoutSuffix.indexOf("@file://", 1);
            if (aliasEnd == -1) {
                return false;
            }
            String filePath = refWithoutSuffix.substring(aliasEnd + "@file:".length());
            return refIsLocalDirectory("file:" + filePath, true, release) &&
                   (filePath.startsWith("///") || pkgSnapshot.getResolution() == null ||
                    !filePath.equals(pkgSnapshot.getResolution().get("directory")));
        }

        private boolean checkDependency(Project project, ProjectSnapshot snapshot, String depName,
                                        String currentSpec, String lockfileRef) {
            boolean isWorkspaceRange = currentSpec.startsWith("workspace:") &&
                                       !isWorkspacePath(currentSpec.substring(10));
            String specifier = snapshot.getSpecifiers().get(depName);
            if (specifier != null && refIsLocalDirectory(specifier, true, release) || isLocalDirectoryRef(lockfileRef)) {
                if (lockfileRef.startsWith("link:")) {
                    return true;
                }
                if (isWorkspaceRange && !isInjected(project, snapshot, depName)) {
                    return false;
                }
                String depPath = DepPath.refToRelative(lockfileRef, depName);
                PackageSnapshot pkgSnapshot = depPath == null || lockfilePackages == null ? null :
                        lockfilePackages.get(depPath);
                if (pkgSnapshot == null || !(release.judgesALocalDirectoryByTheResolversRules() ?
                        isDeployDirectoryRef(lockfileRef, pkgSnapshot) ||
                        localDirectoryDepIsUpToDate(pkgSnapshot, dependencyAliases(project.getManifest()),
                                PackageRequester.isLocalFilesystemSpecifier(currentSpec, release)) :
                        isLocalFileDepUpdated(pkgSnapshot))) {
                    return false;
                }
                return !isWorkspaceRange || checkInjectedWorkspacePackage(depName, currentSpec, pkgSnapshot);
            }
            boolean isLinked = lockfileRef.startsWith("link:");
            if (isLinked) {
                if (currentSpec.startsWith("link:") || currentSpec.startsWith("file:") ||
                    currentSpec.startsWith("workspace:") && isWorkspacePath(currentSpec.substring(10))) {
                    return localPathMatches(currentSpec, project.getRootDir(), lockfileRef.substring(5),
                            project.getRootDir());
                }
            }
            String pkgName = getTargetPkgName(currentSpec, depName);
            String availableRange = versionRange(currentSpec);
            if (isLinked && "tag".equals(versionSelectorType(availableRange, release))) {
                return true;
            }
            Map<String, Project> workspacePackagesWithName = workspacePackages == null ? null :
                    workspacePackages.get(pkgName);
            String linkedDir;
            if (isLinked) {
                linkedDir = RootRelativePath.join(project.getRootDir(), lockfileRef.substring(5));
            } else {
                Project linked = workspacePackagesWithName == null ? null :
                        workspacePackagesWithName.get(DepPath.removeSuffix(lockfileRef));
                linkedDir = linked == null ? null : linked.getRootDir();
            }
            if (linkedDir == null) {
                if (isWorkspaceRange && workspacePackagesWithName != null) {
                    for (Project candidate : workspacePackagesWithName.values()) {
                        if (versionSatisfies(candidate.getManifest().get("version"), availableRange)) {
                            return false;
                        }
                    }
                }
                return true;
            }
            if (!linkWorkspacePackages && !currentSpec.startsWith("workspace:")) {
                return true;
            }
            if (isLinked && isWorkspaceRange && workspacePackagesWithName != null) {
                boolean inside = false;
                for (Project candidate : workspacePackagesWithName.values()) {
                    if (isSubdirectory(candidate.getRootDir(), linkedDir)) {
                        inside = true;
                        break;
                    }
                }
                if (!inside) {
                    return false;
                }
            }
            return manifestsByDir.judge(linkedDir, linkedPkg ->
                    isLinked == (linkedPkg == null ? isAnyVersion(availableRange) &&
                                                     !release.judgesAWorkspaceRangeAsTheResolverDoes() :
                            versionSatisfies(linkedPkg.get("version"), availableRange)));
        }

        // from 11.28.12 the specifier's path is read as the local resolver reads it
        // (PnpmRelease#readsALocalPathAsTheResolverDoes), asked where that is another path
        private boolean localPathMatches(String spec, String baseDir, String recorded, String recordedBaseDir) {
            String rawPath = spec.substring(spec.indexOf(':') + 1);
            String normalized = PackageRequester.normalizeBareSpec(spec);
            String path = withoutDot(rawPath).equals(withoutDot(normalized)) ||
                          !release.readsALocalPathAsTheResolverDoes() ? rawPath : normalized;
            return resolveSpecPath(baseDir, path).equals(resolveSpecPath(recordedBaseDir, recorded));
        }

        private static String withoutDot(String path) {
            return path.startsWith("./") ? path.substring(2) : path;
        }

        private boolean checkInjectedWorkspacePackage(String depName, String currentSpec,
                                                      PackageSnapshot pkgSnapshot) {
            String range = versionRange(currentSpec);
            Map<String, @Nullable Object> resolution = pkgSnapshot.getResolution();
            if (resolution == null || !resolution.containsKey("directory") ||
                "tag".equals(versionSelectorType(range, release))) {
                return true;
            }
            return manifestsByDir.judge(RootRelativePath.join(lockfileDir, Js.string(resolution.get("directory"))),
                    injectedPkg -> injectedPkg != null &&
                                   getTargetPkgName(currentSpec, depName).equals(injectedPkg.get("name")) &&
                                   versionSatisfies(injectedPkg.get("version"), range));
        }

        private boolean isInjected(Project project, ProjectSnapshot snapshot, String depName) {
            return injectWorkspacePackages ||
                   Js.truthy(asMap(asMap(project.getManifest().get("dependenciesMeta")).get(depName)).get("injected")) ||
                   Js.truthy(asMap(asMap(snapshot.getDependenciesMeta()).get(depName)).get("injected"));
        }

        private boolean versionSatisfies(@Nullable Object version, String range) {
            return versionSatisfies(version, range, isAnyVersion(range) || satisfiesLoose(version, range));
        }

        // from 11.28.12 whether the resolver picks a workspace project at the version
        // (PnpmRelease#judgesAWorkspaceRangeAsTheResolverDoes), asked where that is not what the range admits
        private boolean versionSatisfies(@Nullable Object version, String range, boolean admitted) {
            boolean resolved = NpmResolver.resolveWorkspaceRange(range, Collections.singletonList(
                    version instanceof String ? (String) version : ""), release) != null;
            return admitted == resolved || !release.judgesAWorkspaceRangeAsTheResolverDoes() ? admitted : resolved;
        }

        private static boolean isAnyVersion(String range) {
            return "*".equals(range) || "^".equals(range) || "~".equals(range);
        }

        private boolean satisfiesLoose(@Nullable Object version, String range) {
            return version instanceof String && release.underSemver(semver -> NodeSemver.satisfies((String) version,
                    range, NodeSemver.Options.LOOSE.release(semver)));
        }

        private boolean isLocalFileDepUpdated(PackageSnapshot pkgSnapshot) {
            return isLocalFileDepUpdated(pkgSnapshot, Collections.newSetFromMap(new IdentityHashMap<>()));
        }

        // from 11.28.7 a directory child whose spec still matches is checked against its own snapshot, each once
        // (PnpmRelease#checksTheLocalDirectoriesBeneathALocalDirectory)
        @SuppressWarnings("unchecked")
        private boolean isLocalFileDepUpdated(PackageSnapshot pkgSnapshot, Set<PackageSnapshot> visited) {
            if (!visited.add(pkgSnapshot)) {
                return true;
            }
            Map<String, @Nullable Object> resolution = pkgSnapshot.getResolution();
            if (resolution == null || !resolution.containsKey("directory")) {
                return true;
            }
            String localDepDir = RootRelativePath.join(lockfileDir, Js.string(resolution.get("directory")));
            Map<String, @Nullable Object> manifest = manifestsByDir.read(localDepDir);
            if (manifest == null) {
                return false;
            }
            Map<String, @Nullable Object> manifestPeerMeta = field(manifest, "peerDependenciesMeta");
            Map<String, @Nullable Object> lockfilePeerMeta = asMap(pkgSnapshot.getPeerDependenciesMeta());
            for (String name : Js.keys(manifestPeerMeta)) {
                if (Js.truthy(asMap(manifestPeerMeta.get(name)).get("optional")) !=
                    Js.truthy(asMap(lockfilePeerMeta.get(name)).get("optional"))) {
                    return false;
                }
            }
            for (String name : Js.keys(lockfilePeerMeta)) {
                if (Js.truthy(asMap(lockfilePeerMeta.get(name)).get("optional")) !=
                    Js.truthy(asMap(manifestPeerMeta.get(name)).get("optional"))) {
                    return false;
                }
            }
            for (String depField : new String[]{"optionalDependencies", "dependencies", "peerDependencies"}) {
                Map<String, @Nullable Object> manifestDeps = field(manifest, depField);
                Object lockfileDepsValue = "optionalDependencies".equals(depField) ?
                        pkgSnapshot.getOptionalDependencies() : "dependencies".equals(depField) ?
                        pkgSnapshot.getDependencies() : pkgSnapshot.getPeerDependencies();
                Map<String, @Nullable Object> lockfileDeps = lockfileDepsValue instanceof Map ?
                        (Map<String, @Nullable Object>) lockfileDepsValue : new LinkedHashMap<>();
                for (String depName : lockfileDeps.keySet()) {
                    if (!Js.truthy(manifestDeps.get(depName))) {
                        return false;
                    }
                }
                for (String depName : Js.keys(manifestDeps)) {
                    if (!Js.truthy(lockfileDeps.get(depName)) || !localSubdependencyIsUpdated(localDepDir, depName,
                            Js.string(manifestDeps.get(depName)), Js.string(lockfileDeps.get(depName)))) {
                        return false;
                    }
                    String currentSpec = Js.string(manifestDeps.get(depName));
                    if (release.checksTheLocalDirectoriesBeneathALocalDirectory() &&
                        (currentSpec.startsWith("link:") || currentSpec.startsWith("file:") ||
                         currentSpec.startsWith("workspace:")) &&
                        !localChildIsUpdated(depName, currentSpec, Js.string(lockfileDeps.get(depName)), visited)) {
                        return false;
                    }
                }
            }
            return true;
        }

        // localChildIsUpToDate (11.28.7): a link has no snapshot to check; a workspace child with none is the
        // workspace's to check, a file: one with none an incomplete entry
        private boolean localChildIsUpdated(String depName, String currentSpec, String lockfileDep,
                                            Set<PackageSnapshot> visited) {
            String depPath = DepPath.refToRelative(lockfileDep, depName);
            if (depPath == null) {
                return true;
            }
            PackageSnapshot childSnapshot = lockfilePackages == null ? null : lockfilePackages.get(depPath);
            if (childSnapshot == null) {
                return currentSpec.startsWith("workspace:");
            }
            return isLocalFileDepUpdated(childSnapshot, visited);
        }

        /**
         * {@code localDirectoryDepIsUpToDate} (11.28.7), as an install that may resolve calls it
         * ({@code frozenLockfile} unset): {@code parentPkgAliases} are the dependencies of the project that depends on
         * the package, which supply its peers.
         */
        private boolean localDirectoryDepIsUpToDate(PackageSnapshot pkgSnapshot, Map<String, ?> parentPkgAliases,
                                                    boolean declaredByPath) {
            return localDirectoryDepIsUpToDate(pkgSnapshot, new DirectoryWalk(parentPkgAliases,
                    new IdentityHashMap<>(), recordedPeers(), declaredByPath));
        }

        private boolean localDirectoryDepIsUpToDate(PackageSnapshot pkgSnapshot, DirectoryWalk walk) {
            Map<String, @Nullable Object> resolution = pkgSnapshot.getResolution();
            if (resolution == null || !resolution.containsKey("directory")) {
                return true;
            }
            String localDepDir = RootRelativePath.join(lockfileDir, Js.string(resolution.get("directory")));
            Map<String, @Nullable Object> manifest = hookedManifest(localDepDir);
            if (!markVisited(walk, pkgSnapshot, manifest)) {
                return true;
            }
            Map<String, @Nullable Object> preparedManifest = ResolveDependencies.prepareDependencyManifest(
                    ReadPackageHook.deepCopy(manifest), autoInstallPeers, walk.parentPkgAliases, release);
            if (!recordedPeersMatch(manifest, pkgSnapshot) ||
                walk.declaredByPath && !autoInstalledPeersMatchCatalog(preparedManifest, pkgSnapshot, walk) &&
                release.checksTheCatalogPeersOfAPathDependency()) {
                return false;
            }
            List<ResolveDependencies.WantedDependency> children = ResolveDependencies.getNonDevWantedDependencies(
                    preparedManifest, release);
            if (!recordedChildrenAreExpected(manifest, children, pkgSnapshot)) {
                return false;
            }
            Map<String, @Nullable Object> childAliases = new LinkedHashMap<>(walk.parentPkgAliases);
            for (String alias : Js.ownKeys(pkgSnapshot.getDependencies())) {
                childAliases.put(alias, true);
            }
            for (String alias : Js.ownKeys(pkgSnapshot.getOptionalDependencies())) {
                childAliases.put(alias, true);
            }
            for (ResolveDependencies.WantedDependency child : children) {
                DirectoryWalk childWalk = new DirectoryWalk(childAliases, walk.visited, walk.recordedPeers,
                        PackageRequester.isLocalFilesystemSpecifier(child.getBareSpecifier(), release));
                if (!childIsUpToDate(localDepDir, pkgSnapshot, child, childWalk) ||
                    walk.declaredByPath && Catalogs.parseCatalogProtocol(child.getBareSpecifier()) != null &&
                    release.refusesTheCatalogChildrenOfAPathDependency()) {
                    return false;
                }
            }
            return true;
        }

        private List<String> recordedPeers() {
            if (recordedPeers == null) {
                Set<String> peers = new LinkedHashSet<>();
                if (lockfilePackages != null) {
                    for (PackageSnapshot pkg : lockfilePackages.values()) {
                        peers.addAll(Js.ownKeys(pkg.getPeerDependencies()));
                    }
                }
                recordedPeers = new ArrayList<>(peers);
            }
            return recordedPeers;
        }

        // a revisit in the same peer scope is a cycle or a shared dependency already being checked
        private boolean markVisited(DirectoryWalk walk, PackageSnapshot pkgSnapshot,
                                    Map<String, @Nullable Object> manifest) {
            Set<String> names = new LinkedHashSet<>(Js.ownKeys(manifest.get("peerDependencies")));
            names.addAll(walk.recordedPeers);
            List<String> scopePeers = new ArrayList<>();
            for (String peer : names) {
                if (Js.truthy(walk.parentPkgAliases.get(peer))) {
                    scopePeers.add(peer);
                }
            }
            Collections.sort(scopePeers);
            if (walk.declaredByPath) {
                scopePeers.add("\0path");
            }
            return walk.visited.computeIfAbsent(pkgSnapshot, s -> new LinkedHashSet<>())
                    .add(String.join("\0", scopePeers));
        }

        /**
         * The manifest the resolver describes the directory with, after the read-package hook, read once a check.
         * The engine reads no directory but through its package.json.
         */
        private Map<String, @Nullable Object> hookedManifest(String dir) {
            Map<String, @Nullable Object> hooked = hookedManifests.get(dir);
            if (hooked == null) {
                Map<String, @Nullable Object> declared = manifestsByDir.read(dir);
                if (declared == null) {
                    throw new CannotKnow("the package.json of " + (dir.isEmpty() ? "." : dir) +
                                         " (a local directory dependency)");
                }
                hooked = readPackageHook == null ? declared :
                        readPackageHook.apply(ReadPackageHook.deepCopy(declared), null);
                hookedManifests.put(dir, hooked);
            }
            return hooked;
        }

        // the lock records the declared peers; one written before it recorded every declared peer, those taken
        private boolean recordedPeersMatch(Map<String, @Nullable Object> manifest, PackageSnapshot pkgSnapshot) {
            Map<String, ResolveDependencies.PeerDependency> declared =
                    ResolveDependencies.peerDependenciesExcept(manifest, false, release);
            Map<String, ResolveDependencies.PeerDependency> taken =
                    ResolveDependencies.peerDependenciesExcept(manifest, true, release);
            Map<String, @Nullable Object> recorded = asMap(pkgSnapshot.getPeerDependencies());
            for (String name : taken.keySet()) {
                if (!recorded.containsKey(name)) {
                    return false;
                }
            }
            Map<String, @Nullable Object> recordedMeta = asMap(pkgSnapshot.getPeerDependenciesMeta());
            for (String name : Js.keys(recorded)) {
                ResolveDependencies.PeerDependency peer = declared.get(name);
                if (peer == null || !peerRangeMatches(name, peer.getVersion(), recorded.get(name)) ||
                    Boolean.TRUE.equals(peer.getOptional()) !=
                    Js.truthy(asMap(recordedMeta.get(name)).get("optional"))) {
                    return false;
                }
            }
            return true;
        }

        private boolean peerRangeMatches(String alias, String bareSpecifier, @Nullable Object recordedRange) {
            return recordedRange != null && recordedRange != Js.UNDEFINED &&
                   (Js.strictEquals(recordedRange, bareSpecifier) ||
                    Js.strictEquals(recordedRange, resolveCatalogSpec(alias, bareSpecifier)));
        }

        // a peer the prepared manifest takes and no dependency in scope provides is installed from its catalog entry
        private boolean autoInstalledPeersMatchCatalog(Map<String, @Nullable Object> preparedManifest,
                                                       PackageSnapshot pkgSnapshot, DirectoryWalk walk) {
            for (Map.Entry<String, ResolveDependencies.PeerDependency> peer :
                    ResolveDependencies.peerDependenciesExcept(preparedManifest, true, release).entrySet()) {
                String alias = peer.getKey();
                String bareSpecifier = peer.getValue().getVersion();
                if (!bareSpecifier.startsWith("catalog:") || walk.parentPkgAliases.containsKey(alias)) {
                    continue;
                }
                String catalogSpec = resolveCatalogSpec(alias, bareSpecifier);
                String range = catalogSpec == null ? null : ReadPackageHook.getPeerVersionRange(catalogSpec, release);
                DepPath.DependencyPath provider = lockedPeer(pkgSnapshot, alias);
                String version = provider == null ? null : provider.getVersion();
                if (range == null || version == null || release.underSemver(semver -> NodeSemver.validRange(range,
                        NodeSemver.Options.LOOSE.release(semver))) == null) {
                    continue;
                }
                if (!getTargetPkgName(catalogSpec, alias).equals(provider.getName()) ||
                    !release.underSemver(semver -> NodeSemver.satisfies(version, range,
                            NodeSemver.Options.LOOSE_INCLUDE_PRERELEASE.release(semver)))) {
                    return false;
                }
            }
            return true;
        }

        private DepPath.@Nullable DependencyPath lockedPeer(PackageSnapshot pkgSnapshot, String alias) {
            String ref = pkgSnapshot.getDependencies() == null ? null : pkgSnapshot.getDependencies().get(alias);
            if (ref == null && pkgSnapshot.getOptionalDependencies() != null) {
                ref = pkgSnapshot.getOptionalDependencies().get(alias);
            }
            String depPath = ref == null ? null : DepPath.refToRelative(ref, alias);
            return depPath == null ? null : DepPath.parse(depPath, release);
        }

        // every child the snapshot records is one the resolver walks, or a peer, whose resolution it records too
        private boolean recordedChildrenAreExpected(Map<String, @Nullable Object> manifest,
                                                    List<ResolveDependencies.WantedDependency> children,
                                                    PackageSnapshot pkgSnapshot) {
            Set<String> expected = new LinkedHashSet<>();
            for (ResolveDependencies.WantedDependency child : children) {
                expected.add(child.getAlias());
            }
            expected.addAll(ResolveDependencies.peerDependenciesExcept(manifest, false, release).keySet());
            expected.addAll(Js.ownKeys(manifest.get("peerDependencies")));
            for (String name : Js.ownKeys(pkgSnapshot.getDependencies())) {
                if (!expected.contains(name)) {
                    return false;
                }
            }
            for (String name : Js.ownKeys(pkgSnapshot.getOptionalDependencies())) {
                if (!expected.contains(name)) {
                    return false;
                }
            }
            return true;
        }

        // an unrecorded optional child is resolved again, as is a spec no range judges: neither is kept outside a
        // frozen install
        private boolean childIsUpToDate(String localDepDir, PackageSnapshot pkgSnapshot,
                                        ResolveDependencies.WantedDependency child, DirectoryWalk walk) {
            Map<String, @Nullable String> recorded = child.isOptional() ? pkgSnapshot.getOptionalDependencies() :
                    pkgSnapshot.getDependencies();
            String lockfileDep = recorded == null ? null : recorded.get(child.getAlias());
            if (lockfileDep == null || lockfileDep.isEmpty()) {
                return false;
            }
            String currentSpec = resolveCatalogSpec(child.getAlias(), child.getBareSpecifier());
            if (currentSpec == null) {
                return false;
            }
            if (currentSpec.startsWith("link:") || currentSpec.startsWith("file:") ||
                currentSpec.startsWith("workspace:")) {
                return localSubdependencyIsUpdated(localDepDir, child.getAlias(), currentSpec, lockfileDep) &&
                       localChildSnapshotIsUpToDate(child.getAlias(), currentSpec, lockfileDep, walk) &&
                       (!currentSpec.startsWith("workspace:") || isLinkedAsInjected(child, currentSpec, lockfileDep) ||
                        !release.checksWhetherALocalChildIsInjected());
            }
            if (PackageRequester.barePathIsUnambiguous(currentSpec)) {
                return barePathChildIsUpToDate(localDepDir, currentSpec, lockfileDep, child.getAlias(), walk) &&
                       release.comparesTheBarePathOfALocalChild() &&
                       (PackageRequester.isTarballFilename(currentSpec, true, release) ||
                        isLinkedAsInjected(child, currentSpec, lockfileDep) ||
                        !release.checksWhetherALocalChildIsInjected());
            }
            boolean locked = lockedChildIsUpToDate(child.getAlias(), currentSpec, lockfileDep);
            if (getLocalPath(DepPath.removeSuffix(lockfileDep)) == null) {
                return locked;
            }
            boolean linked = isLinkedAsInjected(child, currentSpec, lockfileDep) &&
                             linkedWorkspaceChildIsUpToDate(child.getAlias(), currentSpec, lockfileDep) &&
                             localChildSnapshotIsUpToDate(child.getAlias(), currentSpec, lockfileDep, walk);
            return locked == linked || !release.checksTheRangeOfALinkedWorkspaceChild() ? locked : linked;
        }

        private boolean lockedChildIsUpToDate(String alias, String currentSpec, String lockfileDep) {
            String depPath = DepPath.refToRelative(lockfileDep, alias);
            PackageSnapshot locked = depPath == null || lockfilePackages == null ? null :
                    lockfilePackages.get(depPath);
            if (depPath == null || locked == null) {
                return false;
            }
            String[] nameVer = ResolveDependencies.nameVerFromPkgSnapshot(depPath, locked, release);
            return Boolean.TRUE.equals(ResolveDependencies.lockedVersionSatisfies(alias, currentSpec,
                    Js.string(nameVer[0]), nameVer[1], nameVer[3], registryKeys));
        }

        // a workspace child recorded through a file: parent has no snapshot of its own
        private boolean localChildSnapshotIsUpToDate(String alias, String currentSpec, String lockfileDep,
                                                     DirectoryWalk walk) {
            String depPath = DepPath.refToRelative(lockfileDep, alias);
            if (depPath == null) {
                return true;
            }
            PackageSnapshot childSnapshot = lockfilePackages == null ? null : lockfilePackages.get(depPath);
            return childSnapshot == null ? currentSpec.startsWith("workspace:") :
                    localDirectoryDepIsUpToDate(childSnapshot, walk);
        }

        private boolean isLinkedAsInjected(ResolveDependencies.WantedDependency child, String currentSpec,
                                           String lockfileDep) {
            boolean injected = Boolean.TRUE.equals(child.getInjected()) ||
                               injectWorkspacePackages && !PackageRequester.barePathIsUnambiguous(currentSpec);
            return lockfileDep.startsWith("link:") != injected;
        }

        private boolean linkedWorkspaceChildIsUpToDate(String alias, String currentSpec, String lockfileDep) {
            PickPackageFromMeta.RegistryPackageSpec parsed = PickPackageFromMeta.parseBareSpecifier(currentSpec, alias,
                    "latest", "", release);
            String lockfilePath = getLocalPath(DepPath.removeSuffix(lockfileDep));
            return parsed != null && lockfilePath != null && linkedWorkspaceTargetSatisfies(lockfilePath,
                    getTargetPkgName(currentSpec, alias), "tag".equals(parsed.getType()) ? "*" : parsed.getFetchSpec());
        }

        private boolean linkedWorkspaceTargetSatisfies(String lockfilePath, String expectedName, String range) {
            if (lockfilePath.startsWith("/")) {
                return false;
            }
            String targetDir = RootRelativePath.join(lockfileDir, lockfilePath);
            if (!isSubdirectory(lockfileDir, targetDir)) {
                return false;
            }
            Predicate<@Nullable Map<String, @Nullable Object>> satisfies = targetPkg ->
                    targetPkg != null && expectedName.equals(targetPkg.get("name")) &&
                    versionSatisfies(targetPkg.get("version"), range, isAnyVersion(range) || range.isEmpty() ||
                                                                      satisfiesLoose(targetPkg.get("version"), range));
            if (files.containsKey(targetDir.isEmpty() ? "package.json" : targetDir + "/package.json")) {
                return manifestsByDir.judge(targetDir, satisfies);
            }
            // a publishConfig.directory without a package.json of its own
            return manifestsByDir.byLastLinkedDir.containsKey(targetDir) && holdsAFile(targetDir) &&
                   manifestsByDir.judge(targetDir, satisfies) && release.checksTheRangeOfALinkedWorkspaceChild();
        }

        private boolean holdsAFile(String dir) {
            for (String file : files.keySet()) {
                if (file.startsWith(dir + "/")) {
                    return true;
                }
            }
            return false;
        }

        // a bare tarball path is a file, never a link
        private boolean barePathChildIsUpToDate(String localDepDir, String currentSpec, String lockfileDep,
                                                String alias, DirectoryWalk walk) {
            String lockfilePath = getLocalPath(DepPath.removeSuffix(lockfileDep));
            if (lockfilePath == null ||
                lockfileDep.startsWith("link:") && PackageRequester.isTarballFilename(currentSpec, true, release) ||
                !localPathMatches(currentSpec, localDepDir, lockfilePath, lockfileDir)) {
                return false;
            }
            String depPath = DepPath.refToRelative(lockfileDep, alias);
            PackageSnapshot childSnapshot = depPath == null || lockfilePackages == null ? null :
                    lockfilePackages.get(depPath);
            return depPath == null || childSnapshot != null && localDirectoryDepIsUpToDate(childSnapshot, walk);
        }

        // the spec with a catalog: reference replaced by the catalog's entry; null where the catalog has none
        private @Nullable String resolveCatalogSpec(String alias, String bareSpecifier) {
            Catalogs.Resolution result = Catalogs.resolveFromCatalog(catalogs, alias, bareSpecifier, release);
            switch (result.getType()) {
                case "found":
                    return result.getSpecifier();
                case "unused":
                    return bareSpecifier;
                default:
                    return null;
            }
        }

        private @Nullable String getLocalPath(String lockfileDep) {
            if (lockfileDep.startsWith("link:") || lockfileDep.startsWith("file:")) {
                return lockfileDep.substring(5);
            }
            if (!release.readsThePathOfAnAliasedFileChild()) {
                return null;
            }
            int aliasEnd = lockfileDep.indexOf("@file:", 1);
            return aliasEnd == -1 ? null : lockfileDep.substring(aliasEnd + 6);
        }

        private boolean localSubdependencyIsUpdated(String localDepDir, String depName, String currentSpec,
                                                    String lockfileDep) {
            if (currentSpec.startsWith("link:")) {
                return lockfileDep.startsWith("link:") &&
                       localPathMatches(currentSpec, localDepDir, lockfileDep.substring(5), lockfileDir);
            }
            String cleanLockfileDep = DepPath.removeSuffix(lockfileDep);
            String lockfilePath = getLocalPath(cleanLockfileDep);
            if (currentSpec.startsWith("file:")) {
                return lockfilePath != null && localPathMatches(currentSpec, localDepDir, lockfilePath, lockfileDir);
            }
            String expectedName = getTargetPkgName(currentSpec, depName);
            if (currentSpec.startsWith("workspace:")) {
                if (isWorkspacePath(currentSpec.substring(10))) {
                    return lockfilePath != null &&
                           localPathMatches(currentSpec, localDepDir, lockfilePath, lockfileDir);
                }
                String range = versionRange(currentSpec);
                if (lockfilePath != null) {
                    return linkedWorkspaceTargetSatisfies(lockfilePath, expectedName, range);
                }
                if (!getDepActualName(cleanLockfileDep, depName).equals(expectedName)) {
                    return false;
                }
                String lockfileVersion = getDepVersion(cleanLockfileDep);
                return NodeSemver.valid(lockfileVersion, NodeSemver.Options.DEFAULT) == null ||
                       satisfiesLoose(lockfileVersion, range);
            }
            if (!getDepActualName(cleanLockfileDep, depName).equals(expectedName)) {
                return false;
            }
            return satisfiesLoose(getDepVersion(cleanLockfileDep), versionRange(currentSpec));
        }

        private boolean isLocalDirectoryRef(String ref) {
            if (refIsLocalDirectory(ref, true, release)) {
                return true;
            }
            String refWithoutSuffix = DepPath.removeSuffix(ref);
            int aliasEnd = refWithoutSuffix.indexOf("@file:", 1);
            return aliasEnd != -1 && refIsLocalDirectory(refWithoutSuffix.substring(aliasEnd + 1), true, release);
        }

        private String getTargetPkgName(String spec, String defaultName) {
            if (spec.startsWith("workspace:")) {
                String raw = spec.substring(10);
                if (isWorkspacePath(raw)) {
                    return defaultName;
                }
                int atIndex = raw.lastIndexOf('@');
                if (atIndex > 0) {
                    return raw.substring(0, atIndex);
                }
            } else if (spec.startsWith("npm:")) {
                String raw = spec.substring(4);
                if (validRange(raw)) {
                    return defaultName;
                }
                int atIndex = raw.lastIndexOf('@');
                return atIndex > 0 ? raw.substring(0, atIndex) : raw;
            }
            return defaultName;
        }

        private String versionRange(String spec) {
            if (spec.startsWith("workspace:")) {
                String raw = spec.substring(10);
                int atIndex = raw.lastIndexOf('@');
                if (atIndex > 0) {
                    String range = raw.substring(atIndex + 1);
                    return range.isEmpty() ? "*" : range;
                }
                return raw;
            }
            if (spec.startsWith("npm:")) {
                String raw = spec.substring(4);
                if (validRange(raw)) {
                    return raw;
                }
                int index = raw.indexOf('@', 1);
                if (index == -1) {
                    return "*";
                }
                String range = raw.substring(index + 1);
                return range.isEmpty() ? "*" : range;
            }
            return spec;
        }

        private boolean validRange(String range) {
            return release.underSemver(semver -> NodeSemver.validRange(range,
                    NodeSemver.Options.DEFAULT.release(semver))) != null;
        }

        private static String getDepActualName(String lockfileDep, String defaultName) {
            int atIndex = lockfileDep.lastIndexOf('@');
            return atIndex > 0 ? lockfileDep.substring(0, atIndex) : defaultName;
        }

        private static String getDepVersion(String lockfileDep) {
            int atIndex = lockfileDep.lastIndexOf('@');
            String ver = atIndex > 0 ? lockfileDep.substring(atIndex + 1) : lockfileDep;
            int colonIndex = ver.indexOf(':');
            return colonIndex >= 0 ? ver.substring(colonIndex + 1) : ver;
        }

        private static boolean isSubdirectory(String parentDir, String childPath) {
            String relativePath = RootRelativePath.relative(parentDir, childPath);
            return relativePath.isEmpty() || !RootRelativePath.climbsAboveRoot(relativePath);
        }

        private static String resolveSpecPath(String baseDir, String rawPath) {
            if (rawPath.startsWith(PackageRequester.WORKSPACE_ANCHOR)) {
                return RootRelativePath.normalize(rawPath.substring(PackageRequester.WORKSPACE_ANCHOR.length()));
            }
            String clean = rawPath.startsWith("./") ? rawPath.substring(2) : rawPath;
            if (clean.startsWith("~/") || clean.startsWith("~\\") || clean.startsWith("/")) {
                throw new CannotKnow("the directory of " + rawPath + " (outside the project)");
            }
            return RootRelativePath.join(baseDir, clean);
        }

        private static boolean isWorkspacePath(String spec) {
            return spec.startsWith(".") || spec.startsWith("/") || spec.startsWith("\\") || spec.startsWith("~/") ||
                   spec.startsWith("~\\") || spec.length() >= 2 && spec.charAt(1) == ':' &&
                                             (spec.charAt(0) | 0x20) >= 'a' && (spec.charAt(0) | 0x20) <= 'z';
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean isLocalFileDepUpdated(@Nullable PackageSnapshot pkgSnapshot, Map<String, String> files,
                                                 String lockfileDir, PnpmRelease release) {
        if (pkgSnapshot == null) {
            return false;
        }
        Object directory = pkgSnapshot.getResolution() == null ? null : pkgSnapshot.getResolution().get("directory");
        Map<String, @Nullable Object> manifest = readPackageJson(files,
                RootRelativePath.join(lockfileDir, Js.string(directory)));
        if (manifest == null) {
            return false;
        }
        for (String depField : new String[]{"optionalDependencies", "dependencies", "peerDependencies"}) {
            Map<String, @Nullable Object> manifestDeps = field(manifest, depField);
            Object lockfileDepsValue = "optionalDependencies".equals(depField) ? pkgSnapshot.getOptionalDependencies() :
                    "dependencies".equals(depField) ? pkgSnapshot.getDependencies() : pkgSnapshot.getPeerDependencies();
            Map<String, @Nullable Object> lockfileDeps = lockfileDepsValue instanceof Map ?
                    (Map<String, @Nullable Object>) lockfileDepsValue : new LinkedHashMap<>();
            for (String depName : lockfileDeps.keySet()) {
                if (!Js.truthy(manifestDeps.get(depName))) {
                    return false;
                }
            }
            for (String depName : Js.keys(manifestDeps)) {
                if (!Js.truthy(lockfileDeps.get(depName))) {
                    return false;
                }
                String currentSpec = Js.string(manifestDeps.get(depName));
                if (currentSpec.startsWith("file:") || currentSpec.startsWith("link:") ||
                    currentSpec.startsWith("workspace:")) {
                    continue;
                }
                String locked = Js.string(lockfileDeps.get(depName));
                if (!release.underSemver(semver -> NodeSemver.satisfies(locked, getVersionRange(currentSpec),
                        NodeSemver.Options.LOOSE.release(semver)))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static @Nullable Map<String, @Nullable Object> readPackageJson(Map<String, String> files, String dir) {
        if (RootRelativePath.climbsAboveRoot(dir)) {
            throw new CannotKnow("the package.json of " + dir + " (outside the project)");
        }
        String text = files.get(dir.isEmpty() ? "package.json" : dir + "/package.json");
        return text == null ? null : Manifests.parse(text, dir.isEmpty() ? "package.json" : dir + "/package.json");
    }

    private static String getVersionRange(String spec) {
        if (spec.startsWith("workspace:")) {
            return spec.substring(10);
        }
        if (spec.startsWith("npm:")) {
            spec = spec.substring(4);
            int index = spec.indexOf('@', 1);
            if (index == -1) {
                return "*";
            }
            String range = spec.substring(index + 1);
            return range.isEmpty() ? "*" : range;
        }
        return spec;
    }

    /**
     * version-selector-type 3.0.0 (loose): {@code version}, {@code range}, {@code tag}, or null.
     */
    static @Nullable String versionSelectorType(String selector) {
        return versionSelectorType(selector, PnpmRelease.PORTED);
    }

    /**
     * {@link #versionSelectorType(String)} over the node-semver {@code release} bundles.
     */
    static @Nullable String versionSelectorType(String selector, PnpmRelease release) {
        if (NodeSemver.valid(selector, NodeSemver.Options.LOOSE) != null) {
            return "version";
        }
        if (release.underSemver(semver -> NodeSemver.validRange(selector,
                NodeSemver.Options.LOOSE.release(semver))) != null) {
            return "range";
        }
        if (UriComponent.encodeURIComponent(selector).equals(selector)) {
            return "tag";
        }
        return null;
    }

    /**
     * @pnpm/lockfile.utils {@code refIsLocalTarball}.
     */
    static boolean refIsLocalTarball(String ref) {
        return refIsLocalTarball(ref, false, PnpmRelease.PORTED);
    }

    /**
     * {@link #refIsLocalTarball(String)} of the ref without its peers suffix where {@code withoutPeersSuffix}, as
     * 11.28.0 reads it (pnpm/pnpm#15356).
     */
    static boolean refIsLocalTarball(String ref, boolean withoutPeersSuffix, PnpmRelease release) {
        if (!ref.startsWith("file:")) {
            return false;
        }
        int peersIndex = withoutPeersSuffix ? DepPath.indexOfDepPathSuffix(ref).getPeersIndex() : -1;
        String cleanRef = peersIndex == -1 ? ref : ref.substring(0, peersIndex);
        boolean before1128 = cleanRef.endsWith(".tgz") || cleanRef.endsWith(".tar.gz") || cleanRef.endsWith(".tar");
        String lower = cleanRef.toLowerCase(Locale.ROOT);
        boolean from1128 = false;
        for (String ext : LOCAL_TARBALL_EXTENSIONS) {
            from1128 |= lower.endsWith(ext);
        }
        return before1128 == from1128 || !release.readsABzip2TarballAsALocalTarball() ? before1128 : from1128;
    }

    // refIsLocalTarball.ts' LOCAL_TARBALL_EXTENSIONS (11.28.0)
    private static final String[] LOCAL_TARBALL_EXTENSIONS = {".tgz", ".tar.gz", ".tar", ".tar.bz2", ".tbz2", ".tbz"};

    /**
     * @pnpm/lockfile.utils {@code refIsLocalDirectory}.
     */
    static boolean refIsLocalDirectory(String ref) {
        return refIsLocalDirectory(ref, false, PnpmRelease.PORTED);
    }

    static boolean refIsLocalDirectory(String ref, boolean withoutPeersSuffix, PnpmRelease release) {
        return ref.startsWith("file:") && !refIsLocalTarball(ref, withoutPeersSuffix, release);
    }
}
