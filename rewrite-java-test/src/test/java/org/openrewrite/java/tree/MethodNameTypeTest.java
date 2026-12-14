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

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

/**
 * Renaming a method declaration or invocation keeps its method type in sync, and so does setting the method type.
 */
class MethodNameTypeTest implements RewriteTest {

    @Test
    void declarationRenameRenamesMethodType() {
        rewriteRun(
          java(
            """
              class Test {
                  int foo(String s) { return 0; }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.MethodDeclaration md = declaration(cu, "foo");
                J.MethodDeclaration renamed = md.withName(md.getName().withSimpleName("bar"));
                assertThat(renamed.getSimpleName()).isEqualTo("bar");
                assertThat(renamed.getMethodType().getName()).isEqualTo("bar");
                assertThat(renamed.getMethodType().getParameterTypes()).isEqualTo(md.getMethodType().getParameterTypes());
                assertThat(renamed.getMethodType().getDeclaringType()).isSameAs(md.getMethodType().getDeclaringType());
                assertThat(renamed.getName().getType()).isSameAs(renamed.getMethodType());
            })
          )
        );
    }

    @Test
    void declarationTakesTheMethodTypeItsNameCarries() {
        rewriteRun(
          java(
            """
              class Test {
                  int foo(String s) { return 0; }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.MethodDeclaration md = declaration(cu, "foo");
                JavaType.Method type = md.getMethodType().withName("bar");
                J.MethodDeclaration renamed = md.withName(md.getName().withSimpleName("bar").withType(type));
                assertThat(renamed.getMethodType()).isSameAs(type);
                assertThat(renamed.getName().getType()).isSameAs(type);
                // Setting the method type again is redundant
                assertThat(renamed.withMethodType(type)).isSameAs(renamed);
            })
          )
        );
    }

    @Test
    void declarationPrefixChangeKeepsMethodType() {
        rewriteRun(
          java(
            """
              class Test {
                  int foo(String s) { return 0; }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.MethodDeclaration md = declaration(cu, "foo");
                J.MethodDeclaration spaced = md.withName(md.getName().withPrefix(Space.format("  ")));
                assertThat(spaced.getMethodType()).isSameAs(md.getMethodType());
                assertThat(md.withName(md.getName())).isSameAs(md);
            })
          )
        );
    }

    @Test
    void constructorRenameKeepsConstructorType() {
        rewriteRun(
          java(
            """
              class Test {
                  Test() {}
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.MethodDeclaration md = declaration(cu, "Test");
                J.MethodDeclaration renamed = md.withName(md.getName().withSimpleName("Renamed"));
                assertThat(renamed.getMethodType()).isSameAs(md.getMethodType());
                assertThat(renamed.getMethodType().isConstructor()).isTrue();
            })
          )
        );
    }

    @Test
    void declarationWithMethodTypeTypesTheName() {
        rewriteRun(
          java(
            """
              class Test {
                  int foo(String s) { return 0; }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.MethodDeclaration md = declaration(cu, "foo");
                JavaType.Method type = md.getMethodType().withReturnType(JavaType.Primitive.Long);
                // The parser leaves a declaration's name untyped; setting the method type types it
                assertThat(md.getName().getType()).isNull();
                J.MethodDeclaration retyped = md.withMethodType(type);
                assertThat(retyped.getName().getType()).isSameAs(type);
                assertThat(retyped.withMethodType(null).getName().getType()).isNull();
            })
          )
        );
    }

    @Test
    void invocationWithMethodTypeUpdatesName() {
        rewriteRun(
          java(
            """
              class Test {
                  int foo(String s) { return 0; }
                  int test() { return foo("x"); }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.MethodInvocation mi = invocation(cu, "foo");
                assertThat(mi.getName().getType()).isSameAs(mi.getMethodType());
                JavaType.Method type = mi.getMethodType().withName("bar");
                J.MethodInvocation retyped = mi.withMethodType(type);
                assertThat(retyped.getName().getType()).isSameAs(type);
                // An unknown method type makes the name's type unknown too
                J.MethodInvocation untyped = mi.withMethodType(null);
                assertThat(untyped.getName().getType()).isNull();
                // so changing only the name's whitespace doesn't bring the old method type back
                assertThat(untyped.withName(untyped.getName().withPrefix(Space.format(" "))).getMethodType()).isNull();

                // So a rename after a retype keeps the new type rather than reverting to the one the name carried
                J.MethodInvocation renamed = retyped.withName(retyped.getName().withSimpleName("bar"));
                assertThat(renamed.getMethodType()).isSameAs(type);
            })
          )
        );
    }

    @Test
    void invocationRenameThenWithMethodTypeIsRedundant() {
        rewriteRun(
          java(
            """
              class Test {
                  int foo(String s) { return 0; }
                  int test() { return foo("x"); }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.MethodInvocation mi = invocation(cu, "foo");
                JavaType.Method type = mi.getMethodType().withName("bar");
                J.MethodInvocation renamed = mi.withName(mi.getName().withSimpleName("bar").withType(type));
                assertThat(renamed.getMethodType()).isSameAs(type);
                assertThat(renamed.withMethodType(type)).isSameAs(renamed);
            })
          )
        );
    }

    @Test
    void untypedInvocationTakesTheMethodTypeItsNameCarries() {
        rewriteRun(
          java(
            """
              class Test {
                  int foo(String s) { return 0; }
                  int test() { return foo("x"); }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.MethodInvocation mi = invocation(cu, "foo");
                JavaType.Method type = mi.getMethodType();
                J.MethodInvocation untyped = mi.withMethodType(null).withName(mi.getName().withType(null));
                assertThat(untyped.getMethodType()).isNull();
                assertThat(untyped.getName().getType()).isNull();
                J.MethodInvocation typed = untyped.withName(untyped.getName().withType(type));
                assertThat(typed.getMethodType()).isSameAs(type);
                assertThat(typed.getName().getType()).isSameAs(type);
            })
          )
        );
    }

    private static J.MethodDeclaration declaration(J.CompilationUnit cu, String name) {
        return cu.getClasses().getFirst().getBody().getStatements().stream()
          .filter(J.MethodDeclaration.class::isInstance)
          .map(J.MethodDeclaration.class::cast)
          .filter(m -> m.getSimpleName().equals(name))
          .findFirst()
          .orElseThrow();
    }

    private static J.MethodInvocation invocation(J.CompilationUnit cu, String name) {
        J.MethodInvocation[] found = new J.MethodInvocation[1];
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation m, Integer p) {
                if (m.getSimpleName().equals(name)) {
                    found[0] = m;
                }
                return m;
            }
        }.visit(cu, 0);
        assertThat(found[0]).isNotNull();
        return found[0];
    }
}
