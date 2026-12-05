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
import org.openrewrite.internal.ListUtils;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.ExactVersion;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.xml.ChangeTagValueVisitor;
import org.openrewrite.xml.RemoveContentVisitor;
import org.openrewrite.xml.tree.Xml;

import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;

import static java.util.Collections.max;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toSet;
import static org.openrewrite.Validated.test;
import static org.openrewrite.internal.StringUtils.isBlank;
import static org.openrewrite.internal.StringUtils.matchesGlob;
import static org.openrewrite.maven.utilities.MavenDependencyPropertyUsageOverlap.*;

@Value
@EqualsAndHashCode(callSuper = false)
public class ChangeManagedDependencyGroupIdAndArtifactId extends Recipe {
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
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Nullable
            final VersionComparator versionComparator = newVersion != null ? Semver.validate(newVersion, versionPattern).getValue() : null;
            private final Map<String, List<String>> availableVersionsByArtifact = new HashMap<>();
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
                    superseded.addAll(ChangeManagedDependencyGroupIdAndArtifactId.supersededEntries(
                            block.getChildren("dependency"),
                            entry -> managementKey(pom, entry),
                            entry -> changedVersions.containsKey(entry.getId()),
                            entry -> renamed.contains(entry.getId()),
                            entry -> version(pom, entry),
                            entry -> isReplacedByManagedElsewhere(pom, entry)));
                }
                return superseded;
            }

            private boolean isReplacedByManagedElsewhere(ResolvedPom pom, Xml.Tag entry) {
                return ChangeManagedDependencyGroupIdAndArtifactId.this.isReplacedByManagedElsewhere(pom,
                        pom.getValue(entry.getChildValue("groupId").orElse(null)),
                        pom.getValue(entry.getChildValue("artifactId").orElse(null)),
                        pom.getValue(entry.getChildValue("type").orElse(null)),
                        pom.getValue(entry.getChildValue("classifier").orElse(null)),
                        pom.getValue(entry.getChildValue("scope").orElse(null)),
                        RemoveRedundantDependencyVersions.declaresOnlyCoordinatesVersionAndScope(entry));
            }

            private @Nullable String version(ResolvedPom pom, Xml.Tag entry) {
                String changedVersion = changedVersions.get(entry.getId());
                return changedVersion != null || renamed.contains(entry.getId()) ? changedVersion :
                        pom.getValue(entry.getChildValue("version").orElse(null));
            }

            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                Xml.Tag t = super.visitTag(tag, ctx);
                if (isManagedDependencyTag(oldGroupId, oldArtifactId)) {
                    if (newVersion != null) {
                        String currentVersionValue = t.getChildValue("version").orElse(null);
                        if (isImplicitlyDefinedVersionProperty(currentVersionValue)) {
                            return t;
                        }
                    }

                    if (newGroupId != null) {
                        t = (Xml.Tag) new ChangeTagValueVisitor<>(t.getChild("groupId").orElse(null), newGroupId).visitNonNull(t, ctx);
                    }
                    if (newArtifactId != null) {
                        t = (Xml.Tag) new ChangeTagValueVisitor<>(t.getChild("artifactId").orElse(null), newArtifactId).visitNonNull(t, ctx);
                    }
                    String renamedVersion = null;
                    ResolvedPom pom = getResolutionResult().getPom();
                    String changedGroupId = pom.getValue(t.getChildValue("groupId").orElse(newGroupId != null ? newGroupId : oldGroupId));
                    String changedArtifactId = pom.getValue(t.getChildValue("artifactId").orElse(newArtifactId != null ? newArtifactId : oldArtifactId));
                    if (newVersion != null) {
                        try {
                            Optional<Xml.Tag> versionTag = t.getChild("version");
                            if (versionTag.isPresent()) {
                                String resolvedNewVersion = resolveSemverVersion(ctx, changedGroupId, changedArtifactId, pom.getValue(versionTag.get().getValue().orElse(null)));
                                renamedVersion = resolvedNewVersion;
                                String versionTagValue = t.getChildValue("version").orElse(null);
                                if (versionTagValue == null || !safeVersionPlaceholdersToChange.contains(versionTagValue)) {
                                    t = (Xml.Tag) new ChangeTagValueVisitor<>(versionTag.get(), resolvedNewVersion).visitNonNull(t, ctx);
                                } else {
                                    t = changeChildTagValue(t, "version", resolvedNewVersion, ctx);
                                }
                            }
                        } catch (MavenDownloadingException e) {
                            if (isGlobPattern()) {
                                return tag;
                            }
                            return e.warn(t);
                        }
                    }
                    if (t != tag) {
                        maybeUpdateModel();
                        doAfterVisit(isManagedDependencyImportTag(oldGroupId, oldArtifactId) ?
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

            private GroupArtifactClassifierType managementKey(ResolvedPom pom, Xml.Tag dependency) {
                return new GroupArtifactClassifierType(
                        pom.getValue(dependency.getChildValue("groupId").orElse(null)),
                        pom.getValue(dependency.getChildValue("artifactId").orElse(null)),
                        pom.getValue(dependency.getChildValue("classifier").orElse(null)),
                        pom.getValue(dependency.getChildValue("type").orElse("jar")));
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

            @SuppressWarnings("ConstantConditions")
            private String resolveSemverVersion(ExecutionContext ctx, String groupId, String artifactId, @Nullable String currentVersion) throws MavenDownloadingException {
                if (versionComparator == null) {
                    return newVersion;
                }
                String finalCurrentVersion = currentVersion != null ? currentVersion : newVersion;
                String key = groupId + ':' + artifactId;
                List<String> versions = availableVersionsByArtifact.get(key);
                if (versions == null) {
                    MavenMetadata mavenMetadata = metadataFailures.insertRows(ctx, () -> downloadMetadata(groupId, artifactId, ctx));
                    versions = mavenMetadata.getVersioning().getVersions();
                    availableVersionsByArtifact.put(key, versions);
                }
                List<String> availableVersions = new ArrayList<>();
                for (String v : versions) {
                    if (versionComparator.isValid(finalCurrentVersion, v)) {
                        availableVersions.add(v);
                    }
                }
                return availableVersions.isEmpty() ? newVersion : max(availableVersions, versionComparator);
            }
        };
    }

    /// The requested pom as this recipe leaves it, for a pom whose document it has not visited yet. Each defined entry
    /// managing a key of `resolvedVersions` changes the way the visitor changes its tag, taking that key's resolved new
    /// version, or keeping its own when the value is `null`.
    Pom withChangedManagement(ResolvedPom pom, Map<GroupArtifact, @Nullable String> resolvedVersions) {
        Pom requested = pom.getRequested();
        return requested
                .withDependencyManagement(changedManagement(pom, requested.getDependencyManagement(), resolvedVersions))
                .withProfiles(ListUtils.map(requested.getProfiles(), profile -> profile.withDependencyManagement(
                        changedManagement(pom, profile.getDependencyManagement(), resolvedVersions))));
    }

    private List<ManagedDependency> changedManagement(ResolvedPom pom, List<ManagedDependency> block,
                                                      Map<GroupArtifact, @Nullable String> resolvedVersions) {
        Map<ManagedDependency, @Nullable String> changedVersions = new IdentityHashMap<>();
        Set<ManagedDependency> renamed = Collections.newSetFromMap(new IdentityHashMap<>());
        List<ManagedDependency> changed = ListUtils.map(block, md -> {
            if (!(md instanceof ManagedDependency.Defined) ||
                newVersion != null && MavenVisitor.IMPLICITLY_DEFINED_VERSION_PROPERTIES.contains(md.getVersion())) {
                return md;
            }
            GroupArtifact ga = new GroupArtifact(pom.getValue(md.getGroupId()), requireNonNull(pom.getValue(md.getArtifactId())));
            if (!resolvedVersions.containsKey(ga)) {
                return md;
            }
            String changedVersion = md.getVersion() == null ? null : resolvedVersions.get(ga);
            ManagedDependency c = ((ManagedDependency.Defined) md).withGav(new GroupArtifactVersion(
                    newGroupId != null ? newGroupId : md.getGroupId(),
                    newArtifactId != null ? newArtifactId : md.getArtifactId(),
                    changedVersion != null ? changedVersion : md.getVersion()));
            changedVersions.put(c, changedVersion);
            if (!managementKey(pom, c).equals(managementKey(pom, md))) {
                renamed.add(c);
            }
            return c;
        });
        if (changedVersions.isEmpty()) {
            return block;
        }
        Set<ManagedDependency> superseded = Collections.newSetFromMap(new IdentityHashMap<>());
        superseded.addAll(supersededEntries(changed,
                md -> managementKey(pom, md),
                changedVersions::containsKey,
                renamed::contains,
                md -> changedVersions.containsKey(md) ? changedVersions.get(md) : pom.getValue(md.getVersion()),
                md -> md instanceof ManagedDependency.Defined && isReplacedByManagedElsewhere(pom, (ManagedDependency.Defined) md)));
        return ListUtils.filter(changed, md -> !superseded.contains(md));
    }

    private static GroupArtifactClassifierType managementKey(ResolvedPom pom, ManagedDependency md) {
        if (!(md instanceof ManagedDependency.Defined)) {
            return new GroupArtifactClassifierType(pom.getValue(md.getGroupId()), pom.getValue(md.getArtifactId()), null, "pom");
        }
        ManagedDependency.Defined defined = (ManagedDependency.Defined) md;
        return new GroupArtifactClassifierType(
                pom.getValue(defined.getGroupId()),
                pom.getValue(defined.getArtifactId()),
                pom.getValue(defined.getClassifier()),
                pom.getValue(defined.getType() == null ? "jar" : defined.getType()));
    }

    private boolean isReplacedByManagedElsewhere(ResolvedPom pom, ManagedDependency.Defined md) {
        return isReplacedByManagedElsewhere(pom, pom.getValue(md.getGroupId()), pom.getValue(md.getArtifactId()),
                pom.getValue(md.getType()), pom.getValue(md.getClassifier()), pom.getValue(md.getScope()),
                md.getExclusions() == null || md.getExclusions().isEmpty());
    }

    /// The entries of one dependencyManagement block to remove so that each management key this pass changed has one
    /// entry, or none when an entry managed elsewhere replaces them all. The one kept is the entry already at those
    /// coordinates, or else the first, unless another one replaces it by version.
    ///
    /// @param version the resolved new version of an entry this pass changed, or else the entry's own version.
    ///                Null when that version is unknown, as for a renamed entry when the recipe has no new version.
    private static <E> List<E> supersededEntries(List<E> block, Function<E, GroupArtifactClassifierType> managementKey,
                                                 Predicate<E> changed, Predicate<E> renamed,
                                                 Function<E, @Nullable String> version, Predicate<E> replacedByManagedElsewhere) {
        List<E> superseded = new ArrayList<>();
        if (block.stream().noneMatch(changed)) {
            return superseded;
        }
        Map<GroupArtifactClassifierType, List<E>> byKey = new LinkedHashMap<>();
        for (E entry : block) {
            byKey.computeIfAbsent(managementKey.apply(entry), k -> new ArrayList<>()).add(entry);
        }
        for (List<E> entries : byKey.values()) {
            if (entries.stream().noneMatch(changed)) {
                continue;
            }
            E kept = entries.stream().filter(renamed.negate()).findFirst().orElse(null);
            if (kept == null) {
                // Any entry left in this block overrides the one managed elsewhere, so that entry replaces
                // the renamed ones only if it can replace each of them. Otherwise one it cannot replace is kept.
                kept = entries.stream().filter(replacedByManagedElsewhere.negate()).findFirst().orElse(null);
                if (kept == null) {
                    superseded.addAll(entries);
                    continue;
                }
            }
            for (E entry : entries) {
                if (entry != kept && replacesKept(version.apply(entry), version.apply(kept))) {
                    kept = entry;
                }
            }
            for (E entry : entries) {
                if (entry != kept) {
                    superseded.add(entry);
                }
            }
        }
        return superseded;
    }

    /// An entry replaces the kept one only when its version is exact and the kept one has no version or a lower
    /// exact one. An exact new version counts even when it is not published. A selector that matched nothing
    /// published keeps the kept entry, as does a kept version that is a range or placeholder.
    private static boolean replacesKept(@Nullable String version, @Nullable String keptVersion) {
        if (!isExact(version)) {
            return false;
        }
        return keptVersion == null ||
               isExact(keptVersion) &&
               new Version(version).compareTo(new Version(keptVersion)) > 0;
    }

    private static boolean isExact(@Nullable String version) {
        if (version == null || version.contains("${")) {
            return false;
        }
        Validated<VersionComparator> comparator = Semver.validate(version, null);
        return comparator.isValid() && comparator.getValue() instanceof ExactVersion;
    }

    private boolean isReplacedByManagedElsewhere(ResolvedPom pom, @Nullable String groupId, @Nullable String artifactId,
                                                 @Nullable String type, @Nullable String classifier, @Nullable String scope,
                                                 boolean declaresOnlyCoordinatesVersionAndScope) {
        if (groupId == null || artifactId == null) {
            return false;
        }
        ResolvedManagedDependency existing = pom.getManagedDependency(groupId, artifactId, type, classifier);
        if (existing == null) {
            return false;
        }
        // Subject to the version check below, an entry in this pom's top-level dependencyManagement replaces
        // the renamed one whatever else the renamed one declares, since a pom must not manage the same
        // coordinates twice. Any other existing entry replaces it only if both declare the same scope and
        // the renamed one declares no tags beyond groupId, artifactId, version, type, classifier and scope.
        if (!pom.getRequested().getDependencyManagement().contains(existing.getRequested()) &&
            (!declaresOnlyCoordinatesVersionAndScope || (scope == null ? null : Scope.fromName(scope)) != existing.getScope())) {
            return false;
        }
        if (newVersion == null) {
            return true;
        }
        VersionComparator versionComparator = Semver.validate(newVersion, versionPattern).getValue();
        return versionComparator != null && existing.getVersion() != null ?
                versionComparator.isValid(existing.getVersion(), existing.getVersion()) :
                newVersion.equals(existing.getVersion());
    }
}
