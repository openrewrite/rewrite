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
import org.openrewrite.internal.ListUtils;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.maven.internal.DependencyPlan;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.trait.MavenParent;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.Semver;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.tree.Xml;

import java.lang.ref.SoftReference;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.stream.Collectors.*;
import static org.openrewrite.internal.StringUtils.matchesGlob;
import static org.openrewrite.maven.RemoveRedundantDependencyVersions.Comparator.GTE;

@Value
@EqualsAndHashCode(callSuper = false)
public class ChangeParentPom extends ScanningRecipe<ChangeParentPom.Accumulator> {
    private static final String CHANGED_POMS = "org.openrewrite.maven.ChangeParentPom.changedPoms";

    transient MavenMetadataFailures metadataFailures = new MavenMetadataFailures(this);

    @Option(displayName = "Old group ID",
            description = "The group ID of the Maven parent pom to be changed away from.",
            example = "org.springframework.boot")
    String oldGroupId;

    @Option(displayName = "New group ID",
            description = "The group ID of the new maven parent pom to be adopted. If this argument is omitted it defaults to the value of `oldGroupId`.",
            example = "org.springframework.boot",
            required = false)
    @Nullable
    String newGroupId;

    @Option(displayName = "Old artifact ID",
            description = "The artifact ID of the maven parent pom to be changed away from.",
            example = "spring-boot-starter-parent")
    String oldArtifactId;

    @Option(displayName = "New artifact ID",
            description = "The artifact ID of the new maven parent pom to be adopted. If this argument is omitted it defaults to the value of `oldArtifactId`.",
            example = "spring-boot-starter-parent",
            required = false)
    @Nullable
    String newArtifactId;

    @Option(displayName = "New version",
            description = "An exact version number or node-style semver selector used to select the version number.",
            example = "29.X")
    String newVersion;

    @Option(displayName = "Old relative path",
            description = "The relativePath of the maven parent pom to be changed away from. " +
                          "Use an empty String to match `<relativePath />`, use `../pom.xml` to match the default value.",
            example = "../../pom.xml",
            required = false)
    @Nullable
    String oldRelativePath;

    @Option(displayName = "New relative path",
            description = "New relative path attribute for parent lookup.",
            example = "../pom.xml",
            required = false)
    @Nullable
    String newRelativePath;

    @Option(displayName = "Version pattern",
            description = "Allows version selection to be extended beyond the original Node Semver semantics. So for example," +
                          "Setting 'version' to \"25-29\" can be paired with a metadata pattern of \"-jre\" to select Guava 29.0-jre",
            example = "-jre",
            required = false)
    @Nullable
    String versionPattern;

    @Option(displayName = "Allow version downgrades",
            description = "If the new parent has the same group/artifact, this flag can be used to only upgrade the " +
                          "version if the target version is newer than the current.",
            required = false)
    @Nullable
    Boolean allowVersionDowngrades;

    @Option(displayName = "Except",
            description = "Accepts a list of GAVs that should be retained when calling `RemoveRedundantDependencyVersions`.",
            example = "com.jcraft:jsch",
            required = false)
    @Nullable
    List<String> except;

    String displayName = "Change Maven parent";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s:%s:%s`", newGroupId, newArtifactId, newVersion);
    }

    String description = "Change the parent pom of a Maven pom.xml by matching the existing parent via groupId and artifactId, " +
                "and updating it to a new groupId, artifactId, version, and optional relativePath. " +
                "Also updates the project to retain dependency management and properties previously inherited from the old parent that are no longer provided by the new parent. " +
                "Only what the project uses is retained: a managed version is copied in only for a dependency that this pom or one of its modules declares without a version, " +
                "and a property only when the pom references it. " +
                "Removes redundant dependency versions already managed by the new parent.";

    @JsonCreator
    public ChangeParentPom(String oldGroupId,
                           @Nullable String newGroupId,
                           String oldArtifactId,
                           @Nullable String newArtifactId,
                           String newVersion,
                           @Nullable String oldRelativePath,
                           @Nullable String newRelativePath,
                           @Nullable String versionPattern,
                           @Nullable Boolean allowVersionDowngrades,
                           @Nullable List<String> except) {
        this.oldGroupId = oldGroupId;
        this.newGroupId = newGroupId;
        this.oldArtifactId = oldArtifactId;
        this.newArtifactId = newArtifactId;
        this.newVersion = newVersion;
        this.oldRelativePath = oldRelativePath;
        this.newRelativePath = newRelativePath;
        this.versionPattern = versionPattern;
        this.allowVersionDowngrades = allowVersionDowngrades;
        this.except = except;
    }

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        //noinspection ConstantConditions
        if (newVersion != null) {
            validated = validated.and(Semver.validate(newVersion, versionPattern));
        }
        return validated;
    }

    public static class Accumulator {
        /**
         * The new parent of each pom whose {@code <parent>} is being changed, keyed by that pom's resolved GAV.
         */
        final Map<ResolvedGroupArtifactVersion, Parent> newParentByPom = new ConcurrentHashMap<>();

        /**
         * The dependency management that the edit phase restores in each changed pom, for resolving its descendants.
         * Finding it visits every module below the changed pom, so it is kept rather than found again for each.
         */
        final Map<ResolvedGroupArtifactVersion, List<ManagedDependency>> restoredManagementByPom = new ConcurrentHashMap<>();

        /**
         * Whether the scan made any requests of the plan that have yet to be answered.
         */
        boolean awaitingPlan;

        /**
         * What the plan has this recipe do to a pom's parent. A pom that isn't here is decided as it is visited.
         */
        final Map<Path, DependencyPlan.ParentWrite> planned = new HashMap<>();

        /**
         * Parent versions that other recipes asked for and that lost, newest first.
         */
        final Map<ResolvedGroupArtifactVersion, List<String>> passedOverByPom = new HashMap<>();

        void followPlan(List<DependencyPlan.ParentWrite> writes) {
            for (DependencyPlan.ParentWrite write : writes) {
                ResolvedGroupArtifactVersion pom = write.getPomGav();
                planned.put(write.getPom(), write);
                passedOverByPom.put(pom, write.getPassedOver());
                Parent parent = write.getVersion() == null ? null :
                        write.getParent().withGav(write.getParent().getGav().withVersion(write.getVersion()));
                if (parent == null) {
                    newParentByPom.remove(pom);
                    restoredManagementByPom.remove(pom);
                } else if (!parent.equals(newParentByPom.put(pom, parent))) {
                    restoredManagementByPom.remove(pom);
                }
            }
        }
    }

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator();
    }

    private @Nullable String findAcceptableVersion(String groupId, String artifactId, String currentVersion,
                                                   MavenResolutionResult mrr, ExecutionContext ctx) throws MavenDownloadingException {
        VersionSelector versions = VersionSelector.of(newVersion, versionPattern, metadataFailures);
        MavenPomDownloader downloader = MavenPomDownloader.of(mrr, ctx);
        List<MavenRepository> repositories = mrr.getPom().getRepositories();
        GroupArtifactVersion current = new GroupArtifactVersion(groupId, artifactId, currentVersion);
        if (Boolean.TRUE.equals(allowVersionDowngrades)) {
            return versions.select(current.asGroupArtifact(), currentVersion, downloader, repositories, ctx);
        }
        String newer = versions.upgrade(current, downloader, repositories, ctx);
        if (newer == null && versions.getVersionComparator().isValid(currentVersion, currentVersion) &&
            VersionSelector.isPublished(current, downloader, repositories)) {
            // The other coordinates or the relative path can still change
            return currentVersion;
        }
        return newer;
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                if (isProjectTag()) {
                    return super.visitTag(tag, ctx);
                }
                MavenParent parent = oldParent().get(getCursor()).orElse(null);
                if (parent != null) {
                    MavenResolutionResult mrr = getResolutionResult();
                    String currentVersion = parent.getVersion();
                    if (currentVersion == null) {
                        return tag;
                    }

                    String targetGroupId = newGroupId != null ? newGroupId : parent.getGroupId();
                    String targetArtifactId = newArtifactId != null ? newArtifactId : parent.getArtifactId();

                    try {
                        String targetVersion = findAcceptableVersion(targetGroupId, targetArtifactId, currentVersion, mrr, ctx);
                        DependencyPlan plan = DependencyPlan.current(ctx);
                        if (plan != null && targetGroupId.equals(parent.getGroupId()) && targetArtifactId.equals(parent.getArtifactId())) {
                            acc.awaitingPlan = true;
                            plan.requestParent(getCursor().firstEnclosingOrThrow(Xml.Document.class), mrr.getPom().getGav(),
                                    new Parent(new GroupArtifactVersion(targetGroupId, targetArtifactId, currentVersion), targetRelativePath(parent)),
                                    currentVersion, newVersion,
                                    currentVersion.equals(targetVersion) ? null : targetVersion);
                        }
                        if (targetVersion != null) {
                            if (!isChange(parent, targetGroupId, targetArtifactId, targetVersion)) {
                                return tag;
                            }

                            Parent updatedParentRef = new Parent(
                                    new GroupArtifactVersion(targetGroupId, targetArtifactId, targetVersion),
                                    targetRelativePath(parent));
                            // Descendants can inherit the change only if this pom resolves against its new parent.
                            resolveAgainst(mrr, updatedParentRef, emptyList(), acc, ctx);
                            acc.newParentByPom.put(mrr.getPom().getGav(), updatedParentRef);
                        }
                    } catch (MavenDownloadingException e) {
                        // The edit-phase visitor re-attempts the download for the changed pom and surfaces
                        // any failure there; nothing needs to be recorded for descendants in that case.
                    } catch (MavenParsingException e) {
                        // The new parent may not manage versions this pom needs, so the model is invalid here.
                        // The edit visitor copies those managed versions in after it changes the parent.
                    }
                }
                return tag;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return Preconditions.check(new MavenVisitor<ExecutionContext>() {
            @Override
            public Xml visitDocument(Xml.Document document, ExecutionContext ctx) {
                MavenResolutionResult mrr = getResolutionResult();
                while (mrr != null) {
                    if (acc.newParentByPom.containsKey(mrr.getPom().getGav())) {
                        return SearchResult.found(document);
                    }
                    Parent parent = mrr.getPom().getRequested().getParent();
                    if (parent != null &&
                        matchesGlob(parent.getArtifactId(), oldArtifactId) &&
                        matchesGlob(parent.getGroupId(), oldGroupId)) {
                        return SearchResult.found(document);
                    }
                    mrr = mrr.getParent();
                }
                return document;
            }
        }, new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                // Not from the precondition above, where data table rows are discarded
                DependencyPlan plan = DependencyPlan.current(ctx);
                if (plan != null && acc.awaitingPlan) {
                    acc.awaitingPlan = false;
                    acc.followPlan(plan.parentWrites(ctx));
                }
                Xml.Document d = super.visitDocument(document, ctx);

                // Descendants of a changed pom (the changed poms themselves are edited in visitTag): re-parent
                // this pom onto the changed ancestor's re-resolved marker and let UpdateMavenModel re-resolve
                // this pom's own model against it.
                MavenResolutionResult mrr = d.getMarkers().findFirst(MavenResolutionResult.class).orElse(null);
                if (mrr != null && !acc.newParentByPom.containsKey(mrr.getPom().getGav())) {
                    MavenResolutionResult reparented = reparentOntoChangedAncestor(mrr, acc, ctx);
                    if (reparented != null) {
                        d = pinVersionsDroppedByChangedAncestor(d, mrr, reparented, ctx);
                        d = d.withMarkers(d.getMarkers().computeByType(mrr,
                                (original, ignored) -> reparented));
                        maybeUpdateModel();
                        doAfterVisit(new RemoveRedundantDependencyVersions(null, null, GTE, except).getVisitor());
                    }
                }
                return d;
            }

            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                Xml.Tag t = super.visitTag(tag, ctx);

                MavenParent parent = oldParent().get(getCursor()).orElse(null);
                if (parent != null) {
                    MavenResolutionResult mrr = getResolutionResult();
                    ResolvedPom resolvedPom = mrr.getPom();
                    String oldVersion = parent.getVersion();
                    if (oldVersion == null) {
                        return t;
                    }
                    String currentGroupId = parent.getGroupId();
                    String targetGroupId = newGroupId == null ? currentGroupId : newGroupId;
                    String currentArtifactId = parent.getArtifactId();
                    String targetArtifactId = newArtifactId == null ? currentArtifactId : newArtifactId;
                    DependencyPlan.ParentWrite planned = acc.planned.get(getCursor().firstEnclosingOrThrow(Xml.Document.class).getSourcePath());
                    if (planned != null && planned.getVersion() == null) {
                        return t;
                    }
                    try {
                        String targetVersion = planned != null ? planned.getVersion() :
                                findAcceptableVersion(targetGroupId, targetArtifactId, oldVersion, mrr, ctx);
                        if (targetVersion == null ||
                            !isChange(parent, targetGroupId, targetArtifactId, targetVersion)) {
                            return t;
                        }

                        MavenParent changed = parent.withDeclaredRelativePath(targetRelativePath(parent));
                        if (!targetGroupId.equals(currentGroupId)) {
                            changed = changed.withDeclaredGroupId(targetGroupId);
                        }
                        if (!targetArtifactId.equals(currentArtifactId)) {
                            changed = changed.withDeclaredArtifactId(targetArtifactId);
                        }
                        if (!targetVersion.equals(oldVersion)) {
                            changed = changed.withDeclaredVersion(targetVersion);
                        }

                        // Retain managed versions from the old parent that are not managed in the new parent
                        MavenPomDownloader mpd = new MavenPomDownloader(mrr.getProjectPoms(), ctx, MavenExecutionContextView.view(ctx).effectiveSettings(mrr), mrr.getActiveProfiles());
                        ResolvedPom oldParent = mpd.download(new GroupArtifactVersion(currentGroupId, currentArtifactId, oldVersion), null, resolvedPom, resolvedPom.getRepositories())
                                .resolve(emptyList(), mpd, ctx);
                        ResolvedPom newParent = mpd.download(new GroupArtifactVersion(targetGroupId, targetArtifactId, targetVersion), null, resolvedPom, resolvedPom.getRepositories())
                                .resolve(emptyList(), mpd, ctx);
                        // Inspect this pom plus any descendant modules that inherit from it, so dependency
                        // management dropped by the new parent can be restored in this (local) parent on
                        // behalf of child modules that declare those dependencies without an explicit version.
                        List<ResolvedManagedDependency> dependenciesWithoutExplicitVersions = fromLastParentManaging(
                                getDependenciesUnmanagedByNewParent(mrr, newParent), newParent,
                                acc.passedOverByPom.getOrDefault(resolvedPom.getGav(), emptyList()), resolvedPom, mpd, ctx);
                        for (ResolvedManagedDependency dep : dependenciesWithoutExplicitVersions) {
                            doAfterVisit(new AddManagedDependencyVisitor(
                                    dep.getGroupId(), dep.getArtifactId(), dep.getVersion() == null ? "" : dep.getVersion(),
                                    dep.getScope() == null ? null : dep.getScope().toString().toLowerCase(), dep.getType(), dep.getClassifier(), null));
                        }

                        Map<String, String> oldParentProps = oldParent.getProperties();
                        Map<String, String> newParentProps = newParent.getProperties();
                        // Retain properties from the old parent that are not present in the new parent
                        Map<String, String> propertiesInUse = getPropertiesInUse(getCursor().firstEnclosingOrThrow(Xml.Document.class), oldParentProps, ctx);
                        for (Map.Entry<String, String> propInUse : propertiesInUse.entrySet()) {
                            //noinspection ConstantValue
                            if (!newParentProps.containsKey(propInUse.getKey()) && propInUse.getValue() != null) {
                                // The resolved value is unescaped
                                String value = propInUse.getValue().replace("&", "&amp;").replace("<", "&lt;");
                                doAfterVisit(new AddPropertyVisitor(propInUse.getKey(), value, true));
                            }
                        }

                        maybeUpdateModel();
                        doAfterVisit(new RemoveRedundantDependencyVersions(null, null, GTE, except).getVisitor());
                        DependencyPlan plan = DependencyPlan.current(ctx);
                        if (plan != null && planned == null && !targetVersion.equals(oldVersion) &&
                            targetGroupId.equals(currentGroupId) && targetArtifactId.equals(currentArtifactId)) {
                            plan.upgradesParentUnplanned(getCursor().firstEnclosingOrThrow(Xml.Document.class),
                                    new GroupArtifactVersion(currentGroupId, currentArtifactId, oldVersion), newVersion, targetVersion, ctx);
                        }
                        return changed.getTree();
                    } catch (MavenDownloadingException e) {
                        for (Map.Entry<MavenRepository, String> repositoryResponse : e.getRepositoryResponses().entrySet()) {
                            MavenRepository repository = repositoryResponse.getKey();
                            metadataFailures.insertRow(ctx, new MavenMetadataFailures.Row(targetGroupId, targetArtifactId, newVersion,
                                    repository.getUri(), repository.getSnapshots(), repository.getReleases(), repositoryResponse.getValue()));
                        }
                        return e.warn(tag);
                    }
                }
                return t;
            }
        });
    }

    /**
     * The parent to change away from. The scan and the edit must agree on it, as the scan's changed poms are what
     * their modules are resolved against.
     */
    private MavenParent.Matcher oldParent() {
        return new MavenParent.Matcher().groupId(oldGroupId).artifactId(oldArtifactId).relativePath(oldRelativePath);
    }

    private @Nullable String targetRelativePath(MavenParent parent) {
        return newRelativePath != null ? newRelativePath : parent.getDeclaredRelativePath();
    }

    private boolean isChange(MavenParent parent, String targetGroupId, String targetArtifactId, String targetVersion) {
        return !targetGroupId.equals(parent.getGroupId()) ||
               !targetArtifactId.equals(parent.getArtifactId()) ||
               !targetVersion.equals(parent.getVersion()) ||
               !Objects.equals(targetRelativePath(parent), parent.getDeclaredRelativePath());
    }

    private static final Pattern PROPERTY_PATTERN = Pattern.compile("\\$\\{([^}]+)}");

    private static Map<String, String> getPropertiesInUse(Xml.Document pomXml, Map<String, String> oldParentProps, ExecutionContext ctx) {
        Map<String, String> cascadedProps = new HashMap<>(oldParentProps);
        Set<String> referencedProps = new HashSet<>();
        new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext context) {
                Xml.Tag t = super.visitTag(tag, context);
                if (t.getContent() != null && t.getContent().size() == 1 && t.getContent().get(0) instanceof Xml.CharData) {
                    String text = ((Xml.CharData) t.getContent().get(0)).getText().trim();
                    if (isPropertyTag()) {
                        cascadedProps.put(t.getName(), text);
                    }
                    Matcher m = PROPERTY_PATTERN.matcher(text);
                    while (m.find()) {
                        String propertyName = m.group(1).trim();
                        if (!isGlobalProperty(propertyName)) {
                            referencedProps.add(propertyName);
                        }
                    }
                }
                return t;
            }

            private boolean isGlobalProperty(String propertyName) {
                return propertyName.startsWith("project.") || propertyName.startsWith("env.") ||
                        propertyName.startsWith("settings.") || "basedir".equals(propertyName);
            }
        }.visitNonNull(pomXml, ctx);
        return referencedProps.stream()
                .filter(cascadedProps::containsKey)
                .collect(toMap(p -> p, cascadedProps::get));
    }

    /**
     * If {@code mrr} descends from a pom whose {@code <parent>} is being changed (an entry in
     * {@code newParentByPom}), return {@code mrr} re-parented onto that changed ancestor's re-resolved marker,
     * so this pom's view of its parent - including the parent's re-resolved dependency management - reflects
     * the new parent. {@link UpdateMavenModel} then re-resolves this pom's own model against it.
     * {@code UpdateMavenModel} re-resolves a pom and its modules but never its parent, so the ancestor must be
     * supplied already re-resolved here. Returns {@code null} when no ancestor is being changed.
     */
    private static @Nullable MavenResolutionResult reparentOntoChangedAncestor(
            MavenResolutionResult mrr, Accumulator acc, ExecutionContext ctx) {
        MavenResolutionResult parent = mrr.getParent();
        if (parent == null) {
            return null;
        }
        ResolvedPom updatedParentPom = updatedPom(parent, acc, ctx);
        MavenResolutionResult updatedParent = updatedParentPom == null ?
                reparentOntoChangedAncestor(parent, acc, ctx) :
                parent.withPom(updatedParentPom);
        if (updatedParent == null) {
            return null;
        }
        return mrr.withParent(updatedParent);
    }

    /**
     * The pom as its descendants need to see it, or null when its parent isn't being changed or can't be resolved.
     * It is resolved against the new parent and declares the dependency management that the edit phase restores in
     * it. Without that, a descendant would find no version at all for a dependency it declares without one.
     */
    private static @Nullable ResolvedPom updatedPom(MavenResolutionResult mrr, Accumulator acc, ExecutionContext ctx) {
        ResolvedGroupArtifactVersion gav = mrr.getPom().getGav();
        Parent newParent = acc.newParentByPom.get(gav);
        if (newParent == null || newParent.equals(mrr.getPom().getRequested().getParent())) {
            return null;
        }
        List<ManagedDependency> restored = acc.restoredManagementByPom.get(gav);
        ResolvedPom updated = null;
        try {
            if (restored == null) {
                updated = resolveAgainst(mrr, newParent, emptyList(), acc, ctx);
                restored = restoredManagement(mrr, updated, newParent, acc.passedOverByPom.getOrDefault(gav, emptyList()), ctx);
                acc.restoredManagementByPom.put(gav, restored);
                if (restored.isEmpty()) {
                    return updated;
                }
            }
            return resolveAgainst(mrr, newParent, restored, acc, ctx);
        } catch (MavenDownloadingException e) {
            // The changed pom's own edit reports the failure
            return updated;
        }
    }

    /**
     * Every module keeps the returned model in its marker, so modules of the same changed pom get the same instance.
     */
    private static ResolvedPom resolveAgainst(MavenResolutionResult mrr, Parent newParent, List<ManagedDependency> restored,
                                              Accumulator acc, ExecutionContext ctx) throws MavenDownloadingException {
        Pom requested = mrr.getPom().getRequested();
        Pom changed = requested
                .withParent(newParent)
                .withDependencyManagement(ListUtils.concatAll(requested.getDependencyManagement(), restored));
        Map<Pom, SoftReference<ResolvedPom>> changedPoms = changedPoms(acc, ctx);
        SoftReference<ResolvedPom> cached = changedPoms.get(changed);
        ResolvedPom resolved = cached == null ? null : cached.get();
        if (resolved == null) {
            resolved = mrr.getPom().withRequested(changed).resolve(ctx, reactorDownloader(mrr, ctx));
            changedPoms.put(changed, new SoftReference<>(resolved));
        }
        return resolved;
    }

    /**
     * The models live in the execution context because an accumulator must not hold them.
     */
    private static Map<Pom, SoftReference<ResolvedPom>> changedPoms(Accumulator acc, ExecutionContext ctx) {
        Map<Accumulator, Map<Pom, SoftReference<ResolvedPom>>> byAccumulator = ctx.computeMessageIfAbsent(CHANGED_POMS,
                k -> Collections.synchronizedMap(new WeakHashMap<>()));
        return byAccumulator.computeIfAbsent(acc, k -> new ConcurrentHashMap<>());
    }

    /**
     * Unlike {@link MavenPomDownloader#of}, finds a parent that is itself in the project.
     */
    private static MavenPomDownloader reactorDownloader(MavenResolutionResult mrr, ExecutionContext ctx) {
        return new MavenPomDownloader(mrr.getProjectPoms(), ctx,
                MavenExecutionContextView.view(ctx).effectiveSettings(mrr), mrr.getActiveProfiles());
    }

    /**
     * Read off the original resolution, as the one against the new parent no longer holds the dropped entries.
     */
    private static List<ManagedDependency> restoredManagement(MavenResolutionResult original, ResolvedPom updated,
                                                              Parent newParent, List<String> passedOver,
                                                              ExecutionContext ctx) throws MavenDownloadingException {
        MavenPomDownloader downloader = reactorDownloader(original, ctx);
        ResolvedPom newParentPom = downloader.download(newParent.getGav(), null, updated, updated.getRepositories())
                .resolve(emptyList(), downloader, ctx);
        List<ManagedDependency> restored = new ArrayList<>();
        for (ResolvedManagedDependency dep : fromLastParentManaging(getDependenciesUnmanagedByNewParent(original, newParentPom),
                newParentPom, passedOver, updated, downloader, ctx)) {
            restored.add(new ManagedDependency.Defined(dep.getGav(),
                    dep.getScope() == null ? null : dep.getScope().toString().toLowerCase(),
                    dep.getType(), dep.getClassifier(), null));
        }
        return restored;
    }

    /**
     * Write back an explicit version for any dependency this pom declares without one that the changed ancestor
     * no longer manages. The ancestor restores management only for the modules it can see, and its snapshot of
     * them predates any edit made earlier in the same run, so a module whose version was stripped as redundant
     * by an earlier recipe has to restore it here or resolve to no version at all.
     */
    private static Xml.Document pinVersionsDroppedByChangedAncestor(Xml.Document document, MavenResolutionResult before,
                                                                    MavenResolutionResult reparented, ExecutionContext ctx) {
        ResolvedPom beforePom = before.getPom();
        List<Dependency> withoutExplicitVersion = new ArrayList<>();
        for (Dependency dep : beforePom.getRequested().getDependencies()) {
            if (dep.getVersion() == null) {
                withoutExplicitVersion.add(dep);
            }
        }
        if (withoutExplicitVersion.isEmpty()) {
            return document;
        }

        Map<String, String> pinned = new LinkedHashMap<>();
        try {
            MavenPomDownloader mpd = new MavenPomDownloader(reparented.getProjectPoms(), ctx, reparented.getMavenSettings(), reparented.getActiveProfiles());
            ResolvedPom afterPom = reparented.getPom().resolve(ctx, mpd);
            for (Dependency dep : withoutExplicitVersion) {
                String groupId = beforePom.getValue(dep.getGroupId());
                String artifactId = beforePom.getValue(dep.getArtifactId());
                if (artifactId == null || afterPom.getManagedVersion(groupId, artifactId, dep.getType(), dep.getClassifier()) != null) {
                    continue;
                }
                String version = beforePom.getManagedVersion(groupId, artifactId, dep.getType(), dep.getClassifier());
                if (version != null) {
                    pinned.put(dependencyKey(dep.getGroupId(), dep.getArtifactId(), dep.getType(), dep.getClassifier()), version);
                }
            }
        } catch (MavenDownloadingException e) {
            return document;
        }
        if (pinned.isEmpty()) {
            return document;
        }

        return (Xml.Document) new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                Xml.Tag t = super.visitTag(tag, ctx);
                if (isDependencyTag() && !t.getChild("version").isPresent()) {
                    String version = pinned.get(dependencyKey(t.getChildValue("groupId").orElse(null),
                            t.getChildValue("artifactId").orElse(null),
                            t.getChildValue("type").orElse(null),
                            t.getChildValue("classifier").orElse(null)));
                    if (version != null) {
                        t = (Xml.Tag) new AddToTagVisitor<>(t, Xml.Tag.build("<version>" + version + "</version>"),
                                new MavenTagInsertionComparator(t.getChildren())).visitNonNull(t, ctx, getCursor().getParentOrThrow());
                    }
                }
                return t;
            }
        }.visitNonNull(document, ctx);
    }

    private static String dependencyKey(@Nullable String groupId, @Nullable String artifactId,
                                        @Nullable String type, @Nullable String classifier) {
        return groupId + ":" + artifactId + ":" + (type == null ? "jar" : type) + ":" + classifier;
    }

    private static void collectDescendantModules(MavenResolutionResult mrr, List<MavenResolutionResult> out) {
        for (MavenResolutionResult module : mrr.getModules()) {
            out.add(module);
            collectDescendantModules(module, out);
        }
    }

    private static List<ResolvedManagedDependency> getDependenciesUnmanagedByNewParent(MavenResolutionResult mrr, ResolvedPom newParent) {
        // Remove from the list any that would still be managed under the new parent
        Set<GroupArtifact> newParentManagedGa = newParent.getDependencyManagement().stream()
                .map(dep -> new GroupArtifact(dep.getGav().getGroupId(), dep.getGav().getArtifactId()))
                .collect(toSet());

        List<MavenResolutionResult> modules = new ArrayList<>();
        modules.add(mrr);
        collectDescendantModules(mrr, modules);

        Map<GroupArtifact, ResolvedManagedDependency> unmanaged = new LinkedHashMap<>();
        for (MavenResolutionResult module : modules) {
            for (ResolvedManagedDependency dep : getManagementInheritedFromParent(module)) {
                GroupArtifact ga = new GroupArtifact(dep.getGav().getGroupId(), dep.getGav().getArtifactId());
                if (!newParentManagedGa.contains(ga)) {
                    unmanaged.putIfAbsent(ga, dep);
                }
            }
        }
        return new ArrayList<>(unmanaged.values());
    }

    /**
     * The dropped dependencies at the version in the newest passed-over parent that managed them, which is the
     * version closest to what the new parent works with.
     */
    private static List<ResolvedManagedDependency> fromLastParentManaging(List<ResolvedManagedDependency> dropped, ResolvedPom newParent,
                                                                          List<String> passedOver, ResolvedPom pom,
                                                                          MavenPomDownloader downloader, ExecutionContext ctx) {
        Map<GroupArtifact, ResolvedManagedDependency> unsettled = new LinkedHashMap<>();
        for (ResolvedManagedDependency dep : dropped) {
            unsettled.put(dep.getGav().asGroupArtifact(), dep);
        }
        List<ResolvedManagedDependency> result = new ArrayList<>();
        for (String version : passedOver) {
            if (unsettled.isEmpty()) {
                break;
            }
            ResolvedPom parent;
            try {
                parent = downloader.download(newParent.getGav().asGroupArtifactVersion().withVersion(version), null, pom, pom.getRepositories())
                        .resolve(emptyList(), downloader, ctx);
            } catch (MavenDownloadingException e) {
                // The project never uses this parent, so an older one can answer instead
                continue;
            }
            for (ResolvedManagedDependency managed : parent.getDependencyManagement()) {
                if (unsettled.remove(managed.getGav().asGroupArtifact()) != null) {
                    result.add(managed);
                }
            }
        }
        result.addAll(unsettled.values());
        return result;
    }

    private static List<ResolvedManagedDependency> getManagementInheritedFromParent(MavenResolutionResult mrr) {
        ResolvedPom resolvedPom = mrr.getPom();

        // Dependencies managed by the current pom's own dependency management are irrelevant to parent upgrade
        List<ManagedDependency> locallyManaged = resolvedPom.getRequested().getDependencyManagement();

        Set<GroupArtifactVersion> requestedWithoutExplicitVersion = resolvedPom.getRequested().getDependencies().stream()
                .filter(dep -> dep.getVersion() == null)
                // Dependencies explicitly managed by the current pom require no changes
                .filter(dep -> locallyManaged.stream()
                        .noneMatch(it -> {
                            String groupId = resolvedPom.getValue(it.getGroupId());
                            String artifactId = resolvedPom.getValue(it.getArtifactId());
                            return Objects.equals(dep.getGroupId(),groupId) && Objects.equals(dep.getArtifactId(), artifactId);
                        }))
                .map(dep -> new GroupArtifactVersion(dep.getGroupId(), dep.getArtifactId(), null))
                .collect(toCollection(LinkedHashSet::new));

        if (requestedWithoutExplicitVersion.isEmpty()) {
            return emptyList();
        }

        return resolvedPom.getDependencyManagement().stream()
                .filter(dep -> requestedWithoutExplicitVersion.contains(dep.getGav().withVersion(null)))
                // Exclude dependencies managed by a bom imported by the current pom
                .filter(dep -> dep.getBomGav() == null || locallyManaged.stream()
                        .noneMatch(it -> {
                            String groupId = resolvedPom.getValue(it.getGroupId());
                            String artifactId = resolvedPom.getValue(it.getArtifactId());
                            return dep.getBomGav().getGroupId().equals(groupId) && dep.getBomGav().getArtifactId().equals(artifactId);
                        }))
                .collect(toList());
    }
}
