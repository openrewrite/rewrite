/*
 * Copyright 2026 the original author or authors.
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
import org.openrewrite.ExecutionContext;
import org.openrewrite.Option;
import org.openrewrite.Preconditions;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.*;
import org.openrewrite.xml.RemoveContentVisitor;
import org.openrewrite.xml.tree.Xml;

import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptySet;

@Value
@EqualsAndHashCode(callSuper = false)
public class RemoveDependenciesThatAreDefinedInParent extends Recipe {

    @Option(displayName = "Only if versions match",
            description = "Only remove the dependency if its version is the same as the version it would inherit. " +
                          "When `false`, the dependency is removed even if that changes its version. " +
                          "Default `false`.",
            required = false)
    @Nullable
    Boolean onlyIfVersionsMatch;

    String displayName = "Remove dependencies that are defined in a parent POM";

    String description = "Removes a dependency from the `<dependencies>` section when the POM would inherit it from a " +
                         "parent POM, so that the parent decides its version. A dependency is kept when its scope, " +
                         "optional flag or exclusions differ from those it would inherit.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                return getResolutionResult().getPom().getRequested().getParent() == null ?
                        document : SearchResult.found(document);
            }
        }, new MavenIsoVisitor<ExecutionContext>() {
            private @Nullable List<Pom> ancestors;

            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                Xml.Tag t = super.visitTag(tag, ctx);
                if (isDependencyTag() && isInherited(tag, ctx)) {
                    doAfterVisit(new RemoveContentVisitor<>(tag, true, true));
                    maybeUpdateModel();
                }
                return t;
            }

            private boolean isInherited(Xml.Tag tag, ExecutionContext ctx) {
                // The Dependency model has no systemPath to compare
                if (tag.getChild("systemPath").isPresent()) {
                    return false;
                }
                Dependency declared = toDependency(tag);
                // Removing one of several declarations could put another one into effect
                if (find(getResolutionResult().getPom().getRequested().getDependencies(), declared).size() > 1) {
                    return false;
                }
                Dependency inherited = findInherited(declared, ctx);
                return inherited != null &&
                       hasAcceptableVersion(declared, inherited) &&
                       scope(declared) == scope(inherited) &&
                       isOptional(declared) == isOptional(inherited) &&
                       exclusions(declared).equals(exclusions(inherited));
            }

            private boolean hasAcceptableVersion(Dependency declared, Dependency inherited) {
                String inheritedVersion = version(inherited);
                return inheritedVersion != null &&
                       (!Boolean.TRUE.equals(onlyIfVersionsMatch) || inheritedVersion.equals(version(declared)));
            }

            private Dependency toDependency(Xml.Tag tag) {
                List<GroupArtifact> exclusions = new ArrayList<>();
                tag.getChild("exclusions").ifPresent(e -> {
                    for (Xml.Tag exclusion : e.getChildren("exclusion")) {
                        exclusions.add(new GroupArtifact(
                                exclusion.getChildValue("groupId").orElse(null),
                                exclusion.getChildValue("artifactId").orElse(null)));
                    }
                });
                return Dependency.builder()
                        .gav(new GroupArtifactVersion(
                                tag.getChildValue("groupId").orElse(null),
                                tag.getChildValue("artifactId").orElse(""),
                                tag.getChildValue("version").orElse(null)))
                        .type(tag.getChildValue("type").orElse(null))
                        .classifier(tag.getChildValue("classifier").orElse(null))
                        .scope(tag.getChildValue("scope").orElse(null))
                        .optional(tag.getChildValue("optional").orElse(null))
                        .exclusions(exclusions)
                        .build();
            }

            /**
             * Finds the declaration in the nearest ancestor that has one, as that is the one Maven would use.
             */
            private @Nullable Dependency findInherited(Dependency declared, ExecutionContext ctx) {
                for (Pom ancestor : getAncestors(ctx)) {
                    // Whether a profile is active depends on the build, so what is inherited is not certain
                    for (Profile profile : ancestor.getProfiles()) {
                        if (!find(profile.getDependencies(), declared).isEmpty()) {
                            return null;
                        }
                    }
                    List<Dependency> found = find(ancestor.getDependencies(), declared);
                    if (!found.isEmpty()) {
                        return found.get(found.size() - 1);
                    }
                }
                return null;
            }

            private List<Pom> getAncestors(ExecutionContext ctx) {
                if (ancestors == null) {
                    ancestors = downloadAncestors(ctx);
                }
                return ancestors;
            }

            /**
             * @return The unresolved parent POMs, nearest first. They are left unresolved because Maven fills in
             * properties after inheritance, so a property used in a parent can get its value from this POM.
             */
            private List<Pom> downloadAncestors(ExecutionContext ctx) {
                MavenResolutionResult mrr = getResolutionResult();
                MavenPomDownloader downloader = new MavenPomDownloader(mrr.getProjectPoms(), ctx,
                        MavenExecutionContextView.view(ctx).effectiveSettings(mrr), mrr.getActiveProfiles());
                List<Pom> poms = new ArrayList<>();
                ResolvedPom containing = mrr.getPom();
                Parent parent = containing.getRequested().getParent();
                while (parent != null) {
                    try {
                        Pom pom = downloader.download(parent.getGav(), parent.getRelativePath(), containing,
                                mrr.getPom().getRepositories());
                        poms.add(pom);
                        containing = containing.withRequested(pom);
                        parent = pom.getParent();
                    } catch (MavenDownloadingException e) {
                        return emptyList();
                    }
                }
                return poms;
            }

            private List<Dependency> find(List<Dependency> dependencies, Dependency wanted) {
                List<Dependency> found = new ArrayList<>();
                for (Dependency dependency : dependencies) {
                    if (Objects.equals(value(dependency.getGroupId()), value(wanted.getGroupId())) &&
                        Objects.equals(value(dependency.getArtifactId()), value(wanted.getArtifactId())) &&
                        type(dependency).equals(type(wanted)) &&
                        Objects.equals(value(dependency.getClassifier()), value(wanted.getClassifier()))) {
                        found.add(dependency);
                    }
                }
                return found;
            }

            private String type(Dependency dependency) {
                String type = value(dependency.getType());
                return type == null ? "jar" : type;
            }

            private @Nullable String version(Dependency dependency) {
                return dependency.getVersion() != null ? value(dependency.getVersion()) :
                        getResolutionResult().getPom().getManagedVersion(value(dependency.getGroupId()),
                                value(dependency.getArtifactId()), type(dependency), value(dependency.getClassifier()));
            }

            private Scope scope(Dependency dependency) {
                if (dependency.getScope() != null) {
                    return Scope.fromName(value(dependency.getScope()));
                }
                Scope managed = getResolutionResult().getPom().getManagedScope(value(dependency.getGroupId()),
                        value(dependency.getArtifactId()), type(dependency), value(dependency.getClassifier()));
                return managed == null ? Scope.Compile : managed;
            }

            private boolean isOptional(Dependency dependency) {
                return Boolean.parseBoolean(value(dependency.getOptional()));
            }

            private Set<GroupArtifact> exclusions(Dependency dependency) {
                if (dependency.getExclusions() == null) {
                    return emptySet();
                }
                Set<GroupArtifact> exclusions = new HashSet<>();
                for (GroupArtifact exclusion : dependency.getExclusions()) {
                    exclusions.add(getResolutionResult().getPom().getValues(exclusion));
                }
                return exclusions;
            }

            private @Nullable String value(@Nullable String value) {
                return getResolutionResult().getPom().getValue(value);
            }
        });
    }
}
