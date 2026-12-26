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
using OpenRewrite.CSharp;
using OpenRewrite.CSharp.Rpc;
using OpenRewrite.Test;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Rpc;

public class PlainTextRpcTest(RpcFixture fixture) : RpcRewriteTest(fixture)
{
    [Fact]
    public void APlainTextFileOfTheJavaPeerIsReceivedWithItsText()
    {
        var text = Assert.IsType<PlainText>(RewriteRpcServer.Current!.ParseOnRemote("App/version.txt", "1.2.3\n", "org.openrewrite.text.PlainText"));

        Assert.Equal("App/version.txt", text.SourcePath);
        Assert.Equal("1.2.3\n", text.Print());
    }

    [Fact]
    public void AProjectReadsAPlainTextFileOfTheJavaPeerWhileThePlanEvaluatesIt() => RewriteRun(
        spec => spec.SetRecipe(new Retarget()),
        new SourceSpec("1.2.3\n", null, "App/version.txt", "org.openrewrite.text.PlainText"),
        CsProj("""
               <Project Sdk="Microsoft.NET.Sdk">
                 <PropertyGroup>
                   <TargetFramework>net9.0</TargetFramework>
                   <VersionPrefix>$([System.IO.File]::ReadAllText('$(MSBuildProjectDirectory)/version.txt').Trim())</VersionPrefix>
                 </PropertyGroup>
               </Project>
               """,
            """
            <Project Sdk="Microsoft.NET.Sdk">
              <PropertyGroup>
                <TargetFramework>net10.0</TargetFramework>
                <VersionPrefix>$([System.IO.File]::ReadAllText('$(MSBuildProjectDirectory)/version.txt').Trim())</VersionPrefix>
              </PropertyGroup>
            </Project>
            """, "App/App.csproj"));

    private sealed class Retarget : ScanningRecipe<DotNetUpgradePlan>
    {
        public override string DisplayName => "Retarget net9.0 to net10.0";
        public override string Description => "A planning recipe of the test.";
        public override DotNetUpgradePlan GetInitialValue(ExecutionContext ctx) => DotNetUpgradePlan.Register(ctx, this);
        public override ITreeVisitor<ExecutionContext> GetScanner(DotNetUpgradePlan acc) => new BuildContextScanner();
        public override ITreeVisitor<ExecutionContext> GetVisitor(DotNetUpgradePlan acc) => DotNetUpgradePlan.Editor(this);

        public override IEnumerable<SourceFile> Generate(DotNetUpgradePlan acc, ExecutionContext ctx)
        {
            foreach (var project in acc.Projects(ctx))
            foreach (var framework in project.Frameworks)
                if (framework.Name == "net9.0")
                    acc.ReplaceTargetFramework(this, framework, "net10.0", (condition, _, _) => condition);
            acc.Generated(this, ctx);
            return [];
        }
    }
}
