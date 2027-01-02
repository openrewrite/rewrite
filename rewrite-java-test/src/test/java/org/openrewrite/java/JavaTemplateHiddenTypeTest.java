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
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.test.RewriteTest;

import java.util.Comparator;
import java.util.stream.Stream;

import static java.util.Collections.emptyMap;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.test.RewriteTest.toRecipe;

class JavaTemplateHiddenTypeTest implements RewriteTest {

    /** Replaces each call of `old` with the template. */
    private static org.openrewrite.Recipe replaceOld(String code, String... imports) {
        return replaceOld(JavaTemplate.builder(code).imports(imports), imports);
    }

    private static org.openrewrite.Recipe replaceOld(JavaTemplate.Builder template, String... imports) {
        return toRecipe(() -> new JavaVisitor<>() {
            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                if (!"old".equals(method.getSimpleName())) {
                    return super.visitMethodInvocation(method, ctx);
                }
                for (String i : imports) {
                    maybeAddImport(i);
                }
                return template.build()
                  .apply(getCursor(), method.getCoordinates().replace());
            }
        });
    }

    @Test
    void inheritedFromClassInSameFile() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("new StringBuilder()")),
          java(
            """
              class Base {
                  static class StringBuilder {
                  }
                  static Object old() {
                      return null;
                  }
              }
              class A extends Base {
                  Object o = old();
              }
              class B {
                  Object o = Base.old();
              }
              """,
            """
              class Base {
                  static class StringBuilder {
                  }
                  static Object old() {
                      return null;
                  }
              }
              class A extends Base {
                  Object o = new java.lang.StringBuilder();
              }
              class B {
                  Object o = new StringBuilder();
              }
              """
          )
        );
    }

    @Test
    void memberOfClassItself() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("new StringBuilder()")),
          java(
            """
              class A {
                  static class StringBuilder {
                  }
                  Object o = old();
                  static Object old() {
                      return null;
                  }
              }
              """,
            """
              class A {
                  static class StringBuilder {
                  }
                  Object o = new java.lang.StringBuilder();
                  static Object old() {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void fieldHidesTypeBeforeStaticCall() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("String.valueOf(1)")),
          java(
            """
              class A {
                  static Integer String = 1;
                  Object o = old();
                  static Object old() {
                      return null;
                  }
              }
              """,
            """
              class A {
                  static Integer String = 1;
                  Object o = java.lang.String.valueOf(1);
                  static Object old() {
                      return null;
                  }
              }
              """
          )
        );
    }

    // AddImport still adds an import that nothing needs here
    @Test
    void importedTypeInheritedInSameFile() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("Duration.ofMillis(1)", "java.time.Duration")),
          java(
            """
              interface Base {
                  class Duration {
                  }
              }
              class A implements Base {
                  Object o = old();
                  static Object old() {
                      return null;
                  }
              }
              """,
            """
              import java.time.Duration;

              interface Base {
                  class Duration {
                  }
              }
              class A implements Base {
                  Object o = java.time.Duration.ofMillis(1);
                  static Object old() {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void privateMemberTypeIsNotInherited() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("new StringBuilder()")),
          java(
            """
              class Base {
                  private static class StringBuilder {
                  }
              }
              class A extends Base {
                  Object o = old();
                  static Object old() {
                      return null;
                  }
              }
              """,
            """
              class Base {
                  private static class StringBuilder {
                  }
              }
              class A extends Base {
                  Object o = new StringBuilder();
                  static Object old() {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void inheritedByAnonymousClass() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("new StringBuilder()")),
          java(
            """
              class Base {
                  static class StringBuilder {
                  }
                  static Object old() {
                      return null;
                  }
              }
              class A {
                  Object o = new Base() {
                      Object p = old();
                  };
              }
              """,
            """
              class Base {
                  static class StringBuilder {
                  }
                  static Object old() {
                      return null;
                  }
              }
              class A {
                  Object o = new Base() {
                      Object p = new java.lang.StringBuilder();
                  };
              }
              """
          )
        );
    }

    @Test
    void inheritedByClassAround() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("new StringBuilder()")),
          java(
            """
              class Base {
                  static class StringBuilder {
                  }
                  static Object old() {
                      return null;
                  }
              }
              class Middle extends Base {
              }
              class A extends Middle {
                  class Inner {
                      Object o = old();
                  }
              }
              """,
            """
              class Base {
                  static class StringBuilder {
                  }
                  static Object old() {
                      return null;
                  }
              }
              class Middle extends Base {
              }
              class A extends Middle {
                  class Inner {
                      Object o = new java.lang.StringBuilder();
                  }
              }
              """
          )
        );
    }

    @Test
    void nameWithAndWithoutHiding() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("new StringBuilder().append(new StringBuffer()).append(String.class)")),
          java(
            """
              class A {
                  static class StringBuilder {
                  }
                  Object o = old();
                  static Object old() {
                      return null;
                  }
              }
              """,
            """
              class A {
                  static class StringBuilder {
                  }
                  Object o = new java.lang.StringBuilder().append(new StringBuffer()).append(String.class);
                  static Object old() {
                      return null;
                  }
              }
              """
          )
        );
    }

    // The code of such a template is parsed inside the class, where the name already means the class's own type
    @Test
    void contextSensitiveTemplate() {
        rewriteRun(
          spec -> spec.recipe(replaceOld(JavaTemplate.builder("Duration.ofMillis(\"Duration\".length() + n) /* Duration */")
            .contextSensitive().imports("java.time.Duration"), "java.time.Duration")),
          java(
            """
              class A {
                  static class Duration {
                      static Duration ofMillis(long l) {
                          return null;
                      }
                  }
                  int n;
                  Object o = old();
                  static Object old() {
                      return null;
                  }
              }
              class B {
                  int n;
                  Object o = A.old();
              }
              """,
            """
              import java.time.Duration;

              class A {
                  static class Duration {
                      static Duration ofMillis(long l) {
                          return null;
                      }
                  }
                  int n;
                  Object o = java.time.Duration.ofMillis("Duration".length() + n);
                  static Object old() {
                      return null;
                  }
              }
              class B {
                  int n;
                  Object o = Duration.ofMillis("Duration".length() + n);
              }
              """
          )
        );
    }

    /** Adds `@Native` to each field called `target`. As above, AddImport adds an import that nothing needs. */
    private static org.openrewrite.Recipe annotateTarget() {
        return toRecipe(() -> new JavaIsoVisitor<>() {
            @Override
            public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations field, ExecutionContext ctx) {
                if (!"target".equals(field.getVariables().get(0).getSimpleName()) || !field.getLeadingAnnotations().isEmpty()) {
                    return field;
                }
                maybeAddImport("java.lang.annotation.Native");
                return JavaTemplate.builder("@Native")
                  .imports("java.lang.annotation.Native")
                  .build()
                  .apply(getCursor(), field.getCoordinates().addAnnotation(Comparator.comparing(J.Annotation::getSimpleName)));
            }
        });
    }

    @Test
    void typeParameterHidesAnnotation() {
        rewriteRun(
          spec -> spec.recipe(annotateTarget()),
          java(
            """
              class A<Native> {
                  int target = 1;
              }
              """,
            """
              import java.lang.annotation.Native;

              class A<Native> {
                  @java.lang.annotation.Native
                  int target = 1;
              }
              """
          )
        );
    }

    @Test
    void memberTypeHidesAnnotation() {
        rewriteRun(
          spec -> spec.recipe(annotateTarget()),
          java(
            """
              class A {
                  @interface Native {
                  }
                  int target = 1;
              }
              """,
            """
              import java.lang.annotation.Native;

              class A {
                  @interface Native {
                  }
                  @java.lang.annotation.Native
                  int target = 1;
              }
              """
          )
        );
    }

    @Test
    void annotationThatNothingHides() {
        rewriteRun(
          spec -> spec.recipe(annotateTarget()),
          java(
            """
              class A {
                  int target = 1;
              }
              """,
            """
              import java.lang.annotation.Native;

              class A {
                  @Native
                  int target = 1;
              }
              """
          )
        );
    }

    /** Adds `@Native` to each class, method and variable whose name starts with `target`. */
    private static org.openrewrite.Recipe annotateTargets() {
        return toRecipe(() -> new JavaIsoVisitor<>() {
            private final JavaTemplate template = JavaTemplate.builder("@Native").imports("java.lang.annotation.Native").build();

            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration type, ExecutionContext ctx) {
                J.ClassDeclaration c = super.visitClassDeclaration(type, ctx);
                return !c.getSimpleName().startsWith("Target") || !c.getLeadingAnnotations().isEmpty() ? c :
                  template.apply(updateCursor(c), c.getCoordinates().addAnnotation(Comparator.comparing(J.Annotation::getSimpleName)));
            }

            @Override
            public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                J.MethodDeclaration m = super.visitMethodDeclaration(method, ctx);
                return !m.getSimpleName().startsWith("target") || !m.getLeadingAnnotations().isEmpty() ? m :
                  template.apply(updateCursor(m), m.getCoordinates().addAnnotation(Comparator.comparing(J.Annotation::getSimpleName)));
            }

            @Override
            public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations variable, ExecutionContext ctx) {
                return !variable.getVariables().get(0).getSimpleName().startsWith("target") || !variable.getLeadingAnnotations().isEmpty() ? variable :
                  template.apply(getCursor(), variable.getCoordinates().addAnnotation(Comparator.comparing(J.Annotation::getSimpleName)));
            }
        });
    }

    @Test
    void typeParameterHidesAnnotationOfStaticMembers() {
        rewriteRun(
          spec -> spec.recipe(annotateTargets()),
          java(
            """
              class A<Native> {
                  static int targetField = 1;

                  static void targetMethod() {
                  }
                  static class B {
                      int targetField = 1;
                  }
              }
              """,
            """
              class A<Native> {
                  @java.lang.annotation.Native
                  static int targetField = 1;

                  @java.lang.annotation.Native
                  static void targetMethod() {
                  }
                  static class B {
                      @java.lang.annotation.Native
                      int targetField = 1;
                  }
              }
              """
          )
        );
    }

    @Test
    void typeParameterHidesAnnotationOfItsOwnDeclaration() {
        rewriteRun(
          spec -> spec.recipe(annotateTargets()),
          java(
            """
              class Target<Native> {
              }
              """,
            """
              @java.lang.annotation.Native
              class Target<Native> {
              }
              """
          ),
          java(
            """
              class B {
                  <Native> void targetMethod(int targetParameter) {
                      int targetVariable = 1;
                  }
              }
              """,
            """
              class B {
                  @java.lang.annotation.Native
                  <Native> void targetMethod(@java.lang.annotation.Native int targetParameter) {
                      @java.lang.annotation.Native int targetVariable = 1;
                  }
              }
              """
          )
        );
    }

    /** The source set lists the types that other files of the project declare. */
    private static JavaSourceSet sourceSet(String... names) {
        return new JavaSourceSet(randomId(), "main", Stream.of(names).<JavaType.FullyQualified>map(JavaType.ShallowClass::build).toList(), emptyMap());
    }

    @Test
    void inheritedFromClassInAnotherFile() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("Long.compare(1, 2)")),
          java(
            """
              package p;

              public class Base {
                  static class Long {
                      static int compare(long a, long b) {
                          return 99;
                      }
                  }
                  static int old() {
                      return 0;
                  }
              }
              """
          ),
          java(
            """
              package p;

              class A extends Base {
                  int i = old();
              }
              class B {
                  int i = Base.old();
              }
              """,
            """
              package p;

              class A extends Base {
                  int i = java.lang.Long.compare(1, 2);
              }
              class B {
                  int i = Long.compare(1, 2);
              }
              """,
            spec -> spec.markers(sourceSet("p.Base", "p.Base$Long", "p.A", "p.B", "java.lang.Long"))
          )
        );
    }

    @Test
    void classOfTheSamePackageInAnotherFile() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("Long.compare(Integer.MAX_VALUE, 2)")),
          java(
            """
              package p;

              class Long {
                  static int compare(long a, long b) {
                      return 99;
                  }
                  static int old() {
                      return 0;
                  }
              }
              """
          ),
          java(
            """
              package p;

              class A {
                  int i = Long.old();
              }
              """,
            """
              package p;

              class A {
                  int i = java.lang.Long.compare(Integer.MAX_VALUE, 2);
              }
              """,
            spec -> spec.markers(sourceSet("p.Long", "p.A", "q.Integer", "java.lang.Long", "java.lang.Integer"))
          )
        );
    }

    @Test
    void classOfTheSamePackageThatAnImportOutranks() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("Long.compare(1, 2)")),
          java(
            """
              package p;

              class Long {
              }
              """
          ),
          java(
            """
              package p;

              import java.lang.Long;

              class A {
                  Long l;
                  int i = old();
                  static int old() {
                      return 0;
                  }
              }
              """,
            """
              package p;

              import java.lang.Long;

              class A {
                  Long l;
                  int i = Long.compare(1, 2);
                  static int old() {
                      return 0;
                  }
              }
              """,
            spec -> spec.markers(sourceSet("p.Long", "p.A", "java.lang.Long"))
          )
        );
    }

    @Test
    void classOfAPackageImportedOnDemand() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("Long.compare(1, 2)")),
          java(
            """
              package q;

              public class Long {
                  public static int old() {
                      return 0;
                  }
              }
              """
          ),
          java(
            """
              package p;

              import q.*;

              class A {
                  int i = q.Long.old();
              }
              """,
            """
              package p;

              import q.*;

              class A {
                  int i = java.lang.Long.compare(1, 2);
              }
              """,
            spec -> spec.markers(sourceSet("q.Long", "p.A", "java.lang.Long"))
          )
        );
    }

    @Test
    void nestedClassImportedOnDemand() {
        rewriteRun(
          spec -> spec.recipe(replaceOld("Long.compare(1, 2)")),
          java(
            """
              package q;

              public class Outer {
                  public static class Long {
                  }
                  public static int old() {
                      return 0;
                  }
              }
              """
          ),
          java(
            """
              package p;

              import q.Outer.*;

              class A {
                  int i = q.Outer.old();
              }
              """,
            """
              package p;

              import q.Outer.*;

              class A {
                  int i = java.lang.Long.compare(1, 2);
              }
              """,
            spec -> spec.markers(sourceSet("q.Outer", "q.Outer$Long", "p.A", "java.lang.Long"))
          )
        );
    }
}
