/*
 * Copyright 2025 the original author or authors.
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
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.DocumentExample;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.java.internal.parser.TypeTable;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import javax.tools.ToolProvider;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.java.Assertions.java;

class InlineMethodCallsTest implements RewriteTest {

    @DocumentExample
    @Test
    void inlineMeSimple() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib deprecated()",
              "this.replacement()",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  public void deprecated() {}

                  public void replacement() {}

                  public static void usage(Lib lib) {
                      lib.deprecated();
                  }
              }
              """,
            """
              class Lib {
                  @Deprecated
                  public void deprecated() {}

                  public void replacement() {}

                  public static void usage(Lib lib) {
                      lib.replacement();
                  }
              }
              """
          )
        );
    }

    @Test
    void inlineMeNonStatic() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib deprecated()",
              "replacement()",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  public void deprecated() {}
                  public void replacement() {}

                  public void usage() {
                      deprecated();
                  }
              }
              """,
            """
              class Lib {
                  @Deprecated
                  public void deprecated() {}
                  public void replacement() {}

                  public void usage() {
                      replacement();
                  }
              }
              """
          )
        );
    }

    @Test
    void inlineMeChained() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib getDeadlineMillis()",
              "getDeadline().toMillis()",
              null,
              null,
              null)),
          java(
            """
              import java.time.Duration;

              class Lib {
                  private final Duration deadline;

                  public Duration getDeadline() {
                      return deadline;
                  }

                  @Deprecated
                  public long getDeadlineMillis() {
                      return getDeadline().toMillis();
                  }

                  long usage() {
                      return getDeadlineMillis();
                  }
              }
              """,
            """
              import java.time.Duration;

              class Lib {
                  private final Duration deadline;

                  public Duration getDeadline() {
                      return deadline;
                  }

                  @Deprecated
                  public long getDeadlineMillis() {
                      return getDeadline().toMillis();
                  }

                  long usage() {
                      return getDeadline().toMillis();
                  }
              }
              """
          )
        );
    }

    @Test
    void instanceMethodWithImports() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "MyClass setDeadline(long)",
              "this.setDeadline(Duration.ofMillis(millis))",
              Set.of("java.time.Duration"),
              null,
              null)),
          java(
            """
              class MyClass {
                  private java.time.Duration deadline;

                  public void setDeadline(java.time.Duration deadline) {
                      this.deadline = deadline;
                  }

                  @Deprecated
                  public void setDeadline(long millis) {
                      setDeadline(java.time.Duration.ofMillis(millis));
                  }

                  void usage() {
                      setDeadline(1000L);
                  }
              }
              """,
            """
              import java.time.Duration;

              class MyClass {
                  private Duration deadline;

                  public void setDeadline(Duration deadline) {
                      this.deadline = deadline;
                  }

                  @Deprecated
                  public void setDeadline(long millis) {
                      setDeadline(Duration.ofMillis(millis));
                  }

                  void usage() {
                      setDeadline(Duration.ofMillis(1000L));
                  }
              }
              """
          )
        );
    }

    @Test
    void staticMethodReplacement() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "com.google.frobber.Frobber create(String)",
              "Frobber.fromName(name)",
              Set.of("com.google.frobber.Frobber"),
              null,
              null)),
          java(
            """
              package com.google.frobber;

              class Frobber {

                  public static Frobber fromName(String name) {
                      return new Frobber();
                  }

                  @Deprecated
                  public static Frobber create(String name) {
                      return fromName(name);
                  }

                  void usage() {
                      Frobber f = Frobber.create("test");
                  }
              }
              """,
            """
              package com.google.frobber;

              class Frobber {

                  public static Frobber fromName(String name) {
                      return new Frobber();
                  }

                  @Deprecated
                  public static Frobber create(String name) {
                      return fromName(name);
                  }

                  void usage() {
                      Frobber f = Frobber.fromName("test");
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorToFactoryMethod() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "com.google.frobber.MyClass <constructor>()",
              "MyClass.create()",
              Set.of("com.google.frobber.MyClass"),
              null,
              null)),
          java(
            """
              package com.google.frobber;

              class MyClass {

                  @Deprecated
                  public MyClass() {
                  }

                  public static MyClass create() {
                      return new MyClass();
                  }

                  void usage() {
                      MyClass obj = new MyClass();
                  }
              }
              """,
            """
              package com.google.frobber;

              class MyClass {

                  @Deprecated
                  public MyClass() {
                  }

                  public static MyClass create() {
                      return new MyClass();
                  }

                  void usage() {
                      MyClass obj = MyClass.create();
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorAddLiteralString() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "MyClass <constructor>(String)",
              "new MyClass(one, \"two\")",
              null,
              null,
              null)),
          java(
            """
              class MyClass {
                  @Deprecated
                  public MyClass(String one) {
                      this("one", "two");
                  }

                  public MyClass(String one, String two) {
                  }

                  void usage() {
                      MyClass obj = new MyClass("one");
                  }
              }
              """,
            """
              class MyClass {
                  @Deprecated
                  public MyClass(String one) {
                      this("one", "two");
                  }

                  public MyClass(String one, String two) {
                  }

                  void usage() {
                      MyClass obj = new MyClass("one", "two");
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorAddLiteralNull() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "MyClass <constructor>(String)",
              "new MyClass(one, null)",
              null,
              null,
              null)),
          java(
            """
              class MyClass {
                  @Deprecated
                  public MyClass(String one) {
                      this("one", null);
                  }

                  public MyClass(String one, String two) {
                  }

                  void usage() {
                      MyClass obj = new MyClass("one");
                  }
              }
              """,
            """
              class MyClass {
                  @Deprecated
                  public MyClass(String one) {
                      this("one", null);
                  }

                  public MyClass(String one, String two) {
                  }

                  void usage() {
                      MyClass obj = new MyClass("one", null);
                  }
              }
              """
          )
        );
    }

    @Test
    void multipleParameters() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Calculator compute(int, int, int)",
              "this.addAndMultiply(x, y, z)",
              null,
              null,
              null)),
          java(
            """
              class Calculator {

                  public int addAndMultiply(int a, int b, int c) {
                      return (a + b) * c;
                  }

                  @Deprecated
                  public int compute(int x, int y, int z) {
                      return addAndMultiply(x, y, z);
                  }

                  void foo(Calculator calc) {
                      int result = calc.compute(1, 2, 3);
                  }
              }
              """,
            """
              class Calculator {

                  public int addAndMultiply(int a, int b, int c) {
                      return (a + b) * c;
                  }

                  @Deprecated
                  public int compute(int x, int y, int z) {
                      return addAndMultiply(x, y, z);
                  }

                  void foo(Calculator calc) {
                      int result = calc.addAndMultiply(1, 2, 3);
                  }
              }
              """
          )
        );
    }

    @Test
    void nestedMethodCalls() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Builder configure(String, int)",
              "this.withName(name).withAge(age)",
              null,
              null,
              null)),
          java(
            """
              class Builder {

                  public Builder withName(String name) {
                      return this;
                  }

                  public Builder withAge(int age) {
                      return this;
                  }

                  @Deprecated
                  public Builder configure(String name, int age) {
                      return withName(name).withAge(age);
                  }

                  void foo(Builder builder) {
                      builder.configure("John", 30);
                  }
              }
              """,
            """
              class Builder {

                  public Builder withName(String name) {
                      return this;
                  }

                  public Builder withAge(int age) {
                      return this;
                  }

                  @Deprecated
                  public Builder configure(String name, int age) {
                      return withName(name).withAge(age);
                  }

                  void foo(Builder builder) {
                      builder.withName("John").withAge(30);
                  }
              }
              """
          )
        );
    }

    @Test
    void preserveSelectWhenReplacementIsBareMethodCall() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib getTotalHits()",
              "getTotalHitsCount()",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  public int getTotalHits() {
                      return getTotalHitsCount();
                  }

                  public int getTotalHitsCount() {
                      return 0;
                  }

                  static int usage(Lib lib) {
                      return lib.getTotalHits();
                  }
              }
              """,
            """
              class Lib {
                  @Deprecated
                  public int getTotalHits() {
                      return getTotalHitsCount();
                  }

                  public int getTotalHitsCount() {
                      return 0;
                  }

                  static int usage(Lib lib) {
                      return lib.getTotalHitsCount();
                  }
              }
              """
          )
        );
    }

    @Test
    void sameArgumentUsedTwice() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "MathUtils doubleAndSquare(int)",
              "square(x + x)",
              null,
              null,
              null)),
          java(
            """
              class MathUtils {

                  public int square(int n) {
                      return n * n;
                  }

                  @Deprecated
                  public int doubleAndSquare(int x) {
                      return square(x + x);
                  }

                  void usage() {
                      int result = doubleAndSquare(5);
                  }
              }
              """,
            """
              class MathUtils {

                  public int square(int n) {
                      return n * n;
                  }

                  @Deprecated
                  public int doubleAndSquare(int x) {
                      return square(x + x);
                  }

                  void usage() {
                      int result = square(5 + 5);
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorKeepsDiamond() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Box <constructor>(java.lang.String)",
              "this(label, 0)",
              null,
              null,
              null)),
          java(
            """
              class Box<T> {
                  public Box(String label, int size) {
                  }

                  @Deprecated
                  public Box(String label) {
                      this(label, 0);
                  }

                  static Box<Integer> usage() {
                      return new Box<>("x");
                  }
              }
              """,
            """
              class Box<T> {
                  public Box(String label, int size) {
                  }

                  @Deprecated
                  public Box(String label) {
                      this(label, 0);
                  }

                  static Box<Integer> usage() {
                      return new Box<>("x", 0);
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorKeepsImportOfConstructedClass() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "com.lib.Old <constructor>(java.lang.String)",
              "this(a, null)",
              null,
              null,
              null)),
          java(
            """
              package com.lib;

              public class Old {
                  public Old(String a, String b) {
                  }

                  @Deprecated
                  public Old(String a) {
                      this(a, null);
                  }
              }
              """
          ),
          java(
            """
              import com.lib.Old;

              class Usage {
                  Object usage() {
                      return new Old("x");
                  }
              }
              """,
            """
              import com.lib.Old;

              class Usage {
                  Object usage() {
                      return new Old("x", null);
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorNeedsNoImportOfConstructedClass() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "java.util.ArrayList <constructor>(int)",
            "this()",
            null,
            null,
            null)),
          java(
            """
              import java.util.ArrayList;
              import java.util.List;

              class Test {
                  List<String> list() {
                      return new ArrayList<>(10);
                  }
              }
              """,
            """
              import java.util.ArrayList;
              import java.util.List;

              class Test {
                  List<String> list() {
                      return new ArrayList<>();
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorOfNestedClassNeedsNoImportOfOuterClass() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "java.util.AbstractMap$SimpleEntry <constructor>(java.util.Map$Entry)",
            "this(\"key\", \"value\")",
            null,
            null,
            null)),
          java(
            """
              import java.util.AbstractMap;
              import java.util.Map;

              class Test {
                  Map.Entry<String, String> entry(Map.Entry<String, String> other) {
                      return new AbstractMap.SimpleEntry<>(other);
                  }
              }
              """,
            """
              import java.util.AbstractMap;
              import java.util.Map;

              class Test {
                  Map.Entry<String, String> entry(Map.Entry<String, String> other) {
                      return new AbstractMap.SimpleEntry<>("key", "value");
                  }
              }
              """
          )
        );
    }

    @Test
    void fullyQualifiedConstructorStaysFullyQualified() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "java.util.ArrayList <constructor>(int)",
            "this()",
            null,
            null,
            null)),
          java(
            """
              class Test {
                  Object list() {
                      return new java.util.ArrayList<String>(10);
                  }
              }
              """,
            """
              class Test {
                  Object list() {
                      return new java.util.ArrayList<String>();
                  }
              }
              """
          )
        );
    }

    @Test
    void parameterNameInStringLiteralNotReplaced() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String)",
              "replacement(name, \"name\")",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      replacement(name, "name");
                  }

                  void usage() {
                      old("x");
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      replacement(name, "name");
                  }

                  void usage() {
                      replacement("x", "name");
                  }
              }
              """
          )
        );
    }

    @Test
    void thisInStringLiteralNotReplaced() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String)",
              "this.replacement(name, \"this one\")",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      this.replacement(name, "this one");
                  }

                  static void usage(Lib lib) {
                      lib.old("x");
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      this.replacement(name, "this one");
                  }

                  static void usage(Lib lib) {
                      lib.replacement("x", "this one");
                  }
              }
              """
          )
        );
    }

    @Test
    void declaredPlaceholderReusedByLaterReference() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String)",
              "replacement(#{name:any(java.lang.String)}, name)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      replacement(name, name);
                  }

                  void usage() {
                      old("x");
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      replacement(name, name);
                  }

                  void usage() {
                      replacement("x", "x");
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorDelegationViaThis() {
        rewriteRun(
          spec -> spec.recipes(
            new InlineMethodCalls(
              "com.lib.Visitor <constructor>(java.lang.String, java.lang.Object)",
              "this(style, null, null, stopAfter)",
              Set.of("com.lib.Visitor"),
              null,
              null),
            new InlineMethodCalls(
              "com.lib.Visitor <constructor>(java.lang.String, java.lang.Integer, java.lang.Integer, java.lang.Object)",
              "this(style, initPad, iterPad, Locale.getDefault(), stopAfter)",
              Set.of("com.lib.Visitor", "java.util.Locale"),
              null,
              null)),
          java(
            """
              package com.lib;

              import java.util.Locale;

              public class Visitor {
                  @Deprecated
                  public Visitor(String style, Object stopAfter) {
                      this(style, null, null, stopAfter);
                  }

                  @Deprecated
                  public Visitor(String style, Integer initPad, Integer iterPad, Object stopAfter) {
                      this(style, initPad, iterPad, Locale.getDefault(), stopAfter);
                  }

                  public Visitor(String style, Integer initPad, Integer iterPad, Locale locale, Object stopAfter) {
                  }
              }
              """,
            """
              package com.lib;

              import java.util.Locale;

              public class Visitor {
                  @Deprecated
                  public Visitor(String style, Object stopAfter) {
                      this(style, null, null, Locale.getDefault(), stopAfter);
                  }

                  @Deprecated
                  public Visitor(String style, Integer initPad, Integer iterPad, Object stopAfter) {
                      this(style, initPad, iterPad, Locale.getDefault(), stopAfter);
                  }

                  public Visitor(String style, Integer initPad, Integer iterPad, Locale locale, Object stopAfter) {
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorKeepsTypesWithIncompleteClasspath(@TempDir Path tempDir) throws Exception {
        String element = """
          package com.other;

          public class Element {
          }
          """;
        String service = """
          package com.lib;

          import com.other.Element;

          import java.util.Collections;
          import java.util.List;

          public class Service {
              public Service(String name, List<Element> elements) {
              }

              @Deprecated
              public Service(String name) {
                  this(name, Collections.emptyList());
              }
          }
          """;
        Path resources = typeTableWithoutElement(tempDir, element, service);
        JavaParserExecutionContextView ctx = JavaParserExecutionContextView.view(new InMemoryExecutionContext());
        ctx.setParserClasspathDownloadTarget(tempDir.resolve("extracted").toFile());

        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{resources.toUri().toURL()}, original)) {
            Thread.currentThread().setContextClassLoader(loader);
            rewriteRun(
              spec -> spec.recipe(new InlineMethodCalls(
                  "com.lib.Service <constructor>(java.lang.String)",
                  "this(name, List.of())",
                  Set.of("com.lib.Service", "java.util.List"),
                  null,
                  Set.of("inline-incomplete-service-")))
                .executionContext(ctx),
              java(element),
              java(service),
              java(
                """
                  import com.lib.Service;

                  class Usage {
                      Object usage() {
                          return new Service("x");
                      }
                  }
                  """,
                """
                  import com.lib.Service;

                  import java.util.List;

                  class Usage {
                      Object usage() {
                          return new Service("x", List.of());
                      }
                  }
                  """
              )
            );
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    private static Path typeTableWithoutElement(Path tempDir, String element, String service) throws Exception {
        Path elementSource = Files.writeString(tempDir.resolve("Element.java"), element);
        Path serviceSource = Files.writeString(tempDir.resolve("Service.java"), service);
        Path classes = Files.createDirectories(tempDir.resolve("classes"));
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null,
          "-d", classes.toString(), elementSource.toString(), serviceSource.toString())).isZero();

        Path jar = tempDir.resolve("service.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("com/lib/Service.class"));
            out.write(Files.readAllBytes(classes.resolve("com/lib/Service.class")));
            out.closeEntry();
        }

        Path resources = tempDir.resolve("resources");
        Path table = resources.resolve(TypeTable.DEFAULT_RESOURCE_PATH);
        Files.createDirectories(table.getParent());
        try (TypeTable.Writer writer = TypeTable.newWriter(Files.newOutputStream(table))) {
            writer.jar("com.lib", "inline-incomplete-service", "1.0").write(jar);
        }
        return resources;
    }

    @Test
    void callMatchingSeveralOverloadsStaysUntyped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "com.lib.Old <constructor>(java.lang.String)",
              "this(a, null)",
              null,
              null,
              null))
            .recipeQualityValidation(RecipeQualityValidation.builder().types(TypeValidation.builder().constructorInvocations(false).build()).build()),
          java(
            """
              package com.lib;

              public class Old {
                  public Old(String a, String b) {
                  }

                  public Old(String a, Integer b) {
                  }

                  @Deprecated
                  public Old(String a) {
                  }
              }
              """
          ),
          java(
            """
              import com.lib.Old;

              class Usage {
                  Object usage() {
                      return new Old("x");
                  }
              }
              """,
            """
              import com.lib.Old;

              class Usage {
                  Object usage() {
                      return new Old("x", null);
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.NewClass visitNewClass(J.NewClass newClass, Integer p) {
                    assertThat(newClass.getConstructorType()).isNull();
                    return newClass;
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void importOfTypeMissingFromClasspath() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "com.lib.Old <constructor>(java.lang.String)",
              "this(a, Kind.NONE)",
              Set.of("com.lib.kind.Kind"),
              null,
              null))
            // Without `classpathFromResources` holding `com.lib.kind.Kind`, the template can not attribute it
            .recipeQualityValidation(RecipeQualityValidation.builder().types(TypeValidation.none()).build()),
          java(
            """
              package com.lib.kind;

              public enum Kind {
                  NONE
              }
              """
          ),
          java(
            """
              package com.lib;

              import com.lib.kind.Kind;

              public class Old {
                  public Old(String a, Kind b) {
                  }

                  @Deprecated
                  public Old(String a) {
                  }
              }
              """
          ),
          java(
            """
              import com.lib.Old;

              class Usage {
                  Object usage() {
                      return new Old("x");
                  }
              }
              """,
            """
              import com.lib.Old;
              import com.lib.kind.Kind;

              class Usage {
                  Object usage() {
                      return new Old("x", Kind.NONE);
                  }
              }
              """
          )
        );
    }

    @Test
    void placeholderWithoutArgumentFailsWithItsName() {
        assertThatThrownBy(() -> rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String)",
              "replacement(#{label:any(java.lang.String)}, name)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      replacement(name, name);
                  }

                  void usage() {
                      old("x");
                  }
              }
              """
          )
        )).hasStackTraceContaining("Placeholder `label` in replacement");
    }

    @Test
    void varargsWithSeveralArguments() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old("x", "y", "z");
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      replacement("x", "y", "z");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsWithoutVarargsArguments() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String, java.lang.String...)",
              "replacement(a, rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String a, String... values) {
                  }

                  @Deprecated
                  void old(String a, String... rest) {
                      replacement(a, rest);
                  }

                  void usage() {
                      old("x");
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String a, String... values) {
                  }

                  @Deprecated
                  void old(String a, String... rest) {
                      replacement(a, rest);
                  }

                  void usage() {
                      replacement("x");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsWithoutAnyArguments() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old();
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      replacement();
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsFollowedByAnotherArgumentIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest, \"end\")",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(Object... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest, "end");
                  }

                  void usage() {
                      old("x", "y");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsWithArrayPassedDirectly() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old(new String[]{"x"});
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      replacement(new String[]{"x"});
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsUsedOutsideArgumentListIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest.length)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(int count) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest.length);
                  }

                  void usage() {
                      old("x", "y");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsInParenthesesIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement((rest))",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement((rest));
                  }

                  void usage() {
                      old("x", "y");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsIntoArrayParameterIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "Arrays.stream(rest)",
              Set.of("java.util.Arrays"),
              null,
              null)),
          java(
            """
              import java.util.Arrays;
              import java.util.stream.Stream;

              class Lib {
                  @Deprecated
                  Stream<String> old(String... rest) {
                      return Arrays.stream(rest);
                  }

                  void usage() {
                      old("x", "y");
                  }
              }
              """
          )
        );
    }

    @Test
    void noVarargsIntoArrayParameterIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "Arrays.stream(rest)",
              Set.of("java.util.Arrays"),
              null,
              null)),
          java(
            """
              import java.util.Arrays;
              import java.util.stream.Stream;

              class Lib {
                  @Deprecated
                  Stream<String> old(String... rest) {
                      return Arrays.stream(rest);
                  }

                  void usage() {
                      old();
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsResolvingToOtherVarargsOverloadIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.Object...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(Object... values) {
                  }

                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(Object... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old("x", "y");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsResolvingToFixedArityOverloadIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String value) {
                  }

                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old("x");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsResolvingToSameOverloadIsInlined() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.Object...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(Object... values) {
                  }

                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(Object... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old(1, 2);
                  }
              }
              """,
            """
              class Lib {
                  void replacement(Object... values) {
                  }

                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(Object... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      replacement(1, 2);
                  }
              }
              """
          )
        );
    }

    @Test
    void noVarargsWithVarargsCallAsOtherArgumentResolvingToFixedArityOverloadIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.util.List, java.lang.Object...)",
              "replacement(l, rest)",
              null,
              null,
              null)),
          java(
            """
              import java.util.Arrays;
              import java.util.List;

              class Lib {
                  void replacement(List<?> l) {
                  }

                  void replacement(List<?> l, Object... values) {
                  }

                  @Deprecated
                  void old(List<?> l, Object... rest) {
                      replacement(l, rest);
                  }

                  void usage() {
                      old(Arrays.asList());
                  }
              }
              """
          )
        );
    }

    @Test
    void singleVarargsElementPassedAsArrayIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.io.Serializable...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              import java.io.Serializable;

              class Lib {
                  void replacement(Object... values) {
                  }

                  @Deprecated
                  void old(Serializable... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old(new Object[]{"x"});
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsAsParenthesizedLambdaBodyIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.Object...)",
              "replacement(() -> (rest))",
              null,
              null,
              null)),
          java(
            """
              import java.util.function.Supplier;

              class Lib {
                  void replacement(Supplier<Object[]> values) {
                  }

                  @Deprecated
                  void old(Object... rest) {
                      replacement(() -> (rest));
                  }

                  void usage() {
                      old(1, 2);
                  }
              }
              """
          )
        );
    }

    @Test
    void multiLineLambdaArgumentKeepsItsFormatting() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(..)",
              "replacement(r, 1)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static void replacement(Runnable r, int i) {}

                  @Deprecated
                  static void old(Runnable r) {}

                  void usage() {
                      old(() -> {
                            System.out.println("a");
                              System.out.println( "b" );
                      });
                  }
              }
              """,
            """
              class Lib {
                  static void replacement(Runnable r, int i) {}

                  @Deprecated
                  static void old(Runnable r) {}

                  void usage() {
                      replacement(() -> {
                            System.out.println("a");
                              System.out.println( "b" );
                      }, 1);
                  }
              }
              """
          )
        );
    }

    @Test
    void wrappedArgumentKeepsItsFormatting() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(..)",
              "replacement(s)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static void replacement(String s) {}

                  @Deprecated
                  static void old(String s) {}

                  void usage() {
                      old(new StringBuilder()
                              .append("a")
                                .append( "b" )
                              .toString());
                  }
              }
              """,
            """
              class Lib {
                  static void replacement(String s) {}

                  @Deprecated
                  static void old(String s) {}

                  void usage() {
                      replacement(new StringBuilder()
                              .append("a")
                                .append( "b" )
                              .toString());
                  }
              }
              """
          )
        );
    }

    @Test
    void callInFluentChainKeepsChainWrapped() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old()",
              "this.replacement()",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  Lib replacement() { return this; }

                  @Deprecated
                  Lib old() { return this; }

                  Lib other() { return this; }

                  void usage(Lib lib) {
                      lib
                          .other()
                          .old()
                          .other();
                  }
              }
              """,
            """
              class Lib {
                  Lib replacement() { return this; }

                  @Deprecated
                  Lib old() { return this; }

                  Lib other() { return this; }

                  void usage(Lib lib) {
                      lib
                          .other()
                          .replacement()
                          .other();
                  }
              }
              """
          )
        );
    }

    @Test
    void argumentMovedOntoCallLineIsReindented() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(..)",
              "replacement(r, s)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static void replacement(Runnable r, String s) {}

                  @Deprecated
                  static void old(String s, Runnable r) {}

                  void usage() {
                      old("x",
                              () -> {
                                  System.out.println("a");
                              });
                  }
              }
              """,
            """
              class Lib {
                  static void replacement(Runnable r, String s) {}

                  @Deprecated
                  static void old(String s, Runnable r) {}

                  void usage() {
                      replacement(() -> {
                          System.out.println("a");
                      }, "x");
                  }
              }
              """
          )
        );
    }

    @Test
    void argumentUsedTwiceIsFormattedAlike() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(..)",
              "replacement(r, r)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static void replacement(Runnable r, Runnable s) {}

                  @Deprecated
                  static void old(Runnable r) {}

                  void usage() {
                      old(() -> {
                            System.out.println("a");
                      });
                  }
              }
              """,
            """
              class Lib {
                  static void replacement(Runnable r, Runnable s) {}

                  @Deprecated
                  static void old(Runnable r) {}

                  void usage() {
                      replacement(() -> {
                          System.out.println("a");
                      }, () -> {
                          System.out.println("a");
                      });
                  }
              }
              """
          )
        );
    }

    @Test
    void instanceNameOfMethod() {
        assertThat(instanceName("com.google.common.base.Preconditions checkNotNull(java.lang.Object, java.lang.String[])"))
          .isEqualTo("Inline method calls to `Preconditions#checkNotNull(Object, String[])`");
    }

    @Test
    void instanceNameOfConstructor() {
        assertThat(instanceName("org.openrewrite.java.tree.J$MethodDeclaration <constructor>(java.util.UUID, org.openrewrite.java.tree.J$Block)"))
          .isEqualTo("Inline method calls to `new J.MethodDeclaration(UUID, J.Block)`");
    }

    @Test
    void instanceNameOfWildcardPattern() {
        assertThat(instanceName("com.example..* foo(..)"))
          .isEqualTo("Inline method calls to `com.example..*#foo(..)`");
    }

    private static String instanceName(String methodPattern) {
        return new InlineMethodCalls(methodPattern, "bar()", null, null, null).getInstanceName();
    }
}
