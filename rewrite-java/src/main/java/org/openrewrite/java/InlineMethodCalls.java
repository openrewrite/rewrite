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
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.SearchResult;

import javax.lang.model.SourceVersion;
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
    private static final Pattern BARE_METHOD_CALL = Pattern.compile("^\\s*(" + IDENTIFIER + ")\\s*\\(");
    private static final Pattern CONSTRUCTOR_DELEGATION = Pattern.compile("^\\s*this\\s*(?=\\()");
    /// Shared by substitution and argument collection so both agree on which placeholders exist. Literals and member
    /// selects like `other.name` are consumed without a group, so a parameter's name inside them is left alone.
    private static final Pattern TEMPLATE_TOKEN = Pattern.compile(
            "\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'" +
            "|\\d[\\w.]*" +
            "|#\\{(?:(?<declared>" + IDENTIFIER + "):any\\([^}]*\\))?[^}]*}" +
            "|\\.\\s*" + IDENTIFIER +
            "|(?<reference>" + IDENTIFIER + ")");
    private static final Pattern LAMBDA_PARAMETERS = Pattern.compile("(" + IDENTIFIER + "|\\([^()]*\\))\\s*->");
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
                if (parameterNamesDiffer(methodType.getParameterNames())) {
                    return null;
                }
                if (methodCall instanceof J.NewClass && ((J.NewClass) methodCall).getBody() != null &&
                        !isConstructorToConstructor(methodCall)) {
                    return null;
                }
                if (methodCall instanceof J.MethodInvocation &&
                        !canReplaceConstructorCall(((J.MethodInvocation) methodCall).getSimpleName())) {
                    return null;
                }
                String templateString = createTemplateString(methodCall, methodType, spreadVarargs);
                if (templateString == null ||
                        !evaluatesOnce(templateString, methodCall, methodType, arguments, spreadVarargs)) {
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
                if (resolvesToOtherOverload(applied, templateString, parameters, methodCall, methodType, arguments,
                        withSpelledClass(methodCall, importsSet), staticImportsSet, ctx)) {
                    return null;
                }
                if (!keepsEvaluationOrder(applied, methodCall, arguments)) {
                    return null;
                }
                removeAndAddImports(methodCall, importsSet, staticImportsSet);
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

            /// The original body was compiled with the types of the parameters. An argument of a narrower type, such as an
            /// `int` passed for a `long`, can make the inlined call pick another overload than that body did.
            private boolean resolvesToOtherOverload(J applied, String templateString, Object[] parameters,
                                                    MethodCall original, JavaType.Method methodType,
                                                    List<Expression> arguments, Set<String> importsSet,
                                                    Set<String> staticImportsSet, ExecutionContext ctx) {
                String typedTemplate = templateString;
                List<String> names = methodType.getParameterNames();
                List<JavaType> types = methodType.getParameterTypes();
                for (int i = 0; i < Math.min(names.size(), arguments.size()); i++) {
                    String declared = erasedName(types.get(i));
                    if (declared != null && !declared.endsWith("[]") && !declared.equals(erasedName(arguments.get(i).getType()))) {
                        typedTemplate = typedTemplate.replace("#{" + names.get(i) + ":any()}",
                                "#{" + names.get(i) + ":any(" + declared + ")}");
                    }
                }
                if (typedTemplate.equals(templateString)) {
                    return false;
                }
                J typed = applyJavaTemplate(typedTemplate, parameters, original, getCursor(), importsSet,
                        staticImportsSet, ctx);
                Set<UUID> substituted = new HashSet<>();
                for (Object parameter : parameters) {
                    substituted.add(((Expression) parameter).getId());
                }
                List<MethodCall> actualCalls = collectTemplateMethodCalls(applied, substituted);
                List<MethodCall> intendedCalls = collectTemplateMethodCalls(typed, substituted);
                if (actualCalls.size() != intendedCalls.size()) {
                    return false;
                }
                for (int i = 0; i < actualCalls.size(); i++) {
                    JavaType.Method actual = actualCalls.get(i).getMethodType();
                    JavaType.Method intended = intendedCalls.get(i).getMethodType();
                    if (actual != null && intended != null &&
                            !declaredParameters(actual).equals(declaredParameters(intended))) {
                        return true;
                    }
                }
                return false;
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

            /// The template can not attribute the class it constructs without a classpath that holds it, which
            /// would otherwise leave the new call untyped and its import looking unused.
            private J keepAttributedClazz(MethodCall original, J applied) {
                if (isConstructorToConstructor(original) && applied instanceof J.NewClass) {
                    applied = keepAnonymousClass((J.NewClass) original, (J.NewClass) applied);
                    TypeTree originalClazz = ((J.NewClass) original).getClazz();
                    TypeTree appliedClazz = ((J.NewClass) applied).getClazz();
                    if (originalClazz != null && appliedClazz != null) {
                        return ((J.NewClass) applied).withClazz(originalClazz.withPrefix(appliedClazz.getPrefix()));
                    }
                }
                return applied;
            }

            /// An anonymous class has a constructor of its own, with the parameters of the one it calls.
            private J.NewClass keepAnonymousClass(J.NewClass original, J.NewClass applied) {
                if (original.getBody() == null) {
                    return applied;
                }
                JavaType.Method anonymous = original.getConstructorType();
                JavaType.Method called = applied.getConstructorType();
                if (anonymous != null && called != null) {
                    applied = applied.withConstructorType(called
                            .withDeclaringType(anonymous.getDeclaringType())
                            .withReturnType(anonymous.getReturnType())
                            .withFlags(anonymous.getFlags()));
                }
                return applied.withBody(original.getBody());
            }

            /// A constructor starts with a call to another constructor. `this(...)` in the replacement stands for one of the
            /// same class, so it can not replace a subclass's `super(...)`, and nothing else can replace either call.
            private boolean canReplaceConstructorCall(String name) {
                return !"super".equals(name) &&
                       (!"this".equals(name) || CONSTRUCTOR_DELEGATION.matcher(replacement).find());
            }

            private boolean isConstructorToConstructor(MethodCall original) {
                return original instanceof J.NewClass && CONSTRUCTOR_DELEGATION.matcher(replacement).find();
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

            private void removeAndAddImports(MethodCall method, Set<String> templateImports, Set<String> templateStaticImports) {
                Set<String> originalImports = findOriginalImports(method);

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
                        maybeAddImport(importStr);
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
                    templateString = "new " + className + CONSTRUCTOR_DELEGATION.matcher(replacement).replaceFirst("");
                } else if (original instanceof J.MethodInvocation &&
                        ((J.MethodInvocation) original).getSelect() == null &&
                        replacement.trim().startsWith("this.")) {
                    templateString = replacement.trim().substring(5);
                } else if (original instanceof J.MethodInvocation &&
                        ((J.MethodInvocation) original).getSelect() != null &&
                        isBareCallOnReceiver()) {
                    // Original had a select but replacement is a bare method call; preserve the select
                    templateString = "#{this:any()}." + replacement.trim();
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

            /// The replacement refers to parameters by the names in one version of the library's source. The class files of
            /// another version can hold other names, or none when compiled without `-parameters` or `-g`, in which case the
            /// compiler makes up `arg0`, `arg1`, and so on. That leaves a parameter unused, next to a name nothing declares.
            private boolean parameterNamesDiffer(List<String> parameterNames) {
                String template = PACKAGE_QUALIFIER.matcher(replacement).replaceAll("");
                Set<String> unused = new HashSet<>(parameterNames);
                Set<String> unknown = new HashSet<>();
                Matcher matcher = TEMPLATE_TOKEN.matcher(template);
                while (matcher.find()) {
                    String declared = matcher.group("declared");
                    String name = declared == null ? matcher.group("reference") : declared;
                    if (parameterNames.contains(name)) {
                        unused.remove(name);
                    } else if (name != null && !Character.isUpperCase(name.charAt(0)) &&
                            !SourceVersion.isKeyword(name) &&
                            !template.startsWith("::", matcher.start() - 2) &&
                            !template.startsWith("(", skipWhitespace(template, matcher.end())) &&
                            !isStaticallyImported(name)) {
                        unknown.add(name);
                    }
                }
                unknown.removeAll(lambdaParameters(template));
                return !unknown.isEmpty() && !unused.isEmpty();
            }

            private Set<String> lambdaParameters(String template) {
                Set<String> names = new HashSet<>();
                Matcher lambda = LAMBDA_PARAMETERS.matcher(template);
                while (lambda.find()) {
                    Matcher name = TEMPLATE_TOKEN.matcher(lambda.group(1));
                    while (name.find()) {
                        names.add(name.group("reference"));
                    }
                }
                return names;
            }

            private boolean isBareCallOnReceiver() {
                Matcher bareCall = BARE_METHOD_CALL.matcher(replacement);
                return bareCall.find() && !isStaticallyImported(bareCall.group(1));
            }

            private boolean isStaticallyImported(String name) {
                return staticImports != null && staticImports.stream().anyMatch(i -> i.endsWith("." + name));
            }

            /// The original call evaluates its select and each argument once, also where the body uses a parameter
            /// several times or not at all. Only one without side effects can be repeated, and one that is left out also
            /// must not throw.
            private boolean evaluatesOnce(String templateString, MethodCall original, JavaType.Method methodType,
                                          List<Expression> arguments, int spreadVarargs) {
                if (original instanceof J.MethodInvocation && ((J.MethodInvocation) original).getSelect() != null &&
                        hasSideEffects(((J.MethodInvocation) original).getSelect()) &&
                        countPlaceholders(templateString, "this") != 1) {
                    return false;
                }
                List<String> names = methodType.getParameterNames();
                int spreadFrom = spreadVarargs < 0 ? names.size() : names.size() - 1;
                for (int i = 0; i < arguments.size(); i++) {
                    String name = i < spreadFrom ? names.get(i) :
                            varargsPlaceholder(names.get(spreadFrom), i - spreadFrom);
                    int uses = countPlaceholders(templateString, name);
                    if (uses != 1 && hasSideEffects(arguments.get(i)) ||
                            uses == 0 && mayThrow(arguments.get(i), parameterType(methodType, i, spreadVarargs >= 0))) {
                        return false;
                    }
                }
                return true;
            }

            /// The original call evaluates its select and arguments from left to right before any code of the body runs.
            /// One with side effects can not trade places with another, and not run after a call the template adds or in
            /// a lambda.
            private boolean keepsEvaluationOrder(J applied, MethodCall original, List<Expression> arguments) {
                List<Expression> ordered = new ArrayList<>();
                if (original instanceof J.MethodInvocation && ((J.MethodInvocation) original).getSelect() != null) {
                    ordered.add(((J.MethodInvocation) original).getSelect());
                }
                ordered.addAll(arguments);
                Map<UUID, Integer> positions = new HashMap<>();
                boolean[] sideEffects = new boolean[ordered.size()];
                for (int i = 0; i < ordered.size(); i++) {
                    if (!(ordered.get(i) instanceof J.Literal)) {
                        positions.put(ordered.get(i).getId(), i);
                    }
                    sideEffects[i] = hasSideEffects(ordered.get(i));
                }
                AtomicBoolean kept = new AtomicBoolean(true);
                new JavaVisitor<Integer>() {
                    private final Set<Integer> evaluated = new HashSet<>();
                    private boolean called;
                    private int lambdas;

                    @Override
                    public @Nullable J visit(@Nullable Tree tree, Integer p) {
                        Integer position = tree == null ? null : positions.get(tree.getId());
                        if (position != null) {
                            if (sideEffects[position] && (called || lambdas > 0) ||
                                    evaluated.stream().anyMatch(e -> e > position && (sideEffects[e] || sideEffects[position]))) {
                                kept.set(false);
                            }
                            evaluated.add(position);
                            return (J) tree;
                        }
                        if (tree instanceof J.Lambda) {
                            lambdas++;
                            super.visit(tree, p);
                            lambdas--;
                            return (J) tree;
                        }
                        J visited = super.visit(tree, p);
                        if (tree instanceof MethodCall && lambdas == 0) {
                            called = true;
                        }
                        return visited;
                    }
                }.visit(applied, 0);
                return kept.get();
            }

            private int countPlaceholders(String templateString, String name) {
                return StringUtils.countOccurrences(templateString, "#{" + name + ":any()}") +
                       StringUtils.countOccurrences(templateString, "#{" + name + "}");
            }

            /// Whether evaluating the expression runs other code or changes a variable. The bodies of lambdas and
            /// anonymous classes are not evaluated with it.
            private boolean hasSideEffects(Expression expression) {
                return new JavaIsoVisitor<AtomicBoolean>() {
                    @Override
                    public J preVisit(J tree, AtomicBoolean found) {
                        if (tree instanceof J.Lambda) {
                            stopAfterPreVisit();
                        } else if (tree instanceof J.MethodInvocation || tree instanceof J.NewClass ||
                                tree instanceof J.Assignment ||
                                tree instanceof J.AssignmentOperation ||
                                tree instanceof J.Unary && ((J.Unary) tree).getOperator().isModifying()) {
                            found.set(true);
                            stopAfterPreVisit();
                        }
                        return tree;
                    }
                }.reduce(expression, new AtomicBoolean()).get();
            }

            private @Nullable JavaType parameterType(JavaType.Method methodType, int argument, boolean spread) {
                List<JavaType> types = methodType.getParameterTypes();
                if (argument < types.size() - 1 || !spread) {
                    return types.get(argument);
                }
                JavaType last = types.get(types.size() - 1);
                return last instanceof JavaType.Array ? ((JavaType.Array) last).getElemType() : last;
            }

            /// Whether evaluating the expression, as a value of the target type, may end with an exception. Only
            /// expressions that are known not to throw are ruled out.
            private boolean mayThrow(@Nullable Expression expression, @Nullable JavaType target) {
                if (expression == null || isPrimitive(target) && !isPrimitive(expression.getType())) {
                    return true; // unboxing null throws
                }
                if (expression instanceof J.Literal || expression instanceof J.Identifier ||
                        expression instanceof J.Lambda) {
                    return false;
                }
                if (expression instanceof J.Parentheses) {
                    J tree = ((J.Parentheses<?>) expression).getTree();
                    return !(tree instanceof Expression) || mayThrow((Expression) tree, target);
                }
                if (expression instanceof J.FieldAccess) {
                    J.FieldAccess field = (J.FieldAccess) expression;
                    JavaType.Variable variable = field.getName().getFieldType();
                    return !"class".equals(field.getSimpleName()) &&
                            isValue(field.getTarget()) && !isThis(field.getTarget()) &&
                            (variable == null || !variable.hasFlags(Flag.Static) || mayThrow(field.getTarget(), null));
                }
                if (expression instanceof J.MemberReference) {
                    Expression containing = ((J.MemberReference) expression).getContaining();
                    return isValue(containing) && !isThis(containing);
                }
                if (expression instanceof J.NewArray) {
                    J.NewArray array = (J.NewArray) expression;
                    JavaType element = array.getType() instanceof JavaType.Array ?
                            ((JavaType.Array) array.getType()).getElemType() : null;
                    return element == null ||
                            array.getDimensions().stream().anyMatch(d -> !isNonNegativeLiteral(d.getIndex())) ||
                            array.getInitializer() != null &&
                                    array.getInitializer().stream().anyMatch(e -> mayThrow(e, element));
                }
                if (expression instanceof J.TypeCast) {
                    Expression value = ((J.TypeCast) expression).getExpression();
                    JavaType type = expression.getType();
                    return !J.Literal.isLiteralValue(value, null) &&
                            !(isPrimitive(type) && isPrimitive(value.getType())) &&
                            !TypeUtils.isAssignableTo(type, value.getType()) ||
                            mayThrow(value, type);
                }
                if (expression instanceof J.InstanceOf) {
                    return mayThrow(((J.InstanceOf) expression).getExpression(), null);
                }
                if (expression instanceof J.Unary) {
                    return mayThrow(((J.Unary) expression).getExpression(), expression.getType());
                }
                if (expression instanceof J.Binary) {
                    return mayThrow((J.Binary) expression);
                }
                if (expression instanceof J.Ternary) {
                    J.Ternary ternary = (J.Ternary) expression;
                    return mayThrow(ternary.getCondition(), JavaType.Primitive.Boolean) ||
                            mayThrow(ternary.getTruePart(), ternary.getType()) ||
                            mayThrow(ternary.getFalsePart(), ternary.getType());
                }
                return true;
            }

            private boolean mayThrow(J.Binary binary) {
                Expression left = binary.getLeft();
                Expression right = binary.getRight();
                if (mayThrow(left, null) || mayThrow(right, null)) {
                    return true;
                }
                boolean primitive = isPrimitive(left.getType()) && isPrimitive(right.getType());
                switch (binary.getOperator()) {
                    case Division:
                    case Modulo:
                        return !primitive || !isFloatingPoint(binary.getType()) && !isNonZeroLiteral(right);
                    case Equal:
                    case NotEqual:
                        return isPrimitive(left.getType()) != isPrimitive(right.getType());
                    case Addition:
                        // Concatenation calls `toString()` of an object
                        return !primitive && !(TypeUtils.isString(binary.getType()) &&
                                isStringOrPrimitive(left.getType()) && isStringOrPrimitive(right.getType()));
                    default:
                        return !primitive;
                }
            }

            private boolean isPrimitive(@Nullable JavaType type) {
                return type instanceof JavaType.Primitive && type != JavaType.Primitive.String &&
                        type != JavaType.Primitive.Null && type != JavaType.Primitive.None;
            }

            /// Whether concatenation turns a value of the type into a string without calling code of the program.
            private boolean isStringOrPrimitive(@Nullable JavaType type) {
                return type instanceof JavaType.Primitive || TypeUtils.isString(type) ||
                        type instanceof JavaType.FullyQualified &&
                                JavaType.Primitive.fromClassName(((JavaType.FullyQualified) type).getFullyQualifiedName()) != null;
            }

            private boolean isFloatingPoint(@Nullable JavaType type) {
                return type == JavaType.Primitive.Double || type == JavaType.Primitive.Float;
            }

            private boolean isNonZeroLiteral(Expression expression) {
                Object value = expression instanceof J.Literal ? ((J.Literal) expression).getValue() : null;
                return value instanceof Number && ((Number) value).longValue() != 0;
            }

            private boolean isNonNegativeLiteral(Expression expression) {
                Object value = expression instanceof J.Literal ? ((J.Literal) expression).getValue() : null;
                return value instanceof Number && ((Number) value).longValue() >= 0 || expression instanceof J.Empty;
            }

            private boolean isThis(Expression expression) {
                if (expression instanceof J.FieldAccess) {
                    return isThis(((J.FieldAccess) expression).getName());
                }
                return expression instanceof J.Identifier &&
                        ("this".equals(((J.Identifier) expression).getSimpleName()) ||
                                "super".equals(((J.Identifier) expression).getSimpleName()));
            }

            /// Whether the expression is a value, and not the name of a type or a package.
            private boolean isValue(Expression expression) {
                if (expression instanceof J.Identifier) {
                    return isThis(expression) || ((J.Identifier) expression).getFieldType() != null;
                }
                if (expression instanceof J.FieldAccess) {
                    return isThis(expression) || ((J.FieldAccess) expression).getName().getFieldType() != null;
                }
                return !(expression instanceof J.ParameterizedType || expression instanceof J.Primitive ||
                        expression instanceof J.ArrayType);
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

    /// The erased parameter types a method is declared with. A call's own method type has the type arguments of that
    /// call filled in, so the declaration is looked up in the class.
    private static List<@Nullable String> declaredParameters(JavaType.Method called) {
        List<@Nullable String> calledTypes = erasedNames(called.getParameterTypes());
        List<@Nullable String> declaredTypes = calledTypes;
        int mostEqual = -1;
        for (JavaType.Method candidate : called.getDeclaringType().getMethods()) {
            List<JavaType> types = candidate.getParameterTypes();
            if (!candidate.getName().equals(called.getName()) || types.size() != calledTypes.size()) {
                continue;
            }
            List<@Nullable String> names = erasedNames(types);
            int equal = 0;
            boolean matches = true;
            for (int i = 0; i < types.size() && matches; i++) {
                if (Objects.equals(names.get(i), calledTypes.get(i))) {
                    equal++;
                } else {
                    matches = types.get(i) instanceof JavaType.GenericTypeVariable;
                }
            }
            if (matches && equal > mostEqual) {
                mostEqual = equal;
                declaredTypes = names;
            }
        }
        return declaredTypes;
    }

    private static List<@Nullable String> erasedNames(List<JavaType> types) {
        List<@Nullable String> names = new ArrayList<>(types.size());
        for (JavaType type : types) {
            names.add(erasedName(type));
        }
        return names;
    }

    /// `null` for a type a template parameter can not be declared with.
    private static @Nullable String erasedName(@Nullable JavaType type) {
        if (type instanceof JavaType.Primitive) {
            return type == JavaType.Primitive.String ? "java.lang.String" :
                    type == JavaType.Primitive.Null || type == JavaType.Primitive.None ? null :
                            ((JavaType.Primitive) type).getKeyword();
        }
        if (type instanceof JavaType.GenericTypeVariable) {
            List<JavaType> bounds = ((JavaType.GenericTypeVariable) type).getBounds();
            return bounds.isEmpty() ? "java.lang.Object" : erasedName(bounds.get(0));
        }
        if (type instanceof JavaType.Array) {
            String element = erasedName(((JavaType.Array) type).getElemType());
            return element == null ? null : element + "[]";
        }
        JavaType.FullyQualified fq = TypeUtils.asFullyQualified(type);
        return fq == null ? null : fq.getFullyQualifiedName().replace('$', '.');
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
