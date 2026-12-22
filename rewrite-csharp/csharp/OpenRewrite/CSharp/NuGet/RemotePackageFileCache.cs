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
using System.Collections.Immutable;
using NuGet.Common;
using NuGet.Configuration;
using NuGet.Packaging;
using NuGet.Protocol;
using NuGet.Protocol.Core.Types;
using NuGet.RuntimeModel;
using NuGet.Versioning;
using Serilog;
using ILogger = NuGet.Common.ILogger;

namespace OpenRewrite.CSharp.NuGet;

/// <summary>
/// The global packages folder as a restore sees it, with packages that are not installed read from the feed instead of
/// downloaded: their zip directory, nuspec and <c>runtime.json</c> are fetched with HTTP range requests, and the file
/// list is what extraction would leave in the package's folder. NuGet's restore then selects assets, checks
/// compatibility and builds the lock file with its own code. A package the feed cannot serve this way is reported as not
/// installed, and NuGet downloads it as usual.
/// </summary>
internal sealed class RemotePackageFileCache : LocalPackageFileCache
{
    private readonly string _root;
    private readonly VersionFolderPathResolver _paths;
    private readonly Lazy<IReadOnlyList<(HttpSource Http, string BaseAddress)>> _feeds;
    private readonly ILogger _log;
    private readonly ConcurrentDictionary<string, Lazy<RemotePackage?>> _packages = new(StringComparer.OrdinalIgnoreCase);

    // A package version's contents do not change, so what was read from a feed serves every later restore of the process.
    // A package no feed could serve is not kept: a later restore, perhaps with other feeds, tries again.
    private static readonly ConcurrentDictionary<string, Lazy<RemotePackage?>> ReadPackages = new(StringComparer.OrdinalIgnoreCase);
    private int _read;
    private int _fallback;
    private long _requests;
    private long _bytes;

    internal RemotePackageFileCache(string globalPackagesFolder, IEnumerable<global::NuGet.Configuration.PackageSource> sources, ILogger log)
    {
        _root = Path.GetFullPath(globalPackagesFolder).TrimEnd(Path.DirectorySeparatorChar);
        _paths = new VersionFolderPathResolver(_root);
        _log = log;
        var httpSources = sources.Where(s => s.IsHttp && s.IsEnabled).ToList();
        _feeds = new Lazy<IReadOnlyList<(HttpSource, string)>>(() => Feeds(httpSources, log));
    }

    /// <summary>Packages read from the feed, packages left to NuGet to download, requests and bytes fetched.</summary>
    internal (int Read, int Fallback, long Requests, long Bytes) Statistics => (_read, _fallback, _requests, _bytes);

    public override bool Sha512Exists(string sha512Path) =>
        base.Sha512Exists(sha512Path) || Remote(Path.GetDirectoryName(sha512Path)) != null;

    public override Lazy<NuspecReader> GetOrAddNuspec(string manifestPath, string expandedPath) =>
        Known(expandedPath) is { } package
            ? new Lazy<NuspecReader>(() => new NuspecReader(new MemoryStream(package.Nuspec)))
            : base.GetOrAddNuspec(manifestPath, expandedPath);

    public override Lazy<IReadOnlyList<string>> GetOrAddFiles(string expandedPath) =>
        Known(expandedPath) is { } package
            ? new Lazy<IReadOnlyList<string>>(() => package.Files)
            : base.GetOrAddFiles(expandedPath);

    public override Lazy<string> GetOrAddSha512(string sha512Path) =>
        Known(Path.GetDirectoryName(sha512Path)) is not null
            ? new Lazy<string>(() => string.Empty)
            : base.GetOrAddSha512(sha512Path);

    public override Lazy<RuntimeGraph?> GetOrAddRuntimeGraph(string expandedPath) =>
        Known(expandedPath) is { } package
            ? new Lazy<RuntimeGraph?>(() => package.RuntimeJson == null ? null : JsonRuntimeFormat.ReadRuntimeGraph(new MemoryStream(package.RuntimeJson)))
            : base.GetOrAddRuntimeGraph(expandedPath);

    /// <summary>A package this cache read from the feed, for a path inside its would-be folder.</summary>
    private RemotePackage? Known(string? expandedPath) =>
        expandedPath != null && _packages.TryGetValue(Path.GetFullPath(expandedPath).TrimEnd(Path.DirectorySeparatorChar), out var lazy) &&
        lazy.IsValueCreated ? lazy.Value : null;

    /// <summary>The package whose folder in the global packages folder would be <paramref name="folder"/>, read from the feed.</summary>
    private RemotePackage? Remote(string? folder)
    {
        if (folder == null)
            return null;
        var full = Path.GetFullPath(folder).TrimEnd(Path.DirectorySeparatorChar);
        var versionName = Path.GetFileName(full);
        var idFolder = Path.GetDirectoryName(full);
        if (idFolder == null || !string.Equals(Path.GetDirectoryName(idFolder), _root, StringComparison.OrdinalIgnoreCase) ||
            !NuGetVersion.TryParse(versionName, out var version))
            return null;
        var id = Path.GetFileName(idFolder);
        return _packages.GetOrAdd(full, _ => Shared(id, version)).Value;
    }

    private Lazy<RemotePackage?> Shared(string id, NuGetVersion version)
    {
        var key = id + "/" + version.ToNormalizedString();
        var read = ReadPackages.GetOrAdd(key, _ => new Lazy<RemotePackage?>(() => FromFeeds(id, version)));
        if (read.Value == null)
            ReadPackages.TryRemove(new KeyValuePair<string, Lazy<RemotePackage?>>(key, read));
        return read;
    }

    /// <summary>
    /// Reads, in parallel, the packages in <paramref name="packages"/> that the global packages folder of
    /// <paramref name="settings"/> does not hold, so that the restores that follow find them read.
    /// </summary>
    internal static async Task PrefetchAsync(global::NuGet.Configuration.ISettings settings,
        IEnumerable<(string Id, NuGetVersion Version)> packages, CancellationToken ct)
    {
        if (Environment.GetEnvironmentVariable("REWRITE_NUGET_RANGE_READ") == "0")
            return;
        var root = SettingsUtility.GetGlobalPackagesFolder(settings);
        var cache = new RemotePackageFileCache(root, new global::NuGet.Configuration.PackageSourceProvider(settings).LoadPackageSources(), NuGetResolver.Logger);
        var missing = packages.Distinct()
            .Select(p => cache._paths.GetInstallPath(p.Id, p.Version))
            .Where(folder => !File.Exists(Path.Combine(folder, ".nupkg.metadata")))
            .ToList();
        await Parallel.ForEachAsync(missing, new ParallelOptions { MaxDegreeOfParallelism = 16, CancellationToken = ct },
            (folder, _) =>
            {
                cache.Remote(folder);
                return ValueTask.CompletedTask;
            });
        var (read, fallback, requests, bytes) = cache.Statistics;
        Log.Information("NuGetResolver: prefetched {Read} packages from feeds with {Requests} range requests ({Bytes} bytes), {Fallback} left to download",
            read, requests, bytes, fallback);
    }

    private RemotePackage? FromFeeds(string id, NuGetVersion version)
    {
        var file = $"{id}/{version.ToNormalizedString()}/{id}.{version.ToNormalizedString()}.nupkg".ToLowerInvariant();
        foreach (var (http, baseAddress) in _feeds.Value)
        {
            try
            {
                using var stream = HttpRangeStream.OpenAsync(http, new Uri(baseAddress.TrimEnd('/') + "/" + file), _log, CancellationToken.None)
                    .GetAwaiter().GetResult();
                if (stream == null)
                    continue;
                using var reader = new PackageArchiveReader(stream, leaveStreamOpen: true);
                var package = new RemotePackage(Nuspec(reader), FolderFiles(reader, id, version), Entry(reader, RuntimeGraph.RuntimeGraphFileName));
                Interlocked.Add(ref _requests, stream.Requests);
                Interlocked.Add(ref _bytes, stream.BytesFetched);
                Interlocked.Increment(ref _read);
                return package;
            }
            catch (Exception ex)
            {
                Log.Debug("NuGetResolver: could not read {Package} {Version} from {Feed}: {Error}", id, version, baseAddress, ex.Message);
            }
        }
        Interlocked.Increment(ref _fallback);
        return null;
    }

    /// <summary>
    /// The files extraction would leave in the package's folder, as <see cref="LocalPackageFileCache"/> lists them: the
    /// package files <c>PackageExtractor</c> copies, its lowercased nuspec, hash and metadata files, less the OPC files
    /// <c>LocalPackageFileCache</c> leaves out of a lock file library.
    /// </summary>
    private IReadOnlyList<string> FolderFiles(PackageArchiveReader reader, string id, NuGetVersion version)
    {
        var hashFile = _paths.GetHashFileName(id, version);
        var metadataFile = Path.GetFileName(_paths.GetNupkgMetadataPath(id, version));
        var files = reader.GetFiles().Where(f => Extracted(f, hashFile, metadataFile)).ToList();
        files.Add(_paths.GetManifestFileName(id, version));
        files.Add(hashFile);
        files.Add(metadataFile);
        return files.Where(AllowedLibraryFile).Distinct(StringComparer.Ordinal).ToImmutableArray();
    }

    /// <summary>Mirrors <c>PackageExtractor.ShouldInclude</c>.</summary>
    private static bool Extracted(string fullName, string hashFileName, string nupkgMetadataFileName)
    {
        var fileName = Path.GetFileName(fullName);
        if (fileName is ".rels" or "[Content_Types].xml" || Path.GetExtension(fullName) == ".psmdcp" ||
            string.Equals(fullName, hashFileName, StringComparison.OrdinalIgnoreCase))
            return false;
        if (PackageHelper.IsRoot(fullName) && (PackageHelper.IsNuspec(fullName) ||
                                               fullName.EndsWith(global::NuGet.Packaging.Core.PackagingCoreConstants.NupkgExtension, StringComparison.OrdinalIgnoreCase)))
            return false;
        return !string.Equals(fullName, nupkgMetadataFileName, StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>Mirrors <c>LocalPackageFileCache.IsAllowedLibraryFile</c>.</summary>
    private static bool AllowedLibraryFile(string path) =>
        path is not ("_rels/.rels" or "[Content_Types].xml") &&
        !path.EndsWith("/", StringComparison.Ordinal) && !path.EndsWith(".psmdcp", StringComparison.Ordinal);

    private static byte[] Nuspec(PackageArchiveReader reader)
    {
        using var nuspec = reader.GetNuspec();
        using var copy = new MemoryStream();
        nuspec.CopyTo(copy);
        return copy.ToArray();
    }

    private static byte[]? Entry(PackageArchiveReader reader, string path)
    {
        if (!reader.GetFiles().Contains(path, StringComparer.Ordinal))
            return null;
        using var entry = reader.GetStream(path);
        using var copy = new MemoryStream();
        entry.CopyTo(copy);
        return copy.ToArray();
    }

    private static IReadOnlyList<(HttpSource, string)> Feeds(IEnumerable<global::NuGet.Configuration.PackageSource> sources, ILogger log)
    {
        var feeds = new List<(HttpSource, string)>();
        foreach (var source in sources)
        {
            try
            {
                var repository = Repository.Factory.GetCoreV3(source);
                var index = repository.GetResourceAsync<ServiceIndexResourceV3>().GetAwaiter().GetResult();
                var baseAddress = index?.GetServiceEntryUri(ServiceTypes.PackageBaseAddress);
                var http = repository.GetResourceAsync<HttpSourceResource>().GetAwaiter().GetResult()?.HttpSource;
                if (baseAddress != null && http != null)
                    feeds.Add((http, baseAddress.AbsoluteUri));
            }
            catch (Exception ex)
            {
                Log.Debug("NuGetResolver: {Source} offers no package base address: {Error}", source.Source, ex.Message);
            }
        }
        return feeds;
    }

    private sealed record RemotePackage(byte[] Nuspec, IReadOnlyList<string> Files, byte[]? RuntimeJson);
}
