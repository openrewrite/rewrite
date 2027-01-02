/*
 * Copyright 2020 the original author or authors.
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
import org.openrewrite.Issue;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;
import org.openrewrite.test.TypeValidation;

import static org.openrewrite.java.Assertions.java;

class RemoveAnnotationTest implements RewriteTest {

    @DocumentExample
    @Test
    void removeAnnotation() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@java.lang.Deprecated")),
          java(
            """
              import java.util.List;

              @Deprecated
              public class Test {
                  @Deprecated
                  void test() {
                      @Deprecated int n;
                  }
              }
              """,
            """
              import java.util.List;

              public class Test {
                  void test() {
                      int n;
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/861")
    @Test
    void removeLastAnnotationFromClassDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@java.lang.Deprecated")),
          java(
            """
              @Deprecated
              interface Test {}
              """,
            """
              interface Test {}
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/105")
    @Test
    void removeFullyQualifiedJavaLangAnnotation() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@java.lang.Deprecated")),
          java(
            """
              import java.util.List;

              @java.lang.Deprecated
              public class Test {
                  @java.lang.Deprecated
                  void test() {
                      @java.lang.Deprecated int n;
                  }
              }
              """,
            """
              import java.util.List;

              public class Test {
                  void test() {
                      int n;
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/105")
    @Test
    void removeFullyQualifiedCustomAnnotation() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@org.b.ThirdAnnotation")),
          java(
            """
              package org.b;

              import java.lang.annotation.Target;
              import static java.lang.annotation.ElementType.*;

              @Target({TYPE, FIELD, METHOD, PARAMETER, CONSTRUCTOR, LOCAL_VARIABLE})
              public @interface ThirdAnnotation {
              }
              """
          ),
          java(
            """
              import java.util.List;

              @org.b.ThirdAnnotation
              public class Test {
                  @org.b.ThirdAnnotation
                  void test() {
                      @org.b.ThirdAnnotation int n;
                  }
              }
              """,
            """
              import java.util.List;

              public class Test {
                  void test() {
                      int n;
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/697")
    @Test
    void preserveWhitespaceOnModifiers() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@java.lang.Deprecated")),
          java(
            """
              import java.util.List;

              @Deprecated
              public class Test {
                  @Deprecated
                  private final Integer value = 0;
              }
              """,
            """
              import java.util.List;

              public class Test {
                  private final Integer value = 0;
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/728")
    @Test
    void multipleAnnotationsOnClass() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@java.lang.Deprecated")),
          java(
            """
              package org.b;

              import java.lang.annotation.Target;
              import static java.lang.annotation.ElementType.*;

              @Target({TYPE, FIELD, METHOD, PARAMETER, CONSTRUCTOR, LOCAL_VARIABLE})
              public @interface ThirdAnnotation {
              }
              """
          ),
          java(
            """
              import org.b.ThirdAnnotation;

              @Deprecated @SuppressWarnings("") @ThirdAnnotation
              public class PosOneWithModifier {
              }

              @SuppressWarnings("") @Deprecated @ThirdAnnotation
              public class PosTwoWithModifier {
              }

              @SuppressWarnings("") @ThirdAnnotation @Deprecated
              public class PosThreeWithModifier {
              }

              @Deprecated @SuppressWarnings("") @ThirdAnnotation
              class PosOneNoModifier {
              }

              @SuppressWarnings("") @Deprecated @ThirdAnnotation
              class PosTwoNoModifier {
              }

              @SuppressWarnings("") @ThirdAnnotation @Deprecated
              class PosThreeNoModifier {
              }
              """,
            """
              import org.b.ThirdAnnotation;

              @SuppressWarnings("") @ThirdAnnotation
              public class PosOneWithModifier {
              }

              @SuppressWarnings("") @ThirdAnnotation
              public class PosTwoWithModifier {
              }

              @SuppressWarnings("") @ThirdAnnotation
              public class PosThreeWithModifier {
              }

              @SuppressWarnings("") @ThirdAnnotation
              class PosOneNoModifier {
              }

              @SuppressWarnings("") @ThirdAnnotation
              class PosTwoNoModifier {
              }

              @SuppressWarnings("") @ThirdAnnotation
              class PosThreeNoModifier {
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/728")
    @Test
    void multipleAnnotationsOnMethod() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@java.lang.Deprecated")),
          java(
            """
              package org.b;

              import java.lang.annotation.Target;
              import static java.lang.annotation.ElementType.*;

              @Target({TYPE, FIELD, METHOD, PARAMETER, CONSTRUCTOR, LOCAL_VARIABLE})
              public @interface ThirdAnnotation {
              }
              """
          ),
          java(
            """
              import org.b.ThirdAnnotation;

              public class RemoveAnnotation {

                  private Integer intValue;
                  private Double doubleValue;
                  private Long longValue;

                  // Pos 1 with modifier.
                  @Deprecated
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public RemoveAnnotation(Integer intValue) {
                      this.intValue = intValue;
                  }

                  // Pos 2 with modifier.
                  @SuppressWarnings("")
                  @Deprecated
                  @ThirdAnnotation
                  public RemoveAnnotation(Double doubleValue) {
                      this.doubleValue = doubleValue;
                  }

                  // Pos 3 with modifier.
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  @Deprecated
                  public RemoveAnnotation(Long longValue) {
                      this.longValue = longValue;
                  }

                  // Pos 1 no modifier.
                  @Deprecated
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  RemoveAnnotation(Integer intValue, Double doubleValue) {
                      this.intValue = intValue;
                      this.doubleValue = doubleValue;
                  }

                  // Pos 2 no modifier.
                  @SuppressWarnings("")
                  @Deprecated
                  @ThirdAnnotation
                  RemoveAnnotation(Double doubleValue, Long longValue) {
                      this.doubleValue = doubleValue;
                      this.longValue = longValue;
                  }

                  // Pos 3 no modifier.
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  @Deprecated
                  RemoveAnnotation(Integer intValue, Double doubleValue, Long longValue) {
                      this.intValue = intValue;
                      this.doubleValue = doubleValue;
                      this.longValue = longValue;
                  }

                  @Deprecated
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public void pos1WithModifier() {
                  }

                  @SuppressWarnings("")
                  @Deprecated
                  @ThirdAnnotation
                  public void pos2WithModifier() {
                  }

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  @Deprecated
                  public void pos3WithModifier() {
                  }

                  @Deprecated
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  void pos1NoModifier() {
                  }

                  @SuppressWarnings("")
                  @Deprecated
                  @ThirdAnnotation
                  void pos2NoModifier() {
                  }

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  @Deprecated
                  void pos3NoModifier() {
                  }
              }
              """,
            """
              import org.b.ThirdAnnotation;

              public class RemoveAnnotation {

                  private Integer intValue;
                  private Double doubleValue;
                  private Long longValue;

                  // Pos 1 with modifier.
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public RemoveAnnotation(Integer intValue) {
                      this.intValue = intValue;
                  }

                  // Pos 2 with modifier.
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public RemoveAnnotation(Double doubleValue) {
                      this.doubleValue = doubleValue;
                  }

                  // Pos 3 with modifier.
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public RemoveAnnotation(Long longValue) {
                      this.longValue = longValue;
                  }

                  // Pos 1 no modifier.
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  RemoveAnnotation(Integer intValue, Double doubleValue) {
                      this.intValue = intValue;
                      this.doubleValue = doubleValue;
                  }

                  // Pos 2 no modifier.
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  RemoveAnnotation(Double doubleValue, Long longValue) {
                      this.doubleValue = doubleValue;
                      this.longValue = longValue;
                  }

                  // Pos 3 no modifier.
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  RemoveAnnotation(Integer intValue, Double doubleValue, Long longValue) {
                      this.intValue = intValue;
                      this.doubleValue = doubleValue;
                      this.longValue = longValue;
                  }

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public void pos1WithModifier() {
                  }

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public void pos2WithModifier() {
                  }

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public void pos3WithModifier() {
                  }

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  void pos1NoModifier() {
                  }

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  void pos2NoModifier() {
                  }

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  void pos3NoModifier() {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/728")
    @Test
    void multipleAnnotationsOnVariable() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@java.lang.Deprecated")),
          java(
            """
              package org.b;

              import java.lang.annotation.Target;
              import static java.lang.annotation.ElementType.*;

              @Target({TYPE, FIELD, METHOD, PARAMETER, CONSTRUCTOR, LOCAL_VARIABLE})
              public @interface ThirdAnnotation {
              }
              """
          ),
          java(
            """
              import org.b.ThirdAnnotation;

              public class RemoveAnnotation {

                  @Deprecated
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public final Integer pos1WithModifiers;

                  @SuppressWarnings("")
                  @Deprecated
                  @ThirdAnnotation
                  public final Integer pos2WithModifiers;

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  @Deprecated
                  public final Integer pos3WithModifiers;

                  @Deprecated
                  @SuppressWarnings("")
                  @ThirdAnnotation
                  Integer pos1NoModifiers;

                  @SuppressWarnings("")
                  @Deprecated
                  @ThirdAnnotation
                  Integer pos2NoModifiers;

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  @Deprecated
                  Integer pos3NoModifiers;
              }
              """,
            """
              import org.b.ThirdAnnotation;

              public class RemoveAnnotation {

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public final Integer pos1WithModifiers;

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public final Integer pos2WithModifiers;

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  public final Integer pos3WithModifiers;

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  Integer pos1NoModifiers;

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  Integer pos2NoModifiers;

                  @SuppressWarnings("")
                  @ThirdAnnotation
                  Integer pos3NoModifiers;
              }
              """
          )
        );
    }

    @Test
    void unusedAnnotationParameterImports() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@javax.ejb.TransactionAttribute")),
          java(
            """
              package javax.ejb;

              import java.lang.annotation.ElementType;
              import java.lang.annotation.Retention;
              import java.lang.annotation.RetentionPolicy;
              import java.lang.annotation.Target;

              /**
               * The transaction attribute annotation.
               */
              @Retention(RetentionPolicy.RUNTIME)
              @Target({ElementType.METHOD,ElementType.TYPE})
              public @interface TransactionAttribute {
                  TransactionAttributeType value() default TransactionAttributeType.REQUIRED;
              }
              """
          ),
          java(
            """
              package javax.ejb;

              /**
               * The Transaction annotations
               */
              public enum TransactionAttributeType {
                  MANDATORY,
                  REQUIRED,
                  REQUIRES_NEW,
                  SUPPORTS,
                  NOT_SUPPORTED,
                  NEVER
              }
              """
          ),
          java(
            """
              import javax.ejb.TransactionAttributeType;
              import javax.ejb.TransactionAttribute;

              @TransactionAttribute(TransactionAttributeType.NEVER)
              public class ClassAnnotatedTransactionalService {
                  public void doWork() {}
              }
              """,
            """
              public class ClassAnnotatedTransactionalService {
                  public void doWork() {}
              }
              """
          ),
          java(
            """
              import javax.ejb.TransactionAttributeType;
              import javax.ejb.TransactionAttribute;

              public class MethodAnnotatedTransactionalService {
                  @TransactionAttribute(TransactionAttributeType.NEVER)
                  public void doWork() {}
              }
              """,
            """
              public class MethodAnnotatedTransactionalService {
                  public void doWork() {}
              }
              """
          )
        );
    }

    @Test
    void unusedPrimitiveOrArraysOrConstantsParameters() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@annotations.pkg.TestAnnotation"))
            .typeValidationOptions(TypeValidation.builder().build()),
          java(
            """
              package constants.pkg;

              public class TestConstants {
                  public static final String CONSTANT_1 = "Test";
                  public static final String CONSTANT_2 = "Test";
              }
              """
          ),
          java(
            """
              package annotations.pkg;

              import java.lang.annotation.ElementType;
              import java.lang.annotation.Retention;
              import java.lang.annotation.RetentionPolicy;
              import java.lang.annotation.Target;

              import constants.pkg.TestConstants;

              @Retention(RetentionPolicy.RUNTIME)
              @Target({ElementType.METHOD,ElementType.TYPE,ElementType.FIELD})
              public @interface TestAnnotation {
                  Class<?> clazz() default String.class;
                  int[] ints() default {1, 2, 3};
                  long longValue() default 1L;
                  String text() default "";
                  Class<?>[] classArray() default {};
              }
              """
          ),
          java(
            """
              package sample.pkg;

              public class TestArrayClass {
              }
              """
          ),
          java(
            """
              package another.pkg;

              import annotations.pkg.TestAnnotation;
              import constants.pkg.TestConstants;
              import sample.pkg.TestArrayClass;

              @TestAnnotation(clazz = String.class, ints = {1, 2, 3}, longValue = 1L, text = TestConstants.CONSTANT_1, classArray = {TestArrayClass.class})
              public class AnnotatedClass {

                  @TestAnnotation(clazz = String.class, ints = {1, 2, 3}, longValue = 1L, text = TestConstants.CONSTANT_2)
                  String testField;
              }
              """,
            """
              package another.pkg;

              public class AnnotatedClass {

                  String testField;
              }
              """
          )
        );
    }

    @Test
    void unusedStaticImportsFromAnnotationParameters() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@annotations.pkg.TestAnnotation"))
            .typeValidationOptions(TypeValidation.builder().build()),
          java(
            """
              package constants.pkg;

              public class TestConstants {
                  public static final String CONSTANT_1 = "Test";
                  public static final String CONSTANT_2 = "Test";
              }
              """
          ),
          java(
            """
              package annotations.pkg;

              import java.lang.annotation.ElementType;
              import java.lang.annotation.Retention;
              import java.lang.annotation.RetentionPolicy;
              import java.lang.annotation.Target;

              @Retention(RetentionPolicy.RUNTIME)
              @Target({ElementType.TYPE})
              public @interface TestAnnotation {
                  String text() default "";
              }
              """
          ),
          java(
            """
              package another.pkg;

              import annotations.pkg.TestAnnotation;

              import static constants.pkg.TestConstants.CONSTANT_1;
              import static constants.pkg.TestConstants.CONSTANT_2;

              @TestAnnotation(text = CONSTANT_1)
              public class AnnotatedClass {

                  String constant = CONSTANT_2;
              }
              """,
            """
              package another.pkg;

              import static constants.pkg.TestConstants.CONSTANT_2;

              public class AnnotatedClass {

                  String constant = CONSTANT_2;
              }
              """
          )
        );
    }

    @Test
    void removeAllMatchingAnnotations() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@org.jetbrains.annotations.*ull*")),
          java(
            """
              import org.jetbrains.annotations.NotNull;
              import org.jetbrains.annotations.Nullable;

              class Foo {
                  @NotNull
                  @Nullable
                  public void bar() {
                  }
              }
              """,
            """
              class Foo {
                  public void bar() {
                  }
              }
              """
          )
        );
    }

    @Test
    void removeAllLeadingAnnotationsWithModifiersOnSeparateLines() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@org.example.Remove*")),
          removableAnnotation("RemoveA"),
          removableAnnotation("RemoveB"),
          java(
            """
              import org.example.RemoveA;
              import org.example.RemoveB;

              @RemoveA
              @RemoveB
              public class Test {
                  @RemoveA
                  @RemoveB
                  private final int field = 0;

                  @RemoveA
                  @RemoveB
                  public Test() {
                  }

                  @RemoveA
                  @RemoveB
                  public void method() {
                      @RemoveA
                      @RemoveB
                      final int local = 0;
                  }
              }
              """,
            """
              public class Test {
                  private final int field = 0;

                  public Test() {
                  }

                  public void method() {
                      final int local = 0;
                  }
              }
              """
          )
        );
    }

    @Test
    void removeAllLeadingAnnotationsWithModifiersOnSameLine() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@org.example.Remove*")),
          removableAnnotation("RemoveA"),
          removableAnnotation("RemoveB"),
          java(
            """
              import org.example.RemoveA;
              import org.example.RemoveB;

              @RemoveA @RemoveB public class Test {
                  @RemoveA @RemoveB private final int field = 0;

                  @RemoveA @RemoveB public Test() {
                  }

                  @RemoveA @RemoveB public void method() {
                      @RemoveA @RemoveB final int local = 0;
                  }
              }
              """,
            """
              public class Test {
                  private final int field = 0;

                  public Test() {
                  }

                  public void method() {
                      final int local = 0;
                  }
              }
              """
          )
        );
    }

    @Test
    void removeAllLeadingAnnotationsWithoutModifiersOnSeparateLines() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@org.example.Remove*")),
          removableAnnotation("RemoveA"),
          removableAnnotation("RemoveB"),
          java(
            """
              import org.example.RemoveA;
              import org.example.RemoveB;

              @RemoveA
              @RemoveB
              class Test<T> {
                  @RemoveA
                  @RemoveB
                  int field;

                  @RemoveA
                  @RemoveB
                  Test() {
                  }

                  @RemoveA
                  @RemoveB
                  void method() {
                      @RemoveA
                      @RemoveB
                      int local = 0;
                  }

                  @RemoveA
                  @RemoveB
                  <U> void generic() {
                  }
              }
              """,
            """
              class Test<T> {
                  int field;

                  Test() {
                  }

                  void method() {
                      int local = 0;
                  }

                  <U> void generic() {
                  }
              }
              """
          )
        );
    }

    @Test
    void removeAllLeadingAnnotationsWithoutModifiersOnSameLine() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@org.example.Remove*")),
          removableAnnotation("RemoveA"),
          removableAnnotation("RemoveB"),
          java(
            """
              import org.example.RemoveA;
              import org.example.RemoveB;

              @RemoveA @RemoveB class Test {
                  @RemoveA @RemoveB int field;

                  @RemoveA @RemoveB Test() {
                  }

                  @RemoveA @RemoveB void method() {
                      @RemoveA @RemoveB int local = 0;
                  }

                  @RemoveA @RemoveB <U> void generic() {
                  }
              }
              """,
            """
              class Test {
                  int field;

                  Test() {
                  }

                  void method() {
                      int local = 0;
                  }

                  <U> void generic() {
                  }
              }
              """
          )
        );
    }

    @Test
    void removeFirstAndLastLeadingAnnotationOnSeparateLines() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@org.example.Remove*")),
          removableAnnotation("RemoveA"),
          removableAnnotation("RemoveB"),
          java(
            """
              import org.example.RemoveA;
              import org.example.RemoveB;

              @RemoveA
              @Deprecated
              @RemoveB
              public class Test {
                  @RemoveA
                  @Deprecated
                  @RemoveB
                  private int field;

                  @RemoveA
                  @Deprecated
                  @RemoveB
                  void method() {
                      @RemoveA
                      @SuppressWarnings("unused")
                      @RemoveB
                      int local = 0;
                  }
              }
              """,
            """
              @Deprecated
              public class Test {
                  @Deprecated
                  private int field;

                  @Deprecated
                  void method() {
                      @SuppressWarnings("unused")
                      int local = 0;
                  }
              }
              """
          )
        );
    }

    @Test
    void removeFirstAndLastLeadingAnnotationOnSameLine() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@org.example.Remove*")),
          removableAnnotation("RemoveA"),
          removableAnnotation("RemoveB"),
          java(
            """
              package org.test;

              import org.example.RemoveA;
              import org.example.RemoveB;

              @RemoveA @Deprecated @RemoveB class Test {
                  @RemoveA @Deprecated @RemoveB private int field;

                  @RemoveA @Deprecated @RemoveB public void method() {
                      @RemoveA @SuppressWarnings("unused") @RemoveB int local = 0;
                  }
              }
              """,
            """
              package org.test;

              @Deprecated class Test {
                  @Deprecated private int field;

                  @Deprecated public void method() {
                      @SuppressWarnings("unused") int local = 0;
                  }
              }
              """
          )
        );
    }

    @Test
    void removeOnlyAnnotationFromGenericClass() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@java.lang.Deprecated")),
          java(
            """
              @Deprecated
              class OnSeparateLines<T> {
              }

              @Deprecated class OnSameLine<T> {
              }
              """,
            """
              class OnSeparateLines<T> {
              }

              class OnSameLine<T> {
              }
              """
          )
        );
    }

    @Test
    void keepWordsApartWhereTheAnnotationStoodBetweenThem() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@java.lang.Deprecated")),
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target({ElementType.TYPE_USE, ElementType.TYPE_PARAMETER, ElementType.TYPE})
              @interface A {
              }
              """
          ),
          java(
            """
              @A @Deprecated()final class Test {
                  @A @Deprecated()private int field;
                  private@Deprecated()int second;

                  @A @Deprecated()Test() {
                  }

                  private @Deprecated()Test(int a) {
                  }

                  @A @Deprecated()String method(@A @Deprecated()int a, @Deprecated()final int b) {
                      @A @Deprecated()int local = a;
                      return "" + local + b;
                  }

                  public @Deprecated()static void modifier() {
                  }

                  @A @Deprecated()interface Inner {
                  }

                  enum E {
                      @Deprecated()P
                  }
              }
              """,
            """
              @A final class Test {
                  @A private int field;
                  private int second;

                  @A Test() {
                  }

                  private Test(int a) {
                  }

                  @A String method(@A int a, final int b) {
                      @A int local = a;
                      return "" + local + b;
                  }

                  public static void modifier() {
                  }

                  @A interface Inner {
                  }

                  enum E {
                      P
                  }
              }
              """
          )
        );
    }

    private static SourceSpecs removableAnnotation(String name) {
        return java(
          """
            package org.example;
            public @interface %s {
            }
            """.formatted(name)
        );
    }
}
