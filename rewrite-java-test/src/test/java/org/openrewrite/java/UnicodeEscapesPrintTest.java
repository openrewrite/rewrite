/*
 * Copyright 2027 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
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
}
