/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.gradle;

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.internal.AffixedVersion;
import org.openrewrite.gradle.internal.DependencyPlan;
import org.openrewrite.gradle.internal.ProjectRepositories;
import org.openrewrite.gradle.internal.RequestedVersion;
import org.openrewrite.gradle.internal.SharedDeclarations;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.search.FindGradleProject;
import org.openrewrite.gradle.trait.ExtraProperty;
import org.openrewrite.gradle.trait.GradleDependency;
import org.openrewrite.gradle.trait.GradleMultiDependency;
import org.openrewrite.gradle.trait.SpringDependencyManagementPluginEntry;
import org.openrewrite.gradle.trait.VersionCatalog;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.marker.Markup;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.VersionSelector;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.properties.PropertiesVisitor;
import org.openrewrite.properties.tree.Properties;
import org.openrewrite.semver.DependencyMatcher;
import org.openrewrite.semver.Semver;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import static java.util.Objects.requireNonNull;

@Value
@EqualsAndHashCode(callSuper = false)
public class ChangeDependency extends ScanningRecipe<ChangeDependency.Accumulator> {
    private static final String GRADLE_PROPERTIES_FILE_NAME = "gradle.properties";

    @EqualsAndHashCode.Exclude
    MavenMetadataFailures metadataFailures = new MavenMetadataFailures(this);

    @Option(displayName = "Old groupId",
            description = "The old groupId to replace. The groupId is the first part of a dependency coordinate 'com.google.guava:guava:VERSION'. Supports glob expressions.",
            example = "org.openrewrite.recipe")
    String oldGroupId;

    @Option(displayName = "Old artifactId",
            description = "The old artifactId to replace. The artifactId is the second part of a dependency coordinate 'com.google.guava:guava:VERSION'. Supports glob expressions.",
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
            description = "An exact version number or node-style semver selector used to select the version number. " +
                    "You can also use `latest.release` for the latest available version and `latest.patch` if " +
                    "the current version is a valid semantic version. For more details, you can look at the documentation " +
                    "page of [version selectors](https://docs.openrewrite.org/reference/dependency-version-selectors).",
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
            description = "If the old dependency has a managed version, this flag can be used to explicitly set the version on the new dependency. " +
                    "WARNING: No check is done on the NEW dependency to verify if it is managed, it relies on whether the OLD dependency had a managed version. " +
                    "The default for this flag is `false`.",
            required = false)
    @Nullable
    Boolean overrideManagedVersion;

    @Option(displayName = "Update dependency management",
            description = "Also update the dependency management section. The default for this flag is `true`.",
            required = false)
    @Nullable
    Boolean changeManagedDependency;

    @JsonCreator
    public ChangeDependency(String oldGroupId, String oldArtifactId, @Nullable String newGroupId, @Nullable String newArtifactId, @Nullable String newVersion, @Nullable String versionPattern, @Nullable Boolean overrideManagedVersion, @Nullable Boolean changeManagedDependency) {
        this.oldGroupId = oldGroupId;
        this.oldArtifactId = oldArtifactId;
        this.newGroupId = newGroupId;
        this.newArtifactId = newArtifactId;
        this.newVersion = newVersion;
        this.versionPattern = versionPattern;
        this.overrideManagedVersion = overrideManagedVersion;
        this.changeManagedDependency = changeManagedDependency;
    }

    public ChangeDependency(String oldGroupId, String oldArtifactId, @Nullable String newGroupId, @Nullable String newArtifactId, @Nullable String newVersion, @Nullable String versionPattern, @Nullable Boolean overrideManagedVersion) {
        this(oldGroupId, oldArtifactId, newGroupId, newArtifactId, newVersion, versionPattern, overrideManagedVersion, true);
    }

    String displayName = "Change Gradle dependency";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s:%s`", oldGroupId, oldArtifactId);
    }

    String description = "Change a Gradle dependency coordinates. The `newGroupId` or `newArtifactId` **MUST** be different from before.";

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        if (newVersion != null) {
            validated = validated.and(Semver.validate(newVersion, versionPattern));
        }
        validated = validated.and(Validated.required("newGroupId", newGroupId).or(Validated.required("newArtifactId", newArtifactId)));
        return validated.and(Validated.test(
                "coordinates",
                "newGroupId OR newArtifactId must be different from before",
                this,
                r -> {
                    boolean sameGroupId = StringUtils.isBlank(r.newGroupId) || Objects.equals(r.oldGroupId, r.newGroupId);
                    boolean sameArtifactId = StringUtils.isBlank(r.newArtifactId) || Objects.equals(r.oldArtifactId, r.newArtifactId);
                    return !(sameGroupId && sameArtifactId);
                }
        ));
    }

    private String newGroupPattern() {
        return StringUtils.isBlank(newGroupId) ? oldGroupId : newGroupId;
    }

    private String newArtifactPattern() {
        return StringUtils.isBlank(newArtifactId) ? oldArtifactId : newArtifactId;
    }

    private DependencyMatcher oldDependencyMatcher() {
        return requireNonNull(DependencyMatcher.build(oldGroupId + ":" + oldArtifactId).getValue());
    }

    private DependencyMatcher newDependencyMatcher() {
        return requireNonNull(DependencyMatcher.build(newGroupPattern() + ":" + newArtifactPattern()).getValue());
    }

    private static boolean requestsOldAndNew(GradleDependencyConfiguration configuration, DependencyMatcher oldMatcher, DependencyMatcher newMatcher) {
        boolean oldFound = false;
        boolean newFound = false;
        for (Dependency d : configuration.getRequested()) {
            oldFound |= oldMatcher.matches(d.getGroupId(), d.getArtifactId());
            newFound |= newMatcher.matches(d.getGroupId(), d.getArtifactId());
        }
        return oldFound && newFound;
    }

    private boolean isGlobPattern() {
        return oldGroupId.contains("*") || oldGroupId.contains("?") ||
                oldArtifactId.contains("*") || oldArtifactId.contains("?");
    }

    public static class Accumulator {
        Map<String, Object> versionVariableUpdates = new HashMap<>();
        Map<String, Set<GroupArtifact>> versionVariableUsages = new HashMap<>();

        /**
         * Variables defined where this recipe can write another value.
         */
        Set<String> rewritableVariables = new HashSet<>();

        Set<GroupArtifact> failedResolutions = new HashSet<>();

        /**
         * Version variables of an existing new-coordinate dependency that survives deduplication, in whichever
         * build file they are used, so a definition in another file is updated along with it.
         */
        Set<String> survivorVersionVariables = new HashSet<>();

        /**
         * The root project's repositories if it was scanned, otherwise the first one's, which a catalog resolves
         * against.
         */
        AtomicReference<@Nullable ProjectRepositories> repositories = new AtomicReference<>();

        SharedDeclarations declarations = new SharedDeclarations();

        /**
         * What the version catalogs declare, which a build file requests by alias.
         */
        Set<GroupArtifact> catalogLibraries = new HashSet<>();

        /**
         * The repositories of every project but the root, which a root {@code subprojects} or {@code allprojects}
         * block's dependencies resolve from.
         */
        Set<MavenRepository> subprojectRepositories = Collections.synchronizedSet(new LinkedHashSet<>());
    }

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        TreeVisitor<?, ExecutionContext> scanCatalog = new VersionCatalog.Matcher().asVisitor((catalog, ctx) -> {
            acc.catalogLibraries.addAll(catalog.getLibraryVersions().keySet());
            return catalog.getTree();
        });
        TreeVisitor<?, ExecutionContext> scanGradle = scanGradle(acc);
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return scanGradle.isAcceptable(sourceFile, ctx) || scanCatalog.isAcceptable(sourceFile, ctx) ||
                       isGradleProperties(sourceFile);
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                DependencyPlan plan = DependencyPlan.current(ctx);
                if (plan != null && tree instanceof SourceFile && isAcceptable((SourceFile) tree, ctx)) {
                    plan.renames((SourceFile) tree, DependencyPlan.DEPENDENCY, oldGroupId, oldArtifactId);
                }
                if (tree instanceof SourceFile && scanCatalog.isAcceptable((SourceFile) tree, ctx)) {
                    scanCatalog.visit(tree, ctx);
                }
                if (tree instanceof SourceFile && scanGradle.isAcceptable((SourceFile) tree, ctx)) {
                    scanGradle.visit(tree, ctx);
                }
                if (isGradleProperties(tree)) {
                    for (Properties.Content content : ((Properties.File) tree).getContent()) {
                        if (content instanceof Properties.Entry) {
                            acc.rewritableVariables.add(((Properties.Entry) content).getKey());
                        }
                    }
                }
                return tree;
            }
        };
    }

    private static boolean isGradleProperties(@Nullable Tree tree) {
        return tree instanceof Properties.File && ((Properties.File) tree).getSourcePath().endsWith(GRADLE_PROPERTIES_FILE_NAME);
    }

    private TreeVisitor<?, ExecutionContext> scanGradle(Accumulator acc) {
        return new JavaVisitor<ExecutionContext>() {
            final DependencyMatcher depMatcher = oldDependencyMatcher();
            final DependencyMatcher existingMatcher = newDependencyMatcher();
            final ExtraProperty.Matcher extraPropertyMatcher = new ExtraProperty.Matcher().qualifiedNames(true);

            @Nullable
            GradleProject gradleProject;

            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return (sourceFile instanceof G.CompilationUnit && sourceFile.getSourcePath().toString().endsWith(".gradle")) ||
                        (sourceFile instanceof K.CompilationUnit && sourceFile.getSourcePath().toString().endsWith(".gradle.kts"));
            }

            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile) {
                    gradleProject = tree.getMarkers().findFirst(GradleProject.class).orElse(null);
                    if (gradleProject == null) {
                        return (J) tree;
                    }
                    acc.declarations.record((JavaSourceFile) tree, (JavaSourceFile) tree);
                    if (acc.repositories.get() == null || ":".equals(gradleProject.getPath())) {
                        acc.repositories.set(ProjectRepositories.of(gradleProject));
                    }
                    if (!":".equals(gradleProject.getPath())) {
                        acc.subprojectRepositories.addAll(gradleProject.getMavenRepositories());
                    }
                }
                return super.visit(tree, ctx);
            }

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);

                GradleMultiDependency.matcher().get(getCursor()).ifPresent(multi -> multi.forEach(dep -> {
                    String varName = ExtraProperty.Matcher.referenceName(dep.getVersionVariable());
                    if (varName == null) {
                        return;
                    }
                    acc.versionVariableUsages
                            .computeIfAbsent(varName, k -> new HashSet<>())
                            .add(new GroupArtifact(dep.getGroupId(), dep.getArtifactId()));
                    if (StringUtils.isBlank(newVersion)) {
                        return;
                    }
                    new GradleDependency.Matcher()
                            .groupId(oldGroupId)
                            .artifactId(oldArtifactId)
                            .get(dep.getCursor())
                            .ifPresent(oldDep -> resolveAndRecordVersion(varName, m, oldDep, ctx));
                    // Also resolve for NEW-coord deps so survivor-upgrade can rewrite a variable that
                    // only the survivor references (the OLD dep might use a literal version).
                    new GradleDependency.Matcher()
                            .groupId(newGroupPattern())
                            .artifactId(newArtifactPattern())
                            .get(dep.getCursor())
                            .ifPresent(newDep -> {
                                GradleDependencyConfiguration configuration = gradleProject == null ? null :
                                        gradleProject.getConfiguration(newDep.getConfigurationName());
                                if (configuration != null && requestsOldAndNew(configuration, depMatcher, existingMatcher)) {
                                    acc.survivorVersionVariables.add(varName);
                                }
                                resolveAndRecordVersion(varName, m, newDep, ctx);
                            });
                }));

                return m;
            }

            @Override
            public @Nullable J postVisit(J tree, ExecutionContext ctx) {
                extraPropertyMatcher.get(getCursor()).ifPresent(property -> acc.rewritableVariables.add(property.getName()));
                return super.postVisit(tree, ctx);
            }

            private void resolveAndRecordVersion(String varName, J.MethodInvocation m, GradleDependency dep, ExecutionContext ctx) {
                String resolvedGroupId = !StringUtils.isBlank(newGroupId) ? newGroupId : dep.getGroupId();
                String resolvedArtifactId = !StringUtils.isBlank(newArtifactId) ? newArtifactId : dep.getArtifactId();
                try {
                    String resolvedVersion = selectRequested(new GroupArtifact(resolvedGroupId, resolvedArtifactId), m.getSimpleName(), gradleProject, ctx);
                    if (resolvedVersion != null) {
                        acc.versionVariableUpdates.put(varName, resolvedVersion);
                    }
                } catch (MavenDownloadingException e) {
                    if (isGlobPattern()) {
                        acc.failedResolutions.add(new GroupArtifact(dep.getGroupId(), dep.getArtifactId()));
                        // Don't overwrite a successful resolution with a failure from a different artifact
                        // sharing the same version variable (e.g. hibernate-core resolved but hibernate-validator didn't)
                        acc.versionVariableUpdates.putIfAbsent(varName, e);
                    } else {
                        acc.versionVariableUpdates.put(varName, e);
                    }
                }
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        TreeVisitor<?, ExecutionContext> gradleVisitor = Preconditions.check(new FindGradleProject(FindGradleProject.SearchCriteria.Marker).getVisitor(), new JavaIsoVisitor<ExecutionContext>() {
            final DependencyMatcher depMatcher = oldDependencyMatcher();
            final DependencyMatcher existingMatcher = newDependencyMatcher();
            final ExtraProperty.Matcher extraPropertyMatcher = new ExtraProperty.Matcher().qualifiedNames(true);

            @SuppressWarnings("NotNullFieldNotInitialized")
            GradleProject gradleProject;

            final Set<String> configurationsWithSurvivorUpgrade = new HashSet<>();

            /**
             * The version written on each renamed dependency whose new coordinates nothing manages, by the configuration
             * that declares it, or null where the rename was declined.
             */
            final Map<String, @Nullable String> unmanagedRenames = new HashMap<>();

            /**
             * Whether the build's own Spring dependency management entry for the old coordinates moves with them.
             */
            boolean managementEntryMoves;

            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return sourceFile instanceof G.CompilationUnit || sourceFile instanceof K.CompilationUnit;
            }

            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile) {
                    JavaSourceFile sourceFile = (JavaSourceFile) tree;
                    sourceFile = maybeRemoveDuplicateTargetDependency(sourceFile, ctx);
                    Optional<GradleProject> maybeGp = sourceFile.getMarkers().findFirst(GradleProject.class);
                    if (!maybeGp.isPresent()) {
                        return sourceFile;
                    }
                    gradleProject = maybeGp.get();
                    unmanagedRenames.clear();
                    managementEntryMoves = (changeManagedDependency == null || changeManagedDependency) &&
                                           hasManagementEntry(sourceFile, ctx);

                    sourceFile = (JavaSourceFile) super.visit(sourceFile, ctx);
                    if (sourceFile != null && sourceFile != tree) {
                        sourceFile = sourceFile.withMarkers(sourceFile.getMarkers().setByType(updateGradleModel(gradleProject, ctx)));
                        if (changeManagedDependency == null || changeManagedDependency) {
                            doAfterVisit(new ChangeManagedDependency(oldGroupId, oldArtifactId, newGroupId, newArtifactId, newVersion, versionPattern).getVisitor());
                        }
                        JavaSourceSet.markDirty(ctx, sourceFile);
                    } else if (sourceFile != null) {
                        GradleProject followed = followChangesElsewhere(sourceFile.getSourcePath(), ctx);
                        if (followed != gradleProject) {
                            sourceFile = sourceFile.withMarkers(sourceFile.getMarkers().setByType(followed));
                            JavaSourceSet.markDirty(ctx, sourceFile);
                        }
                    }

                    return super.visit(sourceFile, ctx);
                }
                return super.visit(tree, ctx);
            }

            private boolean hasManagementEntry(JavaSourceFile sourceFile, ExecutionContext ctx) {
                if (gradleProject.getSpringDependencyManagementPlugin() == null) {
                    return false;
                }
                SpringDependencyManagementPluginEntry.Matcher entries = new SpringDependencyManagementPluginEntry.Matcher()
                        .groupId(oldGroupId).artifactId(oldArtifactId);
                AtomicBoolean found = new AtomicBoolean();
                new JavaIsoVisitor<ExecutionContext>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                        if (!"mavenBom".equals(method.getSimpleName()) && entries.get(getCursor()).isPresent()) {
                            found.set(true);
                        }
                        return super.visitMethodInvocation(method, ctx);
                    }
                }.visit(sourceFile, ctx);
                return found.get();
            }

            private JavaSourceFile maybeRemoveDuplicateTargetDependency(JavaSourceFile sourceFile, ExecutionContext ctx) {
                Optional<GradleProject> maybeGp = sourceFile.getMarkers().findFirst(GradleProject.class);
                if (!maybeGp.isPresent()) {
                    return sourceFile;
                }
                for (GradleDependencyConfiguration c : maybeGp.get().getConfigurations()) {
                    if (requestsOldAndNew(c, depMatcher, existingMatcher)) {
                        sourceFile = (JavaSourceFile) new RemoveDependency(oldGroupId, oldArtifactId, c.getName())
                                .getVisitor()
                                .visitNonNull(sourceFile, ctx);
                        configurationsWithSurvivorUpgrade.add(c.getName());
                    }
                }
                return sourceFile;
            }

            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                // Matching the visited call keeps the edits made inside it
                return GradleMultiDependency.matcher()
                        .get(new Cursor(getCursor().getParent(), m))
                        .map(multi -> multi.map(notation -> changeNotation(notation, ctx)))
                        .orElse(m);
            }

            private J.MethodInvocation changeNotation(GradleDependency notation, ExecutionContext ctx) {
                J.MethodInvocation m = notation.getTree();

                Optional<GradleDependency> maybeDep = new GradleDependency.Matcher()
                        .groupId(oldGroupId)
                        .artifactId(oldArtifactId)
                        .get(notation.getCursor());
                if (maybeDep.isPresent()) {
                    return updateDependency(m, maybeDep.get(), ctx);
                }

                // Survivor-upgrade: if this notation is the pre-existing NEW-coord dep in a
                // configuration where dedupe removed the old coord, upgrade its version to newVersion.
                if (!StringUtils.isBlank(newVersion) && !configurationsWithSurvivorUpgrade.isEmpty()) {
                    Optional<GradleDependency> maybeSurvivor = new GradleDependency.Matcher()
                            .groupId(newGroupPattern())
                            .artifactId(newArtifactPattern())
                            .get(notation.getCursor());
                    if (maybeSurvivor.isPresent() &&
                            configurationsWithSurvivorUpgrade.contains(maybeSurvivor.get().getConfigurationName())) {
                        return upgradeSurvivorVersion(m, maybeSurvivor.get(), ctx);
                    }
                }
                return m;
            }

            private J.MethodInvocation upgradeSurvivorVersion(J.MethodInvocation m, GradleDependency dep, ExecutionContext ctx) {
                String declaredVersion = dep.getDeclaredVersion();
                String varName = ExtraProperty.Matcher.referenceName(dep.getVersionVariable());
                if (varName != null) {
                    // Variable-backed: if the variable is safe to update (used only by OLD or NEW/survivor coords),
                    // let postVisit rewrite its definition, whether a local variable or an extra property. Otherwise
                    // write a literal override to this method invocation so we don't drag unrelated deps along with
                    // the variable change.
                    if (canSafelyUpdateVariable(varName, depMatcher, existingMatcher, acc)) {
                        return m;
                    }
                    Object scanResult = acc.versionVariableUpdates.get(varName);
                    if (scanResult instanceof MavenDownloadingException) {
                        return ((MavenDownloadingException) scanResult).warn(m);
                    }
                    if (scanResult instanceof String) {
                        return dep.withDeclaredVersion((String) scanResult).getTree();
                    }
                    return m;
                }
                if (StringUtils.isBlank(declaredVersion) && !Boolean.TRUE.equals(overrideManagedVersion)) {
                    // BOM-managed: don't add a version tag unless the caller opted in via overrideManagedVersion
                    return m;
                }
                try {
                    String resolvedVersion = selectFor(dep, new GroupArtifact(dep.getGroupId(), dep.getArtifactId()), ctx);
                    if (resolvedVersion != null && !resolvedVersion.equals(declaredVersion) &&
                            !isDowngrade(declaredVersion, resolvedVersion)) {
                        return dep.withDeclaredVersion(resolvedVersion).getTree();
                    }
                } catch (MavenDownloadingException e) {
                    return e.warn(m);
                }
                return m;
            }

            private @Nullable String selectFor(GradleDependency dep, GroupArtifact ga, ExecutionContext ctx) throws MavenDownloadingException {
                return selectVersion(ga, RequestedVersion.find(ga, dep.getConfigurationName(), gradleProject, null),
                        repositories(dep.getCursor(), dep.getConfigurationName()), ctx);
            }

            /**
             * Gradle resolves a dependency declared in the root's {@code subprojects} or {@code allprojects} block in each
             * subproject, against that subproject's repositories, which the root project often does not declare itself.
             */
            private List<MavenRepository> repositories(Cursor cursor, @Nullable String configuration) {
                String block = enclosingProjectsBlock(cursor);
                if ("classpath".equals(configuration) || block == null || !":".equals(gradleProject.getPath()) || acc.subprojectRepositories.isEmpty()) {
                    return ProjectRepositories.of(gradleProject).forConfiguration(configuration);
                }
                Set<MavenRepository> repositories = new LinkedHashSet<>();
                if ("allprojects".equals(block)) {
                    repositories.addAll(gradleProject.getMavenRepositories());
                }
                synchronized (acc.subprojectRepositories) {
                    repositories.addAll(acc.subprojectRepositories);
                }
                return new ArrayList<>(repositories);
            }

            private @Nullable String enclosingProjectsBlock(Cursor cursor) {
                for (Cursor c = cursor.getParent(); c != null; c = c.getParent()) {
                    if (c.getValue() instanceof J.MethodInvocation) {
                        String name = ((J.MethodInvocation) c.getValue()).getSimpleName();
                        if ("subprojects".equals(name) || "allprojects".equals(name)) {
                            return name;
                        }
                    }
                }
                return null;
            }

            private boolean isDowngrade(@Nullable String currentVersion, String candidateVersion) {
                return !StringUtils.isBlank(currentVersion) &&
                        Semver.compare(candidateVersion, currentVersion, Semver.Ecosystem.MAVEN) < 0;
            }

            private @Nullable DependencyMatcher survivorAlsoAllowed(String varName) {
                return acc.survivorVersionVariables.contains(varName) ? existingMatcher : null;
            }

            @Override
            public @Nullable J postVisit(J tree, ExecutionContext ctx) {
                J t = super.postVisit(tree, ctx);
                if (t == null || acc.versionVariableUpdates.isEmpty()) {
                    return t;
                }
                ExtraProperty property = extraPropertyMatcher.get(new Cursor(getCursor().getParent(), t)).orElse(null);
                String name = property != null ? property.getName() :
                        t instanceof J.VariableDeclarations.NamedVariable ? ((J.VariableDeclarations.NamedVariable) t).getSimpleName() : null;
                if (name == null || !canSafelyUpdateVariable(name, depMatcher, survivorAlsoAllowed(name), acc)) {
                    return t;
                }
                Object scanResult = acc.versionVariableUpdates.get(name);
                if (scanResult instanceof MavenDownloadingException) {
                    return Markup.warn(t, (MavenDownloadingException) scanResult);
                }
                if (scanResult instanceof String && property != null) {
                    return property.withValue((String) scanResult).getTree();
                }
                return t;
            }

            private J.MethodInvocation updateDependency(J.MethodInvocation m, GradleDependency dep, ExecutionContext ctx) {
                if (acc.failedResolutions.contains(new GroupArtifact(dep.getGroupId(), dep.getArtifactId()))) {
                    return m;
                }

                GradleDependency updated = dep;

                if (!StringUtils.isBlank(newGroupId)) {
                    updated = updated.withDeclaredGroupId(newGroupId);
                }
                if (!StringUtils.isBlank(newArtifactId)) {
                    updated = updated.withDeclaredArtifactId(newArtifactId);
                }

                String varName = ExtraProperty.Matcher.referenceName(dep.getVersionVariable());
                if (varName != null && !(acc.rewritableVariables.contains(varName) &&
                                         canSafelyUpdateVariable(varName, depMatcher, survivorAlsoAllowed(varName), acc))) {
                    Object scanResult = acc.versionVariableUpdates.get(varName);
                    if (scanResult instanceof MavenDownloadingException) {
                        return ((MavenDownloadingException) scanResult).warn(m);
                    }
                    if (scanResult instanceof String) {
                        updated = updated.withDeclaredVersion((String) scanResult);
                    }
                } else if (varName == null) {
                    String declaredVersion = dep.getDeclaredVersion();
                    boolean versionless = StringUtils.isBlank(declaredVersion) &&
                                          AffixedVersion.of(dep.getTree(), dep.getCursor()) == null &&
                                          AffixedVersion.wholeVariable(dep.getTree(), dep.getCursor()) == null;
                    boolean unmanaged = !StringUtils.isBlank(newVersion) && versionless &&
                                        !Boolean.TRUE.equals(overrideManagedVersion) && !resolvesWithoutVersion(dep.getConfigurationName(),
                                                newCoordinates(dep.getGroupId(), dep.getArtifactId()), ctx);
                    if (!StringUtils.isBlank(newVersion) && (!versionless ||
                            Boolean.TRUE.equals(overrideManagedVersion) || unmanaged)) {
                        String resolvedVersion;
                        try {
                            resolvedVersion = selectFor(dep, new GroupArtifact(
                                    !StringUtils.isBlank(newGroupId) ? newGroupId : dep.getGroupId(),
                                    !StringUtils.isBlank(newArtifactId) ? newArtifactId : dep.getArtifactId()), ctx);
                        } catch (MavenDownloadingException e) {
                            return e.warn(m);
                        }
                        if (unmanaged) {
                            unmanagedRenames.put(dep.getConfigurationName(), resolvedVersion);
                            if (resolvedVersion == null) {
                                // Without a version of its own the new dependency would not resolve
                                return m;
                            }
                        }
                        if (resolvedVersion != null && !resolvedVersion.equals(declaredVersion)) {
                            updated = updated.withDeclaredVersion(resolvedVersion);
                        }
                    }
                }

                return updated.getTree();
            }

            private GroupArtifact newCoordinates(String groupId, String artifactId) {
                return new GroupArtifact(StringUtils.isBlank(newGroupId) ? groupId : newGroupId,
                        StringUtils.isBlank(newArtifactId) ? artifactId : newArtifactId);
            }

            /**
             * The marker of a build file whose old dependency is renamed only in another file, such as a script it applies
             * or a version catalog.
             */
            private GradleProject followChangesElsewhere(Path buildFile, ExecutionContext ctx) {
                Map<GroupArtifact, Set<String>> elsewhere = acc.declarations.declaredElsewhere(buildFile);
                elsewhere.keySet().removeIf(ga -> !depMatcher.matches(ga.getGroupId(), ga.getArtifactId()) ||
                        acc.failedResolutions.contains(ga));
                Set<GroupArtifact> catalog = new HashSet<>(acc.catalogLibraries);
                catalog.removeIf(ga -> !depMatcher.matches(ga.getGroupId(), ga.getArtifactId()));
                if (elsewhere.isEmpty() && catalog.isEmpty()) {
                    return gradleProject;
                }
                GradleProject project = gradleProject;
                return project.mapConfigurations(c -> followChangesElsewhere(c, elsewhere, catalog, project.getMavenRepositories(), ctx), ctx)
                        .mapBuildscriptConfigurations(c -> followChangesElsewhere(c, Collections.emptyMap(), catalog,
                                project.getBuildscript().getMavenRepositories(), ctx), ctx);
            }

            private GradleDependencyConfiguration followChangesElsewhere(GradleDependencyConfiguration configuration,
                                                                         Map<GroupArtifact, Set<String>> elsewhere,
                                                                         Set<GroupArtifact> catalog,
                                                                         List<MavenRepository> repositories, ExecutionContext ctx) {
                return configuration.mapDependencies(requested -> {
                    if (requested.getGroupId() == null || !depMatcher.matches(requested.getGroupId(), requested.getArtifactId())) {
                        return requested;
                    }
                    GroupArtifact old = new GroupArtifact(requested.getGroupId(), requested.getArtifactId());
                    String declaring = declaringConfiguration(configuration, elsewhere.getOrDefault(old, Collections.emptySet()));
                    if (declaring == null && !catalog.contains(old)) {
                        return requested;
                    }
                    if (configurationsWithSurvivorUpgrade.contains(configuration.getName())) {
                        return null;
                    }
                    GroupArtifact renamed = newCoordinates(old.getGroupId(), old.getArtifactId());
                    String version = requested.getVersion();
                    boolean versionless = StringUtils.isBlank(version);
                    if (!StringUtils.isBlank(newVersion) && (!versionless || Boolean.TRUE.equals(overrideManagedVersion) ||
                            declaring != null && !resolvesWithoutVersion(declaring, renamed, ctx))) {
                        String selected = null;
                        try {
                            selected = selectRequested(renamed, configuration.getName(), gradleProject, ctx);
                        } catch (MavenDownloadingException e) {
                            if (declaring != null) {
                                // The rename was declined. A catalog's isn't.
                                return requested;
                            }
                        }
                        if (selected == null && versionless && declaring != null) {
                            return requested;
                        }
                        version = selected == null ? version : selected;
                    }
                    return requested.withGav(new GroupArtifactVersion(renamed.getGroupId(), renamed.getArtifactId(), version));
                }, repositories, ctx);
            }

            /**
             * Which of the configurations is this one, or one it extends.
             */
            private @Nullable String declaringConfiguration(GradleDependencyConfiguration configuration, Set<String> declaring) {
                if (declaring.contains(configuration.getName())) {
                    return configuration.getName();
                }
                for (GradleDependencyConfiguration parent : configuration.allExtendsFrom()) {
                    if (declaring.contains(parent.getName())) {
                        return parent.getName();
                    }
                }
                return null;
            }

            /**
             * Whether the new coordinates resolve with no version of their own, as when a platform or the Spring
             * dependency management plugin manages them, or the build's Spring entry for the old ones moves with them.
             * When nothing resolves the configuration, they count as managed.
             */
            private boolean resolvesWithoutVersion(String configuration, GroupArtifact renamedTo, ExecutionContext ctx) {
                GradleDependencyConfiguration declared = gradleProject.getConfiguration(configuration);
                if (managementEntryMoves || declared == null) {
                    return true;
                }
                List<String> resolvable = new ArrayList<>();
                for (GradleDependencyConfiguration c : ListUtils.concat(gradleProject.configurationsExtendingFrom(declared, true), declared)) {
                    if (c.isCanBeResolved()) {
                        resolvable.add(c.getName());
                    }
                }
                if (resolvable.isEmpty()) {
                    return true;
                }
                String groupId = renamedTo.getGroupId();
                String artifactId = renamedTo.getArtifactId();
                // Each configuration that extends the declaring one requests the dependency too
                GradleProject renamed = gradleProject.mapConfiguration(declared.getName(), c -> c.mapDependencies(requested ->
                                depMatcher.matches(requested.getGroupId(), requested.getArtifactId()) ?
                                        requested.withGav(new GroupArtifactVersion(groupId, artifactId, null)) : requested,
                        gradleProject.getMavenRepositories(), ctx), ctx);
                for (String name : resolvable) {
                    GradleDependencyConfiguration c = renamed.getConfiguration(name);
                    if (c != null && c.findResolvedDependency(groupId, artifactId) != null) {
                        return true;
                    }
                }
                return false;
            }

            /**
             * The configuration that declares a dependency this one requests, through extending it, and whose rename
             * found the new coordinates unmanaged.
             */
            private @Nullable String unmanagedRenameDeclaredIn(GradleDependencyConfiguration configuration) {
                if (unmanagedRenames.containsKey(configuration.getName())) {
                    return configuration.getName();
                }
                for (GradleDependencyConfiguration parent : configuration.allExtendsFrom()) {
                    if (unmanagedRenames.containsKey(parent.getName())) {
                        return parent.getName();
                    }
                }
                return null;
            }

            private GradleProject updateGradleModel(GradleProject gp, ExecutionContext ctx) {
                BiFunction<GradleDependencyConfiguration, List<MavenRepository>, GradleDependencyConfiguration> change = (configuration, repositories) -> {
                    boolean isSurvivorConfig = configurationsWithSurvivorUpgrade.contains(configuration.getName());
                    return configuration.mapDependencies(requested -> {
                        boolean matchesOld = depMatcher.matches(requested.getGroupId(), requested.getArtifactId());
                        boolean matchesNew = isSurvivorConfig && existingMatcher.matches(requested.getGroupId(), requested.getArtifactId());

                        // In a survivor config, drop OLD-matched entries from the model — source-side
                        // dedupe already removed them from the file. Renaming here would produce a
                        // duplicate NEW-coord entry in the marker's requested list.
                        if (matchesOld && isSurvivorConfig) {
                            return null;
                        }
                        if (!matchesOld && !matchesNew) {
                            return requested;
                        }

                        String unmanagedIn = matchesOld && StringUtils.isBlank(requested.getVersion()) ?
                                unmanagedRenameDeclaredIn(configuration) : null;
                        if (unmanagedIn != null && unmanagedRenames.get(unmanagedIn) == null) {
                            // The rename was declined
                            return requested;
                        }
                        GroupArtifactVersion gav = requested.getGav();
                        if (matchesOld) {
                            if (newGroupId != null) {
                                gav = gav.withGroupId(newGroupId);
                            }
                            if (newArtifactId != null) {
                                gav = gav.withArtifactId(newArtifactId);
                            }
                        }
                        if (unmanagedIn != null) {
                            gav = gav.withVersion(unmanagedRenames.get(unmanagedIn));
                        } else if (!StringUtils.isBlank(newVersion) &&
                                (!StringUtils.isBlank(gav.getVersion()) || Boolean.TRUE.equals(overrideManagedVersion))) {
                            try {
                                String resolvedVersion = selectRequested(new GroupArtifact(gav.getGroupId(), gav.getArtifactId()),
                                        configuration.getName(), gradleProject, ctx);
                                // Survivor entries carry a pre-existing version the user chose — don't downgrade.
                                if (resolvedVersion != null && !resolvedVersion.equals(gav.getVersion()) &&
                                        !(matchesNew && !matchesOld && isDowngrade(gav.getVersion(), resolvedVersion))) {
                                    gav = gav.withVersion(resolvedVersion);
                                }
                            } catch (MavenDownloadingException ignored) {
                                // Failure is already recorded in metadataFailures.
                            }
                        }
                        return gav == requested.getGav() ? requested : requested.withGav(gav);
                    }, repositories, ctx);
                };
                return gp.mapConfigurations(c -> change.apply(c, gp.getMavenRepositories()), ctx)
                        // The build script's classpath requests what its dependencies block declares
                        .mapBuildscriptConfigurations(c -> change.apply(c, gp.getBuildscript().getMavenRepositories()), ctx);
            }
        });

        DependencyMatcher propsMatcher = requireNonNull(DependencyMatcher.build(oldGroupId + ":" + oldArtifactId).getValue());
        DependencyMatcher catalogDependencyMatcher = new DependencyMatcher(oldGroupId, oldArtifactId, null);
        TreeVisitor<?, ExecutionContext> updateVersionCatalog = new VersionCatalog.Matcher().asVisitor((catalog, ctx) -> {
            ProjectRepositories repositories = acc.repositories.get();
            return changeVersionCatalog(catalog, catalogDependencyMatcher, repositories == null ? null : repositories.getRepositories(), ctx);
        });
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                if (updateVersionCatalog.isAcceptable(sourceFile, ctx)) {
                    return true;
                }
                if (sourceFile instanceof Properties.File) {
                    return sourceFile.getSourcePath().endsWith(GRADLE_PROPERTIES_FILE_NAME);
                }
                return (sourceFile instanceof G.CompilationUnit || sourceFile instanceof K.CompilationUnit)
                        && sourceFile.getMarkers().findFirst(GradleProject.class).isPresent();
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof SourceFile && updateVersionCatalog.isAcceptable((SourceFile) tree, ctx)) {
                    tree = updateVersionCatalog.visitNonNull(tree, ctx);
                }
                if (tree instanceof Properties.File) {
                    if (isGradleProperties(tree) && !acc.versionVariableUpdates.isEmpty()) {
                        return new PropertiesVisitor<ExecutionContext>() {
                            @Override
                            public Properties visitEntry(Properties.Entry entry, ExecutionContext ctx) {
                                if (!canSafelyUpdateVariable(entry.getKey(), propsMatcher, acc)) {
                                    return entry;
                                }
                                Object scanResult = acc.versionVariableUpdates.get(entry.getKey());
                                if (scanResult instanceof MavenDownloadingException) {
                                    return Markup.warn(entry, (MavenDownloadingException) scanResult);
                                }
                                if (scanResult instanceof String) {
                                    String resolvedVersion = (String) scanResult;
                                    if (!resolvedVersion.equals(entry.getValue().getText())) {
                                        return entry.withValue(entry.getValue().withText(resolvedVersion));
                                    }
                                }
                                return entry;
                            }
                        }.visitNonNull(tree, ctx);
                    }
                    return tree;
                }
                return gradleVisitor.visit(tree, ctx);
            }
        };
    }

    private Tree changeVersionCatalog(VersionCatalog catalog, DependencyMatcher dependencyMatcher,
                                      @Nullable List<MavenRepository> repositories, ExecutionContext ctx) {
        Map<GroupArtifact, VersionCatalog.Entry> libraries = catalog.getLibraryVersions();
        Map<String, String> declarations = catalog.getVersionDeclarations();
        Map<GroupArtifact, GroupArtifact> coordinateChanges = new LinkedHashMap<>();
        Map<GroupArtifact, String> selectedVersions = new LinkedHashMap<>();
        List<MavenDownloadingException> failures = new ArrayList<>();

        for (Map.Entry<GroupArtifact, VersionCatalog.Entry> library : libraries.entrySet()) {
            GroupArtifact oldCoordinates = library.getKey();
            if (!dependencyMatcher.matches(oldCoordinates.getGroupId(), oldCoordinates.getArtifactId())) {
                continue;
            }

            GroupArtifact newCoordinates = new GroupArtifact(
                    StringUtils.isBlank(newGroupId) ? oldCoordinates.getGroupId() : newGroupId,
                    StringUtils.isBlank(newArtifactId) ? oldCoordinates.getArtifactId() : newArtifactId);
            boolean coordinatesChanged = !oldCoordinates.equals(newCoordinates);
            String currentVersion = library.getValue().getResolvedVersion(declarations);
            String selectedVersion = null;
            if (shouldSelectCatalogVersion(currentVersion)) {
                try {
                    // The old artifact's version does not bound the version of a relocated one.
                    selectedVersion = selectVersion(newCoordinates,
                            coordinatesChanged ? null : currentVersion, repositories, ctx);
                } catch (MavenDownloadingException e) {
                    failures.add(e);
                }
            }
            if (selectedVersion == null && shouldSelectCatalogVersion(currentVersion) && !coordinatesChanged) {
                continue;
            }

            coordinateChanges.put(oldCoordinates, newCoordinates);
            if (selectedVersion != null) {
                selectedVersions.put(newCoordinates, selectedVersion);
            }
        }

        VersionCatalog updated = catalog;
        for (Map.Entry<GroupArtifact, GroupArtifact> change : coordinateChanges.entrySet()) {
            GroupArtifact newCoordinates = change.getValue();
            updated = updated.withLibraryCoordinates(
                    change.getKey(), newCoordinates.getGroupId(), newCoordinates.getArtifactId());
        }
        Tree tree = updated.withVersions(selectedVersions).getTree();
        if (!tree.getMarkers().findFirst(Markup.Warn.class).isPresent()) {
            for (MavenDownloadingException failure : failures) {
                tree = failure.warn(tree);
            }
        }
        return tree;
    }

    /**
     * Selects from what the configuration already requests of the dependency, if anything, so as not to downgrade it.
     */
    private @Nullable String selectRequested(GroupArtifact ga, String configuration, @Nullable GradleProject gradleProject,
                                             ExecutionContext ctx) throws MavenDownloadingException {
        return selectVersion(ga, RequestedVersion.find(ga, configuration, gradleProject, null),
                gradleProject == null ? null : ProjectRepositories.of(gradleProject).forConfiguration(configuration), ctx);
    }

    /**
     * The best match newer than the current version, or the best match when there is no current version.
     */
    private @Nullable String selectVersion(GroupArtifact ga, @Nullable String currentVersion,
                                           @Nullable List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        VersionSelector versions = VersionSelector.of(newVersion, versionPattern, metadataFailures).withExactAsGiven(true);
        return currentVersion == null ?
                versions.select(ga, null, new MavenPomDownloader(ctx), repositories, ctx) :
                versions.upgrade(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), currentVersion),
                        new MavenPomDownloader(ctx), repositories, ctx);
    }

    private boolean shouldSelectCatalogVersion(@Nullable String currentVersion) {
        return !StringUtils.isBlank(newVersion) &&
                (currentVersion != null || Boolean.TRUE.equals(overrideManagedVersion));
    }

    private boolean canSafelyUpdateVariable(String varName, DependencyMatcher depMatcher, Accumulator acc) {
        return canSafelyUpdateVariable(varName, depMatcher, null, acc);
    }

    private boolean canSafelyUpdateVariable(String varName, DependencyMatcher depMatcher,
                                            @Nullable DependencyMatcher alsoAllowed, Accumulator acc) {
        Set<GroupArtifact> usages = acc.versionVariableUsages.get(varName);
        if (usages == null) {
            return true;
        }
        for (GroupArtifact ga : usages) {
            if (!depMatcher.matches(ga.getGroupId(), ga.getArtifactId()) &&
                    (alsoAllowed == null || !alsoAllowed.matches(ga.getGroupId(), ga.getArtifactId()))) {
                return false;
            }
            if (acc.failedResolutions.contains(ga)) {
                return false;
            }
        }
        return true;
    }
}
