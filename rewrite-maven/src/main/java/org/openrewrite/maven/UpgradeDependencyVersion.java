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
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.trait.MavenDependency;
import org.openrewrite.maven.trait.MavenManagedDependency;
import org.openrewrite.maven.tree.*;
import org.openrewrite.maven.utilities.RetainVersions;
import org.openrewrite.semver.LatestRelease;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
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
                storeImportedBomVersionProperty(pom, ctx);
                return super.visitDocument(document, ctx);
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
                    } else if (bom.getVersion() != null) {
                        accumulator.capProperty(declaringPom, propertyName, bom.getVersion());
                    }
                }
            }

            @Override
            public Xml.Tag visitTag(final Xml.Tag tag, final ExecutionContext ctx) {
                if (isDependencyTag(groupId, artifactId)) {
                    ResolvedDependency d = findDependency(tag);
                    // A dependency that is a module in this build has no released version to upgrade to.
                    if (isExternalDependency(accumulator, d)) {
                        String requestedVersion = requestedVersion(tag, d);
                        if (requestedVersion != null && isProperty(requestedVersion)) {
                            String propertyName = requestedVersion.substring(2, requestedVersion.length() - 1);
                            if (!getResolutionResult().getPom().getRequested().getProperties().containsKey(propertyName)) {
                                Path declaringPom = findParentPomDeclaringProperty(getResolutionResult().getParent(), propertyName);
                                if (declaringPom != null) {
                                    try {
                                        String newerVersion = MavenDependency.findNewerVersion(d.getGroupId(), d.getArtifactId(), d.getVersion(), getResolutionResult(), metadataFailures,
                                                versionComparator, ctx);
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

            /// The version a dependency tag asks for: its own, or, for a tag without one when managed versions may be
            /// overridden, the version that a parent's dependency management asks for. A local parent can declare the
            /// property that a remote parent manages the version with, as projects do to override the version that
            /// Spring Boot's parent manages. A property cannot override the version that an imported BOM manages.
            private @Nullable String requestedVersion(Xml.Tag tag, ResolvedDependency d) {
                if (tag.getChild("version").isPresent()) {
                    return d.getRequested().getVersion();
                }
                if (Boolean.TRUE.equals(overrideManagedVersion)) {
                    ResolvedManagedDependency dm = findManagedDependency(tag);
                    if (dm != null && dm.getRequestedBom() == null) {
                        return dm.getRequested().getVersion();
                    }
                }
                return null;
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
            private final VersionComparator versionComparator = requireNonNull(Semver.validate(newVersion, versionPattern).getValue());
            private final MavenDependency.Matcher dependencies = new MavenDependency.Matcher()
                    .groupId(groupId).artifactId(artifactId).pluginDependencies().annotationProcessorPaths();
            private final MavenManagedDependency.Matcher managedDependencies = new MavenManagedDependency.Matcher()
                    .groupId(groupId).artifactId(artifactId);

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
                            PomProperty pomProperty = new PomProperty(pomSourcePath, tag.getName());
                            String propertyValue = accumulator.upgradedPropertyValue(pomProperty);
                            if (propertyValue != null) {
                                Optional<String> value = tag.getValue();
                                String currentValue = value.map(v -> isProperty(v) ? getResolutionResult().getPom().getValue(v) : v)
                                        .orElse(null);
                                // A module scanned against a stale parent model may record a version older than
                                // what an earlier recipe in the same run already set.
                                if (currentValue == null || isProperty(currentValue) ||
                                    LATEST_RELEASE.compare(null, currentValue, propertyValue) < 0) {
                                    doAfterVisit(new ChangeTagValueVisitor<>(tag, propertyValue));
                                    maybeUpdateModel();
                                }
                            }
                        }
                    } else {
                        Cursor cursor = new Cursor(getCursor().getParentOrThrow(), t);
                        Optional<MavenDependency> dependency = dependencies.get(cursor);
                        if (dependency.isPresent()) {
                            t = upgradeDependency(ctx, dependency.get());
                        } else {
                            Optional<MavenManagedDependency> managed = managedDependencies.get(cursor);
                            if (managed.isPresent() && managed.get().isImport()) {
                                doAfterVisit(new UpgradeDependencyManagementImportVisitor(managed.get().getBomGav()));
                            } else if (managed.isPresent()) {
                                TreeVisitor<Xml, ExecutionContext> upgradeManagedDependency = upgradeManagedDependency(ctx, managed.get());
                                if (upgradeManagedDependency != null) {
                                    doAfterVisit(upgradeManagedDependency);
                                }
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
                                doAfterVisit(RemoveRedundantDependencyVersions.versionsManagedByBom(bom.getGroupId(), bom.getArtifactId(), retainVersions));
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

            private void retainImportedBomVersions(ExecutionContext ctx) throws MavenDownloadingException {
                if (retainVersions == null || retainVersions.isEmpty()) {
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
                                    forModules.addAll(RetainVersions.planForModules(mrr, oldBom, newBom, retainVersions));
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
                    RetainVersions.plan(this, retainVersions, forModules, upgradedBoms, ctx).forEach(this::doAfterVisit);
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
                String newerVersion = findNewerVersion(d.getGroupId(), d.getArtifactId(), d.getVersion(), ctx);
                if (newerVersion == null) {
                    return t;
                } else if (dependency.getDeclaredVersion() != null) {
                    return changeChildTagValue(t, "version", newerVersion, overrideManagedVersion, ctx);
                } else if (!Boolean.TRUE.equals(overrideManagedVersion)) {
                    return t;
                }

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
                return newerVersion == null ? t : changeChildTagValue(t, "version", newerVersion, overrideManagedVersion, ctx);
            }

            private @Nullable TreeVisitor<Xml, ExecutionContext> upgradeManagedDependency(ExecutionContext ctx, MavenManagedDependency managed) throws MavenDownloadingException {
                ResolvedManagedDependency managedDependency = managed.getResolvedManagedDependency();
                if (managedDependency == null) {
                    return null;
                }
                String groupId = managedDependency.getGroupId();
                String artifactId = managedDependency.getArtifactId();
                String version = managedDependency.getVersion();
                if (version != null &&
                    !accumulator.projectArtifacts.contains(new GroupArtifact(groupId, artifactId)) &&
                    matchesGlob(groupId, UpgradeDependencyVersion.this.groupId) &&
                    matchesGlob(artifactId, UpgradeDependencyVersion.this.artifactId)) {
                    return upgradeVersion(ctx, getResolutionResult(), managed.getTree(), managedDependency.getRequested().getVersion(), groupId, artifactId, version);
                }
                return null;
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
                String newerVersion = MavenDependency.findNewerVersion(groupId, artifactId, version2, mrr, metadataFailures,
                        versionComparator, ctx);
                if (newerVersion == null) {
                    return null;
                } else if (isProperty(requestedVersion)) {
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
        Set<PomProperty> upgradedProperties = new HashSet<>();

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
