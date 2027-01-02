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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class AddMethodParameterTest implements RewriteTest {

    @DocumentExample
    @Test
    void primitive() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "int", "i", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar() {
                  }
              }
              """,
            """
              package foo;

              public class Foo {
                  public void bar(int i) {
                  }
              }
              """
          )
        );
    }

    @Test
    void typePattern() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("*..*#bar(..)", "int", "i", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar() {
                  }
              }
              """,
            """
              package foo;

              public class Foo {
                  public void bar(int i) {
                  }
              }
              """
          )
        );
    }

    @Test
    void primitiveArray() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "int[]", "i", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar() {
                  }
              }
              """,
            """
              package foo;

              public class Foo {
                  public void bar(int[] i) {
                  }
              }
              """
          )
        );
    }

    @Test
    void parameterized() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "java.util.List<java.util.regex.Pattern>", "i", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar() {
                  }
              }
              """,
            """
              package foo;

              import java.util.List;
              import java.util.regex.Pattern;

              public class Foo {
                  public void bar(List<Pattern> i) {
                  }
              }
              """
          )
        );
    }

    @Test
    void wildcard() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "java.util.List<?>", "i", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar() {
                  }
              }
              """,
            """
              package foo;

              import java.util.List;

              public class Foo {
                  public void bar(List<?> i) {
                  }
              }
              """
          )
        );
    }

    @Test
    void wildcardExtends() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "java.util.List<? extends Object>", "i", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar() {
                  }
              }
              """,
            """
              package foo;

              import java.util.List;

              public class Foo {
                  public void bar(List<? extends Object> i) {
                  }
              }
              """
          )
        );
    }

    @CsvSource(delimiter = '|', textBlock = """
      java.util.List<java.util.Map<String, Integer>>      | List<Map<String, Integer>>
      java.util.Map<String, java.util.Map<Long, Byte>>    | Map<String, Map<Long, Byte>>
      java.util.Map<String[], int[][]>                    | Map<String[], int[][]>
      java.util.List<java.util.Map<String, Integer>[]>    | List<Map<String, Integer>[]>
      java.util.List<? super Integer>                     | List<? super Integer>
      java.util.List<? super int[]>                       | List<? super int[]>
      java.util.List<? extends java.util.Map<Long, Byte>> | List<? extends Map<Long, Byte>>
      """)
    @ParameterizedTest
    void nestedTypeArguments(String type, String written) {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar()", type, "name", null)),
          java(
            """
              package foo;

              import java.util.*;

              public class Foo {
                  public void bar() {
                  }
              }
              """,
            """
              package foo;

              import java.util.*;

              public class Foo {
                  public void bar(%s name) {
                  }
              }
              """.formatted(written)
          )
        );
    }

    @Test
    void string() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "String", "i", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar() {
                  }

                  public void bar(int i) {
                  }

                  public void bar(int j) {
                  }
              }
              """,
            """
              package foo;

              public class Foo {
                  public void bar(String i) {
                  }

                  public void bar(int i) {
                  }

                  public void bar(int j, String i) {
                  }
              }
              """
          )
        );
    }

    @Test
    void first() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "int", "i", 0)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar() {
                  }

                  public void bar(int j) {
                  }
              }
              """,
            """
              package foo;

              public class Foo {
                  public void bar(int i) {
                  }

                  public void bar(int i, int j) {
                  }
              }
              """
          )
        );
    }

    @Test
    void qualified() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "java.util.regex.Pattern", "p", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar() {
                  }
                  public void bar(int j) {
                  }
              }
              """,
            """
              package foo;

              import java.util.regex.Pattern;

              public class Foo {
                  public void bar(Pattern p) {
                  }

                  public void bar(int j, Pattern p) {
                  }
              }
              """
          )
        );
    }

    @Test
    void object() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "Object", "o", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar() {
                  }
              }
              """,
            """
              package foo;

              public class Foo {
                  public void bar(Object o) {
                  }
              }
              """
          )
        );
    }

    @Test
    void matchesMethodsInClassesThatImplementInterface() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.A count(foo.Sheep)", "foo.Wolf", "wolf", null)),
          java(
            """
            package foo;

            public interface A {
                int count(Sheep flock);
            }
            """,
            """
            package foo;

            public interface A {
                int count(Sheep flock, Wolf wolf);
            }
            """
          ),
          java(
            """
            package foo;

            public class Sheep {
                public int size() {
                    return 0;
                }
            }
            """
          ),
          java(
            """
            package foo;

            public class Wolf {
            }
            """
          ),
          java(
            """
            package foo;

            public class Sleep implements A {
                @Override
                public int count(Sheep flock) {
                    return flock.size();
                }
            }
            """,
            """
            package foo;

            public class Sleep implements A {
                @Override
                public int count(Sheep flock, Wolf wolf) {
                    return flock.size();
                }
            }
            """
          ),
          java(
            """
            package foo;

            public class Awake implements A {
                @Override
                public int count(Sheep flock) {
                    return 0;
                }
            }
            """,
            """
            package foo;

            public class Awake implements A {
                @Override
                public int count(Sheep flock, Wolf wolf) {
                    return 0;
                }
            }
            """
          )
        );
    }

    @Test
    void updatesMethodType() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "java.util.regex.Pattern", "p", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar(int i) {
                  }
              }
              """,
            """
              package foo;

              import java.util.regex.Pattern;

              public class Foo {
                  public void bar(int i, Pattern p) {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.MethodDeclaration bar = (J.MethodDeclaration) cu.getClasses().getFirst().getBody()
                  .getStatements().getFirst();
                JavaType.Method methodType = bar.getMethodType();
                assertThat(methodType.getParameterNames()).containsExactly("i", "p");
                assertThat(methodType.getParameterTypes()).extracting(TypeUtils::toString)
                  .containsExactly("int", "java.util.regex.Pattern");
                assertThat(bar.getName().getType()).isSameAs(methodType);
            })
          )
        );
    }

    @Test
    void beforeVarargsParameter() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "int", "i", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar(String s, String... rest) {
                  }

                  public void bar(String... rest) {
                  }

                  public void bar(long l, String[]... rest) {
                  }

                  public void bar(char c, final @Deprecated String... rest) {
                  }
              }
              """,
            """
              package foo;

              public class Foo {
                  public void bar(String s, int i, String... rest) {
                  }

                  public void bar(int i, String... rest) {
                  }

                  public void bar(long l, int i, String[]... rest) {
                  }

                  public void bar(char c, int i, final @Deprecated String... rest) {
                  }
              }
              """
          )
        );
    }

    @Test
    void afterArrayParameter() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo#bar(..)", "int", "i", null)),
          java(
            """
              package foo;

              public class Foo {
                  public void bar(String[] rest) {
                  }
              }
              """,
            """
              package foo;

              public class Foo {
                  public void bar(String[] rest, int i) {
                  }
              }
              """
          )
        );
    }

    @Test
    void keepReadingFieldWithNameOfParameter() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo bar(..)", "int", "name", null)),
          java(
            """
              package other;

              public class Constants {
                  public static final int name = 1;
              }
              """
          ),
          java(
            """
              package foo;

              public class Foo {
                  int name;

                  int bar() {
                      name++;
                      Runnable lambda = () -> System.out.println(name);
                      Runnable anonymous = new Runnable() {
                          public void run() {
                              System.out.println(name);
                          }
                      };
                      Object hasItsOwn = new Object() {
                          int name = 3;

                          public String toString() {
                              return "" + name;
                          }
                      };
                      return this.name + name;
                  }
              }
              """,
            """
              package foo;

              public class Foo {
                  int name;

                  int bar(int name) {
                      this.name++;
                      Runnable lambda = () -> System.out.println(this.name);
                      Runnable anonymous = new Runnable() {
                          public void run() {
                              System.out.println(Foo.this.name);
                          }
                      };
                      Object hasItsOwn = new Object() {
                          int name = 3;

                          public String toString() {
                              return "" + name;
                          }
                      };
                      return this.name + this.name;
                  }
              }
              """
          )
        );
    }

    @Test
    void keepReadingStaticFieldWithNameOfParameter() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.* bar(..)", "int", "name", null)),
          java(
            """
              package other;

              public class Constants {
                  public static final int name = 1;
              }
              """
          ),
          java(
            """
              package foo;

              class Foo {
                  static int name;

                  static int bar() {
                      return name;
                  }
              }
              """,
            """
              package foo;

              class Foo {
                  static int name;

                  static int bar(int name) {
                      return Foo.name;
                  }
              }
              """
          ),
          java(
            """
              package foo;

              import static other.Constants.name;

              class Imported {
                  int bar() {
                      return name;
                  }
              }
              """,
            """
              package foo;

              import other.Constants;

              import static other.Constants.name;

              class Imported {
                  int bar(int name) {
                      return Constants.name;
                  }
              }
              """
          )
        );
    }

    @Test
    void variableWithNameOfParameter() {
        rewriteRun(
          spec -> spec.recipe(new AddMethodParameter("foo.Foo bar(..)", "int", "name", null)),
          java(
            """
              package foo;

              import java.util.List;
              import java.util.function.Function;

              public class Foo {
                  void bar() {
                      int name = 1;
                  }

                  void bar(List<String> names) {
                      for (String name : names) {
                      }
                  }

                  void bar(Function<String, String> f) {
                      bar((String name) -> name);
                  }

                  void bar(Object o) {
                      if (o instanceof String name) {
                      }
                  }
              }
              """
          )
        );
    }
}
