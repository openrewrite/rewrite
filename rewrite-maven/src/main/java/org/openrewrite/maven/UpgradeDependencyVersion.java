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

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.DependencyManagementDiagnostics;
import org.openrewrite.maven.table.DependencyVersionDecisions;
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
import java.util.function.UnaryOperator;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.ofNullable;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.internal.StringUtils.matchesGlob;
import static org.openrewrite.maven.table.DependencyManagementDiagnostics.Reason.*;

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

    @EqualsAndHashCode.Exclude
    transient DependencyVersionDecisions dependencyVersionDecisions = new DependencyVersionDecisions(this);

    @EqualsAndHashCode.Exclude
    transient DependencyManagementDiagnostics managementDiagnostics = new DependencyManagementDiagnostics(this);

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

    @Option(displayName = "Preserve version declarations",
            description = "Upgrade existing version declarations in place. Skip adding explicit versions, " +
                    "creating property overrides, and removing redundant versions. Incompatible with retainVersions. " +
                    "Defaults to false.",
            required = false)
    @Nullable
    Boolean preserveVersionDeclarations;

    @Option(displayName = "Raise pins to BOM",
            description = "Align targeted direct dependencies that already declare a concrete literal version to " +
                    "at least the effective version supplied by their BOM. The alignment floor can cross the " +
                    "selector's patch or minor line. A higher selected upgrade still wins. Dependencies without " +
                    "a literal pin or a verifiable BOM owner are left alone. Defaults to false.",
            required = false)
    @Nullable
    Boolean raisePinsToBom;

    @JsonCreator
    public UpgradeDependencyVersion(String groupId, String artifactId, String newVersion, @Nullable String versionPattern,
                                    @Nullable Boolean overrideManagedVersion, @Nullable List<String> retainVersions,
                                    @Nullable Boolean preserveVersionDeclarations, @Nullable Boolean raisePinsToBom) {
        this.groupId = groupId;
        this.artifactId = artifactId;
        this.newVersion = newVersion;
        this.versionPattern = versionPattern;
        this.overrideManagedVersion = overrideManagedVersion;
        this.retainVersions = retainVersions;
        this.preserveVersionDeclarations = preserveVersionDeclarations;
        this.raisePinsToBom = raisePinsToBom;
    }

    public UpgradeDependencyVersion(String groupId, String artifactId, String newVersion, @Nullable String versionPattern,
                                    @Nullable Boolean overrideManagedVersion, @Nullable List<String> retainVersions) {
        this(groupId, artifactId, newVersion, versionPattern, overrideManagedVersion, retainVersions, null);
    }

    public UpgradeDependencyVersion(String groupId, String artifactId, String newVersion, @Nullable String versionPattern,
                                    @Nullable Boolean overrideManagedVersion, @Nullable List<String> retainVersions,
                                    @Nullable Boolean preserveVersionDeclarations) {
        this(groupId, artifactId, newVersion, versionPattern, overrideManagedVersion, retainVersions, preserveVersionDeclarations, null);
    }

    @SuppressWarnings("ConstantConditions")
    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        if (newVersion != null) {
            validated = validated.and(Semver.validate(newVersion, versionPattern));
        }
        return validated.and(RetainVersions.validate("retainVersions", retainVersions))
                .and(Validated.test("retainVersions", "cannot be combined with preserveVersionDeclarations",
                        retainVersions, versions -> !Boolean.TRUE.equals(preserveVersionDeclarations) ||
                                versions == null || versions.isEmpty()));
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
                if (Boolean.TRUE.equals(raisePinsToBom)) {
                    return document;
                }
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
                    PomProperty property = new PomProperty(declaringPom, propertyName);
                    boolean localOverride = ctx.getCycle() == 1 && declaringPom.equals(sourcePath) &&
                            !pom.getRequested().getDependencyManagement().contains(requestedBom);
                    String newerVersion;
                    try {
                        newerVersion = MavenDependency.findNewerVersion(bom.getGroupId(), bom.getArtifactId(),
                                bom.getVersion(), getResolutionResult(), metadataFailures, versionComparator, ctx);
                    } catch (MavenDownloadingException ignored) {
                        // Already recorded in the MavenMetadataFailures data table. A scanner cannot
                        // mark the LST, since edits made here are discarded.
                        if (localOverride) {
                            accumulator.recordInheritedBom(property, new InheritedBomDecision(bom, null, true));
                        }
                        continue;
                    }
                    if (localOverride) {
                        accumulator.recordInheritedBom(property, new InheritedBomDecision(bom, newerVersion, false));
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

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator accumulator) {
        return getVisitor(accumulator, true);
    }

    private TreeVisitor<?, ExecutionContext> getVisitor(Accumulator accumulator, boolean reportDecisions) {
        return new MavenIsoVisitor<ExecutionContext>() {
            private final VersionComparator versionComparator = requireNonNull(Semver.validate(newVersion, versionPattern).getValue());

            private UnaryOperator<Pom> acceptedBomEdits = UnaryOperator.identity();

            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                acceptedBomEdits = UnaryOperator.identity();
                try {
                    if (!Boolean.TRUE.equals(raisePinsToBom)) {
                        retainImportedBomVersions(ctx);
                    }
                } catch (MavenDownloadingException e) {
                    document = e.warn(document);
                }
                // Check if we should attempt a BOM upgrade before processing individual dependencies
                if (!Boolean.TRUE.equals(raisePinsToBom) && Boolean.TRUE.equals(overrideManagedVersion)) {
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
                                        if (reportDecisions && dep.isDirect() && ctx.getCycle() == 1) {
                                            reportBomUpgrade(ctx, document, result, dep, managedDep, targetVersion);
                                        }
                                        return result;
                                    }
                                }
                            } catch (MavenDownloadingException e) {
                                document = e.warn(document);
                            }
                        }
                    }
                }
                ResolvedPom before = getResolutionResult().getPom();
                Xml.Document visited = super.visitDocument(document, ctx);
                doAfterVisit(new MavenIsoVisitor<ExecutionContext>() {
                    @Override
                    public Xml.Document visitDocument(Xml.Document updated, ExecutionContext ctx) {
                        reportManagementIssues(updated, before, getResolutionResult().getPom(), ctx);
                        return updated;
                    }
                });
                return visited;
            }

            private void reportManagementIssues(Xml.Document document, ResolvedPom before, ResolvedPom after, ExecutionContext ctx) {
                String path = document.getSourcePath().toString();
                for (Dependency dep : after.getRequested().getDependencies()) {
                    GroupArtifactVersion gav = after.getValues(dep.getGav());
                    String group = gav.getGroupId();
                    String artifact = gav.getArtifactId();
                    String type = after.getValue(dep.getType());
                    String classifier = after.getValue(dep.getClassifier());
                    ResolvedManagedDependency managed = after.getManagedDependency(group, artifact, type, classifier);
                    if (managed != null && managed.getBomGav() != null && gav.getVersion() != null &&
                        (matchesTarget(gav) || matchesTarget(managed.getBomGav().asGroupArtifactVersion())) &&
                        isConcreteVersion(gav.getVersion()) && isConcreteVersion(managed.getVersion()) &&
                        new Version(gav.getVersion()).compareTo(new Version(managed.getVersion())) < 0) {
                        managementDiagnostics.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, null, PIN_BELOW_BOM,
                                gav.withVersion(null).toString(), gav.getVersion(), managed.getBomGav().toString(), managed.getVersion(),
                                "Review the direct version and remove the pin if this dependency should follow the BOM."));
                    } else if (managed == null && gav.getVersion() == null) {
                        ResolvedManagedDependency previous = before.getManagedDependency(group, artifact, type, classifier);
                        if (previous != null && previous.getBomGav() != null) {
                            managementDiagnostics.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, null,
                                    VERSIONLESS_DEPENDENCY_NO_LONGER_MANAGED, gav.withVersion(null).toString(), null,
                                    previous.getBomGav().toString(), previous.getVersion(),
                                    "The upgraded management no longer supplies a version. Declare a compatible version or import a BOM that manages it."));
                        }
                    }
                }
            }

            private boolean matchesTarget(GroupArtifactVersion gav) {
                return matchesGlob(gav.getGroupId(), groupId) && matchesGlob(gav.getArtifactId(), artifactId);
            }

            private boolean isConcreteVersion(@Nullable String version) {
                return version != null && !isProperty(version) && !version.startsWith("[") && !version.startsWith("(") &&
                       !"LATEST".equals(version) && !"RELEASE".equals(version);
            }

            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                Xml.Tag t = super.visitTag(tag, ctx);
                if (Boolean.TRUE.equals(raisePinsToBom)) {
                    if (isDependencyTag(groupId, artifactId)) {
                        return alignPin(t, ctx);
                    }
                    if (t != tag && isProjectTag()) {
                        maybeUpdateModel();
                    }
                    return t;
                }
                try {
                    if (isPropertyTag()) {
                        Path pomSourcePath = getResolutionResult().getPom().getRequested().getSourcePath();
                        if (pomSourcePath != null) {
                            PomProperty property = new PomProperty(pomSourcePath, tag.getName());
                            String propertyValue = accumulator.pomProperties.get(property);
                            Optional<String> value = tag.getValue();
                            // A module scanned against a stale parent model may record a version older than
                            // what an earlier recipe in the same run already set.
                            if (propertyValue != null && (!value.isPresent() || isProperty(value.get()) ||
                                    LATEST_RELEASE.compare(null, value.get(), propertyValue) < 0)) {
                                if (Boolean.TRUE.equals(preserveVersionDeclarations) &&
                                    !preservesBomProperty(tag.getName(), propertyValue, ctx)) {
                                    return t;
                                }
                                doAfterVisit(new ChangeTagValueVisitor<>(tag, propertyValue));
                                maybeUpdateModel();
                            }
                            if (reportDecisions && ctx.getCycle() == 1) {
                                reportInheritedBomProperty(tag, property);
                            }
                        }
                    } else if (isDependencyTag(groupId, artifactId)) {
                        t = upgradeDependency(ctx, t);
                    } else if (isManagedDependencyTag(groupId, artifactId)) {
                        if (isManagedDependencyImportTag(groupId, artifactId)) {
                            doAfterVisit(new UpgradeDependencyManagementImportVisitor());
                        } else {
                            TreeVisitor<Xml, ExecutionContext> upgradeManagedDependency = upgradeManagedDependency(tag, ctx, t, sourcePath(), false);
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
                    if (!Boolean.TRUE.equals(preserveVersionDeclarations)) {
                        doAfterVisit(new RemoveRedundantDependencyVersions(groupId, artifactId, null, null).getVisitor());
                    }
                }

                return t;
            }

            class UpgradeDependencyManagementImportVisitor extends MavenIsoVisitor<ExecutionContext> {
                @Override
                public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                    Xml.Tag t = super.visitTag(tag, ctx);
                    try {
                        if (isManagedDependencyImportTag(groupId, artifactId)) {
                            TreeVisitor<Xml, ExecutionContext> upgradeManagedDependency = upgradeManagedDependency(tag, ctx, t,
                                    getCursor().firstEnclosingOrThrow(Xml.Document.class).getSourcePath(), true);
                            if (upgradeManagedDependency != null) {
                                ResolvedPom pom = getResolutionResult().getPom();
                                String bomGroupId = pom.getValue(t.getChildValue("groupId").orElse(groupId));
                                String bomArtifactId = pom.getValue(t.getChildValue("artifactId").orElse(artifactId));
                                if (!Boolean.TRUE.equals(preserveVersionDeclarations)) {
                                    doAfterVisit(RemoveRedundantDependencyVersions.versionsManagedByBom(bomGroupId, bomArtifactId, retainVersions));
                                }
                                doAfterVisit(upgradeManagedDependency);
                                maybeUpdateModel();
                                if (!Boolean.TRUE.equals(preserveVersionDeclarations)) {
                                    doAfterVisit(RemoveRedundantDependencyVersions.versionsManagedByBom(bomGroupId, bomArtifactId, null));
                                }
                            }
                        }
                    } catch (MavenDownloadingException e) {
                        return e.warn(t);
                    }
                    return t;
                }

            }

            private void retainImportedBomVersions(ExecutionContext ctx) throws MavenDownloadingException {
                if (Boolean.TRUE.equals(preserveVersionDeclarations) || retainVersions == null || retainVersions.isEmpty()) {
                    return;
                }
                MavenResolutionResult mrr = getResolutionResult();
                ResolvedPom pom = mrr.getPom();
                boolean upgraded = false;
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
                                upgraded = true;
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
                if (upgraded) {
                    // Plan against the old model before a version property's after-visitor can replace it.
                    RetainVersions.plan(this, retainVersions, forModules).forEach(this::doAfterVisit);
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

            private Xml.Tag alignPin(Xml.Tag tag, ExecutionContext ctx) {
                ResolvedDependency dependency = findDependency(tag);
                if (dependency == null) {
                    reportUnresolved(ctx, tag, sourcePath(), "unknown");
                    return tag;
                }
                String group = dependency.getGroupId();
                String artifact = dependency.getArtifactId();
                String current = tag.getChildValue("version").orElse(null);
                if (current == null || !isConcreteVersion(current) || current.contains("${") ||
                        !isExternalDependency(accumulator, dependency)) {
                    report(ctx, sourcePath(), group, artifact, current, null, isProperty(current) ? "property" : "literal",
                            "skipped", "BOM alignment requires a direct external literal pin");
                    return tag;
                }
                ResolvedManagedDependency managed = findManagedDependency(tag);
                String floor = managed == null || managed.getBomGav() == null ? null : managed.getVersion();
                if (floor == null || !isConcreteVersion(floor) || floor.contains("${")) {
                    report(ctx, sourcePath(), group, artifact, current, null, "literal", "skipped", "no effective BOM version");
                    return tag;
                }
                String target = floor;
                try {
                    String selected = findNewerVersion(group, artifact, current, ctx);
                    if (selected != null && new Version(selected).compareTo(new Version(floor)) > 0) {
                        target = selected;
                    }
                } catch (MavenDownloadingException e) {
                    // The resolved BOM still establishes a usable floor.
                }
                if (new Version(target).compareTo(new Version(current)) <= 0) {
                    report(ctx, sourcePath(), group, artifact, current, null, "literal", "unchanged", "pin already meets the BOM floor");
                    return tag;
                }
                Xml.Tag updated = changeDeclaredVersion(tag, target, ctx);
                if (updated != tag) {
                    report(ctx, sourcePath(), group, artifact, current, target, "literal", "changed",
                            floor.equals(target) ? "raised literal pin to the BOM version" : "selected upgrade exceeds the BOM floor");
                } else {
                    report(ctx, sourcePath(), group, artifact, current, target, "literal", "skipped", "literal pin could not be edited");
                }
                return updated;
            }

            private Xml.Tag upgradeDependency(ExecutionContext ctx, Xml.Tag t) throws MavenDownloadingException {
                ResolvedDependency d = findDependency(t);
                if (d == null) {
                    reportUnresolved(ctx, t, sourcePath(), "unknown");
                    return t;
                }
                boolean declaresVersion = t.getChild("version").isPresent();
                String declared = t.getChildValue("version").orElse(null);
                ResolvedManagedDependency managed = declaresVersion ? null : findManagedDependency(t);
                String owner = declaresVersion ?
                        isProperty(declared) || isImplicitlyDefinedVersionProperty(declared) ? "property" : "literal" :
                        managed != null && managed.getBomGav() != null ? "BOM" :
                                managed != null && isProperty(managed.getRequested().getVersion()) ? "property" : "managed";
                if (!isExternalDependency(accumulator, d)) {
                    report(ctx, sourcePath(), d.getGroupId(), d.getArtifactId(), d.getVersion(), null,
                            owner, "skipped", "dependency is a project module");
                    return t;
                }
                String newerVersion = selectVersion(ctx, sourcePath(), d.getGroupId(), d.getArtifactId(), d.getVersion(), owner);
                if (newerVersion == null || !declaresVersion && !Boolean.TRUE.equals(overrideManagedVersion)) {
                    if (newerVersion != null) {
                        report(ctx, sourcePath(), d.getGroupId(), d.getArtifactId(), d.getVersion(), newerVersion,
                                owner, "skipped", "managed version override disabled");
                    }
                    return t;
                }
                Xml.Tag original = t;
                if (declaresVersion) {
                    t = changeDeclaredVersion(t, newerVersion, ctx);
                } else {
                    ResolvedManagedDependency dm = managed;
                    // if a managed dependency is expressed as a property, change the property value
                    // do this only when a requested bom is absent, otherwise changing property has no effect
                    if (dm != null && isProperty(dm.getRequested().getVersion()) && dm.getRequestedBom() == null) {
                        String propertyKey = dm.getRequested().getVersion().substring(2,
                                dm.getRequested().getVersion().length() - 1);
                        // if a local parent declares this dependency or owns the property itself, it will
                        // handle the property change, and an override here would only shadow it
                        if ((!Boolean.TRUE.equals(preserveVersionDeclarations) || declaresVersionProperty(propertyKey)) &&
                            !isDeclaredByLocalParent(d.getGroupId(), d.getArtifactId()) &&
                            !isPropertyDeclaredByLocalParent(propertyKey) &&
                            (!Boolean.TRUE.equals(preserveVersionDeclarations) || preservesBomProperty(propertyKey, newerVersion, ctx))) {
                            doAfterVisit(new ChangePropertyValue(propertyKey,
                                    newerVersion, addPropertyOverride(), false).getVisitor());
                        }
                    } else if (Boolean.TRUE.equals(preserveVersionDeclarations)) {
                        report(ctx, sourcePath(), d.getGroupId(), d.getArtifactId(), d.getVersion(), newerVersion,
                                owner, "skipped", "preserving a versionless declaration");
                        return t;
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
                String effectiveDeclaration = !declaresVersion && managed != null && managed.getBomGav() == null ?
                        managed.getRequested().getVersion() : declared;
                if (t != original) {
                    report(ctx, sourcePath(), d.getGroupId(), d.getArtifactId(), d.getVersion(), newerVersion,
                            owner, "changed", "version edited");
                } else if (isProperty(effectiveDeclaration)) {
                    reportProperty(ctx, d.getGroupId(), d.getArtifactId(), d.getVersion(), newerVersion, owner, effectiveDeclaration);
                } else {
                    report(ctx, sourcePath(), d.getGroupId(), d.getArtifactId(), d.getVersion(), newerVersion,
                            owner, "skipped", declaresVersion ? "unsupported version owner" : "version is owned by dependency management");
                }
                return t;
            }

            private @Nullable TreeVisitor<Xml, ExecutionContext> upgradeManagedDependency(Xml.Tag tag, ExecutionContext ctx, Xml.Tag t,
                                                                                         Path path, boolean bomImport) throws MavenDownloadingException {
                ResolvedManagedDependency managedDependency = findManagedDependency(t);
                if (managedDependency != null) {
                    String groupId = managedDependency.getGroupId();
                    String artifactId = managedDependency.getArtifactId();
                    String version = managedDependency.getVersion();
                    if (version != null &&
                        !accumulator.projectArtifacts.contains(new GroupArtifact(groupId, artifactId)) &&
                        matchesGlob(groupId, UpgradeDependencyVersion.this.groupId) &&
                        matchesGlob(artifactId, UpgradeDependencyVersion.this.artifactId)) {
                        return upgradeVersion(ctx, t, path, bomImport, managedDependency.getRequested().getVersion(), groupId, artifactId, version);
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
                                    return upgradeVersion(ctx, t, path, true, requireNonNull(dm.getRequestedBom()).getVersion(), bom.getGroupId(), bom.getArtifactId(), bom.getVersion());
                                }
                            }
                        }
                    }
                }
                reportUnresolved(ctx, tag, path, bomImport ? "BOM" : "unknown");
                return null;
            }

            private Xml.Tag upgradeTag(ExecutionContext ctx, Xml.Tag t) throws MavenDownloadingException {
                String groupId = t.getChildValue("groupId").orElse(null);
                String artifactId = t.getChildValue("artifactId").orElse(null);
                String version = t.getChildValue("version").orElse(null);
                if (groupId != null && artifactId != null && version != null) {
                    String currentVersion = resolveVersion(version);
                    boolean property = isProperty(version) || isImplicitlyDefinedVersionProperty(version);
                    String owner = property ? "property" : "literal";
                    String newerVersion = selectVersion(ctx, sourcePath(), groupId, artifactId, currentVersion, owner);
                    if (newerVersion != null) {
                        Xml.Tag original = t;
                        t = changeDeclaredVersion(t, newerVersion, ctx);
                        if (isProperty(version)) {
                            reportProperty(ctx, groupId, artifactId, currentVersion, newerVersion, owner, version);
                        } else {
                            report(ctx, sourcePath(), groupId, artifactId, currentVersion, newerVersion, owner,
                                    t != original ? "changed" : "skipped", t != original ? "version edited" : "unsupported version owner");
                        }
                    }
                }
                return t;
            }

            private Xml.Tag changeDeclaredVersion(Xml.Tag tag, String newerVersion, ExecutionContext ctx) {
                String version = tag.getChildValue("version").orElse(null);
                if (Boolean.TRUE.equals(preserveVersionDeclarations) && isProperty(version)) {
                    String propertyKey = version.substring(2, version.length() - 1);
                    if (declaresVersionProperty(propertyKey) && preservesBomProperty(propertyKey, newerVersion, ctx)) {
                        doAfterVisit(new ChangePropertyValue(propertyKey, newerVersion, false, false).getVisitor());
                    }
                    return tag;
                }
                return changeChildTagValue(tag, "version", newerVersion, addPropertyOverride(), ctx);
            }

            private boolean declaresVersionProperty(String propertyKey) {
                return !localPropertyValues(getCursor().firstEnclosingOrThrow(Xml.Document.class), propertyKey).isEmpty();
            }

            private @Nullable Boolean addPropertyOverride() {
                return Boolean.TRUE.equals(preserveVersionDeclarations) ? Boolean.FALSE : overrideManagedVersion;
            }

            private String resolveVersion(String version) {
                return requireNonNull(getResolutionResult().getPom().getValue(version));
            }

            private @Nullable TreeVisitor<Xml, ExecutionContext> upgradeVersion(ExecutionContext ctx, Xml.Tag tag, Path path,
                                                                                boolean bomImport, @Nullable String requestedVersion,
                                                                                String groupId, String artifactId, String version2) throws MavenDownloadingException {
                String owner = bomImport ? "BOM" : isProperty(requestedVersion) ? "property" : "literal";
                String newerVersion = selectVersion(ctx, path, groupId, artifactId, version2, owner);
                if (bomImport && newerVersion != null) {
                    GroupArtifactVersion bom = new GroupArtifactVersion(groupId, artifactId, newerVersion);
                    if (Boolean.TRUE.equals(preserveVersionDeclarations)) {
                        if (isProperty(requestedVersion)) {
                            if (!preservesBomProperty(requestedVersion.substring(2, requestedVersion.length() - 1), newerVersion, ctx)) {
                                return null;
                            }
                        } else if (!preservesBomManagement(bom, pom -> {
                            ResolvedPom resolved = getResolutionResult().getPom();
                            UnaryOperator<List<ManagedDependency>> replaceImport = dependencies -> dependencies.stream()
                                    .map(dependency -> dependency instanceof ManagedDependency.Imported &&
                                            Objects.equals(resolved.getValue(dependency.getGroupId()), groupId) &&
                                            Objects.equals(resolved.getValue(dependency.getArtifactId()), artifactId) &&
                                            Objects.equals(dependency.getVersion(), requestedVersion) ?
                                            (ManagedDependency) dependency.withVersion(newerVersion) : dependency)
                                    .collect(toList());
                            return pom.withDependencyManagement(replaceImport.apply(pom.getDependencyManagement()))
                                    .withProfiles(pom.getProfiles().stream().map(profile ->
                                            profile.withDependencyManagement(replaceImport.apply(profile.getDependencyManagement())))
                                            .collect(toList()));
                        }, ctx)) {
                            return null;
                        }
                    } else {
                        checkBomResolution(bom, ctx);
                    }
                }
                if (newerVersion == null) {
                    return null;
                } else if (isProperty(requestedVersion)) {
                    String property = requestedVersion.substring(2, requestedVersion.length() - 1);
                    if (!bomImport && Boolean.TRUE.equals(preserveVersionDeclarations) &&
                        !preservesBomProperty(property, newerVersion, ctx)) {
                        return null;
                    }
                    // Schedule verification on the property visitor so it runs after the edit.
                    TreeVisitor<Xml, ExecutionContext> update = (TreeVisitor<Xml, ExecutionContext>) new ChangePropertyValue(
                            property, newerVersion, addPropertyOverride(), false).getVisitor();
                    if (!reportDecisions || ctx.getCycle() > 1) {
                        return update;
                    }
                    return new MavenIsoVisitor<ExecutionContext>() {
                        @Override
                        public Xml.Document visitDocument(Xml.Document document, ExecutionContext executionContext) {
                            Xml.Document result = (Xml.Document) update.visitNonNull(document, executionContext, getCursor().getParentOrThrow());
                            reportPropertyResult(executionContext, document, result, groupId, artifactId, version2, newerVersion, owner, requestedVersion);
                            return result;
                        }
                    };
                } else {
                    Xml.Tag childVersionTag = tag.getChild("version").orElse(null);
                    if (childVersionTag != null) {
                        return new ChangeTagValueVisitor<ExecutionContext>(childVersionTag, newerVersion) {
                            @Override
                            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext executionContext) {
                                Xml.Tag result = (Xml.Tag) super.visitTag(tag, executionContext);
                                if (tag.getId().equals(childVersionTag.getId())) {
                                    report(executionContext, getCursor().firstEnclosingOrThrow(Xml.Document.class).getSourcePath(),
                                            groupId, artifactId, version2, newerVersion, owner,
                                            result == tag ? "unchanged" : "changed",
                                            result == tag ? "version already set" : "version edited");
                                }
                                return result;
                            }
                        };
                    }
                }
                report(ctx, path, groupId, artifactId, version2, newerVersion, owner, "skipped", "no editable version");
                return null;
            }

            private void reportInheritedBomProperty(Xml.Tag tag, PomProperty property) {
                Set<InheritedBomDecision> decisions = accumulator.inheritedBomDecisions.get(property);
                if (decisions == null) {
                    return;
                }
                Xml.Document before = getCursor().firstEnclosingOrThrow(Xml.Document.class);
                doAfterVisit(new MavenIsoVisitor<ExecutionContext>() {
                    @Override
                    public Xml.Tag visitTag(Xml.Tag updated, ExecutionContext executionContext) {
                        if (updated.getId().equals(tag.getId())) {
                            for (InheritedBomDecision decision : decisions) {
                                ResolvedGroupArtifactVersion bom = decision.getBom();
                                String target = decision.getTarget();
                                boolean changed = target != null && updated.getValue().filter(target::equals).isPresent() &&
                                        !tag.getValue().filter(target::equals).isPresent();
                                report(executionContext, before.getSourcePath(), bom.getGroupId(), bom.getArtifactId(), bom.getVersion(),
                                        target, "BOM", changed ? "changed" : decision.isFailed() ? "failed" : target == null ? "unchanged" : "skipped",
                                        changed ? "inherited BOM property edited" : decision.isFailed() ? "metadata lookup failed" :
                                                target == null ? "no newer matching version" : "no matching local property edit");
                            }
                        }
                        return super.visitTag(updated, executionContext);
                    }
                });
            }

            private void reportBomUpgrade(ExecutionContext ctx, Xml.Document before, Xml.Document after, ResolvedDependency dep,
                                          ResolvedManagedDependency oldManaged, String targetVersion) {
                ResolvedManagedDependency newManaged = after.getMarkers().findFirst(MavenResolutionResult.class)
                        .map(updated -> updated.getPom().getManagedDependency(dep.getGroupId(), dep.getArtifactId(),
                                dep.getType(), dep.getClassifier())).orElse(null);
                boolean changed = newManaged != null && targetVersion.equals(newManaged.getVersion()) &&
                        !Objects.equals(oldManaged.getBomGav(), newManaged.getBomGav());
                report(ctx, before.getSourcePath(), dep.getGroupId(), dep.getArtifactId(), dep.getVersion(),
                        targetVersion, "BOM", changed ? "changed" : "selected",
                        changed ? "managing BOM upgraded" : "managing BOM edit not confirmed");
            }

            private Path sourcePath() {
                return getCursor().firstEnclosingOrThrow(Xml.Document.class).getSourcePath();
            }

            private void reportUnresolved(ExecutionContext ctx, Xml.Tag tag, Path path, String owner) {
                ResolvedPom pom = getResolutionResult().getPom();
                String group = pom.getValue(tag.getChildValue("groupId").orElse(pom.getGroupId()));
                String artifact = pom.getValue(tag.getChildValue("artifactId").orElse(""));
                if (group != null && artifact != null && matchesGlob(group, groupId) && matchesGlob(artifact, artifactId)) {
                    report(ctx, path, group, artifact, null, null, owner, "skipped", "no resolved external dependency");
                }
            }

            private void reportProperty(ExecutionContext ctx, String group, String artifact, String current,
                                        String target, String owner, String property) {
                if (reportDecisions && ctx.getCycle() == 1) {
                    Xml.Document before = getCursor().firstEnclosingOrThrow(Xml.Document.class);
                    doAfterVisit(new MavenIsoVisitor<ExecutionContext>() {
                        @Override
                        public Xml.Document visitDocument(Xml.Document document, ExecutionContext executionContext) {
                            reportPropertyResult(executionContext, before, document, group, artifact, current, target, owner, property);
                            return document;
                        }
                    });
                }
            }

            private void reportPropertyResult(ExecutionContext ctx, Xml.Document before, Xml.Document document,
                                              String group, String artifact, String current, String target, String owner, String property) {
                String name = property.substring(2, property.length() - 1);
                Map<UUID, String> previousValues = localPropertyValues(before, name);
                boolean changed = localPropertyValues(document, name).entrySet().stream()
                        .anyMatch(value -> target.equals(value.getValue()) && !target.equals(previousValues.get(value.getKey())));
                if (!changed) {
                    MavenResolutionResult parent = document.getMarkers().findFirst(MavenResolutionResult.class)
                            .map(MavenResolutionResult::getParent).orElse(null);
                    while (parent != null) {
                        Path path = parent.getPom().getRequested().getSourcePath();
                        if (path != null && target.equals(accumulator.pomProperties.get(new PomProperty(path, name)))) {
                            report(ctx, document.getSourcePath(), group, artifact, current, target, owner,
                                    "selected", "target planned for a parent POM property");
                            return;
                        }
                        parent = parent.getParent();
                    }
                }
                report(ctx, document.getSourcePath(), group, artifact, current, target, owner,
                        changed ? "changed" : "skipped", changed ? "version edited" : "no local property edit");
            }

            private Map<UUID, String> localPropertyValues(Xml.Document document, String name) {
                List<Xml.Tag> containers = new ArrayList<>();
                document.getRoot().getChild("properties").ifPresent(containers::add);
                document.getRoot().getChild("profiles").ifPresent(profiles ->
                        profiles.getChildren("profile").forEach(profile -> profile.getChild("properties").ifPresent(containers::add)));
                Map<UUID, String> values = new HashMap<>();
                for (Xml.Tag properties : containers) {
                    for (Xml.Tag property : properties.getChildren(name)) {
                        values.put(property.getId(), property.getValue().orElse(""));
                    }
                }
                return values;
            }

            private void report(ExecutionContext ctx, Path path, String group, String artifact, @Nullable String current,
                                @Nullable String target, String owner, String outcome, String reason) {
                if (reportDecisions) {
                    dependencyVersionDecisions.insertRow(ctx, new DependencyVersionDecisions.Row(path.toString(),
                            group, artifact, newVersion, current, target, owner, outcome, reason));
                }
            }

            private @Nullable String selectVersion(ExecutionContext ctx, Path path, String group, String artifact, String current,
                                                   String owner) throws MavenDownloadingException {
                try {
                    String selected = findNewerVersion(group, artifact, current, ctx);
                    if (selected == null) {
                        report(ctx, path, group, artifact, current, null, owner, "unchanged", "no newer matching version");
                    }
                    return selected;
                } catch (MavenDownloadingException e) {
                    report(ctx, path, group, artifact, current, null, owner, "failed", "metadata lookup failed");
                    throw e;
                }
            }

            private boolean preservesBomProperty(String property, String version, ExecutionContext ctx) {
                MavenResolutionResult resolution = getResolutionResult();
                String reference = "${" + property + "}";
                for (MavenResolutionResult consumer : bomConsumers(resolution)) {
                    for (ResolvedManagedDependency managed : consumer.getPom().getDependencyManagement()) {
                        if (managed.getBomGav() != null && managed.getRequestedBom() != null &&
                            reference.equals(managed.getRequestedBom().getVersion())) {
                            GroupArtifactVersion bom = managed.getBomGav().asGroupArtifactVersion().withVersion(version);
                            return preservesBomManagement(bom, pom -> {
                                Map<String, String> properties = new HashMap<>(pom.getProperties());
                                if (properties.containsKey(property)) {
                                    properties.put(property, version);
                                }
                                return pom.withProperties(properties).withProfiles(pom.getProfiles().stream().map(profile -> {
                                    if (!profile.getProperties().containsKey(property)) {
                                        return profile;
                                    }
                                    Map<String, String> profileProperties = new HashMap<>(profile.getProperties());
                                    profileProperties.put(property, version);
                                    return profile.withProperties(profileProperties);
                                }).collect(toList()));
                            }, ctx);
                        }
                    }
                }
                return true;
            }

            private boolean preservesBomManagement(GroupArtifactVersion bom, UnaryOperator<Pom> edit,
                                                    ExecutionContext ctx) {
                MavenResolutionResult owner = getResolutionResult();
                Pom oldOwner = owner.getPom().getRequested();
                Pom newOwner = edit.apply(acceptedBomEdits.apply(oldOwner));
                Map<Path, Pom> projectPoms = new HashMap<>(owner.getProjectPoms());
                Path path = oldOwner.getSourcePath();
                if (path == null) {
                    path = sourcePath();
                }
                projectPoms.put(path, newOwner);
                boolean safe = true;
                for (MavenResolutionResult consumer : bomConsumers(owner)) {
                    ResolvedPom before = consumer.getPom();
                    MavenPomDownloader downloader = new MavenPomDownloader(projectPoms, ctx,
                            MavenExecutionContextView.view(ctx).effectiveSettings(consumer), consumer.getActiveProfiles());
                    try {
                        ResolvedPom after = (consumer == owner ? before.withRequested(newOwner) : before).resolve(ctx, downloader);
                        for (Dependency dependency : before.getRequestedDependencies()) {
                            GroupArtifactVersion gav = before.getValues(dependency.getGav());
                            if (gav.getVersion() != null) {
                                continue;
                            }
                            String type = before.getValue(dependency.getType());
                            String classifier = before.getValue(dependency.getClassifier());
                            ResolvedManagedDependency old = before.getManagedDependency(gav.getGroupId(), gav.getArtifactId(), type, classifier);
                            if (old != null && old.getVersion() != null &&
                                after.getManagedVersion(gav.getGroupId(), gav.getArtifactId(), type, classifier) == null) {
                                safe = false;
                                Path consumerPath = before.getRequested().getSourcePath();
                                managementDiagnostics.insertRow(ctx, new DependencyManagementDiagnostics.Row(
                                        (consumerPath == null ? path : consumerPath).toString(), null,
                                        VERSIONLESS_DEPENDENCY_NO_LONGER_MANAGED, gav.toString(), null,
                                        bom.toString(), old.getVersion(), "BOM upgrade skipped because this versionless dependency would lose management."));
                            }
                        }
                    } catch (MavenDownloadingException e) {
                        safe = false;
                        managementDiagnostics.insertRow(ctx, new DependencyManagementDiagnostics.Row(path.toString(), null,
                                BOM_UNRESOLVABLE, null, null, bom.toString(), null,
                                "BOM upgrade skipped because projected management could not resolve " + e.getFailedOn() + "."));
                    }
                }
                if (safe) {
                    UnaryOperator<Pom> previousEdits = acceptedBomEdits;
                    acceptedBomEdits = pom -> edit.apply(previousEdits.apply(pom));
                } else {
                    report(ctx, path, requireNonNull(bom.getGroupId()), bom.getArtifactId(), null, bom.getVersion(),
                            "BOM", "skipped", "preserving management of versionless dependencies");
                }
                return safe;
            }

            private List<MavenResolutionResult> bomConsumers(MavenResolutionResult owner) {
                List<MavenResolutionResult> consumers = new ArrayList<>();
                consumers.add(owner);
                for (int i = 0; i < consumers.size(); i++) {
                    consumers.addAll(consumers.get(i).getModules());
                }
                return consumers;
            }

            private void checkBomResolution(GroupArtifactVersion bom, ExecutionContext ctx) {
                MavenResolutionResult mrr = getResolutionResult();
                ResolvedPom pom = mrr.getPom();
                MavenPomDownloader downloader = new MavenPomDownloader(mrr.getProjectPoms(), ctx,
                        MavenExecutionContextView.view(ctx).effectiveSettings(mrr), mrr.getActiveProfiles());
                try {
                    downloader.download(bom, null, pom, pom.getRepositories())
                            .resolve(mrr.getActiveProfiles(), downloader, ctx);
                } catch (MavenDownloadingException e) {
                    String path = pom.getRequested().getSourcePath() == null ? "pom.xml" : pom.getRequested().getSourcePath().toString();
                    managementDiagnostics.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, null, BOM_UNRESOLVABLE,
                            null, null, bom.toString(), null,
                            "Could not resolve BOM POM dependency " + e.getFailedOn() +
                            ". Verify the BOM version and effective repositories."));
                }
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

                return (Xml.Document) new UpgradeDependencyVersion(bomGav.getGroupId(), bomGav.getArtifactId(), newerBomVersion, null, true, retainVersions, preserveVersionDeclarations)
                        .getVisitor(accumulator, false)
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
        Map<PomProperty, Set<InheritedBomDecision>> inheritedBomDecisions = new HashMap<>();

        void recordInheritedBom(PomProperty property, InheritedBomDecision decision) {
            inheritedBomDecisions.computeIfAbsent(property, key -> new LinkedHashSet<>()).add(decision);
        }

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
    private static class InheritedBomDecision {
        ResolvedGroupArtifactVersion bom;
        @Nullable String target;
        boolean failed;
    }

    @Value
    public static class PomProperty {
        Path pomFilePath;
        String propertyName;
    }
}
