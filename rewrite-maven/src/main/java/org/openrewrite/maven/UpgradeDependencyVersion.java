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
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.trait.MavenDependency;
import org.openrewrite.maven.tree.*;
import org.openrewrite.maven.utilities.RetainVersions;
import org.openrewrite.semver.LatestRelease;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.ChangeTagValueVisitor;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.ofNullable;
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

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator accumulator) {
        MavenIsoVisitor<ExecutionContext> mavenScanner = new MavenIsoVisitor<ExecutionContext>() {
            private final VersionComparator versionComparator =
                    requireNonNull(Semver.validate(newVersion, versionPattern).getValue());

            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                ResolvedPom pom = getResolutionResult().getPom();
                accumulator.projectArtifacts.add(new GroupArtifact(pom.getGroupId(), pom.getArtifactId()));
                Path sourcePath = pom.getRequested().getSourcePath();
                if (retainVersions != null && !retainVersions.isEmpty() && sourcePath != null) {
                    accumulator.modules.put(sourcePath, RetainVersions.Module.of(getResolutionResult(), retainVersions,
                            droppedByUpgradedImports(pom, ctx)));
                }
                storeImportedBomVersionProperty(pom, ctx);
                return super.visitDocument(document, ctx);
            }

            private List<ResolvedManagedDependency> droppedByUpgradedImports(ResolvedPom pom, ExecutionContext ctx) {
                List<ResolvedManagedDependency> dropped = new ArrayList<>();
                for (ManagedDependency requested : pom.getRequested().getDependencyManagement()) {
                    if (!(requested instanceof ManagedDependency.Imported)) {
                        continue;
                    }
                    String bomGroup = pom.getValue(requested.getGroupId());
                    String bomArtifact = pom.getValue(requested.getArtifactId());
                    if (!matchesGlob(bomGroup, groupId) || !matchesGlob(bomArtifact, artifactId)) {
                        continue;
                    }
                    String ownVersion = pom.getValue(requested.getVersion());
                    for (ResolvedManagedDependency managed : pom.getDependencyManagement()) {
                        ResolvedGroupArtifactVersion oldBom = managed.getBomGav();
                        if (oldBom == null || !oldBom.getGroupId().equals(bomGroup) || !oldBom.getArtifactId().equals(bomArtifact) ||
                            !oldBom.getVersion().equals(ownVersion)) {
                            continue;
                        }
                        try {
                            MavenResolutionResult mrr = getResolutionResult();
                            String newerVersion = MavenDependency.findNewerVersion(bomGroup, bomArtifact, oldBom.getVersion(),
                                    mrr, metadataFailures, versionComparator, ctx);
                            if (newerVersion != null) {
                                MavenPomDownloader downloader = new MavenPomDownloader(mrr.getProjectPoms(), ctx,
                                        MavenExecutionContextView.view(ctx).effectiveSettings(mrr), mrr.getActiveProfiles());
                                ResolvedPom newBom = downloader.download(new GroupArtifactVersion(bomGroup, bomArtifact, newerVersion),
                                        null, pom, pom.getRepositories()).resolve(emptyList(), downloader, ctx);
                                dropped.addAll(RetainVersions.dropped(mrr, oldBom, newBom, requireNonNull(retainVersions)));
                            }
                        } catch (MavenDownloadingException ignored) {
                            // Reported as a warning on the importing pom when it is visited
                        }
                        break;
                    }
                }
                return dropped;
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
                    if (!isProperty(requestedVersion)) {
                        continue;
                    }
                    String propertyName = requestedVersion.substring(2, requestedVersion.length() - 1);
                    Path declaringPom = pom.getRequested().getProperties().containsKey(propertyName) ?
                            sourcePath :
                            findParentPomDeclaringProperty(getResolutionResult().getParent(), propertyName);
                    if (declaringPom == null) {
                        continue;
                    }
                    String newerVersion;
                    try {
                        newerVersion = MavenDependency.findNewerVersion(bom.getGroupId(), bom.getArtifactId(),
                                bom.getVersion(), getResolutionResult(), metadataFailures, versionComparator, ctx);
                    } catch (MavenDownloadingException ignored) {
                        // Already recorded in the MavenMetadataFailures data table. A scanner cannot
                        // mark the LST, since edits made here are discarded.
                        continue;
                    }
                    if (newerVersion != null) {
                        accumulator.upgradeProperty(declaringPom, propertyName, newerVersion);
                    }
                }
            }

            @Override
            public Xml.Tag visitTag(final Xml.Tag tag, final ExecutionContext ctx) {
                if (isDependencyTag(groupId, artifactId)) {
                    ResolvedDependency d = findDependency(tag);
                    // A dependency that is a module in this build has no released version to upgrade to.
                    if (isExternalDependency(accumulator, d) && tag.getChild("version").isPresent()) {
                        String requestedVersion = d.getRequested().getVersion();
                        if (isProperty(requestedVersion)) {
                            String propertyName = requestedVersion.substring(2, requestedVersion.length() - 1);
                            if (!getResolutionResult().getPom().getRequested().getProperties().containsKey(propertyName)) {
                                Path declaringPom = findParentPomDeclaringProperty(getResolutionResult().getParent(), propertyName);
                                if (declaringPom != null) {
                                    try {
                                        String newerVersion = MavenDependency.findNewerVersion(d.getGroupId(), d.getArtifactId(), d.getVersion(), getResolutionResult(), metadataFailures,
                                                versionComparator, ctx);
                                        if (newerVersion != null) {
                                            accumulator.upgradeProperty(declaringPom, propertyName, newerVersion);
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

    /**
     * Plans the management each pom retains once every pom has been scanned and before any is changed, so that a
     * module retains the same versions whether it is visited before or after the pom importing the BOM.
     */
    @Override
    public Collection<? extends SourceFile> generate(Accumulator accumulator, ExecutionContext ctx) {
        accumulator.retentions.putAll(RetainVersions.planForModules(accumulator.modules));
        return emptyList();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator accumulator) {
        return new MavenIsoVisitor<ExecutionContext>() {
            private final VersionComparator versionComparator = requireNonNull(Semver.validate(newVersion, versionPattern).getValue());

            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                try {
                    retainImportedBomVersions(ctx);
                } catch (MavenDownloadingException e) {
                    document = e.warn(document);
                }
                // Check if we should attempt a BOM upgrade before processing individual dependencies
                if (Boolean.TRUE.equals(overrideManagedVersion)) {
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
                    if (isPropertyTag()) {
                        Path pomSourcePath = getResolutionResult().getPom().getRequested().getSourcePath();
                        if (pomSourcePath != null) {
                            String propertyValue = accumulator.pomProperties.get(new PomProperty(pomSourcePath, tag.getName()));
                            if (propertyValue != null) {
                                Optional<String> value = tag.getValue();
                                // A module scanned against a stale parent model may record a version older than
                                // what an earlier recipe in the same run already set.
                                if (!value.isPresent() || isProperty(value.get()) ||
                                    LATEST_RELEASE.compare(null, value.get(), propertyValue) < 0) {
                                    doAfterVisit(new ChangeTagValueVisitor<>(tag, propertyValue));
                                    maybeUpdateModel();
                                }
                            }
                        }
                    } else if (isDependencyTag(groupId, artifactId)) {
                        t = upgradeDependency(ctx, t);
                    } else if (isManagedDependencyTag(groupId, artifactId)) {
                        if (isManagedDependencyImportTag(groupId, artifactId)) {
                            doAfterVisit(new UpgradeDependencyManagementImportVisitor());
                        } else {
                            TreeVisitor<Xml, ExecutionContext> upgradeManagedDependency = upgradeManagedDependency(tag, ctx, t);
                            if (upgradeManagedDependency != null) {
                                doAfterVisit(upgradeManagedDependency);
                            }
                        }
                    } else if (isPluginDependencyTag(groupId, artifactId) || isAnnotationProcessorPathTag(groupId, artifactId)) {
                        t = upgradeTag(ctx, t);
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

            class UpgradeDependencyManagementImportVisitor extends MavenIsoVisitor<ExecutionContext> {
                @Override
                public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                    Xml.Tag t = super.visitTag(tag, ctx);
                    try {
                        if (isManagedDependencyImportTag(groupId, artifactId)) {
                            TreeVisitor<Xml, ExecutionContext> upgradeManagedDependency = upgradeManagedDependency(tag, ctx, t);
                            if (upgradeManagedDependency != null) {
                                ResolvedPom pom = getResolutionResult().getPom();
                                String bomGroupId = pom.getValue(t.getChildValue("groupId").orElse(groupId));
                                String bomArtifactId = pom.getValue(t.getChildValue("artifactId").orElse(artifactId));
                                doAfterVisit(RemoveRedundantDependencyVersions.versionsManagedByBom(bomGroupId, bomArtifactId, retainVersions));
                                doAfterVisit(upgradeManagedDependency);
                                maybeUpdateModel();
                                doAfterVisit(RemoveRedundantDependencyVersions.versionsManagedByBom(bomGroupId, bomArtifactId, null));
                            }
                        }
                    } catch (MavenDownloadingException e) {
                        return e.warn(t);
                    }
                    return t;
                }

            }

            private void retainImportedBomVersions(ExecutionContext ctx) throws MavenDownloadingException {
                if (retainVersions == null || retainVersions.isEmpty()) {
                    return;
                }
                MavenResolutionResult mrr = getResolutionResult();
                ResolvedPom pom = mrr.getPom();
                List<ResolvedManagedDependency> dropped = new ArrayList<>();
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
                    // Entries from an ancestor's import of the same BOM may be older than this pom's own import
                    String ownVersion = pom.getValue(imported.getGav().getVersion());
                    for (ResolvedManagedDependency managed : pom.getDependencyManagement()) {
                        ResolvedGroupArtifactVersion oldBom = managed.getBomGav();
                        if (oldBom == null || !Objects.equals(bomGroup, oldBom.getGroupId()) ||
                            !Objects.equals(bomArtifact, oldBom.getArtifactId()) || !oldBom.getVersion().equals(ownVersion)) {
                            continue;
                        }
                        // One BOM failing to download must not stop the others' versions being retained.
                        try {
                            String newerVersion = findNewerVersion(bomGroup, bomArtifact, oldBom.getVersion(), ctx);
                            if (newerVersion != null) {
                                MavenPomDownloader downloader = new MavenPomDownloader(mrr.getProjectPoms(), ctx,
                                        MavenExecutionContextView.view(ctx).effectiveSettings(mrr), mrr.getActiveProfiles());
                                ResolvedPom newBom = downloader.download(new GroupArtifactVersion(bomGroup, bomArtifact, newerVersion),
                                        null, pom, pom.getRepositories()).resolve(emptyList(), downloader, ctx);
                                dropped.addAll(RetainVersions.dropped(mrr, oldBom, newBom, retainVersions));
                            }
                        } catch (MavenDownloadingException e) {
                            failure = e;
                        }
                        break;
                    }
                }
                // What this pom retains for its own upgraded imports comes from its model as earlier recipes left it,
                // and what it retains on behalf of other poms' imports from the plan made before any pom was changed.
                Path sourcePath = pom.getRequested().getSourcePath();
                RetainVersions.Module scanned = sourcePath == null ? null : accumulator.modules.get(sourcePath);
                RetainVersions.Retention planned = sourcePath == null ? null : accumulator.retentions.get(sourcePath);
                List<ResolvedManagedDependency> managed = new ArrayList<>();
                if (scanned != null && !dropped.isEmpty()) {
                    managed.addAll(RetainVersions.planForImporter(scanned, dropped, accumulator.modules));
                }
                if (planned != null) {
                    managed.addAll(planned.getManaged());
                }
                if (!dropped.isEmpty() || !managed.isEmpty()) {
                    Set<GroupArtifact> droppedHere = new HashSet<>();
                    for (ResolvedManagedDependency d : dropped) {
                        droppedHere.add(new GroupArtifact(d.getGroupId(), d.getArtifactId()));
                    }
                    // Plan against the old model before a version property's after-visitor can replace it.
                    RetainVersions.plan(this, retainVersions, managed, droppedHere).forEach(this::doAfterVisit);
                }
                List<String> versions = new ArrayList<>();
                if (planned != null) {
                    versions.addAll(planned.getVersions());
                }
                if (scanned != null) {
                    versions.addAll(RetainVersions.planForNewUsers(scanned,
                            RetainVersions.declaredWithoutVersion(getCursor().firstEnclosingOrThrow(Xml.Document.class), pom, retainVersions),
                            accumulator.modules));
                }
                if (!versions.isEmpty()) {
                    RetainVersions.plan(this, versions, emptyList()).forEach(this::doAfterVisit);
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

            private Xml.Tag upgradeDependency(ExecutionContext ctx, Xml.Tag t) throws MavenDownloadingException {
                ResolvedDependency d = findDependency(t);
                if (isExternalDependency(accumulator, d)) {
                    String newerVersion = findNewerVersion(d.getGroupId(), d.getArtifactId(), d.getVersion(), ctx);
                    if (newerVersion != null) {
                        if (t.getChild("version").isPresent()) {
                            t = changeChildTagValue(t, "version", newerVersion, overrideManagedVersion, ctx);
                        } else if (Boolean.TRUE.equals(overrideManagedVersion)) {
                            ResolvedManagedDependency dm = findManagedDependency(t);

                            // if a managed dependency is expressed as a property, change the property value
                            // do this only when a requested bom is absent, otherwise changing property has no effect
                            if (dm != null && isProperty(dm.getRequested().getVersion()) && dm.getRequestedBom() == null) {
                                String propertyKey = dm.getRequested().getVersion().substring(2,
                                        dm.getRequested().getVersion().length() - 1);
                                // if a local parent declares this dependency or owns the property itself, it will
                                // handle the property change, and an override here would only shadow it
                                if (!isDeclaredByLocalParent(d.getGroupId(), d.getArtifactId()) &&
                                    !isPropertyDeclaredByLocalParent(propertyKey)) {
                                    doAfterVisit(new ChangePropertyValue(propertyKey,
                                            newerVersion, overrideManagedVersion, false).getVisitor());
                                }
                            } else if (dm != null && dm.getBomGav() == null) {
                                // if the version is managed directly (not from a BOM) and comes from a local parent POM
                                // (in the same repository), don't add an explicit version
                                boolean isManagedByLocalParent = isManagedByLocalParent(d.getGroupId(), d.getArtifactId());
                                if (!isManagedByLocalParent) {
                                    Xml.Tag versionTag = Xml.Tag.build("<version>" + newerVersion + "</version>");
                                    //noinspection ConstantConditions
                                    t = (Xml.Tag) new AddToTagVisitor<>(t, versionTag, new MavenTagInsertionComparator(t.getChildren()))
                                            .visitNonNull(t, 0, getCursor().getParent());
                                }
                            } else {
                                // if the version is not present and the override managed version is set,
                                // add a new explicit version tag
                                Xml.Tag versionTag = Xml.Tag.build("<version>" + newerVersion + "</version>");

                                //noinspection ConstantConditions
                                t = (Xml.Tag) new AddToTagVisitor<>(t, versionTag, new MavenTagInsertionComparator(t.getChildren()))
                                        .visitNonNull(t, 0, getCursor().getParent());
                            }
                        }
                    }
                }
                return t;
            }

            private @Nullable TreeVisitor<Xml, ExecutionContext> upgradeManagedDependency(Xml.Tag tag, ExecutionContext ctx, Xml.Tag t) throws MavenDownloadingException {
                ResolvedManagedDependency managedDependency = findManagedDependency(t);
                if (managedDependency != null) {
                    String groupId = managedDependency.getGroupId();
                    String artifactId = managedDependency.getArtifactId();
                    String version = managedDependency.getVersion();
                    if (version != null &&
                        !accumulator.projectArtifacts.contains(new GroupArtifact(groupId, artifactId)) &&
                        matchesGlob(groupId, UpgradeDependencyVersion.this.groupId) &&
                        matchesGlob(artifactId, UpgradeDependencyVersion.this.artifactId)) {
                        return upgradeVersion(ctx, t, managedDependency.getRequested().getVersion(), groupId, artifactId, version);
                    }
                } else {
                    for (ResolvedManagedDependency dm : getResolutionResult().getPom().getDependencyManagement()) {
                        if (dm.getBomGav() != null) {
                            String group = ofNullable(getResolutionResult().getPom().getValue(tag.getChildValue("groupId").orElse(getResolutionResult().getPom().getGroupId()))).orElse("");
                            String artifactId = ofNullable(getResolutionResult().getPom().getValue(tag.getChildValue("artifactId").orElse(""))).orElse("");
                            if (!accumulator.projectArtifacts.contains(new GroupArtifact(group, artifactId))) {
                                ResolvedGroupArtifactVersion bom = dm.getBomGav();
                                if (Objects.equals(group, bom.getGroupId()) &&
                                    Objects.equals(artifactId, bom.getArtifactId())) {
                                    // The entry may come from an ancestor's import of the same BOM, whose model can be
                                    // older than this pom's own import of it
                                    String requestedVersion = t.getChildValue("version").orElse(requireNonNull(dm.getRequestedBom()).getVersion());
                                    String version = getResolutionResult().getPom().getValue(requestedVersion);
                                    return upgradeVersion(ctx, t, requestedVersion, bom.getGroupId(), bom.getArtifactId(),
                                            version == null ? bom.getVersion() : version);
                                }
                            }
                        }
                    }
                }
                return null;
            }

            private Xml.Tag upgradeTag(ExecutionContext ctx, Xml.Tag t) throws MavenDownloadingException {
                String groupId = t.getChildValue("groupId").orElse(null);
                String artifactId = t.getChildValue("artifactId").orElse(null);
                String version = t.getChildValue("version").orElse(null);
                if (groupId != null && artifactId != null && version != null) {
                    String newerVersion = findNewerVersion(groupId, artifactId, resolveVersion(version), ctx);
                    if (newerVersion != null) {
                        t = changeChildTagValue(t, "version", newerVersion, overrideManagedVersion, ctx);
                    }
                }
                return t;
            }

            /**
             * Whether an ancestor in this build declares the property and will have it upgraded there, in which case
             * adding it to this pom would override the ancestor depending on which pom happens to be visited first.
             */
            private boolean upgradedWhereDeclared(String propertyName) {
                if (getResolutionResult().getPom().getRequested().getProperties().containsKey(propertyName)) {
                    return false;
                }
                for (MavenResolutionResult ancestor = getResolutionResult().getParent(); ancestor != null; ancestor = ancestor.getParent()) {
                    Path sourcePath = ancestor.getPom().getRequested().getSourcePath();
                    if (sourcePath != null && accumulator.pomProperties.containsKey(new PomProperty(sourcePath, propertyName))) {
                        return true;
                    }
                }
                return false;
            }

            private String resolveVersion(String version) {
                return requireNonNull(getResolutionResult().getPom().getValue(version));
            }

            public @Nullable TreeVisitor<Xml, ExecutionContext> upgradeVersion(ExecutionContext ctx, Xml.Tag tag, @Nullable String requestedVersion, String groupId, String artifactId, String version2) throws MavenDownloadingException {
                String newerVersion = findNewerVersion(groupId, artifactId, version2, ctx);
                if (newerVersion == null) {
                    return null;
                } else if (isProperty(requestedVersion)) {
                    if (upgradedWhereDeclared(requestedVersion.substring(2, requestedVersion.length() - 1))) {
                        return null;
                    }
                    //noinspection unchecked
                    return (TreeVisitor<Xml, ExecutionContext>) new ChangePropertyValue(requestedVersion.substring(2, requestedVersion.length() - 1), newerVersion, overrideManagedVersion, false)
                            .getVisitor();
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
                return MavenDependency.findNewerVersion(groupId, artifactId, version, getResolutionResult(), metadataFailures,
                        versionComparator, ctx);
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
                    String managedVersion = getDependencyVersionFromBom(
                            bomGroupId, bomArtifactId, bomVersion,
                            dependencyGroupId, dependencyArtifactId, ctx
                    );

                    if (targetDependencyVersion.equals(managedVersion)) {
                        return bomVersion;
                    }
                }

                return null;
            }

            private List<String> getAvailableBomVersions(String groupId, String artifactId, String currentVersion, ExecutionContext ctx)
                    throws MavenDownloadingException {
                MavenExecutionContextView mctx = MavenExecutionContextView.view(ctx);
                MavenSettings settings = mctx.effectiveSettings(getResolutionResult());
                MavenPomDownloader downloader = new MavenPomDownloader(
                        emptyMap(), ctx, settings,
                        ofNullable(settings)
                                .map(MavenSettings::getActiveProfiles)
                                .map(MavenSettings.ActiveProfiles::getActiveProfiles)
                                .orElse(null)
                );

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
                MavenSettings settings = mctx.effectiveSettings(getResolutionResult());
                MavenPomDownloader downloader = new MavenPomDownloader(
                        emptyMap(), mctx, settings,
                        ofNullable(settings)
                                .map(MavenSettings::getActiveProfiles)
                                .map(MavenSettings.ActiveProfiles::getActiveProfiles)
                                .orElse(null)
                );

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

    @Value
    public static class Accumulator {
        Set<GroupArtifact> projectArtifacts = new HashSet<>();
        Map<PomProperty, String> pomProperties = new HashMap<>();
        Map<Path, RetainVersions.Module> modules = new LinkedHashMap<>();
        Map<Path, RetainVersions.Retention> retentions = new HashMap<>();

        /**
         * Artifacts sharing a property share a current version and selector, so the lower candidate's artifact
         * published nothing above it and the higher value would not resolve. Keying the property on its value
         * instead would leave the applying visitor choosing between candidates by hash order.
         */
        void upgradeProperty(Path pomFilePath, String propertyName, String newerVersion) {
            pomProperties.merge(new PomProperty(pomFilePath, propertyName), newerVersion,
                    (existing, candidate) -> LATEST_RELEASE.compare(null, candidate, existing) < 0 ? candidate : existing);
        }
    }

    @Value
    public static class PomProperty {
        Path pomFilePath;
        String propertyName;
    }
}
