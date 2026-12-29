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
package org.openrewrite.csharp.rpc;

import org.openrewrite.csharp.tree.Cs;
import org.openrewrite.java.marker.NullSafe;
import org.openrewrite.marker.Marker;
import org.openrewrite.rpc.DynamicDispatchRpcCodec;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.RpcSendQueue;

import java.util.UUID;

import static org.openrewrite.java.internal.rpc.JavaSender.spaceRef;
import static org.openrewrite.rpc.Reference.getValueNonNull;

/**
 * Sends the whitespace inside a C# {@code ?.} or {@code ?[} the way C# writes it, so that a
 * {@code ///} documentation comment there travels as the tree it parses to.
 */
public class CSharpNullSafeRpcCodec extends DynamicDispatchRpcCodec<NullSafe> {

    @Override
    public String getSourceFileType() {
        return Cs.CompilationUnit.class.getName();
    }

    @Override
    public Class<? extends NullSafe> getType() {
        return NullSafe.class;
    }

    @Override
    public void rpcSend(NullSafe after, RpcSendQueue q) {
        q.getAndSend(after, Marker::getId);
        q.getAndSend(after, x -> spaceRef(x.getDotPrefix()), space -> new CSharpSender().visitSpace(getValueNonNull(space), q));
    }

    @Override
    public NullSafe rpcReceive(NullSafe before, RpcReceiveQueue q) {
        return before
                .withId(q.receiveAndGet(before.getId(), UUID::fromString))
                .withDotPrefix(q.receive(before.getDotPrefix(), space -> new CSharpReceiver().visitSpace(space, q)));
    }
}
