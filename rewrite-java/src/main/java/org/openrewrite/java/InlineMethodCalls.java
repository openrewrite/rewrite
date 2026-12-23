/*
 * Copyright 2025 the original author or authors.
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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.SearchResult;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.lang.String.format;
import static java.util.Collections.emptySet;
import static java.util.Objects.requireNonNull;

@Incubating(since = "8.63.0")
@EqualsAndHashCode(callSuper = false)
@Value
public class InlineMethodCalls extends Recipe {
    private static final String IDENTIFIER = "\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*";
    private static final Pattern BARE_METHOD_CALL = Pattern.compile("^" + IDENTIFIER + "\\(");
    /// Shared by substitution and argument collection so both agree on which placeholders exist. Literals and member
    /// selects like `other.name` are consumed without a group, so a parameter's name inside them is left alone.
    private static final Pattern TEMPLATE_TOKEN = Pattern.compile(
            "\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'" +
            "|#\\{(?:(?<declared>" + IDENTIFIER + "):any\\([^}]*\\))?[^}]*}" +
            "|\\.\\s*" + IDENTIFIER +
            "|(?<reference>" + IDENTIFIER + ")");
    private static final Pattern PACKAGE_QUALIFIER = Pattern.compile("\\b(?:[a-z_][\\w$]*\\.)+(?=[A-Z])");
    private static final Pattern METHOD_PATTERN_PARTS = Pattern.compile("(\\S+)\\s+(\\S+?)\\s*\\((.*)\\)");
    private static final Set<String> NON_CALL_KEYWORDS = new HashSet<>(Arrays.asList(
            "assert", "case", "catch", "do", "else", "for", "if", "return", "switch", "synchronized", "throw",
            "try", "while", "yield"));

    @Option(displayName = "Method pattern",
            description = "A method pattern that is used to find matching method invocations.",
            example = "com.google.common.base.Preconditions checkNotNull(..)")
    String methodPattern;

    @Option(displayName = "Replacement template",
            description = "The replacement template for the method invocation. Parameters can be referenced using their names from the original method.",
            example = "java.util.Objects.requireNonNull(#{p0})")
    String replacement;

    @Option(displayName = "Imports",
            description = "List of regular imports to add when the replacement is made.",
            required = false,
            example = "[\"java.util.Objects\"]")
    @Nullable
    Set<String> imports;

    @Option(displayName = "Static imports",
            description = "List of static imports to add when the replacement is made.",
            required = false,
            example = "[\"java.util.Collections.emptyList\"]")
    @Nullable
    Set<String> staticImports;

    @Option(displayName = "Classpath from resources",
            description = "List of paths to JAR files on the classpath for parsing the replacement template.",
            required = false,
            example = "[\"guava-33.4.8-jre\"]")
    @Nullable
    Set<String> classpathFromResources;

    String displayName = "Inline method calls";

    @Override
    public String getInstanceNameSuffix() {
        String simplified = PACKAGE_QUALIFIER.matcher(methodPattern).replaceAll("").replace('$', '.');
        Matcher parts = METHOD_PATTERN_PARTS.matcher(simplified);
        if (!parts.matches()) {
            return format("to `%s`", simplified);
        }
        String type = parts.group(1);
        String method = parts.group(2);
        String parameters = parts.group(3);
        return "<constructor>".equals(method) ?
                format("to `new %s(%s)`", type, parameters) :
                format("to `%s#%s(%s)`", type, method, parameters);
    }

    String description = "Inline method calls using a template replacement pattern. " +
                "Supports both method invocations and constructor calls, with optional imports.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        MethodMatcher matcher = new MethodMatcher(methodPattern, true);
        return Preconditions.check(Preconditions.and(new IsJavaSource(),new UsesMethod<>(methodPattern)), new JavaVisitor<ExecutionContext>() {
            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                if (matcher.matches(method)) {
                    J replaced = replaceMethodCall(method, ctx);
                    if (replaced != null) {
                        return replaced;
                    }
                }
                return super.visitMethodInvocation(method, ctx);
            }

            @Override
            public J visitNewClass(J.NewClass newClass, ExecutionContext ctx) {
                if (matcher.matches(newClass)) {
                    J replaced = replaceMethodCall(newClass, ctx);
                    if (replaced != null) {
                        return replaced;
                    }
                }
                return super.visitNewClass(newClass, ctx);
            }

            private @Nullable J replaceMethodCall(MethodCall methodCall, ExecutionContext ctx) {
                JavaType.Method methodType = requireNonNull(methodCall.getMethodType());
                List<Expression> arguments = withoutEmpty(methodCall.getArguments());
                int spreadVarargs = spreadVarargsCount(methodType, arguments);
                if (spreadVarargs < 0 && arguments.size() != methodType.getParameterNames().size()) {
                    return null;
                }
                String templateString = createTemplateString(methodCall, methodType, spreadVarargs);
                if (templateString == null) {
                    return null;
                }
                Set<String> importsSet = imports != null ? imports : emptySet();
                Set<String> staticImportsSet = staticImports != null ? staticImports : emptySet();
                Object[] parameters =
                        createParameters(templateString, methodCall, methodType, arguments, spreadVarargs);
                J applied = applyJavaTemplate(templateString, parameters, methodCall, getCursor(),
                        withSpelledClass(methodCall, importsSet), staticImportsSet, ctx);
                if (spreadVarargs >= 0 && !spreadsIntoVarargs(applied, methodCall, methodType, arguments,
                        arguments.subList(arguments.size() - spreadVarargs, arguments.size()))) {
                    return null;
                }
                applied = attributeFromOriginal(methodCall, applied, arguments, importsSet, staticImportsSet, ctx);
                removeAndAddImports(methodCall, applied, importsSet, staticImportsSet);
                J formatted = keepPassedThroughFormatting(
                        methodCall,
                        splicedOnce(templateString, parameters),
                        keepSelectWrapped(methodCall, applied));
                return avoidMethodSelfReferences(methodCall, keepAttributedClazz(methodCall, formatted));
            }

            /// The template formats what it splices in as if it were new code. An argument or select that starts on a
            /// line indented as before keeps the caller's own layout, as its continuation lines are then still
            /// indented relative to the same line; one that moved to another line is left as the template formats it.
            private J keepPassedThroughFormatting(MethodCall original, Map<UUID, Expression> passedThrough,
                                                  J applied) {
                Map<UUID, String> originalIndents = startingLineIndents(original, passedThrough.keySet());
                Map<UUID, Expression> kept = new HashMap<>(passedThrough);
                while (true) {
                    J restored = restorePassedThrough(applied, kept);
                    Map<UUID, String> restoredIndents = startingLineIndents(restored, kept.keySet());
                    if (!kept.keySet().removeIf(id ->
                            !Objects.equals(originalIndents.get(id), restoredIndents.get(id)))) {
                        return restored;
                    }
                }
            }

            private J restorePassedThrough(J applied, Map<UUID, Expression> passedThrough) {
                return new JavaVisitor<Integer>() {
                    @Override
                    public J preVisit(J tree, Integer p) {
                        Expression passed = passedThrough.get(tree.getId());
                        if (passed == null) {
                            return tree;
                        }
                        stopAfterPreVisit();
                        return passed.withPrefix(tree.getPrefix()).withMarkers(tree.getMarkers());
                    }
                }.visitNonNull(applied, 0);
            }

            /// Empty where the tree starts on the line the call starts on, otherwise a newline followed by the
            /// indentation of the line it starts on.
            private Map<UUID, String> startingLineIndents(J tree, Set<UUID> ids) {
                return new JavaPrinter<Map<UUID, String>>() {
                    @Override
                    public @Nullable J visit(@Nullable Tree t, PrintOutputCapture<Map<UUID, String>> p) {
                        if (t instanceof J && ids.contains(t.getId())) {
                            PrintOutputCapture<Map<UUID, String>> prefix = new PrintOutputCapture<>(p.getContext());
                            visitSpace(((J) t).getPrefix(), Space.Location.ANY, prefix);
                            String before = p.getOut() + prefix.getOut();
                            int newline = before.lastIndexOf('\n');
                            p.getContext().put(t.getId(), newline < 0 ? "" :
                                    "\n" + before.substring(newline + 1, skipWhitespace(before, newline + 1)));
                        }
                        return super.visit(t, p);
                    }
                }.reduce((J) tree.withPrefix(Space.EMPTY), new PrintOutputCapture<>(new HashMap<>())).getContext();
            }

            /// A parameter the template refers to again is spliced in as a copy with new ids, which can not be told
            /// apart from code the template adds, so keeping only the first occurrence's layout would format the two
            /// differently.
            private Map<UUID, Expression> splicedOnce(String templateString, Object[] parameters) {
                Map<UUID, Expression> once = new HashMap<>();
                Matcher matcher = TEMPLATE_TOKEN.matcher(templateString);
                int index = 0;
                while (matcher.find()) {
                    String declared = matcher.group("declared");
                    if (declared != null) {
                        Object parameter = parameters[index++];
                        if (parameter instanceof Expression && !templateString.contains("#{" + declared + "}")) {
                            once.put(((Expression) parameter).getId(), (Expression) parameter);
                        }
                    }
                }
                return once;
            }

            /// The select stays wrapped before the call as in a fluent chain.
            private J keepSelectWrapped(MethodCall original, J applied) {
                JRightPadded<Expression> originalSelect = original instanceof J.MethodInvocation ?
                        ((J.MethodInvocation) original).getPadding().getSelect() : null;
                if (originalSelect != null && applied instanceof J.MethodInvocation) {
                    J.MethodInvocation invocation = (J.MethodInvocation) applied;
                    JRightPadded<Expression> select = invocation.getPadding().getSelect();
                    if (select != null && select.getElement().getId().equals(originalSelect.getElement().getId())) {
                        return invocation.getPadding().withSelect(select.withAfter(originalSelect.getAfter()));
                    }
                }
                return applied;
            }

            /// The original body passed the varargs array along, so each call now receiving its elements has to collect
            /// them as its own varargs, of a type that array would have been accepted as, or it is another overload.
            /// With no elements there is nothing to trace, so every varargs call of the template left without varargs
            /// arguments is taken for one of them and their number has to match.
            private boolean spreadsIntoVarargs(J applied, MethodCall original, JavaType.Method methodType,
                                               List<Expression> arguments, List<Expression> spread) {
                List<String> parameterNames = methodType.getParameterNames();
                int references = countReferences(replacement, parameterNames.get(parameterNames.size() - 1));
                List<JavaType> parameterTypes = methodType.getParameterTypes();
                JavaType varargsType = parameterTypes.get(parameterTypes.size() - 1);
                int receivers = 0;
                Set<UUID> substituted = new HashSet<>();
                for (Expression argument : arguments) {
                    substituted.add(argument.getId());
                }
                if (original instanceof J.MethodInvocation && ((J.MethodInvocation) original).getSelect() != null) {
                    substituted.add(requireNonNull(((J.MethodInvocation) original).getSelect()).getId());
                }
                for (MethodCall call : collectTemplateMethodCalls(applied, substituted)) {
                    List<Expression> callArguments = withoutEmpty(call.getArguments());
                    boolean receives = spread.isEmpty() ?
                            collectsAsVarargs(call.getMethodType(), callArguments, spread, varargsType) :
                            callArguments.stream().anyMatch(a -> a.getId().equals(spread.get(0).getId()));
                    if (receives) {
                        if (!collectsAsVarargs(call.getMethodType(), callArguments, spread, varargsType)) {
                            return false;
                        }
                        receivers++;
                    }
                }
                return receivers == references;
            }

            private boolean collectsAsVarargs(JavaType.@Nullable Method callType, List<Expression> callArguments,
                                              List<Expression> spread, JavaType varargsType) {
                if (callType == null || !callType.hasFlags(Flag.Varargs)) {
                    return false;
                }
                int varargsIndex = callType.getParameterTypes().size() - 1;
                JavaType callVarargsType = callType.getParameterTypes().get(varargsIndex);
                return callArguments.size() - spread.size() == varargsIndex &&
                       TypeUtils.isAssignableTo(callVarargsType, varargsType) &&
                       (spread.isEmpty() || callArguments.get(varargsIndex).getId().equals(spread.get(0).getId())) &&
                       (spread.size() != 1 || !TypeUtils.isAssignableTo(callVarargsType, spread.get(0).getType()));
            }

            private List<MethodCall> collectTemplateMethodCalls(J tree, Set<UUID> substituted) {
                return new JavaVisitor<List<MethodCall>>() {
                    @Override
                    public J preVisit(J tree, List<MethodCall> calls) {
                        if (substituted.contains(tree.getId())) {
                            stopAfterPreVisit();
                        } else if (tree instanceof MethodCall) {
                            calls.add((MethodCall) tree);
                        }
                        return tree;
                    }
                }.reduce(tree, new ArrayList<>());
            }

            private int spreadVarargsCount(JavaType.Method methodType, List<Expression> arguments) {
                List<JavaType> parameterTypes = methodType.getParameterTypes();
                if (!methodType.hasFlags(Flag.Varargs) || parameterTypes.isEmpty()) {
                    return -1;
                }
                int last = parameterTypes.size() - 1;
                if (arguments.size() == parameterTypes.size() &&
                        TypeUtils.isAssignableTo(parameterTypes.get(last), arguments.get(last).getType())) {
                    return -1;
                }
                return Math.max(arguments.size() - last, -1);
            }

            /// The template can not attribute a call when types in its signature are missing from the template's classpath.
            /// The class declaring the original call usually declares the replacement as well, with its full signature.
            private J attributeFromOriginal(MethodCall original, J applied, List<Expression> passedThrough,
                                            Set<String> importsSet, Set<String> staticImportsSet, ExecutionContext ctx) {
                if (!(applied instanceof MethodCall) || ((MethodCall) applied).getMethodType() != null ||
                        !isSiblingCall(original, applied)) {
                    return applied;
                }
                Set<UUID> passedThroughIds = new HashSet<>();
                for (Expression argument : passedThrough) {
                    passedThroughIds.add(argument.getId());
                }
                MethodCall call = (MethodCall) applied;
                List<Expression> arguments = ListUtils.map(call.getArguments(), argument ->
                        isUntyped(argument) && !containsAny(argument, passedThroughIds) ?
                                attributeAlone(original, argument, importsSet, staticImportsSet, ctx) : argument);
                JavaType.Method sibling = findSibling(requireNonNull(original.getMethodType()), call, arguments);
                if (sibling != null) {
                    arguments = ListUtils.map(arguments, (i, argument) -> argument == call.getArguments().get(i) ?
                            argument : inferFromTarget(argument, sibling.getParameterTypes().get(i)));
                }
                if (applied instanceof J.NewClass) {
                    J.NewClass newClass = ((J.NewClass) applied).withArguments(arguments);
                    return sibling == null ? newClass : newClass.withConstructorType(sibling);
                }
                J.MethodInvocation invocation = ((J.MethodInvocation) applied).withArguments(arguments);
                return sibling == null ? invocation :
                        invocation.withMethodType(sibling).withName(invocation.getName().withType(sibling));
            }

            private boolean isSiblingCall(MethodCall original, J applied) {
                if (applied instanceof J.NewClass) {
                    return isConstructorToConstructor(original);
                }
                if (!(original instanceof J.MethodInvocation) || !(applied instanceof J.MethodInvocation)) {
                    return false;
                }
                Expression originalSelect = ((J.MethodInvocation) original).getSelect();
                Expression select = ((J.MethodInvocation) applied).getSelect();
                return originalSelect == null ? select == null :
                        select != null && select.getId().equals(originalSelect.getId());
            }

            private boolean isUntyped(Expression expression) {
                return !(expression instanceof J.Empty) &&
                        (expression.getType() == null || expression.getType() instanceof JavaType.Unknown);
            }

            private boolean containsAny(J tree, Set<UUID> ids) {
                return new JavaVisitor<AtomicBoolean>() {
                    @Override
                    public J preVisit(J tree, AtomicBoolean found) {
                        if (ids.contains(tree.getId())) {
                            found.set(true);
                            stopAfterPreVisit();
                        }
                        return tree;
                    }
                }.reduce(tree, new AtomicBoolean()).get();
            }

            private Expression attributeAlone(MethodCall original, Expression argument, Set<String> importsSet,
                                              Set<String> staticImportsSet, ExecutionContext ctx) {
                J alone = applyJavaTemplate(argument.printTrimmed(getCursor()), new Object[0], original, getCursor(),
                        importsSet, staticImportsSet, ctx);
                return alone instanceof Expression && !isUntyped((Expression) alone) ?
                        alone.withPrefix(argument.getPrefix()) : argument;
            }

            /// Type arguments are invariant, so a call returning the parameter's own generic type infers its type arguments.
            private Expression inferFromTarget(Expression argument, JavaType parameterType) {
                if (!(argument instanceof J.MethodInvocation) || !hasOnlyConcreteTypeArguments(parameterType) ||
                        !TypeUtils.isOfClassType(argument.getType(),
                                ((JavaType.Parameterized) parameterType).getFullyQualifiedName())) {
                    return argument;
                }
                J.MethodInvocation invocation = (J.MethodInvocation) argument;
                JavaType.Method inferred = requireNonNull(invocation.getMethodType()).withReturnType(parameterType);
                return invocation.withMethodType(inferred).withName(invocation.getName().withType(inferred));
            }

            private boolean hasOnlyConcreteTypeArguments(JavaType type) {
                return type instanceof JavaType.Parameterized && ((JavaType.Parameterized) type).getTypeParameters().stream()
                        .allMatch(t -> t instanceof JavaType.Class || hasOnlyConcreteTypeArguments(t));
            }

            private JavaType.@Nullable Method findSibling(JavaType.Method original, MethodCall call,
                                                          List<Expression> arguments) {
                String name = call instanceof J.NewClass ? "<constructor>" :
                        ((J.MethodInvocation) call).getSimpleName();
                List<Expression> actual = withoutEmpty(arguments);
                JavaType.Method sibling = null;
                for (JavaType.Method candidate : original.getDeclaringType().getMethods()) {
                    if (name.equals(candidate.getName()) && accepts(candidate, actual)) {
                        if (sibling != null) {
                            return null;
                        }
                        sibling = candidate;
                    }
                }
                return sibling == null ? null : sibling.withDeclaringType(original.getDeclaringType());
            }

            private boolean accepts(JavaType.Method candidate, List<Expression> arguments) {
                List<JavaType> parameterTypes = candidate.getParameterTypes();
                if (candidate.hasFlags(Flag.Varargs) || parameterTypes.size() != arguments.size()) {
                    return false;
                }
                for (int i = 0; i < arguments.size(); i++) {
                    if (!accepts(parameterTypes.get(i), arguments.get(i))) {
                        return false;
                    }
                }
                return true;
            }

            /// Compares erased types, as an argument attributed on its own lacks the type arguments its target implies.
            private boolean accepts(JavaType parameterType, Expression argument) {
                if (isUntyped(argument)) {
                    return true;
                }
                JavaType argumentType = argument.getType();
                if (argumentType == JavaType.Primitive.Null) {
                    return !(parameterType instanceof JavaType.Primitive);
                }
                JavaType.FullyQualified erased = TypeUtils.asFullyQualified(parameterType);
                return TypeUtils.isAssignableTo(parameterType, argumentType) ||
                        erased != null && TypeUtils.isAssignableTo(erased.getFullyQualifiedName(), argumentType);
            }

            /// The template can not attribute the class it constructs without a classpath that holds it, which
            /// would otherwise leave the new call untyped and its import looking unused.
            private J keepAttributedClazz(MethodCall original, J applied) {
                if (isConstructorToConstructor(original) && applied instanceof J.NewClass) {
                    TypeTree originalClazz = ((J.NewClass) original).getClazz();
                    TypeTree appliedClazz = ((J.NewClass) applied).getClazz();
                    if (originalClazz != null && appliedClazz != null) {
                        return ((J.NewClass) applied).withClazz(originalClazz.withPrefix(appliedClazz.getPrefix()));
                    }
                }
                return applied;
            }

            private boolean isConstructorToConstructor(MethodCall original) {
                return original instanceof J.NewClass && replacement.startsWith("this(");
            }

            /// The template spells the constructed class as the original call does, so the type that spelling starts
            /// with is one the file already imports, which only the template's own parser has to be told about.
            private Set<String> withSpelledClass(MethodCall original, Set<String> templateImports) {
                if (!isConstructorToConstructor(original)) {
                    return templateImports;
                }
                JavaType.FullyQualified spelled = TypeUtils.asFullyQualified(
                        firstNameType(((J.NewClass) original).getClazz()));
                if (spelled == null || spelled.getPackageName().isEmpty()) {
                    return templateImports;
                }
                Set<String> withClass = new LinkedHashSet<>(templateImports);
                withClass.add(spelled.getFullyQualifiedName().replace('$', '.'));
                return withClass;
            }

            private @Nullable JavaType firstNameType(@Nullable J clazz) {
                if (clazz instanceof J.ParameterizedType) {
                    return firstNameType(((J.ParameterizedType) clazz).getClazz());
                }
                if (clazz instanceof J.FieldAccess) {
                    return firstNameType(((J.FieldAccess) clazz).getTarget());
                }
                return clazz instanceof J.Identifier ? ((J.Identifier) clazz).getType() : null;
            }

            private void removeAndAddImports(MethodCall method, J applied, Set<String> templateImports, Set<String> templateStaticImports) {
                Set<String> originalImports = findOriginalImports(method);
                Set<String> untypedNames = findUntypedNames(applied);

                // Remove regular and static imports that are no longer needed
                for (String originalImport : originalImports) {
                    if (!templateImports.contains(originalImport) &&
                            !templateStaticImports.contains(originalImport)) {
                        maybeRemoveImport(originalImport);
                    }
                }

                // Add new regular imports needed by the template
                for (String importStr : templateImports) {
                    if (!originalImports.contains(importStr)) {
                        String simpleName = importStr.substring(importStr.lastIndexOf('.') + 1);
                        maybeAddImport(importStr, !untypedNames.contains(simpleName));
                    }
                }

                // Add new static imports needed by the template
                for (String staticImport : templateStaticImports) {
                    if (!originalImports.contains(staticImport)) {
                        int lastDot = staticImport.lastIndexOf('.');
                        if (0 < lastDot) {
                            maybeAddImport(
                                    staticImport.substring(0, lastDot),
                                    staticImport.substring(lastDot + 1));
                        }
                    }
                }
            }

            /// An incomplete template classpath can leave a type name unattributed, in which case its import would
            /// look unused.
            private Set<String> findUntypedNames(J applied) {
                return new JavaVisitor<Set<String>>() {
                    @Override
                    public J visitIdentifier(J.Identifier identifier, Set<String> names) {
                        if (TypeUtils.asFullyQualified(identifier.getType()) == null && identifier.getFieldType() == null) {
                            names.add(identifier.getSimpleName());
                        }
                        return super.visitIdentifier(identifier, names);
                    }
                }.reduce(applied, new HashSet<>());
            }

            private Set<String> findOriginalImports(MethodCall method) {
                // Collect all regular and static imports used in the original method call
                return new JavaVisitor<Set<String>>() {
                    @Override
                    public @Nullable JavaType visitType(@Nullable JavaType javaType, Set<String> imports) {
                        JavaType jt = super.visitType(javaType, imports);
                        if (jt instanceof JavaType.FullyQualified) {
                            imports.add(((JavaType.FullyQualified) jt).getFullyQualifiedName());
                        }
                        return jt;
                    }

                    @Override
                    public J visitMethodInvocation(J.MethodInvocation methodInvocation, Set<String> staticImports) {
                        J.MethodInvocation mi = (J.MethodInvocation) super.visitMethodInvocation(methodInvocation, staticImports);
                        // Check if this is a static method invocation without a select (meaning it might be statically imported)
                        JavaType.Method methodType = mi.getMethodType();
                        if (mi.getSelect() == null && methodType != null && methodType.hasFlags(Flag.Static)) {
                            staticImports.add(format("%s.%s",
                                    methodType.getDeclaringType().getFullyQualifiedName(),
                                    methodType.getName()));
                        }
                        return mi;
                    }

                    @Override
                    public J visitIdentifier(J.Identifier identifier, Set<String> staticImports) {
                        J.Identifier id = (J.Identifier) super.visitIdentifier(identifier, staticImports);
                        // Check if this is a static field reference
                        JavaType.Variable fieldType = id.getFieldType();
                        if (fieldType != null && fieldType.hasFlags(Flag.Static)) {
                            if (fieldType.getOwner() instanceof JavaType.FullyQualified) {
                                staticImports.add(format("%s.%s",
                                        ((JavaType.FullyQualified) fieldType.getOwner()).getFullyQualifiedName(),
                                        fieldType.getName()));
                            }
                        }
                        return id;
                    }
                }.reduce(method, new HashSet<>());
            }

            J applyJavaTemplate(String templateString, Object[] parameters, MethodCall methodCall, Cursor cursor,
                                Set<String> importsSet, Set<String> staticImportsSet, ExecutionContext ctx) {
                JavaTemplate.Builder templateBuilder = JavaTemplate.builder(templateString)
                        .contextSensitive()
                        .imports(importsSet.toArray(new String[0]))
                        .staticImports(staticImportsSet.toArray(new String[0]));
                if (classpathFromResources != null && !classpathFromResources.isEmpty()) {
                    templateBuilder.javaParser(JavaParser.fromJavaVersion()
                            .classpathFromResources(ctx, classpathFromResources.toArray(new String[0])));
                }
                return templateBuilder.build()
                        .apply(cursor, methodCall.getCoordinates().replace(), parameters);
            }

            private @Nullable String createTemplateString(MethodCall original, JavaType.Method methodType,
                                                          int spreadVarargs) {
                String templateString;
                List<String> placeholders = methodType.getParameterNames();
                if (isConstructorToConstructor(original)) {
                    // Spelled as the original call does to keep its type arguments or diamond
                    TypeTree clazz = ((J.NewClass) original).getClazz();
                    String className = clazz == null ? methodType.getDeclaringType().getClassName() : clazz.printTrimmed(getCursor());
                    templateString = "new " + className + replacement.substring(4);
                } else if (original instanceof J.MethodInvocation &&
                        ((J.MethodInvocation) original).getSelect() == null &&
                        replacement.startsWith("this.")) {
                    templateString = replacement.substring(5);
                } else if (original instanceof J.MethodInvocation &&
                        ((J.MethodInvocation) original).getSelect() != null &&
                        BARE_METHOD_CALL.matcher(replacement).find()) {
                    // Original had a select but replacement is a bare method call; preserve the select
                    templateString = "#{this:any()}." + replacement;
                } else {
                    templateString = replacement;
                    if (original instanceof J.MethodInvocation && ((J.MethodInvocation) original).getSelect() != null) {
                        placeholders = ListUtils.concat(placeholders, "this");
                    }
                }
                List<String> parameterNames = methodType.getParameterNames();
                String varargsName = spreadVarargs < 0 ? null : parameterNames.get(parameterNames.size() - 1);
                return substituteParameters(templateString, placeholders, varargsName, spreadVarargs);
            }

            private Object[] createParameters(String templateString, MethodCall original, JavaType.Method methodType,
                                              List<Expression> arguments, int spreadVarargs) {
                Map<String, Expression> lookup = new HashMap<>();
                if (original instanceof J.MethodInvocation) {
                    Expression select = ((J.MethodInvocation) original).getSelect();
                    if (select != null) {
                        lookup.put("this", select);
                    }
                }
                List<String> originalParameterNames = methodType.getParameterNames();
                int spreadFrom = spreadVarargs < 0 ? originalParameterNames.size() : originalParameterNames.size() - 1;
                for (int i = 0; i < spreadFrom; i++) {
                    lookup.put(originalParameterNames.get(i), arguments.get(i));
                }
                for (int i = 0; i < spreadVarargs; i++) {
                    lookup.put(varargsPlaceholder(originalParameterNames.get(spreadFrom), i),
                            arguments.get(spreadFrom + i));
                }
                List<Object> parameters = new ArrayList<>();
                Matcher matcher = TEMPLATE_TOKEN.matcher(templateString);
                while (matcher.find()) {
                    String declared = matcher.group("declared");
                    if (declared != null) {
                        if (!lookup.containsKey(declared)) {
                            throw new IllegalArgumentException(format(
                                    "Placeholder `%s` in replacement `%s` matches no argument of `%s`.",
                                    declared, replacement, original));
                        }
                        parameters.add(lookup.get(declared));
                    }
                }
                return parameters.toArray();
            }

            private J avoidMethodSelfReferences(MethodCall original, J replacement) {
                JavaType.Method replacementMethodType = replacement instanceof MethodCall ?
                        ((MethodCall) replacement).getMethodType() : null;
                if (replacementMethodType == null) {
                    return replacement;
                }

                Cursor cursor = getCursor();
                while ((cursor = cursor.getParent()) != null) {
                    Object value = cursor.getValue();

                    JavaType.Method cursorMethodType;
                    if (value instanceof MethodCall) {
                        cursorMethodType = ((MethodCall) value).getMethodType();
                    } else if (value instanceof J.MethodDeclaration) {
                        cursorMethodType = ((J.MethodDeclaration) value).getMethodType();
                    } else {
                        continue;
                    }
                    if (TypeUtils.isOfType(replacementMethodType, cursorMethodType)) {
                        return original;
                    }
                }
                return replacement;
            }
        });
    }

    /// The replacement is Java source applied with a [JavaTemplate], so other languages sharing the Java LST are out
    /// of scope.
    private static class IsJavaSource extends TreeVisitor<Tree, ExecutionContext> {
        @Override
        public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
            return tree instanceof J.CompilationUnit ? SearchResult.found(tree) : tree;
        }
    }

    /// A spread varargs parameter becomes one placeholder per trailing argument, which only reads right where it stands
    /// as a whole argument, so any other use of it yields `null`.
    private static @Nullable String substituteParameters(String template, List<String> parameterNames,
                                                         @Nullable String varargsName, int varargsCount) {
        StringBuilder result = new StringBuilder();
        Set<String> declared = new HashSet<>();
        Matcher matcher = TEMPLATE_TOKEN.matcher(template);
        int copied = 0;
        while (matcher.find()) {
            String reference = matcher.group("reference");
            String declaredName = matcher.group("declared");
            if (declaredName != null) {
                if (declaredName.equals(varargsName)) {
                    return null;
                }
                declared.add(declaredName);
            } else if (reference != null && parameterNames.contains(reference)) {
                result.append(template, copied, matcher.start());
                copied = matcher.end();
                if (reference.equals(varargsName)) {
                    if (!isWholeArgument(template, matcher.start(), matcher.end())) {
                        return null;
                    }
                    if (varargsCount == 0) {
                        removePrecedingComma(result);
                    }
                    for (int i = 0; i < varargsCount; i++) {
                        result.append(i == 0 ? "" : ", ")
                                .append(placeholder(varargsPlaceholder(reference, i), declared));
                    }
                } else {
                    result.append(placeholder(reference, declared));
                }
            }
        }
        return result.append(template, copied, template.length()).toString();
    }

    private static List<Expression> withoutEmpty(List<Expression> arguments) {
        return ListUtils.filter(arguments, a -> !(a instanceof J.Empty));
    }

    private static int countReferences(String template, String name) {
        int count = 0;
        Matcher matcher = TEMPLATE_TOKEN.matcher(template);
        while (matcher.find()) {
            if (name.equals(matcher.group("reference"))) {
                count++;
            }
        }
        return count;
    }

    private static String placeholder(String name, Set<String> declared) {
        return declared.add(name) ? "#{" + name + ":any()}" : "#{" + name + "}";
    }

    private static String varargsPlaceholder(String varargsName, int index) {
        return varargsName + "$" + index;
    }

    private static boolean isWholeArgument(String template, int start, int end) {
        int before = skipWhitespaceBackwards(template, start - 1);
        int after = skipWhitespace(template, end);
        return before >= 0 && (template.charAt(before) == '(' || template.charAt(before) == ',') &&
               after < template.length() && template.charAt(after) == ')' &&
               opensArgumentList(template, enclosingOpener(template, before));
    }

    private static int enclosingOpener(String template, int from) {
        int depth = 0;
        for (int i = from; i >= 0; i--) {
            char c = template.charAt(i);
            if (c == '"' || c == '\'') {
                i = template.lastIndexOf(c, i - 1);
                if (i < 0) {
                    return -1;
                }
            } else if (c == ')' || c == ']' || c == '}') {
                depth++;
            } else if (c == '(' || c == '[' || c == '{') {
                if (depth == 0) {
                    return i;
                }
                depth--;
            }
        }
        return -1;
    }

    private static boolean opensArgumentList(String template, int opener) {
        if (opener < 0 || template.charAt(opener) != '(') {
            return false;
        }
        int nameEnd = skipWhitespaceBackwards(template, opener - 1);
        if (nameEnd < 0) {
            return false;
        }
        if (template.charAt(nameEnd) == '>') {
            return nameEnd == 0 || template.charAt(nameEnd - 1) != '-';
        }
        if (!Character.isJavaIdentifierPart(template.charAt(nameEnd))) {
            return false;
        }
        int nameStart = nameEnd;
        while (nameStart > 0 && Character.isJavaIdentifierPart(template.charAt(nameStart - 1))) {
            nameStart--;
        }
        return Character.isJavaIdentifierStart(template.charAt(nameStart)) &&
               !NON_CALL_KEYWORDS.contains(template.substring(nameStart, nameEnd + 1));
    }

    private static int skipWhitespaceBackwards(String s, int from) {
        int i = from;
        while (i >= 0 && Character.isWhitespace(s.charAt(i))) {
            i--;
        }
        return i;
    }

    private static void removePrecedingComma(StringBuilder result) {
        int end = result.length();
        while (end > 0 && Character.isWhitespace(result.charAt(end - 1))) {
            end--;
        }
        if (end > 0 && result.charAt(end - 1) == ',') {
            result.setLength(end - 1);
        }
    }

    private static int skipWhitespace(String s, int from) {
        int i = from;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i;
    }
}
