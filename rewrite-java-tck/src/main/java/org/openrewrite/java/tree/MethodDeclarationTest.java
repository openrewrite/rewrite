/*
 * Copyright 2020 the original author or authors.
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

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.Issue;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MinimumJava25;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

@SuppressWarnings({"NullableProblems", "SequencedCollectionMethodCanBeUsed"})
class MethodDeclarationTest implements RewriteTest {

    @Test
    void defaultValue() {
        rewriteRun(
          java(
            """
              public @interface A {
                  String foo() default "foo";
              }
              """
          )
        );
    }

    /**
     * Explicit receiver parameters, see <a href="https://docs.oracle.com/javase/specs/jls/se21/html/jls-8.html#jls-8.4.1">JLS §8.4.1</a>.
     */
    @Test
    void receiverParameter() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.*;
              class Outer {
                  @Target(ElementType.TYPE_USE)
                  @interface Ann {}

                  void foo(@Ann Outer this) {}
                  void bar(Outer this, int x) {}

                  class Inner {
                      Inner(@Ann Outer Outer.this) {}
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, Integer p) {
                    assertThat(method.getParameters().get(0)).isInstanceOf(J.VariableDeclarations.class);
                    assertThat(((J.VariableDeclarations) method.getParameters().get(0)).getVariables().get(0).getSimpleName())
                      .endsWith("this");
                    return method;
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void constructor() {
        rewriteRun(
          java(
            """
              public class A {
                  public A() { }
              }
              """
          )
        );
    }

    @Test
    void typeArguments() {
        rewriteRun(
          java(
            """
              class Test {
                  public <P, R> R foo(P p, String s, String... args) {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/8531")
    @Test
    void typeParametersDirectlyAfterModifier() {
        rewriteRun(
          java(
            """
              class Test {
                  public static<P, R> R foo(P p) {
                      return null;
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> assertModifiers(cu, J.Modifier.Type.Public, J.Modifier.Type.Static))
          )
        );
    }

    @Test
    void annotationDirectlyAfterModifier() {
        rewriteRun(
          java(
            """
              class Test {
                  public@Deprecated static <P> P foo(P p) {
                      return p;
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> assertModifiers(cu, J.Modifier.Type.Public, J.Modifier.Type.Static))
          )
        );
    }

    @Test
    void commentDirectlyAfterModifier() {
        rewriteRun(
          java(
            """
              class Test {
                  public/* one */static// two
                  int foo() {
                      return 1;
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> assertModifiers(cu, J.Modifier.Type.Public, J.Modifier.Type.Static))
          )
        );
    }

    @SuppressWarnings("SameParameterValue")
    private static void assertModifiers(J.CompilationUnit cu, J.Modifier.Type... expected) {
        J.MethodDeclaration method = (J.MethodDeclaration) cu.getClasses().get(0).getBody().getStatements().get(0);
        assertThat(method.getModifiers()).map(J.Modifier::getType).containsExactly(expected);
    }

    @Test
    void interfaceMethodDecl() {
        rewriteRun(
          java(
            """
              public interface A {
                  String getName() ;
              }
              """
          )
        );
    }

    @SuppressWarnings("RedundantThrows")
    @Test
    void methodThrows() {
        rewriteRun(
          java(
            """
              class Test {
                  public void foo()  throws Exception { }
              }
              """
          )
        );
    }

    @Test
    void nativeModifier() {
        rewriteRun(
          java(
            """
              class Test {
                  public native void foo();
              }
              """
          )
        );
    }

    @Test
    void methodWithSuffixMultiComment() {
        rewriteRun(
          java(
            """
              class Test {
                  public void foo() { }/*Comments*/
              }
              """
          )
        );
    }

    @SuppressWarnings("ConfusingMainMethod")
    @Issue("https://openjdk.org/jeps/512")
    @MinimumJava25
    @Nested
    class InstanceMainMethods implements RewriteTest {

        @Test
        void instanceMainMethodWithNoParameters() {
            rewriteRun(
              java(
                """
                  class HelloWorld {
                      void main() {
                          System.out.println("Hello, World!");
                      }
                  }
                  """
              )
            );
        }

        @Test
        void instanceMainMethodWithStringArrayParameter() {
            rewriteRun(
              java(
                """
                  class HelloWorld {
                      void main(String[] args) {
                          System.out.println("Hello, World!");
                      }
                  }
                  """
              )
            );
        }

        @Test
        void instanceMainMethodWithInstanceFields() {
            rewriteRun(
              java(
                """
                  class Counter {
                      private int count = 0;

                      void main() {
                          count++;
                          System.out.println("Count: " + count);
                      }
                  }
                  """
              )
            );
        }

        @Test
        void instanceMainMethodCallingInstanceMethods() {
            rewriteRun(
              java(
                """
                  class Greeter {
                      void main() {
                          greet("World");
                      }

                      void greet(String name) {
                          System.out.println("Hello, " + name + "!");
                      }
                  }
                  """
              )
            );
        }

        @Test
        void staticMainMethodStillSupported() {
            rewriteRun(
              java(
                """
                  class TraditionalMain {
                      public static void main(String[] args) {
                          System.out.println("Traditional main method");
                      }
                  }
                  """
              )
            );
        }
    }
}
