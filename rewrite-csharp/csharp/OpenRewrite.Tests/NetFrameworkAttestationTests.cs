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
using OpenRewrite.CSharp;
using OpenRewrite.CSharp.NuGet;

namespace OpenRewrite.Tests;

/// <summary>
/// .NET Framework projects have no reference assemblies on a machine without a targeting pack
/// (any Linux or macOS build agent), so <see cref="SolutionParser"/> provisions them. Without
/// them MSBuild resolves no references at all — not even mscorlib — and every source file is
/// parsed without type attestation. <c>FrameworkPathOverride</c> is cleared for the duration
/// because a developer machine may export it as a workaround for this very problem.
/// </summary>
[Collection(ProcessEnvironmentCollection.Name)]
public class NetFrameworkAttestationTests : IDisposable
{
    private readonly string _tempDir;
    private readonly string? _frameworkPathOverride;
    private readonly string? _referenceAssemblies;

    public NetFrameworkAttestationTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "NetFxTests_" + Guid.NewGuid().ToString("N")[..8]);
        Directory.CreateDirectory(_tempDir);

        _frameworkPathOverride = Environment.GetEnvironmentVariable("FrameworkPathOverride");
        Environment.SetEnvironmentVariable("FrameworkPathOverride", null);
        _referenceAssemblies = Environment.GetEnvironmentVariable(
            SolutionRestore.ReferenceAssembliesEnvironmentVariable);
    }

    public void Dispose()
    {
        Environment.SetEnvironmentVariable("FrameworkPathOverride", _frameworkPathOverride);
        Environment.SetEnvironmentVariable(
            SolutionRestore.ReferenceAssembliesEnvironmentVariable, _referenceAssemblies);
        try { Directory.Delete(_tempDir, true); }
        catch { /* best effort cleanup */ }
    }

    [Fact]
    public async Task ClassicProjectResolvesFrameworkReferenceAssemblies()
    {
        WriteFile("Legacy.csproj", ClassicProject("v4.8", "Legacy.cs"));
        WriteFile("Legacy.cs", SourceUsingFrameworkTypes("Legacy"));

        await AssertFrameworkTypesResolve("Legacy.csproj");
    }

    /// <summary>
    /// NuGet writes this check into a project with a package that takes part in its build. It failed the build before
    /// MSBuild looked for any reference.
    /// </summary>
    [Fact]
    public async Task ClassicProjectThatFailsItsOwnCheckResolvesFrameworkReferenceAssemblies()
    {
        WriteFile("Legacy.csproj", ClassicProject("v4.8", "Legacy.cs", more: FailingCheck));
        WriteFile("Legacy.cs", SourceUsingFrameworkTypes("Legacy"));

        await AssertFrameworkTypesResolve("Legacy.csproj");
    }

    /// <summary>Windows finds these targets, and Linux doesn't.</summary>
    [Fact]
    public async Task ClassicProjectImportingItsTargetsInOtherCapitalsResolvesFrameworkReferenceAssemblies()
    {
        WriteFile("Legacy.csproj", ClassicProject("v4.8", "Legacy.cs", @"$(MSBuildBinPath)\Microsoft.CSHARP.Targets"));
        WriteFile("Legacy.cs", SourceUsingFrameworkTypes("Legacy"));

        await AssertFrameworkTypesResolve("Legacy.csproj");
    }

    /// <summary>A portable class library names none of the assemblies it uses, and its targets come with Visual Studio.</summary>
    [Fact]
    public async Task PortableClassLibraryResolvesFrameworkReferenceAssemblies()
    {
        WriteFile("Portable.csproj", """
            <Project ToolsVersion="12.0" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
              <PropertyGroup>
                <TargetFrameworkVersion>v4.8</TargetFrameworkVersion>
                <TargetFrameworkProfile>Profile7</TargetFrameworkProfile>
              </PropertyGroup>
              <ItemGroup>
                <Compile Include="Portable.cs" />
              </ItemGroup>
              <Import Project="$(MSBuildExtensionsPath32)\Microsoft\Portable\$(TargetFrameworkVersion)\Microsoft.Portable.CSharp.targets" />
            </Project>
            """);
        WriteFile("Portable.cs", SourceUsingFrameworkTypes("Portable"));

        await AssertFrameworkTypesResolve("Portable.csproj");
    }

    [Fact]
    public async Task ClassicProjectsThatFailTheirOwnChecksResolveEachOther()
    {
        WriteFile("Lib/Lib.csproj", ClassicProject("v4.8", "Lib.cs", more: FailingCheck));
        WriteFile("Lib/Lib.cs", "namespace Lib { public class Named { public string Name; } }");
        WriteFile("App/App.csproj", ClassicProject("v4.8", "App.cs", more: FailingCheck + """
            <ItemGroup>
              <ProjectReference Include="..\Lib\Lib.csproj" />
            </ItemGroup>
            """));
        WriteFile("App/App.cs", "namespace App { public class Named : Lib.Named { public int Length => Name.Length; } }");
        WriteFile("All.sln", """
            Microsoft Visual Studio Solution File, Format Version 12.00
            Project("{FAE04EC0-301F-11D3-BF4B-00C04F79EFBC}") = "App", "App\App.csproj", "{00000000-0000-0000-0000-000000000001}"
            EndProject
            Project("{FAE04EC0-301F-11D3-BF4B-00C04F79EFBC}") = "Lib", "Lib\Lib.csproj", "{00000000-0000-0000-0000-000000000002}"
            EndProject
            """);

        var solution = await new SolutionParser().LoadAsync(Path.Combine(_tempDir, "All.sln"));

        Assert.Equal(["App", "Lib"], solution.Projects.Select(p => p.Name).Order());
        foreach (var project in solution.Projects)
            Assert.Empty(await UnresolvedNames(project));
    }

    [Fact]
    public async Task SolutionInAFolderBesideItsProjectsResolvesFrameworkReferenceAssemblies()
    {
        WriteFile("src/Legacy.csproj", ClassicProject("v4.8", "Legacy.cs"));
        WriteFile("src/Legacy.cs", SourceUsingFrameworkTypes("Legacy"));
        WriteFile("build/All.sln", """
            Microsoft Visual Studio Solution File, Format Version 12.00
            Project("{FAE04EC0-301F-11D3-BF4B-00C04F79EFBC}") = "Legacy", "..\src\Legacy.csproj", "{00000000-0000-0000-0000-000000000001}"
            EndProject
            """);

        await AssertFrameworkTypesResolve("build/All.sln");
    }

    /// <summary>A path in a project file is written on Windows, where capitals don't count.</summary>
    [Fact]
    public async Task ClassicProjectThatFailsItsOwnCheckResolvesItsPackages()
    {
        var package = Path.Combine(_tempDir, "packages", "xunit.assert.2.9.3", "lib");
        Directory.CreateDirectory(package);
        File.Copy(typeof(Assert).Assembly.Location, Path.Combine(package, "xunit.assert.dll"));
        WriteFile("Legacy.csproj", ClassicProject("v4.8", "Legacy.cs", more: FailingCheck + """
            <ItemGroup>
              <Reference Include="xunit.assert, Version=2.9.3.0, Culture=neutral">
                <HintPath>$(MSBuildProjectDirectory)\Packages\XUnit.Assert.2.9.3\Lib\xunit.assert.dll</HintPath>
              </Reference>
            </ItemGroup>
            """));
        WriteFile("Legacy.cs", SourceUsingFrameworkTypes("Legacy"));

        var solution = await new SolutionParser().LoadAsync(Path.Combine(_tempDir, "Legacy.csproj"));

        var compilation = await Assert.Single(solution.Projects).GetCompilationAsync();
        Assert.NotNull(compilation!.GetTypeByMetadataName("Xunit.Assert"));
    }

    /// <summary>
    /// What is read off a project file MSBuild can't build is what MSBuild finds for one it can, and the assemblies
    /// packages built for .NET Standard need, which MSBuild adds only where there is such a package.
    /// </summary>
    [Fact]
    public async Task ClassicProjectFileSaysWhatMSBuildFinds()
    {
        WriteFile("Legacy.csproj", ClassicProject("v4.8", "Legacy.cs"));
        WriteFile("Legacy.cs", SourceUsingFrameworkTypes("Legacy"));
        var projectPath = Path.Combine(_tempDir, "Legacy.csproj");

        var built = Assert.Single((await new SolutionParser().LoadAsync(projectPath)).Projects);
        var assets = await SolutionRestore.RestoreNetFrameworkBuildAssetsAsync(["v4.8"], CancellationToken.None);
        var read = OpenRewrite.CSharp.ClassicProject.Read(projectPath, assets.ReferenceAssemblyRoots,
            new Dictionary<string, string>());

        Assert.NotNull(read);
        Assert.Equal(
            built.MetadataReferences.Select(r => Path.GetFileName(r.Display)).Order(),
            read.References.Where(r => !r.Contains("Facades")).Select(Path.GetFileName).Order());
        Assert.Empty(read.MissingReferences);
        Assert.Equal(["Legacy.cs"], read.Sources.Select(Path.GetFileName));
        Assert.Equal(built.AssemblyName, read.AssemblyName);
        var options = Assert.IsType<Microsoft.CodeAnalysis.CSharp.CSharpParseOptions>(built.ParseOptions);
        Assert.Equal(options.LanguageVersion, read.ParseOptions.LanguageVersion);
        Assert.Equal(options.PreprocessorSymbolNames, read.ParseOptions.PreprocessorSymbolNames);
    }

    /// <summary>.NET Framework's assemblies aren't those of the platforms whose projects import other targets.</summary>
    [Theory]
    [InlineData(@"$(MSBuildExtensionsPath32)\Microsoft\Silverlight\$(SilverlightVersion)\Microsoft.Silverlight.CSharp.targets")]
    [InlineData(@"$(MSBuildExtensionsPath)\Xamarin\Android\Xamarin.Android.CSharp.targets")]
    public async Task ClassicProjectsOfOtherPlatformsAreNotReadAsNetFrameworks(string targets)
    {
        WriteFile("Other.csproj", ClassicProject("v4.8", "Other.cs", targets));
        var assets = await SolutionRestore.RestoreNetFrameworkBuildAssetsAsync(["v4.8"], CancellationToken.None);

        Assert.Null(OpenRewrite.CSharp.ClassicProject.Read(Path.Combine(_tempDir, "Other.csproj"),
            assets.ReferenceAssemblyRoots, new Dictionary<string, string>()));
    }

    [Fact]
    public async Task SdkStyleProjectResolvesFrameworkReferenceAssemblies()
    {
        WriteFile("Sdk48.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net48</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Doc.cs", SourceUsingFrameworkTypes("Sdk48"));

        await AssertFrameworkTypesResolve("Sdk48.csproj");
    }

    /// <summary>
    /// A target framework version other than the one whose package happens to be restored used
    /// to resolve nothing, because a single <c>TargetFrameworkRootPath</c> only covers the one
    /// version underneath it. The sibling project on a later version is what forces v4.7.2 to
    /// resolve through the fallback search paths, and the linked root stands in for the v4.7.2
    /// package so the test downloads nothing.
    /// </summary>
    [Fact]
    public async Task ProjectTargetingAnEarlierFrameworkVersionResolves()
    {
        WriteFile("Old.csproj", ClassicProject("v4.7.2", "Old.cs"));
        WriteFile("Old.cs", SourceUsingFrameworkTypes("Old"));
        WriteFile("newer/Newer.csproj", ClassicProject("v4.8", "Newer.cs"));
        WriteFile("newer/Newer.cs", SourceUsingFrameworkTypes("Newer"));

        Environment.SetEnvironmentVariable(
            SolutionRestore.ReferenceAssembliesEnvironmentVariable, await LinkedReferenceAssemblies("v4.7.2"));

        await AssertFrameworkTypesResolve("Old.csproj");
    }

    /// <summary>
    /// Machines that cannot reach the reference assembly packages can point at a directory
    /// holding them instead. The versions here have no package on nuget.org, so they can only
    /// be resolved from the configured directory.
    /// </summary>
    [Fact]
    public async Task PreProvisionedReferenceAssembliesAreUsed()
    {
        var root = await LinkedReferenceAssemblies("v4.3");
        Environment.SetEnvironmentVariable(SolutionRestore.ReferenceAssembliesEnvironmentVariable, root);

        var assets = await SolutionRestore.RestoreNetFrameworkBuildAssetsAsync(["v4.3"], CancellationToken.None);

        Assert.Equal(root, assets.ReferenceAssemblyRoots[0]);
        Assert.Empty(assets.MissingVersions);
    }

    [Fact]
    public async Task UnobtainableReferenceAssembliesAreReportedAsMissing()
    {
        var assets = await SolutionRestore.RestoreNetFrameworkBuildAssetsAsync(["v3.9"], CancellationToken.None);

        Assert.Equal(["v3.9"], assets.MissingVersions);
        Assert.DoesNotContain(assets.ReferenceAssemblyRoots,
            root => Directory.Exists(Path.Combine(root, ".NETFramework", "v3.9")));
    }

    /// <summary>
    /// The reference assembly search paths are handed to restore-graph generation as one
    /// <c>;</c>-separated property, so a list-valued global property has to reach MSBuild whole:
    /// a separator taken as anything but a list separator loses the graph, and with it dependency
    /// attestation.
    /// </summary>
    [Fact]
    public void ListValuedGlobalPropertiesReachTheRestoreGraph()
    {
        WriteFile("Legacy.csproj", ClassicProject("v4.8", "Legacy.cs"));
        WriteFile("Legacy.cs", SourceUsingFrameworkTypes("Legacy"));

        var properties = new Dictionary<string, string>
        {
            ["TargetFrameworkFallbackSearchPaths"] = "/first/root;/second/root",
        };

        Assert.NotNull(NuGetResolver.CreateDependencyGraphSpec(
            Path.Combine(_tempDir, "Legacy.csproj"), properties));
    }

    [Theory]
    [InlineData("net48", "v4.8")]
    [InlineData("net472", "v4.7.2")]
    [InlineData("net35", "v3.5")]
    [InlineData("net403", "v4.0.3")]
    public void SdkStyleFrameworkMonikersAreDetected(string moniker, string expectedVersion)
    {
        WriteFile("Sdk.csproj", $"""
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>{moniker}</TargetFramework>
              </PropertyGroup>
            </Project>
            """);

        Assert.Equal(new[] { expectedVersion },
            SolutionParser.DetectNetFrameworkVersions(Path.Combine(_tempDir, "Sdk.csproj")));
    }

    [Theory]
    [InlineData("net10.0")]
    [InlineData("netstandard2.0")]
    [InlineData("netcoreapp3.1")]
    public void ModernTargetFrameworksAreNotDetected(string moniker)
    {
        WriteFile("Sdk.csproj", $"""
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>{moniker}</TargetFramework>
              </PropertyGroup>
            </Project>
            """);

        Assert.Empty(SolutionParser.DetectNetFrameworkVersions(Path.Combine(_tempDir, "Sdk.csproj")));
    }

    [Fact]
    public void EveryTargetedFrameworkVersionIsDetectedHighestFirst()
    {
        WriteFile("src/Legacy/Legacy.csproj", ClassicProject("v4.6.1", "Legacy.cs"));
        WriteFile("src/Multi/Multi.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFrameworks>net48;net10.0</TargetFrameworks>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("src/Desktop/Desktop.vbproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net472</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Everything.sln", "");

        Assert.Equal(new[] { "v4.8", "v4.7.2", "v4.6.1" },
            SolutionParser.DetectNetFrameworkVersions(Path.Combine(_tempDir, "Everything.sln")));
    }

    /// <summary>
    /// A packages.config project's HintPaths and package imports name the solution-level
    /// <c>packages/</c> folder, which NuGet places beside the solution, not beside the project.
    /// Loading the project on its own must still materialize the packages there, or neither
    /// MSBuild nor the project file finds the assemblies the packages bring.
    /// </summary>
    [Fact]
    public async Task PackagesConfigProjectInSubfolderResolvesPackagesFromSolutionLevelFolder()
    {
        WriteFile("Tests/packages.config", """
            <?xml version="1.0" encoding="utf-8"?>
            <packages>
              <package id="NUnit" version="3.13.3" targetFramework="net48" />
            </packages>
            """);
        WriteFile("Tests/Tests.csproj", ClassicProject("v4.8", "T.cs", more: """
            <ItemGroup>
              <Reference Include="nunit.framework">
                <HintPath>..\packages\NUnit.3.13.3\lib\net45\nunit.framework.dll</HintPath>
              </Reference>
            </ItemGroup>
            <Import Project="..\packages\NUnit.3.13.3\build\NUnit.props" Condition="Exists('..\packages\NUnit.3.13.3\build\NUnit.props')" />
            <Target Name="EnsureNuGetPackageBuildImports" BeforeTargets="PrepareForBuild">
              <Error Condition="!Exists('..\packages\NUnit.3.13.3\build\NUnit.props')" Text="Missing NUnit.props" />
            </Target>
            """));
        WriteFile("Tests/T.cs", """
            using NUnit.Framework;

            namespace Tests
            {
                public class T
                {
                    [Test]
                    public void Run() { }
                }
            }
            """);

        var compilation = await AssertFrameworkTypesResolve("Tests/Tests.csproj");

        Assert.NotNull(compilation.GetTypeByMetadataName("NUnit.Framework.TestAttribute"));
        Assert.True(Directory.Exists(Path.Combine(_tempDir, "packages", "NUnit.3.13.3")));
        Assert.False(Directory.Exists(Path.Combine(_tempDir, "Tests", "packages")));
    }

    private async Task<Microsoft.CodeAnalysis.Compilation> AssertFrameworkTypesResolve(string projectFileName)
    {
        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(Path.Combine(_tempDir, projectFileName));

        var project = Assert.Single(solution.Projects);
        var compilation = await project.GetCompilationAsync();
        Assert.NotNull(compilation);

        Assert.NotNull(compilation.GetTypeByMetadataName("System.String"));
        Assert.NotNull(compilation.GetTypeByMetadataName("System.Xml.XmlDocument"));
        Assert.Empty(await UnresolvedNames(project));
        return compilation;
    }

    private static async Task<IReadOnlyList<string>> UnresolvedNames(Microsoft.CodeAnalysis.Project project) =>
        (await project.GetCompilationAsync())!.GetDiagnostics()
            .Where(d => d.Severity == Microsoft.CodeAnalysis.DiagnosticSeverity.Error &&
                        (d.Id == "CS0246" || d.Id == "CS0234" || d.Id == "CS0518" || d.Id == "CS0012"))
            .Select(d => d.ToString())
            .ToList();

    /// <summary>
    /// A reference assembly root offering <paramref name="version"/>, backed by the restored
    /// net48 reference assemblies — symlinked, or copied where a platform needs elevation to
    /// link a directory.
    /// </summary>
    private async Task<string> LinkedReferenceAssemblies(string version)
    {
        var assets = await SolutionRestore.RestoreNetFrameworkBuildAssetsAsync(["v4.8"], CancellationToken.None);
        var net48 = assets.ReferenceAssemblyRoots
            .Select(root => Path.Combine(root, ".NETFramework", "v4.8"))
            .FirstOrDefault(Directory.Exists);
        Assert.NotNull(net48);

        var linked = Path.Combine(_tempDir, "refs");
        var versionDir = Path.Combine(linked, ".NETFramework", version);
        Directory.CreateDirectory(Path.Combine(linked, ".NETFramework"));
        try
        {
            Directory.CreateSymbolicLink(versionDir, net48);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            Directory.CreateDirectory(versionDir);
            foreach (var assembly in new[] { "mscorlib.dll", "System.dll", "System.Core.dll", "System.Xml.dll" })
            {
                var source = Path.Combine(net48, assembly);
                if (File.Exists(source))
                    File.Copy(source, Path.Combine(versionDir, assembly));
            }
        }
        return linked;
    }

    private const string FailingCheck = """
        <Target Name="EnsureNuGetPackageBuildImports" BeforeTargets="PrepareForBuild">
          <Error Condition="!Exists('$(SolutionDir)\.nuget\NuGet.targets')" Text="NuGet.targets is missing." />
        </Target>
        """;

    private static string ClassicProject(string targetFrameworkVersion, string sourceFile,
        string targets = @"$(MSBuildToolsPath)\Microsoft.CSharp.targets", string more = "") => $$"""
        <?xml version="1.0" encoding="utf-8"?>
        <Project ToolsVersion="15.0" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
          <Import Project="$(MSBuildExtensionsPath)\$(MSBuildToolsVersion)\Microsoft.Common.props" Condition="Exists('$(MSBuildExtensionsPath)\$(MSBuildToolsVersion)\Microsoft.Common.props')" />
          <PropertyGroup>
            <Configuration Condition=" '$(Configuration)' == '' ">Debug</Configuration>
            <Platform Condition=" '$(Platform)' == '' ">AnyCPU</Platform>
            <ProjectGuid>{8F1A0B2C-3D4E-4F5A-9B8C-7D6E5F4A3B2C}</ProjectGuid>
            <OutputType>Library</OutputType>
            <TargetFrameworkVersion>{{targetFrameworkVersion}}</TargetFrameworkVersion>
          </PropertyGroup>
          <ItemGroup>
            <Reference Include="System" />
            <Reference Include="System.Xml" />
          </ItemGroup>
          <ItemGroup>
            <Compile Include="{{sourceFile}}" />
          </ItemGroup>
          <Import Project="{{targets}}" />
          {{more}}
        </Project>
        """;

    private static string SourceUsingFrameworkTypes(string ns) => $$"""
        using System.Xml;

        namespace {{ns}}
        {
            public class Doc
            {
                public string Load(XmlDocument doc) => doc.OuterXml;
            }
        }
        """;

    private void WriteFile(string relativePath, string content)
    {
        var fullPath = Path.Combine(_tempDir, relativePath);
        Directory.CreateDirectory(Path.GetDirectoryName(fullPath)!);
        File.WriteAllText(fullPath, content);
    }
}
