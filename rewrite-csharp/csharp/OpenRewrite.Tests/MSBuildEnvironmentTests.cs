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
using NuGet.Frameworks;
using OpenRewrite.CSharp.NuGet;

namespace OpenRewrite.Tests;

public sealed class MSBuildEnvironmentTests : IDisposable
{
    private static readonly Version NuGetVersion = typeof(NuGetFramework).Assembly.GetName().Version!;
    private static readonly Version OlderNuGetVersion = new(NuGetVersion.Major - 1, 0, 0, 0);

    private readonly string _sdkRoot = Directory.CreateTempSubdirectory("msbuild-environment-").FullName;

    public MSBuildEnvironmentTests()
    {
        foreach (var version in new[] { "9.0.308", "10.0.100", "10.0.402", "11.0.100", "12.0.100-preview.1.26601.1" })
        {
            var sdk = Directory.CreateDirectory(Path.Combine(_sdkRoot, version));
            File.WriteAllText(Path.Combine(sdk.FullName, "MSBuild.dll"), "");
        }
    }

    public void Dispose() => Directory.Delete(_sdkRoot, true);

    [Theory]
    [InlineData(9, "9.0.308")]
    [InlineData(10, "10.0.402")]
    [InlineData(11, "11.0.100")]
    public void NewestSdkTheRuntimeCanLoad(int runtimeMajor, string sdk)
    {
        Assert.Equal(MSBuildOf(sdk), MSBuildEnvironment.FindSdkMSBuild(_sdkRoot, runtimeMajor, NuGetVersion));
    }

    [Fact]
    public void NewestSdkWhoseNuGetIsNoNewerThanOurs()
    {
        AddNuGet("11.0.100");

        Assert.Equal(MSBuildOf("11.0.100"), MSBuildEnvironment.FindSdkMSBuild(_sdkRoot, 11, NuGetVersion));
        Assert.Equal(MSBuildOf("10.0.402"), MSBuildEnvironment.FindSdkMSBuild(_sdkRoot, 11, OlderNuGetVersion));
    }

    [Fact]
    public void NewestSdkWhereEverySdkHasANewerNuGet()
    {
        foreach (var sdk in Directory.GetDirectories(_sdkRoot))
            AddNuGet(Path.GetFileName(sdk));

        Assert.Equal(MSBuildOf("11.0.100"), MSBuildEnvironment.FindSdkMSBuild(_sdkRoot, 11, OlderNuGetVersion));
    }

    [Fact]
    public void NoSdkTheRuntimeCanLoad()
    {
        Assert.Null(MSBuildEnvironment.FindSdkMSBuild(_sdkRoot, 8, NuGetVersion));
        Assert.Null(MSBuildEnvironment.FindSdkMSBuild(Path.Combine(_sdkRoot, "missing"), 10, NuGetVersion));
    }

    private string MSBuildOf(string sdk) => Path.Combine(_sdkRoot, sdk, "MSBuild.dll");

    private void AddNuGet(string sdk) =>
        File.Copy(typeof(NuGetFramework).Assembly.Location, Path.Combine(_sdkRoot, sdk, "NuGet.Frameworks.dll"));
}
