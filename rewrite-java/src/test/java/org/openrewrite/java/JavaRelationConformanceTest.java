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
package org.openrewrite.java;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.Trees;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.openrewrite.SourceFile;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.TypeMatcher;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Types;
import javax.tools.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The control column. Java is the one language whose rules the model's relation already is, so the
 * model and javac must agree about every source here. A divergence is not a difference between
 * languages — there is no second language — but a defect in the model's Java support or in this
 * harness, and it calibrates every other column: a corpus that manufactures divergences would
 * manufacture them here too.
 * <p>
 * The questions are the ones the other columns ask, through
 * {@link Types} rather than a cached oracle, since javac and the model run in the same process.
 */
class JavaRelationConformanceTest {

    private static final String CELL_HEADER = "// cells:";

    private static final Path CORPUS = Path.of("src/test/resources/testdata/relation-conformance");

    private static final Path MATRIX = Path.of("../doc/type-conformance-cells.tsv");

    /**
     * Every capability the matrix marks Java as having is claimed by a source here, and every cell
     * a source claims is one the matrix says Java has. Holding the two against each other is what
     * keeps the column honest: a cell no source claims cannot be reported as covered, and a source
     * cannot claim a capability Java does not have.
     */
    @org.junit.jupiter.api.Test
    void everyCapabilityIsAccountedFor() throws IOException {
        Set<String> present = new LinkedHashSet<>();
        List<String> matrix = Files.readAllLines(MATRIX);
        String[] header = matrix.get(0).split("\t");
        int column = Arrays.asList(header).indexOf("Java");
        assertThat(column).as("the matrix has a Java column").isNotNegative();
        for (String row : matrix.subList(1, matrix.size())) {
            String[] cells = row.split("\t");
            if (cells.length > column && "present".equals(cells[column])) {
                present.add(cells[0]);
            }
        }

        Set<String> claimed = new LinkedHashSet<>();
        try (Stream<Path> sources = Files.list(CORPUS)) {
            for (Path source : sources.filter(p -> p.toString().endsWith(".java")).toList()) {
                for (String line : Files.readAllLines(source)) {
                    if (line.startsWith(CELL_HEADER)) {
                        claimed.add(line.substring(CELL_HEADER.length()).trim());
                    } else if (!line.isBlank() && !line.startsWith("//")) {
                        break;
                    }
                }
            }
        }

        assertThat(claimed).as("no source claims a capability the matrix says Java does not have")
                .isSubsetOf(present);
        assertThat(present).as("every capability Java has is claimed by a source")
                .isSubsetOf(claimed);
    }

    @TestFactory
    Stream<DynamicTest> theModelAgreesWithJavacAboutEverySource() throws IOException {
        try (Stream<Path> sources = Files.list(CORPUS)) {
            return sources.filter(path -> path.toString().endsWith(".java"))
                    .sorted()
                    .map(path -> DynamicTest.dynamicTest(
                            path.getFileName().toString().replace(".java", ""),
                            () -> assertCase(path)))
                    .toList().stream();
        }
    }

    private void assertCase(Path source) throws IOException {
        String text = Files.readString(source);
        String name = source.getFileName().toString();
        List<String> divergences = new ArrayList<>();

        Compiled compiled = compile(text, name);
        Map<String, JavaType> model = modelTypes(text, name);

        assertThat(compiled.declarations.keySet())
                .as("%s declares at least two things for the relation to be asked about", name)
                .hasSizeGreaterThan(1);
        assertThat(compiled.errors)
                .as("%s compiles, so the questions asked of it are about types and not about errors", name)
                .isEmpty();

        for (String declaration : compiled.declarations.keySet()) {
            if (!model.containsKey(declaration)) {
                divergences.add("  %s — the model gives this declaration no type to ask about"
                        .formatted(declaration));
            }
        }

        // The stored type's own shape, asked without a predicate. A declaration whose shape
        // differs is one the parse did not record faithfully, so a predicate asked about it was
        // asked about the wrong type; a declaration whose shape agrees and whose answers still
        // differ is the relation applying a rule the language does not have. Which of the two a
        // divergence is cannot be read off the divergence itself, so every operand's shape is
        // resolved first and the predicate divergences are tagged with it below.
        Set<String> unfaithful = new LinkedHashSet<>();
        for (Map.Entry<String, TypeMirror> each : compiled.declarations.entrySet()) {
            JavaType modelType = model.get(each.getKey());
            if (modelType == null) {
                continue;
            }
            String javacShape = shapeOf(each.getValue());
            String modelShape = shapeOf(modelType);
            if (!javacShape.equals(modelShape)) {
                unfaithful.add(each.getKey());
                divergences.add("  %s has the shape %s to javac, %s to the model%n      %s %s"
                        .formatted(each.getKey(), javacShape, modelShape, each.getKey(),
                                describe(modelType)));
            }
        }

        TypeMirror nullType = compiled.types.getNullType();
        for (Map.Entry<String, TypeMirror> each : compiled.declarations.entrySet()) {
            JavaType modelType = model.get(each.getKey());
            if (modelType == null) {
                continue;
            }
            boolean javacSays = compiled.types.isAssignable(nullType, each.getValue());
            if (TypeUtils.isAssignableTo(modelType, JavaType.Primitive.Null) != javacSays) {
                divergences.add("  null %s a value of %s to javac, %s to the model%s%n      %s %s"
                        .formatted(javacSays ? "is" : "is not", each.getKey(),
                                javacSays ? "is not" : "is", basis(unfaithful, each.getKey()),
                                each.getKey(), describe(modelType)));
            }
        }

        List<String> names = new ArrayList<>(compiled.declarations.keySet());
        for (int i = 0; i < names.size(); i++) {
            for (int j = 0; j < names.size(); j++) {
                String left = names.get(i);
                String right = names.get(j);
                JavaType modelLeft = model.get(left);
                JavaType modelRight = model.get(right);
                if (modelLeft == null || modelRight == null) {
                    continue;
                }
                TypeMirror javacLeft = compiled.declarations.get(left);
                TypeMirror javacRight = compiled.declarations.get(right);
                if (i < j) {
                    boolean javacSays = compiled.types.isSameType(javacLeft, javacRight);
                    if (TypeUtils.isOfType(modelLeft, modelRight) != javacSays) {
                        divergences.add("  %s|%s are %s to javac, %s to the model%s%n      %s %s%n      %s %s"
                                .formatted(left, right, same(javacSays), same(!javacSays),
                                        basis(unfaithful, left, right),
                                        left, describe(modelLeft), right, describe(modelRight)));
                    }
                }
                if (i != j) {
                    boolean javacSays = compiled.types.isAssignable(javacLeft, javacRight);
                    if (TypeUtils.isAssignableTo(modelRight, modelLeft) != javacSays) {
                        divergences.add("  %s->%s — javac %s it, the model %s it%s%n      from %s %s%n      to   %s %s"
                                .formatted(left, right,
                                        javacSays ? "accepts" : "rejects",
                                        javacSays ? "rejects" : "accepts",
                                        basis(unfaithful, left, right),
                                        left, describe(modelLeft), right, describe(modelRight)));
                    }
                }
            }
        }

        for (Map.Entry<String, TypeMirror> each : compiled.declarations.entrySet()) {
            JavaType modelType = model.get(each.getKey());
            if (modelType == null) {
                continue;
            }
            for (String member : compiled.members) {
                String javacOwner = ownerOfMemberNamed(each.getValue(), member, compiled.types,
                        new HashSet<>());
                String modelOwner = modelType instanceof JavaType.FullyQualified ?
                        ownerOfModelMemberNamed((JavaType.FullyQualified) modelType, member,
                                Collections.newSetFromMap(new IdentityHashMap<>())) : "";
                if (!modelOwner.equals(javacOwner)) {
                    divergences.add("  %s.%s resolves to %s for javac, %s for the model%n      receiver %s"
                            .formatted(each.getKey(), member, named(javacOwner), named(modelOwner),
                                    describe(modelType)));
                }

                // What a member declares it throws. Java is the only one of the languages whose
                // checked exceptions are part of a signature the relation can be asked about, so
                // this question exists in no other column.
                List<String> javacThrows = thrownByMemberNamed(each.getValue(), member,
                        compiled.types, new HashSet<>());
                List<String> modelThrows = modelType instanceof JavaType.FullyQualified ?
                        thrownByModelMemberNamed((JavaType.FullyQualified) modelType, member,
                                Collections.newSetFromMap(new IdentityHashMap<>())) : List.of();
                if (!javacThrows.equals(modelThrows)) {
                    divergences.add("  %s.%s throws %s to javac, %s to the model"
                            .formatted(each.getKey(), member,
                                    javacThrows.isEmpty() ? "nothing" : javacThrows,
                                    modelThrows.isEmpty() ? "nothing" : modelThrows));
                }
            }
        }

        // A field cannot be `var`, so an inferred narrowing is observable only on a local, as in
        // the C# column. The binding is named by a declaration it is identical to rather than
        // written out, so the comparison stays off type notation.
        for (Map.Entry<String, String> each : compiled.locals.entrySet()) {
            JavaType bound = model.get(each.getKey());
            JavaType expected = model.get(each.getValue());
            if (bound == null) {
                divergences.add(("  the binding %s carries no type for the model, where javac "
                                 + "gives it the type of %s").formatted(each.getKey(), each.getValue()));
            } else if (expected != null && !TypeUtils.isOfType(bound, expected)) {
                divergences.add("  the binding %s has the type of %s to javac, a different type to "
                                + "the model%n      %s %s%n      %s %s"
                        .formatted(each.getKey(), each.getValue(), each.getKey(), describe(bound),
                                each.getValue(), describe(expected)));
            }
        }


        // What a recipe actually calls. A MethodMatcher pattern is built from javac's own names for
        // the owner, the method and its parameters — which is what a recipe author writes, reading
        // the language rather than the model — and then asked to match the model's method. The
        // exact pattern and a loose one are both asked, so a failure says which part is wrong: if
        // `(..)` matches and the signature does not, the parameter types are wrong; if neither
        // matches, the owner or the name is.
        //
        // This is the one question with no compiler to disagree with, since MethodMatcher is the
        // model's own API. The oracle is the compiler's names, and the claim under test is that a
        // pattern written from them reaches the method they name.
        for (Map.Entry<String, TypeMirror> each : compiled.declarations.entrySet()) {
            JavaType modelType = model.get(each.getKey());
            if (!(modelType instanceof JavaType.FullyQualified) ||
                each.getValue().getKind() != TypeKind.DECLARED) {
                continue;
            }
            TypeElement element = (TypeElement) ((DeclaredType) each.getValue()).asElement();
            for (ExecutableElement method : ElementFilter.methodsIn(element.getEnclosedElements())) {
                String selector = method.getSimpleName().toString();
                // Every stored method of the name, not the first: a name can be overloaded, and a
                // pattern for one overload asked about another would report a difference that is
                // only a mismatch of which overload was looked at.
                List<JavaType.Method> stored = modelMethodsNamed(
                        (JavaType.FullyQualified) modelType, selector,
                        Collections.newSetFromMap(new IdentityHashMap<>()));
                if (stored.isEmpty()) {
                    continue;
                }
                String owner = element.getQualifiedName().toString();
                List<String> parameters = new ArrayList<>();
                // A pattern cannot name a type variable: MethodMatcher's syntax has no spelling for
                // one, and erasing it to its bound would name a different type. So the signature of
                // a generic method is not expressible, and only the loose form is asked of it —
                // which is why the project's own recipes reach such a method with `(..)`.
                boolean signatureExpressible = true;
                for (VariableElement parameter : method.getParameters()) {
                    if (mentionsTypeVariable(parameter.asType())) {
                        signatureExpressible = false;
                        break;
                    }
                    parameters.add(patternNameOf(parameter.asType(), compiled.types));
                }
                String exact = "%s %s(%s)".formatted(owner, selector,
                        String.join(", ", parameters));
                String loose = "%s %s(..)".formatted(owner, selector);
                MethodMatcher exactMatcher = new MethodMatcher(exact);
                MethodMatcher looseMatcher = new MethodMatcher(loose);
                boolean exactMatches = stored.stream().anyMatch(exactMatcher::matches);
                boolean looseMatches = stored.stream().anyMatch(looseMatcher::matches);
                if (!looseMatches) {
                    divergences.add(("  a matcher written from javac's names reaches no method: "
                                     + "%s%n      stored as %s").formatted(loose, stored));
                } else if (signatureExpressible && !exactMatches) {
                    divergences.add(("  a matcher reaches %s by name but no overload by signature: "
                                     + "%s%n      stored as %s").formatted(selector, exact, stored));
                }
            }
        }


        // What FindTypes and ChangeType reach a type through. A TypeMatcher pattern is the
        // compiler's own fully qualified name for the type, which is what a recipe author writes
        // after reading the language rather than the model. Where the model stores the type under
        // another name, no pattern a reader of the source could write reaches it.
        for (Map.Entry<String, TypeMirror> each : compiled.declarations.entrySet()) {
            JavaType stored = model.get(each.getKey());
            if (stored == null || each.getValue().getKind() != TypeKind.DECLARED) {
                continue;
            }
            String javacName = ((TypeElement) ((DeclaredType) compiled.types.erasure(each.getValue()))
                    .asElement()).getQualifiedName().toString();
            if (!new TypeMatcher(javacName).matches(stored)) {
                divergences.add(("  a TypeMatcher on javac's name for %s reaches nothing: %s%n"
                                 + "      stored as %s").formatted(each.getKey(), javacName,
                        describe(stored)));
            }
        }


        // A shape says a type's kind and arity, which is enough to tell whether the parse reached
        // the intended node but nothing about what the node holds: a List<String> stored as a
        // List<Object> has the right kind and the right arity. So each component is named by a
        // declaration it is identical to, as a local binding is, which keeps the comparison off the
        // notation each side writes types in. A component matching no declaration is skipped, since
        // there is nothing to name it by.
        for (Map.Entry<String, TypeMirror> each : compiled.declarations.entrySet()) {
            JavaType stored = model.get(each.getKey());
            if (stored == null) {
                continue;
            }
            List<TypeMirror> javacParts = componentsOf(each.getValue());
            List<JavaType> modelParts = componentsOf(stored);
            if (javacParts.isEmpty()) {
                continue;
            }
            if (javacParts.size() != modelParts.size()) {
                divergences.add(("  %s holds %d component types to javac and %d to the model%n"
                                 + "      stored as %s").formatted(each.getKey(), javacParts.size(),
                        modelParts.size(), describe(stored)));
                continue;
            }
            // A wildcard or a type variable cannot be the type of a declaration, so there is no
            // name for it and its absence is not a gap in the source.
            int nameable = 0;
            int compared = 0;
            for (int index = 0; index < javacParts.size(); index++) {
                TypeKind kind = javacParts.get(index).getKind();
                if (kind == TypeKind.WILDCARD || kind == TypeKind.TYPEVAR) {
                    continue;
                }
                nameable++;
                String named = declarationIdenticalTo(javacParts.get(index), compiled);
                if (named == null) {
                    continue;
                }
                compared++;
                JavaType expected = model.get(named);
                JavaType actual = modelParts.get(index);
                if (expected != null && !TypeUtils.isOfType(expected, actual)) {
                    divergences.add(("  component %d of %s is the type of %s to javac, another type "
                                     + "to the model%n      holds %s%n      %s is %s")
                            .formatted(index, each.getKey(), named, describe(actual), named,
                                    describe(expected)));
                }
            }
            if (nameable > 0 && compared == 0) {
                divergences.add(("  %s holds component types that no declaration names, so none "
                                 + "could be compared — the source needs a declaration of each")
                        .formatted(each.getKey()));
            }
        }

        assertThat(divergences)
                .as("the model and javac answer differently about %s, which cannot be a difference "
                    + "between languages because there is only one%n%s", name,
                        String.join("\n", divergences))
                .isEmpty();
    }

    /**
     * A type's kind and type-argument count, in a vocabulary both sides can state. Deliberately not
     * its name: naming conventions differ between a compiler and the model even where both are
     * right, and a comparison of notation would report agreement as difference. Kind and arity are
     * notation-free, and are what decides which rules a stored type will attract.
     */
    private static String shapeOf(TypeMirror type) {
        return switch (type.getKind()) {
            case DECLARED -> {
                int arity = ((DeclaredType) type).getTypeArguments().size();
                yield arity == 0 ? "class" : "parameterized/" + arity;
            }
            case ARRAY -> "array";
            case TYPEVAR -> "type-variable";
            case WILDCARD -> "wildcard";
            case INTERSECTION -> "intersection";
            case UNION -> "union";
            case EXECUTABLE -> "method";
            case VOID -> "void";
            case NULL -> "null";
            default -> type.getKind().isPrimitive() ? "primitive" : "other";
        };
    }

    private static String shapeOf(JavaType type) {
        if (type instanceof JavaType.Parameterized) {
            return "parameterized/" + ((JavaType.Parameterized) type).getTypeParameters().size();
        }
        if (type instanceof JavaType.Array) {
            return "array";
        }
        if (type instanceof JavaType.GenericTypeVariable) {
            // The model writes an unbounded wildcard as a generic named "?", which is a wildcard
            // rather than a type variable; the name is the only thing distinguishing them.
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
        if (type instanceof JavaType.Method) {
            return "method";
        }
        if (type instanceof JavaType.Class) {
            return "class";
        }
        return "other";
    }

    private record Compiled(Types types, Map<String, TypeMirror> declarations,
                            Set<String> members, Map<String, String> locals,
                            List<String> errors) {
    }

    /**
     * Compiles the source and reads javac's own answers out of it: the type of every field of
     * {@code Probe}, every member name any class in the source declares, and the type of every
     * local, named by the declaration it matches.
     */
    private static Compiled compile(String text, String name) {
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        JavaFileObject file = new SimpleJavaFileObject(
                URI.create("string:///" + name), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return text;
            }
        };
        JavacTask task = (JavacTask) ToolProvider.getSystemJavaCompiler()
                .getTask(null, null, diagnostics, List.of("-proc:none"), null, List.of(file));
        Iterable<? extends CompilationUnitTree> units;
        try {
            units = task.parse();
            task.analyze();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Types types = task.getTypes();
        Trees trees = Trees.instance(task);

        Map<String, TypeMirror> declarations = new LinkedHashMap<>();
        Set<String> members = new LinkedHashSet<>();
        Map<String, TypeMirror> bound = new LinkedHashMap<>();
        Set<String> repeated = new HashSet<>();
        for (CompilationUnitTree unit : units) {
            for (TypeElement declared : typeElementsOf(unit, trees)) {
                for (Element enclosed : declared.getEnclosedElements()) {
                    if (enclosed.getKind() != ElementKind.CONSTRUCTOR &&
                        enclosed.getKind() != ElementKind.STATIC_INIT &&
                        enclosed.getKind() != ElementKind.INSTANCE_INIT) {
                        members.add(enclosed.getSimpleName().toString());
                    }
                }
                if ("Probe".equals(declared.getSimpleName().toString())) {
                    for (VariableElement field : ElementFilter.fieldsIn(declared.getEnclosedElements())) {
                        declarations.put(field.getSimpleName().toString(), field.asType());
                    }
                }
            }
        }
        for (CompilationUnitTree unit : units) {
            new com.sun.source.util.TreePathScanner<Void, Void>() {
                @Override
                public Void visitVariable(com.sun.source.tree.VariableTree node, Void p) {
                    Element element = trees.getElement(getCurrentPath());
                    if (element instanceof VariableElement &&
                        (element.getKind() == ElementKind.LOCAL_VARIABLE ||
                         element.getKind() == ElementKind.BINDING_VARIABLE)) {
                        String local = element.getSimpleName().toString();
                        if (bound.put(local, element.asType()) != null) {
                            repeated.add(local);
                        }
                    }
                    return super.visitVariable(node, p);
                }
            }.scan(unit, null);
        }

        Map<String, String> locals = new LinkedHashMap<>();
        for (Map.Entry<String, TypeMirror> each : bound.entrySet()) {
            if (repeated.contains(each.getKey())) {
                continue;
            }
            for (Map.Entry<String, TypeMirror> declaration : declarations.entrySet()) {
                if (types.isSameType(each.getValue(), declaration.getValue())) {
                    locals.put(each.getKey(), declaration.getKey());
                    break;
                }
            }
        }

        List<String> errors = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                errors.add(diagnostic.getLineNumber() + ": " + diagnostic.getMessage(Locale.ROOT));
            }
        }
        return new Compiled(types, declarations, members, locals, errors);
    }

    private static List<TypeElement> typeElementsOf(CompilationUnitTree unit, Trees trees) {
        List<TypeElement> found = new ArrayList<>();
        new com.sun.source.util.TreePathScanner<Void, Void>() {
            @Override
            public Void visitClass(com.sun.source.tree.ClassTree node, Void p) {
                Element element = trees.getElement(getCurrentPath());
                if (element instanceof TypeElement) {
                    found.add((TypeElement) element);
                }
                return super.visitClass(node, p);
            }
        }.scan(new TreePath(unit), null);
        return found;
    }

    /**
     * @return The fully qualified name of the type declaring the member of this name reachable on
     * the receiver, or the empty string when none is. By name alone, as every other column asks:
     * which overload a call selects is a question about the call, not about the type.
     */
    private static String ownerOfMemberNamed(@Nullable TypeMirror type, String member, Types types,
                                             Set<String> seen) {
        if (type == null || type.getKind() != TypeKind.DECLARED) {
            return "";
        }
        TypeElement element = (TypeElement) ((DeclaredType) type).asElement();
        if (!seen.add(element.getQualifiedName().toString())) {
            return "";
        }
        for (Element enclosed : element.getEnclosedElements()) {
            if (enclosed.getSimpleName().contentEquals(member) &&
                enclosed.getKind() != ElementKind.CONSTRUCTOR) {
                return element.getQualifiedName().toString();
            }
        }
        for (TypeMirror supertype : types.directSupertypes(type)) {
            String owner = ownerOfMemberNamed(supertype, member, types, seen);
            if (!owner.isEmpty()) {
                return owner;
            }
        }
        return "";
    }

    /**
     * @return The fully qualified names of what the member of this name declares it throws, in
     * order, or empty when it declares nothing or is not a method.
     */
    private static List<String> thrownByMemberNamed(@Nullable TypeMirror type, String member,
                                                    Types types, Set<String> seen) {
        if (type == null || type.getKind() != TypeKind.DECLARED) {
            return List.of();
        }
        TypeElement element = (TypeElement) ((DeclaredType) type).asElement();
        if (!seen.add(element.getQualifiedName().toString())) {
            return List.of();
        }
        for (ExecutableElement method : ElementFilter.methodsIn(element.getEnclosedElements())) {
            if (method.getSimpleName().contentEquals(member)) {
                List<String> thrown = new ArrayList<>();
                for (TypeMirror each : method.getThrownTypes()) {
                    if (each.getKind() == TypeKind.DECLARED) {
                        thrown.add(((TypeElement) ((DeclaredType) each).asElement())
                                .getQualifiedName().toString());
                    }
                }
                return thrown;
            }
        }
        for (TypeMirror supertype : types.directSupertypes(type)) {
            List<String> thrown = thrownByMemberNamed(supertype, member, types, seen);
            if (!thrown.isEmpty()) {
                return thrown;
            }
        }
        return List.of();
    }

    private static List<String> thrownByModelMemberNamed(JavaType.@Nullable FullyQualified type,
                                                         String member,
                                                         Set<JavaType.FullyQualified> seen) {
        if (type == null || !seen.add(type)) {
            return List.of();
        }
        for (JavaType.Method method : type.getMethods()) {
            if (method.getName().equals(member)) {
                List<String> thrown = new ArrayList<>();
                for (JavaType each : method.getThrownExceptions()) {
                    if (each instanceof JavaType.FullyQualified) {
                        thrown.add(((JavaType.FullyQualified) each).getFullyQualifiedName());
                    }
                }
                return thrown;
            }
        }
        List<String> thrown = thrownByModelMemberNamed(type.getSupertype(), member, seen);
        if (!thrown.isEmpty()) {
            return thrown;
        }
        for (JavaType.FullyQualified each : type.getInterfaces()) {
            thrown = thrownByModelMemberNamed(each, member, seen);
            if (!thrown.isEmpty()) {
                return thrown;
            }
        }
        return List.of();
    }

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

    private static Map<String, JavaType> modelTypes(String text, String name) {
        SourceFile parsed = JavaParser.fromJavaVersion().build()
                .parse(text).findFirst().orElseThrow();
        Map<String, JavaType> types = new LinkedHashMap<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(
                    J.VariableDeclarations.NamedVariable variable, Integer p) {
                if (variable.getVariableType() != null && variable.getVariableType().getType() != null) {
                    types.putIfAbsent(variable.getSimpleName(), variable.getVariableType().getType());
                }
                return super.visitVariable(variable, p);
            }

            // A type pattern's binding is not a NamedVariable, so the walk above does not reach
            // it, and the narrowing it carries would look absent from the model when it is only
            // absent from the question.
            @Override
            public J.InstanceOf visitInstanceOf(J.InstanceOf instanceOf, Integer p) {
                if (instanceOf.getPattern() instanceof J.Identifier) {
                    J.Identifier bound = (J.Identifier) instanceOf.getPattern();
                    if (bound.getType() != null) {
                        types.putIfAbsent(bound.getSimpleName(), bound.getType());
                    }
                }
                return super.visitInstanceOf(instanceOf, p);
            }
        }.visit(parsed, 0);
        return types;
    }

    /**
     * Whether a predicate's divergence rests on a type the parse recorded faithfully. Where it does
     * not, the predicate was asked about the wrong type and the answer says nothing about the rule;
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

    /**
     * @return The model's method of this name reachable on the type, by name alone, as every other
     * question here asks.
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

    private static boolean mentionsTypeVariable(TypeMirror type) {
        return switch (type.getKind()) {
            case TYPEVAR -> true;
            case ARRAY -> mentionsTypeVariable(((javax.lang.model.type.ArrayType) type)
                    .getComponentType());
            case DECLARED -> ((DeclaredType) type).getTypeArguments().stream()
                    .anyMatch(JavaRelationConformanceTest::mentionsTypeVariable);
            case WILDCARD -> true;
            default -> false;
        };
    }

    /**
     * A parameter's type as a MethodMatcher pattern spells it: erased, qualified for a class, bare
     * for a primitive, and suffixed for an array.
     */
    private static String patternNameOf(TypeMirror type, Types types) {
        TypeMirror erased = types.erasure(type);
        return switch (erased.getKind()) {
            case DECLARED -> ((TypeElement) ((DeclaredType) erased).asElement())
                    .getQualifiedName().toString();
            case ARRAY -> patternNameOf(((javax.lang.model.type.ArrayType) erased)
                    .getComponentType(), types) + "[]";
            default -> erased.toString();
        };
    }

    /** A type's type arguments, or an array's component, in order; empty where it holds none. */
    private static List<TypeMirror> componentsOf(TypeMirror type) {
        if (type.getKind() == TypeKind.DECLARED) {
            return new ArrayList<>(((DeclaredType) type).getTypeArguments());
        }
        if (type.getKind() == TypeKind.ARRAY) {
            return List.of(((javax.lang.model.type.ArrayType) type).getComponentType());
        }
        return List.of();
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

    /**
     * @return The name of a declaration whose type javac calls identical to this one, or null where
     * no declaration does — in which case the component cannot be named and is not compared.
     */
    private static @Nullable String declarationIdenticalTo(TypeMirror type, Compiled compiled) {
        for (Map.Entry<String, TypeMirror> each : compiled.declarations().entrySet()) {
            if (compiled.types().isSameType(type, each.getValue())) {
                return each.getKey();
            }
        }
        return null;
    }

    private static String named(String owner) {
        return owner.isEmpty() ? "nothing" : owner;
    }

    private static String same(boolean equal) {
        return equal ? "one type" : "different types";
    }

    private static String describe(JavaType type) {
        return type.getClass().getSimpleName() + " " + type;
    }
}
