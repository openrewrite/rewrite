/*
 * Copyright 2026 the original author or authors.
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
using System.Collections;
using System.Collections.Concurrent;
using System.Threading.Channels;
using System.Diagnostics;
using System.Globalization;
using System.Reflection;
using System.Runtime.Loader;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using System.Xml.Linq;
using NuGet.Frameworks;
using OpenRewrite.Core;
using OpenRewrite.Core.Rpc;
using OpenRewrite.Java;
using Serilog;
using StreamJsonRpc;
using StreamJsonRpc.Protocol;
using StreamJsonRpc.Reflection;
using static OpenRewrite.Core.Rpc.RpcObjectData.ObjectState;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;
using OpenRewrite.CSharp.NuGet;

namespace OpenRewrite.CSharp.Rpc;

public class RewriteRpcServer
{
    private static RewriteRpcServer? _current;

    /// <summary>
    /// The current RPC server instance, or null if not running.
    /// Used by RpcVisitor and Preconditions to delegate to the Java peer.
    /// </summary>
    public static RewriteRpcServer? Current => _current;

    /// <summary>
    /// Sets the current RPC server instance. Used by test infrastructure to wire up
    /// an RPC connection to a Java process without going through RunAsync().
    /// Matches the JavaScript pattern: RewriteRpc.set(value) / RewriteRpc.get().
    /// </summary>
    public static void SetCurrent(RewriteRpcServer? server) => _current = server;

    private readonly RecipeMarketplace _marketplace;

    // Recipe name -> the package that contributed it, recorded at install time and persisted for the
    // process lifetime so GetMarketplace can attribute each row even when a later install is a no-op.
    private readonly ConcurrentDictionary<string, string> _recipeOrigin = new();

    private readonly ConcurrentDictionary<string, Recipe> _preparedRecipes = new();
    private readonly ConcurrentDictionary<string, (object Accumulator, bool EditedSinceScan)> _recipeAccumulators = new();
    // Visitor names (edit:<id>, scan:<id>) whose Check precondition the host evaluates, as hoisted by PrepareRecipe
    private readonly ConcurrentDictionary<string, bool> _hoistedVisitors = new();
    private readonly ConcurrentDictionary<string, ExecutionContext> _executionContexts = new();

    private volatile IDataTableStore? _configuredDataTableStore;

    private string? _recipesProjectDir;
    private readonly string? _recipeInstallDir;
    private JsonRpc? _jsonRpc;
    private DotNetBuildContext? _buildContext;

    /// <summary>
    /// Objects that have been parsed locally and are available for remote access.
    /// </summary>
    private readonly ConcurrentDictionary<string, object?> _localObjects = new();

    /// <summary>
    /// Our understanding of the remote's state of objects.
    /// </summary>
    private readonly ConcurrentDictionary<string, object?> _remoteObjects = new();

    /// <summary>
    /// Referentially deduplicated objects and their ref IDs.
    /// </summary>
    /// <summary>One in-flight transfer per object id, mirroring Java's inProgressGetRpcObjects.</summary>
    private readonly ConcurrentDictionary<string, Lazy<Channel<List<RpcObjectData>>>> _inProgressGetObject = new();

    internal int BatchSize = 1000;

    private readonly RpcRefs _localRefs = new();

    /// <summary>
    /// Refs received from the remote process (Java) for deduplication.
    /// </summary>
    private readonly ConcurrentDictionary<int, object> _remoteRefs = new();

    /// <summary>
    /// Ref high-water per source file (send-side highest id issued, receive-side max _remoteRefs
    /// key), captured before first visit so <see cref="Evict"/> rolls back exactly its refs.
    /// </summary>
    private readonly ConcurrentDictionary<string, (int LocalRefs, int RemoteRefsMax)> _refCheckpoints = new();

    /// <summary>
    /// DependencyTypes pages its (potentially hundreds-of-MB) response: the full RpcObjectData list
    /// is built once, cached keyed by coordinate, and handed back one
    /// <see cref="DependencyTypesBatchSize"/> slice per repeated identical request — the Java
    /// RpcReceiveQueue re-pulls when its local batch empties. Evicted once drained. Concurrent so
    /// independent dependency builds (distinct keys) proceed in parallel under StreamJsonRpc's
    /// concurrent dispatch; pulls for a single key are strictly sequential (the client awaits each
    /// response before re-pulling), so a key's list is never mutated concurrently — the same
    /// serial-per-key assumption the JS/Go/Python engines rely on.
    /// </summary>
    private readonly ConcurrentDictionary<string, List<RpcObjectData>> _pendingDependencyTypes = new();

    /// <summary>Items per DependencyTypes slice; 1000 matches the JS/Go/Python engines. Overridable for tests.</summary>
    internal int DependencyTypesBatchSize = 1000;

    /// <summary>
    /// Connects this server to a remote JSON-RPC peer and starts listening. Pass a
    /// <see cref="StringErrorDataJsonRpc"/>, which also runs each notification in arrival order.
    /// </summary>
    public void Connect(JsonRpc jsonRpc)
    {
        _jsonRpc = jsonRpc;
        jsonRpc.SynchronizationContext = new StringErrorDataJsonRpc.ReaderOrPool();
        jsonRpc.AddLocalRpcTarget(this);
        jsonRpc.StartListening();
    }

    public RewriteRpcServer(RecipeMarketplace marketplace, string? recipeInstallDir = null)
    {
        _marketplace = marketplace;
        _recipeInstallDir = recipeInstallDir;

        // Register type name overrides for nagoya types that don't match Java names
        RpcSendQueue.RegisterJavaTypeName(typeof(CsLambda),
            "org.openrewrite.csharp.tree.Cs$Lambda");
        // Cs-prefixed types in C# that correspond to unprefixed Java names
        RpcSendQueue.RegisterJavaTypeName(typeof(CsBinary),
            "org.openrewrite.csharp.tree.Cs$Binary");
        RpcSendQueue.RegisterJavaTypeName(typeof(CsUnary),
            "org.openrewrite.csharp.tree.Cs$Unary");

        // Structured XML doc-comment tree — nested C# types map to the Java CsDocComment model.
        RpcSendQueue.RegisterJavaTypeName(typeof(CsDocComment.DocComment),
            "org.openrewrite.csharp.tree.CsDocComment$DocComment");
        RpcSendQueue.RegisterJavaTypeName(typeof(CsDocComment.XmlElement),
            "org.openrewrite.csharp.tree.CsDocComment$XmlElement");
        RpcSendQueue.RegisterJavaTypeName(typeof(CsDocComment.XmlEmptyElement),
            "org.openrewrite.csharp.tree.CsDocComment$XmlEmptyElement");
        RpcSendQueue.RegisterJavaTypeName(typeof(CsDocComment.XmlText),
            "org.openrewrite.csharp.tree.CsDocComment$XmlText");
        RpcSendQueue.RegisterJavaTypeName(typeof(CsDocComment.XmlAttribute),
            "org.openrewrite.csharp.tree.CsDocComment$XmlAttribute");
        RpcSendQueue.RegisterJavaTypeName(typeof(CsDocComment.XmlCrefAttribute),
            "org.openrewrite.csharp.tree.CsDocComment$XmlCrefAttribute");
        RpcSendQueue.RegisterJavaTypeName(typeof(CsDocComment.XmlNameAttribute),
            "org.openrewrite.csharp.tree.CsDocComment$XmlNameAttribute");
        RpcSendQueue.RegisterJavaTypeName(typeof(CsDocComment.LineBreak),
            "org.openrewrite.csharp.tree.CsDocComment$LineBreak");

        // Types in nagoya's Rewrite.Java namespace that don't follow nesting conventions
        RpcSendQueue.RegisterJavaTypeName(typeof(Java.NamedVariable),
            "org.openrewrite.java.tree.J$VariableDeclarations$NamedVariable");

        // Marker type name overrides — markers live in marker packages, not tree packages
        RpcSendQueue.RegisterJavaTypeName(typeof(Java.Semicolon),
            "org.openrewrite.java.marker.Semicolon");
        RpcSendQueue.RegisterJavaTypeName(typeof(Java.NullSafe),
            "org.openrewrite.java.marker.NullSafe");
        RpcSendQueue.RegisterJavaTypeName(typeof(PrimaryConstructor),
            "org.openrewrite.csharp.marker.PrimaryConstructor");
        RpcSendQueue.RegisterJavaTypeName(typeof(CalledMethod),
            "org.openrewrite.csharp.marker.CalledMethod");
        RpcSendQueue.RegisterJavaTypeName(typeof(Implicit),
            "org.openrewrite.csharp.marker.Implicit");
        RpcSendQueue.RegisterJavaTypeName(typeof(Struct),
            "org.openrewrite.csharp.marker.Struct");
        RpcSendQueue.RegisterJavaTypeName(typeof(Union),
            "org.openrewrite.csharp.marker.Union");
        RpcSendQueue.RegisterJavaTypeName(typeof(RecordClass),
            "org.openrewrite.csharp.marker.RecordClass");
        RpcSendQueue.RegisterJavaTypeName(typeof(ExpressionBodied),
            "org.openrewrite.csharp.marker.ExpressionBodied");
        RpcSendQueue.RegisterJavaTypeName(typeof(SemicolonPrefix),
            "org.openrewrite.csharp.marker.SemicolonPrefix");
        RpcSendQueue.RegisterJavaTypeName(typeof(ConstraintParentheses),
            "org.openrewrite.csharp.marker.ConstraintParentheses");
        RpcSendQueue.RegisterJavaTypeName(typeof(OmitParentheses),
            "org.openrewrite.java.marker.OmitParentheses");
        RpcSendQueue.RegisterJavaTypeName(typeof(AnonymousMethod),
            "org.openrewrite.csharp.marker.AnonymousMethod");
        RpcSendQueue.RegisterJavaTypeName(typeof(CSharpFormatStyle),
            "org.openrewrite.csharp.style.CSharpFormatStyle");
        RpcSendQueue.RegisterJavaTypeName(typeof(ConditionalBranchMarker),
            "org.openrewrite.csharp.marker.ConditionalBranchMarker");
        RpcSendQueue.RegisterJavaTypeName(typeof(DirectiveBoundaryMarker),
            "org.openrewrite.csharp.marker.DirectiveBoundaryMarker");
        RpcSendQueue.RegisterJavaTypeName(typeof(PatternCombinator),
            "org.openrewrite.csharp.marker.PatternCombinator");
        RpcSendQueue.RegisterJavaTypeName(typeof(WhereClauseOrder),
            "org.openrewrite.csharp.marker.WhereClauseOrder");
        RpcSendQueue.RegisterJavaTypeName(typeof(MultiDimensionContinuation),
            "org.openrewrite.csharp.marker.MultiDimensionContinuation");
        RpcSendQueue.RegisterJavaTypeName(typeof(TrailingComma),
            "org.openrewrite.java.marker.TrailingComma");
        RpcSendQueue.RegisterJavaTypeName(typeof(OmitBraces),
            "org.openrewrite.java.marker.OmitBraces");
        RpcSendQueue.RegisterJavaTypeName(typeof(NullSafe),
            "org.openrewrite.java.marker.NullSafe");
        RpcSendQueue.RegisterJavaTypeName(typeof(PointerMemberAccess),
            "org.openrewrite.csharp.marker.PointerMemberAccess");
        RpcSendQueue.RegisterJavaTypeName(typeof(ForEachVariableLoopControl),
            "org.openrewrite.csharp.tree.Cs$ForEachVariableLoop$Control");

        // Marker type overrides for markers that live in Cs.java but map to marker package
        RpcSendQueue.RegisterJavaTypeName(typeof(ImplicitTypeParameters),
            "org.openrewrite.csharp.marker.ImplicitTypeParameters");

        RpcSendQueue.RegisterJavaTypeName(typeof(CSharpLanguageVersion.TargetFrameworkVersion),
            "org.openrewrite.csharp.marker.CSharpLanguageVersion$TargetFrameworkVersion");
        RpcSendQueue.RegisterJavaTypeName(typeof(CSharpLanguageVersion),
            "org.openrewrite.csharp.marker.CSharpLanguageVersion");
        RpcSendQueue.RegisterJavaTypeName(typeof(GeneratedCodeOption),
            "org.openrewrite.csharp.marker.GeneratedCodeOption");

        // DotNetProject marker
        RpcSendQueue.RegisterJavaTypeName(typeof(DotNetProject),
            "org.openrewrite.csharp.marker.DotNetProject");

        // MSBuildProject marker and nested types
        RpcSendQueue.RegisterJavaTypeName(typeof(MSBuildProject),
            "org.openrewrite.csharp.marker.MSBuildProject");
        RpcSendQueue.RegisterJavaTypeName(typeof(TargetFramework),
            "org.openrewrite.csharp.marker.MSBuildProject$TargetFramework");
        RpcSendQueue.RegisterJavaTypeName(typeof(PackageReference),
            "org.openrewrite.csharp.marker.MSBuildProject$PackageReference");
        RpcSendQueue.RegisterJavaTypeName(typeof(ResolvedPackage),
            "org.openrewrite.csharp.marker.MSBuildProject$ResolvedPackage");
        RpcSendQueue.RegisterJavaTypeName(typeof(ProjectReference),
            "org.openrewrite.csharp.marker.MSBuildProject$ProjectReference");
        RpcSendQueue.RegisterJavaTypeName(typeof(PropertyValue),
            "org.openrewrite.csharp.marker.MSBuildProject$PropertyValue");
        RpcSendQueue.RegisterJavaTypeName(typeof(PackageSource),
            "org.openrewrite.csharp.marker.MSBuildProject$PackageSource");

        // LINQ types live in Linq$ not Cs$ on the Java side
        RpcSendQueue.RegisterJavaTypeName(typeof(QueryExpression),
            "org.openrewrite.csharp.tree.Linq$QueryExpression");
        RpcSendQueue.RegisterJavaTypeName(typeof(QueryBody),
            "org.openrewrite.csharp.tree.Linq$QueryBody");
        RpcSendQueue.RegisterJavaTypeName(typeof(FromClause),
            "org.openrewrite.csharp.tree.Linq$FromClause");
        RpcSendQueue.RegisterJavaTypeName(typeof(LetClause),
            "org.openrewrite.csharp.tree.Linq$LetClause");
        RpcSendQueue.RegisterJavaTypeName(typeof(JoinClause),
            "org.openrewrite.csharp.tree.Linq$JoinClause");
        RpcSendQueue.RegisterJavaTypeName(typeof(JoinIntoClause),
            "org.openrewrite.csharp.tree.Linq$JoinIntoClause");
        RpcSendQueue.RegisterJavaTypeName(typeof(WhereClause),
            "org.openrewrite.csharp.tree.Linq$WhereClause");
        RpcSendQueue.RegisterJavaTypeName(typeof(OrderByClause),
            "org.openrewrite.csharp.tree.Linq$OrderByClause");
        RpcSendQueue.RegisterJavaTypeName(typeof(Ordering),
            "org.openrewrite.csharp.tree.Linq$Ordering");
        RpcSendQueue.RegisterJavaTypeName(typeof(SelectClause),
            "org.openrewrite.csharp.tree.Linq$SelectClause");
        RpcSendQueue.RegisterJavaTypeName(typeof(GroupClause),
            "org.openrewrite.csharp.tree.Linq$GroupClause");
        RpcSendQueue.RegisterJavaTypeName(typeof(QueryContinuation),
            "org.openrewrite.csharp.tree.Linq$QueryContinuation");

        RpcSendQueue.RegisterJavaTypeName(typeof(ParseError),
            "org.openrewrite.tree.ParseError");
        RpcSendQueue.RegisterJavaTypeName(typeof(PlainText), PlainTextType);
        RpcSendQueue.RegisterJavaTypeName(typeof(PlainText.Snippet), PlainTextType + "$Snippet");
        RpcSendQueue.RegisterJavaTypeName(typeof(ParseExceptionResult),
            "org.openrewrite.ParseExceptionResult");
    }

    [JsonRpcMethod("ParseSolution", UseSingleObjectParameterDeserialization = true)]
    public async Task<ParseSolutionResponse> ParseSolution(ParseSolutionRequest request)
    {
        Log.Debug("RPC ParseSolution: received request path={Path} rootDir={RootDir} stream={Stream}",
            request.Path, request.RootDir, request.Stream);
        var parse = await Task.Run(() => SolutionParse.StartAsync(this, request));
        if (!request.Stream)
        {
            using (parse)
            {
                var response = new ParseSolutionResponse { RestoreTimeMs = parse.RestoreTimeMs };
                await OnDeepStack(() =>
                {
                    foreach (var item in parse.ProjectFiles().Concat(parse.SourceFiles()))
                        response.Items.Add(Hand(item));
                    return response;
                });
                Log.Debug("RPC ParseSolution: completed, {ItemCount} source files", response.Items.Count);
                return response;
            }
        }

        var id = Guid.NewGuid().ToString();
        var first = new ParseSolutionResponse { RestoreTimeMs = parse.RestoreTimeMs, Next = id };
        try
        {
            foreach (var item in parse.ProjectFiles())
                first.Items.Add(Hand(item));
        }
        catch
        {
            parse.Dispose();
            throw;
        }
        // Counted once nothing can fail before the client counts it too. No ref is issued for its files until the
        // client takes them.
        if (Interlocked.Increment(ref _streamedParses) == 1)
            _streamedParsesRefHighWater = _localRefs.HighWater;
        _parses[id] = parse;
        parse.ConvertNext();
        return first;
    }

    /// <summary>
    /// The next source file of the parse a <see cref="ParseSolution"/> asked to stream, converted while the client
    /// took the one before. The response that names no next parse is empty and ends it.
    /// </summary>
    [JsonRpcMethod("ParseSolutionNext", UseSingleObjectParameterDeserialization = true)]
    public async Task<ParseSolutionResponse> ParseSolutionNext(ParseSolutionNextRequest request)
    {
        if (!_parses.TryGetValue(request.Id, out var parse))
            throw new InvalidOperationException($"No parse {request.Id} is under way");
        object? item;
        try
        {
            item = await parse.TakeNext();
        }
        catch
        {
            EndParse(request.Id, completed: false);
            throw;
        }
        if (item == null)
        {
            EndParse(request.Id, completed: true);
            Log.Debug("RPC ParseSolutionNext: completed {Id}", request.Id);
            return new ParseSolutionResponse();
        }
        var response = new ParseSolutionResponse { Next = request.Id };
        response.Items.Add(Hand(item));
        parse.ConvertNext();
        return response;
    }

    /// <summary>
    /// Runs work on a thread of its own, with a stack deep enough for the visitors that parse and send a deeply nested
    /// expression, which overflow the stack of a thread pool thread.
    /// </summary>
    private static void OnDeepStack(Action work) =>
        new Thread(() =>
        {
            try
            {
                work();
            }
            catch (Exception e)
            {
                // as a task on the thread pool would leave it, rather than ending the process
                Log.Warning("Unobserved exception: {Exception}", e.ToString());
            }
        }, 256 * 1024 * 1024) { IsBackground = true }.Start();

    private static Task<T> OnDeepStack<T>(Func<T> work)
    {
        var done = new TaskCompletionSource<T>(TaskCreationOptions.RunContinuationsAsynchronously);
        OnDeepStack(() =>
        {
            try
            {
                done.SetResult(work());
            }
            catch (Exception e)
            {
                done.SetException(e);
            }
        });
        return done.Task;
    }

    /// <summary>The parses a client streams, by the id it continues each with.</summary>
    private readonly ConcurrentDictionary<string, SolutionParse> _parses = new();

    /// <summary>
    /// How many streamed parses are under way, and the high water of the refs issued before the first of them
    /// started. The refs issued while they ran are forgotten once the last ends, as the client forgets them, so
    /// that the types of every parse a long-lived server ran are not held for as long as it runs.
    /// </summary>
    private int _streamedParses;

    private int _streamedParsesRefHighWater;

    private void EndParse(string id, bool completed)
    {
        if (!_parses.TryRemove(id, out var parse))
            return;
        parse.Dispose();
        // One that failed leaves refs the client may still hold, so they are kept for good
        if (completed && Interlocked.Decrement(ref _streamedParses) == 0)
            _localRefs.RollbackTo(_streamedParsesRefHighWater);
    }

    /// <summary>
    /// Makes a parsed file available to the client: a source file to fetch with GetObject, or a file too large
    /// to parse, which the client builds as a Quark from its path alone.
    /// </summary>
    private ParseSolutionResponseItem Hand(object item)
    {
        if (item is SolutionParse.Oversize oversize)
        {
            return new ParseSolutionResponseItem
            {
                Id = Tree.RandomId().ToString(),
                SourceFileType = "org.openrewrite.quark.Quark",
                SourcePath = oversize.SourcePath
            };
        }
        var sourceFile = (SourceFile)item;
        var id = sourceFile.Id.ToString();
        _localObjects[id] = sourceFile;
        return new ParseSolutionResponseItem
        {
            Id = id,
            SourceFileType = sourceFile switch
            {
                ParseError => "org.openrewrite.tree.ParseError",
                OpenRewrite.Xml.Document => "org.openrewrite.xml.tree.Xml$Document",
                _ => "org.openrewrite.csharp.tree.Cs$CompilationUnit"
            },
            SourcePath = sourceFile.SourcePath
        };
    }

    /// <summary>
    /// One parse of a solution or project: the solution as loaded, which files it emits in which order, and the
    /// <c>global.json</c> files it neutralized while it runs.
    /// </summary>
    private sealed class SolutionParse : IDisposable
    {
        /// <summary>A source file too large to parse, which is emitted as a Quark.</summary>
        public sealed record Oversize(string SourcePath);

        private readonly RewriteRpcServer _server;
        private readonly SolutionParser _solutionParser;
        /// <summary>The loaded solution, or null when nothing of it is to be parsed and so it was not loaded.</summary>
        private readonly Microsoft.CodeAnalysis.Solution? _solution;
        private readonly SolutionParser.SolutionPlan _plan;
        private readonly string _rootDir;
        private readonly bool _requirePrintEqualsInput;
        private readonly GlobalJsonGuard _globalJsonGuard;
        private IEnumerator<object>? _sourceFiles;
        private Task<object?>? _next;

        public long RestoreTimeMs { get; }

        private SolutionParse(RewriteRpcServer server, SolutionParser solutionParser, Microsoft.CodeAnalysis.Solution? solution,
            SolutionParser.SolutionPlan plan, string rootDir, bool requirePrintEqualsInput,
            GlobalJsonGuard globalJsonGuard, long restoreTimeMs)
        {
            _server = server;
            _solutionParser = solutionParser;
            _solution = solution;
            _plan = plan;
            _rootDir = rootDir;
            _requirePrintEqualsInput = requirePrintEqualsInput;
            _globalJsonGuard = globalJsonGuard;
            RestoreTimeMs = restoreTimeMs;
        }

        public static async Task<SolutionParse> StartAsync(RewriteRpcServer server, ParseSolutionRequest request)
        {
            var solutionParser = new SolutionParser();
            var path = ResolvePath(request.Path);
            var rootDir = ResolvePath(request.RootDir);

            // Remove any global.json SDK pin before running dotnet restore / loading the workspace,
            // so the latest installed SDK is used regardless of the version the repo pins. The
            // file(s) are restored verbatim when the parse is disposed (after all projects are
            // parsed), and any global.json a prior crashed run left changed is recovered from git
            // at that point too.
            var globalJsonGuard = GlobalJsonGuard.Neutralize(rootDir);
            try
            {
                var requirePrintEqualsInput = true;
                if (request.Options?.TryGetValue("org.openrewrite.requirePrintEqualsInput", out var val) == true)
                {
                    // SystemTextJsonFormatter delivers object-typed option values as JsonElement.
                    requirePrintEqualsInput = val switch
                    {
                        JsonElement { ValueKind: JsonValueKind.True } => true,
                        JsonElement { ValueKind: JsonValueKind.False } => false,
                        JsonElement { ValueKind: JsonValueKind.String } je => bool.Parse(je.GetString()!),
                        JsonElement je => Convert.ToBoolean(je.ToString()),
                        _ => Convert.ToBoolean(val),
                    };
                }

                var parsedProjects = (request.ParsedProjects ?? [])
                    .Select(project => ResolvePath(Path.GetFullPath(project, rootDir)))
                    .ToHashSet(StringComparer.OrdinalIgnoreCase);
                if (parsedProjects.Count > 0)
                {
                    var declared = NuGetResolver.EnumerateProjects(path).Select(ResolvePath).ToList();
                    if (declared.Count > 0 && declared.All(parsedProjects.Contains))
                    {
                        // Restoring and loading it would only find again what the other parses emitted.
                        Log.Information("{Path} is not loaded: another parse emitted each of its {ProjectCount} projects",
                            path, declared.Count);
                        return new SolutionParse(server, solutionParser, null, new SolutionParser.SolutionPlan(),
                            rootDir, requirePrintEqualsInput, globalJsonGuard, 0);
                    }
                }

                var restoreMsBefore = SolutionRestore.TotalRestoreMs;
                var solution = await solutionParser.LoadAsync(path, CancellationToken.None);
                var plan = solutionParser.Plan(solution, rootDir, parsedProjects);
                Log.Debug("RPC ParseSolution: {ProjectCount} projects to parse", plan.Projects.Count);
                return new SolutionParse(server, solutionParser, solution, plan, rootDir, requirePrintEqualsInput,
                    globalJsonGuard, SolutionRestore.TotalRestoreMs - restoreMsBefore);
            }
            catch
            {
                globalJsonGuard.Dispose();
                throw;
            }
        }

        /// <summary>
        /// Each project file as an Xml.Document carrying an MSBuildProject marker. The in-process restore during
        /// solution loading produced the in-memory LockFile for each project; a fresh in-process resolve stands in
        /// where it is absent.
        /// </summary>
        public IEnumerable<object> ProjectFiles()
        {
            foreach (var projectPath in _plan.ProjectFiles)
            {
                OpenRewrite.Xml.Document csprojDoc;
                try
                {
                    var content = ReadFilePreservingBom(projectPath);
                    var relativePath = Path.GetRelativePath(_rootDir, projectPath);
                    csprojDoc = new OpenRewrite.Xml.XmlParser().Parse(content, relativePath);
                    var projectFullPath = Path.GetFullPath(projectPath);
                    var marker = _solutionParser.RestoredLockFiles.TryGetValue(projectFullPath, out var lockFile)
                        ? MSBuildProjectHelper.CreateMarker(csprojDoc, lockFile, Path.GetDirectoryName(projectFullPath)!)
                        : MSBuildProjectHelper.CreateMarker(csprojDoc, _rootDir);
                    if (marker != null)
                        csprojDoc = csprojDoc.WithMarkers(csprojDoc.Markers.Add(marker));
                }
                catch (Exception ex)
                {
                    Log.Debug("RPC ParseSolution: failed to parse csproj for {ProjectPath}: {ExType}: {ExMessage}",
                        projectPath, ex.GetType().Name, ex.Message);
                    continue;
                }
                yield return csprojDoc;
            }
        }

        /// <summary>
        /// The source files of each project, parsed as they are asked for, each project's followed by those too
        /// large to parse.
        /// </summary>
        public IEnumerable<object> SourceFiles()
        {
            var projectIndex = 0;
            foreach (var planned in _plan.Projects)
            {
                if (planned.Variant != null)
                {
                    projectIndex++;
                    Log.Debug("RPC ParseSolution: parsing project [{ProjectIndex}/{ProjectCount}] {ProjectName}",
                        projectIndex, _plan.Projects.Count, Path.GetFileNameWithoutExtension(planned.ProjectPath));
                }
                var oversizePaths = new List<string>();
                using (var sourceFiles = _solutionParser.Parse(_solution!, planned, _rootDir, _requirePrintEqualsInput,
                           oversizePaths).GetEnumerator())
                {
                    while (true)
                    {
                        try
                        {
                            if (!sourceFiles.MoveNext())
                                break;
                        }
                        catch (Exception ex)
                        {
                            Log.Debug("RPC ParseSolution: EXCEPTION parsing project {ProjectPath}: {ExType}: {ExMessage}",
                                planned.ProjectPath, ex.GetType().Name, ex.Message);
                            throw;
                        }
                        yield return sourceFiles.Current;
                    }
                }
                // Oversize source files skipped during parsing carry no content, and are built by the client from
                // their path alone.
                foreach (var relativePath in oversizePaths)
                    yield return new Oversize(relativePath);
            }

            // Capture build context files from disk for reattestation
            _server._buildContext = new DotNetBuildContext();
            _server._buildContext.CaptureFromDisk(_rootDir);
        }

        /// <summary>Starts converting the next source file, for the client's next request.</summary>
        public void ConvertNext()
        {
            _sourceFiles ??= SourceFiles().GetEnumerator();
            var sourceFiles = _sourceFiles;
            _next = OnDeepStack(() => sourceFiles.MoveNext() ? sourceFiles.Current : null);
        }

        /// <summary>The source file converted for this request, or null when there are no more.</summary>
        public Task<object?> TakeNext()
        {
            var next = _next ?? throw new InvalidOperationException("No source file is being converted");
            _next = null;
            return next;
        }

        public void Dispose()
        {
            try
            {
                // a conversion under way finishes before the solution it reads is let go
                _next?.Wait();
            }
            catch (Exception)
            {
                // the client heard of it, or gave up on the parse
            }
            _sourceFiles?.Dispose();
            _globalJsonGuard.Dispose();
        }
    }

    /// <summary>
    /// Reads a text file while preserving a leading UTF-8 BOM as a `\uFEFF` character in
    /// the returned string. File.ReadAllText silently strips BOMs, which defeats the
    /// XmlParser's BOM detection and causes csproj files to round-trip without their BOM.
    /// </summary>
    private static string ReadFilePreservingBom(string filePath)
    {
        var bytes = File.ReadAllBytes(filePath);
        if (bytes.Length >= 3 && bytes[0] == 0xEF && bytes[1] == 0xBB && bytes[2] == 0xBF)
        {
            return "\uFEFF" + System.Text.Encoding.UTF8.GetString(bytes, 3, bytes.Length - 3);
        }
        return System.Text.Encoding.UTF8.GetString(bytes);
    }

    /// <summary>
    /// Resolves a path to its canonical form.
    /// On macOS, /var and /tmp are "firmlinks" to /private/var and /private/tmp,
    /// which are not detected as regular symlinks by .NET. Java sends paths through
    /// /var/ while .NET file enumeration resolves through /private/var/, causing
    /// Path.GetRelativePath to fail. This method normalizes both forms.
    /// </summary>
    private static string ResolvePath(string path)
    {
        var fullPath = Path.GetFullPath(path);
        if (OperatingSystem.IsMacOS())
        {
            if (fullPath.StartsWith("/var/"))
                fullPath = "/private" + fullPath;
            else if (fullPath.StartsWith("/tmp/"))
                fullPath = "/private" + fullPath;
        }
        return fullPath;
    }

    /// <summary>
    /// Enumerates the exported public types of one dependency named by its NuGet coordinate:
    /// resolves the coordinate to assemblies (<see cref="ResolveDependency"/>), reads their
    /// public API (resolving symbols against the shared framework) into
    /// <see cref="JavaType"/> and streams the resulting top-level types back as one
    /// ref-deduplicated <see cref="RpcObjectData"/> batch — the same wire format
    /// <see cref="GetObject"/> uses, but rooted at a list of types rather than a tree.
    /// A fresh ref space per call keeps the batch self-contained (it never reuses the
    /// tree-transfer refs).
    /// </summary>
    [JsonRpcMethod("DependencyTypes", UseSingleObjectParameterDeserialization = true)]
    public Task<List<RpcObjectData>> DependencyTypes(DependencyRequest request)
    {
        var key = request.Id + '\0' + request.Version + '\0' + request.TargetFramework;
        if (!_pendingDependencyTypes.TryGetValue(key, out var data))
        {
            var (own, references) = ResolveDependency(request);
            Log.Debug("RPC DependencyTypes: {Id} {Version} -> {OwnCount} own, {RefCount} reference assemblies",
                request.Id, request.Version, own.Count, references.Count);
            var types = AssemblyTypeEnumerator.Enumerate(own, references);

            data = new List<RpcObjectData>();
            var sendRefs = new RpcRefs();
            var q = new RpcSendQueue(1024, batch => data.AddRange(batch), sendRefs,
                "org.openrewrite.java.tree.JavaType$Class", false);
            var sender = new OpenRewrite.Java.Rpc.JavaSender();
            // FQN strings first, so the caller can tell the types this package defines from references up front.
            var fqns = types.Select(t => t is JavaType.Class c ? c.FullyQualifiedName : t.ToString() ?? "?").ToList();
            q.GetAndSendList(fqns, l => l, s => (object)s, (Action<string>?)null);
            var holder = new TypeListHolder { Types = types };
            q.GetAndSendListAsRef(holder, h => h.Types, TypeId, t => sender.VisitType(t, q));
            q.Put(new RpcObjectData { State = END_OF_OBJECT });
            q.Flush();

            _pendingDependencyTypes[key] = data;
            Log.Debug("RPC DependencyTypes: {TypeCount} types, {ItemCount} items", types.Count, data.Count);
        }

        var take = Math.Min(DependencyTypesBatchSize, data.Count);
        var batch = data.GetRange(0, take);
        data.RemoveRange(0, take);
        if (data.Count == 0)
        {
            _pendingDependencyTypes.TryRemove(key, out _);
        }
        return Task.FromResult(batch);
    }

    private static object TypeId(JavaType.FullyQualified type) =>
        type is JavaType.Class cls ? cls.FullyQualifiedName : type.ToString() ?? "?";

    private sealed class TypeListHolder
    {
        public List<JavaType.FullyQualified> Types { get; init; } = new();
    }

    /// <summary>
    /// Resolves a coordinate to assembly paths: a null version names a BCL assembly in this
    /// runtime's shared framework directory; otherwise the NuGet package's compile assemblies
    /// for the target framework (<see cref="PackageCompileAssets"/>), with this runtime's shared
    /// framework as references. A null version with an assembly's path names an assembly of
    /// another framework, such as a targeting pack's, which resolves against the assemblies beside it.
    /// </summary>
    private static (List<string> Own, List<string> References) ResolveDependency(DependencyRequest request)
    {
        if (request.Version == null && Path.IsPathRooted(request.Id))
        {
            // This runtime's assemblies would hide the framework's of the same identity, such as
            // a net10.0 System.Runtime or a .NET Framework mscorlib.
            if (!File.Exists(request.Id))
            {
                throw new FileNotFoundException($"Assembly '{request.Id}' not found", request.Id);
            }
            return ([request.Id], Directory.GetFiles(Path.GetDirectoryName(request.Id)!, "*.dll").ToList());
        }

        var bclDir = Path.GetDirectoryName(typeof(object).Assembly.Location)!;
        var bcl = Directory.GetFiles(bclDir, "*.dll").ToList();
        if (request.Version == null)
        {
            var dll = Path.Combine(bclDir, request.Id + ".dll");
            if (!File.Exists(dll))
            {
                throw new FileNotFoundException($"BCL assembly '{request.Id}' not found in {bclDir}", dll);
            }
            return ([dll], bcl);
        }

        var folders = PackageCompileAssets.PackageFolders();
        // A restore that read the package from its feed did not install it: download it now that its files are needed.
        var package = PackageCompileAssets.FindPackageDirectory(request.Id, request.Version, folders)
            ?? (NuGetResolver.InstallToGlobalPackagesAsync(request.Id, request.Version, CancellationToken.None).GetAwaiter().GetResult()
                ? PackageCompileAssets.FindPackageDirectory(request.Id, request.Version, PackageCompileAssets.PackageFolders())
                : null)
            ?? throw new DirectoryNotFoundException(
                $"Package {request.Id} {request.Version} not found in {string.Join(", ", folders)}");
        var own = PackageCompileAssets.CompileAssemblies(package, NuGetFramework.Parse(request.TargetFramework));
        if (own.Count == 0)
        {
            throw new InvalidOperationException(
                $"No compile assemblies compatible with {request.TargetFramework} in {package}");
        }
        return (own, bcl);
    }

    [JsonRpcMethod("GetObject", UseSingleObjectParameterDeserialization = true)]
    public async Task<List<RpcObjectData>> GetObject(GetObjectRequest request)
    {
        var after = _localObjects.GetValueOrDefault(request.Id);

        if (after == null)
        {
            Log.Debug("RPC GetObject: {Id} not found, returning DELETE", request.Id);
            return new List<RpcObjectData>
            {
                new() { State = DELETE },
                new() { State = END_OF_OBJECT }
            };
        }

        // ExecutionContext is sent as a typed shell with no data,
        // matching the JavaScript pattern (empty codec).
        if (after is ExecutionContext)
        {
            return new List<RpcObjectData>
            {
                new() { State = ADD, ValueType = "org.openrewrite.InMemoryExecutionContext" },
                new() { State = END_OF_OBJECT }
            };
        }

        var pages = _inProgressGetObject.GetOrAdd(request.Id, id =>
            new Lazy<Channel<List<RpcObjectData>>>(() => StartTransfer(id, after, request.SourceFileType))).Value;

        List<RpcObjectData> page;
        try
        {
            page = await pages.Reader.ReadAsync();
        }
        catch (ChannelClosedException e) when (e.InnerException != null)
        {
            _inProgressGetObject.TryRemove(request.Id, out _);
            throw e.InnerException;
        }
        if (page.Count > 0 && page[^1].State == END_OF_OBJECT)
        {
            _inProgressGetObject.TryRemove(request.Id, out _);
        }
        return page;
    }

    /// <summary>
    /// Serializes one object into a bounded channel a page at a time. The capacity of one stalls
    /// the producer until the remote takes the previous page, which bounds what is held to two
    /// pages and lets the remote fetch one while this side fills the next.
    /// </summary>
    /// <summary>
    /// The remote failed to receive an object it had asked for. Forgets that it holds the object
    /// and the refs assigned while sending it, so that the next transfer sends both whole.
    /// </summary>
    [JsonRpcMethod("AbortGetObject", UseSingleObjectParameterDeserialization = true)]
    public async Task<bool> AbortGetObject(AbortGetObjectRequest request)
    {
        if (_inProgressGetObject.TryRemove(request.Id, out var pages))
        {
            try
            {
                // the traversal is waiting to hand over pages nobody will ask for
                await foreach (var _ in pages.Value.Reader.ReadAllAsync())
                {
                }
            }
            catch (Exception)
            {
                // a transfer that failed by itself has nothing left to hand over
            }
        }

        _remoteObjects.TryRemove(request.Id, out _);
        if (_lastTransfer is { } last && last.Id == request.Id)
        {
            _localRefs.RollbackTo(last.RefHighWater);
        }
        else
        {
            // not the latest transfer, so which refs it assigned is no longer known
            _localRefs.Clear();
        }
        return true;
    }

    private sealed record Transfer(string Id, int RefHighWater);

    private volatile Transfer? _lastTransfer;

    private Channel<List<RpcObjectData>> StartTransfer(string id, object after, string? sourceFileType)
    {
        var pages = Channel.CreateBounded<List<RpcObjectData>>(1);
        var before = _remoteObjects.GetValueOrDefault(id);
        var refHighWater = _localRefs.HighWater;
        _lastTransfer = new Transfer(id, refHighWater);

        // On a thread of its own because the drain blocks whenever the channel is full, and the
        // thread that has to drain it is the one serving the next GetObject. Its deep stack is the
        // one a deeply nested expression takes to send.
        OnDeepStack(() =>
        {
            var sendQueue = new RpcSendQueue(
                BatchSize,
                page => pages.Writer.WriteAsync(page).AsTask().GetAwaiter().GetResult(),
                _localRefs,
                sourceFileType,
                false,
                TreeCodec.Instance
            );
            Exception? failure = null;
            try
            {
                sendQueue.Send(after, before, null);
                _remoteObjects[id] = after;
            }
            catch (Exception ex)
            {
                // The remote holds a partial tree, so drop the baseline and the refs this exchange
                // issued; the next request then sends a whole object rather than a delta against a
                // baseline the remote never finished receiving.
                _remoteObjects.TryRemove(id, out _);
                _localRefs.RollbackTo(refHighWater);
                var sourcePath = (after as SourceFile)?.SourcePath;
                Log.Warning("RPC GetObject: EXCEPTION sending {Id} ({ObjType}, {SourcePath}): {Exception}",
                    id, after.GetType().Name, sourcePath, ex.ToString());
                failure = new InvalidOperationException(
                    $"Failed to send {after.GetType().Name} {id}{(sourcePath == null ? "" : $" ({sourcePath})")}: {ex.GetType().Name}: {ex.Message}", ex);
            }
            finally
            {
                if (failure == null)
                {
                    sendQueue.Put(new RpcObjectData { State = END_OF_OBJECT });
                    sendQueue.Flush();
                }
                pages.Writer.Complete(failure);
            }
        });
        return pages;
    }

    [JsonRpcMethod("Print", UseSingleObjectParameterDeserialization = true)]
    public async Task<string> Print(PrintRequest request)
    {
        Tree tree;
        try
        {
            tree = await GetObjectFromRemoteAsync(request.TreeId, request.SourceFileType);
        }
        catch (Exception ex)
        {
            throw new InvalidOperationException(
                $"Print: Failed to receive tree {request.TreeId} (type: {request.SourceFileType}): {ex.Message}\n{ex.StackTrace}", ex);
        }
        try
        {
            var markerPrinter = request.MarkerPrinter switch
            {
                "SANITIZED" => Core.MarkerPrinter.Sanitized,
                "FENCED" => Core.MarkerPrinter.Fenced,
                "SEARCH_MARKERS_ONLY" => Core.MarkerPrinter.SearchMarkersOnly,
                _ => Core.MarkerPrinter.Default
            };
            var capture = new PrintOutputCapture<int>(0, markerPrinter);
            if (tree is OpenRewrite.Xml.Xml)
                new OpenRewrite.Xml.XmlPrinter<int>().Visit((OpenRewrite.Xml.Xml)tree, capture);
            else
                new CSharpPrinter<int>().Visit(tree, capture, await GetCursorFromRemoteAsync(request.CursorIds, request.SourceFileType));
            var printed = capture.ToString();
            // Java prints a source file that was read with a byte order mark with the mark restored
            return tree is CompilationUnit { CharsetBomMarked: true } && printed.Length > 0 && printed[0] != '\uFEFF'
                ? '\uFEFF' + printed
                : printed;
        }
        catch (Exception ex)
        {
            throw new InvalidOperationException(
                $"Print: Failed to print tree {request.TreeId} (type: {request.SourceFileType}, treeType: {tree.GetType().Name}): {ex.Message}\n{ex.StackTrace}", ex);
        }
    }

    private Task<Cursor> GetCursorFromRemoteAsync(List<string>? cursorIds, string? sourceFileType) =>
        RebuildCursorAsync(cursorIds, async id => await GetObjectFromRemoteAsync(id, sourceFileType));

    /// <summary>
    /// Rebuilds the cursor a tree is printed or visited under from the ids of its ancestors,
    /// innermost first.
    /// </summary>
    internal static async Task<Cursor> RebuildCursorAsync(IReadOnlyList<string>? cursorIds, Func<string, Task<object>> fetch)
    {
        var cursor = new Cursor();
        for (var i = (cursorIds?.Count ?? 0) - 1; i >= 0; i--)
        {
            // only a tree is keyed by its own id; padding and the root have no codec to arrive by
            if (Guid.TryParse(cursorIds![i], out _))
            {
                cursor = new Cursor(cursor, await fetch(cursorIds[i]));
            }
        }
        return cursor;
    }

    /// <summary>
    /// Fetches an object from the remote (Java) process by calling GetObject back.
    /// This is the reverse of the local GetObject handler — instead of serializing
    /// our local state, we ask Java to serialize its local state to us.
    /// </summary>
    private async Task<Tree> GetObjectFromRemoteAsync(string id, string? sourceFileType)
    {
        var localObject = _localObjects.GetValueOrDefault(id);

        Task<List<RpcObjectData>> RequestPage() =>
            _jsonRpc!.InvokeWithParameterObjectAsync<List<RpcObjectData>>(
                "GetObject",
                new GetObjectRequest { Id = id, SourceFileType = sourceFileType });

        // The following page is requested before this one is handed to the queue, so the
        // remote serializes it while this side deserializes what it already has.
        Task<List<RpcObjectData>>? nextPage = null;
        var awaitingPage = false;
        var q = new RpcReceiveQueue(
            _remoteRefs,
            () =>
            {
                var pending = nextPage;
                nextPage = null;
                awaitingPage = true;
                var page = (pending ?? RequestPage()).GetAwaiter().GetResult();
                awaitingPage = false;
                // A page ending in END_OF_OBJECT has no successor; the remote drops its
                // transfer state when it sends that marker, so asking again would restart
                // the transfer rather than return nothing.
                if (page.Count > 0 && page[^1].State != END_OF_OBJECT)
                {
                    nextPage = RequestPage();
                }
                return page;
            },
            sourceFileType,
            TreeCodec.Instance
        );

        object? remoteObject;
        try
        {
            remoteObject = q.Receive(localObject, (Func<object, object>?)null);

            // Inside the try so that a missing end marker unwinds the same way a failed
            // receive does: a page is in flight here whenever the last one did not end in
            // END_OF_OBJECT, which is the condition this rejects.
            var endMarker = q.Take();
            if (endMarker.State != END_OF_OBJECT)
            {
                // Collect remaining items for debugging
                var remaining = new System.Text.StringBuilder();
                remaining.Append($"[0] State={endMarker.State}, Value={endMarker.Value}, ValueType={endMarker.ValueType}");
                // Only what is already buffered: pulling here would ask the remote for a page of a
                // transfer it has finished, starting a fresh one that nothing will drain.
                for (int i = 1; i < 20 && q.Buffered > 0; i++)
                {
                    try
                    {
                        var next = q.Take();
                        remaining.Append($" | [{i}] State={next.State}, Value={next.Value}, ValueType={next.ValueType}");
                        if (next.State == END_OF_OBJECT) break;
                    }
                    catch { break; }
                }
                throw new InvalidOperationException($"Expected END_OF_OBJECT. Remaining: {remaining}");
            }
        }
        catch (Exception ex)
        {
            // Reset our tracking of the remote state so the next interaction
            // forces a full object sync (ADD) instead of a delta (CHANGE).
            _remoteObjects.TryRemove(id, out _);
            q.RollBackRefs();
            var pending = nextPage;
            nextPage = null;
            if (pending != null)
            {
                // Awaited rather than abandoned so the remote's serialization of it is
                // finished before the next request; the response itself is correlated by
                // id, so an unawaited one is dropped rather than misdelivered.
                try
                {
                    pending.GetAwaiter().GetResult();
                }
                catch
                {
                    // the original failure is the one worth reporting
                }
            }
            if (!awaitingPage)
            {
                // The failure is this side's, so the remote still counts the object and the refs it
                // sent with it as received. A remote without the method is no worse off than before.
                try
                {
                    await _jsonRpc!.InvokeWithParameterObjectAsync<bool>(
                        "AbortGetObject", new AbortGetObjectRequest { Id = id });
                }
                catch
                {
                    // the original failure is the one worth reporting
                }
            }
            throw new InvalidOperationException(
                $"Failed to receive object {id} (type: {sourceFileType}): {ex.Message}\n{ex.StackTrace}", ex);
        }

        if (remoteObject != null)
        {
            _remoteObjects[id] = remoteObject;
            _localObjects[id] = remoteObject;
        }

        return (Tree)remoteObject!;
    }

    [JsonRpcMethod("GetMarketplace")]
    public Task<List<GetMarketplaceResponseRow>> GetMarketplace()
    {
        var rowByRecipeId = new Dictionary<string, GetMarketplaceResponseRow>();

        foreach (var category in _marketplace.Categories)
        {
            CollectRecipes(rowByRecipeId, category, []);
        }

        return Task.FromResult(rowByRecipeId.Values.ToList());
    }

    private void CollectRecipes(
        Dictionary<string, GetMarketplaceResponseRow> rowByRecipeId,
        RecipeMarketplace.Category category,
        List<CategoryDescriptorDto> parentPath)
    {
        var currentPath = new List<CategoryDescriptorDto>(parentPath)
        {
            new() { DisplayName = category.Descriptor.DisplayName, Description = category.Descriptor.Description }
        };

        foreach (var (descriptor, _) in category.Recipes)
        {
            if (!rowByRecipeId.TryGetValue(descriptor.Name, out var row))
            {
                row = new GetMarketplaceResponseRow
                {
                    Descriptor = RecipeDescriptorDto.FromDescriptor(descriptor),
                    CategoryPaths = [],
                    PackageName = _recipeOrigin.GetValueOrDefault(descriptor.Name)
                };
                rowByRecipeId[descriptor.Name] = row;
            }
            row.CategoryPaths.Add(new List<CategoryDescriptorDto>(currentPath));
        }

        foreach (var child in category.SubCategories)
        {
            CollectRecipes(rowByRecipeId, child, currentPath);
        }
    }

    [JsonRpcMethod("InstallRecipes", UseSingleObjectParameterDeserialization = true)]
    public Task<InstallRecipesResponse> InstallRecipes(InstallRecipesRequest request)
    {
        var beforeCount = _marketplace.AllRecipes().Count;
        string? version = null;          // requested version, as supplied by the caller (never mutated)
        string? resolvedVersion = null;  // concrete version NuGet resolved it to (null for a loose assembly)
        string? publishDir = null;       // the bundle's publish output (null for a loose assembly)
        var unchanged = false;           // whether a NuGet install kept an earlier publish output

        // SystemTextJsonFormatter deserializes the object-typed Recipes payload to a JsonElement:
        // a JSON string is a local path; a JSON object describes a NuGet package.
        var recipesString = request.Recipes switch
        {
            string s => s,
            JsonElement { ValueKind: JsonValueKind.String } je => je.GetString(),
            _ => null,
        };
        var recipesObject = request.Recipes is JsonElement { ValueKind: JsonValueKind.Object } obj
            ? (JsonElement?)obj
            : null;

        string packageName;
        if (recipesString != null)
        {
            packageName = recipesString;
        }
        else if (recipesObject is { } packageObj)
        {
            packageName = (packageObj.TryGetProperty("packageName", out var pn) ? pn.GetString() : null)
                          ?? throw new ArgumentException("Missing packageName in recipes object");
            version = packageObj.TryGetProperty("version", out var v) ? v.GetString() : null;
        }
        else
        {
            throw new ArgumentException($"Unexpected recipes type: {request.Recipes?.GetType().Name ?? "null"}");
        }

        if (File.Exists(packageName))
        {
            // Local assembly path
            var absolutePath = Path.GetFullPath(packageName);
            var context = new PluginLoadContext(absolutePath);
            var assembly = context.LoadFromAssemblyPath(absolutePath);
            CheckHostApiCompatibility(assembly, $"Recipe assembly {absolutePath}");
            ActivateAssembly(assembly, packageName);
        }
        else if (Directory.Exists(packageName))
        {
            // The publish output of an earlier NuGet install, handed back by the host
            publishDir = Path.TrimEndingDirectorySeparator(Path.GetFullPath(packageName));
            resolvedVersion = ActivateBundle(publishDir, packageName).Version;
        }
        else if (recipesString != null)
        {
            throw new FileNotFoundException("Recipe assembly or publish directory not found", packageName);
        }
        else
        {
            // NuGet install reads as a three-stage pipeline: restore the bundle (which also
            // resolves the concrete version), publish it into the resolved-version dir, then
            // activate the publish output. The requested version may be a concrete pin or a
            // floating/unspecified spec — restore resolves either uniformly.
            var (stagingCsproj, resolved) = RestoreBundle(packageName, version);
            resolvedVersion = resolved;
            (publishDir, unchanged) = PublishBundle(stagingCsproj, resolved);
            ActivateBundle(publishDir, packageName);
        }

        return Task.FromResult(new InstallRecipesResponse
        {
            RecipesInstalled = _marketplace.AllRecipes().Count - beforeCount,
            Version = resolvedVersion ?? version,
            PublishDir = publishDir,
            Unchanged = unchanged
        });
    }

    private void ActivateAssembly(Assembly assembly, string? packageName = null)
    {
        var before = packageName == null ? null
            : new HashSet<string>(_marketplace.AllRecipes().Select(r => r.Name));

        Type[] exportedTypes;
        try
        {
            exportedTypes = assembly.GetExportedTypes();
        }
        catch (ReflectionTypeLoadException ex)
        {
            Log.Warning("Could not load all types from {Assembly}: {Errors}",
                assembly.GetName().Name,
                string.Join("; ", ex.LoaderExceptions
                    .Where(e => e != null)
                    .Select(e => e!.Message)));
            exportedTypes = ex.Types.Where(t => t != null).ToArray()!;
        }

        foreach (var type in exportedTypes)
        {
            if (typeof(IRecipeActivator).IsAssignableFrom(type) && !type.IsAbstract && !type.IsInterface)
            {
                var activator = (IRecipeActivator)Activator.CreateInstance(type)!;
                activator.Activate(_marketplace);
            }
        }

        if (packageName != null)
        {
            foreach (var name in _marketplace.AllRecipes().Select(r => r.Name))
            {
                if (!before!.Contains(name))
                {
                    _recipeOrigin[name] = packageName;
                }
            }
        }
    }

    // Sanitize a path segment (package id or version) for use as a directory name.
    private static string Sanitize(string s) => string.Join("_", s.Split(Path.GetInvalidFileNameChars()));

    private string EnsureRecipesProject(string packageName, string? version)
    {
        // Use the caller-supplied recipe install directory when provided (so a co-located
        // NuGet.config is found by dotnet's project-directory config walk); otherwise fall
        // back to a temp directory.
        var root = _recipeInstallDir
            ?? Path.Combine(Path.GetTempPath(), "rewrite-recipes");
        // Mirror NuGet's global-packages layout: <root>/<id>/<version>/, versions as
        // siblings. Old versions accumulate, as in ~/.nuget.
        var bundleDir = Path.Combine(root, Sanitize(packageName), Sanitize(version ?? "unversioned"));
        var csprojPath = Path.Combine(bundleDir, "Recipes.csproj");
        _recipesProjectDir = bundleDir;

        // Every install restores the staging project again, so an existing one is reused.
        if (File.Exists(csprojPath))
        {
            return csprojPath;
        }
        Directory.CreateDirectory(bundleDir);

        File.WriteAllText(csprojPath, """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net11.0</TargetFramework>
                <EnableDefaultCompileItems>false</EnableDefaultCompileItems>
              </PropertyGroup>
            </Project>
            """);

        // For local cross-repo development, make the local NuGet feed additive to
        // whatever config already lives in the project dir. A caller (e.g. the Moderne
        // CLI) may have written its own nuget.config there — possibly an exclusive
        // configured feed — so we must not clobber it: append only the local feed when
        // a config is present, and create a standalone dev config that adds only the
        // local feed (never nuget.org, so it merges with the user/machine config's
        // default source) when none exists. No-ops in production, where local-feed is absent.
        var localFeed = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
            ".nuget", "local-feed");
        if (Directory.Exists(localFeed))
        {
            var nugetConfig = Path.Combine(bundleDir, "nuget.config");
            var existing = File.Exists(nugetConfig) ? File.ReadAllText(nugetConfig) : null;
            File.WriteAllText(nugetConfig, BuildRecipesNuGetConfig(existing, localFeed));
        }

        return csprojPath;
    }

    /// <summary>
    /// Produces the recipe project's <c>nuget.config</c> with the local development
    /// feed present. When <paramref name="existingConfigXml"/> is null/empty, creates a
    /// standalone config that adds only the local feed — never nuget.org — so it merges
    /// with (rather than overrides) the user/machine NuGet configuration that supplies the
    /// environment's default source. Otherwise the caller already wrote a config (possibly
    /// an exclusive configured feed): only the local feed is appended to
    /// <c>&lt;packageSources&gt;</c>, preserving the caller's sources and any
    /// <c>&lt;clear/&gt;</c>, and idempotently (no duplicate if already present).
    /// </summary>
    internal static string BuildRecipesNuGetConfig(string? existingConfigXml, string localFeedPath)
    {
        if (string.IsNullOrWhiteSpace(existingConfigXml))
        {
            return $"""
                <?xml version="1.0" encoding="utf-8"?>
                <configuration>
                  <packageSources>
                    <add key="local-feed" value="{localFeedPath}" />
                  </packageSources>
                </configuration>
                """;
        }

        var doc = XDocument.Parse(existingConfigXml);
        var configuration = doc.Element("configuration")
                            ?? throw new InvalidOperationException("nuget.config is missing its <configuration> root");
        var packageSources = configuration.Element("packageSources");
        if (packageSources == null)
        {
            packageSources = new XElement("packageSources");
            configuration.Add(packageSources);
        }

        bool alreadyPresent = packageSources.Elements("add").Any(e =>
            string.Equals((string?)e.Attribute("value"), localFeedPath, StringComparison.OrdinalIgnoreCase));
        if (!alreadyPresent)
        {
            packageSources.Add(new XElement("add",
                new XAttribute("key", "local-feed"),
                new XAttribute("value", localFeedPath)));
        }

        var declaration = doc.Declaration ?? new XDeclaration("1.0", "utf-8", null);
        return declaration + Environment.NewLine + doc.Root!.ToString();
    }

    private static void RunDotnet(string workingDirectory, string arguments)
    {
        var psi = new ProcessStartInfo("dotnet", arguments)
        {
            WorkingDirectory = workingDirectory,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
            CreateNoWindow = true
        };
        MSBuildEnvironment.ScrubFrom(psi);

        using var process = System.Diagnostics.Process.Start(psi)
                            ?? throw new InvalidOperationException("Failed to start dotnet process");

        var stdout = process.StandardOutput.ReadToEnd();
        var stderr = process.StandardError.ReadToEnd();
        process.WaitForExit();

        if (process.ExitCode != 0)
        {
            throw new InvalidOperationException(
                $"dotnet {arguments} failed (exit code {process.ExitCode}):\n{stderr}\n{stdout}");
        }
    }

    /// <summary>
    /// Restore stage: restore a NuGet recipe bundle in a staging project under the install root
    /// (so the caller's nuget.config is found by dotnet's upward project-directory config walk),
    /// and return the staging project plus the resolved concrete version.
    /// </summary>
    private (string Csproj, string ResolvedVersion) RestoreBundle(string packageName, string? requestedVersion)
    {
        var stagingCsproj = EnsureRecipesProject(packageName, ".staging");
        var addArgs = $"add \"{stagingCsproj}\" package {packageName}";
        if (!string.IsNullOrWhiteSpace(requestedVersion))
            addArgs += $" --version {requestedVersion}";
        RunDotnet(Path.GetDirectoryName(stagingCsproj)!, addArgs);

        // dotnet add package preserves the requested constraint verbatim in the csproj;
        // the resolved concrete version lives in obj/project.assets.json.
        var resolvedVersion = MSBuildProjectHelper.GetResolvedPackageVersion(
            Path.GetDirectoryName(stagingCsproj)!, packageName);
        return (stagingCsproj, resolvedVersion);
    }

    /// <summary>
    /// Publish stage: publish a restored staging project into its permanent, resolved-version-keyed
    /// sibling dir (<c>&lt;root&gt;/&lt;id&gt;/&lt;resolvedVersion&gt;</c>), keeping an existing one
    /// that was published from the package contents the restore resolved. Returns the publish
    /// output directory and whether it was kept.
    /// </summary>
    private static (string PublishDir, bool Unchanged) PublishBundle(string stagingCsproj, string resolvedVersion)
    {
        var stagingDir = Path.GetDirectoryName(stagingCsproj)!;
        var bundleRoot = Directory.GetParent(stagingDir)!.FullName; // <root>/<id>
        var publishDir = Path.Combine(bundleRoot, Sanitize(resolvedVersion));
        // A package rebuilt under the same version has a different content hash.
        if (File.Exists(Path.Combine(publishDir, "Recipes.dll")) &&
            PublishedBundle.Read(publishDir).PackageHashes.IsSubsetOf(RestoredPackageHashes(stagingDir)))
        {
            return (publishDir, true);
        }

        // Publish beside the old output and swap it in. A publish over it skips each file whose new copy
        // has the old one's size and timestamp, and a failed one leaves it half-written.
        // --no-restore reuses the staging project's restore.
        var fresh = Path.Combine(bundleRoot, $".publish-{Guid.NewGuid():N}");
        try
        {
            RunDotnet(stagingDir, $"publish \"{stagingCsproj}\" --no-restore -c Release -o \"{fresh}\"");
            if (Directory.Exists(publishDir))
            {
                var stale = Path.Combine(bundleRoot, $".stale-{Guid.NewGuid():N}");
                Directory.Move(publishDir, stale);
                try
                {
                    Directory.Move(fresh, publishDir);
                }
                catch
                {
                    Directory.Move(stale, publishDir);
                    throw;
                }
                Directory.Delete(stale, true);
            }
            else
            {
                Directory.Move(fresh, publishDir);
            }
        }
        finally
        {
            if (Directory.Exists(fresh))
            {
                Directory.Delete(fresh, true);
            }
        }
        return (publishDir, false);
    }

    /// <summary>The content hash of each package in the staging project's restore, which publish reads.</summary>
    private static HashSet<string> RestoredPackageHashes(string stagingDir)
    {
        using var assets = JsonDocument.Parse(File.ReadAllBytes(Path.Combine(stagingDir, "obj", "project.assets.json")));
        return PublishedBundle.PackageHashesIn(assets.RootElement.GetProperty("libraries"));
    }

    /// <summary>
    /// Activate stage: load a publish output directory (see <see cref="PublishBundle"/>) and
    /// activate the recipes of the bundle package's own assemblies — never those of its
    /// transitive dependencies. The directory carries everything this needs, so a host can hand
    /// an <see cref="InstallRecipesResponse.PublishDir"/> back to a later server instance and
    /// have the bundle loaded again without a registry.
    /// </summary>
    private PublishedBundle ActivateBundle(string publishDir, string origin)
    {
        var bundle = PublishedBundle.Read(publishDir);
        if (bundle.OwnAssemblyNames.Count == 0)
        {
            Log.Warning("No own assemblies found for {Package} {Version} in {PublishDir}; no recipes activated",
                bundle.PackageName, bundle.Version, publishDir);
        }
        foreach (var assembly in LoadPlugin(publishDir))
        {
            CheckHostApiCompatibility(assembly, $"Recipe package {bundle.PackageName} {bundle.Version}");
            if (bundle.OwnAssemblyNames.Contains(assembly.GetName().Name!))
            {
                ActivateAssembly(assembly, origin);
            }
        }
        return bundle;
    }

    /// <summary>
    /// Load the assemblies of a publish output directory into an isolated
    /// <see cref="PluginLoadContext"/>, anchored on the staging project's <c>Recipes.dll</c> so
    /// that transitive dependencies resolve through <c>Recipes.deps.json</c>.
    /// </summary>
    private List<Assembly> LoadPlugin(string publishDir)
    {
        var anchorDll = Path.Combine(publishDir, "Recipes.dll");
        if (!File.Exists(anchorDll))
        {
            throw new InvalidOperationException(
                $"{publishDir} is not a recipe bundle publish directory: no Recipes.dll");
        }

        var context = new PluginLoadContext(anchorDll);

        // Only load DLLs that are not already loaded in the host and not well-known
        // framework/SDK assemblies. The PluginLoadContext handles lazy resolution of
        // transitive dependencies via AssemblyDependencyResolver.
        var hostAssemblyNames = new HashSet<string>(
            AssemblyLoadContext.Default.Assemblies
                .Select(a => a.GetName().Name!)
                .Where(n => n != null),
            StringComparer.OrdinalIgnoreCase);

        var loadedAssemblies = new List<Assembly>();
        foreach (var dll in Directory.GetFiles(publishDir, "*.dll"))
        {
            var assemblyFileName = Path.GetFileNameWithoutExtension(dll);

            // Skip assemblies already loaded in the host
            if (hostAssemblyNames.Contains(assemblyFileName))
                continue;

            // Skip well-known framework/SDK assemblies that don't contain recipes
            if (IsFrameworkAssembly(assemblyFileName))
                continue;

            try
            {
                var assembly = context.LoadFromAssemblyPath(dll);
                loadedAssemblies.Add(assembly);
                Log.Debug("Plugin context loaded {Assembly} from {Path}", assemblyFileName, dll);
            }
            catch (Exception ex)
            {
                Log.Warning("Failed to load {Assembly} from plugin publish output: {Error}",
                    assemblyFileName, ex.Message);
            }
        }

        return loadedAssemblies;
    }

    private static bool IsFrameworkAssembly(string assemblyName)
    {
        return assemblyName.StartsWith("System.", StringComparison.OrdinalIgnoreCase) ||
               assemblyName.StartsWith("Microsoft.", StringComparison.OrdinalIgnoreCase) ||
               assemblyName.StartsWith("NuGet.", StringComparison.OrdinalIgnoreCase) ||
               assemblyName.StartsWith("xunit", StringComparison.OrdinalIgnoreCase) ||
               assemblyName.StartsWith("testhost", StringComparison.OrdinalIgnoreCase) ||
               assemblyName.StartsWith("coverlet", StringComparison.OrdinalIgnoreCase);
    }

    private static readonly Lazy<HostApiSurface?> HostApi = new(() =>
    {
        var hostPath = typeof(RewriteRpcServer).Assembly.Location;
        return string.IsNullOrEmpty(hostPath) ? null : HostApiSurface.Read(hostPath);
    });

    private static void CheckHostApiCompatibility(Assembly pluginAssembly, string origin)
    {
        if (string.IsNullOrEmpty(pluginAssembly.Location) || HostApi.Value is not { } hostApi)
            return;

        var missing = hostApi.FindMissing(pluginAssembly.Location);
        if (missing.Count > 0)
        {
            throw new InvalidOperationException(
                DescribeIncompatibility(origin, pluginAssembly.GetName().Name!, missing));
        }
    }

    private static string DescribeIncompatibility(string origin, string assemblyName, IReadOnlyList<string> missing)
    {
        const int shown = 5;
        var listed = string.Join("; ", missing.Take(shown));
        if (missing.Count > shown)
        {
            listed += $"; and {missing.Count - shown} more";
        }
        return $"{origin} cannot run on this Moderne CLI: {assemblyName} was compiled against a different " +
               $"version of OpenRewrite.CSharp than the one this CLI bundles, and uses APIs it does not have " +
               $"({listed}). Upgrade the Moderne CLI, or install a version of the recipe package that matches it.";
    }

    private static readonly string[] Languages = [
        "org.openrewrite.csharp.tree.Cs$CompilationUnit",
        "org.openrewrite.xml.tree.Xml$Document",
        PlainTextType,
    ];

    private const string PlainTextType = "org.openrewrite.text.PlainText";

    private async Task ScanPlainText(string treeId, IReadOnlyList<IPlainTextScanner> scanners, ExecutionContext ctx)
    {
        if (scanners.Count == 0)
            return;
        CaptureRefCheckpoint(treeId);
        if (await GetObjectFromRemoteAsync(treeId, PlainTextType) is PlainText text)
            foreach (var scanner in scanners)
                scanner.Scan(text, ctx);
    }

    [JsonRpcMethod("GetLanguages")]
    public Task<string[]> GetLanguages()
    {
        return Task.FromResult(Languages);
    }

    [JsonRpcMethod("Generate", UseSingleObjectParameterDeserialization = true)]
    public Task<GenerateResponse> Generate(GenerateRequest request)
    {
        if (!_preparedRecipes.TryGetValue(request.Id, out var recipe))
        {
            throw new InvalidOperationException($"Prepared recipe not found: {request.Id}");
        }

        var response = new GenerateResponse();

        if (recipe is IScanningRecipe scanning)
        {
            var ctx = GetOrCreateExecutionContext(request.P);
            var acc = GetOrCreateAccumulator(request.Id, scanning, ctx, CyclePhase.Generate);

            var generated = scanning.Generate(acc, ctx);

            foreach (var g in generated)
            {
                var id = g.Id.ToString();
                _localObjects[id] = g;
                response.Ids.Add(id);

                var javaTypeName = RpcSendQueue.ToJavaTypeName(g.GetType());
                if (javaTypeName == null)
                {
                    Log.Warning("Generate: No Java type mapping for {CSharpType}, using fallback",
                        g.GetType().FullName);
                    javaTypeName = "org.openrewrite.csharp.tree.Cs$CompilationUnit";
                }
                response.SourceFileTypes.Add(javaTypeName);
            }
        }

        return Task.FromResult(response);
    }

    [JsonRpcMethod("PrepareRecipe", UseSingleObjectParameterDeserialization = true)]
    public Task<PrepareRecipeResponse> PrepareRecipe(PrepareRecipeRequest request)
    {
        var found = _marketplace.FindRecipe(request.Id);
        if (found == null)
        {
            // The host re-prepares every sub-recipe of a composite by id while building
            // RpcRecipe.getRecipeList(). A sub-recipe that delegates to a Java recipe is not in
            // this marketplace, so a miss means the host owns this recipe: answer with delegatesTo
            // so the host resolves the id locally (the Java recipe is on its classpath) rather than
            // failing with "Recipe not found".
            var delegateId = Tree.RandomId().ToString();
            return Task.FromResult(new PrepareRecipeResponse
            {
                Id = delegateId,
                Descriptor = new RecipeDescriptorDto
                {
                    Name = request.Id,
                    DisplayName = request.Id,
                    InstanceName = request.Id
                },
                EditVisitor = $"edit:{delegateId}",
                DelegatesTo = new DelegatesTo
                {
                    RecipeName = request.Id,
                    Options = request.Options ?? new()
                }
            });
        }

        var (descriptor, recipe) = found.Value;
        if (recipe == null)
        {
            throw new InvalidOperationException($"Recipe {request.Id} has no live instance (installed without constructor)");
        }

        return Task.FromResult(PrepareInstance(recipe, request.Options, request.AcceptsCausesAnotherCycle == true));
    }

    /// <summary>
    /// Prepares a single recipe instance (optionally applying options) and recursively
    /// prepares the full child tree, storing every node in <see cref="_preparedRecipes"/>.
    /// A child that is <see cref="IDelegatesTo"/> carries only <c>DelegatesTo</c> and
    /// no children; all other children have their own <c>RecipeList</c> populated.
    /// </summary>
    private PrepareRecipeResponse PrepareInstance(Recipe recipe, Dictionary<string, object?>? options,
        bool acceptsCausesAnotherCycle)
    {
        // If options are provided, create a new instance with options applied.
        if (options is { Count: > 0 })
        {
            recipe = InstantiateWithOptions(recipe.GetType(), options);
        }

        // Validate the instantiated recipe — the root against the caller's options, and every child
        // against the values its parent set in GetRecipeList(). Because PrepareInstance recurses,
        // this covers the whole tree, and it is still the only place the C# tree gets checked:
        // declarative recipes bundled in an artifact often ship without a test that validates them.
        // It is also the only place that reports a bad option once, since the visitor factories run
        // per source file and validating there turns one misconfiguration into one error per file.
        // Delegating recipes forward to a Java recipe that validates its own options, so they are
        // skipped here.
        List<OptionValidation>? validations = null;
        if (recipe is not IDelegatesTo)
        {
            var descriptor = recipe.GetDescriptor();

            // Reported on this node rather than thrown, so a host can present each rejected option
            // instead of a stack trace, and can refuse the run itself.
            foreach (var option in descriptor.Options)
            {
                if (option.Required && option.Value is null)
                {
                    (validations ??= []).Add(new OptionValidation(option.Name, "is required"));
                }
            }

            // Still thrown, unlike the loop above: Validate() answers with bare strings naming no
            // option, and a host's validation failure has no form without one. Carrying these
            // structurally means widening this published virtual, which belongs with the per-language
            // validation hooks rather than here.
            var validationErrors = recipe.Validate().ToList();
            if (validationErrors.Count > 0)
            {
                throw new ArgumentException(
                    $"Invalid options for recipe `{descriptor.Name}`: {string.Join(" ", validationErrors)}");
            }
        }

        var id = Tree.RandomId().ToString();
        _preparedRecipes[id] = recipe;

        var response = new PrepareRecipeResponse
        {
            Id = id,
            Descriptor = RecipeDescriptorDto.FromDescriptor(recipe.GetDescriptor()),
            EditVisitor = $"edit:{id}",
            ScanVisitor = recipe is IScanningRecipe ? $"scan:{id}" : null,
            CausesAnotherCycle = acceptsCausesAnotherCycle && recipe.CausesAnotherCycle ? true : null,
            Validations = validations
        };

        if (recipe is IDelegatesTo del)
        {
            // Cross-ecosystem child: host resolves locally; no C# child tree.
            response.DelegatesTo = new DelegatesTo
            {
                RecipeName = del.JavaRecipeName,
                Options = del.Options
            };
        }
        else
        {
            OptimizePreconditions(recipe, response);
            // Whole-tree preparation: children are real instances in this recipe's own ALC.
            response.RecipeList = recipe.GetRecipeList()
                .Select(child => PrepareInstance(child, null, acceptsCausesAnotherCycle))
                .ToList();
        }

        return response;
    }

    /// <summary>
    /// Hands the host each precondition that has a Java implementation, so it skips the files that
    /// precondition rejects, and the language gate of a C# visitor. A scanning recipe's editor depends
    /// on its accumulator, so only its scanner is hoisted.
    /// </summary>
    private void OptimizePreconditions(Recipe recipe, PrepareRecipeResponse response)
    {
        try
        {
            if (recipe is IScanningRecipe scanning)
            {
                var scanner = scanning.Scanner(scanning.InitialValue(new ExecutionContext()));
                HoistPreconditions(scanner, response.ScanVisitor!, response.ScanPreconditions);
            }
            else
            {
                HoistPreconditions(recipe.GetVisitor(), response.EditVisitor, response.EditPreconditions);
            }
        }
        catch
        {
            // Some recipes fail to build a visitor outside a run — skip precondition detection
        }
    }

    private void HoistPreconditions(ITreeVisitor<ExecutionContext> visitor, string visitorName,
        List<Precondition> preconditions)
    {
        if (visitor is Check check)
        {
            var entry = ConditionWireEntry(check.Precondition);
            if (entry != null)
            {
                preconditions.Add(entry);
                _hoistedVisitors[visitorName] = true;
            }
            visitor = check.Visitor;
        }

        if (visitor is CSharpVisitor<ExecutionContext>)
        {
            preconditions.Add(new Precondition
            {
                VisitorName = "org.openrewrite.rpc.internal.FindTreesOfType",
                VisitorOptions = new() { ["type"] = "org.openrewrite.csharp.tree.Cs" }
            });
        }
        else if (visitor is OpenRewrite.Xml.XmlVisitor<ExecutionContext> and not IPlainTextScanner)
        {
            preconditions.Add(new Precondition
            {
                VisitorName = "org.openrewrite.rpc.internal.FindTreesOfType",
                VisitorOptions = new() { ["type"] = "org.openrewrite.xml.tree.Xml" }
            });
        }
    }

    /// <summary>
    /// Translate a precondition condition (operand) to a wire entry.
    /// Composites recurse into <c>op</c> + <c>operands</c>; leaves carry
    /// <c>visitorName</c>. Returns <c>null</c> when the condition can't be
    /// serialized (e.g. an opaque local visitor with no recipe identity);
    /// the caller leaves the wrapper intact so the gate runs C#-side.
    /// </summary>
    private Precondition? ConditionWireEntry(ITreeVisitor<ExecutionContext> condition)
    {
        if (condition is IComposite composite)
        {
            var operands = new List<Precondition>(composite.Operands.Count);
            foreach (var operand in composite.Operands)
            {
                var nested = ConditionWireEntry(operand);
                if (nested == null)
                {
                    return null;
                }
                operands.Add(nested);
            }
            return new Precondition { Op = composite.Op, Operands = operands };
        }
        // Common case: helpers like UsesMethod / UsesType return a
        // lightweight RecipeRef so the recipe author can declare a
        // precondition without firing an RPC at GetVisitor() time.
        // Java's PreparedRecipeCache.instantiateVisitor constructs the
        // named recipe via Jackson and uses its visitor.
        if (condition is RecipeRef recipeRef)
        {
            return new Precondition
            {
                VisitorName = recipeRef.RecipeName,
                VisitorOptions = recipeRef.Options.ToDictionary(kvp => kvp.Key, kvp => kvp.Value!)
            };
        }
        // Leaf with no wire identity — the Java host can't evaluate it
        // remotely. Leave the wrapper intact so the gate runs C#-side.
        return null;
    }

    private static Recipe InstantiateWithOptions(Type recipeType, Dictionary<string, object?> options)
    {
        var recipe = (Recipe)Activator.CreateInstance(recipeType)!;
        foreach (var (key, value) in options)
        {
            var prop = recipeType.GetProperty(key, BindingFlags.Public | BindingFlags.Instance | BindingFlags.IgnoreCase);
            if (prop == null || !prop.CanWrite)
            {
                continue;
            }
            var converted = ConvertOptionValue(value, prop.PropertyType);
            if (converted == null && prop.PropertyType.IsValueType &&
                Nullable.GetUnderlyingType(prop.PropertyType) == null)
            {
                continue;
            }
            prop.SetValue(recipe, converted);
        }
        return recipe;
    }

    /// <summary>
    /// Coerce a recipe option value received over the wire to its target property type.
    /// The streaming <c>SystemTextJsonFormatter</c> deserializes <c>object</c>-typed values
    /// to <see cref="JsonElement"/>, which is not <see cref="IConvertible"/> — so a plain
    /// <see cref="Convert.ChangeType(object?, Type)"/> throws. Deserialize the fragment
    /// straight to the property type instead. A non-<see cref="JsonElement"/> value (an
    /// in-process call or a test passing a direct CLR value) keeps the prior conversion.
    /// </summary>
    private static object? ConvertOptionValue(object? value, Type targetType)
    {
        if (value is JsonElement element)
        {
            return ConvertOptionElement(element, targetType);
        }
        if (value is null || targetType.IsInstanceOfType(value))
        {
            return value;
        }
        var conversionType = Nullable.GetUnderlyingType(targetType) ?? targetType;
        return Convert.ChangeType(value, conversionType);
    }

    private static object? ConvertOptionElement(JsonElement element, Type targetType)
    {
        var underlying = Nullable.GetUnderlyingType(targetType) ?? targetType;

        if (element.ValueKind == JsonValueKind.Null || element.ValueKind == JsonValueKind.Undefined)
        {
            return null;
        }

        if (element.ValueKind == JsonValueKind.String)
        {
            var text = element.GetString()!;
            if (underlying != typeof(string) && string.IsNullOrWhiteSpace(text))
            {
                return null;
            }
            if (TryCoerceFromString(text, underlying, out var coerced))
            {
                return coerced;
            }
        }
        else if (underlying == typeof(string))
        {
            return element.ValueKind == JsonValueKind.Object || element.ValueKind == JsonValueKind.Array
                ? element.Deserialize(targetType, RpcJson.Options)
                : element.GetRawText();
        }

        return element.Deserialize(targetType, RpcJson.Options);
    }

    private static readonly HashSet<Type> NumericOptionTypes =
    [
        typeof(sbyte), typeof(byte), typeof(short), typeof(ushort), typeof(int), typeof(uint),
        typeof(long), typeof(ulong), typeof(float), typeof(double), typeof(decimal)
    ];

    private static bool TryCoerceFromString(string text, Type targetType, out object? result)
    {
        result = null;
        if (targetType == typeof(bool))
        {
            var trimmed = text.Trim();
            if (bool.TryParse(trimmed, out var flag))
            {
                result = flag;
                return true;
            }
            if (trimmed == "1" || trimmed == "0")
            {
                result = trimmed == "1";
                return true;
            }
            return false;
        }
        if (NumericOptionTypes.Contains(targetType))
        {
            try
            {
                result = Convert.ChangeType(text.Trim(), targetType, CultureInfo.InvariantCulture);
                return true;
            }
            catch (Exception e) when (e is FormatException or OverflowException)
            {
                return false;
            }
        }
        if (targetType != typeof(string) && typeof(IEnumerable).IsAssignableFrom(targetType))
        {
            var elementType = targetType.IsArray
                ? targetType.GetElementType()!
                : targetType.GetInterfaces()
                    .Concat([targetType])
                    .FirstOrDefault(i => i.IsGenericType && i.GetGenericTypeDefinition() == typeof(IEnumerable<>))
                    ?.GetGenericArguments()[0];
            if (elementType == typeof(string))
            {
                var items = new JsonArray();
                foreach (var part in text.Split(','))
                {
                    items.Add(JsonValue.Create(part));
                }
                result = items.Deserialize(targetType, RpcJson.Options);
                return true;
            }
        }
        return false;
    }

    [JsonRpcMethod("Visit", UseSingleObjectParameterDeserialization = true)]
    public async Task<VisitResponse> Visit(VisitRequest request)
    {
        // Skip source file types that the C# server can't handle
        if (request.SourceFileType != null &&
            !request.SourceFileType.StartsWith("org.openrewrite.csharp.") &&
            !request.SourceFileType.StartsWith("org.openrewrite.xml."))
        {
            return new VisitResponse { Modified = false };
        }

        var ctx = GetOrCreateExecutionContext(request.PId);
        var visitor = VisitorFor(request.VisitorName, ctx);

        if (request.SourceFileType == PlainTextType)
        {
            await ScanPlainText(request.TreeId, IPlainTextScanner.Of(visitor) is { } scanner ? [scanner] : [], ctx);
            return new VisitResponse { Modified = false };
        }

        // Fetch tree from the remote (Java) process
        CaptureRefCheckpoint(request.TreeId);
        var tree = await GetObjectFromRemoteAsync(request.TreeId, request.SourceFileType);
        var cursor = await GetCursorFromRemoteAsync(request.CursorIds, request.SourceFileType);

        var result = LineEndings.Preserve(tree, visitor.Visit(tree, ctx, cursor));

        var modified = !ReferenceEquals(tree, result);
        if (result == null)
        {
            _localObjects.TryRemove(request.TreeId, out _);
        }
        else if (modified)
        {
            _localObjects[request.TreeId] = result;
        }

        return new VisitResponse { Modified = modified };
    }

    /// <summary>
    /// The visitor that <see cref="Visit"/> and <see cref="BatchVisit"/> run for a prepared recipe's
    /// <c>edit:&lt;id&gt;</c> or <c>scan:&lt;id&gt;</c>, without the precondition the host evaluates.
    /// </summary>
    internal ITreeVisitor<ExecutionContext> VisitorFor(string visitorName, ExecutionContext ctx)
    {
        var parts = visitorName.Split(':', 2);
        if (parts.Length != 2)
        {
            throw new ArgumentException($"Invalid visitor name format: {visitorName}");
        }

        var phase = parts[0];
        var recipeId = parts[1];
        if (phase != "scan" && phase != "edit")
        {
            throw new ArgumentException($"Unknown visitor phase: {phase}");
        }

        if (!_preparedRecipes.TryGetValue(recipeId, out var recipe))
        {
            throw new InvalidOperationException($"Prepared recipe not found: {recipeId}");
        }

        ITreeVisitor<ExecutionContext> visitor;
        if (recipe is IScanningRecipe scanning)
        {
            visitor = phase == "scan"
                ? scanning.Scanner(GetOrCreateAccumulator(recipeId, scanning, ctx, CyclePhase.Scan))
                : scanning.Editor(GetOrCreateAccumulator(recipeId, scanning, ctx, CyclePhase.Edit));
        }
        else
        {
            visitor = recipe.GetVisitor();
        }
        if (visitor is Check check && _hoistedVisitors.ContainsKey(visitorName))
        {
            visitor = check.Visitor;
        }
        return phase == "edit" ? GeneratedCode.Gate(recipe, visitor) : visitor;
    }

    [JsonRpcMethod("BatchVisit", UseSingleObjectParameterDeserialization = true)]
    public async Task<BatchVisitResponse> BatchVisit(BatchVisitRequest request)
    {
        // Skip source file types that the C# server can't handle
        if (request.SourceFileType != null &&
            !request.SourceFileType.StartsWith("org.openrewrite.csharp.") &&
            !request.SourceFileType.StartsWith("org.openrewrite.xml."))
        {
            if (request.SourceFileType == PlainTextType)
            {
                var textCtx = GetOrCreateExecutionContext(request.PId);
                await ScanPlainText(request.TreeId, request.Visitors
                    .Select(v => IPlainTextScanner.Of(VisitorFor(v.Visitor, textCtx))).OfType<IPlainTextScanner>().ToList(), textCtx);
            }
            return new BatchVisitResponse
            {
                Results = request.Visitors.Select(_ => new BatchVisitResult
                {
                    Modified = false,
                    Deleted = false
                }).ToList()
            };
        }

        var sw = Stopwatch.StartNew();
        CaptureRefCheckpoint(request.TreeId);
        var tree = await GetObjectFromRemoteAsync(request.TreeId, request.SourceFileType);
        var cursor = await GetCursorFromRemoteAsync(request.CursorIds, request.SourceFileType);
        var fetchMs = sw.ElapsedMilliseconds;

        var ctx = GetOrCreateExecutionContext(request.PId);
        var results = new List<BatchVisitResult>();
        var knownIds = CollectSearchResultIds(tree);
        var collectMs = sw.ElapsedMilliseconds - fetchMs;

        long visitMs = 0, searchCollectMs = 0;
        int modifiedCount = 0;

        foreach (var item in request.Visitors)
        {
            var visitor = VisitorFor(item.Visitor, ctx);

            var visitStart = sw.ElapsedMilliseconds;
            var result = LineEndings.Preserve(tree, visitor.Visit(tree, ctx, cursor));
            visitMs += sw.ElapsedMilliseconds - visitStart;

            var modified = !ReferenceEquals(tree, result);
            var deleted = result == null;
            if (modified) modifiedCount++;


            // Diff SearchResult IDs against the running set
            var searchStart = sw.ElapsedMilliseconds;
            List<string> searchResultIds;
            if (deleted)
            {
                searchResultIds = [];
            }
            else if (!modified)
            {
                searchResultIds = [];
            }
            else
            {
                var afterIds = CollectSearchResultIds(result!);
                searchResultIds = afterIds.Except(knownIds).ToList();
                knownIds.UnionWith(searchResultIds);
            }
            searchCollectMs += sw.ElapsedMilliseconds - searchStart;

            results.Add(new BatchVisitResult
            {
                Modified = modified,
                Deleted = deleted,
                HasNewMessages = false,
                SearchResultIds = searchResultIds
            });

            if (deleted)
            {
                _localObjects.TryRemove(request.TreeId, out _);
                break;
            }

            if (modified)
            {
                tree = result!;
            }
        }

        sw.Stop();
        if (sw.ElapsedMilliseconds > 100)
        {
            Log.Debug("BatchVisit: {TreeId} {Visitors} visitors, {Modified} modified, " +
                "fetch={FetchMs}ms visit={VisitMs}ms searchCollect={SearchMs}ms total={TotalMs}ms",
                request.TreeId, request.Visitors.Count, modifiedCount,
                fetchMs, visitMs, searchCollectMs, sw.ElapsedMilliseconds);
        }

        // Store final tree in localObjects
        if (tree != null)
        {
            _localObjects[tree.Id.ToString()] = tree;
            if (tree.Id.ToString() != request.TreeId)
            {
                _localObjects[request.TreeId] = tree;
            }
        }

        return new BatchVisitResponse { Results = results };
    }

    private static HashSet<string> CollectSearchResultIds(Tree? tree)
    {
        var ids = new HashSet<string>();
        if (tree == null) return ids;

        new SearchResultCollector(ids).Visit(tree, 0);
        return ids;
    }

    private class SearchResultCollector(HashSet<string> ids) : CSharpVisitor<int>
    {
        public override Marker VisitMarker(Marker marker, int p)
        {
            if (marker is SearchResult sr)
            {
                ids.Add(sr.Id.ToString());
            }
            return base.VisitMarker(marker, p);
        }
    }

    public static async Task RunAsync(RecipeMarketplace? marketplace = null,
        string? recipeInstallDir = null,
        string? metricsCsv = null,
        CancellationToken cancellationToken = default)
    {
        using var inputStream = Console.OpenStandardInput();
        using var outputStream = Console.OpenStandardOutput();
        await RunAsync(inputStream, outputStream, marketplace, recipeInstallDir, metricsCsv, cancellationToken);
    }

    /// <summary>
    /// Serves JSON-RPC requests read from <paramref name="inputStream"/>, writing the messages to
    /// <paramref name="outputStream"/>, which is stdout when the server runs as its own process.
    /// </summary>
    internal static async Task RunAsync(Stream inputStream, Stream outputStream, RecipeMarketplace? marketplace,
        string? recipeInstallDir, string? metricsCsv, CancellationToken cancellationToken)
    {
        // Only the JSON-RPC messages may go to stdout. Code that runs in this process and writes to Console.Out,
        // such as a project's source generator while its compilation runs, would put stray lines between them,
        // and the peer closes the connection at the first one.
        Console.SetOut(new ConsoleOutputLog());

        marketplace ??= new RecipeMarketplace();

        // Scan current assembly for IRecipeActivator implementations
        foreach (var type in Assembly.GetExecutingAssembly().GetExportedTypes())
        {
            if (typeof(IRecipeActivator).IsAssignableFrom(type) && !type.IsAbstract && !type.IsInterface)
            {
                var activator = (IRecipeActivator)Activator.CreateInstance(type)!;
                activator.Activate(marketplace);
            }
        }

        // Stream the JSON-RPC envelope with System.Text.Json (Utf8JsonWriter/Utf8JsonReader)
        // instead of Newtonsoft's JToken-DOM formatter. The wire format stays JSON and matches
        // Java's expectations (camelCase property names, string enum values, omitted nulls) via
        // the shared RpcJson.Options. See RpcJson for why this is far cheaper on the .NET side
        // (no per-message DOM, no per-value converter scan under lock, far less GC pressure).
        var formatter = new SystemTextJsonFormatter
        {
            JsonSerializerOptions = RpcJson.Options,
        };

        var server = new RewriteRpcServer(marketplace, recipeInstallDir);

        // Wrap the handler so each dispatched request records timing + cache residency
        // (local/remote/refs) — flat with per-file Evict, ramping without.
        IJsonRpcMessageHandler handler = new HeaderDelimitedMessageHandler(outputStream, inputStream, formatter);
        RpcMetricsWriter? metrics = null;
        if (!string.IsNullOrEmpty(metricsCsv))
        {
            metrics = new RpcMetricsWriter(metricsCsv, () =>
                (server._localObjects.Count, server._remoteObjects.Count,
                    server._localRefs.HighWater + server._remoteRefs.Count));
            handler = new MetricsMessageHandler(handler, metrics);
        }

        using var jsonRpc = new StringErrorDataJsonRpc(handler);
        jsonRpc.Disconnected += (_, e) =>
            Log.Information(e.Exception, "JSON-RPC disconnected: {Reason} {Description}", e.Reason, e.Description);
        _current = server;
        server.Connect(jsonRpc);

        try
        {
            await jsonRpc.Completion.WaitAsync(cancellationToken);
        }
        finally
        {
            _current = null;
            metrics?.Dispose();
        }
    }

    /// <summary>
    /// Parses source content, handling .csproj files locally and delegating others to Java.
    /// </summary>
    public SourceFile ParseOnRemote(string sourcePath, string content, string? sourceFileType = null)
    {
        // Parse .csproj files locally using C# XmlParser + MSBuildProject marker
        var csprojParser = new Xml.CsprojParser();
        if (csprojParser.Accept(sourcePath))
        {
            var doc = csprojParser.Parse(content, sourcePath);
            var id = doc.Id.ToString();
            _localObjects[id] = doc;
            return doc;
        }

        var response = _jsonRpc!.InvokeWithParameterObjectAsync<List<string>>(
            "Parse",
            new ParseRequest
            {
                Inputs = [new ParseInput { Text = content, SourcePath = sourcePath }]
            }
        ).GetAwaiter().GetResult();

        if (response.Count == 0)
            throw new InvalidOperationException($"Parse returned no results for {sourcePath}");

        var id2 = response[0];
        return (SourceFile)GetObjectFromRemoteAsync(id2, sourceFileType).GetAwaiter().GetResult();
    }

    /// <summary>
    /// Asks the Java peer to prepare a recipe by name and options.
    /// Returns a response containing the edit visitor name for use with VisitOnRemoteAsync.
    /// </summary>
    public PrepareRecipeResponse PrepareRecipeOnRemote(string recipeId, Dictionary<string, object?>? options = null)
    {
        return _jsonRpc!.InvokeWithParameterObjectAsync<PrepareRecipeResponse>(
            "PrepareRecipe",
            new PrepareRecipeRequest { Id = recipeId, Options = options ?? new() }
        ).GetAwaiter().GetResult();
    }

    /// <summary>
    /// Runs a prepared visitor on the Java peer. The tree must already be in _localObjects
    /// so Java can fetch it via the GetObject callback.
    /// Returns the (possibly modified) tree.
    /// </summary>
    public Tree VisitOnRemote(string visitorName, string treeId, string? sourceFileType,
        string? pId = null, Dictionary<string, object?>? visitorOptions = null)
    {
        var response = _jsonRpc!.InvokeWithParameterObjectAsync<VisitResponse>(
            "Visit",
            new VisitRequest
            {
                VisitorName = visitorName, TreeId = treeId, SourceFileType = sourceFileType,
                PId = pId, VisitorOptions = visitorOptions
            }
        ).GetAwaiter().GetResult();

        Log.Debug("RPC VisitOnRemote: {VisitorName} on {TreeId} => modified={Modified}",
            visitorName, treeId, response.Modified);

        if (response.Modified)
        {
            return GetObjectFromRemoteAsync(treeId, sourceFileType).GetAwaiter().GetResult();
        }

        return (Tree)_localObjects[treeId]!;
    }

    [JsonRpcMethod("SetDataTableStore", UseSingleObjectParameterDeserialization = true)]
    public Task<bool> SetDataTableStore(SetDataTableStoreRequest request)
    {
        _configuredDataTableStore = request.ToDataTableStore();
        return Task.FromResult(true);
    }

    /// <summary>
    /// JSON-RPC handler and public API for resetting all cached state.
    /// When called via JSON-RPC from the remote process, clears local caches.
    /// When called directly (e.g., from test infrastructure), also sends Reset
    /// to the remote process to clear its caches.
    /// </summary>
    [JsonRpcMethod("Reset")]
    public Task<bool> Reset()
    {
        ClearLocalState();
        return Task.FromResult(true);
    }

    /// <summary>
    /// Resets all cached state in both the local and remote RPC processes.
    /// Call between operations that don't share state (e.g., between tests)
    /// to prevent unbounded memory growth from accumulated objects.
    /// </summary>
    [JsonRpcIgnore]
    public void ResetAll()
    {
        // Send reset to remote process (which clears its caches)
        _jsonRpc!.InvokeWithParameterObjectAsync<bool>("Reset", new { }).GetAwaiter().GetResult();

        // Clear local caches
        ClearLocalState();
    }

    private void ClearLocalState()
    {
        foreach (var id in _parses.Keys)
        {
            if (_parses.TryRemove(id, out var parse))
                parse.Dispose();
        }
        _streamedParses = 0;
        _localObjects.Clear();
        _remoteObjects.Clear();
        _localRefs.Clear();
        _remoteRefs.Clear();
        _refCheckpoints.Clear();
        _preparedRecipes.Clear();
        _recipeAccumulators.Clear();
        _hoistedVisitors.Clear();
        _executionContexts.Clear();
    }

    /// <summary>
    /// Records the ref high-water before a source file is first visited (first visit wins), so
    /// <see cref="Evict"/> can roll back exactly the refs that file introduced.
    /// </summary>
    private void CaptureRefCheckpoint(string treeId)
    {
        _refCheckpoints.GetOrAdd(treeId, _ =>
        {
            var remoteMax = -1;
            foreach (var key in _remoteRefs.Keys)
            {
                if (key > remoteMax)
                {
                    remoteMax = key;
                }
            }
            return (_localRefs.HighWater, remoteMax);
        });
    }

    /// <summary>
    /// Drops one source file's tree and rolls back the refs it introduced; recipe/accumulator/
    /// context state (keyed separately) is preserved. Fire-and-forget, so it returns no response.
    /// </summary>
    [JsonRpcMethod("Evict", UseSingleObjectParameterDeserialization = true)]
    public void Evict(EvictRequest request)
    {
        if (string.IsNullOrEmpty(request.Id))
        {
            return;
        }
        _localObjects.TryRemove(request.Id, out _);
        _remoteObjects.TryRemove(request.Id, out _);
        if (_refCheckpoints.TryRemove(request.Id, out var cp))
        {
            _localRefs.RollbackTo(cp.LocalRefs);
            foreach (var key in _remoteRefs.Keys)
            {
                if (key > cp.RemoteRefsMax)
                {
                    _remoteRefs.TryRemove(key, out _);
                }
            }
        }
    }

    /// <summary>
    /// Stores a tree in the local object cache so Java can fetch it via GetObject.
    /// </summary>
    internal void StoreLocalObject(string id, object obj) => _localObjects[id] = obj;

    /// <summary>
    /// Gets or creates an ExecutionContext by ID, caching it for reuse across phases.
    /// </summary>
    private ExecutionContext GetOrCreateExecutionContext(string? pId)
    {
        if (pId != null && _executionContexts.TryGetValue(pId, out var existing))
        {
            InstallDataTableStore(existing);
            return existing;
        }

        var ctx = new ExecutionContext();
        // Inject the build context captured during ParseSolution so that
        // reattestation (MSBuildProjectHelper) can materialize build files
        _buildContext?.StoreIn(ctx);
        InstallDataTableStore(ctx);

        if (pId != null)
        {
            _executionContexts[pId] = ctx;
            _localObjects[pId] = ctx;
        }
        return ctx;
    }

    private void InstallDataTableStore(ExecutionContext ctx)
    {
        var store = _configuredDataTableStore;
        if (store != null)
        {
            ctx.PutMessage(DataTable<object>.DataTableStoreKey, store);
        }
    }

    private enum CyclePhase { Scan, Generate, Edit }

    /// <summary>
    /// A recipe's first scan after it edited starts a new cycle with a fresh accumulator, because the host scans
    /// before it edits in every cycle. A cycle whose scan never reaches this server keeps the previous accumulator.
    /// </summary>
    private object GetOrCreateAccumulator(string recipeId, IScanningRecipe recipe, ExecutionContext ctx,
        CyclePhase phase) =>
        _recipeAccumulators.AddOrUpdate(recipeId,
            _ => (recipe.InitialValue(ctx), phase == CyclePhase.Edit),
            (_, latest) => phase switch
            {
                CyclePhase.Scan when latest.EditedSinceScan => (recipe.InitialValue(ctx), false),
                CyclePhase.Edit => (latest.Accumulator, true),
                _ => latest
            }).Accumulator;

    private class TreeCodec : IRpcCodec
    {
        public static readonly TreeCodec Instance = new();
        public void RpcSend(object after, RpcSendQueue q)
        {
            switch (after)
            {
                case ParseError pe: pe.RpcSend(pe, q); break;
                case PlainText pt: pt.RpcSend(pt, q); break;
                case OpenRewrite.Xml.Xml xml: new OpenRewrite.Xml.Rpc.XmlSender().Visit(xml, q); break;
                default: new CSharpSender().Visit((J)after, q); break;
            }
        }
        public object RpcReceive(object before, RpcReceiveQueue q)
        {
            return before switch
            {
                ParseError pe => pe.RpcReceive(pe, q),
                PlainText pt => pt.RpcReceive(pt, q),
                OpenRewrite.Xml.Xml xml => new OpenRewrite.Xml.Rpc.XmlReceiver().Visit(xml, q)!,
                _ => new CSharpReceiver().Visit((J)before, q)!
            };
        }
    }
}

/// <summary>
/// Writes one CSV row per dispatched RPC call: timing, managed-heap memory, and object/ref cache
/// residency. Same schema as the Go and Python servers. Thread-safe; rows are flushed eagerly.
/// </summary>
internal sealed class RpcMetricsWriter : IDisposable
{
    private const string Header =
        "timestamp,method,duration_ms,error,memory_used_bytes,memory_max_bytes,local_objects,remote_objects,refs";

    private readonly StreamWriter _writer;
    private readonly Func<(int Local, int Remote, int Refs)> _cacheSizes;
    private readonly object _lock = new();
    private bool _disposed;

    public RpcMetricsWriter(string path, Func<(int, int, int)> cacheSizes)
    {
        _cacheSizes = cacheSizes;
        _writer = new StreamWriter(new FileStream(path, FileMode.Create, FileAccess.Write, FileShare.Read));
        _writer.WriteLine(Header);
        _writer.Flush();
    }

    public void Record(string method, double durationMs, string? error)
    {
        var (local, remote, refs) = _cacheSizes();
        var used = GC.GetTotalMemory(false);
        var max = GC.GetGCMemoryInfo().HeapSizeBytes;
        var timestamp = DateTimeOffset.UtcNow.ToString("O");
        lock (_lock)
        {
            if (_disposed)
            {
                return;
            }
            _writer.WriteLine(
                $"{timestamp},{method},{durationMs:F0},{Escape(error)},{used},{max},{local},{remote},{refs}");
            _writer.Flush();
        }
    }

    // Quote per RFC 4180 only when the field contains a comma, quote, or newline (errors can).
    private static string Escape(string? field)
    {
        if (string.IsNullOrEmpty(field))
        {
            return "";
        }
        if (field.IndexOfAny([',', '"', '\n', '\r']) < 0)
        {
            return field;
        }
        return $"\"{field.Replace("\"", "\"\"")}\"";
    }

    public void Dispose()
    {
        lock (_lock)
        {
            if (_disposed)
            {
                return;
            }
            _disposed = true;
            _writer.Dispose();
        }
    }
}

/// <summary>
/// Wraps the message handler to record a metrics row when each inbound request's response is
/// written. Notifications (Evict) get no response and aren't recorded; outbound requests are ignored.
/// </summary>
internal sealed class MetricsMessageHandler : IJsonRpcMessageHandler, IJsonRpcMessageBufferManager, IDisposable
{
    private readonly IJsonRpcMessageHandler _inner;
    private readonly RpcMetricsWriter _metrics;
    private readonly ConcurrentDictionary<RequestId, (string Method, long Start)> _inflight = new();

    public MetricsMessageHandler(IJsonRpcMessageHandler inner, RpcMetricsWriter metrics)
    {
        _inner = inner;
        _metrics = metrics;
    }

    public bool CanRead => _inner.CanRead;
    public bool CanWrite => _inner.CanWrite;
    public IJsonRpcMessageFormatter Formatter => _inner.Formatter;

    // JsonRpc looks for this interface on the outermost handler only, so a wrapper that
    // omits it strands the callback that lets the inner handler advance past a consumed
    // message: its read buffer then grows for the life of the connection, and the final
    // read sees leftover bytes instead of the empty buffer that means a clean disconnect.
    public void DeserializationComplete(JsonRpcMessage message) =>
        (_inner as IJsonRpcMessageBufferManager)?.DeserializationComplete(message);

    public async ValueTask<JsonRpcMessage?> ReadAsync(CancellationToken cancellationToken)
    {
        var message = await _inner.ReadAsync(cancellationToken).ConfigureAwait(false);
        if (message is JsonRpcRequest { IsResponseExpected: true } request)
        {
            _inflight[request.RequestId] = (request.Method ?? "", Stopwatch.GetTimestamp());
        }
        return message;
    }

    public async ValueTask WriteAsync(JsonRpcMessage message, CancellationToken cancellationToken)
    {
        await _inner.WriteAsync(message, cancellationToken).ConfigureAwait(false);
        // Only responses to inbound requests carry an id we put in _inflight; outbound requests we
        // send to Java are JsonRpcRequest and never match, so their ids can't collide here.
        if (message is JsonRpcResult or JsonRpcError &&
            message is IJsonRpcMessageWithId withId &&
            _inflight.TryRemove(withId.RequestId, out var entry))
        {
            var durationMs = Stopwatch.GetElapsedTime(entry.Start).TotalMilliseconds;
            var error = (message as JsonRpcError)?.Error?.Message;
            _metrics.Record(entry.Method, durationMs, error);
        }
    }

    public void Dispose()
    {
        (_inner as IDisposable)?.Dispose();
        _metrics.Dispose();
    }
}

/// <summary>
/// The connection to the Java peer. It ensures error.data is always a string,
/// for compatibility with the Java io.moderne:jsonrpc library which
/// expects error.detail.data to be a string, not a structured object.
/// It also dispatches messages the way <see cref="DispatchRequestAsync"/> describes.
/// </summary>
internal class StringErrorDataJsonRpc : StreamJsonRpc.JsonRpc
{
    public StringErrorDataJsonRpc(StreamJsonRpc.IJsonRpcMessageHandler handler) : base(handler)
    {
    }

    /// <summary>
    /// Called on the thread that reads messages, in the order they arrive. A request runs on the
    /// thread pool, so one that calls back into Java does not block reading the response. A
    /// notification runs here, before the next message is read, because Java does not wait for it.
    /// Java rolls back its own refs as it sends Evict and goes straight on to the next request.
    /// A notification handler therefore must be synchronous and must not wait on Java.
    /// </summary>
    protected override ValueTask<JsonRpcMessage> DispatchRequestAsync(JsonRpcRequest request,
        TargetMethod targetMethod, CancellationToken cancellationToken)
    {
        ReaderOrPool.OnReader = !request.IsResponseExpected;
        try
        {
            return base.DispatchRequestAsync(request, targetMethod, cancellationToken);
        }
        finally
        {
            ReaderOrPool.OnReader = false;
        }
    }

    /// <summary>
    /// The context <see cref="RewriteRpcServer.Connect"/> installs. It runs a handler on the thread
    /// pool, except for the one <see cref="DispatchRequestAsync"/> marks to run in place.
    /// </summary>
    internal sealed class ReaderOrPool : SynchronizationContext
    {
        [ThreadStatic] internal static bool OnReader;

        public override void Post(SendOrPostCallback d, object? state)
        {
            if (OnReader)
            {
                OnReader = false;
                d(state);
            }
            else
            {
                base.Post(d, state);
            }
        }
    }

    protected override StreamJsonRpc.Protocol.JsonRpcError.ErrorDetail CreateErrorDetails(
        StreamJsonRpc.Protocol.JsonRpcRequest request, Exception exception)
    {
        return new StreamJsonRpc.Protocol.JsonRpcError.ErrorDetail
        {
            Code = (StreamJsonRpc.Protocol.JsonRpcErrorCode)(-32603),
            Message = exception.Message,
            Data = exception.ToString()
        };
    }
}

// --- Request/Response DTOs ---

public class ParseSolutionRequest
{
    public string Path { get; set; } = "";
    public string RootDir { get; set; } = "";
    public Dictionary<string, object>? Options { get; set; }

    /// <summary>
    /// Whether the response holds the project files alone, and each source file follows from
    /// <see cref="RewriteRpcServer.ParseSolutionNext"/>, parsed as it is asked for. A server that predates it
    /// answers with every file, as it does when this is false.
    /// </summary>
    public bool Stream { get; set; }

    /// <summary>Project files an earlier parse emitted, full or relative to RootDir, to leave out with their sources.</summary>
    public List<string>? ParsedProjects { get; set; }
}

public class ParseSolutionNextRequest
{
    /// <summary>The parse to continue, as <see cref="ParseSolutionResponse.Next"/> names it.</summary>
    public string Id { get; set; } = "";
}

public class DependencyRequest
{
    /// <summary>
    /// NuGet package id, or a BCL assembly name when <see cref="Version"/> is null. With a null
    /// version it may instead be an assembly's path, which is enumerated against the assemblies beside it.
    /// </summary>
    public string Id { get; set; } = "";

    /// <summary>Package version; null names a BCL assembly in the runtime's shared framework.</summary>
    public string? Version { get; set; }

    /// <summary>Framework whose compile assets to enumerate, e.g. "net10.0".</summary>
    public string TargetFramework { get; set; } = "";
}

public class ParseSolutionResponse
{
    public List<ParseSolutionResponseItem> Items { get; set; } = new();

    /// <summary>Milliseconds spent restoring NuGet dependencies for this entry path.</summary>
    public long RestoreTimeMs { get; set; }

    /// <summary>
    /// The parse to ask <see cref="RewriteRpcServer.ParseSolutionNext"/> for more files of, or null when this
    /// response ends it. Null is left out of the response, so a client that predates it reads the same response.
    /// </summary>
    public string? Next { get; set; }
}

public class ParseSolutionResponseItem
{
    public string Id { get; set; } = "";
    public string SourceFileType { get; set; } = "";

    // Relative source path. The Java side builds Quark items from it locally, and names the
    // file in the ParseError it substitutes when fetching any other item fails.
    public string? SourcePath { get; set; }
}

public class GetObjectRequest
{
    public string Id { get; set; } = "";
    public string? SourceFileType { get; set; }
}

public class AbortGetObjectRequest
{
    public string Id { get; set; } = "";
}

[JsonPolymorphic(TypeDiscriminatorPropertyName = "kind")]
[JsonDerivedType(typeof(Csv), "CSV")]
[JsonDerivedType(typeof(NoOp), "NOOP")]
public abstract class SetDataTableStoreRequest
{
    public abstract IDataTableStore ToDataTableStore();

    public sealed class Csv : SetDataTableStoreRequest
    {
        public string? OutputDir { get; set; }
        public Dictionary<string, string>? PrefixColumns { get; set; }
        public Dictionary<string, string>? SuffixColumns { get; set; }

        public override IDataTableStore ToDataTableStore() =>
            string.IsNullOrEmpty(OutputDir)
                ? new InMemoryDataTableStore()
                : new CsvDataTableStore(
                    OutputDir,
                    PrefixColumns ?? new Dictionary<string, string>(),
                    SuffixColumns ?? new Dictionary<string, string>());
    }

    public sealed class NoOp : SetDataTableStoreRequest
    {
        public override IDataTableStore ToDataTableStore() => new InMemoryDataTableStore();
    }
}

public class ParseRequest
{
    public List<ParseInput> Inputs { get; set; } = new();
    public string? RelativeTo { get; set; }
}

public class ParseInput
{
    public string Text { get; set; } = "";
    public string SourcePath { get; set; } = "";
}

public class PrintRequest
{
    public string TreeId { get; set; } = "";
    public string? SourcePath { get; set; }
    public string? SourceFileType { get; set; }
    public string? MarkerPrinter { get; set; }
    [JsonPropertyName("cursor")]
    public List<string>? CursorIds { get; set; }
}

public class EvictRequest
{
    public string Id { get; set; } = "";
}

public class GetMarketplaceResponseRow
{
    public RecipeDescriptorDto Descriptor { get; set; } = null!;
    public List<List<CategoryDescriptorDto>> CategoryPaths { get; set; } = [];
    public string? PackageName { get; set; }
}

public class CategoryDescriptorDto
{
    public string DisplayName { get; set; } = "";
    public string? Description { get; set; }
}

/// <summary>
/// Reads <c>estimatedEffortPerOccurrence</c> from either the Java wire shape (a
/// JSON number of seconds) or the C# wire shape (an ISO-8601 duration string),
/// normalizing both to an ISO-8601 string. Writes the ISO-8601 string, which
/// the Java peer's Jackson Duration deserializer accepts.
/// </summary>
public sealed class DurationWireConverter : JsonConverter<string?>
{
    public override string? Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options)
    {
        switch (reader.TokenType)
        {
            case JsonTokenType.Null:
                return null;
            case JsonTokenType.String:
                return reader.GetString();
            case JsonTokenType.Number:
                return System.Xml.XmlConvert.ToString(TimeSpan.FromSeconds(reader.GetDouble()));
            default:
                reader.Skip();
                return null;
        }
    }

    public override void Write(Utf8JsonWriter writer, string? value, JsonSerializerOptions options)
    {
        if (value is null)
            writer.WriteNullValue();
        else
            writer.WriteStringValue(value);
    }
}

public class RecipeDescriptorDto
{
    public string Name { get; set; } = "";
    public string DisplayName { get; set; } = "";
    public string InstanceName { get; set; } = "";
    public string Description { get; set; } = "";
    public HashSet<string> Tags { get; set; } = [];

    // The Java peer serializes the recipe's estimatedEffortPerOccurrence
    // (a Duration) as a JSON number of seconds, while the C# side emits it as
    // an ISO-8601 duration string. Accept either on read so System.Text.Json's
    // strict number/string handling doesn't fail descriptor deserialization.
    [JsonConverter(typeof(DurationWireConverter))]
    public string? EstimatedEffortPerOccurrence { get; set; }
    public List<OptionDescriptorDto> Options { get; set; } = [];
    public List<RecipeDescriptorDto> Preconditions { get; set; } = [];
    public List<RecipeDescriptorDto> RecipeList { get; set; } = [];
    public List<object> DataTables { get; set; } = [];
    public List<object> Maintainers { get; set; } = [];
    public List<object> Contributors { get; set; } = [];
    public List<object> Examples { get; set; } = [];

    public static RecipeDescriptorDto FromDescriptor(RecipeDescriptor d)
    {
        return new RecipeDescriptorDto
        {
            Name = d.Name,
            DisplayName = d.DisplayName,
            InstanceName = d.DisplayName,
            Description = d.Description,
            Tags = new HashSet<string>(d.Tags),
            EstimatedEffortPerOccurrence = d.EstimatedEffortPerOccurrence is { } ts
                ? System.Xml.XmlConvert.ToString(ts) // ISO-8601 duration (e.g. "PT5M")
                : null,
            Options = d.Options.Select(OptionDescriptorDto.FromDescriptor).ToList(),
            RecipeList = d.RecipeList.Select(FromDescriptor).ToList()
        };
    }
}

public class OptionDescriptorDto
{
    public string Name { get; set; } = "";
    public string Type { get; set; } = "";
    public string DisplayName { get; set; } = "";
    public string Description { get; set; } = "";
    public string? Example { get; set; }
    public List<string>? Valid { get; set; }
    public bool Required { get; set; }
    public object? Value { get; set; }

    public static OptionDescriptorDto FromDescriptor(OptionDescriptor d)
    {
        return new OptionDescriptorDto
        {
            Name = d.Name,
            Type = d.Type,
            DisplayName = d.DisplayName,
            Description = d.Description,
            Example = d.Example,
            Valid = d.Valid?.ToList(),
            Required = d.Required,
            Value = d.Value
        };
    }
}

public class InstallRecipesRequest
{
    public object? Recipes { get; set; }
}

public class InstallRecipesResponse
{
    public int RecipesInstalled { get; set; }
    public string? Version { get; set; }

    /// <summary>
    /// Where a NuGet bundle's publish output landed. Passing it back as the
    /// <see cref="InstallRecipesRequest.Recipes"/> path of a later server instance loads the
    /// bundle again without a registry. Null for a loose assembly.
    /// </summary>
    public string? PublishDir { get; set; }

    /// <summary>
    /// True when a NuGet install kept the publish output an earlier install built from the same
    /// package contents.
    /// </summary>
    public bool Unchanged { get; set; }
}

public class PrepareRecipeRequest
{
    public string Id { get; set; } = "";
    public Dictionary<string, object?>? Options { get; set; }

    // Older Java hosts reject unknown response fields, so CausesAnotherCycle is only sent when asked.
    public bool? AcceptsCausesAnotherCycle { get; set; }
}

public class PrepareRecipeResponse
{
    public string Id { get; set; } = "";
    public RecipeDescriptorDto Descriptor { get; set; } = null!;
    public string EditVisitor { get; set; } = "";
    public List<Precondition> EditPreconditions { get; set; } = [];
    public string? ScanVisitor { get; set; }
    public List<Precondition> ScanPreconditions { get; set; } = [];
    public DelegatesTo? DelegatesTo { get; set; }
    public List<PrepareRecipeResponse> RecipeList { get; set; } = [];
    public bool? CausesAnotherCycle { get; set; }

    /// <summary>
    /// The options of this node that this server rejected. A host resolves the offending value from
    /// this node's own <see cref="Descriptor"/>, so nothing here repeats it.
    /// </summary>
    public List<OptionValidation>? Validations { get; set; }
}

/// <summary>
/// <paramref name="Message"/> completes "&lt;option&gt; was '&lt;value&gt;' but it …", the form a
/// host renders, so it reads "is required" rather than as a sentence.
/// </summary>
public record OptionValidation(string Option, string Message);

public class DelegatesTo
{
    public string RecipeName { get; set; } = "";
    public Dictionary<string, object?> Options { get; set; } = new();
}

/// <summary>
/// Either a leaf (a single visitor identified by <see cref="VisitorName"/> +
/// optional <see cref="VisitorOptions"/>) or a composite of nested
/// preconditions joined by <see cref="Op"/> ("or" / "and" / "not"). When
/// <see cref="Op"/> is null the entry is a leaf and the visitor fields
/// carry the gate identity; when <see cref="Op"/> is set, <see cref="Operands"/>
/// carries the children and the visitor fields are ignored. Mirrors the
/// Java DTO <c>org.openrewrite.rpc.request.PrepareRecipeResponse.Precondition</c>.
/// </summary>
public class Precondition
{
    public string? VisitorName { get; set; }
    public Dictionary<string, object>? VisitorOptions { get; set; }
    public string? Op { get; set; }
    public List<Precondition>? Operands { get; set; }
}

public class GenerateRequest
{
    public string Id { get; set; } = "";
    [JsonPropertyName("p")]
    public string? P { get; set; }
}

public class GenerateResponse
{
    public List<string> Ids { get; set; } = [];
    public List<string> SourceFileTypes { get; set; } = [];
}

public class VisitRequest
{
    [JsonPropertyName("visitor")]
    public string VisitorName { get; set; } = "";
    public string? SourceFileType { get; set; }
    public string TreeId { get; set; } = "";
    [JsonPropertyName("p")]
    public string? PId { get; set; }
    [JsonPropertyName("cursor")]
    public List<string>? CursorIds { get; set; }

    /// <summary>
    /// Constructor/property values for a visitor the peer instantiates by class name
    /// (see Java's <c>PreparedRecipeCache.instantiateVisitor</c>).
    /// </summary>
    public Dictionary<string, object?>? VisitorOptions { get; set; }
}

public class VisitResponse
{
    public bool Modified { get; set; }
}

public class BatchVisitRequest
{
    public string SourceFileType { get; set; } = "";
    public string TreeId { get; set; } = "";
    [JsonPropertyName("p")]
    public string? PId { get; set; }
    [JsonPropertyName("cursor")]
    public List<string>? CursorIds { get; set; }
    public List<BatchVisitItem> Visitors { get; set; } = new();
}

public class BatchVisitItem
{
    public string Visitor { get; set; } = "";
    public Dictionary<string, object>? VisitorOptions { get; set; }
}

public class BatchVisitResult
{
    public bool Modified { get; set; }
    public bool Deleted { get; set; }
    public bool HasNewMessages { get; set; }
    public List<string> SearchResultIds { get; set; } = new();
}

public class BatchVisitResponse
{
    public List<BatchVisitResult> Results { get; set; } = new();
}

