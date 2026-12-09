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
using OpenRewrite.Xml;

namespace OpenRewrite.Tests;

public class NuGetRestoreGraphTests : IDisposable
{
    private readonly string _tempDir;

    public NuGetRestoreGraphTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "NuGetRestoreGraphTests_" + Guid.NewGuid().ToString("N")[..8]);
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        try { Directory.Delete(_tempDir, true); }
        catch { /* best effort cleanup */ }
    }

    private void WriteFile(string relativePath, string content)
    {
        var fullPath = Path.Combine(_tempDir, relativePath);
        Directory.CreateDirectory(Path.GetDirectoryName(fullPath)!);
        File.WriteAllText(fullPath, content);
    }

    private string WriteSolution(params string[] projectNames)
    {
        foreach (var name in projectNames)
        {
            WriteFile($"{name}/{name}.csproj", """
                <Project Sdk="Microsoft.NET.Sdk">
                  <PropertyGroup>
                    <TargetFramework>net10.0</TargetFramework>
                  </PropertyGroup>
                </Project>
                """);
        }

        var entries = string.Join("\n", projectNames.Select(n => $"  <Project Path=\"{n}/{n}.csproj\" />"));
        WriteFile("Test.slnx", $"<Solution>\n{entries}\n</Solution>");
        return Path.Combine(_tempDir, "Test.slnx");
    }

    [Fact]
    public void SolutionCostsOneEvaluationAndCoversEveryProject()
    {
        var solution = WriteSolution("Alpha", "Beta", "Gamma", "Delta", "Epsilon", "Zeta");

        var before = NuGetResolver.GraphEvaluationsUnder(_tempDir);
        var dgSpec = NuGetResolver.CreateDependencyGraphSpec(solution);
        var evaluations = NuGetResolver.GraphEvaluationsUnder(_tempDir) - before;

        Assert.NotNull(dgSpec);
        var names = dgSpec.Projects
            .Select(p => Path.GetFileNameWithoutExtension(p.RestoreMetadata?.ProjectPath ?? p.FilePath))
            .OrderBy(n => n, StringComparer.OrdinalIgnoreCase)
            .ToArray();
        Assert.Equal(new[] { "Alpha", "Beta", "Delta", "Epsilon", "Gamma", "Zeta" }, names);
        Assert.Equal(6, dgSpec.Restore.Count);

        Assert.Equal(1, evaluations);
    }

    [Fact]
    public void RepeatedRequestCostsNoEvaluation()
    {
        var solution = WriteSolution("Shared", "Other");
        Assert.NotNull(NuGetResolver.CreateDependencyGraphSpec(solution));

        var before = NuGetResolver.GraphEvaluationsUnder(_tempDir);
        var second = NuGetResolver.CreateDependencyGraphSpec(solution);

        Assert.NotNull(second);
        Assert.Equal(2, second.Projects.Count);
        Assert.Equal(0, NuGetResolver.GraphEvaluationsUnder(_tempDir) - before);
    }

    [Fact]
    public void FailedEvaluationIsNotRetried()
    {
        WriteFile("Broken/Broken.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <Import Project="ThisFileDoesNotExist.props" />
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        var broken = Path.Combine(_tempDir, "Broken", "Broken.csproj");

        Assert.Null(NuGetResolver.CreateDependencyGraphSpec(broken));

        var before = NuGetResolver.GraphEvaluationsUnder(_tempDir);
        Assert.Null(NuGetResolver.CreateDependencyGraphSpec(broken));
        Assert.Equal(0, NuGetResolver.GraphEvaluationsUnder(_tempDir) - before);
    }

    [Fact]
    public void ProjectsFailingAloneDoNotCostHealthyProjectsTheirGraph()
    {
        var broken = Enumerable.Range(1, 4).Select(i => "Broken" + i).ToArray();
        foreach (var name in broken)
        {
            WriteFile($"{name}/{name}.csproj", $"""
                <Project Sdk="Microsoft.NET.Sdk">
                  <Import Project="{name}.Missing.props" />
                  <PropertyGroup>
                    <TargetFramework>net10.0</TargetFramework>
                  </PropertyGroup>
                </Project>
                """);
        }
        var healthy = new[] { "Healthy1", "Healthy2", "Healthy3" };
        foreach (var name in healthy)
        {
            WriteFile($"{name}/{name}.csproj", """
                <Project Sdk="Microsoft.NET.Sdk">
                  <PropertyGroup>
                    <TargetFramework>net10.0</TargetFramework>
                  </PropertyGroup>
                </Project>
                """);
        }
        var entries = string.Join("\n", broken.Concat(healthy).Select(n => $"  <Project Path=\"{n}/{n}.csproj\" />"));
        WriteFile("Mixed.slnx", $"<Solution>\n{entries}\n</Solution>");

        var before = NuGetResolver.GraphEvaluationsUnder(_tempDir);
        var dgSpec = NuGetResolver.CreateDependencyGraphSpec(Path.Combine(_tempDir, "Mixed.slnx"));
        var evaluations = NuGetResolver.GraphEvaluationsUnder(_tempDir) - before;

        Assert.NotNull(dgSpec);
        Assert.Equal(1 + broken.Length + healthy.Length, evaluations);
        var names = dgSpec.Projects
            .Select(p => Path.GetFileNameWithoutExtension(p.RestoreMetadata?.ProjectPath ?? p.FilePath))
            .OrderBy(n => n, StringComparer.OrdinalIgnoreCase)
            .ToArray();
        Assert.Equal(healthy, names);
    }

    [Fact]
    public async Task NoOpRestoreStillYieldsTheSameLockFile()
    {
        WriteFile("Restored/Restored.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
              <ItemGroup>
                <PackageReference Include="Newtonsoft.Json" Version="13.0.3" />
              </ItemGroup>
            </Project>
            """);
        var project = Path.Combine(_tempDir, "Restored", "Restored.csproj");

        var dgSpec = NuGetResolver.CreateDependencyGraphSpec(project);
        Assert.NotNull(dgSpec);

        var first = await NuGetResolver.RestoreAsync(dgSpec, commit: true, CancellationToken.None);
        var firstLockFile = Assert.Contains(project, (IDictionary<string, global::NuGet.ProjectModel.LockFile>)first);

        var noOpsBefore = NuGetResolver.NoOpRestores;
        var second = await NuGetResolver.RestoreAsync(dgSpec, commit: true, CancellationToken.None);
        Assert.True(NuGetResolver.NoOpRestores > noOpsBefore,
            "the second restore of an unchanged project did not hit NuGet's no-op cache");
        var secondLockFile = Assert.Contains(project, (IDictionary<string, global::NuGet.ProjectModel.LockFile>)second);

        Assert.Contains(firstLockFile.Libraries, l => l.Name == "Newtonsoft.Json");
        Assert.Equal(
            firstLockFile.Libraries.Select(l => l.Name + "/" + l.Version).OrderBy(x => x).ToArray(),
            secondLockFile.Libraries.Select(l => l.Name + "/" + l.Version).OrderBy(x => x).ToArray());
    }

    [Fact]
    public async Task DotNetCliToolReferenceDoesNotReplaceTheProjectsLockFile()
    {
        WriteFile("Tooled/Tooled.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net8.0</TargetFramework>
              </PropertyGroup>
              <ItemGroup>
                <PackageReference Include="Newtonsoft.Json" Version="13.0.3" />
                <DotNetCliToolReference Include="Microsoft.VisualStudio.Web.CodeGeneration.Tools" Version="2.0.2" />
              </ItemGroup>
            </Project>
            """);
        var project = Path.Combine(_tempDir, "Tooled", "Tooled.csproj");

        var dgSpec = NuGetResolver.CreateDependencyGraphSpec(project);
        Assert.NotNull(dgSpec);
        Assert.Contains(dgSpec.Projects, p => p.RestoreMetadata?.ProjectStyle == global::NuGet.ProjectModel.ProjectStyle.DotnetCliTool);

        var lockFiles = await NuGetResolver.RestoreAsync(dgSpec, commit: false, CancellationToken.None);
        var lockFile = Assert.Contains(project, (IDictionary<string, global::NuGet.ProjectModel.LockFile>)lockFiles);

        Assert.Equal("net8.0", Assert.Single(lockFile.Targets).TargetFramework.GetShortFolderName());
        Assert.Contains(lockFile.Libraries, l => l.Name == "Newtonsoft.Json");
    }

    [Fact]
    public void ProjectReachedThroughSymbolicLinkKeepsItsProjectReferences()
    {
        WriteFile("real/src/Lib/Lib.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        const string app = """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
              <ItemGroup>
                <ProjectReference Include="..\Lib\Lib.csproj" />
              </ItemGroup>
            </Project>
            """;
        WriteFile("real/src/App/App.csproj", app);
        var linked = Path.Combine(_tempDir, "linked");
        try
        {
            Directory.CreateSymbolicLink(linked, Path.Combine(_tempDir, "real"));
        }
        catch (Exception ex) when (OperatingSystem.IsWindows() && ex is IOException or UnauthorizedAccessException)
        {
            return;
        }

        var document = new XmlParser().Parse(app, "src/App/App.csproj");
        var marker = MSBuildProjectHelper.CreateMarker(document, linked);

        Assert.NotNull(marker);
        var tf = Assert.Single(marker.TargetFrameworks);
        Assert.Equal("Lib", Assert.Single(tf.ProjectReferences).Name);
    }
}
