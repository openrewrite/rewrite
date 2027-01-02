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
package org.openrewrite.scala;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.ChangePackage;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.scala.Assertions.scala;

class ChangePackageTest implements RewriteTest {

    @Test
    void keepsChainedPackageClausesInRenamedParentPackage() {
        rewriteRun(
          spec -> spec.recipe(new ChangePackage("org.old", "org.renamed", true)),
          scala(
            """
              package org.old
              package app

              class A
              """,
            """
              package org.renamed
              package app

              class A
              """,
            spec -> spec.path("org/old/app/A.scala")
          )
        );
    }

    @Test
    void keepsPackageClauseAroundRenamedPackage() {
        rewriteRun(
          spec -> spec.recipe(new ChangePackage("org.old.app", "org.old.web", true)),
          scala(
            """
              package org.old
              package app

              class A
              """,
            """
              package org.old
              package web

              class A
              """,
            spec -> spec.path("org/old/app/A.scala")
          )
        );
    }
}
