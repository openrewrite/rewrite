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
using OpenRewrite.Core.Rpc;
using OpenRewrite.Java;
using OpenRewrite.Java.Rpc;

namespace OpenRewrite.Core;

/// <summary>
/// The annotations in front of an array's brackets that aren't part of a type, as in <c>new int @A [2]</c> in Java.
/// </summary>
public sealed class DimensionAnnotations(Guid id, IList<Annotation> annotations) : Marker, IRpcCodec<DimensionAnnotations>
{
    public Guid Id { get; } = id;
    public IList<Annotation> Annotations { get; } = annotations;

    public DimensionAnnotations WithId(Guid id) => id == Id ? this : new(id, Annotations);
    public DimensionAnnotations WithAnnotations(IList<Annotation> annotations) =>
        ReferenceEquals(annotations, Annotations) ? this : new(Id, annotations);

    public void RpcSend(DimensionAnnotations after, RpcSendQueue q)
    {
        q.GetAndSend(after, m => m.Id);
        q.GetAndSendList(after, m => m.Annotations, a => a.Id, a => new JavaSender().Visit(a, q));
    }

    public DimensionAnnotations RpcReceive(DimensionAnnotations before, RpcReceiveQueue q) =>
        before
            .WithId(q.ReceiveAndGet<Guid, string>(before.Id, Guid.Parse))
            .WithAnnotations(q.ReceiveList(before.Annotations, a => (Annotation)new JavaReceiver().VisitNonNull(a, q))!);
}
