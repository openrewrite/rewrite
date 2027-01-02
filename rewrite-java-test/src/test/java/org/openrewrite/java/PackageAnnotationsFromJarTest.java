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

import org.junit.jupiter.api.Test;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class PackageAnnotationsFromJarTest implements RewriteTest {

    @Test
    void nullMarkedPackageOfAJar() {
        rewriteRun(
          // junit-jupiter-api's package-info.class is annotated with JSpecify's @NullMarked
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("junit-jupiter-api", "jspecify")),
          java(
            """
              import org.junit.jupiter.api.Assertions;

              class A {
                  Assertions assertions;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.VariableDeclarations field = (J.VariableDeclarations) cu.getClasses().getFirst().getBody().getStatements().getFirst();
                JavaType.Package pkg = TypeUtils.asFullyQualified(field.getType()).getPackage();
                assertThat(pkg).isNotNull();
                assertThat(pkg.getFullyQualifiedName()).isEqualTo("org.junit.jupiter.api");
                assertThat(pkg.getAnnotations())
                  .extracting(JavaType.FullyQualified::getFullyQualifiedName)
                  .contains("org.jspecify.annotations.NullMarked");
            })
          )
        );
    }
}
