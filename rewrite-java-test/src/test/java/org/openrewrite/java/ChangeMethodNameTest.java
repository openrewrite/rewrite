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

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.Tree;
import org.openrewrite.Validated;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpec;

import java.util.List;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.test.RewriteTest.toRecipe;

class ChangeMethodNameTest implements RewriteTest {
    @Language("java")
    String b = """
      package com.abc;
      class B {
         public void singleArg(String s) {}
         public void arrArg(String[] s) {}
         public void varargArg(String... s) {}
         public static void static1(String s) {}
         public static void static2(String s) {}
      }
      """;

    @DocumentExample
    @Test
    void changeMethodNameForMethodWithSingleArg() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.B singleArg(String)", "bar", null, null)),
          java(b, SourceSpec::skip),
          java(
            """
              package com.abc;
              class A {
                 public void test() {
                     new B().singleArg("boo");
                 }
              }
              """,
            """
              package com.abc;
              class A {
                 public void test() {
                     new B().bar("boo");
                 }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/605")
    @SuppressWarnings({"ConstantConditions", "RedundantOperationOnEmptyContainer"})
    @Test
    void changeMethodNameForOverriddenMethod() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.B singleArg(String)", "bar", true, null)),
          java(b, SourceSpec::skip),
          java(
            """
              package com.abc;
              class C extends B {
                  @Override
                  public void singleArg(String s) {}
              }
              """,
            SourceSpec::skip
          ),
          java(
            """
              package com.abc;
              class A {
                  public void test() {
                      new C().singleArg("boo");
                      new java.util.ArrayList<String>().forEach(new C()::singleArg);
                  }
              }
              """,
            """
              package com.abc;
              class A {
                  public void test() {
                      new C().bar("boo");
                      new java.util.ArrayList<String>().forEach(new C()::bar);
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                var testMethodDecl = (J.MethodDeclaration) cu.getClasses().getFirst().getBody().getStatements().getFirst();
                List<Statement> statements = testMethodDecl.getBody().getStatements();
                var barInvocation = (J.MethodInvocation) statements.getFirst();
                assertThat(barInvocation.getName().getSimpleName()).isEqualTo("bar");
                assertThat(barInvocation.getMethodType().getName()).isEqualTo("bar");
                var barReference = (J.MemberReference) ((J.MethodInvocation) statements.get(1)).getArguments().getFirst();
                JavaType.Method barRefType = barReference.getMethodType();
                assertThat(barRefType.getName()).isEqualTo("bar");
            })
          )
        );
    }

    @Test
    void changeMethodNameForOverriddenMethodAnonymousClass() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.B singleArg(String)", "bar", true, null)),
          java(b, SourceSpec::skip),
          java(
            """
              package com.abc;
              class A {
                   public void test() {
                       new B() {
                           @Override
                           public void singleArg(String s) {}
                       };
                   }
              }
              """,
            """
              package com.abc;
              class A {
                   public void test() {
                       new B() {
                           @Override
                           public void bar(String s) {}
                       };
                   }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1215")
    @SuppressWarnings("MethodMayBeStatic")
    @Test
    void changeMethodNameForOverriddenMethodMatchOverridesFalse() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.Parent method(String)", "changed", false, null)),
          java(
            """
              package com.abc;
              class Parent {
                  public void method(String s) {
                  }
              }
              class Test extends Parent {
                  @Override
                  public void method(String s) {
                  }
              }
              """,
            """
              package com.abc;
              class Parent {
                  public void changed(String s) {
                  }
              }
              class Test extends Parent {
                  @Override
                  public void method(String s) {
                  }
              }
              """
          )
        );
    }

    @SuppressWarnings("RedundantOperationOnEmptyContainer")
    @Test
    void changeMethodNameForMethodWithSingleArgDeclarative() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.B singleArg(String)", "bar", null, null)),
          java(b, SourceSpec::skip),
          java(
            """
              package com.abc;
              class A {
                  public void test() {
                      new B().singleArg("boo");
                      new java.util.ArrayList<String>().forEach(new B()::singleArg);
                  }
              }
              """,
            """
              package com.abc;
              class A {
                  public void test() {
                      new B().bar("boo");
                      new java.util.ArrayList<String>().forEach(new B()::bar);
                  }
              }
              """
          )
        );
    }

    @Test
    void changeMethodNameForMethodWithArrayArg() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.B arrArg(String[])", "bar", null, null)),
          java(b, SourceSpec::skip),
          java(
            """
              package com.abc;
              class A {
                 public void test() {
                     new B().arrArg(new String[] {"boo"});
                 }
              }
              """,
            """
              package com.abc;
              class A {
                 public void test() {
                     new B().bar(new String[] {"boo"});
                 }
              }
              """
          )
        );
    }

    @Test
    void changeMethodNameForMethodWithVarargArg() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.B varargArg(String...)", "bar", null, null)),
          java(b, SourceSpec::skip),
          java(
            """
              package com.abc;
              class A {
                 public void test() {
                     new B().varargArg("boo", "again");
                 }
              }
              """,
            """
              package com.abc;
              class A {
                 public void test() {
                     new B().bar("boo", "again");
                 }
              }
              """
          )
        );
    }

    @Test
    void changeMethodNameWhenMatchingAgainstMethodWithNameThatIsAnAspectjToken() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.B error()", "foo", null, null)),
          java(
            """
              package com.abc;
              class B {
                 public void error() {}
                 public void foo() {}
              }
              """,
            SourceSpec::skip
          ),
          java(
            """
              package com.abc;
              class A {
                 public void test() {
                     new B().error();
                 }
              }
              """,
            """
              package com.abc;
              class A {
                 public void test() {
                     new B().foo();
                 }
              }
              """
          )
        );
    }

    @Test
    void changeMethodDeclarationForMethodWithSingleArg() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.A foo(String)", "bar", null, null)),
          java(b, SourceSpec::skip),
          java(
            """
              package com.abc;
              class A {
                 public void foo(String s) {
                 }
              }
              """,
            """
              package com.abc;
              class A {
                 public void bar(String s) {
                 }
              }
              """
          )
        );
    }

    @Test
    void doNotChangeMethodNameOnDeclaringClass() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.A foo(String)", "bar", null, true)),
          java(
            """
              package com.abc;
              class A {
                 public void foo(String s) {
                 }
              }
              """
          )
        );
    }

    @Test
    void changeStaticMethodTest() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.B static1(String)", "static2", null, null)),
          java(b, SourceSpec::skip),
          java(
            """
              package com.abc;
              class A {
                 public void test() {
                     B.static1("boo");
                 }
              }
              """,
            """
              package com.abc;
              class A {
                 public void test() {
                     B.static2("boo");
                 }
              }
              """
          )
        );
    }

    @Test
    void changeStaticImportTest() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.B static1(String)", "static2", null, null)),
          java(b, SourceSpec::skip),
          java(
            """
              package com.abc;
              import static com.abc.B.static1;
              class A {
                 public void test() {
                     static1("boo");
                 }
              }
              """,
            """
              package com.abc;
              import static com.abc.B.static2;
              class A {
                 public void test() {
                     static2("boo");
                 }
              }
              """
          )
        );
    }

    @Test
    void keepStaticImportForAnotherOverload() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("q.B of(int)", "ofInt", null, null)),
          java(
            """
              package q;
              public class B {
                  public static void of(int i) {}
                  public static void of(String s) {}
              }
              """,
            """
              package q;
              public class B {
                  public static void ofInt(int i) {}
                  public static void of(String s) {}
              }
              """
          ),
          java(
            """
              package p;

              import static q.B.of;

              class A {
                  void test() {
                      of(1);
                      of("");
                  }
              }
              """,
            """
              package p;

              import static q.B.of;
              import static q.B.ofInt;

              class A {
                  void test() {
                      ofInt(1);
                      of("");
                  }
              }
              """
          )
        );
    }

    @Test
    void keepStaticImportForAField() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("q.B of(int)", "ofInt", null, null)),
          java(
            """
              package q;
              public class B {
                  public static void of(int i) {}
                  public static int of;
              }
              """,
            """
              package q;
              public class B {
                  public static void ofInt(int i) {}
                  public static int of;
              }
              """
          ),
          java(
            """
              package p;

              import static q.B.of;

              class A {
                  void test() {
                      of(1);
                      of++;
                  }
              }
              """,
            """
              package p;

              import static q.B.of;
              import static q.B.ofInt;

              class A {
                  void test() {
                      ofInt(1);
                      of++;
                  }
              }
              """
          )
        );
    }

    @Test
    void keepStaticImportForANestedType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("q.B of(int)", "ofInt", null, null))
            // the check doesn't count `new of()` as a use of the static import
            .recipeQualityValidation(RecipeQualityValidation.builder().removeUnusedImports(false).build()),
          java(
            """
              package q;
              public class B {
                  public static void of(int i) {}
                  public static class of {}
              }
              """,
            """
              package q;
              public class B {
                  public static void ofInt(int i) {}
                  public static class of {}
              }
              """
          ),
          java(
            """
              package p;

              import static q.B.of;

              class A {
                  void test() {
                      of(1);
                      new of();
                  }
              }
              """,
            """
              package p;

              import static q.B.of;
              import static q.B.ofInt;

              class A {
                  void test() {
                      ofInt(1);
                      new of();
                  }
              }
              """
          )
        );
    }

    @Test
    void changeStaticImportThroughASubclass() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("q.B of(int)", "ofInt", true, null)),
          java(
            """
              package q;
              public class B {
                  public static void of(int i) {}
                  public static void of(String s) {}
              }
              """,
            """
              package q;
              public class B {
                  public static void ofInt(int i) {}
                  public static void of(String s) {}
              }
              """
          ),
          java(
            """
              package q;
              public class C extends B {
              }
              """
          ),
          java(
            """
              package p;

              import static q.C.of;

              class A {
                  void test() {
                      of(1);
                  }
              }
              """,
            """
              package p;

              import static q.C.ofInt;

              class A {
                  void test() {
                      ofInt(1);
                  }
              }
              """
          )
        );
    }

    @Test
    void fullyQualifiedStaticMemberReference() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.B static1(String)", "static2", null, null)),
          java(b, SourceSpec::skip),
          java(
            """
              package com.abc;
              class A {
                 public void test() {
                     com.abc.B.static1("boo");
                 }
              }
              """,
            """
              package com.abc;
              class A {
                 public void test() {
                     com.abc.B.static2("boo");
                 }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"123", "  ", "\t", "this", "class", "null", "true"})
    void ignoreInvalidMethodNamesWhenCalledDownstream(String newMethodName) {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J visit(Tree tree, ExecutionContext ctx) {
                  return (J) new ChangeMethodName("com.abc.B static1(String)", newMethodName, null, null).getVisitor().visitNonNull(tree, ctx);
              }
          })),
          java(b, SourceSpec::skip),
          java(
            """
              package com.abc;

              import java.util.ArrayList;

              class A {
                 public void test() {
                     com.abc.B.static1("boo");
                     new java.util.ArrayList<String>().forEach(B::static1);
                 }
              }
              """
          )
        );
    }

    @Test
    void validation() {
        Validated<Object> validObject = new ChangeMethodName("a.Clazz method(..)", "method2", null, null).validate();
        assertThat(validObject.isValid()).isTrue();
    }

    @Test
    void validateReservedKeyword() {
        Validated<Object> reservedKeyword = new ChangeMethodName("a.Clazz method(..)", "this", null, null).validate();
        assertThat(reservedKeyword.isValid()).isFalse();
        assertThat(reservedKeyword.failures()).singleElement()
          .matches(f -> "newMethodName".equals(f.getProperty()))
          .matches(f -> "this".equals(f.getInvalidValue()))
          .matches(f -> "should not be a reserved keyword or literal.".equals(f.getMessage()));
    }

    @Test
    void validateReservedLiteral() {
        Validated<Object> reservedLiteral = new ChangeMethodName("a.Clazz method(..)", "null", null, null).validate();
        assertThat(reservedLiteral.isValid()).isFalse();
        assertThat(reservedLiteral.failures()).singleElement()
          .matches(f -> "newMethodName".equals(f.getProperty()))
          .matches(f -> "null".equals(f.getInvalidValue()))
          .matches(f -> "should not be a reserved keyword or literal.".equals(f.getMessage()));
    }

    @Test
    void validateUnderscore() {
        Validated<Object> underscore = new ChangeMethodName("a.Clazz method(..)", "_", null, null).validate();
        assertThat(underscore.isValid()).isFalse();
        assertThat(underscore.failures()).singleElement()
          .matches(f -> "newMethodName".equals(f.getProperty()))
          .matches(f -> "_".equals(f.getInvalidValue()))
          .matches(f -> "should not be a reserved keyword or literal.".equals(f.getMessage()));
    }

    @Test
    void validatePattern() {
        Validated<Object> invalidPattern = new ChangeMethodName("a.Clazz method(..)", "123", null, null).validate();
        assertThat(invalidPattern.isValid()).isFalse();
        assertThat(invalidPattern.failures()).singleElement()
          .matches(f -> "newMethodName".equals(f.getProperty()))
          .matches(f -> "123".equals(f.getInvalidValue()))
          .matches(f -> "should be a valid method name.".equals(f.getMessage()));
    }

    @Test
    void validateMethodPatternSuppliedAsNewMethodName() {
        Validated<Object> methodPattern = new ChangeMethodName("a.Clazz method(..)", "Console.WriteX(System.String)", null, null).validate();
        assertThat(methodPattern.isValid()).isFalse();
        assertThat(methodPattern.failures()).singleElement()
          .matches(f -> "newMethodName".equals(f.getProperty()))
          .matches(f -> "Console.WriteX(System.String)".equals(f.getInvalidValue()))
          .matches(f -> "should be just the new name of the method, not a method pattern.".equals(f.getMessage()));
    }

    @Test
    void doNotRenameOverrideWhenClassAlreadyDeclaresTargetMethod() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.Repository getById(..)", "getReferenceById", true, null)),
          java(
            """
              package com.abc;
              interface Repository<T, ID> {
                  T getById(ID id);
                  T getReferenceById(ID id);
              }
              """,
            SourceSpec::skip
          ),
          java(
            """
              package com.abc;
              class Decorator<T, ID> implements Repository<T, ID> {
                  @Override
                  public T getById(ID id) {
                      return null;
                  }

                  @Override
                  public T getReferenceById(ID id) {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void renameOverrideWhenClassDeclaresTargetNameWithOtherParameters() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("com.abc.Repository getById(..)", "getReferenceById", true, null)),
          java(
            """
              package com.abc;
              interface Repository<T, ID> {
                  T getById(ID id);
              }
              """,
            SourceSpec::skip
          ),
          java(
            """
              package com.abc;
              class Decorator<T> implements Repository<T, Long> {
                  @Override
                  public T getById(Long id) {
                      return null;
                  }

                  public T getReferenceById(String key) {
                      return null;
                  }
              }
              """,
            """
              package com.abc;
              class Decorator<T> implements Repository<T, Long> {
                  @Override
                  public T getReferenceById(Long id) {
                      return null;
                  }

                  public T getReferenceById(String key) {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Language("java")
    String multi = """
      package a;

      import java.util.function.Function;

      public interface Multi<T> {
          @Deprecated
          default Transform<T> transform() { return null; }
          Select<T> select();

          @Deprecated
          default <R> Multi<R> apply(Function<? super T, ? extends R> mapper) { return null; }
          <R> Multi<R> map(Function<? super T, ? extends R> mapper);

          class Transform<T> {
              public Multi<T> byTakingFirstItems(long count) { return null; }
          }

          class Select<T> {
              public Multi<T> first() { return null; }
              public Multi<T> first(long count) { return null; }
              public Multi<T> first(String until) { return null; }
          }
      }
      """;

    @Test
    void chainedRenamedCallsHaveTheTypesOfTheMethodsTheyCall() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeMethodName("a.Multi transform()", "select", null, null),
            new ChangeMethodName("a.Multi.Transform byTakingFirstItems(..)", "first", null, true)),
          java(multi),
          java(
            """
              import a.Multi;

              class Test {
                  Object test(Multi<String> multi) {
                      return multi.transform().byTakingFirstItems(2);
                  }
              }
              """,
            """
              import a.Multi;

              class Test {
                  Object test(Multi<String> multi) {
                      return multi.select().first(2);
                  }
              }
              """
          )
        );
    }

    @Test
    void renamedCallKeepsTheTypesInferredForIt() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.Multi apply(..)", "map", null, null)),
          java(multi),
          java(
            """
              import a.Multi;

              class Test {
                  Multi<Integer> test(Multi<String> multi) {
                      return multi.apply(String::length);
                  }
              }
              """,
            """
              import a.Multi;

              class Test {
                  Multi<Integer> test(Multi<String> multi) {
                      return multi.map(String::length);
                  }
              }
              """
          )
        );
    }

    @Test
    void renamedCallOnASubtypeHasTheTypeArgumentsOfItsSupertype() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.Holder boxed()", "get", null, null)),
          java(
            """
              package a;

              import java.util.List;

              public interface Holder<T> {
                  default List<T> boxed() { return null; }
                  default T get() { return null; }
              }
              """
          ),
          java(
            """
              package a;

              public class Names implements Holder<String> {
              }
              """
          ),
          java(
            """
              package a;

              public class Lazy<V> implements Holder<V> {
              }
              """
          ),
          java(
            """
              import a.Lazy;
              import a.Names;

              class Test {
                  Object test(Names names, Lazy<Integer> lazy) {
                      return names.boxed() == lazy.boxed();
                  }
              }
              """,
            """
              import a.Lazy;
              import a.Names;

              class Test {
                  Object test(Names names, Lazy<Integer> lazy) {
                      return names.get() == lazy.get();
                  }
              }
              """
          )
        );
    }

    @Test
    void renamedCallKeepsItsTypeWhereItsDeclarationIsRenamedToo() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeMethodName("a.A addItem(String)", "add", null, null),
            new ChangeMethodName("a.A describe()", "toString", null, null)),
          java(
            """
              package a;

              public class A {
                  public void addItem(String item) {}
                  public void add(int count) {}

                  public String describe() { return ""; }
              }
              """,
            """
              package a;

              public class A {
                  public void add(String item) {}
                  public void add(int count) {}

                  public String toString() { return ""; }
              }
              """
          ),
          java(
            """
              class Test {
                  Object test(a.A a) {
                      a.addItem("x");

                      return a.describe();
                  }
              }
              """,
            """
              class Test {
                  Object test(a.A a) {
                      a.add("x");

                      return a.toString();
                  }
              }
              """
          )
        );
    }

    @Test
    void renamedCallOnASubtypeCallsItsOverride() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.Base old()", "neu", null, null)),
          java(
            """
              package a;
              public class Base {
                  public Object old() { return null; }
                  public Object neu() { return null; }
              }
              """
          ),
          java(
            """
              package a;
              public class Sub extends Base {
                  @Override
                  public String neu() { return null; }
                  Object withoutReceiver() {
                      // no anonymous class, so the call is on a `Sub`
                      return new java.util.EventObject(old());
                  }
              }
              """,
            """
              package a;
              public class Sub extends Base {
                  @Override
                  public String neu() { return null; }
                  Object withoutReceiver() {
                      // no anonymous class, so the call is on a `Sub`
                      return new java.util.EventObject(neu());
                  }
              }
              """
          ),
          java(
            """
              import a.Sub;

              class Test {
                  Object test(Sub sub) {
                      return sub.old();
                  }
              }
              """,
            """
              import a.Sub;

              class Test {
                  Object test(Sub sub) {
                      return sub.neu();
                  }
              }
              """
          )
        );
    }

    @Test
    void renamedCallCallsTheOverloadOfTheNewNameThatItsArgumentsFit() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.A old(String)", "neu", null, null)),
          java(
            """
              package a;
              public class A {
                  public Object old(String s) { return null; }
                  public String neu(String s) { return null; }
                  public int neu(Integer i) { return 0; }
              }
              """
          ),
          java(
            """
              import a.A;

              class Test {
                  Object test(A a) {
                      return a.old("");
                  }
              }
              """,
            """
              import a.A;

              class Test {
                  Object test(A a) {
                      return a.neu("");
                  }
              }
              """
          )
        );
    }

    @Test
    void renamedCallDoesNotReachAnOverloadOfASubtype() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.A old(long, Object)", "neu", null, null)),
          java(
            """
              package a;
              public class A {
                  public boolean old(long l, Object o) { return true; }
                  public boolean neu(long l, Object o) { return true; }
              }
              """
          ),
          java(
            """
              import a.A;

              class Sub extends A {
                  boolean neu(int i, String s) { return false; }

                  class Inner {
                      boolean test(int i) {
                          return old(i, null);
                      }
                  }
              }
              """,
            """
              import a.A;

              class Sub extends A {
                  boolean neu(int i, String s) { return false; }

                  class Inner {
                      boolean test(int i) {
                          return neu((long) i, (java.lang.Object) null);
                      }
                  }
              }
              """
          ),
          java(
            """
              class Test {
                  void test(Sub sub, Object o, String s) {
                      sub.old(1, s);
                      sub.old(-1, "a" + s);
                      sub.old(1, o);
                      sub.old(1L, s);
                  }

                  <T extends Sub> void bound(T sub) {
                      sub.old(/*one*/ 1, "a");
                  }
              }
              """,
            """
              class Test {
                  void test(Sub sub, Object o, String s) {
                      sub.neu((long) 1, (Object) s);
                      sub.neu((long) -1, (Object) ("a" + s));
                      sub.neu(1, o);
                      sub.neu(1L, s);
                  }

                  <T extends Sub> void bound(T sub) {
                      sub.neu(/*one*/ (long) 1, (Object) "a");
                  }
              }
              """
          )
        );
    }

    @Test
    void renamedCallDoesNotReachAnotherOverloadOfTheSameType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.A old(..)", "neu", null, null)),
          java(
            """
              package a;
              public class A {
                  public void old(StringBuilder b) { }
                  public void neu(StringBuilder b) { }
                  public void neu(String s) { }
                  public void old(long l) { }
                  public void neu(long l) { }
                  public void neu(int i) { }
                  public void neu(double d) { }
              }
              """
          ),
          java(
            """
              import a.A;

              class Test {
                  void test(A a, StringBuilder b, int i, long l) {
                      a.old(null);
                      a.old(b);
                      a.old(i);
                      a.old(l);
                  }
              }
              """,
            """
              import a.A;

              class Test {
                  void test(A a, StringBuilder b, int i, long l) {
                      a.neu((StringBuilder) null);
                      a.neu(b);
                      a.neu((long) i);
                      a.neu(l);
                  }
              }
              """
          )
        );
    }

    @Test
    void renamedCallInAnAnonymousClassDoesNotReachItsOverload() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.A old(Number)", "neu", null, null)),
          java(
            """
              package a;
              public class A {
                  public void old(Number n) { }
                  public void neu(Number n) { }
              }
              """
          ),
          java(
            """
              import a.A;

              class Test {
                  A a = new A() {
                      void neu(Integer i) { }
                      void test(Integer boxed) {
                          old(1);
                          old(boxed);
                          old(1.0);
                      }
                  };
              }
              """,
            """
              import a.A;

              class Test {
                  A a = new A() {
                      void neu(Integer i) { }
                      void test(Integer boxed) {
                          neu((java.lang.Number) 1);
                          neu((java.lang.Number) boxed);
                          neu(1.0);
                      }
                  };
              }
              """
          )
        );
    }

    @Test
    void methodReferenceKeepsItsNameWhereASubtypeOverloadsTheNewOne() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.A old(long)", "neu", null, null)),
          java(
            """
              package a;
              public class A {
                  public void old(long l) { }
                  public void neu(long l) { }
              }
              """
          ),
          java(
            """
              import a.A;
              import java.util.function.IntConsumer;

              class Sub extends A {
                  void neu(int i) { }
                  void test(Sub sub, A a) {
                      IntConsumer onSub = sub::old;
                      IntConsumer onA = a::old;
                  }
              }
              """,
            """
              import a.A;
              import java.util.function.IntConsumer;

              class Sub extends A {
                  void neu(int i) { }
                  void test(Sub sub, A a) {
                      IntConsumer onSub = sub::old;
                      IntConsumer onA = a::neu;
                  }
              }
              """
          )
        );
    }

    @Test
    void callKeepsItsNameWhereNoCastKeepsItFromAnOverloadOfASubtype() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.A old(java.util.Collection)", "neu", null, null)),
          java(
            """
              package a;
              import java.util.Collection;
              public class A {
                  public void old(Collection<String> c) { }
                  public void neu(Collection<String> c) { }
              }
              """
          ),
          java(
            """
              import a.A;
              import java.util.List;

              class Sub extends A {
                  void neu(List<String> l) { }
                  void test(List<String> l) {
                      old(l);
                  }
              }
              """
          )
        );
    }

    @Test
    void methodReferenceKeepsItsNameWhereAnOverloadedOneWouldNotCompile() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.A old(char)", "neu", null, null)),
          java(
            """
              package a;
              public class A {
                  public static boolean old(char c) { return true; }
                  public static boolean neu(char c) { return true; }
                  public static boolean neu(int i) { return true; }
              }
              """
          ),
          java(
            """
              import a.A;
              import java.util.Comparator;
              import java.util.function.Predicate;
              import java.util.stream.Stream;

              class Test {
                  interface OfChar { boolean test(char c); }
                  interface OfInt { boolean test(int i); }
                  void overloaded(OfChar f) { }
                  void overloaded(OfInt f) { }
                  void single(OfChar f) { }
                  void single(String s) { }

                  Stream<Boolean> test(Stream<Character> s) {
                      overloaded(A::old);
                      single(A::old);
                      Comparator<Character> c = Comparator.comparing(A::old);
                      c = Comparator.comparing(A::old).reversed();
                      Predicate<Character> p = A::old;
                      return s.sorted(c).filter(A::old).map(A::old).distinct();
                  }
              }
              """,
            """
              import a.A;
              import java.util.Comparator;
              import java.util.function.Predicate;
              import java.util.stream.Stream;

              class Test {
                  interface OfChar { boolean test(char c); }
                  interface OfInt { boolean test(int i); }
                  void overloaded(OfChar f) { }
                  void overloaded(OfInt f) { }
                  void single(OfChar f) { }
                  void single(String s) { }

                  Stream<Boolean> test(Stream<Character> s) {
                      overloaded(A::old);
                      single(A::neu);
                      Comparator<Character> c = Comparator.comparing(A::neu);
                      c = Comparator.comparing(A::old).reversed();
                      Predicate<Character> p = A::neu;
                      return s.sorted(c).filter(A::neu).map(A::neu).distinct();
                  }
              }
              """
          )
        );
    }

    @Test
    void renamedCallOnARawTypeKeepsItsType() {
        rewriteRun(
          // javac has these calls return a `List`, the erasure of `neu()`'s type, where they keep the type of `old()`
          spec -> spec.recipe(new ChangeMethodName("a.Box old()", "neu", null, null))
            .recipeQualityValidation(RecipeQualityValidation.builder().parserTypedTrees(false).build()),
          java(
            """
              package a;
              import java.util.List;
              public class Box<T> {
                  public T old() { return null; }
                  public List<String> neu() { return null; }
              }
              """
          ),
          java(
            """
              import a.Box;

              class Test {
                  Object test(Box box) {
                      return box.old();
                  }
              }
              """,
            """
              import a.Box;

              class Test {
                  Object test(Box box) {
                      return box.neu();
                  }
              }
              """,
            spec -> spec.afterRecipe(ChangeMethodNameTest::assertCallsReturnObject)
          ),
          java(
            """
              import a.Box;

              class Strings extends Box<String> {
                  Object test() {
                      return new Box() {
                          Object anonymous = old();
                      };
                  }
              }
              """,
            """
              import a.Box;

              class Strings extends Box<String> {
                  Object test() {
                      return new Box() {
                          Object anonymous = neu();
                      };
                  }
              }
              """,
            spec -> spec.afterRecipe(ChangeMethodNameTest::assertCallsReturnObject)
          )
        );
    }

    private static void assertCallsReturnObject(J.CompilationUnit cu) {
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                assertThat(requireNonNull(method.getMethodType()).getReturnType()).hasToString("java.lang.Object");
                return method;
            }
        }.visit(cu, 0);
    }

    @Test
    void renamedCallOfAStaticMethodOfAGenericTypeHasItsTypes() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.Box old()", "neu", null, null)),
          java(
            """
              package a;
              public interface Box<T> {
                  static Object old() { return null; }
                  static String neu() { return null; }
              }
              """
          ),
          java(
            """
              import a.Box;

              class Test {
                  Object test() {
                      return Box.old();
                  }
              }
              """,
            """
              import a.Box;

              class Test {
                  Object test() {
                      return Box.neu();
                  }
              }
              """
          ),
          java(
            """
              import static a.Box.old;

              class Imported {
                  Object test() {
                      return old();
                  }
              }
              """,
            """
              import static a.Box.neu;

              class Imported {
                  Object test() {
                      return neu();
                  }
              }
              """
          )
        );
    }

    @Test
    void renamedCallWithoutAReceiverInAGenericTypeHasTheNewMethodsTypes() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("a.Box old()", "neu", null, null)),
          java(
            """
              package a;
              public abstract class Box<T> {
                  abstract Object old();
                  abstract T neu();
                  Object test() {
                      return old();
                  }
              }
              """,
            """
              package a;
              public abstract class Box<T> {
                  abstract Object old();
                  abstract T neu();
                  Object test() {
                      return neu();
                  }
              }
              """
          )
        );
    }

    @Test
    void renamedCallThrowsTheExceptionsOfTheReceiversTypeArguments() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeMethodName("a.Action run()", "call", null, null),
            new ChangeMethodName("a.Action runAll()", "first", null, null)),
          java(
            """
              package a;

              import java.util.List;

              public interface Action<T, E extends Exception> {
                  default T run() throws E { return null; }
                  default T call() throws E { return null; }

                  default List<T> runAll() throws E { return null; }
                  default T first() throws E { return null; }
              }
              """
          ),
          java(
            """
              import a.Action;

              import java.io.IOException;

              class Test {
                  Object test(Action<String, IOException> action) throws IOException {
                      action.run();
                      return action.runAll();
                  }
              }
              """,
            """
              import a.Action;

              import java.io.IOException;

              class Test {
                  Object test(Action<String, IOException> action) throws IOException {
                      action.call();
                      return action.first();
                  }
              }
              """
          )
        );
    }

    @Test
    void qualifyCallsThatANestedClassWouldHide() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("Outer old*()", "fresh", null, null)),
          java(
            """
              class Outer {
                  String oldInstance() {
                      return "outer";
                  }

                  String call() {
                      return oldInstance();
                  }

                  class Hiding {
                      String fresh() {
                          return "hiding";
                      }

                      String call() {
                          return oldInstance();
                      }
                  }

                  class NotHiding {
                      String call() {
                          return oldInstance();
                      }
                  }
              }
              """,
            """
              class Outer {
                  String fresh() {
                      return "outer";
                  }

                  String call() {
                      return fresh();
                  }

                  class Hiding {
                      String fresh() {
                          return "hiding";
                      }

                      String call() {
                          return Outer.this.fresh();
                      }
                  }

                  class NotHiding {
                      String call() {
                          return fresh();
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void qualifyStaticCallsThatANestedClassWouldHide() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("Outer old()", "fresh", null, null)),
          java(
            """
              class Outer {
                  static String old() {
                      return "outer";
                  }

                  Object anonymous = new Object() {
                      String fresh() {
                          return old();
                      }
                  };
              }
              """,
            """
              class Outer {
                  static String fresh() {
                      return "outer";
                  }

                  Object anonymous = new Object() {
                      String fresh() {
                          return Outer.fresh();
                      }
                  };
              }
              """
          )
        );
    }

    @Test
    void qualifyStaticallyImportedCallsThatTheClassWouldHide() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("lib.Lib old(int)", "fresh", null, null)),
          java(
            """
              package lib;
              public class Lib {
                  public static void old(int i) {
                  }
              }
              """,
            """
              package lib;
              public class Lib {
                  public static void fresh(int i) {
                  }
              }
              """
          ),
          java(
            """
              import static lib.Lib.old;

              class Test {
                  void fresh(String s) {
                      old(1);
                  }
              }
              """,
            """
              import lib.Lib;

              class Test {
                  void fresh(String s) {
                      Lib.fresh(1);
                  }
              }
              """
          ),
          java(
            """
              import static lib.Lib.old;

              class PartlyHidden {
                  void call() {
                      old(1);
                  }

                  static class Hiding {
                      void fresh() {
                          old(2);
                      }
                  }
              }
              """,
            """
              import lib.Lib;

              import static lib.Lib.fresh;

              class PartlyHidden {
                  void call() {
                      fresh(1);
                  }

                  static class Hiding {
                      void fresh() {
                          Lib.fresh(2);
                      }
                  }
              }
              """
          )
        );
    }
}
