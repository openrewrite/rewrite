/*
 * Copyright 2022 the original author or authors.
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
import org.openrewrite.maven.internal.DependencyPlan;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.trait.MavenManagedDependency;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.ExactVersion;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.xml.RemoveContentVisitor;
import org.openrewrite.xml.tree.Xml;

import java.util.*;

import static java.util.stream.Collectors.toSet;
import static org.openrewrite.Validated.test;
import static org.openrewrite.internal.StringUtils.isBlank;
import static org.openrewrite.internal.StringUtils.matchesGlob;
import static org.openrewrite.maven.utilities.MavenDependencyPropertyUsageOverlap.*;

@Value
@EqualsAndHashCode(callSuper = false)
public class ChangeManagedDependencyGroupIdAndArtifactId extends ScanningRecipe<ChangeManagedDependencyGroupIdAndArtifactId.Accumulator> {
    @EqualsAndHashCode.Exclude
    MavenMetadataFailures metadataFailures = new MavenMetadataFailures(this);

    @Option(displayName = "Old groupId",
            description = "The old groupId to replace. The groupId is the first part of a managed dependency coordinate `com.google.guava:guava:VERSION`. Supports glob expressions.",
            example = "org.openrewrite.recipe")
    String oldGroupId;

    @Option(displayName = "Old artifactId",
            description = "The old artifactId to replace. The artifactId is the second part of a managed dependency coordinate `com.google.guava:guava:VERSION`. Supports glob expressions.",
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
            description = "The new version to use.",
            example = "2.0.0",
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

    public ChangeManagedDependencyGroupIdAndArtifactId(String oldGroupId, String oldArtifactId, @Nullable String newGroupId, @Nullable String newArtifactId, @Nullable String newVersion) {
        this.oldGroupId = oldGroupId;
        this.oldArtifactId = oldArtifactId;
        this.newGroupId = newGroupId;
        this.newArtifactId = newArtifactId;
        this.newVersion = newVersion;
        this.versionPattern = null;
    }

    @JsonCreator
    public ChangeManagedDependencyGroupIdAndArtifactId(String oldGroupId, String oldArtifactId, @Nullable String newGroupId, @Nullable String newArtifactId, @Nullable String newVersion, @Nullable String versionPattern) {
        this.oldGroupId = oldGroupId;
        this.oldArtifactId = oldArtifactId;
        this.newGroupId = newGroupId;
        this.newArtifactId = newArtifactId;
        this.newVersion = newVersion;
        this.versionPattern = versionPattern;
    }

    private boolean isGlobPattern() {
        return oldGroupId.contains("*") || oldGroupId.contains("?") ||
               oldArtifactId.contains("*") || oldArtifactId.contains("?");
    }

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        if (newVersion != null) {
            validated = validated.and(Semver.validate(newVersion, versionPattern));
        }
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

    String displayName = "Change Maven managed dependency groupId, artifactId and optionally the version";

    @Override
    public String getInstanceName() {
        if (oldGroupId == null || oldArtifactId == null) {
            return getDisplayName();
        }
        String newCoordinates = (newGroupId == null ? oldGroupId : newGroupId) + ":" +
                                (newArtifactId == null ? oldArtifactId : newArtifactId) +
                                (newVersion == null ? "" : ":" + newVersion);
        return String.format("Change Maven managed dependency `%s:%s` to `%s`",
                oldGroupId, oldArtifactId, newCoordinates);
    }

    String description = "Change the groupId, artifactId and optionally the version of a specified Maven managed dependency.";

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                DependencyPlan plan = DependencyPlan.current(ctx);
                if (plan != null) {
                    plan.renamesDependencies(document, oldGroupId, oldArtifactId);
                }
                return document;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Nullable
            final VersionComparator versionComparator = newVersion != null ? Semver.validate(newVersion, versionPattern).getValue() : null;
            private final MavenManagedDependency.Matcher oldManagedDependencies = new MavenManagedDependency.Matcher()
                    .groupId(oldGroupId).artifactId(oldArtifactId);
            private Set<String> safeVersionPlaceholdersToChange = new HashSet<>();
            // The resolved version of each entry this pass changed, by tag id, and the ids of those it renamed.
            private Map<UUID, @Nullable String> changedVersions = new HashMap<>();
            private Set<UUID> renamed = new HashSet<>();

            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                safeVersionPlaceholdersToChange = getSafeVersionPlaceholdersToChange(oldGroupId, oldArtifactId, ctx);
                changedVersions = new HashMap<>();
                renamed = new HashSet<>();
                Xml.Document d = super.visitDocument(document, ctx);
                if (changedVersions.isEmpty()) {
                    return d;
                }
                // Removed before the model update and the redundant-version pass run, so that neither sees two
                // managed entries for the same coordinates.
                for (Xml.Tag superseded : supersededEntries(d)) {
                    d = (Xml.Document) new RemoveContentVisitor<>(superseded, true, true).visitNonNull(d, ctx);
                }
                return d;
            }

            /**
             * The entries to remove so that each management key this pass changed has one entry per
             * dependencyManagement block, or none when an entry managed elsewhere replaces them all. The one kept is the
             * entry already at those coordinates, or else the first, unless another one replaces it by version.
             */
            private List<Xml.Tag> supersededEntries(Xml.Document document) {
                List<Xml.Tag> blocks = new ArrayList<>();
                document.getRoot().getChild("dependencyManagement").flatMap(dm -> dm.getChild("dependencies")).ifPresent(blocks::add);
                document.getRoot().getChild("profiles").ifPresent(profiles -> {
                    for (Xml.Tag profile : profiles.getChildren("profile")) {
                        profile.getChild("dependencyManagement").flatMap(dm -> dm.getChild("dependencies")).ifPresent(blocks::add);
                    }
                });
                ResolvedPom pom = getResolutionResult().getPom();
                List<Xml.Tag> superseded = new ArrayList<>();
                for (Xml.Tag block : blocks) {
                    Map<GroupArtifactClassifierType, List<Xml.Tag>> byKey = new LinkedHashMap<>();
                    List<Xml.Tag> dependencies = block.getChildren("dependency");
                    if (dependencies.stream().noneMatch(d -> changedVersions.containsKey(d.getId()))) {
                        continue;
                    }
                    for (Xml.Tag dependency : dependencies) {
                        byKey.computeIfAbsent(managementKey(pom, dependency), k -> new ArrayList<>()).add(dependency);
                    }
                    for (Map.Entry<GroupArtifactClassifierType, List<Xml.Tag>> group : byKey.entrySet()) {
                        List<Xml.Tag> entries = group.getValue();
                        if (entries.stream().noneMatch(e -> changedVersions.containsKey(e.getId()))) {
                            continue;
                        }
                        Xml.Tag kept = entries.stream().filter(e -> !renamed.contains(e.getId())).findFirst().orElse(null);
                        if (kept == null) {
                            // Any entry left in this block overrides the one managed elsewhere, so that entry replaces
                            // the renamed ones only if it can replace each of them. Otherwise one it cannot replace is kept.
                            kept = entries.stream().filter(e -> !checkIfNewDependencyPresent(
                                    group.getKey().getGroupId(), group.getKey().getArtifactId(), newVersion, e)).findFirst().orElse(null);
                            if (kept == null) {
                                superseded.addAll(entries);
                                continue;
                            }
                        }
                        for (Xml.Tag entry : entries) {
                            if (entry != kept && replacesKept(version(pom, entry), version(pom, kept))) {
                                kept = entry;
                            }
                        }
                        for (Xml.Tag entry : entries) {
                            if (entry != kept) {
                                superseded.add(entry);
                            }
                        }
                    }
                }
                return superseded;
            }

            private @Nullable String version(ResolvedPom pom, Xml.Tag entry) {
                String changedVersion = changedVersions.get(entry.getId());
                return changedVersion != null || renamed.contains(entry.getId()) ? changedVersion :
                        pom.getValue(entry.getChildValue("version").orElse(null));
            }

            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                Xml.Tag t = super.visitTag(tag, ctx);
                Optional<MavenManagedDependency> maybeManaged = oldManagedDependencies.get(new Cursor(getCursor().getParentOrThrow(), t));
                if (maybeManaged.isPresent()) {
                    MavenManagedDependency managed = maybeManaged.get();
                    if (newVersion != null && isImplicitlyDefinedVersionProperty(managed.getDeclaredVersion())) {
                        return t;
                    }

                    if (newGroupId != null) {
                        managed = managed.withDeclaredGroupId(newGroupId);
                    }
                    if (newArtifactId != null) {
                        managed = managed.withDeclaredArtifactId(newArtifactId);
                    }
                    String renamedVersion = null;
                    ResolvedPom pom = getResolutionResult().getPom();
                    String changedGroupId = pom.getValue(Optional.ofNullable(managed.getDeclaredGroupId()).orElse(newGroupId != null ? newGroupId : oldGroupId));
                    String changedArtifactId = pom.getValue(Optional.ofNullable(managed.getDeclaredArtifactId()).orElse(newArtifactId != null ? newArtifactId : oldArtifactId));
                    t = managed.getTree();
                    String declaredVersion = managed.getDeclaredVersion();
                    if (newVersion != null && declaredVersion != null && !(isManagedAlongside(pom, tag, t) &&
                            versionIsUnmatched(changedGroupId, changedArtifactId, pom.getValue(declaredVersion), ctx))) {
                        try {
                            String resolvedNewVersion = resolveSemverVersion(ctx, changedGroupId, changedArtifactId, pom.getValue(declaredVersion));
                            renamedVersion = resolvedNewVersion;
                            t = safeVersionPlaceholdersToChange.contains(declaredVersion) ?
                                    changeChildTagValue(t, "version", resolvedNewVersion, ctx) :
                                    managed.withDeclaredVersion(resolvedNewVersion).getTree();
                        } catch (MavenDownloadingException e) {
                            if (isGlobPattern()) {
                                return tag;
                            }
                            return e.warn(tag);
                        }
                    }
                    if (t != tag) {
                        maybeUpdateModel();
                        doAfterVisit(managed.isImport() ?
                                RemoveRedundantDependencyVersions.versionsManagedByBom(changedGroupId, changedArtifactId, null) :
                                new RemoveRedundantDependencyVersions(changedGroupId, changedArtifactId, null, null).getVisitor());
                        changedVersions.put(t.getId(), renamedVersion);
                        if (!managementKey(pom, t).equals(managementKey(pom, tag))) {
                            renamed.add(t.getId());
                        }
                    }
                }
                return t;
            }

            /**
             * Whether the same dependencies block already manages the new coordinates. That entry then replaces this one.
             */
            private boolean isManagedAlongside(ResolvedPom pom, Xml.Tag before, Xml.Tag after) {
                GroupArtifactClassifierType key = managementKey(pom, after);
                Object block = getCursor().getParentTreeCursor().getValue();
                return !key.equals(managementKey(pom, before)) && block instanceof Xml.Tag &&
                       ((Xml.Tag) block).getChildren("dependency").stream().anyMatch(d -> key.equals(managementKey(pom, d)));
            }

            private boolean versionIsUnmatched(@Nullable String groupId, @Nullable String artifactId, @Nullable String currentVersion,
                                               ExecutionContext ctx) {
                if (newVersion == null || groupId == null || artifactId == null) {
                    return false;
                }
                try {
                    return VersionSelector.of(newVersion, versionPattern, metadataFailures).select(
                            new GroupArtifact(groupId, artifactId), currentVersion, pomDownloader(ctx),
                            getResolutionResult().getPom().getRepositories(), ctx) == null;
                } catch (MavenDownloadingException e) {
                    return false;
                }
            }

            private GroupArtifactClassifierType managementKey(ResolvedPom pom, Xml.Tag dependency) {
                return new GroupArtifactClassifierType(
                        pom.getValue(dependency.getChildValue("groupId").orElse(null)),
                        pom.getValue(dependency.getChildValue("artifactId").orElse(null)),
                        pom.getValue(dependency.getChildValue("classifier").orElse(null)),
                        pom.getValue(dependency.getChildValue("type").orElse("jar")));
            }

            /**
             * An entry replaces the kept one only when its version is exact and the kept one has no version or a lower
             * exact one. An exact new version counts even when it is not published. A selector that matched nothing
             * published keeps the kept entry, as does a kept version that is a range or placeholder.
             *
             * @param version the resolved new version of an entry this pass changed, or else the entry's own version.
             *                Null when that version is unknown, as for a renamed entry when the recipe has no new version.
             */
            private boolean replacesKept(@Nullable String version, @Nullable String keptVersion) {
                if (!isExact(version)) {
                    return false;
                }
                return keptVersion == null ||
                       isExact(keptVersion) &&
                       new Version(version).compareTo(new Version(keptVersion)) > 0;
            }

            private boolean isExact(@Nullable String version) {
                if (version == null || version.contains("${")) {
                    return false;
                }
                Validated<VersionComparator> comparator = Semver.validate(version, null);
                return comparator.isValid() && comparator.getValue() instanceof ExactVersion;
            }

            private boolean checkIfNewDependencyPresent(@Nullable String groupId, @Nullable String artifactId, @Nullable String version, Xml.Tag changed) {
                if (groupId == null || artifactId == null) {
                    return false;
                }
                ResolvedPom pom = getResolutionResult().getPom();
                ResolvedManagedDependency existing = pom.getManagedDependency(groupId, artifactId,
                        pom.getValue(changed.getChildValue("type").orElse(null)),
                        pom.getValue(changed.getChildValue("classifier").orElse(null)));
                if (existing == null) {
                    return false;
                }
                // Subject to compareVersions below, an entry in this pom's top-level dependencyManagement replaces
                // the renamed one whatever else the renamed one declares, since a pom must not manage the same
                // coordinates twice. Any other existing entry replaces it only if both declare the same scope and
                // the renamed one declares no tags beyond groupId, artifactId, version, type, classifier and scope.
                if (!pom.getRequested().getDependencyManagement().contains(existing.getRequested())) {
                    String scope = pom.getValue(changed.getChildValue("scope").orElse(null));
                    if (!RemoveRedundantDependencyVersions.declaresOnlyCoordinatesVersionAndScope(changed) ||
                        (scope == null ? null : Scope.fromName(scope)) != existing.getScope()) {
                        return false;
                    }
                }
                return compareVersions(version, existing.getVersion());
            }

            private Set<String> getSafeVersionPlaceholdersToChange(String groupId, String artifactId, ExecutionContext ctx) {
                MavenResolutionResult result = getResolutionResult();
                final ResolvedPom resolvedPom = result.getPom();
                Pom requestedPom = resolvedPom.getRequested();
                Set<String> relevantProperties = requestedPom.getDependencyManagement().stream()
                        .filter(md -> isProperty(md.getVersion()) &&
                                matchesGlob(resolvedPom.getValue(md.getGroupId()), groupId) &&
                                matchesGlob(resolvedPom.getValue(md.getArtifactId()), artifactId))
                        .map(ManagedDependency::getVersion)
                        .collect(toSet());
                relevantProperties = filterPropertiesWithOverlapInDependencies(relevantProperties, groupId, artifactId, requestedPom, resolvedPom, true);
                relevantProperties = filterPropertiesWithOverlapInChildren(relevantProperties, groupId, artifactId, result, true);
                return filterPropertiesWithOverlapInParents(relevantProperties, groupId, artifactId, result, true, ctx);
            }

            private boolean compareVersions(@Nullable String targetVersion, @Nullable String foundVersion) {
                if (targetVersion == null) {
                    return true;
                }
                if ((versionComparator != null) && (foundVersion != null)) {
                    return versionComparator.isValid(foundVersion, foundVersion);
                } else {
                    return targetVersion.equals(foundVersion);
                }
            }

            private String resolveSemverVersion(ExecutionContext ctx, String groupId, String artifactId, @Nullable String currentVersion) throws MavenDownloadingException {
                return VersionSelector.of(newVersion, versionPattern, metadataFailures)
                        .require(new GroupArtifact(groupId, artifactId), getResolutionResult().getPom().getValue(currentVersion),
                                pomDownloader(ctx), getResolutionResult().getPom().getRepositories(), ctx);
            }
        };
    }

    /**
     * Holds nothing, since the scan only tells the plan what this recipe does.
     */
    public static class Accumulator {
    }
}
