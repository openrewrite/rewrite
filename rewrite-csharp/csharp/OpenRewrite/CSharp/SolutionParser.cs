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
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text.RegularExpressions;
using System.Xml.Linq;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Microsoft.CodeAnalysis.CSharp.Syntax;
using Microsoft.CodeAnalysis.MSBuild;
using NuGet.Frameworks;
using NuGet.ProjectModel;
using OpenRewrite.Core;
using OpenRewrite.CSharp.Format;
using OpenRewrite.CSharp.NuGet;
using Serilog;

namespace OpenRewrite.CSharp;

/// <summary>
/// Serializes in-process NuGet restores so that only one runs at a time (multiple tests may
/// load solutions concurrently) and caches which paths have already been restored.
/// All package operations run through <see cref="NuGetResolver"/> — no <c>dotnet restore</c>
/// or <c>nuget.exe</c> child processes.
/// </summary>
internal static class SolutionRestore
{
    private static readonly SemaphoreSlim Gate = new(1, 1);
    private static readonly Dictionary<string, IReadOnlyDictionary<string, LockFile>> Restored =
        new(StringComparer.OrdinalIgnoreCase);

    private static long _totalRestoreMs;

    internal static long TotalRestoreMs => Interlocked.Read(ref _totalRestoreMs);

    /// <summary>
    /// .NET Framework build assets that are not present on non-Windows machines. They are
    /// restored as NuGet packages and handed to MSBuildWorkspace as MSBuild properties so
    /// legacy projects can be evaluated: <c>VSToolsPath</c> resolves the web-application
    /// targets import and <c>TargetFrameworkRootPath</c> /
    /// <c>TargetFrameworkFallbackSearchPaths</c> resolve the reference assemblies.
    /// </summary>
    private const string WebTargetsPackage = "MSBuild.Microsoft.VisualStudio.Web_WebApplication.Targets";
    private const string WebTargetsVersion = "12.0.2";
    private const string ReferenceAssembliesVersion = "1.0.3";

    /// <summary>
    /// Directories to search for pre-provisioned .NET Framework reference assemblies before
    /// restoring them from NuGet, separated by <c>;</c>. Each entry is a
    /// <c>TargetFrameworkRootPath</c>, i.e. a directory containing
    /// <c>.NETFramework/&lt;version&gt;</c> subdirectories. Set this on machines with no access
    /// to the reference-assembly packages.
    /// </summary>
    public const string ReferenceAssembliesEnvironmentVariable = "REWRITE_DOTNET_REFERENCE_ASSEMBLIES";

    /// <summary>
    /// The .NET Framework versions that ship as <c>Microsoft.NETFramework.ReferenceAssemblies.*</c>
    /// packages, keyed by MSBuild <c>TargetFrameworkVersion</c>.
    /// </summary>
    private static readonly IReadOnlyDictionary<string, string> ReferenceAssemblyPackages =
        new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
        {
            ["v2.0"] = "net20", ["v3.5"] = "net35", ["v4.0"] = "net40", ["v4.0.3"] = "net403",
            ["v4.5"] = "net45", ["v4.5.1"] = "net451", ["v4.5.2"] = "net452", ["v4.6"] = "net46",
            ["v4.6.1"] = "net461", ["v4.6.2"] = "net462", ["v4.7"] = "net47", ["v4.7.1"] = "net471",
            ["v4.7.2"] = "net472", ["v4.8"] = "net48", ["v4.8.1"] = "net481",
        };

    private static string? _vsToolsPath;
    private static bool _vsToolsPathResolved;

    private static readonly Dictionary<string, string?> ReferenceAssemblyRoots =
        new(StringComparer.OrdinalIgnoreCase);

    /// <summary>
    /// MSBuild property values pointing at .NET Framework build assets.
    /// <see cref="VSToolsPath"/> is null when the web-application targets could not be restored,
    /// and <see cref="MissingVersions"/> lists the target framework versions whose reference
    /// assemblies are unavailable — those projects evaluate without type attestation.
    /// </summary>
    internal record NetFrameworkBuildAssets(
        string? VSToolsPath,
        IReadOnlyList<string> ReferenceAssemblyRoots,
        IReadOnlyList<string> MissingVersions);

    /// <summary>
    /// Restores a solution/project in-process: PackageReference projects via restore-graph
    /// generation + RestoreRunner (committing assets/props/targets so MSBuildWorkspace can
    /// compile), legacy packages.config projects via the solution-local packages folder plus a
    /// synthesized attestation graph. Returns the in-memory LockFile per project path.
    /// </summary>
    public static async Task<IReadOnlyDictionary<string, LockFile>> RunAsync(
        string path,
        bool hasPackagesConfig,
        IDictionary<string, string> msbuildProperties,
        CancellationToken ct)
    {
        var key = Path.GetFullPath(path);

        lock (Restored)
        {
            if (Restored.TryGetValue(key, out var cached))
            {
                Log.Debug("restore: skipped (already restored) {Path}", path);
                return cached;
            }
        }

        await Gate.WaitAsync(ct);
        try
        {
            lock (Restored)
            {
                if (Restored.TryGetValue(key, out var cached))
                    return cached;
            }

            var lockFiles = new Dictionary<string, LockFile>(StringComparer.OrdinalIgnoreCase);
            var rootDir = Path.GetDirectoryName(key) ?? ".";

            using var sourceFailures = NuGetSourceFailures.Begin(
                Path.GetFileName(path), NuGetResolver.EnabledSourceUrls(rootDir));

            var totalStopwatch = Stopwatch.StartNew();
            var graphMsBefore = NuGetResolver.GraphGenerationMs;
            var restoreMsBefore = NuGetResolver.RestoreExecutionMs;
            var packagesConfigStopwatch = new Stopwatch();

            if (hasPackagesConfig)
            {
                packagesConfigStopwatch.Start();
                // Materialize the solution-local packages/ folder for legacy HintPaths.
                var packagesConfigs = SolutionParser.PackagesConfigsOf(key);
                Log.Debug(">> packages.config restore ({Count} configs)", packagesConfigs.Count);
                await NuGetResolver.InstallPackagesConfigPackagesAsync(rootDir, packagesConfigs, ct);
                Log.Debug("<< packages.config restore");

                // Synthesized attestation graph per legacy project.
                foreach (var packagesConfig in packagesConfigs)
                {
                    var projectDir = Path.GetDirectoryName(packagesConfig)!;
                    // A project that restores its PackageReferences gets its lock file from the
                    // in-process restore below. NuGet leaves its packages.config unread.
                    foreach (var projectFile in Directory.EnumerateFiles(projectDir, "*.*proj")
                                 .Where(SolutionParser.RestoresFromPackagesConfig))
                    {
                        var lockFile = await NuGetResolver.RestorePackagesConfigGraphAsync(
                            projectFile, packagesConfig, NuGetResolver.ReadLegacyFramework(projectFile), ct);
                        if (lockFile != null)
                            lockFiles[Path.GetFullPath(projectFile)] = lockFile;
                    }
                }
                packagesConfigStopwatch.Stop();
            }

            // In-process restore of PackageReference projects (replaces `dotnet restore`).
            var sw = Stopwatch.StartNew();
            Log.Debug(">> in-process restore ({FileName})", Path.GetFileName(path));
            var dgSpec = NuGetResolver.CreateDependencyGraphSpec(key,
                msbuildProperties.Count > 0 ? msbuildProperties : null);
            if (dgSpec != null)
            {
                foreach (var (projectPath, lockFile) in await NuGetResolver.RestoreAsync(dgSpec, commit: true, ct))
                    lockFiles.TryAdd(projectPath, lockFile);
            }
            else if (!hasPackagesConfig)
            {
                // Degrade rather than abort: MSBuildWorkspace may still evaluate the
                // solution (packages already cached, or projects without dependencies),
                // and markers fall back to SDK-only attestation.
                Log.Warning("In-process restore could not produce a dependency graph for {Path}; " +
                            "continuing with degraded dependency attestation", path);
            }
            Log.Debug("<< in-process restore ({FileName}) ({Elapsed})", Path.GetFileName(path), sw.Elapsed);

            totalStopwatch.Stop();
            Interlocked.Add(ref _totalRestoreMs, (long)totalStopwatch.Elapsed.TotalMilliseconds);

            Log.Information(
                "restore {FileName}: {Total} ms total — packages.config {PackagesConfig} ms, " +
                "graph generation {Graph} ms, resolve/download {Resolve} ms",
                Path.GetFileName(path),
                (long)totalStopwatch.Elapsed.TotalMilliseconds,
                (long)packagesConfigStopwatch.Elapsed.TotalMilliseconds,
                NuGetResolver.GraphGenerationMs - graphMsBefore,
                NuGetResolver.RestoreExecutionMs - restoreMsBefore);

            var result = (IReadOnlyDictionary<string, LockFile>)lockFiles;
            lock (Restored)
            {
                Restored[key] = result;
            }

            return result;
        }
        finally
        {
            Gate.Release();
        }
    }

    /// <summary>
    /// Provisions the reference assemblies for the given .NET Framework target versions plus the
    /// web-application targets, so MSBuildWorkspace can evaluate legacy projects on machines
    /// without a .NET Framework targeting pack. Each version is looked for in
    /// <see cref="ReferenceAssembliesEnvironmentVariable"/>, then in the NuGet global package
    /// cache, and is only downloaded when neither has it. Roots already present on the machine
    /// are returned as well, after the requested ones: they cost nothing and cover a version the
    /// project scan cannot see, and MSBuild ignores a search path lacking the version a project
    /// asks for. Results are cached for the process lifetime.
    /// </summary>
    public static async Task<NetFrameworkBuildAssets> RestoreNetFrameworkBuildAssetsAsync(
        IEnumerable<string> frameworkVersions, CancellationToken ct)
    {
        await Gate.WaitAsync(ct);
        try
        {
            var cacheDir = Path.Combine(Path.GetTempPath(), "openrewrite-netfx-build-assets");
            using var sourceFailures = NuGetSourceFailures.Begin(
                "the .NET Framework build assets", NuGetResolver.EnabledSourceUrls(cacheDir));

            if (!_vsToolsPathResolved)
            {
                var vsToolsPath = Path.Combine(cacheDir, WebTargetsPackage, "tools", "VSToolsPath");
                // macOS deletes a temporary file that goes three days unread, and leaves its folder.
                var webTargets = Path.Combine(vsToolsPath, "WebApplications", "Microsoft.WebApplication.targets");
                if (!File.Exists(webTargets))
                    await NuGetResolver.InstallPackageAsync(
                        WebTargetsPackage, WebTargetsVersion, cacheDir, excludeVersion: true, ct);
                _vsToolsPath = File.Exists(webTargets) ? vsToolsPath : null;
                _vsToolsPathResolved = true;
            }

            var roots = new List<string>();
            var missing = new List<string>();
            foreach (var version in frameworkVersions)
            {
                if (!ReferenceAssemblyRoots.TryGetValue(version, out var root))
                {
                    root = await ResolveReferenceAssemblyRootAsync(version, cacheDir, ct);
                    ReferenceAssemblyRoots[version] = root;
                }

                if (root == null)
                    missing.Add(version);
                else if (!roots.Contains(root, StringComparer.OrdinalIgnoreCase))
                    roots.Add(root);
            }

            foreach (var root in AvailableReferenceAssemblyRoots())
                if (!roots.Contains(root, StringComparer.OrdinalIgnoreCase))
                    roots.Add(root);

            Log.Debug("netfx build assets — VSToolsPath={VSToolsPath}, reference assembly roots=[{Roots}], missing=[{Missing}]",
                _vsToolsPath ?? "(missing)", string.Join(";", roots), string.Join(";", missing));
            return new NetFrameworkBuildAssets(_vsToolsPath, roots, missing);
        }
        finally
        {
            Gate.Release();
        }
    }

    /// <summary>
    /// Locates a <c>TargetFrameworkRootPath</c> holding the reference assemblies for a single
    /// <c>TargetFrameworkVersion</c>, restoring the matching NuGet package when necessary.
    /// </summary>
    private static async Task<string?> ResolveReferenceAssemblyRootAsync(
        string version, string cacheDir, CancellationToken ct)
    {
        foreach (var configured in PreProvisionedReferenceAssemblyRoots())
        {
            if (Directory.Exists(Path.Combine(configured, ".NETFramework", version)))
                return configured;
        }

        if (!ReferenceAssemblyPackages.TryGetValue(version, out var moniker))
        {
            Log.Debug("netfx build assets: no reference assembly package exists for {Version}", version);
            return null;
        }

        var packageId = "Microsoft.NETFramework.ReferenceAssemblies." + moniker;
        foreach (var cacheRoot in SolutionParser.NuGetCacheRoots)
        {
            var packageDir = Path.Combine(cacheRoot, packageId.ToLowerInvariant());
            if (!Directory.Exists(packageDir))
                continue;
            foreach (var installed in Directory.EnumerateDirectories(packageDir))
            {
                var cached = Path.Combine(installed, "build");
                if (Directory.Exists(Path.Combine(cached, ".NETFramework", version)))
                    return cached;
            }
        }

        var buildDir = Path.Combine(cacheDir, packageId, "build");
        if (!Directory.Exists(buildDir))
            await NuGetResolver.InstallPackageAsync(
                packageId, ReferenceAssembliesVersion, cacheDir, excludeVersion: true, ct);

        return Directory.Exists(Path.Combine(buildDir, ".NETFramework", version)) ? buildDir : null;
    }

    private static IEnumerable<string> PreProvisionedReferenceAssemblyRoots()
    {
        var configured = Environment.GetEnvironmentVariable(ReferenceAssembliesEnvironmentVariable);
        if (string.IsNullOrWhiteSpace(configured))
            yield break;

        foreach (var entry in configured.Split(';', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
            yield return entry;
    }

    /// <summary>
    /// Every reference assembly root already present on the machine: the pre-provisioned
    /// directories and each <c>Microsoft.NETFramework.ReferenceAssemblies.*</c> package in the
    /// NuGet global cache. Nothing is downloaded.
    /// </summary>
    private static IEnumerable<string> AvailableReferenceAssemblyRoots()
    {
        foreach (var configured in PreProvisionedReferenceAssemblyRoots())
            if (Directory.Exists(Path.Combine(configured, ".NETFramework")))
                yield return configured;

        foreach (var cacheRoot in SolutionParser.NuGetCacheRoots)
        {
            if (!Directory.Exists(cacheRoot))
                continue;
            foreach (var packageDir in Directory.EnumerateDirectories(
                         cacheRoot, "microsoft.netframework.referenceassemblies.*"))
            foreach (var installed in Directory.EnumerateDirectories(packageDir))
            {
                var root = Path.Combine(installed, "build");
                if (Directory.Exists(Path.Combine(root, ".NETFramework")))
                    yield return root;
            }
        }
    }
}

/// <summary>
/// Loads .sln or .csproj files via MSBuildWorkspace and parses all user source files
/// in each project with correct references and configuration-derived preprocessor symbols.
/// Generated files (source generator output in obj/) are excluded from the LST —
/// they are only relevant for semantic analysis via the compilation.
/// </summary>
public class SolutionParser
{
    private readonly CSharpParser _parser = new();

    private IReadOnlyDictionary<string, LockFile> _restoredLockFiles =
        new Dictionary<string, LockFile>(StringComparer.OrdinalIgnoreCase);

    private readonly Dictionary<string, string> _unevaluatedProjects = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>
    /// In-memory NuGet lock files (keyed by absolute project path) from the most recent
    /// <see cref="LoadAsync"/>. Used for MSBuildProject marker attestation without reading
    /// <c>project.assets.json</c> from disk.
    /// </summary>
    public IReadOnlyDictionary<string, LockFile> RestoredLockFiles => _restoredLockFiles;

    /// <summary>
    /// C# projects the most recent <see cref="LoadAsync"/> could not evaluate, keyed by absolute
    /// project path with the MSBuild failure message as the value. Such a project either never
    /// reached <c>Solution.Projects</c> or reached it stripped of its documents, so its sources
    /// would silently vanish from the LST. Callers recover them with
    /// <see cref="ParseProjectWithoutMSBuild"/>.
    /// </summary>
    public IReadOnlyDictionary<string, string> UnevaluatedProjects => _unevaluatedProjects;

    private readonly HashSet<string> _projectsNotParsed = new(StringComparer.OrdinalIgnoreCase);

    private readonly HashSet<ProjectId> _unsupportedVariants = new();

    /// <summary>
    /// Absolute paths of the C# projects the most recent <see cref="LoadAsync"/> could not
    /// attribute because the installed .NET SDK can build none of their target frameworks: each
    /// needs a .NET workload that is not installed or a newer SDK. Their sources must not be
    /// parsed; the reason has already been logged as an error.
    /// </summary>
    public IReadOnlyCollection<string> ProjectsNotParsed => _projectsNotParsed;

    /// <summary>
    /// Load a solution or project via MSBuildWorkspace.
    /// Detects .sln/.slnx vs .csproj by extension and calls the appropriate method.
    /// Runs the in-process NuGet restore first so packages are resolved and the standard
    /// restore outputs exist for compilation.
    /// </summary>
    public async Task<Solution> LoadAsync(string path, CancellationToken ct = default)
    {
        Log.Debug("LoadAsync: starting for {Path}", path);

        // Legacy non-SDK projects use packages.config: they need the solution-local packages/
        // folder materialized and get their attestation graph from a synthesized PackageSpec.
        // A solution can mix SDK-style and non-SDK projects, so both paths may run.
        var hasPackagesConfig = HasPackagesConfig(path);

        // MSBuild properties handed to MSBuildWorkspace (and restore-graph evaluation). They
        // point MSBuild at the .NET Framework reference assemblies and web-application targets
        // that are not present on non-Windows machines. A .NET Framework project without its
        // own reference assemblies resolves nothing, not even mscorlib, and parses without
        // type attestation.
        var msbuildProperties = new Dictionary<string, string>();
        var frameworkVersions = DetectNetFrameworkVersions(path);
        IReadOnlyList<string> referenceAssemblyRoots = [];

        if (hasPackagesConfig || frameworkVersions.Count > 0)
        {
            var buildAssets = await SolutionRestore.RestoreNetFrameworkBuildAssetsAsync(frameworkVersions, ct);
            referenceAssemblyRoots = buildAssets.ReferenceAssemblyRoots;
            if (buildAssets.VSToolsPath != null)
                msbuildProperties["VSToolsPath"] = buildAssets.VSToolsPath;
            if (buildAssets.ReferenceAssemblyRoots.Count > 0)
            {
                msbuildProperties["TargetFrameworkRootPath"] = buildAssets.ReferenceAssemblyRoots[0];
                msbuildProperties["TargetFrameworkFallbackSearchPaths"] =
                    string.Join(";", buildAssets.ReferenceAssemblyRoots);
            }
            if (buildAssets.MissingVersions.Count > 0)
                Log.Warning(
                    "Reference assemblies for .NETFramework {Versions} are unavailable, so those projects " +
                    "are parsed without type attestation. Make the " +
                    "Microsoft.NETFramework.ReferenceAssemblies.* packages restorable, or point {EnvVar} " +
                    "at a directory containing .NETFramework/<version> reference assemblies.",
                    string.Join(", ", buildAssets.MissingVersions),
                    SolutionRestore.ReferenceAssembliesEnvironmentVariable);
        }

        // Windows-targeted projects (net*-windows with WPF/WinForms or a Windows SDK version)
        // otherwise fail evaluation with NETSDK1100 on Linux/macOS, and one failing project
        // reference takes the reference metadata of everything that depends on it with it.
        NuGetResolver.ApplyWindowsTargetingDefault(msbuildProperties);
        NuGetResolver.ApplyAndroidDesignTimeDefault(msbuildProperties);
        NuGetResolver.ApplyOutOfSupportWorkloadsDefault(msbuildProperties);

        _restoredLockFiles = await SolutionRestore.RunAsync(path, hasPackagesConfig, msbuildProperties, ct);

        var sw = Stopwatch.StartNew();
        Log.Debug("MSBuildWorkspace: creating workspace");
        var workspace = msbuildProperties.Count > 0
            ? MSBuildWorkspace.Create(msbuildProperties)
            : MSBuildWorkspace.Create();
        var progress = new Progress<ProjectLoadProgress>(p =>
        {
            Log.Debug("MSBuild progress: {Operation} {FilePath}", p.Operation, Path.GetFileName(p.FilePath));
        });

        _unevaluatedProjects.Clear();
        _projectsNotParsed.Clear();
        _unsupportedVariants.Clear();

        // The C# projects the entry path declares, so a project MSBuild drops entirely (or
        // strips of its documents) can still be recognized and recovered from disk.
        var declaredProjects = NuGetResolver.EnumerateProjects(path)
            .Where(p => p.EndsWith(".csproj", StringComparison.OrdinalIgnoreCase))
            .Select(Path.GetFullPath)
            .ToList();

        Solution solution;
        Log.Debug(">> MSBuildWorkspace.Open ({FileName})", Path.GetFileName(path));
        try
        {
            using (await MSBuildEnvironment.EnterOperatingEnvironmentAsync(ct))
            {
                if (path.EndsWith(".sln", StringComparison.OrdinalIgnoreCase) ||
                    path.EndsWith(".slnx", StringComparison.OrdinalIgnoreCase))
                    solution = await workspace.OpenSolutionAsync(path, progress, cancellationToken: ct);
                else
                    solution = (await workspace.OpenProjectAsync(path, progress, cancellationToken: ct)).Solution;
            }
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            // Opening failed outright — degrade to an empty solution and let every declared
            // project fall back to syntax-only parsing rather than dropping the whole tree.
            Log.Warning("MSBuildWorkspace could not open {Path} ({ExType}: {ExMessage}); " +
                        "its {ProjectCount} project(s) will be parsed without type attestation",
                path, ex.GetType().Name, ex.Message, declaredProjects.Count);
            foreach (var declared in declaredProjects)
                _unevaluatedProjects[declared] = ex.Message;
            return RemoveMissingFiles(WithClassicProjects(workspace.CurrentSolution, path, declaredProjects,
                referenceAssemblyRoots, msbuildProperties));
        }
        Log.Debug("<< MSBuildWorkspace.Open ({FileName}) ({Elapsed})", Path.GetFileName(path), sw.Elapsed);

        // Report any workspace diagnostics
        var diags = workspace.Diagnostics;
        if (diags.Count > 0)
        {
            var grouped = new Dictionary<string, (int Count, WorkspaceDiagnosticKind Kind, string Message)>(
                StringComparer.Ordinal);
            foreach (var d in diags)
            {
                var key = NuGetSourceFailures.Collapse(d.Message ?? string.Empty, null, null, null);
                grouped[key] = grouped.TryGetValue(key, out var seen)
                    ? (seen.Count + 1, seen.Kind, seen.Message)
                    : (1, d.Kind, d.Message ?? string.Empty);
            }
            Log.Debug("MSBuildWorkspace: {DiagCount} diagnostics ({DistinctCount} distinct)",
                diags.Count, grouped.Count);
            foreach (var g in grouped.Values.OrderByDescending(g => g.Count).Take(10))
                Log.Debug("  MSBuild diagnostic {Kind} x{Count}: {Message}", g.Kind, g.Count, g.Message);
            if (grouped.Count > 10)
                Log.Debug("  ... and {Remaining} more distinct diagnostics", grouped.Count - 10);
        }

        solution = RemoveOuterBuilds(solution);
        RecordUnevaluatedProjects(declaredProjects, solution, diags);
        solution = WithClassicProjects(solution, path, declaredProjects, referenceAssemblyRoots, msbuildProperties);
        solution = WithFilesFoundIgnoringCase(solution);
        solution = RemoveMissingFiles(solution);

        var projects = solution.Projects.ToList();
        var docCount = projects.Sum(p => p.Documents.Count());
        Log.Debug("LoadAsync: loaded {ProjectCount} projects, {DocCount} documents", projects.Count, docCount);

        ReportUnsupportedTargetFrameworks(path, projects, msbuildProperties);
        var unreferenced = projects
            .Where(p => !HasReferences(p) && !_unsupportedVariants.Contains(p.Id))
            .ToList();
        if (unreferenced.Count > 0)
            Log.Warning("{UnreferencedCount} of {ProjectCount} projects in {FileName} resolved no reference " +
                        "metadata; their source parses without type attestation: {Projects}. Cause(s): {Reasons}",
                unreferenced.Count, projects.Count, Path.GetFileName(path),
                Summarize(unreferenced.Select(p => p.Name)),
                Summarize(diags.Where(d => d.Kind == WorkspaceDiagnosticKind.Failure)
                    .Select(FailureReason).Distinct(), limit: 3));

        return solution;
    }

    private void ReportUnsupportedTargetFrameworks(
        string path,
        IReadOnlyList<Project> projects,
        IDictionary<string, string> msbuildProperties)
    {
        var baseDir = Path.GetDirectoryName(Path.GetFullPath(path))!;
        foreach (var variants in projects.Where(p => p.FilePath != null)
                     .GroupBy(p => Path.GetFullPath(p.FilePath!), StringComparer.OrdinalIgnoreCase))
        {
            var unresolved = NuGetResolver.UnresolvedPlatformTargetFrameworks(variants.Key);
            var missingWorkloads = new List<NuGetResolver.MissingWorkloads>();
            var needingNewerSdk = new List<NuGetResolver.UnsupportedTargetFramework>();
            foreach (var variant in variants)
            {
                var targetFramework = TargetFrameworkOf(variant) ??
                                      (variants.Count() == 1 && unresolved.Count == 1 ? unresolved.Single() : null);
                if (!variant.MetadataReferences.Any() &&
                    NuGetResolver.FindTargetFrameworkNeedingNewerSdk(variants.Key, targetFramework, msbuildProperties)
                        is { } unsupported)
                {
                    _unsupportedVariants.Add(variant.Id);
                    needingNewerSdk.Add(unsupported);
                }
                else if (targetFramework != null && unresolved.Contains(targetFramework) &&
                         NuGetResolver.FindMissingWorkloads(variants.Key, targetFramework, msbuildProperties) is { } workloads)
                {
                    _unsupportedVariants.Add(variant.Id);
                    missingWorkloads.Add(workloads);
                }
            }
            if (missingWorkloads.Count == 0 && needingNewerSdk.Count == 0)
                continue;

            var causes = new List<string>();
            var remedies = new List<string>();
            if (missingWorkloads.Count > 0)
            {
                causes.Add($"{string.Join(", ", missingWorkloads.Select(m => m.TargetFramework).Distinct())}, " +
                           "which need .NET workloads that are not installed");
                var workloads = missingWorkloads.SelectMany(m => m.Workloads)
                    .Distinct(StringComparer.OrdinalIgnoreCase).ToList();
                var unavailablePacks = missingWorkloads.Where(m => m.Workloads.Count == 0)
                    .SelectMany(m => m.Packs).Distinct(StringComparer.OrdinalIgnoreCase).ToList();
                if (workloads.Count > 0)
                    remedies.Add($"Install them with `dotnet workload install {string.Join(" ", workloads)}` " +
                                 "(https://learn.microsoft.com/dotnet/core/tools/dotnet-workload-install).");
                if (unavailablePacks.Count > 0)
                    remedies.Add($"No workload for this operating system and .NET SDK provides {string.Join(", ", unavailablePacks)}; " +
                                 "iOS, Mac Catalyst and tvOS workloads install only on macOS and Windows, and a target " +
                                 "framework the SDK no longer supports needs an older SDK.");
            }
            if (needingNewerSdk.Count > 0)
            {
                causes.Add($"{string.Join(", ", needingNewerSdk.Select(u => u.TargetFramework).Distinct())}, " +
                           $"which need a newer .NET SDK than the installed {needingNewerSdk[0].SdkVersion}");
                remedies.Add("Install a .NET SDK that supports them (https://dotnet.microsoft.com/download).");
            }

            var project = Path.GetRelativePath(baseDir, variants.Key);
            var parsedAs = variants.FirstOrDefault(p =>
                p.MetadataReferences.Any() && !_unsupportedVariants.Contains(p.Id));
            if (parsedAs == null)
            {
                _projectsNotParsed.Add(variants.Key);
                Log.Error("{Project:l} is not parsed: it targets {Causes:l}. {Remedy:l}",
                    project, string.Join("; and ", causes), string.Join(" ", remedies));
            }
            else
            {
                Log.Error("{Project:l} is parsed for {ParsedAs:l} only: it also targets {Causes:l}, so code compiled " +
                          "only for those is not parsed. {Remedy:l}",
                    project, TargetFrameworkOf(parsedAs) ?? parsedAs.Name, string.Join("; and ", causes),
                    string.Join(" ", remedies));
            }
        }
    }

    private static string? TargetFrameworkOf(Project project)
    {
        var open = project.Name.LastIndexOf('(');
        return open > 0 && project.Name.EndsWith(')') ? project.Name[(open + 1)..^1] : null;
    }

    private static string Summarize(IEnumerable<string> items, int limit = 5)
    {
        var list = items.ToList();
        if (list.Count == 0)
            return "(none reported)";
        return list.Count <= limit
            ? string.Join("; ", list)
            : string.Join("; ", list.Take(limit)) + $"; and {list.Count - limit} more";
    }

    private static string FailureReason(WorkspaceDiagnostic diagnostic)
    {
        const string marker = "with message: ";
        var index = diagnostic.Message.IndexOf(marker, StringComparison.Ordinal);
        return (index < 0 ? diagnostic.Message : diagnostic.Message[(index + marker.Length)..]).Trim();
    }

    /// <summary>
    /// MSBuildWorkspace loads a multi-targeted project once per entry of its <c>TargetFrameworks</c>,
    /// empty entries included, so <c>;net10.0</c> also loads MSBuild's outer build. That variant has no
    /// <c>Compile</c> target and so no documents, yet it carries a reference, which is what
    /// <see cref="ParseProject"/> picks a variant by. It produces no assembly, so removing it takes no
    /// types from a project that references it. It is the variant named after the file alone.
    /// </summary>
    private static Solution RemoveOuterBuilds(Solution solution)
    {
        static bool IsOuterBuild(Project p) =>
            p.Name == Path.GetFileNameWithoutExtension(p.FilePath) && !p.Documents.Any();
        var outerBuilds = solution.Projects
            .Where(p => p.FilePath != null)
            .GroupBy(p => p.FilePath, StringComparer.Ordinal)
            .Where(variants => variants.Any(p => !IsOuterBuild(p)))
            .SelectMany(variants => variants.Where(IsOuterBuild))
            .Select(p => p.Id)
            .ToList();
        foreach (var outerBuild in outerBuilds)
            solution = solution.RemoveProject(outerBuild);
        return solution;
    }

    /// <summary>
    /// Points a document at the file on disk whose path differs only in case. A project written on Windows can list
    /// <c>Widget.designer.cs</c> for <c>Widget.Designer.cs</c>, which a case-sensitive file system doesn't find.
    /// </summary>
    private static Solution WithFilesFoundIgnoringCase(Solution solution)
    {
        foreach (var project in solution.Projects)
        {
            foreach (var document in project.Documents)
            {
                if (document.FilePath == null || File.Exists(document.FilePath) ||
                    FindIgnoringCase(document.FilePath) is not { } onDisk ||
                    project.Documents.Any(d => d.FilePath == onDisk))
                    continue;
                solution = solution
                    .WithDocumentFilePath(document.Id, onDisk)
                    .WithDocumentTextLoader(document.Id, new FileTextLoader(onDisk, null), PreservationMode.PreserveValue);
            }
        }
        return solution;
    }

    /// <returns>Null when no file, or more than one, has the path in another case.</returns>
    private static string? FindIgnoringCase(string path)
    {
        var found = Path.GetPathRoot(path);
        if (string.IsNullOrEmpty(found))
            return null;
        foreach (var name in path[found.Length..].Split(Path.DirectorySeparatorChar, StringSplitOptions.RemoveEmptyEntries))
        {
            var exact = Path.Combine(found, name);
            if (Path.Exists(exact))
            {
                found = exact;
                continue;
            }
            if (!Directory.Exists(found) ||
                Directory.EnumerateFileSystemEntries(found)
                    .Where(entry => string.Equals(Path.GetFileName(entry), name, StringComparison.OrdinalIgnoreCase))
                    .ToList() is not [var only])
                return null;
            found = only;
        }
        return File.Exists(found) ? found : null;
    }

    /// <summary>
    /// Removes the files that projects list but that are not on disk, such as generated ones. Roslyn retries each for a
    /// second before it takes it as empty, so a solution that lists many would spend minutes waiting for them.
    /// </summary>
    private static Solution RemoveMissingFiles(Solution solution)
    {
        var exists = new Dictionary<string, bool>(StringComparer.Ordinal);
        bool IsMissing(TextDocument document)
        {
            if (document.FilePath == null)
                return false;
            if (!exists.TryGetValue(document.FilePath, out var found))
                exists[document.FilePath] = found = File.Exists(document.FilePath);
            return !found;
        }

        var projects = solution.Projects.ToList();
        var documents = projects.SelectMany(p => p.Documents).Where(IsMissing).ToList();
        var additional = projects.SelectMany(p => p.AdditionalDocuments).Where(IsMissing).ToList();
        var analyzerConfigs = projects.SelectMany(p => p.AnalyzerConfigDocuments).Where(IsMissing).ToList();

        var missing = documents.Concat(additional).Concat(analyzerConfigs)
            .Select(d => d.FilePath!).Distinct(StringComparer.Ordinal).ToList();
        if (missing.Count == 0)
            return solution;

        Log.Warning("{MissingCount} files that projects list are not on disk, so they are left out: {Files}",
            missing.Count, Summarize(missing));
        return solution
            .RemoveDocuments([..documents.Select(d => d.Id)])
            .RemoveAdditionalDocuments([..additional.Select(d => d.Id)])
            .RemoveAnalyzerConfigDocuments([..analyzerConfigs.Select(d => d.Id)]);
    }

    /// <summary>
    /// Whether MSBuild found what a project references. To one it can't compile, MSBuildWorkspace gives the mscorlib of
    /// the .NET this runs on, which only forwards to an assembly the project then lacks.
    /// </summary>
    private static bool HasReferences(Project project) => project.MetadataReferences.Any(reference =>
        !string.Equals((reference as PortableExecutableReference)?.FilePath, RuntimeMscorlib, StringComparison.OrdinalIgnoreCase));

    private static readonly string RuntimeMscorlib = Path.Combine(RuntimeEnvironment.GetRuntimeDirectory(), "mscorlib.dll");

    /// <summary>
    /// Gives each .NET Framework project that MSBuild found no references for what its project file says it compiles,
    /// so that its names have types.
    /// </summary>
    private static Solution WithClassicProjects(
        Solution solution,
        string path,
        IReadOnlyList<string> declaredProjects,
        IReadOnlyList<string> referenceAssemblyRoots,
        IDictionary<string, string> msbuildProperties)
    {
        if (referenceAssemblyRoots.Count == 0)
            return solution;

        var properties = new Dictionary<string, string>(msbuildProperties);
        if (!path.EndsWith(".csproj", StringComparison.OrdinalIgnoreCase))
            properties["SolutionDir"] = Path.GetDirectoryName(Path.GetFullPath(path)) + Path.DirectorySeparatorChar;

        var loaded = solution.Projects
            .Where(p => p.Language == LanguageNames.CSharp && p.FilePath != null)
            .ToLookup(p => Path.GetFullPath(p.FilePath!), StringComparer.OrdinalIgnoreCase);
        var classicProjects = new Dictionary<ProjectId, ClassicProject>();
        foreach (var projectPath in declaredProjects.Union(loaded.Select(variants => variants.Key),
                     StringComparer.OrdinalIgnoreCase))
        {
            if (loaded[projectPath].Any(HasReferences) ||
                ClassicProject.Read(projectPath, referenceAssemblyRoots, properties) is not { } classic)
                continue;

            var project = loaded[projectPath].FirstOrDefault();
            var id = project?.Id ?? ProjectId.CreateNewId();
            if (project == null)
                solution = solution.AddProject(ProjectInfo.Create(id, VersionStamp.Create(),
                    Path.GetFileNameWithoutExtension(projectPath), classic.AssemblyName, LanguageNames.CSharp,
                    projectPath));
            if (project?.Documents.Any() != true)
                solution = solution.AddDocuments([
                    ..classic.Sources.Select(source => DocumentInfo.Create(DocumentId.CreateNewId(id),
                        Path.GetFileName(source), loader: new FileTextLoader(source, null), filePath: source))
                ]);
            solution = solution
                .WithProjectParseOptions(id, classic.ParseOptions)
                .WithProjectCompilationOptions(id, classic.CompilationOptions)
                .WithProjectMetadataReferences(id,
                    classic.References.Select(reference => MetadataReference.CreateFromFile(reference)));
            classicProjects[id] = classic;

            Log.Information("MSBuild could not build {Project}, so its {ReferenceCount} references were read from its project file",
                projectPath, classic.References.Count);
            if (classic.MissingReferences.Count > 0)
                Log.Warning("{Project} references assemblies that are not on this machine, so names from them have no types: {Assemblies}",
                    projectPath, Summarize(classic.MissingReferences, limit: 20));
        }

        foreach (var (id, classic) in classicProjects)
        foreach (var reference in classic.ProjectReferences)
        {
            var referenced = solution.Projects
                .Where(p => string.Equals(p.FilePath, reference, StringComparison.OrdinalIgnoreCase))
                .OrderByDescending(HasReferences)
                .FirstOrDefault();
            if (referenced == null || referenced.Id == id ||
                solution.GetProject(id)!.ProjectReferences.Any(r => r.ProjectId == referenced.Id) ||
                solution.GetProjectDependencyGraph().GetProjectsThatThisProjectTransitivelyDependsOn(referenced.Id).Contains(id))
                continue;
            solution = solution.AddProjectReference(id, new Microsoft.CodeAnalysis.ProjectReference(referenced.Id));
        }
        return solution;
    }

    /// <summary>
    /// Flags declared C# projects that MSBuild failed to evaluate: those a workspace failure
    /// diagnostic names (a build-only <c>UsingTask</c>, an unresolvable <c>Import</c>, ...) and
    /// those that never reached the solution at all. Both cases surface as a project with no
    /// documents, which would otherwise be indistinguishable from a genuinely empty project.
    /// </summary>
    private void RecordUnevaluatedProjects(
        IReadOnlyList<string> declaredProjects,
        Solution solution,
        IReadOnlyList<WorkspaceDiagnostic> diagnostics)
    {
        if (declaredProjects.Count == 0)
            return;

        var loaded = new HashSet<string>(
            solution.Projects.Where(p => p.FilePath != null).Select(p => Path.GetFullPath(p.FilePath!)),
            StringComparer.OrdinalIgnoreCase);

        foreach (var declared in declaredProjects)
        {
            if (!loaded.Contains(declared))
            {
                _unevaluatedProjects[declared] = "not loaded by MSBuildWorkspace";
                continue;
            }
            foreach (var diagnostic in diagnostics)
            {
                if (diagnostic.Kind == WorkspaceDiagnosticKind.Failure &&
                    diagnostic.Message.Contains(declared, StringComparison.OrdinalIgnoreCase))
                {
                    _unevaluatedProjects[declared] = FailureReason(diagnostic);
                    break;
                }
            }
        }
    }

    /// <summary>
    /// Parse all user source files in a project from a loaded solution.
    /// Uses solution configurations to determine preprocessor symbol permutations.
    /// Generated files (in obj/) are excluded from results — they contribute to
    /// semantic analysis via the compilation but are not included in the LST.
    /// Per-file parse failures are returned as <see cref="ParseError"/> entries
    /// rather than aborting the entire project. When <paramref name="requirePrintEqualsInput"/>
    /// is true, each successfully parsed file is printed and compared against the original
    /// source; mismatches are also returned as <see cref="ParseError"/>.
    /// </summary>
    // Files larger than this are recorded as Quarks rather than parsed into a
    // Roslyn tree/LST. Matches the 1 MB cap in the other RPC engines.
    private const long MaxParseableSizeBytes = 1024 * 1024;

    // Relative paths of source files skipped by the most recent ParseProject call
    // because they exceed MaxParseableSizeBytes; the RPC layer emits these as Quarks.
    public readonly List<string> LastOversizePaths = new();

    public List<SourceFile> ParseProject(
        Solution solution, string projectPath, string rootDir,
        bool requirePrintEqualsInput = true)
    {
        LastOversizePaths.Clear();
        var project = FindProject(solution, projectPath);
        return ParseDocuments(project, UserDocuments(project, rootDir), projectPath, rootDir, requirePrintEqualsInput,
            LastOversizePaths).ToList();
    }

    /// <summary>
    /// What a parse of the loaded solution emits, in the order it is emitted: the project files, then the source
    /// files of each project MSBuild evaluated, then those of the projects it could not evaluate, recovered from disk.
    /// It is decided before any file is parsed, so that the project files, which carry the resolved packages, can
    /// be handed over first.
    /// </summary>
    public sealed class SolutionPlan
    {
        /// <summary>The project files to emit, in order.</summary>
        public List<string> ProjectFiles { get; } = new();

        /// <summary>The projects whose source files to parse, in order.</summary>
        public List<PlannedProject> Projects { get; } = new();
    }

    /// <summary>
    /// A project whose source files a parse emits: the documents of the variant MSBuild evaluated, or the files
    /// recovered from disk when it could not evaluate the project, with the reason it gave.
    /// </summary>
    public sealed record PlannedProject(
        string ProjectPath,
        ProjectId? Variant,
        IReadOnlyList<DocumentId> Documents,
        IReadOnlyList<string> RecoveredFiles,
        string? UnevaluatedReason);

    /// <param name="parsedProjects">Full paths of project files an earlier parse emitted, left out with their sources.</param>
    public SolutionPlan Plan(Solution solution, string rootDir, IReadOnlySet<string>? parsedProjects = null)
    {
        var plan = new SolutionPlan();
        var seenProjects = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var projectFiles = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var projectsWithSources = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        // Repository-relative paths already emitted, so a project recovered from disk after an MSBuild evaluation
        // failure does not emit a file another project already contributed.
        var claimed = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        void AddProjectFile(string projectPath)
        {
            if (projectFiles.Add(Path.GetFullPath(projectPath)))
                plan.ProjectFiles.Add(projectPath);
        }

        foreach (var loaded in solution.Projects.Where(p => p.FilePath != null))
        {
            if (!seenProjects.Add(loaded.FilePath!))
                continue;
            var fullPath = Path.GetFullPath(loaded.FilePath!);
            if (parsedProjects?.Contains(fullPath) == true)
            {
                // Its files stay claimed, so a project recovered from disk around it does not emit them either.
                if (!_projectsNotParsed.Contains(fullPath))
                    claimed.UnionWith(UserDocuments(FindProject(solution, loaded.FilePath!), rootDir)
                        .Select(d => Path.GetRelativePath(rootDir, d.FilePath!)));
                continue;
            }
            if (!_projectsNotParsed.Contains(fullPath))
            {
                var project = FindProject(solution, loaded.FilePath!);
                var documents = UserDocuments(project, rootDir);
                plan.Projects.Add(new PlannedProject(loaded.FilePath!, project.Id,
                    documents.Select(d => d.Id).ToList(), [], null));
                if (documents.Count > 0)
                    projectsWithSources.Add(fullPath);
                claimed.UnionWith(documents.Select(d => Path.GetRelativePath(rootDir, d.FilePath!)));
            }
            AddProjectFile(loaded.FilePath!);
        }

        // Projects MSBuild could not evaluate come back with no documents, which would silently drop every source
        // file they own. Their sources are recovered straight off disk instead: syntax-only LSTs, but present.
        foreach (var (projectPath, reason) in _unevaluatedProjects)
        {
            // A diagnostic can name a project that nonetheless evaluated far enough to yield its documents, and
            // recovering from disk there would resurrect files the project deliberately excludes.
            var fullPath = Path.GetFullPath(projectPath);
            if (projectsWithSources.Contains(fullPath) || _projectsNotParsed.Contains(fullPath) ||
                parsedProjects?.Contains(fullPath) == true)
                continue;
            var files = RecoverableFiles(projectPath, rootDir, claimed);
            if (files.Count == 0)
                continue;
            plan.Projects.Add(new PlannedProject(projectPath, null, [], files, reason));
            claimed.UnionWith(files.Select(f => Path.GetRelativePath(rootDir, f)));
            AddProjectFile(projectPath);
        }
        return plan;
    }

    /// <summary>
    /// Parses one planned project a file at a time, as they are asked for, adding the paths of the files too large
    /// to parse to <paramref name="oversizePaths"/>. It is compiled in <paramref name="solution"/> itself, so the
    /// compilations of the projects it references are reused by every other project that references them.
    /// </summary>
    public IEnumerable<SourceFile> Parse(Solution solution, PlannedProject planned, string rootDir,
        bool requirePrintEqualsInput, List<string> oversizePaths)
    {
        if (planned.Variant == null)
        {
            Log.Warning("MSBuild could not evaluate {ProjectPath}, so it contributed no source files: {Reason}. " +
                        "Recovering {FileCount} source file(s) from disk without type attestation; " +
                        "recipes that match on type will not see them",
                planned.ProjectPath, planned.UnevaluatedReason, planned.RecoveredFiles.Count);
            return ParseRecovered(planned.ProjectPath, rootDir, planned.RecoveredFiles, requirePrintEqualsInput,
                oversizePaths);
        }

        var project = solution.GetProject(planned.Variant)!;
        return ParseDocuments(project, planned.Documents.Select(id => project.GetDocument(id)!).ToList(),
            planned.ProjectPath, rootDir, requirePrintEqualsInput, oversizePaths);
    }

    /// <summary>The variant of a project parsed: one MSBuild resolved references for, as other variants may lack them.</summary>
    /// <remarks>
    /// Of the variants MSBuild resolved references for, the first whose target framework names a runtime, as
    /// <c>net8.0</c> does and <c>netstandard2.0</c> and <c>net48</c> do not. A project built for netstandard2.0 and
    /// net8.0 runs on .NET 8, so its code is read as .NET 8 compiles it, and the source set it is in takes that version.
    /// </remarks>
    private Project FindProject(Solution solution, string projectPath) =>
        solution.Projects
            .Where(p => string.Equals(p.FilePath, projectPath, StringComparison.OrdinalIgnoreCase) &&
                        !_unsupportedVariants.Contains(p.Id))
            .OrderByDescending(p => p.MetadataReferences.Any())
            .ThenByDescending(p => NamesRuntime(TargetFrameworkOf(p)))
            .FirstOrDefault()
        ?? throw new ArgumentException($"Project not found in solution: {projectPath}");

    /// <summary>
    /// Whether a target framework names the runtime its code runs on: .NET 5 or later and .NET Core do, .NET Standard,
    /// which runs on any, and .NET Framework do not.
    /// </summary>
    private static bool NamesRuntime(string? targetFramework) =>
        targetFramework != null && string.Equals(NuGetFramework.Parse(targetFramework).Framework,
            FrameworkConstants.FrameworkIdentifiers.NetCoreApp, StringComparison.OrdinalIgnoreCase);

    /// <summary>A project's own source files, without those outside it, generated or git-ignored.</summary>
    private static List<Document> UserDocuments(Project project, string rootDir)
    {
        var userDocs = project.Documents
            .Where(d => d.FilePath != null && IsUserSource(d, project))
            .ToList();

        // Filter out git-ignored files when inside a git repository
        var ignoredPaths = GetGitIgnoredPaths(rootDir, userDocs.Select(d => d.FilePath!));
        if (ignoredPaths.Count > 0)
        {
            var before = userDocs.Count;
            userDocs = userDocs.Where(d => !ignoredPaths.Contains(d.FilePath!)).ToList();
            Log.Debug("ParseProject: excluded {ExcludedCount} git-ignored files", before - userDocs.Count);
        }
        Log.Debug("ParseProject: {ProjectName} has {UserDocCount} user source files (of {TotalDocCount} total)",
            Path.GetFileNameWithoutExtension(project.FilePath), userDocs.Count, project.Documents.Count());
        return userDocs;
    }

    private IEnumerable<SourceFile> ParseDocuments(Project project, IReadOnlyList<Document> userDocs,
        string projectPath, string rootDir, bool requirePrintEqualsInput, List<string> oversizePaths)
    {
        var projectName = Path.GetFileNameWithoutExtension(projectPath);
        Log.Debug("ParseProject: starting {ProjectName}", projectName);
        var solution = project.Solution;

        Compilation? compilation;
        var compileSw = Stopwatch.StartNew();
        Log.Debug(">> GetCompilation ({ProjectName})", projectName);
        compilation = project.GetCompilationAsync().Result;
        compileSw.Stop();
        Log.Debug("<< GetCompilation ({ProjectName}) ({Elapsed})", projectName, compileSw.Elapsed);

        // Get preprocessor symbols from all solution configurations
        var configSymbolSets = GetConfigurationSymbolSets(solution, projectPath, _unsupportedVariants);

        var units = userDocs
            .Select(doc => new ParseUnit(
                doc.FilePath!,
                () => doc.GetTextAsync().Result?.ToString(),
                () =>
                {
                    if (compilation == null)
                        return null;
                    var syntaxTree = doc.GetSyntaxTreeAsync().Result;
                    return syntaxTree == null ? null : compilation.GetSemanticModel(syntaxTree);
                }))
            .ToList();

        var frameworkProperties = NuGetResolver.EvaluateProperties(projectPath,
            ["TargetFramework", "TargetFrameworks", "TargetFrameworkMoniker"]);
        var frameworks = frameworkProperties.TryGetValue("TargetFrameworks", out var multiTarget)
            ? multiTarget.Value.Split(';', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
            : frameworkProperties.TryGetValue("TargetFramework", out var singleTarget)
                ? [singleTarget.Value.Trim()]
                : frameworkProperties.TryGetValue("TargetFrameworkMoniker", out var legacyTarget)
                    ? FrameworkOfMoniker(legacyTarget.Value)
                    : Array.Empty<string>();
        var languageVersions = solution.Projects
            .Where(p => string.Equals(p.FilePath, projectPath, StringComparison.OrdinalIgnoreCase) &&
                        !_unsupportedVariants.Contains(p.Id) && p.ParseOptions is CSharpParseOptions)
            .Select(p => new CSharpLanguageVersion.TargetFrameworkVersion(
                p.AnalyzerOptions.AnalyzerConfigOptionsProvider.GlobalOptions.TryGetValue(
                    "build_property.TargetFramework", out var framework) && !string.IsNullOrWhiteSpace(framework)
                    ? framework.Trim()
                    : frameworks.Length == 1 ? frameworks[0] : TargetFrameworkOf(p) ?? "",
                ((CSharpParseOptions)p.ParseOptions!).LanguageVersion.ToDisplayString()))
            .ToList();
        var frameworkCoverageComplete = frameworks.Length > 0 &&
            languageVersions.All(v => !string.IsNullOrEmpty(v.TargetFramework)) &&
            new HashSet<string>(frameworks, StringComparer.OrdinalIgnoreCase)
                .SetEquals(languageVersions.Select(v => v.TargetFramework));
        var globalUsings = GlobalUsingsOf(solution.Projects
            .Where(p => string.Equals(p.FilePath, projectPath, StringComparison.OrdinalIgnoreCase))
            .ToList());
        foreach (var sourceFile in ParseUnits(projectPath, rootDir, units, configSymbolSets, globalUsings,
                     requirePrintEqualsInput, oversizePaths, languageVersions, frameworkCoverageComplete))
            yield return sourceFile;
    }

    /// <summary>
    /// The short name of the framework a TargetFrameworkMoniker names, as net48 for .NETFramework,Version=v4.8, or
    /// none when it names none. An SDK-style project whose TargetFramework evaluates empty, as one set only by the
    /// project's own build does, has the moniker _,Version=v0.0, which has no short name.
    /// </summary>
    private static string[] FrameworkOfMoniker(string moniker)
    {
        var framework = NuGetFramework.Parse(moniker);
        return framework.Framework.Any(char.IsLetterOrDigit) ? [framework.GetShortFolderName()] : [];
    }

    /// <summary>The usings that every target framework of the project imports. A framework this
    /// machine cannot build is still built elsewhere, so it counts with what its documents show.</summary>
    private static List<string> GlobalUsingsOf(IReadOnlyList<Project> variants)
    {
        // The workspace holds every text it loads for as long as the solution lives, so these come from disk
        var declaring = variants
            .SelectMany(variant => variant.Documents)
            .Select(doc => doc.FilePath)
            .OfType<string>()
            .Distinct()
            .Where(path => new FileInfo(path) is { Exists: true, Length: <= MaxParseableSizeBytes })
            .Select(path => (Path: path, Text: ReadSource(path)))
            .Where(file => file.Text != null && GlobalUsingDirective.IsMatch(file.Text))
            .ToDictionary(file => file.Path, file => file.Text!);
        return variants
            .Select(variant => GlobalUsingsDeclaredIn(variant, declaring))
            .Aggregate((common, next) => common.Intersect(next))
            .ToList();
    }

    private static readonly Regex GlobalUsingDirective = new(@"\bglobal\s+using\b", RegexOptions.Compiled);

    private static readonly Regex GlobalAliasQualifier = new(@"\bglobal::", RegexOptions.Compiled);

    /// <summary>A variant's documents include the file the SDK generates for its target framework
    /// from implicit usings and <c>&lt;Using&gt;</c> items.</summary>
    private static IEnumerable<string> GlobalUsingsDeclaredIn(Project variant,
        IReadOnlyDictionary<string, string> declaring) =>
        variant.Documents
            .Select(doc => doc.FilePath is { } path && declaring.TryGetValue(path, out var text) ? text : null)
            .OfType<string>()
            .SelectMany(text => GlobalUsingsIn(CSharpSyntaxTree.ParseText(text, variant.ParseOptions as CSharpParseOptions)))
            .Distinct();

    /// <summary>The <c>global using</c> directives of a file, as <see cref="DotNetProject.GlobalUsings"/> has them.</summary>
    internal static IEnumerable<string> GlobalUsingsIn(SyntaxTree tree) =>
        tree.GetCompilationUnitRoot().Usings
            .Where(directive => directive.GlobalKeyword.IsKind(SyntaxKind.GlobalKeyword))
            .Select(GlobalUsingText);

    private static string GlobalUsingText(UsingDirectiveSyntax directive)
    {
        // A name can be written global::System.Linq
        var target = GlobalAliasQualifier.Replace(directive.NamespaceOrType.NormalizeWhitespace().ToString(), "");
        return directive.StaticKeyword.IsKind(SyntaxKind.StaticKeyword) ? "static " + target
            : directive.Alias is { } alias ? alias.Name.Identifier.ValueText + " = " + target
            : target;
    }

    /// <summary>
    /// Parse a project's C# sources straight off disk, without MSBuild. Used when MSBuild could
    /// not evaluate the project (see <see cref="UnevaluatedProjects"/>) and therefore reported it
    /// with no documents: the resulting LSTs carry no type attestation, but the files are present
    /// instead of silently missing. Paths in <paramref name="alreadyParsed"/> (repository-relative,
    /// forward slashes) are skipped so a file another project already contributed is not duplicated.
    /// </summary>
    public List<SourceFile> ParseProjectWithoutMSBuild(
        string projectPath, string rootDir,
        bool requirePrintEqualsInput = true,
        ISet<string>? alreadyParsed = null)
    {
        LastOversizePaths.Clear();
        return ParseRecovered(projectPath, rootDir,
            RecoverableFiles(projectPath, rootDir, alreadyParsed ?? new HashSet<string>()),
            requirePrintEqualsInput, LastOversizePaths).ToList();
    }

    /// <summary>
    /// The C# sources under a project MSBuild could not evaluate, without those in
    /// <paramref name="alreadyParsed"/> (repository-relative) and those git ignores.
    /// </summary>
    private static List<string> RecoverableFiles(string projectPath, string rootDir, ISet<string> alreadyParsed)
    {
        var filePaths = EnumerateProjectSourceFiles(projectPath);
        if (alreadyParsed.Count > 0)
            filePaths = filePaths
                .Where(p => !alreadyParsed.Contains(Path.GetRelativePath(rootDir, p)))
                .ToList();

        var ignoredPaths = GetGitIgnoredPaths(rootDir, filePaths);
        if (ignoredPaths.Count > 0)
            filePaths = filePaths.Where(p => !ignoredPaths.Contains(p)).ToList();

        Log.Debug("ParseProjectWithoutMSBuild: {ProjectName} recovered {FileCount} source files from disk",
            Path.GetFileNameWithoutExtension(projectPath), filePaths.Count);
        return filePaths;
    }

    private IEnumerable<SourceFile> ParseRecovered(string projectPath, string rootDir, IReadOnlyList<string> filePaths,
        bool requirePrintEqualsInput, List<string> oversizePaths)
    {
        var units = filePaths
            .Select(filePath => new ParseUnit(filePath, () => ReadSource(filePath), () => null))
            .ToList();

        return ParseUnits(projectPath, rootDir, units, new List<HashSet<string>> { new() }, [],
            requirePrintEqualsInput, oversizePaths);
    }

    /// <summary>
    /// A single file to parse: where it lives, how to read it, and how to obtain its semantic
    /// model (null when the project could not be evaluated, yielding a syntax-only LST).
    /// </summary>
    private sealed record ParseUnit(
        string FilePath,
        Func<string?> ReadSource,
        Func<SemanticModel?> GetSemanticModel);

    private sealed class LanguageVersionVisitor : CSharpVisitor<CSharpLanguageVersion>
    {
        public override OpenRewrite.Java.J VisitCompilationUnit(CompilationUnit cu, CSharpLanguageVersion version)
        {
            cu = (CompilationUnit)base.VisitCompilationUnit(cu, version);
            return cu.WithMarkers(cu.Markers.Remove<CSharpLanguageVersion>().Add(version));
        }
    }

    private static string? ReadSource(string filePath)
    {
        try
        {
            return File.ReadAllText(filePath);
        }
        catch (Exception ex)
        {
            Log.Debug("Failed to read {FilePath}: {ExType}: {ExMessage}", filePath, ex.GetType().Name, ex.Message);
            return null;
        }
    }

    /// <summary>
    /// Parses each unit as it is asked for. The paths of the files too large to parse are added to
    /// <paramref name="oversizePaths"/> as they are passed over.
    /// </summary>
    private IEnumerable<SourceFile> ParseUnits(
        string projectPath, string rootDir, IReadOnlyList<ParseUnit> units,
        List<HashSet<string>> configSymbolSets, IList<string> globalUsings, bool requirePrintEqualsInput,
        List<string> oversizePaths, IList<CSharpLanguageVersion.TargetFrameworkVersion>? languageVersions = null,
        bool frameworkCoverageComplete = false)
    {
        var projectName = Path.GetFileNameWithoutExtension(projectPath);

        // Create an EditorConfigResolver to detect formatting style from .editorconfig files.
        // The resolver caches results per directory, so files in the same directory share
        // the same CSharpFormatStyle marker instance.
        var editorConfigResolver = new EditorConfigResolver(rootDir);

        var dotNetProject = CreateDotNetProjectMarker(projectPath, projectName, globalUsings);

        // One shared symbol→JavaType cache for the whole project. Roslyn interns symbols
        // per Compilation, so every document in this project resolves a given type to the
        // same JavaType instance — letting the RPC layer (asRef) serialize each type once
        // per project instead of re-serializing it for every referencing file.
        var projectTypeCache = new Dictionary<ISymbol, OpenRewrite.Java.JavaType>(SymbolEqualityComparer.Default);

        SourceFile Parse(ParseUnit unit, string source, int fileIndex)
        {
            var relativePath = Path.GetRelativePath(rootDir, unit.FilePath);

            // Detect UTF-8 BOM — Roslyn's SourceText.ToString() strips the BOM character,
            // so we check the raw file bytes to preserve the flag for patch fidelity.
            var charsetBomMarked = HasUtf8Bom(unit.FilePath);

            var fileSw = Stopwatch.StartNew();
            try
            {
                var semanticModel = unit.GetSemanticModel();

                CompilationUnit cu;
                if (configSymbolSets.Count > 1)
                {
                    cu = _parser.ParseWithConfigurations(source, relativePath, semanticModel, configSymbolSets,
                        charsetBomMarked, projectTypeCache);
                }
                else
                {
                    cu = _parser.Parse(source, relativePath, semanticModel, charsetBomMarked, projectTypeCache);
                }

                // Attach formatting style marker from .editorconfig, and the file's own indentation where it sets none
                cu = editorConfigResolver.Mark(cu, unit.FilePath);

                if (requirePrintEqualsInput)
                {
                    var printed = new CSharpPrinter<int>().Print(cu);
                    if (printed != source)
                    {
                        Log.Debug("  IDEMPOTENCY [{FileIndex}/{TotalFiles}] {RelativePath}",
                            fileIndex, units.Count, relativePath);
                        var diff = DiffUtils.UnifiedDiff(source, printed, relativePath);
                        return ParseError.Build(relativePath, source,
                            new InvalidOperationException(relativePath + " is not print idempotent. \n" + diff));
                    }
                }

                if (languageVersions != null && cu.Markers.FindFirst<CSharpLanguageVersion>() is { } languageVersion)
                {
                    cu = (CompilationUnit)new LanguageVersionVisitor().VisitNonNull(cu,
                        languageVersion.WithTargetFrameworkVersions(languageVersions)
                            .WithTargetFrameworkCoverageComplete(frameworkCoverageComplete));
                }
                cu = cu.WithMarkers(cu.Markers.Add(dotNetProject));
                fileSw.Stop();

                // Log every file with duration — slow files (>1s) get a warning prefix
                var prefix = fileSw.Elapsed.TotalSeconds > 1.0 ? "SLOW " : "";
                Log.Debug("  {Prefix}[{FileIndex}/{TotalFiles}] {RelativePath} ({ElapsedMs}ms)",
                    prefix, fileIndex, units.Count, relativePath, fileSw.Elapsed.TotalMilliseconds.ToString("F0"));
                return cu;
            }
            catch (Exception ex)
            {
                fileSw.Stop();
                Log.Debug("  ERROR [{FileIndex}/{TotalFiles}] {RelativePath} ({ElapsedMs}ms): {ExType}: {ExMessage}",
                    fileIndex, units.Count, relativePath, fileSw.Elapsed.TotalMilliseconds.ToString("F0"),
                    ex.GetType().Name, ex.Message);
                return ParseError.Build(relativePath, source, ex);
            }
        }

        var parsed = 0;
        var fileIndex = 0;
        var projectSw = Stopwatch.StartNew();
        foreach (var unit in units)
        {
            fileIndex++;

            // Files too large to parse into a Roslyn tree/LST are recorded as Quarks
            // (path only) by the RPC layer; skip the expensive parse entirely.
            long docSize;
            try { docSize = new FileInfo(unit.FilePath).Length; } catch { docSize = 0; }
            if (docSize > MaxParseableSizeBytes)
            {
                oversizePaths.Add(Path.GetRelativePath(rootDir, unit.FilePath));
                continue;
            }

            var source = unit.ReadSource();
            if (source == null) continue;

            parsed++;
            yield return Parse(unit, source, fileIndex);
        }

        projectSw.Stop();
        Log.Debug("ParseProject: {ProjectName} completed {ResultCount} files in {ElapsedSec}s",
            projectName, parsed, projectSw.Elapsed.TotalSeconds.ToString("F1"));
    }

    /// <summary>
    /// Enumerates the C# sources that belong to a project directory when MSBuild cannot say
    /// which they are: every <c>.cs</c> file under the project directory, skipping build output
    /// and tool directories, and skipping subtrees owned by another project file (which is
    /// parsed — or recovered — on its own).
    /// </summary>
    private static List<string> EnumerateProjectSourceFiles(string projectPath)
    {
        var projectDir = Path.GetDirectoryName(Path.GetFullPath(projectPath));
        var files = new List<string>();
        if (projectDir == null || !Directory.Exists(projectDir))
            return files;
        CollectSourceFiles(projectDir, files, isProjectRoot: true);
        files.Sort(StringComparer.Ordinal);
        return files;
    }

    private static readonly string[] NonSourceDirectories =
        { "bin", "obj", ".vs", ".git", "packages", "node_modules", "TestResults" };

    private static void CollectSourceFiles(string dir, List<string> files, bool isProjectRoot)
    {
        try
        {
            if (!isProjectRoot && Directory.EnumerateFiles(dir, "*.*proj").Any())
                return;
            files.AddRange(Directory.EnumerateFiles(dir, "*.cs"));
            foreach (var subDir in Directory.EnumerateDirectories(dir))
            {
                var name = Path.GetFileName(subDir);
                if (NonSourceDirectories.Contains(name, StringComparer.OrdinalIgnoreCase))
                    continue;
                CollectSourceFiles(subDir, files, isProjectRoot: false);
            }
        }
        catch (Exception ex)
        {
            Log.Debug("Failed to enumerate sources under {Dir}: {ExType}: {ExMessage}",
                dir, ex.GetType().Name, ex.Message);
        }
    }

    /// <summary>
    /// Checks whether a file starts with a UTF-8 BOM (byte order mark: EF BB BF).
    /// </summary>
    private static bool HasUtf8Bom(string filePath)
    {
        try
        {
            using var stream = File.OpenRead(filePath);
            Span<byte> buf = stackalloc byte[3];
            return stream.Read(buf) == 3
                   && buf[0] == 0xEF && buf[1] == 0xBB && buf[2] == 0xBF;
        }
        catch
        {
            return false;
        }
    }

    /// <summary>
    /// Extract unique preprocessor symbol sets from solution configurations.
    /// For each configuration (Debug, Release, etc.), gets the preprocessor symbols
    /// defined for the project under that configuration.
    /// </summary>
    private static List<HashSet<string>> GetConfigurationSymbolSets(
        Solution solution, string projectPath, IReadOnlySet<ProjectId> excluded)
    {
        var symbolSets = new List<HashSet<string>>();
        var seen = new HashSet<string>(); // dedup by joining symbols

        foreach (var project in solution.Projects.Where(p =>
                     string.Equals(p.FilePath, projectPath, StringComparison.OrdinalIgnoreCase) &&
                     !excluded.Contains(p.Id)))
        {
            if (project.ParseOptions is Microsoft.CodeAnalysis.CSharp.CSharpParseOptions parseOptions)
            {
                var symbols = new HashSet<string>(parseOptions.PreprocessorSymbolNames);
                var key = string.Join(",", symbols.OrderBy(s => s));
                if (seen.Add(key))
                {
                    symbolSets.Add(symbols);
                }
            }
        }

        // If we couldn't extract any symbol sets, return a single empty set
        if (symbolSets.Count == 0)
        {
            symbolSets.Add(new HashSet<string>());
        }

        return symbolSets;
    }

    /// <summary>
    /// Returns the set of file paths (from <paramref name="candidatePaths"/>) that are
    /// git-ignored according to the repository rooted at or above <paramref name="rootDir"/>.
    /// Returns an empty set when <paramref name="rootDir"/> is not inside a git repository.
    /// </summary>
    private static HashSet<string> GetGitIgnoredPaths(string rootDir, IEnumerable<string> candidatePaths)
    {
        var ignored = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var paths = candidatePaths.ToList();
        if (paths.Count == 0) return ignored;

        try
        {
            var workDir = GitCli.DiscoverWorkTree(rootDir);
            if (workDir == null) return ignored; // Not inside a git repository.
            workDir = PathUtil.Canonicalize(workDir);

            // Evaluate ignore rules against repo-relative paths (forward slashes, as git
            // expects), but report the original candidate string so the caller's membership
            // check matches verbatim. `git check-ignore` is index-aware by default, so a
            // tracked file is never reported as ignored even when a rule would match it.
            var relToOriginal = new Dictionary<string, string>(StringComparer.Ordinal);
            foreach (var path in paths)
            {
                var rel = Path.GetRelativePath(workDir, PathUtil.Canonicalize(path));
                if (rel.StartsWith("..", StringComparison.Ordinal) || Path.IsPathRooted(rel))
                    continue; // Outside the working tree — not subject to its ignore rules.
                rel = rel.Replace('\\', '/');
                relToOriginal[rel] = path;
            }

            if (relToOriginal.Count == 0) return ignored;

            foreach (var rel in GitCli.CheckIgnored(workDir, relToOriginal.Keys))
            {
                if (relToOriginal.TryGetValue(rel, out var original))
                    ignored.Add(original);
            }
        }
        catch (Exception ex)
        {
            Log.Debug("GetGitIgnoredPaths: failed ({ExType}: {ExMessage}), skipping filter",
                ex.GetType().Name, ex.Message);
        }

        return ignored;
    }

    /// <summary>
    /// Determines if a document is a user source file.
    /// Excludes bin/ and obj/ directories entirely.
    /// </summary>
    private static bool IsUserSource(Document doc, Project project)
    {
        if (doc.FilePath == null) return false;

        var projectDir = Path.GetDirectoryName(project.FilePath);
        if (projectDir == null) return true;

        var relativePath = Path.GetRelativePath(projectDir, doc.FilePath);

        // Skip bin/ directory
        if (relativePath.StartsWith("bin" + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase) ||
            relativePath.StartsWith("bin/", StringComparison.OrdinalIgnoreCase))
            return false;

        // Skip obj/ directory entirely — generated files are not included in LST
        if (relativePath.StartsWith("obj" + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase) ||
            relativePath.StartsWith("obj/", StringComparison.OrdinalIgnoreCase))
            return false;

        // Skip source files supplied by NuGet packages. Source-only packages (e.g. *.sources,
        // and any package shipping contentFiles/cs/**) inject .cs files from the global package
        // cache into the compilation. That is third-party code living outside the repository, so
        // it must not be parsed into the LST, transformed by recipes, or emitted into fix patches
        // (which would otherwise target unwritable cache paths and fail to apply).
        if (IsUnderNuGetCache(doc.FilePath))
            return false;

        return true;
    }

    internal static readonly string[] NuGetCacheRoots = BuildNuGetCacheRoots();

    private static string[] BuildNuGetCacheRoots()
    {
        var roots = new List<string>();
        var configured = Environment.GetEnvironmentVariable("NUGET_PACKAGES");
        if (!string.IsNullOrEmpty(configured))
        {
            try { roots.Add(Path.TrimEndingDirectorySeparator(Path.GetFullPath(configured))); }
            catch { /* ignore malformed NUGET_PACKAGES */ }
        }
        var home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        if (!string.IsNullOrEmpty(home))
            roots.Add(Path.Combine(home, ".nuget", "packages"));
        return roots.ToArray();
    }

    /// <summary>
    /// True when the file lives under the NuGet global package cache (so it is package-provided
    /// source, not repository source). Matches only the resolved cache roots (NUGET_PACKAGES env
    /// and the per-user default <c>~/.nuget/packages</c>). A repository may legitimately contain a
    /// local <c>.nuget/packages</c> directory of its own source, so a bare path-segment match is
    /// intentionally avoided.
    /// </summary>
    private static bool IsUnderNuGetCache(string filePath)
    {
        string full;
        try { full = Path.GetFullPath(filePath); }
        catch { return false; }

        foreach (var root in NuGetCacheRoots)
        {
            if (full.StartsWith(root + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
                return true;
        }

        return false;
    }

    /// <summary>
    /// Creates a DotNetProject marker by reading TFM and SDK from the .csproj XML.
    /// </summary>
    private static DotNetProject CreateDotNetProjectMarker(string projectPath, string projectName,
        IList<string> globalUsings)
    {
        string? sdk = null;
        var tfms = new List<string>();

        try
        {
            var doc = XDocument.Load(projectPath);
            var root = doc.Root;
            if (root != null)
            {
                sdk = root.Attribute("Sdk")?.Value;

                var tfm = root.Elements("PropertyGroup").Elements("TargetFramework").FirstOrDefault()?.Value;
                if (tfm != null)
                    tfms.Add(tfm);

                var tfmList = root.Elements("PropertyGroup").Elements("TargetFrameworks").FirstOrDefault()?.Value;
                if (tfmList != null)
                {
                    foreach (var t in tfmList.Split(';', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
                        if (!tfms.Contains(t))
                            tfms.Add(t);
                }
            }
        }
        catch (Exception ex)
        {
            Log.Debug("Failed to read project metadata from {ProjectPath}: {Error}", projectPath, ex.Message);
        }

        return new DotNetProject(Tree.RandomId(), projectName, tfms, sdk, globalUsings);
    }

    /// <summary>
    /// The MSBuild <c>TargetFrameworkVersion</c> values (highest first) that a solution's projects,
    /// and those in the solution/project directory tree, target — classic projects declaring
    /// <c>TargetFrameworkVersion</c> and SDK-style ones declaring a .NET Framework
    /// <c>TargetFramework(s)</c> moniker alike. Empty when nothing targets .NET Framework.
    /// </summary>
    internal static IReadOnlyList<string> DetectNetFrameworkVersions(string path)
    {
        var versions = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        try
        {
            var dir = Path.GetDirectoryName(Path.GetFullPath(path));
            if (dir == null)
                return Array.Empty<string>();
            foreach (var projectFile in Directory.EnumerateFiles(dir, "*.*proj", SearchOption.AllDirectories)
                         .Union(NuGetResolver.EnumerateProjects(path)))
            {
                var frameworks = NuGetResolver.ReadTargetFrameworks(projectFile);
                foreach (var framework in frameworks)
                {
                    if (framework.Framework == FrameworkConstants.FrameworkIdentifiers.Net)
                        versions.Add(TargetFrameworkVersionOf(framework));
                }

                if (frameworks.Count == 0 && IsClassicProject(projectFile))
                    versions.Add(ClassicProject.DefaultFrameworkVersion);
            }
        }
        catch (Exception ex)
        {
            Log.Debug("DetectNetFrameworkVersions: failed for {Path} ({ExType}: {ExMessage}), assuming none",
                path, ex.GetType().Name, ex.Message);
        }

        return versions.OrderByDescending(v => Version.Parse(v[1..])).ToList();
    }

    /// <summary>
    /// The MSBuild <c>TargetFrameworkVersion</c> spelling of a framework: <c>v4.7.2</c> rather
    /// than the <c>4.7.2.0</c> a parsed moniker carries.
    /// </summary>
    private static string TargetFrameworkVersionOf(NuGetFramework framework)
    {
        var version = framework.Version;
        var fieldCount = version.Revision > 0 ? 4 : version.Build > 0 ? 3 : 2;
        return "v" + version.ToString(fieldCount);
    }

    private static bool IsClassicProject(string projectFile)
    {
        try
        {
            return XDocument.Load(projectFile).Root?.Attribute("Sdk") == null;
        }
        catch
        {
            return false;
        }
    }

    /// <summary>
    /// Returns true if the solution or project has a <c>packages.config</c> that NuGet reads
    /// (see <see cref="PackagesConfigsOf"/>), which marks a legacy non-SDK-style project whose NuGet
    /// dependencies are materialized into the solution-local packages folder and attested via a
    /// synthesized restore graph.
    /// </summary>
    private static bool HasPackagesConfig(string path)
    {
        try
        {
            return PackagesConfigsOf(path).Count > 0;
        }
        catch (Exception ex)
        {
            Log.Debug("HasPackagesConfig: failed for {Path} ({ExType}: {ExMessage}), assuming none",
                path, ex.GetType().Name, ex.Message);
            return false;
        }
    }

    /// <summary>
    /// The <c>packages.config</c> files NuGet reads for a solution or project: those in its directory tree, and those
    /// beside the projects a solution has elsewhere.
    /// </summary>
    internal static List<string> PackagesConfigsOf(string path) =>
        PackagesConfigsRead(Path.GetDirectoryName(Path.GetFullPath(path))!)
            .Union(NuGetResolver.EnumerateProjects(path)
                .Select(project => Path.Combine(Path.GetDirectoryName(project)!, "packages.config"))
                .Where(config => File.Exists(config) && IsRead(config)))
            .ToList();

    /// <summary>
    /// The <c>packages.config</c> files under <paramref name="directory"/> that NuGet reads: each
    /// one but those beside only projects that restore their <c>PackageReference</c>s. One left
    /// from before a project moved to <c>PackageReference</c> is not read.
    /// </summary>
    internal static List<string> PackagesConfigsRead(string directory) =>
        Directory.EnumerateFiles(directory, "packages.config", SearchOption.AllDirectories)
            .Where(IsRead)
            .ToList();

    private static bool IsRead(string packagesConfig)
    {
        var projects = Directory.EnumerateFiles(Path.GetDirectoryName(packagesConfig)!, "*.*proj").ToList();
        return projects.Count == 0 || projects.Any(RestoresFromPackagesConfig);
    }

    /// <summary>
    /// Whether NuGet restores a project from the <c>packages.config</c> beside it. NuGet takes the
    /// <c>RestoreProjectStyle</c> a project sets, else restores its <c>PackageReference</c>s when it
    /// is SDK-style or has one, else its <c>packages.config</c>. Read from the project XML alone, so
    /// a style set in <c>Directory.Build.props</c> is not seen.
    /// </summary>
    internal static bool RestoresFromPackagesConfig(string projectFile)
    {
        try
        {
            var root = XDocument.Load(projectFile).Root;
            if (root == null)
                return true;
            var ns = root.Name.Namespace;
            var style = root.Descendants(ns + "RestoreProjectStyle")
                .Select(e => e.Value.Trim())
                .LastOrDefault(value => value.Length > 0);
            if (style != null)
                return style.Equals("PackagesConfig", StringComparison.OrdinalIgnoreCase);
            var sdkStyle = root.Attribute("Sdk") != null ||
                           root.Elements(ns + "Sdk").Any() ||
                           root.Elements(ns + "Import").Any(import => import.Attribute("Sdk") != null);
            return !sdkStyle && !root.Descendants(ns + "PackageReference").Any();
        }
        catch (Exception ex)
        {
            Log.Debug("RestoresFromPackagesConfig: failed to read {Project} ({ExType}: {ExMessage}), so its packages.config is read",
                projectFile, ex.GetType().Name, ex.Message);
            return true;
        }
    }
}
