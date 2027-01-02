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
package org.openrewrite.java;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.Issue;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class AddOrUpdateAnnotationAttributeTest implements RewriteTest {

    @DocumentExample
    @Test
    void addValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "hello", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String value() default "";
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo("hello")
              public class A {
              }
              """
          )
        );
    }

    @CsvSource(delimiter = '|', textBlock = """
      strings | b,c                        | @Foo                       | @Foo(strings = {"b", "c"})
      strings | b,c                        | @Foo(name = "x")           | @Foo(strings = {"b", "c"}, name = "x")
      strings | {"b", "c"}                 | @Foo(name = "x")           | @Foo(strings = {"b", "c"}, name = "x")
      numbers | 1,2                        | @Foo                       | @Foo(numbers = {1, 2})
      numbers | 1,2                        | @Foo(name = "x")           | @Foo(numbers = {1, 2}, name = "x")
      numbers | 1,2                        | @Foo(numbers = 7)          | @Foo(numbers = {1, 2})
      classes | String.class,Integer.class | @Foo                       | @Foo(classes = {String.class, Integer.class})
      classes | String.class,Integer.class | @Foo(name = "x")           | @Foo(classes = {String.class, Integer.class}, name = "x")
      classes | String.class,Integer.class | @Foo(classes = Long.class) | @Foo(classes = {String.class, Integer.class})
      """)
    @ParameterizedTest
    void writeArray(String attribute, String value, String before, String after) {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", attribute, value, null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String name() default "";
                  String[] strings() default {};
                  int[] numbers() default {};
                  Class<?>[] classes() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              %s
              class A {
              }
              """.formatted(before),
            """
              import org.example.Foo;

              %s
              class A {
              }
              """.formatted(after)
          )
        );
    }

    @Test
    void addValueAttributeClass() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "Integer.class", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<? extends Number> value();
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(Integer.class)
              public class A {
              }
              """
          )
        );
    }

    @Test
    void addValueAttributeFullyQualifiedClass() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "java.math.BigDecimal.class", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<? extends Number> value();
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo
              public class A {
              }
              """,
            """
              import org.example.Foo;

              import java.math.BigDecimal;

              @Foo(BigDecimal.class)
              public class A {
              }
              """
          )
        );
    }

    @Test
    void updateValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "hello", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String value() default "";
              }
              """
          ),

          java(
            """
              import org.example.Foo;

              @Foo("goodbye")
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo("hello")
              public class A {
              }
              """
          )
        );
    }

    @Test
    void updateValueAttributeClass() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "Integer.class", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<? extends Number> value();
              }
              """
          ),

          java(
            """
              import org.example.Foo;

              @Foo(Long.class)
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(Integer.class)
              public class A {
              }
              """
          )
        );
    }

    @Test
    void removeValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, null, null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String value() default "";
              }
              """
          ),

          java(
            """
              import org.example.Foo;

              @Foo("goodbye")
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo
              public class A {
              }
              """
          )
        );
    }

    @Test
    void removeValueAttributeClass() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, null, null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<? extends Number> value();
              }
              """
          ),

          java(
            """
              import org.example.Foo;

              @Foo(Long.class)
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo
              public class A {
              }
              """
          )
        );
    }

    @Test
    void removeExplicitAttributeNameWhenRemovingValue() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", "name", null, null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String value();
                  String name();
              }
              """
          ),

          java(
            """
              import org.example.Foo;

              @Foo(value = "newTest1", name = "newTest2")
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo("newTest1")
              public class A {
              }
              """
          )
        );
    }

    @Test
    void addNamedAttribute() {
        rewriteRun(spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.junit.Test", "timeout", "500", null, null, null)),
          java(
            """
              package org.junit;
              public @interface Test {
                  long timeout() default 0L;
              }
              """
          ),
          java(
            """
              import org.junit.Test;

              class SomeTest {

                  @Test
                  void foo() {
                  }
              }
              """,
            """
              import org.junit.Test;

              class SomeTest {

                  @Test(timeout = 500)
                  void foo() {
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.junit.Test", "timeout", "500", null, null, null)),
          java(
            """
              package org.junit;
              public @interface Test {
                  long timeout() default 0L;
              }
              """
          ),
          java(
            """
              import org.junit.Test;

              class SomeTest {

                  @Test(timeout = 1)
                  void foo() {
                  }
              }
              """,
            """
              import org.junit.Test;

              class SomeTest {

                  @Test(timeout = 500)
                  void foo() {
                  }
              }
              """
          )
        );
    }

    @Test
    void removeAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.junit.Test", "timeout", null, null, null, null)),
          java(
            """
              package org.junit;
              public @interface Test {
                  long timeout() default 0L;
              }
              """
          ),
          java(
            """
              import org.junit.Test;

              class SomeTest {

                  @Test(timeout = 1)
                  void foo() {
                  }
              }
              """,
            """
              import org.junit.Test;

              class SomeTest {

                  @Test
                  void foo() {
                  }
              }
              """
          )
        );
    }

    @Test
    void preserveExistingAttributes() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.junit.Test", "timeout", "500", null, null, null)),
          java(
            """
              package org.junit;
              public @interface Test {
                  long timeout() default 0L;
                  String foo() default "";
              }
              """
          ),

          java(
            """
              import org.junit.Test;

              class SomeTest {

                  @Test(foo = "")
                  void foo() {
                  }
              }
              """,
            """
              import org.junit.Test;

              class SomeTest {

                  @Test(timeout = 500, foo = "")
                  void foo() {
                  }
              }
              """
          )
        );
    }

    @Test
    void implicitValueToExplicitValue() {
        rewriteRun(spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.junit.Test", "other", "1", null, null, null)),
          java(
            """
              package org.junit;
              public @interface Test {
                  long other() default 0L;
                  String value() default "";
              }
              """
          ),
          java(
            """
              import org.junit.Test;

              class SomeTest {

                  @Test("foo")
                  void foo() {
                  }
              }
              """,
            """
              import org.junit.Test;

              class SomeTest {

                  @Test(other = 1, value = "foo")
                  void foo() {
                  }
              }
              """
          )
        );
    }

    @Test
    void implicitValueToExplicitValueClass() {
        rewriteRun(spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.junit.Test", "other", "1", null, null, null)),
          java(
            """
              package org.junit;
              public @interface Test {
                  long other() default 0L;
                  Class<? extends Number> value();
              }
              """
          ),
          java(
            """
              import org.junit.Test;

              class SomeTest {

                  @Test(Integer.class)
                  void foo() {
                  }
              }
              """,
            """
              import org.junit.Test;

              class SomeTest {

                  @Test(other = 1, value = Integer.class)
                  void foo() {
                  }
              }
              """
          )
        );
    }

    @Test
    void dontChangeWhenSetToAddOnly() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.junit.Test", "other", "1", null, true, false)),
          java(
            """
              package org.junit;
              public @interface Test {
                  long other() default 0L;
                  String value() default "";
              }
              """
          ),
          java(
            """
              import org.junit.Test;

              class SomeTest {
                  @Test(other = 0)
                  void foo() {
                  }
              }
              """
          )
        );
    }

    @Test
    void changeWhenSetTargetsNonUsedMethod() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.junit.Test", "value", "1", null, true, false)),
          java(
            """
              package org.junit;
              public @interface Test {
                  long other() default 0L;
                  int value() default 0;
              }
              """
          ),
          java(
            """
              import org.junit.Test;

              class SomeTest {
                  @Test(other = 0)
                  void foo() {
                  }
              }
              """,
            """
              import org.junit.Test;

              class SomeTest {
                  @Test(value = 1, other = 0)
                  void foo() {
                  }
              }
              """
          )
        );
    }

    @Test
    void arrayInAnnotationAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            "newTest",
            null,
            false,
            false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(array = {"oldTest"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(array = {"newTest"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void arrayInAnnotationValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "newTest",
            null,
            false,
            false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo({"oldTest"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo({"newTest"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void arrayInAnnotationExplicitValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "newTest",
            null,
            false,
            false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(value = {"oldTest"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo("newTest")
              public class A {
              }
              """
          )
        );
    }

    @Test
    void arrayInputMoreThanOneInAnnotationAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            "newTest1,newTest2",
            null,
            false,
            false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(array = {"oldTest"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(array = {"newTest1", "newTest2"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void arrayInputMoreThanOneInAnnotationLiteralAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            "newTest1,newTest2",
            null,
            false,
            false
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(array = "oldTest")
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(array = {"newTest1", "newTest2"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void arrayInputMoreThanOneInAnnotationLiteralValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "newTest1,newTest2",
            null,
            false,
            false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo("oldTest")
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo({"newTest1", "newTest2"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void arrayInputMoreThanOneInAnnotationValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "newTest1,newTest2",
            null,
            false,
            false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo({"oldTest"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo({"newTest1", "newTest2"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void addArrayInputInAnnotationAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            "newTest1,newTest2",
            null,
            false,
            false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(array = {"newTest1", "newTest2"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void addArrayInputInAnnotationAttributeWithAppendTrue() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            "newTest1,newTest2",
            null,
            false,
            true)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(array = {"newTest1", "newTest2"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void addArrayInputInAnnotationAttributeEmptyBraces() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            "newTest1,newTest2",
            null,
            false,
            null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo()
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(array = {"newTest1", "newTest2"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void removeArrayInputInAnnotationAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            null,
            null,
            null,
            false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(array = {"newTest1", "newTest2"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo
              public class A {
              }
              """
          )
        );
    }

    @Test
    void addOtherAttributeInArrayAnnotation() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "string",
            "test",
            null,
            null,
            false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
                  String string() default "";
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(array = {"newTest1", "newTest2"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(string = "test", array = {"newTest1", "newTest2"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void addOtherAttributeInArrayValueAnnotation() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "string",
            "test",
            null,
            null,
            false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
                  String string() default "";
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo({"newTest1", "newTest2"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(string = "test", value = {"newTest1", "newTest2"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void dontChangeWhenAttributeDoesNotMatchAtAll() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            "b",
            null,
            false,
            true)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo({"a"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void appendSingleValueToExistingArrayAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            "b",
            null,
            false,
            true)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(array = {"a"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(array = {"a", "b"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void appendSingleValueToExistingArrayValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "b",
            null,
            false,
            true)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo({"a"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo({"a", "b"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void appendMultipleValuesToExistingArrayAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            "b,c",
            null,
            false,
            true)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(array = {"a"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(array = {"a", "b", "c"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void appendMultipleValuesToExistingArrayValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "b,c",
            null,
            false,
            true)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo({"a"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo({"a", "b", "c"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void appendMultipleValuesToExistingArrayAttributeWithOverlap() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            "b,c",
            null,
            false,
            true)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(array = {"a", "b"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(array = {"a", "b", "c"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void appendMultipleValuesToExistingArrayValueAttributeWithOverlap() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "b,c",
            null,
            false,
            true)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo({"a", "b"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo({"a", "b", "c"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void appendMultipleValuesToExistingArrayAttributeNonSet() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "array",
            "b,c",
            null,
            false,
            true)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] array() default {};
              }

              public class A {
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(array = {"a", "b"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(array = {"a", "b", "c"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void appendMultipleValuesToExistingArrayValueAttributeNonSet() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "b,c",
            null,
            false,
            true)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }

              public class A {
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo({"a", "b"})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo({"a", "b", "c"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void updateConstantWithValue() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", "value", "hello", null, false, null)),
          java(
            """
              package org.example;

              public class Const {
                  public class A {
                      public class B {
                          public static final String HI = "hi";
                      }
                  }
              }
              """
          ),
          java(
            """
              package org.example;
              public @interface Foo {
                  String value() default "";
              }
              """
          ),
          java(
            """
              import org.example.Foo;
              import org.example.Const;

              @Foo(value = Const.A.B.HI)
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo("hello")
              public class A {
              }
              """
          )
        );
    }

    @Test
    void keepStarImportOfKeptArgument() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", "name", "new", null, false, null)),
          java(
            """
              package org.example;

              import java.util.concurrent.TimeUnit;

              public @interface Foo {
                  String name() default "";
                  TimeUnit unit() default TimeUnit.SECONDS;
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              import static java.util.concurrent.TimeUnit.*;

              @Foo(name = "old", unit = MILLISECONDS)
              public class A {
              }
              """,
            """
              import org.example.Foo;

              import static java.util.concurrent.TimeUnit.*;

              @Foo(name = "new", unit = MILLISECONDS)
              public class A {
              }
              """
          )
        );
    }

    @Disabled("There is no way to determine right now to determine whether the `attributeValue` is meant as constant or as String value")
    @Test
    void updateConstantWithConstant() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", "value", "Const.A.B.BYE", null, false, null)),
          java(
            """
              package org.example;

              public class Const {
                  public class A {
                      public class B {
                          public static final String HI = "hi";
                          public static final String BYE = "bye";
                      }
                  }
              }
              """
          ),
          java(
            """
              package org.example;
              public @interface Foo {
                  String value() default "";
              }
              """
          ),
          java(
            """
              import org.example.Foo;
              import org.example.Const;

              @Foo(value = Const.A.B.HI)
              public class A {
              }
              """,
            """
              import org.example.Foo;
              import org.example.Const;

              @Foo(value = Const.A.B.HI2)
              public class A {
              }
              """
          )
        );
    }

    @Test
    void addAttributeToNestedAnnotationArray() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Bar",
            "attribute",
            "",
            null,
            null,
            false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Bar[] array() default {};
              }
              """
          ),
          java(
            """
              package org.example;
              public @interface Bar {
                  String attribute() default "";
              }
              """
          ),
          java(
            """
              import org.example.Foo;
              import org.example.Bar;

              @Foo(array = { @Bar() })
              public class A {
              }
              """,
            """
              import org.example.Foo;
              import org.example.Bar;

              @Foo(array = { @Bar(attribute = "") })
              public class A {
              }
              """
          )
        );
    }

    @Nested
    class OnMatch {
        @Test
        void matchValue() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "hello", "goodbye", null, null)),
              java(
                """
                  package org.example;
                  public @interface Foo {
                      String value() default "";
                  }
                  """,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;

                  @Foo("goodbye")
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;

                  @Foo("hello")
                  public class A {
                  }
                  """
              )
            );
        }

        @Test
        void matchConstant() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "hi", "Const.A.B.HI", false, null))
                // the old value is matched as written, so it misses `org.example.Const.A.B.HI`
                .recipeQualityValidation(RecipeQualityValidation.builder().matchByTypeNotName(false).build()),
              java(
                """
                  package org.example;

                  public class Const {
                      public class A {
                          public class B {
                              public static final String HI = "hi";
                          }
                      }
                  }
                  """
              ),
              java(
                """
                  package org.example;
                  public @interface Foo {
                      String value() default "";
                  }
                  """
              ),
              java(
                """
                  import org.example.Foo;
                  import org.example.Const;

                  @Foo(Const.A.B.HI)
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;

                  @Foo("hi")
                  public class A {
                  }
                  """
              )
            );
        }

        @Disabled("We can't support this right now, as there is no reference to the actual string literal of the constant")
        @Test
        void matchConstantLiteral() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "hello", "hi", false, null)),
              java(
                """
                  package org.example;

                  public class Const {
                      public class A {
                          public class B {
                              public static final String HI = "hi";
                          }
                      }
                  }
                  """
              ),
              java(
                """
                  package org.example;
                  public @interface Foo {
                      String value() default "";
                  }
                  """
              ),
              java(
                """
                  import org.example.Foo;
                  import org.example.Const;

                  @Foo(Const.A.B.HI)
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;
                  import org.example.Const;

                  @Foo("hello")
                  public class A {
                  }
                  """
              )
            );
        }

        @Test
        void matchEnumValue() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "Values.TWO", "Values.ONE", null, null))
                // the old value is matched as written, so it misses `org.example.Values.ONE`
                .recipeQualityValidation(RecipeQualityValidation.builder().matchByTypeNotName(false).build()),
              java(
                """
                  package org.example;
                  public @interface Foo {
                      Values value() default "";
                  }
                  public enum Values {ONE, TWO}
                  """,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;
                  import org.example.Values;

                  @Foo(Values.ONE)
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;
                  import org.example.Values;

                  @Foo(Values.TWO)
                  public class A {
                  }
                  """
              )
            );
        }

        @Test
        void replaceValueArrayWhenSingleValueMatchesImplicitArray() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "Values.TWO,Values.THREE", "Values.ONE", null, null))
                // the old value is matched as written, so it misses `org.example.Values.ONE`
                .recipeQualityValidation(RecipeQualityValidation.builder().matchByTypeNotName(false).build()),
              java(
                """
                  package org.example;
                  public @interface Foo {
                      Values[] value() default "";
                  }
                  public enum Values {ONE, TWO,THREE}
                  """,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;
                  import org.example.Values;

                  @Foo(Values.ONE)
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;
                  import org.example.Values;

                  @Foo({Values.TWO, Values.THREE})
                  public class A {
                  }
                  """,
                spec -> spec.afterRecipe(AddOrUpdateAnnotationAttributeTest::assertArrayElementsAreValuesConstants)
              )
            );
        }

        @Test
         void addExplicitValueToImplicitArrayWhenAddingNewAttribute() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", "name", "hello", null, null, null)),
              java(
                """
                  package org.example;
                  public @interface Foo {
                      String name() default "";
                      Values[] value() default "";
                  }
                  public enum Values {ONE, TWO}
                  """,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;
                  import org.example.Values;

                  @Foo(Values.TWO)
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;
                  import org.example.Values;

                  @Foo(name = "hello", value = Values.TWO)
                  public class A {
                  }
                  """
              )
            );
        }


        @Test
        void matchValueInArray() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
                "org.example.Foo",
                null,
                "hello",
                "hi",
                null,
                false)),
              java(
                """
                  package org.example;
                  public @interface Foo {
                      String[] value() default "";
                  }
                  """,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;

                  @Foo({"welcome", "hi", "goodbye"})
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;

                  @Foo({"welcome", "hello", "goodbye"})
                  public class A {
                  }
                  """
              )
            );
        }

        @Test
        void matchValueInArrayWhenAppending() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
                "org.example.Foo",
                null,
                "hello,cheerio",
                "hi",
                null,
                true)),
              java(
                """
                  package org.example;
                  public @interface Foo {
                      String[] value() default "";
                  }
                  """,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;

                  @Foo({"welcome", "hi", "goodbye"})
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;

                  @Foo({"welcome", "hello", "cheerio", "goodbye"})
                  public class A {
                  }
                  """
              )
            );
        }

        @Test
        void noMatchValue() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "hello", "hi", null, null)),
              java(
                """
                  package org.example;
                  public @interface Foo {
                      String value() default "";
                  }
                  """,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;

                  @Foo("goodbye")
                  public class A {
                  }
                  """
              )
            );
        }

        @Test
        void matchClass() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "Integer.class", "Long.class", null, null))
                // the old value is matched as written, so it misses `java.lang.Long.class`
                .recipeQualityValidation(RecipeQualityValidation.builder().matchByTypeNotName(false).build()),
              java(
                """
                  package org.example;
                  public @interface Foo {
                      Class<? extends Number> value();
                  }
                  """,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;

                  @Foo(Long.class)
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;

                  @Foo(Integer.class)
                  public class A {
                  }
                  """
              )
            );
        }

        @Test
        void nomatchClass() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", null, "Integer.class", "Double.class", null, null)),
              java(
                """
                  package org.example;
                  public @interface Foo {
                      Class<?> value();
                  }
                  """,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;

                  @Foo(Long.class)
                  public class A {
                  }
                  """
              )
            );
        }
    }

    @Nested
    class AsValueAttribute {

        @Language("java")
        private static final String FOO_ANNOTATION_WITH_STRING_ARRAY_VALUE = """
          package org.example;
          public @interface Foo {
              String[] value() default {};
          }
          """;

        @Test
        void implicitWithNullAttributeName() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
                "org.example.Foo",
                null,
                "b",
                null,
                false,
                true)),
              java(
                FOO_ANNOTATION_WITH_STRING_ARRAY_VALUE,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;

                  @Foo({"a"})
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;

                  @Foo({"a", "b"})
                  public class A {
                  }
                  """
              )
            );
        }

        @Test
        void implicitWithAttributeNameValue() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
                "org.example.Foo",
                null,
                "b",
                null,
                false,
                true)),
              java(
                FOO_ANNOTATION_WITH_STRING_ARRAY_VALUE,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;

                  @Foo(value = {"a"})
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;

                  @Foo({"a", "b"})
                  public class A {
                  }
                  """
              )
            );
        }

        @Test
        void explicitWithNullAttributeName() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
                "org.example.Foo",
                null,
                "b",
                null,
                false,
                true)),
              java(
                FOO_ANNOTATION_WITH_STRING_ARRAY_VALUE,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;

                  @Foo(value = {"a"})
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;

                  @Foo({"a", "b"})
                  public class A {
                  }
                  """
              )
            );
        }

        @Test
        void explicitWithAttributeNameValue() {
            rewriteRun(
              spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
                "org.example.Foo",
                "value",
                "b",
                null,
                false,
                true)),
              java(
                FOO_ANNOTATION_WITH_STRING_ARRAY_VALUE,
                SourceSpec::skip
              ),
              java(
                """
                  import org.example.Foo;

                  @Foo(value = {"a"})
                  public class A {
                  }
                  """,
                """
                  import org.example.Foo;

                  @Foo({"a", "b"})
                  public class A {
                  }
                  """
              )
            );
        }
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5526")
    @Test
    void fieldAccessArgumentDefaultAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo", null, "hello", null, false, false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }
              """
          ),
          java(
            """
              package org.example;
              public interface Bar {
                  String BAR = "bar";
              }
              """
          ),
          java(
            """
              import org.example.Bar;
              import org.example.Foo;

              @Foo({Bar.BAR})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo({"hello"})
              public class A {
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5526")
    @Test
    void fieldAccessArgumentNamedAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo", "foo", "hello", null, false, false)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] foo() default {};
              }
              """
          ),
          java(
            """
              package org.example;
              public interface Bar {
                  String BAR = "bar";
              }
              """
          ),
          java(
            """
              import org.example.Bar;
              import org.example.Foo;

              @Foo(foo = {Bar.BAR})
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(foo = {"hello"})
              public class A {
              }
              """
          )
        );
    }

    @Test
    void doNotMisMatchWhenUsingFieldReferenceOnNamedAttribute() {
        rewriteRun(
          spec -> spec.recipe(
            new AddOrUpdateAnnotationAttribute(
              "org.example.Foo",
              "name",
              "newValue",
              "oldValue",
              null,
              null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String name() default "";
              }
              """,
            SourceSpec::skip
          ),
          java(
            """
              import org.example.Foo;

              @Foo(name = A.OTHER_VALUE)
              public class A {
                  public static final String OTHER_VALUE = "otherValue";
              }
              """
          )
        );
    }

    @Test
    void doNotMisMatchOnMissingNamedAttributeWhenOldAttributeValueShouldMatch() {
        rewriteRun(
          spec -> spec.recipe(
            new AddOrUpdateAnnotationAttribute(
              "org.example.Foo",
              "name",
              "newValue",
              "oldValue",
              null,
              null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String name() default "";
                  String value() default "";
              }
              """,
            SourceSpec::skip
          ),
          java(
            """
              import org.example.Foo;

              @Foo(value = "oldValue")
              public class A {}
              """
          )
        );
    }

    @Test
    void doNotAddOrRemoveExplicitParameterNameValueWhenOldAttributeValueDoesNotMatchAndAttributeNameIsNotValue() {
        rewriteRun(
          spec -> spec.recipe(
            new AddOrUpdateAnnotationAttribute(
              "org.example.Foo",
              "name",
              "newValue",
              "oldValue",
              null,
              null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String name() default "";
                  String value() default "";
              }
              """,
            SourceSpec::skip
          ),
          java(
            """
              import org.example.Foo;

              @Foo("oldValue")
              public class A {}

              @Foo(value = "oldExplicitValue")
              public class B {}
              """
          )
        );
    }


    @Test
    void doNotAddOrRemoveExplicitParameterNameValueWhenOldAttributeValueDoesMatchAndAttributeNameIsValue() {
        rewriteRun(
          spec -> spec.recipe(
            new AddOrUpdateAnnotationAttribute(
              "org.example.Foo",
              "value",
              "newValue",
              "oldValue",
              null,
              null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String name() default "";
                  String value() default "";
              }
              """,
            SourceSpec::skip
          ),
          java(
            """
              import org.example.Foo;

              @Foo("newValue")
              public class A {}

              @Foo(value = "newValue")
              public class B {}
              """
          )
        );
    }

    @Test
    void doAddExplicitParameterNameValueWhenOldAttributeValueIsNullAndAttributeNameIsNotValue() {
        rewriteRun(
          spec -> spec.recipe(
            new AddOrUpdateAnnotationAttribute(
              "org.example.Foo",
              "name",
              "aName",
              null,
              null,
              null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String name() default "";
                  String value() default "";
              }
              """,
            SourceSpec::skip
          ),
          java(
            """
              import org.example.Foo;

              @Foo("someValue")
              public class A {}

              @Foo(value = "someValue")
              public class B {}
              """,
            """
              import org.example.Foo;

              @Foo(name = "aName", value = "someValue")
              public class A {}

              @Foo(name = "aName", value = "someValue")
              public class B {}
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/pull/5918")
    @Test
    void attributeWithShallowType() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeType("org.example.Bar", "org.example.Foo", true),
            new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "required",
            "true",
            null,
            true,
            false)
          ),
          java(
            """
              package org.example;
              public @interface Bar {
                String value() default "";
              }
              """
          ),
          java(
            """
              import org.example.Bar;

              @Bar("q")
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(required = true, value = "q")
              public class A {
              }
              """
          )
        );
    }

    @Test
    void respectsAppendArrayWhenGoingFromLiteralToArraySingle() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "bars",
            "xyz",
            null,
            null,
            true
          )),
          //language=java
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] bars() default {};
              }
              """,
            SourceSpec::skip
          ),
          //language=java
          java(
            """
              import org.example.Foo;

              @Foo(bars = "abc")
              public class A {}
              """,
            """
              import org.example.Foo;

              @Foo(bars = {"abc", "xyz"})
              public class A {}
              """
          )
        );
    }

    @Test
    void respectsAppendArrayWhenGoingFromLiteralToArrayMulti() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "bars",
            "xyz,def",
            null,
            null,
            true
          )),
          //language=java
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] bars() default {};
              }
              """,
            SourceSpec::skip
          ),
          //language=java
          java(
            """
              import org.example.Foo;

              @Foo(bars = "abc")
              public class A {}
              """,
            """
              import org.example.Foo;

              @Foo(bars = {"abc", "xyz", "def"})
              public class A {}
              """
          )
        );
    }

    @Test
    void respectsAppendArrayWhenGoingFromImplicitLiteralValueToArray() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "xyz",
            null,
            null,
            true
          )),
          //language=java
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }
              """,
            SourceSpec::skip
          ),
          //language=java
          java(
            """
              import org.example.Foo;

              @Foo("abc")
              public class A {}
              """,
            """
              import org.example.Foo;

              @Foo({"abc", "xyz"})
              public class A {}
              """
          )
        );
    }

    @Test
    void addFullyQualifiedEnumValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "org.example.Values.ONE",
            null,
            null,
            null
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  Values value();
              }
              """
          ),
          java(
            """
              package org.example;
              public enum Values { ONE, TWO }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo
              public class A {
              }
              """,
            """
              import org.example.Foo;
              import org.example.Values;

              @Foo(Values.ONE)
              public class A {
              }
              """
          )
        );
    }

    @Test
    void updateToFullyQualifiedEnumValueAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "org.example.Values.TWO",
            null,
            null,
            null
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  Values value();
              }
              """
          ),
          java(
            """
              package org.example;
              public enum Values { ONE, TWO }
              """
          ),
          java(
            """
              import org.example.Foo;
              import org.example.Values;

              @Foo(Values.ONE)
              public class A {
              }
              """,
            """
              import org.example.Foo;
              import org.example.Values;

              @Foo(Values.TWO)
              public class A {
              }
              """
          )
        );
    }

    @Test
    void shortenFullyQualifiedEnumValueOfArrayAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "java.lang.annotation.Target",
            null,
            "java.lang.annotation.ElementType.TYPE",
            null,
            null,
            null
          )),
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target(ElementType.METHOD)
              @interface A {
              }
              """,
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target(ElementType.TYPE)
              @interface A {
              }
              """
          )
        );
    }

    @Test
    void addBareAndFullyQualifiedEnumValues() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "TWO, org.example.Values.THREE",
            null,
            null,
            null
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  Values[] value();
              }
              """
          ),
          java(
            """
              package org.example;
              public enum Values { ONE, TWO, THREE }
              """
          ),
          java(
            """
              import org.example.Foo;

              import static org.example.Values.TWO;

              @Foo
              public class A {
              }
              """,
            """
              import org.example.Foo;

              import static org.example.Values.TWO;

              @Foo({TWO, org.example.Values.THREE})
              public class A {
              }
              """,
            spec -> spec.afterRecipe(AddOrUpdateAnnotationAttributeTest::assertArrayElementsAreValuesConstants)
          )
        );
    }

    @Test
    void updateNestedEnumValueWrittenThroughItsOuterClass() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "Outer.Kind.TWO",
            null,
            null,
            null
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  Outer.Kind value();
              }
              """
          ),
          java(
            """
              package org.example;
              public class Outer {
                  public enum Kind { ONE, TWO }
              }
              """
          ),
          java(
            """
              import org.example.Foo;
              import org.example.Outer;

              @Foo(Outer.Kind.ONE)
              public class A {
              }
              """,
            """
              import org.example.Foo;
              import org.example.Outer;

              @Foo(Outer.Kind.TWO)
              public class A {
              }
              """
          )
        );
    }

    @Test
    void typeOnlyTheValueOfTheUpdatedAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "kinds",
            "Values.ALL",
            null,
            null,
            null
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  Values[] kinds() default {};
                  Other other();
              }
              """
          ),
          java(
            """
              package org.example;
              public enum Values { ONE, ALL }
              """
          ),
          java(
            """
              package org.example;
              public enum Other { ALL }
              """
          ),
          java(
            """
              import org.example.Foo;
              import org.example.Values;

              import static org.example.Other.ALL;

              @Foo(kinds = Values.ONE, other = ALL)
              public class A {
              }
              """,
            """
              import org.example.Foo;
              import org.example.Values;

              import static org.example.Other.ALL;

              @Foo(kinds = Values.ALL, other = ALL)
              public class A {
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                var other = (J.Assignment) cu.getClasses().getFirst().getLeadingAnnotations().getFirst().getArguments().get(1);
                var constant = ((J.Identifier) other.getAssignment()).getFieldType();
                assertThat(constant).isNotNull();
                assertThat(TypeUtils.isOfClassType(constant.getOwner(), "org.example.Other")).isTrue();
            })
          )
        );
    }

    @Test
    void addAttributeNextToImplicitValueOfTheSameConstant() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "kinds",
            "TWO",
            null,
            null,
            null
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  Values[] kinds() default {};
                  Values value();
              }
              """
          ),
          java(
            """
              package org.example;
              public enum Values { ONE, TWO }
              """
          ),
          java(
            """
              import org.example.Foo;

              import static org.example.Values.TWO;

              @Foo(TWO)
              public class A {
              }
              """,
            """
              import org.example.Foo;

              import static org.example.Values.TWO;

              @Foo(kinds = TWO, value = TWO)
              public class A {
              }
              """
          )
        );
    }

    private static void assertArrayElementsAreValuesConstants(J.CompilationUnit cu) {
        var values = (J.NewArray) cu.getClasses().getFirst().getLeadingAnnotations().getFirst().getArguments().getFirst();
        assertThat(values.getInitializer()).allSatisfy(value -> {
            J.Identifier name = value instanceof J.FieldAccess fa ? fa.getName() : (J.Identifier) value;
            assertThat(name.getFieldType()).isNotNull();
            assertThat(TypeUtils.isOfClassType(name.getFieldType().getOwner(), "org.example.Values")).isTrue();
            if (value instanceof J.FieldAccess fa) {
                assertThat(TypeUtils.isOfClassType(fa.getTarget().getType(), "org.example.Values")).isTrue();
            }
        });
    }

    @Test
    void appendClassValueToExistingClassAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "Long.class",
            null,
            null,
            true
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?>[] value();
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(Integer.class)
              public class A {}
              """,
            """
              import org.example.Foo;

              @Foo({Integer.class, Long.class})
              public class A {}
              """
          )
        );
    }

    @Test
    void replaceIntArrayValues() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "versions",
            "17, 21",
            null,
            false,
            false
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  int[] versions();
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(versions = {11, 17})
              public class A {}
              """,
            """
              import org.example.Foo;

              @Foo(versions = {17, 21})
              public class A {}
              """
          )
        );
    }

    @Test
    void addStringValueToExistingValueArrayWithoutAppend() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.springframework.context.annotation.ImportResource",
            null,
            "classpath:b.xml",
            null,
            null,
            false
          )),
          java(
            """
              package org.springframework.context.annotation;
              public @interface ImportResource {
                  String[] value() default {};
                  String[] locations() default {};
                  Class<?> reader() default Object.class;
              }
              """
          ),
          java(
            """
              package com.example;

              import org.springframework.context.annotation.ImportResource;

              @ImportResource(value = {"classpath:a.xml"})
              public class Application {
              }
              """,
            """
              package com.example;

              import org.springframework.context.annotation.ImportResource;

              @ImportResource("classpath:b.xml")
              public class Application {
              }
              """
          )
        );
    }

    @Test
    void appendStringValueToExistingValueArray() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.springframework.context.annotation.ImportResource",
            null,
            "classpath:b.xml",
            null,
            null,
            true
          )),
          java(
            """
              package org.springframework.context.annotation;
              public @interface ImportResource {
                  String[] value() default {};
                  String[] locations() default {};
                  Class<?> reader() default Object.class;
              }
              """
          ),
          java(
            """
              package com.example;

              import org.springframework.context.annotation.ImportResource;

              @ImportResource(value = {"classpath:a.xml"})
              public class Application {
              }
              """,
            """
              package com.example;

              import org.springframework.context.annotation.ImportResource;

              @ImportResource({"classpath:a.xml", "classpath:b.xml"})
              public class Application {
              }
              """
          )
        );
    }

    @Test
    void appendStringValueToExistingEmptyValueArray() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "hello",
            null,
            null,
            true
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  String[] value() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(value = {})
              public class A {}
              """,
            """
              import org.example.Foo;

              @Foo("hello")
              public class A {}
              """
          )
        );
    }

    @Test
    void addMultipleClassValuesToAnnotation() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "Integer.class,Long.class",
            null,
            null,
            null
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?>[] value();
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo
              public class A {}
              """,
            """
              import org.example.Foo;

              @Foo({Integer.class, Long.class})
              public class A {}
              """
          )
        );
    }

    @Test
    void appendFullyQualifiedClassValueFromSamePackage() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "com.example.MyConfig.class",
            null,
            null,
            true
          )),
          java(
            """
              package com.example;
              public class MyConfig {}
              """
          ),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?>[] value();
              }
              """
          ),
          java(
            """
              package com.example;

              import org.example.Foo;

              @Foo(OtherConfig.class)
              public class Application {}
              """,
            """
              package com.example;

              import org.example.Foo;

              @Foo({OtherConfig.class, MyConfig.class})
              public class Application {}
              """
          ),
          java(
            """
              package com.example;
              public class OtherConfig {}
              """
          )
        );
    }

    @Test
    void appendFullyQualifiedClassValueToExistingClassAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "com.example.MyClass.class",
            null,
            null,
            true
          )),
          java(
            """
              package com.example;
              public class MyClass {}
              """
          ),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?>[] value();
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(Integer.class)
              public class A {}
              """,
            """
              import com.example.MyClass;
              import org.example.Foo;

              @Foo({Integer.class, MyClass.class})
              public class A {}
              """
          )
        );
    }

    @Test
    void appendClassValueToExistingNamedClassAttribute() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "classes",
            "Long.class",
            null,
            null,
            true
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?>[] classes();
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(classes = Integer.class)
              public class A {}
              """,
            """
              import org.example.Foo;

              @Foo(classes = {Integer.class, Long.class})
              public class A {}
              """
          )
        );
    }

    @Test
    void appendClassValueToExistingNamedClassAttributeWithImport() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "classes",
            "org.example.data.SomeData.class",
            null,
            null,
            true
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?>[] classes();
              }
              """
          ),
          java(
            """
                package org.example.data;
                public interface SomeData {
                }
                """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(classes = Integer.class)
              public class A {}
              """,
            """
              import org.example.Foo;
              import org.example.data.SomeData;

              @Foo(classes = {Integer.class, SomeData.class})
              public class A {}
              """
          )
        );
    }

    @Test
    void createClassValueAttributeWithImportNonJvmType() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            "classes",
            "org.example.data.SomeData.class",
            null,
            null,
            true
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?>[] classes();
                  String name;
              }
              """
          ),
          java(
            """
                package org.example.data;
                public interface SomeData {
                }
                """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(name = "name")
              public class A {}
              """,
            """
              import org.example.Foo;
              import org.example.data.SomeData;

              @Foo(classes = SomeData.class, name = "name")
              public class A {}
              """
          )
        );
    }

    @Test
    void dottedStringValueIsNotTreatedAsEnum() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo",
            null,
            "some.dotted.value",
            null,
            null,
            null
          )),
          java(
            """
              package org.example;
              public @interface Foo {
                  String value();
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo
              public class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo("some.dotted.value")
              public class A {
              }
              """
          )
        );
    }

    @Test
    void classAttributeWithSameSimpleNameFromOtherPackageIsUpdated() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo", "type", "org.example.data.SomeData.class", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?> type();
              }
              """
          ),
          java(
            """
              package org.example.data;
              public interface SomeData {}
              """
          ),
          java(
            """
              package org.other;
              public interface SomeData {}
              """
          ),
          java(
            """
              import org.example.Foo;
              import org.other.SomeData;

              @Foo(type = SomeData.class)
              public class A {}
              """,
            """
              import org.example.Foo;
              import org.example.data.SomeData;

              @Foo(type = SomeData.class)
              public class A {}
              """
          )
        );
    }

    @Test
    void implicitValueWithSameSimpleNameFromOtherPackageIsUpdated() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo", null, "org.example.data.SomeData.class", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?> value();
              }
              """
          ),
          java(
            """
              package org.example.data;
              public interface SomeData {}
              """
          ),
          java(
            """
              package org.other;
              public interface SomeData {}
              """
          ),
          java(
            """
              import org.example.Foo;
              import org.other.SomeData;

              @Foo(SomeData.class)
              public class A {}
              """,
            """
              import org.example.Foo;
              import org.example.data.SomeData;

              @Foo(SomeData.class)
              public class A {}
              """
          )
        );
    }

    @Test
    void classAttributeWithCommentInsideIsAlreadySet() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo", "type", "org.example.data.SomeData.class", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?> type();
              }
              """
          ),
          java(
            """
              package org.example.data;
              public interface SomeData {}
              """
          ),
          java(
            """
              import org.example.Foo;
              import org.example.data.SomeData;

              @Foo(type = SomeData/* keep */.class)
              public class A {}
              """
          )
        );
    }

    @Test
    void implicitValueWithWhitespaceInsideIsAlreadySet() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo", null, "org.example.data.SomeData.class", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?> value();
              }
              """
          ),
          java(
            """
              package org.example.data;
              public interface SomeData {}
              """
          ),
          java(
            """
              import org.example.Foo;
              import org.example.data.SomeData;

              @Foo(SomeData .class)
              public class A {}
              """
          )
        );
    }

    @Test
    void implicitPrimitiveClassValueIsAlreadySet() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo", null, "int.class", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?> value();
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(int.class)
              public class A {}
              """
          )
        );
    }

    @Test
    void implicitArrayClassValueIsAlreadySet() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo", null, "String[].class", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?> value();
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(String[].class)
              public class A {}
              """
          )
        );
    }

    @Test
    void primitiveClassAttributeIsAlreadySet() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute(
            "org.example.Foo", "type", "int.class", null, null, null)),
          java(
            """
              package org.example;
              public @interface Foo {
                  Class<?> type();
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(type = int.class)
              public class A {}
              """
          )
        );
    }

    @Test
    void keepSpacesAndSymbolsInArrayElements() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("org.example.Foo", "strings", "home=${user.home}, a + b", null, null, true)),
          java(
            """
              package org.example;
              public @interface Foo {
                  String name() default "";
                  String[] strings() default {};
                  int[] numbers() default {};
                  Class<?>[] classes() default {};
              }
              """
          ),
          java(
            """
              import org.example.Foo;

              @Foo(strings = {"x"})
              class A {
              }
              """,
            """
              import org.example.Foo;

              @Foo(strings = {"x", "home=${user.home}", "a + b"})
              class A {
              }
              """
          )
        );
    }

    @Test
    void keepApartFromNextWord() {
        rewriteRun(
          spec -> spec.recipe(new AddOrUpdateAnnotationAttribute("java.lang.Deprecated", "since", null, null, null, null)),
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
}
