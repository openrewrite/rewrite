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
package org.openrewrite.gradle.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.trait.GradleDependency;
import org.openrewrite.gradle.trait.GradleMultiDependency;
import org.openrewrite.gradle.trait.JvmTestSuite;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.maven.tree.Dependency;

import java.util.*;
import java.util.function.UnaryOperator;

import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;

/**
 * Which configurations a build script declares each dependency in. A recipe that moves or removes declarations
 * compares the script before and after its edit, to update what the configurations of the project's marker request.
 */
public final class DependencyDeclarations {
    private static final String PROJECT_DEPENDENCY = "org.gradle.api.artifacts.ProjectDependency";
    private static final List<String> SUITE_CONFIGURATIONS = Arrays.asList("annotationProcessor", "compileOnly",
            "implementation", "runtimeOnly");

    private DependencyDeclarations() {
    }

    /**
     * The marker of a project after an edit of its build script. Each configuration whose declarations of a
     * dependency changed, and each that extends one, requests the dependency only if it, or a configuration it
     * extends, still declares it.
     */
    public static GradleProject update(GradleProject project, JavaSourceFile before, JavaSourceFile after, ExecutionContext ctx) {
        return update(project, of(before), of(after), ctx);
    }

    static GradleProject update(GradleProject project, Map<String, Set<String>> was, Map<String, Set<String>> is, ExecutionContext ctx) {
        Set<String> keys = new LinkedHashSet<>(was.keySet());
        keys.addAll(is.keySet());
        Map<String, Set<String>> affected = new HashMap<>();
        for (String key : keys) {
            Set<String> then = was.getOrDefault(key, emptySet());
            Set<String> now = is.getOrDefault(key, emptySet());
            Set<String> changed = new HashSet<>(then);
            changed.addAll(now);
            Set<String> unchanged = new HashSet<>(then);
            unchanged.retainAll(now);
            changed.removeAll(unchanged);
            Set<String> names = new HashSet<>();
            for (String name : changed) {
                GradleDependencyConfiguration conf = project.getConfiguration(name);
                if (conf != null) {
                    names.add(name);
                    for (GradleDependencyConfiguration extending : project.configurationsExtendingFrom(conf, true)) {
                        names.add(extending.getName());
                    }
                }
            }
            if (!names.isEmpty()) {
                affected.put(key, names);
            }
        }
        if (affected.isEmpty()) {
            return project;
        }
        return project.mapConfigurations(conf -> {
            List<Dependency> requested = conf.getRequested();
            for (Map.Entry<String, Set<String>> entry : affected.entrySet()) {
                String key = entry.getKey();
                if (!entry.getValue().contains(conf.getName())) {
                    continue;
                }
                boolean present = requests(conf, key);
                boolean declared = declares(conf, key, is.getOrDefault(key, emptySet()), entry.getValue());
                if (present && !declared) {
                    requested = removed(requested, key);
                } else if (!present && declared) {
                    Dependency declaration = declaration(project, key);
                    if (declaration != null) {
                        requested = new ArrayList<>(requested);
                        requested.add(declaration.withScope(conf.getName()));
                    }
                }
            }
            return requested == conf.getRequested() ? conf :
                    conf.withRequested(requested).markForReResolution(project.getMavenRepositories(), ctx);
        }, ctx);
    }

    /**
     * The marker of a project after an edit that renames dependencies in some of its configurations. One that extends
     * both a renamed declaration and one that wasn't requests the old and the new dependency.
     */
    static GradleProject rename(GradleProject project, Map<String, Set<String>> was, Map<String, Set<String>> is,
                                UnaryOperator<Dependency> rename, ExecutionContext ctx) {
        Map<String, Set<String>> affected = new HashMap<>();
        was.forEach((key, then) -> {
            for (String name : then) {
                GradleDependencyConfiguration conf = is.getOrDefault(key, emptySet()).contains(name) ? null : project.getConfiguration(name);
                if (conf != null) {
                    Set<String> names = affected.computeIfAbsent(key, k -> new HashSet<>());
                    names.add(name);
                    for (GradleDependencyConfiguration extending : project.configurationsExtendingFrom(conf, true)) {
                        names.add(extending.getName());
                    }
                }
            }
        });
        return affected.isEmpty() ? project : project.mapConfigurations(conf -> {
            List<Dependency> requested = new ArrayList<>();
            for (Dependency d : conf.getRequested()) {
                String key = key(d);
                Set<String> names = affected.getOrDefault(key, emptySet());
                if (!names.contains(conf.getName())) {
                    requested.add(d);
                    continue;
                }
                if (declares(conf, key, is.getOrDefault(key, emptySet()), names)) {
                    requested.add(d);
                }
                requested.add(rename.apply(d));
            }
            return requested.equals(conf.getRequested()) ? conf :
                    conf.withRequested(requested).markForReResolution(project.getMavenRepositories(), ctx);
        }, ctx);
    }

    /**
     * Whether the configuration, or one it extends, declares the dependency. One the edit left alone declares what
     * it requests, since whatever declares that is unchanged too.
     */
    private static boolean declares(GradleDependencyConfiguration conf, String key, Set<String> declaring, Set<String> affected) {
        List<GradleDependencyConfiguration> lineage = new ArrayList<>();
        lineage.add(conf);
        lineage.addAll(conf.allExtendsFrom());
        for (GradleDependencyConfiguration c : lineage) {
            if (declaring.contains(c.getName()) || !affected.contains(c.getName()) && requests(c, key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean requests(GradleDependencyConfiguration conf, String key) {
        for (Dependency d : conf.getRequested()) {
            if (key.equals(key(d))) {
                return true;
            }
        }
        return false;
    }

    private static List<Dependency> removed(List<Dependency> requested, String key) {
        List<Dependency> kept = new ArrayList<>(requested.size());
        for (Dependency d : requested) {
            if (!key.equals(key(d))) {
                kept.add(d);
            }
        }
        return kept;
    }

    /**
     * What some configuration of the project requests for the dependency, to request it elsewhere too.
     */
    private static @Nullable Dependency declaration(GradleProject project, String key) {
        for (GradleDependencyConfiguration conf : project.getConfigurations()) {
            for (Dependency d : conf.getRequested()) {
                if (key.equals(key(d))) {
                    return d;
                }
            }
        }
        return null;
    }

    /**
     * A project dependency's path, or else the group and artifact of the dependency.
     */
    private static String key(Dependency dependency) {
        String path = dependency.getAttributes().get(PROJECT_DEPENDENCY);
        return path != null ? path : dependency.getGroupId() + ":" + dependency.getArtifactId();
    }

    /**
     * By dependency, the configurations of its own project the build script declares it in. Declarations for
     * the build script's classpath, or for other projects, are left out.
     */
    static Map<String, Set<String>> of(JavaSourceFile buildScript) {
        Map<String, Map<String, Set<String>>> byBlock = byBlock(buildScript);
        Map<String, Set<String>> own = new HashMap<>(byBlock.getOrDefault(null, emptyMap()));
        byBlock.getOrDefault("allprojects", emptyMap()).forEach((dependency, configurations) ->
                own.merge(dependency, configurations, (a, b) -> {
                    Set<String> both = new HashSet<>(a);
                    both.addAll(b);
                    return both;
                }));
        return own;
    }

    /**
     * What {@link #of} gives, for each {@link #block} of the script.
     */
    static Map<String, Map<String, Set<String>>> byBlock(JavaSourceFile buildScript) {
        Map<String, Map<String, Set<String>>> byBlock = new HashMap<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                J.MethodInvocation m = super.visitMethodInvocation(method, p);
                Cursor cursor = getCursor();
                if (!GradleDependency.isDependencyDeclaration(cursor) || within(cursor, "buildscript")) {
                    return m;
                }
                String configuration = configuration(cursor, m.getSimpleName());
                String path = projectPath(m);
                if (path != null) {
                    add(path, configuration);
                } else {
                    GradleMultiDependency.matcher().get(cursor).ifPresent(multi -> multi.forEach(d ->
                            add(d.getGroupId() + ":" + d.getArtifactId(), configuration)));
                }
                return m;
            }

            private void add(String dependency, String configuration) {
                byBlock.computeIfAbsent(block(getCursor()), k -> new HashMap<>())
                        .computeIfAbsent(dependency, k -> new HashSet<>()).add(configuration);
            }
        }.visit(buildScript, 0);
        return byBlock;
    }

    /**
     * The nearest enclosing block that configures other projects: {@code subprojects}, {@code allprojects}, or the
     * path of the project a {@code project(":path")} block is for.
     */
    static @Nullable String block(Cursor cursor) {
        for (Cursor c = cursor.getParent(); c != null; c = c.getParent()) {
            if (c.getValue() instanceof J.MethodInvocation) {
                J.MethodInvocation m = c.getValue();
                if ("subprojects".equals(m.getSimpleName()) || "allprojects".equals(m.getSimpleName())) {
                    return m.getSimpleName();
                }
                if ("project".equals(m.getSimpleName()) && m.getArguments().size() > 1 &&
                    m.getArguments().get(0) instanceof J.Literal &&
                    ((J.Literal) m.getArguments().get(0)).getValue() instanceof String) {
                    return (String) ((J.Literal) m.getArguments().get(0)).getValue();
                }
            }
        }
        return null;
    }

    /**
     * The configuration that a dependency declared by the call at the cursor, named {@code method}, adds to. In a JVM
     * test suite's {@code dependencies} block, {@code implementation} adds to the suite's own, such as
     * {@code testImplementation}.
     */
    public static String configuration(Cursor cursor, String method) {
        if (!SUITE_CONFIGURATIONS.contains(method) || !within(cursor, "suites")) {
            return method;
        }
        for (Cursor c = cursor.getParent(); c != null; c = c.getParent()) {
            Object value = c.getValue();
            if (value instanceof J.MethodInvocation && "dependencies".equals(((J.MethodInvocation) value).getSimpleName())) {
                continue;
            }
            if (value instanceof J.MethodInvocation || value instanceof J.VariableDeclarations) {
                Optional<JvmTestSuite> suite = new JvmTestSuite.Matcher().get(c);
                if (suite.isPresent()) {
                    String name = suite.get().getName();
                    return name + Character.toUpperCase(method.charAt(0)) + method.substring(1);
                }
            }
        }
        return method;
    }

    private static @Nullable String projectPath(J.MethodInvocation m) {
        if (m.getArguments().isEmpty() || !(m.getArguments().get(0) instanceof J.MethodInvocation)) {
            return null;
        }
        J.MethodInvocation project = (J.MethodInvocation) m.getArguments().get(0);
        if (!"project".equals(project.getSimpleName()) || project.getArguments().isEmpty()) {
            return null;
        }
        Expression path = project.getArguments().get(0);
        return path instanceof J.Literal && ((J.Literal) path).getValue() instanceof String ?
                (String) ((J.Literal) path).getValue() : null;
    }

    static boolean within(Cursor cursor, String block) {
        for (Cursor c = cursor.getParent(); c != null; c = c.getParent()) {
            if (c.getValue() instanceof J.MethodInvocation && block.equals(((J.MethodInvocation) c.getValue()).getSimpleName())) {
                return true;
            }
        }
        return false;
    }
}
