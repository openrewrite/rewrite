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
package org.openrewrite.scala.tree;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;

class UnaryTest implements RewriteTest {

    @Test
    void negation() {
        rewriteRun(
          scala("!true")
        );
    }

    @Test
    void unaryMinus() {
        rewriteRun(
          scala("-5")
        );
    }

    @Test
    void spaceBetweenMinusAndNumber() {
        rewriteRun(
          scala(
            """
            object Test {
              val a = - 1
              val b = - /* 2 */ 1e18.toLong + 1
              def c(x: Long) = x match { case - 1L => - 0xFF }
              val d = - 2147483648
              val e: BigInt = - 9223372036854775808
            }
            """,
            spec -> spec.afterRecipe(cu -> {
                J.VariableDeclarations a = (J.VariableDeclarations) cu.getClasses().get(0).getBody().getStatements().get(0);
                assertThat(a.getVariables().get(0).getInitializer()).isInstanceOfSatisfying(J.Unary.class, minus -> {
                    assertThat(minus.getOperator()).isEqualTo(J.Unary.Type.Negative);
                    assertThat(minus.getType()).isEqualTo(JavaType.Primitive.Int);
                    assertThat(((J.Literal) minus.getExpression()).getValue()).isEqualTo(1);
                });
                J.VariableDeclarations d = (J.VariableDeclarations) cu.getClasses().get(0).getBody().getStatements().get(3);
                assertThat(d.getVariables().get(0).getInitializer().getType()).isEqualTo(JavaType.Primitive.Int);
            })
          )
        );
    }

    @Test
    void unaryPlus() {
        rewriteRun(
          scala("+5")
        );
    }

    @Test
    void bitwiseNot() {
        rewriteRun(
          scala("~5")
        );
    }

    @Test
    void postfixOperator() {
        rewriteRun(
          scala("5!")
        );
    }

    @Test
    void prefixMethodCall() {
        rewriteRun(
          scala("x.unary_-")
        );
    }

    @Test
    void withParentheses() {
        rewriteRun(
          scala("-(x + y)")
        );
    }
}
