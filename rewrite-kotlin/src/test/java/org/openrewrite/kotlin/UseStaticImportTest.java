/*
 * Copyright 2023 the original author or authors.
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
import org.openrewrite.DocumentExample;
import org.openrewrite.java.UseStaticImport;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

class UseStaticImportTest implements RewriteTest {

    @DocumentExample
    @Test
    void noPriorImports() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.lang.Integer valueOf(..)")),
          kotlin(
            """
              val i = Integer.valueOf(1)
              """,
            """
              import java.lang.Integer.valueOf

              val i = valueOf(1)
              """
          )
        );
    }

    @Test
    void withImports() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.lang.Integer valueOf(int)")),
          kotlin(
            """
              import java.util.Collections

              val i = Integer.valueOf(1)
              """,
            """
              import java.lang.Integer.valueOf
              import java.util.Collections

              val i = valueOf(1)
              """
          )
        );
    }

    @Test
    void keepReceiverOfExtensionFunction() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("kotlin.text.StringsKt *(..)")),
          kotlin(
            """
              fun f(name: String) = name.isBlank()
              """
          )
        );
    }
}
