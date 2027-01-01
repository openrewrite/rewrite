/*
 * Copyright 2025 the original author or authors.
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

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.internal.DefaultJavaTypeFactory;
import org.openrewrite.java.internal.HashMapJavaTypeCache;
import org.openrewrite.java.internal.JavaTypeCache;
import org.openrewrite.java.internal.JavaTypeFactory;
import org.openrewrite.java.internal.JdkClassSharingTypeFactory;
import org.openrewrite.scala.internal.ScalaCompilerCache;
import org.openrewrite.scala.internal.ScalaCompilerContext;
import org.openrewrite.scala.internal.ScalaWarning;
import org.openrewrite.scala.marker.ScalaVersion;
import org.openrewrite.scala.tree.S;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.tree.ParseError;
import org.openrewrite.tree.ParsingExecutionContextView;
import org.openrewrite.internal.EncodingDetectingInputStream;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public class ScalaParser implements Parser {
    private final @Nullable Collection<Path> classpath;

    private final boolean logCompilationWarningsAndErrors;
    private final boolean typeAttribution;
    private final JavaTypeCache typeCache;
    private final JavaTypeFactory typeFactory;
    private final @Nullable ScalaCompilerCache compilers;
    private final @Nullable String scalaVersion;
    private final @Nullable String sourceDialect;

    private static final Pattern PACKAGE_PATTERN = Pattern.compile("\\bpackage\\s+([.\\w]+)");
    private static final Pattern CLASS_PATTERN = Pattern.compile("(class|object|trait|case\\s+class)\\s*(<[^>]*>)?\\s+(\\w+)");

    private static String derivedRelativePath(String sourceCode) {
        Matcher packageMatcher = PACKAGE_PATTERN.matcher(sourceCode);
        boolean hasPackage = packageMatcher.find();
        String pkg = hasPackage ? packageMatcher.group(1).replace('.', '/') + "/" : "";

        Matcher classMatcher = CLASS_PATTERN.matcher(sourceCode);
        boolean hasClass = classMatcher.find();
        String simpleName = hasClass ? classMatcher.group(3) : Long.toString(System.nanoTime());

        String extension = (!hasPackage && !hasClass) ? ".sbt" : ".scala";
        return pkg + simpleName + extension;
    }

    @Override
    public Stream<SourceFile> parse(@Language("scala") String... sources) {
        return parseInputs(
                Arrays.stream(sources)
                        .map(sourceFile -> {
                            Path path = Paths.get(derivedRelativePath(sourceFile));
                            return Input.fromString(path, sourceFile);
                        })
                        .collect(Collectors.toList()),
                null,
                new InMemoryExecutionContext()
        );
    }

    @Override
    public Stream<SourceFile> parseInputs(Iterable<Input> sources, @Nullable Path relativeTo, ExecutionContext ctx) {
        ParsingExecutionContextView pctx = ParsingExecutionContextView.view(ctx);

        // Initialize the Scala compiler context
        ScalaCompilerContext compilerContext = new ScalaCompilerContext(
            typeAttribution ? classpath : Collections.emptyList(),
            logCompilationWarningsAndErrors,
            ctx,
            compilers,
            typeAttribution
        );

        // Collect all inputs eagerly for batch compilation
        List<Input> inputList = new ArrayList<>();
        for (Input input : sources) {
            inputList.add(input);
        }

        // Batch compile all sources with type checking. If the batch fails as a
        // whole, degrade to per-file parsing below so a single bad input (or a
        // transient failure) yields a ParseError for that input only instead of
        // failing the entire parse stream.
        Map<String, ScalaCompilerContext.ParseResult> compiledResults;
        try {
            compiledResults = compilerContext.compileAll(inputList);
        } catch (Throwable t) {
            ctx.getOnError().accept(t);
            compiledResults = Collections.emptyMap();
        }
        Map<String, ScalaCompilerContext.ParseResult> finalCompiledResults = compiledResults;

        // The trees and contexts of the compilation are in use until the last input is converted
        AtomicInteger unconverted = new AtomicInteger(inputList.size());
        if (inputList.isEmpty()) {
            compilerContext.release();
        }

        // Map results back to SourceFiles
        return inputList.stream()
                .map(input -> {
                    Path path = input.getRelativePath(relativeTo);
                    pctx.getParsingListener().startedParsing(input);

                    try {
                        ScalaCompilerContext.ParseResult parseResult = finalCompiledResults.get(input.getPath().toString());

                        // Fall back to single-file parse if batch didn't include this file
                        if (parseResult == null) {
                            parseResult = compilerContext.parse(input);
                        }

                        List<ScalaWarning> syntaxErrors = parseResult.getParseResult().syntaxErrors();
                        if (!syntaxErrors.isEmpty()) {
                            throw new IllegalArgumentException(syntaxErrors.stream()
                                    .map(e -> "Syntax error at line " + e.line() + ":" + e.column() + " " + e.message())
                                    .collect(Collectors.joining("\n")));
                        }

                        // Convert the Scala AST to OpenRewrite's LST
                        EncodingDetectingInputStream source = input.getSource(ctx);
                        String sourceStr = source.readFully();
                        ScalaParserVisitor visitor = new ScalaParserVisitor(
                            path,
                            input.getFileAttributes(),
                            sourceStr,
                            source.getCharset(),
                            source.isCharsetBomMarked(),
                            typeCache,
                            typeFactory,
                            ctx,
                            parseResult.getParseResult()
                        );

                        S.CompilationUnit cu = visitor.visitCompilationUnit(parseResult.getParseResult());
                        if (scalaVersion != null) {
                            cu = cu.withMarkers(cu.getMarkers().add(new ScalaVersion(Tree.randomId(), scalaVersion, sourceDialect)));
                        }

                        // Add any parse warnings as markers
                        if (!parseResult.getWarnings().isEmpty()) {
                            for (ParseWarning warning : parseResult.getWarnings()) {
                                cu = cu.withMarkers(cu.getMarkers().add(warning));
                            }
                        }

                        pctx.getParsingListener().parsed(input, cu);
                        return requirePrintEqualsInput(cu, input, relativeTo, ctx);

                    } catch (Throwable t) {
                        ctx.getOnError().accept(t);
                        return ParseError.build(this, input, relativeTo, ctx, t);
                    } finally {
                        if (unconverted.decrementAndGet() == 0) {
                            compilerContext.release();
                        }
                    }
                })
                .onClose(compilerContext::release);
    }

    @Override
    public boolean accept(Path path) {
        String s = path.toString();
        return s.endsWith(".scala") || s.endsWith(".sc") || s.endsWith(".sbt");
    }

    @Override
    public ScalaParser reset() {
        typeCache.clear();
        return this;
    }

    @Override
    public Path sourcePathFromSourceText(Path prefix, String sourceCode) {
        return prefix.resolve(derivedRelativePath(sourceCode));
    }

    /**
     * A source can declare a class in a {@code scala.*} package, so the class must also be one the Scala library has.
     */
    private static boolean isScalaLibraryClass(String fqn) {
        return fqn.startsWith("scala.") &&
               ScalaParser.class.getClassLoader().getResource(fqn.replace('.', '/') + ".class") != null;
    }

    public static ScalaParser.Builder builder() {
        return new Builder();
    }

    public static ScalaParser.Builder builder(Builder base) {
        return new Builder(base);
    }

    @SuppressWarnings("unused")
    public static class Builder extends Parser.Builder {
        private @Nullable Collection<Path> classpath = Collections.emptyList();

        protected @Nullable Collection<String> artifactNames = Collections.emptyList();

        private JavaTypeCache typeCache = new JavaTypeCache();

        private boolean typeCacheConfigured;

        @Nullable
        private JavaTypeFactory typeFactory;

        private boolean logCompilationWarningsAndErrors = false;
        private boolean typeAttribution = true;
        private final List<NamedStyles> styles = new ArrayList<>();

        private @Nullable ScalaCompilerCache compilers;
        private @Nullable String scalaVersion;
        private @Nullable String sourceDialect;

        public Builder() {
            super(S.CompilationUnit.class);
        }

        public Builder(Builder base) {
            super(S.CompilationUnit.class);
            this.classpath = base.classpath;
            this.artifactNames = base.artifactNames;
            this.typeCache = base.typeCache;
            this.typeCacheConfigured = base.typeCacheConfigured;
            this.typeFactory = base.typeFactory;
            this.logCompilationWarningsAndErrors = base.logCompilationWarningsAndErrors;
            this.typeAttribution = base.typeAttribution;
            this.styles.addAll(base.styles);
            this.compilers = base.compilers;
            this.scalaVersion = base.scalaVersion;
            this.sourceDialect = base.sourceDialect;
        }

        public Builder scalaVersion(@Nullable String scalaVersion) {
            this.scalaVersion = trimToNull(scalaVersion);
            return this;
        }

        public Builder sourceDialect(@Nullable String sourceDialect) {
            this.sourceDialect = trimToNull(sourceDialect);
            return this;
        }

        private static @Nullable String trimToNull(@Nullable String value) {
            if (value == null) {
                return null;
            }
            String trimmed = value.trim();
            return trimmed.isEmpty() ? null : trimmed;
        }

        public Builder logCompilationWarningsAndErrors(boolean logCompilationWarningsAndErrors) {
            this.logCompilationWarningsAndErrors = logCompilationWarningsAndErrors;
            return this;
        }

        /**
         * When false, Scala stops right after syntax parsing and skips Dotty's typer phase,
         * leaving declarations and expressions untyped.
         */
        public Builder typeAttribution(boolean typeAttribution) {
            this.typeAttribution = typeAttribution;
            return this;
        }

        /**
         * Reuse one Scala compiler, which loads the classes of the classpath once, across the parses of the parsers
         * this builder and its clones build; each parse still sees only its own sources.
         * This is an internal API which is subject to removal or change.
         */
        public Builder reuseCompiler(boolean reuseCompiler) {
            this.compilers = reuseCompiler ? new ScalaCompilerCache() : null;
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
                classpath = Collections.singletonList(entry);
            } else if (!classpath.contains(entry)) {
                classpath = new ArrayList<>(classpath);
                classpath.add(entry);
            }
            return this;
        }

        /**
         * @deprecated Configure a {@link JavaTypeFactory} via {@link #typeFactory} instead.
         * The cache becomes an implementation
         * detail of the default {@link DefaultJavaTypeFactory}.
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

        private @Nullable Collection<Path> resolvedClasspath() {
            if (artifactNames != null && !artifactNames.isEmpty()) {
                classpath = JavaParser.dependenciesFromClasspath(artifactNames.toArray(new String[0]));
                artifactNames = null;
            }
            return classpath;
        }

        @Override
        public ScalaParser build() {
            if (sourceDialect != null && scalaVersion == null) {
                throw new IllegalStateException("A Scala version is required when a source dialect is configured");
            }
            Collection<Path> cp = resolvedClasspath();
            boolean configured = typeCacheConfigured || typeFactory != null;
            // The classpath decides which Scala library a parse maps, as the caller's jars come before the bridge's
            List<Object> parserKind = Arrays.asList(getClass(),
                    cp == null ? Collections.emptyList() : new ArrayList<>(cp));
            typeCache = HashMapJavaTypeCache.forParser(JdkClassSharingTypeFactory.cacheForParser(
                    typeCache, parserKind, configured, ScalaParser::isScalaLibraryClass), configured);
            JavaTypeFactory factory = typeFactory;
            if (factory == null && !configured) {
                factory = JdkClassSharingTypeFactory.forParser(typeCache);
            }
            if (factory == null) {
                factory = new DefaultJavaTypeFactory(typeCache);
            }
            return new ScalaParser(cp, logCompilationWarningsAndErrors, typeAttribution, typeCache, factory, compilers, scalaVersion, sourceDialect);
        }

        @Override
        public String getDslName() {
            return "scala";
        }

        @Override
        public Builder clone() {
            Builder clone = new Builder(this);
            clone.typeCache = typeCache.clone();
            return clone;
        }
    }
}
