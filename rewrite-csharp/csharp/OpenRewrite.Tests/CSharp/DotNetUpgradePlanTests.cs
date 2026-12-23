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
using System.Text.RegularExpressions;
using NuGet.Versioning;
using OpenRewrite.Core;
using OpenRewrite.CSharp;
using OpenRewrite.Xml;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.CSharp;

/// <summary>
/// Recipes amend one plan of target frameworks and packages; the last one resolves it against MSBuild and NuGet, and only
/// the final changes reach the project files. These tests restore against nuget.org.
/// </summary>
[Collection(ProcessEnvironmentCollection.Name)]
public class DotNetUpgradePlanTests
{
    private const string Ext = "Microsoft.Extensions.";

    [Fact]
    public void ARetargetIsSeenByThePackageUpgradeAfterIt()
    {
        var results = Run(
            [new Retarget("net8.0", "net9.0"), new Rule(Ext + "*", "9.0.x")],
            ("App/App.csproj", Project("net8.0", (Ext + "Logging.Abstractions", "8.0.0"))));

        var app = results["App/App.csproj"];
        Assert.Contains("<TargetFramework>net9.0</TargetFramework>", app.Text);
        Assert.Matches(@"Logging.Abstractions"" Version=""9\.0\.\d+""", app.Text);
        Assert.Equal(["net9.0"], app.Marker!.TargetFrameworks.Select(t => t.TargetFrameworkMoniker));
    }

    [Fact]
    public void RedundantReferencesOfAnUpgradedProjectAreRemoved()
    {
        var results = Run(
            [new Retarget("net8.0", "net9.0"), new Raise(Ext + "Http.Polly", "9.0.0")],
            ("App/App.csproj", Project("net8.0", (Ext + "Http.Polly", "8.0.0"), (Ext + "Http", "8.0.0"), (Ext + "Diagnostics", "8.0.1"))));

        var app = results["App/App.csproj"].Text;
        Assert.Contains(@"Http.Polly"" Version=""9.0.0""", app);
        Assert.DoesNotContain(@"""Microsoft.Extensions.Http""", app);
        Assert.DoesNotContain("Diagnostics", app);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public void AProjectThatReadsAPlainTextFileOfTheLstIsEvaluatedWithIt(bool captured)
    {
        var ctx = new ExecutionContext();
        if (captured)
            DotNetBuildContext.GetOrCreate(ctx).Capture(new PlainText(Guid.NewGuid(), Markers.Empty, "App/version.txt", "UTF-8", false,
                null, null, "1.2.3\n", []));
        var results = Run([new Retarget("net9.0", "net10.0")], ctx,
            ("App/App.csproj", Project("net9.0").Replace("</TargetFramework>",
                "</TargetFramework>\n    <VersionPrefix>$([System.IO.File]::ReadAllText('$(MSBuildProjectDirectory)/version.txt').Trim())</VersionPrefix>")));

        if (captured)
            Assert.Contains("<TargetFramework>net10.0</TargetFramework>", results["App/App.csproj"].Text);
        else
            Assert.Empty(results);
    }

    [Theory]
    [InlineData("System.Numerics.Vectors", null)]
    [InlineData("Microsoft.Build.Tasks.Git", "10.0.403")]
    public void ALowerPinOfWhatTheRaisedPackageBringsIsRemovedOrRaised(string id, string? raised)
    {
        var results = Run([new Raise("Microsoft.SourceLink.GitHub", "10.0.403")],
            ("Lib/Lib.csproj", Project("netstandard2.0", ("Microsoft.SourceLink.GitHub", "1.0.0"), (id, "1.0.0"))));

        var lib = results["Lib/Lib.csproj"];
        Assert.Empty(lib.Warnings);
        if (raised == null)
            Assert.DoesNotContain(id, lib.Text);
        else
            Assert.Contains($@"Include=""{id}"" Version=""{raised}""", lib.Text);
    }

    [Fact]
    public void AReferenceBelowTheGraphsVersionIsRaised()
    {
        var results = Run(
            [new Raise(Ext + "Http.Polly", "9.0.0")],
            ("App/App.csproj", Project("net9.0", (Ext + "Http.Polly", "8.0.0"), (Ext + "Diagnostics", "8.0.1") ,
                ("Microsoft.Extensions.Logging.Abstractions", "8.0.0"))));

        var app = results["App/App.csproj"].Text;
        Assert.Contains(@"Http.Polly"" Version=""9.0.0""", app);
        Assert.DoesNotContain("Diagnostics", app);
        Assert.DoesNotContain("Logging.Abstractions", app);
    }

    [Fact]
    public void APackageThatDoesNotAllowThePlannedVersionIsUpgradedWithAWarning()
    {
        var ctx = new ExecutionContext();
        var results = Run(
            [new Retarget("net9.0", "net10.0"), new Rule("Microsoft.EntityFrameworkCore*", "10.0.x", coversTransitive: true)],
            ctx,
            ("Data/Data.csproj", Project("net9.0", ("Microsoft.EntityFrameworkCore", "9.0.0"), ("Pomelo.EntityFrameworkCore.MySql", "9.0.0"))),
            ("App/App.csproj", Project("net9.0", [], ["../Data/Data.csproj"])));

        var data = results["Data/Data.csproj"];
        Assert.Contains("<TargetFramework>net10.0</TargetFramework>", data.Text);
        Assert.Matches(@"Include=""Microsoft.EntityFrameworkCore.Relational"" Version=""10\.0\.\d+""", data.Text);
        Assert.Contains(data.Warnings, w => w.Element == "Project" && w.Message.Contains("NU1608"));
        Assert.Contains(data.Warnings, w => w.Message.Contains("NU1608") && w.Message.Contains("Pomelo.EntityFrameworkCore.MySql"));
        Assert.Matches(@"<!--~~\(NU1608.*Pomelo\.EntityFrameworkCore\.MySql.*\)~~>--><Project", data.Text);
        Assert.Contains("<TargetFramework>net10.0</TargetFramework>", results["App/App.csproj"].Text);
        Assert.Contains(Rows(ctx), r => r.Project == "Data/Data.csproj" && r.Result == "Upgraded with conflicts" && r.Reason.Contains("NU1608"));
    }

    [Fact]
    public void APackageThatDoesNotAllowThePlannedVersionLeavesTheProjectUnchangedWhenIncompatibleProjectsAreRejected()
    {
        var ctx = new ExecutionContext();
        var results = Run(
            [new Strict(), new Retarget("net9.0", "net10.0"), new Rule("Microsoft.EntityFrameworkCore*", "10.0.x", coversTransitive: true)],
            ctx,
            ("Data/Data.csproj", Project("net9.0", ("Microsoft.EntityFrameworkCore", "9.0.0"), ("Pomelo.EntityFrameworkCore.MySql", "9.0.0"))),
            ("App/App.csproj", Project("net9.0", [], ["../Data/Data.csproj"])));

        Assert.Empty(results);
        var rows = Rows(ctx);
        Assert.Contains(rows, r => r.Project == "Data/Data.csproj" && r.Result == "Not viable" && r.Reason.Contains("NU1608"));
        Assert.Contains(rows, r => r.Project == "App/App.csproj" && r.Result == "Not viable");
    }

    [Fact]
    public void APackageThatRestoresWithoutCompileAssembliesIsMarkedOnItsReference()
    {
        var ctx = new ExecutionContext();
        var results = Run([new Raise("Microsoft.AspNetCore.OpenApi", "10.0.0")], ctx,
            ("Api/Api.csproj", Project("net8.0", ("Microsoft.AspNetCore.OpenApi", "8.0.0"))));

        var api = results["Api/Api.csproj"];
        Assert.Contains(@"Include=""Microsoft.AspNetCore.OpenApi"" Version=""10.0.0""", api.Text);
        Assert.Contains(api.Warnings, w => w.Element == "PackageReference Microsoft.AspNetCore.OpenApi" &&
                                           w.Message.Contains("has no compile assemblies for net8.0"));
        Assert.Matches(@"<!--~~\(.*has no compile assemblies for net8\.0.*\)~~>--><PackageReference Include=""Microsoft\.AspNetCore\.OpenApi""", api.Text);
        Assert.Contains(Rows(ctx), r => r.Project == "Api/Api.csproj" && r.Result == "Upgraded with conflicts");
    }

    [Fact]
    public void APackageThatRestoresWithoutCompileAssembliesLeavesTheProjectUnchangedWhenIncompatibleProjectsAreRejected()
    {
        var ctx = new ExecutionContext();
        var results = Run([new Strict(), new Raise("Microsoft.AspNetCore.OpenApi", "10.0.0")], ctx,
            ("Api/Api.csproj", Project("net8.0", ("Microsoft.AspNetCore.OpenApi", "8.0.0"))));

        Assert.Empty(results);
        Assert.Contains(Rows(ctx), r => r.Project == "Api/Api.csproj" && r.Result == "Not viable" &&
                                         r.Reason.Contains("Microsoft.AspNetCore.OpenApi 10.0.0 has no compile assemblies for net8.0"));
    }

    [Fact]
    public void AFamilyRuleLeavesAPackageWithoutThatReleaseAlone()
    {
        var results = Run([new Rule(Ext + "*", "9.0.0")],
            ("App/App.csproj", Project("net9.0", (Ext + "Logging", "8.0.0"), (Ext + "PlatformAbstractions", "1.1.0"))));

        var app = results["App/App.csproj"].Text;
        Assert.Contains(@"Include=""Microsoft.Extensions.Logging"" Version=""9.0.0""", app);
        Assert.Contains(@"Include=""Microsoft.Extensions.PlatformAbstractions"" Version=""1.1.0""", app);
    }

    private const string LegacyCore = """
        <Project Sdk="Microsoft.NET.Sdk">
          <PropertyGroup>
            <TargetFramework>netcoreapp2.1</TargetFramework>
            <RuntimeFrameworkVersion>2.1.0</RuntimeFrameworkVersion>
          </PropertyGroup>
          <ItemGroup>
            <DotNetCliToolReference Include="Microsoft.DotNet.Watcher.Tools" Version="2.0.0" />
          </ItemGroup>
        </Project>
        """;

    [Fact]
    public void PropertiesAndToolReferencesAreRemovedAsPartOfThePlan()
    {
        var results = Run(
            [new Retarget("netcoreapp2.1", "netcoreapp3.0"), new RemoveProperty("RuntimeFrameworkVersion"), new RemoveTools("*")],
            ("App/App.csproj", LegacyCore));

        var app = results["App/App.csproj"];
        Assert.Contains("<TargetFramework>netcoreapp3.0</TargetFramework>", app.Text);
        Assert.DoesNotContain("RuntimeFrameworkVersion", app.Text);
        Assert.DoesNotContain("DotNetCliToolReference", app.Text);
        Assert.Equal(["netcoreapp3.0"], app.Marker!.TargetFrameworks.Select(t => t.TargetFrameworkMoniker));
    }

    [Fact]
    public void ARemovalOfWhatAProjectDoesNotHaveLeavesItOutOfThePlan()
    {
        var ctx = new ExecutionContext();
        var results = Run([new RemoveProperty("RuntimeFrameworkVersion"), new RemoveTools("*")], ctx,
            ("Legacy/Legacy.csproj", """
                <?xml version="1.0" encoding="utf-8"?>
                <Project ToolsVersion="15.0" xmlns="http://schemas.microsoft.com/developer/msbuild/2003">
                  <Import Project="$(MSBuildExtensionsPath)\\$(MSBuildToolsVersion)\\Microsoft.Common.props" Condition="Exists('$(MSBuildExtensionsPath)\\$(MSBuildToolsVersion)\\Microsoft.Common.props')" />
                  <PropertyGroup>
                    <OutputType>Library</OutputType>
                    <TargetFrameworkVersion>v4.8</TargetFrameworkVersion>
                  </PropertyGroup>
                  <ItemGroup>
                    <Compile Include="Class1.cs" />
                  </ItemGroup>
                  <Import Project="$(MSBuildToolsPath)\\Microsoft.CSharp.targets" />
                </Project>
                """));

        Assert.Empty(results);
        Assert.Empty(Rows(ctx));
    }

    private const string NoTargets = """
        <Project Sdk="Microsoft.Build.NoTargets">
          <PropertyGroup>
            <TargetFramework>net9.0</TargetFramework>
          </PropertyGroup>
        </Project>
        """;

    // The SDK pin names a version no machine has: the plan evaluates with the installed SDK.
    private const string GlobalJson = """{ "sdk": { "version": "1.0.100" }, "msbuild-sdks": { "Microsoft.Build.NoTargets": "3.7.0" } }""";

    [Fact]
    public void TheGlobalJsonAProjectWasParsedWithResolvesItsSdksWithoutItsSdkPin()
    {
        var results = Run([new Retarget("net9.0", "net10.0")], new ExecutionContext(),
            d => d.Markers.FindFirst<MSBuildProject>() is { } marker
                ? d.WithMarkers(d.Markers.Remove<MSBuildProject>().Add(marker.WithGlobalJson("global.json", GlobalJson)))
                : d,
            ("Build/Build.csproj", NoTargets), ("App/App.csproj", Project("net9.0")));

        Assert.Contains("<TargetFramework>net10.0</TargetFramework>", results["Build/Build.csproj"].Text);
        Assert.Equal("global.json", results["Build/Build.csproj"].Marker!.GlobalJsonPath);
        Assert.Contains("<TargetFramework>net10.0</TargetFramework>", results["App/App.csproj"].Text);
    }

    [Fact]
    public void AProjectMSBuildCannotEvaluateIsLeftUnchangedAndTheOthersAreUpgraded()
    {
        var ctx = new ExecutionContext();
        var results = Run([new Retarget("net9.0", "net10.0")], ctx, ("Build/Build.csproj", NoTargets), ("App/App.csproj", Project("net9.0")));

        Assert.DoesNotContain("Build/Build.csproj", results.Keys);
        Assert.Contains("<TargetFramework>net10.0</TargetFramework>", results["App/App.csproj"].Text);
        Assert.Contains(Rows(ctx), r => r.Project == "Build/Build.csproj" && r.Result == "Not viable" &&
                                        r.Reason.StartsWith("MSBuild cannot evaluate the project"));
    }

    [Fact]
    public void AHuskyRestoreHookDoesNotRunInThePlansCopies()
    {
        // Husky.Net's template: the hook fails here, as `dotnet husky install` does where the tool manifest is missing.
        const string project = """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net9.0</TargetFramework>
              </PropertyGroup>
              <Target Name="husky" BeforeTargets="Restore;CollectPackageReferences" Condition="'$(HUSKY)' == 1 Or ('$(HUSKY)' != 0 And '$(CI)' != 'true')">
                <Exec Command="exit 1" />
              </Target>
            </Project>
            """;
        var results = Run([new Retarget("net9.0", "net10.0")], ("App/App.csproj", project));

        Assert.Contains("<TargetFramework>net10.0</TargetFramework>", results["App/App.csproj"].Text);
    }

    [Fact]
    public void AnAdvisoryWarningDoesNotMakeTheEndStateUnviable()
    {
        var results = Run([new Retarget("net8.0", "net10.0")],
            ("App/App.csproj", Project("net8.0", ("System.Text.Json", "8.0.5"))));

        Assert.Contains("<TargetFramework>net10.0</TargetFramework>", results["App/App.csproj"].Text);
    }

    [Fact]
    public void ARuleAddsAReferenceForATransitivePackageNothingElseRaises()
    {
        var results = Run(
            [new Rule(Ext + "Logging", "9.0.x", coversTransitive: true)],
            ("App/App.csproj", Project("net9.0", ("Serilog.Extensions.Logging", "8.0.0"))));

        var app = results["App/App.csproj"].Text;
        Assert.Matches(@"Include=""Microsoft.Extensions.Logging"" Version=""9\.0\.\d+""", app);
        Assert.DoesNotContain("Logging.Abstractions", app);
    }

    [Fact]
    public void CentralVersionsAndSharedPropertiesAreEditedWhereTheyAreDefined()
    {
        var results = Run(
            [new Retarget("net8.0", "net9.0"), new Rule(Ext + "*", "9.0.x")],
            ("Directory.Build.props",
                """
                <Project>
                  <PropertyGroup>
                    <TargetFramework>net8.0</TargetFramework>
                    <ExtensionsVersion>8.0.0</ExtensionsVersion>
                  </PropertyGroup>
                </Project>
                """),
            ("Directory.Packages.props",
                """
                <Project>
                  <PropertyGroup>
                    <ManagePackageVersionsCentrally>true</ManagePackageVersionsCentrally>
                  </PropertyGroup>
                  <ItemGroup>
                    <PackageVersion Include="Microsoft.Extensions.Logging.Abstractions" Version="$(ExtensionsVersion)" />
                  </ItemGroup>
                </Project>
                """),
            ("App/App.csproj",
                """
                <Project Sdk="Microsoft.NET.Sdk">
                  <ItemGroup>
                    <PackageReference Include="Microsoft.Extensions.Logging.Abstractions" />
                  </ItemGroup>
                </Project>
                """));

        Assert.Matches(@"<TargetFramework>net9.0</TargetFramework>\s*<ExtensionsVersion>9\.0\.\d+</ExtensionsVersion>",
            results["Directory.Build.props"].Text);
        Assert.False(results.ContainsKey("Directory.Packages.props"));
        Assert.Equal(["net9.0"], results["App/App.csproj"].Marker!.TargetFrameworks.Select(t => t.TargetFrameworkMoniker));
    }

    [Fact]
    public void AReferenceAnImportDeclaresIsUpdatedFromTheProjectFileWhenOtherProjectsKeepIt()
    {
        var results = Run(
            [new Retarget("net8.0", "net9.0"), new Rule(Ext + "*", "9.0.x", frameworks: f => f == "net9.0")],
            ("Directory.Build.props",
                """
                <Project>
                  <ItemGroup>
                    <PackageReference Include="Microsoft.Extensions.Logging.Abstractions" Version="8.0.0" />
                  </ItemGroup>
                </Project>
                """),
            ("App/App.csproj", Project("net8.0")),
            ("Lib/Lib.csproj", Project("netstandard2.0")));

        Assert.Matches(@"<PackageReference Update=""Microsoft.Extensions.Logging.Abstractions"" Version=""9\.0\.\d+"" />",
            results["App/App.csproj"].Text);
        Assert.False(results.ContainsKey("Directory.Build.props"));
        Assert.False(results.ContainsKey("Lib/Lib.csproj"));
        Assert.StartsWith("9.", Assert.Single(results["App/App.csproj"].Marker!.TargetFrameworks).ResolvedPackages
            .Single(p => p.Name == "Microsoft.Extensions.Logging.Abstractions").ResolvedVersion);
    }

    [Fact]
    public void AReferenceTheProjectsOtherFrameworksKeepIsUpdatedForTheFrameworkThatChanges()
    {
        var results = Run(
            [new Rule(Ext + "*", "10.0.x", frameworks: f => f == "net10.0")],
            ("App/App.csproj",
                """
                <Project Sdk="Microsoft.NET.Sdk">
                  <PropertyGroup>
                    <TargetFrameworks>net8.0;net10.0</TargetFrameworks>
                  </PropertyGroup>
                  <ItemGroup>
                    <PackageReference Include="Microsoft.Extensions.Logging.Abstractions" Version="8.0.0" />
                  </ItemGroup>
                </Project>
                """));

        var app = results["App/App.csproj"];
        Assert.Contains("<PackageReference Include=\"Microsoft.Extensions.Logging.Abstractions\" Version=\"8.0.0\" />", app.Text);
        Assert.Matches(@"<ItemGroup Condition=""'\$\(TargetFramework\)' == 'net10.0'"">\s*<PackageReference Update=""Microsoft.Extensions.Logging.Abstractions"" Version=""10\.0\.\d+"" />",
            app.Text);
        string Resolved(string framework) => app.Marker!.TargetFrameworks.Single(t => t.TargetFrameworkMoniker == framework)
            .ResolvedPackages.Single(p => p.Name == "Microsoft.Extensions.Logging.Abstractions").ResolvedVersion;
        Assert.Equal("8.0.0", Resolved("net8.0"));
        Assert.StartsWith("10.", Resolved("net10.0"));
    }

    [Fact]
    public void ATransitivePinBelowWhatTheGraphNeedsIsRaised()
    {
        var results = Run(
            [new Rule(Ext + "Logging", "10.0.x")],
            ("Directory.Packages.props",
                """
                <Project>
                  <PropertyGroup>
                    <ManagePackageVersionsCentrally>true</ManagePackageVersionsCentrally>
                    <CentralPackageTransitivePinningEnabled>true</CentralPackageTransitivePinningEnabled>
                  </PropertyGroup>
                  <ItemGroup>
                    <PackageVersion Include="Microsoft.Extensions.Logging" Version="9.0.0" />
                    <PackageVersion Include="Microsoft.Extensions.Logging.Abstractions" Version="9.0.0" />
                  </ItemGroup>
                </Project>
                """),
            ("App/App.csproj",
                """
                <Project Sdk="Microsoft.NET.Sdk">
                  <PropertyGroup>
                    <TargetFramework>net10.0</TargetFramework>
                  </PropertyGroup>
                  <ItemGroup>
                    <PackageReference Include="Microsoft.Extensions.Logging" />
                  </ItemGroup>
                </Project>
                """));

        var central = results["Directory.Packages.props"].Text;
        Assert.Matches(@"Include=""Microsoft.Extensions.Logging"" Version=""10\.0\.\d+""", central);
        Assert.Matches(@"Include=""Microsoft.Extensions.Logging.Abstractions"" Version=""10\.0\.\d+""", central);
        Assert.False(results.ContainsKey("App/App.csproj") && results["App/App.csproj"].Text.Contains("Abstractions"));
        Assert.Empty(results.Values.SelectMany(r => r.Warnings));
    }

    [Fact]
    public void AReferenceWhoseCentralVersionPinsItIsRaisedRatherThanRemoved()
    {
        var results = Run(
            [new Rule(Ext + "*", "10.0.x")],
            ("Directory.Packages.props",
                """
                <Project>
                  <PropertyGroup>
                    <ManagePackageVersionsCentrally>true</ManagePackageVersionsCentrally>
                    <CentralPackageTransitivePinningEnabled>true</CentralPackageTransitivePinningEnabled>
                  </PropertyGroup>
                  <ItemGroup>
                    <PackageVersion Include="Microsoft.Extensions.Logging" Version="9.0.0" />
                    <PackageVersion Include="Microsoft.Extensions.Logging.Abstractions" Version="9.0.0" />
                  </ItemGroup>
                </Project>
                """),
            ("App/App.csproj",
                """
                <Project Sdk="Microsoft.NET.Sdk">
                  <PropertyGroup>
                    <TargetFramework>net10.0</TargetFramework>
                  </PropertyGroup>
                  <ItemGroup>
                    <PackageReference Include="Microsoft.Extensions.Logging" />
                    <PackageReference Include="Microsoft.Extensions.Logging.Abstractions" />
                  </ItemGroup>
                </Project>
                """));

        Assert.Matches(@"Include=""Microsoft.Extensions.Logging.Abstractions"" Version=""10\.0\.\d+""", results["Directory.Packages.props"].Text);
        Assert.Empty(results.Values.SelectMany(r => r.Warnings));
    }

    [Fact]
    public void AVersionTheItemDeclaresUnderCentralPackageManagementIsWhereItIsRaised()
    {
        var results = Run(
            [new Rule(Ext + "*", "10.0.x")],
            ("Directory.Packages.props",
                """
                <Project>
                  <PropertyGroup>
                    <ManagePackageVersionsCentrally>true</ManagePackageVersionsCentrally>
                  </PropertyGroup>
                  <ItemGroup>
                    <PackageVersion Include="Microsoft.Extensions.Logging.Abstractions" Version="9.0.0" />
                  </ItemGroup>
                </Project>
                """),
            ("App/App.csproj", Project("net10.0", ("Microsoft.Extensions.Logging.Abstractions", "8.0.0"))));

        Assert.Matches(@"Include=""Microsoft.Extensions.Logging.Abstractions"" Version=""10\.0\.\d+""", results["App/App.csproj"].Text);
        Assert.False(results.ContainsKey("Directory.Packages.props"));
    }

    [Fact]
    public void ConditionsOnTheReplacedFrameworkMoveWithIt()
    {
        var results = Run(
            [new Retarget("net8.0", "net9.0")],
            ("App/App.csproj",
                """
                <Project Sdk="Microsoft.NET.Sdk">
                  <PropertyGroup>
                    <TargetFrameworks>net8.0;netstandard2.0</TargetFrameworks>
                  </PropertyGroup>
                  <ItemGroup Condition="'$(TargetFramework)' == 'net8.0'">
                    <PackageReference Include="Microsoft.Extensions.Logging.Abstractions" Version="8.0.0" />
                  </ItemGroup>
                </Project>
                """));

        var app = results["App/App.csproj"].Text;
        Assert.Contains("<TargetFrameworks>net9.0;netstandard2.0</TargetFrameworks>", app);
        Assert.Contains("Condition=\"'$(TargetFramework)' == 'net9.0'\"", app);
    }

    [Fact]
    public void ReadingTheResolvedPlanBeforeItIsResolvedIsAnError()
    {
        var ctx = new ExecutionContext();
        var plan = DotNetUpgradePlan.Register(ctx, new Retarget("net8.0", "net9.0"));
        Assert.Throws<InvalidOperationException>(() => plan.Resolved);
    }

    [Fact]
    public void APlanWhoseLastGenerateDidNotRunChangesNothing()
    {
        var ctx = new ExecutionContext();
        var first = new Retarget("net8.0", "net9.0");
        var last = new Retarget("net9.0", "net10.0");
        var documents = new CsprojParser().ParseAll([(Project("net8.0"), "App/App.csproj")]);
        DotNetBuildContext.GetOrCreate(ctx).CaptureIfBuildFile(documents[0]);
        DotNetUpgradePlan.Register(ctx, first);
        DotNetUpgradePlan.Register(ctx, last);
        first.Generate(DotNetUpgradePlan.Find(ctx)!, ctx);

        var edited = DotNetUpgradePlan.Editor(first).Visit(documents[0], ctx);
        Assert.Same(documents[0], edited);
        Assert.Equal("The plan was not resolved.", DotNetUpgradePlan.Find(ctx)!.Resolved.CheckFailure);
    }

    [Fact]
    public void ANewCycleStartsANewPlan()
    {
        var ctx = new ExecutionContext();
        var recipe = new Retarget("net8.0", "net9.0");
        var first = DotNetUpgradePlan.Register(ctx, recipe);
        first.Generated(recipe, ctx);
        Assert.NotSame(first, DotNetUpgradePlan.Register(ctx, recipe));
    }

    private sealed record Output(string Text, MSBuildProject? Marker, List<(string Element, string Message)> Warnings);

    private static Dictionary<string, Output> Run(OpenRewrite.Core.Recipe[] recipes, params (string Path, string Text)[] files) =>
        Run(recipes, new ExecutionContext(), files);

    private static Dictionary<string, Output> Run(OpenRewrite.Core.Recipe[] recipes, ExecutionContext ctx, params (string Path, string Text)[] files) =>
        Run(recipes, ctx, d => d, files);

    private static Dictionary<string, Output> Run(OpenRewrite.Core.Recipe[] recipes, ExecutionContext ctx, Func<Document, Document> parsed,
        params (string Path, string Text)[] files)
    {
        var documents = new CsprojParser().ParseAll(files.Select(f => (f.Text, f.Path)).ToList()).Select(parsed).ToList();
        var results = RecipeScheduler.Run(new Composite(recipes), documents.Cast<SourceFile>().ToList(), ctx);
        return results.Where(r => r.After is Document).ToDictionary(
            r => ((Document)r.After!).SourcePath,
            r => new Output(XmlParser.Print((Document)r.After!), ((Document)r.After!).Markers.FindFirst<MSBuildProject>(),
                Warnings((Document)r.After!)));
    }

    private static List<(string Element, string Message)> Warnings(Document document)
    {
        var warnings = new List<(string, string)>();
        void Visit(Tag tag)
        {
            foreach (var warn in tag.Markers.MarkerList.OfType<Markup.Warn>())
                warnings.Add((tag.GetAttributeValue("Include") is { } include ? $"{tag.Name} {include}" : tag.Name, warn.Message));
            foreach (var child in tag.GetChildren())
                Visit(child);
        }
        Visit(document.Root);
        return warnings;
    }

    private static List<DotNetUpgradeResults.Row> Rows(ExecutionContext ctx) =>
        ctx.GetMessage<IDataTableStore>(DataTable<object>.DataTableStoreKey)?
            .GetRows(DotNetUpgradeResults.Instance.Name, DotNetUpgradeResults.Instance.InstanceName).Cast<DotNetUpgradeResults.Row>().ToList() ?? [];

    private static string Project(string framework, params (string Id, string Version)[] packages) =>
        Project(framework, packages, []);

    private static string Project(string framework, (string Id, string Version)[] packages, string[] projects) =>
        $"""
         <Project Sdk="Microsoft.NET.Sdk">
           <PropertyGroup>
             <TargetFramework>{framework}</TargetFramework>
           </PropertyGroup>
           <ItemGroup>
         {string.Join("\n", packages.Select(p => $"    <PackageReference Include=\"{p.Id}\" Version=\"{p.Version}\" />")
             .Concat(projects.Select(p => $"    <ProjectReference Include=\"{p}\" />")))}
           </ItemGroup>
         </Project>
         """;

    private sealed class Composite(OpenRewrite.Core.Recipe[] recipes) : OpenRewrite.Core.Recipe
    {
        public override string DisplayName => "Plan";
        public override string Description => "Planning recipes.";
        public override List<OpenRewrite.Core.Recipe> GetRecipeList() => recipes.ToList();
    }

    private abstract class Planning : ScanningRecipe<DotNetUpgradePlan>
    {
        public override string Description => "A planning recipe of the test.";
        public override DotNetUpgradePlan GetInitialValue(ExecutionContext ctx) => DotNetUpgradePlan.Register(ctx, this);
        public override ITreeVisitor<ExecutionContext> GetScanner(DotNetUpgradePlan acc) => new BuildContextScanner();
        public override ITreeVisitor<ExecutionContext> GetVisitor(DotNetUpgradePlan acc) => DotNetUpgradePlan.Editor(this);

        public override IEnumerable<SourceFile> Generate(DotNetUpgradePlan acc, ExecutionContext ctx)
        {
            Amend(acc, ctx);
            acc.Generated(this, ctx);
            return [];
        }

        protected abstract void Amend(DotNetUpgradePlan plan, ExecutionContext ctx);
    }

    private sealed class Retarget(string from, string to) : Planning
    {
        public override string DisplayName => $"Retarget {from} to {to}";

        protected override void Amend(DotNetUpgradePlan plan, ExecutionContext ctx)
        {
            foreach (var project in plan.Projects(ctx))
            foreach (var framework in project.Frameworks)
                if (TargetFrameworkMatch.Matches(from, framework.Name))
                    plan.ReplaceTargetFramework(this, framework, to, (condition, targets, target) =>
                        targets.Aggregate(condition, (c, t) => Regex.Replace(c, "'" + Regex.Escape(t) + "'", "'" + target + "'", RegexOptions.IgnoreCase)));
        }
    }

    private sealed class Raise(string id, string version) : Planning
    {
        public override string DisplayName => $"Raise {id} to {version}";

        protected override void Amend(DotNetUpgradePlan plan, ExecutionContext ctx)
        {
            foreach (var project in plan.Projects(ctx))
            foreach (var framework in project.Frameworks)
                if (framework.Package(id) != null)
                    plan.RaisePackage(this, framework, id, PackageVersionSpec.Parse(version)!);
        }
    }

    private sealed class Strict : Planning
    {
        public override string DisplayName => "Reject incompatible projects";

        protected override void Amend(DotNetUpgradePlan plan, ExecutionContext ctx) => plan.RejectIncompatibleProjects(this);
    }

    private sealed class RemoveProperty(string name) : Planning
    {
        public override string DisplayName => $"Remove property {name}";

        protected override void Amend(DotNetUpgradePlan plan, ExecutionContext ctx)
        {
            foreach (var project in plan.Projects(ctx))
                plan.RemoveProperty(this, project, name);
        }
    }

    private sealed class RemoveTools(string pattern) : Planning
    {
        public override string DisplayName => $"Remove tools {pattern}";

        protected override void Amend(DotNetUpgradePlan plan, ExecutionContext ctx)
        {
            foreach (var project in plan.Projects(ctx))
                plan.RemoveItems(this, project, "DotNetCliToolReference", pattern);
        }
    }

    private sealed class Rule(string pattern, string version, bool coversTransitive = false, Func<string, bool>? frameworks = null) : Planning
    {
        public override string DisplayName => $"Rule {pattern} at {version}";

        protected override void Amend(DotNetUpgradePlan plan, ExecutionContext ctx) =>
            plan.AddPackageRule(this, new PackageRule(pattern, PackageVersionSpec.Parse(version)!, CoversTransitive: coversTransitive,
                Frameworks: frameworks), ctx);
    }
}
