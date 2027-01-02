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

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import lombok.Getter;
import lombok.Value;
import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.PropertyPlaceholderHelper;
import org.openrewrite.SourceFile;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.RandomizeIdVisitor;
import org.openrewrite.java.internal.JavaTypeFactory;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.*;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;

public class JavaTemplateParser {
    private static final PropertyPlaceholderHelper placeholderHelper = new PropertyPlaceholderHelper("#{", "}", null);

    // rewrite-test's CheckingScheduler hands a test's cache to every root cursor under this key
    private static final String TEMPLATE_CACHE_MESSAGE_KEY = "__org.openrewrite.java.internal.template.JavaTemplateParser.cache__";

    private static final String PACKAGE_STUB = "package #{}; class $Template {}";
    private static final String PARAMETER_STUB = "abstract class $Template { abstract void $template(#{}); }";
    private static final String LAMBDA_PARAMETER_STUB = "class $Template { { Object o = (#{}) -> {}; } }";
    private static final String EXTENDS_STUB = "class $Template extends #{} {}";
    private static final String IMPLEMENTS_STUB = "class $Template implements #{} {}";
    private static final String THROWS_STUB = "abstract class $Template { abstract void $template() throws #{}; }";
    private static final String TYPE_PARAMS_STUB = "class $Template<#{}> {}";

    @Language("java")
    private static final String SUBSTITUTED_ANNOTATION = "@java.lang.annotation.Documented public @interface SubAnnotation { int value(); }";

    private final Parser.Builder parser;
    private final Consumer<String> onAfterVariableSubstitution;
    private final Consumer<String> onBeforeParseTemplate;
    @Getter
    private final Set<String> imports;
    private final boolean contextSensitive;
    private final BlockStatementTemplateGenerator statementTemplateGenerator;
    private final AnnotationTemplateGenerator annotationTemplateGenerator;

    public JavaTemplateParser(boolean contextSensitive, Parser.Builder parser, Consumer<String> onAfterVariableSubstitution,
                              Consumer<String> onBeforeParseTemplate, Set<String> imports, @Nullable String bindType) {
        this(
                parser,
                onAfterVariableSubstitution,
                onBeforeParseTemplate,
                imports,
                contextSensitive,
                new BlockStatementTemplateGenerator(imports, contextSensitive, bindType),
                new AnnotationTemplateGenerator(imports)
        );
    }

    protected JavaTemplateParser(Parser.Builder parser, Consumer<String> onAfterVariableSubstitution, Consumer<String> onBeforeParseTemplate, Set<String> imports, boolean contextSensitive, BlockStatementTemplateGenerator statementTemplateGenerator, AnnotationTemplateGenerator annotationTemplateGenerator) {
        this.parser = parser;
        this.onAfterVariableSubstitution = onAfterVariableSubstitution;
        this.onBeforeParseTemplate = onBeforeParseTemplate;
        this.imports = imports;
        this.contextSensitive = contextSensitive;
        this.statementTemplateGenerator = statementTemplateGenerator;
        this.annotationTemplateGenerator = annotationTemplateGenerator;
    }

    public @Nullable String getBindType() {
        return statementTemplateGenerator.getBindType();
    }

    public boolean isContextSensitive() {
        return contextSensitive;
    }

    /**
     * A source file with a single class whose first member is a method declaring the parameters at `#{}`.
     */
    protected String parameterStub() {
        return PARAMETER_STUB;
    }

    /**
     * A source file with a single class declaring the type parameters at `#{}`.
     */
    protected String typeParametersStub() {
        return TYPE_PARAMS_STUB;
    }

    public List<Statement> parseParameters(Cursor cursor, String template) {
        String stub = addImports(cursor, substitute(parameterStub(), template));
        onBeforeParseTemplate.accept(stub);
        return cache(cursor, stub, () -> {
            JavaSourceFile cu = compileTemplate(cursor, stub);
            J.MethodDeclaration m = (J.MethodDeclaration) cu.getClasses().get(0).getBody().getStatements().get(0);
            UndeclaredTemplateReferences.check(cu, m.getParameters(), imports);
            return m.getParameters();
        });
    }

    public J.Lambda.Parameters parseLambdaParameters(Cursor cursor, String template) {
        @Language("java") String stub = addImports(substitute(LAMBDA_PARAMETER_STUB, template));
        onBeforeParseTemplate.accept(stub);

        return (J.Lambda.Parameters) cache(cursor, stub, () -> {
            JavaSourceFile cu = compileTemplate(cursor, stub);
            J.Block b = (J.Block) cu.getClasses().get(0).getBody().getStatements().get(0);
            J.VariableDeclarations v = (J.VariableDeclarations) b.getStatements().get(0);
            J.Lambda l = (J.Lambda) v.getVariables().get(0).getInitializer();
            assert l != null;
            return singletonList(l.getParameters());
        }).get(0);
    }

    public J parseExpression(Cursor cursor, String template, Collection<JavaType.GenericTypeVariable> typeVariables, Space.Location location) {
        List<J> result = cacheIfContextFree(cursor, new ContextFreeCacheKey(template, typeVariables.stream().map(TypeUtils::toGenericTypeString).sorted().collect(toList()), Expression.class, imports),
                tmpl -> statementTemplateGenerator.template(cursor, tmpl, typeVariables, location, JavaCoordinates.Mode.REPLACEMENT),
                stub -> {
                    onBeforeParseTemplate.accept(stub);
                    JavaSourceFile cu = compileTemplate(cursor, stub);
                    List<Expression> templated = statementTemplateGenerator.listTemplatedTrees(cu, Expression.class);
                    UndeclaredTemplateReferences.check(cu, templated, imports);
                    return templated;
                });
        if (result.isEmpty()) {
            throw new IllegalArgumentException(
                    "Failed to parse expression template. The generated stub may contain types that cannot be expressed " +
                    "as valid Java source code. Use JavaTemplate.Builder#doBeforeParseTemplate() to inspect the generated code. Template:\n" + template);
        }
        return result.get(0);
    }

    public TypeTree parseExtends(Cursor cursor, String template) {
        @Language("java") String stub = addImports(substitute(EXTENDS_STUB, template));
        onBeforeParseTemplate.accept(stub);

        return (TypeTree) cache(cursor, stub, () -> {
            JavaSourceFile cu = compileTemplate(cursor, stub);
            TypeTree anExtends = cu.getClasses().get(0).getExtends();
            assert anExtends != null;
            return singletonList(anExtends);
        }).get(0);
    }

    public List<TypeTree> parseImplements(Cursor cursor, String template) {
        @Language("java") String stub = addImports(substitute(IMPLEMENTS_STUB, template));
        onBeforeParseTemplate.accept(stub);
        return cache(cursor, stub, () -> {
            JavaSourceFile cu = compileTemplate(cursor, stub);
            List<TypeTree> anImplements = cu.getClasses().get(0).getImplements();
            assert anImplements != null;
            return anImplements;
        });
    }

    public List<NameTree> parseThrows(Cursor cursor, String template) {
        @Language("java") String stub = addImports(substitute(THROWS_STUB, template));
        onBeforeParseTemplate.accept(stub);
        return cache(cursor, stub, () -> {
            JavaSourceFile cu = compileTemplate(cursor, stub);
            J.MethodDeclaration m = (J.MethodDeclaration) cu.getClasses().get(0).getBody().getStatements().get(0);
            List<NameTree> aThrows = m.getThrows();
            assert aThrows != null;
            return aThrows;
        });
    }

    public List<J.TypeParameter> parseTypeParameters(Cursor cursor, String template) {
        String stub = addImports(substitute(typeParametersStub(), template));
        onBeforeParseTemplate.accept(stub);
        return cache(cursor, stub, () -> {
            JavaSourceFile cu = compileTemplate(cursor, stub);
            List<J.TypeParameter> tps = cu.getClasses().get(0).getTypeParameters();
            assert tps != null;
            return tps;
        });
    }

    public <J2 extends J> List<J2> parseBlockStatements(Cursor cursor, Class<J2> expected,
                                                        String template,
                                                        Collection<JavaType.GenericTypeVariable> typeVariables,
                                                        Space.Location location,
                                                        JavaCoordinates.Mode mode) {
        List<J2> templated = cacheIfContextFree(cursor,
                new ContextFreeCacheKey(template, typeVariables.stream().map(TypeUtils::toGenericTypeString).sorted().collect(toList()), expected, imports),
                tmpl -> statementTemplateGenerator.template(cursor, tmpl, typeVariables, location, mode),
                stub -> {
                    onBeforeParseTemplate.accept(stub);
                    JavaSourceFile cu = compileTemplate(cursor, stub);
                    List<J2> trees = statementTemplateGenerator.listTemplatedTrees(cu, expected);
                    UndeclaredTemplateReferences.check(cu, trees, imports);
                    return trees;
                });
        return contextSensitive ? templated : ownedByEnclosingClass(cursor, templated);
    }

    /**
     * A context-free stub declares the template's methods in a class {@code Template} of its own, but once they land
     * in a class, that class declares them.
     */
    private static <J2 extends J> List<J2> ownedByEnclosingClass(Cursor cursor, List<J2> templated) {
        Iterator<Object> classes = cursor.getPath(v -> v instanceof J.ClassDeclaration ||
                                                       v instanceof J.NewClass && ((J.NewClass) v).getBody() != null);
        Object enclosing = classes.hasNext() ? classes.next() : null;
        // an anonymous class has no declaration whose type to take
        JavaType.FullyQualified owner = enclosing instanceof J.ClassDeclaration ?
                ((J.ClassDeclaration) enclosing).getType() : null;
        if (owner == null) {
            return templated;
        }
        JavaVisitor<Integer> reowner = new JavaVisitor<Integer>() {
            @Override
            public @Nullable JavaType visitType(@Nullable JavaType javaType, Integer p) {
                if (javaType instanceof JavaType.Method &&
                    "Template".equals(((JavaType.Method) javaType).getDeclaringType().getFullyQualifiedName())) {
                    return ((JavaType.Method) javaType).withDeclaringType(owner);
                }
                return javaType;
            }
        };
        //noinspection unchecked
        return ListUtils.map(templated, j -> (J2) reowner.visitNonNull(j, 0));
    }

    public J.MethodInvocation parseMethod(Cursor cursor, String template, Collection<JavaType.GenericTypeVariable> typeVariables, Space.Location location) {
        J.MethodInvocation method = cursor.getValue();
        String methodWithReplacedNameAndArgs;
        if (method.getSelect() == null) {
            methodWithReplacedNameAndArgs = template;
        } else {
            methodWithReplacedNameAndArgs = method.getSelect().print(cursor) + "." + template;
        }
        // TODO: The stub string includes the scoped elements of each original AST, and therefore is not a good
        //       cache key. There are virtual no cases where a stub key will result in re-use. If we can come up with
        //       a safe, reusable key, we can consider using the cache for block statements.
        @Language("java") String stub = statementTemplateGenerator.template(cursor, methodWithReplacedNameAndArgs, typeVariables, location, JavaCoordinates.Mode.REPLACEMENT);
        onBeforeParseTemplate.accept(stub);
        JavaSourceFile cu = compileTemplate(cursor, stub);
        J.MethodInvocation templated = (J.MethodInvocation) statementTemplateGenerator
                .listTemplatedTrees(cu, Statement.class).get(0);
        // the select comes from the code the template is applied to
        List<J> fromTemplate = new ArrayList<>(templated.getArguments());
        if (templated.getTypeParameters() != null) {
            fromTemplate.addAll(templated.getTypeParameters());
        }
        UndeclaredTemplateReferences.check(cu, fromTemplate, imports);
        return templated;
    }

    public J.MethodInvocation parseMethodArguments(Cursor cursor, String template, Collection<JavaType.GenericTypeVariable> typeVariables, Space.Location location) {
        J.MethodInvocation method = cursor.getValue();
        String methodWithReplacementArgs = method.withArguments(emptyList()).printTrimmed(cursor.getParentOrThrow())
                .replaceAll("\\)$", template + (isStatement(cursor) ? ");" : ")"));
        // TODO: The stub string includes the scoped elements of each original AST, and therefore is not a good
        //       cache key. There are virtual no cases where a stub key will result in re-use. If we can come up with
        //       a safe, reusable key, we can consider using the cache for block statements.
        @Language("java") String stub = statementTemplateGenerator.template(cursor, methodWithReplacementArgs, typeVariables, location, JavaCoordinates.Mode.REPLACEMENT);
        onBeforeParseTemplate.accept(stub);
        JavaSourceFile cu = compileTemplate(cursor, stub);
        J.MethodInvocation templated = (J.MethodInvocation) statementTemplateGenerator
                .listTemplatedTrees(cu, Statement.class).get(0);
        // only the arguments come from the template
        UndeclaredTemplateReferences.check(cu, templated.getArguments(), imports);
        return templated;
    }

    private boolean isStatement(Cursor cursor) {
        if (!(cursor.getValue() instanceof Statement)) {
            return false;
        } else if (cursor.getValue() instanceof Expression) {
            J parent = cursor.getParentTreeCursor().getValue();
            return parent instanceof J.Block ||
                   parent instanceof J.If && ((J.If) parent).getThenPart() == cursor.getValue() ||
                   parent instanceof J.If.Else && ((J.If.Else) parent).getBody() == cursor.getValue() ||
                   parent instanceof Loop && ((Loop) parent).getBody() == cursor.getValue();
        }
        return false;
    }

    public List<J.Annotation> parseAnnotations(Cursor cursor, String template) {
        String cacheKey = addImports(annotationTemplateGenerator.cacheKey(cursor, template));
        return cache(cursor, cacheKey, () -> {
            @Language("java") String stub = annotationTemplateGenerator.template(cursor, template);
            onBeforeParseTemplate.accept(stub);
            JavaSourceFile cu = compileTemplate(cursor, stub);
            List<J.Annotation> templated = annotationTemplateGenerator.listAnnotations(cu);
            UndeclaredTemplateReferences.check(cu, templated, imports);
            return templated;
        });
    }

    public Expression parsePackage(Cursor cursor, String template) {
        @Language("java") String stub = substitute(PACKAGE_STUB, template);
        onBeforeParseTemplate.accept(stub);

        return (Expression) cache(cursor, stub, () -> {
            JavaSourceFile cu = compileTemplate(cursor, stub);
            @SuppressWarnings("ConstantConditions") Expression expression = cu.getPackageDeclaration()
                    .getExpression();
            return singletonList(expression);
        }).get(0);
    }

    private String substitute(String stub, String template) {
        String beforeParse = placeholderHelper.replacePlaceholders(stub, k -> template);
        onAfterVariableSubstitution.accept(beforeParse);
        return beforeParse;
    }

    private String addImports(String stub) {
        if (!imports.isEmpty()) {
            StringBuilder withImports = new StringBuilder();
            for (String anImport : imports) {
                withImports.append(anImport);
            }
            withImports.append(stub);
            return withImports.toString();
        }
        return stub;
    }

    /**
     * Context-sensitive templates see the enclosing source file's imports in addition to the template's own,
     * so type references relying on those imports resolve when the stub is compiled.
     */
    private String addImports(Cursor cursor, String stub) {
        if (contextSensitive) {
            JavaSourceFile sourceFile = cursor.firstEnclosing(JavaSourceFile.class);
            if (sourceFile != null && !sourceFile.getImports().isEmpty()) {
                StringBuilder withImports = new StringBuilder();
                for (J.Import anImport : sourceFile.getImports()) {
                    withImports.append(anImport.withPrefix(Space.EMPTY).printTrimmed(cursor)).append(";\n");
                }
                return withImports.append(addImports(stub)).toString();
            }
        }
        return addImports(stub);
    }

    private JavaSourceFile compileTemplate(Cursor cursor, @Language("java") String stub) {
        ExecutionContext ctx = new InMemoryExecutionContext();
        ctx.putMessage(JavaParser.SKIP_SOURCE_SET_TYPE_GENERATION, true);
        ctx.putMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, false);
        JavaTypeFactory typeFactory = enclosingTypeFactory(cursor);
        if (parser instanceof JavaParser.Builder && typeFactory != null) {
            ((JavaParser.Builder<?, ?>) parser).typeFactory(typeFactory);
        }
        Parser jp = parser.build();
        return getJavaSourceFile(stub, jp, ctx)
                // In some specific and rare cases, the parser fails to parse what is a valid program. This has been
                // investigated for several days to no avail, so the workaround is to retry parsing, which is known to
                // address the issue.
                // Context:
                // - https://github.com/openrewrite/rewrite-spring/pull/757
                // - also a thread in private Moderne slack mentioning this PR
                // - https://github.com/openrewrite/rewrite/pull/5801 which is a unit test that reproduces the issue
                // TLDR: I suspect either a bug in Java Compiler, or some fault in how we call its internals.
                .orElseGet(() -> getJavaSourceFile(stub, jp, ctx)
                        .orElseThrow(() -> new IllegalArgumentException("Could not parse as Java:\n" + stub)));
    }

    /**
     * Resolve the {@link JavaTypeFactory} that should back snippet parsing for templates
     * applied inside this cursor's enclosing source file. The factory is carried on the
     * file's {@link JavaSourceSet} marker when the source file's parser had one attached;
     * returns {@code null} otherwise and callers fall back to a fresh factory.
     */
    private static @Nullable JavaTypeFactory enclosingTypeFactory(Cursor cursor) {
        return cursor.firstEnclosingOrThrow(SourceFile.class)
                .getMarkers().findFirst(JavaSourceSet.class)
                .map(JavaSourceSet::getTypeFactory)
                .orElse(null);
    }

    private static Optional<JavaSourceFile> getJavaSourceFile(@Language("java") String stub, Parser jp, ExecutionContext ctx) {
        return (stub.contains("@SubAnnotation") ?
                jp.reset().parse(ctx, stub, SUBSTITUTED_ANNOTATION) :
                jp.reset().parse(ctx, stub))
                .findFirst()
                .filter(JavaSourceFile.class::isInstance) // Filters out ParseErrors
                .map(JavaSourceFile.class::cast);
    }

    /**
     * Return the result of parsing the stub.
     * Cache the LST elements parsed from stub only if the stub is context free.
     * <p>
     * For a stub to be context free nothing about its meaning can be changed by the context in which it is parsed.
     * For example, the statement `int i = 0;` is context free because it will always be parsed as a variable
     * The statement `i++;` cannot be context free because it cannot be parsed without a preceding declaration of i.
     * The statement `class A{}` is typically not context free because it
     *
     * @param cursor     indicates whether the stub is context free or not
     * @param treeMapper supplies the LST elements produced from the stub
     * @return result of parsing the stub into LST elements
     */
    private <J2 extends J> List<J2> cacheIfContextFree(Cursor cursor, ContextFreeCacheKey key,
                                                       UnaryOperator<String> stubMapper,
                                                       Function<String, List<? extends J>> treeMapper) {
        if (cursor.getParent() == null) {
            throw new IllegalArgumentException("Expecting `cursor` to have a parent element");
        }
        if (!contextSensitive) {
            return cache(cursor, key, () -> treeMapper.apply(stubMapper.apply(key.getTemplate())));
        }
        //noinspection unchecked
        return (List<J2>) treeMapper.apply(stubMapper.apply(key.getTemplate()));
    }

    @SuppressWarnings("unchecked")
    private <J2 extends J> List<J2> cache(Cursor cursor, Object key, Supplier<List<? extends J>> ifAbsent) {
        List<J2> js = null;

        Timer.Sample sample = Timer.start();
        Cursor root = cursor.getRoot();
        Map<Object, List<J2>> cache = root.getMessage(TEMPLATE_CACHE_MESSAGE_KEY);
        if (cache == null) {
            cache = new HashMap<>();
            root.putMessage(TEMPLATE_CACHE_MESSAGE_KEY, cache);
        } else {
            js = cache.get(key);
        }

        if (js == null) {
            js = (List<J2>) ifAbsent.get();
            cache.put(key, js);
            sample.stop(Timer.builder("rewrite.template.cache").tag("result", "miss")
                    .register(Metrics.globalRegistry));
        } else {
            sample.stop(Timer.builder("rewrite.template.cache").tag("result", "hit")
                    .register(Metrics.globalRegistry));
        }

        return ListUtils.map(js, j -> (J2) new RandomizeIdVisitor<Integer>().visit(j, 0));
    }

    @Value
    private static class ContextFreeCacheKey {
        String template;
        List<String> typeVariables;
        Class<? extends J> expected;
        Set<String> imports;
    }
}
