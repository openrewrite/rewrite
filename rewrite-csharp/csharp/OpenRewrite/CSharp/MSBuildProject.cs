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
using OpenRewrite.Core;
using OpenRewrite.Core.Rpc;

namespace OpenRewrite.CSharp;

/// <summary>
/// Metadata about a .NET project (.csproj) extracted from MSBuild evaluation.
/// Attached as a marker to the Xml.Document representing the .csproj file in the LST.
/// </summary>
public sealed class MSBuildProject : Marker, IHeavyweight, IRpcCodec<MSBuildProject>, IEquatable<MSBuildProject>
{
    public Guid Id { get; }
    public string? Sdk { get; }
    public IDictionary<string, PropertyValue> Properties { get; }
    public IList<PackageSource> PackageSources { get; }
    public IList<TargetFramework> TargetFrameworks { get; }

    /// <summary>The path, relative to the repository, of the <c>global.json</c> that applies to the project, if any.</summary>
    public string? GlobalJsonPath { get; }

    /// <summary>
    /// The content of that <c>global.json</c> when the project was parsed, so that MSBuild can resolve the project's
    /// SDKs (its <c>msbuild-sdks</c>) where only the LST is available.
    /// </summary>
    public string? GlobalJson { get; }

    public MSBuildProject(
        Guid id,
        string? sdk = null,
        IDictionary<string, PropertyValue>? properties = null,
        IList<PackageSource>? packageSources = null,
        IList<TargetFramework>? targetFrameworks = null,
        string? globalJsonPath = null,
        string? globalJson = null)
    {
        Id = id;
        Sdk = sdk;
        Properties = properties ?? new Dictionary<string, PropertyValue>();
        PackageSources = packageSources ?? [];
        TargetFrameworks = targetFrameworks ?? [];
        GlobalJsonPath = globalJsonPath;
        GlobalJson = globalJson;
    }

    public MSBuildProject WithId(Guid id) =>
        id == Id ? this : new(id, Sdk, Properties, PackageSources, TargetFrameworks, GlobalJsonPath, GlobalJson);

    public MSBuildProject WithSdk(string? sdk) =>
        sdk == Sdk ? this : new(Id, sdk, Properties, PackageSources, TargetFrameworks, GlobalJsonPath, GlobalJson);

    public MSBuildProject WithProperties(IDictionary<string, PropertyValue> properties) =>
        ReferenceEquals(properties, Properties) ? this : new(Id, Sdk, properties, PackageSources, TargetFrameworks, GlobalJsonPath, GlobalJson);

    public MSBuildProject WithPackageSources(IList<PackageSource> packageSources) =>
        ReferenceEquals(packageSources, PackageSources) ? this : new(Id, Sdk, Properties, packageSources, TargetFrameworks, GlobalJsonPath, GlobalJson);

    public MSBuildProject WithTargetFrameworks(IList<TargetFramework> targetFrameworks) =>
        ReferenceEquals(targetFrameworks, TargetFrameworks) ? this : new(Id, Sdk, Properties, PackageSources, targetFrameworks, GlobalJsonPath, GlobalJson);

    public MSBuildProject WithGlobalJson(string? path, string? content) =>
        path == GlobalJsonPath && content == GlobalJson ? this : new(Id, Sdk, Properties, PackageSources, TargetFrameworks, path, content);

    public void RpcSend(MSBuildProject after, RpcSendQueue q)
    {
        q.GetAndSend(after, m => m.Id);
        q.GetAndSend(after, m => m.Sdk);
        // Send map as parallel lists: keys then values
        q.GetAndSendList(after, m => (IList<string>)new List<string>(m.Properties.Keys),
            k => k,
            k => q.GetAndSend(k, x => x));
        q.GetAndSendList(after, m => (IList<PropertyValue>)new List<PropertyValue>(m.Properties.Values),
            v => v.Value,
            v => v.RpcSend(v, q));
        q.GetAndSendList(after, m => m.PackageSources,
            ps => ps.Key,
            ps => ps.RpcSend(ps, q));
        q.GetAndSendList(after, m => m.TargetFrameworks,
            tf => tf.TargetFrameworkMoniker,
            tf => tf.RpcSend(tf, q));
        q.GetAndSend(after, m => m.GlobalJsonPath);
        q.GetAndSend(after, m => m.GlobalJson);
    }

    public MSBuildProject RpcReceive(MSBuildProject before, RpcReceiveQueue q)
    {
        var id = q.ReceiveAndGet<Guid, string>(before.Id, Guid.Parse);
        var sdk = q.Receive(before.Sdk);
        // Receive parallel lists and zip into dictionary
        var beforeProps = before.Properties ?? new Dictionary<string, PropertyValue>();
        var keys = q.ReceiveList((IList<string>)new List<string>(beforeProps.Keys),
            k => q.ReceiveAndGet<string, string>(k, x => x)!);
        var values = q.ReceiveList((IList<PropertyValue>)new List<PropertyValue>(beforeProps.Values),
            v => v.RpcReceive(v, q));
        var props = new Dictionary<string, PropertyValue>();
        if (keys != null && values != null)
        {
            for (int i = 0; i < keys.Count; i++)
                props[keys[i]] = values[i];
        }
        return before
            .WithId(id)
            .WithSdk(sdk)
            .WithProperties(props)
            .WithPackageSources(q.ReceiveList(before.PackageSources,
                ps => ps.RpcReceive(ps, q))!)
            .WithTargetFrameworks(q.ReceiveList(before.TargetFrameworks,
                tf => tf.RpcReceive(tf, q))!)
            .WithGlobalJson(q.Receive(before.GlobalJsonPath), q.Receive(before.GlobalJson));
    }

    public bool Equals(MSBuildProject? other) => other is not null && Id == other.Id;
    public override bool Equals(object? obj) => Equals(obj as MSBuildProject);
    public override int GetHashCode() => Id.GetHashCode();
}

public sealed class TargetFramework : IHeavyweight, IRpcCodec<TargetFramework>
{
    public string TargetFrameworkMoniker { get; }
    public IList<PackageReference> PackageReferences { get; }

    /// <summary>
    /// The transitive closure of NuGet packages resolved for this target framework. Referenced
    /// projects are not packages and are reported in <see cref="ProjectReferences"/>.
    /// </summary>
    public IList<ResolvedPackage> ResolvedPackages { get; }

    /// <summary>The transitive closure of projects referenced for this target framework.</summary>
    public IList<ProjectReference> ProjectReferences { get; }

    public TargetFramework(
        string targetFrameworkMoniker,
        IList<PackageReference>? packageReferences = null,
        IList<ResolvedPackage>? resolvedPackages = null,
        IList<ProjectReference>? projectReferences = null)
    {
        TargetFrameworkMoniker = targetFrameworkMoniker;
        PackageReferences = packageReferences ?? [];
        ResolvedPackages = resolvedPackages ?? [];
        ProjectReferences = projectReferences ?? [];
    }

    public TargetFramework WithTargetFrameworkMoniker(string targetFrameworkMoniker) =>
        targetFrameworkMoniker == TargetFrameworkMoniker ? this : new(targetFrameworkMoniker, PackageReferences, ResolvedPackages, ProjectReferences);

    public TargetFramework WithPackageReferences(IList<PackageReference> packageReferences) =>
        ReferenceEquals(packageReferences, PackageReferences) ? this : new(TargetFrameworkMoniker, packageReferences, ResolvedPackages, ProjectReferences);

    public TargetFramework WithResolvedPackages(IList<ResolvedPackage> resolvedPackages) =>
        ReferenceEquals(resolvedPackages, ResolvedPackages) ? this : new(TargetFrameworkMoniker, PackageReferences, resolvedPackages, ProjectReferences);

    public TargetFramework WithProjectReferences(IList<ProjectReference> projectReferences) =>
        ReferenceEquals(projectReferences, ProjectReferences) ? this : new(TargetFrameworkMoniker, PackageReferences, ResolvedPackages, projectReferences);

    public void RpcSend(TargetFramework after, RpcSendQueue q)
    {
        q.GetAndSend(after, tf => tf.TargetFrameworkMoniker);
        q.GetAndSendList(after, tf => tf.PackageReferences,
            pr => pr.Include,
            pr => pr.RpcSend(pr, q));
        q.GetAndSendListAsRef(after, tf => tf.ResolvedPackages,
            rp => (object)(rp.Name + "@" + rp.ResolvedVersion),
            rp => rp.RpcSend(rp, q));
        q.GetAndSendListAsRef(after, tf => tf.ProjectReferences,
            pr => (object)pr.Include,
            pr => pr.RpcSend(pr, q));
    }

    public TargetFramework RpcReceive(TargetFramework before, RpcReceiveQueue q)
    {
        return before
            .WithTargetFrameworkMoniker(q.Receive(before.TargetFrameworkMoniker)!)
            .WithPackageReferences(q.ReceiveList(before.PackageReferences,
                pr => pr.RpcReceive(pr, q))!)
            .WithResolvedPackages(q.ReceiveList(before.ResolvedPackages,
                rp => rp.RpcReceive(rp, q))!)
            .WithProjectReferences(q.ReceiveList(before.ProjectReferences,
                pr => pr.RpcReceive(pr, q))!);
    }
}

public sealed class PackageReference : IRpcCodec<PackageReference>
{
    public string Include { get; }
    public string? RequestedVersion { get; }
    public string? ResolvedVersion { get; }

    public PackageReference(string include, string? requestedVersion = null, string? resolvedVersion = null)
    {
        Include = include;
        RequestedVersion = requestedVersion;
        ResolvedVersion = resolvedVersion;
    }

    public PackageReference WithInclude(string include) =>
        include == Include ? this : new(include, RequestedVersion, ResolvedVersion);

    public PackageReference WithRequestedVersion(string? requestedVersion) =>
        requestedVersion == RequestedVersion ? this : new(Include, requestedVersion, ResolvedVersion);

    public PackageReference WithResolvedVersion(string? resolvedVersion) =>
        resolvedVersion == ResolvedVersion ? this : new(Include, RequestedVersion, resolvedVersion);

    public void RpcSend(PackageReference after, RpcSendQueue q)
    {
        q.GetAndSend(after, pr => pr.Include);
        q.GetAndSend(after, pr => pr.RequestedVersion);
        q.GetAndSend(after, pr => pr.ResolvedVersion);
    }

    public PackageReference RpcReceive(PackageReference before, RpcReceiveQueue q)
    {
        return before
            .WithInclude(q.Receive(before.Include)!)
            .WithRequestedVersion(q.Receive(before.RequestedVersion))
            .WithResolvedVersion(q.Receive(before.ResolvedVersion));
    }
}

/// <summary>
/// A resolved NuGet package from the restore dependency graph, carrying the
/// full per-target-framework asset information from the NuGet <c>LockFile</c>. Asset lists hold
/// package-relative paths with <c>_._</c> placeholder entries stripped, so an empty list means
/// "the package provides no assets of that kind".
/// </summary>
public sealed class ResolvedPackage : IHeavyweight, IRpcCodec<ResolvedPackage>
{
    public string Name { get; }
    public string ResolvedVersion { get; }
    public IList<ResolvedPackage> Dependencies { get; }
    public int Depth { get; }

    /// <summary>
    /// Library type from the lock file. Always "package" in markers that model referenced projects
    /// as <see cref="ProjectReference"/>s; "project" only in markers built before that.
    /// </summary>
    public string Type { get; }

    /// <summary>Compile-time assemblies (lib/ref), lock file <c>compile</c> section.</summary>
    public IList<string> CompileAssemblies { get; }

    /// <summary>Runtime assemblies, lock file <c>runtime</c> section.</summary>
    public IList<string> RuntimeAssemblies { get; }

    /// <summary>.NET Framework in-box assembly names, lock file <c>frameworkAssemblies</c>.</summary>
    public IList<string> FrameworkAssemblies { get; }

    /// <summary>MSBuild props/targets imports, lock file <c>build</c> section.</summary>
    public IList<string> BuildFiles { get; }

    /// <summary>MSBuild imports for the outer multi-targeting build, lock file <c>buildMultiTargeting</c>.</summary>
    public IList<string> BuildMultiTargetingFiles { get; }

    /// <summary>PackageReference-style shared content, lock file <c>contentFiles</c> section.</summary>
    public IList<string> ContentFiles { get; }

    /// <summary>RID-specific assets, lock file <c>runtimeTargets</c> section.</summary>
    public IList<string> RuntimeTargets { get; }

    /// <summary>Satellite resource assemblies, lock file <c>resource</c> section.</summary>
    public IList<string> ResourceAssemblies { get; }

    /// <summary>Roslyn analyzer assemblies, derived from the package file list (analyzers/**.dll).</summary>
    public IList<string> AnalyzerAssemblies { get; }

    /// <summary>Package ships install.ps1/uninstall.ps1/init.ps1 (not executed under PackageReference).</summary>
    public bool HasInstallScripts { get; }

    /// <summary>Package ships XDT/.transform config transforms (not applied under PackageReference).</summary>
    public bool HasXdtTransforms { get; }

    /// <summary>Package ships a legacy content/ folder (ignored under PackageReference).</summary>
    public bool HasLegacyContentFolder { get; }

    /// <summary>Declared dependency version range per child package id, lock file <c>dependencies</c> section.</summary>
    public IDictionary<string, string> DependencyRanges { get; }

    /// <summary>
    /// The <c>url</c> of the <c>&lt;repository&gt;</c> element in the package's <c>.nuspec</c>: the source
    /// repository the package was built from. Null when the nuspec is not in the restored packages
    /// folder or declares none.
    /// </summary>
    public string? RepositoryUrl { get; }

    /// <summary>The <c>type</c> of the nuspec <c>&lt;repository&gt;</c> element, such as <c>git</c>.</summary>
    public string? RepositoryType { get; }

    /// <summary>The <c>commit</c> of the nuspec <c>&lt;repository&gt;</c> element the package was built from.</summary>
    public string? RepositoryCommit { get; }

    /// <summary>The nuspec <c>&lt;projectUrl&gt;</c>, a home page that is often but not always the source repository.</summary>
    public string? ProjectUrl { get; }

    public ResolvedPackage(
        string name,
        string resolvedVersion,
        IList<ResolvedPackage>? dependencies = null,
        int depth = 0,
        string type = "package",
        IList<string>? compileAssemblies = null,
        IList<string>? runtimeAssemblies = null,
        IList<string>? frameworkAssemblies = null,
        IList<string>? buildFiles = null,
        IList<string>? buildMultiTargetingFiles = null,
        IList<string>? contentFiles = null,
        IList<string>? runtimeTargets = null,
        IList<string>? resourceAssemblies = null,
        IList<string>? analyzerAssemblies = null,
        bool hasInstallScripts = false,
        bool hasXdtTransforms = false,
        bool hasLegacyContentFolder = false,
        IDictionary<string, string>? dependencyRanges = null,
        string? repositoryUrl = null,
        string? repositoryType = null,
        string? repositoryCommit = null,
        string? projectUrl = null)
    {
        Name = name;
        ResolvedVersion = resolvedVersion;
        Dependencies = dependencies ?? [];
        Depth = depth;
        Type = type;
        CompileAssemblies = compileAssemblies ?? [];
        RuntimeAssemblies = runtimeAssemblies ?? [];
        FrameworkAssemblies = frameworkAssemblies ?? [];
        BuildFiles = buildFiles ?? [];
        BuildMultiTargetingFiles = buildMultiTargetingFiles ?? [];
        ContentFiles = contentFiles ?? [];
        RuntimeTargets = runtimeTargets ?? [];
        ResourceAssemblies = resourceAssemblies ?? [];
        AnalyzerAssemblies = analyzerAssemblies ?? [];
        HasInstallScripts = hasInstallScripts;
        HasXdtTransforms = hasXdtTransforms;
        HasLegacyContentFolder = hasLegacyContentFolder;
        DependencyRanges = dependencyRanges ?? new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        RepositoryUrl = repositoryUrl;
        RepositoryType = repositoryType;
        RepositoryCommit = repositoryCommit;
        ProjectUrl = projectUrl;
    }

    public ResolvedPackage WithName(string name) =>
        name == Name ? this : Copy(name: name);

    public ResolvedPackage WithResolvedVersion(string resolvedVersion) =>
        resolvedVersion == ResolvedVersion ? this : Copy(resolvedVersion: resolvedVersion);

    public ResolvedPackage WithDependencies(IList<ResolvedPackage> dependencies) =>
        ReferenceEquals(dependencies, Dependencies) ? this : Copy(dependencies: dependencies);

    public ResolvedPackage WithDepth(int depth) =>
        depth == Depth ? this : Copy(depth: depth);

    public ResolvedPackage WithDependencyRanges(IDictionary<string, string> dependencyRanges) =>
        ReferenceEquals(dependencyRanges, DependencyRanges) ? this : Copy(dependencyRanges: dependencyRanges);

    private ResolvedPackage Copy(
        string? name = null,
        string? resolvedVersion = null,
        IList<ResolvedPackage>? dependencies = null,
        int? depth = null,
        IDictionary<string, string>? dependencyRanges = null) =>
        new(name ?? Name, resolvedVersion ?? ResolvedVersion, dependencies ?? Dependencies,
            depth ?? Depth, Type, CompileAssemblies, RuntimeAssemblies, FrameworkAssemblies,
            BuildFiles, BuildMultiTargetingFiles, ContentFiles, RuntimeTargets, ResourceAssemblies,
            AnalyzerAssemblies, HasInstallScripts, HasXdtTransforms, HasLegacyContentFolder,
            dependencyRanges ?? DependencyRanges,
            RepositoryUrl, RepositoryType, RepositoryCommit, ProjectUrl);

    public void RpcSend(ResolvedPackage after, RpcSendQueue q)
    {
        q.GetAndSend(after, rp => rp.Name);
        q.GetAndSend(after, rp => rp.ResolvedVersion);
        q.GetAndSendListAsRef(after, rp => rp.Dependencies,
            dep => (object)(dep.Name + "@" + dep.ResolvedVersion),
            dep => dep.RpcSend(dep, q));
        q.GetAndSend(after, rp => rp.Depth);
        q.GetAndSend(after, rp => rp.Type);
        SendStringList(q, after, rp => rp.CompileAssemblies);
        SendStringList(q, after, rp => rp.RuntimeAssemblies);
        SendStringList(q, after, rp => rp.FrameworkAssemblies);
        SendStringList(q, after, rp => rp.BuildFiles);
        SendStringList(q, after, rp => rp.BuildMultiTargetingFiles);
        SendStringList(q, after, rp => rp.ContentFiles);
        SendStringList(q, after, rp => rp.RuntimeTargets);
        SendStringList(q, after, rp => rp.ResourceAssemblies);
        SendStringList(q, after, rp => rp.AnalyzerAssemblies);
        q.GetAndSend(after, rp => rp.HasInstallScripts);
        q.GetAndSend(after, rp => rp.HasXdtTransforms);
        q.GetAndSend(after, rp => rp.HasLegacyContentFolder);
        // Send map as parallel lists: keys then values. Instances materialized by the RPC
        // layer bypass the constructor, so the dictionary can be null.
        q.GetAndSendList(after, rp => (IList<string>)(rp.DependencyRanges == null ? [] : new List<string>(rp.DependencyRanges.Keys)),
            k => k,
            k => q.GetAndSend(k, x => x));
        q.GetAndSendList(after, rp => (IList<string>)(rp.DependencyRanges == null ? [] : new List<string>(rp.DependencyRanges.Values)),
            v => v,
            v => q.GetAndSend(v, x => x));
        q.GetAndSend(after, rp => rp.RepositoryUrl);
        q.GetAndSend(after, rp => rp.RepositoryType);
        q.GetAndSend(after, rp => rp.RepositoryCommit);
        q.GetAndSend(after, rp => rp.ProjectUrl);
    }

    private static void SendStringList(RpcSendQueue q, ResolvedPackage after,
        Func<ResolvedPackage, IList<string>> selector)
    {
        q.GetAndSendList(after, selector, s => s, s => q.GetAndSend(s, x => x));
    }

    public ResolvedPackage RpcReceive(ResolvedPackage before, RpcReceiveQueue q)
    {
        var name = q.Receive(before.Name)!;
        var resolvedVersion = q.Receive(before.ResolvedVersion)!;
        var dependencies = q.ReceiveList(before.Dependencies, dep => dep.RpcReceive(dep, q))!;
        var depth = q.ReceiveAndGet<int, int>(before.Depth, x => x);
        var type = q.Receive(before.Type)!;
        var compile = ReceiveStringList(q, before.CompileAssemblies);
        var runtime = ReceiveStringList(q, before.RuntimeAssemblies);
        var frameworkAssemblies = ReceiveStringList(q, before.FrameworkAssemblies);
        var buildFiles = ReceiveStringList(q, before.BuildFiles);
        var buildMultiTargeting = ReceiveStringList(q, before.BuildMultiTargetingFiles);
        var contentFiles = ReceiveStringList(q, before.ContentFiles);
        var runtimeTargets = ReceiveStringList(q, before.RuntimeTargets);
        var resourceAssemblies = ReceiveStringList(q, before.ResourceAssemblies);
        var analyzerAssemblies = ReceiveStringList(q, before.AnalyzerAssemblies);
        var hasInstallScripts = q.ReceiveAndGet<bool, bool>(before.HasInstallScripts, x => x);
        var hasXdtTransforms = q.ReceiveAndGet<bool, bool>(before.HasXdtTransforms, x => x);
        var hasLegacyContentFolder = q.ReceiveAndGet<bool, bool>(before.HasLegacyContentFolder, x => x);
        // Receive parallel lists and zip into dictionary. The before instance can be an
        // RPC-materialized skeleton whose dictionary is null.
        var beforeRanges = before.DependencyRanges ?? new Dictionary<string, string>();
        var rangeKeys = ReceiveStringList(q, new List<string>(beforeRanges.Keys));
        var rangeValues = ReceiveStringList(q, new List<string>(beforeRanges.Values));
        var dependencyRanges = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        for (var i = 0; i < rangeKeys.Count && i < rangeValues.Count; i++)
        {
            dependencyRanges[rangeKeys[i]] = rangeValues[i];
        }
        var repositoryUrl = q.Receive(before.RepositoryUrl);
        var repositoryType = q.Receive(before.RepositoryType);
        var repositoryCommit = q.Receive(before.RepositoryCommit);
        var projectUrl = q.Receive(before.ProjectUrl);
        return new ResolvedPackage(name, resolvedVersion, dependencies, depth, type,
            compile, runtime, frameworkAssemblies, buildFiles, buildMultiTargeting, contentFiles,
            runtimeTargets, resourceAssemblies, analyzerAssemblies,
            hasInstallScripts, hasXdtTransforms, hasLegacyContentFolder, dependencyRanges,
            repositoryUrl, repositoryType, repositoryCommit, projectUrl);
    }

    private static IList<string> ReceiveStringList(RpcReceiveQueue q, IList<string> before)
    {
        return q.ReceiveList(before, s => q.ReceiveAndGet<string, string>(s, x => x)!)!;
    }
}

/// <summary>
/// A project-to-project reference from the restore dependency graph. A referenced project is
/// compiled from source alongside this one rather than consumed as a NuGet package, so it is
/// modelled as its own kind of graph node with edges to the packages and further projects it
/// brings in.
/// </summary>
public sealed class ProjectReference : IRpcCodec<ProjectReference>
{
    /// <summary>Path to the referenced project file, relative to the referencing project's directory.</summary>
    public string Include { get; }

    /// <summary>The referenced project's name in the restore graph, which is its assembly name.</summary>
    public string? Name { get; }

    /// <summary>
    /// Shortest distance from the project owning this marker: 0 for a project it references
    /// directly, higher for one reached only through another project reference.
    /// </summary>
    public int Depth { get; }

    /// <summary>Projects this one references in turn.</summary>
    public IList<ProjectReference> ProjectReferences { get; }

    /// <summary>
    /// NuGet packages this project depends on directly. Instances are shared with the owning
    /// <see cref="TargetFramework.ResolvedPackages"/>.
    /// </summary>
    public IList<ResolvedPackage> ResolvedPackages { get; }

    public ProjectReference(
        string include,
        string? name = null,
        int depth = 0,
        IList<ProjectReference>? projectReferences = null,
        IList<ResolvedPackage>? resolvedPackages = null)
    {
        Include = include;
        Name = name;
        Depth = depth;
        ProjectReferences = projectReferences ?? [];
        ResolvedPackages = resolvedPackages ?? [];
    }

    public ProjectReference WithInclude(string include) =>
        include == Include ? this : new(include, Name, Depth, ProjectReferences, ResolvedPackages);

    public ProjectReference WithName(string? name) =>
        name == Name ? this : new(Include, name, Depth, ProjectReferences, ResolvedPackages);

    public ProjectReference WithDepth(int depth) =>
        depth == Depth ? this : new(Include, Name, depth, ProjectReferences, ResolvedPackages);

    public ProjectReference WithProjectReferences(IList<ProjectReference> projectReferences) =>
        ReferenceEquals(projectReferences, ProjectReferences) ? this : new(Include, Name, Depth, projectReferences, ResolvedPackages);

    public ProjectReference WithResolvedPackages(IList<ResolvedPackage> resolvedPackages) =>
        ReferenceEquals(resolvedPackages, ResolvedPackages) ? this : new(Include, Name, Depth, ProjectReferences, resolvedPackages);

    public void RpcSend(ProjectReference after, RpcSendQueue q)
    {
        q.GetAndSend(after, pr => pr.Include);
        q.GetAndSend(after, pr => pr.Name);
        q.GetAndSend(after, pr => pr.Depth);
        q.GetAndSendListAsRef(after, pr => pr.ProjectReferences,
            pr => (object)pr.Include,
            pr => pr.RpcSend(pr, q));
        q.GetAndSendListAsRef(after, pr => pr.ResolvedPackages,
            rp => (object)(rp.Name + "@" + rp.ResolvedVersion),
            rp => rp.RpcSend(rp, q));
    }

    public ProjectReference RpcReceive(ProjectReference before, RpcReceiveQueue q)
    {
        return before
            .WithInclude(q.Receive(before.Include)!)
            .WithName(q.Receive(before.Name))
            .WithDepth(q.ReceiveAndGet<int, int>(before.Depth, x => x))
            .WithProjectReferences(q.ReceiveList(before.ProjectReferences,
                pr => pr.RpcReceive(pr, q))!)
            .WithResolvedPackages(q.ReceiveList(before.ResolvedPackages,
                rp => rp.RpcReceive(rp, q))!);
    }
}

public sealed class PropertyValue : IRpcCodec<PropertyValue>
{
    public string Value { get; }
    public string? DefinedIn { get; }

    public PropertyValue(string value, string? definedIn = null)
    {
        Value = value;
        DefinedIn = definedIn;
    }

    public PropertyValue WithValue(string value) =>
        value == Value ? this : new(value, DefinedIn);

    public PropertyValue WithDefinedIn(string? definedIn) =>
        definedIn == DefinedIn ? this : new(Value, definedIn);

    public void RpcSend(PropertyValue after, RpcSendQueue q)
    {
        q.GetAndSend(after, pv => pv.Value);
        q.GetAndSend(after, pv => pv.DefinedIn);
    }

    public PropertyValue RpcReceive(PropertyValue before, RpcReceiveQueue q)
    {
        return before
            .WithValue(q.Receive(before.Value)!)
            .WithDefinedIn(q.Receive(before.DefinedIn));
    }
}

public sealed class PackageSource : IRpcCodec<PackageSource>
{
    public string Key { get; }
    public string Url { get; }

    public PackageSource(string key, string url)
    {
        Key = key;
        Url = url;
    }

    public PackageSource WithKey(string key) =>
        key == Key ? this : new(key, Url);

    public PackageSource WithUrl(string url) =>
        url == Url ? this : new(Key, url);

    public void RpcSend(PackageSource after, RpcSendQueue q)
    {
        q.GetAndSend(after, ps => ps.Key);
        q.GetAndSend(after, ps => ps.Url);
    }

    public PackageSource RpcReceive(PackageSource before, RpcReceiveQueue q)
    {
        return before
            .WithKey(q.Receive(before.Key)!)
            .WithUrl(q.Receive(before.Url)!);
    }
}
