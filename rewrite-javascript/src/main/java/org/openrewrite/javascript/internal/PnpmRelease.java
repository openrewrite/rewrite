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
package org.openrewrite.javascript.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.EcmaScript;
import org.openrewrite.javascript.internal.lock.ManifestRules;
import org.openrewrite.javascript.internal.lock.pnpm.PnpmReleases;
import org.openrewrite.javascript.internal.lock.pnpm.WorkspaceManifestWriter;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static java.util.Objects.requireNonNull;

/**
 * The pnpm release that installs a workspace root, as pnpm reads its manifest and pnpm-workspace.yaml; the recipes
 * write overrides, catalog entries and additions only for the releases whose writes are recorded.
 */
public final class PnpmRelease {

    // each range's first and last release recorded with the same writes, and the pnpm 11 releases the engine
    // reproduces, whose writes are the port's; pnpm 10 between them is 10.5.0, whose writer fails. 10.5.1 to 10.6.5
    // write the file through approve-builds alone, which writes as 10.7.1 does
    private static final List<String> RECORDED = Arrays.asList("9.5.0 - 9.15.9", "10.0.0 - 10.4.1",
            "10.5.1 - 10.7.1", "10.8.0 - 10.9.0", "10.10.0 - 10.11.1", "10.12.0 - 10.12.4", "10.13.0 - 10.14.0",
            "10.15.0 - 10.17.1", "10.18.0 - 10.30.3", "10.32.0", "10.32.1 - 10.34.9",
            pnpm11Proven());

    private static String pnpm11Proven() {
        List<String> releases = new ArrayList<>();
        for (String release : PnpmReleases.all()) {
            if (release.startsWith("11.") && PnpmReleases.isProven(release)) {
                releases.add(release);
            }
        }
        return PnpmReleases.ranges(releases).replace(", ", " || ");
    }

    private final String version;
    private final int major;
    private final @Nullable String declined;

    // the major whose pnpm-workspace.yaml writer the release runs
    private final int writes;

    // the pnpm 10 release or range, or the pnpm 11 one the engine reproduces, which its writer asks how it writes;
    // null for pnpm 9
    private final org.openrewrite.javascript.internal.lock.pnpm.@Nullable PnpmRelease installs;

    private final boolean readsWorkspaceSettings;
    private final boolean writesCatalogEntries;
    private final boolean cleansUpUnusedCatalogs;
    private final boolean keepsEmptyDependencyFieldsOnAdd;

    private PnpmRelease(String version, int major, @Nullable String declined) {
        this(version, major, declined, major, null);
    }

    private PnpmRelease(String version, int major, @Nullable String declined, int writes,
                        org.openrewrite.javascript.internal.lock.pnpm.@Nullable PnpmRelease installs) {
        this.version = version;
        this.major = major;
        this.declined = declined;
        this.writes = writes;
        this.installs = installs;
        this.readsWorkspaceSettings = installs != null && installs.readsSettingsFromWorkspaceManifest();
        this.writesCatalogEntries = installs != null && WorkspaceManifestWriter.writesCatalogEntries(installs);
        this.cleansUpUnusedCatalogs = installs != null && WorkspaceManifestWriter.cleansUpUnusedCatalogs(installs);
        this.keepsEmptyDependencyFieldsOnAdd = installs != null && installs.keepsTheEmptyDependencyFieldsAddReads();
    }

    /**
     * The release pnpm installs {@code rootManifest} with under {@code workspace} (null without one), by the port's
     * rule; declined where corepack would start another or refuse the spec, as the host does not say which runs.
     */
    public static PnpmRelease of(String rootManifest, @Nullable Map<String, @Nullable Object> workspace) {
        return requireNonNull(of(LockFileRegeneration.PNPM.manifestRules(), rootManifest, workspace));
    }

    /**
     * The release that installs {@code rootManifest} by {@code rules}; null for a package manager whose writes do not
     * depend on its release.
     */
    public static @Nullable PnpmRelease of(ManifestRules rules, String rootManifest,
                                           @Nullable Map<String, @Nullable Object> workspace) {
        String release;
        try {
            release = rules.release(rootManifest, workspace);
        } catch (CannotKnow e) {
            return new PnpmRelease("", -1, e.getSubject());
        } catch (RuntimeException e) {
            return new PnpmRelease("", -1, "pnpm cannot read the release the project names (" + e.getMessage() + ")");
        }
        return release == null ? null : named(release);
    }

    /**
     * The release {@code version} names, a version or a range whose pick the registry decides.
     */
    static PnpmRelease named(String version) {
        String exact = NodeSemver.valid(version, NodeSemver.Options.DEFAULT);
        for (String recorded : RECORDED) {
            if (exact != null ? NodeSemver.satisfies(exact, recorded, NodeSemver.Options.DEFAULT) :
                    NodeSemver.validRange(version, NodeSemver.Options.DEFAULT) != null &&
                    NodeSemver.subset(version, recorded, NodeSemver.Options.DEFAULT)) {
                int major = Integer.parseInt(recorded.substring(0, recorded.indexOf('.')));
                if (major >= 10) {
                    // a pnpm 11 release before 11.0.6 writes pnpm-workspace.yaml as pnpm 10 does
                    try {
                        org.openrewrite.javascript.internal.lock.pnpm.PnpmRelease installs = major == 10 ?
                                PnpmReleases.writes(version) : PnpmReleases.installs(version);
                        return new PnpmRelease(version, major, null, installs.keepsTheWorkspaceManifestKeyOrder() ?
                                11 : 10, installs);
                    } catch (CannotKnow e) {
                        return new PnpmRelease(version, major, e.getSubject());
                    }
                }
                return new PnpmRelease(version, major, null);
            }
        }
        String ranges = recorded();
        return new PnpmRelease(version, exact == null ? -1 : Integer.parseInt(exact.substring(0, exact.indexOf('.'))),
                exact != null ? "pnpm " + exact + " is not a release whose writes are recorded (" + ranges + ")" :
                        "the pnpm release the project names, " + version + ", is one the registry picks, not " +
                        "always a release whose writes are recorded (" + ranges + ")");
    }

    /**
     * The releases whose writes are recorded, as a declined edit names them: each range, the pnpm 11 ones those the
     * engine reproduces ({@code PnpmReleases.PROVEN}).
     */
    public static String recorded() {
        return String.join(", ", RECORDED);
    }

    /**
     * The major of a release whose writes are recorded; for another, its major, or -1 for a range.
     */
    public int getMajor() {
        return major;
    }

    /**
     * The release, a version or a range the registry picks from; empty where pnpm cannot read the one it names.
     */
    public String getVersion() {
        return version;
    }

    /**
     * Why the recipes write nothing for this release; null for one whose writes are recorded.
     */
    public @Nullable String declined() {
        return declined;
    }

    /**
     * The release's writer of pnpm-workspace.yaml; null when it is declined, or one that reads no setting from the
     * file and so never writes it (pnpm 9, pnpm 10 before 10.5.0).
     */
    public @Nullable WorkspaceManifestWriter writer() {
        return declined != null || !readsWorkspaceSettings ? null : new WorkspaceManifestWriter(writes, installs);
    }

    /**
     * The major whose rules say where the release reads an override: 9 for a release that reads none from
     * pnpm-workspace.yaml (pnpm 10 before 10.5.0), as pnpm 9; otherwise {@link #getMajor}.
     */
    public int overrideRules() {
        return major == 10 && declined == null && !readsWorkspaceSettings ? 9 : major;
    }

    /**
     * Whether {@code pnpm add} and {@code pnpm update} write the catalog entries they add or update (pnpm 10 from
     * 10.12.0); before, an updated entry is the recipe's own edit, and none is added.
     */
    public boolean writesCatalogEntries() {
        return declined == null && writesCatalogEntries;
    }

    /**
     * Whether {@code pnpm add} keeps the dependency fields the manifest held empty (pnpm 11 from 11.28.0).
     */
    public boolean keepsEmptyDependencyFieldsOnAdd() {
        return declined == null && keepsEmptyDependencyFieldsOnAdd;
    }

    /**
     * Whether the release's installs apply {@code cleanupUnusedCatalogs} (pnpm 10 from 10.15.0).
     */
    public boolean cleansUpUnusedCatalogs() {
        return declined == null && cleansUpUnusedCatalogs;
    }

    /**
     * Whether {@code settings} turn the catalog cleanup on: {@code catalogPrune}, else {@code cleanupUnusedCatalogs},
     * from 11.22.0; before, {@code cleanupUnusedCatalogs} alone.
     */
    public boolean prunesCatalogs(Map<String, @Nullable Object> settings) {
        Object cleanup = settings.get("cleanupUnusedCatalogs");
        Object prune = settings.get("catalogPrune");
        boolean byOldName = EcmaScript.truthy(cleanup);
        boolean byNewName = prune == null || prune == EcmaScript.UNDEFINED ? byOldName : EcmaScript.truthy(prune);
        return byOldName == byNewName || installs == null || !installs.readsCatalogPrune() ? byOldName : byNewName;
    }

    /**
     * Whether that cleanup keeps an entry an override refers to with {@code catalog:}, as pnpm 11 does and pnpm 10's
     * removePackagesFromWorkspaceCatalog, which reads the dependency fields only, does not.
     */
    public boolean cleanupKeepsOverrideReferences() {
        return major >= 11;
    }

    @Override
    public String toString() {
        return "pnpm " + version;
    }
}
