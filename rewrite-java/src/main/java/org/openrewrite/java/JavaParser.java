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
package org.openrewrite.java;

import lombok.experimental.UtilityClass;
import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.java.internal.HashMapJavaTypeCache;
import org.openrewrite.java.internal.JavaTypeCache;
import org.openrewrite.java.internal.JavaTypeFactory;
import org.openrewrite.java.internal.JdkClassSharingTypeFactory;
import org.openrewrite.java.internal.parser.RewriteClasspathJarClasspathLoader;
import org.openrewrite.java.internal.parser.TypeTable;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.style.NamedStyles;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.Collections.synchronizedMap;
import static java.util.Collections.unmodifiableList;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;

public interface JavaParser extends Parser {

    /**
     * Set to <code>true</code> on an {@link ExecutionContext} supplied to parsing to skip generation of
     * type attribution from the class in {@link JavaSourceSet} marker.
     */
    String SKIP_SOURCE_SET_TYPE_GENERATION = "org.openrewrite.java.skipSourceSetTypeGeneration";

    /**
     * Set to <code>true</code> on an {@link ExecutionContext} supplied to parsing to list the jars at the end of the
     * classpath from an index that every parser in the JVM shares. Tests set it, since they build a parser per test.
     * The index outlives the parsers and holds what it read until memory runs short.
     */
    String SHARE_CLASSPATH_JAR_INDEX = "org.openrewrite.java.shareClasspathJarIndex";

    /**
     * Set to a {@code Collection<javax.tools.Diagnostic<? extends javax.tools.JavaFileObject>>} on an
     * {@link ExecutionContext} supplied to parsing to have the parser add the errors that javac reports in the
     * sources it parses. The parser then also runs javac's flow analysis, which reports errors such as an
     * unreported exception.
     */
    @Incubating(since = "8.107.0")
    String COMPILATION_ERRORS = "org.openrewrite.java.compilationErrors";

    static List<Path> runtimeClasspath() {
        return RuntimeClasspathCache.getRuntimeClasspath();
    }

    /**
     * Convenience utility for constructing a parser with binary dependencies on the runtime classpath of the process
     * constructing the parser.
     *
     * @param artifactNames The "artifact name" of the dependency to look for. Artifact name is the artifact portion of
     *                      group:artifact:version coordinates. For example, for Google's Guava (com.google.guava:guava:VERSION),
     *                      the artifact name is "guava".
     * @return A set of paths of jars on the runtime classpath matching the provided artifact names, to the extent such
     * matching jars can be found.
     */
    static List<Path> dependenciesFromClasspath(String... artifactNames) {
        List<Path> runtimeClasspath = RuntimeClasspathCache.getRuntimeClasspath();
        List<Path> artifacts = new ArrayList<>(artifactNames.length);
        List<String> missingArtifactNames = new ArrayList<>(artifactNames.length);
        for (String artifactName : artifactNames) {
            List<Path> matchedArtifacts = filterArtifacts(artifactName, runtimeClasspath);
            if (matchedArtifacts.isEmpty()) {
                missingArtifactNames.add(artifactName);
            } else {
                artifacts.addAll(matchedArtifacts);
            }
        }
        if (!missingArtifactNames.isEmpty()) {
            String missing = missingArtifactNames.stream().sorted().collect(joining("', '", "'", "'"));
            throw new IllegalArgumentException(String.format("Unable to find runtime dependencies beginning with: %s, classpath: %s",
                    missing, runtimeClasspath));
        }
        return artifacts;
    }

    /**
     * Filters the classpath entries to find paths that match the given artifact name.
     *
     * @param artifactName     The artifact name to search for.
     * @param runtimeClasspath The list of classpath URIs to search within.
     * @return List of Paths that match the artifact name.
     */
    // VisibleForTesting
    static List<Path> filterArtifacts(String artifactName, List<Path> runtimeClasspath) {
        List<Path> artifacts = new ArrayList<>();
        // Bazel automatically replaces '-' with '_' when generating jar files.
        String normalizedArtifactName = artifactName.replace('-', '_');
        Pattern jarPattern = Pattern.compile(String.format("(%s|%s)(?:-.*?)?\\.jar$", artifactName, normalizedArtifactName));
        // In a multi-project IDE classpath, some classpath entries aren't jars
        Pattern explodedPattern = Pattern.compile("/" + artifactName + "/");
        for (Path cpEntry : runtimeClasspath) {
            String cpEntryString = cpEntry.toString();
            if (jarPattern.matcher(cpEntryString).find() ||
                    explodedPattern.matcher(cpEntryString).find() && cpEntry.toFile().isDirectory()) {
                artifacts.add(cpEntry);
                // Do not break because jarPattern matches "foo-bar-1.0.jar" and "foo-1.0.jar" to "foo"
            }
        }
        return artifacts;
    }

    /**
     * Load artifacts from packaged resources. This is useful for loading dependencies which are not on the recipe
     * execution classpath, or where you need to load multiple different versions of the same artifact.
     * Supports both {@link TypeTable} `classpath.tsv.gz` and packaged resource jars in `META-INF/rewrite/classpath/`.
     *
     * @param ctx                       The execution context to use for loading resources.
     * @param artifactNamesWithVersions artifact prefix to match, e.g. "guava" or "guava-31" for a specific version.
     * @return A list of paths to the located artifacts.
     */
    static List<Path> dependenciesFromResources(ExecutionContext ctx, String... artifactNamesWithVersions) {
        if (artifactNamesWithVersions.length == 0) {
            return emptyList();
        }
        List<Path> artifacts = new ArrayList<>(artifactNamesWithVersions.length);
        Set<String> missingArtifactNames = new LinkedHashSet<>(Arrays.asList(artifactNamesWithVersions));
        List<String> availableArtifacts = new ArrayList<>();

        TypeTable typeTable = TypeTable.fromClasspath(ctx, missingArtifactNames);
        if (typeTable != null) {
            for (Iterator<String> it = missingArtifactNames.iterator(); it.hasNext(); ) {
                String missingArtifactName = it.next();
                Path located = typeTable.load(missingArtifactName);
                if (located != null) {
                    artifacts.add(located);
                    it.remove();
                }
            }
            if (!missingArtifactNames.isEmpty()) {
                availableArtifacts.addAll(typeTable.availableArtifacts());
            }
        }

        if (!missingArtifactNames.isEmpty()) {
            try (RewriteClasspathJarClasspathLoader classpathLoader = new RewriteClasspathJarClasspathLoader(ctx)) {
                for (String missingArtifactName : new ArrayList<>(missingArtifactNames)) {
                    Path located = classpathLoader.load(missingArtifactName);
                    if (located != null) {
                        artifacts.add(located);
                        missingArtifactNames.remove(missingArtifactName);
                    }
                }
                if (!missingArtifactNames.isEmpty()) {
                    availableArtifacts.addAll(classpathLoader.availableArtifacts());
                }
            }
        }

        if (!missingArtifactNames.isEmpty()) {
            String missing = missingArtifactNames.stream().sorted().collect(joining("', '", "'", "'"));
            StringBuilder message = new StringBuilder();
            message.append("Unable to find classpath resource dependencies beginning with: ").append(missing);
            if (!availableArtifacts.isEmpty()) {
                message.append(" in [").append(String.join(", ", availableArtifacts)).append(']');
            }
            throw new IllegalArgumentException(message.toString());
        }

        return artifacts;
    }

    /**
     * Builds a Java parser with a language level equal to that of the JDK running this JVM process.
     */
    static JavaParser.Builder<? extends JavaParser, ?> fromJavaVersion() {
        return JdkParserBuilderCache.getBuilder();
    }

    @Override
    default Stream<SourceFile> parse(ExecutionContext ctx, @Language("java") String... sources) {
        return parseInputs(
                Arrays.stream(sources)
                        .map(sourceFile -> new Input(
                                sourcePathFromSourceText(Paths.get(""), sourceFile), null,
                                () -> new ByteArrayInputStream(sourceFile.getBytes(getCharset(ctx))), true
                        ))
                        .collect(toList()),
                null,
                ctx
        );
    }

    @Override
    default Stream<SourceFile> parse(@Language("java") String... sources) {
        InMemoryExecutionContext ctx = new InMemoryExecutionContext();
        return parse(ctx, sources);
    }

    @Override
    default boolean accept(Path path) {
        return path.toString().endsWith(".java") && !path.endsWith("module-info.java");
    }

    /**
     * Clear any in-memory parser caches that may prevent re-parsing of classes with the same fully qualified name in
     * different rounds
     */
    @Override
    JavaParser reset();

    JavaParser reset(Collection<URI> uris);

    /**
     * Changes the classpath on the parser. Intended for use in multiple pass parsing, where we want to keep the
     * compiler symbol table intact for type attribution on later parses, i.e. for maven multi-module projects.
     *
     * @param classpath new classpath to use
     */
    void setClasspath(Collection<Path> classpath);

    /**
     * The type a fully qualified name has on this parser's classpath, with its members and supertypes, or
     * {@code null} where the classpath has no such type. A nested type is named by its binary name, as
     * {@code a.Outer$Inner}. Each call compiles a stub, which resets the parser.
     */
    default JavaType.@Nullable FullyQualified findType(String fullyQualifiedName) {
        ExecutionContext ctx = new InMemoryExecutionContext();
        ctx.putMessage(SKIP_SOURCE_SET_TYPE_GENERATION, true);
        return reset().parse(ctx, "class $FindType { " + fullyQualifiedName.replace('$', '.') + " t; }")
                .findFirst()
                .filter(J.CompilationUnit.class::isInstance)
                .map(cu -> ((J.CompilationUnit) cu).getClasses().get(0).getBody().getStatements().get(0))
                .filter(J.VariableDeclarations.class::isInstance)
                .map(field -> TypeUtils.asFullyQualified(((J.VariableDeclarations) field).getType()))
                .orElse(null);
    }

    @SuppressWarnings("unchecked")
    abstract class Builder<P extends JavaParser, B extends Builder<P, B>> extends Parser.Builder {
        protected Collection<Path> classpath = emptyList();
        protected Collection<String> artifactNames = emptyList();
        protected Collection<byte[]> classBytesClasspath = emptyList();
        protected JavaTypeCache javaTypeCache = new JavaTypeCache();
        private boolean typeCacheConfigured;
        protected @Nullable Path javaPlatform;
        protected @Nullable Integer sourceCompatibility;

        @Nullable
        protected JavaTypeFactory javaTypeFactory;

        @Nullable
        protected Collection<Input> dependsOn;

        protected @Nullable Collection<Path> sourcepath;

        protected Charset charset = Charset.defaultCharset();
        protected boolean logCompilationWarningsAndErrors = false;
        protected boolean typeAttribution = true;
        protected List<NamedStyles> styles = new ArrayList<>();

        public Builder() {
            super(J.CompilationUnit.class);
        }

        /** Select the JDK home whose platform classes javac resolves, including internal APIs. */
        public B javaPlatform(@Nullable Path javaHome) {
            if (javaHome != null && !supportsCompilerConfiguration(null)) {
                throw new UnsupportedOperationException(getClass().getName() + " does not support selecting a Java platform");
            }
            if (!Objects.equals(javaPlatform, javaHome) && !typeCacheConfigured && javaTypeFactory == null) {
                javaTypeCache = new JavaTypeCache();
            }
            javaPlatform = javaHome;
            return (B) this;
        }

        /** Whether this parser supports platform selection and, when supplied, this source version. */
        protected boolean supportsCompilerConfiguration(@Nullable Integer sourceVersion) {
            return false;
        }

        /** Select source syntax independently of the runtime API; null keeps the parser's default. */
        public B sourceCompatibility(@Nullable Integer majorVersion) {
            if (majorVersion != null && !supportsCompilerConfiguration(majorVersion)) {
                throw new UnsupportedOperationException(getClass().getName() +
                        " does not support source compatibility " + majorVersion);
            }
            if (!Objects.equals(sourceCompatibility, majorVersion) && !typeCacheConfigured && javaTypeFactory == null) {
                javaTypeCache = new JavaTypeCache();
            }
            sourceCompatibility = majorVersion;
            return (B) this;
        }

        public B logCompilationWarningsAndErrors(boolean logCompilationWarningsAndErrors) {
            this.logCompilationWarningsAndErrors = logCompilationWarningsAndErrors;
            return (B) this;
        }

        /**
         * When false, javac stops after entering symbols: declarations are typed, but expressions are not.
         * Attributing code whose dependencies are missing can take hours in javac's error recovery.
         */
        public B typeAttribution(boolean typeAttribution) {
            this.typeAttribution = typeAttribution;
            return (B) this;
        }

        /**
         * @deprecated Configure a {@link JavaTypeFactory} via {@link #typeFactory} instead.
         * The cache becomes an implementation detail of the default
         * {@link org.openrewrite.java.internal.DefaultJavaTypeFactory}. For now, calls
         * are still honored and the cache is wrapped into the default factory when no
         * explicit factory is configured.
         */
        @Deprecated
        public B typeCache(JavaTypeCache javaTypeCache) {
            this.javaTypeCache = javaTypeCache;
            this.typeCacheConfigured = true;
            return (B) this;
        }

        /**
         * @return The cache that the parsers this builder builds keep their types in, when it has no type factory.
         * Building a parser can replace it with a cache that reads through to it.
         */
        public JavaTypeCache getTypeCache() {
            return javaTypeCache;
        }

        public B typeFactory(@Nullable JavaTypeFactory javaTypeFactory) {
            this.javaTypeFactory = javaTypeFactory;
            return (B) this;
        }

        public B charset(Charset charset) {
            this.charset = charset;
            return (B) this;
        }

        @SuppressWarnings("unused")
        public B dependsOn(Collection<Input> inputs) {
            this.dependsOn = inputs;
            return (B) this;
        }

        public B dependsOn(@Language("java") String... inputsAsStrings) {
            this.dependsOn = Arrays.stream(inputsAsStrings)
                    .map(input -> Input.fromString(resolveSourcePathFromSourceText(Paths.get(""), input), input))
                    .collect(toList());
            return (B) this;
        }

        /**
         * Source roots javac reads the classes the inputs refer to from, when the inputs don't declare them and the
         * classpath doesn't hold them. Unlike {@link #dependsOn(Collection)}, which parses, attributes and maps every
         * dependency, javac only enters the declarations of the classes the inputs reach, so typing a few files of a
         * large source set against the rest of it costs little more than parsing those files. The types come from the
         * sources, as they would if every file of the source set were parsed together, so a method of such a class
         * keeps its parameter names. Only the inputs are returned.
         * <p>
         * A class on the sourcepath that uses Lombok has the members Lombok generates only with the parsers for Java 11
         * and later, since the Java 8 parser doesn't run Lombok
         * (<a href="https://github.com/openrewrite/rewrite/issues/10413">openrewrite/rewrite#10413</a>).
         *
         * @param sourcepath directories holding sources by package, such as {@code src/main/java}
         */
        public B sourcepath(Collection<Path> sourcepath) {
            this.sourcepath = sourcepath;
            return (B) this;
        }

        public B classpath(Collection<Path> classpath) {
            this.artifactNames = emptyList();
            this.classpath = classpath;
            return (B) this;
        }

        // internal method which doesn't overwrite the classpath but just amends it
        @Incubating(since = "8.18.3")
        public B addClasspathEntry(Path entry) {
            if (classpath.isEmpty()) {
                classpath = singletonList(entry);
            } else if (!classpath.contains(entry)) {
                classpath = new ArrayList<>(classpath);
                classpath.add(entry);
            }
            return (B) this;
        }

        /**
         * Sets the classpath from runtime classpath dependencies of the process constructing the parser. Predates
         * {@link #classpathFromResources(ExecutionContext, String...)}, with the latter preferred to limit dependencies
         * needed on the recipe runtime classpath, as the runtime classpath may differ in say the CLI or Platform.
         * <p>
         * This is suitable, for example, when writing tests that may require older versions of dependencies,
         * without needing to add them to the recipe runtime classpath through resources.
         *
         * @return A list of paths to jars on the runtime classpath of the process constructing the parser.
         */
        public B classpath(String... artifactNames) {
            this.artifactNames = Arrays.asList(artifactNames);
            this.classpath = emptyList();
            return (B) this;
        }

        /**
         * Load artifacts from packaged resources. This is useful for loading dependencies which are not on the recipe
         * execution classpath, or where you need to load multiple different versions of the same artifact.
         * Supports both {@link TypeTable} `classpath.tsv.gz` and packaged resource jars in `META-INF/rewrite/classpath/`.
         *
         * @param ctx       The execution context to use for loading resources.
         * @param classpath artifact prefix to match, e.g. "guava" or "guava-31" for a specific version.
         * @return A list of paths to the located artifacts.
         */
        @SuppressWarnings({"UnusedReturnValue", "unused"})
        public B classpathFromResources(ExecutionContext ctx, String... classpath) {
            this.artifactNames = emptyList();
            this.classpath = dependenciesFromResources(ctx, classpath);
            return (B) this;
        }

        public B styles(Iterable<? extends NamedStyles> styles) {
            for (NamedStyles style : styles) {
                this.styles.add(style);
            }
            return (B) this;
        }

        protected Collection<Path> resolvedClasspath() {
            if (!artifactNames.isEmpty()) {
                classpath = new ArrayList<>(classpath);
                classpath.addAll(JavaParser.dependenciesFromClasspath(artifactNames.toArray(new String[0])));
                artifactNames = emptyList();
            }
            return classpath;
        }

        /**
         * Resolve the {@link JavaTypeFactory} to use for this parser. Returns the explicit
         * factory set via {@link #typeFactory}. When neither a factory nor a type cache is configured,
         * returns the one {@link JdkClassSharingTypeFactory#forParser} gives in tests, or {@code null}
         * elsewhere, and the caller falls back to a default factory.
         */
        protected @Nullable JavaTypeFactory resolvedTypeFactory() {
            if (javaTypeFactory != null || typeCacheConfigured || javaPlatform != null || sourceCompatibility != null) {
                return javaTypeFactory;
            }
            return JdkClassSharingTypeFactory.forParser(resolvedTypeCache());
        }

        protected JavaTypeCache resolvedTypeCache() {
            boolean configured = typeCacheConfigured || javaTypeFactory != null || javaPlatform != null || sourceCompatibility != null;
            javaTypeCache = HashMapJavaTypeCache.forParser(
                    JdkClassSharingTypeFactory.cacheForParser(javaTypeCache, getClass(), configured), configured);
            return javaTypeCache;
        }

        @Override
        public abstract P build();

        @Override
        public String getDslName() {
            return "java";
        }

        @Override
        public Builder<P, B> clone() {
            Builder<P, B> clone = (Builder<P, B>) super.clone();
            clone.javaTypeCache = this.javaTypeCache.clone();
            clone.styles = new ArrayList<>(this.styles);
            return clone;
        }
    }

    @Override
    default Path sourcePathFromSourceText(Path prefix, String sourceCode) {
        return resolveSourcePathFromSourceText(prefix, sourceCode);
    }

    static Path resolveSourcePathFromSourceText(Path prefix, String sourceCode) {
        Pattern packagePattern = Pattern.compile("^package\\s+([^;]+);");
        Pattern classPattern = Pattern.compile("(class|interface|enum|record)\\s*(<[^>]*>)?\\s+(\\w+)");
        Pattern publicClassPattern = Pattern.compile("public\\s+" + classPattern.pattern());

        Function<String, @Nullable String> simpleName = sourceStr -> {
            Matcher classMatcher = publicClassPattern.matcher(sourceStr);
            if (classMatcher.find()) {
                return classMatcher.group(3);
            }
            classMatcher = classPattern.matcher(sourceStr);
            return classMatcher.find() ? classMatcher.group(3) : null;
        };

        Matcher packageMatcher = packagePattern.matcher(sourceCode);
        String pkg = packageMatcher.find() ? packageMatcher.group(1).replace('.', '/') + "/" : "";

        String className = Optional.ofNullable(simpleName.apply(sourceCode))
                .orElse(Long.toString(System.nanoTime())) + ".java";

        return prefix.resolve(Paths.get(pkg + className));
    }
}

@UtilityClass
class RuntimeClasspathCache {
    private static final Map<ClassLoader, List<Path>> runtimeClasspaths = synchronizedMap(new WeakHashMap<>());

    static List<Path> getRuntimeClasspath() {
        ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
        ClassLoader key = contextClassLoader == null ?
                RuntimeClasspathCache.class.getClassLoader() : contextClassLoader;
        List<Path> paths = runtimeClasspaths.get(key);
        if (paths == null) {
            paths = discover(contextClassLoader);
            List<Path> raced = runtimeClasspaths.putIfAbsent(key, paths);
            if (raced != null) {
                paths = raced;
            }
        }
        return paths;
    }

    private static List<Path> discover(@Nullable ClassLoader contextClassLoader) {
        Set<Path> paths = new LinkedHashSet<>();

        // On Java 9+ the application class loader is not a URLClassLoader, so its entries are
        // only reachable through this system property.
        String cp = System.getProperty("java.class.path");
        if (cp != null) {
            for (String entry : cp.split(File.pathSeparator)) {
                addIfExists(paths, Paths.get(entry));
            }
        }

        // Build tools load their plugins, and any recipe artifacts those plugins resolve, into
        // isolated class loaders whose entries never appear on `java.class.path`.
        addClassLoaderEntries(paths, contextClassLoader);
        addClassLoaderEntries(paths, RuntimeClasspathCache.class.getClassLoader());

        return unmodifiableList(new ArrayList<>(paths));
    }

    private static void addClassLoaderEntries(Set<Path> paths, @Nullable ClassLoader classLoader) {
        Deque<ClassLoader> hierarchy = new ArrayDeque<>();
        for (ClassLoader cl = classLoader; cl != null; cl = cl.getParent()) {
            hierarchy.addFirst(cl);
        }
        for (ClassLoader cl : hierarchy) {
            if (cl instanceof URLClassLoader) {
                for (URL url : ((URLClassLoader) cl).getURLs()) {
                    if ("file".equals(url.getProtocol())) {
                        try {
                            addIfExists(paths, Paths.get(url.toURI()));
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }
    }

    private static void addIfExists(Set<Path> paths, Path path) {
        if (Files.exists(path)) {
            paths.add(path);
        }
    }
}

@UtilityClass
class JdkParserBuilderCache {
    // Cached supplier for the parser builder - initialized on first access
    private static volatile @Nullable Supplier<JavaParser.Builder<? extends JavaParser, ?>> cachedBuilderSupplier = null;

    static JavaParser.Builder<? extends JavaParser, ?> getBuilder() {
        Supplier<JavaParser.Builder<? extends JavaParser, ?>> supplier = cachedBuilderSupplier;
        if (supplier != null) {
            return supplier.get();
        }

        synchronized (JdkParserBuilderCache.class) {
            // Double-check after acquiring lock
            supplier = cachedBuilderSupplier;
            if (supplier != null) {
                return supplier.get();
            }

            // Determine Java version once
            String[] versionParts = System.getProperty("java.version").split("[.-]");
            int version = Integer.parseInt(versionParts[0]);
            if (version == 1) {
                version = 8;
            }

            // Try to find and cache appropriate parser

            // Parsers are compiled only for their matching Java version, given their use of internal/unstable APIs.
            // Language features introduced in non-LTS versions are only supported from the next LTS version onwards.
            // We recommend running on LTS versions wherever possible; non-LTS versions may struggle given the above.
            // e.g.: Java 23+ changed the return type of `DocCommentTable.getCommentTree` from `DCDocComment` to `DocCommentTree`

            if (version >= 25) {
                supplier = tryCreateBuilderSupplier("org.openrewrite.java.Java25Parser");
            }

            if (supplier == null && version >= 21) {
                supplier = tryCreateBuilderSupplier("org.openrewrite.java.Java21Parser");
            }

            if (supplier == null && version >= 17) {
                supplier = tryCreateBuilderSupplier("org.openrewrite.java.Java17Parser");
            }

            if (supplier == null && version >= 11) {
                supplier = tryCreateBuilderSupplier("org.openrewrite.java.Java11Parser");
            }

            if (supplier == null) {
                supplier = tryCreateBuilderSupplier("org.openrewrite.java.Java8Parser");
            }

            if (supplier != null) {
                cachedBuilderSupplier = supplier;
                return supplier.get();
            }

            throw new IllegalStateException("Unable to create a Java parser instance. " +
                    "`rewrite-java-8`, `rewrite-java-11`, `rewrite-java-17`, `rewrite-java-21`, or `rewrite-java-25` must be on the classpath.");
        }
    }

    private static @Nullable Supplier<JavaParser.Builder<? extends JavaParser, ?>> tryCreateBuilderSupplier(String className) {
        try {
            Class<?> clazz = Class.forName(className);
            Method builderMethod = clazz.getDeclaredMethod("builder");
            return () -> {
                try {
                    //noinspection rawtypes,unchecked
                    return (JavaParser.Builder) builderMethod.invoke(null);
                } catch (Throwable e) {
                    throw new RuntimeException("Failed to invoke builder() on " + className, e);
                }
            };
        } catch (ClassNotFoundException | NoSuchMethodException e) {
            return null; // This parser version isn't available
        }
    }
}
