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
import org.openrewrite.Tree;
import org.openrewrite.java.style.IntelliJ;
import org.openrewrite.java.style.SpacesStyle;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.function.UnaryOperator;

import static java.util.Collections.emptySet;
import static java.util.Collections.singletonList;
import static org.openrewrite.groovy.Assertions.groovy;
import static org.openrewrite.test.RewriteTest.toRecipe;

class SpacesVisitorTest implements RewriteTest {

    private static void format(RecipeSpec spec, UnaryOperator<SpacesStyle> with) {
        NamedStyles style = new NamedStyles(Tree.randomId(), "test", "test", "test", emptySet(),
          singletonList(with.apply(IntelliJ.spaces())));
        spec.recipe(toRecipe(() -> new SpacesVisitor<>(singletonList(style), null)));
    }

    @Test
    void noSpaceBeforeColonKeepsTheSpaceBeforeIn() {
        rewriteRun(
          spec -> format(spec, style -> style.withOther(style.getOther().withBeforeColonInForEach(false))),
          groovy(
            """
              for (x in [1, 2]) { println(x) }
              for (int y : [1, 2]) { println(y) }
              """,
            """
              for (x in [1, 2]) { println(x) }
              for (int y: [1, 2]) { println(y) }
              """
          )
        );
    }

    @Test
    void noSpacesAroundAssignmentKeepsPatternFromBecomingFind() {
        rewriteRun(
          spec -> format(spec, style -> style.withAroundOperators(style.getAroundOperators().withAssignment(false))),
          groovy(
            """
              def a = ~/a+/
              def b = -1
              b = ~b
              b = ~"$a"
              """,
            """
              def a = ~/a+/
              def b =-1
              b = ~b
              b = ~"$a"
              """
          )
        );
    }
}
