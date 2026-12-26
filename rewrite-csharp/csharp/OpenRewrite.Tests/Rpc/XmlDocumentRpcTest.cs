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
using OpenRewrite.Xml;
using OpenRewrite.Xml.Rpc;
using Rewrite.Core.Rpc;

namespace OpenRewrite.Tests.Rpc;

public class XmlDocumentRpcTest
{
    [Fact]
    public void SeveralTopLevelElementsRoundTrip()
    {
        var document = new XmlParser().Parse("<head/>");
        var head = document.Root!;
        var body = TagExtensions.BuildTag("<body></body>").WithPrefix("\n");
        var original = document.WithRoots([Text("text"), head, body]);

        var received = RoundTrip(original, null);

        Assert.Equal(original.Roots.Select(r => r.Id), received.Roots.Select(r => r.Id));
        Assert.Equal(head.Id, received.Root!.Id);
        Assert.Equal("text<head/>\n<body></body>", XmlParser.Print(received));

        var footer = TagExtensions.BuildTag("<footer/>").WithPrefix("\n");
        var changed = original.WithRoots([original.Roots[0], original.Roots[2], Text("\nmore"), footer]);

        var receivedChange = RoundTrip(changed, original, received);

        Assert.Equal(changed.Roots.Select(r => r.Id), receivedChange.Roots.Select(r => r.Id));
        Assert.Equal(body.Id, receivedChange.Root!.Id);
        Assert.Equal("text\n<body></body>\nmore\n<footer/>", XmlParser.Print(receivedChange));
    }

    private static CharData Text(string text) => new(Guid.NewGuid(), "", Markers.Empty, false, text, "");

    private static Document RoundTrip(Document after, Document? before, Document? receivedBefore = null)
    {
        var data = new List<RpcObjectData>();
        var sendQueue = new RpcSendQueue(1024, batch => data.AddRange(batch), new RpcRefs(), null, false,
            XmlCodec.Instance);
        sendQueue.Send(after, before, null);
        sendQueue.Flush();

        var wire = JsonSerializer.Deserialize<List<RpcObjectData>>(
            JsonSerializer.Serialize(data, RpcJson.Options), RpcJson.Options)!;
        return new RpcReceiveQueue(wire, new Dictionary<int, object>(), null, XmlCodec.Instance)
            .Receive(receivedBefore)!;
    }

    private sealed class XmlCodec : IRpcCodec
    {
        public static readonly XmlCodec Instance = new();

        public void RpcSend(object after, RpcSendQueue q) => new XmlSender().Visit((OpenRewrite.Xml.Xml)after, q);

        public object RpcReceive(object before, RpcReceiveQueue q) =>
            new XmlReceiver().Visit((OpenRewrite.Xml.Xml)before, q)!;
    }
}
