/*
 * Copyright 2027 the original author or authors.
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
package org.openrewrite.scala.tree;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.java.tree.J;
import org.openrewrite.scala.ScalaVisitor;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;

class ModifierTest implements RewriteTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
      override  protected val x = 1         | override protected
      implicit private[this] val x: T = 1   | implicit private[this]
      lazy private final val x = 1          | lazy private final
      @volatile private var x = 1           | private
      private inline val x = 1              | private inline
      transparent inline def x = 1          | transparent inline
      inline given x: Int = 1               | inline given
      def f(inline x: Int) = 1              | inline
      transparent trait X                   | transparent
      override protected final var x = 1    | override protected final
      private /* final */ val x = 1         | private
      def f(@unchecked /* inline */ x: Int) = 1 | ''
      private[inline] inline def x = 1      | private[inline] inline
      """)
    void inSourceOrder(String member, String expected) {
        rewriteRun(
          scala(
            "abstract class A {\n  " + member + "\n}\n",
            spec -> spec.afterRecipe(cu -> {
                List<String> keywords = new ArrayList<>();
                new ScalaVisitor<ExecutionContext>() {
                    @Override
                    public J visitModifier(J.Modifier modifier, ExecutionContext ctx) {
                        if (modifier.getKeyword() != null && !"def".equals(modifier.getKeyword())) {
                            keywords.add(modifier.getKeyword());
                        }
                        return super.visitModifier(modifier, ctx);
                    }
                }.visit(cu.getClasses().get(0).getBody(), new InMemoryExecutionContext());
                assertThat(String.join(" ", keywords)).isEqualTo(expected);
            })
          )
        );
    }
}
