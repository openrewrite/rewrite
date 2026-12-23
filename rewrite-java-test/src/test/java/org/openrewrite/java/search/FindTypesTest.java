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
package org.openrewrite.java.search;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.Issue;
import org.openrewrite.java.table.TypeUses;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.xml.Assertions.jsp;
import static org.openrewrite.xml.Assertions.xml;

@SuppressWarnings("RedundantThrows")
class FindTypesTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new FindTypes("a.A1", false));
    }

    @Language("java")
    String a1 = """
      package a;
      public class A1 extends Exception {
          public static final String CONST = "const";
          public static void stat() {}
          public static class Inner {
              public static final String INNER_CONST = "innerConst";
          }
      }
      """;

    @DocumentExample
    @Test
    void simpleName() {
        rewriteRun(
          spec -> spec.dataTable(TypeUses.Row.class, rows -> assertThat(rows)
            .containsExactly(
              new TypeUses.Row("B.java", "A1", "a.A1")
            )),
          java(
            """
              import a.A1;
              public class B extends A1 {}
              """,
            """
              import a.A1;
              public class B extends /*~~>*/A1 {}
              """
          ),
          java(a1)
        );
    }

    @Test
    void fullyQualifiedParameterizedType() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("java.util.LinkedList", false))
            .dataTable(TypeUses.Row.class, rows -> assertThat(rows)
              .containsExactly(
                new TypeUses.Row("B.java", "java.util.LinkedList<String>", "java.util.LinkedList")
              )),
          java(
            """
              public class B {
                  java.util.LinkedList<String> x;
              }
              """,
            """
              public class B {
                  /*~~>*/java.util.LinkedList<String> x;
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1466")
    @Test
    void wildcard() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("java.io..*", false)),
          java(
            """
              import java.io.File;
              public class Test {
                  File file;
              }
              """,
            """
              import java.io.File;
              public class Test {
                  /*~~>*/File file;
              }
              """
          )
        );
    }

    @Test
    void fullyQualifiedName() {
        rewriteRun(
          java(
            "public class B extends a.A1 {}",
            "public class B extends /*~~>*/a.A1 {}"
          ),
          java(a1)
        );
    }

    @Test
    void annotation() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("A1", false)),
          java(
            "@A1 public class B {}",
            "@/*~~>*/A1 public class B {}"
          ),
          java("public @interface A1 {}")
        );
    }

    @Test
    void array() {
        rewriteRun(
          java(
            """
              import a.A1;
              public class B {
                 A1[] a = new A1[0];
              }
              """,
            """
              import a.A1;
              public class B {
                 /*~~>*/A1[] a = new /*~~>*/A1[0];
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void multiDimensionalArray() {
        rewriteRun(
          java(
            """
              import a.A1;
              public class B {
                 A1[][] a = new A1[0][0];
              }
              """,
            """
              import a.A1;
              public class B {
                 /*~~>*/A1[][] a = new /*~~>*/A1[0][0];
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void dataTable() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("java.util.Collection", true))
            .dataTable(TypeUses.Row.class, rows -> {
                assertThat(rows).hasSize(1);
                assertThat(rows.getFirst().getConcreteType()).isEqualTo("java.util.List");
                assertThat(rows.getFirst().getCode()).isEqualTo("List<String>");
            }),
          java(
            """
              import java.util.List;
              public class B {
                  List<String> l;
              }
              """,
            """
              import java.util.List;
              public class B {
                  /*~~>*/List<String> l;
              }
              """
          )
        );
    }

    @Test
    void classDecl() {
        rewriteRun(
          spec -> spec.recipes(
            new FindTypes("I1", false),
            new FindTypes("a.A1", false)
          ),
          java(
            """
              import a.A1;
              public class B extends A1 implements I1 {}
              """,
            """
              import a.A1;
              public class B extends /*~~>*/A1 implements /*~~>*/I1 {}
              """
          ),
          java(a1),
          java("public interface I1 {}")
        );
    }

    @Test
    void method() {
        rewriteRun(
          java(
            """
              import a.A1;
              public class B {
                 public A1 foo() throws A1 { return null; }
              }
              """,
            """
              import a.A1;
              public class B {
                 public /*~~>*/A1 foo() throws /*~~>*/A1 { return null; }
              }
              """
          ),
          java(a1)
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-maven-plugin/issues/165")
    @Test
    void methodWithParameterizedType() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("java.util.List", false)),
          java(
            """
              import java.util.List;
              public class B {
                 public List<String> foo() { return null; }
              }
              """,
            """
              import java.util.List;
              public class B {
                 public /*~~>*/List<String> foo() { return null; }
              }
              """
          )
        );
    }

    @Test
    void methodInvocationTypeParametersAndWildcard() {
        rewriteRun(
          java(
            """
              import a.A1;
              import java.util.List;
              public class B {
                 public <T extends A1> T generic(T n, List<? super A1> in) { return null; }
                 public void test() {
                     A1.stat();
                     this.<A1>generic(null, null);
                 }
              }
              """,
            """
              import a.A1;
              import java.util.List;
              public class B {
                 public <T extends /*~~>*/A1> T generic(T n, List<? super /*~~>*/A1> in) { return null; }
                 public void test() {
                     /*~~>*/A1.stat();
                     this.</*~~>*/A1>generic(null, null);
                 }
              }
              """
          ),
          java(a1)
        );
    }

    @SuppressWarnings({"EmptyTryBlock", "UnreachableCode"})
    @Test
    void multiCatch() {
        rewriteRun(
          java(
            """
              import a.A1;
              public class B {
                 public void test() {
                     try {}
                     catch(A1 | RuntimeException ignored) {}
                 }
              }
              """,
            """
              import a.A1;
              public class B {
                 public void test() {
                     try {}
                     catch(/*~~>*/A1 | RuntimeException ignored) {}
                 }
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void multiVariable() {
        rewriteRun(
          java(
            """
              import a.A1;
              public class B {
                 A1 f1, f2;
              }
              """,
            """
              import a.A1;
              public class B {
                 /*~~>*/A1 f1, f2;
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void newClass() {
        rewriteRun(
          java(
            """
              import a.A1;
              public class B {
                 A1 a = new A1();
              }
              """,
            """
              import a.A1;
              public class B {
                 /*~~>*/A1 a = new /*~~>*/A1();
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void parameterizedType() {
        rewriteRun(
          java(
            """
              import a.A1;
              import java.util.Map;
              public class B {
                 Map<A1, A1> m;
              }
              """,
            """
              import a.A1;
              import java.util.Map;
              public class B {
                 Map</*~~>*/A1, /*~~>*/A1> m;
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void assignableTypes() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("java.util.Collection", true)),
          java(
            """
              import java.util.List;
              public class B {
                 List<String> l;
              }
              """,
            """
              import java.util.List;
              public class B {
                 /*~~>*/List<String> l;
              }
              """
          )
        );
    }

    @SuppressWarnings("RedundantCast")
    @Test
    void typeCast() {
        rewriteRun(
          java(
            """
              import a.A1;
              public class B {
                 A1 a = (A1) null;
              }
              """,
            """
              import a.A1;
              public class B {
                 /*~~>*/A1 a = (/*~~>*/A1) null;
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void classReference() {
        rewriteRun(
          java(
            """
              import a.A1;
              class B {
                  Class<?> clazz = A1.class;
              }
              """,
            """
              import a.A1;
              class B {
                  Class<?> clazz = /*~~>*/A1.class;
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void staticFieldAccess() {
        rewriteRun(
          spec -> spec.dataTable(TypeUses.Row.class, rows -> assertThat(rows)
            .containsExactly(
              new TypeUses.Row("B.java", "A1", "a.A1")
            )),
          java(
            """
              import a.A1;
              class B {
                  String s = A1.CONST;
              }
              """,
            """
              import a.A1;
              class B {
                  String s = /*~~>*/A1.CONST;
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void staticFieldAccessOnNestedType() {
        rewriteRun(
          java(
            """
              import a.A1;
              class B {
                  String s = A1.Inner.INNER_CONST;
              }
              """,
            """
              import a.A1;
              class B {
                  String s = /*~~>*/A1.Inner.INNER_CONST;
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void enclosingTypeOfNestedTypeReference() {
        rewriteRun(
          java(
            """
              import a.A1;
              class B {
                  A1.Inner i;
              }
              """,
            """
              import a.A1;
              class B {
                  /*~~>*/A1.Inner i;
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void staticImportIsNotAReference() {
        rewriteRun(
          java(
            """
              import static a.A1.CONST;
              class B {
                  String s = CONST;
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void fullyQualifiedStaticFieldAccess() {
        rewriteRun(
          java(
            """
              class B {
                  String s = a.A1.CONST;
              }
              """,
            """
              class B {
                  String s = /*~~>*/a.A1.CONST;
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void staticFieldAccessOnDirectlyImportedNestedType() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("a.A1.Inner", false)),
          java(
            """
              import a.A1.Inner;
              class B {
                  String s = Inner.INNER_CONST;
              }
              """,
            """
              import a.A1.Inner;
              class B {
                  String s = /*~~>*/Inner.INNER_CONST;
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void staticMethodCalledThroughAVariableIsNoUseOfItsType() {
        rewriteRun(
          java(
            """
              import a.A1;
              class B {
                  void test(A1 a1) {
                      a1.stat();
                  }
              }
              """,
            """
              import a.A1;
              class B {
                  void test(/*~~>*/A1 a1) {
                      a1.stat();
                  }
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void variableNamedLikeItsType() {
        // `A1.CONST` resolves to the obscuring variable, not the type; the declarator name is matched by the
        // separate `visitIdentifier` path
        rewriteRun(
          java(
            """
              import a.A1;
              class B {
                  void test() {
                      A1 A1 = null;
                      String s = A1.CONST;
                  }
              }
              """,
            """
              import a.A1;
              class B {
                  void test() {
                      /*~~>*/A1 /*~~>*/A1 = null;
                      String s = A1.CONST;
                  }
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void fieldAccessOnVariableOfMatchingType() {
        rewriteRun(
          java(
            """
              import a.A1;
              class B {
                  void test(A1 a1) {
                      String s = a1.CONST;
                  }
              }
              """,
            """
              import a.A1;
              class B {
                  void test(/*~~>*/A1 a1) {
                      String s = a1.CONST;
                  }
              }
              """
          ),
          java(a1)
        );
    }

    @Test
    void springXml() {
        rewriteRun(
          xml(
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <beans xmlns="http://www.springframework.org/schema/beans"
                  xsi:schemaLocation="http://www.springframework.org/schema/beans http://www.springframework.org/schema/beans/spring-beans.xsd">
                <bean id="testBean" class="a.A1" scope="prototype">
                  <property name="age" value="10"/>
                  <property name="sibling">
                      <bean class="a.A1">
                          <property name="age" value="11" class="java.lang.Integer"/>
                          <property name="someName">
                              <value>a.A1</value>
                          </property>
                      </bean>
                  </property>
                </bean>
              </beans>
              """,
            """
              <?xml version="1.0" encoding="UTF-8"?>
              <beans xmlns="http://www.springframework.org/schema/beans"
                  xsi:schemaLocation="http://www.springframework.org/schema/beans http://www.springframework.org/schema/beans/spring-beans.xsd">
                <bean id="testBean" <!--~~>-->class="a.A1" scope="prototype">
                  <property name="age" value="10"/>
                  <property name="sibling">
                      <bean <!--~~>-->class="a.A1">
                          <property name="age" value="11" class="java.lang.Integer"/>
                          <property name="someName">
                              <!--~~>--><value>a.A1</value>
                          </property>
                      </bean>
                  </property>
                </bean>
              </beans>
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"a.b.Outer.Inner", "a.b.Outer$Inner"})
    void nestedType(String type) {
        rewriteRun(
          spec -> spec.recipe(new FindTypes(type, false)),
          java(
            """
              package a.b;
              public class Outer {
                  public static class Inner {}
              }
              """,
            SourceSpec::skip
          ),
          java(
            """
              import a.b.Outer;
              class Test {
                  Outer.Inner i;
              }
              """,
            """
              import a.b.Outer;
              class Test {
                  /*~~>*/Outer.Inner i;
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"a.b.Outer.Inner", "a.b.Outer$Inner"})
    void nestedTypeInSpringXml(String type) {
        rewriteRun(
          spec -> spec.recipe(new FindTypes(type, false)),
          xml(
            """
              <beans xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="www.springframework.org/schema/beans">
                <bean id="testBean" class="a.b.Outer$Inner"/>
              </beans>
              """,
            """
              <beans xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="www.springframework.org/schema/beans">
                <bean id="testBean" <!--~~>-->class="a.b.Outer$Inner"/>
              </beans>
              """
          )
        );
    }

    @Test
    void javadocComment() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("java.lang.String", true)),
          java(
            """
                    public class A {
                      /**
                        * JavaDoc comment with {{@link String#trim()}}
                        * JavaDoc comment with String#trim()
                        */
                      public static String replaceFoo(String string) {
                        return string.replaceAll("foo", "bar");
                      }
                    }
                    """,
            """
                    public class A {
                      /**
                        * JavaDoc comment with {{@link ~~>String#trim()}}
                        * JavaDoc comment with String#trim()
                        */
                      public static /*~~>*/String replaceFoo(/*~~>*/String string) {
                        return string.replaceAll("foo", "bar");
                      }
                    }
                    """
          )
        );
    }

    @Test
    void stringSupertypeWithStringLiteral() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("java.io.Serializable", true)),
          java(
            """
              class WelcomeController {
                  public String welcome() {
                      return "welcome";
                  }
              }
              """,
            """
              class WelcomeController {
                  public /*~~>*/String welcome() {
                      return "welcome";
                  }
              }
              """
          )
        );
    }

    @Test
    void jspImport() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("javax.servlet.http.HttpSession", false)),
          jsp(
            """
              <%@ page import="java.util.List, javax.servlet.http.HttpSession" %>
              <html></html>
              """,
            """
              <%@ page <!--~~>-->import="java.util.List, javax.servlet.http.HttpSession" %>
              <html></html>
              """
          )
        );
    }
}
