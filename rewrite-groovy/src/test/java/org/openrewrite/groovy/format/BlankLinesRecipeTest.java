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
package org.openrewrite.groovy.format;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.format.BlankLines;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.groovy.Assertions.groovy;

class BlankLinesRecipeTest implements RewriteTest {

    @Test
    void keepLineBreakBetweenStatementAndFirstClass() {
        rewriteRun(
          spec -> spec.recipe(new BlankLines()),
          groovy(
            """
              def x = 1
              class A {
              }
              """
          )
        );
    }

    @Test
    void keepLineBreakBeforeFirstImport() {
        rewriteRun(
          spec -> spec.recipe(new BlankLines()),
          groovy(
            """
              println 'before imports'

              import java.util.concurrent.TimeUnit

              def unit = TimeUnit.DAYS
              """
          )
        );
    }
}
