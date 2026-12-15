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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.openrewrite.Tree;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JContainer;
import org.openrewrite.java.tree.JLeftPadded;
import org.openrewrite.java.tree.JRightPadded;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TypeTree;
import org.openrewrite.marker.Markers;
import org.openrewrite.rpc.Reference;
import org.openrewrite.rpc.RpcObjectData;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.RpcSendQueue;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static java.util.Collections.emptyList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class JavaReceiverTest {

    private Deque<List<RpcObjectData>> batches;
    private RpcSendQueue sq;
    private RpcReceiveQueue rq;

    @BeforeEach
    void setUp() {
        batches = new ArrayDeque<>();
        String sourceFileType = J.CompilationUnit.class.getName();
        IdentityHashMap<Object, Integer> localRefs = new IdentityHashMap<>();
        sq = new RpcSendQueue(1, e -> batches.addLast(encode(e)), localRefs, sourceFileType, false);
        rq = new RpcReceiveQueue(new HashMap<>(), batches::removeFirst, sourceFileType, null);
    }

    @Test
    void methodInvocationRoundTripPreservesNameType() {
        // given
        JavaType.Method methodType = new JavaType.Method(
                null, 0, null, "foo", null,
                emptyList(), emptyList(),
                emptyList(), emptyList(),
                null, null
        );
        J.Identifier name = new J.Identifier(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                emptyList(), "foo", methodType, null
        );
        J.MethodInvocation original = new J.MethodInvocation(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                null, null, name,
                JContainer.build(Space.EMPTY, emptyList(), Markers.EMPTY),
                methodType
        );

        // when: send as ADD (from null) and receive — exercises the actual JavaSender/JavaReceiver
        sq.send(original, null, null);
        sq.flush();
        J.MethodInvocation received = rq.receive(null);

        // then
        assertThat(received.getMethodType()).isNotNull();
        assertThat(received.getName().getType())
                .as("Name identifier type must survive the sender/receiver round trip")
                .isNotNull();
    }

    @Test
    void methodDeclarationRoundTripPreservesNameAndMethodTypes() {
        // given: a name that is typed apart from the method type, which withName and withMethodType would sync
        JavaType.Method methodType = new JavaType.Method(
                null, 0, null, "foo", null,
                emptyList(), emptyList(),
                emptyList(), emptyList(),
                null, null
        );
        JavaType.Method nameType = methodType.withName("bar");
        J.MethodDeclaration original = new J.MethodDeclaration(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                emptyList(), emptyList(), null, null,
                new J.MethodDeclaration.IdentifierWithAnnotations(new J.Identifier(
                        Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                        emptyList(), "foo", nameType, null
                ), emptyList()),
                JContainer.build(Space.EMPTY, emptyList(), Markers.EMPTY),
                emptyList(), null, null, null,
                methodType
        );

        // when
        sq.send(original, null, null);
        sq.flush();
        J.MethodDeclaration received = rq.receive(null);

        // then
        assertThat(received.getMethodType()).isNotNull();
        assertThat(received.getMethodType().getName()).isEqualTo("foo");
        assertThat(received.getName().getType()).isInstanceOf(JavaType.Method.class);
        assertThat(((JavaType.Method) received.getName().getType()).getName()).isEqualTo("bar");
    }

    @Test
    void typeParameterWithTypeBoundsRoundTrips() {
        // given
        J.Identifier lower = new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                emptyList(), "Null", null, null);
        J.Identifier upper = new J.Identifier(Tree.randomId(), Space.SINGLE_SPACE, Markers.EMPTY,
                emptyList(), "AnyRef", null, null);
        J.TypeParameter original = new J.TypeParameter(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), emptyList(),
                new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), "T", null, null),
                JContainer.build(Space.EMPTY, List.of(
                        JRightPadded.build(new J.TypeBound(Tree.randomId(), Space.SINGLE_SPACE, Markers.EMPTY,
                                J.TypeBound.Kind.Lower, lower)),
                        JRightPadded.build(new J.TypeBound(Tree.randomId(), Space.SINGLE_SPACE, Markers.EMPTY,
                                J.TypeBound.Kind.Upper, upper))
                ), Markers.EMPTY)
        );

        // when
        sq.send(original, null, null);
        sq.flush();
        J.TypeParameter received = rq.receive(null);

        // then
        assertThat(received.getBounds()).hasSize(2);
        J.TypeBound receivedLower = (J.TypeBound) received.getBounds().get(0);
        J.TypeBound receivedUpper = (J.TypeBound) received.getBounds().get(1);
        assertThat(receivedLower.getKind()).isEqualTo(J.TypeBound.Kind.Lower);
        assertThat(receivedLower.getPrefix()).isEqualTo(Space.SINGLE_SPACE);
        assertThat(((J.Identifier) receivedLower.getBoundedType()).getSimpleName()).isEqualTo("Null");
        assertThat(receivedUpper.getKind()).isEqualTo(J.TypeBound.Kind.Upper);
        assertThat(((J.Identifier) receivedUpper.getBoundedType()).getSimpleName()).isEqualTo("AnyRef");
        assertThat(receivedUpper.getBoundedType().getPrefix()).isEqualTo(Space.SINGLE_SPACE);
    }

    @Test
    void nullRightPaddedAfterBecomesEmptyOnReceive() {
        // given: an argument whose right-padded `after` was left null (as an under-populated sender can produce)
        J.Identifier arg = new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                emptyList(), "x", null, null);
        JRightPadded<Expression> paddedArg = new JRightPadded<>(arg, null, Markers.EMPTY);
        J.MethodInvocation original = new J.MethodInvocation(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                null, null,
                new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                        emptyList(), "foo", null, null),
                JContainer.build(Space.EMPTY, new ArrayList<>(List.of(paddedArg)), Markers.EMPTY),
                null
        );

        // when
        sq.send(original, null, null);
        sq.flush();
        J.MethodInvocation received = rq.receive(null);

        // then
        assertThat(received.getPadding().getArguments().getPadding().getElements().get(0).getAfter())
                .as("A null JRightPadded.after must be normalized to Space.EMPTY on receive")
                .isEqualTo(Space.EMPTY);
    }

    @Test
    void nullLeftPaddedBeforeBecomesEmptyOnReceive() {
        // given: a field access whose left-padded name `before` was left null
        J.Identifier target = new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                emptyList(), "a", null, null);
        J.Identifier field = new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                emptyList(), "b", null, null);
        JLeftPadded<J.Identifier> name = new JLeftPadded<>(null, field, Markers.EMPTY);
        J.FieldAccess original = new J.FieldAccess(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY, target, name, null);

        // when
        sq.send(original, null, null);
        sq.flush();
        J.FieldAccess received = rq.receive(null);

        // then
        assertThat(received.getPadding().getName().getBefore())
                .as("A null JLeftPadded.before must be normalized to Space.EMPTY on receive")
                .isEqualTo(Space.EMPTY);
    }

    @Test
    void nullRightPaddedMarkersBecomesEmptyOnReceive() {
        // given: an argument whose right-padded `markers` was left null
        J.Identifier arg = new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                emptyList(), "x", null, null);
        JRightPadded<Expression> paddedArg = new JRightPadded<>(arg, Space.EMPTY, null);
        J.MethodInvocation original = new J.MethodInvocation(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                null, null,
                new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                        emptyList(), "foo", null, null),
                JContainer.build(Space.EMPTY, new ArrayList<>(List.of(paddedArg)), Markers.EMPTY),
                null
        );

        // when
        sq.send(original, null, null);
        sq.flush();
        J.MethodInvocation received = rq.receive(null);

        // then
        assertThat(received.getPadding().getArguments().getPadding().getElements().get(0).getMarkers())
                .as("A null JRightPadded.markers must be normalized to Markers.EMPTY on receive")
                .isEqualTo(Markers.EMPTY);
    }

    @Test
    void nullLeftPaddedMarkersBecomesEmptyOnReceive() {
        // given: a field access whose left-padded name `markers` was left null
        J.Identifier target = new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                emptyList(), "a", null, null);
        J.Identifier field = new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                emptyList(), "b", null, null);
        JLeftPadded<J.Identifier> name = new JLeftPadded<>(Space.EMPTY, field, null);
        J.FieldAccess original = new J.FieldAccess(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY, target, name, null);

        // when
        sq.send(original, null, null);
        sq.flush();
        J.FieldAccess received = rq.receive(null);

        // then
        assertThat(received.getPadding().getName().getMarkers())
                .as("A null JLeftPadded.markers must be normalized to Markers.EMPTY on receive")
                .isEqualTo(Markers.EMPTY);
    }

    @Test
    void changingOneSlotOfSharedTypeLeavesOtherSlotsUntouched() {
        // given: two arguments whose type attribution is one and the same JavaType instance
        JavaType.ShallowClass sharedType = JavaType.ShallowClass.build("java.util.List");
        J.Identifier a = new J.Identifier(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                emptyList(), "a", sharedType, null
        );
        J.Identifier b = new J.Identifier(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                emptyList(), "b", sharedType, null
        );
        J.MethodInvocation original = new J.MethodInvocation(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                null, null,
                new J.Identifier(Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                        emptyList(), "foo", null, null),
                JContainer.build(Space.EMPTY,
                        new ArrayList<>(List.of(JRightPadded.build((Expression) a), JRightPadded.build((Expression) b))),
                        Markers.EMPTY),
                null
        );
        sq.send(original, null, null);
        sq.flush();
        J.MethodInvocation receivedBefore = rq.receive(null);

        // when: a recipe changes only argument `a`'s type to a different instance of the same class
        J.MethodInvocation after = original.withArguments(List.of(
                a.withType(JavaType.ShallowClass.build("java.util.ArrayList")), b));
        sq.send(after, original, null);
        sq.flush();
        J.MethodInvocation received = rq.receive(receivedBefore);

        // then
        assertThat(((JavaType.FullyQualified) received.getArguments().get(0).getType()).getFullyQualifiedName())
                .isEqualTo("java.util.ArrayList");
        assertThat(((JavaType.FullyQualified) received.getArguments().get(1).getType()).getFullyQualifiedName())
                .as("The unchanged slot aliases the receiver's cached instance, which must not be mutated")
                .isEqualTo("java.util.List");
    }

    @Test
    void changedBooleanOfLeftPaddedIsReceived() {
        // given
        J.Import original = new J.Import(
                Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                JLeftPadded.build(true).withBefore(Space.SINGLE_SPACE),
                TypeTree.build("java.util.Collections.emptyList"),
                null
        );
        sq.send(original, null, null);
        sq.flush();
        J.Import receivedBefore = rq.receive(null);

        // when
        J.Import after = original.withStatic(false);
        sq.send(after, original, null);
        sq.flush();
        J.Import received = rq.receive(receivedBefore);

        // then
        assertThat(receivedBefore.isStatic()).isTrue();
        assertThat(received.isStatic()).isFalse();
    }

    @Test
    void diffOfDistinctCyclicTypeGraphsRoundTripsWithCycleIntact() {
        // given: two isomorphic but distinct instances of a cyclic type graph
        // (node -> interfaces -> parameterized -> typeParameters -> node), as arise when
        // the same type is materialized twice with different reference identity
        JavaType.Class node1 = cyclicNode();
        JavaType.Class node2 = cyclicNode();
        sq.send(Reference.asRef(node1), null, () -> new JavaTypeSender().visit(node1, sq));
        sq.flush();
        JavaType.Class received1 = rq.receive(null, t -> (JavaType.Class) new JavaTypeReceiver().visit(t, rq));

        // when: the slot's value changes to the other instance; the send must terminate
        // (a delta walk without cycle handling would recurse forever) and the receiver
        // must close the cycle by identity through its ref table
        sq.send(Reference.asRef(node2), Reference.asRef(node1), () -> new JavaTypeSender().visit(node2, sq));
        sq.flush();
        JavaType.Class received2 = rq.receive(received1, t -> (JavaType.Class) new JavaTypeReceiver().visit(t, rq));

        // then
        assertThat(received2).isNotSameAs(received1);
        JavaType.Parameterized iface = (JavaType.Parameterized) received2.getInterfaces().get(0);
        assertThat(iface.getTypeParameters().get(0))
                .as("The received graph's back edge must resolve to the enclosing node itself")
                .isSameAs(received2);
    }

    static Stream<Arguments> literalValuesAsJsonDecodesThem() {
        return Stream.of(
                arguments(JavaType.Primitive.Char, 91, '['),
                arguments(JavaType.Primitive.Char, "[", '['),
                arguments(JavaType.Primitive.Byte, 127, (byte) 127),
                arguments(JavaType.Primitive.Short, 191, (short) 191),
                arguments(JavaType.Primitive.Long, 5, 5L),
                arguments(JavaType.Primitive.Int, 5L, 5),
                arguments(JavaType.Primitive.Float, 0.5, 0.5f),
                arguments(JavaType.Primitive.Double, 1, 1.0),
                arguments(JavaType.Primitive.Double, new BigInteger("100000000000000000000"), 1e20)
        );
    }

    @ParameterizedTest
    @MethodSource("literalValuesAsJsonDecodesThem")
    void literalValueTakesTheBoxClassOfItsType(JavaType.Primitive type, Object onTheWire, Object expected) {
        // when
        J.Literal received = sendAndReceive(literal(onTheWire, type));

        // then
        assertThat(received.getValue()).isEqualTo(expected);
    }

    @Test
    void literalValueTheTypeCannotHoldIsLeftAsReceived() {
        // when: each value is one its type cannot hold
        J.Literal supplementary = sendAndReceive(literal(0x1F600, JavaType.Primitive.Char));
        J.Literal outOfRange = sendAndReceive(literal(191, JavaType.Primitive.Byte));
        J.Literal tooPrecise = sendAndReceive(literal(0.1 + 0.2, JavaType.Primitive.Float));

        // then
        assertThat(supplementary.getValue()).isEqualTo(0x1F600);

        assertThat(outOfRange.getValue()).isEqualTo(191);

        assertThat(tooPrecise.getValue()).isEqualTo(0.1 + 0.2);
    }

    private static J.Literal literal(Object value, JavaType.Primitive type) {
        return new J.Literal(Tree.randomId(), Space.EMPTY, Markers.EMPTY, value, String.valueOf(value), null, type);
    }

    private J.Literal sendAndReceive(J.Literal literal) {
        sq.send(literal, null, null);
        sq.flush();
        return rq.receive(null);
    }

    private JavaType.Class cyclicNode() {
        JavaType.ShallowClass iface = JavaType.ShallowClass.build("com.example.ISelf");
        JavaType.Parameterized param = new JavaType.Parameterized(null, iface, null);
        JavaType.Class node = new JavaType.Class(null, 1, "com.example.Node", JavaType.FullyQualified.Kind.Class,
                null, null, null, null, null, null, null);
        node.unsafeSet(null, null, null, null, List.of(param), null, null);
        param.unsafeSet(iface, List.of(node));
        return node;
    }

    private List<RpcObjectData> encode(List<RpcObjectData> batch) {
        List<RpcObjectData> encoded = new ArrayList<>();
        for (RpcObjectData data : batch) {
            if (data.getValue() instanceof UUID || data.getValue() instanceof Path) {
                encoded.add(new RpcObjectData(data.getState(), data.getValueType(), data.getValue().toString(), data.getRef(), false));
            } else if (data.getValue() instanceof Enum) {
                encoded.add(new RpcObjectData(data.getState(), data.getValueType(), ((Enum<?>) data.getValue()).name(), data.getRef(), false));
            } else {
                encoded.add(data);
            }
        }
        return encoded;
    }
}
