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
import org.jetbrains.kotlin.fir.declarations.FirCallableDeclaration;
import org.jetbrains.kotlin.fir.declarations.FirClass;
import org.jetbrains.kotlin.fir.declarations.FirConstructor;
import org.jetbrains.kotlin.fir.resolve.providers.FirSymbolProviderKt;
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol;
import org.jetbrains.kotlin.fir.types.ConeClassLikeType;
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef;
import org.jetbrains.kotlin.fir.types.FirTypeRef;
import org.jetbrains.kotlin.name.ClassId;
import org.jetbrains.kotlin.fir.declarations.FirDeclaration;
import org.jetbrains.kotlin.fir.declarations.FirFile;
import org.jetbrains.kotlin.fir.declarations.FirProperty;
import org.jetbrains.kotlin.fir.types.ConeInferenceContext;
import org.jetbrains.kotlin.fir.types.ConeFlexibleType;
import org.jetbrains.kotlin.fir.types.ConeIntersectionType;
import org.jetbrains.kotlin.fir.types.ConeTypeParameterType;
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection;
import org.jetbrains.kotlin.fir.types.ConeTypeProjection;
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
import org.jspecify.annotations.Nullable;
import org.openrewrite.java.TypeMatcher;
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
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.Collections;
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
            Set<String> members = new LinkedHashSet<>();
            ConeInferenceContext context = compilerTypes(text, name, disposable, compiler, members);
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

            // The stored type's own shape, asked without a predicate, so that a divergence caused
            // by the parse recording the wrong type is separable from one caused by the relation
            // applying a rule the language does not have.
            Set<String> unfaithful = new LinkedHashSet<>();
            for (Map.Entry<String, ConeKotlinType> each : compiler.entrySet()) {
                JavaType modelType = model.get(each.getKey());
                if (modelType == null) {
                    continue;
                }
                String compilerShape = shapeOf(each.getValue(), context, nullTypeOf(context));
                String modelShape = shapeOf(modelType);
                if (!compilerShape.equals(modelShape)) {
                    unfaithful.add(each.getKey());
                    divergences.add("  %s has the shape %s to the compiler, %s to the model%n      %s %s"
                            .formatted(each.getKey(), compilerShape, modelShape, each.getKey(),
                                    describe(modelType)));
                }
            }

            // Whether null is a value of each type. Kotlin's type of null is Nothing?, so the
            // question is subtyping like any other; Java just admits null into every reference
            // type, which covers a different set.
            ConeKotlinType nullType = nullTypeOf(context);
            for (Map.Entry<String, ConeKotlinType> each : compiler.entrySet()) {
                JavaType modelType = model.get(each.getKey());
                if (modelType == null) {
                    continue;
                }
                boolean compilerSays = AbstractTypeChecker.INSTANCE.isSubtypeOf(
                        context, nullType, each.getValue(), false);
                if (TypeUtils.isAssignableTo(modelType, JavaType.Primitive.Null) != compilerSays) {
                    divergences.add("  null %s a value of %s to the compiler, %s to the model%s%n      %s %s"
                            .formatted(compilerSays ? "is" : "is not", each.getKey(),
                                    compilerSays ? "is not" : "is",
                                    basis(unfaithful, each.getKey()),
                                    each.getKey(), describe(modelType)));
                }
            }

            // Which type declares the member a name reaches. Two supertypes can declare the same
            // member at the same type, so the owner is a fact the type facts cannot stand in for.
            for (Map.Entry<String, ConeKotlinType> each : compiler.entrySet()) {
                JavaType modelType = model.get(each.getKey());
                if (modelType == null) {
                    continue;
                }
                for (String member : members) {
                    String compilerOwner = ownerOfMemberNamed(each.getValue(), member,
                            context.getSession(), new HashSet<>());
                    String modelOwner = modelType instanceof JavaType.FullyQualified ?
                            ownerOfModelMemberNamed((JavaType.FullyQualified) modelType, member,
                                    Collections.newSetFromMap(new IdentityHashMap<>())) : "";
                    if (!modelOwner.equals(compilerOwner)) {
                        divergences.add("  %s.%s resolves to %s for the compiler, %s for the model%n      receiver %s"
                                .formatted(each.getKey(), member, named(compilerOwner),
                                        named(modelOwner), describe(modelType)));
                    }
                }
            }

            // What FindTypes and ChangeType reach a type through. The pattern is the compiler's
            // own fully qualified name, which is what a recipe author writes after reading the
            // language; where the model stores the type under another name, no pattern a reader of
            // the source could write reaches it.
            for (Map.Entry<String, ConeKotlinType> each : compiler.entrySet()) {
                JavaType stored = model.get(each.getKey());
                if (stored == null || !(each.getValue() instanceof ConeClassLikeType)) {
                    continue;
                }
                String compilerName = ((ConeClassLikeType) each.getValue()).getLookupTag()
                        .getClassId().asFqNameString();
                if (!new TypeMatcher(compilerName).matches(stored)) {
                    divergences.add(("  a TypeMatcher on the compiler's name for %s reaches "
                                     + "nothing: %s%n      stored as %s, whose own name is %s")
                            .formatted(each.getKey(), compilerName, describe(stored),
                                    stored instanceof JavaType.FullyQualified ?
                                            ((JavaType.FullyQualified) stored)
                                                    .getFullyQualifiedName() : "none"));
                }
            }

            // What each declaration's type holds. A shape says a kind and an arity and nothing
            // about contents, so a List<String> stored as a List<Any> agrees on both; each
            // component is therefore named by a declaration the compiler calls the same type.
            for (Map.Entry<String, ConeKotlinType> each : compiler.entrySet()) {
                JavaType stored = model.get(each.getKey());
                if (stored == null) {
                    continue;
                }
                List<ConeKotlinType> compilerParts = componentsOf(each.getValue());
                List<JavaType> modelParts = componentsOf(stored);
                if (compilerParts.isEmpty()) {
                    continue;
                }
                if (compilerParts.size() != modelParts.size()) {
                    divergences.add(("  %s holds %d component types to the compiler and %d to the "
                                     + "model%n      stored as %s").formatted(each.getKey(),
                            compilerParts.size(), modelParts.size(), describe(stored)));
                    continue;
                }
                int nameable = 0;
                int compared = 0;
                for (int index = 0; index < compilerParts.size(); index++) {
                    String named = null;
                    for (Map.Entry<String, ConeKotlinType> candidate : compiler.entrySet()) {
                        if (AbstractTypeChecker.INSTANCE.equalTypes(context, compilerParts.get(index),
                                candidate.getValue(), false, false)) {
                            named = candidate.getKey();
                            break;
                        }
                    }
                    if (named == null) {
                        continue;
                    }
                    nameable++;
                    JavaType expected = model.get(named);
                    if (expected == null) {
                        continue;
                    }
                    compared++;
                    if (!TypeUtils.isOfType(expected, modelParts.get(index))) {
                        divergences.add(("  component %d of %s is the type of %s to the compiler, "
                                         + "another type to the model%n      holds %s%n      %s is %s")
                                .formatted(index, each.getKey(), named,
                                        describe(modelParts.get(index)), named, describe(expected)));
                    }
                }
                if (compared == 0) {
                    divergences.add(("  %s holds component types that no declaration names, so "
                                     + "none could be compared — the source needs a declaration "
                                     + "of each").formatted(each.getKey()));
                }
            }

            // What a member declares it throws. Kotlin has no checked exceptions: @Throws writes
            // a throws clause into the JVM signature so Java callers can catch, and changes
            // nothing about the Kotlin type — no Kotlin caller is obliged to handle it. The
            // compiler's own view is the annotation's presence; the model's is whatever it stored
            // on the method. Where the model records an exception, a recipe reading it learns a
            // checkedness the language does not have.
            for (Map.Entry<String, ConeKotlinType> each : compiler.entrySet()) {
                JavaType modelType = model.get(each.getKey());
                if (!(modelType instanceof JavaType.FullyQualified)) {
                    continue;
                }
                for (String member : members) {
                    for (JavaType.Method method : modelMethodsNamed(
                            (JavaType.FullyQualified) modelType, member,
                            Collections.newSetFromMap(new IdentityHashMap<>()))) {
                        List<String> thrown = new ArrayList<>();
                        for (JavaType each2 : method.getThrownExceptions()) {
                            if (each2 instanceof JavaType.FullyQualified) {
                                thrown.add(((JavaType.FullyQualified) each2).getFullyQualifiedName());
                            }
                        }
                        if (!thrown.isEmpty()) {
                            divergences.add(("  %s.%s is recorded as throwing %s, which is a "
                                             + "checkedness Kotlin does not have — @Throws writes a "
                                             + "JVM signature and obliges no Kotlin caller")
                                    .formatted(each.getKey(), member, thrown));
                        }
                    }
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
                            divergences.add("  %s|%s are %s to the compiler, %s to the model%s%n      %s %s%n      %s %s"
                                    .formatted(left, right, same(compilerSays), same(!compilerSays),
                                            basis(unfaithful, left, right),
                                            left, describe(modelLeft), right, describe(modelRight)));
                        }
                    }
                    if (i != j) {
                        boolean compilerSays = AbstractTypeChecker.INSTANCE.isSubtypeOf(
                                context, compiler.get(left), compiler.get(right), false);
                        if (TypeUtils.isAssignableTo(modelRight, modelLeft) != compilerSays) {
                            divergences.add("  %s->%s — the compiler %s it, the model %s it%s%n      from %s %s%n      to   %s %s"
                                    .formatted(left, right,
                                            compilerSays ? "accepts" : "rejects",
                                            compilerSays ? "rejects" : "accepts",
                                            basis(unfaithful, left, right),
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
                                                      Map<String, ConeKotlinType> into,
                                                      Set<String> members) {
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
        members.addAll(memberNamesOf(file));
        return TypeComponentsKt.getTypeContext(session);
    }

    /**
     * @return Kotlin's type of null, which is {@code Nothing?} and so takes part in subtyping like
     * any other type, where Java has no such type and only admits null as a value.
     */
    private static ConeKotlinType nullTypeOf(ConeInferenceContext context) {
        return FirTypeUtilsKt.getConeType(context.getSession().getBuiltinTypes().getNullableNothingType());
    }

    /**
     * A type's kind, type-argument count and nullability, in a vocabulary both sides can state.
     * Deliberately not its name: naming conventions differ between a compiler and the model even
     * where both are right. Nullability belongs here because it decides which values a type admits,
     * and the model has no slot for it — so a nullable Kotlin type cannot be stored faithfully, and
     * saying so is the point rather than a nuisance.
     */
    private static String shapeOf(ConeKotlinType type, ConeInferenceContext context,
                                  ConeKotlinType nullType) {
        // Nullability is read by asking the compiler whether its own type admits null, rather than
        // through a flag: Nothing? is a subtype of exactly the types that admit it. The model has
        // no slot for the answer either way, which is what makes a nullable type unstorable.
        String nullability = AbstractTypeChecker.INSTANCE.isSubtypeOf(context, nullType, type, false) ?
                "?" : "";
        if (type instanceof ConeTypeParameterType) {
            return "type-variable" + nullability;
        }
        if (type instanceof ConeIntersectionType) {
            return "intersection" + nullability;
        }
        if (type instanceof ConeFlexibleType) {
            return "flexible" + nullability;
        }
        if (type instanceof ConeClassLikeType) {
            int arity = ((ConeClassLikeType) type).getTypeArguments().length;
            return (arity == 0 ? "class" : "parameterized/" + arity) + nullability;
        }
        return "other" + nullability;
    }

    private static String shapeOf(JavaType type) {
        if (type instanceof JavaType.Parameterized) {
            return "parameterized/" + ((JavaType.Parameterized) type).getTypeParameters().size();
        }
        if (type instanceof JavaType.Array) {
            return "array";
        }
        if (type instanceof JavaType.GenericTypeVariable) {
            return "?".equals(((JavaType.GenericTypeVariable) type).getName()) ?
                    "wildcard" : "type-variable";
        }
        if (type instanceof JavaType.Primitive) {
            return type == JavaType.Primitive.Null ? "null" :
                    type == JavaType.Primitive.Void ? "void" : "primitive";
        }
        if (type instanceof JavaType.Intersection) {
            return "intersection";
        }
        if (type instanceof JavaType.Class) {
            return "class";
        }
        return "other";
    }

    /**
     * Whether a predicate's divergence rests on a type the parse recorded faithfully. Where it does
     * not, the predicate was asked about the wrong type and its answer says nothing about the rule;
     * where it does, the rule itself is what differs, and no mapper can reach it.
     */
    private static String basis(Set<String> unfaithful, String... operands) {
        for (String operand : operands) {
            if (unfaithful.contains(operand)) {
                return " [stored type unfaithful]";
            }
        }
        return " [stored type faithful]";
    }

    /** What a type holds: its type arguments, with a star projection skipped as unnameable. */
    private static List<ConeKotlinType> componentsOf(ConeKotlinType type) {
        if (!(type instanceof ConeClassLikeType)) {
            return List.of();
        }
        List<ConeKotlinType> parts = new ArrayList<>();
        for (ConeTypeProjection projection : ((ConeClassLikeType) type).getTypeArguments()) {
            if (projection instanceof ConeKotlinType) {
                parts.add((ConeKotlinType) projection);
            } else if (projection instanceof ConeKotlinTypeProjection) {
                parts.add(((ConeKotlinTypeProjection) projection).getType());
            } else {
                return List.of();
            }
        }
        return parts;
    }

    private static List<JavaType> componentsOf(JavaType type) {
        if (type instanceof JavaType.Parameterized) {
            return new ArrayList<>(((JavaType.Parameterized) type).getTypeParameters());
        }
        if (type instanceof JavaType.Array) {
            return List.of(((JavaType.Array) type).getElemType());
        }
        return List.of();
    }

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

    /**
     * @return The fully qualified name of the classifier declaring the member of this name
     * reachable on the receiver, or the empty string when none is. The search is by name alone:
     * which overload a call selects is a question about the call, not about the type.
     */
    private static String ownerOfMemberNamed(@Nullable ConeKotlinType type, String member,
                                             FirSession session, Set<ClassId> seen) {
        if (!(type instanceof ConeClassLikeType)) {
            return "";
        }
        ClassId id = ((ConeClassLikeType) type).getLookupTag().getClassId();
        if (!seen.add(id)) {
            return "";
        }
        FirClassLikeSymbol<?> symbol =
                FirSymbolProviderKt.getSymbolProvider(session).getClassLikeSymbolByClassId(id);
        if (!(symbol instanceof FirClassSymbol)) {
            return "";
        }
        FirClass declaring = (FirClass) ((FirClassSymbol<?>) symbol).getFir();
        for (FirDeclaration declaration : declaring.getDeclarations()) {
            if (declaration instanceof FirCallableDeclaration && !(declaration instanceof FirConstructor) &&
                member.equals(((FirCallableDeclaration) declaration).getSymbol()
                        .getCallableId().getCallableName().asString())) {
                return id.asFqNameString();
            }
        }
        for (FirTypeRef supertype : declaring.getSuperTypeRefs()) {
            if (!(supertype instanceof FirResolvedTypeRef)) {
                continue;
            }
            String owner = ownerOfMemberNamed(((FirResolvedTypeRef) supertype).getConeType(), member,
                    session, seen);
            if (!owner.isEmpty()) {
                return owner;
            }
        }
        return "";
    }

    /**
     * @return Every member name any classifier in this source declares. A name is enough: the
     * question asked of it is which type declares it, not which signature a call would select.
     */
    private static Set<String> memberNamesOf(FirFile file) {
        Set<String> members = new LinkedHashSet<>();
        for (FirDeclaration declaration : file.getDeclarations()) {
            if (declaration instanceof FirClass) {
                for (FirDeclaration member : ((FirClass) declaration).getDeclarations()) {
                    // A constructor is not a member a name reaches: Kotlin gives it the class's
                    // own name as its callable name rather than a marker like <init>, so it would
                    // otherwise be counted as a member and found on nothing.
                    if (member instanceof FirCallableDeclaration && !(member instanceof FirConstructor)) {
                        String memberName = ((FirCallableDeclaration) member).getSymbol()
                                .getCallableId().getCallableName().asString();
                        // A delegate the compiler synthesises for `by` is not a member any source
                        // names, so no model is wrong for not recording it.
                        if (!memberName.startsWith("$$")) {
                            members.add(memberName);
                        }
                    }
                }
            }
        }
        return members;
    }

    /**
     * The model's answer to the same question, walked by name over the hierarchy a
     * {@link JavaType.FullyQualified} records.
     */
    private static String ownerOfModelMemberNamed(JavaType.@Nullable FullyQualified type,
                                                  String member, Set<JavaType.FullyQualified> seen) {
        if (type == null || !seen.add(type)) {
            return "";
        }
        for (JavaType.Variable field : type.getMembers()) {
            if (field.getName().equals(member)) {
                return type.getFullyQualifiedName();
            }
        }
        for (JavaType.Method method : type.getMethods()) {
            if (method.getName().equals(member)) {
                return type.getFullyQualifiedName();
            }
        }
        String owner = ownerOfModelMemberNamed(type.getSupertype(), member, seen);
        if (!owner.isEmpty()) {
            return owner;
        }
        for (JavaType.FullyQualified each : type.getInterfaces()) {
            owner = ownerOfModelMemberNamed(each, member, seen);
            if (!owner.isEmpty()) {
                return owner;
            }
        }
        return "";
    }

    private static String named(String owner) {
        return owner.isEmpty() ? "nothing" : owner;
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
