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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;

public class ArrayTest implements RewriteTest {

    @ParameterizedTest
    @ValueSource(strings = {"%w(\n  )", "%W[ \t ]", "%i{\n\n}", "%I<  >"})
    void emptyDelimitedArrayWhitespace(String source) {
        rewriteRun(
          ruby(
            source,
            spec -> spec.afterRecipe(cu -> assertThat(cu.getStatements()).singleElement()
              .isInstanceOf(Rb.ExpressionStatement.class)
              .extracting(statement -> ((Rb.ExpressionStatement) statement).getExpression())
              .isInstanceOfSatisfying(Rb.DelimitedArray.class, array -> {
                  assertThat(array.getElements()).singleElement().isInstanceOf(J.Empty.class);
                  assertThat(array.getPadding().getElements().getBefore().isEmpty()).isTrue();
                  assertThat(array.getPadding().getElements().getPadding().getElements().getFirst()
                    .getAfter().getWhitespace()).isEqualTo(source.substring(3, source.length() - 1));
              }))
          )
        );
    }

    @Test
    void list() {
        rewriteRun(
          ruby(
            """
              [1, 2]
              """
          )
        );
    }

    @Test
    void emptyArray() {
        rewriteRun(
          ruby(
            """
              []
              """
          )
        );
    }

    @Test
    void argsCatWithExplicitBrackets() {
        rewriteRun(
          ruby(
            """
              [*terraform_files, *terragrunt_files].each do |file|
              end
              """
          )
        );
    }
}
