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
package org.openrewrite.python.rpc;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.internal.rpc.JavaTypeReceiver;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.json.JsonParser;
import org.openrewrite.marker.Markers;
import org.openrewrite.marketplace.RecipeBundleResolver;
import org.openrewrite.marketplace.RecipeMarketplace;
import org.openrewrite.python.*;
import org.openrewrite.python.internal.DependencyManifest;
import org.openrewrite.python.internal.InstalledEnvParser;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.marker.PythonResolutionResult.ResolvedDependency;
import org.openrewrite.python.tree.Py;
import org.openrewrite.quark.Quark;
import org.openrewrite.rpc.RewriteRpc;
import org.openrewrite.rpc.RewriteRpcProcess;
import org.openrewrite.rpc.RewriteRpcProcessManager;
import org.openrewrite.rpc.RpcObjectData;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.internal.EngineInstall;
import org.openrewrite.rpc.request.GetObjectResponse;
import org.openrewrite.rpc.request.ParseResponse;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.tree.ParseError;
import org.openrewrite.tree.ParsingEventListener;
import org.openrewrite.tree.ParsingExecutionContextView;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static java.util.Collections.*;

@Getter
public class PythonRewriteRpc extends RewriteRpc {
    private static final RewriteRpcProcessManager<PythonRewriteRpc> MANAGER = new RewriteRpcProcessManager<>(builder());

    /**
     * The command used to start the RPC process. Useful for logging and diagnostics.
     */
    private final String command;
    private final Map<String, String> commandEnv;
    private final RewriteRpcProcess process;

    PythonRewriteRpc(RewriteRpcProcess process, RecipeMarketplace marketplace, List<RecipeBundleResolver> resolvers, String command, Map<String, String> commandEnv) {
        super(process.getRpcClient(), marketplace, resolvers);
        this.command = command;
        this.commandEnv = commandEnv;
        this.process = process;
    }

    public static @Nullable PythonRewriteRpc get() {
        return MANAGER.get();
    }

    public static PythonRewriteRpc getOrStart() {
        return MANAGER.getOrStart();
    }

    public static void setFactory(Builder builder) {
        MANAGER.setFactory(builder);
    }

    @Override
    public void shutdown() {
        super.shutdown();
        process.shutdown();
    }

    public static void shutdownCurrent() {
        MANAGER.shutdown();
    }

    public static void resetCurrent() {
        MANAGER.reset();
    }

    /**
     * Install recipes from a local file path (e.g., a local pip package).
     *
     * @param recipes Path to the local package directory
     * @return Response with installation details
     */
    public InstallRecipesResponse installRecipes(File recipes) {
        return send(
                "InstallRecipes",
                new InstallRecipesByFile(recipes.getAbsoluteFile().toPath(), null),
                InstallRecipesResponse.class
        );
    }

    /**
     * Run a local package's recipes from a venv the caller built, installing nothing. Each call restarts
     * the bundle on that venv, and its recipes take precedence over a published namesake's. Requires a
     * {@link Builder#recipeInstallDir(Path)}.
     *
     * @param recipes Path to the local package directory, which names the distribution and keys the bundle
     * @param venv    A venv with that package installed
     * @return Response with installation details
     */
    public InstallRecipesResponse installRecipes(File recipes, Path venv) {
        return send(
                "InstallRecipes",
                new InstallRecipesByFile(recipes.getAbsoluteFile().toPath(), venv.toAbsolutePath().normalize()),
                InstallRecipesResponse.class
        );
    }

    /**
     * Install recipes from a package name.
     *
     * @param packageName The package name to install
     * @return Response with installation details
     */
    public InstallRecipesResponse installRecipes(String packageName) {
        return installRecipes(packageName, null);
    }

    /**
     * Install recipes from a package name with a specific version.
     *
     * @param packageName The package name to install
     * @param version     Optional version specification
     * @return Response with installation details
     */
    public InstallRecipesResponse installRecipes(String packageName, @Nullable String version) {
        return send(
                "InstallRecipes",
                new InstallRecipesByPackage(
                        new InstallRecipesByPackage.Package(packageName, version)),
                InstallRecipesResponse.class
        );
    }

    /**
     * Parser options forwarded to the Python server with every parse request, carrying
     * this context's {@link ExecutionContext#REQUIRE_PRINT_EQUALS_INPUT} setting.
     */
    public static Map<String, String> parseOptions(ExecutionContext ctx) {
        return parseOptions(ctx, null);
    }

    /**
     * The same options, plus the per-parse language version a {@link PythonParser} carries.
     *
     * @param languageLevel The version string to parse with, or {@code null} to leave the
     *                      server on its own default.
     */
    public static Map<String, String> parseOptions(ExecutionContext ctx, @Nullable String languageLevel) {
        Map<String, String> options = new HashMap<>();
        options.put(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT,
                String.valueOf(ctx.getMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, true)));
        if (languageLevel != null) {
            options.put("languageLevel", languageLevel);
        }
        return options;
    }

    /**
     * Parses an entire Python project directory.
     * Discovers and parses all relevant source files.
     *
     * @param projectPath Path to the project directory to parse
     * @param ctx         Execution context for parsing
     * @return Stream of parsed source files
     */
    public Stream<SourceFile> parseProject(Path projectPath, ExecutionContext ctx) {
        return parseProject(projectPath, ParseProjectOptions.builder().build(), ctx);
    }

    /**
     * Parses an entire Python project directory.
     * Discovers and parses all relevant source files.
     *
     * @param projectPath Path to the project directory to parse
     * @param exclusions  Optional glob patterns to exclude from parsing
     * @param ctx         Execution context for parsing
     * @return Stream of parsed source files
     * @deprecated Use {@link #parseProject(Path, ParseProjectOptions, ExecutionContext)} instead.
     */
    @Deprecated
    public Stream<SourceFile> parseProject(Path projectPath, @Nullable List<String> exclusions, ExecutionContext ctx) {
        return parseProject(projectPath, ParseProjectOptions.builder()
                .exclusions(exclusions)
                .build(), ctx);
    }

    /**
     * Parses an entire Python project directory.
     * Discovers and parses all relevant source files.
     *
     * @param projectPath Path to the project directory to parse
     * @param exclusions  Optional glob patterns to exclude from parsing
     * @param relativeTo  Optional path to make source file paths relative to. If not specified,
     *                    paths are relative to projectPath.
     * @param ctx         Execution context for parsing
     * @return Stream of parsed source files
     * @deprecated Use {@link #parseProject(Path, ParseProjectOptions, ExecutionContext)} instead.
     */
    @Deprecated
    public Stream<SourceFile> parseProject(Path projectPath, @Nullable List<String> exclusions, @Nullable Path relativeTo, ExecutionContext ctx) {
        return parseProject(projectPath, ParseProjectOptions.builder()
                .exclusions(exclusions)
                .relativeTo(relativeTo)
                .build(), ctx);
    }

    /**
     * Parses an entire Python project directory.
     * Discovers and parses all relevant source files.
     *
     * @param projectPath Path to the project directory to parse
     * @param options     Optional parsing inputs — exclusions, relativeTo, and the project's dependency
     *                    environment, which is provisioned before the parse when none is given; see
     *                    {@link ParseProjectOptions}. This is the only overload that accepts a {@code dependencyPath}.
     * @param ctx         Execution context for parsing
     * @return Stream of parsed source files
     */
    public Stream<SourceFile> parseProject(Path projectPath, ParseProjectOptions options, ExecutionContext ctx) {
        @Nullable List<String> exclusions = options.getExclusions();
        // The server relativizes only against this, so without it source paths land on the LST absolute.
        Path relativeTo = options.getRelativeTo() == null ? projectPath : options.getRelativeTo();
        @Nullable Path dependencyPath = options.getDependencyPath();
        @Nullable String dependencyFailure = options.getDependencyFailure();
        if (dependencyPath == null && options.isProvisionDependencies()) {
            // Before the parse request, so that ty reads the env the dependency markers resolve against
            DependencyWorkspace.Result provisioned = DependencyWorkspace.provision(projectPath,
                    DependencyWorkspace.Options.builder().environment(commandEnv).relativeTo(relativeTo).build());
            if (provisioned.getFailure() != null) {
                ctx.getOnError().accept(new IllegalStateException("The " + provisioned.getManifest() + " of " +
                        projectPath + " got no dependency environment: " + provisioned.getFailure()));
            }
            dependencyPath = provisioned.getEnv();
            dependencyFailure = provisioned.getFailure();
        }
        @Nullable Path env = dependencyPath;
        ParsingEventListener parsingListener = ParsingExecutionContextView.view(ctx).getParsingListener();

        Stream<SourceFile> rpcStream = StreamSupport.stream(new Spliterator<SourceFile>() {
            private int index = 0;
            private @Nullable ParseProjectResponse response;

            @Override
            public boolean tryAdvance(Consumer<? super SourceFile> action) {
                if (response == null) {
                    parsingListener.intermediateMessage("Starting project parsing: " + projectPath);
                    response = send("ParseProject", new ParseProject(projectPath, exclusions, relativeTo, env,
                            parseOptions(ctx)), ParseProjectResponse.class);
                    // A setup.py-only project's resolution rides on setup.py, so it leads like any other manifest.
                    response.sort(Comparator.comparing((ParseProjectResponse.Item item) ->
                            !"setup.py".equals(Paths.get(item.getSourcePath()).getFileName().toString())));
                    parsingListener.intermediateMessage(String.format("Discovered %,d files to parse", response.size()));
                }

                if (index >= response.size()) {
                    return false;
                }

                ParseProjectResponse.Item item = response.get(index);
                index++;

                if (Quark.class.getName().equals(item.getSourceFileType())) {
                    // Oversize file the Python side declined to parse; build the Quark
                    // locally from its path (plus file attributes) — no content on the wire.
                    Path sourcePath = Paths.get(item.getSourcePath());
                    action.accept(new Quark(Tree.randomId(), sourcePath, Markers.EMPTY, null,
                            FileAttributes.fromPath(relativeTo.resolve(sourcePath))));
                    return true;
                }

                SourceFile sourceFile;
                try {
                    sourceFile = getObject(item.getId(), item.getSourceFileType());
                    parsingListener.startedParsing(Parser.Input.fromFile(sourceFile.getSourcePath()));
                } catch (Exception e) {
                    sourceFile = new ParseError(
                            Tree.randomId(),
                            new Markers(Tree.randomId(), singletonList(
                                    ParseExceptionResult.build(PythonParser.class, e, null))),
                            Paths.get(item.getSourcePath()),
                            null,
                            StandardCharsets.UTF_8.name(),
                            false,
                            null,
                            e.getMessage(),
                            null
                    );
                } finally {
                    // Neither peer keeps a tree once it is received, so a project's trees never have to fit at once.
                    evict(item.getId());
                }
                action.accept(sourceFile);
                return true;
            }

            @Override
            public @Nullable Spliterator<SourceFile> trySplit() {
                return null;
            }

            @Override
            public long estimateSize() {
                return response == null ? Long.MAX_VALUE : response.size() - index;
            }

            @Override
            public int characteristics() {
                return response == null ? ORDERED : ORDERED | SIZED | SUBSIZED;
            }
        }, false);

        // A setup.py without a setup.cfg beside it carries the marker on the Py.CompilationUnit
        // already in the RPC stream
        DependencyManifest manifest = DependencyManifest.choose(projectPath);
        boolean setupPyAlone = Files.exists(projectPath.resolve("setup.py")) &&
                               !Files.exists(projectPath.resolve("setup.cfg"));
        if (env != null && setupPyAlone &&
            (manifest == DependencyManifest.SetupPy || !Files.exists(projectPath.resolve("pyproject.toml")))) {
            PythonResolutionResult marker = createSetupPyMarker(projectPath, relativeTo, env,
                    manifest == DependencyManifest.SetupPy);
            if (marker != null) {
                final PythonResolutionResult finalMarker = marker;
                rpcStream = rpcStream.map(sf -> {
                    if (sf instanceof Py.CompilationUnit &&
                            sf.getSourcePath().endsWith("setup.py")) {
                        return sf.withMarkers(sf.getMarkers().addIfAbsent(finalMarker));
                    }
                    return sf;
                });
            }
        }

        Stream<SourceFile> manifestStream = parseManifest(projectPath, relativeTo, manifest, env,
                env == null ? dependencyFailure : null, ctx);
        String requiresPython = DependencyManifest.requiresPython(projectPath);
        // Manifests first, so a consumer can read the resolved dependencies before the sources.
        return Stream.concat(manifestStream, rpcStream).map(sf -> withRequiresPython(sf, requiresPython));
    }

    /**
     * A marker whose own file declares no Python versions, such as a requirements file's, gets the ones
     * another of the project's manifests declares.
     */
    private static SourceFile withRequiresPython(SourceFile sourceFile, @Nullable String requiresPython) {
        if (requiresPython == null) {
            return sourceFile;
        }
        return sourceFile.getMarkers().findFirst(PythonResolutionResult.class)
                .filter(marker -> marker.getRequiresPython() == null)
                .<SourceFile>map(marker -> sourceFile.withMarkers(
                        sourceFile.getMarkers().setByType(marker.withRequiresPython(requiresPython))))
                .orElse(sourceFile);
    }

    /**
     * Parses an explicit list of Python files.
     * <p>
     * Unlike {@link #parseProject(Path, ParseProjectOptions, ExecutionContext)}, which walks a
     * directory and resolves the project's manifests, this parses exactly the files given and does
     * no manifest discovery. The key capability is that {@code ty} (the type resolver) is rooted at
     * a caller-chosen directory rather than at the files' own, so first-party imports resolve
     * against a broader workspace root. This lets a caller parse a handful of files (e.g. the
     * {@code .py} files of a single build target) while cross-package first-party imports still
     * resolve against the monorepo root, without parsing the rest of the tree.
     *
     * @param inputs  The files to parse.
     * @param options Where {@code ty} is rooted, what source paths are relative to, the dependency
     *                environment, and any per-parse options; see {@link ParseOptions}.
     * @param ctx     Execution context for parsing.
     * @return Stream of parsed source files, in the same order as {@code inputs}.
     */
    public Stream<SourceFile> parse(List<Path> inputs, ParseOptions options, ExecutionContext ctx) {
        if (inputs.isEmpty()) {
            return Stream.empty();
        }

        Parse request = parseRequest(inputs, options, ctx);

        ParsingEventListener parsingListener = ParsingExecutionContextView.view(ctx).getParsingListener();
        String sourceFileType = Py.CompilationUnit.class.getName();

        return StreamSupport.stream(new Spliterator<SourceFile>() {
            private int index = 0;
            private @Nullable List<String> ids;

            @Override
            public boolean tryAdvance(Consumer<? super SourceFile> action) {
                if (ids == null) {
                    parsingListener.intermediateMessage(String.format("Starting parsing of %,d files", inputs.size()));
                    ids = send("Parse", request, ParseResponse.class);
                    if (ids.size() != inputs.size()) {
                        throw new IllegalStateException("Parse returned " + ids.size() +
                                " results for " + inputs.size() + " inputs");
                    }
                }

                if (index >= inputs.size()) {
                    return false;
                }

                Path input = inputs.get(index);
                String id = ids.get(index);
                index++;

                SourceFile sourceFile;
                try {
                    sourceFile = getObject(id, sourceFileType);
                    parsingListener.startedParsing(Parser.Input.fromFile(sourceFile.getSourcePath()));
                } catch (Exception e) {
                    sourceFile = new ParseError(
                            Tree.randomId(),
                            new Markers(Tree.randomId(), Collections.singletonList(
                                    ParseExceptionResult.build(PythonParser.class, e, null))),
                            relativizeToBase(input, options.getRelativeTo()),
                            null,
                            StandardCharsets.UTF_8.name(),
                            false,
                            null,
                            e.getMessage(),
                            null
                    );
                }
                action.accept(sourceFile);
                return true;
            }

            @Override
            public @Nullable Spliterator<SourceFile> trySplit() {
                return null;
            }

            @Override
            public long estimateSize() {
                return ids == null ? Long.MAX_VALUE : inputs.size() - index;
            }

            @Override
            public int characteristics() {
                return ids == null ? ORDERED : ORDERED | SIZED | SUBSIZED;
            }
        }, false);
    }

    /**
     * Stream the public types the {@code dependency} defines: its defined FQNs to {@code onFqns}
     * first, then each type to {@code onType}; referenced-but-undefined types come back shallow.
     */
    public void dependencyTypes(Dependency dependency,
                                Consumer<Set<String>> onFqns, Consumer<JavaType.FullyQualified> onType) {
        RpcReceiveQueue q = new RpcReceiveQueue(new HashMap<>(),
                () -> send("DependencyTypes", dependency, GetObjectResponse.class),
                JavaType.Class.class.getName(), null);
        Set<String> ownFqns = new LinkedHashSet<>();
        q.<String>receiveList(null, null, ownFqns::add);
        onFqns.accept(ownFqns);
        q.receiveList(null, v -> (JavaType.FullyQualified) new JavaTypeReceiver().visit(v, q), onType);
        RpcObjectData end = q.take();
        if (end.getState() != RpcObjectData.State.END_OF_OBJECT) {
            throw new IllegalStateException("Expected END_OF_OBJECT but got: " + end);
        }
    }

    static Parse parseRequest(List<Path> inputs, ParseOptions options, ExecutionContext ctx) {
        List<Parse.Input> mappedInputs = new ArrayList<>(inputs.size());
        for (Path input : inputs) {
            mappedInputs.add(new Parse.Input(input));
        }
        return new Parse(mappedInputs, options.getRelativeTo(), options.getProjectRoot(),
                options.getDependencyPath(), rpcOptions(options, ctx));
    }

    /**
     * The per-parse options the server receives: this context's settings, which a caller's own
     * {@link ParseOptions#getOptions()} then override key by key.
     */
    static Map<String, String> rpcOptions(ParseOptions options, ExecutionContext ctx) {
        Map<String, String> merged = new HashMap<>(parseOptions(ctx));
        if (options.getOptions() != null) {
            merged.putAll(options.getOptions());
        }
        return merged;
    }

    /**
     * The path a failed input is reported under, matching the relativization the server applies to
     * the files it did return. An input from outside {@code relativeTo} stays absolute, as it does
     * there.
     */
    private static Path relativizeToBase(Path input, Path relativeTo) {
        return input.startsWith(relativeTo) ? relativeTo.relativize(input) : input;
    }

    /**
     * The marker of a setup.py, whose roots are the requirements the env was installed from when it was
     * installed from that setup.py.
     */
    private static @Nullable PythonResolutionResult createSetupPyMarker(Path projectPath, @Nullable Path relativeTo,
                                                                        Path env, boolean installedFromSetupPy) {
        Path setupPyPath = projectPath.resolve("setup.py");
        List<ResolvedDependency> resolvedDeps = InstalledEnvParser.parse(env);
        if (resolvedDeps.isEmpty()) {
            return null;
        }

        List<String> installed = installedFromSetupPy ? DependencyWorkspace.installedRequirements(env) : null;
        List<PythonResolutionResult.Dependency> deps = installed == null ?
                RequirementsTxtParser.dependenciesFromResolved(resolvedDeps) :
                RequirementsTxtParser.declaredDependencies(resolvedDeps,
                        RequirementsTxtParser.parseDeclaredPackageNames(String.join("\n", installed)));

        Path effectiveRelativeTo = relativeTo != null ? relativeTo : projectPath;
        String path = effectiveRelativeTo.relativize(setupPyPath).toString();

        return new PythonResolutionResult(
                org.openrewrite.Tree.randomId(),
                null,
                null,
                null,
                null,
                path,
                null,
                null,
                emptyList(),
                deps,
                emptyMap(),
                emptyMap(),
                emptyList(),
                emptyList(),
                resolvedDeps,
                PythonResolutionResult.PackageManager.Uv,
                null
        );
    }

    /**
     * The chosen manifest's files get markers that resolve against {@code env}. pyproject.toml is parsed
     * whichever manifest the env is installed from, and so is a setup.cfg with no pyproject.toml or
     * Pipfile beside it. Such a setup.cfg resolves against an env only when setuptools installed it.
     * A pyproject.toml or requirements file whose dependencies stay unresolved carries
     * {@code dependencyFailure} in its {@link org.openrewrite.ParseWarning}.
     */
    static Stream<SourceFile> parseManifest(Path projectPath, @Nullable Path relativeTo,
                                            @Nullable DependencyManifest manifest, @Nullable Path env,
                                            @Nullable String dependencyFailure, ExecutionContext ctx) {
        Path effectiveRelativeTo = relativeTo != null ? relativeTo : projectPath;
        // setup.py is NOT handled here — it's already in the RPC stream as Py.CompilationUnit
        Stream<SourceFile> result = Stream.empty();

        Path pyprojectPath = projectPath.resolve("pyproject.toml");
        boolean hasPyproject = Files.exists(pyprojectPath);
        if (hasPyproject) {
            Parser.Input pyprojectInput = Parser.Input.fromFile(pyprojectPath);
            result = new PyProjectTomlParser(env, dependencyFailure).parseInputs(
                    singletonList(pyprojectInput), effectiveRelativeTo, ctx);

            for (String lockFileName : Arrays.asList("uv.lock", "poetry.lock", "pdm.lock")) {
                Path lockPath = projectPath.resolve(lockFileName);
                if (Files.exists(lockPath)) {
                    Parser.Input lockInput = Parser.Input.fromFile(lockPath);
                    Stream<SourceFile> lockStream = new TomlParser().parseInputs(
                            singletonList(lockInput), effectiveRelativeTo, ctx);
                    result = Stream.concat(result, lockStream);
                }
            }
        }

        Path pipfilePath = projectPath.resolve("Pipfile");
        if (manifest == DependencyManifest.Pipfile) {
            Parser.Input pipfileInput = Parser.Input.fromFile(pipfilePath);
            result = Stream.concat(result, new PipfileParser(env).parseInputs(
                    singletonList(pipfileInput), effectiveRelativeTo, ctx));

            Path pipfileLockPath = projectPath.resolve("Pipfile.lock");
            if (Files.exists(pipfileLockPath)) {
                Parser.Input pipfileLockInput = Parser.Input.fromFile(pipfileLockPath);
                Stream<SourceFile> pipfileLockStream = new JsonParser().parseInputs(
                        singletonList(pipfileLockInput), effectiveRelativeTo, ctx);
                result = Stream.concat(result, pipfileLockStream);
            }
        }

        Path setupCfgPath = projectPath.resolve("setup.cfg");
        boolean installedFromSetuptools = manifest == DependencyManifest.SetupPy ||
                                          manifest == DependencyManifest.SetupCfg;
        if (Files.exists(setupCfgPath) && (installedFromSetuptools || !hasPyproject && !Files.exists(pipfilePath))) {
            Parser.Input input = Parser.Input.fromFile(setupCfgPath);
            result = Stream.concat(result, new SetupCfgParser(installedFromSetuptools ? env : null).parseInputs(
                    singletonList(input), effectiveRelativeTo, ctx));
        }

        if (manifest == DependencyManifest.RequirementsFiles) {
            RequirementsTxtParser reqsParser = new RequirementsTxtParser(env, dependencyFailure);
            try (Stream<Path> entries = Files.list(projectPath)) {
                List<Parser.Input> reqInputs = new ArrayList<>();
                entries.filter(p -> reqsParser.accept(p.getFileName()))
                        .sorted()
                        .map(Parser.Input::fromFile)
                        .forEach(reqInputs::add);
                if (!reqInputs.isEmpty()) {
                    result = Stream.concat(result, reqsParser.parseInputs(reqInputs, effectiveRelativeTo, ctx));
                }
            } catch (IOException e) {
                // Silently skip manifest parsing if we can't list the directory
            }
        }

        return result;
    }

    public static Builder builder() {
        return new Builder();
    }

    @RequiredArgsConstructor
    public static class Builder implements Supplier<PythonRewriteRpc> {
        private RecipeMarketplace marketplace = new RecipeMarketplace();
        private List<RecipeBundleResolver> resolvers = emptyList();
        private final Map<String, String> environment = new HashMap<>();
        // Default to looking for a venv python, falling back to system python
        private Supplier<@Nullable Path> pythonPathSupplier = Builder::findDefaultPythonPath;
        private @Nullable Path log;
        private @Nullable Path pipPackagesPath;
        private @Nullable Path recipeInstallDir;
        // Resolved lazily at start; when it yields a directory, the engine is taken from there and
        // all bootstrap/detection is skipped. Default: no pre-provisioned engine.
        private Supplier<@Nullable Path> engineInstallDirSupplier = () -> null;

        private static Path findDefaultPythonPath() {
            // Try to find a venv in the project structure
            Path basePath = Paths.get(System.getProperty("user.dir"));
            String venvPython = System.getProperty("os.name").startsWith("Windows") ?
                    ".venv/Scripts/python.exe" : ".venv/bin/python";
            Path[] searchPaths = {
                // From rewrite root dir
                basePath.resolve("rewrite-python/rewrite/" + venvPython),
                // From rewrite-python dir
                basePath.resolve("rewrite/" + venvPython),
                // From rewrite-python/rewrite dir
                basePath.resolve(venvPython)
            };

            for (Path path : searchPaths) {
                if (Files.exists(path)) {
                    return path;
                }
            }
            return Paths.get("python3");
        }
        private @Nullable Path metricsCsv;
        private Duration timeout = Duration.ofSeconds(60);
        private boolean traceRpcMessages;

        private @Nullable Integer debugPort;
        private @Nullable Path debugRewriteSourcePath;

        private @Nullable Path workingDirectory;

        /**
         * The Python language version to parse. Defaults to "3" (Python 3).
         * Set to "2" or "2.7" to parse Python 2 code.
         */
        private String pythonVersion = "3";

        private @Nullable DataTableStore dataTableStore;

        public Builder marketplace(RecipeMarketplace marketplace) {
            this.marketplace = marketplace;
            return this;
        }

        public Builder resolvers(List<RecipeBundleResolver> resolvers) {
            this.resolvers = resolvers;
            return this;
        }

        /**
         * Path to the Python executable.
         *
         * @param pythonPath The path to the Python executable (e.g., "python3", "/usr/bin/python3")
         * @return This builder
         */
        public Builder pythonPath(Path pythonPath) {
            return pythonPath(() -> pythonPath);
        }

        /**
         * Supplies the path to the Python executable. The supplier is invoked once per
         * thread that starts an RPC, since {@link RewriteRpcProcessManager} holds one RPC
         * per thread; invocations are serialized across threads (see
         * {@link #resolveUnderInstallLock}). Returning {@code null} uses the built-in
         * default (same as not configuring the path at all). Exceptions thrown by the
         * supplier propagate out of the RPC-start call.
         *
         * @param pythonPathSupplier Supplier for the path to the Python executable
         * @return This builder
         */
        public Builder pythonPath(Supplier<@Nullable Path> pythonPathSupplier) {
            this.pythonPathSupplier = pythonPathSupplier;
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public Builder log(@Nullable Path log) {
            this.log = log;
            return this;
        }

        public Builder metricsCsv(@Nullable Path metricsCsv) {
            this.metricsCsv = metricsCsv;
            return this;
        }

        public Builder environment(Map<String, String> environment) {
            this.environment.putAll(environment);
            return this;
        }

        public Builder traceRpcMessages(boolean verboseLogging) {
            this.traceRpcMessages = verboseLogging;
            return this;
        }

        public Builder traceRpcMessages() {
            return traceRpcMessages(true);
        }

        /**
         * Set the port for Python debugger to listen on.
         *
         * @param rewriteSourcePath The path to the Python Rewrite source code
         * @param debugPort         The port for the debugger to listen on
         * @return This builder
         */
        public Builder debugPort(Path rewriteSourcePath, int debugPort) {
            this.debugPort = debugPort;
            this.debugRewriteSourcePath = rewriteSourcePath;
            return this;
        }

        /**
         * Set the working directory for the Python process.
         *
         * @param workingDirectory The working directory for the Python process
         * @return This builder
         */
        public Builder workingDirectory(@Nullable Path workingDirectory) {
            this.workingDirectory = workingDirectory;
            return this;
        }

        /**
         * Set the base pip packages directory.
         * When set and the required release version is not already available in the
         * Python interpreter, a version-specific subdirectory (e.g.,
         * {@code <pipPackagesPath>/8.74.1/}) is resolved and the openrewrite package is
         * automatically installed there via pip. Dev builds ({@code .dev0}) are not
         * installed this way and require the interpreter to already have the package.
         * Processes may share the directory, as parallel test forks do: each version is
         * installed into it once, however many of them start an RPC at the same time.
         *
         * @param pipPackagesPath The base directory under which version-specific pip packages are installed
         * @return This builder
         */
        public Builder pipPackagesPath(@Nullable Path pipPackagesPath) {
            this.pipPackagesPath = pipPackagesPath;
            return this;
        }

        /**
         * Set the directory where user-installed recipe packages live.
         * This directory is added to PYTHONPATH so the RPC server can
         * find recipe packages installed via pip.
         *
         * @param recipeInstallDir The directory containing recipe pip packages
         * @return This builder
         */
        public Builder recipeInstallDir(@Nullable Path recipeInstallDir) {
            this.recipeInstallDir = recipeInstallDir;
            return this;
        }

        /**
         * Point at a directory where the {@code openrewrite} engine is already installed (an
         * importable {@code rewrite} package and its dependencies). When set, that directory is put
         * on {@code PYTHONPATH} and <em>all</em> engine bootstrap/detection is skipped — no pip
         * install, no interpreter probes, no network. This is the seam an embedding host uses to
         * provide an engine it has provisioned out-of-band; it leaves the normal install-from-index
         * path as the fallback for everyone else.
         *
         * @param engineInstallDir The directory containing the installed engine, or {@code null}
         * @return This builder
         */
        public Builder engineInstallDir(@Nullable Path engineInstallDir) {
            return engineInstallDir(() -> engineInstallDir);
        }

        /**
         * Supplies the engine install directory, resolved once per thread that starts an RPC and
         * serialized across threads (see {@link #resolveUnderInstallLock}).
         * Returning {@code null} means "no pre-provisioned engine" (fall back to normal detection).
         * Because it runs at start, the supplier is the right place to do lazy, on-demand work such
         * as installing the engine before returning its directory.
         *
         * @param engineInstallDirSupplier Supplier for the installed-engine directory
         * @return This builder
         */
        public Builder engineInstallDir(Supplier<@Nullable Path> engineInstallDirSupplier) {
            this.engineInstallDirSupplier = engineInstallDirSupplier;
            return this;
        }

        /**
         * Set the Python language version to parse.
         * <p>
         * Supported values:
         * <ul>
         *   <li>"2" or "2.7" - Parse Python 2.7 code using parso</li>
         *   <li>"3" (default) - Parse Python 3 code using the standard ast module</li>
         * </ul>
         *
         * @param pythonVersion The Python version to parse (e.g., "2", "2.7", "3")
         * @return This builder
         */
        public Builder pythonVersion(String pythonVersion) {
            this.pythonVersion = pythonVersion;
            return this;
        }

        /**
         * Configures where recipes in the Python runtime write data table rows, conveyed via
         * the {@link org.openrewrite.rpc.request.SetDataTableStore} handshake.
         */
        public Builder dataTableStore(@Nullable DataTableStore dataTableStore) {
            this.dataTableStore = dataTableStore;
            return this;
        }

        @Override
        public PythonRewriteRpc get() {
            Path pythonPath = resolveUnderInstallLock(pythonPathSupplier);
            if (pythonPath == null) {
                pythonPath = findDefaultPythonPath();
            }

            String version = StringUtils.readFully(
                    PythonRewriteRpc.class.getResourceAsStream("/META-INF/rewrite-python-version.txt")).trim();
            boolean isDevBuild = version.isEmpty() || version.endsWith(".dev0") || "unspecified".equals(version);

            Path resolvedPipPackagesPath = null;
            // Explicit seam: the engineInstallDir supplier hands us an engine that the caller has
            // already provisioned out-of-band. Resolved lazily here so any such work only happens
            // when the RPC actually starts; when present, use it directly and skip all
            // bootstrap/detection — no network, no interpreter probes. Null → normal path.
            Path engineInstallDir = resolveUnderInstallLock(engineInstallDirSupplier);
            if (engineInstallDir != null) {
                resolvedPipPackagesPath = engineInstallDir;
            } else if (!isDevBuild) {
                // Known version (release or published pre-release) — try to find or
                // install the pinned version, falling back to any available install.
                if (pipPackagesPath != null && EngineInstall.isInstalled(pipPackagesPath.resolve(version), version)) {
                    resolvedPipPackagesPath = pipPackagesPath.resolve(version);
                } else if (hasRewriteVersion(pythonPath, version)) {
                    // Interpreter already has the right version; nothing to do
                } else if (pipPackagesPath != null) {
                    resolvedPipPackagesPath = installEngine(pythonPath, pipPackagesPath, version);
                } else if (canImportRewrite(pythonPath)) {
                    // Interpreter has a different version, but no pipPackagesPath to
                    // install the right one — proceed with what's available (e.g., CI
                    // running tests against a venv with an editable install)
                } else {
                    throw new IllegalStateException(
                            "The Python interpreter at " + pythonPath + " does not have openrewrite " + version + ". " +
                            "Either set pipPackagesPath to allow automatic installation, " +
                            "or install the package manually: pip install openrewrite==" + version);
                }
            } else {
                // Local dev build — require the interpreter to already have the rewrite
                // package (e.g., from a venv with an editable install).
                if (!canImportRewrite(pythonPath)) {
                    throw new IllegalStateException(
                            "The Python interpreter at " + pythonPath + " cannot import the 'rewrite' package. " +
                            "For development builds, run 'uv sync --extra dev' in the rewrite-python/rewrite/ " +
                            "directory to set up an editable install, then configure pythonPath to point to " +
                            "the venv's Python executable.");
                }
            }

            Stream<@Nullable String> cmd;

            // Use python -m rewrite.rpc.server to start the RPC server
            cmd = Stream.of(
                    pythonPath.toString(),
                    "-m", "rewrite.rpc.server",
                    log == null ? null : "--log-file=" + log.toAbsolutePath().normalize(),
                    metricsCsv == null ? null : "--metrics-csv=" + metricsCsv.toAbsolutePath().normalize(),
                    traceRpcMessages ? "--trace-rpc-messages" : null,
                    recipeInstallDir == null ? null : "--recipe-install-dir=" + recipeInstallDir.toAbsolutePath().normalize()
            );

            String[] cmdArr = cmd.filter(Objects::nonNull).toArray(String[]::new);
            Map<String, String> env = new LinkedHashMap<>(environment);

            // Set the Python version for the parser
            env.put("REWRITE_PYTHON_VERSION", pythonVersion);

            // Set up PYTHONPATH for the rewrite package
            List<String> pythonPathParts = new ArrayList<>();

            // Add pip packages path if the interpreter doesn't already have rewrite
            if (resolvedPipPackagesPath != null) {
                pythonPathParts.add(resolvedPipPackagesPath.toAbsolutePath().normalize().toString());
            }

            // Add recipe install directory to PYTHONPATH
            if (recipeInstallDir != null) {
                pythonPathParts.add(recipeInstallDir.toAbsolutePath().normalize().toString());
            }

            // If debug source path is set, use it
            if (debugRewriteSourcePath != null) {
                pythonPathParts.add(debugRewriteSourcePath.toAbsolutePath().normalize().toString());
            } else if (isDevBuild) {
                // For local dev builds, try to find the Python source in the project
                // structure (as a fallback for PYTHONPATH)
                Path basePath = workingDirectory != null ? workingDirectory : Paths.get(System.getProperty("user.dir"));

                // Check common locations
                Path[] searchPaths = {
                    basePath.resolve("rewrite-python/rewrite/src"),
                    basePath.resolve("rewrite/src"),
                    basePath.getParent() != null ? basePath.getParent().resolve("rewrite-python/rewrite/src") : null
                };

                for (Path searchPath : searchPaths) {
                    if (searchPath != null && Files.exists(searchPath.resolve("rewrite"))) {
                        pythonPathParts.add(searchPath.toAbsolutePath().normalize().toString());
                        break;
                    }
                }
            }

            // Add existing PYTHONPATH
            String existingPath = System.getenv("PYTHONPATH");
            if (existingPath != null && !existingPath.isEmpty()) {
                pythonPathParts.add(existingPath);
            }

            if (!pythonPathParts.isEmpty()) {
                env.put("PYTHONPATH", String.join(File.pathSeparator, pythonPathParts));
            }

            RewriteRpcProcess process = RewriteRpcProcess.forLanguage("python")
                    .command(cmdArr)
                    .workingDirectory(workingDirectory)
                    .stderrRedirect(log)
                    .environment(env)
                    .build();
            process.start();

            try {
                return (PythonRewriteRpc) new PythonRewriteRpc(process, marketplace, resolvers,
                        String.join(" ", cmdArr), process.environment())
                        .livenessCheck(process::getLivenessCheck)
                        .timeout(timeout)
                        .dataTableStore(dataTableStore)
                        .log(log == null ? null : new PrintStream(Files.newOutputStream(log, StandardOpenOption.APPEND, StandardOpenOption.CREATE)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private static final Object INSTALL_LOCK = new Object();

        static @Nullable Path resolveUnderInstallLock(Supplier<@Nullable Path> supplier) {
            synchronized (INSTALL_LOCK) {
                return supplier.get();
            }
        }

        /**
         * Checks whether the given Python interpreter can import the rewrite package
         * (any version) without PYTHONPATH modifications.
         */
        private static boolean canImportRewrite(Path pythonPath) {
            try {
                Process probe = new ProcessBuilder(
                        pythonPath.toString(), "-c", "import rewrite"
                ).redirectErrorStream(true).start();
                try (InputStream is = probe.getInputStream()) {
                    //noinspection StatementWithEmptyBody
                    while (is.read() != -1) {
                    }
                }
                return probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0;
            } catch (IOException | InterruptedException e) {
                return false;
            }
        }

        /**
         * Checks whether the given Python interpreter has a specific version of the
         * openrewrite package installed.
         */
        private static boolean hasRewriteVersion(Path pythonPath, String version) {
            try {
                Process probe = new ProcessBuilder(
                        pythonPath.toString(), "-c",
                        "from importlib.metadata import version; print(version('openrewrite'))"
                ).redirectErrorStream(true).start();
                String output;
                try (InputStream is = probe.getInputStream()) {
                    output = StringUtils.readFully(is).trim();
                }
                return probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0
                        && version.equals(output);
            } catch (IOException | InterruptedException e) {
                return false;
            }
        }

        /**
         * Whether Pyroscope profiling has been requested for the RPC subprocess, via
         * either the configured builder environment or the inherited process environment.
         * Drives whether the heavier, registry-only {@code [profiling]} extra is installed
         * alongside the base engine.
         */
        private boolean isProfilingRequested() {
            String fromBuilder = environment.get("PYROSCOPE_SERVER_ADDRESS");
            if (fromBuilder != null && !fromBuilder.trim().isEmpty()) {
                return true;
            }
            String fromProcess = System.getenv("PYROSCOPE_SERVER_ADDRESS");
            return fromProcess != null && !fromProcess.trim().isEmpty();
        }

        /**
         * Installs the pinned openrewrite package into {@code <pipPackagesPath>/<version>} unless it is installed there
         * already, and returns that directory. Every test fork of a build starts its own RPC, so several processes ask
         * for a version at once the first time a build needs it, and {@code pip install --target} is not safe to run
         * into one directory from several of them: one fails with "Directory not empty". {@link EngineInstall} installs
         * the version once, into a private directory moved into place when pip has finished, while the others wait and
         * then use it; and a directory that a crashed or raced install left without its completion marker is installed
         * again rather than used.
         */
        Path installEngine(Path pythonPath, Path pipPackagesPath, String version) {
            return EngineInstall.ensureInstalled(pipPackagesPath.resolve(version), version,
                    directory -> pipInstall(pythonPath, directory, version));
        }

        /**
         * Installs the pinned openrewrite package into {@code target} with pip.
         */
        private void pipInstall(Path pythonPath, Path target, String version) {
            try {
                // Install the lean engine by default. The [profiling] extra pulls in
                // pyroscope-io and its transitive (often native) dependencies, which most
                // deployments never use; request it only when PYROSCOPE_SERVER_ADDRESS is
                // set — the same signal the SDK init in rewrite.rpc.server gates on. The env
                // var may arrive through either the configured builder environment or the
                // inherited process environment, so check both. Keeping the default install
                // free of the profiling deps makes it resolvable from a restricted or offline
                // package source and keeps those extra packages off the parse path.
                String packageSpec = (isProfilingRequested() ? "openrewrite[profiling]==" : "openrewrite==") + version;
                ProcessBuilder pb = new ProcessBuilder(
                        pythonPath.toString(),
                        "-m", "pip", "install",
                        "--upgrade",
                        "--target=" + target.toAbsolutePath().normalize(),
                        packageSpec
                );
                pb.environment().putAll(environment);
                pb.redirectErrorStream(true);
                if (log != null) {
                    File logFile = log.toAbsolutePath().normalize().toFile();
                    pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
                }
                Process process = pb.start();
                String pipOutput = "";
                if (log == null) {
                    // Capture stdout+stderr so we can include it in error messages
                    try (InputStream is = process.getInputStream()) {
                        pipOutput = StringUtils.readFully(is);
                    }
                }
                boolean completed = process.waitFor(2, TimeUnit.MINUTES);

                if (!completed) {
                    process.destroyForcibly();
                    throw new RuntimeException("Timed out bootstrapping " + packageSpec);
                }

                int exitCode = process.exitValue();
                if (exitCode != 0) {
                    String message = "Failed to install " + packageSpec +
                            " (pip exited with code " + exitCode + ")";
                    if (!pipOutput.isEmpty()) {
                        message += ":\n" + pipOutput.trim();
                    } else if (log != null) {
                        message += ". See " + log.toAbsolutePath().normalize() + " for details";
                    }
                    throw new RuntimeException(message);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to bootstrap openrewrite package", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while bootstrapping openrewrite package", e);
            }
        }
    }
}
