/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.groovy;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.groovy.Assertions.groovy;

class GroovyParserTypeAttributionTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.parser(GroovyParser.builder().typeAttribution(false))
          .typeValidationOptions(TypeValidation.none());
    }

    @Test
    void skipsCanonicalizationAndStaticTypeChecking() {
        rewriteRun(
          groovy(
            """
              import com.missing.UnknownService

              class Greeter extends UnknownService {
                  def greet(String name) {
                      def items = [1, 2, 3].collect { it * 2 }
                      return "Hello ${name}: ${items}"
                  }
              }
              """,
            spec -> spec.beforeRecipe(cu -> {
                J.ClassDeclaration cls = cu.getClasses().get(0);
                assertThat(cls.getSimpleName()).isEqualTo("Greeter");
            })
          )
        );
    }

    @Test
    void parsesGradleStyleDslScriptWithoutTypeAttribution() {
        rewriteRun(
          groovy(
            """
              plugins {
                  id 'java'
              }

              dependencies {
                  implementation 'org.example:missing:1.0.0'
              }
              """
          )
        );
    }
}
