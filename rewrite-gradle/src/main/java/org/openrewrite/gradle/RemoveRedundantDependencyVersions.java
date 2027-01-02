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
package org.openrewrite.gradle;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.gradle.internal.DependencyDeclarations;
import org.openrewrite.gradle.internal.RemoveResolutionRules;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.SpringDependencyManagementPlugin;
import org.openrewrite.gradle.trait.GradleDependencies;
import org.openrewrite.gradle.trait.GradleDependency;
import org.openrewrite.gradle.trait.GradleMultiDependency;
import org.openrewrite.gradle.trait.SpringDependencyManagementPluginEntry;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.ExactVersion;
import org.openrewrite.semver.LatestIntegration;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.trait.Trait;

import java.util.*;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toSet;
import static org.openrewrite.gradle.RemoveRedundantDependencyVersions.Comparator.*;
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

    @Option(displayName = "Only if managed version is ...",
            description = "Only remove the explicit version if the managed version has the specified comparative relationship to the explicit version. " +
                          "For example, `gte` will only remove the explicit version if the managed version is the same or newer. " +
                          "Default `eq`.",
            valid = {"ANY", "EQ", "LT", "LTE", "GT", "GTE"},
            required = false)
    @Nullable
    Comparator onlyIfManagedVersionIs;

    public enum Comparator {ANY, EQ, LT, LTE, GT, GTE}

    String displayName = "Remove redundant explicit dependency versions";

    String description = "Remove explicitly-specified dependency versions, including those pinned by " +
               "`resolutionStrategy.eachDependency` rules without a `because`, that are managed by a Gradle `platform`, " +
               "`enforcedPlatform` or the `io.spring.dependency-management` plugin. Also removes repeated declarations of the " +
               "same dependency, and dependency constraints older than the version that is resolved anyway, unless they " +
               "configure more than a `because`. Direct dependencies that also arrive transitively are kept.";

    private static final List<String> DEPENDENCY_MANAGEMENT_METHODS = Arrays.asList(
            "api",
            "implementation",
            "compileOnly",
            "runtimeOnly",
            "testImplementation",
            "testCompileOnly",
            "testRuntimeOnly",
            "debugImplementation",
            "releaseImplementation",
            "androidTestImplementation",
            "featureImplementation",
            "annotationProcessor",
            "kapt",
            "ksp",
            "compile", // deprecated
            "runtime", // deprecated
            "testCompile", // deprecated
            "testRuntime" // deprecated
    );
    private static final VersionComparator VERSION_COMPARATOR = requireNonNull(Semver.validate("latest.release", null).getValue());
    private static final Pattern NUMERIC_VERSION = Pattern.compile("(0|[1-9]\\d{0,17})(\\.(0|[1-9]\\d{0,17}))*");

    @Override
    public List<Recipe> getRecipeList() {
        return singletonList(new RemoveRedundantSharedPins(groupPattern, artifactPattern, onlyIfManagedVersionIs));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new IsBuildGradle<>(), new JavaIsoVisitor<ExecutionContext>() {
                    @SuppressWarnings("NotNullFieldNotInitialized")
                    GradleProject gp;
                    final Map<String, List<ResolvedPom>> platforms = new HashMap<>();
                    final Map<GroupArtifact, @Nullable String> springPluginManagedDependencies = new HashMap<>();
                    final Map<String, Set<GroupArtifactVersion>> removedVersions = new HashMap<>();
                    final Map<String, Set<GroupArtifactVersion>> removedDeclarations = new HashMap<>();

                    @Override
                    public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                        if (tree instanceof JavaSourceFile) {
                            JavaSourceFile original = (JavaSourceFile) tree;
                            Optional<GradleProject> maybeGp = tree.getMarkers().findFirst(GradleProject.class);
                            if (!maybeGp.isPresent()) {
                                return (J) tree;
                            }

                            gp = maybeGp.get();

                            if (gp.getPlugins().stream().anyMatch(plugin -> "io.spring.dependency-management".equals(plugin.getId()))) {
                                String springBootVersion = Optional.ofNullable(getSpringBootVersionFromPlugin()).orElseGet(() ->
                                        Optional.ofNullable(getSpringBootVersionFromConfiguration("testRuntimeClasspath")).orElseGet(() ->
                                                gp.getNameToConfiguration().keySet().stream()
                                                        .map(this::getSpringBootVersionFromConfiguration)
                                                        .filter(Objects::nonNull)
                                                        .findFirst()
                                                        .orElse(null)));
                                if (springBootVersion != null) {
                                    MavenPomDownloader mpd = new MavenPomDownloader(ctx);
                                    try {
                                        ResolvedPom platformPom = mpd.download(new GroupArtifactVersion("org.springframework.boot", "spring-boot-dependencies", springBootVersion), null, null, gp.getMavenRepositories())
                                                .resolve(emptyList(), mpd, ctx);
                                        platformPom.getDependencyManagement().stream()
                                                .filter(managedVersion -> managedVersion.getVersion() != null)
                                                .forEach(managedVersion -> springPluginManagedDependencies.put(managedVersion.getGav().asGroupArtifact(), managedVersion.getVersion()));
                                    } catch (MavenDownloadingException ignored) {
                                    }
                                }

                                new JavaIsoVisitor<ExecutionContext>() {
                                    @Override
                                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                                        J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                                        new SpringDependencyManagementPluginEntry.Matcher().get(getCursor()).ifPresent(entry -> entry.getArtifacts().forEach(artifact -> {
                                            if ("mavenBom".equals(method.getSimpleName())) {
                                                String version = entry.getVersion();
                                                if (version == null || version.contains("${")) {
                                                    return;
                                                }
                                                MavenPomDownloader mpd = new MavenPomDownloader(ctx);
                                                try {
                                                    ResolvedPom platformPom = mpd.download(new GroupArtifactVersion(entry.getGroup(), artifact, version), null, null, gp.getMavenRepositories())
                                                            .resolve(emptyList(), mpd, ctx);
                                                    platformPom.getDependencyManagement().stream()
                                                            .filter(managedVersion -> managedVersion.getVersion() != null)
                                                            .forEach(managedVersion -> springPluginManagedDependencies.put(managedVersion.getGav().asGroupArtifact(), managedVersion.getVersion()));
                                                } catch (MavenDownloadingException ignored) {
                                                }
                                            } else if (entry.getVersionVariable() == null) {
                                                springPluginManagedDependencies.put(new GroupArtifact(entry.getGroup(), artifact), entry.getVersion());
                                            }
                                        }));
                                        return m;
                                    }
                                }.visit(tree, ctx);
                            }

                            MavenPomDownloader mpd = new MavenPomDownloader(ctx);
                            GradleMultiDependency.matcher()
                                    .asVisitor(gmd -> gmd.map(gradleDependency -> {
                                        if (!gradleDependency.isPlatform()) {
                                            return gradleDependency.getTree();
                                        }
                                        GroupArtifactVersion gav = gradleDependency.getGav();
                                        try {
                                            ResolvedPom platformPom = mpd.download(gav, null, null, gp.getMavenRepositories())
                                                    .resolve(emptyList(), mpd, ctx);
                                            platforms.computeIfAbsent(gradleDependency.getConfigurationName(), k -> new ArrayList<>()).add(platformPom);
                                        } catch (MavenDownloadingException ignored) {
                                            // The platform may be for subprojects, whose repositories this project can lack
                                        }
                                        return gradleDependency.getTree();
                                    }))
                                    .visit(tree, ctx, getCursor());

                            Set<Statement> statementsToRemove = new HashSet<>();
                            tree = new JavaIsoVisitor<ExecutionContext>() {

                                @Override
                                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                                    J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                                    if ("constraints".equals(m.getSimpleName())) {
                                        if (m.getArguments().isEmpty() ||
                                            !(m.getArguments().get(0) instanceof J.Lambda) ||
                                            !(((J.Lambda) m.getArguments().get(0)).getBody() instanceof J.Block)) {
                                            return m;
                                        }
                                        if (((J.Block) ((J.Lambda) m.getArguments().get(0)).getBody()).getStatements().isEmpty()) {
                                            statementsToRemove.add(m);
                                            return m;
                                        }
                                        return m;
                                    } else {
                                        // A second argument is another constraint, or a block that can do more than give a reason
                                        if (!isDependencyManagementMethod(m.getSimpleName()) ||
                                            !(m.getArguments().size() == 1 ||
                                              m.getArguments().size() == 2 && !canLowerVersions() && onlyGivesReason(m.getArguments().get(1))) ||
                                            !(m.getArguments().get(0) instanceof J.Literal) ||
                                            m.getArguments().get(0).getType() != JavaType.Primitive.String) {
                                            return m;
                                        }
                                        String value = (String) ((J.Literal) m.getArguments().get(0)).getValue();
                                        Dependency dependency = DependencyNotation.parse(value);
                                        if (dependency == null || dependency.getClassifier() != null || dependency.getType() != null ||
                                            isStrictOrDynamic(dependency.getVersion())) {
                                            return m;
                                        }
                                        if (DependencyDeclarations.block(getCursor()) != null) {
                                            // A constraint for other projects can still have an effect there
                                            return m;
                                        }
                                        try {
                                            getCursor().dropParentUntil(obj -> obj instanceof J.MethodInvocation && "constraints".equals(((J.MethodInvocation) obj).getSimpleName())).getValue();
                                            if (shouldRemoveRedundantConstraint(dependency, gp.getConfiguration(m.getSimpleName()))) {
                                                //noinspection DataFlowIssue
                                                return null;
                                            }
                                            return m;
                                        } catch (Exception ignore) {
                                        }
                                    }
                                    return m;
                                }

                                @Override
                                public J.Return visitReturn(J.Return _return, ExecutionContext ctx) {
                                    J.Return r = super.visitReturn(_return, ctx);
                                    if (_return.getExpression() != null && r.getExpression() == null) {
                                        //noinspection DataFlowIssue
                                        return null;
                                    }
                                    return r;
                                }

                                private boolean isDependencyManagementMethod(String methodName) {
                                    return DEPENDENCY_MANAGEMENT_METHODS.contains(methodName);
                                }

                                private boolean onlyGivesReason(Expression block) {
                                    if (!(block instanceof J.Lambda) || !(((J.Lambda) block).getBody() instanceof J.Block)) {
                                        return false;
                                    }
                                    List<Statement> statements = ((J.Block) ((J.Lambda) block).getBody()).getStatements();
                                    if (statements.size() != 1) {
                                        return false;
                                    }
                                    J statement = statements.get(0) instanceof J.Return ? ((J.Return) statements.get(0)).getExpression() : statements.get(0);
                                    return statement instanceof J.MethodInvocation && "because".equals(((J.MethodInvocation) statement).getSimpleName());
                                }

                                boolean shouldRemoveRedundantConstraint(Dependency constraint, @Nullable GradleDependencyConfiguration c) {
                                    if (c == null || constraint.getVersion() == null) {
                                        return false;
                                    }
                                    if (!matchesGlob(constraint.getGroupId(), groupPattern) ||
                                        !matchesGlob(constraint.getArtifactId(), artifactPattern)) {
                                        return false;
                                    }

                                    // Where nothing newer is resolved, the constraint still has an effect
                                    boolean newerResolved = false;
                                    for (GradleDependencyConfiguration conf : ListUtils.concat(c, gp.configurationsExtendingFrom(c, true))) {
                                        ResolvedDependency resolved = conf.isCanBeResolved() ?
                                                conf.findResolvedDependency(requireNonNull(constraint.getGroupId()), constraint.getArtifactId()) : null;
                                        if (resolved != null) {
                                            if (VERSION_COMPARATOR.compare(null, resolved.getVersion(), constraint.getVersion()) <= 0) {
                                                return false;
                                            }
                                            newerResolved = true;
                                        } else if ("runtimeClasspath".equals(conf.getName())) {
                                            // Consumers of this project get the constraint, but not what only its tests resolve
                                            return false;
                                        }
                                    }
                                    return newerResolved;
                                }
                            }.visitNonNull(tree, ctx);

                            tree = new JavaVisitor<ExecutionContext>() {
                                @Override
                                public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                                    J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);
                                    return new GradleDependencies.Matcher().get(getCursor())
                                            .map(dependencies -> dependencies.filterStatements(s -> !statementsToRemove.contains(s)))
                                            .map(Trait::getTree)
                                            .orElse(m);
                                }
                            }.visitNonNull(tree, ctx);

                            tree = removeRedundantPins().visitNonNull(tree, ctx);
                            // Duplicates are compared after managed versions are removed, as removing a version can
                            // make two declarations identical
                            J visited = super.visit(tree, ctx);
                            J after = visited == null ? null : withoutDuplicates(visited, removedDeclarations, ctx);
                            return after == original || !(after instanceof JavaSourceFile) ? after :
                                    updateMarker(original, (JavaSourceFile) after, ctx);
                        }
                        return super.visit(tree, ctx);
                    }

                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                        J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                        return GradleMultiDependency.matcher()
                                .groupId(groupPattern)
                                .artifactId(artifactPattern)
                                .get(getCursor())
                                .map(gmd -> gmd.map(gradleDependency -> {
                                    ResolvedDependency dep = gradleDependency.getResolvedDependency();
                                    if (StringUtils.isBlank(dep.getVersion()) || isStrictOrDynamic(dep.getRequested().getVersion())) {
                                        return gradleDependency.getTree();
                                    }

                                    if (springPluginManagedDependencies.containsKey(dep.getGav().asGroupArtifact())) {
                                        if (matchesComparator(springPluginManagedDependencies.get(dep.getGav().asGroupArtifact()), dep.getVersion())) {
                                            return withoutVersion(gradleDependency);
                                        }
                                    }

                                    if (platforms.containsKey(gradleDependency.getConfigurationName())) {
                                        for (ResolvedPom platform : platforms.get(gradleDependency.getConfigurationName())) {
                                            String managedVersion = platform.getManagedVersion(dep.getGroupId(), dep.getArtifactId(), null, dep.getRequested().getClassifier());
                                            if (matchesComparator(managedVersion, dep.getVersion())) {
                                                return withoutVersion(gradleDependency);
                                            }
                                        }
                                    }
                                    GradleDependencyConfiguration gdc = gp.getConfiguration(gradleDependency.getConfigurationName());
                                    if (gdc != null) {
                                        for (GradleDependencyConfiguration configuration : gdc.allExtendsFrom()) {
                                            if (platforms.containsKey(configuration.getName())) {
                                                for (ResolvedPom platform : platforms.get(configuration.getName())) {
                                                    String managedVersion = platform.getManagedVersion(dep.getGroupId(), dep.getArtifactId(), null, dep.getRequested().getClassifier());
                                                    if (matchesComparator(managedVersion, dep.getVersion())) {
                                                        return withoutVersion(gradleDependency);
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    return gradleDependency.getTree();
                                })).orElse(m);
                    }

                    private J.MethodInvocation withoutVersion(GradleDependency dependency) {
                        removedVersions.computeIfAbsent(dependency.getConfigurationName(), k -> new HashSet<>())
                                .add(dependency.getResolvedDependency().getRequested().getGav());
                        return dependency.withDeclaredVersion(null).getTree();
                    }

                    private JavaSourceFile updateMarker(JavaSourceFile before, JavaSourceFile after, ExecutionContext ctx) {
                        GradleProject project = after.getMarkers().findFirst(GradleProject.class).orElse(gp);
                        List<MavenRepository> repositories = project.getMavenRepositories();
                        GradleProject updated = DependencyDeclarations.update(project, before, after, ctx);
                        for (Map.Entry<String, Set<GroupArtifactVersion>> removed : removedDeclarations.entrySet()) {
                            updated = mapConfiguration(updated, removed.getKey(), conf -> conf.mapDependencies(d ->
                                    removed.getValue().contains(d.getGav()) ? null : d, repositories, ctx), ctx);
                        }
                        for (Map.Entry<String, Set<GroupArtifactVersion>> removed : removedVersions.entrySet()) {
                            updated = mapConfiguration(updated, removed.getKey(), conf -> conf.mapDependencies(d ->
                                    d.getVersion() != null && removed.getValue().contains(d.getGav()) ?
                                            d.withGav(d.getGav().withVersion(null)) : d, repositories, ctx), ctx);
                        }
                        if (updated.getSpringDependencyManagementPlugin() != null) {
                            updated = updated.mapConfigurations(conf -> conf.mapConstraints(c ->
                                    isDeclaredVersion(c, project.getConfiguration(conf.getName())) && !isDeclaredVersion(c, conf) ? null : c,
                                    repositories, ctx), ctx);
                        }
                        return updated == project ? after : after.withMarkers(after.getMarkers().setByType(updated));
                    }

                    private GradleProject mapConfiguration(GradleProject project, String name,
                                                           UnaryOperator<GradleDependencyConfiguration> mapping, ExecutionContext ctx) {
                        return project.getConfiguration(name) == null ? project : project.mapConfiguration(name, mapping::apply, ctx);
                    }

                    /**
                     * The Spring plugin gives transitive dependencies the version a configuration declares, which the marker
                     * records as a strict constraint.
                     */
                    private boolean isDeclaredVersion(GradleDependencyConstraint constraint, @Nullable GradleDependencyConfiguration conf) {
                        if (conf == null || constraint.getStrictVersion() == null) {
                            return false;
                        }
                        for (Dependency d : conf.getRequested()) {
                            if (constraint.getStrictVersion().equals(d.getVersion()) &&
                                constraint.getArtifactId().equals(d.getArtifactId()) && constraint.getGroupId().equals(d.getGroupId())) {
                                return true;
                            }
                        }
                        return false;
                    }

                    private RemoveResolutionRules removeRedundantPins() {
                        return new RemoveResolutionRules() {
                            final Map<Boolean, Collection<ResolvedPom>> boms = new HashMap<>();

                            @Override
                            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                                // RemoveRedundantSharedPins judges these, since they depend on projects other than this one
                                return "allprojects".equals(method.getSimpleName()) || "subprojects".equals(method.getSimpleName()) ||
                                       method.getSelect() == null && "project".equals(method.getSimpleName()) ?
                                        method : super.visitMethodInvocation(method, ctx);
                            }

                            @Override
                            protected boolean isCandidate(GroupArtifactVersion pin, @Nullable String because, boolean inBuildscript, ExecutionContext ctx) {
                                // A stated reason is one this recipe can't judge
                                return because == null &&
                                       matchesGlob(pin.getGroupId(), groupPattern) && matchesGlob(pin.getArtifactId(), artifactPattern) &&
                                       matchesComparator(managedVersion(pin.asGroupArtifact(), boms.computeIfAbsent(inBuildscript, b -> requestedPlatforms(b, ctx)), inBuildscript), requireNonNull(pin.getVersion()));
                            }

                            @Override
                            protected boolean isRedundant(GroupArtifactVersion pin, List<String> versionsWithoutPin) {
                                return versionsWithoutPin.stream()
                                        .allMatch(v -> !v.isEmpty() && matchesComparator(v, requireNonNull(pin.getVersion())));
                            }
                        };
                    }

                    private @Nullable String managedVersion(GroupArtifact ga, Collection<ResolvedPom> boms, boolean inBuildscript) {
                        if (!inBuildscript) {
                            SpringDependencyManagementPlugin plugin = gp.getSpringDependencyManagementPlugin();
                            String managed = plugin == null ? null : plugin.getManagedVersions().get(ga.getGroupId() + ":" + ga.getArtifactId());
                            managed = managed == null ? springPluginManagedDependencies.get(ga) : managed;
                            if (managed != null) {
                                return managed;
                            }
                        }
                        return RemoveRedundantDependencyVersions.managedVersion(ga, boms);
                    }

                    private Collection<ResolvedPom> requestedPlatforms(boolean inBuildscript, ExecutionContext ctx) {
                        return inBuildscript ?
                                RemoveRedundantDependencyVersions.requestedPlatforms(gp.getBuildscript().getConfigurations(), gp.getBuildscript().getMavenRepositories(), ctx) :
                                RemoveRedundantDependencyVersions.requestedPlatforms(gp.getConfigurations(), gp.getMavenRepositories(), ctx);
                    }

                    private @Nullable String getSpringBootVersionFromPlugin() {
                        GradleDependencyConfiguration gdc = gp.getBuildscript().getConfiguration("classpath");
                        if (gdc != null) {
                            for (ResolvedDependency dependency : gdc.getDirectResolved()) {
                                if ("org.springframework.boot.gradle.plugin".equals(dependency.getArtifactId())) {
                                    return dependency.getVersion();
                                }
                            }
                        }
                        return null;
                    }

                    private @Nullable String getSpringBootVersionFromConfiguration(String configuration) {
                        GradleDependencyConfiguration gdc = gp.getConfiguration(configuration);
                        if (gdc != null) {
                            for (GradleDependencyConstraint constraint : gdc.getConstraints()) {
                                if ("org.springframework.boot".equals(constraint.getGroupId()) && constraint.getStrictVersion() != null) {
                                    return constraint.getStrictVersion();
                                }
                            }
                            for (ResolvedDependency dependency : gdc.getResolved()) {
                                if (dependency.getRequested().getVersion() == null && "org.springframework.boot".equals(dependency.getGroupId())) {
                                    return dependency.getVersion();
                                }
                            }
                        }
                        return null;
                    }
                }
        );
    }

    static @Nullable String managedVersion(GroupArtifact ga, Collection<ResolvedPom> boms) {
        for (ResolvedPom bom : boms) {
            String managed = bom.getManagedVersion(ga.getGroupId(), ga.getArtifactId(), null, null);
            if (managed != null) {
                return managed;
            }
        }
        return null;
    }

    /**
     * The platforms the marker lists, which includes those declared outside this build file.
     */
    static Collection<ResolvedPom> requestedPlatforms(List<GradleDependencyConfiguration> configurations,
                                                      List<MavenRepository> repositories, ExecutionContext ctx) {
        Map<GroupArtifactVersion, ResolvedPom> boms = new LinkedHashMap<>();
        MavenPomDownloader mpd = new MavenPomDownloader(ctx);
        for (GradleDependencyConfiguration configuration : configurations) {
            for (Dependency requested : configuration.getRequested()) {
                if (boms.containsKey(requested.getGav()) ||
                    !requested.findAttribute(Category.class).filter(Category::isBom).isPresent()) {
                    continue;
                }
                try {
                    boms.put(requested.getGav(), mpd.download(requested.getGav(), null, null, repositories)
                            .resolve(emptyList(), mpd, ctx));
                } catch (MavenDownloadingException ignored) {
                    // A platform that can't be downloaded can't be shown to manage a pinned version
                }
            }
        }
        return boms.values();
    }

    private J withoutDuplicates(J sourceFile, Map<String, Set<GroupArtifactVersion>> removedDeclarations,
                                ExecutionContext ctx) {
        return new JavaVisitor<ExecutionContext>() {
            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);
                if (!"dependencies".equals(m.getSimpleName())) {
                    return m;
                }
                Cursor cursor = new Cursor(getCursor().getParentOrThrow(), m);
                Set<J.MethodInvocation> duplicates = redundantDuplicates(m, cursor, removedDeclarations);
                return duplicates.isEmpty() ? m : new GradleDependencies.Matcher().get(cursor)
                        .map(dependencies -> dependencies.filterStatements(s -> !duplicates.contains(s)))
                        .map(Trait::getTree)
                        .orElse(m);
            }
        }.visitNonNull(sourceFile, ctx);
    }

    /**
     * The redundant declarations of a dependency declared more than once in one configuration, all of them simple.
     * Identical ones repeat the first. Otherwise older numeric versions are redundant, as Gradle resolves the newest,
     * unless two versions are written differently but rank the same. Declarations in other configurations are not
     * compared, as they can serve another purpose, such as a Java agent. Only the statements of the
     * {@code dependencies} block itself are compared, as a declaration nested in a condition may not apply.
     */
    private Set<J.MethodInvocation> redundantDuplicates(J.MethodInvocation dependencies, Cursor cursor,
                                                         Map<String, Set<GroupArtifactVersion>> removedDeclarations) {
        Map<List<Object>, List<GradleDependency>> declarations = new HashMap<>();
        Expression block = dependencies.getArguments().isEmpty() ? null : dependencies.getArguments().get(0);
        if (block instanceof J.Lambda && ((J.Lambda) block).getBody() instanceof J.Block) {
            GradleDependency.Matcher matcher = new GradleDependency.Matcher()
                    .groupId(groupPattern)
                    .artifactId(artifactPattern);
            J.Block body = (J.Block) ((J.Lambda) block).getBody();
            Cursor bodyCursor = new Cursor(new Cursor(cursor, block), body);
            for (Statement statement : body.getStatements()) {
                Cursor statementCursor = new Cursor(bodyCursor, statement);
                Expression returned = statement instanceof J.Return ? ((J.Return) statement).getExpression() : null;
                if (returned instanceof J.MethodInvocation) {
                    statementCursor = new Cursor(statementCursor, returned);
                }
                matcher.get(statementCursor).ifPresent(declaration -> declarations.computeIfAbsent(
                        Arrays.asList(declaration.getConfigurationName(), declaration.isPlatform(),
                                declaration.getGroupId(), declaration.getArtifactId()),
                        key -> new ArrayList<>()).add(declaration));
            }
        }

        Set<J.MethodInvocation> redundant = new HashSet<>();
        for (List<GradleDependency> sameDependency : declarations.values()) {
            Set<@Nullable List<@Nullable String>> notations = sameDependency.stream()
                    .map(RemoveRedundantDependencyVersions::simpleNotation)
                    .collect(toSet());
            if (notations.contains(null)) {
                continue;
            }
            if (notations.size() == 1) {
                sameDependency.stream()
                        .skip(1)
                        .forEach(declaration -> redundant.add(declaration.getTree()));
                continue;
            }
            Set<@Nullable String> versions = sameDependency.stream()
                    .map(RemoveRedundantDependencyVersions::numericVersion)
                    .collect(toSet());
            if (versions.contains(null)) {
                continue;
            }
            Set<String> ranks = new TreeSet<>(VERSION_COMPARATOR);
            ranks.addAll(versions);
            if (ranks.size() < versions.size()) {
                continue;
            }
            sameDependency.sort((d1, d2) -> VERSION_COMPARATOR.compare(numericVersion(d2), numericVersion(d1)));
            String newest = numericVersion(sameDependency.get(0));
            for (GradleDependency older : sameDependency.subList(1, sameDependency.size())) {
                redundant.add(older.getTree());
                String version = numericVersion(older);
                if (!Objects.equals(version, newest)) {
                    removedDeclarations.computeIfAbsent(older.getConfigurationName(), k -> new HashSet<>())
                            .add(new GroupArtifactVersion(older.getGroupId(), older.getArtifactId(), version));
                }
            }
        }
        return redundant;
    }

    /**
     * The group, artifact and version, if any, of a declaration that names nothing else, as {@code "g:a"},
     * {@code "g:a:v"} or named arguments, possibly inside {@code platform(...)}. Anything more can change what is
     * resolved, so it gives null.
     */
    private static @Nullable List<@Nullable String> simpleNotation(GradleDependency declaration) {
        List<Expression> arguments = declaration.getTree().getArguments();
        if (declaration.isPlatform()) {
            if (arguments.size() != 1 || !(arguments.get(0) instanceof J.MethodInvocation)) {
                return null;
            }
            arguments = ((J.MethodInvocation) arguments.get(0)).getArguments();
        }
        if (arguments.size() == 1 && arguments.get(0) instanceof J.Literal) {
            Object notation = ((J.Literal) arguments.get(0)).getValue();
            if (!(notation instanceof String) || ((String) notation).contains("@")) {
                return null;
            }
            List<@Nullable String> parts = new ArrayList<>(Arrays.asList(((String) notation).split(":", -1)));
            if (parts.size() < 2 || parts.size() > 3 || parts.contains("")) {
                return null;
            }
            if (parts.size() == 2) {
                parts.add(null);
            }
            return parts;
        }
        Map<String, String> named = namedLiterals(arguments);
        if (named == null || !named.containsKey("group") || !named.containsKey("name") ||
                named.size() != (named.containsKey("version") ? 3 : 2)) {
            return null;
        }
        return Arrays.asList(named.get("group"), named.get("name"), named.get("version"));
    }

    /**
     * The version of a simple declaration when it is numeric. The version comparator here ranks qualifiers such as
     * {@code -dev} and parts with leading zeros unlike Gradle, so those give null. A part has at most 18 digits,
     * which keeps it within a {@code long}.
     */
    private static @Nullable String numericVersion(GradleDependency declaration) {
        List<@Nullable String> notation = simpleNotation(declaration);
        String version = notation == null ? null : notation.get(2);
        return version != null && NUMERIC_VERSION.matcher(version).matches() ? version : null;
    }

    private static @Nullable Map<String, String> namedLiterals(List<Expression> arguments) {
        if (arguments.size() == 1 && arguments.get(0) instanceof G.MapLiteral) {
            arguments = new ArrayList<>(((G.MapLiteral) arguments.get(0)).getElements());
        }
        Map<String, String> named = new HashMap<>();
        for (Expression argument : arguments) {
            Expression name;
            Expression value;
            if (argument instanceof G.MapEntry) {
                name = ((G.MapEntry) argument).getKey();
                value = ((G.MapEntry) argument).getValue();
            } else if (argument instanceof J.Assignment) {
                name = ((J.Assignment) argument).getVariable();
                value = ((J.Assignment) argument).getAssignment();
            } else {
                return null;
            }
            String key = name instanceof J.Literal ? String.valueOf(((J.Literal) name).getValue()) :
                    name instanceof J.Identifier ? ((J.Identifier) name).getSimpleName() : null;
            if (key == null || !(value instanceof J.Literal) || !(((J.Literal) value).getValue() instanceof String)) {
                return null;
            }
            named.put(key, (String) ((J.Literal) value).getValue());
        }
        return named;
    }

    private Comparator determineComparator() {
        if (onlyIfManagedVersionIs != null) {
            return onlyIfManagedVersionIs;
        }
        return EQ;
    }

    /**
     * Whether removing a version can lower what is resolved, such that an older constraint takes effect after all.
     */
    private boolean canLowerVersions() {
        Comparator comparator = determineComparator();
        return comparator == ANY || comparator == LT || comparator == LTE;
    }

    boolean matchesComparator(@Nullable String managedVersion, String requestedVersion) {
        Comparator comparator = determineComparator();
        if (managedVersion == null) {
            return false;
        }
        if (comparator == ANY) {
            return true;
        }
        if (!isExact(managedVersion)) {
            return false;
        }
        int comparison = new LatestIntegration(null).compare(null, managedVersion, requestedVersion);
        if (comparison < 0) {
            return comparator == LT || comparator == LTE;
        } else if (comparison > 0) {
            return comparator == GT || comparator == GTE;
        } else {
            return comparator == EQ || comparator == LTE || comparator == GTE;
        }
    }

    /**
     * See the <a href="https://docs.gradle.org/current/userguide/dependency_versions.html">Gradle version notations</a>.
     */
    private static boolean isStrictOrDynamic(@Nullable String version) {
        return version != null &&
               (version.contains("!!") || version.contains("[") || version.contains("(") || version.startsWith("]") ||
                version.endsWith("+") || version.startsWith("latest."));
    }

    private boolean isExact(String managedVersion) {
        Validated<VersionComparator> maybeVersionComparator = Semver.validate(managedVersion, null);
        return maybeVersionComparator.isValid() && maybeVersionComparator.getValue() instanceof ExactVersion;
    }
}
