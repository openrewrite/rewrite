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
package org.openrewrite.gradle;

import org.junit.jupiter.api.Test;
import org.openrewrite.gradle.style.Autodetect;
import org.openrewrite.java.AddImport;
import org.openrewrite.style.GeneralFormatStyle;
import org.openrewrite.test.RewriteTest;

import static java.util.Collections.singletonList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.test.RewriteTest.toRecipe;

class AddImportLineEndingsTest implements RewriteTest {

    @Test
    void crlfBuildScriptKeepsCrlfWhenAutodetectedStyleSaysLf() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new AddImport<>("java.util.List", null, false))),
          buildGradle(
            """
              import java.util.Set

              plugins {
                  id 'java'
              }
              """.replace("\n", "\r\n"),
            """
              import java.util.List
              import java.util.Set

              plugins {
                  id 'java'
              }
              """.replace("\n", "\r\n"),
            s -> s.markers(new Autodetect(randomId(), singletonList(new GeneralFormatStyle(false))))
          )
        );
    }
}
