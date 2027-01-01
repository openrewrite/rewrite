/*
 * Copyright 2021 the original author or authors.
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

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junitpioneer.jupiter.ExpectedToFail;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class NoStaticImportTest implements RewriteTest {

    @DocumentExample
    @Test
    void replaceWithNoStaticImports() {
        rewriteRun(
          spec -> spec.recipe(new NoStaticImport("java.util.Collections emptyList()")),
          java(
            """
              import static java.util.Collections.emptyList;
              class Test {
                  void test() {
                      Object o = emptyList();
                  }
              }
              """,
            """
              import java.util.Collections;

              class Test {
                  void test() {
                      Object o = Collections.emptyList();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepCallWhereTheDeclaringTypeIsNotAccessible() {
        rewriteRun(
          spec -> spec.recipe(new NoStaticImport("a.Hidden *()")),
          java(
            """
              package a;

              class Hidden {
                  public static int count() { return 1; }
              }
              """
          ),
          java("package a; public class Middle extends Hidden { }"),
          java("package a; public class Open extends Middle { }"),
          java(
            """
              package b;

              import a.Open;

              class Other extends Open {
                  int n = count();
              }
              """
          ),
          java(
            """
              package a;

              class Same extends Open {
                  int n = count();
              }
              """,
            """
              package a;

              class Same extends Open {
                  int n = Hidden.count();
              }
              """
          )
        );
    }

    @Test
    void methodOfNestedType() {
        rewriteRun(
          spec -> spec.recipe(new NoStaticImport("java.util.Map.Entry comparingByKey()"))
            // The recipe changes the unqualified spelling only
            .recipeQualityValidation(RecipeQualityValidation.builder().matchByTypeNotName(false).build()),
          java(
            """
              import java.util.Comparator;
              import java.util.Map;

              import static java.util.Map.Entry.comparingByKey;

              class Test {
                  Comparator<Map.Entry<String, String>> c = comparingByKey();
              }
              """,
            """
              import java.util.Comparator;
              import java.util.Map.Entry;

              class Test {
                  Comparator<Entry<String, String>> c = Entry.comparingByKey();
              }
              """
          )
        );
    }

    @Test
    void keepImportThatAFieldOrTypeNeeds() {
        rewriteRun(
          spec -> spec.recipe(new NoStaticImport("a.Lib *()")),
          java(
            """
              package a;

              public class Lib {
                  public static int count = 9;
                  public static int count() { return 1; }
                  public static int kind() { return 3; }
                  public static class kind { public static int k = 4; }
              }
              """
          ),
          java(
            """
              import static a.Lib.count;
              import static a.Lib.kind;

              class Test {
                  int n = count() + count;
                  int o = kind() + kind.k;
              }
              """,
            """
              import a.Lib;

              import static a.Lib.count;
              import static a.Lib.kind;

              class Test {
                  int n = Lib.count() + count;
                  int o = Lib.kind() + kind.k;
              }
              """
          ),
          java(
            """
              import static a.Lib.count;

              class QualifiedField {
                  int n = count() + a.Lib.count;
              }
              """,
            """
              import a.Lib;

              class QualifiedField {
                  int n = Lib.count() + Lib.count;
              }
              """
          )
        );
    }

    @Test
    void removeLocalImports() {
        rewriteRun(
          spec -> spec.recipe(new NoStaticImport("*..* *(..)")),
          java(
            """
              package org.openrewrite.java;

              import static org.openrewrite.java.TestNoStaticImport.method0;

              public class TestNoStaticImport {

                  public static void method0() {
                  }

                  public static void method1() {
                      method0();
                  }
              }
              """,
            """
              package org.openrewrite.java;

              public class TestNoStaticImport {

                  public static void method0() {
                  }

                  public static void method1() {
                      method0();
                  }
              }
              """
          )
        );
    }

    @Nested
    class Retain {

        public static final NoStaticImport NO_STATIC_IMPORT = new NoStaticImport("*..* *(..)");

        @Test
        void getClassCallsNotChanged() {
            rewriteRun(
              spec -> spec.recipe(NO_STATIC_IMPORT),
              java(
                    """
                package org.openrewrite.java;

                public class TestNoStaticImport0 {
                }

                public class TestNoStaticImport1 extends TestNoStaticImport0 {

                  public void method(Object obj) {
                    if (getClass() != obj.getClass()) {
                    }
                  }
                }
                """
              ));
        }

        @Test
        void interfaceDefaultMethodNotUpdated() {
            rewriteRun(
              spec -> spec.recipe(NO_STATIC_IMPORT),
              java(
                    """
                package org.springframework.data.domain;

                public interface Window {
                    default boolean isLast() {
                        return !hasNext();
                    }

                    boolean hasNext();
                }
                """
              ));
        }

        @Test
        void methodFromSuperClassNotUpdated() {
            rewriteRun(
              spec -> spec.recipe(NO_STATIC_IMPORT),
              java(
                    """
                package org.example;

                public abstract class AbstractClass {
                    public static boolean foo() {
                        return false;
                    }
                }
                """
              ),
              java(
                    """
                package org.example;

                public class SomeWindow extends AbstractClass {
                    boolean bar() {
                        return foo();
                    }
                }
                """
              ));
        }

        @Test
        void verifyInnerCallsAreNotUpdated() {
            rewriteRun(
              spec -> spec.recipe(NO_STATIC_IMPORT),
              java(
                    """
                package org.openrewrite.java;

                public class TestNoStaticImport {

                    public static void method0() {
                    }

                    public static void method1() {
                        method0();
                    }
                }
                """
              ));
        }

        @Test
        void superCallsNotChanged() {
            rewriteRun(
              spec -> spec.recipe(NO_STATIC_IMPORT),
              java(
                    """
                package org.openrewrite.java;

                public class TestNoStaticImport {

                    public TestNoStaticImport() {
                        super();
                    }
                }
                """
              ));
        }

        @Test
        void innerClassCallingOuterClassMethod() {
            rewriteRun(
              spec -> spec.recipe(NO_STATIC_IMPORT),
              java(
                    """
                package org.openrewrite.java;

                public class TestNoStaticImport {
                    public static void method0() {
                    }

                    public class InnerClass {
                        public void method1() {
                            method0();
                        }
                    }
                }
                """
              ));
        }

        @Test
        void staticInnerClassCallingOuterClassMethod() {
            rewriteRun(
              spec -> spec.recipe(NO_STATIC_IMPORT),
              java(
                    """
                package org.openrewrite.java;

                public class TestNoStaticImport {
                    public static void method0() {
                    }

                    public static class InnerClass {
                        public void method1() {
                            method0();
                        }
                    }
                }
                """
              ));
        }

        @Test
        void outerClassCallingInnerClassMethod() {
            rewriteRun(
              spec -> spec.recipe(NO_STATIC_IMPORT),
              java(
                    """
                package org.openrewrite.java;

                class TestNoStaticImport {
                    public static void method0() {
                        InnerClass.method1();
                    }

                    public class InnerClass {
                        public static void method1() {
                        }
                    }
                }
                """
              ));
        }

        @Test
        void runnableCallingOuterMethod() {
            rewriteRun(
              spec -> spec.recipe(NO_STATIC_IMPORT),
              java(
                    """
                package org.openrewrite.java;

                public class TestNoStaticImport {
                    public static void method0() {
                    }

                    public void run() {
                        new Runnable() {
                            @Override
                            public void run() {
                                method0();
                            }
                        }.run();
                    }
                }
                """
              ));
        }

        @Test
        void inheritedInstanceMethodsNotChanged() {
            rewriteRun(
              spec -> spec.recipe(NO_STATIC_IMPORT),
              java("package a; public class Base { protected int count() { return 1; } }"),
              java("package a; public class Middle extends Base {}"),
              java(
                """
                import a.Middle;

                class Test extends Middle {
                    int n = count();
                }
                """
              ),
              java(
                """
                import a.Base;

                class Outer extends Base {
                    class Inner {
                        int n = count();
                    }
                }
                """
              ));
        }

        @ExpectedToFail("static import not yet replaced with Nested.foo()")
        @Test
        void localImport() {
            rewriteRun(
              spec -> spec.recipe(NO_STATIC_IMPORT),
              java(
                    """
                package org.openrewrite.java;

                import static org.openrewrite.test.Test.Nested.foo;

                public class Test {
                    public static void m() {
                        foo();
                    }

                    public static class Nested {
                        public static void foo() {
                        }
                    }
                }
                """,
                    """
                package org.openrewrite.java;

                public class Test {
                    public static void m() {
                        Nested.foo();
                    }

                    public static class Nested {
                        public static void foo() {
                        }
                    }
                }
                """
              ));
        }
    }

    @Test
    void methodOfNestedTypeInTheSamePackage() {
        rewriteRun(
          spec -> spec.recipe(new NoStaticImport("p.Outer.Nested from()")),
          java(
            """
              package p;
              public class Outer {
                  public static class Nested {
                      public static Nested from() {
                          return new Nested();
                      }
                  }
              }
              """
          ),
          java(
            """
              package p;
              import static p.Outer.Nested.from;
              class Test {
                  Object o = from();
              }
              """,
            """
              package p;
              class Test {
                  Object o = Outer.Nested.from();
              }
              """
          )
        );
    }
}
