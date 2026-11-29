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
package org.openrewrite.scala;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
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
 * Each source in {@code src/test/resources/testdata/relation-conformance/} declares the {@code val}s of an {@code object Probe}, which are the declarations the relation is asked over, and the sibling
 * {@code .json} holds every answer the TypeScript checker gives about them. The Scala-side
 * {@code RelationConformanceTest} generates those goldens from the compiler and fails when one
 * no longer matches it, so a golden caches the compiler's answers rather than recording anyone's
 * expectation of them.
 * <p>
 * TypeScript is structural and has no nominal identity, so two of its types are the same type
 * exactly when each is assignable to the other, and the golden records identity that way.
 */
class ScalaRelationConformanceTest {

    private static final String CELL_HEADER = "// cells:";

    private static final Path CORPUS = Paths.get("src/test/resources/testdata/relation-conformance");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Every capability the matrix records for TypeScript is either exercised by a source or
     * declared, with a reason, as one the corpus cannot state yet. A capability no source names and
     * no declaration excuses would otherwise be missing in a way nothing reveals.
     */
    @Test
    void everyCapabilityIsAccountedFor() throws IOException {
        List<String> rows = Files.readAllLines(Paths.get("../doc/type-conformance-cells.tsv"));
        int column = List.of(rows.get(0).split("\t")).indexOf("Scala");
        assertThat(column).as("the matrix has a Scala column").isNotNegative();
        List<String> applicable = new ArrayList<>();
        for (String row : rows.subList(1, rows.size())) {
            String[] cell = row.split("\t");
            if (cell.length > column && !"absent".equals(cell[column])) {
                applicable.add(cell[0]);
            }
        }

        List<String> exercised = new ArrayList<>();
        try (Stream<Path> listing = Files.list(CORPUS)) {
            for (Path source : listing.filter(p -> p.getFileName().toString().endsWith(".scala")).toList()) {
                for (String line : Files.readAllLines(source)) {
                    if (line.startsWith(CELL_HEADER)) {
                        exercised.add(line.substring(CELL_HEADER.length()).trim());
                    } else if (!line.isBlank() && !line.startsWith("//")) {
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
                .as("every Scala capability is exercised by a source or declared with a reason")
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
     * is the guard that the explicit-nulls configuration mismatch needed and did not have, where every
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
    Stream<DynamicTest> theModelAnswersAsScalacDoes() throws IOException {
        List<Path> sources;
        try (Stream<Path> listing = Files.list(CORPUS)) {
            sources = listing.filter(p -> p.getFileName().toString().endsWith(".scala"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
        assertThat(sources).as("conformance corpus is non-empty").isNotEmpty();
        return sources.stream().map(source -> {
            String caseName = source.getFileName().toString().replaceFirst("\\.scala$", "");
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
        // a rule Scala does not have to a kind it recorded correctly.
        Set<String> unfaithful = new LinkedHashSet<>();
        JsonNode shapes = golden.get("shapes");
        if (shapes != null) {
            for (Iterator<String> keys = shapes.fieldNames(); keys.hasNext(); ) {
                String name = keys.next();
                JavaType stored = model.get(name);
                if (stored == null) {
                    continue;
                }
                String scalaKind = shapes.get(name).asText();
                if (!carries(scalaKind, shapeOf(stored))) {
                    unfaithful.add(name);
                    divergences.add("  %s is a %s to scalac, stored as %s by the model%n      %s %s"
                            .formatted(name, scalaKind, shapeOf(stored), name, describe(stored)));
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
                divergences.add("  %s are %s to scalac, %s to the model%s%s%n      %s %s%n      %s %s"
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
                divergences.add("  null %s a value of %s to scalac, %s to the model%s%n      %s %s"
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
                divergences.add("  %s — scalac %s it, the model %s it%s%n      from %s %s%n      to   %s %s"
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
            String checkerOwner = golden.get("resolves").get(key).asText();
            String modelOwner = resolveOwner(receiver, key.substring(dot + 1));
            if (!modelOwner.isEmpty() && checkerOwner.isEmpty()) {
                // A structural type has no name to give, so the golden records the empty string and
                // a name from the model is not a disagreement about which type declares the member.
                continue;
            }
            if (!endsWithName(modelOwner, checkerOwner)) {
                divergences.add("  %s resolves to %s for scalac, %s for the model%n      receiver %s"
                        .formatted(key, named(checkerOwner), named(modelOwner), describe(receiver)));
            }
        }

        // What FindTypes and ChangeType reach a type through. The pattern is scalac's own fully
        // qualified name, which is what a recipe author writes after reading the source rather than
        // the model; where the model stores the type under another name, no pattern a reader could
        // write reaches it.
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
                    divergences.add(("  a TypeMatcher on scalac's name for %s reaches nothing: %s%n"
                                     + "      stored as %s, whose own name is %s")
                            .formatted(name, qualified, describe(stored),
                                    stored instanceof JavaType.FullyQualified ?
                                            ((JavaType.FullyQualified) stored)
                                                    .getFullyQualifiedName() : "none"));
                }
            }
        }

        // What a recipe reaches a method through. The pattern is built from scalac's own name for the
        // owner and the method, which is what a recipe author writes after reading the source. Only
        // the loose form is asked: a parameter list would need the compiler's names for the
        // parameter types, and for a generic method no pattern can spell them at all.
        JsonNode resolvesForMatcher = golden.get("resolves");
        if (resolvesForMatcher != null) {
            for (Iterator<String> keys = resolvesForMatcher.fieldNames(); keys.hasNext(); ) {
                String key = keys.next();
                String owner = resolvesForMatcher.get(key).asText();
                int dot = key.lastIndexOf('.');
                if (owner.isEmpty() || dot < 0) {
                    continue;
                }
                JavaType receiver = model.get(key.substring(0, dot));
                String member = key.substring(dot + 1);
                if (!(receiver instanceof JavaType.FullyQualified)) {
                    continue;
                }
                List<JavaType.Method> stored = modelMethodsNamed(
                        (JavaType.FullyQualified) receiver, member,
                        Collections.newSetFromMap(new IdentityHashMap<>()));
                if (stored.isEmpty()) {
                    // No method of the name: either a field, or a member the parse dropped, which
                    // the resolution facts already report.
                    continue;
                }
                String pattern = "%s %s(..)".formatted(owner, member);
                MethodMatcher matcher = new MethodMatcher(pattern);
                if (stored.stream().noneMatch(matcher::matches)) {
                    divergences.add(("  a MethodMatcher on scalac's names reaches no method: %s%n"
                                     + "      stored as %s").formatted(pattern, stored));
                }
            }
        }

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
                    divergences.add(("  %s holds %d component types to scalac and %d to the "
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
                        divergences.add(("  component %d of %s is the type of %s to scalac, "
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
                .as("%s: the model and scalac answer differently about %s%n%s",
                        golden.get("feature").asText(), caseName, String.join("\n", divergences))
                .isEmpty();
    }

    /**
     * The checker names a declaring type by its simple name and the model qualifies it, so a
     * comparison holds when the model's name ends in scalac's.
     */
    private static boolean endsWithName(String modelOwner, String checkerOwner) {
        return checkerOwner.isEmpty() ? modelOwner.isEmpty() :
                modelOwner.equals(checkerOwner) || modelOwner.endsWith("." + checkerOwner);
    }

    private static Map<String, JavaType> topLevelBindings(String source, String caseName) {
        SourceFile parsed = ScalaParser.builder().build()
                .parse(new InMemoryExecutionContext(Throwable::printStackTrace), source)
                .findFirst().orElseThrow();
        Map<String, JavaType> types = new LinkedHashMap<>();
        new ScalaIsoVisitor<Integer>() {
            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(
                    J.VariableDeclarations.NamedVariable variable, Integer p) {
                // The declarations are the vals of `object Probe`, as the golden's are, so other
                // vals a source declares to set the scene are not mistaken for them.
                J.ClassDeclaration owner = getCursor().firstEnclosing(J.ClassDeclaration.class);
                if (owner != null && "Probe".equals(owner.getSimpleName()) &&
                    variable.getVariableType() != null &&
                    variable.getVariableType().getType() != null) {
                    types.putIfAbsent(variable.getSimpleName(), variable.getVariableType().getType());
                }
                return super.visitVariable(variable, p);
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
     * Which stored shapes can faithfully carry a Scala kind. A correspondence rather than a mapping
     * of Scala's kinds into the model's vocabulary, because a kind the model has no node for has to
     * register as a difference.
     * <p>
     * A value class has no entry: Scala's {@code Int} is a class below {@code Any} with members of
     * its own, and the model stores a {@code JavaType.Primitive}, which is an enum constant with no
     * members and no supertype. Nothing stored can carry it, which is why {@code anInt.toString}
     * reaches nothing.
     * <p>
     * Faithful means the parse reached the node intended for the construct, not that nothing was
     * lost inside it.
     */
    private static final Map<String, Set<String>> CARRIES = Map.of(
            "class", Set.of("class"),
            "type-parameter", Set.of("type-variable"),
            "intersection", Set.of("intersection"));

    private static boolean carries(String scalaKind, String modelShape) {
        if (scalaKind.startsWith("parameterized/")) {
            return scalaKind.equals(modelShape);
        }
        // A value class, a union, a literal type and a singleton have no node.
        return CARRIES.getOrDefault(scalaKind, Set.of()).contains(modelShape);
    }

    private static String shapeOf(JavaType type) {
        if (type instanceof JavaType.Parameterized) {
            return "parameterized/" + ((JavaType.Parameterized) type).getTypeParameters().size();
        }
        if (type instanceof JavaType.Array) {
            return "array";
        }
        if (type instanceof JavaType.GenericTypeVariable) {
            return "type-variable";
        }
        if (type instanceof JavaType.Primitive) {
            return "primitive";
        }
        if (type instanceof JavaType.Intersection) {
            return "intersection";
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
