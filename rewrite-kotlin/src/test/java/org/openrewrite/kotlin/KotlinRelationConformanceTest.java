/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.kotlin;

import org.jetbrains.kotlin.com.intellij.openapi.Disposable;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.fir.FirSession;
import org.jetbrains.kotlin.fir.declarations.FirDeclaration;
import org.jetbrains.kotlin.fir.declarations.FirFile;
import org.jetbrains.kotlin.fir.declarations.FirProperty;
import org.jetbrains.kotlin.fir.types.ConeInferenceContext;
import org.jetbrains.kotlin.fir.types.ConeKotlinType;
import org.jetbrains.kotlin.fir.types.FirTypeUtilsKt;
import org.jetbrains.kotlin.fir.types.TypeComponentsKt;
import org.jetbrains.kotlin.types.AbstractTypeChecker;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.kotlin.internal.CompiledSource;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.tree.ParsingExecutionContextView;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Compares the type model's answers against the Kotlin compiler's, over the same source.
 * <p>
 * {@code rewrite-kotlin} parses with the compiler's own frontend, so the oracle and the model come
 * from one process and one front end: a difference between them cannot be the parse, only the
 * mapping of Kotlin's types onto {@link JavaType}. Nothing is cached — unlike the Go corpus, which
 * records {@code go/types}' answers in a golden because they are produced in another process, here
 * both answers are computed in the same test and a stored copy of either would bridge nothing and
 * could go stale.
 * <p>
 * Each source states no question of its own. Every pair of its declarations is compared, in both
 * directions for subtyping, so a model that cannot see a distinction the source contains has no way
 * to agree with the compiler by coincidence on the one pair someone thought to check.
 */
class KotlinRelationConformanceTest {

    private static final String CELL_HEADER = "// cells:";

    private static final Path CORPUS = Paths.get("src/test/resources/testdata/relation-conformance");

    /**
     * Every capability the matrix records for Kotlin is either exercised by a source or declared,
     * with a reason, as one the corpus cannot state yet. A capability no source names and no
     * declaration excuses would otherwise be missing in a way nothing reveals: the corpus would
     * simply never ask about it and every test would pass.
     */
    @Test
    void everyCapabilityIsAccountedFor() throws IOException {
        List<String> applicable = new ArrayList<>();
        List<String> rows = Files.readAllLines(Paths.get("../doc/type-conformance-cells.tsv"));
        int column = List.of(rows.get(0).split("\t")).indexOf("Kotlin");
        assertThat(column).as("the matrix has a Kotlin column").isNotNegative();
        for (String row : rows.subList(1, rows.size())) {
            String[] cell = row.split("\t");
            if (cell.length > column && !"absent".equals(cell[column])) {
                applicable.add(cell[0]);
            }
        }

        List<String> exercised = new ArrayList<>();
        try (Stream<Path> listing = Files.list(CORPUS)) {
            for (Path source : listing.filter(p -> p.getFileName().toString().endsWith(".kt")).toList()) {
                for (String line : Files.readAllLines(source)) {
                    if (line.startsWith(CELL_HEADER)) {
                        exercised.add(line.substring(CELL_HEADER.length()).trim());
                    } else if (!line.isBlank() && !line.startsWith("//")) {
                        break;
                    }
                }
            }
        }

        List<String> declared = new ArrayList<>();
        Path unexpressed = CORPUS.resolve("unexpressed.tsv");
        for (String row : Files.readAllLines(unexpressed).subList(1, Files.readAllLines(unexpressed).size())) {
            declared.add(row.split("\t")[0]);
        }

        assertThat(exercised).as("every source names a capability the matrix records").isSubsetOf(applicable);
        assertThat(applicable)
                .as("every Kotlin capability is exercised by a source or declared in %s with a reason",
                        unexpressed.getFileName())
                .allSatisfy(capability -> assertThat(exercised.contains(capability)
                                                     || declared.contains(capability))
                        .as("%s is accounted for", capability).isTrue());
    }

    @TestFactory
    Stream<DynamicTest> theModelAnswersAsTheCompilerDoes() throws IOException {
        List<Path> sources;
        try (Stream<Path> listing = Files.list(CORPUS)) {
            sources = listing.filter(p -> p.getFileName().toString().endsWith(".kt"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
        assertThat(sources).as("conformance corpus is non-empty").isNotEmpty();
        return sources.stream().map(source -> DynamicTest.dynamicTest(
                source.getFileName().toString().replaceFirst("\\.kt$", ""),
                () -> assertCase(source)));
    }

    private void assertCase(Path source) throws IOException {
        String text = Files.readString(source);
        String name = source.getFileName().toString();
        List<String> divergences = new ArrayList<>();

        Disposable disposable = Disposer.newDisposable();
        try {
            Map<String, ConeKotlinType> compiler = new LinkedHashMap<>();
            ConeInferenceContext context = compilerTypes(text, name, disposable, compiler);
            Map<String, JavaType> model = modelTypes(text, name);

            // A source with fewer than two declarations yields no pair to compare and would pass
            // whatever the model answered, so the corpus refuses one rather than counting it.
            assertThat(compiler.keySet())
                    .as("%s declares at least two things for the relation to be asked about", name)
                    .hasSizeGreaterThan(1);

            for (String declaration : compiler.keySet()) {
                if (!model.containsKey(declaration)) {
                    divergences.add("  %s — the model gives this declaration no type to ask about"
                            .formatted(declaration));
                }
            }

            // Whether null is a value of each type. Kotlin's type of null is Nothing?, so the
            // question is subtyping like any other; Java's null type is below every reference type,
            // which covers a different set.
            ConeKotlinType nullType = nullTypeOf(context);
            for (Map.Entry<String, ConeKotlinType> each : compiler.entrySet()) {
                JavaType modelType = model.get(each.getKey());
                if (modelType == null) {
                    continue;
                }
                boolean compilerSays = AbstractTypeChecker.INSTANCE.isSubtypeOf(
                        context, nullType, each.getValue(), false);
                if (TypeUtils.isAssignableTo(modelType, JavaType.Primitive.Null) != compilerSays) {
                    divergences.add("  null %s a value of %s to the compiler, %s to the model%n      %s %s"
                            .formatted(compilerSays ? "is" : "is not", each.getKey(),
                                    compilerSays ? "is not" : "is", each.getKey(), describe(modelType)));
                }
            }

            List<String> names = new ArrayList<>(compiler.keySet());
            for (int i = 0; i < names.size(); i++) {
                for (int j = 0; j < names.size(); j++) {
                    String left = names.get(i);
                    String right = names.get(j);
                    JavaType modelLeft = model.get(left);
                    JavaType modelRight = model.get(right);
                    if (modelLeft == null || modelRight == null) {
                        continue;
                    }
                    if (i < j) {
                        boolean compilerSays = AbstractTypeChecker.INSTANCE.equalTypes(
                                context, compiler.get(left), compiler.get(right), false, false);
                        if (TypeUtils.isOfType(modelLeft, modelRight) != compilerSays) {
                            divergences.add("  %s|%s are %s to the compiler, %s to the model%n      %s %s%n      %s %s"
                                    .formatted(left, right, same(compilerSays), same(!compilerSays),
                                            left, describe(modelLeft), right, describe(modelRight)));
                        }
                    }
                    if (i != j) {
                        boolean compilerSays = AbstractTypeChecker.INSTANCE.isSubtypeOf(
                                context, compiler.get(left), compiler.get(right), false);
                        if (TypeUtils.isAssignableTo(modelRight, modelLeft) != compilerSays) {
                            divergences.add("  %s->%s — the compiler %s it, the model %s it%n      from %s %s%n      to   %s %s"
                                    .formatted(left, right,
                                            compilerSays ? "accepts" : "rejects",
                                            compilerSays ? "rejects" : "accepts",
                                            left, describe(modelLeft), right, describe(modelRight)));
                        }
                    }
                }
            }
        } finally {
            Disposer.dispose(disposable);
        }

        assertThat(divergences)
                .as("the model and the Kotlin compiler answer differently about %s%n%s",
                        name, String.join("\n", divergences))
                .isEmpty();
    }

    /**
     * Fills {@code into} with the compiler's type for every top-level property, and returns the
     * context its predicates are asked through.
     */
    private static ConeInferenceContext compilerTypes(String text, String name, Disposable disposable,
                                                      Map<String, ConeKotlinType> into) {
        CompiledSource compiled = KotlinParser.builder()
                .moduleName("conformance")
                .build()
                .parse(singletonList(input(text, name)), disposable,
                        new ParsingExecutionContextView(
                                new InMemoryExecutionContext(Throwable::printStackTrace)));
        FirSession session = compiled.getFirSession();
        FirFile file = compiled.getSources().iterator().next().getFirFile();
        assertThat(file).as("%s compiled to a FirFile", name).isNotNull();
        for (FirDeclaration declaration : file.getDeclarations()) {
            if (declaration instanceof FirProperty property) {
                into.put(property.getName().asString(),
                        FirTypeUtilsKt.getConeType(property.getReturnTypeRef()));
            }
        }
        return TypeComponentsKt.getTypeContext(session);
    }

    /**
     * @return Kotlin's type of null, which is {@code Nothing?} and so takes part in subtyping like
     * any other type, where Java has a null type that only its own rules refer to.
     */
    private static ConeKotlinType nullTypeOf(ConeInferenceContext context) {
        return FirTypeUtilsKt.getConeType(context.getSession().getBuiltinTypes().getNullableNothingType());
    }

    private static Map<String, JavaType> modelTypes(String text, String name) {
        SourceFile parsed = KotlinParser.builder().build()
                .parseInputs(singletonList(input(text, name)), null,
                        new InMemoryExecutionContext(Throwable::printStackTrace))
                .findFirst().orElseThrow();
        Map<String, JavaType> types = new LinkedHashMap<>();
        new KotlinIsoVisitor<Integer>() {
            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(
                    J.VariableDeclarations.NamedVariable variable, Integer p) {
                if (variable.getVariableType() != null && variable.getVariableType().getType() != null) {
                    types.putIfAbsent(variable.getSimpleName(), variable.getVariableType().getType());
                }
                return super.visitVariable(variable, p);
            }
        }.visit(parsed, 0);
        return types;
    }

    private static Parser.Input input(String text, String name) {
        return new Parser.Input(Path.of(name),
                () -> new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static String same(boolean equal) {
        return equal ? "one type" : "different types";
    }

    private static String describe(JavaType type) {
        return type.getClass().getSimpleName() + " " + type;
    }
}
