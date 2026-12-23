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

import lombok.Value;
import lombok.With;
import org.openrewrite.csharp.rpc.CSharpReceiver;
import org.openrewrite.csharp.rpc.CSharpSender;
import org.openrewrite.java.tree.Space;
import org.openrewrite.marker.Marker;
import org.openrewrite.rpc.RpcCodec;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.RpcSendQueue;

import java.util.UUID;

import static org.openrewrite.java.internal.rpc.JavaSender.spaceRef;
import static org.openrewrite.rpc.Reference.getValueNonNull;

/**
 * The spaces before each parenthesis of a {@link org.openrewrite.csharp.tree.Cs.ConstructorConstraint}, as in
 * {@code where T : new ( )}. One without it prints {@code new()}.
 */
@Value
@With
public class ConstraintParentheses implements Marker, RpcCodec<ConstraintParentheses> {
    UUID id;
    Space prefix;
    Space inside;

    @Override
    public void rpcSend(ConstraintParentheses after, RpcSendQueue q) {
        q.getAndSend(after, Marker::getId);
        q.getAndSend(after, x -> spaceRef(x.getPrefix()), space -> new CSharpSender().visitSpace(getValueNonNull(space), q));
        q.getAndSend(after, x -> spaceRef(x.getInside()), space -> new CSharpSender().visitSpace(getValueNonNull(space), q));
    }

    @Override
    public ConstraintParentheses rpcReceive(ConstraintParentheses before, RpcReceiveQueue q) {
        return before
                .withId(q.receiveAndGet(before.getId(), UUID::fromString))
                .withPrefix(q.receive(before.getPrefix(), space -> new CSharpReceiver().visitSpace(space, q)))
                .withInside(q.receive(before.getInside(), space -> new CSharpReceiver().visitSpace(space, q)));
    }
}
