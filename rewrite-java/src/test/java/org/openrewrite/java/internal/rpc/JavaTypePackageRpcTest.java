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

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.rpc.Reference;
import org.openrewrite.rpc.RpcObjectData;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.RpcSendQueue;

import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;

class JavaTypePackageRpcTest {

    @Test
    void roundTripsPackageOfClass() {
        // org.jspecify.annotations.NullMarked is itself in a package its own annotation marks, so the graph is cyclic
        JavaType.Package jspecify = new JavaType.Package("org.jspecify.annotations", null);
        JavaType.Class nullMarked = classIn("org.jspecify.annotations.NullMarked", JavaType.FullyQualified.Kind.Annotation, jspecify);
        jspecify.unsafeSet("org.jspecify.annotations", singletonList(new JavaType.Annotation(nullMarked, emptyList())));

        JavaType.Package pkg = new JavaType.Package("com.example",
          singletonList(new JavaType.Annotation(nullMarked, emptyList())));
        JavaType.Class original = classIn("com.example.Foo", JavaType.FullyQualified.Kind.Class, pkg);

        JavaType.Class received = (JavaType.Class) sendAndReceive(original);

        JavaType.Package receivedPkg = received.getPackage();
        assertThat(receivedPkg).isNotNull();
        assertThat(receivedPkg.getFullyQualifiedName()).isEqualTo("com.example");
        assertThat(receivedPkg.getAnnotations())
          .extracting(JavaType.FullyQualified::getFullyQualifiedName)
          .containsExactly("org.jspecify.annotations.NullMarked");

        JavaType.FullyQualified receivedNullMarked = ((JavaType.Annotation) receivedPkg.getAnnotations().get(0)).getType();
        JavaType.Package receivedJspecify = receivedNullMarked.getPackage();
        assertThat(receivedJspecify).isNotNull();
        assertThat(((JavaType.Annotation) receivedJspecify.getAnnotations().get(0)).getType()).isSameAs(receivedNullMarked);
    }

    @Test
    void roundTripsClassWithoutPackage() {
        JavaType.Class received = (JavaType.Class) sendAndReceive(
          classIn("com.example.Foo", JavaType.FullyQualified.Kind.Class, null));
        assertThat(received.getFullyQualifiedName()).isEqualTo("com.example.Foo");
        assertThat(received.getPackage()).isNull();
    }

    private static JavaType.Class classIn(String fqn, JavaType.FullyQualified.Kind kind, JavaType.@Nullable Package pkg) {
        return new JavaType.Class(null, 1L, fqn, kind, null, null, null, null, null, null, null).unsafeSetPackage(pkg);
    }

    private static JavaType sendAndReceive(JavaType original) {
        Deque<List<RpcObjectData>> batches = new ArrayDeque<>();
        RpcSendQueue sq = new RpcSendQueue(1_000_000, batches::addLast, new IdentityHashMap<>(), null, false);
        sq.send(Reference.asRef(original), null, () -> new JavaTypeSender().visit(original, sq));
        sq.flush();

        List<RpcObjectData> all = new ArrayList<>();
        while (!batches.isEmpty()) {
            all.addAll(batches.removeFirst());
        }
        Deque<List<RpcObjectData>> drain = new ArrayDeque<>();
        drain.add(all);
        RpcReceiveQueue rq = new RpcReceiveQueue(new HashMap<>(), drain::removeFirst, null, null);

        JavaTypeReceiver receiver = new JavaTypeReceiver();
        return rq.receive((JavaType) null, jt -> receiver.visit(jt, rq));
    }
}
