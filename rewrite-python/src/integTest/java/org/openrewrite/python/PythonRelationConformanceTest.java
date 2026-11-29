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
package org.openrewrite.python;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.python.rpc.PythonRewriteRpc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Java-side driver for the shared relation conformance corpus.
 * <p>
 * Each source in {@code src/test/resources/testdata/relation-conformance/} declares module-level annotated variables, which are the declarations the relation is asked over, and the sibling
 * {@code .json} holds every answer ty gives about them. The Python-side
 * {@code tests/test_relation_conformance.py} generates those goldens from the compiler and fails when one
 * no longer matches it, so a golden caches the compiler's answers rather than recording anyone's
 * expectation of them.
 * <p>
 * TypeScript is structural and has no nominal identity, so two of its types are the same type
 * exactly when each is assignable to the other, and the golden records identity that way.
 */
class PythonRelationConformanceTest {

    private static final String CELL_HEADER = "# cells:";

    private static final Path CORPUS = Paths.get("src/test/resources/testdata/relation-conformance");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @AfterEach
    void after() {
        PythonRewriteRpc.shutdownCurrent();
    }

    /**
     * Every capability the matrix records for TypeScript is either exercised by a source or
     * declared, with a reason, as one the corpus cannot state yet. A capability no source names and
     * no declaration excuses would otherwise be missing in a way nothing reveals.
     */
    @Test
    void everyCapabilityIsAccountedFor() throws IOException {
        List<String> rows = Files.readAllLines(Paths.get("../doc/type-conformance-cells.tsv"));
        int column = List.of(rows.get(0).split("\t")).indexOf("Python");
        assertThat(column).as("the matrix has a Python column").isNotNegative();
        List<String> applicable = new ArrayList<>();
        for (String row : rows.subList(1, rows.size())) {
            String[] cell = row.split("\t");
            if (cell.length > column && !"absent".equals(cell[column])) {
                applicable.add(cell[0]);
            }
        }

        List<String> exercised = new ArrayList<>();
        try (Stream<Path> listing = Files.list(CORPUS)) {
            for (Path source : listing.filter(p -> p.getFileName().toString().endsWith(".py")).toList()) {
                for (String line : Files.readAllLines(source)) {
                    if (line.startsWith(CELL_HEADER)) {
                        exercised.add(line.substring(CELL_HEADER.length()).trim());
                    } else if (!line.isBlank() && !line.startsWith("#")) {
                        break;
                    }
                }
            }
        }

        Path unexpressed = CORPUS.resolve("unexpressed.tsv");
        List<String> declared = new ArrayList<>();
        if (Files.exists(unexpressed)) {
            List<String> declaredRows = Files.readAllLines(unexpressed);
            declaredRows.subList(1, declaredRows.size())
                    .forEach(row -> declared.add(row.split("\t")[0]));
        }

        assertThat(exercised).as("every source names a capability the matrix records").isSubsetOf(applicable);
        assertThat(applicable)
                .as("every Python capability is exercised by a source or declared with a reason")
                .allSatisfy(capability -> assertThat(exercised.contains(capability)
                                                     || declared.contains(capability))
                        .as("%s is accounted for", capability).isTrue());
    }

    @TestFactory
    Stream<DynamicTest> theModelAnswersAsTyDoes() throws IOException {
        List<Path> sources;
        try (Stream<Path> listing = Files.list(CORPUS)) {
            sources = listing.filter(p -> p.getFileName().toString().endsWith(".py"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
        assertThat(sources).as("conformance corpus is non-empty").isNotEmpty();
        return sources.stream().map(source -> {
            String caseName = source.getFileName().toString().replaceFirst("\\.py$", "");
            return DynamicTest.dynamicTest(caseName, () -> assertCase(source, caseName));
        });
    }

    private void assertCase(Path source, String caseName) throws IOException {
        JsonNode golden = MAPPER.readTree(Files.readString(source.resolveSibling(caseName + ".json")));
        Map<String, JavaType> model = topLevelBindings(Files.readString(source), caseName);
        List<String> divergences = new ArrayList<>();

        assertThat(golden.get("declarations"))
                .as("%s declares at least two things for the relation to be asked about", caseName)
                .hasSizeGreaterThan(1);

        for (JsonNode declaration : golden.get("declarations")) {
            if (!model.containsKey(declaration.asText())) {
                divergences.add("  %s — the model gives this declaration no type to ask about"
                        .formatted(declaration.asText()));
            }
        }

        for (Iterator<String> keys = golden.get("identical").fieldNames(); keys.hasNext(); ) {
            String key = keys.next();
            String[] pair = key.split("\\|", 2);
            JavaType left = model.get(pair[0]);
            JavaType right = model.get(pair[1]);
            if (left == null || right == null) {
                continue;
            }
            boolean checkerSays = golden.get("identical").get(key).asBoolean();
            if (TypeUtils.isOfType(left, right) != checkerSays) {
                divergences.add("  %s are %s to ty, %s to the model%s%n      %s %s%n      %s %s"
                        .formatted(key, same(checkerSays), same(!checkerSays),
                                left.equals(right) ? " — the two are one JavaType" : "",
                                pair[0], describe(left), pair[1], describe(right)));
            }
        }

        for (Iterator<String> keys = golden.get("nullAssignable").fieldNames(); keys.hasNext(); ) {
            String name = keys.next();
            JavaType declared = model.get(name);
            if (declared == null) {
                continue;
            }
            boolean checkerSays = golden.get("nullAssignable").get(name).asBoolean();
            if (TypeUtils.isAssignableTo(declared, JavaType.Primitive.Null) != checkerSays) {
                divergences.add("  null %s a value of %s to ty, %s to the model%n      %s %s"
                        .formatted(checkerSays ? "is" : "is not", name,
                                checkerSays ? "is not" : "is", name, describe(declared)));
            }
        }

        for (Iterator<String> keys = golden.get("assignable").fieldNames(); keys.hasNext(); ) {
            String key = keys.next();
            String[] pair = key.split("->", 2);
            JavaType from = model.get(pair[0]);
            JavaType to = model.get(pair[1]);
            if (from == null || to == null) {
                continue;
            }
            boolean checkerSays = golden.get("assignable").get(key).asBoolean();
            if (TypeUtils.isAssignableTo(to, from) != checkerSays) {
                divergences.add("  %s — ty %s it, the model %s it%n      from %s %s%n      to   %s %s"
                        .formatted(key, checkerSays ? "accepts" : "rejects",
                                checkerSays ? "rejects" : "accepts",
                                pair[0], describe(from), pair[1], describe(to)));
            }
        }

        for (Iterator<String> keys = golden.get("resolves").fieldNames(); keys.hasNext(); ) {
            String key = keys.next();
            int dot = key.lastIndexOf('.');
            JavaType receiver = model.get(key.substring(0, dot));
            if (receiver == null) {
                continue;
            }
            // ty reports diagnostics rather than a member's declaring type, so the golden records
            // only whether the member resolves and the comparison is presence against presence.
            boolean tyResolves = !golden.get("resolves").get(key).asText().isEmpty();
            boolean modelResolves = !resolveOwner(receiver, key.substring(dot + 1)).isEmpty();
            if (modelResolves != tyResolves) {
                divergences.add("  %s %s for ty, %s for the model%n      receiver %s"
                        .formatted(key, tyResolves ? "resolves" : "does not resolve",
                                modelResolves ? "resolves" : "does not", describe(receiver)));
            }
        }

        assertThat(divergences)
                .as("%s: the model and ty answer differently about %s%n%s",
                        golden.get("feature").asText(), caseName, String.join("\n", divergences))
                .isEmpty();
    }

    /**
     * The checker names a declaring type by its simple name and the model qualifies it, so a
     * comparison holds when the model's name ends in ty's.
     */
    private static boolean endsWithName(String modelOwner, String checkerOwner) {
        return checkerOwner.isEmpty() ? modelOwner.isEmpty() :
                modelOwner.equals(checkerOwner) || modelOwner.endsWith("." + checkerOwner);
    }

    private static Map<String, JavaType> topLevelBindings(String source, String caseName) {
        SourceFile parsed = PythonParser.builder().build()
                .parse(new InMemoryExecutionContext(Throwable::printStackTrace), source)
                .findFirst().orElseThrow();
        Map<String, JavaType> types = new LinkedHashMap<>();
        new PythonIsoVisitor<Integer>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                // A module-level annotated assignment is an Assignment whose target is an
                // Identifier, not a VariableDeclarations, so the declaration's type is read off
                // the identifier the assignment assigns to.
                if (identifier.getType() != null) {
                    types.putIfAbsent(identifier.getSimpleName(), identifier.getType());
                }
                return super.visitIdentifier(identifier, p);
            }
        }.visit(parsed, 0);
        return types;
    }

    private static String resolveOwner(JavaType receiver, String member) {
        return receiver instanceof JavaType.FullyQualified ?
                ownerOfMemberNamed((JavaType.FullyQualified) receiver, member,
                        Collections.newSetFromMap(new IdentityHashMap<>())) :
                "";
    }

    private static String ownerOfMemberNamed(JavaType.@Nullable FullyQualified type, String member,
                                             Set<JavaType.FullyQualified> seen) {
        if (type == null || !seen.add(type)) {
            return "";
        }
        for (JavaType.Method method : type.getMethods()) {
            if (method.getName().equals(member)) {
                return method.getDeclaringType() == null ? "" :
                        method.getDeclaringType().getFullyQualifiedName();
            }
        }
        for (JavaType.Variable field : type.getMembers()) {
            if (field.getName().equals(member)) {
                return field.getOwner() instanceof JavaType.FullyQualified ?
                        ((JavaType.FullyQualified) field.getOwner()).getFullyQualifiedName() : "";
            }
        }
        String fromSupertype = ownerOfMemberNamed(type.getSupertype(), member, seen);
        if (!fromSupertype.isEmpty()) {
            return fromSupertype;
        }
        for (JavaType.FullyQualified each : type.getInterfaces()) {
            String fromInterface = ownerOfMemberNamed(each, member, seen);
            if (!fromInterface.isEmpty()) {
                return fromInterface;
            }
        }
        return "";
    }

    private static String same(boolean identical) {
        return identical ? "one type" : "different types";
    }

    private static String named(String owner) {
        return owner.isEmpty() ? "nothing" : owner;
    }

    private static String describe(JavaType type) {
        return type.getClass().getSimpleName() + " " + type;
    }
}
