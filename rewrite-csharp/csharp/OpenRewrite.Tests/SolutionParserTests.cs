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
using LibGit2Sharp;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Microsoft.CodeAnalysis.Text;
using OpenRewrite.CSharp;
using OpenRewrite.CSharp.NuGet;
using OpenRewrite.Java;
using Serilog;
using Serilog.Core;
using Serilog.Events;

namespace OpenRewrite.Tests;

public class SolutionParserTests : IDisposable
{
    private readonly string _tempDir;

    public SolutionParserTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "SolutionParserTests_" + Guid.NewGuid().ToString("N")[..8]);
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        try { Directory.Delete(_tempDir, true); }
        catch { /* best effort cleanup */ }
    }

    [Fact]
    public void LanguageVersionsOfEveryTargetFramework()
    {
        // given
        var projectPath = WriteFile("Sample.csproj", "<Project><PropertyGroup><TargetFrameworks>net8.0;net9.0</TargetFrameworks></PropertyGroup></Project>");
        const string source = "class C {}";
        var sourcePath = WriteFile("C.cs", source);
        using var workspace = new AdhocWorkspace();
        var solution = workspace.CurrentSolution;
        foreach (var (framework, version) in new[]
                 {
                     ("net8.0", LanguageVersion.CSharp12),
                     ("net9.0", LanguageVersion.CSharp13)
                 })
        {
            var id = ProjectId.CreateNewId();
            solution = solution.AddProject(ProjectInfo.Create(id, VersionStamp.Create(),
                    $"Sample ({framework})", "Sample", LanguageNames.CSharp, filePath: projectPath,
                    parseOptions: new CSharpParseOptions(version)))
                .AddDocument(DocumentId.CreateNewId(id), "C.cs", SourceText.From(source), filePath: sourcePath);
        }

        // when
        var files = new SolutionParser().ParseProject(solution, projectPath, _tempDir);

        // then
        var cu = Assert.IsType<CompilationUnit>(Assert.Single(files));
        var marker = cu.Markers.FindFirst<CSharpLanguageVersion>();
        Assert.NotNull(marker);
        Assert.Equal("12.0", marker.Version);
        Assert.True(marker.IsTargetFrameworkCoverageComplete);
        Assert.Collection(marker.TargetFrameworkVersions,
            v => { Assert.Equal("net8.0", v.TargetFramework); Assert.Equal("12.0", v.Version); },
            v => { Assert.Equal("net9.0", v.TargetFramework); Assert.Equal("13.0", v.Version); });
    }

    [Theory]
    [InlineData("Sample", "net10.0", "net10.0", true)]
    [InlineData("Sample (net10.0)", "net10.0;net99.0", "net10.0", false)]
    [InlineData("Sample (net10.0)", "", "net10.0", false)]
    [InlineData("Sample", "net10.0;net99.0", null, false)]
    public void LanguageVersionFrameworkCoverage(string projectName, string frameworks,
        string? expectedFramework, bool expectedComplete)
    {
        // given
        WriteFile("Framework.props", $"<Project><PropertyGroup><TargetFrameworks>{frameworks}</TargetFrameworks></PropertyGroup></Project>");
        var projectPath = WriteFile("Sample.csproj", "<Project><Import Project=\"Framework.props\" /></Project>");
        const string source = "class C {}";
        var sourcePath = WriteFile("C.cs", source);
        using var workspace = new AdhocWorkspace();
        var id = ProjectId.CreateNewId();
        var solution = workspace.CurrentSolution.AddProject(ProjectInfo.Create(id, VersionStamp.Create(),
                projectName, "Sample", LanguageNames.CSharp, filePath: projectPath,
                parseOptions: new CSharpParseOptions(LanguageVersion.CSharp12)))
            .AddDocument(DocumentId.CreateNewId(id), "C.cs", SourceText.From(source), filePath: sourcePath);

        // when
        var files = new SolutionParser().ParseProject(solution, projectPath, _tempDir);

        // then
        var cu = Assert.IsType<CompilationUnit>(Assert.Single(files));
        var marker = cu.Markers.FindFirst<CSharpLanguageVersion>();
        Assert.NotNull(marker);
        if (expectedFramework != null)
            Assert.Equal(expectedFramework, Assert.Single(marker.TargetFrameworkVersions).TargetFramework);
        Assert.Equal(expectedComplete, marker.IsTargetFrameworkCoverageComplete);
    }

    [Theory]
    [InlineData(new[] { "netstandard2.0", "net8.0", "net9.0" }, "net8.0")]
    [InlineData(new[] { "net48", "net6.0-windows" }, "net6.0-windows")]
    [InlineData(new[] { "netstandard2.0", "net48" }, "netstandard2.0")]
    public void AProjectIsParsedForTheFirstFrameworkThatNamesARuntime(string[] frameworks, string parsed)
    {
        // given
        var ids = new Dictionary<string, ProjectId>();
        using var workspace = new AdhocWorkspace();
        var solution = Variants(workspace, frameworks, framework => true, ids);

        // when
        var plan = new SolutionParser().Plan(solution, _tempDir);

        // then
        Assert.Equal(ids[parsed], Assert.Single(plan.Projects).Variant);
    }

    [Fact]
    public void AVariantMSBuildResolvedReferencesForIsParsedBeforeOneThatNamesARuntime()
    {
        // given
        var ids = new Dictionary<string, ProjectId>();
        using var workspace = new AdhocWorkspace();
        var solution = Variants(workspace, ["netstandard2.0", "net8.0"], framework => framework != "net8.0", ids);

        // when
        var plan = new SolutionParser().Plan(solution, _tempDir);

        // then
        Assert.Equal(ids["netstandard2.0"], Assert.Single(plan.Projects).Variant);
    }

    /// <summary>A project built for each framework, as MSBuildWorkspace loads one, with references where they resolved.</summary>
    private Solution Variants(AdhocWorkspace workspace, string[] frameworks, Func<string, bool> resolved,
        Dictionary<string, ProjectId> ids)
    {
        var projectPath = WriteFile("Sample.csproj",
            $"<Project><PropertyGroup><TargetFrameworks>{string.Join(';', frameworks)}</TargetFrameworks></PropertyGroup></Project>");
        const string source = "class C {}";
        var sourcePath = WriteFile("C.cs", source);
        var solution = workspace.CurrentSolution;
        foreach (var framework in frameworks)
        {
            var id = ProjectId.CreateNewId();
            ids[framework] = id;
            var references = resolved(framework)
                ? new[] { MetadataReference.CreateFromFile(typeof(object).Assembly.Location) }
                : [];
            solution = solution.AddProject(ProjectInfo.Create(id, VersionStamp.Create(), $"Sample({framework})", "Sample",
                    LanguageNames.CSharp, filePath: projectPath, metadataReferences: references))
                .AddDocument(DocumentId.CreateNewId(id), "C.cs", SourceText.From(source), filePath: sourcePath);
        }
        return solution;
    }

    [Fact]
    public void LanguageVersionUsesEvaluatedFrameworkMetadataBeforeProjectName()
    {
        // given
        var projectPath = WriteFile("Sample.csproj", "<Project><PropertyGroup><TargetFrameworks>net10.0;net9.0</TargetFrameworks></PropertyGroup></Project>");
        const string source = "class C {}";
        var sourcePath = WriteFile("C.cs", source);
        using var workspace = new AdhocWorkspace();
        var id = ProjectId.CreateNewId();
        var solution = workspace.CurrentSolution.AddProject(ProjectInfo.Create(id, VersionStamp.Create(),
                "Sample (wrong)", "Sample", LanguageNames.CSharp, filePath: projectPath,
                parseOptions: new CSharpParseOptions(LanguageVersion.Preview)))
            .AddDocument(DocumentId.CreateNewId(id), "C.cs", SourceText.From(source), filePath: sourcePath)
            .AddAnalyzerConfigDocument(DocumentId.CreateNewId(id), "Sample.globalconfig",
                SourceText.From("is_global = true\nbuild_property.TargetFramework = net10.0\n"),
                filePath: Path.Combine(_tempDir, "Sample.globalconfig"));

        // when
        var files = new SolutionParser().ParseProject(solution, projectPath, _tempDir);

        // then
        var marker = Assert.IsType<CompilationUnit>(Assert.Single(files)).Markers.FindFirst<CSharpLanguageVersion>();
        Assert.NotNull(marker);
        var framework = Assert.Single(marker.TargetFrameworkVersions);
        Assert.Equal("net10.0", framework.TargetFramework);
        Assert.Equal("preview", framework.Version);
    }

    [Theory]
    [InlineData("netstandard2.0", true)]
    [InlineData("netstandard2.0;net8.0", false)]
    public void ConditionalBranchesShareProjectLanguageVersionMetadata(string frameworks, bool complete)
    {
        // given
        var projectPath = WriteFile("Sample.csproj", $"<Project><PropertyGroup><TargetFrameworks>{frameworks}</TargetFrameworks></PropertyGroup></Project>");
        const string source = """
            #if DEBUG
            class C { object value; void M(object other) { value = value ?? other; } }
            #else
            class C { object value; void M(object other) { value = value ?? other; } }
            #endif
            """;
        var sourcePath = WriteFile("C.cs", source);
        using var workspace = new AdhocWorkspace();
        var id = ProjectId.CreateNewId();
        var solution = workspace.CurrentSolution.AddProject(ProjectInfo.Create(id, VersionStamp.Create(),
                "Sample (netstandard2.0)", "Sample", LanguageNames.CSharp, filePath: projectPath,
                parseOptions: new CSharpParseOptions(LanguageVersion.CSharp7_3)))
            .AddDocument(DocumentId.CreateNewId(id), "C.cs", SourceText.From(source), filePath: sourcePath);

        // when
        var files = new SolutionParser().ParseProject(solution, projectPath, _tempDir);

        // then
        var cu = Assert.IsType<CompilationUnit>(Assert.Single(files));
        var directive = Assert.IsType<ConditionalDirective>(Assert.Single(cu.Members).Element);
        Assert.Equal(2, directive.Branches.Count);
        Assert.All(new[] { cu }.Concat(directive.Branches.Select(b => b.Element)), unit =>
        {
            var marker = unit.Markers.FindFirst<CSharpLanguageVersion>();
            Assert.NotNull(marker);
            Assert.Equal("7.3", marker.Version);
            Assert.Equal(complete, marker.IsTargetFrameworkCoverageComplete);
            var framework = Assert.Single(marker.TargetFrameworkVersions);
            Assert.Equal("netstandard2.0", framework.TargetFramework);
            Assert.Equal("7.3", framework.Version);
        });
        Assert.Equal(source, new CSharpPrinter<int>().Print(cu));
    }

    [Fact]
    public void AFileWithPreprocessorBranchesSharesTheProjectsTypes()
    {
        // given
        var projectPath = WriteFile("Sample.csproj", "<Project />");
        const string shape = "public class Shape { public int Area() => 1; }";
        // A branch is attributed in a copy of the project's compilation that holds the branch's source
        const string user = "class User\n{\n#if DEBUG\n    int M(Shape s) => s.Area();\n#else\n    int M(Shape s) => 0;\n#endif\n}\n";
        var shapePath = WriteFile("Shape.cs", shape);
        var userPath = WriteFile("User.cs", user);
        using var workspace = new AdhocWorkspace();
        var id = ProjectId.CreateNewId();
        var solution = workspace.CurrentSolution.AddProject(ProjectInfo.Create(id, VersionStamp.Create(),
                "Sample", "Sample", LanguageNames.CSharp, filePath: projectPath,
                parseOptions: new CSharpParseOptions(LanguageVersion.Latest, preprocessorSymbols: ["DEBUG"]),
                metadataReferences: [MetadataReference.CreateFromFile(typeof(object).Assembly.Location)]))
            .AddDocument(DocumentId.CreateNewId(id), "Shape.cs", SourceText.From(shape), filePath: shapePath)
            .AddDocument(DocumentId.CreateNewId(id), "User.cs", SourceText.From(user), filePath: userPath);

        // when
        var files = new SolutionParser().ParseProject(solution, projectPath, _tempDir);

        // then the branch's call names the very method type Shape declares, not a copy of it
        Assert.Equal(2, files.Count);
        var shapeMethods = new MethodTypes();
        shapeMethods.Visit(files[0], 0);
        var userMethods = new MethodTypes();
        userMethods.Visit(files[1], 0);
        var area = Assert.Single(shapeMethods.Declared);
        Assert.NotNull(area);
        Assert.Same(area, Assert.Single(userMethods.Called));
        var m = userMethods.Declared.Single(method => method != null)!;
        Assert.Same(area.DeclaringType, Assert.Single(m.ParameterTypes!));
    }

    private sealed class MethodTypes : CSharpVisitor<int>
    {
        public readonly List<OpenRewrite.Java.JavaType.Method?> Declared = [];
        public readonly List<OpenRewrite.Java.JavaType.Method?> Called = [];

        public override OpenRewrite.Java.J VisitMethodDeclaration(OpenRewrite.Java.MethodDeclaration method, int p)
        {
            Declared.Add(method.MethodType);
            return base.VisitMethodDeclaration(method, p);
        }

        public override OpenRewrite.Java.J VisitMethodInvocation(OpenRewrite.Java.MethodInvocation method, int p)
        {
            Called.Add(method.MethodType);
            return base.VisitMethodInvocation(method, p);
        }
    }

    private string WriteFile(string relativePath, string content)
    {
        var fullPath = Path.Combine(_tempDir, relativePath);
        Directory.CreateDirectory(Path.GetDirectoryName(fullPath)!);
        File.WriteAllText(fullPath, content);
        return fullPath;
    }

    private string WriteFileWithBom(string relativePath, string content)
    {
        var fullPath = Path.Combine(_tempDir, relativePath);
        Directory.CreateDirectory(Path.GetDirectoryName(fullPath)!);
        File.WriteAllText(fullPath, content, new System.Text.UTF8Encoding(encoderShouldEmitUTF8Identifier: true));
        return fullPath;
    }

    [Fact]
    public async Task ParseSimpleClass()
    {
        WriteFile("Test.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("HelloWorld.cs", "namespace Test { public class HelloWorld { } }\n");

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(Path.Combine(_tempDir, "Test.csproj"));
        var results = parser.ParseProject(solution,
            Path.Combine(_tempDir, "Test.csproj"), _tempDir);

        Assert.Single(results);
        var cu = Assert.IsType<CompilationUnit>(results[0]);

        var printed = new CSharpPrinter<int>().Print(cu);
        Assert.Equal("namespace Test { public class HelloWorld { } }\n", printed);
        var languageVersion = cu.Markers.FindFirst<CSharpLanguageVersion>();
        Assert.NotNull(languageVersion);
        Assert.Equal("net10.0", Assert.Single(languageVersion.TargetFrameworkVersions).TargetFramework);
        Assert.True(languageVersion.IsTargetFrameworkCoverageComplete);
    }

    [Fact]
    public async Task AFileListedInAnotherCaseIsParsedFromDisk()
    {
        WriteFile("Forms.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
                <EnableDefaultCompileItems>false</EnableDefaultCompileItems>
              </PropertyGroup>
              <ItemGroup>
                <Compile Include="Forms\Widget.cs" />
                <Compile Include="forms\Widget.designer.cs" />
              </ItemGroup>
            </Project>
            """);
        WriteFile("Forms/Widget.cs", "partial class Widget { Widget() { InitializeComponent(); } }\n");
        WriteFile("Forms/Widget.Designer.cs", "partial class Widget { void InitializeComponent() { } }\n");

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(Path.Combine(_tempDir, "Forms.csproj"));
        var results = parser.ParseProject(solution, Path.Combine(_tempDir, "Forms.csproj"), _tempDir);

        Assert.Equal(["Forms/Widget.Designer.cs", "Forms/Widget.cs"], results.Select(s => s.SourcePath).Order(StringComparer.Ordinal));
    }

    [Fact]
    public async Task FilesAProjectListsThatAreNotOnDiskAreLeftOut()
    {
        // given
        var csproj = WriteFile("Test.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
              <ItemGroup>
                <Compile Include="Generated.cs" />
                <AdditionalFiles Include="missing.txt" />
                <AdditionalFiles Include="present.txt" />
                <EditorConfigFiles Include="$(MSBuildProjectDirectory)/missing/.editorconfig" />
              </ItemGroup>
            </Project>
            """);
        WriteFile("present.txt", "present");
        WriteFile("HelloWorld.cs", "class HelloWorld { }\n");
        var parser = new SolutionParser();

        // when
        var solution = await parser.LoadAsync(csproj);

        // then
        var project = Assert.Single(solution.Projects);
        Assert.Contains(project.Documents, d => d.Name == "HelloWorld.cs");
        Assert.Equal("present.txt", Assert.Single(project.AdditionalDocuments).Name);
        Assert.All(project.Documents.Concat(project.AdditionalDocuments).Concat(project.AnalyzerConfigDocuments),
            d => Assert.True(File.Exists(d.FilePath), d.FilePath));
        Assert.Equal("HelloWorld.cs", Assert.Single(parser.ParseProject(solution, csproj, _tempDir)).SourcePath);
    }

    [Fact]
    public void ReferencedProjectsAreCompiledOnceForTheSolution()
    {
        // given
        const string library = "public class Shape { }";
        const string app = "class User { Shape s; }";
        using var workspace = new AdhocWorkspace();
        var libraryId = ProjectId.CreateNewId();
        var appId = ProjectId.CreateNewId();
        var corlib = MetadataReference.CreateFromFile(typeof(object).Assembly.Location);
        var solution = workspace.CurrentSolution
            .AddProject(ProjectInfo.Create(libraryId, VersionStamp.Create(), "Library", "Library", LanguageNames.CSharp,
                filePath: WriteFile("Library/Library.csproj", "<Project />"), metadataReferences: [corlib]))
            .AddProject(ProjectInfo.Create(appId, VersionStamp.Create(), "App", "App", LanguageNames.CSharp,
                filePath: WriteFile("App/App.csproj", "<Project />"), metadataReferences: [corlib],
                projectReferences: [new Microsoft.CodeAnalysis.ProjectReference(libraryId)]))
            .AddDocument(DocumentId.CreateNewId(libraryId), "Shape.cs", SourceText.From(library),
                filePath: WriteFile("Library/Shape.cs", library))
            .AddDocument(DocumentId.CreateNewId(appId), "User.cs", SourceText.From(app),
                filePath: WriteFile("App/User.cs", app));
        var parser = new SolutionParser();
        var planned = parser.Plan(solution, _tempDir).Projects.Single(p => p.Variant == appId);

        // when
        Assert.Single(parser.Parse(solution, planned, _tempDir, true, []));

        // then
        Assert.True(solution.GetProject(libraryId)!.TryGetCompilation(out _));
    }

    [Fact]
    public async Task ParseMultipleFiles()
    {
        WriteFile("Multi.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("A.cs", "class A { }\n");
        WriteFile("B.cs", "class B { }\n");

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(Path.Combine(_tempDir, "Multi.csproj"));
        var results = parser.ParseProject(solution,
            Path.Combine(_tempDir, "Multi.csproj"), _tempDir);

        Assert.Equal(2, results.Count);
    }

    [Fact]
    public async Task ParseWithPreprocessorDirectives()
    {
        WriteFile("Directives.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Conditional.cs", """
            class C
            {
            #if DEBUG
                void DebugMethod() { }
            #else
                void ReleaseMethod() { }
            #endif
            }
            """);

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(Path.Combine(_tempDir, "Directives.csproj"));
        var results = parser.ParseProject(solution,
            Path.Combine(_tempDir, "Directives.csproj"), _tempDir);

        Assert.Single(results);
    }

    [Fact]
    public async Task ParseFileWithBomPreservesCharsetBomMarked()
    {
        WriteFile("Bom.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFileWithBom("WithBom.cs", "namespace Test { class WithBom { } }\n");
        WriteFile("NoBom.cs", "namespace Test { class NoBom { } }\n");

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(Path.Combine(_tempDir, "Bom.csproj"));
        var results = parser.ParseProject(solution,
            Path.Combine(_tempDir, "Bom.csproj"), _tempDir);

        Assert.Equal(2, results.Count);

        var withBom = results.OfType<CompilationUnit>()
            .Single(cu => cu.SourcePath.Contains("WithBom"));
        var noBom = results.OfType<CompilationUnit>()
            .Single(cu => cu.SourcePath.Contains("NoBom"));

        Assert.True(withBom.CharsetBomMarked,
            "File written with UTF-8 BOM should have CharsetBomMarked=true");
        Assert.False(noBom.CharsetBomMarked,
            "File written without BOM should have CharsetBomMarked=false");
    }

    [Fact]
    public async Task GitIgnoredFilesAreExcluded()
    {
        // Initialize a git repo with a .gitignore that excludes **/[Pp]ackages/*
        Repository.Init(_tempDir);
        WriteFile(".gitignore", "**/[Pp]ackages/*\n");

        // Create a project that includes a source file under .nuget/packages/
        // (simulating NuGet source packages like xunit.assert.source)
        WriteFile("Test.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
              <ItemGroup>
                <Compile Include=".nuget/packages/SomePackage/Source.cs" />
              </ItemGroup>
            </Project>
            """);
        WriteFile("App.cs", "class App { }\n");
        WriteFile(".nuget/packages/SomePackage/Source.cs", "class Source { }\n");

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(Path.Combine(_tempDir, "Test.csproj"));
        var results = parser.ParseProject(solution,
            Path.Combine(_tempDir, "Test.csproj"), _tempDir);

        // Only App.cs should be parsed; the file under packages/ should be excluded
        Assert.Single(results);
        var cu = Assert.IsType<CompilationUnit>(results[0]);
        Assert.Contains("App.cs", cu.SourcePath);
    }

    [Fact]
    public async Task NonGitRepoDoesNotFilter()
    {
        // No git init — should parse all files including those that would match gitignore patterns
        WriteFile("Test.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
              <ItemGroup>
                <Compile Include=".nuget/packages/SomePackage/Source.cs" />
              </ItemGroup>
            </Project>
            """);
        WriteFile("App.cs", "class App { }\n");
        WriteFile(".nuget/packages/SomePackage/Source.cs", "class Source { }\n");

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(Path.Combine(_tempDir, "Test.csproj"));
        var results = parser.ParseProject(solution,
            Path.Combine(_tempDir, "Test.csproj"), _tempDir);

        // Both files should be parsed since there's no git repo
        Assert.Equal(2, results.Count);
    }

    [Fact]
    public async Task WindowsTargetedProjectResolvesReferencesOnAnyOperatingSystem()
    {
        WriteFile("Win.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0-windows</TargetFramework>
                <UseWindowsForms>true</UseWindowsForms>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Widget.cs", "class Widget { }\n");

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(Path.Combine(_tempDir, "Win.csproj"));

        // Without EnableWindowsTargeting the SDK fails evaluation with NETSDK1100 on
        // Linux/macOS, and the project loads with no references to attest against.
        var project = Assert.Single(solution.Projects);
        Assert.NotEmpty(project.MetadataReferences);

        var results = parser.ParseProject(solution, Path.Combine(_tempDir, "Win.csproj"), _tempDir);
        Assert.Single(results);
    }

    [Fact]
    public void AndroidDesignTimeBuildsUseTheManagedResourceGenerator()
    {
        var properties = new Dictionary<string, string>();

        NuGetResolver.ApplyAndroidDesignTimeDefault(properties);

        if (OperatingSystem.IsWindows())
            Assert.DoesNotContain("AndroidUseManagedDesignTimeResourceGenerator", properties.Keys);
        else
            Assert.Equal("true", properties["AndroidUseManagedDesignTimeResourceGenerator"]);
    }

    [Fact]
    public void OutOfSupportWorkloadsDoNotFailEvaluation()
    {
        var properties = new Dictionary<string, string>();

        NuGetResolver.ApplyOutOfSupportWorkloadsDefault(properties);

        Assert.Equal("false", properties["CheckEolWorkloads"]);
    }

    [Fact]
    public async Task ProjectsThatResolveNoReferencesAreWarnedAboutOnce()
    {
        WriteFile("Unsupported.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
                <DisableImplicitFrameworkReferences>true</DisableImplicitFrameworkReferences>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Widget.cs", "class Widget { }\n");

        var warnings = new List<string>();
        var previousLogger = Log.Logger;
        Log.Logger = new LoggerConfiguration()
            .MinimumLevel.Warning()
            .WriteTo.Sink(new CollectingSink(warnings))
            .CreateLogger();
        try
        {
            await new SolutionParser().LoadAsync(Path.Combine(_tempDir, "Unsupported.csproj"));
        }
        finally
        {
            Log.Logger = previousLogger;
        }

        var warning = Assert.Single(warnings, w => w.Contains("Unsupported.csproj") &&
                                                   w.Contains("resolved no reference metadata"));
        Assert.Contains("1 of 1", warning);
    }

    [Fact]
    public void WindowsTargetedProjectProducesRestoreGraph()
    {
        var csproj = WriteFile("MultiTarget.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFrameworks>net48;net10.0-windows</TargetFrameworks>
                <UseWPF>true</UseWPF>
              </PropertyGroup>
            </Project>
            """);

        var dgSpec = NuGetResolver.CreateDependencyGraphSpec(csproj);

        Assert.NotNull(dgSpec);
        Assert.NotEmpty(dgSpec.Projects);
    }

    [Fact]
    public async Task OnlyTargetFrameworksTheSdkSupportsAreParsed()
    {
        var csproj = WriteFile("Multi.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFrameworks>net99.0;net10.0</TargetFrameworks>
              </PropertyGroup>
              <ItemGroup>
                <PackageReference Include="Newtonsoft.Json" Version="13.0.3" />
              </ItemGroup>
            </Project>
            """);
        WriteFile("Widget.cs", "class Widget : Newtonsoft.Json.JsonException { }\n");

        var parser = new SolutionParser();
        Microsoft.CodeAnalysis.Solution? solution = null;
        var errors = await CaptureErrors(async () => solution = await parser.LoadAsync(csproj));

        Assert.Empty(parser.ProjectsNotParsed);
        var error = Assert.Single(errors, e => e.Contains("Multi.csproj"));
        Assert.Contains("is parsed for net10.0 only", error);
        Assert.Contains("net99.0", error);
        Assert.Contains("newer .NET SDK", error);

        var results = parser.ParseProject(solution!, csproj, _tempDir);
        var cu = Assert.IsType<CompilationUnit>(Assert.Single(results));
        AssertWidgetExtends("Newtonsoft.Json.JsonException", cu);
        var marker = cu.Markers.FindFirst<CSharpLanguageVersion>();
        Assert.NotNull(marker);
        Assert.False(marker.IsTargetFrameworkCoverageComplete);
        Assert.Equal("net10.0", Assert.Single(marker.TargetFrameworkVersions).TargetFramework);
    }

    [Fact]
    public async Task EmptyEntryInTargetFrameworksDoesNotHideTheProject()
    {
        // What `$(TargetFrameworks);net10.0` evaluates to when nothing set TargetFrameworks before it.
        var csproj = WriteFile("Multi.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFrameworks>;net10.0</TargetFrameworks>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Widget.cs", "class Widget : System.Exception { }\n");

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(csproj);

        var results = parser.ParseProject(solution, csproj, _tempDir);
        AssertWidgetExtendsException(Assert.IsType<CompilationUnit>(Assert.Single(results)));
    }

    [Fact]
    public async Task ProjectWhoseTargetFrameworkEvaluatesEmptyIsParsed()
    {
        // As a project reads whose target framework only its own build sets, or a test fixture that is never built.
        var csproj = WriteFile("Hook.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>$(HookTargetFramework)</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Widget.cs", "class Widget { }\n");

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(csproj);

        var results = parser.ParseProject(solution, csproj, _tempDir);
        var cu = Assert.IsType<CompilationUnit>(Assert.Single(results));
        Assert.Equal("class Widget { }\n", new CSharpPrinter<int>().Print(cu));
        var marker = cu.Markers.FindFirst<CSharpLanguageVersion>();
        Assert.NotNull(marker);
        Assert.False(marker.IsTargetFrameworkCoverageComplete);
    }

    [Theory]
    [InlineData("TargetFramework", "net99.0")]
    [InlineData("TargetFrameworks", "net99.0")]
    [InlineData("TargetFramework", "netstandard9.0")]
    [InlineData("TargetFramework", "net99.0-ios")]
    [InlineData("TargetFrameworks", "net99.0-android;net99.0-ios")]
    public async Task ProjectNeedingANewerSdkIsNotParsed(string property, string targetFramework)
    {
        var csproj = WriteFile("Future.csproj", $"""
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <{property}>{targetFramework}</{property}>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Widget.cs", "class Widget : System.Exception { }\n");

        var parser = new SolutionParser();
        var errors = await CaptureErrors(() => parser.LoadAsync(csproj));

        Assert.Contains(parser.ProjectsNotParsed, p => p.EndsWith("Future.csproj"));
        var error = Assert.Single(errors, e => e.Contains("Future.csproj"));
        Assert.Contains("is not parsed", error);
        Assert.Contains(targetFramework.Replace(";", ", "), error);
        Assert.Contains("newer .NET SDK", error);
        Assert.DoesNotContain("workload", error);
    }

    [Theory]
    [InlineData("TargetFramework")]
    [InlineData("TargetFrameworks")]
    public async Task ProjectWithoutItsWorkloadIsNotParsed(string property)
    {
        var csproj = WriteFile("Handset.csproj", $"""
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <{property}>net10.0-ios</{property}>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Widget.cs", "class Widget : System.Exception { }\n");

        var parser = new SolutionParser();
        var errors = await CaptureErrors(() => parser.LoadAsync(csproj));

        Assert.Contains(parser.ProjectsNotParsed, p => p.EndsWith("Handset.csproj"));
        var error = Assert.Single(errors, e => e.Contains("Handset.csproj"));
        Assert.Contains("is not parsed", error);
        Assert.Contains("net10.0-ios", error);
    }

    [Fact]
    public async Task OnlyTargetFrameworksWithTheirWorkloadAreParsed()
    {
        var csproj = WriteFile("Tablet.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFrameworks>net10.0-ios;net9.0</TargetFrameworks>
              </PropertyGroup>
              <ItemGroup>
                <PackageReference Include="Newtonsoft.Json" Version="13.0.3" />
              </ItemGroup>
            </Project>
            """);
        WriteFile("Widget.cs", "class Widget : Newtonsoft.Json.JsonException { }\n");

        var parser = new SolutionParser();
        Microsoft.CodeAnalysis.Solution? solution = null;
        var errors = await CaptureErrors(async () => solution = await parser.LoadAsync(csproj));

        Assert.Empty(parser.ProjectsNotParsed);
        Assert.Contains(parser.RestoredLockFiles.Keys, k => k.EndsWith("Tablet.csproj"));
        var error = Assert.Single(errors, e => e.Contains("Tablet.csproj"));
        Assert.Contains("is parsed for net9.0 only", error);
        Assert.Contains("net10.0-ios", error);

        var results = parser.ParseProject(solution!, csproj, _tempDir);
        AssertWidgetExtends("Newtonsoft.Json.JsonException", Assert.IsType<CompilationUnit>(Assert.Single(results)));
    }

    [Fact]
    public async Task ProjectWithoutItsWorkloadDoesNotStopTheRestOfTheSolution()
    {
        WriteFile("Phone/Phone.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0-ios</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Phone/PhoneWidget.cs", "class PhoneWidget { }\n");
        var library = WriteFile("Library/Library.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Library/Widget.cs", "class Widget : System.Exception { }\n");
        var slnx = WriteFile("Devices.slnx", """
            <Solution>
              <Project Path="Phone/Phone.csproj" />
              <Project Path="Library/Library.csproj" />
            </Solution>
            """);

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(slnx);

        Assert.Contains(parser.ProjectsNotParsed, p => p.EndsWith("Phone.csproj"));
        var results = parser.ParseProject(solution, library, _tempDir);
        AssertWidgetExtendsException(Assert.IsType<CompilationUnit>(Assert.Single(results)));
    }

    [Fact]
    public void RestoreGraphLeavesOutTargetFrameworksWithoutTheirWorkload()
    {
        var csproj = WriteFile("Watch.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFrameworks>net10.0;net10.0-ios</TargetFrameworks>
              </PropertyGroup>
            </Project>
            """);

        var dgSpec = NuGetResolver.CreateDependencyGraphSpec(csproj);

        Assert.NotNull(dgSpec);
        var framework = Assert.Single(dgSpec.Projects.Single().TargetFrameworks);
        Assert.Equal("net10.0", framework.TargetAlias);
    }

    private static async Task<List<string>> CaptureErrors(Func<Task> action)
    {
        var errors = new List<string>();
        var previousLogger = Log.Logger;
        Log.Logger = new LoggerConfiguration()
            .MinimumLevel.Error()
            .WriteTo.Sink(new CollectingSink(errors))
            .CreateLogger();
        try
        {
            await action();
        }
        finally
        {
            Log.Logger = previousLogger;
        }
        return errors;
    }

    private static void AssertWidgetExtendsException(CompilationUnit cu) =>
        AssertWidgetExtends("System.Exception", cu);

    private static void AssertWidgetExtends(string supertype, CompilationUnit cu)
    {
        var widget = Assert.IsType<OpenRewrite.Java.ClassDeclaration>(cu.Members[0].Element);
        var type = Assert.IsType<OpenRewrite.Java.JavaType.Class>(widget.Type);
        Assert.Equal(supertype, Assert.IsType<OpenRewrite.Java.JavaType.Class>(type.Supertype).FullyQualifiedName);
    }

    [Theory]
    // A test fixture that is never built, like sonar-fxcop's TestLibNoName.csproj.
    [InlineData("unknown")]
    // A template its own build fills in, like gdal's swig/csharp/exe_template.csproj.
    [InlineData("${CSHARP_APPLICATION_VERSION}")]
    public async Task ProjectWhoseFrameworkNuGetCannotReadIsParsed(string framework)
    {
        var csproj = WriteFile("Fixture.csproj", $$"""
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>{{framework}}</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("Widget.cs", "class Widget { }\n");

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(csproj);

        var results = parser.ParseProject(solution, csproj, _tempDir);
        var cu = Assert.IsType<CompilationUnit>(Assert.Single(results));
        Assert.Equal("class Widget { }\n", new CSharpPrinter<int>().Print(cu));
    }

    [Fact]
    public async Task APackagesConfigBesideAProjectThatRestoresItsPackageReferencesIsNotRead()
    {
        var csproj = WriteFile("src/App/App.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
              <ItemGroup>
                <PackageReference Include="Newtonsoft.Json" Version="13.0.3" />
              </ItemGroup>
            </Project>
            """);
        // Left from before the project moved to PackageReference. Moq 4.1 runs on no .NET.
        WriteFile("src/App/packages.config", """
            <?xml version="1.0" encoding="utf-8"?>
            <packages>
              <package id="Moq" version="4.1.1309.1617" targetFramework="net40" />
            </packages>
            """);
        WriteFile("src/App/Widget.cs", "class Widget : Newtonsoft.Json.JsonException { }\n");

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(csproj);

        var lockFile = Assert.Single(parser.RestoredLockFiles, kv => kv.Key.EndsWith("App.csproj")).Value;
        Assert.Contains(lockFile.Libraries, library => library.Name == "Newtonsoft.Json");
        Assert.DoesNotContain(lockFile.Libraries, library => library.Name == "Moq");
        var results = parser.ParseProject(solution, csproj, _tempDir);
        AssertWidgetExtends("Newtonsoft.Json.JsonException", Assert.IsType<CompilationUnit>(Assert.Single(results)));
    }

    [Theory]
    [InlineData("""<Project Sdk="Microsoft.NET.Sdk" />""", false)]
    [InlineData("""<Project><Sdk Name="Microsoft.NET.Sdk" /></Project>""", false)]
    [InlineData("""<Project><Import Project="Sdk.props" Sdk="Microsoft.NET.Sdk" /></Project>""", false)]
    [InlineData("""<Project xmlns="http://schemas.microsoft.com/developer/msbuild/2003"><ItemGroup><Reference Include="System" /></ItemGroup></Project>""", true)]
    [InlineData("""<Project xmlns="http://schemas.microsoft.com/developer/msbuild/2003"><ItemGroup><PackageReference Include="Serilog" Version="4.0.0" /></ItemGroup></Project>""", false)]
    [InlineData("""<Project xmlns="http://schemas.microsoft.com/developer/msbuild/2003"><PropertyGroup><RestoreProjectStyle>PackageReference</RestoreProjectStyle></PropertyGroup></Project>""", false)]
    [InlineData("""<Project Sdk="Microsoft.NET.Sdk"><PropertyGroup><RestoreProjectStyle>PackagesConfig</RestoreProjectStyle></PropertyGroup></Project>""", true)]
    public void AProjectRestoresFromItsPackagesConfigAsNuGetDecides(string project, bool fromPackagesConfig)
    {
        Assert.Equal(fromPackagesConfig, SolutionParser.RestoresFromPackagesConfig(WriteFile("App.csproj", project)));
    }

    [Fact]
    public void APackagesConfigWithoutAProjectBesideItIsRead()
    {
        WriteFile(".nuget/packages.config", "<packages />");
        WriteFile("src/App/App.csproj", """<Project Sdk="Microsoft.NET.Sdk" />""");
        WriteFile("src/App/packages.config", "<packages />");

        Assert.Equal([Path.Combine(_tempDir, ".nuget", "packages.config")], SolutionParser.PackagesConfigsRead(_tempDir));
    }

    [Fact]
    public void ThePackagesConfigsOfASolutionsProjectsAreReadWhereverTheyAre()
    {
        const string classicProject = """<Project xmlns="http://schemas.microsoft.com/developer/msbuild/2003" />""";
        WriteFile("build/packages.config", "<packages />");
        WriteFile("src/App/App.csproj", classicProject);
        WriteFile("src/App/packages.config", "<packages />");
        WriteFile("src/Other/Other.csproj", classicProject);
        WriteFile("src/Other/packages.config", "<packages />");
        var solution = WriteFile("build/All.sln", """
            Microsoft Visual Studio Solution File, Format Version 12.00
            Project("{FAE04EC0-301F-11D3-BF4B-00C04F79EFBC}") = "App", "..\src\App\App.csproj", "{00000000-0000-0000-0000-000000000001}"
            EndProject
            """);

        Assert.Equal(
            [Path.Combine(_tempDir, "build", "packages.config"), Path.Combine(_tempDir, "src", "App", "packages.config")],
            SolutionParser.PackagesConfigsOf(solution));
    }

    [Fact]
    public async Task ProjectWhoseFrameworkNuGetCannotReadDoesNotStopTheSolutionsRestore()
    {
        WriteFile("src/Fixture/Fixture.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>unknown</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("src/App/App.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
              <ItemGroup>
                <PackageReference Include="Newtonsoft.Json" Version="13.0.3" />
              </ItemGroup>
            </Project>
            """);
        WriteFile("src/App/Widget.cs", "class Widget : Newtonsoft.Json.JsonException { }\n");
        var sln = WriteFile("Test.slnx", """
            <Solution>
              <Project Path="src/Fixture/Fixture.csproj" />
              <Project Path="src/App/App.csproj" />
            </Solution>
            """);

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(sln);

        var app = Path.Combine(_tempDir, "src", "App", "App.csproj");
        var results = parser.ParseProject(solution, app, _tempDir);
        AssertWidgetExtends("Newtonsoft.Json.JsonException", Assert.IsType<CompilationUnit>(Assert.Single(results)));
    }

    [Theory]
    [InlineData("%OPENREWRITE_TEST_UNSET_FEED%", " protocolVersion=\"3\"")]
    [InlineData("%OPENREWRITE_TEST_UNSET_FEED%", "")]
    [InlineData("local-feed", " protocolVersion=\"3\"")]
    public async Task LocalSourceNuGetCannotReadDoesNotStopTheRestore(string source, string protocol)
    {
        Directory.CreateDirectory(Path.Combine(_tempDir, "local-feed"));
        WriteFile("NuGet.Config", $$"""
            <?xml version="1.0" encoding="utf-8"?>
            <configuration>
              <packageSources>
                <clear />
                <add key="nuget.org" value="https://api.nuget.org/v3/index.json" protocolVersion="3" />
                <add key="private" value="{{source}}"{{protocol}} />
              </packageSources>
              <packageSourceMapping>
                <packageSource key="nuget.org">
                  <package pattern="*" />
                </packageSource>
                <packageSource key="private">
                  <package pattern="Private.*" />
                </packageSource>
              </packageSourceMapping>
            </configuration>
            """);
        WriteFile("src/App/App.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
              <ItemGroup>
                <PackageReference Include="Newtonsoft.Json" Version="13.0.3" />
                <PackageReference Include="Private.Sdk" Version="[1.0.0]" />
              </ItemGroup>
            </Project>
            """);
        WriteFile("src/App/Widget.cs", "class Widget : Newtonsoft.Json.JsonException { }\n");
        var sln = WriteFile("Test.slnx", """
            <Solution>
              <Project Path="src/App/App.csproj" />
            </Solution>
            """);

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(sln);

        var app = Path.Combine(_tempDir, "src", "App", "App.csproj");
        var results = parser.ParseProject(solution, app, _tempDir);
        AssertWidgetExtends("Newtonsoft.Json.JsonException", Assert.IsType<CompilationUnit>(Assert.Single(results)));
    }

    [Fact]
    public async Task ParseSolutionFile()
    {
        // Create a project directory
        WriteFile("src/App/App.csproj", """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
              </PropertyGroup>
            </Project>
            """);
        WriteFile("src/App/Program.cs", "class Program { static void Main() { } }\n");

        // Create a solution file
        var slnContent = $$$"""
            Microsoft Visual Studio Solution File, Format Version 12.00
            Project("{{FAE04EC0-301F-11D3-BF4B-00C04F79EFBC}}") = "App", "src\App\App.csproj", "{{00000000-0000-0000-0000-000000000001}}"
            EndProject
            Global
            	GlobalSection(SolutionConfigurationPlatforms) = preSolution
            		Debug|Any CPU = Debug|Any CPU
            		Release|Any CPU = Release|Any CPU
            	EndGlobalSection
            EndGlobal
            """;
        WriteFile("Test.sln", slnContent);

        var parser = new SolutionParser();
        var solution = await parser.LoadAsync(Path.Combine(_tempDir, "Test.sln"));

        // Should load the project from the solution
        Assert.NotEmpty(solution.Projects);

        var project = solution.Projects.First();
        var results = parser.ParseProject(solution, project.FilePath!, _tempDir);

        Assert.Single(results);
    }

    private const string CountingSource = """
        class Counting
        {
            int Count(int[] values) => Enumerable.Count(values);
        }
        """;

    [Theory]
    [InlineData("<PropertyGroup><ImplicitUsings>enable</ImplicitUsings></PropertyGroup>", null)]
    [InlineData("", "global using global::System.Linq;")]
    [InlineData("""<ItemGroup><Using Include="System.Linq" /></ItemGroup>""", null)]
    // a file generated at build time is not there yet
    [InlineData("""
        <PropertyGroup><ImplicitUsings>enable</ImplicitUsings></PropertyGroup>
        <ItemGroup><Compile Include="Generated.cs" /></ItemGroup>
        """, null)]
    public async Task MaybeAddUsingSkipsANamespaceTheProjectImports(string projectContent, string? otherFile)
    {
        var cu = await ParseCounting(projectContent, otherFile);

        Assert.Equal(CountingSource, new CSharpPrinter<int>().Print(new LinqUser().Visit(cu, 0)!));
    }

    [Theory]
    [InlineData("")]
    // imports the alias, not the namespace
    [InlineData("""<ItemGroup><Using Include="System.Linq" Alias="Linq" /></ItemGroup>""")]
    // the other target framework does not import it, whichever of the two the parser compiles
    [InlineData("""
        <ItemGroup><Using Include="System.Linq" Condition="'$(TargetFramework)' == 'net9.0'" /></ItemGroup>
        """)]
    [InlineData("""
        <ItemGroup><Using Include="System.Linq" Condition="'$(TargetFramework)' == 'net10.0'" /></ItemGroup>
        """)]
    // net99.0 needs a newer SDK, so it is not parsed here, but a build with one compiles the file
    [InlineData("""
        <PropertyGroup><TargetFrameworks>net99.0;net10.0</TargetFrameworks></PropertyGroup>
        <ItemGroup><Using Include="System.Linq" Condition="'$(TargetFramework)' == 'net10.0'" /></ItemGroup>
        """)]
    public async Task MaybeAddUsingAddsANamespaceTheProjectDoesNotImport(string projectContent)
    {
        var cu = await ParseCounting(projectContent, null);

        Assert.Equal("using System.Linq;\n\n" + CountingSource,
            new CSharpPrinter<int>().Print(new LinqUser().Visit(cu, 0)!));
    }

    private async Task<CompilationUnit> ParseCounting(string projectContent, string? otherFile)
    {
        var projectPath = WriteFile("Counting.csproj", $"""
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFrameworks>net9.0;net10.0</TargetFrameworks>
              </PropertyGroup>
              {projectContent}
            </Project>
            """);
        if (otherFile != null)
        {
            WriteFile("Other.cs", otherFile);
        }
        WriteFile("Counting.cs", CountingSource);

        var parser = new SolutionParser();
        var results = parser.ParseProject(await parser.LoadAsync(projectPath), projectPath, _tempDir);
        return results.OfType<CompilationUnit>().Single(cu => cu.SourcePath == "Counting.cs");
    }

    private sealed class LinqUser : CSharpVisitor<int>
    {
        public override J VisitCompilationUnit(CompilationUnit compilationUnit, int p)
        {
            MaybeAddUsing("System.Linq.Enumerable");
            return base.VisitCompilationUnit(compilationUnit, p);
        }
    }

    private sealed class CollectingSink(List<string> messages) : ILogEventSink
    {
        public void Emit(LogEvent logEvent)
        {
            lock (messages)
                messages.Add(logEvent.RenderMessage());
        }
    }
}
