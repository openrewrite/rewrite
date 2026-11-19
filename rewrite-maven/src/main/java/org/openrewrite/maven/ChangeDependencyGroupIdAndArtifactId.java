/*
 * Copyright 2021 the original author or authors.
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
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.ChangeTagValueVisitor;
import org.openrewrite.xml.RemoveContentVisitor;
import org.openrewrite.xml.XPathMatcher;
import org.openrewrite.xml.XmlIsoVisitor;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.max;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toSet;
import static org.openrewrite.Validated.required;
import static org.openrewrite.Validated.test;
import static org.openrewrite.internal.StringUtils.isBlank;
import static org.openrewrite.internal.StringUtils.matchesGlob;
import static org.openrewrite.maven.utilities.MavenDependencyPropertyUsageOverlap.*;

@Value
@EqualsAndHashCode(callSuper = false)
public class ChangeDependencyGroupIdAndArtifactId extends ScanningRecipe<ChangeDependencyGroupIdAndArtifactId.Accumulator> {
    @EqualsAndHashCode.Exclude
    transient MavenMetadataFailures metadataFailures = new MavenMetadataFailures(this);

    @Option(displayName = "Old groupId",
            description = "The old groupId to replace. The groupId is the first part of a dependency coordinate `com.google.guava:guava:VERSION`. Supports glob expressions.",
            example = "org.openrewrite.recipe")
    String oldGroupId;

    @Option(displayName = "Old artifactId",
            description = "The old artifactId to replace. The artifactId is the second part of a dependency coordinate `com.google.guava:guava:VERSION`. Supports glob expressions.",
            example = "rewrite-testing-frameworks")
    String oldArtifactId;

    @Option(displayName = "New groupId",
            description = "The new groupId to use. Defaults to the existing group id.",
            example = "corp.internal.openrewrite.recipe",
            required = false)
    @Nullable
    String newGroupId;

    @Option(displayName = "New artifactId",
            description = "The new artifactId to use. Defaults to the existing artifact id.",
            example = "rewrite-testing-frameworks",
            required = false)
    @Nullable
    String newArtifactId;

    @Option(displayName = "New version",
            description = "An exact version number or node-style semver selector used to select the version number.",
            example = "29.X",
            required = false)
    @Nullable
    String newVersion;

    @Option(displayName = "Version pattern",
            description = "Allows version selection to be extended beyond the original Node Semver semantics. So for example," +
                    "Setting 'version' to \"25-29\" can be paired with a metadata pattern of \"-jre\" to select Guava 29.0-jre",
            example = "-jre",
            required = false)
    @Nullable
    String versionPattern;

    @Option(displayName = "Override managed version",
            description = "If the new dependency has a managed version, this flag can be used to explicitly set the version on the dependency. The default for this flag is `false`.",
            required = false)
    @Nullable
    Boolean overrideManagedVersion;

    @Option(displayName = "Update dependency management",
            description = "Also update the dependency management section. The default for this flag is `true`.",
            required = false)
    @Nullable
    Boolean changeManagedDependency;

    @Option(displayName = "Change plugin dependencies",
            description = "Also change dependencies declared inside Maven plugins. Defaults to true.",
            required = false)
    @Nullable
    Boolean changePluginDependencies;

    public ChangeDependencyGroupIdAndArtifactId(String oldGroupId, String oldArtifactId, @Nullable String newGroupId, @Nullable String newArtifactId, @Nullable String newVersion, @Nullable String versionPattern) {
        this(oldGroupId, oldArtifactId, newGroupId, newArtifactId, newVersion, versionPattern, false, true);
    }

    public ChangeDependencyGroupIdAndArtifactId(String oldGroupId, String oldArtifactId, @Nullable String newGroupId, @Nullable String newArtifactId, @Nullable String newVersion, @Nullable String versionPattern, @Nullable Boolean overrideManagedVersion, @Nullable Boolean changeManagedDependency) {
        this(oldGroupId, oldArtifactId, newGroupId, newArtifactId, newVersion, versionPattern, overrideManagedVersion, changeManagedDependency, null);
    }

    @JsonCreator
    public ChangeDependencyGroupIdAndArtifactId(String oldGroupId, String oldArtifactId, @Nullable String newGroupId, @Nullable String newArtifactId, @Nullable String newVersion, @Nullable String versionPattern, @Nullable Boolean overrideManagedVersion, @Nullable Boolean changeManagedDependency, @Nullable Boolean changePluginDependencies) {
        this.changePluginDependencies = changePluginDependencies;
        this.oldGroupId = oldGroupId;
        this.oldArtifactId = oldArtifactId;
        this.newGroupId = newGroupId;
        this.newArtifactId = newArtifactId;
        this.newVersion = newVersion;
        this.versionPattern = versionPattern;
        this.overrideManagedVersion = overrideManagedVersion;
        this.changeManagedDependency = changeManagedDependency;
    }

    private boolean isGlobPattern() {
        return oldGroupId.contains("*") || oldGroupId.contains("?") ||
               oldArtifactId.contains("*") || oldArtifactId.contains("?");
    }

    String displayName = "Change Maven dependency";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s:%s`", oldGroupId, oldArtifactId);
    }

    String description = "Change a Maven dependency coordinates. The `newGroupId` or `newArtifactId` **MUST** be different from before. " +
                "Matching `<dependencyManagement>` coordinates are also updated if a `newVersion` or `versionPattern` is provided. " +
                "Exclusions that reference the old dependency coordinates are preserved. When the project declares the old dependency directly, " +
                "a sibling exclusion for the new coordinates is added alongside them.";

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        if (newVersion != null) {
            validated = validated.and(Semver.validate(newVersion, versionPattern));
        }
        validated = validated.and(required("newGroupId", newGroupId).or(required("newArtifactId", newArtifactId)));
        return validated.and(test(
                "coordinates",
                "newGroupId OR newArtifactId must be different from before",
                this,
                r -> {
                    boolean sameGroupId = isBlank(r.newGroupId) || Objects.equals(r.oldGroupId, r.newGroupId);
                    boolean sameArtifactId = isBlank(r.newArtifactId) || Objects.equals(r.oldArtifactId, r.newArtifactId);
                    return !(sameGroupId && sameArtifactId);
                }
        ));
    }

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        if (newVersion == null) {
            return TreeVisitor.noop();
        }
        final VersionComparator versionComparator = Semver.validate(newVersion, versionPattern).getValue();
        if (versionComparator == null) {
            return TreeVisitor.noop();
        }
        return new MavenIsoVisitor<ExecutionContext>() {
            final boolean configuredToChangeManagedDependency = changeManagedDependency == null || changeManagedDependency;

            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                if (Boolean.FALSE.equals(changePluginDependencies) && isPluginDependencyTag()) {
                    return tag;
                }
                if (!isDependencyTag(oldGroupId, oldArtifactId) &&
                        !isPluginDependencyTag(oldGroupId, oldArtifactId) &&
                        !isAnnotationProcessorPathTag(oldGroupId, oldArtifactId)) {
                    return super.visitTag(tag, ctx);
                }
                String currentVersion = tag.getChildValue("version").orElse(null);
                if (!isProperty(currentVersion)) {
                    return super.visitTag(tag, ctx);
                }
                String propertyName = currentVersion.substring(2, currentVersion.length() - 1);
                if (getResolutionResult().getPom().getRequested().getProperties().containsKey(propertyName)) {
                    return super.visitTag(tag, ctx);
                }
                // Property is inherited from a parent POM; check if it is safe to change
                Set<String> safeProperties = getSafeVersionPlaceholdersToChange(oldGroupId, oldArtifactId, ctx);
                if (!safeProperties.contains(currentVersion)) {
                    return super.visitTag(tag, ctx);
                }
                try {
                    String groupId = Optional.ofNullable(newGroupId).orElse(tag.getChildValue("groupId").orElse(oldGroupId));
                    String artifactId = Optional.ofNullable(newArtifactId).orElse(tag.getChildValue("artifactId").orElse(oldArtifactId));
                    String resolvedVersion = resolveSemverVersion(ctx, groupId, artifactId, currentVersion);
                    storeParentPomProperty(getResolutionResult().getParent(), propertyName, resolvedVersion, acc);
                } catch (MavenDownloadingException e) {
                    if (isGlobPattern()) {
                        return super.visitTag(tag, ctx);
                    }
                    return e.warn(tag);
                }
                return super.visitTag(tag, ctx);
            }

            private Set<String> getSafeVersionPlaceholdersToChange(String groupId, String artifactId, ExecutionContext ctx) {
                MavenResolutionResult result = getResolutionResult();
                ResolvedPom resolvedPom = result.getPom();
                Pom requestedPom = resolvedPom.getRequested();
                Set<String> relevantProperties = requestedPom.getDependencies().stream()
                        .filter(d -> isProperty(d.getVersion()) &&
                                matchesGlob(resolvedPom.getValue(d.getGroupId()), groupId) &&
                                matchesGlob(resolvedPom.getValue(d.getArtifactId()), artifactId))
                        .map(Dependency::getVersion)
                        .collect(toSet());
                relevantProperties = filterPropertiesWithOverlapInDependencies(relevantProperties, groupId, artifactId, requestedPom, resolvedPom, configuredToChangeManagedDependency);
                relevantProperties = filterPropertiesWithOverlapInChildren(relevantProperties, groupId, artifactId, result, configuredToChangeManagedDependency);
                relevantProperties = filterPropertiesWithOverlapInParents(relevantProperties, groupId, artifactId, result, configuredToChangeManagedDependency, ctx);
                // Also check sibling modules for overlapping property usage
                MavenResolutionResult current = result;
                while (current.parentPomIsProjectPom()) {
                    current = requireNonNull(current.getParent());
                    relevantProperties = filterPropertiesWithOverlapInChildren(relevantProperties, groupId, artifactId, current, configuredToChangeManagedDependency);
                }
                return relevantProperties;
            }

            @SuppressWarnings("ConstantConditions")
            private String resolveSemverVersion(ExecutionContext ctx, String groupId, String artifactId, @Nullable String currentVersion) throws MavenDownloadingException {
                if (versionComparator == null) {
                    return newVersion;
                }
                MavenMetadata mavenMetadata = metadataFailures.insertRows(ctx, () -> downloadMetadata(groupId, artifactId, ctx));
                return latestMatching(versionComparator, currentVersion, mavenMetadata.getVersioning().getVersions());
            }

            private void storeParentPomProperty(@Nullable MavenResolutionResult parent, String propertyName, String newValue, Accumulator acc) {
                if (parent == null) {
                    return;
                }
                Pom pom = parent.getPom().getRequested();
                if (pom.getSourcePath() == null) {
                    return;
                }
                if (pom.getProperties().containsKey(propertyName)) {
                    acc.getPomProperties().add(new PomProperty(pom.getSourcePath(), propertyName, newValue));
                    return;
                }
                storeParentPomProperty(parent.getParent(), propertyName, newValue, acc);
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        MavenVisitor<ExecutionContext> pomWithModel = new MavenVisitor<ExecutionContext>() {
            @Nullable
            final VersionComparator versionComparator = newVersion != null ? Semver.validate(newVersion, versionPattern).getValue() : null;
            private final Map<String, List<String>> availableVersionsByArtifact = new HashMap<>();
            private Set<String> safeVersionPlaceholdersToChange = new HashSet<>();
            private final String effectiveNewGroupId = renamedGroupId(oldGroupId);
            private final String effectiveNewArtifactId = renamedArtifactId(oldArtifactId);
            private final boolean dedupeEnabled = !effectiveNewGroupId.equals(oldGroupId) || !effectiveNewArtifactId.equals(oldArtifactId);
            private List<ResolvedDependency> existingNewDirectDependencies = new ArrayList<>();
            private List<ResolvedDependency> existingOldDirectDependencies = new ArrayList<>();
            private final boolean configuredToOverrideManagedVersion = overrideManagedVersion != null && overrideManagedVersion; // False by default
            private final boolean configuredToChangeManagedDependency = changeManagedDependency == null || changeManagedDependency;  // True by default

            @Override
            public Xml visitDocument(Xml.Document document, ExecutionContext ctx) {
                if (dedupeEnabled) {
                    existingNewDirectDependencies = directDependencies(effectiveNewGroupId, effectiveNewArtifactId);
                    existingOldDirectDependencies = directDependencies(oldGroupId, oldArtifactId);
                }
                safeVersionPlaceholdersToChange = getSafeVersionPlaceholdersToChange(oldGroupId, oldArtifactId, ctx);
                if (configuredToChangeManagedDependency) {
                    doAfterVisit(new ChangeManagedDependencyGroupIdAndArtifactId(
                            oldGroupId, oldArtifactId,
                            newGroupId,
                            newArtifactId,
                            newVersion, versionPattern).getVisitor());
                }
                // Without a direct dependency on the old coordinates the new ones are only reachable
                // transitively, so excluding them could strip something the excluding dependency needs.
                if ((newGroupId != null || newArtifactId != null) &&
                        !directDependencies(oldGroupId, oldArtifactId).isEmpty()) {
                    doAfterVisit(new MavenVisitor<ExecutionContext>() {
                        @Override
                        public Xml visitTag(Xml.Tag tag, ExecutionContext ctx) {
                            if (Boolean.FALSE.equals(changePluginDependencies) && isPluginDependencyTag()) {
                                return tag;
                            }
                            Xml.Tag t = (Xml.Tag) super.visitTag(tag, ctx);
                            if (!"exclusions".equals(t.getName())) {
                                return t;
                            }
                            Xml.Tag withNewExclusion = withNewExclusion(t, getCursor().getParentOrThrow(), ctx);
                            if (withNewExclusion != t) {
                                maybeUpdateModel();
                            }
                            return withNewExclusion;
                        }
                    });
                }
                return super.visitDocument(document, ctx);
            }

            @Override
            public Xml visitTag(Xml.Tag tag, ExecutionContext ctx) {
                if (Boolean.FALSE.equals(changePluginDependencies) && isPluginDependencyTag()) {
                    return tag;
                }
                Xml.Tag t = (Xml.Tag) super.visitTag(tag, ctx);

                // Update version properties in parent POMs based on scanner results
                if (isPropertyTag()) {
                    Path pomSourcePath = getResolutionResult().getPom().getRequested().getSourcePath();
                    for (PomProperty prop : acc.getPomProperties()) {
                        if (!prop.getPomFilePath().equals(pomSourcePath) || !prop.getPropertyName().equals(tag.getName())) {
                            continue;
                        }
                        Optional<String> value = tag.getValue();
                        if (!value.isPresent() || !value.get().equals(prop.getNewValue())) {
                            doAfterVisit(new ChangeTagValueVisitor<>(tag, prop.getNewValue()));
                            maybeUpdateModel();
                        }
                        break;
                    }
                    return t;
                }

                boolean isOldDependencyTag = isDependencyTag(oldGroupId, oldArtifactId);
                boolean isNewDependencyTag = dedupeEnabled && isDependencyTag(effectiveNewGroupId, effectiveNewArtifactId);
                if (isOldDependencyTag && !isNewDependencyTag && renamedOldTagWouldDuplicate(t)) {
                    doAfterVisit(new RemoveContentVisitor<>(tag, true, true));
                    maybeUpdateModel();
                    return t;
                }
                Scope survivingScope = isNewDependencyTag ? scopeOfSurvivorOfRemovedOldDependency(t) : null;
                boolean isSurvivingNewDependencyTag = survivingScope != null && newVersion != null;
                if (survivingScope != null && survivingScope != scopeOf(t)) {
                    Xml.Tag scopeTag = t.getChild("scope").orElseThrow(NoSuchElementException::new);
                    t = (Xml.Tag) (survivingScope == Scope.Compile ?
                            new RemoveContentVisitor<>(scopeTag, false, true).visitNonNull(t, ctx) :
                            new ChangeTagValueVisitor<>(scopeTag, survivingScope.name().toLowerCase()).visitNonNull(t, ctx));
                    maybeUpdateModel();
                }
                boolean isPluginDependency = isPluginDependencyTag(oldGroupId, oldArtifactId);
                boolean isAnnotationProcessorPath = isAnnotationProcessorPathTag(oldGroupId, oldArtifactId);
                boolean deferUpdate = false;
                if (isOldDependencyTag || isPluginDependency || isAnnotationProcessorPath || isSurvivingNewDependencyTag) {
                    if (newVersion != null) {
                        String currentVersionValue = t.getChildValue("version").orElse(null);
                        if (isImplicitlyDefinedVersionProperty(currentVersionValue)) {
                            return t;
                        }
                    }

                    String groupId = newGroupId;
                    if (groupId != null) {
                        t = (Xml.Tag) new ChangeTagValueVisitor<>(t.getChild("groupId").orElse(null), groupId).visitNonNull(t, ctx);
                    } else {
                        groupId = t.getChildValue("groupId").orElseThrow(NoSuchElementException::new);
                    }
                    String artifactId = newArtifactId;
                    if (artifactId != null) {
                        t = (Xml.Tag) new ChangeTagValueVisitor<>(t.getChild("artifactId").orElse(null), artifactId).visitNonNull(t, ctx);
                    } else {
                        artifactId = t.getChildValue("artifactId").orElseThrow(NoSuchElementException::new);
                    }

                    String currentVersion = t.getChildValue("version").orElse(null);
                    if (newVersion != null) {
                        try {
                            String resolvedNewVersion = resolveSemverVersion(ctx, groupId, artifactId, currentVersion);
                            Optional<Xml.Tag> scopeTag = t.getChild("scope");
                            Scope scope = scopeTag.map(xml -> Scope.fromName(xml.getValue().orElse("compile"))).orElse(Scope.Compile);
                            Optional<Xml.Tag> versionTag = t.getChild("version");

                            boolean versionTagPresent = versionTag.isPresent();
                            // dependencyManagement does not apply to plugin dependencies or annotation processor paths
                            boolean oldDependencyDefinedManaged = isOldDependencyTag && canAffectManagedDependency(getResolutionResult(), scope, oldGroupId, oldArtifactId);
                            boolean newDependencyManaged = (isOldDependencyTag || isSurvivingNewDependencyTag) && isDependencyManaged(scope, groupId, artifactId);
                            if (versionTagPresent) {
                                // If the previous dependency had a version but the new artifact is managed, removed the version tag.
                                if (!configuredToOverrideManagedVersion && newDependencyManaged || (oldDependencyDefinedManaged && configuredToChangeManagedDependency)) {
                                    t = (Xml.Tag) new RemoveContentVisitor<>(versionTag.get(), false, true).visit(t, ctx);
                                } else {
                                    String versionTagValue = t.getChildValue("version").orElse(null);
                                    if (versionTagValue == null || !safeVersionPlaceholdersToChange.contains(versionTagValue)) {
                                        t = (Xml.Tag) new ChangeTagValueVisitor<>(versionTag.get(), resolvedNewVersion).visitNonNull(t, ctx);
                                    } else {
                                        t = changeChildTagValue(t, "version", resolvedNewVersion, ctx);
                                    }
                                }
                            } else if (configuredToOverrideManagedVersion || (!newDependencyManaged && !(oldDependencyDefinedManaged && configuredToChangeManagedDependency))) {
                                // If the version is not present, add the version if we are explicitly overriding a managed version or if no managed version exists.
                                Xml.Tag newVersionTag = Xml.Tag.build("<version>" + resolvedNewVersion + "</version>");
                                //noinspection ConstantConditions
                                t = (Xml.Tag) new AddToTagVisitor<ExecutionContext>(t, newVersionTag, new MavenTagInsertionComparator(t.getChildren())).visitNonNull(t, ctx, getCursor().getParent());
                            } else if (!newDependencyManaged) {
                                // We leave it up to the managed dependency update to call `maybeUpdateModel()` instead to avoid interim dependency resolution failure
                                deferUpdate = true;
                            }
                        } catch (MavenDownloadingException e) {
                            if (isGlobPattern()) {
                                return tag;
                            }
                            return e.warn(tag);
                        }
                    }

                    if (t != tag && !deferUpdate) {
                        maybeUpdateModel();
                    }
                }

                //noinspection ConstantConditions
                return t;
            }

            private List<ResolvedDependency> directDependencies(String groupId, String artifactId) {
                List<ResolvedDependency> direct = new ArrayList<>();
                for (ResolvedDependency rd : findDependencies(groupId, artifactId)) {
                    if (rd.isDirect()) {
                        direct.add(rd);
                    }
                }
                return direct;
            }

            private boolean renamedOldTagWouldDuplicate(Xml.Tag oldTag) {
                String groupId = renamedGroupId(oldTag.getChildValue("groupId").orElse(null));
                String artifactId = renamedArtifactId(oldTag.getChildValue("artifactId").orElse(null));
                for (ResolvedDependency rd : existingNewDirectDependencies) {
                    if (Objects.equals(groupId, rd.getGroupId()) &&
                            Objects.equals(artifactId, rd.getArtifactId()) &&
                            sameClassifierAndType(oldTag, rd) &&
                            widestScope(scopeOf(oldTag), scopeOf(rd)) != null) {
                        return true;
                    }
                }
                return false;
            }

            // Maven requires groupId:artifactId:type:classifier to be unique whatever the scope, so the survivor
            // takes on the widest scope of the declarations folded into it
            private @Nullable Scope scopeOfSurvivorOfRemovedOldDependency(Xml.Tag newTag) {
                String newTagGroupId = newTag.getChildValue("groupId").orElse(null);
                String newTagArtifactId = newTag.getChildValue("artifactId").orElse(null);
                Scope survivingScope = null;
                for (ResolvedDependency rd : existingOldDirectDependencies) {
                    if (Objects.equals(newTagGroupId, renamedGroupId(rd.getGroupId())) &&
                            Objects.equals(newTagArtifactId, renamedArtifactId(rd.getArtifactId())) &&
                            sameClassifierAndType(newTag, rd)) {
                        Scope widest = widestScope(survivingScope == null ? scopeOf(newTag) : survivingScope, scopeOf(rd));
                        if (widest != null) {
                            survivingScope = widest;
                        }
                    }
                }
                return survivingScope;
            }

            private boolean sameClassifierAndType(Xml.Tag tag, ResolvedDependency rd) {
                return Objects.equals(emptyToNull(tag.getChildValue("classifier").orElse(null)), emptyToNull(rd.getClassifier())) &&
                        tag.getChildValue("type").orElse("jar").equals(rd.getType());
            }

            private Scope scopeOf(Xml.Tag tag) {
                return Scope.fromName(tag.getChildValue("scope").orElse(null));
            }

            private Scope scopeOf(ResolvedDependency rd) {
                return Scope.fromName(rd.getRequested().getScope());
            }

            private @Nullable Scope widestScope(Scope a, Scope b) {
                if (a == b) {
                    return a;
                }
                List<Scope> classpathScopes = Arrays.asList(Scope.Compile, Scope.Provided, Scope.Runtime, Scope.Test);
                if (!classpathScopes.contains(a) || !classpathScopes.contains(b)) {
                    return null;
                }
                if (a == Scope.Test) {
                    return b;
                }
                // provided and runtime only overlap on the test classpath
                return b == Scope.Test ? a : Scope.Compile;
            }

            private @Nullable String renamedGroupId(@Nullable String fallback) {
                return newGroupId != null ? newGroupId : fallback;
            }

            private @Nullable String renamedArtifactId(@Nullable String fallback) {
                return newArtifactId != null ? newArtifactId : fallback;
            }

            private @Nullable String emptyToNull(@Nullable String value) {
                return isBlank(value) ? null : value;
            }

            private boolean isDependencyManaged(Scope scope, String groupId, String artifactId) {
                MavenResolutionResult result = getResolutionResult();
                for (ResolvedManagedDependency managedDependency : result.getPom().getDependencyManagement()) {
                    if (groupId.equals(managedDependency.getGroupId()) && artifactId.equals(managedDependency.getArtifactId())) {
                        return scopeIsManagedBy(scope, managedDependency.getScope());
                    }
                }
                return false;
            }

            // A managed version applies whenever coordinates match regardless of scope, so an identical scope
            // qualifies; isInClasspathOf alone wrongly returns false for provided/provided and test/test.
            private boolean scopeIsManagedBy(Scope dependencyScope, @Nullable Scope managedScope) {
                return managedScope == null || dependencyScope == managedScope || dependencyScope.isInClasspathOf(managedScope);
            }

            private boolean canAffectManagedDependency(MavenResolutionResult result, Scope scope, String groupId, String artifactId) {
                // We're only going to be able to affect managed dependencies that are either direct or are brought in as direct via a local parent
                // `ChangeManagedDependencyGroupIdAndArtifactId` cannot manipulate BOM imported managed dependencies nor direct dependencies from remote parents
                Pom requestedPom = result.getPom().getRequested();
                for (ManagedDependency requestedManagedDependency : requestedPom.getDependencyManagement()) {
                    if (matchesGlob(requestedManagedDependency.getGroupId(), groupId) && matchesGlob(requestedManagedDependency.getArtifactId(), artifactId)) {
                        if (requestedManagedDependency instanceof ManagedDependency.Defined) {
                            return scopeIsManagedBy(scope, Scope.fromName(((ManagedDependency.Defined) requestedManagedDependency).getScope()));
                        }
                    }
                }
                if (result.parentPomIsProjectPom() && result.getParent() != null) {
                    return canAffectManagedDependency(result.getParent(), scope, groupId, artifactId);
                }
                return false;
            }

            private Set<String> getSafeVersionPlaceholdersToChange(String groupId, String artifactId, ExecutionContext ctx) {
                MavenResolutionResult result = getResolutionResult();
                ResolvedPom resolvedPom = result.getPom();
                Pom requestedPom = resolvedPom.getRequested();
                Set<String> relevantProperties = requestedPom.getDependencies().stream()
                        .filter(d -> isProperty(d.getVersion()) &&
                                matchesGlob(resolvedPom.getValue(d.getGroupId()), groupId) &&
                                matchesGlob(resolvedPom.getValue(d.getArtifactId()), artifactId))
                        .map(Dependency::getVersion)
                        .collect(toSet());
                relevantProperties = filterPropertiesWithOverlapInDependencies(relevantProperties, groupId, artifactId, requestedPom, resolvedPom, configuredToChangeManagedDependency);
                relevantProperties = filterPropertiesWithOverlapInChildren(relevantProperties, groupId, artifactId, result, configuredToChangeManagedDependency);
                relevantProperties = filterPropertiesWithOverlapInParents(relevantProperties, groupId, artifactId, result, configuredToChangeManagedDependency, ctx);
                // Also check sibling modules for overlapping property usage
                MavenResolutionResult current = result;
                while (current.parentPomIsProjectPom()) {
                    current = requireNonNull(current.getParent());
                    relevantProperties = filterPropertiesWithOverlapInChildren(relevantProperties, groupId, artifactId, current, configuredToChangeManagedDependency);
                }
                return relevantProperties;
            }


            @SuppressWarnings("ConstantConditions")
            private String resolveSemverVersion(ExecutionContext ctx, String groupId, String artifactId, @Nullable String currentVersion) throws MavenDownloadingException {
                if (versionComparator == null) {
                    return newVersion;
                }
                String key = groupId + ':' + artifactId;
                List<String> versions = availableVersionsByArtifact.get(key);
                if (versions == null) {
                    MavenMetadata mavenMetadata = metadataFailures.insertRows(ctx, () -> downloadMetadata(groupId, artifactId, ctx));
                    versions = mavenMetadata.getVersioning().getVersions();
                    availableVersionsByArtifact.put(key, versions);
                }
                return latestMatching(versionComparator, currentVersion, versions);
            }
        };
        PomWithoutModelVisitor pomWithoutModel = new PomWithoutModelVisitor();
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return pomWithModel.isAcceptable(sourceFile, ctx) || pomWithoutModel.isAcceptable(sourceFile, ctx);
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                return pomWithoutModel.visit(pomWithModel.visit(tree, ctx, getCursor()), ctx, getCursor());
            }
        };
    }

    private String latestMatching(VersionComparator versionComparator, @Nullable String currentVersion, List<String> versions) {
        String finalCurrentVersion = currentVersion != null ? currentVersion : newVersion;
        List<String> availableVersions = new ArrayList<>();
        for (String v : versions) {
            if (versionComparator.isValid(finalCurrentVersion, v)) {
                availableVersions.add(v);
            }
        }
        return availableVersions.isEmpty() ? newVersion : max(availableVersions, versionComparator);
    }

    private Xml.Tag withNewExclusion(Xml.Tag exclusions, Cursor parent, ExecutionContext ctx) {
        boolean hasOldExclusion = exclusions.getChildren("exclusion").stream()
                .anyMatch(e -> matchesGlob(e.getChildValue("groupId").orElse(null), oldGroupId) &&
                               matchesGlob(e.getChildValue("artifactId").orElse(null), oldArtifactId));
        if (!hasOldExclusion) {
            return exclusions;
        }
        String effectiveNewGroupId = newGroupId != null ? newGroupId : oldGroupId;
        String effectiveNewArtifactId = newArtifactId != null ? newArtifactId : oldArtifactId;
        boolean hasNewExclusion = exclusions.getChildren("exclusion").stream()
                .anyMatch(e -> effectiveNewGroupId.equals(e.getChildValue("groupId").orElse(null)) &&
                               effectiveNewArtifactId.equals(e.getChildValue("artifactId").orElse(null)));
        if (hasNewExclusion) {
            return exclusions;
        }
        return (Xml.Tag) new AddToTagVisitor<>(exclusions, Xml.Tag.build(
                "<exclusion>\n" +
                "<groupId>" + effectiveNewGroupId + "</groupId>\n" +
                "<artifactId>" + effectiveNewArtifactId + "</artifactId>\n" +
                "</exclusion>"))
                .visitNonNull(exclusions, ctx, parent);
    }

    private static final XPathMatcher DEPENDENCY_MATCHER = new XPathMatcher("/project/dependencies/dependency");
    private static final XPathMatcher PROFILE_DEPENDENCY_MATCHER = new XPathMatcher("/project/profiles/profile/dependencies/dependency");
    private static final XPathMatcher MANAGED_DEPENDENCY_MATCHER = new XPathMatcher("/project/dependencyManagement/dependencies/dependency");
    private static final XPathMatcher PROFILE_MANAGED_DEPENDENCY_MATCHER = new XPathMatcher("/project/profiles/profile/dependencyManagement/dependencies/dependency");
    private static final XPathMatcher PLUGIN_DEPENDENCY_MATCHER = new XPathMatcher("//plugins/plugin/dependencies/dependency");
    private static final XPathMatcher ANNOTATION_PROCESSOR_PATH_MATCHER = new XPathMatcher("//annotationProcessorPaths/path");

    /**
     * Changes a `pom.xml` that has no Maven model, because its parent or one of its dependencies could not be resolved
     * when it was parsed. Without a model only literal coordinates can be matched and properties can't be evaluated:
     * a declared version is replaced with the new one, and a dependency without one is left to the dependency
     * management that sets it. The `MavenVisitor` matchers are not reused because they are package-private, which
     * fails when a recipe jar ships this class but the host loads `MavenVisitor`.
     */
    private class PomWithoutModelVisitor extends XmlIsoVisitor<ExecutionContext> {
        @Nullable
        private final VersionComparator versionComparator = newVersion != null ? Semver.validate(newVersion, versionPattern).getValue() : null;

        private final Map<String, List<String>> availableVersionsByArtifact = new HashMap<>();

        @Override
        public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
            return sourceFile instanceof Xml.Document &&
                   sourceFile.getSourcePath().endsWith("pom.xml") &&
                   !isUnderSourceDirectory(sourceFile.getSourcePath()) &&
                   !sourceFile.getMarkers().findFirst(MavenResolutionResult.class).isPresent();
        }

        /**
         * A `pom.xml` under `src/main`, `src/test` or `src/it` is a test fixture or an integration test project rather
         * than a module of the build.
         */
        private boolean isUnderSourceDirectory(Path sourcePath) {
            String previous = null;
            for (Path element : sourcePath) {
                String name = element.toString();
                if ("src".equals(previous) && ("main".equals(name) || "test".equals(name) || "it".equals(name))) {
                    return true;
                }
                previous = name;
            }
            return false;
        }

        @Override
        public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
            boolean pluginDependency = "dependency".equals(tag.getName()) && PLUGIN_DEPENDENCY_MATCHER.matches(getCursor());
            if (pluginDependency && Boolean.FALSE.equals(changePluginDependencies)) {
                return tag;
            }
            Xml.Tag t = super.visitTag(tag, ctx);
            if ("exclusions".equals(t.getName())) {
                return withNewExclusion(t, getCursor().getParentOrThrow(), ctx);
            }
            if (!"dependency".equals(t.getName()) && !"path".equals(t.getName()) ||
                !matchesGlob(t.getChildValue("groupId").orElse(null), oldGroupId) ||
                !matchesGlob(t.getChildValue("artifactId").orElse(null), oldArtifactId) ||
                !(pluginDependency || isDependencyOrPath())) {
                return t;
            }
            if (newGroupId != null) {
                t = t.withChildValue("groupId", newGroupId);
            }
            if (newArtifactId != null) {
                t = t.withChildValue("artifactId", newArtifactId);
            }
            if (newVersion == null) {
                return t;
            }
            String groupId = t.getChildValue("groupId").orElse(oldGroupId);
            String artifactId = t.getChildValue("artifactId").orElse(oldArtifactId);
            String currentVersion = t.getChildValue("version").orElse(null);
            try {
                if (currentVersion == null) {
                    // the management of the old coordinates is kept, so nothing manages the new ones
                    if (Boolean.TRUE.equals(overrideManagedVersion) || Boolean.FALSE.equals(changeManagedDependency)) {
                        return (Xml.Tag) new AddToTagVisitor<>(t, Xml.Tag.build("<version>" + resolveVersion(groupId, artifactId, null, ctx) + "</version>"),
                                new MavenTagInsertionComparator(t.getChildren())).visitNonNull(t, ctx, getCursor().getParentOrThrow());
                    }
                    return t;
                }
                // a property may be inherited or shared with other dependencies, so the dependency gets a literal version
                return t.withChildValue("version", resolveVersion(groupId, artifactId,
                        ResolvedPom.placeholderHelper.hasPlaceholders(currentVersion) ? null : currentVersion, ctx));
            } catch (MavenDownloadingException e) {
                return isGlobPattern() ? tag : e.warn(tag);
            }
        }

        private boolean isDependencyOrPath() {
            Cursor cursor = getCursor();
            if (MANAGED_DEPENDENCY_MATCHER.matches(cursor) || PROFILE_MANAGED_DEPENDENCY_MATCHER.matches(cursor)) {
                return !Boolean.FALSE.equals(changeManagedDependency);
            }
            return DEPENDENCY_MATCHER.matches(cursor) || PROFILE_DEPENDENCY_MATCHER.matches(cursor) ||
                   ANNOTATION_PROCESSOR_PATH_MATCHER.matches(cursor);
        }

        private String resolveVersion(String groupId, String artifactId, @Nullable String currentVersion, ExecutionContext ctx) throws MavenDownloadingException {
            if (versionComparator == null) {
                return newVersion;
            }
            String key = groupId + ':' + artifactId;
            List<String> versions = availableVersionsByArtifact.get(key);
            if (versions == null) {
                MavenExecutionContextView mctx = MavenExecutionContextView.view(ctx);
                versions = metadataFailures.insertRows(ctx, () -> new MavenPomDownloader(emptyMap(), ctx, mctx.getSettings(), mctx.getActiveProfiles())
                        .downloadMetadata(new GroupArtifact(groupId, artifactId), null, emptyList())).getVersioning().getVersions();
                availableVersionsByArtifact.put(key, versions);
            }
            return latestMatching(versionComparator, currentVersion, versions);
        }
    }

    @Value
    public static class Accumulator {
        Set<PomProperty> pomProperties = new HashSet<>();
    }

    @Value
    public static class PomProperty {
        Path pomFilePath;
        String propertyName;
        String newValue;
    }
}
