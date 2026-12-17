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
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using OpenRewrite.Core;
using OpenRewrite.CSharp;
using OpenRewrite.CSharp.Rpc;
using OpenRewrite.Java;
using OpenRewrite.Test;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Rpc;

public class CalledMethodRpcTest(RpcFixture fixture) : RpcRewriteTest(fixture)
{
    [Fact]
    public async Task CalledMethodsSurviveJavaRoundTrip()
    {
        const string source = """
            struct Money
            {
                public static Money operator +(Money a, Money b) => a;
            }
            class Grid
            {
                public int this[int i] => i;
            }
            class Use
            {
                Money M(Money a, Money b, Grid grid) => grid[0] > 0 ? a + b : a;
            }
            """;
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("CalledMethods", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        var server = RewriteRpcServer.Current!;
        server.StoreLocalObject(cu.Id.ToString(), cu);
        var ctxId = Guid.NewGuid().ToString();
        server.StoreLocalObject(ctxId, new ExecutionContext());

        var returned = (CompilationUnit)server.VisitOnRemote("org.openrewrite.csharp.rpc.CalledMethodProbe",
            cu.Id.ToString(), "org.openrewrite.csharp.tree.Cs$CompilationUnit", ctxId,
            new Dictionary<string, object?>());

        Assert.Equal("Called: Grid.get_Item(1), Money.op_Addition(2)",
            returned.Markers.MarkerList.OfType<SearchResult>().Single().Description);
        var called = new List<CalledMethod>();
        new MarkerCollector(called).Visit(returned, 0);
        Assert.Equal(["get_Item", "op_Addition"], called.Select(c => c.MethodType!.Name));
        Assert.Equal(source, new CSharpPrinter<object>().Print(returned.WithMarkers(cu.Markers)));
    }

    private sealed class MarkerCollector(List<CalledMethod> called) : CSharpVisitor<int>
    {
        public override J? PreVisit(J tree, int p)
        {
            called.AddRange(tree.Markers.MarkerList.OfType<CalledMethod>());
            return tree;
        }
    }
}
