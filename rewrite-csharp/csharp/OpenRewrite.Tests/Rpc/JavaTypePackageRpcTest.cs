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
using OpenRewrite.Core.Rpc;
using OpenRewrite.Java;
using OpenRewrite.Java.Rpc;
using Rewrite.Core.Rpc;

namespace OpenRewrite.Tests.Rpc;

public class JavaTypePackageRpcTest
{
    [Fact]
    public void PackageOfClassRoundTrips()
    {
        // NullMarked's own package is marked with it, so the graph is cyclic
        var jspecify = new JavaType.Package("org.jspecify.annotations", null);
        var nullMarked = new JavaType.Class { FullyQualifiedName = "org.jspecify.annotations.NullMarked", Package = jspecify };
        jspecify.Annotations = [new JavaType.Annotation(nullMarked, [])];
        var cls = new JavaType.Class
        {
            FullyQualifiedName = "Example.Foo",
            Package = new JavaType.Package("Example", [new JavaType.Annotation(nullMarked, [])])
        };

        var received = RoundTrip(cls);

        Assert.NotNull(received.Package);
        Assert.Equal("Example", received.Package!.FullyQualifiedName);
        var receivedNullMarked = Assert.IsAssignableFrom<JavaType.Class>(
            Assert.IsType<JavaType.Annotation>(received.Package.Annotations![0]).AnnotationType);
        Assert.Equal("org.jspecify.annotations.NullMarked", receivedNullMarked.FullyQualifiedName);
        Assert.Same(receivedNullMarked,
            Assert.IsType<JavaType.Annotation>(receivedNullMarked.Package!.Annotations![0]).AnnotationType);
    }

    [Fact]
    public void ClassWithoutPackageRoundTrips()
    {
        var received = RoundTrip(new JavaType.Class { FullyQualifiedName = "Example.Foo" });
        Assert.Equal("Example.Foo", received.FullyQualifiedName);
        Assert.Null(received.Package);
    }

    private static JavaType.Class RoundTrip(JavaType.Class cls)
    {
        var data = new List<RpcObjectData>();
        var sq = new RpcSendQueue(1024, batch => data.AddRange(batch), new RpcRefs(), null, false);
        sq.Send(Reference.AsRef(cls), null, () => new JavaSender().VisitType(cls, sq));
        sq.Flush();
        var wire = JsonSerializer.Deserialize<List<RpcObjectData>>(
            JsonSerializer.Serialize(data, RpcJson.Options), RpcJson.Options)!;
        var rq = new RpcReceiveQueue(wire, new Dictionary<int, object>(), null);
        return Assert.IsAssignableFrom<JavaType.Class>(
            rq.Receive<JavaType>(null, t => new JavaReceiver().VisitType(t, rq)!));
    }
}
