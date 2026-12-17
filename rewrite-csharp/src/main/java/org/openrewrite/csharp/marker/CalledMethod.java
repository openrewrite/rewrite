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
package org.openrewrite.csharp.marker;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Value;
import lombok.With;
import org.jspecify.annotations.Nullable;
import org.openrewrite.java.internal.rpc.JavaReceiver;
import org.openrewrite.java.internal.rpc.JavaSender;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.marker.Marker;
import org.openrewrite.rpc.RpcCodec;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.RpcSendQueue;

import java.util.UUID;

import static org.openrewrite.rpc.Reference.asRef;
import static org.openrewrite.rpc.Reference.getValueNonNull;

/**
 * A method that a tree calls although its source names no method. A binary, unary or compound assignment calls a
 * user-defined operator such as {@code op_Addition}. A cast or an implicitly converted expression calls a conversion
 * operator such as {@code op_Implicit}. An element access calls an indexer's {@code get_Item} or {@code set_Item}.
 * A query clause calls a method such as {@code Where}. A tree can carry more than one, such as an indexer's getter
 * and setter in {@code a[i] += 1}.
 */
@Value
@With
public class CalledMethod implements Marker, RpcCodec<CalledMethod> {
    UUID id;

    JavaType.@Nullable Method methodType;

    @JsonCreator
    public CalledMethod(@JsonProperty("id") UUID id, @JsonProperty("methodType") JavaType.@Nullable Method methodType) {
        this.id = id;
        this.methodType = methodType;
    }

    @Override
    public void rpcSend(CalledMethod after, RpcSendQueue q) {
        q.getAndSend(after, Marker::getId);
        q.getAndSend(after, m -> asRef(m.getMethodType()), type -> new JavaSender().visitType(getValueNonNull(type), q));
    }

    @Override
    public CalledMethod rpcReceive(CalledMethod before, RpcReceiveQueue q) {
        return before
                .withId(q.receiveAndGet(before.getId(), UUID::fromString))
                .withMethodType(q.receive(before.getMethodType(), type -> (JavaType.Method) new JavaReceiver().visitType(type, q)));
    }
}
