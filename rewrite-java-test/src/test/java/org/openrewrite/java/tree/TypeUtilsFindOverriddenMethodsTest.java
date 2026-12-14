/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.java.tree;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpec;

import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class TypeUtilsFindOverriddenMethodsTest implements RewriteTest {

    @Test
    void everySupertypeNearestFirst() {
        rewriteRun(
          java(
            """
              interface I { void foo(); }
              interface J { void foo(); }
              abstract class A implements I { public void foo() {} }
              abstract class B extends A { public void foo() {} }
              class C extends B implements J {
                  public void foo() {}
              }
              """,
            overriddenBy("C", "foo", "B", "J", "A", "I")
          )
        );
    }

    @Test
    void sharedSupertypeOnce() {
        rewriteRun(
          java(
            """
              interface I { void foo(); }
              interface J extends I {}
              interface K extends I {}
              class C implements J, K {
                  public void foo() {}
              }
              """,
            overriddenBy("C", "foo", "I")
          )
        );
    }

    @Test
    void methodsOfObject() {
        rewriteRun(
          java(
            """
              class A { public String toString() { return "A"; } }
              class C extends A {
                  public String toString() { return "C"; }
              }
              """,
            overriddenBy("C", "toString", "A", "java.lang.Object")
          )
        );
    }

    @Test
    void genericParameter() {
        rewriteRun(
          java(
            """
              abstract class Base<T> { abstract void accept(T t); }
              class C extends Base<String> {
                  void accept(String s) {}
              }
              """,
            overriddenBy("C", "accept", "Base")
          )
        );
    }

    @Test
    void sameVisibilityRulesAsFindOverriddenMethod() {
        rewriteRun(
          java(
            """
              package foo;
              public class A {
                  void packagePrivate() {}
                  private void hidden() {}
                  static void utility() {}
                  protected void prot() {}
              }
              """
          ),
          java(
            """
              package bar;
              public class B extends foo.A {
                  void packagePrivate() {}
                  void hidden() {}
                  static void utility() {}
                  protected void prot() {}
              }
              """
          ),
          java(
            """
              package bar;
              class C extends B {
                  void packagePrivate() {}
                  void hidden() {}
                  protected void prot() {}
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                // foo.A's package-private method is invisible from bar, B's is not
                assertThat(declaringTypes(method(cu, "C", "packagePrivate"))).containsExactly("bar.B");
                assertThat(declaringTypes(method(cu, "C", "hidden"))).containsExactly("bar.B");
                assertThat(declaringTypes(method(cu, "C", "prot"))).containsExactly("bar.B", "foo.A");
            })
          )
        );
    }

    @Test
    void replacesClimbingFindOverriddenMethod() {
        rewriteRun(
          java(
            """
              class A { void foo() {} }
              class B extends A { void foo() {} }
              class C extends B {
                  void foo() {}
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType.Method foo = method(cu, "C", "foo");
                List<JavaType.Method> overridden = TypeUtils.findOverriddenMethods(foo);
                JavaType.Method current = foo;
                for (JavaType.Method m : overridden) {
                    current = TypeUtils.findOverriddenMethod(current).orElseThrow();
                    assertThat(m).isSameAs(current);
                }
                assertThat(TypeUtils.findOverriddenMethod(current)).isEmpty();
            })
          )
        );
    }

    @Test
    void noneOverridden() {
        rewriteRun(
          java(
            """
              class C {
                  void foo() {}
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(TypeUtils.findOverriddenMethods(method(cu, "C", "foo"))).isEmpty();
                assertThat(TypeUtils.findOverriddenMethods(null)).isEmpty();
            })
          )
        );
    }

    private static Consumer<SourceSpec<J.CompilationUnit>> overriddenBy(String clazz, String method, String... declaringTypes) {
        return spec -> spec.afterRecipe(cu ->
          assertThat(declaringTypes(method(cu, clazz, method))).containsExactly(declaringTypes));
    }

    private static List<String> declaringTypes(JavaType.Method method) {
        return TypeUtils.findOverriddenMethods(method).stream()
          .map(m -> m.getDeclaringType().getFullyQualifiedName())
          .toList();
    }

    private static JavaType.Method method(J.CompilationUnit cu, String clazz, String name) {
        JavaType.Method[] found = new JavaType.Method[1];
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration m, Integer p) {
                J.ClassDeclaration c = getCursor().firstEnclosing(J.ClassDeclaration.class);
                if (c != null && c.getSimpleName().equals(clazz) && m.getSimpleName().equals(name)) {
                    found[0] = m.getMethodType();
                }
                return m;
            }
        }.visit(cu, 0);
        assertThat(found[0]).as("%s.%s", clazz, name).isNotNull();
        return found[0];
    }
}
