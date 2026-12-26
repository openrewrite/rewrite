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
package org.openrewrite.scala;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;

class ScalaParserTypeAttributionTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.parser(ScalaParser.builder().typeAttribution(false))
          .typeValidationOptions(TypeValidation.none());
    }

    @Test
    void skipsTyperPhaseAndPreservesSyntaxFidelity() {
        rewriteRun(
          scala(
            """
              package com.example

              import com.missing.implicits._

              case class Service(name: String) extends MissingBase with AnotherTrait {
                def compute(xs: List[Int]): Int =
                  xs.map(_ * 2).sum
              }
              """,
            spec -> spec.beforeRecipe(cu -> {
                J.ClassDeclaration cls = cu.getClasses().get(0);
                assertThat(cls.getSimpleName()).isEqualTo("Service");
                assertThat(cls.getType()).isNull();
            })
          )
        );
    }
}
