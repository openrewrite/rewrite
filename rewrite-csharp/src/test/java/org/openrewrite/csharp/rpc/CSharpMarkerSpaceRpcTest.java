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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.openrewrite.Cursor;
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.csharp.marker.ConstraintParentheses;
import org.openrewrite.csharp.marker.RecordClass;
import org.openrewrite.csharp.marker.SemicolonPrefix;
import org.openrewrite.csharp.marker.Struct;
import org.openrewrite.csharp.tree.Cs;
import org.openrewrite.csharp.tree.CsDocComment;
import org.openrewrite.java.marker.NullSafe;
import org.openrewrite.java.marker.TrailingComma;
import org.openrewrite.java.tree.Comment;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TextComment;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.Markers;
import org.openrewrite.rpc.RpcCodec;
import org.openrewrite.rpc.RpcObjectData;
import org.openrewrite.rpc.RpcReceiveQueue;
import org.openrewrite.rpc.RpcSendQueue;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.Tree.randomId;

/**
 * The markers of a C# tree that hold whitespace send it as C# sends any space, so a {@code ///}
 * comment in it makes the round trip as the tree it parses to. rewrite-python is on this classpath,
 * as it is on the Moderne CLI's, and it registers a codec of its own for trailing commas.
 */
class CSharpMarkerSpaceRpcTest {

    private static final String SOURCE_FILE_TYPE = Cs.CompilationUnit.class.getName();

    @Test
    void aCSharpTrailingCommaUsesTheCSharpCodec() {
        TrailingComma trailingComma = new TrailingComma(randomId(), Space.EMPTY);

        assertThat(RpcCodec.forInstance(trailingComma, "org.openrewrite.python.tree.Py$CompilationUnit"))
                .as("rewrite-python is on the classpath, as it is on the CLI's")
                .extracting(codec -> codec.getClass().getName())
                .isEqualTo("org.openrewrite.python.internal.rpc.PythonTrailingCommaRpcCodec");
        assertThat(RpcCodec.forInstance(trailingComma, SOURCE_FILE_TYPE)).isInstanceOf(CSharpTrailingCommaRpcCodec.class);
    }

    @ParameterizedTest
    @EnumSource(SpaceMarker.class)
    void aDocCommentInTheSpaceOfAMarkerMakesTheRoundTrip(SpaceMarker kind) {
        Space sent = docCommentThenLineComment();

        Space received = kind.space.apply(roundTrip(kind.marker.apply(sent)));

        assertThat(received.getComments()).hasSize(2);
        assertThat(received.getComments().get(0)).isInstanceOf(CsDocComment.DocComment.class);
        assertThat(received.getComments().get(1)).isInstanceOf(TextComment.class);
        assertThat(print(received)).isEqualTo(print(sent));
    }

    enum SpaceMarker {
        TRAILING_COMMA(s -> new TrailingComma(randomId(), s), m -> ((TrailingComma) m).getSuffix()),
        NULL_SAFE(s -> new NullSafe(randomId(), s), m -> ((NullSafe) m).getDotPrefix()),
        STRUCT(s -> new Struct(randomId(), s), m -> ((Struct) m).getPrefix()),
        RECORD_CLASS(s -> new RecordClass(randomId(), s), m -> ((RecordClass) m).getPrefix()),
        SEMICOLON_PREFIX(s -> new SemicolonPrefix(randomId(), s), m -> ((SemicolonPrefix) m).getPrefix()),
        CONSTRAINT_PARENTHESES_PREFIX(s -> new ConstraintParentheses(randomId(), s, Space.EMPTY), m -> ((ConstraintParentheses) m).getPrefix()),
        CONSTRAINT_PARENTHESES_INSIDE(s -> new ConstraintParentheses(randomId(), Space.EMPTY, s), m -> ((ConstraintParentheses) m).getInside());

        final Function<Space, Marker> marker;
        final Function<Marker, Space> space;

        SpaceMarker(Function<Space, Marker> marker, Function<Marker, Space> space) {
            this.marker = marker;
            this.space = space;
        }
    }

    /**
     * Sends a marker the way a tree sends its markers, and receives it back.
     */
    private static Marker roundTrip(Marker marker) {
        Deque<List<RpcObjectData>> batches = new ArrayDeque<>();
        RpcSendQueue sq = new RpcSendQueue(1, e -> batches.addLast(encode(e)), new IdentityHashMap<>(), SOURCE_FILE_TYPE, false);
        RpcReceiveQueue rq = new RpcReceiveQueue(new HashMap<>(), batches::removeFirst, SOURCE_FILE_TYPE, null);

        sq.send(Markers.build(List.of(marker)), null, null);
        sq.flush();
        Markers received = rq.receive(null);

        assertThat(batches).as("every message sent was read").isEmpty();
        return received.getMarkers().get(0);
    }

    /**
     * The whitespace after the trailing comma of:
     * <pre>
     * enum E
     * {
     *     A,
     *     /// &lt;summary&gt;
     *     /// B
     *     /// &lt;/summary&gt;
     *     //B
     * }
     * </pre>
     */
    private static Space docCommentThenLineComment() {
        CsDocComment summary = new CsDocComment.XmlElement(randomId(), Markers.EMPTY, "summary",
                List.of(), List.of(), List.of(lineBreak("\n    ///"), text(" B"), lineBreak("\n    ///"), text(" ")), List.of());
        CsDocComment.DocComment doc = new CsDocComment.DocComment(randomId(), Markers.EMPTY,
                List.of(text(" "), summary), "\n    ");
        return Space.build("\n    ", List.of(doc, new TextComment(false, "B", "\n", Markers.EMPTY)));
    }

    private static CsDocComment.XmlText text(String value) {
        return new CsDocComment.XmlText(randomId(), Markers.EMPTY, value);
    }

    private static CsDocComment.LineBreak lineBreak(String margin) {
        return new CsDocComment.LineBreak(randomId(), margin, Markers.EMPTY);
    }

    private static String print(Space space) {
        PrintOutputCapture<Integer> p = new PrintOutputCapture<>(0);
        p.append(space.getWhitespace());
        for (Comment comment : space.getComments()) {
            comment.printComment(new Cursor(null, Cursor.ROOT_VALUE), p);
            p.append(comment.getSuffix());
        }
        return p.getOut();
    }

    private static List<RpcObjectData> encode(List<RpcObjectData> batch) {
        List<RpcObjectData> encoded = new ArrayList<>();
        for (RpcObjectData data : batch) {
            if (data.getValue() instanceof UUID || data.getValue() instanceof Path) {
                encoded.add(new RpcObjectData(data.getState(), data.getValueType(), data.getValue().toString(), data.getRef(), false));
            } else {
                encoded.add(data);
            }
        }
        return encoded;
    }
}
