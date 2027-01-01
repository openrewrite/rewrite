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
using System.Collections.Concurrent;
using NuGet.Common;
using NuGet.Configuration;
using NuGet.DependencyResolver;
using NuGet.Frameworks;
using NuGet.LibraryModel;
using NuGet.Packaging;
using NuGet.Packaging.Core;
using NuGet.Protocol;
using NuGet.Protocol.Core.Types;
using NuGet.RuntimeModel;
using NuGet.Versioning;
using OpenRewrite.CSharp.NuGet;

namespace OpenRewrite.CSharp;

/// <summary>Who puts a root into the graph of a project and target framework.</summary>
internal enum WalkRootKind
{
    /// <summary>A direct reference of the project.</summary>
    Direct,
    /// <summary>A reference a referenced project brings in.</summary>
    Project,
    /// <summary>A package the SDK references implicitly, such as <c>NETStandard.Library</c>.</summary>
    Implicit,
    /// <summary>A package a recipe's rule covers, at the rule's version.</summary>
    Rule
}

internal sealed record WalkRoot(string Id, VersionRange Range, WalkRootKind Kind);

/// <summary>
/// The combined package graph of one project and target framework: every root walked on its own, joined under one
/// node so that none counts as a direct reference, then analyzed by NuGet to pick versions and find conflicts.
/// </summary>
internal sealed class FrameworkGraph
{
    private readonly List<(WalkRoot Root, GraphNode<RemoteResolveResult> Node)> _roots;

    internal FrameworkGraph(List<(WalkRoot, GraphNode<RemoteResolveResult>)> roots, Dictionary<string, NuGetVersion> selected,
        List<string> conflicts, List<string> unresolved)
    {
        _roots = roots;
        Selected = selected;
        Conflicts = conflicts;
        Unresolved = unresolved;
    }

    /// <summary>The version NuGet picks for every package in the graph.</summary>
    public IReadOnlyDictionary<string, NuGetVersion> Selected { get; }

    /// <summary>Packages that do not allow a version picked for one of their dependencies.</summary>
    public IReadOnlyList<string> Conflicts { get; }

    /// <summary>Packages or versions no feed has.</summary>
    public IReadOnlyList<string> Unresolved { get; }

    /// <summary>
    /// The highest version of <paramref name="id"/> that something other than the project's own reference or a rule
    /// asks for, through a path that keeps its compile and runtime assets.
    /// </summary>
    public NuGetVersion? RequiredByOthers(string id)
    {
        NuGetVersion? highest = null;
        foreach (var (root, node) in _roots)
        {
            if (root.Kind is WalkRootKind.Direct or WalkRootKind.Rule && string.Equals(root.Id, id, StringComparison.OrdinalIgnoreCase))
                continue;
            Visit(node, null, LibraryIncludeFlags.All);
        }
        return highest;

        void Visit(GraphNode<RemoteResolveResult> node, GraphNode<RemoteResolveResult>? parent, LibraryIncludeFlags flags)
        {
            if (parent != null)
            {
                var edge = parent.Item?.Data?.Dependencies?.FirstOrDefault(d =>
                    string.Equals(d.Name, node.Key.Name, StringComparison.OrdinalIgnoreCase));
                if (edge != null)
                    flags &= edge.IncludeType;
            }
            if (string.Equals(node.Key.Name, id, StringComparison.OrdinalIgnoreCase) &&
                (flags & (LibraryIncludeFlags.Compile | LibraryIncludeFlags.Runtime)) ==
                (LibraryIncludeFlags.Compile | LibraryIncludeFlags.Runtime) &&
                node.Key.VersionRange?.MinVersion is { } min && (highest == null || min > highest))
                highest = min;
            foreach (var inner in node.InnerNodes)
                Visit(inner, node, flags);
        }
    }
}

/// <summary>
/// Walks package graphs with NuGet's <see cref="RemoteDependencyWalker"/> without a restore. As in a restore, a package
/// version already in the global packages folder or a fallback folder is read from there; for the rest a provider of
/// our own reads versions and dependencies from the feeds' metadata, so no package is downloaded.
/// </summary>
internal sealed class PackageGraphWalk : IDisposable
{
    private readonly SourceCacheContext _cache = new() { IgnoreFailedSources = true };
    private readonly RemoteDependencyWalker _walker;
    private readonly List<SourceRepository> _repositories = [];
    private readonly ConcurrentBag<string> _failedSources = [];
    private readonly List<global::NuGet.Repositories.NuGetv3LocalRepository> _localFolders = [];

    internal PackageGraphWalk(ISettings settings)
    {
        var context = new RemoteWalkContext(_cache, PackageSourceMapping.GetPackageSourceMapping(settings), NuGetResolver.Logger);
        var local = new global::NuGet.Commands.RestoreCommandProvidersCache().GetOrCreate(
            SettingsUtility.GetGlobalPackagesFolder(settings),
            SettingsUtility.GetFallbackPackageFolders(settings).ToList(),
            [],
            _cache,
            NuGetResolver.Logger);
        foreach (var provider in local.LocalProviders)
            context.LocalLibraryProviders.Add(provider);
        _localFolders.Add(local.GlobalPackages);
        _localFolders.AddRange(local.FallbackPackageFolders);
        foreach (var source in SettingsUtility.GetEnabledSources(settings))
        {
            var repository = Repository.Factory.GetCoreV3(source);
            _repositories.Add(repository);
            context.RemoteLibraryProviders.Add(new MetadataProvider(repository, NuGetResolver.Logger, _failedSources, _cache));
        }
        _walker = new RemoteDependencyWalker(context);
    }

    /// <summary>Feeds that could not be read during the walk.</summary>
    internal IReadOnlyCollection<string> FailedSources => _failedSources.Distinct().ToList();

    /// <summary>Whether the global packages folder or a fallback folder holds <paramref name="id"/> at <paramref name="version"/>.</summary>
    internal bool IsInstalled(string id, NuGetVersion version) =>
        _localFolders.Any(folder => folder.Exists(id, version));

    /// <summary>Every version of <paramref name="id"/> the feeds list, used to look up a version range.</summary>
    internal async Task<IReadOnlyCollection<NuGetVersion>> ListVersionsAsync(string id, CancellationToken ct)
    {
        var versions = new HashSet<NuGetVersion>();
        foreach (var repository in _repositories)
        {
            try
            {
                var resource = await repository.GetResourceAsync<FindPackageByIdResource>(ct);
                if (resource != null)
                    versions.UnionWith(await resource.GetAllVersionsAsync(id, _cache, NuGetResolver.Logger, ct));
            }
            catch (Exception ex) when (ex is not OperationCanceledException)
            {
                _failedSources.Add(repository.PackageSource.Source);
            }
        }
        return versions;
    }

    internal async Task<FrameworkGraph> WalkAsync(NuGetFramework framework, IReadOnlyList<WalkRoot> roots, CancellationToken ct)
    {
        var top = Node("Plan", null);
        var walked = new List<(WalkRoot, GraphNode<RemoteResolveResult>)>();
        var index = 0;
        foreach (var root in roots)
        {
            var tree = await _walker.WalkAsync(new LibraryRange(root.Id, root.Range, LibraryDependencyTarget.Package),
                framework, null, RuntimeGraph.Empty, recursive: true);
            var holder = Node("Plan.Root" + index++, top);
            holder.InnerNodes.Add(tree);
            tree.OuterNode = holder;
            top.InnerNodes.Add(holder);
            walked.Add((root, tree));
        }

        var analysis = top.Analyze();
        var conflicts = analysis.VersionConflicts
            .Select(c => $"{c.Conflicting.OuterNode?.Item?.Key.Name} {c.Conflicting.OuterNode?.Item?.Key.Version} does not allow " +
                         $"{c.Conflicting.Key.Name} {c.Selected.Item?.Key.Version}: it needs {c.Conflicting.Key.VersionRange?.PrettyPrint()}")
            .Distinct().ToList();
        var selected = new Dictionary<string, NuGetVersion>(StringComparer.OrdinalIgnoreCase);
        var unresolved = new List<string>();
        top.ForEach(node =>
        {
            if (node.Item?.Key is not { } key || key.Type == LibraryType.Project)
                return;
            if (key.Type == LibraryType.Unresolved)
                unresolved.Add($"{node.Key.Name} {node.Key.VersionRange?.PrettyPrint()}");
            else if (node.Disposition == Disposition.Accepted && key.Type == LibraryType.Package)
                selected[key.Name] = key.Version;
        });
        return new FrameworkGraph(walked, selected, conflicts, unresolved.Distinct().ToList());
    }

    private static GraphNode<RemoteResolveResult> Node(string name, GraphNode<RemoteResolveResult>? outer) =>
        new(new LibraryRange(name, LibraryDependencyTarget.Project))
        {
            Item = new GraphItem<RemoteResolveResult>(new LibraryIdentity(name, new NuGetVersion(1, 0, 0), LibraryType.Project))
            {
                Data = new RemoteResolveResult { Match = null!, Dependencies = [] }
            },
            OuterNode = outer!
        };

    public void Dispose() => _cache.Dispose();

    /// <summary>
    /// Answers the walker's questions from a feed: the versions of a package from its dependency metadata, and the
    /// dependencies of a version as a restore reads them. The registration metadata ignores a framework's
    /// AssetTargetFallback: with it, SourceLink 10's .NET Framework dependency group reaches a netstandard2.0 project, as
    /// it does in a restore.
    /// </summary>
    private sealed class MetadataProvider(SourceRepository repository, ILogger log, ConcurrentBag<string> failures, SourceCacheContext walkCache)
        : IRemoteDependencyProvider
    {
        private readonly global::NuGet.Commands.SourceRepositoryDependencyProvider _nuspecs = new(repository, log, walkCache,
            ignoreFailedSources: false, ignoreWarning: true);
        private readonly ConcurrentDictionary<string, Task<List<SourcePackageDependencyInfo>>> _packages = new(StringComparer.OrdinalIgnoreCase);

        private Task<List<SourcePackageDependencyInfo>> Packages(string id, NuGetFramework framework, SourceCacheContext cache, CancellationToken ct) =>
            _packages.GetOrAdd(id + "|" + framework, async _ =>
            {
                try
                {
                    var resource = await repository.GetResourceAsync<DependencyInfoResource>(ct);
                    return resource == null ? [] : (await resource.ResolvePackages(id, framework, cache, log, ct)).ToList();
                }
                catch (Exception ex) when (ex is not OperationCanceledException)
                {
                    log.LogDebug($"PackageGraphWalk: {repository.PackageSource.Source} could not list {id}: {ex.Message}");
                    failures.Add(repository.PackageSource.Source);
                    return [];
                }
            });

        public bool IsHttp => repository.PackageSource.IsHttp;
        public global::NuGet.Configuration.PackageSource Source => repository.PackageSource;
        public SourceRepository SourceRepository => repository;

        public async Task<LibraryIdentity?> FindLibraryAsync(LibraryRange range, NuGetFramework framework, SourceCacheContext cache,
            ILogger logger, CancellationToken ct)
        {
            var version = (await Packages(range.Name, framework, cache, ct)).Select(p => p.Version)
                .FindBestMatch(range.VersionRange ?? VersionRange.All, v => v);
            return version == null ? null : new LibraryIdentity(range.Name, version, LibraryType.Package);
        }

        public async Task<LibraryDependencyInfo> GetDependenciesAsync(LibraryIdentity identity, NuGetFramework framework,
            SourceCacheContext cache, ILogger logger, CancellationToken ct)
        {
            try
            {
                return await _nuspecs.GetDependenciesAsync(identity, framework, cache, logger, ct);
            }
            catch (Exception ex) when (ex is not OperationCanceledException)
            {
                log.LogDebug($"PackageGraphWalk: {repository.PackageSource.Source} could not read the dependencies of {identity}: {ex.Message}");
                failures.Add(repository.PackageSource.Source);
                return LibraryDependencyInfo.Create(identity, framework, []);
            }
        }

        public Task<IPackageDownloader> GetPackageDownloaderAsync(PackageIdentity identity, SourceCacheContext cache, ILogger logger,
            CancellationToken ct) => throw new NotSupportedException("The plan's graph walk does not download packages.");

        public async Task<IEnumerable<NuGetVersion>?> GetAllVersionsAsync(string id, SourceCacheContext cache, ILogger logger,
            CancellationToken ct) => (await Packages(id, NuGetFramework.AnyFramework, cache, ct)).Select(p => p.Version);
    }
}
