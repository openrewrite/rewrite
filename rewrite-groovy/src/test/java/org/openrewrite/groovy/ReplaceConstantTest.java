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
import org.openrewrite.java.ReplaceConstant;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.groovy.Assertions.groovy;

class ReplaceConstantTest implements RewriteTest {

    @Test
    void escapeDollarSign() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceConstant("java.io.File", "separator", "\"a$b\"")),
          groovy(
            """
              def b = 1
              def s = File.separator
              """,
            """
              def b = 1
              def s = "a\\$b"
              """
          )
        );
    }

    @Test
    void keepDouble() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceConstant("java.lang.Math", "PI", "3.14")),
          groovy(
            """
              def d = Math.PI
              """,
            """
              def d = 3.14d
              """
          )
        );
    }

    @Test
    void keepCharConstant() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceConstant("java.io.File", "separatorChar", "'/'")),
          groovy(
            """
              def c = File.separatorChar
              """
          )
        );
    }
}
