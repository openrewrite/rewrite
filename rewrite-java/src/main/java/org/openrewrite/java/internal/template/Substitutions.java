/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.java.internal.template;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.PropertyPlaceholderHelper;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaTypeVisitor;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.ParenthesizeVisitor;
import org.openrewrite.java.RandomizeIdVisitor;
import org.openrewrite.java.internal.grammar.TemplateParameterParser;
import org.openrewrite.java.internal.grammar.TemplateParameterParser.TypeContext;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Marker;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.newSetFromMap;
import static java.util.Collections.singletonList;

@RequiredArgsConstructor
@ToString
public class Substitutions {
    private static final Pattern PATTERN_COMMENT = Pattern.compile("__p(\\d+)__");
    private static final List<String> VALID_MATCHERS = Arrays.asList("any", "anyArray");

    private final String code;
    private final Set<String> genericTypes;
    private final Object[] parameters;
    private final PropertyPlaceholderHelper propertyPlaceholderHelper = new PropertyPlaceholderHelper(
            "#{", "}", null);
    @Getter
    private final Set<JavaType.GenericTypeVariable> typeVariables = newSetFromMap(new IdentityHashMap<>());
    private Map<String, JavaType.GenericTypeVariable> generics = emptyMap();
    private final Map<Integer, JavaType> declaredParameterTypes = new HashMap<>();
    private final Map<String, @Nullable JavaType> typeVariableBindings = new HashMap<>();
    private final Set<UUID> splicedParameterIds = new HashSet<>();
    private final Map<UUID, Expression> splicedExpressions = new HashMap<>();

    /**
     * Parameters are spliced into the parsed template verbatim, so a node serving more than one
     * occurrence would repeat its {@link org.openrewrite.Tree#getId()}; later occurrences get fresh ids.
     */
    private J spliceParameter(int index) {
        J parameter = (J) parameters[index];
        J spliced = splicedParameterIds.add(parameter.getId()) ?
                parameter :
                new RandomizeIdVisitor<Integer>().visitNonNull(parameter, 0);
        if (spliced instanceof Expression) {
            splicedExpressions.put(spliced.getId(), (Expression) spliced);
        }
        return spliced;
    }

    @SuppressWarnings("unchecked")
    <J2 extends J> J2 restoreExpressionTrivia(J2 formatted, Cursor parent) {
        if (splicedExpressions.isEmpty() || !restoresExpressionTrivia(parent.firstEnclosing(JavaSourceFile.class))) {
            return formatted;
        }
        return (J2) new JavaIsoVisitor<Integer>() {
            @Override
            public J preVisit(J tree, Integer p) {
                Expression original = splicedExpressions.get(tree.getId());
                if (original == null || !isSingleLine(original) || !isSingleLine(tree)) {
                    return tree;
                }
                stopAfterPreVisit();
                // Keep the caller's horizontal spacing without changing how the new site wraps
                // or indents the expression. The outer prefix continues to belong to the new slot.
                return original.withPrefix(tree.getPrefix()).withMarkers(tree.getMarkers());
            }

            private boolean isSingleLine(J tree) {
                String source = tree.withPrefix(Space.EMPTY).printTrimmed(parent);
                return source.indexOf('\n') < 0 && source.indexOf('\r') < 0;
            }
        }.visitNonNull(formatted, 0);
    }

    /**
     * Whether expressions spliced into a template keep their own horizontal spacing after the template is
     * auto-formatted, rather than taking the spacing the formatter gives them.
     */
    protected boolean restoresExpressionTrivia(@Nullable JavaSourceFile sourceFile) {
        return sourceFile instanceof J.CompilationUnit;
    }

    public boolean isParameter(J j) {
        for (Object parameter : parameters) {
            if (parameter instanceof J && ((J) parameter).getId().equals(j.getId())) {
                return true;
            }
        }
        return false;
    }

    public String substitute() {
        generics = TypeParameter.parseGenericTypes(genericTypes);
        typeVariables.addAll(generics.values());
        AtomicInteger requiredParameters = new AtomicInteger(0);
        AtomicInteger index = new AtomicInteger(0);
        String substituted = code;
        while (true) {
            Map<String, String> typedPatternByName = new HashMap<>();
            String previous = substituted;
            substituted = propertyPlaceholderHelper.replacePlaceholders(substituted, key -> {
                String s;
                if (!key.isEmpty()) {
                    TemplateParameterParser.MatcherPatternContext ctx = TypeParameter.parser(key).matcherPattern();
                    TemplateParameterParser.TypedPatternContext typedPattern = ctx.typedPattern();
                    if (typedPattern == null) {
                        String paramName = ctx.parameterName().Identifier().getText();
                        s = typedPatternByName.get(paramName);
                        if (s == null) {
                            throw new IllegalArgumentException("The parameter " + paramName + " must be defined before it is referenced.");
                        }
                    } else {
                        int i = index.getAndIncrement();
                        s = substituteTypedPattern(key, i, typedPattern);
                        if (ctx.typedPattern().parameterName() != null) {
                            String paramName = ctx.typedPattern().parameterName().Identifier().getText();
                            typedPatternByName.put(paramName, s);
                        }
                        requiredParameters.incrementAndGet();
                    }
                } else {
                    int i = index.getAndIncrement();
                    s = substituteUntyped(parameters[i], i);
                    requiredParameters.incrementAndGet();
                }

                return s;
            });

            if (previous.equals(substituted)) {
                break;
            }
        }

        if (parameters.length != requiredParameters.get()) {
            throw new IllegalArgumentException("This template requires " + requiredParameters.get() + " parameters.");
        }

        return substituted;
    }

    private String substituteTypedPattern(String key, int index,
                                          TemplateParameterParser.TypedPatternContext typedPattern) {
        if (index >= parameters.length) {
            throw new IllegalArgumentException("This template requires more parameters.");
        }
        Object parameter = parameters[index];
        String s;
        TypeContext param = typedPattern.patternType().type();
        String matcherName = typedPattern.patternType().matcherName().Identifier().getText();
        if (!VALID_MATCHERS.contains(matcherName)) {
            throw new IllegalArgumentException("Invalid template matcher '" + key + "'");
        }

        JavaType type;
        if (param != null) {
            type = TypeParameter.toJavaType(param, generics);
            if ("anyArray".equals(matcherName)) {
                type = new JavaType.Array(null, type, null);
            }
            declaredParameterTypes.put(index, type);
        } else {
            if (parameter instanceof J.NewClass && ((J.NewClass) parameter).getBody() != null &&
                    ((J.NewClass) parameter).getClazz() != null) {
                // for anonymous classes get the type from the supertype
                type = ((J.NewClass) parameter).getClazz().getType();
            } else if (parameter instanceof J.Empty && ((J.Empty) parameter).getMarkers().findFirst(TemplateParameter.class).isPresent()) {
                type = ((J.Empty) parameter).getMarkers().findFirst(TemplateParameter.class).get().getType();
            } else {
                type = typeOf(parameter);
                if (type == null && "anyArray".equals(matcherName)) {
                    type = new JavaType.Array(null, JavaType.ShallowClass.build("java.lang.Object"), null);
                }
            }
            extractTypeVariables(type);
        }

        String fqn = getTypeName(type);
        JavaType.Primitive primitive = JavaType.Primitive.fromKeyword(fqn);
        s = primitive == null || primitive == JavaType.Primitive.String ?
                newObjectParameter(fqn, index) :
                newPrimitiveParameter(fqn, index);

        // A spliced parameter takes the placeholder's whitespace and keeps its own comments
        Space prefix = ((J) parameter).getPrefix();
        parameters[index] = ((J) parameter).withPrefix(prefix.withWhitespace(""));
        return s;
    }

    protected String newObjectParameter(String fqn, int index) {
        return "__P__." + "<" + fqn + ">/*__p" + index + "__*/p()";
    }

    protected String newPrimitiveParameter(String fqn, int index) {
        return "__P__./*__p" + index + "__*/" + (JavaType.Primitive.Null.getKeyword().equals(fqn) ? "" : fqn) + "p()";
    }

    static String getTypeName(@Nullable JavaType type) {
        if (type == null) {
            return "java.lang.Object";
        } else if (type instanceof JavaType.GenericTypeVariable) {
            JavaType.GenericTypeVariable genericType = (JavaType.GenericTypeVariable) type;
            if (!"?".equals(genericType.getName())) {
                return genericType.getName();
            } else if (genericType.getVariance() != JavaType.GenericTypeVariable.Variance.COVARIANT || genericType.getBounds().size() != 1) {
                // wildcards cannot be used as type parameters on method invocations as in `foo.<?> bar()`
                return "java.lang.Object";
            } else {
                return withoutWildcard(toDenotableTypeName(genericType.getBounds().get(0)));
            }
        }
        if (type instanceof JavaType.FullyQualified) {
            JavaType.FullyQualified fq = (JavaType.FullyQualified) type;
            String fqn = fq.getFullyQualifiedName();
            for (int i = 0; i < fqn.length(); i++) {
                if (fqn.charAt(i) == '$' && i + 1 < fqn.length() && Character.isDigit(fqn.charAt(i + 1))) {
                    // Anonymous classes and types declared inside them (e.g., "Foo$1" or "Foo$1$Bar")
                    // cannot be expressed as valid Java source code; use the supertype instead
                    return getTypeName(fq.getSupertype());
                }
            }
        }
        String typeName = toDenotableTypeName(type).replace("$", ".");
        if (containsLocalOrAnonymousClassName(typeName)) {
            // The type string contains a local or anonymous class name (e.g., "Map<String, Test.1Inner>")
            // which is not valid Java source code. Fall back to java.lang.Object for the entire type.
            return "java.lang.Object";
        }
        return typeName;
    }

    /**
     * Like {@link TypeUtils#toString(JavaType)}, but writes each intersection type as its first bound,
     * since an inferred intersection such as {@code Number & Comparable<...>} is not denotable as a
     * type argument or wildcard bound.
     */
    private static String toDenotableTypeName(JavaType type) {
        return toDenotableTypeName(type, new IdentityHashMap<>());
    }

    private static String toDenotableTypeName(JavaType type, IdentityHashMap<JavaType, Boolean> recursiveTypes) {
        if (type instanceof JavaType.Intersection) {
            List<JavaType> bounds = ((JavaType.Intersection) type).getBounds();
            return bounds.isEmpty() ? "java.lang.Object" : toDenotableTypeName(bounds.get(0), recursiveTypes);
        } else if (type instanceof JavaType.Parameterized) {
            JavaType.Parameterized parameterized = (JavaType.Parameterized) type;
            StringJoiner joiner = new StringJoiner(", ", "<", ">");
            for (JavaType parameter : parameterized.getTypeParameters()) {
                joiner.add(toDenotableTypeName(parameter, recursiveTypes));
            }
            return toDenotableTypeName(parameterized.getType(), recursiveTypes) + joiner;
        } else if (type instanceof JavaType.Array) {
            // `E[]` of a `Foo<?>` has a wildcard as its element type, and Java has no `?[]`
            return withoutWildcard(toDenotableTypeName(((JavaType.Array) type).getElemType(), recursiveTypes)) + "[]";
        } else if (type instanceof JavaType.GenericTypeVariable) {
            JavaType.GenericTypeVariable genericType = (JavaType.GenericTypeVariable) type;
            if (!"?".equals(genericType.getName()) ||
                genericType.getVariance() == JavaType.GenericTypeVariable.Variance.INVARIANT ||
                genericType.getBounds().size() != 1) {
                return TypeUtils.toString(genericType);
            } else if (recursiveTypes.containsKey(genericType)) {
                recursiveTypes.put(genericType, true);
                return "?";
            }
            recursiveTypes.put(genericType, false);
            String variance = genericType.getVariance() == JavaType.GenericTypeVariable.Variance.COVARIANT ? "? extends " : "? super ";
            String bound = toDenotableTypeName(genericType.getBounds().get(0), recursiveTypes);
            boolean recursive = recursiveTypes.remove(genericType);
            if (bound.startsWith("?")) {
                // `? extends E` of a `Foo<?>` has a wildcard as its bound, and Java has no `? extends ?`
                return !recursive && bound.startsWith(variance) ? bound : "?";
            }
            return recursive ? "?" : variance + bound;
        }
        return TypeUtils.toString(type);
    }

    /**
     * The type to write where Java allows no wildcard.
     */
    private static String withoutWildcard(String typeName) {
        if (typeName.startsWith("? extends ")) {
            return typeName.substring("? extends ".length());
        }
        return typeName.startsWith("?") ? "java.lang.Object" : typeName;
    }

    private static boolean containsLocalOrAnonymousClassName(String typeName) {
        for (int i = 0; i < typeName.length() - 1; i++) {
            if (typeName.charAt(i) == '.' && Character.isDigit(typeName.charAt(i + 1))) {
                return true;
            }
        }
        return false;
    }

    private String substituteUntyped(Object parameter, int index) {
        if (parameter instanceof J) {
            if (parameter instanceof J.Annotation) {
                return "@SubAnnotation(" + index + ")";
            } else if (parameter instanceof J.Block) {
                return "/*__p" + index + "__*/{}";
            } else if (parameter instanceof J.Literal || parameter instanceof J.VariableDeclarations) {
                //noinspection deprecation
                return ((J) parameter).printTrimmed();
            } else {
                throw new IllegalArgumentException("Template parameter " + index + " cannot be used in an untyped template substitution. " +
                                                   "Instead of \"#{}\", indicate the template parameter's type with \"#{any(" + typeHintFor(parameter) + ")}\".");
            }
        } else if (parameter instanceof JRightPadded) {
            return substituteUntyped(((JRightPadded<?>) parameter).getElement(), index);
        } else if (parameter instanceof JLeftPadded) {
            return substituteUntyped(((JLeftPadded<?>) parameter).getElement(), index);
        }
        return parameter.toString();
    }

    private static String typeHintFor(Object j) {
        return typeHintFor(typeOf(j));
    }

    /**
     * A parenthesized expression is not a {@link TypedTree}, but has the type of what it encloses. Other expressions
     * that aren't, such as a Kotlin expression statement, are declared as {@code Object}, so a template can call a
     * method on one whose type is a primitive.
     */
    private static @Nullable JavaType typeOf(@Nullable Object tree) {
        if (tree instanceof J.Parentheses) {
            return ((J.Parentheses<?>) tree).getType();
        }
        return tree instanceof TypedTree ? ((TypedTree) tree).getType() : null;
    }

    private static String typeHintFor(@Nullable JavaType t) {
        if (t == null || t instanceof JavaType.GenericTypeVariable) {
            return "";
        }
        return TypeUtils.toString(t);
    }

    /**
     * Records what the type variables declared with {@code genericTypes()} stand for where the template is applied,
     * by matching the types its typed parameters declare against their arguments' types, and its bind type against
     * the type of the expression it replaces.
     */
    public void bindTypeVariables(@Nullable String bindType, @Nullable Expression replaced) {
        if (generics.isEmpty()) {
            return;
        }
        declaredParameterTypes.forEach((index, declared) -> bindTypeVariables(declared, typeOf(parameters[index])));
        if (bindType != null && replaced != null) {
            try {
                JavaType declared = TypeParameter.toJavaType(TypeParameter.parser(bindType).type(), generics);
                bindTypeVariables(declared, replaced.getType());
            } catch (IllegalArgumentException e) {
                // a bind type this can't read, such as a simple name that needs the template's imports, binds nothing
            }
        }
    }

    private void bindTypeVariables(@Nullable JavaType declared, @Nullable JavaType actual) {
        if (declared instanceof JavaType.GenericTypeVariable) {
            String name = ((JavaType.GenericTypeVariable) declared).getName();
            if (isWildcard(declared)) {
                unbindTypeVariables(declared);
                return;
            }
            // A matched template parameter can carry the matcher template's own variable, which is this one.
            if (TypeUtils.isOfType(declared, actual)) {
                return;
            }
            boolean sure = actual != null && !(actual instanceof JavaType.Unknown) &&
                           !(actual instanceof JavaType.Primitive) && !isWildcard(actual) &&
                           (!typeVariableBindings.containsKey(name) ||
                            TypeUtils.isOfType(typeVariableBindings.get(name), actual));
            // The variable stays unbound where javac infers its type, such as from a primitive, a wildcard or
            // arguments of different types.
            typeVariableBindings.put(name, sure ? actual : null);
        } else if (declared instanceof JavaType.Parameterized) {
            JavaType.Parameterized declaredParameterized = (JavaType.Parameterized) declared;
            List<JavaType> declaredArguments = declaredParameterized.getTypeParameters();
            JavaType.Parameterized supertype = asSupertype(actual, declaredParameterized.getFullyQualifiedName());
            List<JavaType> actualArguments = supertype == null ? emptyList() : supertype.getTypeParameters();
            if (declaredArguments.size() == actualArguments.size()) {
                for (int i = 0; i < declaredArguments.size(); i++) {
                    bindTypeVariables(declaredArguments.get(i), actualArguments.get(i));
                }
            } else {
                unbindTypeVariables(declared);
            }
        } else if (declared instanceof JavaType.Array && actual instanceof JavaType.Array) {
            bindTypeVariables(((JavaType.Array) declared).getElemType(), ((JavaType.Array) actual).getElemType());
        }
    }

    /**
     * The supertype of a type that is the class with the given name, with the type arguments the type gives it, as
     * javac matches an argument to a parameter. A raw type has none.
     */
    public static JavaType.@Nullable Parameterized asSupertype(@Nullable JavaType type, String fqn) {
        if (type instanceof JavaType.Parameterized) {
            JavaType.Parameterized parameterized = (JavaType.Parameterized) type;
            if (TypeUtils.fullyQualifiedNamesAreEqual(parameterized.getFullyQualifiedName(), fqn)) {
                return parameterized;
            }
            List<JavaType> variables = parameterized.getType().getTypeParameters();
            List<JavaType> arguments = parameterized.getTypeParameters();
            if (variables.size() != arguments.size()) {
                return null;
            }
            Map<String, JavaType> argumentsByVariable = new HashMap<>();
            for (int i = 0; i < variables.size(); i++) {
                if (!(variables.get(i) instanceof JavaType.GenericTypeVariable)) {
                    return null;
                }
                // javac captures a wildcard argument, so a supertype naming its variable gets a capture variable
                if (!isWildcard(arguments.get(i))) {
                    String variable = ((JavaType.GenericTypeVariable) variables.get(i)).getName();
                    argumentsByVariable.put(variable, arguments.get(i));
                }
            }
            return asSupertype(parameterized.getType(), fqn, argumentsByVariable);
        } else if (type instanceof JavaType.Class && ((JavaType.Class) type).getTypeParameters().isEmpty()) {
            return asSupertype((JavaType.Class) type, fqn, emptyMap());
        }
        return null;
    }

    private static JavaType.@Nullable Parameterized asSupertype(JavaType.FullyQualified type, String fqn,
                                                                 Map<String, JavaType> argumentsByVariable) {
        for (JavaType.FullyQualified supertype : type.getInterfaces()) {
            JavaType.Parameterized found = asSupertype(withArguments(supertype, argumentsByVariable), fqn);
            if (found != null) {
                return found;
            }
        }
        return type.getSupertype() == null ? null :
                asSupertype(withArguments(type.getSupertype(), argumentsByVariable), fqn);
    }

    /**
     * A type, such as a supertype, with a type's arguments in place of its class's variables, or null where it names a
     * variable those arguments don't give, such as one a wildcard argument leaves open or a variable of an enclosing
     * class.
     */
    public static @Nullable JavaType withArguments(JavaType type, Map<String, JavaType> argumentsByVariable) {
        if (type instanceof JavaType.GenericTypeVariable) {
            JavaType.GenericTypeVariable variable = (JavaType.GenericTypeVariable) type;
            if (!isWildcard(variable)) {
                return argumentsByVariable.get(variable.getName());
            }
            List<JavaType> bounds = withArguments(variable.getBounds(), argumentsByVariable);
            return bounds == null ? null : variable.withBounds(bounds);
        } else if (type instanceof JavaType.Parameterized) {
            JavaType.Parameterized parameterized = (JavaType.Parameterized) type;
            List<JavaType> arguments = withArguments(parameterized.getTypeParameters(), argumentsByVariable);
            return arguments == null ? null : parameterized.withTypeParameters(arguments);
        } else if (type instanceof JavaType.Array) {
            JavaType.Array array = (JavaType.Array) type;
            JavaType element = withArguments(array.getElemType(), argumentsByVariable);
            return element == null ? null : array.withElemType(element);
        }
        return type;
    }

    private static @Nullable List<JavaType> withArguments(List<JavaType> types,
                                                          Map<String, JavaType> argumentsByVariable) {
        List<JavaType> mapped = new ArrayList<>(types.size());
        for (JavaType type : types) {
            JavaType withArguments = withArguments(type, argumentsByVariable);
            if (withArguments == null) {
                return null;
            }
            mapped.add(withArguments);
        }
        return mapped;
    }

    private static boolean isWildcard(@Nullable JavaType type) {
        return type instanceof JavaType.GenericTypeVariable &&
               "?".equals(((JavaType.GenericTypeVariable) type).getName());
    }

    /**
     * Leaves the variables in a declared type unbound where the argument says nothing sure about them, such as a raw
     * argument or a wildcard's bound.
     */
    private void unbindTypeVariables(JavaType declared) {
        if (declared instanceof JavaType.GenericTypeVariable) {
            JavaType.GenericTypeVariable variable = (JavaType.GenericTypeVariable) declared;
            if (isWildcard(variable)) {
                variable.getBounds().forEach(this::unbindTypeVariables);
            } else {
                typeVariableBindings.put(variable.getName(), null);
            }
        } else if (declared instanceof JavaType.Parameterized) {
            ((JavaType.Parameterized) declared).getTypeParameters().forEach(this::unbindTypeVariables);
        } else if (declared instanceof JavaType.Array) {
            unbindTypeVariables(((JavaType.Array) declared).getElemType());
        }
    }

    /**
     * Replaces the type variables that {@link #bindTypeVariables} bound, found by name, with their types, in a type and
     * the types it is made of. A method's declaring type, and a field's type as its class declares it, are left alone,
     * because a type variable there is the class's own.
     */
    private @Nullable JavaType withBoundTypeVariables(@Nullable JavaType type, Set<JavaType> visiting) {
        if (type == null || !visiting.add(type)) {
            return type;
        }
        try {
            if (type instanceof JavaType.GenericTypeVariable) {
                JavaType.GenericTypeVariable generic = (JavaType.GenericTypeVariable) type;
                JavaType bound = typeVariableBindings.get(generic.getName());
                if (bound != null) {
                    return bound;
                } else if ("?".equals(generic.getName())) {
                    return generic.withBounds(
                            ListUtils.map(generic.getBounds(), b -> withBoundTypeVariables(b, visiting)));
                }
            } else if (type instanceof JavaType.Parameterized) {
                JavaType.Parameterized parameterized = (JavaType.Parameterized) type;
                return parameterized.withTypeParameters(
                        ListUtils.map(parameterized.getTypeParameters(), t -> withBoundTypeVariables(t, visiting)));
            } else if (type instanceof JavaType.Array) {
                JavaType.Array array = (JavaType.Array) type;
                return array.withElemType(withBoundTypeVariables(array.getElemType(), visiting));
            } else if (type instanceof JavaType.Method) {
                JavaType.Method method = (JavaType.Method) type;
                return method.withReturnType(withBoundTypeVariables(method.getReturnType(), visiting))
                        .withParameterTypes(
                                ListUtils.map(method.getParameterTypes(), t -> withBoundTypeVariables(t, visiting)))
                        .withThrownExceptions(
                                ListUtils.map(method.getThrownExceptions(), t -> withBoundTypeVariables(t, visiting)));
            } else if (type instanceof JavaType.Variable &&
                       // the parser gives a local of an initializer block an unknown owner
                       (!(((JavaType.Variable) type).getOwner() instanceof JavaType.FullyQualified) ||
                        ((JavaType.Variable) type).getOwner() instanceof JavaType.Unknown)) {
                JavaType.Variable variable = (JavaType.Variable) type;
                return variable.withType(withBoundTypeVariables(variable.getType(), visiting));
            }
            return type;
        } finally {
            visiting.remove(type);
        }
    }

    private void extractTypeVariables(@Nullable JavaType type) {
        if (type == null) {
            return;
        }
        Set<JavaType> visited = newSetFromMap(new IdentityHashMap<>());
        new JavaTypeVisitor<Integer>() {
            @Override
            public JavaType visitAnnotation(JavaType.Annotation annotation, Integer p) {
                return annotation.getType();
            }

            @Override
            public JavaType visitArray(JavaType.Array array, Integer p) {
                visit(array.getElemType(), p);
                return array;
            }

            @Override
            public JavaType visitClass(JavaType.Class aClass, Integer p) {
                return aClass;
            }

            @Override
            public JavaType visitGenericTypeVariable(JavaType.GenericTypeVariable generic, Integer p) {
                if (!visited.add(generic)) {
                    return generic;
                }
                if (!"?".equals(generic.getName())) {
                    typeVariables.add(generic);
                }
                return super.visitGenericTypeVariable(generic, p);
            }

            @Override
            public JavaType visitMethod(JavaType.Method method, Integer p) {
                return method;
            }

            @Override
            public JavaType visitParameterized(JavaType.Parameterized parameterized, Integer p) {
                for (JavaType typeParameter : parameterized.getTypeParameters()) {
                    visit(typeParameter, p);
                }
                return super.visitParameterized(parameterized, p);
            }

            @Override
            public JavaType visitVariable(JavaType.Variable variable, Integer p) {
                return variable;
            }
        }.visit(type, 0);
    }

    @SuppressWarnings("SpellCheckingInspection")
    public <J2 extends J> List<J2> unsubstitute(List<J2> js) {
        return ListUtils.map(js, this::unsubstitute);
    }

    @SuppressWarnings("unchecked")
    public <J2 extends J> List<J2> unsubstituteStatements(List<J2> js) {
        return ListUtils.map(js, j -> (J2) toStatement(unsubstitute(j)));
    }

    /**
     * The tree that takes a statement's place. In Kotlin an expression stands as a statement only inside a
     * wrapper the parser adds, and a substituted expression needs the same wrapper.
     */
    public J toStatement(J j) {
        return j;
    }

    /**
     * Parenthesizes a parameter or template result that takes the place of the tree at {@code cursor} where the
     * template's language would otherwise group it differently.
     */
    public Expression maybeParenthesize(Expression newTree, Cursor cursor) {
        return ParenthesizeVisitor.maybeParenthesize(newTree, cursor);
    }

    public <J2 extends J> @Nullable J2 resolveTypeVariables(J2 j) {
        return resolveTypeVariables(singletonList(j)).get(0);
    }

    /**
     * Resolve identifiers of the type variables declared with {@code genericTypes()} to their erasure.
     * E.g., an identifier "T" with type GenericTypeVariable("T") becomes "Object"
     * when T is unbounded, or the first bound's simple name when bounded.
     * Type variables taken from a parameter's type belong to the code the template is applied to,
     * so a template naming one keeps it.
     * In the types of the generated code, a type variable that {@link #bindTypeVariables} bound gives way to its type,
     * unless one of the trees names it as a type.
     */
    public <J2 extends J> List<J2> resolveTypeVariables(List<J2> js) {
        if (generics.isEmpty()) {
            return js;
        }
        // A variable the template names as a type prints as its erasure, which javac types the code with, except as
        // a member reference's qualifier, which javac types from its target.
        JavaIsoVisitor<Integer> unbindNamed = new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                // a placeholder names the variable in the type it declares, which its parameter replaces
                return parameterIndex(method.getName().getPrefix()) == null ?
                        super.visitMethodInvocation(method, p) : method;
            }

            @Override
            public J.Identifier visitIdentifier(J.Identifier ident, Integer p) {
                if (ident.getType() instanceof JavaType.GenericTypeVariable &&
                    ident.getSimpleName().equals(((JavaType.GenericTypeVariable) ident.getType()).getName()) &&
                    generics.containsKey(ident.getSimpleName()) &&
                    !(getCursor().getParentTreeCursor().getValue() instanceof J.MemberReference)) {
                    typeVariableBindings.put(ident.getSimpleName(), null);
                }
                return ident;
            }
        };
        if (typeVariableBindings.values().stream().anyMatch(Objects::nonNull)) {
            js.forEach(j -> unbindNamed.visit(j, 0));
        }

        boolean bound = typeVariableBindings.values().stream().anyMatch(Objects::nonNull);
        Set<JavaType> visiting = newSetFromMap(new IdentityHashMap<>());
        // A type this visitor returned is bound already, such as the method type a call takes from its name.
        // Binding a recursive type again expands it a level further into a new instance.
        Set<JavaType> boundTypes = newSetFromMap(new IdentityHashMap<>());
        JavaVisitor<Integer> resolve = new JavaVisitor<Integer>() {
            @Override
            public J visitIdentifier(J.Identifier ident, Integer integer) {
                if (ident.getType() instanceof JavaType.GenericTypeVariable) {
                    JavaType.GenericTypeVariable gtv = (JavaType.GenericTypeVariable) ident.getType();
                    for (JavaType.GenericTypeVariable tv : generics.values()) {
                        // Only resolve when the identifier name matches the type variable name,
                        // i.e. the identifier IS the type reference (like T in T::toString),
                        // not a variable that happens to have type T (like e in e -> e.toString())
                        if (tv.getName().equals(gtv.getName()) && tv.getName().equals(ident.getSimpleName())) {
                            JavaType erasure = tv.getBounds().isEmpty() ?
                                    JavaType.ShallowClass.build("java.lang.Object") :
                                    tv.getBounds().get(0);
                            String simpleName = erasure instanceof JavaType.FullyQualified ?
                                    ((JavaType.FullyQualified) erasure).getClassName() : "Object";
                            return ident.withSimpleName(simpleName).withType(erasure);
                        }
                    }
                }
                return super.visitIdentifier(ident, integer);
            }

            @Override
            public J visitMemberReference(J.MemberReference memberRef, Integer integer) {
                J j = super.visitMemberReference(memberRef, integer);
                // the parser gives a member reference the method as declared, whose type variables are its own
                return j instanceof J.MemberReference ?
                        ((J.MemberReference) j).withMethodType(memberRef.getMethodType()) : j;
            }

            @Override
            public @Nullable JavaType visitType(@Nullable JavaType javaType, Integer integer) {
                if (!bound || boundTypes.contains(javaType)) {
                    return javaType;
                }
                JavaType boundType = withBoundTypeVariables(javaType, visiting);
                if (boundType != null) {
                    boundTypes.add(boundType);
                }
                return boundType;
            }
        };
        //noinspection unchecked
        return ListUtils.map(js, j -> (J2) resolve.visitNonNull(j, 0));
    }

    @SuppressWarnings("SpellCheckingInspection")
    public <J2 extends J> @Nullable J2 unsubstitute(J2 j) {
        if (parameters.length == 0) {
            return j;
        }

        //noinspection unchecked
        return (J2) new JavaVisitor<Integer>() {
            @SuppressWarnings("ConstantConditions")
            @Override
            public J visitAnnotation(J.Annotation annotation, Integer integer) {
                if (TypeUtils.isOfClassType(annotation.getType(), "SubAnnotation")) {
                    J.Literal index = (J.Literal) annotation.getArguments().get(0);
                    J a2 = spliceParameter((Integer) index.getValue());
                    return a2.withPrefix(a2.getPrefix().withWhitespace(annotation.getPrefix().getWhitespace()));
                }
                return super.visitAnnotation(annotation, integer);
            }

            @Override
            public J visitBlock(J.Block block, Integer integer) {
                J param = maybeParameter(block);
                if (param != null) {
                    return param;
                }
                return super.visitBlock(block, integer);
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> @Nullable JRightPadded<T> visitRightPadded(@Nullable JRightPadded<T> right, JRightPadded.Location loc, Integer integer) {
                JRightPadded<T> r = super.visitRightPadded(right, loc, integer);
                if (r != null && loc == JRightPadded.Location.BLOCK_STATEMENT && r.getElement() instanceof J) {
                    return r.withElement((T) toStatement((J) r.getElement()));
                }
                return r;
            }

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, Integer integer) {
                J param = maybeParameter(method.getName(), method);
                if (param instanceof Expression) {
                    return maybeParenthesize((Expression) param, getCursor());
                } else if (param != null) {
                    return param;
                }

                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, integer);
                return maybeExpandVarargsNewArray(m);
            }

            private J.MethodInvocation maybeExpandVarargsNewArray(J.MethodInvocation method) {
                return method.withArguments(ListUtils.flatMap(method.getArguments(), arg -> {
                    if (arg instanceof J.NewArray) {
                        J.NewArray newArray = (J.NewArray) arg;
                        // Varargs-captured arrays have no type expression and no dimensions
                        if (newArray.getTypeExpression() == null && newArray.getDimensions().isEmpty()) {
                            return ListUtils.mapFirst(newArray.getInitializer(), e -> e.withPrefix(newArray.getPrefix()));
                        }
                    }
                    return arg;
                }));
            }

            @Override
            public <T extends J> J visitParentheses(J.Parentheses<T> parens, Integer integer) {
                J param = maybeParameter(parens.getTree());
                if (param instanceof Expression) {
                    return maybeParenthesize((Expression) param, getCursor());
                } else if (param != null) {
                    return param;
                }
                return super.visitParentheses(parens, integer);
            }

            @Override
            public J visitLiteral(J.Literal literal, Integer integer) {
                J param = maybeParameter(literal);
                if (param instanceof Expression) {
                    return maybeParenthesize((Expression) param, getCursor());
                } else if (param != null) {
                    return param;
                }
                return super.visitLiteral(literal, integer);
            }

            private @Nullable J maybeParameter(J j1) {
                return maybeParameter(j1, j1);
            }

            // marker carries the __pN__ comment; replaced supplies the whitespace preceding the placeholder
            private @Nullable J maybeParameter(J marker, J replaced) {
                Integer param = parameterIndex(marker.getPrefix());
                if (param != null) {
                    J j2 = spliceParameter(param);
                    // Markers the parser put on the placeholder describe the position it occupied rather than the
                    // placeholder itself — Groovy's `OmitParentheses`, say — so they belong to whatever takes it
                    for (Marker m : replaced.getMarkers().getMarkers()) {
                        j2 = j2.withMarkers(j2.getMarkers().addIfAbsent(m));
                    }
                    return j2.withPrefix(j2.getPrefix().withWhitespace(replaced.getPrefix().getWhitespace()));
                }
                return null;
            }
        }.visitNonNull(j, 0);
    }

    private static @Nullable Integer parameterIndex(Space space) {
        for (Comment comment : space.getComments()) {
            if (comment instanceof TextComment) {
                Matcher matcher = PATTERN_COMMENT.matcher(((TextComment) comment).getText());
                if (matcher.matches()) {
                    return Integer.valueOf(matcher.group(1));
                }
            }
        }
        return null;
    }
}
