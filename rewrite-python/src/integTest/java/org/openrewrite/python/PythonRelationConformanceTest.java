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
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.TypeMatcher;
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
import java.util.LinkedHashSet;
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

    /**
     * A fact kind whose answer is the same throughout the corpus distinguishes nothing. The model
     * could answer that value unconditionally and every source would still pass, so the facts of
     * that kind are counted without being tested.
     * <p>
     * Flatness within one source is often legitimate — a source about variance declares types that
     * are all distinct, so its identity answers are all false — and is reported rather than failed.
     * Flatness across the whole corpus is not: it means the question was never really asked. This
     * is the guard that the language-level configuration mismatch needed and did not have, where every
     * null answer in the corpus was the same value for a season.
     */
    @Test
    void everyFactKindDiscriminatesSomewhere() throws IOException {
        Map<String, Set<Boolean>> answers = new LinkedHashMap<>();
        Map<String, List<String>> flatSources = new LinkedHashMap<>();
        try (Stream<Path> sources = Files.list(CORPUS)) {
            for (Path golden : sources.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                JsonNode facts = MAPPER.readTree(golden.toFile());
                for (String kind : new String[]{"identical", "assignable", "nullAssignable",
                        "nilAssignable"}) {
                    JsonNode node = facts.get(kind);
                    if (node == null || !node.fieldNames().hasNext()) {
                        continue;
                    }
                    Set<Boolean> inSource = new LinkedHashSet<>();
                    for (Iterator<String> keys = node.fieldNames(); keys.hasNext(); ) {
                        inSource.add(node.get(keys.next()).asBoolean());
                    }
                    answers.computeIfAbsent(kind, k -> new LinkedHashSet<>()).addAll(inSource);
                    if (inSource.size() == 1) {
                        flatSources.computeIfAbsent(kind, k -> new ArrayList<>())
                                .add(golden.getFileName().toString().replace(".json", "")
                                     + "=" + inSource.iterator().next());
                    }
                }
            }
        }

        assertThat(answers).as("the corpus produces facts to check for discrimination").isNotEmpty();
        List<String> constant = new ArrayList<>();
        for (Map.Entry<String, Set<Boolean>> each : answers.entrySet()) {
            if (each.getValue().size() == 1) {
                constant.add(("%s is %s for every source in the corpus, so nothing "
                              + "distinguishes a model that always answers that")
                        .formatted(each.getKey(), each.getValue().iterator().next()));
            }
        }
        assertThat(constant).as("no fact kind is constant across the whole corpus%n%s",
                String.join("\n", constant)).isEmpty();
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

        // The stored type's own kind, asked without a predicate, so that a divergence caused by
        // the parse recording the wrong kind is separable from one caused by the relation applying
        // a rule Python does not have to a kind it recorded correctly.
        Set<String> unfaithful = new LinkedHashSet<>();
        JsonNode shapes = golden.get("shapes");
        if (shapes != null) {
            for (Iterator<String> keys = shapes.fieldNames(); keys.hasNext(); ) {
                String name = keys.next();
                JavaType stored = model.get(name);
                if (stored == null) {
                    continue;
                }
                String pythonKind = shapes.get(name).asText();
                if (!carries(pythonKind, shapeOf(stored))) {
                    unfaithful.add(name);
                    divergences.add("  %s is a %s to ty, stored as %s by the model%n      %s %s"
                            .formatted(name, pythonKind, shapeOf(stored), name, describe(stored)));
                }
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
                divergences.add("  %s are %s to ty, %s to the model%s%s%n      %s %s%n      %s %s"
                        .formatted(key, same(checkerSays), same(!checkerSays),
                                basis(unfaithful, pair[0], pair[1]),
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
                divergences.add("  null %s a value of %s to ty, %s to the model%s%n      %s %s"
                        .formatted(checkerSays ? "is" : "is not", name,
                                checkerSays ? "is not" : "is", basis(unfaithful, name),
                                name, describe(declared)));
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
                divergences.add("  %s — ty %s it, the model %s it%s%n      from %s %s%n      to   %s %s"
                        .formatted(key, checkerSays ? "accepts" : "rejects",
                                checkerSays ? "rejects" : "accepts",
                                basis(unfaithful, pair[0], pair[1]),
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

        // What FindTypes and ChangeType reach a type through. The pattern is the name a reader of
        // the source would write, read from the annotation; where the model stores the type under
        // another name, no pattern a reader could write reaches it.
        JsonNode names = golden.get("names");
        if (names != null) {
            for (Iterator<String> keys = names.fieldNames(); keys.hasNext(); ) {
                String name = keys.next();
                String qualified = names.get(name).asText();
                JavaType stored = model.get(name);
                if (stored == null || qualified.isEmpty()) {
                    continue;
                }
                if (!new TypeMatcher(qualified).matches(stored)) {
                    divergences.add(("  a TypeMatcher on the source's name for %s reaches nothing: "
                                     + "%s%n      stored as %s").formatted(name, qualified,
                            describe(stored)));
                }
            }
        }

        // A MethodMatcher cannot be asked here: ty's resolution fact records only whether a
        // member resolved, not the type that declares it, so there is no owner to build a pattern
        // from. Asking with the marker as an owner would compare a pattern against nothing.

        // What each declaration's type holds. A shape says a kind and an arity and nothing about
        // contents, so a List<String> stored as a List<Object> agrees on both; each component is
        // therefore named by a declaration identical to it, as a narrowed local binding is.
        JsonNode components = golden.get("components");
        if (components != null) {
            for (Iterator<String> keys = components.fieldNames(); keys.hasNext(); ) {
                String name = keys.next();
                JavaType stored = model.get(name);
                if (stored == null) {
                    continue;
                }
                JsonNode expectedParts = components.get(name);
                List<JavaType> actualParts = componentsOf(stored);
                if (expectedParts.size() != actualParts.size()) {
                    divergences.add(("  %s holds %d component types to ty and %d to the "
                                     + "model%n      stored as %s").formatted(name,
                            expectedParts.size(), actualParts.size(), describe(stored)));
                    continue;
                }
                int nameable = 0;
                int compared = 0;
                for (int index = 0; index < expectedParts.size(); index++) {
                    String named = expectedParts.get(index).asText();
                    if (named.isEmpty()) {
                        continue;
                    }
                    nameable++;
                    JavaType expected = model.get(named);
                    JavaType actual = actualParts.get(index);
                    if (expected == null) {
                        continue;
                    }
                    compared++;
                    if (!TypeUtils.isOfType(expected, actual)) {
                        divergences.add(("  component %d of %s is the type of %s to ty, "
                                         + "another type to the model%n      holds %s%n"
                                         + "      %s is %s").formatted(index, name, named,
                                describe(actual), named, describe(expected)));
                    }
                }
                // A check that compares nothing is how a check that tests nothing comes to look
                // like one that passes, so a source holding nameable components that none of its
                // declarations reach is reported rather than skipped.
                if (nameable > 0 && compared == 0) {
                    divergences.add(("  %s holds component types the model has no declaration for, "
                                     + "so none could be compared").formatted(name));
                }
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

    /**
     * Which stored shapes can faithfully carry a Python kind. A correspondence rather than a
     * mapping of Python's kinds into the model's vocabulary, because a kind the model has no node
     * for has to register as a difference.
     * <p>
     * A union corresponds to {@code JavaType.MultiCatch}, the node Java uses for a multicatch
     * parameter. Python's parser reuses it, so a union does have somewhere to live here, unlike in
     * the TypeScript and Scala columns.
     * <p>
     * Faithful means the parse reached the node intended for the construct, not that nothing was
     * lost inside it.
     */
    private static final Map<String, Set<String>> CARRIES = Map.of(
            "class", Set.of("class", "shallow-class"),
            "primitive", Set.of("primitive", "class", "shallow-class"),
            "func", Set.of("class", "shallow-class", "method"),
            "null", Set.of("null"));

    private static boolean carries(String pythonKind, String modelShape) {
        if (pythonKind.startsWith("parameterized/")) {
            return pythonKind.equals(modelShape);
        }
        if (pythonKind.startsWith("union/")) {
            return "multicatch".equals(modelShape);
        }
        // A literal type has no node.
        return CARRIES.getOrDefault(pythonKind, Set.of()).contains(modelShape);
    }

    private static String shapeOf(JavaType type) {
        if (type instanceof JavaType.Parameterized) {
            return "parameterized/" + ((JavaType.Parameterized) type).getTypeParameters().size();
        }
        if (type instanceof JavaType.MultiCatch) {
            return "multicatch";
        }
        if (type instanceof JavaType.Array) {
            return "array";
        }
        if (type instanceof JavaType.GenericTypeVariable) {
            return "type-variable";
        }
        if (type instanceof JavaType.Primitive) {
            return type == JavaType.Primitive.Null ? "null" : "primitive";
        }
        if (type instanceof JavaType.ShallowClass) {
            return "shallow-class";
        }
        if (type instanceof JavaType.Method) {
            return "method";
        }
        if (type instanceof JavaType.Class) {
            return "class";
        }
        return "other";
    }

    private static String basis(Set<String> unfaithful, String... operands) {
        for (String operand : operands) {
            if (unfaithful.contains(operand)) {
                return " [stored type unfaithful]";
            }
        }
        return " [stored type faithful]";
    }

    /**
     * Every stored method of this name reachable on the type, not the first: a name can be
     * overloaded, and a pattern for one overload asked about another would report a difference that
     * is only a mismatch of which overload was looked at.
     */
    private static List<JavaType.Method> modelMethodsNamed(JavaType.@Nullable FullyQualified type,
                                                           String name,
                                                           Set<JavaType.FullyQualified> seen) {
        if (type == null || !seen.add(type)) {
            return List.of();
        }
        List<JavaType.Method> found = new ArrayList<>();
        for (JavaType.Method method : type.getMethods()) {
            if (method.getName().equals(name)) {
                found.add(method);
            }
        }
        found.addAll(modelMethodsNamed(type.getSupertype(), name, seen));
        for (JavaType.FullyQualified each : type.getInterfaces()) {
            found.addAll(modelMethodsNamed(each, name, seen));
        }
        return found;
    }

    /** What a stored type holds: its type arguments, or an array's element. */
    private static List<JavaType> componentsOf(JavaType type) {
        if (type instanceof JavaType.Parameterized) {
            return new ArrayList<>(((JavaType.Parameterized) type).getTypeParameters());
        }
        if (type instanceof JavaType.Array) {
            return List.of(((JavaType.Array) type).getElemType());
        }
        return List.of();
    }

    private static String describe(JavaType type) {
        return type.getClass().getSimpleName() + " " + type;
    }
}
