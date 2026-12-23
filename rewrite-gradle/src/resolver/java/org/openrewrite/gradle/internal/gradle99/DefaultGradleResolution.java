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

import org.gradle.api.Named;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ExternalDependency;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.attributes.AttributeContainer;
import org.gradle.api.attributes.Bundling;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.DocsType;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
import org.gradle.api.attributes.java.TargetJvmEnvironment;
import org.gradle.api.internal.project.ProjectInternal;
import org.gradle.api.internal.project.ProjectStateInternal;
import org.gradle.api.plugins.JvmEcosystemPlugin;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.gradle.attributes.RichVersion;
import org.openrewrite.gradle.internal.GradleResolution;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.GradleProjectBuilder;
import org.openrewrite.gradle.marker.SpringDependencyManagementPlugin;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Rebuilds a build's projects from their markers in a Gradle build of its own, and resolves one project's
 * configurations there with Gradle's resolver. Resolutions run one at a time.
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
    }

    private final Path workDir;
    private final File gradleUserHome;

    public DefaultGradleResolution() {
        try {
            workDir = Files.createTempDirectory("rewrite-gradle-resolution");
            gradleUserHome = Files.createDirectories(workDir.resolve("gradle-user-home")).toFile();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized Map<String, GradleDependencyConfiguration> resolve(GradleProject project, Map<String, GradleProject> build,
                                                                          ExecutionContext ctx) {
        MavenExecutionContextView mctx = MavenExecutionContextView.view(ctx);
        RewriteResourceConnectorFactory.use(new MavenRepositoryRequests(HttpSenderExecutionContextView.view(ctx).getHttpSender(),
                mctx, mctx.getSettings()));
        Path buildDir = null;
        try {
            buildDir = Files.createTempDirectory(workDir, "build");
            Map<String, GradleProject> markers = new TreeMap<>(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));
            markers.putAll(build);
            markers.put(project.getPath(), project);
            for (GradleDependencyConfiguration c : project.getConfigurations()) {
                for (Dependency d : c.getRequested()) {
                    String path = d.getAttributes().get(PROJECT_DEPENDENCY);
                    if (path != null && !markers.containsKey(path)) {
                        markers.put(path, standIn(path, d));
                    }
                }
            }
            GradleProject root = markers.get(":");
            try (ResolutionBuild resolution = new ResolutionBuild(root == null ? "root" : root.getName(), buildDir.toFile(), gradleUserHome)) {
                Map<String, Project> projects = new HashMap<>();
                projects.put(":", resolution.getRootProject());
                for (GradleProject marker : markers.values()) {
                    projectAt(marker.getPath(), resolution, projects, buildDir);
                }
                for (GradleProject marker : markers.values()) {
                    configure(projects.get(marker.getPath()), marker, marker == project, projects);
                }
                // There is nothing left to configure, so resolving a project dependency must not run Gradle's evaluation of
                // the project, which applies default plugins by id
                for (Project p : projects.values()) {
                    ProjectStateInternal state = ((ProjectInternal) p).getState();
                    if (state.isUnconfigured()) {
                        state.toBeforeEvaluate();
                        state.toEvaluate();
                        state.toAfterEvaluate();
                        state.configured();
                    }
                }
                Project resolving = projects.get(project.getPath());
                Map<String, GradleDependencyConfiguration> resolved = GradleProjectBuilder.dependencyConfigurations(resolving.getConfigurations());
                if (Boolean.getBoolean("rewrite.gradle.resolution.debug")) {
                    printFailures(resolving);
                }
                return resolved;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            RewriteResourceConnectorFactory.use(null);
            if (buildDir != null) {
                delete(buildDir.toFile());
            }
        }
    }

    /**
     * A project of the build whose marker the caller doesn't have. It offers a Java library's variants without
     * dependencies, so that the project still appears in the graph, but without what it brings in.
     */
    private static GradleProject standIn(String path, Dependency dependency) {
        Map<String, GradleDependencyConfiguration> configurations = new LinkedHashMap<>();
        for (String usage : new String[]{Usage.JAVA_API, Usage.JAVA_RUNTIME}) {
            Map<String, String> attributes = new LinkedHashMap<>();
            attributes.put(Usage.USAGE_ATTRIBUTE.getName(), usage);
            attributes.put(Category.CATEGORY_ATTRIBUTE.getName(), Category.LIBRARY);
            attributes.put(Bundling.BUNDLING_ATTRIBUTE.getName(), Bundling.EXTERNAL);
            attributes.put(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE.getName(), LibraryElements.JAR);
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
     * Gives a project the repositories and configurations of its marker. The project being resolved gets its resolvable
     * configurations; the others get the configurations other projects consume.
     */
    private static void configure(Project p, GradleProject marker, boolean resolving, Map<String, Project> projects) {
        // The JVM ecosystem's attribute rules, such as which Java versions a consumer accepts
        p.getPluginManager().apply(JvmEcosystemPlugin.class);
        if (marker.getGroup() != null) {
            p.setGroup(marker.getGroup());
        }
        if (marker.getVersion() != null) {
            p.setVersion(marker.getVersion());
        }
        for (MavenRepository r : marker.getMavenRepositories()) {
            p.getRepositories().maven(m -> {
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
        for (GradleDependencyConfiguration c : marker.getConfigurations()) {
            boolean resolvable = resolving && c.isCanBeResolved();
            boolean consumable = !resolving && c.isCanBeConsumed() && !c.isCanBeResolved();
            if (!resolvable && !consumable) {
                continue;
            }
            Configuration conf = p.getConfigurations().create(c.getName());
            conf.setCanBeResolved(resolvable);
            conf.setCanBeConsumed(consumable);
            conf.setTransitive(c.isTransitive());
            attributes(p, conf.getAttributes(), c.getAttributes());
            for (GroupArtifact exclusion : c.getAllExclusions()) {
                conf.exclude(excludeRule(exclusion));
            }
            for (Dependency d : c.getRequested()) {
                try {
                    org.gradle.api.artifacts.Dependency dependency = dependency(p, d, projects);
                    if (dependency != null) {
                        conf.getDependencies().add(dependency);
                    }
                } catch (RuntimeException e) {
                    // Gradle rejects some declarations a recipe can write, such as a platform with a classifier. As in a
                    // build, the rest of the configuration still resolves.
                }
            }
            if (resolvable) {
                for (GradleDependencyConstraint k : c.getAllConstraints()) {
                    conf.getDependencyConstraints().add(p.getDependencies().getConstraints().create(k.getGroupId() + ":" + k.getArtifactId(), dc -> dc.version(v -> {
                        if (k.getStrictVersion() != null) {
                            v.strictly(k.getStrictVersion());
                        } else if (k.getRequiredVersion() != null) {
                            v.require(k.getRequiredVersion());
                        }
                        if (k.getPreferredVersion() != null) {
                            v.prefer(k.getPreferredVersion());
                        }
                        if (!k.getRejectedVersions().isEmpty()) {
                            v.reject(k.getRejectedVersions().toArray(new String[0]));
                        }
                    })));
                }
                if (marker.getSpringDependencyManagementPlugin() != null) {
                    springDependencyManagement(conf, c, marker.getSpringDependencyManagementPlugin(), projects);
                }
            }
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
        for (Dependency d : c.getRequested()) {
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
            if (k.getStrictVersion() != null) {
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
            if (named != null) {
                container.attribute((Attribute) Attribute.of(name, named), p.getObjects().named(named, attribute.getValue()));
            } else if ("org.gradle.jvm.version".equals(name)) {
                container.attribute(Attribute.of(name, Integer.class), Integer.valueOf(attribute.getValue()));
            } else {
                container.attribute(Attribute.of(name, String.class), attribute.getValue());
            }
        }
    }

    private static org.gradle.api.artifacts.@org.jspecify.annotations.Nullable Dependency dependency(Project p, Dependency d, Map<String, Project> projects) {
        String projectPath = d.getAttributes().get(PROJECT_DEPENDENCY);
        if (projectPath != null) {
            Project target = projects.get(projectPath);
            return target == null ? null : p.getDependencies().create(target);
        }
        String notation = d.getGroupId() + ":" + d.getArtifactId() + (d.getVersion() == null ? "" : ":" + d.getVersion()) +
                          (d.getClassifier() == null ? "" : (d.getVersion() == null ? "::" : ":") + d.getClassifier());
        String category = d.getAttributes().get(Category.CATEGORY_ATTRIBUTE.getName());
        org.gradle.api.artifacts.Dependency dependency = Category.REGULAR_PLATFORM.equals(category) ? p.getDependencies().platform(notation) :
                Category.ENFORCED_PLATFORM.equals(category) ? p.getDependencies().enforcedPlatform(notation) :
                        p.getDependencies().create(notation);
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
        return dependency;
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
     * The causes of each failure to resolve, which the markers reduce to a message.
     */
    private static void printFailures(Project project) {
        for (Configuration c : project.getConfigurations()) {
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
