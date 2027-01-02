/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.java.marker;

import lombok.Value;
import lombok.With;
import org.openrewrite.Tree;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.internal.rpc.JavaReceiver;
import org.openrewrite.java.internal.rpc.JavaSender;
import org.openrewrite.java.tree.J;
import org.openrewrite.marker.Marker;
import org.openrewrite.rpc.RpcCodec;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.RpcSendQueue;

import java.util.List;
import java.util.UUID;

/**
 * The annotations in front of an array's brackets that aren't part of a type, as in {@code new int @A [2]},
 * {@code int a @A []} and {@code int m() @A []}. They come before the space that precedes the bracket.
 * {@link JavaVisitor} visits them. The annotations of an array type are in {@link J.ArrayType#getAnnotations()}.
 */
@Value
@With
public class DimensionAnnotations implements Marker, RpcCodec<DimensionAnnotations> {
    UUID id;
    List<J.Annotation> annotations;

    @Override
    public void rpcSend(DimensionAnnotations after, RpcSendQueue q) {
        q.getAndSend(after, Marker::getId);
        q.getAndSendList(after, DimensionAnnotations::getAnnotations, Tree::getId, a -> new JavaSender().visit(a, q));
    }

    @Override
    public DimensionAnnotations rpcReceive(DimensionAnnotations before, RpcReceiveQueue q) {
        return before
                .withId(q.receiveAndGet(before.getId(), UUID::fromString))
                .withAnnotations(q.receiveList(before.getAnnotations(), a -> (J.Annotation) new JavaReceiver().visitNonNull(a, q)));
    }
}
