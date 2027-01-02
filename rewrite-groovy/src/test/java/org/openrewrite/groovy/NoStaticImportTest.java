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
import org.openrewrite.java.NoStaticImport;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.groovy.Assertions.groovy;

class NoStaticImportTest implements RewriteTest {

    @Test
    void keepImportOfCallOutsideAClass() {
        rewriteRun(
          spec -> spec.recipe(new NoStaticImport("java.util.Collections emptyList()")),
          groovy(
            """
              import static java.util.Collections.emptyList

              def a = emptyList()
              """
          )
        );
    }

    @Test
    void keepImportThatACallOutsideAClassNeeds() {
        rewriteRun(
          spec -> spec.recipe(new NoStaticImport("java.util.Collections emptyList()")),
          groovy(
            """
              import static java.util.Collections.emptyList

              class A {
                  def a() { emptyList() }
              }

              def b = emptyList()
              """,
            """
              import java.util.Collections

              import static java.util.Collections.emptyList

              class A {
                  def a() { Collections.emptyList() }
              }

              def b = emptyList()
              """
          )
        );
    }

    @Test
    void keepCallOfPrivateTraitMethod() {
        rewriteRun(
          spec -> spec.recipe(new NoStaticImport("*..* *(..)")),
          groovy(
            """
              trait T {
                  def m() { n() }
                  private n() { 1 }
              }
              """
          )
        );
    }
}
