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
package org.openrewrite.gradle.internal.gradle99;

import org.gradle.api.InvalidUserCodeException;
import org.gradle.api.Named;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ArtifactCollection;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ConfigurationContainer;
import org.gradle.api.artifacts.ExternalDependency;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.api.artifacts.dsl.DependencyLockingHandler;
import org.gradle.api.artifacts.dsl.RepositoryHandler;
import org.gradle.api.artifacts.result.ResolvedArtifactResult;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.attributes.AttributeContainer;
import org.gradle.api.attributes.Bundling;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.DocsType;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
import org.gradle.api.attributes.java.TargetJvmEnvironment;
import org.gradle.api.attributes.plugin.GradlePluginApiVersion;
import org.gradle.api.capabilities.Capability;
import org.gradle.api.initialization.dsl.ScriptHandler;
import org.gradle.api.internal.GradleInternal;
import org.gradle.api.internal.artifacts.dsl.dependencies.DependencyLockingProvider;
import org.gradle.api.internal.project.ProjectInternal;
import org.gradle.api.internal.project.ProjectStateInternal;
import org.gradle.api.plugins.JvmEcosystemPlugin;
import org.gradle.internal.build.BuildModelLifecycleListener;
import org.gradle.internal.component.external.model.DefaultImmutableCapability;
import org.gradle.internal.event.ListenerManager;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.gradle.LibraryClasspath;
import org.openrewrite.gradle.attributes.Capabilities;
import org.openrewrite.gradle.attributes.RichVersion;
import org.openrewrite.gradle.internal.GradleResolution;
import org.openrewrite.gradle.marker.GradleBuildscript;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.GradleProjectBuilder;
import org.openrewrite.gradle.marker.SpringDependencyManagementPlugin;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedDependency;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Rebuilds a build's projects from their markers in a Gradle build of its own, and resolves one project's
 * configurations there with Gradle's resolver. Each resolution has a build of its own, so repositories that recipes run
 * on in parallel don't wait for each other.
 */
public final class DefaultGradleResolution implements GradleResolution {

    private static final String PROJECT_DEPENDENCY = "org.gradle.api.artifacts.ProjectDependency";
    private static final Map<String, Class<? extends Named>> NAMED_ATTRIBUTES = new HashMap<>();

    static {
        NAMED_ATTRIBUTES.put(Usage.USAGE_ATTRIBUTE.getName(), Usage.class);
        NAMED_ATTRIBUTES.put(Category.CATEGORY_ATTRIBUTE.getName(), Category.class);
        NAMED_ATTRIBUTES.put(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE.getName(), LibraryElements.class);
        NAMED_ATTRIBUTES.put(Bundling.BUNDLING_ATTRIBUTE.getName(), Bundling.class);
        NAMED_ATTRIBUTES.put(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE.getName(), TargetJvmEnvironment.class);
        NAMED_ATTRIBUTES.put(DocsType.DOCS_TYPE_ATTRIBUTE.getName(), DocsType.class);
        NAMED_ATTRIBUTES.put(GradlePluginApiVersion.GRADLE_PLUGIN_API_VERSION_ATTRIBUTE.getName(), GradlePluginApiVersion.class);
    }

    private final Path workDir;
    private final List<UserHome> userHomes = new ArrayList<>();

    public DefaultGradleResolution() {
        try {
            workDir = Files.createTempDirectory("rewrite-gradle-resolution");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> delete(workDir.toFile())));
    }

    /**
     * A Gradle user home, whose caches of what repositories returned last as long as the run's POM cache. Runs that
     * share a POM cache share Gradle's caches, and others don't see them.
     */
    private static final class UserHome extends WeakReference<MavenPomCache> {
        final File dir;

        UserHome(MavenPomCache cache, File dir) {
            super(cache);
            this.dir = dir;
        }
    }

    private synchronized File userHome(MavenPomCache cache) throws IOException {
        File found = null;
        for (Iterator<UserHome> i = userHomes.iterator(); i.hasNext(); ) {
            UserHome home = i.next();
            MavenPomCache c = home.get();
            if (c == cache) {
                found = home.dir;
            } else if (c == null) {
                delete(home.dir);
                i.remove();
            }
        }
        if (found == null) {
            found = Files.createTempDirectory(workDir, "gradle-user-home").toFile();
            userHomes.add(new UserHome(cache, found));
        }
        return found;
    }

    @Override
    public Map<String, GradleDependencyConfiguration> resolve(GradleProject project, Map<String, GradleProject> build,
                                                                          ExecutionContext ctx) {
        return resolve(project, build, null, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), ctx).configurations;
    }

    @Override
    public Map<String, GradleDependencyConfiguration> resolve(GradleProject project, Map<String, GradleProject> build, String lockfile,
                                                              Collection<String> update, Collection<String> ignored, ExecutionContext ctx) {
        return resolve(project, build, lockfile, Collections.emptyList(), new ArrayList<>(update), ignored, ctx).configurations;
    }

    @Override
    public String updateLocks(GradleProject project, Map<String, GradleProject> build, String lockfile,
                              Collection<String> added, Collection<String> update, Collection<String> ignored, ExecutionContext ctx) {
        return updated(lockfile, resolve(project, build, lockfile, added, new ArrayList<>(update), ignored, ctx));
    }

    @Override
    public Map<String, GradleDependencyConfiguration> resolveBuildscript(GradleBuildscript buildscript, ExecutionContext ctx) {
        return resolveBuildscript(buildscript, null, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), ctx).configurations;
    }

    @Override
    public Map<String, GradleDependencyConfiguration> resolveBuildscript(GradleBuildscript buildscript, String lockfile,
                                                                         Collection<String> update, Collection<String> ignored, ExecutionContext ctx) {
        return resolveBuildscript(buildscript, lockfile, Collections.emptyList(), new ArrayList<>(update), ignored, ctx).configurations;
    }

    @Override
    public String updateBuildscriptLocks(GradleBuildscript buildscript, String lockfile, Collection<String> added, Collection<String> update,
                                         Collection<String> ignored, ExecutionContext ctx) {
        return updated(lockfile, resolveBuildscript(buildscript, lockfile, added, new ArrayList<>(update), ignored, ctx));
    }

    private static String updated(String lockfile, Resolved resolved) {
        if (resolved.failure != null) {
            throw new IllegalStateException(resolved.failure);
        }
        String updated = withoutHeader(Objects.requireNonNull(resolved.lockfile));
        // Gradle doesn't write these, but a checkout or a formatter can have changed them
        if (!lockfile.endsWith("\n") && updated.endsWith("\n")) {
            updated = updated.substring(0, updated.length() - 1);
        }
        return header(lockfile) + (lockfile.contains("\r\n") ? updated.replace("\n", "\r\n") : updated);
    }

    private static final class Resolved {
        final Map<String, GradleDependencyConfiguration> configurations;
        final @org.jspecify.annotations.Nullable String lockfile;

        /**
         * Why a locked configuration doesn't resolve.
         */
        final @org.jspecify.annotations.Nullable String failure;

        Resolved(Map<String, GradleDependencyConfiguration> configurations, @org.jspecify.annotations.Nullable String lockfile,
                 @org.jspecify.annotations.Nullable String failure) {
            this.configurations = configurations;
            this.lockfile = lockfile;
            this.failure = failure;
        }
    }

    // Gradle versions write different comments
    private static String header(String lockfile) {
        return lockfile.substring(0, lockfile.length() - withoutHeader(lockfile).length());
    }

    private static String withoutHeader(String lockfile) {
        int start = 0;
        while (start < lockfile.length() && lockfile.charAt(start) == '#') {
            int end = lockfile.indexOf('\n', start);
            start = end < 0 ? lockfile.length() : end + 1;
        }
        return lockfile.substring(start);
    }

    private static Set<String> lockedConfigurations(String lockfile) {
        Set<String> locked = new LinkedHashSet<>();
        for (String line : lockfile.split("\\R")) {
            int eq = line.indexOf('=');
            if (!line.startsWith("#") && eq > 0) {
                locked.addAll(Arrays.asList(line.substring(eq + 1).split(",")));
            }
        }
        locked.remove("");
        return locked;
    }

    private Resolved resolve(GradleProject project, Map<String, GradleProject> build, @org.jspecify.annotations.Nullable String lockfile,
                             Collection<String> added, List<String> update, Collection<String> ignored, ExecutionContext ctx) {
        Map<String, GradleProject> markers = new TreeMap<>(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));
        markers.putAll(build);
        markers.put(project.getPath(), project);
        Set<String> unresolved = unresolvedProjects(project);
        for (GradleDependencyConfiguration c : project.getConfigurations()) {
            for (Dependency d : requests(c)) {
                String path = d.getAttributes().get(PROJECT_DEPENDENCY);
                if (path != null && !markers.containsKey(path)) {
                    markers.put(path, standIn(path, d, !unresolved.contains(path)));
                }
            }
        }
        GradleProject root = markers.get(":");
        List<MavenRepository> repositories = new ArrayList<>();
        for (GradleProject marker : markers.values()) {
            repositories.addAll(marker.getMavenRepositories());
        }
        return inBuild(ctx, repositories, root == null ? "root" : root.getName(), update, (resolution, buildDir) -> {
            Map<String, Project> projects = new HashMap<>();
            projects.put(":", resolution.getRootProject());
            for (GradleProject marker : markers.values()) {
                projectAt(marker.getPath(), resolution, projects, buildDir);
            }
            Map<String, String> rejected = new HashMap<>();
            for (GradleProject marker : markers.values()) {
                configure(projects.get(marker.getPath()), marker, marker == project,
                        marker != project || isDependency(project, markers.values()), projects, rejected);
            }
            markConfigured(projects.values());
            Project resolving = projects.get(project.getPath());
            return resolve(project.getPath(), resolving.getConfigurations(), resolving.getDependencyLocking(),
                    resolving.getProjectDir().toPath().resolve("gradle.lockfile"), lockfile, added, ignored, rejected,
                    project.getNameToConfiguration(),
                    () -> ((ProjectInternal) resolving).getServices().get(DependencyLockingProvider.class).buildFinished());
        });
    }

    /**
     * @param lock       Where Gradle looks for the lockfile of these configurations.
     * @param writeLocks Has Gradle write the lockfile, once everything that it locks has resolved.
     */
    private static Resolved resolve(String description, ConfigurationContainer container, DependencyLockingHandler locking, Path lock,
                                    @org.jspecify.annotations.Nullable String lockfile, Collection<String> added, Collection<String> ignored,
                                    Map<String, String> rejected, Map<String, GradleDependencyConfiguration> markers, Runnable writeLocks) {
        Set<String> lockedConfigurations = lockfile == null ? new LinkedHashSet<>() : lockedConfigurations(lockfile);
        lockedConfigurations.addAll(added);
        if (lockfile != null) {
            try {
                Files.createDirectories(lock.getParent());
                Files.write(lock, lockfile.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            // What a locked configuration resolved to without locking it is what the build says to ignore
            locking.getIgnoredDependencies().addAll(ignored);
            for (String locked : lockedConfigurations) {
                Configuration c = container.findByName(locked);
                if (c != null) {
                    c.getResolutionStrategy().activateDependencyLocking();
                }
            }
        }
        if (Boolean.getBoolean("rewrite.gradle.resolution.debug")) {
            printFailures(container);
        }
        Map<String, GradleDependencyConfiguration> configurations = withPluginDeclared(withRejections(
                GradleProjectBuilder.dependencyConfigurations(container), rejected), markers);
        configurations.values().removeIf(c -> !c.isCanBeResolved());
        if (lockfile == null) {
            return new Resolved(configurations, null, null);
        }
        for (String locked : lockedConfigurations) {
            GradleDependencyConfiguration c = configurations.get(locked);
            // Gradle resolves a cycle, such as between a project and its own test fixtures
            if (c != null && c.getExceptionType() != null && !c.getExceptionType().endsWith(".CyclicDependencyException")) {
                return new Resolved(configurations, null, locked + " of " + description + " did not resolve: " +
                                                          causeOfFailure(container.getByName(locked), c));
            }
        }
        writeLocks.run();
        try {
            return new Resolved(configurations, new String(Files.readAllBytes(lock), StandardCharsets.UTF_8), null);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Resolved resolveBuildscript(GradleBuildscript buildscript, @org.jspecify.annotations.Nullable String lockfile,
                                        Collection<String> added, List<String> update, Collection<String> ignored, ExecutionContext ctx) {
        return inBuild(ctx, buildscript.getMavenRepositories(), "buildscript", update, (resolution, buildDir) -> {
            ProjectInternal p = resolution.getRootProject();
            ScriptHandler script = p.getBuildscript();
            repositories(script.getRepositories(), buildscript.getMavenRepositories());
            Map<String, String> rejected = new HashMap<>();
            for (GradleDependencyConfiguration c : buildscript.getConfigurations()) {
                if (c.isCanBeResolved()) {
                    Configuration conf = script.getConfigurations().findByName(c.getName());
                    declare(p, script.getDependencies(), conf == null ? script.getConfigurations().create(c.getName()) : conf,
                            c, true, Collections.emptyMap(), rejected);
                }
            }
            markConfigured(Collections.singletonList(p));
            return resolve("the build script", script.getConfigurations(), script.getDependencyLocking(),
                    p.getProjectDir().toPath().resolve("buildscript-gradle.lockfile"), lockfile, added, ignored, rejected,
                    buildscript.getNameToConfiguration(),
                    // Only Gradle's own code can reach the locks of a script
                    () -> ((GradleInternal) p.getGradle()).getServices().get(ListenerManager.class)
                            .getBroadcaster(BuildModelLifecycleListener.class).beforeModelDiscarded((GradleInternal) p.getGradle(), false));
        });
    }

    @Override
    public LibraryClasspath resolveLibrary(GroupArtifactVersion library, List<MavenRepository> repositories,
                                           Path gradleUserHome, ExecutionContext ctx) {
        return inBuild(ctx, repositories, "library", gradleUserHome.toFile(), (resolution, buildDir) -> {
            ProjectInternal p = resolution.getRootProject();
            p.getPluginManager().apply(JvmEcosystemPlugin.class);
            repositories(p.getRepositories(), repositories);
            markConfigured(Collections.singletonList(p));

            Configuration consumer = p.getConfigurations().detachedConfiguration(p.getDependencies().create(
                    library.getGroupId() + ":" + library.getArtifactId() + ":" + library.getVersion()));
            Map<String, String> attributes = new LinkedHashMap<>();
            attributes.put(Category.CATEGORY_ATTRIBUTE.getName(), Category.LIBRARY);
            attributes.put(Usage.USAGE_ATTRIBUTE.getName(), Usage.JAVA_RUNTIME);
            attributes.put(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE.getName(), LibraryElements.JAR);
            attributes.put(Bundling.BUNDLING_ATTRIBUTE.getName(), Bundling.EXTERNAL);
            attributes.put(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE.getName(), TargetJvmEnvironment.STANDARD_JVM);
            attributes(p, consumer.getAttributes(), attributes);

            ArtifactCollection found = consumer.getIncoming().artifactView(view -> view.setLenient(true)).getArtifacts();
            List<LibraryClasspath.Artifact> artifacts = new ArrayList<>();
            for (ResolvedArtifactResult artifact : found.getArtifacts()) {
                ComponentIdentifier component = artifact.getId().getComponentIdentifier();
                if (component instanceof ModuleComponentIdentifier) {
                    ModuleComponentIdentifier module = (ModuleComponentIdentifier) component;
                    artifacts.add(new LibraryClasspath.Artifact(new GroupArtifactVersion(module.getGroup(), module.getModule(),
                            module.getVersion()), artifact.getFile().toPath()));
                }
            }
            Set<String> failures = new LinkedHashSet<>();
            for (Throwable failure : found.getFailures()) {
                failures.add(failure.getMessage());
            }
            return new LibraryClasspath(artifacts, new ArrayList<>(failures));
        });
    }

    private interface BuildAction<T> {
        T apply(ResolutionBuild resolution, Path buildDir);
    }

    /**
     * Runs an action in a new build, with requests sent through the run's {@code HttpSender}. Gradle's caches last as long
     * as the run's POM cache.
     */
    private <T> T inBuild(ExecutionContext ctx, List<MavenRepository> repositories, String rootProjectName, BuildAction<T> action) {
        return inBuild(ctx, repositories, rootProjectName, Collections.emptyList(), action);
    }

    private <T> T inBuild(ExecutionContext ctx, List<MavenRepository> repositories, String rootProjectName, List<String> updateLocks,
                          BuildAction<T> action) {
        try {
            return inBuild(ctx, repositories, rootProjectName, userHome(MavenExecutionContextView.view(ctx).getPomCache()), updateLocks, action);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private <T> T inBuild(ExecutionContext ctx, List<MavenRepository> repositories, String rootProjectName, File gradleUserHome,
                          BuildAction<T> action) {
        return inBuild(ctx, repositories, rootProjectName, gradleUserHome, Collections.emptyList(), action);
    }

    private <T> T inBuild(ExecutionContext ctx, List<MavenRepository> repositories, String rootProjectName, File gradleUserHome,
                          List<String> updateLocks, BuildAction<T> action) {
        MavenExecutionContextView mctx = MavenExecutionContextView.view(ctx);
        RewriteResourceConnectorFactory.use(new MavenRepositoryRequests(HttpSenderExecutionContextView.view(ctx).getHttpSender(),
                mctx, mctx.getSettings()), new CachedMetadata(mctx.getPomCache(), repositories),
                // Where Gradle has its own temporary files
                gradleUserHome.toPath().resolve(".tmp"));
        Path buildDir = null;
        try {
            buildDir = Files.createTempDirectory(workDir, "build");
            try (ResolutionBuild resolution = new ResolutionBuild(rootProjectName, buildDir.toFile(), gradleUserHome, updateLocks)) {
                return action.apply(resolution, buildDir);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            RewriteResourceConnectorFactory.clear();
            if (buildDir != null) {
                delete(buildDir.toFile());
            }
        }
    }

    /**
     * There is nothing left to configure, so resolving a project dependency must not run Gradle's evaluation of the
     * project, which applies default plugins by id.
     */
    private static void markConfigured(Collection<Project> projects) {
        for (Project p : projects) {
            ProjectStateInternal state = ((ProjectInternal) p).getState();
            if (state.isUnconfigured()) {
                state.toBeforeEvaluate();
                state.toEvaluate();
                state.toAfterEvaluate();
                state.configured();
            }
        }
    }

    /**
     * A configuration with a declaration Gradle rejects, as Gradle would fail the build for it, records the failure.
     */
    /**
     * What a configuration declares, and what plugins added to it as it resolved, which no plugin adds here.
     */
    private static List<Dependency> requests(GradleDependencyConfiguration c) {
        List<Dependency> requests = new ArrayList<>(c.getRequested());
        requests.addAll(c.getPluginDeclared());
        return requests;
    }

    /**
     * Moves what plugins added while resolving back out of what each configuration declares, since here it was
     * declared like the rest.
     */
    private static Map<String, GradleDependencyConfiguration> withPluginDeclared(
            Map<String, GradleDependencyConfiguration> resolved, Map<String, GradleDependencyConfiguration> markers) {
        for (Map.Entry<String, GradleDependencyConfiguration> entry : resolved.entrySet()) {
            GradleDependencyConfiguration marker = markers.get(entry.getKey());
            if (marker == null || marker.getPluginDeclared().isEmpty()) {
                continue;
            }
            Set<GroupArtifact> added = new HashSet<>();
            for (Dependency d : marker.getPluginDeclared()) {
                added.add(new GroupArtifact(d.getGroupId(), d.getArtifactId()));
            }
            for (Dependency d : marker.getRequested()) {
                added.remove(new GroupArtifact(d.getGroupId(), d.getArtifactId()));
            }
            List<Dependency> requested = new ArrayList<>();
            List<Dependency> pluginDeclared = new ArrayList<>();
            for (Dependency d : entry.getValue().getRequested()) {
                (added.contains(new GroupArtifact(d.getGroupId(), d.getArtifactId())) ? pluginDeclared : requested).add(d);
            }
            entry.setValue(entry.getValue().withRequested(requested).withPluginDeclared(pluginDeclared));
        }
        return resolved;
    }

    private static Map<String, GradleDependencyConfiguration> withRejections(Map<String, GradleDependencyConfiguration> resolved,
                                                                             Map<String, String> rejected) {
        for (Map.Entry<String, String> rejection : rejected.entrySet()) {
            GradleDependencyConfiguration c = resolved.get(rejection.getKey());
            if (c != null && c.getExceptionType() == null) {
                resolved.put(rejection.getKey(), c.withExceptionType(InvalidUserCodeException.class.getName()).withMessage(rejection.getValue()));
            }
        }
        return resolved;
    }

    /**
     * The projects that the marker requests but that Gradle couldn't resolve when it built the marker, such as a
     * project without the Java plugin, which has no variants.
     */
    private static Set<String> unresolvedProjects(GradleProject project) {
        Set<String> failed = new HashSet<>();
        Set<String> resolved = new HashSet<>();
        for (GradleDependencyConfiguration c : project.getConfigurations()) {
            if (!c.isCanBeResolved()) {
                continue;
            }
            for (ResolvedDependency d : c.getDirectResolved()) {
                String path = d.getRequested().getAttributes().get(PROJECT_DEPENDENCY);
                if (path != null) {
                    resolved.add(path);
                }
            }
            if (c.getExceptionType() != null) {
                for (Dependency d : requests(c)) {
                    String path = d.getAttributes().get(PROJECT_DEPENDENCY);
                    if (path != null) {
                        failed.add(path);
                    }
                }
            }
        }
        failed.removeAll(resolved);
        return failed;
    }

    /**
     * A project of the build whose marker the caller doesn't have. It offers the variants of a Java library, or platform, without
     * dependencies, so that the project still appears in the graph, but without what it brings in. One that didn't
     * resolve before offers none.
     */
    private static GradleProject standIn(String path, Dependency dependency, boolean variants) {
        Map<String, GradleDependencyConfiguration> configurations = new LinkedHashMap<>();
        String category = dependency.getAttributes().get(Category.CATEGORY_ATTRIBUTE.getName());
        boolean platform = Category.REGULAR_PLATFORM.equals(category) || Category.ENFORCED_PLATFORM.equals(category);
        for (String usage : variants ? new String[]{Usage.JAVA_API, Usage.JAVA_RUNTIME} : new String[0]) {
            Map<String, String> attributes = new LinkedHashMap<>();
            attributes.put(Usage.USAGE_ATTRIBUTE.getName(), usage);
            attributes.put(Category.CATEGORY_ATTRIBUTE.getName(), platform ? category : Category.LIBRARY);
            if (!platform) {
                attributes.put(Bundling.BUNDLING_ATTRIBUTE.getName(), Bundling.EXTERNAL);
                attributes.put(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE.getName(), LibraryElements.JAR);
            }
            String name = Usage.JAVA_API.equals(usage) ? "apiElements" : "runtimeElements";
            configurations.put(name, GradleDependencyConfiguration.builder()
                    .name(name)
                    .isTransitive(true)
                    .isCanBeConsumed(true)
                    .extendsFrom(new ArrayList<>())
                    .requested(new ArrayList<>())
                    .directResolved(new ArrayList<>())
                    .constraints(new ArrayList<>())
                    .attributes(attributes)
                    .build());
        }
        return GradleProject.builder()
                .group(dependency.getGroupId())
                .name(path.substring(path.lastIndexOf(':') + 1))
                .version(dependency.getVersion())
                .path(path)
                .nameToConfiguration(configurations)
                .build();
    }

    private static Project projectAt(String path, ResolutionBuild resolution, Map<String, Project> projects, Path buildDir) {
        Project existing = projects.get(path);
        if (existing != null) {
            return existing;
        }
        int separator = path.lastIndexOf(':');
        Project parent = projectAt(separator == 0 ? ":" : path.substring(0, separator), resolution, projects, buildDir);
        Project project = resolution.childProject((ProjectInternal) parent, path.substring(separator + 1),
                buildDir.resolve(path.substring(1).replace(':', '/')).toFile());
        projects.put(path, project);
        return project;
    }

    /**
     * Whether the Kotlin Gradle plugin set up the project, as its configurations carry Kotlin's platform attribute.
     */
    private static boolean appliesKotlin(GradleProject marker) {
        for (GradleDependencyConfiguration c : marker.getConfigurations()) {
            if (c.getAttributes().containsKey(KotlinAttributeRules.PLATFORM_TYPE)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Gives a project the repositories and configurations of its marker. The project being resolved gets its resolvable
     * configurations; the others, and one that a project depends on, get the configurations other projects consume.
     */
    private static void configure(Project p, GradleProject marker, boolean resolving, boolean consumed, Map<String, Project> projects,
                                  Map<String, String> rejected) {
        // The JVM ecosystem's attribute rules, such as which Java versions a consumer accepts
        p.getPluginManager().apply(JvmEcosystemPlugin.class);
        if (appliesKotlin(marker)) {
            KotlinAttributeRules.apply(p.getDependencies().getAttributesSchema());
        }
        if (marker.getGroup() != null) {
            p.setGroup(marker.getGroup());
        }
        if (marker.getVersion() != null) {
            p.setVersion(marker.getVersion());
        }
        repositories(p.getRepositories(), marker.getMavenRepositories());
        for (GradleDependencyConfiguration c : marker.getConfigurations()) {
            boolean resolvable = resolving && c.isCanBeResolved();
            boolean consumable = consumed && c.isCanBeConsumed() && !c.isCanBeResolved();
            if (!resolvable && !consumable) {
                continue;
            }
            Configuration conf = p.getConfigurations().create(c.getName());
            conf.setCanBeResolved(resolvable);
            conf.setCanBeConsumed(consumable);
            declare(p, p.getDependencies(), conf, c, resolvable, projects, rejected);
            if (resolvable && marker.getSpringDependencyManagementPlugin() != null) {
                springDependencyManagement(conf, c, marker.getSpringDependencyManagementPlugin(), projects);
            }
        }
    }

    /**
     * A project can depend on itself. Plugins do this, such as the one that aggregates the coverage of a project with
     * that of others.
     */
    private static boolean isDependency(GradleProject project, Collection<GradleProject> build) {
        for (GradleProject marker : build) {
            for (GradleDependencyConfiguration c : marker.getConfigurations()) {
                for (Dependency d : requests(c)) {
                    if (project.getPath().equals(d.getAttributes().get(PROJECT_DEPENDENCY))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void repositories(RepositoryHandler handler, List<MavenRepository> repositories) {
        for (MavenRepository r : repositories) {
            handler.maven(m -> {
                m.setUrl(r.getUri());
                if (r.getId() != null) {
                    m.setName(r.getId());
                }
                if (r.getUri().startsWith("http:")) {
                    m.setAllowInsecureProtocol(true);
                }
                if (r.getUsername() != null && r.getPassword() != null) {
                    m.credentials(c -> {
                        c.setUsername(r.getUsername());
                        c.setPassword(r.getPassword());
                    });
                }
            });
        }
    }

    /**
     * Gives a configuration what its marker declares: attributes, exclusions, dependencies and constraints.
     */
    private static void declare(Project p, DependencyHandler dependencies, Configuration conf, GradleDependencyConfiguration c,
                                boolean resolvable, Map<String, Project> projects, Map<String, String> rejected) {
        conf.setTransitive(c.isTransitive());
        for (String capability : capabilities(c.getAttributes())) {
            conf.getOutgoing().capability(capability(capability));
        }
        attributes(p, conf.getAttributes(), c.getAttributes());
        for (GroupArtifact exclusion : c.getAllExclusions()) {
            conf.exclude(excludeRule(exclusion));
        }
        for (Dependency d : requests(c)) {
            try {
                org.gradle.api.artifacts.Dependency dependency = dependency(dependencies, d, projects);
                if (dependency != null) {
                    conf.getDependencies().add(dependency);
                }
            } catch (InvalidUserCodeException e) {
                // Gradle rejects some declarations a recipe can write, such as a platform with a classifier
                rejected.putIfAbsent(c.getName(), e.getMessage());
            }
        }
        for (GradleDependencyConstraint k : c.getAllConstraints()) {
            // Gradle reports a version a constraint lacks as empty
            conf.getDependencyConstraints().add(dependencies.getConstraints().create(k.getGroupId() + ":" + k.getArtifactId(), dc -> dc.version(v -> {
                if (!StringUtils.isNullOrEmpty(k.getStrictVersion())) {
                    v.strictly(k.getStrictVersion());
                } else if (!StringUtils.isNullOrEmpty(k.getRequiredVersion())) {
                    v.require(k.getRequiredVersion());
                }
                if (!StringUtils.isNullOrEmpty(k.getPreferredVersion())) {
                    v.prefer(k.getPreferredVersion());
                }
                if (!k.getRejectedVersions().isEmpty()) {
                    v.reject(k.getRejectedVersions().toArray(new String[0]));
                }
            })));
        }
    }

    /**
     * The version rule of the Spring dependency management plugin: a directly declared version wins, unless it is
     * dynamic, and otherwise a managed one does. Projects of the build are left alone.
     */
    private static void springDependencyManagement(Configuration conf, GradleDependencyConfiguration c,
                                                   SpringDependencyManagementPlugin plugin, Map<String, Project> projects) {
        Map<String, String> declared = new HashMap<>();
        Set<String> dynamic = new HashSet<>();
        for (Dependency d : requests(c)) {
            if (d.getVersion() != null && !d.getAttributes().containsKey(PROJECT_DEPENDENCY)) {
                String ga = d.getGroupId() + ":" + d.getArtifactId();
                if (isDynamic(d.getVersion())) {
                    dynamic.add(ga);
                } else {
                    declared.put(ga, d.getVersion());
                }
            }
        }
        Set<String> local = new HashSet<>();
        for (Project p : projects.values()) {
            local.add(p.getGroup() + ":" + p.getName());
        }
        // The marker records the version a resolution rule chose as a strict constraint. A rule that set one was registered
        // after the plugin's, so its choice stands.
        Set<String> ruled = new HashSet<>();
        for (GradleDependencyConstraint k : c.getAllConstraints()) {
            if (!StringUtils.isNullOrEmpty(k.getStrictVersion())) {
                ruled.add(k.getGroupId() + ":" + k.getArtifactId());
            }
        }
        conf.getResolutionStrategy().eachDependency(details -> {
            String ga = details.getTarget().getGroup() + ":" + details.getTarget().getName();
            if (local.contains(ga) || dynamic.contains(ga) || ruled.contains(ga)) {
                return;
            }
            String version = declared.getOrDefault(ga, plugin.getManagedVersions().get(ga));
            if (version != null) {
                details.useVersion(version);
            }
        });
    }

    private static boolean isDynamic(String version) {
        return version.endsWith("+") || version.startsWith("latest.") || version.startsWith("[") || version.startsWith("(") ||
               version.endsWith("]") || version.endsWith(")");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void attributes(Project p, AttributeContainer container, Map<String, String> attributes) {
        for (Map.Entry<String, String> attribute : attributes.entrySet()) {
            String name = attribute.getKey();
            Class<? extends Named> named = NAMED_ATTRIBUTES.get(name);
            if (Capabilities.KEY.equals(name)) {
                continue;
            }
            if (named != null) {
                container.attribute((Attribute) Attribute.of(name, named), p.getObjects().named(named, attribute.getValue()));
            } else if ("org.gradle.jvm.version".equals(name)) {
                container.attribute(Attribute.of(name, Integer.class), Integer.valueOf(attribute.getValue()));
            } else {
                container.attribute(Attribute.of(name, String.class), attribute.getValue());
            }
        }
    }

    private static org.gradle.api.artifacts.@org.jspecify.annotations.Nullable Dependency dependency(DependencyHandler dependencies, Dependency d,
                                                                                                     Map<String, Project> projects) {
        String projectPath = d.getAttributes().get(PROJECT_DEPENDENCY);
        if (projectPath != null) {
            Project target = projects.get(projectPath);
            if (target == null) {
                return null;
            }
            String platform = d.getAttributes().get(Category.CATEGORY_ATTRIBUTE.getName());
            return requestCapabilities(Category.REGULAR_PLATFORM.equals(platform) ? dependencies.platform(target) :
                    Category.ENFORCED_PLATFORM.equals(platform) ? dependencies.enforcedPlatform(target) :
                            dependencies.create(target), d);
        }
        String notation = d.getGroupId() + ":" + d.getArtifactId() + (d.getVersion() == null ? "" : ":" + d.getVersion()) +
                          (d.getClassifier() == null ? "" : (d.getVersion() == null ? "::" : ":") + d.getClassifier());
        String category = d.getAttributes().get(Category.CATEGORY_ATTRIBUTE.getName());
        org.gradle.api.artifacts.Dependency dependency = Category.REGULAR_PLATFORM.equals(category) ? dependencies.platform(notation) :
                Category.ENFORCED_PLATFORM.equals(category) ? dependencies.enforcedPlatform(notation) :
                        dependencies.create(notation);
        if (dependency instanceof ModuleDependency) {
            for (GroupArtifact exclusion : d.getExclusions()) {
                ((ModuleDependency) dependency).exclude(excludeRule(exclusion));
            }
        }
        if (dependency instanceof ExternalDependency && d.getVersion() != null) {
            String version = d.getVersion();
            String prefer = d.getAttributes().get(RichVersion.PREFER);
            String reject = d.getAttributes().get(RichVersion.REJECT);
            boolean strictly = "true".equals(d.getAttributes().get(RichVersion.STRICTLY));
            if (strictly || prefer != null || reject != null) {
                ((ExternalDependency) dependency).version(v -> {
                    if (strictly) {
                        v.strictly(version);
                    }
                    if (prefer != null) {
                        v.prefer(prefer);
                    }
                    if (reject != null) {
                        v.reject(reject.split(";"));
                    }
                });
            }
        }
        return requestCapabilities(dependency, d);
    }

    private static org.gradle.api.artifacts.Dependency requestCapabilities(org.gradle.api.artifacts.Dependency dependency, Dependency d) {
        List<String> capabilities = capabilities(d.getAttributes());
        if (!capabilities.isEmpty() && dependency instanceof ModuleDependency) {
            ((ModuleDependency) dependency).capabilities(handler -> {
                for (String capability : capabilities) {
                    if (capability.indexOf(':') < 0) {
                        handler.requireFeature(capability);
                    } else {
                        handler.requireCapability(capability(capability));
                    }
                }
            });
        }
        return dependency;
    }

    /**
     * Gradle doesn't accept the notation of a capability without a group, which those of a project without one are.
     */
    private static Capability capability(String notation) {
        String[] parts = notation.split(":", 3);
        return new DefaultImmutableCapability(parts[0], parts[1], parts.length > 2 ? parts[2] : null);
    }

    private static List<String> capabilities(Map<String, String> attributes) {
        String capabilities = attributes.get(Capabilities.KEY);
        return capabilities == null ? Collections.emptyList() : Arrays.asList(capabilities.split(";"));
    }

    private static Map<String, String> excludeRule(GroupArtifact exclusion) {
        Map<String, String> rule = new HashMap<>();
        if (!"*".equals(exclusion.getGroupId())) {
            rule.put("group", exclusion.getGroupId());
        }
        if (!"*".equals(exclusion.getArtifactId())) {
            rule.put("module", exclusion.getArtifactId());
        }
        return rule;
    }

    /**
     * What Gradle says is wrong, where the message that the marker has only says that something is.
     */
    private static @org.jspecify.annotations.Nullable String causeOfFailure(Configuration resolved, GradleDependencyConfiguration marker) {
        try {
            resolved.getResolvedConfiguration().rethrowFailure();
        } catch (RuntimeException e) {
            Throwable cause = e;
            while (cause.getCause() != null && cause.getCause() != cause) {
                cause = cause.getCause();
            }
            return cause.getMessage();
        }
        return marker.getExceptionMessage();
    }

    /**
     * The causes of each failure to resolve, which the markers reduce to a message.
     */
    private static void printFailures(Iterable<Configuration> configurations) {
        for (Configuration c : configurations) {
            if (!c.isCanBeResolved() || c.getName().endsWith("Inheritor")) {
                continue;
            }
            for (org.gradle.api.artifacts.result.DependencyResult d : c.getIncoming().getResolutionResult().getAllDependencies()) {
                if (d instanceof org.gradle.api.artifacts.result.UnresolvedDependencyResult) {
                    System.err.println(c.getName() + ": " + d.getRequested());
                    for (Throwable x = ((org.gradle.api.artifacts.result.UnresolvedDependencyResult) d).getFailure(); x != null; x = x.getCause()) {
                        System.err.println("    " + x.getClass().getName() + ": " + x.getMessage());
                    }
                }
            }
        }
    }

    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                delete(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
