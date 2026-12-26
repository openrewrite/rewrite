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
package org.openrewrite.csharp.rpc;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.DataTableStore;
import org.openrewrite.ExecutionContext;
import org.openrewrite.FileAttributes;
import org.openrewrite.ParseExceptionResult;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.csharp.CSharpParser;
import org.openrewrite.csharp.CsprojParser;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.internal.rpc.JavaTypeReceiver;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.marker.Markers;
import org.openrewrite.marketplace.RecipeBundleResolver;
import org.openrewrite.marketplace.RecipeMarketplace;
import org.openrewrite.quark.Quark;
import org.openrewrite.rpc.RewriteRpc;
import org.openrewrite.rpc.RewriteRpcProcess;
import org.openrewrite.rpc.RewriteRpcProcessManager;
import org.openrewrite.rpc.RpcObjectData;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.internal.EngineInstall;
import org.openrewrite.rpc.request.GetObjectResponse;
import org.openrewrite.tree.ParseError;
import org.openrewrite.tree.ParsingEventListener;
import org.openrewrite.tree.ParsingExecutionContextView;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

@Getter
public class CSharpRewriteRpc extends RewriteRpc {
    private static final RewriteRpcProcessManager<CSharpRewriteRpc> MANAGER = new RewriteRpcProcessManager<>(builder());

    /**
     * The command used to start the RPC process. Useful for logging and diagnostics.
     */
    private final String command;
    private final Map<String, String> commandEnv;
    private final RewriteRpcProcess process;

    @Getter(AccessLevel.NONE)
    private final AtomicLong restoreTimeMs = new AtomicLong();

    CSharpRewriteRpc(RewriteRpcProcess process, RecipeMarketplace marketplace, List<RecipeBundleResolver> resolvers, String command, Map<String, String> commandEnv) {
        super(process.getRpcClient(), marketplace, resolvers);
        this.command = command;
        this.commandEnv = commandEnv;
        this.process = process;
    }

    /**
     * Total milliseconds this engine has spent restoring NuGet dependencies across every
     * {@link #parseSolution} call.
     */
    public long getRestoreTimeMs() {
        return restoreTimeMs.get();
    }

    public static @Nullable CSharpRewriteRpc get() {
        return MANAGER.get();
    }

    public static CSharpRewriteRpc getOrStart() {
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

    public InstallRecipesResponse installRecipes(java.io.File recipes) {
        return send(
                "InstallRecipes",
                new InstallRecipesByFile(recipes.getAbsoluteFile().toPath()),
                InstallRecipesResponse.class
        );
    }

    public InstallRecipesResponse installRecipes(String packageName) {
        return installRecipes(packageName, null);
    }

    public InstallRecipesResponse installRecipes(String packageName, @Nullable String version) {
        return send(
                "InstallRecipes",
                new InstallRecipesByPackage(
                        new InstallRecipesByPackage.Package(packageName, version)),
                InstallRecipesResponse.class
        );
    }

    public static void resetCurrent() {
        MANAGER.reset();
    }

    /**
     * Parses a .sln or .csproj file via MSBuildWorkspace on the C# side.
     * The C# side loads the solution/project, resolves all references,
     * discovers source files, and parses with correct type attribution.
     *
     * @param path    Path to the .sln or .csproj file
     * @param rootDir Repository root directory for computing relative source paths
     * @param ctx     Execution context for parsing
     * @return Stream of parsed source files
     */
    public Stream<SourceFile> parseSolution(Path path, Path rootDir, ExecutionContext ctx) {
        // Nothing is asked of the C# side until the stream is consumed
        return StreamSupport.stream(() -> {
            SolutionParse parse = startParseSolution(path, rootDir, ctx);
            return Stream.concat(parse.getProjectFiles().stream(), parse.getSourceFiles()).spliterator();
        }, Spliterator.ORDERED, false);
    }

    /**
     * Starts parsing a .sln or .csproj file on the C# side and returns its project files, which carry the resolved
     * packages on their {@link org.openrewrite.csharp.marker.MSBuildProject} markers, before any source file is
     * parsed. The source files follow from {@link SolutionParse#getSourceFiles()}.
     *
     * @param path    Path to the .sln or .csproj file
     * @param rootDir Repository root directory for computing relative source paths
     * @param ctx     Execution context for parsing
     * @return The parse under way
     */
    public SolutionParse startParseSolution(Path path, Path rootDir, ExecutionContext ctx) {
        return startParseSolution(path, rootDir, ctx, Collections.emptyList());
    }

    /**
     * Starts parsing a .sln or .csproj file as {@link #startParseSolution(Path, Path, ExecutionContext)} does, without
     * the projects another parse of the same repository already emitted. A repository's solutions often share
     * projects, and each solution would otherwise parse every file of them again.
     *
     * @param path           Path to the .sln or .csproj file
     * @param rootDir        Repository root directory for computing relative source paths
     * @param ctx            Execution context for parsing
     * @param parsedProjects The project files earlier parses returned from {@link SolutionParse#getProjectFiles()},
     *                       as full paths or as paths relative to {@code rootDir}. They and their source files are
     *                       left out, and a solution that declares no other project is not loaded.
     * @return The parse under way
     */
    public SolutionParse startParseSolution(Path path, Path rootDir, ExecutionContext ctx, Collection<Path> parsedProjects) {
        return new SolutionParse(path, rootDir, ctx, parsedProjects);
    }

    /**
     * How many streamed parses are under way, and the last ref the C# side had issued before the first of them
     * started. Both sides forget the refs issued while they ran once the last ends, so that the types of every
     * parse are not held for as long as the process runs.
     */
    @Getter(AccessLevel.NONE)
    private int streamedParses;

    @Getter(AccessLevel.NONE)
    private int streamedParsesRefCheckpoint;

    /**
     * A parse of a .sln or .csproj on the C# side, which hands each file over as it is parsed. Neither side keeps a
     * file once it is handed over.
     */
    public final class SolutionParse {
        private final Path rootDir;
        private final ExecutionContext ctx;
        private final ParsingEventListener parsingListener;
        private final List<SourceFile> projectFiles = new ArrayList<>();
        private final List<ParseSolutionResponse.Item> pending = new ArrayList<>();
        private @Nullable String next;
        private boolean sourceFilesTaken;

        private SolutionParse(Path path, Path rootDir, ExecutionContext ctx, Collection<Path> parsedProjects) {
            this.rootDir = rootDir;
            this.ctx = ctx;
            this.parsingListener = ParsingExecutionContextView.view(ctx).getParsingListener();

            Map<String, Object> options = new HashMap<>();
            options.put(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT,
                    ctx.getMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, true));

            parsingListener.intermediateMessage("Starting C# solution parsing: " + path);
            ParseSolutionResponse response = send("ParseSolution", new ParseSolution(path, rootDir, options, true, new ArrayList<>(parsedProjects)),
                    ParseSolutionResponse.class);
            restoreTimeMs.addAndGet(response.getRestoreTimeMs());
            next = response.getNext();
            if (next != null && streamedParses++ == 0) {
                streamedParsesRefCheckpoint = refCheckpoint()[1];
            }

            // Project files carry the resolved packages, so a consumer can read them before the sources. A server
            // that predates streaming answers with every file, in no such order.
            for (ParseSolutionResponse.Item item : response.getItems()) {
                if (isProjectFile(item)) {
                    projectFiles.add(take(item));
                } else {
                    pending.add(item);
                }
            }
            parsingListener.intermediateMessage(next == null ?
                    String.format("Discovered %,d files to parse", response.getItems().size()) :
                    String.format("Discovered %,d project files", projectFiles.size()));
        }

        /**
         * The project files, as {@link org.openrewrite.xml.tree.Xml.Document}s.
         */
        public List<SourceFile> getProjectFiles() {
            return projectFiles;
        }

        /**
         * The source files, each parsed as it is asked for. This can be consumed once.
         */
        public Stream<SourceFile> getSourceFiles() {
            if (sourceFilesTaken) {
                throw new IllegalStateException("The source files of a parse can be taken once");
            }
            sourceFilesTaken = true;
            return StreamSupport.stream(new Spliterator<SourceFile>() {
                private int index;

                @Override
                public boolean tryAdvance(Consumer<? super SourceFile> action) {
                    while (index >= pending.size()) {
                        if (next == null) {
                            return false;
                        }
                        ParseSolutionResponse response = send("ParseSolutionNext", new ParseSolutionNext(next),
                                ParseSolutionResponse.class);
                        pending.clear();
                        pending.addAll(response.getItems());
                        index = 0;
                        next = response.getNext();
                        if (next == null && --streamedParses == 0) {
                            forgetRemoteRefs(streamedParsesRefCheckpoint);
                        }
                    }
                    action.accept(take(pending.get(index++)));
                    return true;
                }

                @Override
                public @Nullable Spliterator<SourceFile> trySplit() {
                    return null;
                }

                @Override
                public long estimateSize() {
                    return Long.MAX_VALUE;
                }

                @Override
                public int characteristics() {
                    return ORDERED;
                }
            }, false);
        }

        private boolean isProjectFile(ParseSolutionResponse.Item item) {
            return "org.openrewrite.xml.tree.Xml$Document".equals(item.getSourceFileType());
        }

        /**
         * The file an item names, received and then dropped by both sides.
         */
        private SourceFile take(ParseSolutionResponse.Item item) {
            if (Quark.class.getName().equals(item.getSourceFileType())) {
                // Oversize file the C# side declined to parse; build the Quark locally
                // from its path (plus file attributes) — no content on the wire.
                Path sourcePath = Paths.get(Objects.requireNonNull(item.getSourcePath()));
                return new Quark(Tree.randomId(), sourcePath, Markers.EMPTY, null,
                        FileAttributes.fromPath(rootDir.resolve(sourcePath)));
            }

            SourceFile sourceFile;
            try {
                sourceFile = getObject(item.getId(), item.getSourceFileType());
            } catch (Exception e) {
                if (item.getSourcePath() == null) {
                    throw e;
                }
                sourceFile = parseError(item, e);
            } finally {
                evict(item.getId());
            }
            parsingListener.startedParsing(Parser.Input.fromFile(sourceFile.getSourcePath()));
            return sourceFile;
        }

        private SourceFile parseError(ParseSolutionResponse.Item item, Exception e) {
            Parser parser = isProjectFile(item) ?
                    CsprojParser.builder().build() :
                    CSharpParser.builder().build();
            Path sourcePath = Paths.get(Objects.requireNonNull(item.getSourcePath()));
            try {
                return ParseError.build(parser, Parser.Input.fromFile(rootDir.resolve(sourcePath)), rootDir, ctx, e);
            } catch (Exception unreadable) {
                return new ParseError(Tree.randomId(),
                        new Markers(Tree.randomId(), Collections.singletonList(ParseExceptionResult.build(parser, e))),
                        sourcePath, null, null, false, null, "", null);
            }
        }
    }

    /**
     * Enumerate the public API of {@code ownAssemblies} into {@code JavaType}, resolving
     * symbols against {@code referenceAssemblies} (the reference closure — other packages'
     * assemblies plus the BCL). Returns one {@link org.openrewrite.java.tree.JavaType.FullyQualified}
     * per top-level public type the own assemblies define, with complete members and methods;
     * types they reference but don't define come back shallow (FQN only), for the caller to resolve.
     * <p>
     * Streaming: the engine sends the FQNs the own assemblies define first ({@code onFqns}, so the
     * caller knows which names this package defines up front), then each defined type ({@code onType}) as
     * a ref-deduplicated object stream (the same wire format {@code getObject} uses) so a shared type
     * is transferred once and the caller never holds the whole list. A fresh ref space per call keeps it
     * self-contained.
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

    public static Builder builder() {
        return new Builder();
    }

    @RequiredArgsConstructor
    public static class Builder implements Supplier<CSharpRewriteRpc> {
        static final String TOOL_COMMAND = "rewrite-csharp";
        private static final String NUGET_PACKAGE_ID = "OpenRewrite.CSharp.Tool";

        private RecipeMarketplace marketplace = new RecipeMarketplace();
        private List<RecipeBundleResolver> resolvers = new ArrayList<>();
        private final Map<String, String> environment = new HashMap<>();
        private static final Path DEFAULT_DOTNET_PATH = Paths.get("dotnet");
        private Supplier<@Nullable Path> dotnetPathSupplier = () -> DEFAULT_DOTNET_PATH;
        private @Nullable Path csharpServerEntry;
        private @Nullable Path log;
        private @Nullable Path metricsCsv;
        private Duration timeout = Duration.ofSeconds(60);
        private boolean traceRpcMessages;
        private @Nullable Path workingDirectory;
        private @Nullable Path recipeInstallDir;
        private @Nullable Path profileOutputPath;
        private @Nullable DataTableStore dataTableStore;

        public Builder marketplace(RecipeMarketplace marketplace) {
            this.marketplace = marketplace;
            return this;
        }

        /**
         * A mutable list of resolvers that will be used by the RPC's PrepareRecipe handler.
         * Since the list is captured by reference, resolvers added after construction will
         * be visible to the handler.
         */
        public Builder resolvers(List<RecipeBundleResolver> resolvers) {
            this.resolvers = resolvers;
            return this;
        }

        /**
         * Path to the dotnet executable.
         *
         * @param dotnetPath The path to the dotnet executable (e.g., "dotnet", "/usr/local/share/dotnet/dotnet")
         * @return This builder
         */
        public Builder dotnetPath(Path dotnetPath) {
            return dotnetPath(() -> dotnetPath);
        }

        /**
         * Supplies the path to the dotnet executable. The supplier is invoked at most
         * once, when the RPC is first started. Returning {@code null} uses the built-in
         * default (same as not configuring the path at all). Exceptions thrown by the
         * supplier propagate out of the RPC-start call.
         *
         * @param dotnetPathSupplier Supplier for the path to the dotnet executable
         * @return This builder
         */
        public Builder dotnetPath(Supplier<@Nullable Path> dotnetPathSupplier) {
            this.dotnetPathSupplier = dotnetPathSupplier;
            return this;
        }

        /**
         * Explicit entry point for the C# RPC server, primarily for tests.
         * When set, the server is launched via {@code dotnet run --project <path>}
         * (for {@code .csproj}) or {@code dotnet <path>} (for DLLs), bypassing
         * global tool auto-install.
         */
        public Builder csharpServerEntry(Path csharpServerEntry) {
            this.csharpServerEntry = csharpServerEntry;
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

        public Builder dataTableStore(@Nullable DataTableStore dataTableStore) {
            this.dataTableStore = dataTableStore;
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
         * Set the working directory for the dotnet process. Ignored when the server entry is a
         * {@code .csproj}: {@code dotnet run} resolves the SDK from its working directory, so it
         * runs from the project's directory to avoid the SDK pin in the target repository's
         * {@code global.json}.
         *
         * @param workingDirectory The working directory for the dotnet process
         * @return This builder
         */
        public Builder workingDirectory(@Nullable Path workingDirectory) {
            this.workingDirectory = workingDirectory;
            return this;
        }

        /**
         * Directory in which the server creates its recipe project (where
         * {@code dotnet add package} resolves recipe NuGet packages). Set this so a
         * caller-written {@code NuGet.config} co-located in the directory is honored
         * by dotnet's project-directory config discovery.
         *
         * @param recipeInstallDir The directory to create the recipe project in
         * @return This builder
         */
        public Builder recipeInstallDir(@Nullable Path recipeInstallDir) {
            this.recipeInstallDir = recipeInstallDir;
            return this;
        }

        /**
         * Enable .NET EventPipe profiling on the C# process. Captures CPU sampling,
         * GC events, sampled allocations, and runtime counters into a {@code .nettrace}
         * file that can be analyzed with {@code dotnet-trace convert}, PerfView, or
         * Visual Studio.
         *
         * @param outputPath Path for the {@code .nettrace} output file
         * @return This builder
         */
        public Builder profile(Path outputPath) {
            this.profileOutputPath = outputPath;
            return this;
        }

        @Override
        public CSharpRewriteRpc get() {
            Path dotnetPath = dotnetPathSupplier.get();
            if (dotnetPath == null) {
                dotnetPath = DEFAULT_DOTNET_PATH;
            }

            Stream<@Nullable String> cmd;

            // An explicit builder value wins; otherwise fall back to the
            // REWRITE_DOTNET_RPC_SERVER environment variable so a source .csproj
            // or a pre-built dll/exe can be selected without code changes (local
            // cross-repo development, parallel git worktrees). A .csproj is launched
            // via `dotnet run --project`; anything else is treated as a server entry
            // assembly/executable run directly.
            Path serverEntry = csharpServerEntry;
            if (serverEntry == null) {
                String envServerEntry = System.getenv("REWRITE_DOTNET_RPC_SERVER");
                if (envServerEntry != null && !envServerEntry.isEmpty()) {
                    serverEntry = Paths.get(envServerEntry);
                }
            }

            if (serverEntry != null) {
                if (serverEntry.toString().endsWith(".csproj")) {
                    cmd = buildCsprojCommand(dotnetPath, serverEntry);
                } else {
                    cmd = Stream.of(
                            dotnetPath.toString(),
                            serverEntry.toAbsolutePath().normalize().toString(),
                            log == null ? null : "--log-file=" + log.toAbsolutePath().normalize(),
                            metricsCsv == null ? null : "--metrics-csv=" + metricsCsv.toAbsolutePath().normalize(),
                            traceRpcMessages ? "--trace-rpc-messages" : null,
                            recipeInstallDir == null ? null : "--recipe-install-dir=" + recipeInstallDir.toAbsolutePath().normalize()
                    );
                }
            } else {
                // Install and run the tool from a persistent tool-path, bypassing
                // dotnet tool exec which has auth issues with private feeds (dotnet/sdk#51375).
                // REWRITE_DOTNET_RPC_SERVER_VERSION overrides the embedded version so a
                // specific package version of the tool can be pinned without rebuilding.
                String version = System.getenv("REWRITE_DOTNET_RPC_SERVER_VERSION");
                if (version == null || version.isEmpty()) {
                    version = StringUtils.readFully(
                            CSharpRewriteRpc.class.getResourceAsStream("/META-INF/rewrite-csharp-version.txt")).trim();
                }
                cmd = buildToolPathCommand(dotnetPath, version);
            }

            return startProcess(cmd, dotnetPath, processWorkingDirectory(serverEntry, workingDirectory));
        }

        static @Nullable Path processWorkingDirectory(@Nullable Path serverEntry, @Nullable Path workingDirectory) {
            return serverEntry != null && serverEntry.toString().endsWith(".csproj") ?
                    serverEntry.toAbsolutePath().normalize().getParent() :
                    workingDirectory;
        }

        private CSharpRewriteRpc startProcess(Stream<@Nullable String> cmd, Path dotnetPath, @Nullable Path processWorkingDirectory) {
            String[] cmdArr = cmd.filter(Objects::nonNull).toArray(String[]::new);
            Map<String, String> env = new LinkedHashMap<>(environment);

            // The tool is launched as a self-contained apphost (not via the `dotnet`
            // muxer), so it must locate the shared runtime itself. When DOTNET_ROOT is
            // unset and the runtime isn't at a registered install location for the
            // apphost's architecture, launch fails ("You must install .NET ..."). This
            // bites on hosts where `dotnet` lives in a bin/ dir separate from the runtime
            // (e.g. Homebrew, where the binary is under bin/ but the runtime under
            // libexec/), and on arm64 machines using an x64 dotnet. Derive DOTNET_ROOT
            // from the resolved dotnet and set it if the caller hasn't.
            if (!env.containsKey("DOTNET_ROOT")) {
                Path dotnetRoot = resolveDotnetRoot(dotnetPath);
                if (dotnetRoot != null) {
                    env.put("DOTNET_ROOT", dotnetRoot.toString());
                }
            }

            if (profileOutputPath != null) {
                env.put("DOTNET_EnableEventPipe", "1");
                env.put("DOTNET_EventPipeOutputPath", profileOutputPath.toAbsolutePath().normalize().toString());
                env.put("DOTNET_EventPipeOutputStreaming", "1");
                env.put("DOTNET_EventPipeCircularMB", "256");
                env.put("DOTNET_EventPipeConfig",
                        "Microsoft-DotNETCore-SampleProfiler:0:5;" +
                        "Microsoft-Windows-DotNETRuntime:2088009:4;" +
                        "System.Runtime:0:4");
            }

            RewriteRpcProcess process = RewriteRpcProcess.forLanguage("csharp")
                    .command(cmdArr)
                    .workingDirectory(processWorkingDirectory)
                    .stderrRedirect(log)
                    .environment(env)
                    .build();
            process.start();

            try {
                return (CSharpRewriteRpc) new CSharpRewriteRpc(process, marketplace, resolvers,
                        String.join(" ", cmdArr), process.environment())
                        .livenessCheck(process::getLivenessCheck)
                        .timeout(timeout)
                        .dataTableStore(dataTableStore)
                        .log(log == null ? null : new PrintStream(Files.newOutputStream(log, StandardOpenOption.APPEND, StandardOpenOption.CREATE)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /**
         * Derive the {@code DOTNET_ROOT} (the directory containing {@code shared/}) for a
         * resolved {@code dotnet} executable by parsing {@code dotnet --list-runtimes}, whose
         * lines look like {@code Microsoft.NETCore.App 10.0.2 [/path/to/dotnet/shared/Microsoft.NETCore.App]}.
         * The root is two levels up from that path ({@code .../shared/Microsoft.NETCore.App} →
         * {@code .../shared} → root). Returns {@code null} if it can't be determined; callers
         * then fall back to the apphost's own resolution.
         */
        private static @Nullable Path resolveDotnetRoot(Path dotnetPath) {
            Path resolved = null;
            try {
                Process p = new ProcessBuilder(dotnetPath.toString(), "--list-runtimes")
                        .redirectErrorStream(false)
                        .start();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        int lb = line.indexOf('[');
                        int rb = line.lastIndexOf(']');
                        if (lb >= 0 && rb > lb) {
                            Path sharedAppDir = Paths.get(line.substring(lb + 1, rb).trim());
                            Path shared = sharedAppDir.getParent();
                            Path root = shared == null ? null : shared.getParent();
                            if (root != null && Files.isDirectory(root)) {
                                resolved = root;
                                break;
                            }
                        }
                    }
                }
                p.waitFor();
            } catch (IOException | InterruptedException ignored) {
                // Best effort: leave DOTNET_ROOT unset and let the apphost resolve.
            }
            return resolved;
        }

        private Stream<@Nullable String> buildCsprojCommand(Path dotnetPath, Path csproj) {
            return Stream.of(
                    dotnetPath.toString(),
                    "run",
                    "--project", csproj.toAbsolutePath().normalize().toString(),
                    "--framework", "net10.0",
                    // Never let `dotnet run` build/restore here: the caller is expected to have
                    // already built the tool (the Gradle integTest depends on csharpBuild). An
                    // implicit restore/build streams MSBuild + NuGet audit output (e.g. NU1903
                    // vulnerability warnings) to stdout, which is the JSON-RPC pipe. That corrupts
                    // the stream: the Java peer rejects the non-Content-Length text and replies
                    // with id-less JSON-RPC errors, which crash the C# SystemTextJsonFormatter
                    // ("Non-default ID required"). --no-build also implies --no-restore.
                    "--no-build",
                    log == null ? null : "--log-file=" + log.toAbsolutePath().normalize(),
                    metricsCsv == null ? null : "--metrics-csv=" + metricsCsv.toAbsolutePath().normalize(),
                    traceRpcMessages ? "--trace-rpc-messages" : null,
                    recipeInstallDir == null ? null : "--recipe-install-dir=" + recipeInstallDir.toAbsolutePath().normalize()
            );
        }

        /**
         * Ensures the tool is installed at a persistent tool-path and returns a command
         * to run it directly. This bypasses {@code dotnet tool exec} entirely, working
         * around https://github.com/dotnet/sdk/issues/51375 where {@code dotnet tool exec}
         * fails to authenticate against private NuGet feeds.
         * <p>
         * Uses {@code dotnet tool install --tool-path} which handles authentication
         * correctly. The tool-path is version-specific so multiple versions can coexist;
         * concurrent installs of the <em>same</em> version (parallel Gradle test forks
         * hitting a fresh daily snapshot) are made once, by {@link #installTool}.
         */
        private Stream<@Nullable String> buildToolPathCommand(Path dotnetPath, String version) {
            Path toolsDir = Paths.get(System.getProperty("user.home"), ".dotnet", "rewrite-tools");
            Path toolExecutable = installTool(toolsDir, version,
                    toolPath -> runDotnetInstall(dotnetPath, version, toolPath)).resolve(TOOL_COMMAND);

            return Stream.of(
                    toolExecutable.toAbsolutePath().normalize().toString(),
                    log == null ? null : "--log-file=" + log.toAbsolutePath().normalize(),
                    metricsCsv == null ? null : "--metrics-csv=" + metricsCsv.toAbsolutePath().normalize(),
                    traceRpcMessages ? "--trace-rpc-messages" : null,
                    recipeInstallDir == null ? null : "--recipe-install-dir=" + recipeInstallDir.toAbsolutePath().normalize()
            );
        }

        /**
         * The tool-path {@code <toolsDir>/<version>}, with the tool installed in it by {@code install} unless it already
         * was. {@code dotnet tool install} is not safe to run concurrently into a single {@code --tool-path}: racing
         * installs of the same not-yet-cached version fail with "Directory not empty". Gradle runs test forks in
         * parallel (one JVM per core), each lazily triggering an install of the same daily snapshot, so the install is
         * made once ({@link EngineInstall}): into a private directory that is moved into place once the tool is in it,
         * while the other threads and processes wait on a lock beside it and then use it. A tool-path that a crashed
         * install left without its completion marker is installed again rather than run. The tool's shim names its
         * entry point relative to itself, so the tool runs from where it is moved.
         */
        static Path installTool(Path toolsDir, String version, EngineInstall.Installer install) {
            return EngineInstall.ensureInstalled(toolsDir.resolve(version), version, toolPath -> {
                install.install(toolPath);
                if (!Files.isRegularFile(toolPath.resolve(TOOL_COMMAND))) {
                    throw new IllegalStateException("Installing " + NUGET_PACKAGE_ID + "@" + version + " left no " +
                                                    TOOL_COMMAND + " in " + toolPath);
                }
            });
        }

        private void runDotnetInstall(Path dotnetPath, String version, Path toolPath) {
            Path installCwd = null;
            try {
                Files.createDirectories(toolPath);

                List<String> installCmd = new ArrayList<>(Arrays.asList(
                        dotnetPath.toString(),
                        "tool", "install",
                        NUGET_PACKAGE_ID,
                        "--version", version,
                        "--tool-path", toolPath.toString(),
                        "--ignore-failed-sources"
                ));

                // When the tool package exists in the NuGet global cache (e.g. from publishToMavenLocal),
                // add it as a source so the install can resolve it without remote feeds
                Path globalCachePath = Paths.get(System.getProperty("user.home"),
                        ".nuget", "packages", NUGET_PACKAGE_ID.toLowerCase(), version);
                if (Files.isDirectory(globalCachePath)) {
                    installCmd.addAll(Arrays.asList("--add-source", globalCachePath.toString()));
                }

                ProcessBuilder pb = new ProcessBuilder(installCmd);
                // Run from a fresh, empty temp directory so NuGet's working-directory config
                // walk finds no repo-level nuget.config up the hierarchy. Such a config could
                // <clear/> global sources or enable <packageSourceMapping> that rejects
                // --add-source with "The --add-source option cannot be combined with package
                // source mapping". User- and machine-level config still apply, since they are
                // discovered independently of the working directory.
                installCwd = Files.createTempDirectory("rewrite-csharp-tool-install");
                pb.directory(installCwd.toFile());
                pb.environment().putAll(environment);
                pb.redirectErrorStream(true);
                Process process = pb.start();
                String output = StringUtils.readFully(process.getInputStream());
                int exitCode = process.waitFor();

                if (exitCode != 0) {
                    throw new RuntimeException(
                            "Failed to install " + NUGET_PACKAGE_ID + "@" + version +
                            " to " + toolPath + " (exit code " + exitCode + "): " + output);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to install " + NUGET_PACKAGE_ID + "@" + version, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while installing " + NUGET_PACKAGE_ID + "@" + version, e);
            } finally {
                if (installCwd != null) {
                    try {
                        Files.deleteIfExists(installCwd);
                    } catch (IOException ignored) {
                        // Best effort: the temp directory is empty and harmless if it lingers.
                    }
                }
            }
        }
    }
}
