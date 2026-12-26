/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.java.lombok;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.internal.DefaultJavaTypeSignatureBuilder;
import org.openrewrite.java.tree.*;
import org.openrewrite.tree.ParseError;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Compares what rewrite's emulation of Lombok gives the types of a source set with what Lombok gives them.
 * <p>
 * Both compile the sources with the javac of the JDK running the tests, in a process of its own: once with stock
 * Lombok as an annotation processor, and once with {@code -proc:none} and the emulation registered on javac's
 * context. In both a javac plugin, {@link JavacDumpPlugin}, dumps every class the sources declare, with its members
 * as javac's symbols hold them, and the symbol each reference in a method body resolves to, as well as the errors
 * javac reports. The emulation's sources are then also parsed by rewrite's own parser, which must parse and print
 * them back as they were.
 */
public final class LombokEmulationAssertions {
    static final String[] JDK_COMPILER_PACKAGES = {
            "api", "code", "comp", "file", "main", "model", "parser", "processing", "tree", "util"
    };
    private static final Pattern ERROR_COUNT = Pattern.compile("^(\\d+) errors?$", Pattern.MULTILINE);

    private static @Nullable Path pluginClasses;

    private LombokEmulationAssertions() {
    }

    /**
     * Asserts that the emulation gives the sources the types Lombok gives them, and the same compilation errors,
     * including those Lombok reports itself. On Java 8, where javac attributes nothing once Lombok reported an error,
     * only the errors are compared then.
     *
     * @return the dump of the types rewrite's parser gives the sources, as {@link #emulatedTypes(String...)} has it
     */
    public static String assertEmulationMatchesLombok(String... sources) {
        return assertEmulationMatchesLombok(Collections.emptyMap(), Collections.emptyList(), sources);
    }

    /**
     * Asserts as {@link #assertEmulationMatchesLombok(String...)}, with a {@code lombok.config} in the directory of the
     * package {@code pkg}, which the sources declare.
     */
    public static String assertEmulationMatchesLombokWithConfig(String pkg, String config, String... sources) {
        return assertEmulationMatchesLombok(Collections.singletonMap(pkg, config), Collections.emptyList(), sources);
    }

    /**
     * Asserts as {@link #assertEmulationMatchesLombok(String...)} where Lombok rejects some of what the sources ask
     * of it. Lombok then generates nothing for it and reports an error; the emulation generates nothing and reports
     * nothing. On Java 8, where javac attributes nothing once Lombok reported an error, only the errors are compared.
     *
     * @param errorsOnlyLombokReports the errors Lombok reports, as {@code File.java:line: message}
     */
    public static String assertEmulationMatchesLombokReporting(List<String> errorsOnlyLombokReports, String... sources) {
        return assertEmulationMatchesLombok(Collections.emptyMap(), errorsOnlyLombokReports, sources);
    }

    static String assertEmulationMatchesLombok(Map<String, String> configs, List<String> errorsOnlyLombokReports,
                                               String... sources) {
        return withSources(configs, sources, dir -> {
            Future<Result> lombok = ForkedJavac.EXECUTOR.submit(() -> javac(dir, false));
            Result emulated = javac(dir, true);
            Result expected = get(lombok);
            // javac 8 attributes nothing once an annotation processor reported an error, so there are no types then,
            // while the emulation reports Lombok's errors as javac parses, and javac attributes the sources after all
            boolean lombokReportedError = !errorsOnlyLombokReports.isEmpty() ||
                                          (!expected.errors.isEmpty() && expected.dump.isEmpty());
            if (!(ForkedJavac.JAVA_8 && lombokReportedError)) {
                assertThat(emulated.dump).as("types with the emulation, against Lombok's").isEqualTo(expected.dump);
            }
            List<String> errors = new ArrayList<>(emulated.errors);
            errors.addAll(errorsOnlyLombokReports);
            Collections.sort(errors);
            assertThat(errors).as("compilation errors with the emulation and those only Lombok reports, against Lombok's")
                    .isEqualTo(expected.errors);
            return assertRewriteParses(dir, sources).dump;
        });
    }

    /**
     * The dump of the types rewrite's parser gives the sources, with the emulation, to look at what it generates.
     */
    public static String emulatedTypes(String... sources) {
        return parse(sources).dump;
    }

    /**
     * What javac makes of the sources with the emulation, also checking that rewrite's parser parses and prints them.
     */
    public static Result emulated(String... sources) {
        return withSources(Collections.emptyMap(), sources, dir -> {
            Result emulated = javac(dir, true);
            assertRewriteParses(dir, sources);
            return emulated;
        });
    }

    /**
     * Parses the sources with rewrite's parser, which emulates Lombok, and dumps the types it gives them.
     */
    public static Result parse(String... sources) {
        return withSources(Collections.emptyMap(), sources, dir -> assertRewriteParses(dir, sources));
    }

    public static final class Result {
        public final String dump;
        public final List<String> errors;

        Result(String dump, List<String> errors) {
            this.dump = dump;
            this.errors = errors;
        }
    }

    private interface SourceAction<T> {
        T apply(Path dir) throws Exception;
    }

    /**
     * Writes the sources by their packages to a new directory, with a {@code lombok.config} in each package directory
     * {@code configs} names, so that Lombok, the emulation and rewrite's parser all read the configuration from disk. A
     * key {@code zip:name} writes {@code name.zip}, holding the {@code lombok.config}, beside the package directories.
     */
    private static <T> T withSources(Map<String, String> configs, String[] sources, SourceAction<T> action) {
        Path dir = null;
        try {
            dir = Files.createTempDirectory("lombok-emulation");
            Path src = dir.resolve("src");
            for (Map.Entry<String, String> config : configs.entrySet()) {
                if (config.getKey().startsWith("zip:")) {
                    // an archive with a lombok.config, which a lombok.config can import
                    Path zip = src.resolve(config.getKey().substring("zip:".length()).concat(".zip"));
                    Files.createDirectories(zip.getParent());
                    try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(Files.newOutputStream(zip))) {
                        out.putNextEntry(new java.util.zip.ZipEntry("lombok.config"));
                        out.write(config.getValue().getBytes(StandardCharsets.UTF_8));
                        out.closeEntry();
                    }
                    continue;
                }
                Path pkg = src.resolve(config.getKey().replace('.', '/'));
                Files.createDirectories(pkg);
                Files.write(pkg.resolve("lombok.config"), config.getValue().getBytes(StandardCharsets.UTF_8));
            }
            for (String source : sources) {
                Path file = src.resolve(JavaParser.resolveSourcePathFromSourceText(Paths.get(""), source));
                Files.createDirectories(file.getParent());
                Files.write(file, source.getBytes(StandardCharsets.UTF_8));
            }
            return action.apply(dir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            if (dir != null) {
                delete(dir);
            }
        }
    }

    private static Result assertRewriteParses(Path dir, String... sources) {
        ExecutionContext ctx = new InMemoryExecutionContext(t -> {
            throw new AssertionError("Parsing failed", t);
        });
        Path src = dir.resolve("src");
        List<Path> files = new ArrayList<>();
        for (String source : sources) {
            files.add(src.resolve(JavaParser.resolveSourcePathFromSourceText(Paths.get(""), source)));
        }
        List<SourceFile> parsed = JavaParser.fromJavaVersion()
                .classpath("lombok")
                .build()
                .parse(files, src, ctx)
                .collect(Collectors.toList());
        for (SourceFile sf : parsed) {
            if (sf instanceof ParseError) {
                throw new AssertionError(String.format("Parse error in %s: %s", sf.getSourcePath(), sf.printAll()));
            }
            assertThat(sf.printAll()).as(String.format("printing %s", sf.getSourcePath())).isIn((Object[]) sources);
        }
        return new Result(dump(parsed), Collections.emptyList());
    }

    /**
     * Compiles the sources under {@code dir} with the javac of the JDK running the tests, forked, either with Lombok
     * as an annotation processor or with the emulation, and reads what the dump plugin wrote.
     */
    private static Result javac(Path dir, boolean emulate) throws IOException, InterruptedException {
        Path src = dir.resolve("src");
        String run = emulate ? "emulation" : "lombok";
        Path out = dir.resolve(run);
        // javac 8 wants the class output directory to exist, though it writes nothing there
        Files.createDirectories(out.resolve("classes"));
        List<String> sourceFiles;
        try (Stream<Path> walk = Files.walk(src)) {
            sourceFiles = walk.filter(p -> p.toString().endsWith(".java")).map(Path::toString).sorted()
                    .collect(Collectors.toList());
        }

        List<String> command = ForkedJavac.command();
        command.add("-J-Duser.language=en");
        command.add("-J-Duser.country=US");
        // attribute and flow-analyze every class even after an error, as rewrite's parser does, and generate nothing
        for (String option : new String[]{"shouldStopPolicyIfError", "shouldStopPolicyIfNoError",
                "should-stop.ifError", "should-stop.ifNoError"}) {
            command.add(String.format("-XD%s=FLOW", option));
        }
        // read the parameter names of compiled methods, as javac does for annotation processors and rewrite's parser
        command.add("-parameters");
        command.add("-XDsave-parameter-names");
        command.add("-Xmaxerrs");
        command.add("1000");
        command.add("-encoding");
        command.add("UTF-8");
        command.add("-d");
        command.add(out.resolve("classes").toString());
        command.add("-classpath");
        command.add(ForkedJavac.lombok().toString());
        command.add("-processorpath");
        if (emulate) {
            command.add(pathOf(ForkedJavac.emulation(), plugin()));
            command.add("-proc:none");
        } else {
            command.add(pathOf(ForkedJavac.lombok(), plugin()));
        }
        String report = out.resolve("javac").toString();
        command.add(String.format("-Xplugin:%s %s%s", JavacDumpPlugin.NAME, report, emulate ? " emulate" : ""));
        command.addAll(sourceFiles);

        ForkedJavac.Output javac = ForkedJavac.run(command, dir);
        Path types = Paths.get(report.concat(".types"));
        Path errors = Paths.get(report.concat(".errors"));
        if (javac.exitCode > 1 || !Files.exists(types) || !Files.exists(errors)) {
            throw new AssertionError(String.format("javac with %s ended with %d:%n%s", run, javac.exitCode, javac.output));
        }
        List<String> errorLines = new ArrayList<>();
        StringBuilder error = null;
        String prefix = src.toUri().getPath();
        for (String line : Files.readAllLines(errors, StandardCharsets.UTF_8)) {
            // a message can span lines; each error starts with the path of its source
            if (line.startsWith(prefix) || line.startsWith("?:") || line.startsWith("emulation failed")) {
                if (error != null) {
                    errorLines.add(error.toString());
                }
                error = new StringBuilder(line.startsWith(prefix) ? line.substring(prefix.length()) : line);
            } else if (error != null) {
                error.append('\n').append(line);
            }
        }
        if (error != null) {
            errorLines.add(error.toString());
        }
        for (String line : errorLines) {
            if (line.startsWith("emulation failed")) {
                throw new AssertionError(line);
            }
        }
        Matcher count = ERROR_COUNT.matcher(javac.output);
        int reported = count.find() ? Integer.parseInt(count.group(1)) : 0;
        assertThat(errorLines.size())
                .as("errors captured from javac with %s, of those it reported:%n%s", run, javac.output)
                .isEqualTo(reported);
        String dump = String.join("\n", Files.readAllLines(types, StandardCharsets.UTF_8));
        return new Result(dump.isEmpty() ? dump : dump.concat("\n"), errorLines);
    }

    private static String pathOf(Path... paths) {
        return Arrays.stream(paths).map(Path::toString).collect(Collectors.joining(File.pathSeparator));
    }

    private static <T> T get(Future<T> future) throws Exception {
        try {
            return future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw (Error) cause;
        }
    }

    /**
     * Compiles {@link JavacDumpPlugin} once per JVM with the forked javac.
     */
    private static synchronized Path plugin() throws IOException, InterruptedException {
        if (pluginClasses == null) {
            Path dir = Files.createTempDirectory("lombok-dump-plugin");
            Path source = dir.resolve("src/lombokdump/LombokDumpPlugin.java");
            Files.createDirectories(source.getParent());
            Files.write(source, JavacDumpPlugin.SOURCE.getBytes(StandardCharsets.UTF_8));
            Path classes = dir.resolve("classes");
            Path services = classes.resolve("META-INF/services/com.sun.source.util.Plugin");
            Files.createDirectories(services.getParent());
            Files.write(services, singletonList(JavacDumpPlugin.CLASS_NAME), StandardCharsets.UTF_8);

            List<String> command = ForkedJavac.command();
            if (ForkedJavac.JAVA_8) {
                command.add("-classpath");
                command.add(ForkedJavac.jdkHome().resolve("lib/tools.jar").toString());
            } else {
                for (String pkg : JDK_COMPILER_PACKAGES) {
                    command.add("--add-exports");
                    command.add(String.format("jdk.compiler/com.sun.tools.javac.%s=ALL-UNNAMED", pkg));
                }
            }
            command.add("-nowarn");
            command.add("-encoding");
            command.add("UTF-8");
            command.add("-d");
            command.add(classes.toString());
            command.add(source.toString());
            ForkedJavac.Output javac = ForkedJavac.run(command, dir);
            if (javac.exitCode != 0) {
                throw new IllegalStateException(String.format("Cannot compile the javac plugin:%n%s", javac.output));
            }
            Runtime.getRuntime().addShutdownHook(new Thread(() -> delete(dir)));
            pluginClasses = classes;
        }
        return pluginClasses;
    }

    static void delete(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // left behind in the temporary directory
                }
            });
        } catch (IOException ignored) {
            // left behind in the temporary directory
        }
    }

    /**
     * The javac of the JDK that runs the tests, run in a process of its own.
     */
    private static final class ForkedJavac {
        static final boolean JAVA_8 = System.getProperty("java.specification.version").startsWith("1.");
        static final ExecutorService EXECUTOR = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "lombok-javac");
            t.setDaemon(true);
            return t;
        });

        static Path jdkHome() {
            Path home = Paths.get(System.getProperty("java.home"));
            // on Java 8, java.home is the JRE inside the JDK
            return JAVA_8 && home.getFileName().toString().equals("jre") ? home.getParent() : home;
        }

        static List<String> command() {
            List<String> command = new ArrayList<>();
            command.add(jdkHome().resolve("bin").resolve("javac").toString());
            if (!JAVA_8) {
                // the emulation and the plugin use javac's internals, from whichever module their class loader is in
                for (String pkg : JDK_COMPILER_PACKAGES) {
                    command.add(String.format("-J--add-exports=jdk.compiler/com.sun.tools.javac.%s=ALL-UNNAMED", pkg));
                    command.add(String.format("-J--add-opens=jdk.compiler/com.sun.tools.javac.%s=ALL-UNNAMED", pkg));
                }
            }
            return command;
        }

        static Path lombok() {
            List<Path> jars = JavaParser.dependenciesFromClasspath("lombok");
            for (Path jar : jars) {
                if (jar.getFileName().toString().startsWith("lombok")) {
                    return jar;
                }
            }
            throw new IllegalStateException(String.format("No Lombok jar among %s", jars));
        }

        static Path emulation() {
            try {
                Class<?> emulation = Class.forName("org.openrewrite.java.isolated.lombok.LombokEmulation", false,
                        LombokEmulationAssertions.class.getClassLoader());
                return Paths.get(emulation.getProtectionDomain().getCodeSource().getLocation().toURI());
            } catch (Exception e) {
                throw new IllegalStateException("Cannot find rewrite's emulation of Lombok", e);
            }
        }

        static Output run(List<String> command, Path dir) throws IOException, InterruptedException {
            Path log = Files.createTempFile(dir, "javac", ".log");
            Process process = new ProcessBuilder(command)
                    .directory(dir.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            int exit = process.waitFor();
            return new Output(exit, new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
        }

        static final class Output {
            final int exitCode;
            final String output;

            Output(int exitCode, String output) {
                this.exitCode = exitCode;
                this.output = output;
            }
        }
    }

    /**
     * Every type the source files declare, with its members, every type those members reach that is nested in one of
     * them, such as a builder Lombok generates, and the type of every reference in the source, in source order.
     */
    public static String dump(List<SourceFile> sourceFiles) {
        DefaultJavaTypeSignatureBuilder sig = new DefaultJavaTypeSignatureBuilder();
        StringBuilder out = new StringBuilder();
        Deque<JavaType.FullyQualified> queue = new ArrayDeque<>();
        Set<String> declared = new LinkedHashSet<>();
        for (SourceFile sf : sourceFiles) {
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, Integer p) {
                    if (classDecl.getType() != null) {
                        queue.add(classDecl.getType());
                        declared.add(classDecl.getType().getFullyQualifiedName());
                    }
                    return super.visitClassDeclaration(classDecl, p);
                }
            }.visit(sf, 0);
        }
        Set<String> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            JavaType.FullyQualified type = queue.poll();
            if (!seen.add(type.getFullyQualifiedName())) {
                continue;
            }
            out.append(type.getKind().name().toLowerCase(Locale.ROOT)).append(' ').append(sig.signature(type))
                    .append(flags(type.getFlags()))
                    .append(type.getSupertype() == null ? "" : String.format(" extends %s", sig.signature(type.getSupertype())))
                    .append(type.getInterfaces().isEmpty() ? "" : type.getInterfaces().stream()
                            .map(sig::signature).collect(Collectors.joining(", ", " implements ", "")))
                    .append(annotations(type.getAnnotations(), sig))
                    .append('\n');
            for (JavaType.Variable field : type.getMembers()) {
                out.append("  field ").append(field.getName()).append(" : ").append(sig.signature(field.getType()))
                        .append(flags(field.getFlags())).append(annotations(field.getAnnotations(), sig)).append('\n');
                enqueueNested(field.getType(), declared, queue);
            }
            for (JavaType.Method method : type.getMethods()) {
                StringBuilder params = new StringBuilder();
                for (int i = 0; i < method.getParameterTypes().size(); i++) {
                    if (i > 0) {
                        params.append(", ");
                    }
                    String name = i < method.getParameterNames().size() ? method.getParameterNames().get(i) : "?";
                    params.append(name).append(": ").append(sig.signature(method.getParameterTypes().get(i)));
                    enqueueNested(method.getParameterTypes().get(i), declared, queue);
                }
                out.append("  method ").append(method.getName()).append('(').append(params).append(") : ")
                        .append(sig.signature(method.getReturnType()))
                        .append(method.getThrownExceptions().isEmpty() ? "" : method.getThrownExceptions().stream()
                                .map(sig::signature).collect(Collectors.joining(", ", " throws ", "")))
                        .append(flags(method.getFlags())).append(annotations(method.getAnnotations(), sig)).append('\n');
                enqueueNested(method.getReturnType(), declared, queue);
            }
        }
        for (SourceFile sf : sourceFiles) {
            out.append("references in ").append(sf.getSourcePath()).append('\n');
            new JavaIsoVisitor<StringBuilder>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, StringBuilder o) {
                    o.append("  call ").append(method.getSimpleName()).append(" -> ")
                            .append(method.getMethodType() == null ? "null" : sig.methodSignature(method.getMethodType()))
                            .append(" : ").append(sig.signature(method.getType())).append('\n');
                    return super.visitMethodInvocation(method, o);
                }

                @Override
                public J.NewClass visitNewClass(J.NewClass newClass, StringBuilder o) {
                    o.append("  new -> ")
                            .append(newClass.getConstructorType() == null ? "null" : sig.methodSignature(newClass.getConstructorType()))
                            .append('\n');
                    return super.visitNewClass(newClass, o);
                }

                @Override
                public J.MemberReference visitMemberReference(J.MemberReference memberRef, StringBuilder o) {
                    o.append("  ref ").append(memberRef.getReference().getSimpleName()).append(" -> ")
                            .append(memberRef.getMethodType() == null ? "null" : sig.methodSignature(memberRef.getMethodType()))
                            .append('\n');
                    return super.visitMemberReference(memberRef, o);
                }

                @Override
                public J.Identifier visitIdentifier(J.Identifier identifier, StringBuilder o) {
                    o.append("  id ").append(identifier.getSimpleName()).append(" : ").append(sig.signature(identifier.getType()))
                            .append(identifier.getFieldType() == null ? "" : String.format(" field %s", sig.variableSignature(identifier.getFieldType())))
                            .append('\n');
                    return super.visitIdentifier(identifier, o);
                }
            }.visit(sf, out);
        }
        return out.toString();
    }

    private static void enqueueNested(JavaType type, Set<String> declared, Deque<JavaType.FullyQualified> queue) {
        JavaType.FullyQualified fq = TypeUtils.asFullyQualified(type);
        if (fq == null) {
            return;
        }
        String fqn = fq.getFullyQualifiedName();
        for (String d : declared) {
            if (fqn.startsWith(d.concat("$")) || fqn.startsWith(d.concat("."))) {
                queue.add(fq instanceof JavaType.Parameterized ? ((JavaType.Parameterized) fq).getType() : fq);
                return;
            }
        }
        if (fq instanceof JavaType.Parameterized) {
            for (JavaType p : ((JavaType.Parameterized) fq).getTypeParameters()) {
                enqueueNested(p, declared, queue);
            }
        }
    }

    private static String flags(Set<Flag> flags) {
        return flags.isEmpty() ? "" : flags.stream().map(f -> f.name().toLowerCase(Locale.ROOT)).sorted()
                .collect(Collectors.joining(" ", " [", "]"));
    }

    private static String annotations(List<JavaType.FullyQualified> annotations, DefaultJavaTypeSignatureBuilder sig) {
        return annotations.isEmpty() ? "" : annotations.stream().map(sig::signature)
                .collect(Collectors.joining(" @", " @", ""));
    }
}
