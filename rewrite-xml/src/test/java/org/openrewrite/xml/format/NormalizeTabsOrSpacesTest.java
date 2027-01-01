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
package org.openrewrite.xml.format;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.xml.style.TabsAndIndentsStyle;

import static org.openrewrite.test.RewriteTest.toRecipe;
import static org.openrewrite.xml.Assertions.xml;

class NormalizeTabsOrSpacesTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(toRecipe(() -> new NormalizeTabsOrSpacesVisitor<>(
          TabsAndIndentsStyle.DEFAULT.withUseTabCharacter(true).withTabSize(4))));
    }

    @DocumentExample
    @Test
    void spacesToTabsKeepsDepth() {
        rewriteRun(
          xml(
            """
              <a>
                  <b>
                      <c>
                          <d>
                              <e>
                                  <f/>
                              </e>
                          </d>
                      </c>
                  </b>
              </a>
              """,
            """
              <a>
              \t<b>
              \t\t<c>
              \t\t\t<d>
              \t\t\t\t<e>
              \t\t\t\t\t<f/>
              \t\t\t\t</e>
              \t\t\t</d>
              \t\t</c>
              \t</b>
              </a>
              """
          )
        );
    }
}
