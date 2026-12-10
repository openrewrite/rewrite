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
using System.Text.Json;
using OpenRewrite.Core;
using OpenRewrite.Core.Rpc;
using OpenRewrite.CSharp.Rpc;

namespace OpenRewrite.Tests.Rpc;

/// <summary>
/// A framework's reference assembly named by its path is enumerated against the assemblies beside it.
/// The SDK's own targeting pack has the identities of this runtime's assemblies, which would otherwise hide it.
/// </summary>
public class DependencyTypesReferenceAssemblyTest
{
    [Fact]
    public async Task EnumeratesAReferenceAssemblyOfTheSameIdentityAsThisRuntimes()
    {
        var systemRuntime = TargetingPackAssembly("System.Runtime");

        var types = await AllTypes(new DependencyRequest { Id = systemRuntime, TargetFramework = "net10.0" });

        Assert.Contains("\"System.Object\"", types);
        Assert.Contains("\"System.IDisposable\"", types);
    }

    [Fact]
    public async Task ThisRuntimesSystemRuntimeIsAFacade()
    {
        var types = await AllTypes(new DependencyRequest { Id = "System.Runtime", TargetFramework = "net10.0" });

        Assert.DoesNotContain("\"System.Object\"", types);
    }

    private static async Task<string> AllTypes(DependencyRequest request)
    {
        var server = new RewriteRpcServer(new RecipeMarketplace()) { DependencyTypesBatchSize = int.MaxValue };
        return JsonSerializer.Serialize(await server.DependencyTypes(request), RpcJson.Options);
    }

    /// <summary>The assembly in the SDK's targeting pack for this runtime's major version.</summary>
    private static string TargetingPackAssembly(string name)
    {
        var runtimeDir = new DirectoryInfo(Path.GetDirectoryName(typeof(object).Assembly.Location)!);
        var dotnetRoot = runtimeDir.Parent!.Parent!.Parent!.FullName;
        var major = Environment.Version.Major;
        var pack = Directory.GetDirectories(Path.Combine(dotnetRoot, "packs", "Microsoft.NETCore.App.Ref"), $"{major}.*")
            .OrderBy(dir => dir, StringComparer.Ordinal)
            .Last();
        return Path.Combine(pack, "ref", $"net{major}.0", name + ".dll");
    }
}
