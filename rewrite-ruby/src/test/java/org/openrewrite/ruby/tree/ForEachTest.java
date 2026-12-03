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
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.marker.ExplicitDo;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;

public class ForEachTest implements RewriteTest {

    @Test
    void explicitDo() {
        rewriteRun(
          ruby(
            """
              for issue in issues do
                  comment += "#{issue}"
              end
              """,
            spec -> spec.afterRecipe(cu -> assertThat(cu.getStatements()).singleElement()
              .isInstanceOfSatisfying(J.ForEachLoop.class, loop -> {
                  assertThat(loop.getControl().getMarkers().findFirst(ExplicitDo.class)).isPresent();
                  assertThat(loop.getControl().getPadding().getIterable().getAfter().getWhitespace()).isEqualTo(" ");
                  assertThat(loop.getBody().getPrefix().getWhitespace()).isEqualTo("\n    ");
              }))
          )
        );
    }

    @Test
    void nestedExplicitDoAndComments() {
        rewriteRun(
          ruby(
            """
              for group in groups do # retain boundary
                  for issue in group.fetch(:issues) do
                      puts issue
                  end
              end
              """
          )
        );
    }

    @Test
    void explicitDoEmptyBody() {
        rewriteRun(
          ruby(
            """
              for item in items do end
              """
          )
        );
    }

    @Test
    void explicitDoSameLine() {
        rewriteRun(
          ruby(
            """
              for item in items do puts item end
              """
          )
        );
    }

    @Test
    void noDoBodyStartsWithDoPrefix() {
        rewriteRun(
          ruby(
            """
              for item in items
                  double = item * 2
              end
              """,
            spec -> spec.afterRecipe(cu -> assertThat(cu.getStatements()).singleElement()
              .isInstanceOfSatisfying(J.ForEachLoop.class, loop -> {
                  assertThat(loop.getControl().getMarkers().findFirst(ExplicitDo.class)).isEmpty();
                  assertThat(loop.getControl().getPadding().getIterable().getAfter().isEmpty()).isTrue();
                  assertThat(loop.getBody().getPrefix().getWhitespace()).isEqualTo("\n    ");
              }))
          )
        );
    }

    @Test
    void forIn() {
        rewriteRun(
          ruby(
            """
              for i in 0..10
                  puts i
              end
              """
          )
        );
    }

    @Test
    void each() {
        rewriteRun(
          ruby(
            """
              (0..10).each do |i|
                  puts i
              end
              """
          )
        );
    }
}
