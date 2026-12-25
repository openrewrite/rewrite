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
package org.openrewrite.kotlin;

import kotlin.Pair;
import kotlin.annotation.AnnotationTarget;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.intellij.lang.annotations.Language;
import org.jetbrains.kotlin.KtRealPsiSourceElement;
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments;
import org.jetbrains.kotlin.cli.common.messages.AnalyzerWithCompilerReport;
import org.jetbrains.kotlin.cli.common.messages.MessageCollector;
import org.jetbrains.kotlin.cli.common.messages.MessageCollectorImpl;
import org.jetbrains.kotlin.cli.common.messages.PrintingMessageCollector;
import org.jetbrains.kotlin.cli.common.messages.SyntaxErrorReporter;
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import org.jetbrains.kotlin.cli.jvm.compiler.VfsBasedProjectEnvironment;
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmFrontendPipelinePhase;
import org.jetbrains.kotlin.com.intellij.openapi.Disposable;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.com.intellij.openapi.util.text.StringUtilRt;
import org.jetbrains.kotlin.com.intellij.openapi.vfs.StandardFileSystems;
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileManager;
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileSystem;
import org.jetbrains.kotlin.com.intellij.psi.FileViewProvider;
import org.jetbrains.kotlin.com.intellij.psi.PsiElement;
import org.jetbrains.kotlin.com.intellij.psi.PsiManager;
import org.jetbrains.kotlin.com.intellij.psi.SingleRootFileViewProvider;
import org.jetbrains.kotlin.com.intellij.psi.search.DelegatingGlobalSearchScope;
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope;
import org.jetbrains.kotlin.com.intellij.psi.search.ProjectScope;
import org.jetbrains.kotlin.com.intellij.testFramework.LightVirtualFile;
import org.jetbrains.kotlin.com.intellij.util.io.URLUtil;
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar;
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar.ExtensionStorage;
import org.jetbrains.kotlin.config.*;
import org.jetbrains.kotlin.diagnostics.KtRegisteredDiagnosticFactoriesStorage;
import org.jetbrains.kotlin.fir.DependencyListForCliModule;
import org.jetbrains.kotlin.fir.FirSession;
import org.jetbrains.kotlin.fir.declarations.FirFile;
import org.jetbrains.kotlin.fir.pipeline.AnalyseKt;
import org.jetbrains.kotlin.fir.pipeline.FirUtilsKt;
import org.jetbrains.kotlin.fir.resolve.ScopeSession;
import org.jetbrains.kotlin.jvm.environment.JvmClasspath;
import org.jetbrains.kotlin.idea.KotlinFileType;
import org.jetbrains.kotlin.idea.KotlinLanguage;
import org.jetbrains.kotlin.name.Name;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.utils.PathUtil;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.internal.DefaultJavaTypeFactory;
import org.openrewrite.java.internal.HashMapJavaTypeCache;
import org.openrewrite.java.internal.JavaTypeCache;
import org.openrewrite.java.internal.JavaTypeFactory;
import org.openrewrite.kotlin.internal.*;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.tree.ParseError;
import org.openrewrite.tree.ParsingEventListener;
import org.openrewrite.tree.ParsingExecutionContextView;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.Collections.*;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toSet;
import static org.jetbrains.kotlin.cli.FrontendConfigurationKeysKt.*;
import static org.jetbrains.kotlin.cli.common.messages.MessageRenderer.PLAIN_FULL_PATHS;
import static org.jetbrains.kotlin.cli.jvm.JvmArgumentsKt.*;
import static org.jetbrains.kotlin.cli.jvm.config.JvmContentRootsKt.*;
import static org.jetbrains.kotlin.compiler.plugin.ExtensionRegistrationUtilsKt.registerInProject;
import static org.jetbrains.kotlin.config.CommonConfigurationKeys.*;
import static org.openrewrite.kotlin.KotlinParser.SourcePathFromSourceTextResolver.determinePath;

@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public class KotlinParser implements Parser {
    public static final String SKIP_SOURCE_SET_TYPE_GENERATION = "org.openrewrite.kotlin.skipSourceSetTypeGeneration";

    @Nullable
    private final Collection<Path> classpath;

    @Nullable
    private final List<Input> dependsOn;

    private final List<NamedStyles> styles;
    private final boolean logCompilationWarningsAndErrors;
    private final boolean typeAttribution;
    private final JavaTypeCache typeCache;
    private final JavaTypeFactory typeFactory;
    private final String moduleName;
    private final KotlinLanguageLevel languageLevel;
    private final boolean isKotlinScript;
    private final List<String> scriptImplicitReceivers;
    private final List<String> scriptDefaultImports;
    private final List<String> samWithReceiverAnnotations;

    @Override
    public Stream<SourceFile> parse(@Language("kotlin") String... sources) {
        Pattern packagePattern = Pattern.compile("\\bpackage\\s+([`.\\w]+)");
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
                                                       .orElse(Long.toString(System.nanoTime())) + ".kt";

                            Path path = Paths.get(pkg + className);
                            return new Input(
                                    path, null,
                                    () -> new ByteArrayInputStream(sourceFile.getBytes(StandardCharsets.UTF_8)),
                                    true
                            );
                        })
                        .collect(toList()),
                null,
                new InMemoryExecutionContext()
        );
    }

    @Override
    public Stream<SourceFile> parseInputs(Iterable<Input> sources, @Nullable Path relativeTo, ExecutionContext ctx) {
        ParsingExecutionContextView pctx = ParsingExecutionContextView.view(ctx);
        ParsingEventListener parsingListener = pctx.getParsingListener();

        // dependsOn inputs have relative paths (from determinePath), but source inputs
        // may have absolute paths. Resolve dependsOn paths to match so that
        // Path.relativize in getRelativePath doesn't throw IllegalArgumentException.
        List<Input> resolvedDependsOn = dependsOn;
        if (dependsOn != null && relativeTo != null && relativeTo.isAbsolute()) {
            resolvedDependsOn = new ArrayList<>(dependsOn.size());
            for (Input dep : dependsOn) {
                if (!dep.getPath().isAbsolute()) {
                    resolvedDependsOn.add(Input.fromString(relativeTo.resolve(dep.getPath()), dep.getSource(pctx).readFully()));
                } else {
                    resolvedDependsOn.add(dep);
                }
            }
        }

        Set<Path> dependsOnPaths = resolvedDependsOn == null ? emptySet() :
                resolvedDependsOn.stream().map(i -> i.getRelativePath(relativeTo)).collect(toSet());

        // TODO: FIR and disposable may not be necessary using the IR.
        Disposable disposable = Disposer.newDisposable();
        List<Input> acceptedInputs = ListUtils.concatAll(resolvedDependsOn, acceptedInputs(sources).collect(toList()));
        // Eagerly materialize all source files inside try/finally so the disposable
        // is released even when downstream consumers short-circuit the returned
        // stream (e.g. JavaTemplateParser uses `.findFirst()` when parsing
        // template stubs). A previous implementation deferred disposal to a
        // tail Stream.generate(...).limit(1) element, which never ran on a
        // short-circuited consumer and leaked one KotlinCoreEnvironment plus
        // ~25MB of classpath ProtoBuf metadata per template apply.
        List<SourceFile> parsed;
        try {
            CompiledSource compilerCus = parse(acceptedInputs, disposable, pctx);
            FirSession firSession = compilerCus.getFirSession();
            parsed = new ArrayList<>(compilerCus.getSources().size());
            // The input each file the compiler read came from, so that a class it declares carries the input's path
            Map<KtFile, Path> sourcePaths = new IdentityHashMap<>();
            for (KotlinSource kotlinSource : compilerCus.getSources()) {
                sourcePaths.put(kotlinSource.getKtFile(), kotlinSource.getInput().getPath());
            }
            for (KotlinSource kotlinSource : compilerCus.getSources()) {
                try {
                    PsiElement psi;
                    if (firSession != null) {
                        assert kotlinSource.getFirFile() != null;
                        assert kotlinSource.getFirFile().getSource() != null;
                        psi = ((KtRealPsiSourceElement) kotlinSource.getFirFile().getSource()).getPsi();
                    } else {
                        psi = kotlinSource.getKtFile();
                    }
                    MessageCollectorImpl syntaxErrors = new MessageCollectorImpl();
                    SyntaxErrorReporter.SyntaxErrorReport report =
                            AnalyzerWithCompilerReport.Companion.reportSyntaxErrors(psi, syntaxErrors);
                    syntaxErrors.forward(compilationMessageCollector());
                    if (report.isHasErrors()) {
                        parsed.add(ParseError.build(KotlinParser.this, kotlinSource.getInput(), relativeTo, ctx, new KotlinSyntaxException(syntaxErrors)));
                        continue;
                    }

                    PsiElementAssociations associations;
                    if (firSession != null && kotlinSource.getFirFile() != null) {
                        KotlinTypeMapping typeMapping = new KotlinTypeMapping(firSession, kotlinSource.getFirFile(), typeFactory,
                                sourcePaths);
                        associations = new PsiElementAssociations(typeMapping, kotlinSource.getFirFile());
                        associations.initialize();
                    } else {
                        associations = new PsiElementAssociations(null, null);
                    }
                    KotlinTreeParserVisitor psiParser = new KotlinTreeParserVisitor(kotlinSource, associations, styles, relativeTo, ctx);
                    SourceFile cu = psiParser.parse();

                    parsingListener.parsed(kotlinSource.getInput(), cu);
                    parsed.add(requirePrintEqualsInput(cu, kotlinSource.getInput(), relativeTo, ctx));
                } catch (Throwable t) {
                    ctx.getOnError().accept(t);
                    parsed.add(ParseError.build(this, kotlinSource.getInput(), relativeTo, ctx, t));
                }
            }
        } catch (Throwable t) {
            return acceptedInputs.stream()
                    .filter(input -> !dependsOnPaths.contains(input.getRelativePath(relativeTo)))
                    .map(input -> ParseError.build(this, input, relativeTo, ctx, t));
        } finally {
            Disposer.dispose(disposable);
        }

        return parsed.stream()
                .filter(source -> !dependsOnPaths.contains(source.getSourcePath()));
    }

    @Override
    public boolean accept(Path path) {
        String p = path.toString();
        return p.endsWith(".kt") || p.endsWith(".kts");
    }

    @Override
    public KotlinParser reset() {
        typeCache.clear();
        return this;
    }

    @Override
    public Path sourcePathFromSourceText(Path prefix, String sourceCode) {
        return prefix.resolve(isKotlinScript ? "openRewriteFile.kts" : "openRewriteFile.kt");
    }

    public static Builder builder() {
        return new Builder();
    }

    public static Builder builder(Builder base) {
        return new Builder(base);
    }

    @SuppressWarnings("unused")
    public static class Builder extends Parser.Builder {
        @Nullable
        private Collection<String> artifactNames = emptyList();

        @Nullable
        private Collection<Path> classpath = emptyList();

        private List<Input> dependsOn = emptyList();
        private JavaTypeCache typeCache = new JavaTypeCache();
        private boolean typeCacheConfigured;

        @Nullable
        private JavaTypeFactory typeFactory;

        private boolean logCompilationWarningsAndErrors;
        private boolean typeAttribution = true;
        private List<NamedStyles> styles = new ArrayList<>();
        private String moduleName = "main";
        private KotlinLanguageLevel languageLevel = KotlinLanguageLevel.KOTLIN_2_2;
        private boolean isKotlinScript = false;
        private List<String> scriptImplicitReceivers = emptyList();
        private List<String> scriptDefaultImports = emptyList();
        private List<String> samWithReceiverAnnotations = emptyList();

        public Builder() {
            super(K.CompilationUnit.class);
        }

        public Builder(Builder base) {
            super(K.CompilationUnit.class);
            this.artifactNames = base.artifactNames;
            this.classpath = base.classpath;
            this.dependsOn = base.dependsOn;
            this.typeCache = base.typeCache;
            this.typeCacheConfigured = base.typeCacheConfigured;
            this.typeFactory = base.typeFactory;
            this.logCompilationWarningsAndErrors = base.logCompilationWarningsAndErrors;
            this.typeAttribution = base.typeAttribution;
            this.styles.addAll(base.styles);
            this.moduleName = base.moduleName;
            this.languageLevel = base.languageLevel;
            this.isKotlinScript = base.isKotlinScript;
            this.scriptImplicitReceivers = base.scriptImplicitReceivers;
            this.scriptDefaultImports = base.scriptDefaultImports;
            this.samWithReceiverAnnotations = base.samWithReceiverAnnotations;
        }

        public Builder logCompilationWarningsAndErrors(boolean logCompilationWarningsAndErrors) {
            this.logCompilationWarningsAndErrors = logCompilationWarningsAndErrors;
            return this;
        }

        /**
         * When false, Kotlin stops right after PSI syntax parsing and skips FIR session setup
         * and type resolution, leaving expressions and declarations untyped.
         */
        public Builder typeAttribution(boolean typeAttribution) {
            this.typeAttribution = typeAttribution;
            return this;
        }

        public Builder isKotlinScript(boolean isKotlinScript) {
            this.isKotlinScript = isKotlinScript;
            return this;
        }

        public Builder scriptImplicitReceivers(String... fqns) {
            this.scriptImplicitReceivers = Arrays.asList(fqns);
            return this;
        }

        public Builder scriptDefaultImports(String... packages) {
            this.scriptDefaultImports = Arrays.asList(packages);
            return this;
        }

        /**
         * Annotations, by fully qualified name, of the Java SAM interfaces that take a lambda with the SAM's first
         * parameter as its receiver instead of as {@code it}, as the Kotlin compiler's sam-with-receiver plugin does.
         */
        public Builder samWithReceiverAnnotations(String... fqns) {
            this.samWithReceiverAnnotations = Arrays.asList(fqns);
            return this;
        }

        public Builder classpath(Collection<Path> classpath) {
            this.artifactNames = null;
            this.classpath = classpath;
            return this;
        }

        public Builder classpath(String... artifactNames) {
            this.artifactNames = Arrays.asList(artifactNames);
            this.classpath = null;
            return this;
        }

        public Builder classpathFromResources(ExecutionContext ctx, String... classpath) {
            this.artifactNames = null;
            this.classpath = JavaParser.dependenciesFromResources(ctx, classpath);
            return this;
        }

        /**
         * This is an internal API which is subject to removal or change.
         */
        public Builder addClasspathEntry(Path entry) {
            if (classpath == null) {
                resolvedClasspath();
            }
            if (classpath == null || classpath.isEmpty()) {
                classpath = singletonList(entry);
            } else if (!classpath.contains(entry)) {
                classpath = new ArrayList<>(classpath);
                classpath.add(entry);
            }
            return this;
        }

        public Builder dependsOn(@Language("kotlin") String... inputsAsStrings) {
            this.dependsOn = Arrays.stream(inputsAsStrings)
                    .map(input -> Input.fromString(determinePath(input), input))
                    .collect(toList());
            return this;
        }

        /**
         * @deprecated Configure a {@link JavaTypeFactory} via {@link #typeFactory} instead.
         * The cache becomes an implementation
         * detail of the default {@link org.openrewrite.java.internal.DefaultJavaTypeFactory}.
         */
        @Deprecated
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

        public Builder moduleName(String moduleName) {
            this.moduleName = moduleName;
            return this;
        }

        public Builder languageLevel(KotlinLanguageLevel languageLevel) {
            this.languageLevel = languageLevel;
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
        public KotlinParser build() {
            Collection<Path> cp = resolvedClasspath();
            typeCache = HashMapJavaTypeCache.forParser(typeCache, typeCacheConfigured || typeFactory != null);
            JavaTypeFactory factory = typeFactory;
            if (factory == null) {
                factory = new DefaultJavaTypeFactory(typeCache);
            }
            return new KotlinParser(cp, dependsOn, styles, logCompilationWarningsAndErrors, typeAttribution, typeCache, factory, moduleName, languageLevel, isKotlinScript, scriptImplicitReceivers, scriptDefaultImports, samWithReceiverAnnotations);
        }

        @Override
        public String getDslName() {
            return "kotlin";
        }

        @Override
        public KotlinParser.Builder clone() {
            KotlinParser.Builder clone = (KotlinParser.Builder) super.clone();
            clone.typeCache = this.typeCache.clone();
            clone.styles = new ArrayList<>(this.styles);
            return clone;
        }
    }

    public CompiledSource parse(List<Parser.Input> sources, Disposable disposable, ExecutionContext ctx) {
        CompilerConfiguration compilerConfiguration = compilerConfiguration();
        if (typeAttribution) {
            configureJvmRoots(compilerConfiguration);
        }

        KotlinCoreEnvironment environment = KotlinCoreEnvironment.createForProduction(
                disposable,
                compilerConfiguration,
                EnvironmentConfigFiles.JVM_CONFIG_FILES);

        ExtensionStorage extensionsStorage = requireNonNull(getExtensionsStorage(compilerConfiguration), "extensions storage was not set in compilerConfiguration()");

        registerInProject(extensionsStorage, environment.getProject(), ext -> "Failed to register " + ext);

        List<KtFile> ktFiles = new ArrayList<>(sources.size());
        List<KotlinSource> kotlinSources = new ArrayList<>(sources.size());

        for (int i = 0; i < sources.size(); i++) {
            Parser.Input source = sources.get(i);
            String fileName = buildFilename(source, i);

            String sourceText = source.getSource(ctx).readFully();
            List<Integer> cRLFLocations = getCRLFLocations(sourceText);

            VirtualFile vFile = new LightVirtualFile(fileName, KotlinFileType.INSTANCE, StringUtilRt.convertLineSeparators(sourceText));
            final FileViewProvider fileViewProvider = new SingleRootFileViewProvider(
                    PsiManager.getInstance(environment.getProject()),
                    vFile
            );
            KtFile file = (KtFile) fileViewProvider.getPsi(KotlinLanguage.INSTANCE);
            assert file != null;
            ktFiles.add(file);
            kotlinSources.add(new KotlinSource(source, file, cRLFLocations));
        }

        if (!typeAttribution) {
            return new CompiledSource(null, kotlinSources);
        }

        // As VfsBasedProjectEnvironment.psiSearchScope(JvmClasspath.ProjectLibraries) builds it, but kept to recognize below
        GlobalSearchScope librariesScope = ProjectScope.getLibrariesScope(environment.getProject());
        GlobalSearchScope classpathRootsFirst = new ClasspathRootsFirstScope(librariesScope,
                classpathRoots(environment, compilerConfiguration));
        VfsBasedProjectEnvironment projectEnvironment = new VfsBasedProjectEnvironment(
                environment.getProject(),
                VirtualFileManager.getInstance().getFileSystem(StandardFileSystems.FILE_PROTOCOL),
                scope -> environment.createPackagePartProvider(scope == librariesScope ? classpathRootsFirst : scope));

        JvmClasspath libraryScope = new JvmClasspath.ProjectLibraries();

        Name name = Name.identifier(moduleName);
        DependencyListForCliModule libraryList = JvmFrontendPipelinePhase.INSTANCE.createLibraryListForJvm(
                moduleName,
                compilerConfiguration,
                compilerConfiguration.get(JVMConfigurationKeys.FRIEND_PATHS, emptyList())
        );

        FirSession firSession = JvmFrontendPipelinePhase.INSTANCE
                .prepareJvmSessions(
                        ktFiles,
                        name,
                        compilerConfiguration,
                        projectEnvironment,
                        libraryScope,
                        libraryList,
                        ktFile -> false,
                        KtFile::isScript,
                        (ktFile, mn) -> true,
                        null
                )
                .stream()
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Unable to create FirSession"))
                .getSession();

        List<FirFile> rawFir = FirUtilsKt.buildFirFromKtFiles(firSession, ktFiles);
        Pair<ScopeSession, List<FirFile>> result = AnalyseKt.runResolution(firSession, rawFir);
        assert kotlinSources.size() == result.getSecond().size();
        for (int i = 0; i < kotlinSources.size(); i++) {
            kotlinSources.get(i).setFirFile(result.getSecond().get(i));
        }

        // FIR-to-IR conversion is intentionally omitted here. In Kotlin 2.3.0+ the pipeline
        // clears FIR bodies (via FirDeclarationsContentCleaner) as a memory optimization after
        // converting to IR, which breaks downstream PSI/FIR association lookups that our parser
        // relies on. Only disabled test classes currently consume the IR form, so we skip it.

        return new CompiledSource(firSession, kotlinSources);

    }

    private void configureJvmRoots(CompilerConfiguration compilerConfiguration) {
        if (classpath != null) {
            for (Path path : classpath) {
                File file;
                try {
                    file = path.toFile();
                } catch (UnsupportedOperationException ex) {
                    continue;
                }
                addJvmClasspathRoot(compilerConfiguration, file);
            }
        }
        addJvmClasspathRoot(compilerConfiguration, PathUtil.getResourcePathForClass(AnnotationTarget.class));

        K2JVMCompilerArguments arguments = new K2JVMCompilerArguments();
        configureJdkHome(compilerConfiguration, arguments);
        configureJavaModulesContentRoots(compilerConfiguration, arguments);
        configureAdvancedJvmOptions(compilerConfiguration, arguments);
        configureContentRootsFromClassPath(compilerConfiguration, arguments);
        configureJdkClasspathRoots(compilerConfiguration);
    }

    /**
     * The jar roots of the classpath, as the environment resolved them: its jar file system hands out one
     * {@link VirtualFile} per jar.
     */
    private static Set<VirtualFile> classpathRoots(KotlinCoreEnvironment environment, CompilerConfiguration configuration) {
        VirtualFileSystem jars = environment.getProjectEnvironment().getJarFileSystem();
        Set<VirtualFile> roots = new HashSet<>();
        for (File file : getJvmClasspathRoots(configuration)) {
            if (file.isFile()) {
                VirtualFile root = jars.findFileByPath(file + URLUtil.JAR_SEPARATOR);
                if (root != null) {
                    roots.add(root);
                }
            }
        }
        return roots;
    }

    /**
     * The libraries scope, answering for a classpath root without asking it. Building a package part provider asks
     * whether each classpath root is in the libraries scope, which compares it with every library root in turn, so
     * the classpath is compared with itself on every parse. On a large classpath that is most of the time it takes
     * to parse a small source set. A classpath root is a library root, so it is looked up in a set instead, and
     * anything else is left to the libraries scope.
     */
    private static class ClasspathRootsFirstScope extends DelegatingGlobalSearchScope {
        private final Set<VirtualFile> classpathRoots;

        ClasspathRootsFirstScope(GlobalSearchScope librariesScope, Set<VirtualFile> classpathRoots) {
            super(librariesScope);
            this.classpathRoots = classpathRoots;
        }

        @Override
        public boolean contains(VirtualFile file) {
            return classpathRoots.contains(file) || super.contains(file);
        }
    }

    private static class KotlinSyntaxException extends RuntimeException {
        KotlinSyntaxException(MessageCollectorImpl syntaxErrors) {
            super(syntaxErrors.getErrors().stream()
                    .map(error -> PLAIN_FULL_PATHS.render(error.getSeverity(), error.getMessage(), error.getLocation()))
                    .collect(joining("\n")));
        }
    }

    private static String buildFilename(Input source, int index) {
        Path path = source.getPath();
        String fileName = String.valueOf(path.getFileName());
        if ("openRewriteFile.kt".equals(fileName)) {
            return path.resolveSibling("openRewriteFile" + index + ".kt").toString();
        } else if ("openRewriteFile.kts".equals(fileName)) {
            return path.resolveSibling("openRewriteFile" + index + ".kts").toString();
        } else {
            return path.toString();
        }
    }

    public enum KotlinLanguageLevel {
        KOTLIN_1_0,
        KOTLIN_1_1,
        KOTLIN_1_2,
        KOTLIN_1_3,
        KOTLIN_1_4,
        KOTLIN_1_5,
        KOTLIN_1_6,
        KOTLIN_1_7,
        KOTLIN_1_8,
        KOTLIN_1_9,
        KOTLIN_2_0,
        KOTLIN_2_1,
        KOTLIN_2_2,
        KOTLIN_2_3,
        KOTLIN_2_4,
        KOTLIN_2_5
    }

    private MessageCollector compilationMessageCollector() {
        return logCompilationWarningsAndErrors ?
                new PrintingMessageCollector(System.err, PLAIN_FULL_PATHS, true) :
                MessageCollector.Companion.getNONE();
    }

    private CompilerConfiguration compilerConfiguration() {
        CompilerConfiguration compilerConfiguration = new CompilerConfiguration();

        compilerConfiguration.put(CommonConfigurationKeys.MODULE_NAME, moduleName);
        compilerConfiguration.put(MESSAGE_COLLECTOR_KEY, compilationMessageCollector());

        compilerConfiguration.put(LANGUAGE_VERSION_SETTINGS, new LanguageVersionSettingsImpl(
                getLanguageVersion(languageLevel),
                getApiVersion(languageLevel),
                emptyMap(),
                experimentalFeatures(languageLevel)));

        compilerConfiguration.put(USE_FIR, true);
        compilerConfiguration.put(ALLOW_ANY_SCRIPTS_IN_SOURCE_ROOTS, true);
        compilerConfiguration.put(INCREMENTAL_COMPILATION, true);

        List<CompilerPluginRegistrar> registrars = new ArrayList<>(2);
        if (!scriptImplicitReceivers.isEmpty() || !scriptDefaultImports.isEmpty()) {
            registrars.add(new ScriptCompilerPlugin(scriptImplicitReceivers, scriptDefaultImports));
        }
        if (!samWithReceiverAnnotations.isEmpty()) {
            registrars.add(new SamWithReceiverCompilerPlugin(samWithReceiverAnnotations));
        }
        if (!registrars.isEmpty()) {
            compilerConfiguration.put(CompilerPluginRegistrar.Companion.getCOMPILER_PLUGIN_REGISTRARS(), registrars);
        }

        if (typeAttribution) {
            addJvmSdkRoots(compilerConfiguration, PathUtil.getJdkClassesRootsFromCurrentJre());
        }

        addExtensionStorage(compilerConfiguration);

        return compilerConfiguration;
    }

    /// Opt-in features that only add syntax, so enabling them types code that would otherwise not compile and
    /// cannot change the meaning of code that already does. `EnableNameBasedDestructuringShortForm` stays off
    /// because it makes `val (a, b) = p` bind by name instead of by position.
    private static Map<LanguageFeature, LanguageFeature.State> experimentalFeatures(KotlinLanguageLevel languageLevel) {
        if (languageLevel.compareTo(KotlinLanguageLevel.KOTLIN_2_5) < 0) {
            return emptyMap();
        }
        Map<LanguageFeature, LanguageFeature.State> features = new EnumMap<>(LanguageFeature.class);
        features.put(LanguageFeature.CompanionExtensions, LanguageFeature.State.ENABLED);
        features.put(LanguageFeature.FullValueClasses, LanguageFeature.State.ENABLED);
        return features;
    }

    private static void addExtensionStorage(CompilerConfiguration compilerConfiguration) {
        ExtensionStorage extensionStorage = new ExtensionStorage();
        List<CompilerPluginRegistrar> registrars = compilerConfiguration.getList(CompilerPluginRegistrar.Companion.getCOMPILER_PLUGIN_REGISTRARS());
        for (CompilerPluginRegistrar registrar : registrars) {
            registrar.registerExtensions(extensionStorage, compilerConfiguration);
        }
        setExtensionsStorage(compilerConfiguration, extensionStorage);
        setDiagnosticFactoriesStorage(compilerConfiguration, new KtRegisteredDiagnosticFactoriesStorage());
    }

    private LanguageVersion getLanguageVersion(KotlinLanguageLevel languageLevel) {
        switch (languageLevel) {
            case KOTLIN_1_0:
                return LanguageVersion.KOTLIN_1_0;
            case KOTLIN_1_1:
                return LanguageVersion.KOTLIN_1_1;
            case KOTLIN_1_2:
                return LanguageVersion.KOTLIN_1_2;
            case KOTLIN_1_3:
                return LanguageVersion.KOTLIN_1_3;
            case KOTLIN_1_4:
                return LanguageVersion.KOTLIN_1_4;
            case KOTLIN_1_5:
                return LanguageVersion.KOTLIN_1_5;
            case KOTLIN_1_6:
                return LanguageVersion.KOTLIN_1_6;
            case KOTLIN_1_7:
                return LanguageVersion.KOTLIN_1_7;
            case KOTLIN_1_8:
                return LanguageVersion.KOTLIN_1_8;
            case KOTLIN_1_9:
                return LanguageVersion.KOTLIN_1_9;
            case KOTLIN_2_0:
                return LanguageVersion.KOTLIN_2_0;
            case KOTLIN_2_1:
                return LanguageVersion.KOTLIN_2_1;
            case KOTLIN_2_2:
                return LanguageVersion.KOTLIN_2_2;
            case KOTLIN_2_3:
                return LanguageVersion.KOTLIN_2_3;
            case KOTLIN_2_4:
                return LanguageVersion.KOTLIN_2_4;
            case KOTLIN_2_5:
                return LanguageVersion.KOTLIN_2_5;
            default:
                throw new IllegalArgumentException("Unknown language level: " + languageLevel);
        }
    }

    private ApiVersion getApiVersion(KotlinLanguageLevel languageLevel) {
        switch (languageLevel) {
            case KOTLIN_1_0:
                return ApiVersion.KOTLIN_1_0;
            case KOTLIN_1_1:
                return ApiVersion.KOTLIN_1_1;
            case KOTLIN_1_2:
                return ApiVersion.KOTLIN_1_2;
            case KOTLIN_1_3:
                return ApiVersion.KOTLIN_1_3;
            case KOTLIN_1_4:
                return ApiVersion.KOTLIN_1_4;
            case KOTLIN_1_5:
                return ApiVersion.KOTLIN_1_5;
            case KOTLIN_1_6:
                return ApiVersion.KOTLIN_1_6;
            case KOTLIN_1_7:
                return ApiVersion.KOTLIN_1_7;
            case KOTLIN_1_8:
                return ApiVersion.KOTLIN_1_8;
            case KOTLIN_1_9:
                return ApiVersion.KOTLIN_1_9;
            case KOTLIN_2_0:
                return ApiVersion.KOTLIN_2_0;
            case KOTLIN_2_1:
                return ApiVersion.KOTLIN_2_1;
            case KOTLIN_2_2:
                return ApiVersion.KOTLIN_2_2;
            case KOTLIN_2_3:
                return ApiVersion.KOTLIN_2_3;
            case KOTLIN_2_4:
                return ApiVersion.KOTLIN_2_4;
            case KOTLIN_2_5:
                return ApiVersion.KOTLIN_2_5;
            default:
                throw new IllegalArgumentException("Unknown language level: " + languageLevel);
        }
    }

    private List<Integer> getCRLFLocations(String source) {
        if (source.isEmpty()) {
            return emptyList();
        }
        List<Integer> cRLFIndices = new ArrayList<>();
        int pos = 0;
        for (int i = 0; i < source.length(); i++) {
            char currentChar = source.charAt(i);
            if (currentChar == '\r') {
                // Check if the next character is '\n' (CRLF)
                if (i + 1 < source.length() && source.charAt(i + 1) == '\n') {
                    cRLFIndices.add(pos);
                    i++; // Skip the next character ('\n')
                }
            }
            pos++;
        }

        return cRLFIndices;
    }

    static class SourcePathFromSourceTextResolver {
        private static final Pattern packagePattern = Pattern.compile("^package\\s+(\\S+)");
        private static final Pattern classPattern = Pattern.compile("(class|interface|data class|enum class)\\s*(<[^>]*>)?\\s+(\\w+)");
        private static final Pattern publicClassPattern = Pattern.compile("public\\s+" + classPattern.pattern());

        private static Optional<String> matchClassPattern(Pattern pattern, String source) {
            Matcher classMatcher = pattern.matcher(source);
            if (classMatcher.find()) {
                return Optional.of(classMatcher.group(3));
            }
            return Optional.empty();
        }

        static Path determinePath(String sourceCode) {
            String className = matchClassPattern(publicClassPattern, sourceCode)
                    .orElseGet(() -> matchClassPattern(classPattern, sourceCode)
                            .orElse(Long.toString(System.nanoTime())));
            Matcher packageMatcher = packagePattern.matcher(sourceCode);
            String pkg = packageMatcher.find() ? packageMatcher.group(1).replace('.', '/') + "/" : "";
            return Paths.get(pkg, className + ".kt");
        }
    }
}
