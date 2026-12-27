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
import org.openrewrite.marker.Markup;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.trait.MavenDependency;
import org.openrewrite.maven.trait.MavenProperty;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.ChangeTagValueVisitor;
import org.openrewrite.xml.RemoveContentVisitor;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.*;

import static java.util.Collections.emptyMap;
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
            return new MavenIsoVisitor<ExecutionContext>() {
                @Override
                public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                    MavenResolutionResult result = getResolutionResult();
                    for (ResolvedManagedDependency managed : result.getPom().getDependencyManagement()) {
                        if (matchesGlob(managed.getGroupId(), oldGroupId) && matchesGlob(managed.getArtifactId(), oldArtifactId)) {
                            ResolvedGroupArtifactVersion bomGav = managed.getBomGav();
                            @Nullable GroupArtifactVersion managingPom = bomGav != null ? bomGav.asGroupArtifactVersion() :
                                    declaringProjectPom(result, managed.getRequested());
                            if (managingPom != null) {
                                acc.managedOldDependenciesByPom
                                        .computeIfAbsent(result.getPom().getGav().asGroupArtifactVersion(), k -> new HashMap<>())
                                        .put(new GroupArtifactClassifierType(managed.getGroupId(), managed.getArtifactId(),
                                                managed.getClassifier(), managed.getType()), managingPom);
                            }
                        }
                    }
                    return document;
                }

                private @Nullable GroupArtifactVersion declaringProjectPom(MavenResolutionResult result, ManagedDependency requested) {
                    for (MavenResolutionResult current = result; current != null; current = current.getParent()) {
                        Pom pom = current.getPom().getRequested();
                        if (pom.getDependencyManagement().contains(requested) || pom.getProfiles().stream().anyMatch(profile ->
                                profile.isActive(result.getPom().getActiveProfiles()) && profile.getDependencyManagement().contains(requested))) {
                            return current.getPom().getGav().asGroupArtifactVersion();
                        }
                    }
                    return null;
                }
            };
        }
        final VersionComparator versionComparator = Semver.validate(newVersion, versionPattern).getValue();
        if (versionComparator == null) {
            return TreeVisitor.noop();
        }
        return new MavenIsoVisitor<ExecutionContext>() {
            final boolean configuredToChangeManagedDependency = changeManagedDependency == null || changeManagedDependency;
            private final MavenDependency.Matcher oldDeclarations = new MavenDependency.Matcher()
                    .groupId(oldGroupId).artifactId(oldArtifactId).pluginDependencies().annotationProcessorPaths();

            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                if (Boolean.FALSE.equals(changePluginDependencies) && isPluginDependencyTag()) {
                    return tag;
                }
                MavenDependency old = oldDeclarations.get(getCursor()).orElse(null);
                String currentVersion = old == null ? null : old.getDeclaredVersion();
                if (old == null || old.getVersionProperty() == null || isImplicitlyDefinedVersionProperty(currentVersion)) {
                    return super.visitTag(tag, ctx);
                }
                String propertyName = old.getVersionProperty();
                if (getResolutionResult().getPom().getRequested().getProperties().containsKey(propertyName)) {
                    return super.visitTag(tag, ctx);
                }
                // Property is inherited from a parent POM; check if it is safe to change
                Set<String> safeProperties = getSafeVersionPlaceholdersToChange(oldGroupId, oldArtifactId, ctx);
                if (!safeProperties.contains(currentVersion)) {
                    return super.visitTag(tag, ctx);
                }
                try {
                    String groupId = Optional.ofNullable(newGroupId).orElse(Optional.ofNullable(old.getDeclaredGroupId()).orElse(oldGroupId));
                    String artifactId = Optional.ofNullable(newArtifactId).orElse(Optional.ofNullable(old.getDeclaredArtifactId()).orElse(oldArtifactId));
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

            private String resolveSemverVersion(ExecutionContext ctx, String groupId, String artifactId, @Nullable String currentVersion) throws MavenDownloadingException {
                return VersionSelector.of(newVersion, versionPattern, metadataFailures)
                        .require(new GroupArtifact(groupId, artifactId), getResolutionResult().getPom().getValue(currentVersion),
                                pomDownloader(ctx), getResolutionResult().getPom().getRepositories(), ctx);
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
                    acc.pomProperties.add(new PomProperty(pom.getSourcePath(), propertyName, newValue));
                    return;
                }
                storeParentPomProperty(parent.getParent(), propertyName, newValue, acc);
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return new MavenVisitor<ExecutionContext>() {
            private Set<String> safeVersionPlaceholdersToChange = new HashSet<>();
            private final String effectiveNewGroupId = renamedGroupId(oldGroupId);
            private final String effectiveNewArtifactId = renamedArtifactId(oldArtifactId);
            private final boolean dedupeEnabled = !effectiveNewGroupId.equals(oldGroupId) || !effectiveNewArtifactId.equals(oldArtifactId);
            private final MavenDependency.Matcher oldDeclarations = new MavenDependency.Matcher()
                    .groupId(oldGroupId).artifactId(oldArtifactId).pluginDependencies().annotationProcessorPaths();
            private final MavenProperty.Matcher properties = new MavenProperty.Matcher().matchProfiles(false);
            private final MavenDependency.Matcher newDependencies = new MavenDependency.Matcher()
                    .groupId(effectiveNewGroupId).artifactId(effectiveNewArtifactId);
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
                            boolean hasOldExclusion = t.getChildren("exclusion").stream()
                                    .anyMatch(e -> matchesGlob(e.getChildValue("groupId").orElse(null), oldGroupId) &&
                                                   matchesGlob(e.getChildValue("artifactId").orElse(null), oldArtifactId));
                            if (!hasOldExclusion) {
                                return t;
                            }
                            boolean hasNewExclusion = t.getChildren("exclusion").stream()
                                    .anyMatch(e -> effectiveNewGroupId.equals(e.getChildValue("groupId").orElse(null)) &&
                                                   effectiveNewArtifactId.equals(e.getChildValue("artifactId").orElse(null)));
                            if (!hasNewExclusion) {
                                t = (Xml.Tag) new AddToTagVisitor<>(t, Xml.Tag.build(
                                        "<exclusion>\n" +
                                                "<groupId>" + effectiveNewGroupId + "</groupId>\n" +
                                                "<artifactId>" + effectiveNewArtifactId + "</artifactId>\n" +
                                                "</exclusion>"))
                                        .visitNonNull(t, ctx, getCursor().getParentOrThrow());
                                maybeUpdateModel();
                            }
                            return t;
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
                Optional<MavenProperty> property = properties.get(getCursor());
                if (property.isPresent()) {
                    Path pomSourcePath = getResolutionResult().getPom().getRequested().getSourcePath();
                    for (PomProperty prop : acc.pomProperties) {
                        if (!prop.getPomFilePath().equals(pomSourcePath) ||
                            !prop.getPropertyName().equals(property.get().getName())) {
                            continue;
                        }
                        Xml.Tag changed = property.get().withValue(prop.getNewValue()).getTree();
                        if (changed != tag) {
                            maybeUpdateModel();
                        }
                        return changed;
                    }
                    return t;
                }

                Cursor cursor = new Cursor(getCursor().getParentOrThrow(), t);
                Optional<MavenDependency> old = oldDeclarations.get(cursor);
                boolean isOldDependencyTag = old.filter(d -> !d.isPluginDependency() && !d.isAnnotationProcessorPath()).isPresent();
                Optional<MavenDependency> existingNew = dedupeEnabled ? newDependencies.get(cursor) : Optional.empty();
                boolean isNewDependencyTag = existingNew.isPresent();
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
                Optional<MavenDependency> matched = old.isPresent() ? old :
                        isSurvivingNewDependencyTag ? existingNew : Optional.empty();
                if (matched.isPresent()) {
                    // The scope may have just changed, so the declaration wraps the current tag
                    MavenDependency declaration = new MavenDependency(new Cursor(getCursor().getParentOrThrow(), t),
                            matched.get().getResolvedDependency());
                    if (newVersion != null && isImplicitlyDefinedVersionProperty(declaration.getDeclaredVersion())) {
                        return t;
                    }
                    boolean unmanagedAfterRename = false;
                    if (newVersion == null && isOldDependencyTag && declaration.getDeclaredVersion() == null) {
                        ResolvedManagedDependency managed = findManagedDependency(t);
                        unmanagedAfterRename = managed != null && !isManagedAfterRename(managed);
                    }

                    String groupId = newGroupId;
                    if (groupId != null) {
                        declaration = declaration.withDeclaredGroupId(groupId);
                    } else {
                        groupId = requireNonNull(declaration.getDeclaredGroupId());
                    }
                    String artifactId = newArtifactId;
                    if (artifactId != null) {
                        declaration = declaration.withDeclaredArtifactId(artifactId);
                    } else {
                        artifactId = requireNonNull(declaration.getDeclaredArtifactId());
                    }
                    t = declaration.getTree();
                    if (unmanagedAfterRename && !isGlobPattern()) {
                        // Renamed anyway, as a later recipe in the run, such as a Spring Boot upgrade, may manage it
                        t = Markup.warn(t, new IllegalStateException(String.format(
                                "Nothing manages the version of %s:%s and no newVersion is set",
                                effectiveNewGroupId, effectiveNewArtifactId)));
                    }

                    String currentVersion = declaration.getDeclaredVersion();
                    if (newVersion != null) {
                        try {
                            Scope scope = Scope.fromName(t.getChildValue("scope").orElse("compile"));
                            // dependencyManagement does not apply to plugin dependencies or annotation processor paths
                            boolean oldDependencyDefinedManaged = isOldDependencyTag && canAffectManagedDependency(getResolutionResult(), scope, oldGroupId, oldArtifactId);
                            boolean newDependencyManaged = (isOldDependencyTag || isSurvivingNewDependencyTag) && isDependencyManaged(scope, groupId, artifactId);
                            if (t.getChild("version").isPresent()) {
                                // If the previous dependency had a version but the new artifact is managed, removed the version tag.
                                if (!configuredToOverrideManagedVersion && newDependencyManaged || (oldDependencyDefinedManaged && configuredToChangeManagedDependency)) {
                                    t = declaration.removeVersion().getTree();
                                } else if (currentVersion == null || !safeVersionPlaceholdersToChange.contains(currentVersion)) {
                                    t = declaration.withDeclaredVersion(resolveSemverVersion(ctx, groupId, artifactId, currentVersion)).getTree();
                                } else {
                                    t = changeChildTagValue(t, "version", resolveSemverVersion(ctx, groupId, artifactId, currentVersion), ctx);
                                }
                            } else if (configuredToOverrideManagedVersion || (!newDependencyManaged && !(oldDependencyDefinedManaged && configuredToChangeManagedDependency))) {
                                // If the version is not present, add the version if we are explicitly overriding a managed version or if no managed version exists.
                                t = declaration.withDeclaredVersion(resolveSemverVersion(ctx, groupId, artifactId, currentVersion)).getTree();
                            }
                        } catch (MavenDownloadingException e) {
                            if (isGlobPattern()) {
                                return tag;
                            }
                            return e.warn(tag);
                        }
                    }

                    if (t != tag) {
                        maybeUpdateModel();
                    }
                }

                //noinspection ConstantConditions
                return t;
            }

            // A direct dependency goes by the coordinates the pom declares. A relocation resolves it to others.
            private List<ResolvedDependency> directDependencies(String groupId, String artifactId) {
                List<ResolvedDependency> direct = new ArrayList<>();
                for (ResolvedDependency rd : findDependencies(rd -> rd.isDirect() &&
                        matchesGlob(declaredGroupId(rd), groupId) && matchesGlob(declaredArtifactId(rd), artifactId))) {
                    direct.add(rd);
                }
                return direct;
            }

            private @Nullable String declaredGroupId(ResolvedDependency rd) {
                String groupId = getResolutionResult().getPom().getValue(rd.getRequested().getGroupId());
                return groupId == null ? rd.getGroupId() : groupId;
            }

            private @Nullable String declaredArtifactId(ResolvedDependency rd) {
                return getResolutionResult().getPom().getValue(rd.getRequested().getArtifactId());
            }

            private boolean renamedOldTagWouldDuplicate(Xml.Tag oldTag) {
                String groupId = renamedGroupId(oldTag.getChildValue("groupId").orElse(null));
                String artifactId = renamedArtifactId(oldTag.getChildValue("artifactId").orElse(null));
                for (ResolvedDependency rd : existingNewDirectDependencies) {
                    if (Objects.equals(groupId, declaredGroupId(rd)) &&
                            Objects.equals(artifactId, declaredArtifactId(rd)) &&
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
                    if (Objects.equals(newTagGroupId, renamedGroupId(declaredGroupId(rd))) &&
                            Objects.equals(newTagArtifactId, renamedArtifactId(declaredArtifactId(rd))) &&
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

            // ChangeManagedDependencyGroupIdAndArtifactId renames the management too, when this repository declares it
            private boolean isManagedAfterRename(ResolvedManagedDependency managed) {
                if (getResolutionResult().getPom().getManagedDependency(renamedGroupId(managed.getGroupId()),
                        renamedArtifactId(managed.getArtifactId()), managed.getType(), managed.getClassifier()) != null) {
                    return true;
                }
                if (!configuredToChangeManagedDependency) {
                    return false;
                }
                GroupArtifactClassifierType key = new GroupArtifactClassifierType(managed.getGroupId(), managed.getArtifactId(),
                        managed.getClassifier(), managed.getType());
                @Nullable GroupArtifactVersion pomGav = getResolutionResult().getPom().getGav().asGroupArtifactVersion();
                // Project POMs may share a GAV, so following the imports can loop
                Set<GroupArtifactVersion> visited = new HashSet<>();
                while (pomGav != null && visited.add(pomGav)) {
                    GroupArtifactVersion managingPom = acc.managedOldDependenciesByPom.getOrDefault(pomGav, emptyMap()).get(key);
                    if (pomGav.equals(managingPom)) {
                        return true;
                    }
                    pomGav = managingPom;
                }
                return false;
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


            private String resolveSemverVersion(ExecutionContext ctx, String groupId, String artifactId, @Nullable String currentVersion) throws MavenDownloadingException {
                return VersionSelector.of(newVersion, versionPattern, metadataFailures)
                        .require(new GroupArtifact(groupId, artifactId), getResolutionResult().getPom().getValue(currentVersion),
                                pomDownloader(ctx), getResolutionResult().getPom().getRepositories(), ctx);
            }
        };
    }

    @Value
    public static class Accumulator {
        Set<PomProperty> pomProperties = new HashSet<>();
        // By POM, the project POM declaring each managed old dependency, or else the BOM it is imported from
        Map<GroupArtifactVersion, Map<GroupArtifactClassifierType, GroupArtifactVersion>> managedOldDependenciesByPom = new HashMap<>();
    }

    @Value
    public static class PomProperty {
        Path pomFilePath;
        String propertyName;
        String newValue;
    }
}
