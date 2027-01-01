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
import org.openrewrite.java.ReplaceStringLiteralWithConstant;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.groovy.Assertions.groovy;

class ReplaceStringLiteralWithConstantTest implements RewriteTest {

    @Test
    void keepTextThatIsNotAnExpression() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant("a", "lib.Names.A")),
          java(
            """
              package lib;

              public class Names {
                  public static final String A = "a";
              }
              """
          ),
          groovy(
            """
              package p

              def x = 1
              def replaced = ['a', "a", [b: 'a', ('a'): 1]]
              def text = "${x}a" + "a$x"
              def keys = [a: 1, 'a': 2]
              def pattern = ~/a/
              """,
            """
              package p

              import lib.Names

              def x = 1
              def replaced = [Names.A, Names.A, [b: Names.A, (Names.A): 1]]
              def text = "${x}a" + "a$x"
              def keys = [a: 1, 'a': 2]
              def pattern = ~/a/
              """
          )
        );
    }
}
