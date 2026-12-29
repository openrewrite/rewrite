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
using OpenRewrite.CSharp.NuGet;

namespace OpenRewrite.Tests;

/// <summary>
/// Each restore graph is an in-process MSBuild build, and its in-proc node runs on a thread of its own. Every build
/// left that thread behind, so a repository restored project by project held one thread for each project: Azure's
/// AzMigrate-Hydration, whose solutions of C++ projects MSBuild cannot evaluate off Windows, and dotnet/docs, whose
/// snippets are a thousand projects, until Linux refused the C# server a thread. These count the process's threads,
/// so they run alone.
/// </summary>
[Collection(ProcessEnvironmentCollection.Name)]
public class RestoreGraphThreadTests : IDisposable
{
    private readonly string _tempDir =
        Path.Combine(Path.GetTempPath(), "RestoreGraphThreadTests_" + Guid.NewGuid().ToString("N")[..8]);

    public void Dispose()
    {
        try { Directory.Delete(_tempDir, true); }
        catch { /* best effort cleanup */ }
    }

    [Fact]
    public void CppSolutionRestoredProjectByProjectLeavesNoThreadsBehind()
    {
        const int projects = 40;
        var names = Enumerable.Range(1, projects).Select(i => "Native" + i).ToArray();
        foreach (var name in names.Append("Warmup"))
        {
            var path = Path.Combine(_tempDir, name, name + ".vcxproj");
            Directory.CreateDirectory(Path.GetDirectoryName(path)!);
            File.WriteAllText(path, """
                <?xml version="1.0" encoding="utf-8"?>
                <Project DefaultTargets="Build" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
                  <Import Project="$(VCTargetsPath)\Microsoft.Cpp.Default.props" />
                </Project>
                """);
        }
        var solution = Path.Combine(_tempDir, "Native.slnx");
        File.WriteAllText(solution,
            "<Solution>\n" + string.Join("\n", names.Select(n => $"  <Project Path=\"{n}/{n}.vcxproj\" />")) +
            "\n</Solution>");

        // MSBuild starts the threads it keeps for the life of the process on its first build.
        Assert.Null(NuGetResolver.CreateDependencyGraphSpec(Path.Combine(_tempDir, "Warmup", "Warmup.vcxproj")));
        var before = ThreadCount();
        var evaluationsBefore = NuGetResolver.GraphEvaluationsUnder(_tempDir);

        Assert.Null(NuGetResolver.CreateDependencyGraphSpec(solution));

        Assert.Equal(1 + projects, NuGetResolver.GraphEvaluationsUnder(_tempDir) - evaluationsBefore);
        var left = ThreadCount() - before;
        Assert.True(left < projects / 4, $"{projects + 1} restore graph builds left {left} threads behind");
    }

    [Fact]
    public void ProjectsRestoredOneAtATimeLeaveNoThreadsBehind()
    {
        const int projects = 40;
        var paths = Enumerable.Range(0, projects + 1).Select(i =>
        {
            var path = Path.Combine(_tempDir, "Healthy" + i, "Healthy" + i + ".csproj");
            Directory.CreateDirectory(Path.GetDirectoryName(path)!);
            File.WriteAllText(path, """
                <Project Sdk="Microsoft.NET.Sdk">
                  <PropertyGroup>
                    <TargetFramework>net10.0</TargetFramework>
                  </PropertyGroup>
                </Project>
                """);
            return path;
        }).ToArray();

        // MSBuild starts the threads it keeps for the life of the process on its first build.
        Assert.NotNull(NuGetResolver.CreateDependencyGraphSpec(paths[0]));
        var before = ThreadCount();

        foreach (var path in paths.Skip(1))
            Assert.NotNull(NuGetResolver.CreateDependencyGraphSpec(path));

        var left = ThreadCount() - before;
        Assert.True(left < projects / 4, $"{projects} restore graph builds left {left} threads behind");
    }

    private static int ThreadCount()
    {
        using var process = Process.GetCurrentProcess();
        return process.Threads.Count;
    }
}
