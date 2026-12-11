/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.ruby.tree;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;

public class BinaryTest implements RewriteTest {

    @ParameterizedTest
    @ValueSource(strings = {"+", "-", "*", "/", "%", "**"})
    void arithmetic(String op) {
        rewriteRun(
          ruby(
            """
              42 %s 1
              """.formatted(op)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"<<", ">>", "&", "|", "^"})
    void bitwise(String op) {
        rewriteRun(
          ruby(
            """
              42 %s 1
              """.formatted(op)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"==", "!=", "===", "<", "<=", ">", ">=", "<=>"})
    void comparison(String op) {
        rewriteRun(
          ruby(
            """
              42 %s 1
              """.formatted(op)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"&&", "and", "or", "||"})
    void logical(String op) {
        rewriteRun(
          ruby(
            """
              42 %s 1
              """.formatted(op)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"..", "..."})
    void range(String op) {
        rewriteRun(
          ruby(
            """
              42 %s 1
              """.formatted(op),
            spec -> spec.afterRecipe(cu -> assertThat(binaryTypes(cu))
              .singleElement()
              .satisfies(type -> assertThat(TypeUtils.isOfClassType(type, "Range")).isTrue()))
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"(1..)", "(...3)", "values[1...n]"})
    void openEndedAndIndexRange(String source) {
        rewriteRun(
          ruby(
            source,
            spec -> spec.afterRecipe(cu -> assertThat(binaryTypes(cu))
              .singleElement()
              .satisfies(type -> assertThat(TypeUtils.isOfClassType(type, "Range")).isTrue()))
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"..", "..."})
    void flipFlop(String op) {
        rewriteRun(
          ruby(
            """
              x = 0
              if x==0%sx<=3 then
                puts "hello"
              end
              """.formatted(op),
            spec -> spec.afterRecipe(cu -> assertThat(binaryTypes(cu))
              .containsExactly(JavaType.Primitive.Boolean))
          )
        );
    }

    @Test
    void flipFlopModifier() {
        rewriteRun(
          ruby(
            """
              work unless a...b
              """,
            spec -> spec.afterRecipe(cu -> assertThat(binaryTypes(cu))
              .containsExactly(JavaType.Primitive.Boolean))
          )
        );
    }

    @Test
    void match3() {
        rewriteRun(
          ruby(
            """
              recv =~ /value/
              """
          )
        );
    }

    @Test
    void notMatch() {
        rewriteRun(
          ruby(
            """
              recv !~ /value/
              """
          )
        );
    }

    private static List<@Nullable JavaType> binaryTypes(Rb.CompilationUnit cu) {
        List<@Nullable JavaType> types = new ArrayList<>();
        new RubyIsoVisitor<Integer>() {
            @Override
            public Rb.Binary visitBinary(Rb.Binary binary, Integer p) {
                types.add(binary.getType());
                return super.visitBinary(binary, p);
            }
        }.visit(cu, 0);
        return types;
    }
}
