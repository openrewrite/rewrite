/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.java;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class RemoveAnnotationAttributeTest implements RewriteTest {

    @DocumentExample
    @Test
    void removeNamedAttribute() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotationAttribute("java.lang.Deprecated", "since")),
          java(
            """
              @Deprecated(since = "1.0", forRemoval = true)
              class A {}
              """,
            """
              @Deprecated(forRemoval = true)
              class A {}
              """
          )
        );
    }

    @Test
    void removeLastAttribute() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotationAttribute("java.lang.Deprecated", "since")),
          java(
            """
              @Deprecated(since = "1.0")
              class A {}
              """,
            """
              @Deprecated
              class A {}
              """
          )
        );
    }

    @Test
    void doNotChangeIfNameDoesNotMatch() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotationAttribute("java.lang.Deprecated", "forRemoval")),
          java(
            """
              @Deprecated(since = "1.0")
              class A {}
              """
          )
        );
    }

    @Test
    void removeValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotationAttribute("java.lang.SuppressWarnings", "value")),
          java(
            """
              @SuppressWarnings({"foo", "bar"})
              class A {}
              """,
            """
              @SuppressWarnings
              class A {}
              """
          )
        );
    }

    @Test
    void simplifyAfterRemoval() {
        rewriteRun(
          spec -> spec
            .parser(JavaParser.fromJavaVersion()
              .dependsOn(
                """
                  @interface Copyright {
                      int year();
                      String value();
                  }
                  """
              )
            )
            .recipe(new RemoveAnnotationAttribute("Copyright", "year")),
          java(
            """
              @Copyright(year = 2002, value = "Yoyodyne Propulsion Systems, Inc.")
              class OscillationOverthruster {
              }
              """,
            """
              @Copyright("Yoyodyne Propulsion Systems, Inc.")
              class OscillationOverthruster {
              }
              """
          )
        );
    }

    @Test
    void removeOnlyImportsOfRemovedValue() {
        rewriteRun(
          spec -> spec
            .parser(JavaParser.fromJavaVersion()
              .dependsOn(
                """
                  import java.time.temporal.ChronoUnit;
                  import java.util.concurrent.TimeUnit;

                  @interface Timed {
                      TimeUnit rateUnit();
                      ChronoUnit durationUnit() default ChronoUnit.MILLIS;
                  }
                  """
              )
            )
            .recipe(new RemoveAnnotationAttribute("Timed", "rateUnit")),
          java(
            """
              import java.util.concurrent.TimeUnit;

              @Timed(rateUnit = TimeUnit.SECONDS)
              class A {
              }
              """,
            """
              @Timed
              class A {
              }
              """
          ),
          java(
            """
              import java.util.concurrent.TimeUnit;

              import static java.time.temporal.ChronoUnit.*;

              @Timed(rateUnit = TimeUnit.SECONDS, durationUnit = MILLIS)
              class B {
              }
              """,
            """
              import static java.time.temporal.ChronoUnit.*;

              @Timed(durationUnit = MILLIS)
              class B {
              }
              """
          )
        );
    }

    @Test
    void keepApartFromNextWord() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotationAttribute("java.lang.Deprecated", "since")),
          java(
            """
              class A {
                  @Deprecated(since = "1")final int a = 1;
                  @Deprecated(since = "1")int b;
                  @Deprecated(since = "1")<T> void c(@Deprecated(since = "1")T t) {
                  }
                  public @Deprecated(since = "1")void d() {
                  }
                  @Deprecated(since = "1")@SafeVarargs static void e(String... s) {
                  }
                  @Deprecated(since = "1") int f;
              }

              @Deprecated(since = "1")class B {
              }
              """,
            """
              class A {
                  @Deprecated()final int a = 1;
                  @Deprecated()int b;
                  @Deprecated<T> void c(@Deprecated()T t) {
                  }
                  public @Deprecated()void d() {
                  }
                  @Deprecated@SafeVarargs static void e(String... s) {
                  }
                  @Deprecated int f;
              }

              @Deprecated()class B {
              }
              """
          )
        );
    }

    @Test
    void emptyParenthesesAlready() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotationAttribute("java.lang.Deprecated", "value")),
          java(
            """
              @Deprecated()class A {
              }
              """
          )
        );
    }
}
