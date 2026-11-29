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
package org.openrewrite.golang;

import com.fasterxml.jackson.databind.JsonNode;
import org.jspecify.annotations.Nullable;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.golang.internal.GoExecutor;
import org.openrewrite.golang.rpc.GoRewriteRpc;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.TypeMatcher;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Java-side driver for the shared relation conformance corpus.
 * <p>
 * Each source in {@code src/test/resources/testdata/*-conformance/} has a sibling {@code .json}
 * holding every answer Go's type system gives about it: which of its declarations name the same
 * type, which are assignable to which, and what each selector on each of them resolves to. The
 * Go-side {@code TestRelationConformanceCorpus} generates those goldens from the compiler and
 * fails when one no longer matches it, so the golden is a cache of the compiler's answers rather
 * than anyone's expectation of them.
 * <p>
 * A source states no question of its own, so no question can be the only one asked. A model
 * insensitive to a distinction the source contains — two of Go's types it has collapsed into one,
 * a member it cannot reach — cannot agree with the compiler by coincidence on the one pair someone
 * thought to check, because every pair is checked.
 * <p>
 * A shared Java recipe reaches a Go tree through {@link TypeUtils} and
 * {@link org.openrewrite.java.MethodMatcher}, whose rules are Java's. Every fact that disagrees
 * here is an answer such a recipe acts on that Go would not give.
 */
@EnabledIf("org.openrewrite.golang.GoRelationConformanceTest#goIsAvailable")
class GoRelationConformanceTest {

    private static final String CELL_HEADER = "// cells:";

    private static final Path CORPUS_ROOT = Paths.get("src/test/resources/testdata");

    private static final List<String> CORPUS_DIRS = List.of(
            "assignability-conformance",
            "identity-conformance",
            "method-resolution-conformance");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeAll
    static void startEngine() throws Exception {
        BundledEngine.use();
    }

    @AfterAll
    static void stopEngine() {
        GoRewriteRpc.shutdownCurrent();
    }

    @SuppressWarnings("unused")
    static boolean goIsAvailable() {
        return GoExecutor.GO.find() != null;
    }

    /**
     * Every capability the matrix records for Go is either exercised by a source or declared, with
     * a reason, as one the corpus cannot state yet. A capability no source names and no declaration
     * excuses would otherwise be missing in a way nothing reveals: the corpus would simply never
     * ask about it and every test would pass.
     */
    @Test
    void everyCapabilityIsAccountedFor() throws IOException {
        List<String> rows = Files.readAllLines(Paths.get("../doc/type-conformance-cells.tsv"));
        int column = List.of(rows.get(0).split("\t")).indexOf("Go");
        assertThat(column).as("the matrix has a Go column").isNotNegative();
        List<String> applicable = new ArrayList<>();
        for (String row : rows.subList(1, rows.size())) {
            String[] cell = row.split("\t");
            if (cell.length > column && !"absent".equals(cell[column])) {
                applicable.add(cell[0]);
            }
        }

        List<String> exercised = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(CORPUS_ROOT)) {
            for (Path source : walk.filter(p -> p.getFileName().toString().endsWith(".go")).toList()) {
                for (String line : Files.readAllLines(source)) {
                    if (line.startsWith(CELL_HEADER)) {
                        exercised.add(line.substring(CELL_HEADER.length()).trim());
                    } else if (!line.isBlank() && !line.startsWith("//")) {
                        break;
                    }
                }
            }
        }

        Path unexpressed = CORPUS_ROOT.resolve("unexpressed.tsv");
        List<String> declaredRows = Files.readAllLines(unexpressed);
        List<String> declared = declaredRows.subList(1, declaredRows.size()).stream()
                .map(row -> row.split("\t")[0]).toList();

        assertThat(exercised).as("every source names a capability the matrix records").isSubsetOf(applicable);
        assertThat(applicable)
                .as("every Go capability is exercised by a source or declared in %s with a reason",
                        unexpressed.getFileName())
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
     * is the guard that the build-context configuration mismatch needed and did not have, where every
     * null answer in the corpus was the same value for a season.
     */
    @Test
    void everyFactKindDiscriminatesSomewhere() throws IOException {
        Map<String, Set<Boolean>> answers = new LinkedHashMap<>();
        Map<String, List<String>> flatSources = new LinkedHashMap<>();
        try (Stream<Path> sources = Files.walk(CORPUS_ROOT)) {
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
    Stream<DynamicTest> theModelAnswersAsGoDoes() throws IOException {
        List<DynamicTest> tests = new ArrayList<>();
        for (String dir : CORPUS_DIRS) {
            Path corpus = CORPUS_ROOT.resolve(dir);
            List<Path> sources;
            try (Stream<Path> listing = Files.list(corpus)) {
                sources = listing.filter(p -> p.getFileName().toString().endsWith(".go"))
                        .sorted(Comparator.comparing(Path::toString))
                        .toList();
            }
            for (Path source : sources) {
                String caseName = source.getFileName().toString().replaceFirst("\\.go$", "");
                tests.add(DynamicTest.dynamicTest(dir + "/" + caseName, () -> assertCase(source, caseName)));
            }
        }
        assertThat(tests).as("conformance corpus is non-empty").isNotEmpty();
        return tests.stream();
    }

    private void assertCase(Path source, String caseName) throws IOException {
        JsonNode golden = MAPPER.readTree(Files.readString(source.resolveSibling(caseName + ".json")));
        compare(golden, typesIn(Files.readString(source)), caseName);
    }

    /**
     * A case of several files and more than one package, whose facts are over the declarations of
     * the module's root package. Their types are declared in a sibling package, which is what the
     * case is for, so the parse carries the module context a lone source does not need.
     */
    @TestFactory
    Stream<DynamicTest> theModelAnswersAsGoDoesAcrossPackages() throws IOException {
        Path root = CORPUS_ROOT.resolve("cross-package-conformance");
        List<Path> cases;
        try (Stream<Path> listing = Files.list(root)) {
            cases = listing.filter(Files::isDirectory)
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
        assertThat(cases).as("cross-package corpus is non-empty").isNotEmpty();
        return cases.stream().map(caseDir -> DynamicTest.dynamicTest(
                caseDir.getFileName().toString(), () -> assertCrossPackageCase(caseDir)));
    }

    private void assertCrossPackageCase(Path caseDir) throws IOException {
        JsonNode golden = MAPPER.readTree(Files.readString(caseDir.resolve("facts.json")));
        String goMod = Files.readString(caseDir.resolve("go.mod"));
        Matcher module = Pattern.compile("(?m)^module\\s+(\\S+)").matcher(goMod);
        assertThat(module.find()).as("a module directive in %s/go.mod", caseDir.getFileName()).isTrue();

        List<Parser.Input> inputs = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(caseDir)) {
            for (Path file : walk.filter(p -> p.getFileName().toString().endsWith(".go"))
                    .sorted(Comparator.comparing(Path::toString)).toList()) {
                inputs.add(new Parser.Input(file, () -> read(file)));
            }
        }

        Map<String, JavaType> types = new HashMap<>();
        GolangParser.builder()
                .module(module.group(1))
                .goMod(goMod)
                .build()
                .parseInputs(inputs, caseDir, new InMemoryExecutionContext())
                // the module's root package is the one whose declarations the facts are over
                .filter(sf -> sf.getSourcePath().getParent() == null ||
                              sf.getSourcePath().getParent().equals(caseDir))
                .forEach(sf -> new GolangVisitor<Integer>() {
                    @Override
                    public J visitIdentifier(J.Identifier ident, Integer p) {
                        if (ident.getType() != null) {
                            types.putIfAbsent(ident.getSimpleName(), ident.getType());
                        }
                        return super.visitIdentifier(ident, p);
                    }
                }.visit(sf, 0));

        compare(golden, types, caseDir.getFileName().toString());
    }

    private static InputStream read(Path path) {
        try {
            return Files.newInputStream(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void compare(JsonNode golden, Map<String, JavaType> types, String caseName) {
        // A source with fewer than two declarations yields no pair to compare and would pass
        // whatever the model answered, so the corpus refuses one rather than counting it.
        assertThat(golden.get("declarations"))
                .as("%s declares at least two things for the relation to be asked about", caseName)
                .hasSizeGreaterThan(1);

        List<String> divergences = new ArrayList<>();

        for (JsonNode declaration : golden.get("declarations")) {
            if (!types.containsKey(declaration.asText())) {
                divergences.add("  %s — the model gives this declaration no type to ask about"
                        .formatted(declaration.asText()));
            }
        }

        // The stored type's own kind, asked without a predicate, so that a divergence caused by
        // the parse recording the wrong kind is separable from one caused by the relation applying
        // a rule Go does not have to a kind it recorded correctly.
        Set<String> unfaithful = new LinkedHashSet<>();
        JsonNode shapes = golden.get("shapes");
        if (shapes != null) {
            for (Iterator<String> keys = shapes.fieldNames(); keys.hasNext(); ) {
                String name = keys.next();
                JavaType stored = types.get(name);
                if (stored == null) {
                    continue;
                }
                String goKind = shapes.get(name).asText();
                if (!carries(goKind, shapeOf(stored))) {
                    unfaithful.add(name);
                    divergences.add("  %s is a %s to go, stored as %s by the model%n      %s %s"
                            .formatted(name, goKind, shapeOf(stored), name, describe(stored)));
                }
            }
        }

        for (Iterator<String> keys = golden.get("identical").fieldNames(); keys.hasNext(); ) {
            String key = keys.next();
            String[] pair = key.split("\\|", 2);
            JavaType left = types.get(pair[0]);
            JavaType right = types.get(pair[1]);
            if (left == null || right == null) {
                continue;
            }
            boolean goSays = golden.get("identical").get(key).asBoolean();
            if (TypeUtils.isOfType(left, right) != goSays) {
                divergences.add("  %s are %s to go, %s to the model%s%s%n      %s %s%n      %s %s"
                        .formatted(key, same(goSays), same(!goSays),
                                left.equals(right) ? " — the two are one JavaType" : "",
                                basis(unfaithful, pair[0], pair[1]),
                                pair[0], describe(left), pair[1], describe(right)));
            }
        }

        for (Iterator<String> keys = golden.get("assignable").fieldNames(); keys.hasNext(); ) {
            String key = keys.next();
            String[] pair = key.split("->", 2);
            JavaType from = types.get(pair[0]);
            JavaType to = types.get(pair[1]);
            if (from == null || to == null) {
                continue;
            }
            boolean goSays = golden.get("assignable").get(key).asBoolean();
            if (TypeUtils.isAssignableTo(to, from) != goSays) {
                divergences.add("  %s — go %s it, the model %s it%s%n      from %s %s%n      to   %s %s"
                        .formatted(key, goSays ? "accepts" : "rejects", goSays ? "rejects" : "accepts",
                                basis(unfaithful, pair[0], pair[1]),
                                pair[0], describe(from), pair[1], describe(to)));
            }
        }

        for (Iterator<String> keys = golden.get("nilAssignable").fieldNames(); keys.hasNext(); ) {
            String name = keys.next();
            JavaType declared = types.get(name);
            if (declared == null) {
                continue;
            }
            boolean goSays = golden.get("nilAssignable").get(name).asBoolean();
            // Java's null type is below every reference type; Go admits nil for a pointer, slice,
            // map, channel, function and interface and refuses it everywhere else.
            if (TypeUtils.isAssignableTo(declared, JavaType.Primitive.Null) != goSays) {
                divergences.add("  nil %s a value of %s to go, %s to the model%s%n      %s %s"
                        .formatted(goSays ? "is" : "is not", name, goSays ? "is not" : "is",
                                basis(unfaithful, name), name, describe(declared)));
            }
        }

        for (Iterator<String> keys = golden.get("resolves").fieldNames(); keys.hasNext(); ) {
            String key = keys.next();
            int dot = key.lastIndexOf('.');
            JavaType receiver = types.get(key.substring(0, dot));
            if (receiver == null) {
                continue;
            }
            String goOwner = golden.get("resolves").get(key).asText();
            String modelOwner = resolveOwner(receiver, key.substring(dot + 1));
            if (!modelOwner.equals(goOwner)) {
                divergences.add("  %s resolves to %s for go, %s for the model%n      receiver %s"
                        .formatted(key, named(goOwner), named(modelOwner), describe(receiver)));
            }
        }

        JsonNode locals = golden.get("locals");
        if (locals != null) {
            for (Iterator<String> keys = locals.fieldNames(); keys.hasNext(); ) {
                String name = keys.next();
                String declaration = locals.get(name).asText();
                JavaType bound = types.get(name);
                JavaType expected = types.get(declaration);
                if (bound == null) {
                    divergences.add(("  the binding %s carries no type for the model, where go "
                                     + "gives it the type of %s").formatted(name, declaration));
                } else if (expected != null && !TypeUtils.isOfType(bound, expected)) {
                    divergences.add("  the binding %s has the type of %s to go, a different type to the "
                                    + "model%n      %s %s%n      %s %s"
                            .formatted(name, declaration, name, describe(bound),
                                    declaration, describe(expected)));
                }
            }
        }

        // What FindTypes and ChangeType reach a type through. The pattern is go's own fully
        // qualified name, which is what a recipe author writes after reading the source rather than
        // the model; where the model stores the type under another name, no pattern a reader could
        // write reaches it.
        JsonNode names = golden.get("names");
        if (names != null) {
            for (Iterator<String> keys = names.fieldNames(); keys.hasNext(); ) {
                String name = keys.next();
                String qualified = names.get(name).asText();
                JavaType stored = types.get(name);
                if (stored == null || qualified.isEmpty()) {
                    continue;
                }
                if (!new TypeMatcher(qualified).matches(stored)) {
                    divergences.add(("  a TypeMatcher on go's name for %s reaches nothing: %s%n"
                                     + "      stored as %s").formatted(name, qualified,
                            describe(stored)));
                }
            }
        }

        // What a recipe reaches a method through. The pattern is built from go's own name for the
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
                JavaType receiver = types.get(key.substring(0, dot));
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
                    divergences.add(("  a MethodMatcher on go's names reaches no method: %s%n"
                                     + "      stored as %s").formatted(pattern, stored));
                }
            }
        }

        // What each declaration's type holds. A shape says a kind and an arity and nothing about
        // contents, so a []int stored as a []string agrees on shape; each component is therefore
        // named by a declaration identical to it, as a local binding is.
        JsonNode components = golden.get("components");
        if (components != null) {
            for (Iterator<String> keys = components.fieldNames(); keys.hasNext(); ) {
                String name = keys.next();
                JavaType stored = types.get(name);
                if (stored == null) {
                    continue;
                }
                JsonNode expectedParts = components.get(name);
                List<JavaType> actualParts = componentsOf(stored);
                if (expectedParts.size() != actualParts.size()) {
                    divergences.add(("  %s holds %d component types to go and %d to the model%n"
                                     + "      stored as %s").formatted(name, expectedParts.size(),
                            actualParts.size(), describe(stored)));
                    continue;
                }
                for (int index = 0; index < expectedParts.size(); index++) {
                    String named = expectedParts.get(index).asText();
                    if (named.isEmpty()) {
                        continue;
                    }
                    JavaType expected = types.get(named);
                    JavaType actual = actualParts.get(index);
                    if (expected != null && !TypeUtils.isOfType(expected, actual)) {
                        divergences.add(("  component %d of %s is the type of %s to go, another "
                                         + "type to the model%n      holds %s%n      %s is %s")
                                .formatted(index, name, named, describe(actual), named,
                                        describe(expected)));
                    }
                }
            }
        }

        assertThat(divergences)
                .as("%s: the model and go/types answer differently about %s%n%s",
                        golden.get("feature").asText(), caseName, String.join("\n", divergences))
                .isEmpty();
    }

    /**
     * @return The fully qualified name of the type declaring what the member resolves to on this
     * receiver, or the empty string when nothing does, matching how a golden records a selector the
     * compiler refuses.
     * <p>
     * The search is by name alone. Go has no overloading, so a selector names at most one method of
     * a type and {@code types.LookupFieldOrMethod} takes no signature; comparing against
     * {@link TypeUtils#findDeclaredMethod}, which matches Java's overloads by argument type, would
     * report every method that takes a parameter as unresolvable.
     */
    private static String resolveOwner(JavaType receiver, String member) {
        return receiver instanceof JavaType.FullyQualified ?
                ownerOfMemberNamed((JavaType.FullyQualified) receiver, member,
                        Collections.newSetFromMap(new IdentityHashMap<>())) :
                "";
    }

    private static String ownerOfMemberNamed(JavaType.@Nullable FullyQualified type, String member,
                                             Set<JavaType.FullyQualified> seen) {
        // A Go tree's type graph can be cyclic where Java's cannot, so a walk that does not record
        // where it has been need not terminate.
        if (type == null || !seen.add(type)) {
            return "";
        }
        for (JavaType.Method method : type.getMethods()) {
            if (method.getName().equals(member)) {
                return method.getDeclaringType() == null ? "" :
                        method.getDeclaringType().getFullyQualifiedName();
            }
        }
        // Go's lookup finds a field or a method under one name, and a struct embeds mainly to
        // promote fields, so a search over methods alone would answer nothing for the commoner case.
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
     * Which stored shapes can faithfully carry a Go kind. Stated as a correspondence rather than by
     * pre-mapping Go's kinds into the model's vocabulary, because a kind the model has no node for
     * has to register as a difference: a map or a channel flattened into a featureless class would
     * otherwise report agreement precisely where the kind was lost.
     * <p>
     * Faithful here means the parse reached the node intended for the construct, not that nothing
     * was lost inside it. The model has one array node for both a Go slice and a Go array, so a
     * source mixing them is faithful by this test and collapsed by the identity facts, which is
     * where that loss is visible instead.
     */
    private static final Map<String, Set<String>> CARRIES = Map.of(
            "named", Set.of("class"),
            "basic", Set.of("class", "primitive"),
            "interface", Set.of("class"),
            "struct", Set.of("class"),
            "slice", Set.of("array"),
            "array", Set.of("array"),
            "func", Set.of("method", "class"),
            "type-parameter", Set.of("type-variable"));

    private static boolean carries(String goKind, String modelShape) {
        if (goKind.startsWith("parameterized/")) {
            return goKind.equals(modelShape);
        }
        // A pointer, a map and a channel have no node, so nothing stored can carry them.
        return CARRIES.getOrDefault(goKind, Set.of()).contains(modelShape);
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

    private static Map<String, JavaType> typesIn(String source) {
        SourceFile cu = GolangParser.builder().build()
                .parse(new InMemoryExecutionContext(), source)
                .findFirst().orElseThrow();
        Map<String, JavaType> types = new HashMap<>();
        new GolangVisitor<Integer>() {
            @Override
            public J visitIdentifier(J.Identifier ident, Integer p) {
                if (ident.getType() != null) {
                    types.putIfAbsent(ident.getSimpleName(), ident.getType());
                }
                return super.visitIdentifier(ident, p);
            }
        }.visit(cu, 0);
        return types;
    }
}
