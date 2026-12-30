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
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.*;
import org.openrewrite.maven.utilities.RetainVersions;
import org.openrewrite.semver.ExactVersion;
import org.openrewrite.semver.LatestIntegration;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.xml.tree.Content;
import org.openrewrite.xml.tree.Xml;

import java.util.*;

import static org.openrewrite.internal.StringUtils.matchesGlob;

@Value
@EqualsAndHashCode(callSuper = false)
public class RemoveRedundantDependencyVersions extends Recipe {
    @Option(displayName = "Group",
            description = "Group glob expression pattern used to match dependencies that should be managed." +
                          "Group is the first part of a dependency coordinate `com.google.guava:guava:VERSION`.",
            example = "com.google.*",
            required = false)
    @Nullable
    String groupPattern;

    @Option(displayName = "Artifact",
            description = "Artifact glob expression pattern used to match dependencies that should be managed." +
                          "Artifact is the second part of a dependency coordinate `com.google.guava:guava:VERSION`.",
            example = "guava*",
            required = false)
    @Nullable
    String artifactPattern;

    @Option(displayName = "Only if versions match",
            description = "Deprecated; use `onlyIfManagedVersionIs` instead. " +
                          "Only remove the explicit version if it exactly matches the managed dependency version. " +
                          "When `false` explicit versions will be removed if they are older than or equal to the managed dependency version. " +
                          "Default `true`.",
            required = false)
    @Nullable
    @Deprecated
    @SuppressWarnings("DeprecatedIsStillUsed")
    Boolean onlyIfVersionsMatch;

    @Option(displayName = "Only if managed version is ...",
            description = "Only remove the explicit version if the managed version has the specified comparative relationship to the explicit version. " +
                          "For example, `gte` will only remove the explicit version if the managed version is the same or newer. " +
                          "Default `eq`.",
            valid = {"ANY", "EQ", "LT", "LTE", "GT", "GTE"},
            required = false)
    @Nullable
    Comparator onlyIfManagedVersionIs;

    @Option(displayName = "Except",
            description = "Accepts a list of GAVs. Dependencies matching a GAV will be ignored by this recipe. " +
                          "GAV versions are ignored if provided.",
            example = "com.jcraft:jsch",
            required = false)
    @Nullable
    List<String> except;

    public RemoveRedundantDependencyVersions(@Nullable String groupPattern, @Nullable String artifactPattern,
                                             @Nullable Comparator onlyIfManagedVersionIs, @Nullable List<String> except) {
        this(groupPattern, artifactPattern, null, onlyIfManagedVersionIs, except);
    }

    @JsonCreator
    private RemoveRedundantDependencyVersions(@Nullable String groupPattern, @Nullable String artifactPattern,
                                             @Nullable Boolean onlyIfVersionsMatch, @Nullable Comparator onlyIfManagedVersionIs,
                                             @Nullable List<String> except) {
        this.groupPattern = groupPattern;
        this.artifactPattern = artifactPattern;
        this.onlyIfVersionsMatch = onlyIfVersionsMatch;
        this.onlyIfManagedVersionIs = onlyIfManagedVersionIs;
        this.except = except;
    }

    public enum Comparator {
        ANY,
        EQ,
        LT,
        LTE,
        GT,
        GTE
    }

    String displayName = "Remove redundant explicit dependency and plugin versions";

    String description = "Remove explicitly-specified dependency/plugin versions when a parent POM's `dependencyManagement`/`pluginManagement` " +
               "specifies the version.";

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = RetainVersions.validate("except", except);
        if (onlyIfVersionsMatch != null && onlyIfManagedVersionIs != null) {
            validated = validated.and(Validated.invalid("onlyIfVersionsMatch", onlyIfVersionsMatch, "is deprecated in favor of onlyIfManagedVersionIs, and they cannot be used together"));
        }
        return validated;
    }

    private Comparator determineComparator() {
        if (onlyIfVersionsMatch != null) {
            return onlyIfVersionsMatch ? Comparator.EQ : Comparator.GTE;
        }
        if (onlyIfManagedVersionIs != null) {
            return onlyIfManagedVersionIs;
        }
        return Comparator.EQ;
    }

    private static final Set<String> REDUNDANT_MANAGED_DEPENDENCY_TAGS = new HashSet<>(Arrays.asList(
            "groupId", "artifactId", "version", "type", "classifier", "scope"));

    /**
     * Whether a managed dependency declares nothing but its coordinates, version and scope, so that another entry
     * with the same coordinates and scope can stand in for it. Exclusions, optional or a systemPath would be lost.
     */
    static boolean declaresOnlyCoordinatesVersionAndScope(Xml.Tag managedDependency) {
        return managedDependency.getChildren().stream()
                .allMatch(t -> REDUNDANT_MANAGED_DEPENDENCY_TAGS.contains(t.getName()));
    }

    /**
     * Removes the explicit version of each dependency in the pom's {@code <dependencies>} whose managed version comes
     * from the given BOM and equals that version, unless it matches a GAV in {@code except}. Managed dependencies and
     * plugins are left alone, since a BOM import never overrides an entry the pom or its parents declare in
     * dependencyManagement and has no say over plugins.
     */
    static TreeVisitor<?, ExecutionContext> versionsManagedByBom(String bomGroupId, String bomArtifactId,
                                                                 @Nullable List<String> except) {
        return new RemoveRedundantDependencyVersions(null, null, null, except)
                .visitor(new GroupArtifact(bomGroupId, bomArtifactId));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return visitor(null);
    }

    private TreeVisitor<?, ExecutionContext> visitor(@Nullable GroupArtifact managedByBom) {
        ArrayList<String> properties = new ArrayList<>();
        Comparator comparator = determineComparator();
        return new MavenIsoVisitor<ExecutionContext>() {
            private @Nullable ResolvedPom parentPom;
            private boolean parentPomResolved;

            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                parentPom = null;
                parentPomResolved = false;
                if (!isModelOfCurrentParent(document)) {
                    return document;
                }
                Xml.Document d = super.visitDocument(document, ctx);
                if (d != document) {
                    d = (Xml.Document) new RemoveEmptyDependenciesTags().visitNonNull(d, ctx);
                    d = (Xml.Document) new RemoveEmptyPluginsTags().visitNonNull(d, ctx);
                    if (!properties.isEmpty() && "jar".equals(getResolutionResult().getPom().getPackaging())) {
                        RemoveUnusedProperties removeUnusedProperties = new RemoveUnusedProperties("(" + String.join("|", properties) + ")");
                        RemoveUnusedProperties.Accumulator acc = removeUnusedProperties.getInitialValue(ctx);
                        removeUnusedProperties.getScanner(acc).visit(d, ctx);
                        d = (Xml.Document) removeUnusedProperties.getVisitor(acc).visitNonNull(d, ctx);
                    }
                    if (comparator != Comparator.EQ) {
                        maybeUpdateModel();
                    }
                }
                return d;
            }

            /**
             * The model keeps the old parent when a pom doesn't resolve with its new one. What the old parent manages
             * says nothing about which versions are redundant now.
             */
            private boolean isModelOfCurrentParent(Xml.Document document) {
                ResolvedPom pom = getResolutionResult().getPom();
                Parent parent = pom.getRequested().getParent();
                String version = document.getRoot().getChild("parent").flatMap(p -> p.getChildValue("version")).orElse(null);
                return parent == null || version == null ||
                       Objects.equals(pom.getValue(version), pom.getValue(parent.getVersion()));
            }

            @Override
            public  Xml.@Nullable Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                if (isDependencyTag()) {
                    ResolvedDependency d = findDependency(tag);
                    if (d != null &&
                            matchesGroup(d) &&
                            matchesArtifact(d) &&
                            matchesVersion(d) &&
                            matchesBom(d) &&
                            isNotExcepted(d.getGroupId(), d.getArtifactId())) {
                        Xml.Tag version = tag.getChild("version").orElse(null);
                        return tag.withContent(withoutVersion(tag, version));
                    }
                } else if (managedByBom == null && isManagedDependencyTag()) {
                    ResolvedManagedDependency managed = findOwnManagedDependency(tag);
                    if (managed != null &&
                            matchesGroup(managed) &&
                            matchesArtifact(managed) &&
                            isNotExcepted(managed.getGroupId(), managed.getArtifactId()) &&
                            isManagedTheSameByParent(tag, managed, ctx)) {
                        return null;
                    }
                } else if (managedByBom == null && isPluginTag()) {
                    if (isManagedPluginTag()) {
                        Xml.Tag version = tag.getChild("version").orElse(null);
                        if (version == null) {
                            // version is not managed here
                            return tag;
                        }
                        Plugin p = findPlugin(tag, getResolutionResult().getPom().getPluginManagement());
                        if (p != null && matchesGroup(p) && matchesArtifact(p) && matchesManagedVersion(p, ctx)) {
                            Set<String> gavTags = new HashSet<>(Arrays.asList("groupId", "artifactId", "version"));
                            if (tag.getChildren().stream().allMatch(t -> gavTags.contains(t.getName()))) {
                                // only the version was specified for this managed plugin, so no need to keep the declaration
                                return null;
                            }
                            // some other element is also declared (executions, configuration, dependencies…), so just remove the version
                            return tag.withContent(withoutVersion(tag, version));
                        }
                    } else {
                        Plugin p = findPlugin(tag, getResolutionResult().getPom().getPlugins());
                        if (p != null && matchesGroup(p) && matchesArtifact(p) && matchesVersion(p)) {
                            Xml.Tag version = tag.getChild("version").orElse(null);
                            return tag.withContent(withoutVersion(tag, version));
                        }
                    }
                }
                return super.visitTag(tag, ctx);
            }

            private @Nullable List<? extends Content> withoutVersion(Xml.Tag tag, Xml.@Nullable Tag version) {
                return ListUtils.map(tag.getContent(), c -> {
                    if (c == version) {
                        Optional<String> value = ((Xml.Tag) c).getValue();
                        if (value.isPresent() && isProperty(value.get())) {
                            properties.addAll(ResolvedPom.placeholderHelper.getPlaceholders(value.get()));
                        }
                        return null;
                    }
                    return c;
                });
            }

            /**
             * Finds the plugin that matches the tag. Unlike {@link MavenVisitor#findPlugin(Xml.Tag)}, it fills in
             * properties in the tag's version, so {@code ${kotlin.version}} matches the plugin's actual version.
             */
            private @Nullable Plugin findPlugin(Xml.Tag tag, List<Plugin> plugins) {
                ResolvedPom pom = getResolutionResult().getPom();
                String tagGroupId = tag.getChildValue("groupId").orElse(Plugin.PLUGIN_DEFAULT_GROUPID);
                String tagArtifactId = tag.getChildValue("artifactId").orElse(null);
                String tagVersion = tag.getChildValue("version").map(pom::getValue).orElse(null);
                for (Plugin plugin : plugins) {
                    if (plugin.getGroupId().equals(tagGroupId) &&
                            plugin.getArtifactId().equals(tagArtifactId) &&
                            (plugin.getVersion() == null || tagVersion == null || tagVersion.equals(pom.getValue(plugin.getVersion())))) {
                        return plugin;
                    }
                }
                return null;
            }

            private boolean matchesGroup(ResolvedManagedDependency d) {
                return StringUtils.isNullOrEmpty(groupPattern) || matchesGlob(d.getGroupId(), groupPattern);
            }

            private boolean matchesGroup(ResolvedDependency d) {
                return StringUtils.isNullOrEmpty(groupPattern) || matchesGlob(d.getGroupId(), groupPattern);
            }

            private boolean matchesGroup(Plugin p) {
                return StringUtils.isNullOrEmpty(groupPattern) || matchesGlob(p.getGroupId(), groupPattern);
            }

            private boolean matchesArtifact(ResolvedManagedDependency d) {
                return StringUtils.isNullOrEmpty(artifactPattern) || matchesGlob(d.getArtifactId(), artifactPattern);
            }

            private boolean matchesArtifact(ResolvedDependency d) {
                return StringUtils.isNullOrEmpty(artifactPattern) || matchesGlob(d.getArtifactId(), artifactPattern);
            }

            private boolean matchesArtifact(Plugin p) {
                return StringUtils.isNullOrEmpty(artifactPattern) || matchesGlob(p.getArtifactId(), artifactPattern);
            }

            /**
             * An absent type means "jar" here. {@link #findManagedDependency(Xml.Tag)} matches any type, so it can
             * return an entry the parent manages for another type.
             */
            private @Nullable ResolvedManagedDependency findOwnManagedDependency(Xml.Tag tag) {
                ResolvedPom pom = getResolutionResult().getPom();
                String groupId = pom.getValue(tag.getChildValue("groupId").orElse(pom.getGroupId()));
                String artifactId = pom.getValue(tag.getChildValue("artifactId").orElse(null));
                if (groupId == null || artifactId == null) {
                    return null;
                }
                return pom.getManagedDependency(groupId, artifactId,
                        pom.getValue(tag.getChildValue("type").orElse(null)),
                        pom.getValue(tag.getChildValue("classifier").orElse(null)));
            }

            /**
             * Whether removing this managed dependency leaves the parent's entry for the same groupId, artifactId,
             * type and classifier in effect, with a version the comparator accepts and the same scope. An entry that
             * also declares exclusions, optional or a systemPath is kept, since removing it would drop those too.
             */
            private boolean isManagedTheSameByParent(Xml.Tag tag, ResolvedManagedDependency d, ExecutionContext ctx) {
                if (d.getRequested().getVersion() == null || !declaresOnlyCoordinatesVersionAndScope(tag)) {
                    return false;
                }
                ResolvedManagedDependency parent = findParentManagedDependency(d, ctx);
                return parent != null &&
                        parent.getVersion() != null &&
                        matchesComparator(parent.getVersion(), d.getRequested().getVersion()) &&
                        parent.getScope() == d.getScope();
            }

            private @Nullable ResolvedManagedDependency findParentManagedDependency(ResolvedManagedDependency d,
                                                                                    ExecutionContext ctx) {
                ResolvedPom parent = resolveParentPom(ctx);
                return parent == null ? null :
                        parent.getManagedDependency(d.getGroupId(), d.getArtifactId(), d.getType(), d.getClassifier());
            }

            private @Nullable ResolvedPom resolveParentPom(ExecutionContext ctx) {
                if (!parentPomResolved) {
                    parentPomResolved = true;
                    MavenResolutionResult mrr = getResolutionResult();
                    Parent parent = mrr.getPom().getRequested().getParent();
                    if (parent != null) {
                        try {
                            MavenPomDownloader mpd = new MavenPomDownloader(mrr.getProjectPoms(), ctx,
                                    MavenExecutionContextView.view(ctx).effectiveSettings(mrr), mrr.getActiveProfiles());
                            parentPom = mpd.download(parent.getGav(), parent.getRelativePath(), mrr.getPom(),
                                            mrr.getPom().getRepositories())
                                    .resolve(mrr.getActiveProfiles(), mpd, ctx);
                        } catch (Exception e) {
                            parentPom = null;
                        }
                    }
                }
                return parentPom;
            }

            private boolean matchesBom(ResolvedDependency d) {
                if (managedByBom == null) {
                    return true;
                }
                ResolvedManagedDependency managed = getResolutionResult().getPom().getManagedDependency(d.getGroupId(),
                        d.getArtifactId(), d.getRequested().getType(), d.getRequested().getClassifier());
                ResolvedGroupArtifactVersion bomGav = managed == null ? null : managed.getBomGav();
                return bomGav != null && managedByBom.equals(new GroupArtifact(bomGav.getGroupId(), bomGav.getArtifactId()));
            }

            private boolean matchesVersion(ResolvedDependency d) {
                if (d.getRequested().getVersion() == null) {
                    return false;
                }
                String managedVersion = getResolutionResult().getPom().getManagedVersion(d.getGroupId(),
                        d.getArtifactId(), d.getRequested().getType(), d.getRequested().getClassifier());
                return matchesComparator(managedVersion, d.getRequested().getVersion());
            }

            private boolean matchesVersion(Plugin p) {
                if (p.getVersion() == null) {
                    return false;
                }
                String managedVersion = getManagedPluginVersion(getResolutionResult().getPom(), p.getGroupId(), p.getArtifactId());
                return matchesComparator(managedVersion, p.getVersion());
            }


            /**
             * This compares a managed plugin version to the version which would be used if only the parent's
             * plugin management were in effect. This enables detection of managed plugin versions which
             * could be left to the parent.
             */
            private boolean matchesManagedVersion(Plugin p, ExecutionContext ctx) {
                if (p.getVersion() == null) {
                    return false;
                }
                ResolvedPom parent = resolveParentPom(ctx);
                if (parent == null) {
                    return false;
                }
                return parent.getPluginManagement().stream()
                        // A parent entry with inherited=false never reaches this pom
                        .filter(plugin -> !"false".equals(parent.getValue(plugin.getInherited())))
                        .filter(plugin -> plugin.getGroupId().equals(p.getGroupId()) && plugin.getArtifactId().equals(p.getArtifactId()))
                        .findFirst()
                        .map(Plugin::getVersion)
                        .map(versionAccordingToParent -> matchesComparator(parent.getValue(versionAccordingToParent), p.getVersion()))
                        .orElse(false);
            }

            private boolean matchesComparator(@Nullable String managedVersion, String requestedVersion) {
                if (managedVersion == null) {
                    return false;
                }
                if (comparator == Comparator.ANY) {
                    return true;
                }
                if (!isExact(managedVersion)) {
                    return false;
                }
                int comparison = new LatestIntegration(null)
                        .compare(null, managedVersion,
                                Objects.requireNonNull(getResolutionResult().getPom().getValue(requestedVersion)));
                if (comparison < 0) {
                    return comparator == Comparator.LT || comparator == Comparator.LTE;
                } else if (comparison > 0) {
                    return comparator == Comparator.GT || comparator == Comparator.GTE;
                } else {
                    return comparator == Comparator.EQ || comparator == Comparator.LTE || comparator == Comparator.GTE;
                }
            }

            private boolean isExact(String managedVersion) {
                Validated<VersionComparator> maybeVersionComparator = Semver.validate(managedVersion, null);
                return maybeVersionComparator.isValid() && maybeVersionComparator.getValue() instanceof ExactVersion;
            }

            private boolean isNotExcepted(String groupId, String artifactId) {
                if (except == null) {
                    return true;
                }
                for (final String gav : except) {
                    if (StringUtils.isBlank(gav)) {
                        continue;
                    }
                    String[] split = gav.split(":");
                    String exceptedGroupId = split[0];
                    String exceptedArtifactId = split[1];
                    if (matchesGlob(groupId, exceptedGroupId) &&
                        matchesGlob(artifactId, exceptedArtifactId)) {
                        return false;
                    }
                }
                return true;
            }
        };
    }

    private static @Nullable String getManagedPluginVersion(ResolvedPom resolvedPom, String groupId, String artifactId) {
        for (Plugin p : ListUtils.concatAll(resolvedPom.getPluginManagement(), resolvedPom.getRequested().getPluginManagement())) {
            if (Objects.equals(p.getGroupId(), groupId) && Objects.equals(p.getArtifactId(), artifactId)) {
                return resolvedPom.getValue(p.getVersion());
            }
        }
        return null;
    }

    private static class RemoveEmptyDependenciesTags extends MavenIsoVisitor<ExecutionContext> {
        @Override
        public  Xml.@Nullable Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
            Xml.Tag t = super.visitTag(tag, ctx);
            if (("dependencyManagement".equals(t.getName()) || "dependencies".equals(t.getName())) && (t.getContent() == null || t.getContent().isEmpty())) {
                return null;
            }
            return t;
        }
    }

    private static class RemoveEmptyPluginsTags extends MavenIsoVisitor<ExecutionContext> {
        @Override
        public  Xml.@Nullable Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
            Xml.Tag t = super.visitTag(tag, ctx);
            if (("pluginManagement".equals(t.getName()) || "plugins".equals(t.getName())) && (t.getContent() == null || t.getContent().isEmpty())) {
                return null;
            }
            return t;
        }
    }
}
