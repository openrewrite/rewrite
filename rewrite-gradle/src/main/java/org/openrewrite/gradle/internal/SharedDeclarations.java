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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * The dependencies each Gradle file of a repository declares, before and after a recipe's edit. A project's marker
 * follows an edit of a script it applies, or of a block like {@code subprojects} in another project's build file.
 */
public class SharedDeclarations {
    private final Map<Path, Project> projects = new LinkedHashMap<>();
    private final List<Declarations> declarations = new ArrayList<>();
    private final List<AppliedScript> appliedScripts = new ArrayList<>();

    @Value
    private static class Project {
        String path;
        Path directory;
    }

    @Value
    private static class Declarations {
        Path file;

        /**
         * {@code subprojects}, {@code allprojects} or a project's path. Null outside such a block.
         */
        @Nullable
        String block;

        Map<String, Set<String>> before;
        Map<String, Set<String>> after;
    }

    @Value
    private static class AppliedScript {
        Path file;

        @Nullable
        String block;

        String script;

        /**
         * Whether {@code script} is the whole location, rather than what follows a variable like {@code $rootDir}.
         */
        boolean wholeLocation;
    }

    /**
     * Records a file while scanning.
     *
     * @param after the file as the recipe will edit it.
     */
    public synchronized void record(JavaSourceFile before, JavaSourceFile after) {
        Path file = before.getSourcePath();
        // A script that is applied has a marker of no project
        before.getMarkers().findFirst(GradleProject.class)
                .filter(project -> !StringUtils.isBlank(project.getPath()))
                .ifPresent(project -> projects.put(file, new Project(project.getPath(), directory(file))));
        Map<String, Map<String, Set<String>>> was = DependencyDeclarations.byBlock(before);
        Map<String, Map<String, Set<String>>> is = after == before ? was : DependencyDeclarations.byBlock(after);
        Set<String> blocks = new LinkedHashSet<>(was.keySet());
        blocks.addAll(is.keySet());
        for (String block : blocks) {
            declarations.add(new Declarations(file, block, was.getOrDefault(block, Collections.emptyMap()),
                    is.getOrDefault(block, Collections.emptyMap())));
        }
        recordAppliedScripts(before);
    }

    /**
     * The marker of a project after the recipe's edits of its build file, and of whatever else declares its dependencies.
     */
    public GradleProject update(GradleProject project, JavaSourceFile before, JavaSourceFile after, ExecutionContext ctx) {
        return DependencyDeclarations.update(project, declared(before, before.getSourcePath(), Declarations::getBefore),
                declared(after, before.getSourcePath(), Declarations::getAfter), ctx);
    }

    /**
     * Like {@link #update}, for an edit that renames dependencies in some configurations.
     */
    public GradleProject rename(GradleProject project, JavaSourceFile before, JavaSourceFile after,
                                UnaryOperator<Dependency> rename, ExecutionContext ctx) {
        return DependencyDeclarations.rename(project, declared(before, before.getSourcePath(), Declarations::getBefore),
                declared(after, before.getSourcePath(), Declarations::getAfter), rename, ctx);
    }

    private Map<String, Set<String>> declared(JavaSourceFile buildFile, Path path,
                                              Function<Declarations, Map<String, Set<String>>> declarations) {
        Map<String, Set<String>> declared = new HashMap<>();
        addAll(declared, DependencyDeclarations.of(buildFile));
        for (Declarations shared : elsewhere(path)) {
            addAll(declared, declarations.apply(shared));
        }
        return declared;
    }

    /**
     * By dependency, the configurations that other files declare it in for the project of a build file, before the edit.
     */
    public Map<GroupArtifact, Set<String>> declaredElsewhere(Path buildFile) {
        Map<GroupArtifact, Set<String>> declared = new HashMap<>();
        for (Declarations shared : elsewhere(buildFile)) {
            shared.getBefore().forEach((dependency, configurations) -> {
                int colon = dependency.indexOf(':');
                // A project dependency's path starts with the colon
                if (colon > 0) {
                    declared.computeIfAbsent(new GroupArtifact(dependency.substring(0, colon), dependency.substring(colon + 1)),
                            k -> new HashSet<>()).addAll(configurations);
                }
            });
        }
        return declared;
    }

    /**
     * The build files of the projects that a block of a file configures.
     */
    public List<Path> configuredBy(Path file, String block) {
        List<Path> buildFiles = new ArrayList<>();
        projects.forEach((buildFile, target) -> {
            if (runsFor(file, block, target, new HashSet<>())) {
                buildFiles.add(buildFile);
            }
        });
        return buildFiles;
    }

    private List<Declarations> elsewhere(Path buildFile) {
        Project target = projects.get(buildFile);
        List<Declarations> elsewhere = new ArrayList<>();
        for (Declarations shared : target == null ? Collections.<Declarations>emptyList() : declarations) {
            if (!shared.getFile().equals(buildFile) && runsFor(shared.getFile(), shared.getBlock(), target, new HashSet<>())) {
                elsewhere.add(shared);
            }
        }
        return elsewhere;
    }

    /**
     * Whether the code in a block of a file configures the project.
     */
    private boolean runsFor(Path file, @Nullable String block, Project target, Set<Path> visiting) {
        Project declaring = projects.get(file);
        if (declaring != null) {
            return configures(declaring, block, target);
        }
        if (!visiting.add(file)) {
            return false;
        }
        for (AppliedScript applied : appliedScripts) {
            for (Project applying : block == null ? Collections.singletonList(target) : projects.values()) {
                if (configures(applying, block, target) && isLocation(applied, file, applying) &&
                    runsFor(applied.getFile(), applied.getBlock(), applying, visiting)) {
                    visiting.remove(file);
                    return true;
                }
            }
        }
        visiting.remove(file);
        return false;
    }

    private boolean configures(Project declaring, @Nullable String block, Project target) {
        if (block == null) {
            return declaring.equals(target);
        }
        if (!Objects.equals(buildDirectory(declaring), buildDirectory(target))) {
            return false;
        }
        String within = ":".equals(declaring.getPath()) ? ":" : declaring.getPath() + ":";
        if ("allprojects".equals(block) || "subprojects".equals(block)) {
            boolean same = declaring.equals(target);
            return same ? "allprojects".equals(block) : target.getPath().startsWith(within);
        }
        return target.getPath().equals(block.startsWith(":") ? block : within + block);
    }

    /**
     * The directory of the root project, since a repository can hold several builds that use the same project paths.
     */
    private @Nullable Path buildDirectory(Project project) {
        Path nearest = null;
        Path only = null;
        int roots = 0;
        for (Project root : projects.values()) {
            if (":".equals(root.getPath())) {
                roots++;
                only = root.getDirectory();
                if (contains(root.getDirectory(), project.getDirectory()) &&
                    (nearest == null || contains(nearest, root.getDirectory()))) {
                    nearest = root.getDirectory();
                }
            }
        }
        return roots == 1 ? only : nearest;
    }

    private static boolean contains(Path directory, Path path) {
        return directory.toString().isEmpty() || path.startsWith(directory);
    }

    private static boolean isLocation(AppliedScript applied, Path script, Project applying) {
        if (applied.isWholeLocation()) {
            return script.equals(directory(applied.getFile()).resolve(applied.getScript()).normalize()) ||
                   script.equals(applying.getDirectory().resolve(applied.getScript()).normalize());
        }
        return script.endsWith(applied.getScript());
    }

    private static Path directory(Path file) {
        Path parent = file.getParent();
        return parent == null ? Paths.get("") : parent;
    }

    private static void addAll(Map<String, Set<String>> to, Map<String, Set<String>> from) {
        from.forEach((dependency, configurations) ->
                to.computeIfAbsent(dependency, k -> new HashSet<>()).addAll(configurations));
    }

    private void recordAppliedScripts(JavaSourceFile sourceFile) {
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                J.MethodInvocation m = super.visitMethodInvocation(method, p);
                if ("apply".equals(m.getSimpleName())) {
                    for (Expression argument : m.getArguments()) {
                        if (argument instanceof G.MapEntry && J.Literal.isLiteralValue(((G.MapEntry) argument).getKey(), "from")) {
                            recordLocation(((G.MapEntry) argument).getValue());
                        } else if (argument instanceof J.Assignment && ((J.Assignment) argument).getVariable() instanceof J.Identifier &&
                                   "from".equals(((J.Identifier) ((J.Assignment) argument).getVariable()).getSimpleName())) {
                            recordLocation(((J.Assignment) argument).getAssignment());
                        }
                    }
                } else if ("from".equals(m.getSimpleName()) && DependencyDeclarations.within(getCursor(), "apply")) {
                    recordLocation(m.getArguments().get(0));
                }
                return m;
            }

            private void recordLocation(Expression location) {
                String last = new JavaIsoVisitor<String[]>() {
                    @Override
                    public J.Literal visitLiteral(J.Literal literal, String[] found) {
                        if (literal.getValue() instanceof String) {
                            found[0] = (String) literal.getValue();
                        }
                        return literal;
                    }
                }.reduce(location, new String[1])[0];
                if (last == null) {
                    return;
                }
                boolean whole = location instanceof J.Literal;
                String script = whole ? last : last.replaceFirst("^(\\.{0,2}/)+", "");
                if (!script.isEmpty() && !script.contains(":")) {
                    appliedScripts.add(new AppliedScript(sourceFile.getSourcePath(),
                            DependencyDeclarations.block(getCursor()), script, whole));
                }
            }
        }.visit(sourceFile, 0);
    }
}
