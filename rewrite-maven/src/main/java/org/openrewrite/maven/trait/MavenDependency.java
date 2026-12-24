/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.maven.trait;

import lombok.Getter;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.DependencyMatcher;
import org.openrewrite.semver.ExactVersion;
import org.openrewrite.semver.LatestPatch;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.trait.Trait;
import org.openrewrite.xml.XPathMatcher;
import org.openrewrite.xml.tree.Xml;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static org.openrewrite.internal.StringUtils.matchesGlob;

/**
 * A dependency that a pom declares, in its {@code <dependencies>} or a profile's. With
 * {@link Matcher#pluginDependencies()} it can also be a plugin's dependency, and with
 * {@link Matcher#annotationProcessorPaths()} a compiler plugin's annotation processor path.
 * Like {@code GradleDependency}, which covers every configuration.
 */
@Value
public class MavenDependency implements Trait<Xml.Tag> {
    private static final XPathMatcher DEPENDENCY_MATCHER = new XPathMatcher("/project/dependencies/dependency");
    private static final XPathMatcher PROFILE_DEPENDENCY_MATCHER = new XPathMatcher("/project/profiles/profile/dependencies/dependency");
    private static final XPathMatcher PLUGIN_DEPENDENCY_MATCHER = new XPathMatcher("//plugins/plugin/dependencies/dependency");
    private static final XPathMatcher ANNOTATION_PROCESSOR_PATH_MATCHER = new XPathMatcher("//annotationProcessorPaths/path");

    Cursor cursor;

    /**
     * What this declaration resolved to. A declaration the model has no entry for gets one built from what it
     * declares, with a depth of -1. That is a plugin dependency, a processor path, one in an inactive profile, or
     * one that a later declaration of the same dependency overrides.
     */
    @Getter
    ResolvedDependency resolvedDependency;

    /**
     * The resolved group ID. For a relocated dependency this is the relocation's target.
     */
    public String getGroupId() {
        return resolvedDependency.getGroupId();
    }

    public String getArtifactId() {
        return resolvedDependency.getArtifactId();
    }

    public String getVersion() {
        return resolvedDependency.getVersion();
    }

    /**
     * The group ID as the pom writes it, which may be a property reference.
     */
    public @Nullable String getDeclaredGroupId() {
        return getTree().getChildValue("groupId").orElse(null);
    }

    public @Nullable String getDeclaredArtifactId() {
        return getTree().getChildValue("artifactId").orElse(null);
    }

    /**
     * The version as the pom writes it, or null when a managed version applies.
     */
    public @Nullable String getDeclaredVersion() {
        return getTree().getChildValue("version").orElse(null);
    }

    /**
     * The property that holds the version, when the version is a single {@code ${name}} reference.
     * Like {@code GradleDependency.getVersionVariable()}.
     */
    public @Nullable String getVersionProperty() {
        return MavenProperty.propertyName(getDeclaredVersion());
    }

    /**
     * False when the model has no entry for this declaration, and {@link #getResolvedDependency()} is built from
     * what it declares.
     */
    public boolean isResolved() {
        return resolvedDependency.getDepth() >= 0;
    }

    public boolean isPluginDependency() {
        return PLUGIN_DEPENDENCY_MATCHER.matches(cursor);
    }

    public boolean isAnnotationProcessorPath() {
        return "path".equals(getTree().getName());
    }

    /**
     * Matches the declared coordinates, with properties resolved, so a relocated dependency matches the
     * coordinates the pom writes.
     */
    public boolean matches(DependencyMatcher matcher) {
        ResolvedPom pom = MavenTraitMatcher.resolutionResult(cursor).getPom();
        return matcher.matches(pom.getValue(getDeclaredGroupId()), pom.getValue(getDeclaredArtifactId()));
    }

    public MavenDependency withDeclaredGroupId(String groupId) {
        return withTag(DependencyTags.withChildValue(cursor, "groupId", groupId));
    }

    public MavenDependency withDeclaredArtifactId(String artifactId) {
        return withTag(DependencyTags.withChildValue(cursor, "artifactId", artifactId));
    }

    /**
     * Writes the version on this tag, adding a {@code <version>} when there is none. A version held in a
     * property is replaced, not followed: changing the property is the caller's decision.
     *
     * @param version the new version, or null to remove the version
     */
    public MavenDependency withDeclaredVersion(@Nullable String version) {
        return version == null ? removeVersion() : withTag(DependencyTags.withChildValue(cursor, "version", version));
    }

    public MavenDependency removeVersion() {
        return withTag(DependencyTags.withoutChild(cursor, "version"));
    }

    private MavenDependency withTag(Xml.Tag tag) {
        return tag == getTree() ? this : new MavenDependency(new Cursor(cursor.getParent(), tag), resolvedDependency);
    }

    public static @Nullable String findNewerVersion(
            String groupId,
            String artifactId,
            @Nullable String currentVersion,
            MavenResolutionResult mrr,
            MavenMetadataFailures metadataFailures,
            VersionComparator versionComparator,
            ExecutionContext ctx) throws MavenDownloadingException {
        String finalVersion = !Semver.isVersion(currentVersion) ? "0.0.0" : currentVersion;

        // in the case of "latest.patch", a new version can only be derived if the
        // current version is a semantic version. The metadata pattern is intentionally
        // omitted here — it filters candidate target versions, not the source version
        // (e.g. upgrading 1.2.3 to 1.2.3+backpatch.001 is valid even though the source
        // doesn't carry the metadata suffix).
        if (versionComparator instanceof LatestPatch && !new LatestPatch(null).isValid(finalVersion, finalVersion)) {
            return null;
        }

        // For exact version, check upfront whether the target version is actually an
        // upgrade from the current version before downloading metadata
        if (versionComparator instanceof ExactVersion) {
            String exactVersion = ((ExactVersion) versionComparator).getVersion();
            if (exactVersion.equals(finalVersion) ||
                versionComparator.compare(finalVersion, finalVersion, exactVersion) > 0) {
                return null;
            }
        }

        try {
            MavenExecutionContextView mctx = MavenExecutionContextView.view(ctx);
            MavenSettings settings = mctx.effectiveSettings(mrr);
            MavenMetadata mavenMetadata;
            try {
                mavenMetadata = metadataFailures.insertRows(ctx, () -> new MavenPomDownloader(
                        emptyMap(), ctx,
                        settings,
                        Optional.ofNullable(settings)
                                .map(MavenSettings::getActiveProfiles)
                                .map(MavenSettings.ActiveProfiles::getActiveProfiles)
                                .orElse(null)
                ).downloadMetadata(new GroupArtifact(groupId, artifactId), null, mrr.getPom().getRepositories()));
            } catch (NumberFormatException e) {
                // this can happen when we encounter exotic, non-semver version numbers
                return null;
            }
            List<String> versions = new ArrayList<>();
            for (String v : mavenMetadata.getVersioning().getVersions()) {
                if (versionComparator.isValid(finalVersion, v)) {
                    versions.add(v);
                }
            }

            // Some repositories will have corrupt or incomplete maven metadata which
            // prevents an upgrade even to a fixed version. For example this metadata file is missing all versions after 2019:
            // https://repository.mapr.com/nexus/content/groups/mapr-public/org/apache/hbase/hbase-annotations/maven-metadata.xml
            if (versionComparator instanceof ExactVersion) {
                String exactVersion = ((ExactVersion) versionComparator).getVersion();
                if (!versions.contains(exactVersion)) {
                    try {
                        // This is a best effort attempt to see if the pom is there anyway, in spite of the
                        // fact that it's not in the metadata. Usually it won't be, only in situations like the
                        // MapR repository mentioned in the comment above will it be.
                        Pom pom = new MavenPomDownloader(emptyMap(), ctx,
                                settings, mrr.getActiveProfiles()).download(new GroupArtifactVersion(groupId, artifactId, ((ExactVersion) versionComparator).getVersion()),
                                null, null, mrr.getPom().getRepositories());
                        if (pom.getGav().getVersion().equals(exactVersion) &&
                            !exactVersion.equals(finalVersion) &&
                            versionComparator.compare(finalVersion, finalVersion, exactVersion) <= 0) {
                            return exactVersion;
                        }
                    } catch (MavenDownloadingException e) {
                        return null;
                    }
                }
            }

            // handle upgrades from non semver versions like "org.springframework.cloud:spring-cloud-dependencies:Camden.SR5"
            if (!Semver.isVersion(finalVersion) && !versions.isEmpty()) {
                versions.sort(versionComparator);
                return versions.get(versions.size() - 1);
            }
            return versionComparator.upgrade(finalVersion, versions).orElse(null);
        } catch (IllegalStateException e) {
            // this can happen when we encounter exotic versions
            return null;
        }
    }

    public static class Matcher extends MavenTraitMatcher<MavenDependency> {
        @Nullable
        protected String groupId;

        @Nullable
        protected String artifactId;

        private boolean pluginDependencies;

        private boolean annotationProcessorPaths;

        public Matcher groupId(@Nullable String groupId) {
            this.groupId = groupId;
            return this;
        }

        public Matcher artifactId(@Nullable String artifactId) {
            this.artifactId = artifactId;
            return this;
        }

        /**
         * Also match the dependencies of plugins, which are not part of the project's resolved dependencies.
         */
        public Matcher pluginDependencies() {
            this.pluginDependencies = true;
            return this;
        }

        /**
         * Also match the compiler plugin's {@code <annotationProcessorPaths>}.
         */
        public Matcher annotationProcessorPaths() {
            this.annotationProcessorPaths = true;
            return this;
        }

        @Override
        protected @Nullable MavenDependency test(Cursor cursor) {
            Object value = cursor.getValue();
            if (!(value instanceof Xml.Tag)) {
                return null;
            }
            Xml.Tag tag = (Xml.Tag) value;
            // `XPathMatcher` is still a bit expensive, so check the name first
            if ("dependency".equals(tag.getName())) {
                if (DEPENDENCY_MATCHER.matches(cursor)) {
                    return resolved(cursor, false);
                } else if (PROFILE_DEPENDENCY_MATCHER.matches(cursor)) {
                    return resolved(cursor, true);
                } else if (pluginDependencies && PLUGIN_DEPENDENCY_MATCHER.matches(cursor)) {
                    return declared(cursor);
                }
            } else if (annotationProcessorPaths && "path".equals(tag.getName()) &&
                       ANNOTATION_PROCESSOR_PATH_MATCHER.matches(cursor)) {
                return declared(cursor);
            }
            return null;
        }

        /**
         * A dependency of the project, with the model's entry for this declaration. A declaration has none when
         * its profile is not active, or when a later declaration of the same dependency wins, as in Maven.
         * Outside a profile, a dependency the model does not know at all, such as one an edit just added, does
         * not match until the model is refreshed.
         */
        private @Nullable MavenDependency resolved(Cursor cursor, boolean inProfile) {
            MavenResolutionResult resolutionResult = getResolutionResult(cursor);
            if (resolutionResult == null) {
                return null;
            }
            Xml.Tag tag = cursor.getValue();
            ResolvedPom pom = resolutionResult.getPom();
            String declaredGroupId = pom.getValue(tag.getChildValue("groupId").orElse(null));
            String declaredArtifactId = pom.getValue(tag.getChildValue("artifactId").orElse(null));
            if (!matchesGlob(declaredGroupId, groupId) || !matchesGlob(declaredArtifactId, artifactId)) {
                return null;
            }
            String declaredVersion = pom.getValue(tag.getChildValue("version").orElse(null));
            String declaredClassifier = pom.getValue(tag.getChildValue("classifier").orElse(null));
            String declaredType = pom.getValue(tag.getChildValue("type").orElse("jar"));
            boolean known = inProfile;
            Map<Scope, List<ResolvedDependency>> dependencies = resolutionResult.getDependencies();
            for (Scope scope : Scope.values()) {
                for (ResolvedDependency resolvedDependency : dependencies.getOrDefault(scope, emptyList())) {
                    // Match what the tag declares. A relocated dependency resolves to other coordinates.
                    Dependency req = resolvedDependency.getRequested();
                    String reqGroup = pom.getValue(req.getGroupId());
                    if ((reqGroup == null || reqGroup.equals(declaredGroupId)) &&
                        Objects.equals(pom.getValue(req.getArtifactId()), declaredArtifactId) &&
                        (scope == effectiveScope(tag, resolvedDependency, pom) || declaresNoScope(tag, resolvedDependency))) {
                        known = true;
                        String reqVersion = pom.getValue(req.getVersion());
                        if ((reqVersion == null || reqVersion.equals(declaredVersion)) &&
                            Objects.equals(pom.getValue(req.getClassifier()), declaredClassifier) &&
                            Objects.equals(pom.getValue(req.getType() == null ? "jar" : req.getType()), declaredType)) {
                            return new MavenDependency(cursor, resolvedDependency);
                        }
                    }
                }
            }
            return known ? new MavenDependency(cursor, synthetic(tag, pom)) : null;
        }

        private @Nullable MavenDependency declared(Cursor cursor) {
            MavenResolutionResult resolutionResult = getResolutionResult(cursor);
            if (resolutionResult == null) {
                return null;
            }
            ResolvedPom pom = resolutionResult.getPom();
            Xml.Tag tag = cursor.getValue();
            if (!matchesGlob(pom.getValue(tag.getChildValue("groupId").orElse(null)), groupId) ||
                !matchesGlob(pom.getValue(tag.getChildValue("artifactId").orElse(null)), artifactId)) {
                return null;
            }
            return new MavenDependency(cursor, synthetic(tag, pom));
        }

        private static ResolvedDependency synthetic(Xml.Tag tag, ResolvedPom pom) {
            String groupId = tag.getChildValue("groupId").orElse(null);
            String artifactId = tag.getChildValue("artifactId").orElse("");
            String version = tag.getChildValue("version").orElse(null);
            String resolvedVersion = pom.getValue(version);
            return ResolvedDependency.builder()
                    .depth(-1)
                    .gav(new ResolvedGroupArtifactVersion(null, Optional.ofNullable(pom.getValue(groupId)).orElse(""),
                            Optional.ofNullable(pom.getValue(artifactId)).orElse(""),
                            resolvedVersion == null ? "" : resolvedVersion, null))
                    .classifier(pom.getValue(tag.getChildValue("classifier").orElse(null)))
                    .type(pom.getValue(tag.getChildValue("type").orElse(null)))
                    .requested(Dependency.builder()
                            .gav(new GroupArtifactVersion(groupId, artifactId, version))
                            .classifier(tag.getChildValue("classifier").orElse(null))
                            .type(tag.getChildValue("type").orElse(null))
                            .scope(tag.getChildValue("scope").orElse(null))
                            .build())
                    .build();
        }

        /**
         * A model keeps a dependency in the scope it last resolved in, also after a parent stopped managing that
         * scope. When neither declares a scope, the entry is for this declaration in whichever scope it is.
         */
        private static boolean declaresNoScope(Xml.Tag tag, ResolvedDependency resolvedDependency) {
            return resolvedDependency.isDirect() && resolvedDependency.getRequested().getScope() == null &&
                   !tag.getChild("scope").isPresent();
        }

        private static Scope effectiveScope(Xml.Tag tag, ResolvedDependency resolvedDependency, ResolvedPom pom) {
            String scopeName = tag.getChildValue("scope").orElse(null);
            Scope tagScope = scopeName != null ? Scope.fromName(scopeName) : pom.getManagedScope(
                    resolvedDependency.getGroupId(),
                    resolvedDependency.getArtifactId(),
                    pom.getValue(tag.getChildValue("type").orElse(null)),
                    pom.getValue(tag.getChildValue("classifier").orElse(null))
            );
            return tagScope != null ? tagScope : Scope.Compile;
        }
    }
}
