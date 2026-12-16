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
import org.openrewrite.javascript.internal.LockFileRegeneration.Reason;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.internal.lock.Rejected;
import org.openrewrite.javascript.internal.lock.pnpm.ExtendInstallOptions.InstallOptions;
import org.openrewrite.javascript.internal.lock.pnpm.ExtendInstallOptions.StrictInstallOptions;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.openrewrite.javascript.semver.NodeSemver;

/**
 * Port of @pnpm/installing.deps-installer src/install/index.ts (pnpm 11.2.2) for one lock: install, mutateModules,
 * _install up to its resolution, _installInContext's resolution and write, and installSome's catalogMode check.
 */
final class Install {

    private static final String CATALOG_PROTOCOL = "catalog:";
    private static final String DEFAULT_CATALOG = "default";

    /**
     * @pnpm/installing.context's PnpmContext as a lock-only install reads it.
     */
    @Value
    static class PnpmContext {
        LockfileObject wantedLockfile;

        /**
         * The importers the lock listed as it was read (11.28.12).
         */
        Set<String> originalImporterIds;

        /**
         * The lock's directory, which importer ids and {@code link:} and {@code file:} paths in it are relative to.
         */
        String lockfileDir;

        /**
         * The projects installed into the lock.
         */
        List<Verification.Project> projects;

        boolean lockfileHadConflicts;

        /**
         * {@code patchedDepPathsStatus} (11.28.1, {@link PnpmRelease#checksThePatchHashesOfTheLock}): whether the
         * lock's {@code (patch_hash=...)} paths agree with its {@code patchedDependencies}.
         */
        String patchedDepPathsStatus;
    }

    /**
     * What {@code _install} decides before it resolves: the lock it writes as it stands, or why it resolves.
     */
    @Value
    static class Result {
        @Nullable
        String written;

        /**
         * Why pnpm resolves the graph: the setting the lock records differently, or the projects not being up to
         * date with it; null when it writes {@link #written}.
         */
        @Nullable
        String resolution;

        PnpmContext ctx;

        StrictInstallOptions opts;

        /**
         * Every project of the workspace as getContext read it, which {@code workspace:} specs resolve to; the
         * installed ones outside a workspace.
         */
        List<Verification.Project> allProjects;

        /**
         * Each {@code patchedDependencies} key with its patch file's hash.
         */
        Map<String, String> patchedDependencies;

        /**
         * The aliases resolved as if the lock held no version of them ({@code getStaleOverrideTargets}).
         */
        Set<String> staleOverrideTargets;

        /**
         * {@code lockedPeersAreCurrent} (11.28.5): the lock is of the current version and pnpm resolves it with no
         * force, no full resolution, no merge conflicts and no untracked readPackage hook.
         */
        boolean lockedPeersAreCurrent;

        Result(@Nullable String written, @Nullable String resolution, PnpmContext ctx, StrictInstallOptions opts,
               List<Verification.Project> allProjects, Map<String, String> patchedDependencies) {
            this(written, resolution, ctx, opts, allProjects, patchedDependencies, Collections.emptySet());
        }

        Result(@Nullable String written, @Nullable String resolution, PnpmContext ctx, StrictInstallOptions opts,
               List<Verification.Project> allProjects, Map<String, String> patchedDependencies,
               Set<String> staleOverrideTargets) {
            this(written, resolution, ctx, opts, allProjects, patchedDependencies, staleOverrideTargets, false);
        }

        Result(@Nullable String written, @Nullable String resolution, PnpmContext ctx, StrictInstallOptions opts,
               List<Verification.Project> allProjects, Map<String, String> patchedDependencies,
               Set<String> staleOverrideTargets, boolean lockedPeersAreCurrent) {
            this.written = written;
            this.resolution = resolution;
            this.ctx = ctx;
            this.opts = opts;
            this.allProjects = allProjects;
            this.patchedDependencies = patchedDependencies;
            this.staleOverrideTargets = staleOverrideTargets;
            this.lockedPeersAreCurrent = lockedPeersAreCurrent;
        }
    }

    private static final String UNTRACKED_PNPMFILE_READ_PACKAGE_HOOK = "untrackedPnpmfileReadPackageHook";

    private final PnpmLockRegenerator.Inputs inputs;
    private final String lockDir;
    private final EnvLockfile.OnDisk lockFile;
    private final RegistryMetadata registry;
    private final CreateNewStoreController stores;
    private final Instant now;

    Install(PnpmLockRegenerator.Inputs inputs, String lockDir, EnvLockfile.OnDisk lockFile, RegistryMetadata registry,
            CreateNewStoreController stores, Instant now) {
        this.inputs = inputs;
        this.lockDir = lockDir;
        this.lockFile = lockFile;
        this.registry = registry;
        this.stores = stores;
        this.now = now;
    }

    String getLockDir() {
        return lockDir;
    }

    /**
     * What the run fails on once the lock is written (the manifest writes of a recursive install), the first one.
     */
    private @Nullable RuntimeException failureAfterWrite;

    void failAfterWrite(RuntimeException failure) {
        if (failureAfterWrite == null) {
            failureAfterWrite = failure;
        }
    }

    /**
     * What the run checks once the lock is written, given the lock it wrote.
     */
    private @Nullable Consumer<String> checkAfterWrite;

    void checkAfterWrite(Consumer<String> check) {
        checkAfterWrite = check;
    }

    /**
     * Fails as the run does once it wrote {@code written}, where it does.
     */
    void throwFailureAfterWrite(String written) {
        if (checkAfterWrite != null) {
            try {
                checkAfterWrite.accept(written);
            } catch (PnpmError e) {
                failAfterWrite(e);
            }
        }
        if (failureAfterWrite != null) {
            throw failureAfterWrite;
        }
    }

    /**
     * What the run writes pnpm-workspace.yaml as once the lock is written, given that lock.
     */
    private @Nullable Function<String, @Nullable String> workspaceManifestAfterWrite;

    void updateWorkspaceManifestAfterWrite(Function<String, @Nullable String> update) {
        workspaceManifestAfterWrite = update;
    }

    /**
     * The pnpm-workspace.yaml the run leaves beside {@code written}, the lock it wrote; null where it leaves the file
     * as it was.
     */
    @Nullable
    String updatedWorkspaceManifest(String written) {
        return workspaceManifestAfterWrite == null ? null : workspaceManifestAfterWrite.apply(written);
    }

    /**
     * The env document of the lock file in the lock's directory as it is once the run wrote it; null without one.
     */
    @Nullable
    EnvLockfile rereadEnvLockfile(PnpmRelease release) {
        return new EnvLockfile.OnDisk(lockFile.text(), release).readEnvLockfile();
    }

    // from 11.28.7 a project of a workspace whose projects install into their own locks leaves its unused patches to
    // the check over every project's lock (PnpmRelease#verifiesThePatchesOfUnsharedProjectsTogether)
    static boolean leavesUnusedPatchesToEveryProject(PnpmOptions options, @Nullable List<?> allProjects) {
        return allProjects != null && !options.isTrue("sharedWorkspaceLockfile") &&
               options.getRelease().verifiesThePatchesOfUnsharedProjectsTogether();
    }

    // the install command's dryRun of 11.8.0, which resolves without writing the lock
    // (PnpmRelease#stopsTheLockWriteOnADryRun); before, pnpm install does not read it
    static boolean dryRun(PnpmOptions options) {
        return options.isTrue("dryRun") && options.getRelease().stopsTheLockWriteOnADryRun();
    }

    /**
     * The env document of the lock file in the lock's directory, as the install finds it; null without one.
     */
    @Nullable
    EnvLockfile readEnvLockfile() {
        return lockFile.readEnvLockfile();
    }

    /**
     * {@code install(manifest, opts)}: with an agent configured, the agent resolves; else mutateModules over the
     * project in the lock's directory, null when installDeps found no package.json there.
     */
    Result install(Verification.@Nullable Project project, InstallOptions opts) {
        agent(opts.getConfig());
        return project == null ? mutateModules(Collections.emptyList(), lockDir, opts) :
                mutateModules(Collections.singletonList(project), null, opts);
    }

    /**
     * The lock as it stands, which pnpm writes when no project of the run installs into it.
     */
    Result unchanged(InstallOptions opts) {
        return new Result(lockFile.text(), null, new PnpmContext(new LockfileObject(),
                Collections.emptySet(), lockDir, Collections.emptyList(), false, CheckPatchedDepPaths.UP_TO_DATE), new StrictInstallOptions(opts,
                Collections.emptyList(), null),
                Collections.emptyList(), Collections.emptyMap());
    }

    /**
     * {@code mutateModules} over the projects installed into the lock, up to {@code _install}'s resolution;
     * {@code missingManifest} names a project pnpm lists without a package.json.
     */
    Result mutateModules(List<Verification.Project> projectManifests, @Nullable String missingManifest,
                         InstallOptions installOptions) {
        StrictInstallOptions opts = ExtendInstallOptions.extendOptions(installOptions, lockDir);
        PnpmOptions options = opts.getConfig();
        boolean workspace = installOptions.getAllProjects() != null;
        agent(options);
        if (options.isTrue("useGitBranchLockfile")) {
            throw new CannotKnow("the git branch (gitBranchLockfile names the lock after it)");
        }
        Object branchPattern = options.get("mergeGitBranchLockfilesBranchPattern");
        if (options.isTrue("mergeGitBranchLockfiles") ||
            branchPattern instanceof List && !((List<?>) branchPattern).isEmpty()) {
            throw new CannotKnow("the git branch lockfiles mergeGitBranchLockfiles merges");
        }
        ReadPackageHook readPackageHook = opts.getReadPackageHook();
        List<Verification.Project> projects = readPackage(readPackageHook, projectManifests);
        List<Verification.Project> allProjects = installOptions.getAllProjects();
        List<Verification.Project> workspaceProjects = allProjects == null || options.getLockfileDir(lockDir) != null ?
                projects : readPackage(readPackageHook, allProjects);

        String lockText = lockFile.text();
        LockfileReader.ReadResult read = lockText == null ?
                new LockfileReader.ReadResult(createLockfileObject(projects, options), false) :
                LockfileReader.read(lockText, options.getRelease());
        if (read.getLockfile() == null) {
            throw new LockfileReader.IgnoredLockfile("no " + LockfileReader.WANTED_LOCKFILE);
        }
        LockfileObject wantedLockfile = read.getLockfile();
        boolean existsWantedLockfile = lockText != null;
        Set<String> originalImporterIds = existsWantedLockfile ?
                new LinkedHashSet<>(wantedLockfile.getImporters().keySet()) : Collections.emptySet();
        for (Verification.Project project : projects) {
            if (!wantedLockfile.getImporters().containsKey(project.getId())) {
                wantedLockfile.getImporters().put(project.getId(), new ProjectSnapshot());
            }
        }
        refuseAPrototypeNamedDependency(projects);
        boolean existsNonEmptyWantedLockfile = existsWantedLockfile && !LockfileWriter.isEmptyLockfile(wantedLockfile);
        boolean trustsLockfile = options.isTrue("trustLockfile") && options.getRelease().readsTrustLockfile();
        verifyLockfileLocalResolutions(wantedLockfile, opts, projects, workspacePackages(workspaceProjects),
                trustsLockfile);
        // from 11.1.3 the lock's resolutions are verified, unless trustLockfile (from 11.3.0) trusts it
        PnpmRelease release = options.getRelease();
        RuntimeException verification = null;
        if (release.checksTheReleaseAgeAsAPolicy() &&
            !trustsLockfile) {
            try {
                VerifyLockfileResolutions.verifyLockfileResolutions(wantedLockfile,
                        stores.resolutionVerifiers(options), release,
                        exoticSubdepsScope(options, projects, workspacePackages(workspaceProjects)));
            } catch (RuntimeException e) {
                verification = e;
            }
        }
        // from 11.7.0 the verification runs beside the install, which fails first without a package.json
        // (PnpmRelease#verifiesTheLockBesideTheInstall)
        if (verification != null && (missingManifest == null || !release.verifiesTheLockBesideTheInstall())) {
            throw verification;
        }
        if (missingManifest != null) {
            throw new JsError(JsError.ERROR,
                    "No package.json found in \"" + (missingManifest.isEmpty() ? "." : missingManifest) + "\"");
        }
        String patchedDepPathsStatus = !release.checksThePatchHashesOfTheLock() ? CheckPatchedDepPaths.UP_TO_DATE :
                read.isHadConflicts() ? CheckPatchedDepPaths.INDETERMINATE :
                        CheckPatchedDepPaths.checkPatchedDepPaths(wantedLockfile, release);
        PnpmContext ctx = new PnpmContext(wantedLockfile, originalImporterIds, lockDir, projects,
                read.isHadConflicts(), patchedDepPathsStatus);

        Object packageExtensions = options.get("packageExtensions");
        String packageExtensionsChecksum = release.hashesWithSha256() ?
                ObjectHasher.hashObjectNullableWithPrefix(packageExtensions) :
                ObjectHasher.createObjectChecksum(packageExtensions, release.sortsPackageExtensionsBeforeHashing());
        Map<String, @Nullable Object> patchedDependencies = patchedDependencies(options);
        Map<String, @Nullable Object> overridesMap = ParseOverrides.createOverridesMapFromParsed(
                opts.getParsedOverrides());
        List<@Nullable Object> ignoredOptionalDependencies = options.getIgnoredOptionalDependencies();
        if (ignoredOptionalDependencies != null) {
            ignoredOptionalDependencies.sort((a, b) -> Js.string(a).compareTo(Js.string(b)));
        }
        boolean pnpmfileChecksumIgnored = options.isTrue("ignorePnpmfile") &&
                                          wantedLockfile.getPnpmfileChecksum() != null &&
                                          release.keepsTheLockedPnpmfileChecksumUnderIgnorePnpmfile();
        boolean untrackedReadPackageHookMayHaveChanged = wantedLockfile.get(UNTRACKED_PNPMFILE_READ_PACKAGE_HOOK) !=
                                                         null && release.tracksAnUntrackedPnpmfileReadPackageHook();
        if (untrackedReadPackageHookMayHaveChanged) {
            wantedLockfile.set(UNTRACKED_PNPMFILE_READ_PACKAGE_HOOK, Js.UNDEFINED);
        }
        SettingsChecker.Settings lockfileSettings = SettingsChecker.Settings.builder()
                .catalogs(options.getCatalogs())
                .overrides(overridesMap)
                .packageExtensionsChecksum(packageExtensionsChecksum)
                .patchedDependencies(patchedDependencies)
                .ignoredOptionalDependencies(ignoredOptionalDependencies)
                .autoInstallPeers(options.get("autoInstallPeers"))
                .dedupePeers(Js.truthy(options.get("dedupePeers")) ? options.get("dedupePeers") : null)
                .excludeLinksFromLockfile(options.get("excludeLinksFromLockfile"))
                .peersSuffixMaxLength(options.get("peersSuffixMaxLength"))
                .pnpmfileChecksum(null)
                .ignorePnpmfileChecksum(pnpmfileChecksumIgnored)
                .injectWorkspacePackages(options.get("injectWorkspacePackages"))
                .neverBuiltDependencies(options.get("neverBuiltDependencies"))
                .onlyBuiltDependencies(options.get("onlyBuiltDependencies"))
                .build();
        String outdatedLockfileSettingName = SettingsChecker.getOutdatedLockfileSetting(wantedLockfile,
                lockfileSettings, options.getRelease());
        if (!untrackedReadPackageHookMayHaveChanged && !pnpmfileChecksumIgnored &&
            tryFastUpdateLockfile(outdatedLockfileSettingName, ctx, opts, installOptions, lockfileSettings,
                    workspace ? workspacePackages(workspaceProjects) : null)) {
            outdatedLockfileSettingName = null;
        }
        boolean outdatedLockfileSettings = outdatedLockfileSettingName != null;
        boolean upToDateLockfileMajorVersion = Js.string(wantedLockfile.getLockfileVersion())
                .startsWith(LockfileObject.lockfileMajorVersion(release) + ".");
        // from 11.4.0 updateChecksums resolves in full (PnpmRelease#resolvesInFullToUpdateChecksums)
        boolean updateChecksums = options.isTrue("updateChecksums") &&
                                  options.getRelease().resolvesInFullToUpdateChecksums();
        boolean needsFullResolution = outdatedLockfileSettings ||
                                      !CheckPatchedDepPaths.UP_TO_DATE.equals(ctx.getPatchedDepPathsStatus()) ||
                                      updateChecksums || !upToDateLockfileMajorVersion;
        if (release.writesTheLockfileSettings()) {
            wantedLockfile.set("settings", options.getLockfileSettings());
        }
        if (needsFullResolution) {
            Set<String> staleOverrideTargets = getStaleOverrideTargets(wantedLockfile.getOverrides(), overridesMap,
                    release);
            wantedLockfile.set("overrides", overridesMap);
            wantedLockfile.set("packageExtensionsChecksum",
                    packageExtensionsChecksum == null ? Js.UNDEFINED : packageExtensionsChecksum);
            wantedLockfile.set("ignoredOptionalDependencies",
                    options.get("ignoredOptionalDependencies") == null ? Js.UNDEFINED :
                            options.get("ignoredOptionalDependencies"));
            wantedLockfile.set("pnpmfileChecksum", Js.UNDEFINED);
            wantedLockfile.set("patchedDependencies", patchedDependencies);
            if (release.writesBuiltDependencyListsToTheLock()) {
                wantedLockfile.set("neverBuiltDependencies", undefinedIfNull(options.get("neverBuiltDependencies")));
                wantedLockfile.set("onlyBuiltDependencies", undefinedIfNull(options.get("onlyBuiltDependencies")));
            }
            return new Result(null, outdatedLockfileSettings ? outdatedLockfileSettingName :
                    !CheckPatchedDepPaths.UP_TO_DATE.equals(ctx.getPatchedDepPathsStatus()) ?
                            "patch hashes " + ctx.getPatchedDepPathsStatus() :
                    updateChecksums ? "updateChecksums" :
                            "lockfileVersion " + Js.string(wantedLockfile.getLockfileVersion()), ctx, opts,
                    workspaceProjects, patchHashes(patchedDependencies), staleOverrideTargets);
        }

        boolean pruneLockfileImporters = installOptions.isPruneLockfileImporters();
        Map<String, Map<String, Verification.Project>> workspacePackages = workspace ?
                workspacePackages(workspaceProjects) : null;
        String reason = null;
        if (read.isHadConflicts()) {
            reason = "merge conflicts";
        } else if (dryRun(options)) {
            // a check-only install resolves in full (isCheckOnlyInstall)
            reason = "a dry run";
        } else if (!options.isTrue("preferFrozenLockfile")) {
            reason = "preferFrozenLockfile off";
        } else if (untrackedReadPackageHookMayHaveChanged) {
            reason = "a readPackage hook the lock records untracked";
        } else if (pruneLockfileImporters && wantedLockfile.getImporters().size() != projects.size()) {
            reason = "importers of projects the workspace no longer has";
        } else if (!existsNonEmptyWantedLockfile) {
            reason = "an empty lock";
        } else if (!LockfileObject.isUpToDateLockfileVersion(wantedLockfile.getLockfileVersion(), release)) {
            reason = "lockfileVersion " + Js.string(wantedLockfile.getLockfileVersion());
        } else if (RegistryKeys.of(options).findOutdatedRegistryKey(wantedLockfile) != null) {
            reason = "a key that does not name the registry of its package";
        } else if (!Verification.allProjectsAreUpToDate(projects, options.getCatalogs(),
                options.isTrue("autoInstallPeers"), options.isTrue("excludeLinksFromLockfile"),
                options.getLinkWorkspacePackagesDepth() >= 0, wantedLockfile, workspacePackages, filesWithManifests(),
                lockDir, options.getIgnoredOptionalDependencies(), opts.getReadPackageHook(),
                RegistryKeys.of(options))) {
            reason = "projects not up to date with the lock";
        }
        Map<String, String> patches = patchHashes(patchedDependencies);
        if (reason != null && pnpmfileChecksumIgnored) {
            wantedLockfile.set("pnpmfileChecksum", Js.UNDEFINED);
        }
        if (reason != null) {
            boolean lockedPeersAreCurrent = LockfileObject.LOCKFILE_VERSION.equals(
                    Js.string(wantedLockfile.getLockfileVersion())) && !options.isTrue("force") &&
                                            !read.isHadConflicts() && !untrackedReadPackageHookMayHaveChanged;
            return new Result(null, reason, ctx, opts, workspaceProjects, patches, Collections.emptySet(),
                    lockedPeersAreCurrent);
        }
        return new Result(lockFile.writeWantedLockfile(wantedLockfile, release), null, ctx, opts, workspaceProjects,
                patches);
    }

    /**
     * The rest of {@code _install} once the lock needs resolving: {@code _installInContext}'s resolution and write.
     */
    /**
     * {@code _install}'s fast lockfile update: from 11.22.0 the drift composed on one candidate
     * ({@link PnpmRelease#composesTheLockUpdatesWithoutResolving}), before one kind at a time; where the releases
     * answer both ways, both run on copies and the release is asked only where they write different locks.
     */
    private boolean tryFastUpdateLockfile(@Nullable String changedSetting, PnpmContext ctx, StrictInstallOptions opts,
                                          InstallOptions installOptions, SettingsChecker.Settings lockfileSettings,
                                          @Nullable Map<String, Map<String, Verification.Project>> workspacePackages) {
        PnpmRelease release = opts.getConfig().getRelease();
        LockfileObject wantedLockfile = ctx.getWantedLockfile();
        Boolean composes;
        try {
            composes = release.composesTheLockUpdatesWithoutResolving();
        } catch (CannotKnow releases) {
            composes = null;
        }
        if (composes != null) {
            return composes ?
                    tryComposeFastUpdateLockfile(wantedLockfile, ctx, opts, installOptions, lockfileSettings,
                            workspacePackages) :
                    tryFastUpdateLockfileOneKind(wantedLockfile, changedSetting, ctx, opts, installOptions,
                            lockfileSettings, workspacePackages);
        }
        LockfileObject oneKind = wantedLockfile.copy();
        LockfileObject composed = wantedLockfile.copy();
        boolean updatedOneKind = tryFastUpdateLockfileOneKind(oneKind, changedSetting, ctx, opts, installOptions,
                lockfileSettings, workspacePackages);
        boolean updatedComposed = tryComposeFastUpdateLockfile(composed, ctx, opts, installOptions, lockfileSettings,
                workspacePackages);
        if (updatedOneKind != updatedComposed || updatedOneKind &&
                                                 !LockfileWriter.writeWantedLockfile(oneKind, null, release)
                                                         .equals(LockfileWriter.writeWantedLockfile(composed, null,
                                                                 release))) {
            release.composesTheLockUpdatesWithoutResolving();
        }
        if (updatedOneKind) {
            wantedLockfile.setImporters(oneKind.getImporters());
            wantedLockfile.setPackages(oneKind.getPackages());
            wantedLockfile.setRest(oneKind.getRest());
        }
        return updatedOneKind;
    }

    /**
     * {@code _install}'s canTryFastUpdateLockfile of 11.22.0 (tryComposeFastUpdates): every changed lockfile setting
     * one the handlers absorb, and the projects' changed, added, moved or removed dependencies, rewritten on one
     * candidate without resolving, true where that holds.
     */
    private boolean tryComposeFastUpdateLockfile(
            LockfileObject target, PnpmContext ctx, StrictInstallOptions opts, InstallOptions installOptions,
            SettingsChecker.Settings lockfileSettings,
            @Nullable Map<String, Map<String, Verification.Project>> workspacePackages) {
        PnpmOptions options = opts.getConfig();
        PnpmRelease release = options.getRelease();
        List<Verification.Project> projects = ctx.getProjects();
        List<String> changed = SettingsChecker.getOutdatedLockfileSettings(target, lockfileSettings, release);
        List<String> changedSettingsFields = new ArrayList<>();
        for (String field : changed) {
            if (field.startsWith("settings.")) {
                changedSettingsFields.add(field);
            }
        }
        Map<String, String> configuredOverrides = installOptions.getOverrides();
        boolean overridesUseCatalogs = false;
        for (String specifier : configuredOverrides.values()) {
            overridesUseCatalogs |= Catalogs.parseCatalogProtocol(specifier) != null;
        }
        boolean hasAsyncDrift = changed.contains("catalogs") || changed.contains("overrides");
        // from 11.23.0 only catalog drift under a catalog: override goes to the resolver
        // (PnpmRelease#composesOverrideDriftUnderACatalogOverride)
        boolean catalogOverrideBlocks = overridesUseCatalogs && (changed.contains("catalogs") || hasAsyncDrift &&
                !release.composesOverrideDriftUnderACatalogOverride());
        boolean allChangedFieldsAreComposable = !catalogOverrideBlocks;
        for (String field : changed) {
            allChangedFieldsAreComposable &= field.startsWith("settings.") ||
                                             COMPOSABLE_CHANGED_FIELDS.contains(field);
        }
        boolean pruneLockfileImporters = installOptions.isPruneLockfileImporters();
        boolean hasChangedSpecifiers = allChangedFieldsAreComposable &&
                                       TryFastUpdateImporters.hasChangedProjectSpecifiers(target, projects,
                                               pruneLockfileImporters);
        boolean canTryFastUpdateLockfile = (hasChangedSpecifiers || !changed.isEmpty()) &&
                                           allChangedFieldsAreComposable &&
                                           !dryRun(options) &&
                                           options.isTrue("preferFrozenLockfile") &&
                                           !options.isTrue("updateChecksums") &&
                                           !options.isTrue("force") &&
                                           !ctx.isLockfileHadConflicts() &&
                                           CheckPatchedDepPaths.UP_TO_DATE.equals(ctx.getPatchedDepPathsStatus()) &&
                                           LockfileObject.lockfileVersion(options.getRelease())
                                                   .equals(target.getLockfileVersion()) &&
                                           !LockfileWriter.isEmptyLockfile(target) &&
                                           (target.getTime() == null || target.getTime() == Js.UNDEFINED ||
                                            !hasAsyncDrift);
        if (!canTryFastUpdateLockfile) {
            return false;
        }
        Predicate<LockfileObject> isLockfileUpToDate = lockfile ->
                Verification.allProjectsAreUpToDate(projects, options.getCatalogs(),
                        options.isTrue("autoInstallPeers"), options.isTrue("excludeLinksFromLockfile"),
                        options.getLinkWorkspacePackagesDepth() >= 0, lockfile, workspacePackages, filesWithManifests(),
                        lockDir, options.getIgnoredOptionalDependencies(), opts.getReadPackageHook(),
                        RegistryKeys.of(options));
        TryFastUpdateOverrides.Options rewriteOptions = hasAsyncDrift ? new TryFastUpdateOverrides.Options(
                options.isTrue("lockfileIncludeTarballUrl"), lockfileSettings.getOverrides(),
                opts.getParsedOverrides(), isLockfileUpToDate, opts.getReadPackageHook(),
                options.getRegistries(), overrideRequester(opts), release, true) : null;
        TryComposeFastUpdates.Options composeOptions = TryComposeFastUpdates.Options.builder()
                .drift(TryComposeFastUpdates.Drift.builder()
                        .importers(hasChangedSpecifiers)
                        .ignoredOptionalDependencies(changed.contains("ignoredOptionalDependencies"))
                        .patchedDependencies(changed.contains("patchedDependencies"))
                        .settings(!changedSettingsFields.isEmpty())
                        .catalogs(changed.contains("catalogs"))
                        .overrides(changed.contains("overrides"))
                        .build())
                .importers(new TryFastUpdateImporters.FastImportersUpdateOptions(projects, pruneLockfileImporters,
                        workspacePackages, !"highest".equals(Js.string(options.get("resolutionMode"))), release))
                .ignoredOptionalDependencies(options.getIgnoredOptionalDependencies())
                .patchedDependencies(new TryFastUpdatePatchedDependencies.Options(
                        lockfileSettings.getPatchedDependencies(), options.isTrue("allowUnusedPatches") ||
                        leavesUnusedPatchesToEveryProject(options, installOptions.getAllProjects())))
                .settings(new TryFastUpdateSettings.Options(changedSettingsFields, projects,
                        options.getLockfileSettings(), workspacePackages))
                .catalogs(options.getCatalogs())
                .configuredOverrides(configuredOverrides)
                .rewrite(rewriteOptions)
                .release(release)
                .build();
        return TryFastUpdateLockfile.tryFastUpdateLockfile(target,
                candidate -> TryComposeFastUpdates.tryComposeFastUpdates(candidate, composeOptions),
                isLockfileUpToDate, verified -> verifyUpdatedLockfile(verified, opts, projects, workspacePackages));
    }

    private void verifyUpdatedLockfile(LockfileObject lockfile, StrictInstallOptions opts,
                                       List<Verification.Project> projects,
                                       @Nullable Map<String, Map<String, Verification.Project>> workspacePackages) {
        PnpmOptions options = opts.getConfig();
        verifyLockfileLocalResolutions(lockfile, opts, projects,
                workspacePackages == null ? Collections.emptyMap() : workspacePackages, false);
        VerifyLockfileResolutions.verifyLockfileResolutions(lockfile, Collections.emptyList(), options.getRelease(),
                exoticSubdepsScope(options, projects, workspacePackages));
    }

    private void verifyLockfileLocalResolutions(LockfileObject lockfile, StrictInstallOptions opts,
                                                List<Verification.Project> projects,
                                                Map<String, Map<String, Verification.Project>> workspacePackages,
                                                boolean trusted) {
        PnpmOptions options = opts.getConfig();
        PackageRequester.RequestPackageOptions request = new PackageRequester.RequestPackageOptions();
        request.lockfileDir = lockDir;
        request.preferredVersions = PreferredVersions.ByName.of(new LinkedHashMap<>());
        request.projectDir = lockDir;
        VerifyLockfileResolutions.verifyLockfileLocalResolutions(lockfile,
                VerifyLockfileLocalPolicy.of(lockDir, ExtendInstallOptions.overridesRootDir(options, lockDir),
                        opts.getOpts().getOverrides(), options, projects, workspacePackages),
                new VerifyLockfilePristineManifests(lockfile, options.getRelease(), (name, version) ->
                        packageRequester(opts).requestPackage(new ResolveDependencies.WantedDependency(name, version,
                                false, false), request)), trusted);
    }

    // COMPOSABLE_CHANGED_FIELDS (11.22.0)
    private static final List<String> COMPOSABLE_CHANGED_FIELDS = Arrays.asList("catalogs",
            "ignoredOptionalDependencies", "overrides", "patchedDependencies");

    /**
     * {@code _install}'s canTryFastUpdateLockfile of 11.18.0 to 11.21.0
     * ({@link PnpmRelease#updatesTheLockWithoutResolvingWhereItCan}): where the overrides or catalogs alone are
     * outdated, or the projects only changed specifiers, the lock rewritten without resolving, true where that holds.
     */
    @SuppressWarnings("unchecked")
    private boolean tryFastUpdateLockfileOneKind(
            LockfileObject wantedLockfile, @Nullable String changedSetting, PnpmContext ctx, StrictInstallOptions opts,
            InstallOptions installOptions, SettingsChecker.Settings lockfileSettings,
            @Nullable Map<String, Map<String, Verification.Project>> workspacePackages) {
        PnpmOptions options = opts.getConfig();
        PnpmRelease release = options.getRelease();
        List<Verification.Project> projects = ctx.getProjects();
        boolean hasChangedSpecifiers = changedSetting == null &&
                                       TryFastUpdateImporters.hasChangedProjectSpecifiers(wantedLockfile, projects);
        boolean canTryFastUpdateLockfile =
                ("catalogs".equals(changedSetting) || "overrides".equals(changedSetting) || hasChangedSpecifiers) &&
                !dryRun(options) &&
                options.isTrue("preferFrozenLockfile") &&
                !options.isTrue("updateChecksums") &&
                !options.isTrue("force") &&
                !ctx.isLockfileHadConflicts() &&
                CheckPatchedDepPaths.UP_TO_DATE.equals(ctx.getPatchedDepPathsStatus()) &&
                LockfileObject.lockfileVersion(release).equals(wantedLockfile.getLockfileVersion()) &&
                !LockfileWriter.isEmptyLockfile(wantedLockfile) &&
                (!installOptions.isPruneLockfileImporters() ||
                 wantedLockfile.getImporters().size() == projects.size()) &&
                (wantedLockfile.getTime() == null || wantedLockfile.getTime() == Js.UNDEFINED);
        if (!canTryFastUpdateLockfile || !release.atLeast(11, 0, 0)) {
            return false;
        }
        boolean overridesUseCatalogs = false;
        for (String specifier : installOptions.getOverrides().values()) {
            overridesUseCatalogs |= Catalogs.parseCatalogProtocol(specifier) != null;
        }
        Map<String, @Nullable Map<String, @Nullable Object>> lockfileCatalogs = new LinkedHashMap<>();
        if (wantedLockfile.getCatalogs() instanceof Map) {
            for (Map.Entry<String, @Nullable Object> catalog :
                    ((Map<String, @Nullable Object>) wantedLockfile.getCatalogs()).entrySet()) {
                Map<String, @Nullable Object> specifiers = new LinkedHashMap<>();
                if (catalog.getValue() instanceof Map) {
                    for (Map.Entry<String, @Nullable Object> entry :
                            ((Map<String, @Nullable Object>) catalog.getValue()).entrySet()) {
                        specifiers.put(entry.getKey(), entry.getValue() instanceof Map ?
                                ((Map<String, @Nullable Object>) entry.getValue()).get("specifier") : null);
                    }
                }
                lockfileCatalogs.put(catalog.getKey(), specifiers);
            }
        }
        Object lockfileOverrides = wantedLockfile.getOverrides();
        boolean onlyChangedSetting = SettingsChecker.getOutdatedLockfileSetting(wantedLockfile,
                lockfileSettings.toBuilder()
                        .catalogs("catalogs".equals(changedSetting) ? lockfileCatalogs : options.getCatalogs())
                        .overrides("overrides".equals(changedSetting) ? lockfileOverrides instanceof Map ?
                                (Map<String, @Nullable Object>) lockfileOverrides : null :
                                lockfileSettings.getOverrides())
                        .build(), release) == null;
        if (!onlyChangedSetting || !"catalogs".equals(changedSetting) && overridesUseCatalogs) {
            return false;
        }
        Predicate<LockfileObject> isLockfileUpToDate = lockfile ->
                Verification.allProjectsAreUpToDate(projects, options.getCatalogs(),
                        options.isTrue("autoInstallPeers"), options.isTrue("excludeLinksFromLockfile"),
                        options.getLinkWorkspacePackagesDepth() >= 0, lockfile, workspacePackages, filesWithManifests(),
                        lockDir, options.getIgnoredOptionalDependencies(), opts.getReadPackageHook(),
                        RegistryKeys.of(options));
        TryFastUpdateOverrides.Options rewriteOptions = new TryFastUpdateOverrides.Options(
                options.isTrue("lockfileIncludeTarballUrl"), lockfileSettings.getOverrides(),
                opts.getParsedOverrides(), isLockfileUpToDate, opts.getReadPackageHook(),
                options.getRegistries(), overrideRequester(opts), release, false);
        boolean catalogsInOverrides = overridesUseCatalogs;
        Predicate<LockfileObject> update = candidate -> {
            if ("catalogs".equals(changedSetting)) {
                boolean rewroteRanges = TryFastUpdateCatalogs.tryFastUpdateCatalogs(candidate, options.getCatalogs(),
                        installOptions.getOverrides(), release);
                if (catalogsInOverrides) {
                    return rewroteRanges;
                }
                return tryFastUpdateCatalogVersions(candidate, rewroteRanges, options.getCatalogs(), rewriteOptions);
            }
            if (changedSetting == null) {
                return TryFastUpdateImporters.tryFastUpdateImporters(candidate, projects, release);
            }
            return TryFastUpdateOverrides.tryFastUpdateOverrides(candidate, rewriteOptions);
        };
        Predicate<LockfileObject> fastUpdate = lockfile -> TryFastUpdateLockfile.tryFastUpdateLockfile(lockfile,
                update, isLockfileUpToDate, verified -> verifyUpdatedLockfile(verified, opts, projects,
                        workspacePackages));
        boolean updates;
        try {
            updates = release.updatesTheLockWithoutResolvingWhereItCan();
        } catch (CannotKnow releases) {
            // where the update fails, the releases from 11.18.0 resolve as those before do
            if (!fastUpdate.test(wantedLockfile.copy())) {
                return false;
            }
            throw releases;
        }
        return updates && fastUpdate.test(wantedLockfile);
    }

    /**
     * {@code getStaleOverrideTargets} (11.28.0): the aliases of an unscoped, unranged selector the lock records but
     * {@code overrides} no longer has, whose locked versions no longer stand
     * ({@link PnpmRelease#resolvesAgainTheTargetOfARemovedOverride}); a selector that does not parse is skipped.
     */
    static Set<String> getStaleOverrideTargets(@Nullable Object lockedOverrides, Map<String, @Nullable Object> overrides,
                                               PnpmRelease release) {
        Set<String> targets = new LinkedHashSet<>();
        if (!(lockedOverrides instanceof Map)) {
            return targets;
        }
        for (String selector : Js.keys(lockedOverrides)) {
            if (overrides.get(selector) != null) {
                continue;
            }
            ParseOverrides.PackageSelector[] parsed;
            try {
                parsed = ParseOverrides.parsePkgAndParentSelector(selector, release);
            } catch (PnpmError e) {
                if (!"ERR_PNPM_INVALID_SELECTOR".equals(e.getCode())) {
                    throw e;
                }
                continue;
            }
            if (parsed[0] == null && parsed[1].getBareSpecifier() == null) {
                targets.add(parsed[1].getName());
            }
        }
        return targets.isEmpty() || !release.resolvesAgainTheTargetOfARemovedOverride() ?
                Collections.emptySet() : targets;
    }

    private static @Nullable Map<String, PackageSnapshot> omitPackagesNamed(
            @Nullable Map<String, PackageSnapshot> packages, Set<String> names, PnpmRelease release) {
        if (packages == null || names.isEmpty()) {
            return packages;
        }
        Map<String, PackageSnapshot> kept = new LinkedHashMap<>();
        for (Map.Entry<String, PackageSnapshot> entry : packages.entrySet()) {
            String[] nameVer = ResolveDependencies.nameVerFromPkgSnapshot(entry.getKey(), entry.getValue(), release);
            if (!names.contains(nameVer[0])) {
                kept.put(entry.getKey(), entry.getValue());
            }
        }
        return kept;
    }

    /**
     * The catalogs' exact moves of 11.21.0 after their range-only rewrite
     * ({@link PnpmRelease#rewritesAnExactCatalogMoveWithoutResolving}): applied, the lock rewritten; nothing to move,
     * the range-only result; else the resolver runs. Before, the range-only result, which the release is asked where it
     * differs.
     */
    private static boolean tryFastUpdateCatalogVersions(LockfileObject candidate, boolean rewroteRanges,
                                                        Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
                                                        TryFastUpdateOverrides.Options rewriteOptions) {
        LockfileObject attempt = candidate.copy();
        TryFastUpdateCatalogVersions.CatalogVersionRewrite rewrite =
                TryFastUpdateCatalogVersions.tryFastUpdateCatalogVersions(attempt, catalogs, rewriteOptions);
        if (rewrite == TryFastUpdateCatalogVersions.CatalogVersionRewrite.NOTHING_TO_MOVE ||
            rewrite == TryFastUpdateCatalogVersions.CatalogVersionRewrite.UNSUPPORTED && !rewroteRanges ||
            !rewriteOptions.getRelease().rewritesAnExactCatalogMoveWithoutResolving()) {
            return rewroteRanges;
        }
        if (rewrite != TryFastUpdateCatalogVersions.CatalogVersionRewrite.APPLIED) {
            return false;
        }
        candidate.setImporters(attempt.getImporters());
        candidate.setPackages(attempt.getPackages());
        candidate.setRest(attempt.getRest());
        return true;
    }

    // tryFastUpdateOverrides' opts.requestPackage, under the release-age and trust policies
    private TryFastUpdateOverrides.Requester overrideRequester(StrictInstallOptions opts) {
        PnpmOptions options = opts.getConfig();
        PackageRequester requester = packageRequester(opts);
        PackageRequester.RequestPackageOptions request = new PackageRequester.RequestPackageOptions();
        request.lockfileDir = lockDir;
        request.preferredVersions = PreferredVersions.ByName.of(new LinkedHashMap<>());
        request.projectDir = lockDir;
        Double minimumReleaseAge = options.getMinimumReleaseAge();
        if (minimumReleaseAge != null && minimumReleaseAge != 0) {
            request.publishedBy = now.minusMillis((long) (minimumReleaseAge * 60 * 1000));
        }
        List<String> minimumReleaseAgeExclude = options.getVersionPolicyPatterns("minimumReleaseAgeExclude");
        if (minimumReleaseAgeExclude != null) {
            request.publishedByExclude = PackageVersionPolicy.createPackageVersionPolicyOrThrow(
                    minimumReleaseAgeExclude, "minimumReleaseAgeExclude", options.getRelease());
        }
        Object trustPolicy = options.get("trustPolicy");
        request.trustPolicy = trustPolicy == null || trustPolicy == Js.UNDEFINED ? null : Js.string(trustPolicy);
        List<String> trustPolicyExclude = options.getVersionPolicyPatterns("trustPolicyExclude");
        if (trustPolicyExclude != null) {
            request.trustPolicyExclude = PackageVersionPolicy.createPackageVersionPolicyOrThrow(trustPolicyExclude,
                    "trustPolicyExclude", options.getRelease());
        }
        request.trustPolicyIgnoreAfter = options.getNumber("trustPolicyIgnoreAfter");
        return (alias, bareSpecifier) -> requester.requestPackage(
                new ResolveDependencies.WantedDependency(alias, bareSpecifier, false, false), request);
    }

    // what blockExoticSubdeps leaves alone in a lock, null where it is off or trustLockfile trusts the lock
    private @Nullable VerifyLockfileExoticSubdepsScope exoticSubdepsScope(
            PnpmOptions options, List<Verification.Project> projects,
            @Nullable Map<String, Map<String, Verification.Project>> workspacePackages) {
        return !options.isTrue("blockExoticSubdeps") || options.isTrue("trustLockfile") ? null :
                VerifyLockfileExoticSubdepsScope.of(lockDir, projects,
                        workspacePackages == null ? Collections.emptyMap() : workspacePackages, filesWithManifests(),
                        options.getNodeDownloadMirrors());
    }

    private Map<String, String> filesWithManifests() {
        Map<String, String> files = new LinkedHashMap<>(inputs.getFiles());
        for (Map.Entry<String, String> manifest : inputs.getManifests().entrySet()) {
            files.put(manifest.getKey().isEmpty() ? "package.json" : manifest.getKey() + "/package.json",
                    manifest.getValue());
        }
        return files;
    }

    private PackageRequester packageRequester(StrictInstallOptions opts) {
        PnpmOptions options = opts.getConfig();
        return new PackageRequester(opts.getOpts().getStoreController(), filesWithManifests(), inputs.getHost(),
                options.isTrue("engineStrict"), options.isTrue("force"), options.getNodeVersion(),
                options.getSupportedArchitectures(), registry.withOptions(options), options.getNodeDownloadMirrors());
    }

    String installInContext(Result install) {
        StrictInstallOptions opts = install.getOpts();
        PnpmOptions options = opts.getConfig();
        LockfileObject wantedLockfile = install.getCtx().getWantedLockfile();
        boolean autoInstallPeers = options.isTrue("autoInstallPeers");
        List<Verification.Project> projects = install.getCtx().getProjects();

        Map<String, @Nullable Map<String, @Nullable Object>> catalogs = options.getCatalogs();
        List<ResolveDependencyTree.Importer> importers = new ArrayList<>();
        for (Verification.Project project : projects) {
            List<ResolveDependencies.WantedDependency> wantedDependencies =
                    ResolveDependencyTree.getWantedDependencies(project.getManifest(), autoInstallPeers,
                            project.getId(), options.getRelease());
            for (ResolveDependencies.WantedDependency dep : wantedDependencies) {
                dep.setUpdateSpec(true);
            }
            ProjectSnapshot importer = wantedLockfile.getImporters().get(project.getId());
            if (importer != null) {
                forgetResolutionsOfPrevWantedDeps(importer, wantedDependencies, wantedLockfile.getCatalogs(),
                        catalogs, options.getRelease());
            }
            importers.add(new ResolveDependencyTree.Importer(project.getId(), project.getRootDir(),
                    project.getManifest(), wantedDependencies));
        }
        for (ResolveDependencyTree.Importer importer : importers) {
            wantedLockfile.getImporters().computeIfAbsent(importer.getId(), id -> new ProjectSnapshot());
        }
        if (opts.getOpts().isPruneLockfileImporters()) {
            Set<String> projectIds = new LinkedHashSet<>();
            for (ResolveDependencyTree.Importer importer : importers) {
                projectIds.add(importer.getId());
            }
            wantedLockfile.getImporters().keySet().retainAll(projectIds);
        }
        List<Map<String, @Nullable Object>> manifests = new ArrayList<>();
        for (Verification.Project project : projects) {
            manifests.add(project.getManifest());
        }
        PreferredVersions.ByName preferredVersions = PreferredVersions.ByName.of(
                PreferredVersions.getPreferredVersionsFromLockfileAndManifests(
                        omitPackagesNamed(wantedLockfile.getPackages(), install.getStaleOverrideTargets(),
                                options.getRelease()), manifests, options.getCatalogs(), options.getRelease()));

        Map<String, String> registries = options.getRegistries();
        PackageRequester requester = packageRequester(opts);

        ResolveDependencies.ResolutionContext ctx = new ResolveDependencies.ResolutionContext(wantedLockfile,
                install.getCtx().getLockfileDir(), requester);
        ctx.setOriginalImporterIds(install.getCtx().getOriginalImporterIds());
        ctx.setAutoInstallPeers(autoInstallPeers);
        ctx.setAutoInstallPeersFromHighestMatch(options.isTrue("autoInstallPeersFromHighestMatch"));
        ctx.setCatalogs(catalogs);
        ctx.setDefaultTag(options.getTag());
        ctx.setForceFullResolution(true);
        ctx.setLockedPeersAreCurrent(install.isLockedPeersAreCurrent() &&
                                     options.getRelease().keepsTheLockedPeersOfAReusedPackage());
        ctx.setStaleOverrideTargets(install.getStaleOverrideTargets());
        if (options.getRelease().writesRequiresBuild()) {
            ctx.setAllowBuild(createAllowBuildFunction(options.get("onlyBuiltDependencies"),
                    options.get("neverBuiltDependencies")));
        }
        ctx.setInjectWorkspacePackages(options.isTrue("injectWorkspacePackages"));
        ctx.setLinkWorkspacePackagesDepth(options.getLinkWorkspacePackagesDepth());
        ctx.setPreferWorkspacePackages(options.isTrue("preferWorkspacePackages"));
        ctx.setReadPackageHook(opts.getReadPackageHook());
        ctx.setParsedOverrides(opts.getParsedOverrides());
        ctx.setOverrideBareSpecifier(ReadPackageHook.createDependencyOverrider(opts.getParsedOverrides(),
                options.getCatalogs(), lockDir,
                ExtendInstallOptions.overridesRootDir(options, lockDir), options.getRelease()));
        ctx.setPnpmVersion(options.getPackageManagerVersion());
        ctx.setRelease(options.getRelease());
        ctx.setCheckEnginesAgainstRootRuntime(options.getRelease().checksEnginesAgainstTheRootRuntime() &&
                                              (options.getNodeVersion() == null ||
                                               options.isNodeVersionFromEnginesRuntime()));
        ctx.setRegistries(registries);
        ctx.setRegistryKeys(RegistryKeys.of(options));
        ctx.setNamedRegistryPrefixes(options.getNamedRegistryPrefixes());
        ctx.setNamedRegistries(NpmResolver.normalizeNamedRegistries(options.getNamedRegistries()));
        Object resolutionMode = options.get("resolutionMode");
        ctx.setResolutionMode(resolutionMode == null ? null : Js.string(resolutionMode));
        ctx.setWorkspacePackages(opts.getOpts().getAllProjects() != null ||
                                 options.getRelease().takesTheProjectOutsideAWorkspaceAsAWorkspacePackage() ?
                workspacePackages(install.getAllProjects()) : new LinkedHashMap<>());
        ctx.setHoistPeers(autoInstallPeers || options.isTrue("dedupePeerDependents") &&
                                             options.getRelease().hoistsPeersUnderDedupePeerDependents());
        ctx.setDedupePeerDependents(options.isTrue("dedupePeerDependents"));
        ctx.setResolvePeersFromWorkspaceRoot(options.isTrue("resolvePeersFromWorkspaceRoot"));
        ctx.setBlockExoticSubdeps(options.isTrue("blockExoticSubdeps"));
        ctx.setPatchedDependencies(PatchingConfig.groupPatchedDependencies(install.getPatchedDependencies(),
                options.getRelease()));
        Double minimumReleaseAge = options.getMinimumReleaseAge();
        List<String> minimumReleaseAgeExclude = options.getVersionPolicyPatterns("minimumReleaseAgeExclude");
        // from 10.16.0 (PnpmRelease#readsMinimumReleaseAge)
        if (minimumReleaseAge != null && minimumReleaseAge != 0 && options.getRelease().readsMinimumReleaseAge()) {
            if (options.getRelease().readsAReleaseAgeThePortDoesNot()) {
                throw new CannotKnow("the versions pnpm resolves under minimumReleaseAge from 10.16.0 to 10.32.x, " +
                                     "whose rules changed six times in those releases");
            }
            ctx.setMaximumPublishedBy(now.minusMillis((long) (minimumReleaseAge * 60 * 1000)));
        }
        if (minimumReleaseAgeExclude != null && options.getRelease().readsMinimumReleaseAge()) {
            ctx.setPublishedByExclude(PackageVersionPolicy.createPackageVersionPolicyOrThrow(minimumReleaseAgeExclude,
                    "minimumReleaseAgeExclude", options.getRelease()));
        }
        // from 10.21.0 (PnpmRelease#readsTrustPolicy)
        if (options.getRelease().readsTrustPolicy()) {
            Object trustPolicy = options.get("trustPolicy");
            if ("no-downgrade".equals(trustPolicy) && options.getRelease().readsATrustPolicyThePortDoesNot()) {
                throw new CannotKnow("the versions pnpm resolves under trustPolicy no-downgrade from 10.21.0 to " +
                                     "10.32.x, whose rules changed five times in those releases");
            }
            ctx.setTrustPolicy(trustPolicy == null || trustPolicy == Js.UNDEFINED ? null : Js.string(trustPolicy));
            List<String> trustPolicyExclude = options.getVersionPolicyPatterns("trustPolicyExclude");
            if (trustPolicyExclude != null) {
                ctx.setTrustPolicyExclude(PackageVersionPolicy.createPackageVersionPolicyOrThrow(trustPolicyExclude,
                        "trustPolicyExclude", options.getRelease()));
            }
            ctx.setTrustPolicyIgnoreAfter(options.getNumber("trustPolicyIgnoreAfter"));
        }
        Object peersSuffixMaxLength = options.get("peersSuffixMaxLength");
        Consumer<List<ResolveDependencies.PolicyViolation>> handler =
                opts.getOpts().getHandleResolutionPolicyViolations();
        DepsResolver.Options resolverOptions = new DepsResolver.Options(autoInstallPeers,
                options.isTrue("dedupePeerDependents"), options.isTrue("dedupePeers"),
                options.isTrue("dedupeInjectedDeps"), options.isTrue("excludeLinksFromLockfile"),
                options.isTrue("lockfileIncludeTarballUrl"),
                options.isTrue("resolvePeersFromWorkspaceRoot"),
                !options.getRelease().shortensAPeersSuffixLongerThanItsMaxLength() ? Integer.MAX_VALUE :
                        peersSuffixMaxLength instanceof Number ? ((Number) peersSuffixMaxLength).intValue() : 1000,
                registries, NpmResolver.normalizeNamedRegistries(options.getNamedRegistries()),
                options.isTrue("allowUnusedPatches") ||
                leavesUnusedPatchesToEveryProject(options, opts.getOpts().getAllProjects()), violations -> {
                    if (handler != null) {
                        handler.accept(violations);
                    }
                });
        DepsResolver.Result result = DepsResolver.resolveDependencies(importers, ctx, preferredVersions,
                resolverOptions);

        LockfileObject newLockfile = result.getNewLockfile();
        newLockfile.set("lockfileVersion", LockfileObject.lockfileVersion(options.getRelease()));
        VerifyLockfileExoticSubdepsScope exoticSubdepsScope = exoticSubdepsScope(options, projects,
                workspacePackages(install.getAllProjects()));
        if (exoticSubdepsScope != null) {
            verifyLockfileLocalResolutions(newLockfile, opts, projects, workspacePackages(install.getAllProjects()),
                    false);
            try {
                VerifyLockfileResolutions.verifyLockfileResolutions(newLockfile, Collections.emptyList(),
                        options.getRelease(), exoticSubdepsScope);
            } catch (PnpmError e) {
                if (options.getRelease().blocksTheExoticSubdepsOfTheLock()) {
                    throw e;
                }
            }
        }
        String written;
        if (dryRun(options)) {
            // a dry run writes no lock: the file is as the run found it, its env document as main.ts wrote it
            written = lockFile.text();
            if (written == null) {
                throw new CannotKnow("what the regeneration ends with where a dry run writes no " +
                                     LockfileReader.WANTED_LOCKFILE);
            }
        } else {
            written = lockFile.writeWantedLockfile(newLockfile, options.getRelease(),
                    opts.getOpts().getAllProjects() != null);
        }
        ReportPeerDependencyIssues.reportPeerDependencyIssues(result.getPeerDependencyIssuesByProjects(),
                options.getPeerDependencyRules(), options.isTrue("strictPeerDependencies"), options.getRelease(),
                options.getRelease().reportsTheRulesOfTheConfig() ? options.getConfigPeerDependencyRules() :
                        options.getRootManifestPeerDependencyRules());
        return written;
    }

    // forgetResolutionsOfPrevWantedDeps: a specifier that changed re-resolves, and from 11.22.0 a catalog: one its
    // entry moved past
    private static void forgetResolutionsOfPrevWantedDeps(
            ProjectSnapshot importer, List<ResolveDependencies.WantedDependency> wantedDeps,
            @Nullable Object prevCatalogs, Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
            PnpmRelease release) {
        if (importer.getDependencies() == null) {
            importer.setDependencies(new LinkedHashMap<>());
        }
        if (importer.getDevDependencies() == null) {
            importer.setDevDependencies(new LinkedHashMap<>());
        }
        if (importer.getOptionalDependencies() == null) {
            importer.setOptionalDependencies(new LinkedHashMap<>());
        }
        for (ResolveDependencies.WantedDependency dep : wantedDeps) {
            String alias = dep.getAlias();
            if (!Js.truthy(alias)) {
                continue;
            }
            String prevBareSpecifier = importer.getSpecifiers().get(alias);
            if (isWantedDepBareSpecifierSame(prevCatalogs, catalogs, alias, prevBareSpecifier,
                    dep.getBareSpecifier()) &&
                !Verification.catalogResolutionIsStale(importer, prevCatalogs, alias, prevBareSpecifier, release)) {
                continue;
            }
            String ref = importer.getDependencies().get(alias);
            if (ref == null || !ref.startsWith("link:")) {
                importer.getDependencies().remove(alias);
            }
            importer.getDevDependencies().remove(alias);
            importer.getOptionalDependencies().remove(alias);
        }
    }

    private static boolean isWantedDepBareSpecifierSame(@Nullable Object prevCatalogs,
                                                        Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
                                                        String alias, @Nullable String prevBareSpecifier,
                                                        String nextBareSpecifier) {
        if (!nextBareSpecifier.equals(prevBareSpecifier)) {
            return false;
        }
        String catalogName = Catalogs.parseCatalogProtocol(prevBareSpecifier);
        if (catalogName == null) {
            return true;
        }
        Object prevCatalog = prevCatalogs instanceof Map ? ((Map<?, ?>) prevCatalogs).get(catalogName) : null;
        Object prevEntry = prevCatalog instanceof Map ? ((Map<?, ?>) prevCatalog).get(alias) : null;
        Object prevSpec = prevEntry instanceof Map ? ((Map<?, ?>) prevEntry).get("specifier") : null;
        Map<String, @Nullable Object> catalog = catalogs.get(catalogName);
        Object nextSpec = catalog == null ? null : catalog.get(alias);
        return Js.strictEquals(prevSpec, nextSpec);
    }

    // @pnpm/core's createAllowBuildFunction (pnpm 8.15.9), onlyBuiltDependenciesFile left out by the profile
    private static @Nullable Function<String, Boolean> createAllowBuildFunction(
            @Nullable Object onlyBuiltDependencies, @Nullable Object neverBuiltDependencies) {
        if (onlyBuiltDependencies != null && onlyBuiltDependencies != Js.UNDEFINED) {
            Set<String> onlyBuilt = builtDependencies(onlyBuiltDependencies, "onlyBuiltDependencies");
            return onlyBuilt::contains;
        }
        if (neverBuiltDependencies != null && neverBuiltDependencies != Js.UNDEFINED &&
            !builtDependencies(neverBuiltDependencies, "neverBuiltDependencies").isEmpty()) {
            Set<String> neverBuilt = builtDependencies(neverBuiltDependencies, "neverBuiltDependencies");
            return name -> !neverBuilt.contains(name);
        }
        return null;
    }

    private static Set<String> builtDependencies(Object list, String name) {
        if (!(list instanceof List)) {
            throw new CannotKnow("what pnpm makes of " + name + " (" + Js.typeOf(list) + ", where pnpm reads an " +
                                 "array)");
        }
        Set<String> names = new HashSet<>();
        for (Object item : (List<?>) list) {
            if (!(item instanceof String)) {
                throw new CannotKnow("what pnpm makes of " + name + " (an entry that is no string)");
            }
            names.add((String) item);
        }
        return names;
    }

    private static Object undefinedIfNull(@Nullable Object value) {
        return value == null ? Js.UNDEFINED : value;
    }

    // readLockfiles without a lock: lockfile.fs' createLockfileObject over the projects installed
    private static LockfileObject createLockfileObject(List<Verification.Project> projects, PnpmOptions options) {
        LockfileObject lockfile = new LockfileObject();
        for (Verification.Project project : projects) {
            ProjectSnapshot importer = new ProjectSnapshot();
            importer.setDependencies(new LinkedHashMap<>());
            importer.setSpecifiers(new LinkedHashMap<>());
            lockfile.getImporters().put(project.getId(), importer);
        }
        lockfile.set("lockfileVersion", LockfileObject.lockfileVersion(options.getRelease()));
        if (!options.getRelease().writesTheLockfileSettings()) {
            return lockfile;
        }
        Map<String, @Nullable Object> settings = new LinkedHashMap<>();
        settings.put("autoInstallPeers", options.get("autoInstallPeers"));
        settings.put("excludeLinksFromLockfile", options.get("excludeLinksFromLockfile"));
        if (!options.getRelease().writesALockfileV6()) {
            settings.put("peersSuffixMaxLength", options.get("peersSuffixMaxLength"));
        }
        lockfile.set("settings", settings);
        return lockfile;
    }

    // getContext runs the readPackage hooks over each project's manifest
    private static List<Verification.Project> readPackage(@Nullable ReadPackageHook readPackageHook,
                                                          List<Verification.Project> projects) {
        List<Verification.Project> read = new ArrayList<>();
        for (Verification.Project project : projects) {
            read.add(readPackageHook == null ? project : new Verification.Project(project.getRootDir(),
                    project.getId(), readPackageHook.apply(project.getManifest(), project.getRootDir())));
        }
        return read;
    }

    // install / mutateModules: with an agent configured, the agent server resolves the install
    private static void agent(PnpmOptions options) {
        Object agent = options.get("agent");
        Object pnprServer = options.get("pnprServer");
        if (!Js.truthy(agent) && !Js.truthy(pnprServer)) {
            return;
        }
        PnpmRelease release = options.getRelease();
        // from 11.5.2 a pnpr server replaces the agent (PnpmRelease#resolvesThroughAPnprServer)
        boolean pnpr = release.resolvesThroughAPnprServer();
        Object server = pnpr ? pnprServer : agent;
        if (!Js.truthy(server)) {
            return;
        }
        // from 11.1.3 neither enforces trustPolicy no-downgrade (PnpmRelease#checksTheReleaseAgeAsAPolicy), from
        // 11.18.0 the pnpr server does (PnpmRelease#enforcesTheTrustPolicyOnAPnprServer)
        if ("no-downgrade".equals(options.get("trustPolicy")) && release.checksTheReleaseAgeAsAPolicy() &&
            !(pnpr && release.enforcesTheTrustPolicyOnAPnprServer())) {
            if (pnpr) {
                throw new PnpmError("TRUST_POLICY_INCOMPATIBLE_WITH_PNPR", "The pnpr server does not yet enforce " +
                        "`trustPolicy: no-downgrade`, so running an install through it under this policy would " +
                        "produce a lockfile that the local verifier rejects.", "Unset `trustPolicy` for this " +
                        "install, or disable the pnpr server (unset `--pnpr-server` / `pnprServer` in " +
                        "pnpm-workspace.yaml) so resolution runs locally and the trust check applies.");
            }
            throw new PnpmError("TRUST_POLICY_INCOMPATIBLE_WITH_AGENT", "The pnpm agent does not yet enforce " +
                    "`trustPolicy: no-downgrade`, so running an install through the agent under this policy would " +
                    "produce a lockfile that the local verifier rejects.", "Unset `trustPolicy` for this install, or " +
                    "disable the agent (unset `--agent` / `agent` in pnpm-workspace.yaml) so resolution runs locally " +
                    "and the trust check applies.");
        }
        throw new CannotKnow("what the " + (pnpr ? "pnpr server" : "pnpm agent") + " at " + Js.string(server) +
                             " resolves");
    }

    /**
     * installing.context's arrayOfWorkspacePackagesToMap: each project by name, then version.
     */
    static Map<String, Map<String, Verification.Project>> workspacePackages(List<Verification.Project> projects) {
        Map<String, Map<String, Verification.Project>> packages = new LinkedHashMap<>();
        for (Verification.Project project : projects) {
            Object name = project.getManifest().get("name");
            if (!Js.truthy(name)) {
                continue;
            }
            Object version = project.getManifest().get("version");
            packages.computeIfAbsent(Js.string(name), n -> new LinkedHashMap<>())
                    .put(Js.truthy(version) ? Js.string(version) : "0.0.0", project);
        }
        return packages;
    }

    @SuppressWarnings("unchecked")
    // the importer's specifiers are a plain object, so a dependency named after an Object.prototype member reads the
    // member, on which pnpm fails as a TypeError through 11.28.6
    private static void refuseAPrototypeNamedDependency(List<Verification.Project> projects) {
        for (Verification.Project project : projects) {
            for (String field : new String[]{"dependencies", "devDependencies", "optionalDependencies"}) {
                Object deps = project.getManifest().get(field);
                if (!(deps instanceof Map)) {
                    continue;
                }
                for (Object name : ((Map<?, ?>) deps).keySet()) {
                    if (KeySorting.OBJECT_PROTOTYPE.contains(String.valueOf(name))) {
                        throw new CannotKnow("what pnpm makes of the dependency \"" + name + "\" of " +
                                             (project.getId().equals(".") ? "the root" : project.getId()) +
                                             ", which an Object.prototype member shadows");
                    }
                }
            }
        }
    }

    private Map<String, @Nullable Object> patchedDependencies(PnpmOptions options) {
        Object patched = options.get("patchedDependencies");
        if (!Js.truthy(patched)) {
            return new LinkedHashMap<>();
        }
        if (!(patched instanceof Map)) {
            throw new CannotKnow("what pnpm makes of patchedDependencies (" + Js.typeOf(patched) +
                                 ", where pnpm reads an object)");
        }
        Map<String, String> patches = new LinkedHashMap<>();
        for (String key : Js.keys((Map<String, @Nullable Object>) patched)) {
            patches.put(key, Js.string(((Map<String, @Nullable Object>) patched).get(key)));
        }
        return SettingsChecker.calcPatchHashes(patches, inputs.getFiles());
    }

    private static Map<String, String> patchHashes(Map<String, @Nullable Object> patchedDependencies) {
        Map<String, String> hashes = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> entry : patchedDependencies.entrySet()) {
            hashes.put(entry.getKey(), Js.string(entry.getValue()));
        }
        return hashes;
    }

    /**
     * The specifier pnpm writes into the manifest, and the catalog it adds {@code alias: specifier} to (null for
     * none).
     */
    @Value
    static class Saved {
        String bareSpecifier;

        @Nullable
        String catalogName;
    }

    /**
     * installSome's catalogMode check for {@code pnpm add <alias>@<specifier>}, between ParseWantedDependencies and
     * ResolveDependencyTree: what it saves, under the workspace manifest as its reader reads it (null without one).
     */
    static Saved installSome(String alias, String bareSpecifier, @Nullable Map<String, @Nullable Object> workspace) {
        return installSome(alias, bareSpecifier, workspace, PnpmRelease.PORTED);
    }

    /**
     * {@link #installSome(String, String, Map)} as {@code release} makes the check: from 11.5.2 a {@code runtime:}
     * dependency skips it ({@link PnpmRelease#keepsARuntimeDependencyOutOfTheCatalog}) and the specifiers compare as
     * versions only ({@link PnpmRelease#comparesCatalogSpecifiersAsVersionsOnly}).
     */
    static Saved installSome(String alias, String bareSpecifier, @Nullable Map<String, @Nullable Object> workspace,
                             PnpmRelease release) {
        if (!release.savesAnAddedDependencyAsTheDefaultCatalogs()) {
            return new Saved(bareSpecifier, null);
        }
        Map<String, @Nullable Map<String, @Nullable Object>> catalogs;
        try {
            catalogs = Catalogs.getCatalogsFromWorkspaceManifest(workspace);
        } catch (PnpmError e) {
            throw Rejected.rejects(Reason.RESOLUTION_REQUIRED, alias, "[" + e.getCode() + "] " + e.getMessage());
        }
        Map<String, @Nullable Object> defaultCatalog = catalogs.get(DEFAULT_CATALOG);
        String wanted = ParseWantedDependencies.bareSpecifier(alias, bareSpecifier, defaultCatalog);
        String saveCatalogName = saveCatalogName(workspace);
        if (!"manual".equals(catalogMode(workspace)) &&
            !(wanted.startsWith("runtime:") && release.keepsARuntimeDependencyOutOfTheCatalog()) &&
            !(isProjectRelativePath(wanted) && release.keepsAProjectRelativePathOutOfTheCatalog())) {
            String perDepCatalogName = saveCatalogName == null ? DEFAULT_CATALOG : saveCatalogName;
            String catalogBareSpecifier = CATALOG_PROTOCOL + (DEFAULT_CATALOG.equals(perDepCatalogName) ? "" :
                    perDepCatalogName);
            Catalogs.Resolution catalog = Catalogs.resolveFromCatalog(catalogs, alias, catalogBareSpecifier, release);
            String catalogDepSpecifier = "found".equals(catalog.getType()) ? catalog.getSpecifier() : null;
            boolean covered = catalogDepSpecifier != null && !wanted.equals(catalogBareSpecifier) &&
                              catalogCovers(catalogDepSpecifier, wanted) &&
                              release.resolvesAWantedVersionTheCatalogCoversThroughIt();
            if (covered) {
                // from 11.22.0 the dependency resolves through the catalog, whose entry moves to the wanted version
                if (NodeSemver.valid(catalogDepSpecifier, NodeSemver.Options.DEFAULT) == null) {
                    throw Rejected.rejects(Reason.RESOLUTION_REQUIRED, alias, "pnpm resolves the catalog entry " +
                                                                              alias + "@" + catalogDepSpecifier +
                                                                              " to " + wanted + " from 11.22.0, " +
                                                                              "which a lock-only install over the " +
                                                                              "manifest does not");
                }
                return new Saved(catalogBareSpecifier, null);
            }
            if (catalogDepSpecifier == null || wanted.equals(catalogBareSpecifier) || eq(alias, wanted,
                    catalogDepSpecifier, release)) {
                saveCatalogName = perDepCatalogName;
            } else if ("strict".equals(catalogMode(workspace))) {
                throw Rejected.rejects(Reason.RESOLUTION_REQUIRED, alias, "[ERR_PNPM_CATALOG_VERSION_MISMATCH] " +
                                                                          "Wanted dependency outside the version " +
                                                                          "range defined in catalog");
            }
        }
        String lookup = CATALOG_PROTOCOL.equals(wanted) ? null :
                ResolveDependencyTree.catalogLookup(alias, saveCatalogName, defaultCatalog);
        return lookup == null ? new Saved(wanted, null) : new Saved(lookup, saveCatalogName);
    }

    // catalogCovers of 11.22.0: a concrete wanted version the catalog's range admits
    private static boolean catalogCovers(String catalogSpecifier, String bareSpecifier) {
        return NodeSemver.valid(bareSpecifier, NodeSemver.Options.DEFAULT) != null &&
               NodeSemver.validRange(catalogSpecifier, NodeSemver.Options.DEFAULT) != null &&
               NodeSemver.satisfies(bareSpecifier, catalogSpecifier, NodeSemver.Options.DEFAULT);
    }

    // isProjectRelativePath of 11.26.0: isLocalFilesystemSpecifier (POSIX) or isWorkspaceLocalPathSpecifier
    private static boolean isProjectRelativePath(String specifier) {
        if (specifier.startsWith("link:") || specifier.startsWith("file:") ||
            LOCAL_FILESPEC.matcher(specifier).find()) {
            return true;
        }
        if (specifier.startsWith("workspace:")) {
            return WORKSPACE_LOCAL_PATH.matcher(specifier.substring("workspace:".length())).find();
        }
        return !specifier.contains(":") && !specifier.contains("#") && LOCAL_FILENAME.matcher(specifier).find();
    }

    private static final Pattern LOCAL_FILESPEC = Pattern.compile("^(?:[./]|~/|[a-z]:)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOCAL_FILENAME = Pattern.compile("\\.(?:tgz|tar.gz|tar)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern WORKSPACE_LOCAL_PATH = Pattern.compile("^(?:[./]|~/|[a-z]:)",
            Pattern.CASE_INSENSITIVE);

    // semver.validRange of both, then semver.eq, which takes versions only; from 11.5.2 semver.valid of both
    private static boolean eq(String alias, String wanted, String catalogDepSpecifier, PnpmRelease release) {
        if (release.underSemver(semver -> NodeSemver.validRange(wanted, NodeSemver.Options.DEFAULT.release(semver)) ==
                                          null ||
                                          NodeSemver.validRange(catalogDepSpecifier,
                                                  NodeSemver.Options.DEFAULT.release(semver)) == null)) {
            return false;
        }
        if ((NodeSemver.valid(wanted, NodeSemver.Options.DEFAULT) == null ||
             NodeSemver.valid(catalogDepSpecifier, NodeSemver.Options.DEFAULT) == null) &&
            release.comparesCatalogSpecifiersAsVersionsOnly()) {
            return false;
        }
        try {
            return NodeSemver.compare(wanted, catalogDepSpecifier, NodeSemver.Options.DEFAULT) == 0;
        } catch (IllegalArgumentException e) {
            throw Rejected.crashes(Reason.RESOLUTION_REQUIRED, alias, "TypeError: " + e.getMessage());
        }
    }

    // getConfig's catalogMode: manual when unset
    static String catalogMode(@Nullable Map<String, @Nullable Object> workspace) {
        Object mode = workspace == null || !workspace.containsKey("catalogMode") ? "manual" :
                workspace.get("catalogMode");
        return mode == null ? "null" : Js.string(mode);
    }

    static @Nullable String saveCatalogName(@Nullable Map<String, @Nullable Object> workspace) {
        Object value = workspace == null ? null : workspace.get("saveCatalogName");
        return value == null || value instanceof Map || value instanceof List ? null : Js.string(value);
    }
}
