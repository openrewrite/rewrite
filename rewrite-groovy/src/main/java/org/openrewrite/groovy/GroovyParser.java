/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.groovy;

import groovy.lang.GroovyClassLoader;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.ModuleNode;
import org.codehaus.groovy.ast.tools.GenericsUtils;
import org.codehaus.groovy.control.*;
import org.codehaus.groovy.control.io.InputStreamReaderSource;
import org.codehaus.groovy.control.messages.WarningMessage;
import org.codehaus.groovy.transform.stc.StaticTypeCheckingVisitor;
import org.codehaus.groovy.transform.stc.TypeCheckingExtension;
import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.groovy.internal.NegativeCachingGroovyClassLoader;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.internal.DefaultJavaTypeFactory;
import org.openrewrite.java.internal.HashMapJavaTypeCache;
import org.openrewrite.java.internal.JavaTypeCache;
import org.openrewrite.java.internal.JavaTypeFactory;
import org.openrewrite.marker.Markers;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.tree.ParseError;
import org.openrewrite.tree.ParsingExecutionContextView;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;

@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public class GroovyParser implements Parser {
    @Nullable
    private final Collection<Path> classpath;

    private final boolean logCompilationWarningsAndErrors;
    private final boolean typeAttribution;
    private final JavaTypeCache typeCache;
    private final JavaTypeFactory typeFactory;
    private final List<Consumer<CompilerConfiguration>> compilerCustomizers;
    private final List<Function<StaticTypeCheckingVisitor, TypeCheckingExtension>> typeCheckingExtensions;

    @Override
    public Stream<SourceFile> parse(@Language("groovy") String... sources) {
        Pattern packagePattern = Pattern.compile("\\bpackage\\s+([.\\w]+)");
        Pattern classPattern = Pattern.compile("(class|interface|enum)\\s*(<[^>]*>)?\\s+(\\w+)");

        Function<String, @Nullable String> simpleName = sourceStr -> {
            Matcher classMatcher = classPattern.matcher(sourceStr);
            return classMatcher.find() ? classMatcher.group(3) : null;
        };

        return parseInputs(
                Arrays.stream(sources)
                        .map(sourceFile -> {
                            Matcher packageMatcher = packagePattern.matcher(sourceFile);
                            String pkg = packageMatcher.find() ? packageMatcher.group(1).replace('.', '/') + "/" : "";

                            String className = Optional.ofNullable(simpleName.apply(sourceFile))
                                                       .orElse(Long.toString(System.nanoTime())) + ".java";

                            Path path = Paths.get(pkg + className);
                            return Input.fromString(path, sourceFile);
                        })
                        .collect(toList()),
                null,
                new InMemoryExecutionContext()
        );
    }

    @Override
    public Stream<SourceFile> parseInputs(Iterable<Input> sources, @Nullable Path relativeTo, ExecutionContext ctx) {
        CompilerConfiguration configuration = new CompilerConfiguration();
        configuration.setTolerance(Integer.MAX_VALUE);
        configuration.setWarningLevel(WarningMessage.NONE);
        configuration.setClasspathList(!typeAttribution || classpath == null ? emptyList() : classpath.stream()
                .flatMap(cp -> {
                    try {
                        return Stream.of(cp.toFile().toString());
                    } catch (UnsupportedOperationException e) {
                        // can happen e.g. in the case of jdk.internal.jrtfs.JrtPath
                        return Stream.empty();
                    }
                })
                .collect(toList()));
        for (Consumer<CompilerConfiguration> compilerCustomizer : compilerCustomizers) {
            compilerCustomizer.accept(configuration);
        }

        // Build both loaders once and reuse them across every source in this batch:
        //  - transformLoader is classpath-free; it only discovers (and lets us disable) global AST
        //    transformations. Carrying the compile classpath here would make CompilationUnit rescan it for
        //    transforms once per source file — pure overhead, since the parser never runs them.
        //  - classLoader carries the compile classpath and is what Groovy resolves types against. A fresh loader
        //    per file would re-resolve the same classpath types from scratch every time; sharing one warms the
        //    JVM's per-loader class table once. Safe because parsing stops at CANONICALIZATION and never defines
        //    classes into the loader. NegativeCachingGroovyClassLoader additionally skips re-scanning the
        //    classpath for the many never-resolving lookups Groovy's resolver makes.
        // Both outlive the lazily-consumed stream, so they are closed in its onClose handler (GC otherwise).
        GroovyClassLoader transformLoader = new GroovyClassLoader(getClass().getClassLoader());
        disableGlobalAstTransformations(configuration, transformLoader);
        GroovyClassLoader classLoader = new NegativeCachingGroovyClassLoader(getClass().getClassLoader(), configuration);

        ParsingExecutionContextView pctx = ParsingExecutionContextView.view(ctx);
        return StreamSupport.stream(sources.spliterator(), false)
                .map(input -> {
                    ParseWarningCollector errorCollector = new ParseWarningCollector(configuration, this);
                    try {
                        SourceUnit unit = new SourceUnit(
                                "doesntmatter",
                                new InputStreamReaderSource(input.getSource(ctx), configuration),
                                configuration,
                                classLoader,
                                errorCollector
                        );

                        pctx.getParsingListener().startedParsing(input);
                        CompilationUnit compUnit = new LessAstTransformationsCompilationUnit(configuration, null, classLoader, transformLoader);
                        compUnit.addSource(unit);
                        compUnit.compile(Phases.CONVERSION);
                        // An error collected by CONVERSION is a syntax error. Groovy 4's parser throws on it, but
                        // Groovy 2.5's leaves a truncated AST. Errors from later phases, such as an unresolved
                        // class, stay ParseWarnings.
                        if (errorCollector.hasErrors()) {
                            throw new MultipleCompilationErrorsException(errorCollector);
                        }
                        if (typeAttribution) {
                            compUnit.compile(Phases.CANONICALIZATION);
                        }
                        ModuleNode ast = unit.getAST();

                        if (typeAttribution) {
                            for (ClassNode aClass : ast.getClasses()) {
                                try {
                                    StaticTypeCheckingVisitor staticTypeCheckingVisitor = new StaticTypeCheckingVisitor(unit, aClass);
                                    staticTypeCheckingVisitor.setCompilationUnit(compUnit);
                                    staticTypeCheckingVisitor.addTypeCheckingExtension(new StaticImportTypeCheckingExtension(staticTypeCheckingVisitor));
                                    for (Function<StaticTypeCheckingVisitor, TypeCheckingExtension> extension : typeCheckingExtensions) {
                                        staticTypeCheckingVisitor.addTypeCheckingExtension(extension.apply(staticTypeCheckingVisitor));
                                    }
                                    staticTypeCheckingVisitor.visitClass(aClass);
                                } catch (NoClassDefFoundError | NullPointerException ignored) {
                                    // Static type checking is best-effort; skip enrichment when Groovy fails internally
                                    // (e.g., NPE in inferDiamondType when diamond is used with an unresolved imported class).
                                }
                            }
                        }

                        CompiledGroovySource compiled = new CompiledGroovySource(input, unit, ast);
                        List<ParseWarning> warnings = errorCollector.getWarningMarkers();
                        GroovyParserVisitor mappingVisitor = new GroovyParserVisitor(
                                compiled.getInput().getRelativePath(relativeTo),
                                compiled.getInput().getFileAttributes(),
                                compiled.getInput().getSource(ctx),
                                typeCache,
                                typeFactory,
                                ctx,
                                compiled.getInput().getPath()
                        );
                        G.CompilationUnit gcu = mappingVisitor.visit(compiled.getSourceUnit(), compiled.getModule());
                        if (!warnings.isEmpty()) {
                            Markers m = gcu.getMarkers();
                            for (ParseWarning warning : warnings) {
                                m = m.add(warning);
                            }
                            gcu = gcu.withMarkers(m);
                        }
                        pctx.getParsingListener().parsed(compiled.getInput(), gcu);
                        return requirePrintEqualsInput(gcu, input, relativeTo, ctx);
                    } catch (Throwable t) {
                        ctx.getOnError().accept(t);
                        return ParseError.build(this, input, relativeTo, ctx, t);
                    } finally {
                        if (logCompilationWarningsAndErrors && (errorCollector.hasErrors() || errorCollector.hasWarnings())) {
                            try (StringWriter sw = new StringWriter();
                                 PrintWriter pw = new PrintWriter(sw)) {
                                errorCollector.write(pw, new Janitor());
                                org.slf4j.LoggerFactory.getLogger(GroovyParser.class).warn(sw.toString());
                            } catch (IOException ignored) {
                                // unreachable
                            }
                        }
                    }
                })
                .onClose(() -> {
                    closeQuietly(classLoader);
                    closeQuietly(transformLoader);
                });
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Best-effort: the loaders hold only classpath JAR handles, which GC releases otherwise.
        }
    }

    private static final String AST_TRANSFORMATION_SERVICE = "META-INF/services/org.codehaus.groovy.transform.ASTTransformation";

    /**
     * OpenRewrite parses Groovy only to build a source-faithful LST; it never executes the parsed code. Global
     * AST transformations rewrite the AST <em>away</em> from the original source text, which desynchronizes the
     * position-based {@link GroovyParserVisitor} and surfaces as "Failed to parse ... at cursor position N".
     * Since they serve no purpose for parsing, disable every one the parser can discover so the same source
     * always produces the same LST.
     * <p>
     * Discovery uses {@code transformLoader}, the classpath-free loader the per-source compilation units are
     * given (see {@link #parseInputs}), so only transformations on the runtime classpath (e.g. groovy-core's
     * {@code @Grab}) are found and disabled — exactly the set {@link CompilationUnit} would otherwise register.
     * Local annotation-driven transformations (e.g. {@code @Builder}) are unaffected, and names already
     * configured by a compiler customizer are preserved.
     */
    private void disableGlobalAstTransformations(CompilerConfiguration configuration, GroovyClassLoader transformLoader) {
        Set<String> disabled = configuration.getDisabledGlobalASTTransformations() == null ?
                new HashSet<>() : new HashSet<>(configuration.getDisabledGlobalASTTransformations());
        try {
            Enumeration<URL> services = transformLoader.getResources(AST_TRANSFORMATION_SERVICE);
            while (services.hasMoreElements()) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(services.nextElement().openStream(), StandardCharsets.UTF_8))) {
                    for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                        int comment = line.indexOf('#');
                        String name = (comment >= 0 ? line.substring(0, comment) : line).trim();
                        if (!name.isEmpty()) {
                            disabled.add(name);
                        }
                    }
                }
            }
        } catch (IOException ignored) {
            // If discovery fails, fall back to whatever was already configured; never worse than before.
        }
        configuration.setDisabledGlobalASTTransformations(disabled);
    }

    @Override
    public boolean accept(Path path) {
        return path.toString().endsWith(".groovy") ||
               isJenkinsfile(path.toFile().getName());
    }

    private static boolean isJenkinsfile(String fileName) {
        String jenkinsfile = "Jenkinsfile";
        return fileName.startsWith(jenkinsfile) &&
               (fileName.length() == jenkinsfile.length() ||
                !Character.isLetterOrDigit(fileName.charAt(jenkinsfile.length())));
    }

    @Override
    public GroovyParser reset() {
        typeCache.clear();
        GenericsUtils.clearParameterizedTypeCache();
        return this;
    }

    @Override
    public Path sourcePathFromSourceText(Path prefix, String sourceCode) {
        return prefix.resolve("file.groovy");
    }

    public static GroovyParser.Builder builder() {
        return new Builder();
    }

    public static GroovyParser.Builder builder(Builder base) {
        return new Builder(base);
    }

    @SuppressWarnings("unused")
    public static class Builder extends Parser.Builder {
        @Nullable
        private Collection<Path> classpath = emptyList();

        @Nullable
        protected Collection<String> artifactNames = emptyList();

        private JavaTypeCache typeCache = new JavaTypeCache();
        private boolean typeCacheConfigured;

        @Nullable
        private JavaTypeFactory typeFactory;

        private boolean logCompilationWarningsAndErrors = false;
        private boolean typeAttribution = true;
        private List<NamedStyles> styles = new ArrayList<>();
        private List<Consumer<CompilerConfiguration>> compilerCustomizers = new ArrayList<>();
        private List<Function<StaticTypeCheckingVisitor, TypeCheckingExtension>> typeCheckingExtensions = new ArrayList<>();

        public Builder() {
            super(G.CompilationUnit.class);
        }

        public Builder(Builder base) {
            super(G.CompilationUnit.class);
            this.classpath = base.classpath;
            this.artifactNames = base.artifactNames;
            this.typeCache = base.typeCache;
            this.typeCacheConfigured = base.typeCacheConfigured;
            this.typeFactory = base.typeFactory;
            this.logCompilationWarningsAndErrors = base.logCompilationWarningsAndErrors;
            this.typeAttribution = base.typeAttribution;
            this.styles.addAll(base.styles);
            this.compilerCustomizers.addAll(base.compilerCustomizers);
            this.typeCheckingExtensions.addAll(base.typeCheckingExtensions);
        }

        public Builder logCompilationWarningsAndErrors(boolean logCompilationWarningsAndErrors) {
            this.logCompilationWarningsAndErrors = logCompilationWarningsAndErrors;
            return this;
        }

        /**
         * When false, Groovy stops right after {@link Phases#CONVERSION} (syntax parsing),
         * skipping {@link Phases#CANONICALIZATION} and {@link StaticTypeCheckingVisitor}.
         */
        public Builder typeAttribution(boolean typeAttribution) {
            this.typeAttribution = typeAttribution;
            return this;
        }

        public Builder classpath(@Nullable Collection<Path> classpath) {
            this.artifactNames = null;
            this.classpath = classpath;
            return this;
        }

        public Builder classpath(String... artifactNames) {
            this.artifactNames = Arrays.asList(artifactNames);
            this.classpath = null;
            return this;
        }

        public Builder classpathFromResource(ExecutionContext ctx, String... artifactNamesWithVersions) {
            this.artifactNames = null;
            this.classpath = JavaParser.dependenciesFromResources(ctx, artifactNamesWithVersions);
            return this;
        }

        /**
         * This is an internal API which is subject to removal or change.
         */
        public Builder addClasspathEntry(Path entry) {
            if (classpath.isEmpty()) {
                classpath = singletonList(entry);
            } else if (!classpath.contains(entry)) {
                classpath = new ArrayList<>(classpath);
                classpath.add(entry);
            }
            return this;
        }

        /**
         * @deprecated Configure a {@link JavaTypeFactory} via {@link #typeFactory} instead.
         * The cache becomes an implementation detail of the default
         * {@link DefaultJavaTypeFactory}.
         */
        @Deprecated
        @SuppressWarnings("unused")
        public Builder typeCache(JavaTypeCache typeCache) {
            this.typeCache = typeCache;
            this.typeCacheConfigured = true;
            return this;
        }

        @SuppressWarnings("unused")
        public Builder typeFactory(JavaTypeFactory typeFactory) {
            this.typeFactory = typeFactory;
            return this;
        }

        public Builder styles(Iterable<? extends NamedStyles> styles) {
            for (NamedStyles style : styles) {
                this.styles.add(style);
            }
            return this;
        }

        @SafeVarargs
        public final GroovyParser.Builder compilerCustomizers(Consumer<CompilerConfiguration>... compilerCustomizers) {
            return compilerCustomizers(Arrays.asList(compilerCustomizers));
        }

        public GroovyParser.Builder compilerCustomizers(Iterable<Consumer<CompilerConfiguration>> compilerCustomizers) {
            for (Consumer<CompilerConfiguration> compilerCustomizer : compilerCustomizers) {
                this.compilerCustomizers.add(compilerCustomizer);
            }
            return this;
        }

        /**
         * Extensions to the type checker that attributes types, such as one that knows a DSL's closure delegates.
         */
        @SafeVarargs
        public final GroovyParser.Builder typeCheckingExtensions(Function<StaticTypeCheckingVisitor, TypeCheckingExtension>... typeCheckingExtensions) {
            this.typeCheckingExtensions.addAll(Arrays.asList(typeCheckingExtensions));
            return this;
        }

        private @Nullable Collection<Path> resolvedClasspath() {
            if (artifactNames != null && !artifactNames.isEmpty()) {
                classpath = JavaParser.dependenciesFromClasspath(artifactNames.toArray(new String[0]));
                artifactNames = null;
            }
            return classpath;
        }

        @Override
        public GroovyParser build() {
            Collection<Path> cp = resolvedClasspath();
            typeCache = HashMapJavaTypeCache.forParser(typeCache, typeCacheConfigured || typeFactory != null);
            JavaTypeFactory factory = typeFactory;
            if (factory == null) {
                factory = new DefaultJavaTypeFactory(typeCache);
            }
            return new GroovyParser(cp, logCompilationWarningsAndErrors, typeAttribution, typeCache, factory, compilerCustomizers, typeCheckingExtensions);
        }

        @Override
        public String getDslName() {
            return "groovy";
        }

        @Override
        public GroovyParser.Builder clone() {
            GroovyParser.Builder clone = (GroovyParser.Builder) super.clone();
            clone.typeCache = this.typeCache.clone();
            clone.styles = new ArrayList<>(this.styles);
            clone.compilerCustomizers = new ArrayList<>(this.compilerCustomizers);
            clone.typeCheckingExtensions = new ArrayList<>(this.typeCheckingExtensions);
            return clone;
        }
    }
}
