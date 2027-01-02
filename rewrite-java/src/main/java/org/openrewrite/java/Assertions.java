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
package org.openrewrite.java;

import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.ParseExceptionResult;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.java.internal.HashMapJavaTypeCache;
import org.openrewrite.java.internal.JdkClassSharingTypeFactory;
import org.openrewrite.java.marker.JavaProject;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.marker.JavaVersion;
import org.openrewrite.java.search.FindMissingTypes;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.test.SourceSpec;
import org.openrewrite.test.SourceSpecs;
import org.openrewrite.test.TypeValidation;
import org.openrewrite.test.UncheckedConsumer;

import javax.annotation.CheckReturnValue;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.test.SourceSpecs.dir;

@SuppressWarnings("unused")
@CheckReturnValue
public class Assertions {
    static {
        HashMapJavaTypeCache.useForParsers();
        JdkClassSharingTypeFactory.useForParsers();
    }

    private static final Map<Integer, JavaVersion> javaVersions = new ConcurrentHashMap<>();
    private static final Map<String, JavaProject> javaProjects = new ConcurrentHashMap<>();
    private static final Map<String, JavaSourceSet> javaSourceSets = new ConcurrentHashMap<>();

    private Assertions() {
    }

    static void customizeExecutionContext(ExecutionContext ctx) {
        if (ctx.getMessage(JavaParser.SKIP_SOURCE_SET_TYPE_GENERATION) == null) {
            ctx.putMessage(JavaParser.SKIP_SOURCE_SET_TYPE_GENERATION, true);
        }
        if (ctx.getMessage(JavaParser.SHARE_CLASSPATH_JAR_INDEX) == null) {
            ctx.putMessage(JavaParser.SHARE_CLASSPATH_JAR_INDEX, true);
        }
    }

    public static SourceFile validateTypes(SourceFile source, TypeValidation typeValidation) {
        if (source instanceof JavaSourceFile) {
            assertValidTypes(typeValidation, (JavaSourceFile) source);
            if (typeValidation.erroneous()) {
                List<J.Erroneous> allErroneous = new JavaIsoVisitor<List<J.Erroneous>>() {
                    @Override
                    public J.Erroneous visitErroneous(J.Erroneous erroneous, List<J.Erroneous> list) {
                        J.Erroneous err = super.visitErroneous(erroneous, list);
                        list.add(err);
                        return err;
                    }
                }.reduce(source, new ArrayList<>());
                if (!allErroneous.isEmpty()) {
                    throw new IllegalStateException("LST contains erroneous nodes\n" + allErroneous.stream()
                            .map(J.Erroneous::getText)
                            .collect(joining("\n\n")));
                }
            }
            if (typeValidation.unknown()) {
                List<J.Unknown> allUnknown = new JavaIsoVisitor<List<J.Unknown>>() {
                    @Override
                    public J.Unknown visitUnknown(J.Unknown unknown, List<J.Unknown> list) {
                        J.Unknown u = super.visitUnknown(unknown, list);
                        list.add(u);
                        return u;
                    }
                }.reduce(source, new ArrayList<>());
                if (!allUnknown.isEmpty()) {
                    throw new IllegalStateException("LST contains unknown elements\n" + allUnknown.stream()
                            .map(unknown -> unknown.getSource().getMarkers()
                                    .findFirst(ParseExceptionResult.class)
                                    .map(per -> per.getMessage() + "\n")
                                    .orElse("") + unknown.getSource().getText())
                            .collect(joining("\n\n")));
                }
            }
        }
        return source;
    }

    private static void assertValidTypes(TypeValidation typeValidation, J sf) {
        if (typeValidation.identifiers() || typeValidation.methodInvocations() || typeValidation.methodDeclarations() || typeValidation.classDeclarations() ||
            typeValidation.constructorInvocations()) {
            List<FindMissingTypes.MissingTypeResult> missingTypeResults = FindMissingTypes.findMissingTypes(sf, true);
            missingTypeResults = missingTypeResults.stream()
                    .filter(missingType -> {
                        if (missingType.getJ() instanceof J.Identifier || missingType.getJ() instanceof J.FieldAccess) {
                            return typeValidation.identifiers();
                        } else if (missingType.getJ() instanceof J.ClassDeclaration) {
                            return typeValidation.classDeclarations();
                        } else if (missingType.getJ() instanceof J.MethodInvocation || missingType.getJ() instanceof J.MemberReference) {
                            return typeValidation.methodInvocations();
                        } else if (missingType.getJ() instanceof J.NewClass) {
                            return typeValidation.constructorInvocations();
                        } else if (missingType.getJ() instanceof J.MethodDeclaration) {
                            return typeValidation.methodDeclarations();
                        } else if (missingType.getJ() instanceof J.VariableDeclarations.NamedVariable) {
                            return typeValidation.variableDeclarations();
                        } else {
                            return true;
                        }
                    })
                    .filter(missingType -> !typeValidation.allowMissingType().apply(missingType))
                    .collect(toList());
            if (!missingTypeResults.isEmpty()) {
                String missingTypes = missingTypeResults.stream()
                        .map(v -> v.getPath() + "\n" + v.getPrintedTree())
                        .collect(joining("\n\n"));
                throw new IllegalStateException(
                        "LST contains missing or invalid type information\n" + missingTypes +
                        "\nhttps://docs.openrewrite.org/reference/faq#im-seeing-lst-contains-missing-or-invalid-type-information-in-my-recipe-unit-tests-how-to-resolve");
            }
        }
    }

    public static SourceSpecs java(@Language("java") @Nullable String before) {
        return java(before, s -> {
        });
    }

    private static final Parser.Builder javaParser = JavaParser.fromJavaVersion()
            .classpath(JavaParser.runtimeClasspath())
            .logCompilationWarningsAndErrors(true);

    public static SourceSpecs java(@Language("java") @Nullable String before, Consumer<SourceSpec<J.CompilationUnit>> spec) {
        SourceSpec<J.CompilationUnit> java = new SourceSpec<>(
                J.CompilationUnit.class, null, javaParser, before,
                Assertions::validateTypes,
                Assertions::customizeExecutionContext
        );
        acceptSpec(spec, java);
        return java;
    }

    public static SourceSpecs java(@Language("java") @Nullable String before, @Language("java") @Nullable String after) {
        return java(before, after, s -> {
        });
    }

    public static SourceSpecs java(@Language("java") @Nullable String before, @Language("java") @Nullable String after,
                                   Consumer<SourceSpec<J.CompilationUnit>> spec) {
        SourceSpec<J.CompilationUnit> java = new SourceSpec<>(J.CompilationUnit.class, null, javaParser, before,
                Assertions::validateTypes,
                Assertions::customizeExecutionContext).after(s -> after);
        acceptSpec(spec, java);
        return java;
    }

    private static void acceptSpec(Consumer<SourceSpec<J.CompilationUnit>> spec, SourceSpec<J.CompilationUnit> java) {
        Consumer<J.CompilationUnit> userSuppliedAfterRecipe = java.getAfterRecipe();
        java.afterRecipe(userSuppliedAfterRecipe::accept);
        spec.accept(java);
    }

    public static SourceSpecs mavenProject(String project, Consumer<SourceSpec<SourceFile>> spec, SourceSpecs... sources) {
        return dir(project, spec, sources);
    }

    public static SourceSpecs mavenProject(String project, SourceSpecs... sources) {
        return mavenProject(project, spec -> spec.markers(javaProject(project)), sources);
    }

    /**
     * Delegates to {@link #mavenProject(String, Consumer, SourceSpecs...)} for Gradle projects.
     */
    public static SourceSpecs gradleProject(String project, Consumer<SourceSpec<SourceFile>> spec, SourceSpecs... sources) {
        return mavenProject(project, spec, sources);
    }

    /**
     * Delegates to {@link #mavenProject(String, SourceSpecs...)} for Gradle projects,
     * attaching a {@link JavaProject} marker to all contained source files.
     */
    public static SourceSpecs gradleProject(String project, SourceSpecs... sources) {
        return mavenProject(project, sources);
    }

    public static SourceSpecs srcMainJava(Consumer<SourceSpec<SourceFile>> spec, SourceSpecs... javaSources) {
        return dir("src/main/java", spec, javaSources);
    }

    public static SourceSpecs srcMainJava(SourceSpecs... javaSources) {
        return srcMainJava(spec -> spec.markers(javaSourceSet("main")), javaSources);
    }

    public static SourceSpecs srcMainResources(Consumer<SourceSpec<SourceFile>> spec, SourceSpecs... resources) {
        return dir("src/main/resources", spec, resources);
    }

    public static SourceSpecs srcMainResources(SourceSpecs... resources) {
        return srcMainResources(spec -> spec.markers(javaSourceSet("main")), resources);
    }

    public static SourceSpecs srcTestJava(Consumer<SourceSpec<SourceFile>> spec, SourceSpecs... javaSources) {
        return dir("src/test/java", spec, javaSources);
    }

    public static SourceSpecs srcTestJava(SourceSpecs... javaSources) {
        return srcTestJava(spec -> spec.markers(javaSourceSet("test")), javaSources);
    }

    public static SourceSpecs srcTestResources(Consumer<SourceSpec<SourceFile>> spec, SourceSpecs... resources) {
        return dir("src/test/resources", spec, resources);
    }

    public static SourceSpecs srcTestResources(SourceSpecs... resources) {
        return srcTestResources(spec -> spec.markers(javaSourceSet("test")), resources);
    }

    public static SourceSpecs srcSmokeTestJava(Consumer<SourceSpec<SourceFile>> spec, SourceSpecs... javaSources) {
        return dir("src/smokeTest/java", spec, javaSources);
    }

    public static SourceSpecs srcSmokeTestJava(SourceSpecs... javaSources) {
        return srcSmokeTestJava(spec -> spec.markers(javaSourceSet("smokeTest")), javaSources);
    }

    public static SourceSpec<?> version(SourceSpec<?> sourceSpec, int version) {
        return sourceSpec.markers(javaVersion(version));
    }

    public static SourceSpecs version(SourceSpecs sourceSpec, int version) {
        for (SourceSpec<?> spec : sourceSpec) {
            spec.markers(javaVersion(version));
        }
        return sourceSpec;
    }

    /**
     * Attach a {@link JavaVersion} where the compiling JDK ({@code createdBy}) may differ from the
     * {@code -source}/{@code --release} bytecode level, e.g. JDK 23 producing Java 8 bytecode.
     */
    public static SourceSpec<?> version(SourceSpec<?> sourceSpec, int createdByMajor, int sourceCompatibility, int targetCompatibility) {
        return sourceSpec.markers(javaVersion(createdByMajor, sourceCompatibility, targetCompatibility));
    }

    public static SourceSpecs version(SourceSpecs sourceSpec, int createdByMajor, int sourceCompatibility, int targetCompatibility) {
        for (SourceSpec<?> spec : sourceSpec) {
            spec.markers(javaVersion(createdByMajor, sourceCompatibility, targetCompatibility));
        }
        return sourceSpec;
    }

    public static SourceSpec<?> project(SourceSpec<?> sourceSpec, String projectName) {
        return sourceSpec.markers(javaProject(projectName));
    }

    public static SourceSpec<?> sourceSet(SourceSpec<?> sourceSpec, String sourceSet) {
        sourceSpec.markers(javaSourceSet(sourceSet));
        return sourceSpec;
    }

    public static UncheckedConsumer<List<SourceFile>> addTypesToSourceSet(String sourceSetName, List<String> extendsFrom, List<Path> classpath) {
        return sourceFiles -> {
            JavaSourceSet sourceSet = JavaSourceSet.build(sourceSetName, classpath);

            for (int i = 0; i < sourceFiles.size(); i++) {
                SourceFile sourceFile = sourceFiles.get(i);
                Optional<JavaSourceSet> maybeCurrentSourceSet = sourceFile.getMarkers().findFirst(JavaSourceSet.class);
                if (!maybeCurrentSourceSet.isPresent() || !maybeCurrentSourceSet.get().getName().equals(sourceSetName)) {
                    continue;
                }

                sourceFiles.set(i, sourceFile.withMarkers(sourceFile.getMarkers().computeByType(sourceSet, (original, updated) -> updated)));
            }
        };
    }

    public static UncheckedConsumer<List<SourceFile>> addTypesToSourceSet(String sourceSetName, List<String> extendsFrom) {
        return addTypesToSourceSet(sourceSetName, extendsFrom, emptyList());
    }

    public static UncheckedConsumer<List<SourceFile>> addTypesToSourceSet(String sourceSetName) {
        return addTypesToSourceSet(sourceSetName, emptyList(), emptyList());
    }

    /**
     * Register a project in {@code ctx} as dirty, simulating the state after a
     * dependency-mutating recipe modified that project's dependencies earlier in the recipe run.
     * Tests must subsequently pass {@code ctx} to {@link org.openrewrite.test.RecipeSpec#executionContext(ExecutionContext)}
     * so that consumer recipes (e.g. {@code OrderImports}, {@code ChangePackage}, {@code ChangeType})
     * read the registry from the same context. The {@code projectName} should match the
     * {@link #project(SourceSpec, String)} marker attached to the source files under test.
     */
    public static void markSourceSetDirty(ExecutionContext ctx, String projectName) {
        JavaSourceSet.markDirty(ctx, projectName);
    }

    /**
     * Enrich each source file's JavaSourceSet marker with types declared in other source files,
     * so that classpath-based ambiguity detection works in tests where types come from source
     * files rather than JARs.
     */
    public static UncheckedConsumer<List<SourceFile>> withSourceTypesOnClasspath() {
        return sourceFiles -> {
            List<JavaType.FullyQualified> sourceTypes = new ArrayList<>();
            for (SourceFile sf : sourceFiles) {
                if (sf instanceof JavaSourceFile) {
                    for (J.ClassDeclaration classDecl : ((JavaSourceFile) sf).getClasses()) {
                        JavaType.FullyQualified type = classDecl.getType();
                        if (type != null) {
                            sourceTypes.add(type);
                        }
                    }
                }
            }
            for (int i = 0; i < sourceFiles.size(); i++) {
                SourceFile sf = sourceFiles.get(i);
                Optional<JavaSourceSet> maybeSourceSet = sf.getMarkers().findFirst(JavaSourceSet.class);
                JavaSourceSet ss;
                if (maybeSourceSet.isPresent()) {
                    ss = maybeSourceSet.get();
                    List<JavaType.FullyQualified> enriched = new ArrayList<>(ss.getClasspath());
                    enriched.addAll(sourceTypes);
                    ss = ss.withClasspath(enriched);
                } else {
                    ss = new JavaSourceSet(Tree.randomId(), "main", sourceTypes, emptyMap());
                }
                sourceFiles.set(i, sf.withMarkers(
                  sf.getMarkers().computeByType(ss, (orig, upd) -> upd)));
            }
        };
    }

    public static JavaVersion javaVersion(int version) {
        return javaVersions.computeIfAbsent(version, v ->
                new JavaVersion(Tree.randomId(), v + ".0.1", "adoptopenjdk",
                        Integer.toString(v), Integer.toString(v)));
    }

    /**
     * @param createdByMajor       the major version of the compiling JDK ({@code createdBy})
     * @param sourceCompatibility  the {@code -source} level
     * @param targetCompatibility  the {@code --release}/target bytecode level
     */
    public static JavaVersion javaVersion(int createdByMajor, int sourceCompatibility, int targetCompatibility) {
        return new JavaVersion(Tree.randomId(), createdByMajor + ".0.1", "adoptopenjdk",
                Integer.toString(sourceCompatibility), Integer.toString(targetCompatibility));
    }

    private static JavaProject javaProject(String projectName) {
        return javaProjects.computeIfAbsent(projectName, name ->
                new JavaProject(Tree.randomId(), name, null));
    }

    private static JavaSourceSet javaSourceSet(String sourceSet) {
        return javaSourceSets.computeIfAbsent(sourceSet, name ->
                new JavaSourceSet(Tree.randomId(), name, emptyList(), emptyMap()));
    }
}
