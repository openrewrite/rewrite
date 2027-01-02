/*
 * Copyright 2022 the original author or authors.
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
import org.openrewrite.ExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.java.search.FindMissingTypes;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.test.RewriteTest.toRecipe;

@SuppressWarnings("ClassInitializerMayBeStatic")
class FindMissingTypesTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new FindMissingTypes(false))
          .parser(JavaParser.fromJavaVersion())
          .typeValidationOptions(TypeValidation.none());
    }

    @DocumentExample
    @Test
    void missingAnnotationType() {
        rewriteRun(
          java(
            """
              import org.junit.Test;

              class ATest {
                  @Test
                  void foo() {}
              }
              """,
            """
              import org.junit.Test;

              class ATest {
                  @/*~~(Identifier type is missing or malformed)~~>*/Test
                  void foo() {}
              }
              """
          )
        );
    }

    @Test
    void variableDeclaration() {
        rewriteRun(
          java(
            """
              class A {
                  {
                      Foo f;
                  }
              }
              """,
            """
              class A {
                  {
                      /*~~(Identifier type is missing or malformed)~~>*/Foo f;
                  }
              }
              """
          )
        );
    }

    @Test
    void classReference() {
        rewriteRun(
          java(
            """
              class A {
                  {
                      Class<?> c = Unknown.class;
                  }
              }
              """,
            """
              class A {
                  {
                      Class<?> c = /*~~(Identifier type is missing or malformed)~~>*/Unknown.class;
                  }
              }
              """
          )
        );
    }

    @Test
    void methodReference() {
        rewriteRun(
          java(
            """
              import java.util.function.Consumer;

              class A {
                  Consumer<String> r = System.out::printlns;
              }
              """,
            """
              import java.util.function.Consumer;

              class A {
                  Consumer<String> r = /*~~(MemberReference type is missing or malformed)~~>*/System.out::printlns;
              }
              """
          )
        );
    }

    @Test
    void newClass() {
        rewriteRun(
          java(
            """
              import some.org.Unknown;

              class A {
                  {
                      Object o = new Unknown();
                  }
              }
              """,
            """
              import some.org.Unknown;

              class A {
                  {
                      Object o = /*~~(NewClass type is missing or malformed)~~>*/new Unknown();
                  }
              }
              """
          )
        );
    }

    @Test
    void packageAnnotationUnknownType() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion()/* No implied classpath entry for jspecify! */),
          java(
            """
              @NullMarked
              package org.openrewrite.java;
              import org.jspecify.annotations.NullMarked;
              """,
            """
              /*~~(Annotation type is missing or malformed)~~>*/@NullMarked
              package org.openrewrite.java;
              import org.jspecify.annotations.NullMarked;
              """,
            spec -> spec.path("src/main/java/org/openrewrite/java/package-info.java")
              .afterRecipe(cu ->
                assertThat(cu.getPackageDeclaration().getAnnotations().getFirst().getType())
                  .isInstanceOf(JavaType.Unknown.class))
          )
        );
    }

    @Test
    void packageAnnotationResolvesType() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("jspecify")),
          java(
            """
              @NullMarked
              package org.openrewrite.java;
              import org.jspecify.annotations.NullMarked;
              """,
            spec -> spec.path("src/main/java/org/openrewrite/java/package-info.java")
              .afterRecipe(cu ->
                assertThat(TypeUtils.asFullyQualified(cu.getPackageDeclaration().getAnnotations().getFirst().getType()))
                  .extracting(JavaType.FullyQualified::getFullyQualifiedName)
                  .isEqualTo("org.jspecify.annotations.NullMarked"))
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4405")
    @Test
    void missingMethodReturnTypeNoMethodArguments() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().methodDeclarations(false).identifiers(false)),
          java(
            """
              import java.util.GenClass1;

              abstract class Foo1 {
                  public abstract GenClass1 noArg();
              }
              """,
            """
              import java.util.GenClass1;

              abstract class Foo1 {
                  /*~~(MethodDeclaration type is missing or malformed)~~>*/public abstract /*~~(Identifier type is missing or malformed)~~>*/GenClass1 noArg();
              }
              """
          ),
          java(
            """
              import java.util.GenClass1;

              abstract class Foo2 {
                  public abstract GenClass1 withArg(String a);
              }
              """,
            """
              import java.util.GenClass1;

              abstract class Foo2 {
                  /*~~(MethodDeclaration type is missing or malformed)~~>*/public abstract /*~~(Identifier type is missing or malformed)~~>*/GenClass1 withArg(String a);
              }
              """
          )
        );
    }

    @Test
    void untypedReturnTypeExpression() {
        rewriteRun(
          spec -> spec.recipes(
            toRecipe(() -> new JavaIsoVisitor<>() {
                @Override
                public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                    J.MethodDeclaration m = super.visitMethodDeclaration(method, ctx);
                    //noinspection DataFlowIssue
                    return m.withReturnTypeExpression(m.getReturnTypeExpression().withType(JavaType.Unknown.getInstance()));
                }
            }),
            new FindMissingTypes(false)
          ),
          java(
            """
              class A {
                  String foo() {
                      return null;
                  }
              }
              """,
            """
              class A {
                  /*~~(Identifier type is missing or malformed)~~>*/String foo() {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void untypedFieldAccess() {
        rewriteRun(
          spec -> spec.recipes(
            toRecipe(() -> new JavaIsoVisitor<>() {
                @Override
                public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                    J.FieldAccess fa = super.visitFieldAccess(fieldAccess, ctx);
                    return fa.withType(null);
                }
            }),
            new FindMissingTypes(false)
          ),
          java(
            """
              class A {
                  int x;
                  int y = this.x;
              }
              """,
            """
              class A {
                  int x;
                  int y = /*~~(FieldAccess type is missing or malformed)~~>*/this.x;
              }
              """
          )
        );
    }

    @Test
    void unresolvedFieldAccess() {
        rewriteRun(
          java(
            """
              class A {
                  Object o = System.missing;
              }
              """,
            """
              class A {
                  Object o = /*~~(FieldAccess type is missing or malformed)~~>*/System.missing;
              }
              """
          )
        );
    }

    @Test
    void membersOfUnresolvedReceiver() {
        rewriteRun(
          java(
            """
              class A {
                  Object o = missing().a.b;
              }
              """,
            """
              class A {
                  Object o = /*~~(FieldAccess type is missing or malformed)~~>*//*~~(FieldAccess type is missing or malformed)~~>*//*~~(MethodInvocation type is missing or malformed)~~>*/missing().a.b;
              }
              """
          )
        );
    }

    @Test
    void untypedFieldAccessAsQualifier() {
        rewriteRun(
          spec -> spec.recipes(
            toRecipe(() -> new JavaIsoVisitor<>() {
                @Override
                public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                    J.FieldAccess fa = super.visitFieldAccess(fieldAccess, ctx);
                    return "list".equals(fa.getSimpleName()) ? fa.withType(null) : fa;
                }
            }),
            new FindMissingTypes(false)
          ),
          java(
            """
              import java.util.List;

              class A {
                  List<String> list;
                  int size = this.list.size();
              }
              """,
            """
              import java.util.List;

              class A {
                  List<String> list;
                  int size = /*~~(FieldAccess type is missing or malformed)~~>*/this.list.size();
              }
              """
          )
        );
    }

    @Test
    void untypedConstantAsSelect() {
        rewriteRun(
          spec -> spec.recipes(
            toRecipe(() -> new JavaIsoVisitor<>() {
                @Override
                public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                    J.FieldAccess fa = super.visitFieldAccess(fieldAccess, ctx);
                    return "separator".equals(fa.getSimpleName()) ?
                      fa.withTarget(fa.getTarget().withType(JavaType.Unknown.getInstance()))
                        .withName(fa.getName().withType(null).withFieldType(null))
                        .withType(null) :
                      fa;
                }
            }),
            new FindMissingTypes(false)
          ),
          java(
            """
              import java.io.File;

              class A {
                  boolean b(String s) {
                      return File.separator.equals(s);
                  }
              }
              """,
            """
              import java.io.File;

              class A {
                  boolean b(String s) {
                      return /*~~(FieldAccess type is missing or malformed)~~>*/File.separator.equals(s);
                  }
              }
              """
          )
        );
    }

    @Test
    void untypedClassLiteral() {
        rewriteRun(
          spec -> spec.recipes(
            toRecipe(() -> new JavaIsoVisitor<>() {
                @Override
                public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                    return super.visitFieldAccess(fieldAccess, ctx).withType(null);
                }
            }),
            new FindMissingTypes(false)
          ),
          java(
            """
              class A {
                  Class<?> c = String.class;
              }
              """,
            """
              class A {
                  Class<?> c = /*~~(FieldAccess type is missing or malformed)~~>*/String.class;
              }
              """
          )
        );
    }

    @Test
    void typedFieldAccesses() {
        rewriteRun(
          java(
            """
              package a.b;

              import java.util.List;

              import static java.util.Collections.EMPTY_LIST;

              @SuppressWarnings(javax.xml.XMLConstants.XML_NS_PREFIX)
              class A {
                  int x;
                  enum E { P }
                  java.util.Map.Entry<String, String> e;

                  void m(int[] arr) {
                      this.x = arr.length;
                      System.out.println(java.lang.Integer.MAX_VALUE);
                      Class<?> c = java.lang.String.class;
                      Object p = A.E.P;
                      Object s = Thread.State.NEW;
                      int y = A.this.x;
                      Runnable r = A.this::toString;
                  }
              }
              """
          )
        );
    }

    @SuppressWarnings("JavadocDeclaration")
    @Test
    void missingJavadocReference() {
        rewriteRun(
          spec -> spec.recipe(new FindMissingTypes(true)),
          java(
            """
              /**
               * See {@code #baz}.
               *
               * @see #baz()
               */
              interface Foo {
                  void bar();
              }
              """,
            """
              /**
               * See {@code #baz}.
               *
               * @see ~~(MethodInvocation type is missing or malformed)~~>#baz()
               */
              interface Foo {
                  void bar();
              }
              """
          )
        );
    }

    @Test
    void unresolvedQualifiedJavadocLink() {
        rewriteRun(
          spec -> spec.recipe(new FindMissingTypes(true)),
          java(
            """
              /**
               * {@link some.missing.Type}
               */
              class Foo {
              }
              """
          )
        );
    }

    @Test
    void noMissingJavadocReference() {
        rewriteRun(
          spec -> spec.recipe(new FindMissingTypes(true)),
          java(
            """
              /**
               * See {@code #baz}.
               *
               * @see #bar()
               */
              interface Foo {
                  void bar();
              }
              """
          )
        );
    }

}
