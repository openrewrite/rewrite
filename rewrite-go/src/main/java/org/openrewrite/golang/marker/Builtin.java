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
package org.openrewrite.golang.marker;

import lombok.Value;
import lombok.With;
import org.openrewrite.marker.Marker;
import org.openrewrite.rpc.RpcCodec;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.RpcSendQueue;

import java.util.UUID;

/**
 * Marks an identifier resolved to Go's predeclared universe, and invocations of predeclared functions.
 * It distinguishes {@code true}, {@code false}, {@code nil}, type names and functions from user declarations
 * with the same spelling. The parser emits it from the type checker's binding, never from the name alone.
 */
@Value
@With
public class Builtin implements Marker, RpcCodec<Builtin> {
    UUID id;

    @Override
    public void rpcSend(Builtin after, RpcSendQueue q) {
        q.getAndSend(after, Marker::getId);
    }

    @Override
    public Builtin rpcReceive(Builtin before, RpcReceiveQueue q) {
        return before.withId(q.receiveAndGet(before.getId(), UUID::fromString));
    }
}
