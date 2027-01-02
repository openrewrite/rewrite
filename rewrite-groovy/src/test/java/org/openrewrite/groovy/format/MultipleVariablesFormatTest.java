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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.openrewrite.Recipe;
import org.openrewrite.java.format.NormalizeFormat;
import org.openrewrite.java.format.WrappingAndBraces;
import org.openrewrite.test.RewriteTest;

import java.util.stream.Stream;

import static org.openrewrite.groovy.Assertions.groovy;

/**
 * Groovy ends a statement at a line break, so the comma between two variables has to stay on the first one's line.
 */
class MultipleVariablesFormatTest implements RewriteTest {

    static Stream<Recipe> recipes() {
        return Stream.of(new AutoFormat(), new NormalizeFormat(), new WrappingAndBraces());
    }

    @Test
    void fieldsOnOneLine() {
        rewriteRun(
          spec -> spec.recipe(new AutoFormat()),
          groovy(
            """
              class A {
                String first, second
              }
              """,
            """
              class A {
                  String first, second
              }
              """
          )
        );
    }

    @Test
    void variablesOnTwoLines() {
        rewriteRun(
          spec -> spec.recipes(new NormalizeFormat(), new WrappingAndBraces()),
          groovy(
            """
              def a = '1',
                  b = '2'
              """
          )
        );
    }

    @Test
    void autoFormatKeepsCommaBeforeLineBreak() {
        rewriteRun(
          spec -> spec.recipe(new AutoFormat()),
          groovy(
            """
              def a = '1',
                  b = '2'
              """,
            """
              def a = '1',
              b = '2'
              """
          )
        );
    }

    @MethodSource("recipes")
    @ParameterizedTest
    void variablesInMethod(Recipe recipe) {
        rewriteRun(
          spec -> spec.recipe(recipe),
          groovy(
            """
              void m() {
                  int a = 1, b = 2
              }
              """
          )
        );
    }
}
