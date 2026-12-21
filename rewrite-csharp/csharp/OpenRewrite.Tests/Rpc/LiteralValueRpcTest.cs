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
using OpenRewrite.CSharp.Rpc;
using OpenRewrite.Java;

namespace OpenRewrite.Tests.Rpc;

/// <summary>
/// A literal received over RPC keeps the CLR type the parser gave its value. JSON carries no
/// numeric subtype, so every number used to come back as <c>double</c> and recipes matching
/// <c>Value is int</c> missed literals in trees read from a built LST.
/// </summary>
public class LiteralValueRpcTest
{
    public static TheoryData<object, string, JavaType.PrimitiveKind> Literals => new()
    {
        { 2048, "2048", JavaType.PrimitiveKind.Int },
        { 5000000000L, "5000000000L", JavaType.PrimitiveKind.Long },
        { (short)7, "(short)7", JavaType.PrimitiveKind.Short },
        { (sbyte)-3, "(sbyte)-3", JavaType.PrimitiveKind.Byte },
        { 2.5f, "2.5f", JavaType.PrimitiveKind.Float },
        { 1.5d, "1.5", JavaType.PrimitiveKind.Double },
        { 2.0d, "2.0", JavaType.PrimitiveKind.Double },
        { 'x', "'x'", JavaType.PrimitiveKind.Char },
        { true, "true", JavaType.PrimitiveKind.Boolean },
        { "hi", "\"hi\"", JavaType.PrimitiveKind.String },
    };

    [Theory]
    [MemberData(nameof(Literals))]
    public void KeepsTheValueTypeOfTheParsedLiteral(object value, string source, JavaType.PrimitiveKind kind)
    {
        var received = RoundTrip(Literal(value, source, JavaType.Primitive.Of(kind)));

        Assert.Equal(value, received.Value);
        Assert.IsType(value.GetType(), received.Value);
    }

    [Fact]
    public void IntegerWithoutPrimitiveTypeIsLong()
    {
        var received = RoundTrip(Literal(2048, "2048", null));

        Assert.IsType<long>(received.Value);
        Assert.Equal(2048L, received.Value);
    }

    [Fact]
    public void ValueOutsideTheDeclaredKindIsKeptAsWideAsItArrived()
    {
        var received = RoundTrip(Literal(5000000000L, "5000000000", JavaType.Primitive.Of(JavaType.PrimitiveKind.Int)));

        Assert.IsType<long>(received.Value);
        Assert.Equal(5000000000L, received.Value);
    }

    private static Literal Literal(object value, string source, JavaType? type) =>
        new(Guid.NewGuid(), Space.Empty, Markers.Empty, value, source, null, type);

    private static Literal RoundTrip(Literal literal)
    {
        var batches = new Queue<List<RpcObjectData>>();
        var sendQueue = new RpcSendQueue(1, batch => batches.Enqueue(OverTheWire(batch)),
            new RpcRefs(), null, false);
        new CSharpSender().Visit(literal, sendQueue);
        sendQueue.Flush();

        var receiveQueue = new RpcReceiveQueue(new Dictionary<int, object>(), () => batches.Dequeue(), null);
        var empty = new Literal(literal.Id, Space.Empty, Markers.Empty, null, null, null, null);
        return Assert.IsType<Literal>(new CSharpReceiver().Visit(empty, receiveQueue));
    }

    private static List<RpcObjectData> OverTheWire(List<RpcObjectData> batch) =>
        JsonSerializer.Deserialize<List<RpcObjectData>>(
            JsonSerializer.Serialize(batch, RpcJson.Options), RpcJson.Options)!;
}
