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
package org.openrewrite.java;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.java.marker.PackageType;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class PackageAnnotationTypeTest implements RewriteTest {

    @Test
    void packageAnnotationsOfADependency() {
        rewriteRun(
          // rewrite-core's org.openrewrite package-info is annotated with JSpecify's @NullMarked
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("rewrite-core", "jspecify")),
          java(
            """
              import org.openrewrite.Recipe;
              import org.openrewrite.Tree;
              import java.util.List;

              class A {
                  Tree tree;
                  Recipe recipe;
                  List<String> list;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType.Package pkg = fieldType(cu, 0).getPackage();
                assertThat(pkg).isNotNull();
                assertThat(pkg.getFullyQualifiedName()).isEqualTo("org.openrewrite");
                assertThat(pkg.getAnnotations())
                  .extracting(JavaType.FullyQualified::getFullyQualifiedName)
                  .contains("org.jspecify.annotations.NullMarked");

                // one instance per package
                assertThat(fieldType(cu, 1).getPackage()).isSameAs(pkg);
                // java.util declares no package annotations
                assertThat(fieldType(cu, 2).getPackage()).isNull();
            })
          )
        );
    }

    @Test
    void packageAnnotationsOfASource() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("jspecify")),
          java(
            """
              @NullMarked
              package com.example;

              import org.jspecify.annotations.NullMarked;
              """,
            spec -> spec.path("com/example/package-info.java")
          ),
          java(
            """
              package com.example;

              class A {
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType.Package pkg = TypeUtils.asFullyQualified(cu.getClasses().get(0).getType()).getPackage();
                assertThat(pkg).isNotNull();
                assertThat(pkg.getFullyQualifiedName()).isEqualTo("com.example");
                assertThat(pkg.getAnnotations())
                  .extracting(JavaType.FullyQualified::getFullyQualifiedName)
                  .containsExactly("org.jspecify.annotations.NullMarked");
            })
          )
        );
    }

    @Test
    void packageDeclarationCarriesPackageAnnotations() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("jspecify")),
          java(
            """
              @NullMarked
              package com.example;

              import org.jspecify.annotations.NullMarked;
              """,
            spec -> spec.path("com/example/package-info.java")
              .afterRecipe(cu -> assertThat(packageType(cu)).isNotNull())
          ),
          java(
            """
              package com.example;

              class A {
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType.Package pkg = packageType(cu);
                assertThat(pkg).isNotNull();
                assertThat(pkg.getAnnotations())
                  .extracting(JavaType.FullyQualified::getFullyQualifiedName)
                  .containsExactly("org.jspecify.annotations.NullMarked");
                // the same instance the package's class types carry
                assertThat(TypeUtils.asFullyQualified(cu.getClasses().get(0).getType()).getPackage()).isSameAs(pkg);
            })
          ),
          java(
            """
              package com.other;

              class B {
              }
              """,
            spec -> spec.afterRecipe(cu -> assertThat(packageType(cu)).isNull())
          )
        );
    }

    @Test
    void packageDeclarationCarriesAnnotationsOfADependencysPackageInfo() {
        rewriteRun(
          // a source in rewrite-core's @NullMarked org.openrewrite package, whose package-info is only in the jar
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("rewrite-core", "jspecify")),
          java(
            """
              package org.openrewrite;

              class A {
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType.Package pkg = packageType(cu);
                assertThat(pkg).isNotNull();
                assertThat(pkg.getAnnotations())
                  .extracting(JavaType.FullyQualified::getFullyQualifiedName)
                  .contains("org.jspecify.annotations.NullMarked");
            })
          )
        );
    }

    private static JavaType.@Nullable Package packageType(J.CompilationUnit cu) {
        assertThat(cu.getPackageDeclaration()).isNotNull();
        return PackageType.find(cu.getPackageDeclaration());
    }

    private static JavaType.FullyQualified fieldType(J.CompilationUnit cu, int index) {
        J.VariableDeclarations field = (J.VariableDeclarations) cu.getClasses().get(0).getBody().getStatements().get(index);
        JavaType.FullyQualified type = TypeUtils.asFullyQualified(field.getType());
        assertThat(type).isNotNull();
        return type;
    }
}
