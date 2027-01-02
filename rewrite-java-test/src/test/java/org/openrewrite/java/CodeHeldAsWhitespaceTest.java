/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.java;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.java.tree.J;
import org.openrewrite.tree.ParseError;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CodeHeldAsWhitespaceTest {

    @ParameterizedTest
    @ValueSource(strings = {
      // the annotation has no tree element
      "class T { Object o = new int @A(\"a//b\") [2]; }",
      // `c += 5` is in what the parser takes for one comment
      "class T { int c; void m() { c++; /*\\u002a\\u002f c += 5; c++; /* */ } }",
      "class T { int c; void m() { c++; /**\\u002f c += 5; c++; /* */ } }",
      "class T { int c; void m() { c++; // k \\u000a c += 5; c++; // k\n } }",
      // the parser takes all of `x); /* */ x = x + 1; u(x` for one argument
      "class T { static void u(int x) { } static int g(int x) { u(/*\\u002a\\u002f x); /* */ x = x + 1; u(x); return x; } }"
    })
    void refuseFileWithCodeInWhitespace(String source) {
        SourceFile parsed = parse("T.java", source);
        assertThat(parsed).isInstanceOf(ParseError.class);
        assertThat(parsed.printAll()).isEqualTo(source);
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "class T { /* \\u0041 \\\\u002a\\u002f */ int a; } // \\u0041 \\\\u000a",
      "/** {@code \\u0041} */ class T { /** k **/ int a; /***/ }",
      "class T { char c = '\\u000b'; } /* k\\u002a */",
      "class T { // line feed \\u000A\n int a; }",
      "class T { String s = \"/*\\u002a\\u002f\"; /*\\*/ }"
    })
    void keepFileWithHarmlessEscapes(String source) {
        assertThat(parse("T.java", source)).isInstanceOf(J.CompilationUnit.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "class T { void m() { u(/pet); } }",
      "class T { int a = ; int b; }"
    })
    void keepFileWithSyntaxError(String source) {
        assertThat(parse("T.java", source)).isInstanceOf(J.CompilationUnit.class);
    }

    @Test
    void keepModuleDeclaration() {
        assertThat(parse("module-info.java", "// k\nmodule a.b { // l\n  requires java.sql;\n}\n")).isInstanceOf(J.CompilationUnit.class);
    }

    private static SourceFile parse(String path, String source) {
        return JavaParser.fromJavaVersion().build()
          .parseInputs(List.of(Parser.Input.fromString(Path.of(path), source)), null, new InMemoryExecutionContext())
          .toList().get(0);
    }
}
