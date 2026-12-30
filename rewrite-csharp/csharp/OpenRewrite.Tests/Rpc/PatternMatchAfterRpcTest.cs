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
using OpenRewrite.CSharp;
using OpenRewrite.CSharp.Rpc;
using OpenRewrite.CSharp.Template;
using OpenRewrite.Java;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Rpc;

/// <summary>
/// Under <c>mod run</c> recipes see trees received over RPC, not parsed in-process. A pattern
/// holding numeric literals must match such a tree as it matches a freshly parsed one.
/// </summary>
public class PatternMatchAfterRpcTest
{
    private const string SourceFileType = "org.openrewrite.csharp.tree.Cs$CompilationUnit";

    [Theory]
    [InlineData("new DateTime(1970, 1, 1)", "DateTime.UnixEpoch")]
    [InlineData("new DateTimeOffset(1970, 1, 1, 0, 0, 0, TimeSpan.Zero)", "DateTimeOffset.UnixEpoch")]
    [InlineData("new DateTime(1970L, 1, 1)", "DateTime.UnixEpoch")]
    [InlineData("1.5 + 'a'", "0")]
    public void PatternWithLiteralsMatchesReceivedTree(string before, string after)
    {
        var source = $$"""
            using System;
            public class C { public object M() { return {{before}}; } }
            """;
        var received = RoundTrip(new CSharpParser().Parse(source, "C.cs"));

        var visitor = CSharpTemplate.Rewrite(
            CSharpPattern.Expression($"{Raw.Code(before)}"), CSharpTemplate.Expression($"{Raw.Code(after)}"));
        var result = visitor.Visit(received, new ExecutionContext());

        Assert.Equal(source.Replace(before, after), new CSharpPrinter<int>().Print((SourceFile)result!));
    }

    private static J RoundTrip(J tree)
    {
        var data = new List<RpcObjectData>();
        var sendQueue = new RpcSendQueue(1024, batch => data.AddRange(batch), new RpcRefs(),
            SourceFileType, false, Codec.Instance);
        sendQueue.Send(tree, null, null);
        sendQueue.Flush();

        var wire = JsonSerializer.Deserialize<List<RpcObjectData>>(
            JsonSerializer.Serialize(data, RpcJson.Options), RpcJson.Options)!;
        var receiveQueue = new RpcReceiveQueue(wire, new Dictionary<int, object>(), SourceFileType, Codec.Instance);
        return (J)receiveQueue.Receive<object>(null, (Func<object, object>?)null)!;
    }

    private sealed class Codec : IRpcCodec
    {
        public static readonly Codec Instance = new();
        public void RpcSend(object after, RpcSendQueue q) => new CSharpSender().Visit((J)after, q);
        public object RpcReceive(object before, RpcReceiveQueue q) => new CSharpReceiver().Visit((J)before, q)!;
    }
}
