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
package org.openrewrite.java;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import static org.openrewrite.java.Assertions.java;

class FindOverridesStillThrowingExceptionTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new FindOverridesStillThrowingException("lib.Base init()", "java.io.IOException"))
          .parser(JavaParser.fromJavaVersion().dependsOn(
            """
              package lib;
              public class Base {
                  public void init() throws java.io.IOException {
                  }
              }
              """,
            """
              package lib;
              public class Files {
                  public static void read() throws java.io.IOException {
                  }
              }
              """
          ));
    }

    @DocumentExample
    @Test
    void bodyStillThrowsThroughAnotherCall() {
        rewriteRun(
          //language=java
          java(
            """
              import lib.Base;
              import lib.Files;

              import java.io.IOException;

              class Caches extends Base {
                  @Override
                  public void init() throws IOException {
                      Files.read();
                      super.init();
                  }
              }
              """,
            """
              import lib.Base;
              import lib.Files;

              import java.io.IOException;

              class Caches extends Base {
                  /*~~(`lib.Base init()` no longer declares `IOException`, but this body still throws it: handle it in the body.)~~>*/@Override
                  public void init() throws IOException {
                      Files.read();
                      super.init();
                  }
              }
              """
          )
        );
    }

    @Test
    void bodyCallingMethodMissingTypes() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().identifiers(false).methodInvocations(false)),
          //language=java
          java(
            """
              import lib.Base;

              import java.io.IOException;

              class Caches extends Base {
                  @Override
                  public void init() throws IOException {
                      Unresolved.load();
                  }
              }
              """,
            """
              import lib.Base;

              import java.io.IOException;

              class Caches extends Base {
                  /*~~(`load()` is missing type information: if it can throw `IOException`, handle it in the body.)~~>*/@Override
                  public void init() throws IOException {
                      Unresolved.load();
                  }
              }
              """
          )
        );
    }

    @Test
    void markStaysOnceRemoveMethodThrowsRemovesTheException() {
        rewriteRun(
          spec -> spec.recipes(
            new FindOverridesStillThrowingException("lib.Base init()", "java.io.IOException"),
            new RemoveMethodThrows("lib.Base init()", true, "java.io.IOException")),
          //language=java
          java(
            """
              import lib.Base;
              import lib.Files;

              import java.io.IOException;

              class Caches extends Base {
                  @Override
                  public void init() throws IOException {
                      Files.read();
                  }
              }
              """,
            """
              import lib.Base;
              import lib.Files;

              class Caches extends Base {
                  /*~~(`lib.Base init()` no longer declares `IOException`, but this body still throws it: handle it in the body.)~~>*/@Override
                  public void init() {
                      Files.read();
                  }
              }
              """
          )
        );
    }

    @Nested
    class NoChange {

        @Test
        void bodyThrowingOnlyThroughMatchingCalls() {
            rewriteRun(
              //language=java
              java(
                """
                  import lib.Base;

                  import java.io.IOException;

                  class Caches extends Base {
                      @Override
                      public void init() throws IOException {
                          super.init();
                      }
                  }
                  """
              )
            );
        }

        @Test
        void overrideNotDeclaringTheException() {
            rewriteRun(
              //language=java
              java(
                """
                  import lib.Base;
                  import lib.Files;

                  import java.io.IOException;
                  import java.io.UncheckedIOException;

                  class Caches extends Base {
                      @Override
                      public void init() {
                          try {
                              Files.read();
                          } catch (IOException e) {
                              throw new UncheckedIOException(e);
                          }
                      }
                  }
                  """
              )
            );
        }
    }
}
