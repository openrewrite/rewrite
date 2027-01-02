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

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.Issue;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class ReplaceAnnotationTest implements RewriteTest {

    @DocumentExample
    @Test
    void matchWithParams() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceAnnotation("@org.jetbrains.annotations.NotNull(\"Test\")", "@lombok.NonNull", null)),
          java(
            """
              import org.jetbrains.annotations.NotNull;

              class A {
                  @NotNull("Test")
                  String testMethod() {}
              }
              """,
            """
              import lombok.NonNull;

              class A {
                  @NonNull
                  String testMethod() {}
              }
              """
          )
        );
    }

    @Test
    void onTypesAndBrackets() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceAnnotation("@p.Old(\"q\")", "@java.lang.SuppressWarnings(\"r\")", null))
            .parser(JavaParser.fromJavaVersion().dependsOn(
              """
                package p;
                import java.lang.annotation.*;
                @Target({ElementType.FIELD, ElementType.TYPE_USE})
                public @interface Old {
                    String value();
                }
                """
            )),
          java(
            """
              import p.Old;

              import java.util.List;
              import java.util.function.Function;

              class Test extends @Old("q") Object {
                  Object o = new int @Old("q") [2] @Old("q") [];
                  int a @Old("q") [];
                  int @Old("q") [] b;
                  List<@Old("q") String> c;
                  Function<Object, Object> f = x -> {
                      int y @Old("q") [] = new int @Old("q") [1];
                      return y;
                  };
                  Object g = new Object() {
                      int z @Old("q") [];
                  };
                  @Old("q") int h;

                  int m(int p @Old("q") []) @Old("q") [] {
                      final int i = 1;
                      if (i > 0) {
                          int j @Old("q") [];
                          return new int @Old("q") [i];
                      }
                      return (int @Old("q") []) new @Old("q") Object();
                  }
              }
              """,
            """
              import java.util.List;
              import java.util.function.Function;

              class Test extends @SuppressWarnings("r") Object {
                  Object o = new int @SuppressWarnings("r") [2] @SuppressWarnings("r") [];
                  int a @SuppressWarnings("r") [];
                  int @SuppressWarnings("r") [] b;
                  List<@SuppressWarnings("r") String> c;
                  Function<Object, Object> f = x -> {
                      int y @SuppressWarnings("r") [] = new int @SuppressWarnings("r") [1];
                      return y;
                  };
                  Object g = new Object() {
                      int z @SuppressWarnings("r") [];
                  };
                  @SuppressWarnings("r") int h;

                  int m(int p @SuppressWarnings("r") []) @SuppressWarnings("r") [] {
                      final int i = 1;
                      if (i > 0) {
                          int j @SuppressWarnings("r") [];
                          return new int @SuppressWarnings("r") [i];
                      }
                      return (int @SuppressWarnings("r") []) new @SuppressWarnings("r") Object();
                  }
              }
              """
          )
        );
    }

    @Test
    void matchNoPrams() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceAnnotation("@org.jetbrains.annotations.NotNull", "@lombok.NonNull", null)),
          java(
            """
              import org.jetbrains.annotations.NotNull;

              class A {
                  @NotNull
                  String testMethod() {}
              }
              """,
            """
              import lombok.NonNull;

              class A {
                  @NonNull
                  String testMethod() {}
              }
              """
          )
        );
    }

    @Test
    void insertWithParams() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceAnnotation("@lombok.NonNull", "@org.jetbrains.annotations.NotNull(\"Test\")", null)),
          java(
            """
              import lombok.NonNull;

              class A {
                  @NonNull
                  String testMethod() {}
              }
              """,
            """
              import org.jetbrains.annotations.NotNull;

              class A {
                  @NotNull("Test")
                  String testMethod() {}
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4441")
    @Test
    void removeWhereNewAnnotationIsAlreadyPresent() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceAnnotation("@org.jetbrains.annotations.NotNull", "@lombok.NonNull", null)),
          java(
            """
              import lombok.NonNull;
              import org.jetbrains.annotations.NotNull;

              class A {
                  @NotNull
                  @NonNull
                  String both;

                  @NonNull
                  @NotNull
                  String bothInOtherOrder;

                  @NotNull
                  String one;

                  void method(@NotNull @NonNull String parameter) {
                  }
              }
              """,
            """
              import lombok.NonNull;

              class A {
                  @NonNull
                  String both;

                  @NonNull
                  String bothInOtherOrder;

                  @NonNull
                  String one;

                  void method(@NonNull String parameter) {
                  }
              }
              """
          )
        );
    }

    @Test
    void addRepeatableAnnotationWherePresent() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceAnnotation("@java.lang.Deprecated", "@org.junit.jupiter.api.Tag(\"new\")", null)),
          java(
            """
              import org.junit.jupiter.api.Tag;

              @Deprecated
              @Tag("old")
              class A {
              }
              """,
            """
              import org.junit.jupiter.api.Tag;

              @Tag("new")
              @Tag("old")
              class A {
              }
              """
          )
        );
    }

    @Test
    void replaceWithSameTypeAndOtherArgument() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceAnnotation("@org.jetbrains.annotations.NotNull(\"Test\")", "@org.jetbrains.annotations.NotNull(\"Null not permitted\")", null)),
          java(
            """
              import org.jetbrains.annotations.NotNull;

              class A {
                  @NotNull("Test")
                  String field;
              }
              """,
            """
              import org.jetbrains.annotations.NotNull;

              class A {
                  @NotNull("Null not permitted")
                  String field;
              }
              """
          )
        );
    }

    @Test
    void methodWithAnnotatedParameter() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceAnnotation("@org.jetbrains.annotations.NotNull", "@lombok.NonNull", null)),
          java(
            """
              import org.jetbrains.annotations.NotNull;
              import org.jetbrains.annotations.Nullable;

              class A {
                  void methodName(
                      @Nullable final boolean valueVar) {
                      @NotNull final String nullableVar = "test";
                  }
              }
              """,
            """
              import lombok.NonNull;
              import org.jetbrains.annotations.Nullable;

              class A {
                  void methodName(
                      @Nullable final boolean valueVar) {
                      @NonNull final String nullableVar = "test";
                  }
              }
              """
          )
        );
    }

    @Test
    void enumWithParameter() {

        rewriteRun(
          spec -> spec.recipe(new ReplaceAnnotation("@lombok.NonNull", "@org.jetbrains.annotations.NotNull", null)),
          java(
            """
              import lombok.NonNull;

              public enum NullableRecipeValidationEnum {
                  INVALID("invalid"),
                  CLICKED("clicked");

                  private final String value;

                  NullableRecipeValidationEnum(@NonNull final String value){
                      this.value = value;
                  }
              }
              """,
            """
              import org.jetbrains.annotations.NotNull;

              public enum NullableRecipeValidationEnum {
                  INVALID("invalid"),
                  CLICKED("clicked");

                  private final String value;

                  NullableRecipeValidationEnum(@NotNull final String value){
                      this.value = value;
                  }
              }
              """
          )
        );
    }

    @Test
    void recordWithAttibutesAnnotated() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceAnnotation("@org.jetbrains.annotations.NotNull", "@lombok.NonNull", null)),
          java(
            """
              import org.jetbrains.annotations.NotNull;

              public record Person(
                  @NotNull String firstName,
                  @NotNull String lastName
              ) {}
              """,
            """
              import lombok.NonNull;

              public record Person(
                  @NonNull String firstName,
                  @NonNull String lastName
              ) {}
              """
          ));
    }

    @Test
    void attributesInClass() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceAnnotation("@org.jetbrains.annotations.NotNull", "@lombok.NonNull", null)),
          java(
            """
              import org.jetbrains.annotations.NotNull;

              public class Person {
                  @NotNull String firstName="";
                  @NotNull String lastName="";
              }
              """,
            """
              import lombok.NonNull;

              public class Person {
                  @NonNull String firstName="";
                  @NonNull String lastName="";
              }
              """
          ));
    }

    @Nested
    class ClassImports {
        @Test
        void removeArgumentImportForField() {
            rewriteRun(
              spec -> spec.recipe(new ReplaceAnnotation("@java.lang.annotation.Target", "@lombok.NonNull", null)),
              java(
                """
                  import java.lang.annotation.ElementType;
                  import java.lang.annotation.Target;

                  public class Person {
                      @Target(ElementType.FIELD)
                      String firstName="";
                  }
                  """,
                """
                  import lombok.NonNull;

                  public class Person {
                      @NonNull
                      String firstName="";
                  }
                  """
              )
            );
        }

        @Test
        void removeArgumentImportForClass() {
            rewriteRun(
              spec -> spec.recipe(new ReplaceAnnotation("@foo.Foo", "@lombok.NonNull", null)),
              java(
                """
                  package foo;
                  public @interface Foo {
                    Class<?> value();
                  }
                  """
              ),
              java(
                """
                  package bar;
                  public class Bar {}
                  """
              ),
              java(
                """
                  import foo.Foo;
                  import bar.Bar;

                  @Foo(Bar.class)
                  public class Person {
                  }
                  """,
                """
                  import lombok.NonNull;

                  @NonNull
                  public class Person {
                  }
                  """
              )
            );
        }
    }

    @Nested
    class NoMatch {
        @Test
        void noMatchOtherType() {
            rewriteRun(
              spec -> spec.recipe(new ReplaceAnnotation("@org.jetbrains.annotations.NotNull", "@lombok.NonNull", null)),
              java(
                """
                  import org.jetbrains.annotations.Nullable;

                  class A {
                      @Nullable("Test")
                      String testMethod() {}
                  }
                  """
              )
            );
        }

        @Test
        void noMatchParameter() {
            rewriteRun(
              spec -> spec.recipe(new ReplaceAnnotation("@org.jetbrains.annotations.NotNull(\"Test\")", "@lombok.NonNull", null)),
              java(
                """
                  import org.jetbrains.annotations.Nullable;

                  class A {
                      @Nullable("Other")
                      String testMethod() {}
                  }
                  """
              )
            );
        }
    }

}
