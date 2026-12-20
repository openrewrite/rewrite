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
package org.openrewrite.java.internal.rpc;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.rpc.Reference;
import org.openrewrite.rpc.RpcObjectData;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.RpcSendQueue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;

import static java.util.Collections.emptyList;
import static org.assertj.core.api.Assertions.assertThat;

class JavaTypeParameterNamesRpcTest {

    @Test
    void sendsOnlyTheParameterNamesAMethodRecords() {
        JavaType.Class owner = new JavaType.Class(null, 0L, "com.example.Foo",
                JavaType.FullyQualified.Kind.Class, null, null, null, null, null, null, null);
        JavaType.Method method = new JavaType.Method(null, 0L, owner, "bar", JavaType.Primitive.Void,
                emptyList(), List.of(JavaType.Primitive.Int, JavaType.Primitive.Int), emptyList(), emptyList(), null,
                emptyList());
        owner.unsafeSet(emptyList(), null, null, emptyList(), emptyList(), emptyList(), List.of(method));

        JavaType.Method received = sendAndReceive(owner).getMethods().get(0);

        assertThat(received.getRecordedParameterNames()).isEmpty();
        assertThat(received.getParameterNames()).containsExactly("arg0", "arg1");
    }

    private static JavaType.Class sendAndReceive(JavaType.Class original) {
        List<RpcObjectData> messages = new ArrayList<>();
        RpcSendQueue sq = new RpcSendQueue(1_000_000, messages::addAll, new IdentityHashMap<>(), null, false);
        sq.send(Reference.asRef(original), null, () -> new JavaTypeSender().visit(original, sq));
        sq.flush();

        RpcReceiveQueue rq = new RpcReceiveQueue(new HashMap<>(), () -> messages, null, null);
        JavaTypeReceiver receiver = new JavaTypeReceiver();
        return (JavaType.Class) rq.receive((JavaType) null, jt -> (JavaType) receiver.visit(jt, rq));
    }
}
