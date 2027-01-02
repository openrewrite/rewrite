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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.scala.format.AutoFormat;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.scala.Assertions.scala;
import static org.openrewrite.test.RewriteTest.toRecipe;

class CommaSeparatedParentsTest implements RewriteTest {

    @ParameterizedTest
    @ValueSource(strings = {
      "class A extends B(1), C, D",
      "class A\n  extends B(1) ,\n    C, // why\n    D {\n}",
      "object A extends B(1), C, D",
      "given A: B(1), C, D with {}",
      "enum A extends C, D {\n  case X extends A, E\n}"
    })
    void inDeclaration(String declaration) {
        rewriteRun(
          scala(
            "class B(a: Int)\ntrait C\ntrait D\ntrait E\n" + declaration + "\n"
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "class A extends B, C, D",
      "class A extends B,\n  C"
    })
    void autoFormatKeepsCommas(String declaration) {
        rewriteRun(
          spec -> spec.recipe(new AutoFormat()),
          scala(declaration)
        );
    }

    @Test
    void removeFirstParent() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, ExecutionContext ctx) {
                  return classDecl.withExtends(null);
              }
          })),
          scala(
            "class A extends B,C, D",
            "class A extends C, D"
          )
        );
    }
}
