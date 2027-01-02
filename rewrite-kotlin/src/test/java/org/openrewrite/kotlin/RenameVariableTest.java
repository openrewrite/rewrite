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
package org.openrewrite.kotlin;

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.RenameVariable;
import org.openrewrite.java.trait.Scope;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.kotlin.Assertions.kotlin;
import static org.openrewrite.test.RewriteTest.toRecipe;

class RenameVariableTest implements RewriteTest {

    @Test
    void defaultValueReadsConstructorParameter() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new KotlinIsoVisitor<>() {
              @Override
              public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, ExecutionContext ctx) {
                  if ("renamed".equals(variable.getSimpleName()) && variable.getInitializer() != null) {
                      doAfterVisit(new RenameVariable<>(variable, "z"));
                  }
                  return super.visitVariable(variable, ctx);
              }
          })),
          kotlin(
            """
              val renamed = 1
              class A(renamed: Int, val y: Int = renamed)
              """,
            """
              val z = 1
              class A(renamed: Int, val y: Int = renamed)
              """
          )
        );
    }

    @Test
    void parameterCannotTakeNameLaterDefaultValueReads() {
        rewriteRun(
          kotlin(
            """
              val z = 1
              fun f(x: Int, y: Int = z) = x + y
              """,
            spec -> spec.afterRecipe(cu -> new KotlinIsoVisitor<Integer>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                    if ("x".equals(variable.getSimpleName())) {
                        assertThat(Scope.bindingOf(getCursor(), variable).orElseThrow().canRenameTo("z")).isFalse();
                    }
                    return super.visitVariable(variable, p);
                }
            }.visit(cu, 0))
          )
        );
    }
}
