/*
 * Copyright 2022 the original author or authors.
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
package org.openrewrite.gradle.internal;

import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.gradle.GradleParser;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.gradle.attributes.RichVersion;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.trait.ExtraProperty;
import org.openrewrite.gradle.trait.GradleDependency;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.RandomizeIdVisitor;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.Comment;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifactVersion;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;
import static org.openrewrite.gradle.AddDependencyVisitor.DependencyModifier.ENFORCED_PLATFORM;
import static org.openrewrite.gradle.AddDependencyVisitor.DependencyModifier.PLATFORM;
import static org.openrewrite.gradle.GradleParser.requireParsed;

@RequiredArgsConstructor
public class AddDependencyVisitor extends JavaIsoVisitor<ExecutionContext> {
    private static final MethodMatcher DEPENDENCIES_DSL_MATCHER = new MethodMatcher("* dependencies(..)");
    private static final GradleParser GRADLE_PARSER = GradleParser.builder().build();
    private static final String TEMPLATE_CACHE_MESSAGE_KEY = "__org.openrewrite.gradle.internal.AddDependencyVisitor.cache__";
    public static final String KOTLIN_MAP_SEPARATOR = " = ";
    public static final String GROOVY_MAP_SEPARATOR = ": ";

    private final String configuration;
    private final String groupId;
    private final String artifactId;

    @Nullable
    private final String version;

    @Nullable
    private final String classifier;

    @Nullable
    private final String extension;

    @Nullable
    private final Predicate<Cursor> insertPredicate;

    private final org.openrewrite.gradle.AddDependencyVisitor.@Nullable DependencyModifier dependencyModifier;

    private final boolean isKotlinDsl;

    /**
     * An insert predicate for the build script itself and the {@code dependencies} block directly in it, but not for
     * blocks nested in another block or in a condition.
     */
    public static boolean isTopLevel(Cursor cursor) {
        for (Cursor c = cursor.getParentTreeCursor(); !c.isRoot(); c = c.getParentTreeCursor()) {
            Object value = c.getValue();
            if (value instanceof JavaSourceFile) {
                return true;
            }
            // The Kotlin DSL wraps the statements of a script in a block, and an annotated call in two more elements
            if (!(value instanceof J.Return) &&
                !(value instanceof K.ExpressionStatement) &&
                !(value instanceof K.AnnotatedExpression) &&
                !(value instanceof J.Block && c.getParentTreeCursor().getValue() instanceof JavaSourceFile)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
        J j = super.visit(tree, ctx);

        if (j instanceof JavaSourceFile) {
            JavaSourceFile cu = (JavaSourceFile) j;

            if (j == tree && insertPredicate != null && insertPredicate.test(new Cursor(getCursor(), j))) {
                if (cu instanceof G.CompilationUnit) {
                    G.CompilationUnit g = (G.CompilationUnit) cu;

                    if (!hasDependenciesBlock(g.getStatements())) {
                        Cursor parent = getCursor();
                        setCursor(new Cursor(parent, g));
                        J.MethodInvocation dependencies = dependenciesDeclaration(ctx)
                                .withPrefix(Space.format("\n\n"));
                        cu = g.withStatements(ListUtils.concat(g.getStatements(), dependencies));
                        setCursor(parent);
                    }
                }
            }

            if (cu != tree) {
                JavaSourceSet.markDirty(ctx, cu);
            }
            return cu;
        }
        return j;
    }

    @Override
    public J.Block visitBlock(J.Block block, ExecutionContext ctx) {
        J.Block b = super.visitBlock(block, ctx);
        if (b == block && insertPredicate != null && insertPredicate.test(getCursor())) {
            if (!hasDependenciesBlock(b.getStatements())) {
                Cursor parent = getCursor().dropParentUntil(value -> value instanceof J.MethodInvocation || value == Cursor.ROOT_VALUE);
                Space prefix = b.getStatements().isEmpty() ? Space.format("\n") : Space.format("\n\n");
                Statement dependencies = parent.isRoot() ?
                        dependenciesDeclaration(ctx).withPrefix(prefix) :
                        autoFormat(dependenciesDeclaration(ctx).withPrefix(prefix), ctx, getCursor());
                return b.withStatements(ListUtils.concat(b.getStatements(), dependencies));
            }
        }
        return b;
    }

    @Override
    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
        J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
        if (DEPENDENCIES_DSL_MATCHER.matches(m, true)) {
            if (insertPredicate != null && !insertPredicate.test(getCursor())) {
                return m;
            }

            Optional<GradleDependency> maybeDependency = new GradleDependency.Matcher()
                    .configuration(DependencyDeclarations.configuration(getCursor(), configuration))
                    .groupId(groupId)
                    .artifactId(artifactId)
                    .lower(getCursor())
                    .findFirst();
            if (maybeDependency.isPresent()) {
                return m;
            }

            return m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> {
                if (arg instanceof J.Lambda) {
                    J.Lambda lambda = (J.Lambda) arg;
                    J.Block body = (J.Block) lambda.getBody();
                    J.MethodInvocation addDependencyInvocation = dependencyDeclaration(body, ctx, new Cursor(new Cursor(getCursor(), lambda), body));
                    InsertDependencyComparator dependencyComparator = new InsertDependencyComparator(body.getStatements(), addDependencyInvocation);

                    List<Statement> statements = new ArrayList<>(body.getStatements());
                    int i = 0;
                    for (; i < body.getStatements().size(); i++) {
                        Statement currentStatement = body.getStatements().get(i);
                        if (dependencyComparator.compare(currentStatement, addDependencyInvocation) > 0) {
                            CommentSplit split = CommentSplit.of(currentStatement.getPrefix());
                            currentStatement = currentStatement.withPrefix(split.getRest());
                            statements.set(i, currentStatement);
                            if (dependencyComparator.getBeforeDependency() != null) {
                                J.MethodInvocation beforeDependency = (J.MethodInvocation) (dependencyComparator.getBeforeDependency() instanceof J.Return ?
                                        requireNonNull(((J.Return) dependencyComparator.getBeforeDependency()).getExpression()) :
                                        dependencyComparator.getBeforeDependency());
                                Space currentPrefix = currentStatement.getPrefix();
                                if (i == 0) {
                                    if (!addDependencyInvocation.getSimpleName().equals(beforeDependency.getSimpleName())) {
                                        statements.set(i, currentStatement.withPrefix(currentPrefix.withWhitespace("\n\n" + currentPrefix.getIndent())));
                                    }
                                } else {
                                    Space originalPrefix = addDependencyInvocation.getPrefix();
                                    addDependencyInvocation = addDependencyInvocation.withPrefix(Space.format(currentPrefix.getWhitespace()));

                                    if (addDependencyInvocation.getSimpleName().equals(beforeDependency.getSimpleName()) &&
                                            !currentPrefix.getWhitespace().equals(originalPrefix.getWhitespace())) {
                                        statements.set(i, currentStatement.withPrefix(currentPrefix.withWhitespace(originalPrefix.getWhitespace())));
                                    }
                                }
                            }

                            statements.add(i, split.prependSameLineTo(addDependencyInvocation));
                            break;
                        }
                    }
                    if (body.getStatements().size() == i) {
                        if (!body.getStatements().isEmpty()) {
                            Statement lastStatement;
                            if (statements.get(i - 1) instanceof J.Return) {
                                J.Return r = (J.Return) statements.remove(i - 1);
                                lastStatement = requireNonNull(r.getExpression()).withPrefix(r.getPrefix());
                                statements.add(lastStatement);
                            } else {
                                lastStatement = statements.get(i - 1);
                            }
                            if (lastStatement instanceof J.MethodInvocation && !((J.MethodInvocation) lastStatement).getSimpleName().equals(addDependencyInvocation.getSimpleName())) {
                                addDependencyInvocation = addDependencyInvocation.withPrefix(Space.format("\n\n" + addDependencyInvocation.getPrefix().getIndent()));
                            }
                        }
                        CommentSplit split = CommentSplit.of(body.getEnd());
                        body = body.withEnd(split.getRest());
                        statements.add(split.prependSameLineTo(addDependencyInvocation));
                    }
                    return lambda.withBody(body.withStatements(statements));
                }
                return arg;
            }));
        }
        return m;
    }

    /**
     * Update the dependency model, adding the specified dependency to the specified configuration and all configurations
     * which extend from it.
     *
     * @param buildScript   compilation unit owning the {@link GradleProject} marker
     * @param configuration the configuration to add the dependency to
     * @param gav           the group, artifact, and version of the dependency to add
     * @param classifier    the classifier of the dependency to add
     * @param ctx           context which will be used to resolve the configurations again
     * @return a copy of buildScript with the dependency added
     */
    public static JavaSourceFile addDependency(
            JavaSourceFile buildScript,
            @Nullable GradleDependencyConfiguration configuration,
            GroupArtifactVersion gav,
            @Nullable String classifier,
            ExecutionContext ctx) {
        return addDependency(buildScript, configuration, gav, classifier, null, ctx);
    }

    /**
     * The same as {@link #addDependency(JavaSourceFile, GradleDependencyConfiguration, GroupArtifactVersion, String, ExecutionContext)},
     * for a dependency declared as a platform or an enforced platform.
     */
    public static JavaSourceFile addDependency(
            JavaSourceFile buildScript,
            @Nullable GradleDependencyConfiguration configuration,
            GroupArtifactVersion gav,
            @Nullable String classifier,
            org.openrewrite.gradle.AddDependencyVisitor.@Nullable DependencyModifier modifier,
            ExecutionContext ctx) {
        if (gav.getGroupId() == null || gav.getArtifactId() == null || configuration == null) {
            return buildScript;
        }
        GradleProject gp = buildScript.getMarkers().findFirst(GradleProject.class)
                .orElseThrow(() -> new IllegalArgumentException("Could not find GradleProject"));
        // An earlier edit of the same build script may have replaced the configuration
        if (gp.getConfiguration(configuration.getName()) == null) {
            return buildScript;
        }
        GroupArtifactVersion declared = gav.getVersion() != null && gav.getVersion().startsWith("$") ?
                gav.withVersion(propertyValue(buildScript, gav.getVersion())) : gav;
        Map<String, String> attributes = attributes(modifier, declared);
        GradleProject updated = gp.mapConfiguration(configuration.getName(), gdc -> gdc.withRequested(ListUtils.concat(gdc.getRequested(),
                        Dependency.builder()
                                .gav(declared)
                                .classifier(classifier)
                                .type(modifier == null ? "jar" : "pom")
                                .scope(gdc.getName())
                                .exclusions(emptyList())
                                .attributes(attributes)
                                .build())), ctx);
        JavaSourceFile result = buildScript.withMarkers(buildScript.getMarkers().setByType(updated));
        JavaSourceSet.markDirty(ctx, result);
        return result;
    }

    /**
     * The value the build script gives a version written as a reference, such as {@code ${guavaVersion}}, or null when
     * the script doesn't set it, as when it comes from {@code gradle.properties}.
     */
    private static @Nullable String propertyValue(JavaSourceFile buildScript, String reference) {
        String name = reference.substring(1);
        if (name.startsWith("{") && name.endsWith("}")) {
            name = name.substring(1, name.length() - 1);
        }
        AtomicReference<@Nullable String> value = new AtomicReference<>();
        new ExtraProperty.Matcher().propertyName(ExtraProperty.Matcher.referenceName(name)).qualifiedNames(true)
                .<Integer>asVisitor((property, p) -> {
                    value.set(property.getValue());
                    return property.getTree();
                }).visit(buildScript, 0);
        return value.get();
    }

    /**
     * The attributes Gradle gives a dependency declared with {@code platform()} or {@code enforcedPlatform()}. An
     * enforced platform's version is strict.
     */
    private static Map<String, String> attributes(org.openrewrite.gradle.AddDependencyVisitor.@Nullable DependencyModifier modifier,
                                                  GroupArtifactVersion gav) {
        if (modifier == null) {
            return emptyMap();
        }
        Map<String, String> attributes = new HashMap<>();
        if (modifier == PLATFORM) {
            attributes.put(Category.key(), "platform");
        } else {
            attributes.put(Category.key(), "enforced-platform");
            if (gav.getVersion() != null) {
                attributes.put(RichVersion.STRICTLY, "true");
            }
        }
        return attributes;
    }

    enum DependencyStyle {
        Map, String
    }

    @SuppressWarnings("unchecked")
    private <J2 extends J> List<J2> cache(Cursor cursor, Object key, Supplier<List<? extends J>> ifAbsent) {
        List<J2> js = null;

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
        }

        return ListUtils.map(js, j -> (J2) new RandomizeIdVisitor<Integer>().visit(j, 0));
    }

    private boolean hasDependenciesBlock(List<Statement> statements) {
        for (Statement statement : statements) {
            if (statement instanceof J.MethodInvocation && DEPENDENCIES_DSL_MATCHER.matches((J.MethodInvocation) statement, true)) {
                return true;
            } else if (statement instanceof J.Return &&
                    ((J.Return) statement).getExpression() instanceof J.MethodInvocation &&
                    DEPENDENCIES_DSL_MATCHER.matches((J.MethodInvocation) ((J.Return) statement).getExpression(), true)) {
                return true;
            }
        }
        return false;
    }

    private J.MethodInvocation dependenciesDeclaration(ExecutionContext ctx) {
        String template = templateDependencies();
        return (J.MethodInvocation) cache(getCursor(), new ContextFreeCacheKey(template, isKotlinDsl, J.MethodInvocation.class), () -> {
            Boolean requirePrintEqualsInput = ctx.getMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT);
            try {
                J.MethodInvocation dependencies;
                ctx.putMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, false);
                if (isKotlinDsl) {
                    dependencies = (J.MethodInvocation) ((J.Block) parseTemplate(template, ctx)
                            .map(requireParsed(K.CompilationUnit.class))
                            .orElseThrow(() -> new IllegalArgumentException("Could not parse as Gradle"))
                            .getStatements().get(0)).getStatements().get(0);
                } else {
                    dependencies = (J.MethodInvocation) parseTemplate(template, ctx)
                            .map(requireParsed(G.CompilationUnit.class))
                            .orElseThrow(() -> new IllegalArgumentException("Could not parse as Gradle"))
                            .getStatements().get(0);
                }
                return singletonList(dependencies);
            } finally {
                ctx.putMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, requirePrintEqualsInput);
            }
        }).get(0);
    }

    private J.MethodInvocation dependencyDeclaration(J.Block body, ExecutionContext ctx, Cursor cursor) {
        String template = templateDependency(body);
        return (J.MethodInvocation) autoFormat(cache(cursor, new ContextFreeCacheKey(template, isKotlinDsl, J.MethodInvocation.class), () -> {
            Boolean requirePrintEqualsInput = ctx.getMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT);
            try {
                J.MethodInvocation dependency;
                ctx.putMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, false);
                if (isKotlinDsl) {
                    dependency = (J.MethodInvocation) ((J.Block) parseTemplate(template, ctx)
                            .map(requireParsed(K.CompilationUnit.class))
                            .orElseThrow(() -> new IllegalArgumentException("Could not parse as Gradle"))
                            .getStatements().get(0)).getStatements().get(0);
                } else {
                    dependency = (J.MethodInvocation) parseTemplate(template, ctx)
                            .map(requireParsed(G.CompilationUnit.class))
                            .orElseThrow(() -> new IllegalArgumentException("Could not parse as Gradle"))
                            .getStatements().get(0);
                }
                return singletonList(dependency.withPrefix(Space.format("\n")));
            } finally {
                ctx.putMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, requirePrintEqualsInput);
            }
        }).get(0), ctx, cursor);
    }

    private Optional<SourceFile> parseTemplate(String template, ExecutionContext ctx) {
        // Source files may be visited on several threads at once, and the shared parser's type cache isn't thread-safe
        synchronized (GRADLE_PARSER) {
            if (isKotlinDsl) {
                GradleParser.Input input = new GradleParser.Input(Paths.get("build.gradle.kts"),
                        () -> new ByteArrayInputStream(template.getBytes(StandardCharsets.UTF_8)));
                return GRADLE_PARSER.parseInputs(singletonList(input), null, ctx).findFirst();
            }
            return GRADLE_PARSER.parse(ctx, template).findFirst();
        }
    }

    private String templateDependencies() {
        return "dependencies {\n    " + templateDependency(null) + "\n}";
    }

    private String templateDependency(J.@Nullable Block body) {
        DependencyStyle style = autodetectDependencyStyle(body);
        if (isKotlinDsl) {
            return escapeIfNecessary(configuration) + "(" + templatePlatform(templateDependencyNotation(KOTLIN_MAP_SEPARATOR, style)) + ")";
        } else {
            return escapeIfNecessary(configuration) + " " + templatePlatform(withQuotesOf(body, templateDependencyNotation(GROOVY_MAP_SEPARATOR, style)));
        }
    }

    private String templatePlatform(String dependencyNotation) {
        if (dependencyModifier == PLATFORM) {
            return "platform(" + dependencyNotation + ")";
        } else if (dependencyModifier == ENFORCED_PLATFORM) {
            return "enforcedPlatform(" + dependencyNotation + ")";
        }
        return dependencyNotation;
    }

    private String templateDependencyNotation(String mapSeparator, DependencyStyle style) {
        if (style == DependencyStyle.String) {
            return "\"" + groupId + ":" + artifactId + (version == null ? "" : ":" + version) + (version == null || classifier == null ? "" : ":" + classifier) + (extension == null ? "" : "@" + extension) + "\"";
        } else {
            return "group" + mapSeparator + "\"" + groupId + "\", name" + mapSeparator + "\"" + artifactId + "\"" + (version == null ? "" : ", version" + mapSeparator + "\"" + version + "\"") + (classifier == null ? "" : ", classifier" + mapSeparator + "\"" + classifier + "\"") + (extension == null ? "" : ", ext" + mapSeparator + "\"" + extension + "\"");
        }
    }

    /**
     * The Groovy notation in the quotes most strings of the code have. A reference to a version variable needs double quotes.
     */
    public static String withQuotesOf(@Nullable J code, String dependencyNotation) {
        if (code == null || dependencyNotation.contains("$")) {
            return dependencyNotation;
        }
        AtomicInteger singleOverDouble = new AtomicInteger();
        new JavaIsoVisitor<AtomicInteger>() {
            @Override
            public J.Literal visitLiteral(J.Literal literal, AtomicInteger count) {
                String source = literal.getValueSource();
                if (source != null && source.startsWith("'")) {
                    count.incrementAndGet();
                } else if (source != null && source.startsWith("\"")) {
                    count.decrementAndGet();
                }
                return literal;
            }
        }.visit(code, singleOverDouble);
        return singleOverDouble.get() > 0 ? dependencyNotation.replace('"', '\'') : dependencyNotation;
    }

    private String escapeIfNecessary(String configurationName) {
        // default is a gradle configuration created by the base plugin and a groovy keyword if
        // it is used it needs to be escaped
        return "default".equals(configurationName) ? "'" + configurationName + "'" : configurationName;
    }

    private DependencyStyle autodetectDependencyStyle(J.@Nullable Block block) {
        if (block == null) {
            return DependencyStyle.String;
        }

        List<Statement> statements = block.getStatements();
        int string = 0;
        int map = 0;
        for (Statement statement : statements) {
            if (statement instanceof J.Return && ((J.Return) statement).getExpression() instanceof J.MethodInvocation) {
                J.MethodInvocation invocation = (J.MethodInvocation) ((J.Return) statement).getExpression();
                if (invocation.getArguments().get(0) instanceof J.Literal || invocation.getArguments().get(0) instanceof G.GString) {
                    string++;
                } else if (invocation.getArguments().get(0) instanceof G.MapEntry) {
                    map++;
                } else if (invocation.getArguments().get(0) instanceof J.Assignment) {
                    map++;
                }
            } else if (statement instanceof J.MethodInvocation) {
                J.MethodInvocation invocation = (J.MethodInvocation) statement;
                if (invocation.getArguments().get(0) instanceof J.Literal || invocation.getArguments().get(0) instanceof G.GString) {
                    string++;
                } else if (invocation.getArguments().get(0) instanceof G.MapEntry) {
                    map++;
                } else if (invocation.getArguments().get(0) instanceof J.Assignment) {
                    map++;
                }
            }
        }

        return string >= map ? DependencyStyle.String : DependencyStyle.Map;
    }

    @Value
    private static class ContextFreeCacheKey {
        String template;
        boolean isKotlinDsl;
        Class<? extends J> expected;
    }

    /// A whitespace split into the comments that trail the preceding token on its line, and the rest.
    @Value
    public static class CommentSplit {
        Space sameLine;
        Space rest;

        public static CommentSplit of(Space space) {
            List<Comment> comments = space.getComments();
            if (comments.isEmpty() || space.getWhitespace().contains("\n")) {
                return new CommentSplit(Space.EMPTY, space);
            }
            int last = 0;
            while (last < comments.size() - 1 && !comments.get(last).getSuffix().contains("\n")) {
                last++;
            }
            String suffix = comments.get(last).getSuffix();
            int lineBreak = suffix.indexOf('\n');
            if (lineBreak < 0) {
                lineBreak = 0;
            } else if (lineBreak > 0 && suffix.charAt(lineBreak - 1) == '\r') {
                lineBreak--;
            }
            String sameLineSuffix = suffix.substring(0, lineBreak);
            return new CommentSplit(
                    Space.build(space.getWhitespace(), ListUtils.mapLast(comments.subList(0, last + 1),
                            comment -> comment.withSuffix(sameLineSuffix))),
                    Space.build(suffix.substring(lineBreak), comments.subList(last + 1, comments.size())));
        }

        public <J2 extends J> J2 prependSameLineTo(J2 tree) {
            if (sameLine.getComments().isEmpty()) {
                return tree;
            }
            Space prefix = tree.getPrefix();
            return tree.withPrefix(Space.build(sameLine.getWhitespace(), ListUtils.concatAll(
                    ListUtils.mapLast(sameLine.getComments(),
                            comment -> comment.withSuffix(comment.getSuffix() + prefix.getWhitespace())),
                    prefix.getComments())));
        }
    }
}
