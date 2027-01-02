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
using OpenRewrite.CSharp.Rpc;

namespace OpenRewrite.Tests.Rpc;

/// <summary>
/// A streamed parse hands over the project files first, then one source file at a time, each parsed as the client
/// asks for it, so that neither side holds a solution's files at once. It hands over the files a whole response
/// holds, in the order a client reads that response in.
/// </summary>
public class ParseSolutionStreamTest : IDisposable
{
    private const string ProjectFile = "org.openrewrite.xml.tree.Xml$Document";

    private readonly string _tempDir =
        Path.Combine(Path.GetTempPath(), "ParseSolutionStreamTest_" + Guid.NewGuid().ToString("N")[..8]);

    public void Dispose()
    {
        try { Directory.Delete(_tempDir, true); }
        catch { /* best effort cleanup */ }
    }

    [Fact]
    public async Task StreamsTheFilesAWholeResponseHolds()
    {
        // given
        var solution = TwoProjects();

        // when
        var whole = await new RewriteRpcServer(new RecipeMarketplace())
            .ParseSolution(new ParseSolutionRequest { Path = solution, RootDir = _tempDir });
        var server = new RewriteRpcServer(new RecipeMarketplace());
        var first = await server.ParseSolution(new ParseSolutionRequest { Path = solution, RootDir = _tempDir, Stream = true });
        var streamed = new List<ParseSolutionResponseItem>(first.Items);
        for (var next = first.Next; next != null;)
        {
            var response = await server.ParseSolutionNext(new ParseSolutionNextRequest { Id = next });
            Assert.True(response.Items.Count <= 1, "a source file at a time");
            streamed.AddRange(response.Items);
            next = response.Next;
        }

        // then
        Assert.Null(whole.Next);
        Assert.NotNull(first.Next);
        Assert.Equal(["src/A/A.csproj", "src/B/B.csproj"], first.Items.Select(i => i.SourcePath!.Replace('\\', '/')));
        Assert.All(first.Items, i => Assert.Equal(ProjectFile, i.SourceFileType));
        // a client reads the project files of a whole response first
        var read = whole.Items.OrderBy(i => i.SourceFileType != ProjectFile).Select(i => (i.SourcePath, i.SourceFileType));
        Assert.Equal(read, streamed.Select(i => (i.SourcePath, i.SourceFileType)));
        Assert.Equal(5, streamed.Count);
    }

    [Fact]
    public async Task AFileTheClientHasIsLetGo()
    {
        // given
        var server = new RewriteRpcServer(new RecipeMarketplace());
        var first = await server.ParseSolution(new ParseSolutionRequest { Path = TwoProjects(), RootDir = _tempDir, Stream = true });
        var next = await server.ParseSolutionNext(new ParseSolutionNextRequest { Id = first.Next! });
        var item = Assert.Single(next.Items);

        // when
        var received = await server.GetObject(new GetObjectRequest { Id = item.Id, SourceFileType = item.SourceFileType });
        server.Evict(new EvictRequest { Id = item.Id });

        // then
        Assert.Equal(RpcObjectData.ObjectState.ADD, received[0].State);
        var after = await server.GetObject(new GetObjectRequest { Id = item.Id, SourceFileType = item.SourceFileType });
        Assert.Equal(RpcObjectData.ObjectState.DELETE, after[0].State);
    }

    [Fact]
    public async Task AProjectAnotherParseEmittedIsLeftOut()
    {
        // given
        var server = new RewriteRpcServer(new RecipeMarketplace());

        // when
        var streamed = await Streamed(server, new ParseSolutionRequest
        {
            Path = TwoProjects(), RootDir = _tempDir, Stream = true, ParsedProjects = ["src/A/A.csproj"]
        });

        // then
        Assert.Equal(["src/B/B.csproj", "src/B/Three.cs"], streamed.Select(i => i.SourcePath!.Replace('\\', '/')));
        // B is still compiled against A, which it references
        Assert.Equal("org.openrewrite.csharp.tree.Cs$CompilationUnit", streamed[1].SourceFileType);
    }

    [Fact]
    public async Task ASolutionWhoseProjectsAnotherParseEmittedIsNotLoaded()
    {
        // given
        var server = new RewriteRpcServer(new RecipeMarketplace());
        var solution = TwoProjects();

        // when
        var streamed = await Streamed(server, new ParseSolutionRequest
        {
            Path = solution, RootDir = _tempDir, Stream = true,
            ParsedProjects = [Path.Combine(_tempDir, "src", "A", "A.csproj"), "src/B/B.csproj"]
        });

        // then
        Assert.Empty(streamed);
        // a restore would have written each project's assets
        Assert.False(Directory.Exists(Path.Combine(_tempDir, "src", "A", "obj")));
        Assert.False(Directory.Exists(Path.Combine(_tempDir, "src", "B", "obj")));
    }

    /// <summary>Every file of a streamed parse, in the order it hands them over.</summary>
    private static async Task<List<ParseSolutionResponseItem>> Streamed(RewriteRpcServer server, ParseSolutionRequest request)
    {
        var first = await server.ParseSolution(request);
        var streamed = new List<ParseSolutionResponseItem>(first.Items);
        for (var next = first.Next; next != null;)
        {
            var response = await server.ParseSolutionNext(new ParseSolutionNextRequest { Id = next });
            streamed.AddRange(response.Items);
            next = response.Next;
        }
        return streamed;
    }

    /// <summary>A solution of two projects, B referencing A, of three source files.</summary>
    private string TwoProjects()
    {
        const string project = """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
            </Project>
            """;
        WriteFile("src/A/A.csproj", project);
        WriteFile("src/A/One.cs", "public class One { }\n");
        WriteFile("src/A/Two.cs", "public class Two { }\n");
        WriteFile("src/B/B.csproj", project.Replace("</Project>",
            "  <ItemGroup>\n    <ProjectReference Include=\"../A/A.csproj\" />\n  </ItemGroup>\n</Project>"));
        WriteFile("src/B/Three.cs", "class Three : One { }\n");
        return WriteFile("Test.sln", """
            Microsoft Visual Studio Solution File, Format Version 12.00
            Project("{FAE04EC0-301F-11D3-BF4B-00C04F79EFBC}") = "A", "src\A\A.csproj", "{00000000-0000-0000-0000-000000000001}"
            EndProject
            Project("{FAE04EC0-301F-11D3-BF4B-00C04F79EFBC}") = "B", "src\B\B.csproj", "{00000000-0000-0000-0000-000000000002}"
            EndProject
            Global
            	GlobalSection(SolutionConfigurationPlatforms) = preSolution
            		Debug|Any CPU = Debug|Any CPU
            		Release|Any CPU = Release|Any CPU
            	EndGlobalSection
            EndGlobal
            """);
    }

    private string WriteFile(string relativePath, string content)
    {
        var fullPath = Path.Combine(_tempDir, relativePath);
        Directory.CreateDirectory(Path.GetDirectoryName(fullPath)!);
        File.WriteAllText(fullPath, content);
        return fullPath;
    }
}
