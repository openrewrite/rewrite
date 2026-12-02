/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.ruby;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.tree.Rb;
import org.openrewrite.tree.ParseError;
import org.openrewrite.tree.ParsingExecutionContextView;

import java.io.ByteArrayInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RubySourceEncodingTest {
    @ParameterizedTest
    @CsvSource({
      "cp932,windows-31j", "Windows-31J,windows-31j", "Shift_JIS,Shift_JIS",
      "sjis,windows-31j", "EUC-JP,EUC-JP", "UTF-8,UTF-8"
    })
    void magicEncodingControlsNamesValuesAndBytes(String encoding, String javaEncoding) {
        Charset charset = Charset.forName(javaEncoding);
        String source = "# coding: " + encoding + "\n名前 = \"日本語\"\nputs 名前\n";
        Rb.CompilationUnit cu = roundTrip(source, charset);
        J.Assignment assignment = (J.Assignment) cu.getStatements().getFirst();
        assertThat(((J.Identifier) assignment.getVariable()).getSimpleName()).isEqualTo("名前");
        assertThat(((J.Literal) assignment.getAssignment()).getValue()).isEqualTo("日本語");
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "# vim: set fileencoding=shift_jis", "# -*- coding: shift_jis -*-",
      "# encoding: Shift_JIS", "# CODING: shift_jis", "#!/usr/bin/env ruby\n# coding: shift_jis",
      "  # coding: shift_jis", "# -*- mode: ruby; coding: shift_jis; -*-"
    })
    void rubyRecognizesEncodingCommentForms(String header) {
        roundTrip(header + "\nputs \"日本語\"\n", Charset.forName("Shift_JIS"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n", ""})
    void preservesLineEndingsAndMissingFinalNewline(String newline) {
        roundTrip("# coding: cp932\r\nputs \"日本語\"" + newline, Charset.forName("windows-31j"));
    }

    @Test
    void binaryEncodingPreservesHighBytes() {
        String source = "# coding: ASCII-8BIT\nvalue = \"" +
                        new String(new byte[]{(byte) 0x80, (byte) 0xff, (byte) 0x81}, StandardCharsets.ISO_8859_1) +
                        "\"\n";
        roundTrip(source, StandardCharsets.ISO_8859_1);
    }

    @Test
    void encodingOverridesContextForOnlyItsOwnFile() {
        InMemoryExecutionContext ctx = new InMemoryExecutionContext(t -> {});
        ParsingExecutionContextView.view(ctx).setCharset(StandardCharsets.UTF_8);
        String japanese = "# coding: cp932\nputs \"日本語\"\n";
        byte[] bytes = japanese.getBytes(Charset.forName("windows-31j"));
        SourceFile first = parse(bytes, ctx);
        assertThat(first).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(first.printAllAsBytes()).isEqualTo(bytes);
        assertThat(ParsingExecutionContextView.view(ctx).getCharset()).isEqualTo(StandardCharsets.UTF_8);
        assertThat(parse("puts \"é\"\n".getBytes(StandardCharsets.UTF_8), ctx).getCharset()).isEqualTo(StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @ValueSource(strings = {"# first comment\n# coding: cp932", "puts 1 # coding: cp932"})
    void doesNotApplyCommentsRubyDoesNotRecognize(String header) {
        roundTrip(header + "\nputs \"日本語\"\n", StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "# coding: UTF-8\n", "#!/usr/bin/env ruby\n# coding: UTF-8\n"})
    void preservesUtf8ByteOrderMark(String header) {
        String source = "\ufeff" + header + "puts \"日本語\"\n";
        Rb.CompilationUnit cu = roundTrip(source, StandardCharsets.UTF_8);
        assertThat(cu.isCharsetBomMarked()).isTrue();
    }

    @Test
    void preservesAFileContainingOnlyAByteOrderMark() {
        byte[] bytes = {(byte) 0xef, (byte) 0xbb, (byte) 0xbf};
        SourceFile cu = parse(bytes, new InMemoryExecutionContext(t -> {}));
        assertThat(cu).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(cu.isCharsetBomMarked()).isTrue();
        assertThat(cu.printAllAsBytes()).isEqualTo(bytes);
    }

    @Test
    void magicEncodingCanOverrideUtf8BomWithoutChangingItsBytes() {
        String source = "# coding: cp932\n名前 = \"日本語\"\nputs 名前\n";
        byte[] body = source.getBytes(Charset.forName("windows-31j"));
        byte[] bytes = new byte[body.length + 3];
        bytes[0] = (byte) 0xef;
        bytes[1] = (byte) 0xbb;
        bytes[2] = (byte) 0xbf;
        System.arraycopy(body, 0, bytes, 3, body.length);
        SourceFile cu = parse(bytes, new InMemoryExecutionContext(t -> {}));
        assertThat(cu).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(cu.getCharset()).isEqualTo(Charset.forName("windows-31j"));
        assertThat(cu.isCharsetBomMarked()).isTrue();
        assertThat(cu.printAll()).isEqualTo("\ufeff" + source);
        assertThat(cu.printAllAsBytes()).isEqualTo(bytes);
    }

    @Test
    void byteOrderMarkOverridesADifferentContextCharset() {
        String source = "\ufeffputs \"日本語\"\n";
        byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
        InMemoryExecutionContext ctx = new InMemoryExecutionContext(t -> {});
        ParsingExecutionContextView.view(ctx).setCharset(Charset.forName("windows-1252"));
        SourceFile cu = parse(bytes, ctx);
        assertThat(cu).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(cu.getCharset()).isEqualTo(StandardCharsets.UTF_8);
        assertThat(cu.isCharsetBomMarked()).isTrue();
        assertThat(cu.printAllAsBytes()).isEqualTo(bytes);
        assertThat(ParsingExecutionContextView.view(ctx).getCharset()).isEqualTo(Charset.forName("windows-1252"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"# coding: made-up\nputs 1\n", "# coding: UTF-16LE\nputs 1\n"})
    void invalidEncodingFailsOnlyThatFile(String source) {
        assertThat(parse(source.getBytes(StandardCharsets.UTF_8), new InMemoryExecutionContext(t -> {})))
          .isInstanceOf(ParseError.class);
        roundTrip("puts 1\n", StandardCharsets.UTF_8);
    }

    @Test
    void malformedUtf8IsNotSilentlyReplaced() {
        byte[] bytes = "# coding: UTF-8\nx = \"?\"\n".getBytes(StandardCharsets.UTF_8);
        bytes[bytes.length - 3] = (byte) 0xff;
        assertThat(parse(bytes, new InMemoryExecutionContext(t -> {}))).isInstanceOf(ParseError.class);
    }

    private static Rb.CompilationUnit roundTrip(String source, Charset charset) {
        byte[] bytes = source.getBytes(charset);
        SourceFile result = parse(bytes, new InMemoryExecutionContext(t -> {}));
        assertThat(result).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(result.getCharset()).isEqualTo(charset);
        assertThat(result.printAll()).isEqualTo(source);
        assertThat(result.printAllAsBytes()).isEqualTo(bytes);
        return (Rb.CompilationUnit) result;
    }

    private static SourceFile parse(byte[] bytes, InMemoryExecutionContext ctx) {
        Parser.Input input = new Parser.Input(Path.of("encoding.rb"), () -> new ByteArrayInputStream(bytes));
        return new RubyParser().parseInputs(List.of(input), null, ctx).findFirst().orElseThrow();
    }
}
