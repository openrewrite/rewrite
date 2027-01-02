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
using OpenRewrite.Tests.Tree;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Rpc;

public class PatternRpcTest(RpcFixture fixture) : RpcRewriteTest(fixture)
{
    [Theory]
    [MemberData(nameof(PatternTests.Forms), MemberType = typeof(PatternTests))]
    public void PatternsSurviveTheTripToJavaAndBack(string type, string pattern)
    {
        var source = PatternTests.Source(type, pattern);
        var cu = new CSharpParser().Parse(source);
        var server = RewriteRpcServer.Current!;
        server.StoreLocalObject(cu.Id.ToString(), cu);
        var ctxId = Guid.NewGuid().ToString();
        server.StoreLocalObject(ctxId, new ExecutionContext());

        var returned = (CompilationUnit)server.VisitOnRemote("org.openrewrite.csharp.rpc.NewStatementsProbe",
            cu.Id.ToString(), "org.openrewrite.csharp.tree.Cs$CompilationUnit", ctxId,
            new Dictionary<string, object?>());

        Assert.Equal(source, returned.Markers.MarkerList.OfType<SearchResult>().Single().Description);
        Assert.Equal(source, new CSharpPrinter<object>().Print(returned.WithMarkers(cu.Markers)));
    }
}
