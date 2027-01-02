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
package org.openrewrite.java.isolated;

import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Symtab;
import com.sun.tools.javac.comp.*;
import com.sun.tools.javac.file.JavacFileManager;
import com.sun.tools.javac.main.JavaCompiler;
import com.sun.tools.javac.main.Option;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.util.Context;
import com.sun.tools.javac.util.JCDiagnostic;
import com.sun.tools.javac.util.Log;
import com.sun.tools.javac.util.Options;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import lombok.Getter;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.MetricsHelper;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.JavaParsingException;
import org.openrewrite.java.internal.DefaultJavaTypeFactory;
import org.openrewrite.java.internal.JavaTypeCache;
import org.openrewrite.java.internal.parser.ClasspathJarIndex;
import org.openrewrite.java.internal.JavaTypeFactory;
import org.openrewrite.java.internal.SourcepathLombok;
import org.openrewrite.java.lombok.LombokSupport;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Space;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.tree.ParseError;
import org.openrewrite.tree.ParsingEventListener;
import org.openrewrite.tree.ParsingExecutionContextView;
import org.slf4j.LoggerFactory;

import javax.annotation.processing.Processor;
import javax.tools.*;
import java.io.*;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static java.util.Collections.emptyList;
import static java.util.stream.Collectors.toList;

/**
 * This parser is NOT thread-safe, as the OpenJDK parser maintains in-memory caches in static state.
 */
@NullMarked
public class ReloadableJava11Parser implements JavaParser {
    private final JavaTypeCache typeCache;
    private final JavaTypeFactory typeFactory;

    @Nullable
    private Collection<Path> classpath;

    @Nullable
    private final Collection<Input> dependsOn;

    private final ByteArrayCapableJavacFileManager pfm;
    private final Context context;
    private final JavaCompiler compiler;
    private final ResettableLog compilerLog;
    private final Collection<NamedStyles> styles;
    private final List<Processor> annotationProcessors;
    private final boolean typeAttribution;

    /**
     * Builds a parser like this one, with a javac context of its own, for an attempt at a parse whose sourcepath may
     * hold classes that use Lombok.
     */
    private final java.util.function.@Nullable Supplier<ReloadableJava11Parser> attempts;

    private ReloadableJava11Parser(
            boolean logCompilationWarningsAndErrors,
            boolean typeAttribution,
            @Nullable Collection<Path> classpath,
            Collection<byte[]> classBytesClasspath,
            @Nullable Collection<Input> dependsOn,
            @Nullable Collection<Path> sourcepath,
            Charset charset,
            Collection<NamedStyles> styles,
            JavaTypeCache typeCache,
            @Nullable JavaTypeFactory typeFactory) {
        this(logCompilationWarningsAndErrors, typeAttribution, classpath, classBytesClasspath, dependsOn, sourcepath, charset, styles, typeCache, typeFactory, false);
    }

    private ReloadableJava11Parser(
            boolean logCompilationWarningsAndErrors,
            boolean typeAttribution,
            @Nullable Collection<Path> classpath,
            Collection<byte[]> classBytesClasspath,
            @Nullable Collection<Input> dependsOn,
            @Nullable Collection<Path> sourcepath,
            Charset charset,
            Collection<NamedStyles> styles,
            JavaTypeCache typeCache,
            @Nullable JavaTypeFactory typeFactory,
            boolean attempt) {
        this.classpath = classpath;
        this.dependsOn = dependsOn;
        this.styles = styles;
        this.typeAttribution = typeAttribution;
        this.typeCache = typeCache;
        this.typeFactory = typeFactory != null ? typeFactory : new DefaultJavaTypeFactory(typeCache);
        JavaTypeFactory sharedFactory = this.typeFactory;
        this.attempts = attempt || sourcepath == null || sourcepath.isEmpty() || !SourcepathLombok.anyUsesLombok(sourcepath) ? null :
                () -> new ReloadableJava11Parser(logCompilationWarningsAndErrors, typeAttribution, classpath, classBytesClasspath, dependsOn, sourcepath, charset, styles, typeCache, sharedFactory, true);

        this.context = new Context();
        this.compilerLog = new ResettableLog(context);
        this.pfm = new ByteArrayCapableJavacFileManager(context, true, charset, classBytesClasspath);
        try {
            // Dependency jars supply bytecode; source dependencies arrive through dependsOn or the sourcepath.
            pfm.setLocationFromPaths(StandardLocation.SOURCE_PATH, sourcepath == null ? java.util.Collections.emptyList() : sourcepath);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        // otherwise, consecutive string literals in binary expressions are concatenated by the parser, losing the original
        // structure of the expression!
        Options.instance(context).put("allowStringFolding", "false");
        Options.instance(context).put("compilePolicy", "attr");

        // JavaCompiler line 452 (call to ImplicitSourcePolicy.decode(..))
        Options.instance(context).put("-implicit", "none");
        if (sourcepath != null && !sourcepath.isEmpty()) {
            // A class the classpath also holds, such as the source set's own output, is read as its source says.
            Options.instance(context).put("-Xprefer", "source");
        }

        // https://docs.oracle.com/en/java/javacard/3.1/guide/setting-java-compiler-options.html
        Options.instance(context).put("-g", "-g");
        Options.instance(context).put("-proc", "none");
        Options.instance(context).put("-parameters", "true");

        // Ensure type attribution continues despite errors in individual files or nodes.
        // If an error occurs in a single file or node, type attribution should still proceed
        // for all other source files and unaffected nodes within the same file.
        Options.instance(context).put("should-stop.ifError", "GENERATE");

        annotationProcessors = new ArrayList<>(1);
        if (classpath != null && classpath.stream().anyMatch(it -> it.toString().contains("lombok"))) {
            try {
                Processor lombokProcessor = LombokSupport.createLombokProcessor(getClass().getClassLoader());
                if (lombokProcessor != null) {
                    Options.instance(context).put(Option.PROCESSOR, "lombok.launch.AnnotationProcessorHider$AnnotationProcessor");
                    annotationProcessors.add(lombokProcessor);
                }
            } catch (ReflectiveOperationException ignore) {
                // Lombok was not found or could not be initialized
            }
        }

        // MUST be created ahead of compiler construction
        new TimedTodo(context);

        // MUST be created (registered with the context) after pfm and compilerLog
        compiler = new JavaCompiler(context);

        // otherwise, the JavacParser will use EmptyEndPosTable, effectively setting -1 as the end position
        // for every tree element
        compiler.genEndPos = true;

        compiler.keepComments = true;

        // we don't need this, so as a minor performance improvement, omit these compiler features
        compiler.lineDebugInfo = false;

        compilerLog.setWriters(new PrintWriter(new Writer() {
            @Override
            public void write(char[] cbuf, int off, int len) {
                if (logCompilationWarningsAndErrors) {
                    String log = new String(Arrays.copyOfRange(cbuf, off, len));
                    if (!log.isBlank()) {
                        LoggerFactory.getLogger(ReloadableJava11Parser.class).warn(log);
                    }
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        }));

        compileDependencies();
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public Stream<SourceFile> parseInputs(Iterable<Input> sourceFiles, @Nullable Path relativeTo, ExecutionContext ctx) {
        if (attempts == null || !typeAttribution || annotationProcessors.isEmpty()) {
            return map(compile(sourceFiles, ctx, emptyList()), relativeTo, ctx);
        }
        // Lombok processes only inputs, so the sourcepath files that use it and that this parse reaches become inputs
        // too. Each attempt is a javac context of its own, since one that read such a file from the sourcepath has
        // entered its classes without what Lombok generates. An attempt maps its trees into a type factory of its own
        // first, which reaches what mapping reaches, so that the caller's factory never holds such a class's type.
        List<Input> inputs = acceptedInputs(sourceFiles).collect(toList());
        SourcepathLombok.Reach reach = new SourcepathLombok.Reach(inputs);
        while (true) {
            ReloadableJava11Parser attempt = attempts.get();
            List<Input> all = new ArrayList<>(inputs);
            all.addAll(reach.context());
            List<Throwable> failures = new ArrayList<>();
            InMemoryExecutionContext attemptCtx = new InMemoryExecutionContext(failures::add);
            Collection<Diagnostic<? extends JavaFileObject>> errors = ctx.getMessage(JavaParser.COMPILATION_ERRORS);
            List<Diagnostic<? extends JavaFileObject>> attemptErrors = new ArrayList<>();
            if (errors != null) {
                attemptCtx.putMessage(JavaParser.COMPILATION_ERRORS, attemptErrors);
            }
            Boolean shareJarIndex = ctx.getMessage(JavaParser.SHARE_CLASSPATH_JAR_INDEX);
            if (shareJarIndex != null) {
                attemptCtx.putMessage(JavaParser.SHARE_CLASSPATH_JAR_INDEX, shareJarIndex);
            }
            LinkedHashMap<Input, JCTree.JCCompilationUnit> cus = attempt.compile(all, attemptCtx, reach.context());
            attempt.mapIntoScratch(cus, attemptCtx);
            if (reach.grew(attempt.readFromSourcepath())) {
                continue;
            }
            if (errors != null) {
                errors.addAll(attemptErrors);
            }
            failures.forEach(ctx.getOnError());
            return attempt.map(cus, relativeTo, ctx);
        }
    }

    /**
     * Maps every compilation unit into a type factory of its own, for what mapping reaches, and discards the trees.
     */
    private void mapIntoScratch(LinkedHashMap<Input, JCTree.JCCompilationUnit> cus, ExecutionContext ctx) {
        JavaTypeFactory scratch = new DefaultJavaTypeFactory(new JavaTypeCache());
        for (Map.Entry<Input, JCTree.JCCompilationUnit> cu : cus.entrySet()) {
            try {
                new ReloadableJava11ParserVisitor(cu.getKey().getRelativePath(null), cu.getKey().getFileAttributes(),
                        cu.getKey().getSource(ctx), styles, scratch, ctx, context).scan(cu.getValue(), Space.EMPTY);
            } catch (Throwable ignored) {
                // the mapping that counts reports it
            }
        }
    }

    /**
     * The source files javac entered a class from that were not inputs.
     */
    private Set<Path> readFromSourcepath() {
        Set<Path> read = new HashSet<>();
        for (Symbol.ClassSymbol c : Symtab.instance(context).getAllClasses()) {
            if (c.sourcefile != null && c.sourcefile.getKind() == JavaFileObject.Kind.SOURCE &&
                !(c.sourcefile instanceof ReloadableJava11ParserInputFileObject) &&
                c.completer == Symbol.Completer.NULL_COMPLETER &&
                "file".equals(c.sourcefile.toUri().getScheme())) {
                read.add(Paths.get(c.sourcefile.toUri()));
            }
        }
        return read;
    }

    /**
     * @param processOnly inputs that are entered and annotation processed, for the classes the others refer to, but
     *                    neither attributed nor returned
     */
    private LinkedHashMap<Input, JCTree.JCCompilationUnit> compile(Iterable<Input> sourceFiles, ExecutionContext ctx,
                                                                   List<Input> processOnly) {
        compilerLog.compilationErrors = ctx.getMessage(JavaParser.COMPILATION_ERRORS);
        try {
            return parseInputsToCompilerAst(sourceFiles, ctx, processOnly);
        } finally {
            compilerLog.compilationErrors = null;
        }
    }

    private Stream<SourceFile> map(LinkedHashMap<Input, JCTree.JCCompilationUnit> cus, @Nullable Path relativeTo,
                                   ExecutionContext ctx) {
        ParsingEventListener parsingListener = ParsingExecutionContextView.view(ctx).getParsingListener();
        return cus.entrySet().stream().map(cuByPath -> {
            Input input = cuByPath.getKey();
            parsingListener.startedParsing(input);
            try {
                ReloadableJava11ParserVisitor parser = new ReloadableJava11ParserVisitor(
                        input.getRelativePath(relativeTo),
                        input.getFileAttributes(),
                        input.getSource(ctx),
                        styles,
                        typeFactory,
                        ctx,
                        context
                );

                J.CompilationUnit cu = (J.CompilationUnit) parser.scan(cuByPath.getValue(), Space.EMPTY);
                cuByPath.setValue(null); // allow memory used by this JCCompilationUnit to be released
                parsingListener.parsed(input, cu);
                return requirePrintEqualsInput(cu, input, relativeTo, ctx);
            } catch (Throwable t) {
                ctx.getOnError().accept(t);
                return ParseError.build(this, input, relativeTo, ctx, t);
            }
        });
    }

    LinkedHashMap<Input, JCTree.JCCompilationUnit> parseInputsToCompilerAst(Iterable<Input> sourceFiles, ExecutionContext ctx) {
        return parseInputsToCompilerAst(sourceFiles, ctx, emptyList());
    }

    private LinkedHashMap<Input, JCTree.JCCompilationUnit> parseInputsToCompilerAst(Iterable<Input> sourceFiles, ExecutionContext ctx,
                                                                                    List<Input> processOnly) {
        if (classpath != null) { // override classpath
            // Lombok is expected to replace the file manager with its own, so we need to check for that
            if (context.get(JavaFileManager.class) != pfm && (annotationProcessors.isEmpty() || !(context.get(JavaFileManager.class) instanceof ForwardingJavaFileManager))) {
                throw new IllegalStateException("JavaFileManager has been forked unexpectedly");
            }

            try {
                pfm.setClasspath(new ArrayList<>(classpath),
                        Boolean.TRUE.equals(ctx.getMessage(JavaParser.SHARE_CLASSPATH_JAR_INDEX)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        LinkedHashMap<Input, JCTree.JCCompilationUnit> cus = new LinkedHashMap<>();
        List<ReloadableJava11ParserInputFileObject> inputFileObjects = acceptedInputs(sourceFiles)
                .map(input -> new ReloadableJava11ParserInputFileObject(input, ctx))
                .collect(toList());
        if (!annotationProcessors.isEmpty()) {
            compiler.initProcessAnnotations(annotationProcessors, inputFileObjects, emptyList());
        }
        try {
            //noinspection unchecked
            com.sun.tools.javac.util.List<JCTree.JCCompilationUnit> jcCompilationUnits = compiler.parseFiles((List<JavaFileObject>) (List<?>) inputFileObjects);
            for (int i = 0; i < inputFileObjects.size(); i++) {
                cus.put(inputFileObjects.get(i).getInput(), jcCompilationUnits.get(i));
            }
            // `module-info.java` is never parsed, so a module declaration here is in a misnamed file. Entering it
            // would place every other source in that module, where types on the classpath are not visible.
            com.sun.tools.javac.util.List<JCTree.JCCompilationUnit> enteredUnits = com.sun.tools.javac.util.List.from(
                    jcCompilationUnits.stream().filter(cu -> cu.getModuleDecl() == null).collect(toList()));
            try {
                initModules(enteredUnits);
                enterAll(enteredUnits);

                // For some reason this is necessary in JDK 9+, where the internal block counter that
                // annotationsBlocked() tests against remains >0 after attribution.
                Annotate annotate = Annotate.instance(context);
                while (annotate.annotationsBlocked()) {
                    annotate.unblockAnnotations(); // also flushes once unblocked
                }
                if (!annotationProcessors.isEmpty()) {
                    compiler.processAnnotations(enteredUnits, emptyList());
                }
            } catch (Throwable t) {
                handleParsingException(ctx, t);
            }

            if (!typeAttribution) {
                compiler.todo.clear();
            }
            if (!processOnly.isEmpty()) {
                Set<Input> contextInputs = Collections.newSetFromMap(new IdentityHashMap<>());
                contextInputs.addAll(processOnly);
                List<Env<AttrContext>> attribute = new ArrayList<>();
                while (!compiler.todo.isEmpty()) {
                    Env<AttrContext> env = compiler.todo.remove();
                    if (!(env.toplevel.sourcefile instanceof ReloadableJava11ParserInputFileObject &&
                          contextInputs.contains(((ReloadableJava11ParserInputFileObject) env.toplevel.sourcefile).getInput()))) {
                        attribute.add(env);
                    }
                }
                attribute.forEach(compiler.todo::offer);
                cus.keySet().removeIf(contextInputs::contains);
            }
            while (!compiler.todo.isEmpty()) {
                try {
                    if (compilerLog.compilationErrors == null) {
                        compiler.attribute(compiler.todo);
                    } else {
                        // javac reports some errors, such as an unreported exception, as it analyzes the flow
                        compiler.flow(compiler.attribute(compiler.todo));
                    }
                } catch (Throwable t) {
                    handleParsingException(ctx, t);
                }
            }
        } catch (IllegalStateException e) {
            if ("endPosTable already set".equals(e.getMessage())) {
                throw new IllegalStateException(
                        "Call reset() on JavaParser before parsing another set of source files that " +
                                "have some of the same fully qualified names.", e);
            }
            throw e;
        }
        return cus;
    }

    private void handleParsingException(ExecutionContext ctx, Throwable t) {
        // when symbol entering fails on problems like missing types, attribution can often times proceed
        // unhindered, but it sometimes cannot (so attribution is always best-effort in the presence of errors)
        ctx.getOnError().accept(new JavaParsingException("Failed symbol entering or attribution", t));
    }

    @Override
    public ReloadableJava11Parser reset() {
        typeCache.clear();
        compilerLog.reset();
        pfm.flush();
        Check.instance(context).newRound();
        Annotate.instance(context).newRound();
        Enter.instance(context).newRound();
        Modules.instance(context).newRound();
        compileDependencies();
        return this;
    }

    @Override
    public JavaParser reset(Collection<URI> uris) {
        if (!uris.isEmpty()) {
            compilerLog.reset(uris);
        }
        pfm.flush();
        Check.instance(context).newRound();
        Annotate.instance(context).newRound();
        Enter.instance(context).newRound();
        Modules.instance(context).newRound();
        return this;
    }

    @Override
    public void setClasspath(Collection<Path> classpath) {
        this.classpath = classpath;
    }

    private void compileDependencies() {
        if (dependsOn != null) {
            InMemoryExecutionContext ctx = new InMemoryExecutionContext();
            ctx.putMessage("org.openrewrite.java.skipSourceSetMarker", true);
            parseInputs(dependsOn, null, ctx);
        }
        Modules.instance(context).newRound();
    }

    /**
     * Initialize modules
     */
    private void initModules(Collection<JCTree.JCCompilationUnit> cus) {
        Modules modules = Modules.instance(context);
        // Creating a new round is necessary for multiple pass parsing, where we want to keep the symbol table from a
        // previous parse intact
        modules.newRound();
        modules.initModules(com.sun.tools.javac.util.List.from(cus));
    }

    /**
     * Enter symbol definitions into each compilation unit's scope
     */
    private void enterAll(Collection<JCTree.JCCompilationUnit> cus) {
        Enter enter = Enter.instance(context);
        com.sun.tools.javac.util.List<JCTree.JCCompilationUnit> compilationUnits = com.sun.tools.javac.util.List.from(
                cus.toArray(JCTree.JCCompilationUnit[]::new));
        enter.main(compilationUnits);
    }

    private static class ResettableLog extends Log {
        @Nullable Collection<Diagnostic<? extends JavaFileObject>> compilationErrors;

        protected ResettableLog(Context context) {
            super(context);
            // Installed first, it stays below the handlers that javac installs and removes, which pass on the
            // errors of code that javac keeps and discard those of an attribution it only tries.
            new DiagnosticHandler() {
                {
                    install(ResettableLog.this);
                }

                @Override
                public void report(JCDiagnostic diagnostic) {
                    if (compilationErrors != null && diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                        compilationErrors.add(diagnostic);
                    }
                    prev.report(diagnostic);
                }
            };
        }

        public void reset() {
            sourceMap.clear();
        }

        public void reset(Collection<URI> uris) {
            sourceMap.keySet().removeIf(f -> uris.contains(f.toUri()));
        }
    }

    private static class TimedTodo extends Todo {

        private Timer.@Nullable Sample sample;

        private TimedTodo(Context context) {
            super(context);
        }

        @Override
        public boolean isEmpty() {
            if (sample != null) {
                sample.stop(MetricsHelper.successTags(
                                Timer.builder("rewrite.parse")
                                        .description("The time spent by the JDK in type attributing the source file")
                                        .tag("file.type", "Java")
                                        .tag("step", "(2) Type attribution"))
                        .register(Metrics.globalRegistry));
            }
            return super.isEmpty();
        }

        @Override
        public Env<AttrContext> remove() {
            this.sample = Timer.start();
            return super.remove();
        }
    }

    public static class Builder extends JavaParser.Builder<ReloadableJava11Parser, Builder> {
        @Override
        public ReloadableJava11Parser build() {
            return new ReloadableJava11Parser(logCompilationWarningsAndErrors, typeAttribution, resolvedClasspath(), classBytesClasspath, dependsOn, sourcepath, charset, styles, resolvedTypeCache(), javaTypeFactory);
        }
    }

    private static class ByteArrayCapableJavacFileManager extends JavacFileManager {
        private final List<PackageAwareJavaFileObject> classByteClasspath;
        private List<ClasspathJarIndex> indexedJars = emptyList();

        public ByteArrayCapableJavacFileManager(Context context,
                                                boolean register,
                                                Charset charset,
                                                Collection<byte[]> classByteClasspath) {
            super(context, register, charset);
            this.classByteClasspath = classByteClasspath.stream()
                    .map(PackageAwareJavaFileObject::new)
                    .collect(toList());
        }

        void setClasspath(List<Path> classpath, boolean shareJarIndex) throws IOException {
            indexedJars = shareJarIndex ? ClasspathJarIndex.indexTrailingJars(classpath) : emptyList();
            List<Path> searchedByJavac = classpath.subList(0, classpath.size() - indexedJars.size());
            setLocationFromPaths(StandardLocation.CLASS_PATH, searchedByJavac);
        }

        @Override
        public Iterable<? extends File> getLocation(Location location) {
            Iterable<? extends File> files = super.getLocation(location);
            return StandardLocation.CLASS_PATH == location ? ClasspathJarIndex.location(files, indexedJars) : files;
        }

        @Override
        public String inferBinaryName(Location location, JavaFileObject file) {
            if (file instanceof PackageAwareJavaFileObject) {
                return ((PackageAwareJavaFileObject) file).getClassName();
            }
            String indexed = ClasspathJarIndex.binaryName(file);
            if (indexed != null) {
                return indexed;
            }
            return super.inferBinaryName(location, file);
        }

        @Override
        public @Nullable JavaFileObject getJavaFileForInput(Location location, String className,
                                                            JavaFileObject.Kind kind) throws IOException {
            JavaFileObject file = super.getJavaFileForInput(location, className, kind);
            return file == null && StandardLocation.CLASS_PATH == location ?
                    ClasspathJarIndex.find(indexedJars, className, kind, Charset.forName(getEncodingName())) : file;
        }

        @Override
        public Iterable<JavaFileObject> list(Location location, String packageName, Set<JavaFileObject.Kind> kinds, boolean recurse) throws IOException {
            if (StandardLocation.CLASS_PATH == location) {
                Iterable<JavaFileObject> listed = ClasspathJarIndex.list(
                        super.list(location, packageName, kinds, recurse), indexedJars, packageName, kinds, recurse,
                        Charset.forName(getEncodingName()));
                return Stream.concat(classByteClasspath.stream()
                                .filter(jfo -> jfo.getPackage().equals(packageName)),
                        StreamSupport.stream(listed.spliterator(), false)
                ).collect(toList());
            }
            return super.list(location, packageName, kinds, recurse);
        }
    }

    private static class PackageAwareJavaFileObject extends SimpleJavaFileObject {
        private final String pkg;
        @Getter
        private final String className;
        private final byte[] classBytes;

        private PackageAwareJavaFileObject(byte[] classBytes) {
            super(URI.create("file:///.byteArray"), Kind.CLASS);

            AtomicReference<String> pkgRef = new AtomicReference<>();
            AtomicReference<String> nameRef = new AtomicReference<>();

            ClassReader classReader = new ClassReader(classBytes);
            classReader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                    if (name.contains("/")) {
                        pkgRef.set(name.substring(0, name.lastIndexOf('/'))
                                .replace('/', '.'));
                        nameRef.set(name.substring(name.lastIndexOf('/') + 1));
                    } else {
                        pkgRef.set(name);
                        nameRef.set(name);
                    }
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);

            this.pkg = pkgRef.get();
            this.className = nameRef.get();
            this.classBytes = classBytes;
        }

        public String getPackage() {
            return pkg;
        }

        @Override
        public InputStream openInputStream() {
            return new ByteArrayInputStream(classBytes);
        }
    }
}
