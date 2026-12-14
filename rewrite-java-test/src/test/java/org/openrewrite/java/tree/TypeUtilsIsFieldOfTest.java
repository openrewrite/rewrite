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

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class TypeUtilsIsFieldOfTest implements RewriteTest {

    @Test
    void qualifiedAndSimpleNamesOfAConstant() {
        rewriteRun(
          java(
            """
              import java.nio.charset.Charset;
              import static java.nio.charset.StandardCharsets.UTF_8;

              class Test {
                  Charset qualified = java.nio.charset.StandardCharsets.UTF_8;
                  Charset simple = UTF_8;
                  Charset other = java.nio.charset.StandardCharsets.US_ASCII;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<Expression> initializers = initializers(cu);
                for (Expression e : initializers) {
                    assertThat(TypeUtils.isFieldOf(e, "java.nio.charset.StandardCharsets")).isTrue();
                    assertThat(TypeUtils.isFieldOf(e, "java.nio.charset.Charset")).isFalse();
                }
                assertThat(TypeUtils.isFieldOf(initializers.get(0), "java.nio.charset.StandardCharsets", "UTF_8")).isTrue();
                assertThat(TypeUtils.isFieldOf(initializers.get(1), "java.nio.charset.StandardCharsets", "UTF_8")).isTrue();
                assertThat(TypeUtils.isFieldOf(initializers.get(2), "java.nio.charset.StandardCharsets", "UTF_8")).isFalse();
            })
          )
        );
    }

    @Test
    void enumValue() {
        rewriteRun(
          java(
            """
              import java.util.concurrent.TimeUnit;

              class Test {
                  TimeUnit unit = TimeUnit.SECONDS;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Expression e = initializers(cu).getFirst();
                J.Identifier name = ((J.FieldAccess) e).getName();
                assertThat(TypeUtils.isFieldOf(e, "java.util.concurrent.TimeUnit", "SECONDS")).isTrue();
                assertThat(TypeUtils.isFieldOf(name.getFieldType(), "java.util.concurrent.TimeUnit")).isTrue();
                assertThat(TypeUtils.isFieldOf(name.getFieldType(), "java.util.concurrent.TimeUnit", "MINUTES")).isFalse();
            })
          )
        );
    }

    @Test
    void localVariableIsNotAFieldEvenWhenItsMethodReturnsTheClass() {
        rewriteRun(
          java(
            """
              import java.util.concurrent.TimeUnit;

              class Test {
                  TimeUnit unit() {
                      TimeUnit u = TimeUnit.SECONDS;
                      TimeUnit copy = u;
                      return copy;
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Expression u = initializers(cu).get(1);
                assertThat(u).isInstanceOf(J.Identifier.class);
                // The owner of a local variable is its method, whose return type is TimeUnit
                assertThat(TypeUtils.isOfClassType(((J.Identifier) u).getFieldType().getOwner(), "java.util.concurrent.TimeUnit")).isTrue();
                assertThat(TypeUtils.isFieldOf(u, "java.util.concurrent.TimeUnit")).isFalse();
            })
          )
        );
    }

    @Test
    void notAField() {
        rewriteRun(
          java(
            """
              class Test {
                  String s = "x".trim();
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(TypeUtils.isFieldOf(initializers(cu).getFirst(), "java.lang.String")).isFalse();
                assertThat(TypeUtils.isFieldOf((Expression) null, "java.lang.String")).isFalse();
                assertThat(TypeUtils.isFieldOf((JavaType.Variable) null, "java.lang.String")).isFalse();
            })
          )
        );
    }

    private static List<Expression> initializers(J.CompilationUnit cu) {
        List<Expression> initializers = new ArrayList<>();
        new JavaIsoVisitor<List<Expression>>() {
            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, List<Expression> list) {
                if (variable.getInitializer() != null) {
                    list.add(variable.getInitializer());
                }
                return super.visitVariable(variable, list);
            }
        }.visit(cu, initializers);
        return initializers;
    }
}
