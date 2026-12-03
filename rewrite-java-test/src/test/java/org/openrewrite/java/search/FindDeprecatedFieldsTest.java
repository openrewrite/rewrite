/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.java.search;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.java.JavaParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class FindDeprecatedFieldsTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.parser(JavaParser.fromJavaVersion().dependsOn(
          """
            package org.old.types;
            public class D {
                @Deprecated
                public static final String FIELD = "test";
            }
            """
        ));
    }

    @DocumentExample
    @Test
    void findDeprecations() {
        rewriteRun(
          spec -> spec.recipe(new FindDeprecatedFields("org.old.types..*", null, false)),
          java(
            """
              import org.old.types.D;
              class Test {
                  void test(int n) {
                      System.out.println(D.FIELD);
                  }
              }
              """,
            """
              import org.old.types.D;
              class Test {
                  void test(int n) {
                      System.out.println(D./*~~>*/FIELD);
                  }
              }
              """
          )
        );
    }

    @Test
    void readingDeprecatedFieldOfSameClass() {
        rewriteRun(
          spec -> spec.recipe(new FindDeprecatedFields(null, null, null)),
          java(
            """
              class Test {
                  @Deprecated
                  static int OLD = 1;

                  int value() {
                      return OLD;
                  }
              }
              """,
            """
              class Test {
                  @Deprecated
                  static int OLD = 1;

                  int value() {
                      return /*~~>*/OLD;
                  }
              }
              """
          )
        );
    }

    @Nested
    class NoChange {

        @Test
        void ignoreDeprecationsInDeprecatedMethod() {
            rewriteRun(
              spec -> spec.recipe(new FindDeprecatedFields("org.old.types..*", null, true)),
              java(
                """
                  import org.old.types.D;
                  class Test {
                      @Deprecated
                      void test(int n) {
                          System.out.println(D.FIELD);
                      }
                  }
                  """
              )
            );
        }

        @Test
        void ignoreDeprecationsInDeprecatedClass() {
            rewriteRun(
              spec -> spec.recipe(new FindDeprecatedFields("org.old.types..*", null, true)),
              java(
                """
                  import org.old.types.D;

                  @Deprecated
                  class Test {
                      void test(int n) {
                          System.out.println(D.FIELD);
                      }
                  }
                  """
              )
            );
        }

        @Test
        void deprecatedLocalVariablesAndParametersAreNotUses() {
            rewriteRun(
              spec -> spec.recipe(new FindDeprecatedFields(null, null, null)),
              java(
                """
                  class Test {
                      void test(boolean b, @Deprecated int n) {
                          if (b) { @Deprecated String s = "a"; System.out.println(s + n); }
                          else { String s = "b"; System.out.println(s); }
                      }
                  }
                  """
              )
            );
        }

        @Test
        void declarationOfDeprecatedFieldIsNotAUse() {
            rewriteRun(
              spec -> spec.recipe(new FindDeprecatedFields(null, null, null)),
              java(
                """
                  class Test {
                      @Deprecated
                      static int OLD = 1;
                  }
                  """
              ),
              java(
                """
                  enum Color {
                      @Deprecated
                      GREY,
                      GRAY
                  }
                  """
              )
            );
        }

        @Test
        void ignoreDeprecationsInDeprecatedFieldAndEnumConstant() {
            rewriteRun(
              spec -> spec.recipe(new FindDeprecatedFields("org.old.types..*", null, true)),
              java(
                """
                  import org.old.types.D;
                  class Test {
                      @Deprecated
                      static final String FIELD = D.FIELD;
                  }
                  """
              ),
              java(
                """
                  import org.old.types.D;
                  enum Color {
                      @Deprecated
                      GREY(D.FIELD);

                      Color(String s) {
                      }
                  }
                  """
              )
            );
        }
    }
}
