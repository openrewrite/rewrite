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
using NuGet.Common;
using NuGet.Configuration;
using NuGet.Frameworks;
using NuGet.Packaging;
using NuGet.Packaging.Core;
using NuGet.Packaging.Signing;
using NuGet.Protocol.Core.Types;
using NuGet.Versioning;
using OpenRewrite.CSharp;

namespace OpenRewrite.Tests.CSharp;

public class PackageGraphWalkTests
{
    [Fact]
    public async Task PackagesInTheGlobalPackagesFolderAreNotLookedUpOnTheFeeds()
    {
        var root = Directory.CreateTempSubdirectory("package-graph-walk-").FullName;
        try
        {
            var packages = Path.Combine(root, "packages");
            await Install(packages, "Local.App", "1.0.0", ("Local.Lib", "[1.0.0, )"));
            await Install(packages, "Local.Lib", "1.0.0");
            File.WriteAllText(Path.Combine(root, "NuGet.Config"), $"""
                <configuration>
                  <config><add key="globalPackagesFolder" value="{packages}" /></config>
                  <packageSources>
                    <clear />
                    <add key="unreachable" value="https://127.0.0.1:1/v3/index.json" />
                  </packageSources>
                </configuration>
                """);

            using var walk = new PackageGraphWalk(Settings.LoadDefaultSettings(root));
            var graph = await walk.WalkAsync(NuGetFramework.Parse("net10.0"),
                [new WalkRoot("Local.App", VersionRange.Parse("1.0.0"), WalkRootKind.Direct)], CancellationToken.None);

            Assert.Equal("1.0.0", graph.Selected["Local.App"].ToNormalizedString());
            Assert.Equal("1.0.0", graph.Selected["Local.Lib"].ToNormalizedString());
            Assert.Empty(graph.Unresolved);
            Assert.Empty(walk.FailedSources);
            Assert.True(walk.IsInstalled("local.lib", NuGetVersion.Parse("1.0.0")));
            Assert.False(walk.IsInstalled("Local.Lib", NuGetVersion.Parse("2.0.0")));
        }
        finally
        {
            Directory.Delete(root, true);
        }
    }

    [Fact]
    public async Task AFeedPackagesDependenciesFollowTheFrameworksAssetTargetFallback()
    {
        var root = Directory.CreateTempSubdirectory("package-graph-walk-").FullName;
        try
        {
            File.WriteAllText(Path.Combine(root, "NuGet.Config"), $"""
                <configuration>
                  <config><add key="globalPackagesFolder" value="{Path.Combine(root, "packages")}" /></config>
                  <packageSources>
                    <clear />
                    <add key="nuget.org" value="https://api.nuget.org/v3/index.json" />
                  </packageSources>
                </configuration>
                """);

            using var walk = new PackageGraphWalk(Settings.LoadDefaultSettings(root));
            var netstandard = new AssetTargetFallbackFramework(NuGetFramework.Parse("netstandard2.0"),
                new[] { "net461", "net462", "net47", "net471", "net472", "net48", "net481" }.Select(NuGetFramework.Parse).ToList());
            var graph = await walk.WalkAsync(netstandard,
                [new WalkRoot("Microsoft.SourceLink.GitHub", VersionRange.Parse("10.0.403"), WalkRootKind.Direct)], CancellationToken.None);

            Assert.Equal("4.6.1", graph.Selected["System.Numerics.Vectors"].ToNormalizedString());
            Assert.Empty(walk.FailedSources);
        }
        finally
        {
            Directory.Delete(root, true);
        }
    }

    private static async Task Install(string packages, string id, string version, params (string Id, string Range)[] dependencies)
    {
        var builder = new PackageBuilder
        {
            Id = id,
            Version = NuGetVersion.Parse(version),
            Description = id,
            Authors = { "test" }
        };
        builder.DependencyGroups.Add(new PackageDependencyGroup(NuGetFramework.Parse("net8.0"),
            dependencies.Select(d => new PackageDependency(d.Id, VersionRange.Parse(d.Range)))));
        builder.AddFiles(Path.GetTempPath(), Path.GetFileName(Path.GetTempFileName()), "lib/net8.0/_._");
        using var stream = new MemoryStream();
        builder.Save(stream);
        stream.Position = 0;
        using var cache = new SourceCacheContext();
        await PackageExtractor.InstallFromSourceAsync(new PackageIdentity(id, NuGetVersion.Parse(version)),
            new StreamPackageDownloader(stream), new VersionFolderPathResolver(packages),
            new PackageExtractionContext(PackageSaveMode.Defaultv3, XmlDocFileSaveMode.None, ClientPolicyContext.GetClientPolicy(NullSettings.Instance, NullLogger.Instance), NullLogger.Instance),
            CancellationToken.None);
    }

    private sealed class StreamPackageDownloader(Stream stream) : IPackageDownloader
    {
        private readonly PackageArchiveReader _reader = new(stream, leaveStreamOpen: true);
        public IAsyncPackageContentReader ContentReader => _reader;
        public IAsyncPackageCoreReader CoreReader => _reader;
        public ISignedPackageReader SignedPackageReader => _reader;
        public string Source => "test";
        public Task<bool> CopyNupkgFileToAsync(string destinationFilePath, CancellationToken ct)
        {
            stream.Position = 0;
            using var file = File.Create(destinationFilePath);
            stream.CopyTo(file);
            return Task.FromResult(true);
        }
        public Task<string> GetPackageHashAsync(string hashAlgorithm, CancellationToken ct) =>
            Task.FromResult(_reader.GetContentHash(CancellationToken.None));
        public void SetExceptionHandler(Func<Exception, Task<bool>> handleExceptionAsync) { }
        public void SetThrottle(SemaphoreSlim? throttle) { }
        public void Dispose() => _reader.Dispose();
    }
}
