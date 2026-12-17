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
import java.nio.file.Paths;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RubyParserTest {

    @ParameterizedTest
    @ValueSource(chars = {'\0', '\4', '\32'})
    void preservesIgnoredSourceAfterControlCharacter(char terminator) {
        String source = """
          puts :before
          %cignored = %s
          """.formatted(terminator, "[".repeat(80));
        SourceFile parsed = parse(source);
        assertThat(parsed).isInstanceOfSatisfying(Rb.CompilationUnit.class, cu -> {
            assertThat(cu.getStatements()).hasSize(1);
            assertThat(cu.getDataSection()).isNull();
        });
        assertThat(parsed.printAll()).isEqualTo(source);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-16BE", "UTF-16LE"})
    void preservesIgnoredUtf16SourceWithoutBom(String encoding) {
        byte[] bytes = "# comment\nputs :ignored\n".getBytes(Charset.forName(encoding));
        SourceFile parsed = parseEncoding(bytes, new InMemoryExecutionContext(t -> {}));
        assertThat(parsed).isInstanceOfSatisfying(Rb.CompilationUnit.class, cu ->
          assertThat(cu.getStatements()).isEmpty());
        assertThat(parsed.printAllAsBytes()).isEqualTo(bytes);
    }

    @ParameterizedTest
    @ValueSource(chars = {'\0', '\4', '\32'})
    void controlsInsideStringsAndCommentsDoNotEndSource(char control) {
        String source = """
          value = "%c"
          # comment %c continues
          puts value
          """.formatted(control, control);
        SourceFile parsed = parse(source);
        assertThat(parsed).isInstanceOfSatisfying(Rb.CompilationUnit.class, cu ->
          assertThat(cu.getStatements()).hasSize(2));
        assertThat(parsed.printAll()).isEqualTo(source);
    }

    @Test
    void sourcePathIsRelativeToTheRoot() {
        Path root = Paths.get("/repo");
        SourceFile cu = parse(root.resolve("app/models/user.rb"), root, "puts 1\n", StandardCharsets.UTF_8);
        assertThat(cu.getSourcePath()).isEqualTo(Paths.get("app/models/user.rb"));
    }

    /**
     * Prism reports identifier names and literal values as bytes in the source's own encoding, so
     * decoding them as UTF-8 would desync the cursor on the first non-ASCII name.
     */
    @Test
    void nonUtf8Identifiers() {
        Charset windows1252 = Charset.forName("windows-1252");
        SourceFile cu = parse(Paths.get("probe.rb"), null, "café = 1\nputs café\n", windows1252);
        assertThat(cu).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(cu.printAll()).isEqualTo("café = 1\nputs café\n");
        assertThat(cu.getCharset()).isEqualTo(windows1252);
    }

    @ParameterizedTest
    @ValueSource(strings = {"eucJP-ms", "UTF8-MAC", "CP51932"})
    void unsupportedJavaCharsetUsesTheStreamCharset(String encoding) {
        String source = "# coding: " + encoding + "\nvalue = 1\n";
        InMemoryExecutionContext ctx = new InMemoryExecutionContext(t -> {});
        ParsingExecutionContextView.view(ctx).setCharset(StandardCharsets.ISO_8859_1);
        SourceFile parsed = parseEncoding(source.getBytes(StandardCharsets.ISO_8859_1), ctx);
        assertThat(parsed).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(parsed.getCharset()).isEqualTo(StandardCharsets.ISO_8859_1);
        assertThat(parsed.printAll()).isEqualTo(source);
    }

    @ParameterizedTest
    @CsvSource({
      "cp932,windows-31j", "Windows-31J,windows-31j", "Shift_JIS,Shift_JIS",
      "sjis,windows-31j", "EUC-JP,EUC-JP", "UTF-8,UTF-8"
    })
    void magicEncodingControlsNamesValuesAndBytes(String encoding, String javaEncoding) {
        Charset charset = Charset.forName(javaEncoding);
        String source = "# coding: " + encoding + "\n名前 = \"日本語\"\nputs 名前\n";
        Rb.CompilationUnit cu = roundTripEncoding(source, charset);
        J.Assignment assignment = (J.Assignment) cu.getStatements().getFirst();
        assertThat(((J.Identifier) assignment.getVariable()).getSimpleName()).isEqualTo("名前");
        assertThat(((J.Literal) assignment.getAssignment()).getValue()).isEqualTo("日本語");
    }

    @Test
    void rubyRecognizesEncodingCommentForms() {
        roundTripEncoding("#!/usr/bin/env ruby\n# coding: shift_jis\nputs \"日本語\"\n", Charset.forName("Shift_JIS"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n", ""})
    void preservesLineEndingsAndMissingFinalNewline(String newline) {
        roundTripEncoding("# coding: cp932\r\nputs \"日本語\"" + newline, Charset.forName("windows-31j"));
    }

    @Test
    void binaryEncodingPreservesHighBytes() {
        String source = "# coding: ASCII-8BIT\nvalue = \"" +
                        new String(new byte[]{(byte) 0x80, (byte) 0xff, (byte) 0x81}, StandardCharsets.ISO_8859_1) +
                        "\"\n";
        roundTripEncoding(source, StandardCharsets.ISO_8859_1);
    }

    @Test
    void encodingOverridesContextForOnlyItsOwnFile() {
        InMemoryExecutionContext ctx = new InMemoryExecutionContext(t -> {});
        ParsingExecutionContextView.view(ctx).setCharset(StandardCharsets.UTF_8);
        String japanese = "# coding: cp932\nputs \"日本語\"\n";
        byte[] bytes = japanese.getBytes(Charset.forName("windows-31j"));
        SourceFile first = parseEncoding(bytes, ctx);
        assertThat(first).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(first.printAllAsBytes()).isEqualTo(bytes);
        assertThat(ParsingExecutionContextView.view(ctx).getCharset()).isEqualTo(StandardCharsets.UTF_8);
        assertThat(parseEncoding("puts \"é\"\n".getBytes(StandardCharsets.UTF_8), ctx).getCharset()).isEqualTo(StandardCharsets.UTF_8);
    }

    @Test
    void doesNotApplyCommentsRubyDoesNotRecognize() {
        roundTripEncoding("# first comment\n# coding: cp932\nputs \"日本語\"\n", StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "# coding: UTF-8\n", "#!/usr/bin/env ruby\n# coding: UTF-8\n"})
    void preservesUtf8ByteOrderMark(String header) {
        String source = "\ufeff" + header + "puts \"日本語\"\n";
        Rb.CompilationUnit cu = roundTripEncoding(source, StandardCharsets.UTF_8);
        assertThat(cu.isCharsetBomMarked()).isTrue();
    }

    @Test
    void preservesAFileContainingOnlyAByteOrderMark() {
        byte[] bytes = {(byte) 0xef, (byte) 0xbb, (byte) 0xbf};
        SourceFile cu = parseEncoding(bytes, new InMemoryExecutionContext(t -> {}));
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
        SourceFile cu = parseEncoding(bytes, new InMemoryExecutionContext(t -> {}));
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
        SourceFile cu = parseEncoding(bytes, ctx);
        assertThat(cu).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(cu.getCharset()).isEqualTo(StandardCharsets.UTF_8);
        assertThat(cu.isCharsetBomMarked()).isTrue();
        assertThat(cu.printAllAsBytes()).isEqualTo(bytes);
        assertThat(ParsingExecutionContextView.view(ctx).getCharset()).isEqualTo(Charset.forName("windows-1252"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"# coding: made-up\nputs 1\n", "# coding: UTF-16LE\nputs 1\n"})
    void invalidEncodingFailsOnlyThatFile(String source) {
        assertThat(parseEncoding(source.getBytes(StandardCharsets.UTF_8), new InMemoryExecutionContext(t -> {})))
          .isInstanceOf(ParseError.class);
        roundTripEncoding("puts 1\n", StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @ValueSource(strings = {"# ?\nputs 1\n", "puts 1\n__END__\n?\n"})
    void preservesInvalidUtf8InCommentsAndData(String body) {
        byte[] bytes = ("# coding: utf-8\n" + body).getBytes(StandardCharsets.UTF_8);
        bytes[new String(bytes, StandardCharsets.UTF_8).indexOf('?')] = (byte) 0xff;
        SourceFile cu = parseEncoding(bytes, new InMemoryExecutionContext(t -> {}));
        assertThat(cu).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(cu.printAllAsBytes()).isEqualTo(bytes);
    }

    @Test
    void malformedUtf8IsNotSilentlyReplaced() {
        byte[] bytes = "# coding: UTF-8\nx = \"?\"\n".getBytes(StandardCharsets.UTF_8);
        bytes[bytes.length - 3] = (byte) 0xff;
        assertThat(parseEncoding(bytes, new InMemoryExecutionContext(t -> {}))).isInstanceOf(ParseError.class);
    }

    @Test
    void nonUtf8LiteralValue() {
        SourceFile cu = parse(Paths.get("probe.rb"), null, "x = \"café\"\n", Charset.forName("windows-1252"));
        J.Literal literal = (J.Literal) ((J.Assignment) ((Rb.CompilationUnit) cu).getStatements().get(0))
                .getAssignment();
        assertThat(literal.getValue()).isEqualTo("café");
    }

    @Test
    void nestingTooDeepForPrismsStackFailsOnlyThatFile() {
        SourceFile tooDeep = parse("x = " + "-> a { ".repeat(60) + "a" + " }".repeat(60) + "\n");
        SourceFile after = parse(NEXT);

        assertThat(tooDeep).isInstanceOf(ParseError.class);
        assertThat(after).isInstanceOf(Rb.CompilationUnit.class);
    }

    /**
     * Seventy-five chained assignments recurse past Prism's stack, which nesting doesn't foresee.
     */
    @Test
    void stackOverrunFailsOnlyThatFile() {
        SourceFile overrun = parse(chainedAssignments(75));
        SourceFile after = parse(NEXT);

        assertThat(overrun).isInstanceOf(ParseError.class);
        assertThat(after).isInstanceOf(Rb.CompilationUnit.class);
    }

    /**
     * Sixty-five chained assignments run into the bottom of Prism's stack and still return a tree.
     */
    @Test
    void stackOverrunThatReturnsIsNotTrusted() {
        assertThat(parse(chainedAssignments(65))).isInstanceOf(ParseError.class);
        assertThat(parse(NEXT)).isInstanceOf(Rb.CompilationUnit.class);
    }

    @Test
    void nestingWithinPrismsStackParses() {
        String nested = "a { ".repeat(30) + "b" + " }".repeat(30) + "\n";
        SourceFile cu = parse(Paths.get("nested.rb"), null, nested, StandardCharsets.UTF_8);
        assertThat(cu).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(cu.printAll()).isEqualTo(nested);
    }

    private static final String NEXT = "x = [1, 2].map { |a| a + 1 }\n";

    private static String chainedAssignments(int count) {
        StringBuilder source = new StringBuilder();
        for (int i = 0; i < count; i++) {
            source.append('a').append(i).append(" = ");
        }
        return source.append("1\n").toString();
    }

    private static Rb.CompilationUnit roundTripEncoding(String source, Charset charset) {
        byte[] bytes = source.getBytes(charset);
        SourceFile result = parseEncoding(bytes, new InMemoryExecutionContext(t -> {}));
        assertThat(result).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(result.getCharset()).isEqualTo(charset);
        assertThat(result.printAll()).isEqualTo(source);
        assertThat(result.printAllAsBytes()).isEqualTo(bytes);
        return (Rb.CompilationUnit) result;
    }

    private static SourceFile parseEncoding(byte[] bytes, InMemoryExecutionContext ctx) {
        Parser.Input input = new Parser.Input(Path.of("encoding.rb"), () -> new ByteArrayInputStream(bytes));
        return new RubyParser().parseInputs(List.of(input), null, ctx).findFirst().orElseThrow();
    }

    private static SourceFile parse(String source) {
        return parse(Paths.get("file.rb"), null, source, StandardCharsets.UTF_8);
    }

    private static SourceFile parse(Path path, Path relativeTo, String source, Charset charset) {
        byte[] bytes = source.getBytes(charset);
        Parser.Input input = new Parser.Input(path, () -> new ByteArrayInputStream(bytes));
        return new RubyParser().parseInputs(List.of(input), relativeTo, new InMemoryExecutionContext())
                .findFirst().orElseThrow();
    }
}
