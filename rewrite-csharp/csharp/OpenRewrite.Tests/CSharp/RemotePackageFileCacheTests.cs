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
using NuGet.Configuration;
using NuGet.Packaging;
using NuGet.ProjectModel;
using NuGet.Versioning;
using OpenRewrite.CSharp.NuGet;

namespace OpenRewrite.Tests.CSharp;

public class RemotePackageFileCacheTests
{
    // Multi-targeting, build and analyzer assets, a framework without compile assets, and a .NET Standard 1.x graph
    // with runtime.json packages.
    private const string Project = """
        <Project Sdk="Microsoft.NET.Sdk">
          <PropertyGroup>
            <TargetFrameworks>net8.0;net10.0;netstandard1.3</TargetFrameworks>
            <RestorePackagesPath>$(PackagesPath)</RestorePackagesPath>
          </PropertyGroup>
          <ItemGroup>
            <PackageReference Include="Newtonsoft.Json" Version="13.0.3" />
            <PackageReference Include="System.Net.Http" Version="4.3.0" />
            <PackageReference Include="Microsoft.AspNetCore.OpenApi" Version="10.0.9" Condition="'$(TargetFramework)' != 'netstandard1.3'" />
            <PackageReference Include="Microsoft.CodeAnalysis.NetAnalyzers" Version="9.0.0" PrivateAssets="all" />
          </ItemGroup>
        </Project>
        """;

    [Fact]
    public void ARestoreFromFeedMetadataMatchesARestoreOfDownloadedPackages()
    {
        var root = Directory.CreateTempSubdirectory("remote-package-cache-").FullName;
        try
        {
            File.WriteAllText(Path.Combine(root, "App.csproj"), Project);
            var downloaded = Restore(root, Path.Combine(root, "downloaded"), readFromFeeds: false);
            var remote = Path.Combine(root, "remote");
            var read = Restore(root, remote, readFromFeeds: true);

            Assert.True(downloaded.Libraries.Count > 40, $"{downloaded.Libraries.Count} libraries");
            Assert.Contains(downloaded.Libraries, l => l.Files.Contains("runtime.json"));
            Assert.Contains(downloaded.Targets.SelectMany(t => t.Libraries), l => l.Build.Count > 0);
            Assert.Contains(downloaded.Targets.SelectMany(t => t.Libraries), l => l.RuntimeTargets.Count > 0);
            Assert.Equal(Describe(downloaded), Describe(read));
            // Nothing is installed: no package, metadata or hash file, not even a folder, so a later restore downloads as usual.
            Assert.Empty(Directory.EnumerateFileSystemEntries(remote, "*", SearchOption.AllDirectories));
        }
        finally
        {
            Directory.Delete(root, true);
        }
    }

    [Fact]
    public void APackageNoFeedCouldServeIsReadAgainByALaterCache()
    {
        var root = Directory.CreateTempSubdirectory("remote-package-cache-").FullName;
        try
        {
            const string id = "Humanizer.Core";
            var version = NuGetVersion.Parse("2.14.1");
            var hash = new VersionFolderPathResolver(root).GetHashPath(id, version);
            var dead = new RemotePackageFileCache(root, [new PackageSource("http://127.0.0.1:1/v3/index.json")], NuGetResolver.Logger);
            Assert.False(dead.Sha512Exists(hash));

            var live = new RemotePackageFileCache(root, [new PackageSource("https://api.nuget.org/v3/index.json")], NuGetResolver.Logger);
            Assert.True(live.Sha512Exists(hash));
        }
        finally
        {
            Directory.Delete(root, true);
        }
    }

    private static LockFile Restore(string root, string packagesPath, bool readFromFeeds)
    {
        Directory.CreateDirectory(packagesPath);
        var spec = NuGetResolver.CreateDependencyGraphSpec(Path.Combine(root, "App.csproj"),
            new Dictionary<string, string> { ["PackagesPath"] = packagesPath })!;
        var locks = NuGetResolver.RestoreAsync(spec, commit: false, readPackagesFromFeeds: readFromFeeds, CancellationToken.None)
            .GetAwaiter().GetResult();
        return Assert.Single(locks).Value;
    }

    /// <summary>Everything a restore decides, without the paths and hashes of where the packages are.</summary>
    private static string Describe(LockFile lockFile)
    {
        static string Items(string name, IEnumerable<LockFileItem> items) =>
            name + "=" + string.Join(",", items.Select(i => i.Path + "{" + string.Join(";", i.Properties.OrderBy(p => p.Key).Select(p => p.Key + ":" + p.Value)) + "}").Order(StringComparer.Ordinal));
        var lines = new List<string>();
        foreach (var target in lockFile.Targets)
        foreach (var library in target.Libraries.OrderBy(l => l.Name, StringComparer.OrdinalIgnoreCase))
            lines.Add(string.Join(" ", target.Name, library.Name, library.Version, library.Type,
                Items("compile", library.CompileTimeAssemblies), Items("runtime", library.RuntimeAssemblies),
                Items("resource", library.ResourceAssemblies), Items("native", library.NativeLibraries),
                Items("build", library.Build), Items("buildMulti", library.BuildMultiTargeting),
                Items("content", library.ContentFiles), Items("runtimeTargets", library.RuntimeTargets),
                Items("tools", library.ToolsAssemblies), Items("embed", library.EmbedAssemblies),
                "frameworkAssemblies=" + string.Join(",", library.FrameworkAssemblies.Order(StringComparer.Ordinal)),
                "frameworkReferences=" + string.Join(",", library.FrameworkReferences.Order(StringComparer.Ordinal)),
                "dependencies=" + string.Join(",", library.Dependencies.Select(d => d.Id + d.VersionRange).Order(StringComparer.Ordinal))));
        foreach (var library in lockFile.Libraries.OrderBy(l => l.Name, StringComparer.OrdinalIgnoreCase))
            lines.Add(string.Join(" ", "library", library.Name, library.Version, library.Type, library.HasTools,
                string.Join(",", library.Files.Order(StringComparer.Ordinal))));
        foreach (var message in lockFile.LogMessages.OrderBy(m => m.Code).ThenBy(m => m.Message, StringComparer.Ordinal))
            lines.Add(string.Join(" ", "log", message.Code, message.Level, message.LibraryId, message.Message));
        return string.Join("\n", lines);
    }
}
