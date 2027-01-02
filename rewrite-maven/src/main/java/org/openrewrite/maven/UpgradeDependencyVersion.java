/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.maven;

import lombok.EqualsAndHashCode;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.maven.internal.ApplicableFiles;
import org.openrewrite.maven.internal.DependencyPlan;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.trait.MavenDependency;
import org.openrewrite.maven.trait.MavenManagedDependency;
import org.openrewrite.maven.trait.MavenProperty;
import org.openrewrite.maven.tree.*;
import org.openrewrite.maven.utilities.RetainVersions;
import org.openrewrite.scheduling.RecipeRunCycle;
import org.openrewrite.semver.LatestRelease;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.xml.ChangeTagValueVisitor;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Collections.singleton;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.internal.StringUtils.matchesGlob;

/**
 * Upgrade the version of a dependency by specifying a group or group and artifact using Node Semver
 * <a href="https://github.com/npm/node-semver#advanced-range-syntax">advanced range selectors</a>, allowing
 * more precise control over version updates to patch or minor releases.
 * <P><P>
 * NOTES:
 * <li>If a version is defined as a property, this recipe will only change the property value if the property exists within the same pom.</li>
 * <li>This recipe will alter the managed version of the dependency if it exists in the pom.</li>
 * <li>The default behavior for managed dependencies is to leave them unaltered unless the "overrideManagedVersion" is set to true.</li>
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class UpgradeDependencyVersion extends ScanningRecipe<UpgradeDependencyVersion.Accumulator> {
    @EqualsAndHashCode.Exclude
    transient MavenMetadataFailures metadataFailures = new MavenMetadataFailures(this);

    private static final LatestRelease LATEST_RELEASE = new LatestRelease(null);

    @Option(displayName = "Group",
            description = "The first part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "com.fasterxml.jackson*")
    String groupId;

    @Option(displayName = "Artifact",
            description = "The second part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "jackson-module*")
    String artifactId;

    @Option(displayName = "New version",
            description = "An exact version number or node-style semver selector used to select the version number. " +
                          "You can also use `latest.release` for the latest available version and `latest.patch` if " +
                          "the current version is a valid semantic version. For more details, you can look at the documentation " +
                          "page of [version selectors](https://docs.openrewrite.org/reference/dependency-version-selectors)",
            example = "29.X")
    String newVersion;

    @Option(displayName = "Version pattern",
            description = "Allows version selection to be extended beyond the original Node Semver semantics. So for example," +
                          "Setting 'newVersion' to \"25-29\" can be paired with a metadata pattern of \"-jre\" to select Guava 29.0-jre",
            example = "-jre",
            required = false)
    @Nullable
    String versionPattern;

    @Option(displayName = "Override managed version",
            description = "This flag can be set to explicitly override a managed dependency's version. " +
                          "If the dependency has its version managed by a Bill of Materials (BOM), enabling this flag will attempt to upgrade the BOM. " +
                          "The default for this flag is `false`.",
            required = false)
    @Nullable
    Boolean overrideManagedVersion;

    @Option(displayName = "Retain versions",
            description = "Accepts a list of GAVs. For each GAV, if it is a project direct dependency, and it is removed " +
                          "from dependency management after the changes from this recipe, then it will be retained with an explicit version. " +
                          "The version can be omitted from the GAV to use the old value from dependency management",
            example = "com.jcraft:jsch",
            required = false)
    @Nullable
    List<String> retainVersions;

    @SuppressWarnings("ConstantConditions")
    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        if (newVersion != null) {
            validated = validated.and(Semver.validate(newVersion, versionPattern));
        }
        return validated.and(RetainVersions.validate("retainVersions", retainVersions));
    }

    String displayName = "Upgrade Maven dependency version";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s:%s:%s`", groupId, artifactId, newVersion);
    }

    String description = "Upgrade the version of a dependency by specifying a group and (optionally) an artifact using Node Semver " +
               "advanced range selectors, allowing more precise control over version updates to patch or minor releases.";

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator();
    }

    private DependencyPlan.SelectFrom selectPlanned() {
        return (gav, mrr, ctx) -> VersionSelector.of(newVersion, versionPattern, null).upgrade(gav, MavenPomDownloader.of(mrr, ctx),
                mrr.getPom().getRepositories(), ctx);
    }

    private DependencyPlan.Select selectPlanned(GroupArtifactVersion current, List<MavenRepository> repositories,
                                                @Nullable MavenSettings settings, Accumulator accumulator) {
        return ctx ->
                // A module of this repository has no released version to upgrade to
                accumulator.projectArtifacts.contains(current.asGroupArtifact()) ? null :
                        VersionSelector.of(newVersion, versionPattern, null).upgrade(current, MavenPomDownloader.of(settings, ctx),
                                repositories, ctx);
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator accumulator) {
        return getScanner(accumulator, true);
    }

    /**
     * @param plan False for a recipe that scans with this one but may not apply its edits.
     */
    TreeVisitor<?, ExecutionContext> getScanner(Accumulator accumulator, boolean plan) {
        MavenIsoVisitor<ExecutionContext> mavenScanner = new MavenIsoVisitor<ExecutionContext>() {
            private final VersionSelector versions = VersionSelector.of(newVersion, versionPattern, metadataFailures);
            private final MavenDependency.Matcher dependencies = new MavenDependency.Matcher().groupId(groupId).artifactId(artifactId);
            private final MavenManagedDependency.Matcher managedDependencies = new MavenManagedDependency.Matcher()
                    .groupId(groupId).artifactId(artifactId);

            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                DependencyPlan current = plan ? DependencyPlan.current(ctx) : null;
                if (current != null) {
                    current.scanned(document);
                    current.upgradesDependencies(groupId, artifactId, newVersion, selectPlanned());
                }
                ResolvedPom pom = getResolutionResult().getPom();
                accumulator.projectArtifacts.add(new GroupArtifact(pom.getGroupId(), pom.getArtifactId()));
                if (pom.getVersion() != null) {
                    accumulator.moduleVersions.put(new GroupArtifact(pom.getGroupId(), pom.getArtifactId()), pom.getVersion());
                }
                Path sourcePath = pom.getRequested().getSourcePath();
                if (sourcePath != null) {
                    Map<PomProperty, Map<Path, Set<PropertyUse>>> propertyUses = FindPropertyUses.in(document, ctx);
                    propertyUses.forEach((property, byPom) -> byPom.forEach((usingPom, uses) ->
                            accumulator.propertyUses.computeIfAbsent(property, k -> new HashMap<>())
                                    .computeIfAbsent(usingPom, k -> new LinkedHashSet<>()).addAll(uses)));
                    storeModulesUsing(sourcePath, propertyUses);
                }
                ApplicableFiles.scan(document, plan ? new DeclaresVersionsOfApplicableModules(accumulator) : null, ctx);
                storeImportedBomVersionProperty(pom, ctx);
                return super.visitDocument(document, ctx);
            }

            /**
             * Record which versions that this pom or a parent declares apply to this module.
             */
            private void storeModulesUsing(Path module, Map<PomProperty, Map<Path, Set<PropertyUse>>> propertyUses) {
                ResolvedPom pom = getResolutionResult().getPom();
                Set<GroupArtifact> resolved = new HashSet<>();
                getResolutionResult().getDependencies().values().forEach(ds -> ds.forEach(d ->
                        resolved.add(new GroupArtifact(d.getGroupId(), d.getArtifactId()))));
                Set<GroupArtifact> managedHere = new HashSet<>();
                for (ManagedDependency managed : pom.getRequested().getDependencyManagement()) {
                    GroupArtifactVersion gav = FindPropertyUses.gav(managed);
                    managedHere.add(new GroupArtifact(pom.getValue(gav.getGroupId()), pom.getValue(gav.getArtifactId())));
                }
                propertyUses.forEach((property, byPom) -> {
                    // A parent that only manages a version leaves using it to its modules
                    if (byPom.entrySet().stream().anyMatch(e -> !module.equals(e.getKey()) || e.getValue().stream()
                            .map(PropertyUse::getGroupArtifact).anyMatch(ga -> !managedHere.contains(ga) || resolved.contains(ga)))) {
                        accumulator.modulesByProperty.computeIfAbsent(property.getPomFilePath(), k -> new HashMap<>())
                                .computeIfAbsent(property.getPropertyName(), k -> new LinkedHashSet<>()).add(module);
                    }
                });
                Set<GroupArtifact> seen = new HashSet<>();
                for (ResolvedManagedDependency managed : pom.getDependencyManagement()) {
                    ManagedDependency bom = managed.getRequestedBom();
                    GroupArtifactVersion requested = FindPropertyUses.gav(bom == null ? managed.getRequested() : bom);
                    GroupArtifact ga = new GroupArtifact(pom.getValue(requested.getGroupId()), pom.getValue(requested.getArtifactId()));
                    if (!matchesGlob(ga.getGroupId(), groupId) || !matchesGlob(ga.getArtifactId(), artifactId) ||
                        bom == null && !resolved.contains(ga) || !seen.add(ga)) {
                        continue;
                    }
                    Path declaring = pomManaging(requested);
                    if (declaring != null && (bom == null || !declaring.equals(module))) {
                        accumulator.modulesByManagedDependency.computeIfAbsent(declaring, k -> new HashMap<>())
                                .computeIfAbsent(ga, k -> new LinkedHashSet<>()).add(module);
                    }
                }
            }

            private @Nullable Path pomManaging(GroupArtifactVersion requested) {
                for (MavenResolutionResult current = getResolutionResult(); current != null; current = current.getParent()) {
                    Pom pom = current.getPom().getRequested();
                    if (FindPropertyUses.declares(emptyList(), pom.getDependencyManagement(), requested)) {
                        return pom.getSourcePath();
                    }
                }
                return null;
            }

            /**
             * Record a newer BOM version against the pom that declares the version property an ancestor uses to
             * import that BOM. A parent may import a BOM at {@code ${spring-boot.version}} while each
             * application pom overrides that property.
             */
            private void storeImportedBomVersionProperty(ResolvedPom pom, ExecutionContext ctx) {
                Path sourcePath = pom.getRequested().getSourcePath();
                if (sourcePath == null) {
                    return;
                }
                Set<ResolvedGroupArtifactVersion> seenBoms = new HashSet<>();
                for (ResolvedManagedDependency dm : pom.getDependencyManagement()) {
                    ManagedDependency requestedBom = dm.getRequestedBom();
                    ResolvedGroupArtifactVersion bom = dm.getBomGav();
                    if (requestedBom == null || bom == null) {
                        continue;
                    }
                    if (!matchesGlob(bom.getGroupId(), groupId) || !matchesGlob(bom.getArtifactId(), artifactId)) {
                        continue;
                    }
                    if (!seenBoms.add(bom)) {
                        continue; // Every dependency the BOM manages repeats the same import
                    }
                    String requestedVersion = requestedBom.getVersion();
                    String propertyName = MavenProperty.propertyName(requestedVersion);
                    if (propertyName == null || !isProperty(requestedVersion)) {
                        continue;
                    }
                    Path declaringPom = pom.getRequested().getProperties().containsKey(propertyName) ?
                            sourcePath :
                            findParentPomDeclaringProperty(getResolutionResult().getParent(), propertyName);
                    if (declaringPom == null) {
                        continue;
                    }
                    String newerVersion;
                    try {
                        newerVersion = versions.upgrade(new GroupArtifactVersion(bom.getGroupId(), bom.getArtifactId(),
                                bom.getVersion()), pomDownloader(ctx),
                                        getResolutionResult().getPom().getRepositories(), ctx);
                    } catch (MavenDownloadingException ignored) {
                        // Already recorded in the MavenMetadataFailures data table. A scanner cannot
                        // mark the LST, since edits made here are discarded.
                        continue;
                    }
                    requestProperty(declaringPom, propertyName, new GroupArtifact(bom.getGroupId(), bom.getArtifactId()), bom.getVersion(), ctx);
                    if (newerVersion != null) {
                        accumulator.upgradeProperty(declaringPom, propertyName, newerVersion);
                    } else if (bom.getVersion() != null) {
                        accumulator.capProperty(declaringPom, propertyName, bom.getVersion());
                    }
                }
            }

            @Override
            public Xml.Tag visitTag(final Xml.Tag tag, final ExecutionContext ctx) {
                dependencies.get(getCursor())
                        .filter(d -> d.getDeclaredVersion() != null)
                        .map(MavenDependency::getResolvedDependency)
                        .ifPresent(d -> requestDependency(d.getGroupId(), d.getArtifactId(), d.getVersion(), ctx));
                managedDependencies.get(getCursor()).filter(m -> m.getDeclaredVersion() != null).ifPresent(m -> {
                    if (m.isImport() && m.getBomGav() != null) {
                        requestDependency(m.getBomGav().getGroupId(), m.getBomGav().getArtifactId(), m.getBomGav().getVersion(), ctx);
                    } else if (!m.isImport() && m.getResolvedManagedDependency() != null) {
                        ResolvedManagedDependency managed = m.getResolvedManagedDependency();
                        requestDependency(managed.getGroupId(), managed.getArtifactId(), managed.getVersion(), ctx);
                    }
                });
                if (isDependencyTag(groupId, artifactId)) {
                    ResolvedDependency d = findDependency(tag);
                    // A dependency that is a module in this build has no released version to upgrade to.
                    if (isExternalDependency(accumulator, d) && tag.getChild("version").isPresent()) {
                        String requestedVersion = d.getRequested().getVersion();
                        String propertyName = MavenProperty.propertyName(requestedVersion);
                        if (propertyName != null && isProperty(requestedVersion)) {
                            if (!getResolutionResult().getPom().getRequested().getProperties().containsKey(propertyName)) {
                                Path declaringPom = findParentPomDeclaringProperty(getResolutionResult().getParent(), propertyName);
                                if (declaringPom != null) {
                                    try {
                                        String newerVersion = versions.upgrade(new GroupArtifactVersion(d.getGroupId(), d.getArtifactId(), d.getVersion()), pomDownloader(ctx),
                                        getResolutionResult().getPom().getRepositories(), ctx);
                                        requestProperty(declaringPom, propertyName, new GroupArtifact(d.getGroupId(), d.getArtifactId()), d.getVersion(), ctx);
                                        if (newerVersion != null) {
                                            accumulator.upgradeProperty(declaringPom, propertyName, newerVersion);
                                        } else if (d.getVersion() != null) {
                                            accumulator.capProperty(declaringPom, propertyName, d.getVersion());
                                        }
                                    } catch (MavenDownloadingException e) {
                                        return e.warn(tag);
                                    }
                                }
                            }
                        }
                    }
                }
                return super.visitTag(tag, ctx);
            }

            private void requestDependency(String groupId, String artifactId, @Nullable String version, ExecutionContext ctx) {
                MavenResolutionResult mrr = getResolutionResult();
                DependencyPlan current = plan ? DependencyPlan.current(ctx) : null;
                if (current == null || version == null) {
                    return;
                }
                GroupArtifact ga = new GroupArtifact(groupId, artifactId);
                current.requestDependency(getCursor().firstEnclosingOrThrow(Xml.Document.class), ga, version, newVersion, retainVersions,
                        selectPlanned(new GroupArtifactVersion(groupId, artifactId, version), mrr.getPom().getRepositories(), current.settings(mrr, ctx), accumulator));
            }

            private void requestProperty(Path declaringPom, String property, GroupArtifact dependency, @Nullable String version, ExecutionContext ctx) {
                DependencyPlan current = plan ? DependencyPlan.current(ctx) : null;
                if (current != null) {
                    current.requestProperty(declaringPom, property, dependency, version, newVersion, c ->
                            accumulator.upgradedPropertyValue(new PomProperty(declaringPom, property)));
                }
            }

            /// Recursively look for a parent POM that's still part of the sources, which declares the version property,
            /// such that we can update that source file later.
            private @Nullable Path findParentPomDeclaringProperty(@Nullable MavenResolutionResult currentMavenResolutionResult, String propertyName) {
                if (currentMavenResolutionResult == null) {
                    return null; // No parent contained the property; might then be in the same source file, or an import BOM
                }
                Pom pom = currentMavenResolutionResult.getPom().getRequested();
                if (pom.getSourcePath() == null) {
                    return null; // Not a source file, so nothing to update
                }
                if (pom.getProperties().containsKey(propertyName)) {
                    return pom.getSourcePath();
                }
                return findParentPomDeclaringProperty(currentMavenResolutionResult.getParent(), propertyName);
            }
        };

        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return mavenScanner.isAcceptable(sourceFile, ctx);
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                return mavenScanner.visit(tree, ctx);
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator accumulator) {
        return new MavenIsoVisitor<ExecutionContext>() {
            private final VersionSelector versions = VersionSelector.of(newVersion, versionPattern, metadataFailures);
            private final MavenProperty.Matcher properties = new MavenProperty.Matcher().matchProfiles(false);
            private final MavenDependency.Matcher dependencies = new MavenDependency.Matcher()
                    .groupId(groupId).artifactId(artifactId).pluginDependencies().annotationProcessorPaths();
            private final MavenManagedDependency.Matcher managedDependencies = new MavenManagedDependency.Matcher()
                    .groupId(groupId).artifactId(artifactId);
            private Map<PomProperty, Map<Path, Set<PropertyUse>>> currentPropertyUses = emptyMap();
            private List<String> retained = emptyList();

            // Visitors that run after this one also ask the plan about it
            private Xml.@Nullable Document document;

            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                this.document = document;
                currentPropertyUses = FindPropertyUses.in(document, ctx);
                retained = retainedVersions(ctx);
                try {
                    retainImportedBomVersions(ctx);
                } catch (MavenDownloadingException e) {
                    document = e.warn(document);
                }
                // Check if we should attempt a BOM upgrade before processing individual dependencies
                if (Boolean.TRUE.equals(overrideManagedVersion) && accumulator.isApplicable(document.getSourcePath())) {
                    MavenResolutionResult mrr = getResolutionResult();
                    for (ResolvedDependency dep : mrr.findDependencies(groupId, artifactId, null)) {
                        ResolvedManagedDependency managedDep = getResolutionResult().getPom().getManagedDependency(dep.getGroupId(), dep.getArtifactId(), dep.getType(), dep.getClassifier());
                        // If the dependency's version is managed by a BOM, first attempt to upgrade the BOM to maintain its alignment
                        if (managedDep != null && managedDep.getBomGav() != null) {
                            try {
                                String targetVersion = findNewerVersion(dep.getGroupId(), dep.getArtifactId(), dep.getVersion(), ctx);
                                if (targetVersion != null) {
                                    Xml.Document result = attemptBomUpgrade(document, managedDep, targetVersion, ctx);
                                    if (result != document) {
                                        return result;
                                    }
                                }
                            } catch (MavenDownloadingException e) {
                                document = e.warn(document);
                            }
                        }
                    }
                }
                return super.visitDocument(document, ctx);
            }

            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                Xml.Tag t = super.visitTag(tag, ctx);
                try {
                    Optional<MavenProperty> property = properties.get(getCursor());
                    if (property.isPresent()) {
                        Path pomSourcePath = getResolutionResult().getPom().getRequested().getSourcePath();
                        if (pomSourcePath != null) {
                            PomProperty pomProperty = new PomProperty(pomSourcePath, property.get().getName());
                            String propertyValue = accumulator.upgradedPropertyValue(pomProperty);
                            DependencyPlan plan = DependencyPlan.current(ctx);
                            String later = propertyValue == null || plan == null ? null :
                                    plan.laterPropertyVersion(pomSourcePath, pomProperty.getPropertyName(), ctx);
                            if (later != null && isPublishedForEveryUse(pomProperty, currentPropertyUses(pomProperty), later, ctx)) {
                                propertyValue = null;
                            }
                            if (!accumulator.mayChangeProperty(pomProperty, pomSourcePath, ctx)) {
                                propertyValue = null;
                            }
                            if (propertyValue != null && isPublishedForEveryUse(pomProperty, currentPropertyUses(pomProperty), propertyValue, ctx)) {
                                String currentValue = property.get().getResolvedValue();
                                // A module scanned against a stale parent model may record a version older than
                                // what an earlier recipe in the same run already set.
                                if (currentValue == null || isProperty(currentValue) ||
                                    LATEST_RELEASE.compare(null, currentValue, propertyValue) < 0) {
                                    t = property.get().withValue(propertyValue).getTree();
                                    maybeUpdateModel();
                                }
                            }
                        }
                    } else {
                        Cursor cursor = new Cursor(getCursor().getParentOrThrow(), t);
                        boolean applicable = accumulator.isApplicable(getCursor().firstEnclosingOrThrow(Xml.Document.class).getSourcePath());
                        Optional<MavenDependency> dependency = applicable ? dependencies.get(cursor) : Optional.empty();
                        if (dependency.isPresent()) {
                            t = upgradeDependency(ctx, dependency.get());
                        } else {
                            Optional<MavenManagedDependency> managed = managedDependencies.get(cursor)
                                    .filter(m -> applicable || isManagedForApplicableModules(m, ctx));
                            if (managed.isPresent() && managed.get().isImport()) {
                                doAfterVisit(new UpgradeDependencyManagementImportVisitor(managed.get().getBomGav()));
                            } else if (managed.isPresent()) {
                                t = upgradeManagedDependency(ctx, managed.get());
                            }
                        }
                    }
                } catch (MavenDownloadingException e) {
                    return e.warn(t);
                }

                if (t != tag && isProjectTag()) {
                    maybeUpdateModel();
                    doAfterVisit(new RemoveRedundantDependencyVersions(groupId, artifactId, null, null).getVisitor());
                }

                return t;
            }

            private boolean isManagedForApplicableModules(MavenManagedDependency managed, ExecutionContext ctx) {
                GroupArtifact ga = managed.isImport() ?
                        managed.getBomGav() == null ? null : managed.getBomGav().asGroupArtifact() :
                        managed.getResolvedManagedDependency() == null ? null :
                                managed.getResolvedManagedDependency().getGav().asGroupArtifact();
                return ga != null && ApplicableFiles.isAll(accumulator.modulesByManagedDependency
                        .getOrDefault(getCursor().firstEnclosingOrThrow(Xml.Document.class).getSourcePath(), emptyMap())
                        .getOrDefault(ga, emptySet()), ctx);
            }

            @RequiredArgsConstructor
            class UpgradeDependencyManagementImportVisitor extends MavenIsoVisitor<ExecutionContext> {
                private final @Nullable ResolvedGroupArtifactVersion bomBeforeUpgrade;

                @Override
                public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                    Xml.Tag t = super.visitTag(tag, ctx);
                    try {
                        Optional<MavenManagedDependency> imported = managedDependencies
                                .get(new Cursor(getCursor().getParentOrThrow(), t))
                                .filter(MavenManagedDependency::isImport);
                        if (imported.isPresent()) {
                            TreeVisitor<Xml, ExecutionContext> upgradeImport = upgradeImport(ctx, imported.get(), getResolutionResult());
                            if (upgradeImport != null) {
                                ResolvedGroupArtifactVersion bom = requireNonNull(imported.get().getBomGav());
                                doAfterVisit(RemoveRedundantDependencyVersions.versionsManagedByBom(bom.getGroupId(), bom.getArtifactId(), retained.isEmpty() ? null : retained));
                                doAfterVisit(upgradeImport);
                                maybeUpdateModel();
                                doAfterVisit(RemoveRedundantDependencyVersions.versionsManagedByBom(bom.getGroupId(), bom.getArtifactId(), null));
                            } else if (isUpgraded(imported.get().getBomGav())) {
                                // The edit to the BOM's version property has already refreshed this visitor's model
                                doAfterVisit(RemoveRedundantDependencyVersions.versionsManagedByBom(bomBeforeUpgrade.getGroupId(), bomBeforeUpgrade.getArtifactId(), null));
                            }
                        }
                    } catch (MavenDownloadingException e) {
                        return e.warn(t);
                    }
                    return t;
                }

                private boolean isUpgraded(@Nullable ResolvedGroupArtifactVersion bom) {
                    return bom != null && bomBeforeUpgrade != null &&
                           bom.getGroupId().equals(bomBeforeUpgrade.getGroupId()) &&
                           bom.getArtifactId().equals(bomBeforeUpgrade.getArtifactId()) &&
                           !bom.getVersion().equals(bomBeforeUpgrade.getVersion());
                }
            }

            /**
             * What to keep managing when an imported BOM no longer does, for this recipe and those it superseded.
             */
            private List<String> retainedVersions(ExecutionContext ctx) {
                Set<String> all = new LinkedHashSet<>(retainVersions == null ? emptyList() : retainVersions);
                ResolvedPom pom = getResolutionResult().getPom();
                Path sourcePath = pom.getRequested().getSourcePath();
                DependencyPlan plan = DependencyPlan.current(ctx);
                if (plan != null && sourcePath != null) {
                    for (ManagedDependency managed : pom.getRequested().getDependencyManagement()) {
                        String bomGroup = managed instanceof ManagedDependency.Imported ? pom.getValue(managed.getGroupId()) : null;
                        String bomArtifact = pom.getValue(managed.getArtifactId());
                        if (bomGroup != null && bomArtifact != null && matchesGlob(bomGroup, groupId) && matchesGlob(bomArtifact, artifactId)) {
                            all.addAll(plan.retainVersions(sourcePath, new GroupArtifact(bomGroup, bomArtifact), ctx));
                        }
                    }
                }
                return new ArrayList<>(all);
            }

            private void retainImportedBomVersions(ExecutionContext ctx) throws MavenDownloadingException {
                if (retained.isEmpty()) {
                    return;
                }
                MavenResolutionResult mrr = getResolutionResult();
                ResolvedPom pom = mrr.getPom();
                Set<GroupArtifact> upgradedBoms = new HashSet<>();
                List<ResolvedManagedDependency> forModules = new ArrayList<>();
                MavenDownloadingException failure = null;
                for (ManagedDependency requested : pom.getRequested().getDependencyManagement()) {
                    if (!(requested instanceof ManagedDependency.Imported)) {
                        continue;
                    }
                    ManagedDependency.Imported imported = (ManagedDependency.Imported) requested;
                    String bomGroup = pom.getValue(imported.getGav().getGroupId());
                    String bomArtifact = pom.getValue(imported.getGav().getArtifactId());
                    if (!matchesGlob(bomGroup, groupId) || !matchesGlob(bomArtifact, artifactId)) {
                        continue;
                    }
                    for (ResolvedManagedDependency managed : pom.getDependencyManagement()) {
                        ResolvedGroupArtifactVersion oldBom = managed.getBomGav();
                        if (oldBom == null || !Objects.equals(bomGroup, oldBom.getGroupId()) ||
                            !Objects.equals(bomArtifact, oldBom.getArtifactId())) {
                            continue;
                        }
                        // One BOM failing to download must not stop the others' versions being retained.
                        try {
                            String newerVersion = findNewerVersion(bomGroup, bomArtifact, oldBom.getVersion(), ctx);
                            if (newerVersion != null) {
                                upgradedBoms.add(new GroupArtifact(bomGroup, bomArtifact));
                                if (!mrr.getModules().isEmpty()) {
                                    MavenPomDownloader downloader = new MavenPomDownloader(mrr.getProjectPoms(), ctx,
                                            MavenExecutionContextView.view(ctx).effectiveSettings(mrr), mrr.getActiveProfiles());
                                    ResolvedPom newBom = downloader.download(new GroupArtifactVersion(bomGroup, bomArtifact, newerVersion),
                                                    null, pom, pom.getRepositories())
                                            .resolve(emptyList(), downloader, ctx);
                                    forModules.addAll(RetainVersions.planForModules(mrr, oldBom, newBom, retained));
                                }
                            }
                        } catch (MavenDownloadingException e) {
                            failure = e;
                        }
                        break;
                    }
                }
                if (!upgradedBoms.isEmpty()) {
                    // Plan against the old model before a version property's after-visitor can replace it.
                    RetainVersions.plan(this, retained, forModules, upgradedBoms, ctx).forEach(this::doAfterVisit);
                }
                if (failure != null) {
                    throw failure;
                }
            }

            /**
             * Check if a dependency is managed by a local parent POM (in the same repository).
             * This helps avoid adding unnecessary explicit versions in child POMs when the version
             * is already managed by a parent POM in the same multi-module project.
             */
            private boolean isManagedByLocalParent(String groupId, String artifactId) {
                MavenResolutionResult current = getResolutionResult().getParent();
                while (current != null) {
                    ResolvedPom parentPom = current.getPom();
                    if (accumulator.projectArtifacts.contains(new GroupArtifact(parentPom.getGroupId(), parentPom.getArtifactId()))) {
                        for (ResolvedManagedDependency md : parentPom.getDependencyManagement()) {
                            if (groupId.equals(md.getGroupId()) && artifactId.equals(md.getArtifactId())) {
                                return true;
                            }
                        }
                    }
                    current = current.getParent();
                }
                return false;
            }

            /**
             * Check if a local parent POM (in the same repository) also declares a dependency
             * on the same groupId:artifactId without an explicit version. If so, the parent
             * will also go through the managed-dependency property path and handle the property
             * change — the child can skip it.
             */
            private boolean isDeclaredByLocalParent(String groupId, String artifactId) {
                MavenResolutionResult current = getResolutionResult().getParent();
                while (current != null) {
                    ResolvedPom parentPom = current.getPom();
                    if (!accumulator.projectArtifacts.contains(new GroupArtifact(parentPom.getGroupId(), parentPom.getArtifactId()))) {
                        break; // Reached a non-local (remote) parent
                    }
                    for (Dependency dep : parentPom.getRequested().getDependencies()) {
                        if (groupId.equals(dep.getGroupId()) && artifactId.equals(dep.getArtifactId())
                                && dep.getVersion() == null) {
                            return true;
                        }
                    }
                    current = current.getParent();
                }
                return false;
            }

            /**
             * Check if a local parent POM (in the same repository) declares the property that holds the
             * managed version. The parent's own pass changes it there, so adding an override to the child
             * leaves two places to maintain and pins the child if the parent later moves.
             */
            private boolean isPropertyDeclaredByLocalParent(String propertyKey) {
                MavenResolutionResult current = getResolutionResult().getParent();
                while (current != null) {
                    ResolvedPom parentPom = current.getPom();
                    if (!accumulator.projectArtifacts.contains(new GroupArtifact(parentPom.getGroupId(), parentPom.getArtifactId()))) {
                        break; // Reached a non-local (remote) parent
                    }
                    if (parentPom.getRequested().getProperties().containsKey(propertyKey)) {
                        return true;
                    }
                    current = current.getParent();
                }
                return false;
            }

            private Xml.Tag upgradeDependency(ExecutionContext ctx, MavenDependency dependency) throws MavenDownloadingException {
                if (dependency.isPluginDependency() || dependency.isAnnotationProcessorPath()) {
                    return upgradeDeclaredVersion(ctx, dependency);
                }
                Xml.Tag t = dependency.getTree();
                ResolvedDependency d = dependency.getResolvedDependency();
                if (!dependency.isResolved() || !isExternalDependency(accumulator, d)) {
                    return t;
                }
                // Decided before looking up versions, which takes a request to every repository
                if (dependency.getDeclaredVersion() == null && !Boolean.TRUE.equals(overrideManagedVersion)) {
                    return t;
                }
                String newerVersion = findNewerVersion(d.getGroupId(), d.getArtifactId(), d.getVersion(),
                        dependency.getDeclaredVersion() != null, getResolutionResult(), ctx);
                if (newerVersion == null) {
                    return t;
                } else if (dependency.getDeclaredVersion() != null) {
                    return changeDeclaredVersion(dependency, newerVersion, ctx);
                }

                ResolvedManagedDependency dm = findManagedDependency(t);
                // if a managed dependency is expressed as a property, change the property value
                // do this only when a requested bom is absent, otherwise changing property has no effect
                if (dm != null && isProperty(dm.getRequested().getVersion()) && dm.getRequestedBom() == null) {
                    String propertyKey = MavenProperty.propertyName(dm.getRequested().getVersion());
                    newerVersion = sharedVersion(dm.getRequested().getVersion(), newerVersion, ctx);
                    if (newerVersion.equals(d.getVersion())) {
                        return t;
                    }
                    if (mustLeaveProperty(dm.getRequested().getVersion(), newerVersion, ctx)) {
                        // The managed entry gets the version when it is in this repository
                        return isManagedEntryInRepository(d.getGroupId(), d.getArtifactId()) ? t :
                                dependency.withDeclaredVersion(newerVersion).getTree();
                    }
                    // if a local parent declares this dependency or owns the property itself, it will
                    // handle the property change, and an override here would only shadow it
                    if (propertyKey != null && !isDeclaredByLocalParent(d.getGroupId(), d.getArtifactId()) &&
                        !isPropertyDeclaredByLocalParent(propertyKey)) {
                        doAfterVisit(new ChangePropertyValue(propertyKey,
                                newerVersion, overrideManagedVersion, false).getVisitor());
                    }
                    return t;
                } else if (dm != null && dm.getBomGav() == null && isManagedByLocalParent(d.getGroupId(), d.getArtifactId())) {
                    // the version is managed directly (not from a BOM) by a local parent POM in the same
                    // repository, so don't add an explicit version
                    return t;
                }
                return dependency.withDeclaredVersion(newerVersion).getTree();
            }

            /**
             * A plugin dependency or annotation processor path has no resolved version, so it upgrades from the
             * version it declares.
             */
            private Xml.Tag upgradeDeclaredVersion(ExecutionContext ctx, MavenDependency dependency) throws MavenDownloadingException {
                Xml.Tag t = dependency.getTree();
                if (dependency.getDeclaredGroupId() == null || dependency.getDeclaredArtifactId() == null ||
                    dependency.getDeclaredVersion() == null) {
                    return t;
                }
                String newerVersion = findNewerVersion(dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion(), ctx);
                return newerVersion == null ? t : changeDeclaredVersion(dependency, newerVersion, ctx);
            }

            private Xml.Tag changeDeclaredVersion(MavenDependency dependency, String newerVersion, ExecutionContext ctx) throws MavenDownloadingException {
                String declared = dependency.getTree().getChildValue("version").orElse(null);
                newerVersion = sharedVersion(declared, newerVersion, ctx);
                if (newerVersion.equals(dependency.getVersion())) {
                    return dependency.getTree();
                }
                return mustLeaveProperty(declared, newerVersion, ctx) ? dependency.withDeclaredVersion(newerVersion).getTree() :
                        changeChildTagValue(dependency.getTree(), "version", newerVersion, overrideManagedVersion, ctx);
            }

            /**
             * The version to change to. When the newest of each dependency using this pom's property differs, that is the
             * newest they all have, which can be the one they have now. A parent's property is settled while scanning.
             */
            private String sharedVersion(@Nullable String requestedVersion, String newerVersion, ExecutionContext ctx) throws MavenDownloadingException {
                String propertyName = MavenProperty.propertyName(requestedVersion);
                PomProperty property = propertyName == null || !("${" + propertyName + "}").equals(requestedVersion) ||
                                       isImplicitlyDefinedVersionProperty(requestedVersion) ? null :
                        declaredProperty(getResolutionResult(), propertyName);
                if (property == null || accumulator.upgradedPropertyValue(property) != null ||
                    !property.getPomFilePath().equals(getResolutionResult().getPom().getRequested().getSourcePath())) {
                    return newerVersion;
                }
                String currentVersion = getResolutionResult().getPom().getValue(requestedVersion);
                Map<GroupArtifact, List<MavenRepository>> sharing = new LinkedHashMap<>();
                for (PropertyUse use : currentPropertyUses(property)) {
                    GroupArtifact ga = use.getGroupArtifact();
                    if (!requestedVersion.equals(use.getVersion()) || accumulator.projectArtifacts.contains(ga) ||
                        !matchesGlob(ga.getGroupId(), groupId) || !matchesGlob(ga.getArtifactId(), artifactId)) {
                        return newerVersion;
                    }
                    sharing.put(ga, getResolutionResult().getPom().getRepositories());
                }
                if (currentVersion == null || sharing.size() < 2) {
                    return newerVersion;
                }
                String together = versions.upgradeTogether(sharing, currentVersion, pomDownloader(ctx), ctx);
                return together == null ? newerVersion : together;
            }

            /**
             * Whether the upgraded dependency has to stop using its version property, since another dependency using
             * the property isn't published at the new version.
             */
            private boolean mustLeaveProperty(@Nullable String requestedVersion, String newerVersion, ExecutionContext ctx) {
                String propertyName = MavenProperty.propertyName(requestedVersion);
                PomProperty property = propertyName == null || isImplicitlyDefinedVersionProperty(requestedVersion) ? null :
                        declaredProperty(getResolutionResult(), propertyName);
                if (property == null) {
                    return false;
                }
                if (!accumulator.mayChangeProperty(property, getResolutionResult().getPom().getRequested().getSourcePath(), ctx)) {
                    return true;
                }
                // A property of a parent gets one value for all the modules
                String agreed = accumulator.upgradedPropertyValue(property);
                String value = agreed == null ? newerVersion : agreed;
                boolean publishedForCurrentUses = isPublishedForEveryUse(property, currentPropertyUses(property), value, ctx);
                if (property.getPomFilePath().equals(getResolutionResult().getPom().getRequested().getSourcePath())) {
                    return !publishedForCurrentUses;
                }
                // One of a parent's is decided by the uses as scanned, so that all the modules agree
                Set<PropertyUse> scanned = new LinkedHashSet<>();
                accumulator.propertyUses.getOrDefault(property, emptyMap()).values().forEach(scanned::addAll);
                return !isPublishedForEveryUse(property, scanned, value, ctx) &&
                       // Where only uses that this pom no longer has are in the way, the next scan lets the parent change
                       // it. That scan records no value for a plugin dependency or an annotation processor path.
                       !(agreed != null && publishedForCurrentUses && isAnotherCycleDue(ctx));
            }

            private boolean isAnotherCycleDue(ExecutionContext ctx) {
                RecipeRunCycle<?> cycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
                return cycle != null && cycle.isCausesAnotherCycle();
            }

            private boolean isPublishedForEveryUse(PomProperty property, Set<PropertyUse> uses, String value, ExecutionContext ctx) {
                for (PropertyUse use : uses) {
                    String version = use.withPropertyValue(property.getPropertyName(), value);
                    String moduleVersion = accumulator.moduleVersions.get(use.getGroupArtifact());
                    if (moduleVersion != null ? !moduleVersion.equals(version) : !isPublished(use.getGroupArtifact(), version, ctx)) {
                        return false;
                    }
                }
                return true;
            }

            /**
             * An earlier recipe may have replaced a dependency since the scan, so this pom's own dependencies are read
             * again. Those of other poms are as scanned.
             */
            private Set<PropertyUse> currentPropertyUses(PomProperty property) {
                Path thisPom = getResolutionResult().getPom().getRequested().getSourcePath();
                Set<PropertyUse> uses = new LinkedHashSet<>(
                        currentPropertyUses.getOrDefault(property, emptyMap()).getOrDefault(thisPom, emptySet()));
                accumulator.propertyUses.getOrDefault(property, emptyMap()).forEach((pom, used) -> {
                    if (!pom.equals(thisPom)) {
                        uses.addAll(used);
                    }
                });
                return uses;
            }

            private boolean isPublished(GroupArtifact ga, String version, ExecutionContext ctx) {
                GroupArtifactVersion gav = new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), version);
                // Asked once, so that poms with different repositories agree on whether a property can change
                Boolean published = accumulator.published.get(gav);
                if (published == null) {
                    published = VersionSelector.isPublished(gav, pomDownloader(ctx), getResolutionResult().getPom().getRepositories());
                    Boolean first = accumulator.published.putIfAbsent(gav, published);
                    published = first == null ? published : first;
                }
                return published;
            }

            private boolean isManagedEntryInRepository(String groupId, String artifactId) {
                for (MavenResolutionResult current = getResolutionResult(); current != null; current = current.getParent()) {
                    ResolvedPom pom = current.getPom();
                    for (ManagedDependency managed : pom.getRequested().getDependencyManagement()) {
                        if (managed instanceof ManagedDependency.Defined && groupId.equals(pom.getValue(managed.getGroupId())) &&
                            artifactId.equals(pom.getValue(managed.getArtifactId()))) {
                            return true;
                        }
                    }
                }
                return false;
            }

            private Xml.Tag upgradeManagedDependency(ExecutionContext ctx, MavenManagedDependency managed) throws MavenDownloadingException {
                Xml.Tag t = managed.getTree();
                ResolvedManagedDependency managedDependency = managed.getResolvedManagedDependency();
                if (managedDependency == null) {
                    return t;
                }
                String groupId = managedDependency.getGroupId();
                String artifactId = managedDependency.getArtifactId();
                String version = managedDependency.getVersion();
                if (version != null &&
                    !accumulator.projectArtifacts.contains(new GroupArtifact(groupId, artifactId)) &&
                    matchesGlob(groupId, UpgradeDependencyVersion.this.groupId) &&
                    matchesGlob(artifactId, UpgradeDependencyVersion.this.artifactId)) {
                    String newerVersion = findNewerVersion(groupId, artifactId, version, ctx);
                    String requestedVersion = managedDependency.getRequested().getVersion();
                    if (newerVersion == null) {
                        return t;
                    } else if (isProperty(requestedVersion)) {
                        String propertyName = MavenProperty.propertyName(requestedVersion);
                        newerVersion = sharedVersion(requestedVersion, newerVersion, ctx);
                        if (newerVersion.equals(version)) {
                            return t;
                        }
                        if (mustLeaveProperty(requestedVersion, newerVersion, ctx)) {
                            return managed.withDeclaredVersion(newerVersion).getTree();
                        } else if (propertyName != null) {
                            doAfterVisit(new ChangePropertyValue(propertyName, newerVersion, overrideManagedVersion, false).getVisitor());
                        }
                    } else if (managed.getDeclaredVersion() != null) {
                        return managed.withDeclaredVersion(newerVersion).getTree();
                    }
                }
                return t;
            }

            private @Nullable TreeVisitor<Xml, ExecutionContext> upgradeImport(ExecutionContext ctx, MavenManagedDependency imported,
                                                                               MavenResolutionResult mrr) throws MavenDownloadingException {
                ResolvedGroupArtifactVersion bom = imported.getBomGav();
                if (bom == null || accumulator.projectArtifacts.contains(new GroupArtifact(bom.getGroupId(), bom.getArtifactId()))) {
                    return null;
                }
                return upgradeVersion(ctx, mrr, imported.getTree(), imported.getDeclaredVersion(), bom.getGroupId(), bom.getArtifactId(), bom.getVersion());
            }

            private @Nullable TreeVisitor<Xml, ExecutionContext> upgradeVersion(ExecutionContext ctx, MavenResolutionResult mrr, Xml.Tag tag, @Nullable String requestedVersion, String groupId, String artifactId, String version2) throws MavenDownloadingException {
                String newerVersion = findNewerVersion(groupId, artifactId, version2, true, mrr, ctx);
                if (newerVersion == null) {
                    return null;
                } else if (isProperty(requestedVersion) && !mustLeaveProperty(requestedVersion, newerVersion, ctx)) {
                    String propertyName = MavenProperty.propertyName(requestedVersion);
                    //noinspection unchecked
                    return propertyName == null ? null : (TreeVisitor<Xml, ExecutionContext>)
                            new ChangePropertyValue(propertyName, newerVersion, overrideManagedVersion, false).getVisitor();
                } else {
                    Xml.Tag childVersionTag = tag.getChild("version").orElse(null);
                    if (childVersionTag != null) {
                        return new ChangeTagValueVisitor<>(childVersionTag, newerVersion);
                    }
                }
                return null;
            }

            private @Nullable String findNewerVersion(String groupId, String artifactId, String version, ExecutionContext ctx)
                    throws MavenDownloadingException {
                return findNewerVersion(groupId, artifactId, version, true, getResolutionResult(), ctx);
            }

            /**
             * @return Null when there is nothing newer, or when a later recipe writes a later version.
             */
            private @Nullable String findNewerVersion(String groupId, String artifactId, String version, boolean declared,
                                                      MavenResolutionResult mrr, ExecutionContext ctx) throws MavenDownloadingException {
                DependencyPlan.Select own = c -> versions.upgrade(new GroupArtifactVersion(groupId, artifactId, version),
                        MavenPomDownloader.of(mrr, ctx), mrr.getPom().getRepositories(), ctx);
                DependencyPlan plan = DependencyPlan.current(ctx);
                boolean later = plan != null && document != null && plan.laterDependencyVersion(document,
                        new GroupArtifactVersion(groupId, artifactId, declared ? version : null), mrr, own, ctx) != null;
                return later ? null : own.select(ctx);
            }

            private Xml.Document attemptBomUpgrade(Xml.Document document, ResolvedManagedDependency managedDep,
                                                   String targetVersion, ExecutionContext ctx) throws MavenDownloadingException {
                ResolvedGroupArtifactVersion bomGav = managedDep.getBomGav();
                if (bomGav == null) {
                    return document;
                }

                String newerBomVersion = findNewerBomVersionWithDependency(
                        bomGav.getGroupId(),
                        bomGav.getArtifactId(),
                        bomGav.getVersion(),
                        managedDep.getGroupId(),
                        managedDep.getArtifactId(),
                        targetVersion,
                        ctx
                );

                if (newerBomVersion == null) {
                    return document;
                }

                return (Xml.Document) new UpgradeDependencyVersion(bomGav.getGroupId(), bomGav.getArtifactId(), newerBomVersion, null, true, retainVersions)
                        .getVisitor(accumulator)
                        .visitNonNull(document, ctx, getCursor().getParentTreeCursor());
            }

            /**
             * Finds a newer version of a BOM that manages a specific dependency at a target version.
             */
            private @Nullable String findNewerBomVersionWithDependency(
                    String bomGroupId,
                    String bomArtifactId,
                    String currentBomVersion,
                    String dependencyGroupId,
                    String dependencyArtifactId,
                    String targetDependencyVersion,
                    ExecutionContext ctx) throws MavenDownloadingException {

                List<String> bomVersions = getAvailableBomVersions(bomGroupId, bomArtifactId, currentBomVersion, ctx);

                for (String bomVersion : bomVersions) {
                    String managedVersion;
                    try {
                        managedVersion = getDependencyVersionFromBom(
                                bomGroupId, bomArtifactId, bomVersion,
                                dependencyGroupId, dependencyArtifactId, ctx
                        );
                    } catch (MavenDownloadingException e) {
                        if (e.isRefused()) {
                            // The metadata can list a version that the repository won't serve
                            continue;
                        }
                        throw e;
                    }

                    if (targetDependencyVersion.equals(managedVersion)) {
                        return bomVersion;
                    }
                }

                return null;
            }

            private List<String> getAvailableBomVersions(String groupId, String artifactId, String currentVersion, ExecutionContext ctx)
                    throws MavenDownloadingException {
                MavenPomDownloader downloader = pomDownloader(ctx);

                MavenMetadata metadata = downloader.downloadMetadata(
                        new GroupArtifact(groupId, artifactId), null,
                        getResolutionResult().getPom().getRepositories()
                );

                VersionComparator bomVersionComparator = new LatestRelease(null);
                return metadata.getVersioning().getVersions().stream()
                        .filter(version -> bomVersionComparator.isValid(currentVersion, version))
                        .filter(version -> bomVersionComparator.compare(null, currentVersion, version) < 0)
                        .sorted(bomVersionComparator)
                        .collect(toList());
            }

            private @Nullable String getDependencyVersionFromBom(
                    String bomGroupId,
                    String bomArtifactId,
                    String bomVersion,
                    String dependencyGroupId,
                    String dependencyArtifactId,
                    ExecutionContext ctx) throws MavenDownloadingException {
                MavenExecutionContextView mctx = MavenExecutionContextView.view(ctx);
                MavenPomDownloader downloader = pomDownloader(ctx);

                Pom bom = downloader.download(
                        new GroupArtifactVersion(bomGroupId, bomArtifactId, bomVersion),
                        null, null, getResolutionResult().getPom().getRepositories()
                );
                ResolvedPom resolvedBom = bom.resolve(mctx.getActiveProfiles(), downloader, mctx);
                for (ResolvedManagedDependency md : resolvedBom.getDependencyManagement()) {
                    if (dependencyGroupId.equals(md.getGroupId()) &&
                        dependencyArtifactId.equals(md.getArtifactId())) {
                        return md.getVersion();
                    }
                }

                return null;
            }
        };
    }

    /**
     * Used to skip GAV coordinates which represent a dependency produced within the repository the recipe is running on
     */
    private static boolean isExternalDependency(Accumulator accumulator, @Nullable ResolvedDependency d) {
        return d != null && !accumulator.projectArtifacts.contains(new GroupArtifact(d.getGroupId(), d.getArtifactId()));
    }

    /**
     * The property as declared by the pom or its nearest parent in the repository. One that neither declares would be
     * added to the pom itself.
     */
    private static @Nullable PomProperty declaredProperty(MavenResolutionResult mrr, String propertyName) {
        for (MavenResolutionResult current = mrr; current != null; current = current.getParent()) {
            Pom pom = current.getPom().getRequested();
            if (pom.getSourcePath() != null && pom.getProperties().containsKey(propertyName)) {
                return new PomProperty(pom.getSourcePath(), propertyName);
            }
        }
        Path sourcePath = mrr.getPom().getRequested().getSourcePath();
        return sourcePath == null ? null : new PomProperty(sourcePath, propertyName);
    }

    /**
     * Finds parents that the recipe's preconditions don't apply to, with a version that only modules they do apply to use.
     */
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    private static class DeclaresVersionsOfApplicableModules extends TreeVisitor<Tree, ExecutionContext> {
        private final Accumulator accumulator;

        @Override
        public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
            return accumulator.modulesByProperty.containsKey(sourceFile.getSourcePath()) ||
                   accumulator.modulesByManagedDependency.containsKey(sourceFile.getSourcePath());
        }

        @Override
        public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
            if (!(tree instanceof SourceFile)) {
                return tree;
            }
            Path pom = ((SourceFile) tree).getSourcePath();
            accumulator.notApplicable.add(pom);
            return accumulator.modulesByProperty.getOrDefault(pom, emptyMap()).entrySet().stream().anyMatch(property ->
                           accumulator.upgradedPropertyValue(new PomProperty(pom, property.getKey())) != null &&
                           ApplicableFiles.isAll(property.getValue(), ctx)) ||
                   accumulator.modulesByManagedDependency.getOrDefault(pom, emptyMap()).values().stream()
                           .anyMatch(modules -> ApplicableFiles.isAll(modules, ctx)) ? SearchResult.found(tree) : tree;
        }
    }

    /**
     * The dependencies of a pom, and of its parents, by the property that sets their version and the pom that declares them.
     */
    private static class FindPropertyUses extends MavenIsoVisitor<ExecutionContext> {
        private final Map<PomProperty, Map<Path, Set<PropertyUse>>> uses = new HashMap<>();

        static Map<PomProperty, Map<Path, Set<PropertyUse>>> in(Xml.Document document, ExecutionContext ctx) {
            FindPropertyUses find = new FindPropertyUses();
            find.visit(document, ctx);
            return find.uses;
        }

        @Override
        public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
            recordInheritedPropertyUses(getResolutionResult().getPom());
            return super.visitDocument(document, ctx);
        }

        @Override
        public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
            if ("dependency".equals(tag.getName()) || isAnnotationProcessorPathTag("*", "*")) {
                recordPropertyUse(tag.getChildValue("groupId").orElse(null), tag.getChildValue("artifactId").orElse(null),
                        tag.getChildValue("version").orElse(null), false);
            }
            return super.visitTag(tag, ctx);
        }

        /**
         * A property this pom declares also sets the version of dependencies that its parents declare with it.
         */
        private void recordInheritedPropertyUses(ResolvedPom pom) {
            for (Dependency dependency : pom.getRequestedDependencies()) {
                recordPropertyUse(dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion(), true);
            }
            Set<GroupArtifact> used = new HashSet<>();
            for (List<ResolvedDependency> dependencies : getResolutionResult().getDependencies().values()) {
                for (ResolvedDependency dependency : dependencies) {
                    used.add(new GroupArtifact(dependency.getGroupId(), dependency.getArtifactId()));
                }
            }
            Set<GroupArtifactVersion> boms = new HashSet<>();
            for (ResolvedManagedDependency managed : pom.getDependencyManagement()) {
                ManagedDependency bom = managed.getRequestedBom();
                if (bom != null) {
                    GroupArtifactVersion gav = new GroupArtifactVersion(bom.getGroupId(), bom.getArtifactId(), bom.getVersion());
                    if (boms.add(gav)) {
                        recordPropertyUse(gav.getGroupId(), gav.getArtifactId(), gav.getVersion(), true);
                    }
                } else if (used.contains(new GroupArtifact(managed.getGroupId(), managed.getArtifactId()))) {
                    ManagedDependency requested = managed.getRequested();
                    recordPropertyUse(requested.getGroupId(), requested.getArtifactId(), requested.getVersion(), true);
                }
            }
        }

        private void recordPropertyUse(@Nullable String groupId, @Nullable String artifactId, @Nullable String version,
                                       boolean fromModel) {
            String propertyName = PropertyUse.propertyName(version);
            ResolvedPom pom = getResolutionResult().getPom();
            String group = pom.getValue(groupId);
            String artifact = pom.getValue(artifactId);
            PomProperty property = propertyName == null ? null : declaredProperty(getResolutionResult(), propertyName);
            if (property == null || group == null || artifact == null) {
                return;
            }
            Path thisPom = pom.getRequested().getSourcePath();
            Path usingPom = thisPom;
            if (fromModel) {
                Path declaringPom = declaringPom(new GroupArtifactVersion(groupId, artifactId, version), property);
                if (declaringPom != null) {
                    if (declaringPom.equals(thisPom)) {
                        // Its tag is read instead, since a recipe can change that without updating the model
                        return;
                    }
                    usingPom = declaringPom;
                }
            }
            uses.computeIfAbsent(property, k -> new HashMap<>()).computeIfAbsent(usingPom, k -> new LinkedHashSet<>())
                    .add(new PropertyUse(new GroupArtifact(group, artifact), requireNonNull(version)));
        }

        /**
         * The pom that declares the dependency, or {@code null} for one declared above the pom that declares the
         * property. That one uses the property only as overridden here, which its own pom doesn't show.
         */
        private @Nullable Path declaringPom(GroupArtifactVersion requested, PomProperty property) {
            for (MavenResolutionResult current = getResolutionResult(); current != null; current = current.getParent()) {
                Pom pom = current.getPom().getRequested();
                if (declares(pom.getDependencies(), pom.getDependencyManagement(), requested)) {
                    return pom.getSourcePath();
                }
                for (Profile profile : pom.getProfiles()) {
                    if (declares(profile.getDependencies(), profile.getDependencyManagement(), requested)) {
                        return pom.getSourcePath();
                    }
                }
                if (property.getPomFilePath().equals(pom.getSourcePath())) {
                    return null;
                }
            }
            return null;
        }

        private static boolean declares(List<Dependency> dependencies, List<ManagedDependency> managed, GroupArtifactVersion requested) {
            return dependencies.stream().anyMatch(d -> requested.equals(d.getGav())) ||
                   managed.stream().anyMatch(m -> requested.equals(gav(m)));
        }

        private static GroupArtifactVersion gav(ManagedDependency managed) {
            // getGroupId() throws for an entry without a groupId, which Maven tolerates in an inactive profile
            return managed instanceof ManagedDependency.Defined ? ((ManagedDependency.Defined) managed).getGav() :
                    ((ManagedDependency.Imported) managed).getGav();
        }
    }

    /**
     * A dependency whose version is a property, possibly with text around it like {@code ${guava.version}-jre}.
     */
    @Value
    static class PropertyUse {
        private static final Pattern ONE_PROPERTY = Pattern.compile("[^$]*\\$\\{([^}]+)}[^$]*");

        GroupArtifact groupArtifact;
        String version;

        static @Nullable String propertyName(@Nullable String version) {
            java.util.regex.Matcher matcher = version == null ? null : ONE_PROPERTY.matcher(version);
            return matcher != null && matcher.matches() ? matcher.group(1) : null;
        }

        String withPropertyValue(String propertyName, String value) {
            return version.replace("${" + propertyName + "}", value);
        }
    }

    @Value
    public static class Accumulator {
        Set<GroupArtifact> projectArtifacts = new HashSet<>();
        Map<PomProperty, String> pomProperties = new HashMap<>();
        Set<PomProperty> upgradedProperties = new HashSet<>();

        /**
         * By the pom that declares the dependency using the property.
         */
        Map<PomProperty, Map<Path, Set<PropertyUse>>> propertyUses = new HashMap<>();

        /**
         * The versions of this repository's own modules, which no repository publishes.
         */
        Map<GroupArtifact, String> moduleVersions = new HashMap<>();

        /**
         * Filled in while editing, unlike the rest.
         */
        Map<GroupArtifactVersion, Boolean> published = new ConcurrentHashMap<>();

        /**
         * The modules that use a property's value, by the pom that declares it and then its name.
         */
        Map<Path, Map<String, Set<Path>>> modulesByProperty = new HashMap<>();

        /**
         * The modules with a dependency whose version is managed, by the pom that manages it.
         */
        Map<Path, Map<GroupArtifact, Set<Path>>> modulesByManagedDependency = new HashMap<>();

        /**
         * The poms that the recipe's preconditions don't apply to, filled in while editing.
         */
        Set<Path> notApplicable = ConcurrentHashMap.newKeySet();

        boolean isApplicable(Path pom) {
            return !notApplicable.contains(pom);
        }

        /**
         * Whether the preconditions let a property change, going by the modules that use it.
         */
        boolean mayChangeProperty(PomProperty property, @Nullable Path visiting, ExecutionContext ctx) {
            Set<Path> modules = modulesByProperty.getOrDefault(property.getPomFilePath(), emptyMap())
                    .getOrDefault(property.getPropertyName(), emptySet());
            return visiting == null || isApplicable(visiting) ?
                    !ApplicableFiles.isOnlySome(singleton(property.getPomFilePath()), modules, ctx) :
                    ApplicableFiles.isAll(modules, ctx);
        }

        /**
         * Artifacts sharing a property share a current version and selector, so the lower candidate's artifact
         * published nothing above it and the higher value would not resolve. Keying the property on its value
         * instead would leave the applying visitor choosing between candidates by hash order.
         */
        void upgradeProperty(Path pomFilePath, String propertyName, String newerVersion) {
            PomProperty key = new PomProperty(pomFilePath, propertyName);
            upgradedProperties.add(key);
            capProperty(pomFilePath, propertyName, newerVersion);
        }

        /**
         * Caps a shared property at {@code currentVersion} when a consumer is already at its highest matching
         * version, without triggering a property rewrite if no consumer sharing the property actually upgrades.
         */
        void capProperty(Path pomFilePath, String propertyName, String currentVersion) {
            pomProperties.merge(new PomProperty(pomFilePath, propertyName), currentVersion,
                    (existing, candidate) -> LATEST_RELEASE.compare(null, candidate, existing) < 0 ? candidate : existing);
        }

        @Nullable
        String upgradedPropertyValue(PomProperty key) {
            return upgradedProperties.contains(key) ? pomProperties.get(key) : null;
        }
    }

    @Value
    public static class PomProperty {
        Path pomFilePath;
        String propertyName;
    }
}
