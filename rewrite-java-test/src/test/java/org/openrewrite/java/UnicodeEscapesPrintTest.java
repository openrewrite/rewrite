/*
 * Copyright 2027 the original author or authors.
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
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.format.AutoFormat;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TextComment;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import java.lang.reflect.Method;
import java.nio.charset.Charset;

import static java.util.Comparator.comparing;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.test.RewriteTest.toRecipe;

@SuppressWarnings("UnnecessaryUnicodeEscape")
class UnicodeEscapesPrintTest implements RewriteTest {

    @DocumentExample
    @Test
    void removesOnlyTheConstructor() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, ExecutionContext ctx) {
                  return classDecl.withBody(classDecl.getBody().withStatements(ListUtils.map(classDecl.getBody().getStatements(),
                    s -> s instanceof J.MethodDeclaration m && m.isConstructor() ? null : s)));
              }
          })),
          java(
            """
              public class C {
                  public C() { \\u007d
                  public String toString() { return "mine"; }
              }
              """,
            """
              public class C {
                  public String toString() { return "mine"; }
              }
              """
          )
        );
    }

    @Test
    void keepsTheEscapesBesideAnEdit() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("A a()", "b", null, null)),
          java(
            """
              class A \\u007b
                  void a\\u0028) \\u007b
                      int x = 1\\u003b this.a\\u0028); \\u0069f (x == 1) { a(); }
                  \\u007d
              \\u007d
              """,
            """
              class A \\u007b
                  void b\\u0028) \\u007b
                      int x = 1\\u003b this.b\\u0028); \\u0069f (x == 1) { b(); }
                  \\u007d
              \\u007d
              """
          )
        );
    }

    @Test
    void formatting() {
        rewriteRun(
          spec -> spec.recipe(new AutoFormat(null)),
          java(
            """
              class A {
                  int a\\u0020\\u0020= 1;\\u000a    \\u0069nt b = 2;
              }
              """,
            """
              class A {
                  int a\\u0020= 1;\\u000a    \\u0069nt b = 2;
              }
              """
          )
        );
    }

    @Test
    void writesNoCharacterThatTheEncodingMayNotHave() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.none()).recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.Identifier visitIdentifier(J.Identifier name, ExecutionContext ctx) {
                  return "a\u4e2db".equals(name.getSimpleName()) ? name.withSimpleName("c\u4e2dd") : name;
              }
          })),
          java(
            """
              class A {
                  int a\\u4e2db = 1;
              }
              """,
            """
              class A {
                  int c\\u4e2dd = 1;
              }
              """
          )
        );
    }

    @Test
    void noEscapeAfterABackslash() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public Space visitSpace(Space space, Space.Location loc, ExecutionContext ctx) {
                  return space.withComments(ListUtils.map(space.getComments(), c ->
                    c instanceof TextComment t ? t.withText(" a\\") : c));
              }
          })),
          java(
            """
              class A {
                  /* b\\u002a/ int a = 1;
              }
              """,
            """
              class A {
                  /* a\\*/ int a = 1;
              }
              """
          )
        );
    }

    @Test
    void annotationFromATemplate() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations variables, ExecutionContext ctx) {
                  return !variables.getLeadingAnnotations().isEmpty() ? variables :
                    JavaTemplate.apply("@Deprecated", getCursor(),
                      variables.getCoordinates().addAnnotation(comparing(J.Annotation::getSimpleName)));
              }
          })),
          java(
            """
              class A\\u003cT> \\u007b
                  Runnable value;
              }
              """,
            """
              class A\\u003cT> \\u007b
                  @Deprecated
                  Runnable value;
              }
              """
          )
        );
    }

    @Test
    void argumentsFromATemplate() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  return method.getArguments().size() != 1 ? method :
                    JavaTemplate.apply("1, 2", getCursor(), method.getCoordinates().replaceArguments());
              }
          })),
          java(
            """
              class A {
                  void m(int... a) {
                      m(0\\u0029;
                  }
              }
              """,
            """
              class A {
                  void m(int... a) {
                      m(1, 2\\u0029;
                  }
              }
              """
          )
        );
    }

    @Test
    void importWithAnEscapeIsTheSameImport() {
        rewriteRun(
          spec -> spec.recipe(new OrderImports(false, null)),
          java(
            """
              import java.util\\u002eList;
              import java\\u002eio.File;
              import java.util.List;

              class A {
                  List<File> files;
              }
              """,
            """
              import java\\u002eio.File;
              import java.util\\u002eList;

              class A {
                  List<File> files;
              }
              """
          )
        );
    }

    @Test
    void renameToTheNeighborOfACharacterOfTwoEscapes() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.none()).recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.Identifier visitIdentifier(J.Identifier name, ExecutionContext ctx) {
                  return "\uD835\uDC00".equals(name.getSimpleName()) ? name.withSimpleName("\uD835\uDC01") : name;
              }
          })),
          java(
            """
              class A {
                  int \\uD835\\uDC00 = 1;
              }
              """,
            """
              class A {
                  int \uD835\uDC01 = 1;
              }
              """
          )
        );
    }

    @Test
    void removeBesideACharacterOfTwoUnits() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.Block visitBlock(J.Block block, ExecutionContext ctx) {
                  return block.withStatements(ListUtils.mapFirst(block.getStatements(), s -> block.getStatements().size() == 1 ? s : null));
              }
          })),
          java(
            """
              class A \\u007b int \\uD835\\uDC00 = 1; int \uD835\uDC01 = 2; }
              """,
            """
              class A \\u007b int \uD835\uDC01 = 2; }
              """
          )
        );
    }

    @Test
    void importOfANameThatTheEncodingDoesNotHave() {
        rewriteRun(
          spec -> spec.recipe(new ShortenFullyQualifiedTypeReferences())
            .parser(JavaParser.fromJavaVersion().dependsOn("package a; public class \u4e2d { }")),
          java(
            """
              package b;

              class B {
                  /* \u00e9 */ a.\\u4e2d x;
              }
              """,
            """
              package b;

              import a.\\u4e2d;

              class B {
                  /* \u00e9 */ \\u4e2d x;
              }
              """,
            spec -> spec.mapBeforeRecipe(cu -> (J.CompilationUnit) cu.withCharset(Charset.forName("windows-1252")))
          )
        );
    }

    /**
     * A printer that was compiled before such a bridge method came would call itself through it without end.
     */
    @Test
    void noBridgeForMethodsOfTreeVisitor() {
        assertThat(JavaPrinter.class.getDeclaredMethods()).filteredOn(Method::isBridge).extracting(Method::getName)
          .doesNotContain("visit", "visitMarkers", "preVisit", "postVisit");
    }
}
