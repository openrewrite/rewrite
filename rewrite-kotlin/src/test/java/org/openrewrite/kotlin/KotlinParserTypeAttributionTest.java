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
package org.openrewrite.kotlin;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.kotlin.Assertions.kotlin;

class KotlinParserTypeAttributionTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.parser(KotlinParser.builder().typeAttribution(false))
          .typeValidationOptions(TypeValidation.none());
    }

    @Test
    void skipsFirResolutionAndPreservesSyntaxFidelity() {
        rewriteRun(
          kotlin(
            """
              package com.example

              import com.missing.ExternalDep

              data class User(val name: String, val dep: ExternalDep) {
                  fun greet(items: List<String>): String {
                      val mapped = items.map { it.trim() }
                      return "Hello $name: ${mapped.joinToString()}"
                  }
              }
              """,
            spec -> spec.beforeRecipe(cu -> {
                J.ClassDeclaration cls = cu.getClasses().get(0);
                assertThat(cls.getSimpleName()).isEqualTo("User");
                assertThat(cls.getType()).isNull();
            })
          )
        );
    }

    @Test
    void parsesSuspendingAndCallableReferencesWithoutFir() {
        rewriteRun(
          kotlin(
            """
              fun runAll(items: List<String>) {
                  val fn = String::length
                  val result = items.map(fn)
                  println(result)
              }
              """
          )
        );
    }
}
