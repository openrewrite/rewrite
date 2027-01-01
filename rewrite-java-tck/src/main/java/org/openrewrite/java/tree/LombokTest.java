/*
 * Copyright 2024 the original author or authors.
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.SourceFile;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.MinimumJava11;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.util.stream.Collectors.toList;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.CollectionAssert.assertThatCollection;
import static org.openrewrite.java.Assertions.java;

@SuppressWarnings({"CaughtExceptionImmediatelyRethrown", "LombokGetterMayBeUsed", "LombokSetterMayBeUsed", "DefaultAnnotationParam", "NotNullFieldNotInitialized", "ProtectedMemberInFinalClass", "WriteOnlyObject", "ConcatenationWithEmptyString"})
class LombokTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.parser(JavaParser.fromJavaVersion().classpath("lombok"));
    }

    @Test
    void lombokRunsOnEveryParseOfAParserThatIsReset() {
        JavaParser parser = JavaParser.fromJavaVersion().classpath("lombok").build();
        for (String name : Arrays.asList("First", "Second")) {
            parser.reset();
            List<SourceFile> parsed = parser.parse(new InMemoryExecutionContext(t -> {
                  throw new AssertionError(t);
              }), String.format("""
                import lombok.Getter;
                class %s {
                    @Getter String name;
                    String nameOf() {
                        return getName();
                    }
                }
                """, name))
              .collect(toList());
            J.CompilationUnit cu = (J.CompilationUnit) parsed.get(0);
            assertThat(cu.getTypesInUse().getUsedMethods())
              .as("the call to the getter Lombok generates in %s", name)
              .anyMatch(m -> "getName".equals(m.getName()));
        }
    }

    @Test
    void cleanup() {
        rewriteRun(
          java(
            """
              import lombok.Cleanup;
              import java.io.*;

              public class CleanupExample {
                public static void main(String[] args) throws IOException {
                  @Cleanup InputStream in = new FileInputStream(args[0]);
                  @Cleanup OutputStream out = new FileOutputStream(args[1]);
                  byte[] b = new byte[10000];
                  while (true) {
                    int r = in.read(b);
                    if (r == -1) break;
                    out.write(b, 0, r);
                  }
                }
              }
              """
          )
        );
    }

    @Test
    void setterWithAdditionalAnnotations() {
        rewriteRun(
          // I was unable to reproduce this problem only using built-in annotations like `@SuppressWarnings` or `@Deprecated`
          // This is a parsing test, so we don't really need to check for type attribution
          spec -> spec.typeValidationOptions(TypeValidation.builder().identifiers(false).classDeclarations(false).build()),
          java(
            """
              import com.fasterxml.jackson.dataformat.xml.annotation.JacksonXmlElementWrapper;
              import com.fasterxml.jackson.dataformat.xml.annotation.JacksonXmlProperty;
              import lombok.Setter;

              class Profiles {
                  @Setter
                  @JacksonXmlProperty(localName = "profile")
                  @JacksonXmlElementWrapper(useWrapping = false)
                  String profile;
              }
              """
          )
        );
    }

    @Test
    void getter() {
        rewriteRun(
          java(
            """
              import lombok.Getter;

              @Getter
              class A {
                  int n;

                  void test() {
                      System.out.println(getN());
                  }
              }
              """
          )
        );
    }

    @Nested
    class Builder {
        @Test
        void simple() {
            rewriteRun(
              java(
                """
                  import lombok.Builder;

                  @Builder
                  class A {
                      boolean b;
                      int n;
                      String s;

                      void test() {
                          A a = A.builder().n(1).b(true).s("foo").build();
                      }
                  }
                  """
              )
            );
        }

        @Test
        void withDefault() {
            rewriteRun(
              java(
                """
                  import lombok.Builder;

                  @Builder
                  class A {
                      @Builder.Default boolean b = false;
                      @Builder.Default int n = 0;
                      @Builder.Default String s = "Hello, Anshuman!";

                      void test() {
                          A x = A.builder().n(1).b(true).s("foo").build();
                          A y = A.builder().n(1).b(true).build();
                          A z = A.builder().n(1).build();
                      }
                  }
                  """
              )
            );
        }

        @Test
        void withDefaultAndFinal() {
            rewriteRun(
              java(
                """
                  import lombok.Builder;

                  @Builder
                  class A {
                      @Builder.Default private final boolean b = false;
                      @Builder.Default public final int n = 0;
                      @Builder.Default protected final String s = "Hello, Anshuman!";

                      void test() {
                          A x = A.builder().n(1).b(true).s("foo").build();
                          A y = A.builder().n(1).b(true).build();
                          A z = A.builder().n(1).build();
                      }
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/pull/5527")
        @Test
        void predefinedBuilderWithMultipleFields() {
            rewriteRun(
              spec -> spec.parser(JavaParser.fromJavaVersion().classpath("lombok")),
              java(
                    """
                import lombok.Builder;

                @Builder
                public class Clazz {

                    private final String accountID;
                    private final String documentNumber;

                    public static class ClazzBuilder {}
                }
                """
              )
            );
        }
    }

    @Nested
    class SuperBuilder {

        @Test
        void withHierarchy() {
            rewriteRun(
              java(
                """
                  import lombok.experimental.SuperBuilder;

                  @SuperBuilder
                  public class Parent {
                      String lastName;
                  }
                  """
              ),
              java(
                """
                  import lombok.experimental.SuperBuilder;

                  @SuperBuilder
                  public class Child extends Parent {
                      String firstName;
                  }
                  """
              ),
              java(
                """
                  class Test {
                      void test() {
                          Child child = Child.builder()
                            .firstName("John")
                            .lastName("Doe")
                            .build();
                      }
                  }
                  """
              )
            );
        }

        @Test
        void withHierarchy2() {
            rewriteRun(
              java(
                """
                  import lombok.experimental.SuperBuilder;

                  @SuperBuilder
                  class Parent {
                      String lastName;
                  }

                  @SuperBuilder
                  class Child extends Parent {
                      String firstName;
                  }

                  class Test {
                      void test() {
                          Child child = Child.builder()
                            .firstName("John")
                            .lastName("Doe")
                            .build();
                      }
                  }
                  """
              )
            );
        }

        @Test
        void withDefault() {
            rewriteRun(
              java(
                """
                  import lombok.Builder;
                  import lombok.experimental.SuperBuilder;

                  @SuperBuilder
                  class A {
                      @Builder.Default boolean b = false;
                      @Builder.Default int n = 0;
                      @Builder.Default String s = "Hello, Anshuman!";

                      void test() {
                          A x = A.builder().n(1).b(true).s("foo").build();
                          A y = A.builder().n(1).b(true).build();
                          A z = A.builder().n(1).build();
                      }
                  }
                  """
              )
            );
        }

        @Test
        void withDefaultAndFinal() {
            rewriteRun(
              java(
                """
                  import lombok.Builder;
                  import lombok.experimental.SuperBuilder;

                  @SuperBuilder
                  class A {
                      @Builder.Default private final boolean b = false;
                      @Builder.Default public final int n = 0;
                      @Builder.Default protected final String s = "Hello, Anshuman!";

                      void test() {
                          A x = A.builder().n(1).b(true).s("foo").build();
                          A y = A.builder().n(1).b(true).build();
                          A z = A.builder().n(1).build();
                      }
                  }
                  """
              )
            );
        }

        /**
         * The emulation moves a {@code @Builder.Default} initializer into {@code $default$x()} for javac, as Lombok
         * does, and back onto the field for the LST, with the types javac attributed it with there.
         */
        @Test
        void defaultInitializerKeepsItsTypes() {
            rewriteRun(
              java(
                """
                  import lombok.Builder;
                  import lombok.Value;
                  import lombok.experimental.SuperBuilder;

                  import java.util.UUID;

                  @Value
                  @SuperBuilder
                  class Text {
                      @Builder.Default
                      UUID id = UUID.randomUUID();
                      @Builder.Default
                      int[] sizes = {1, 2};
                      String text;

                      Text(UUID id, int[] sizes, String text) {
                          this.id = id;
                          this.sizes = sizes;
                          this.text = text;
                      }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    List<Statement> statements = cu.getClasses().get(0).getBody().getStatements();
                    Expression id = ((J.VariableDeclarations) statements.get(0)).getVariables().get(0).getInitializer();
                    assertThat(id).isInstanceOf(J.MethodInvocation.class);
                    assertThat(((J.MethodInvocation) id).getMethodType()).isNotNull();
                    assertThat(TypeUtils.isOfClassType(id.getType(), "java.util.UUID")).isTrue();
                    Expression sizes = ((J.VariableDeclarations) statements.get(1)).getVariables().get(0).getInitializer();
                    assertThat(sizes).isInstanceOf(J.NewArray.class);
                    assertThat(sizes.getType()).isInstanceOf(JavaType.Array.class);
                    assertThat(((J.NewArray) sizes).getTypeExpression()).isNull();
                })
              )
            );
        }
    }

    @MinimumJava11
    @Test
    void valAndVarTakeTheTypeOfTheirInitializer() {
        rewriteRun(
          java(
            """
              import lombok.val;

              import java.util.ArrayList;
              import java.util.HashMap;
              import java.util.List;

              class Locals {
                  int count(List<String> names) {
                      val copy = new ArrayList<>(names);
                      val lengths = new HashMap<String, Integer>();
                      for (val name : copy) {
                          lengths.put(name, name.length());
                      }
                      lombok.val size = copy.size();
                      var total = 0;
                      total += size;
                      Runnable r = () -> {
                          val first = lengths.get(copy.get(0));
                          first.intValue();
                      };
                      return total;
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Map<String, String> types = new HashMap<>();
                Map<String, Boolean> finals = new HashMap<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                        JavaType.Variable v = variable.getVariableType();
                        if (v != null) {
                            types.put(variable.getSimpleName(), String.valueOf(v.getType()));
                            finals.put(variable.getSimpleName(), v.hasFlags(Flag.Final));
                        }
                        return super.visitVariable(variable, p);
                    }
                }.visit(cu, 0);
                assertThat(types)
                  .containsEntry("copy", "java.util.ArrayList<java.lang.String>")
                  .containsEntry("lengths", "java.util.HashMap<java.lang.String, java.lang.Integer>")
                  .containsEntry("name", "java.lang.String")
                  .containsEntry("size", "int")
                  .containsEntry("total", "int")
                  .containsEntry("first", "java.lang.Integer");
                assertThat(finals).containsEntry("copy", true).containsEntry("size", true).containsEntry("total", false);
            })
          )
        );
    }

    @Test
    void tostring() {
        rewriteRun(
          java(
            """
              import lombok.ToString;

              @ToString
              public class ToStringExample {
                private static final int STATIC_VAR = 10;
                private String name;
                private Shape shape = new Square(5, 10);
                private String[] tags;
                @ToString.Exclude private int id;

                public static class Shape {}

                @ToString(callSuper=true, includeFieldNames=true)
                public static class Square extends Shape {
                  private final int width, height;

                  public Square(int width, int height) {
                    this.width = width;
                    this.height = height;
                  }
                }
              }
              """
          )
        );
    }

    @Test
    void equalsAndHashCode() {
        rewriteRun(
          java(
            """
              import lombok.EqualsAndHashCode;

              @EqualsAndHashCode
              public class ToStringExample {
                private static final int STATIC_VAR = 10;
                private String name;
                @EqualsAndHashCode.Exclude private Shape shape = new Square(5, 10);
                private String[] tags;
                @EqualsAndHashCode.Exclude private int id;

                public static class Shape {}

                @EqualsAndHashCode(callSuper=true)
                public static class Square extends Shape {
                  private final int width, height;

                  public Square(int width, int height) {
                    this.width = width;
                    this.height = height;
                  }
                }
              }
              """
          )
        );
    }

    @Test
    void constructor() {
        rewriteRun(
          java(
            """
              import lombok.*;

              @RequiredArgsConstructor(staticName = "of")
              @AllArgsConstructor(access = AccessLevel.PROTECTED)
              public class ConstructorExample<T> {
                private int x, y;
                @NonNull private T description;

                @NoArgsConstructor
                public static class NoArgsExample {
                  @NonNull private String field;
                }

                public void test() {
                  ConstructorExample<?> x = ConstructorExample.of("desc");
                  ConstructorExample<?> y = new ConstructorExample<>("1L");
                  ConstructorExample.NoArgsExample z = new ConstructorExample.NoArgsExample();
                }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5490")
    @Test
    void generatedAnnotationOnMethodWithDollarBraceInJavadoc() {
        rewriteRun(
          java(
            """
              import lombok.Generated;

              class Test {
                  /**
                   * @param relPath path from the ${user.home}/.symphony directory
                   * @return Configuration
                   */
                  @Generated
                  Object loadFromSymphonyDir(String relPath) {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void data() {
        rewriteRun(
          java(
            """
              import lombok.AccessLevel;
              import lombok.Setter;
              import lombok.Data;
              import lombok.ToString;

              @Data public class DataExample {
                private final String name;
                @Setter(AccessLevel.PACKAGE) private int age;
                private double score;
                private String[] tags;

                @ToString(includeFieldNames=true)
                @Data(staticConstructor="of")
                public static class Exercise<T> {
                  private final String name;
                  private final T value;
                }
              }
              """
          )
        );
    }

    @Test
    void value() {
        rewriteRun(
          java(
            """
              import lombok.*;
              import lombok.experimental.*;

              @Value public class ValueExample {
                String name;
                @With(AccessLevel.PACKAGE) @NonFinal int age;
                double score;
                protected String[] tags;

                @ToString(includeFieldNames=true)
                @Value(staticConstructor="of")
                public static class Exercise<T> {
                  String name;
                  T value;
                }
              }
              """
          )
        );
    }

    @Test
    void synchronize() {
        rewriteRun(
          java(
            """
              import lombok.Synchronized;

              public class SynchronizedExample {
                private final Object readLock = new Object();

                @Synchronized
                public static void hello() {
                  System.out.println("world");
                }

                @Synchronized
                public int answerToLife() {
                  return 42;
                }

                @Synchronized("readLock")
                public void foo() {
                  System.out.println("bar");
                }
              }
              """
          )
        );
    }

    @Test
    void locked() {
        rewriteRun(
          java(
            """
              import lombok.Locked;

              public class LockedExample {
                private int value = 0;

                @Locked.Read
                public int getValue() {
                  return value;
                }

                @Locked.Write
                public void setValue(int newValue) {
                  value = newValue;
                }

                @Locked("baseLock")
                public void foo() {
                  System.out.println("bar");
                }
              }
              """
          )
        );
    }

    @Test
    void gett() {
        rewriteRun(
          java(
            """
              import lombok.Getter;

              public class WithExample {
                @Getter int age;

                public WithExample(int age) {
                  this.age = age;
                }

                void test() {
                    int x = getAge();
                }
              }
              """
          )
        );
    }

    @Test
    void with() {
        rewriteRun(
          java(
            """
              import lombok.With;

              public class WithExample {
                @With int age;

                public WithExample(int age) {
                  this.age = age;
                }

                void test() {
                    WithExample x = withAge(23);
                }
              }
              """
          )
        );
    }

    @Test
    void withWithParams() {
        rewriteRun(
          java(
            """
              import lombok.AccessLevel;
              import lombok.NonNull;
              import lombok.With;

              public class WithExample {
                @With(AccessLevel.PROTECTED) @NonNull private final String name;
                @With private final int age;

                public WithExample(@NonNull String name, int age) {
                  this.name = name;
                  this.age = age;
                }

                static void test() {
                    WithExample x = new WithExample("old name", 22);
                    x.withName("name").withAge(23);
                }
              }
              """
          )
        );
    }

    @Test
    void withOnClass() {
        rewriteRun(
          java(
            """
              import lombok.AccessLevel;
              import lombok.NonNull;
              import lombok.With;

              @With
              public class WithExample {
                private final String name;
                private final int age;

                public WithExample(String name, int age) {
                  this.name = name;
                  this.age = age;
                }

                void test() {
                    WithExample x = new WithExample("old name", 22);
                    x.withName("name").withAge(23);
                }
              }
              """
          )
        );
    }

    @Test
    void lazyGetter() {
        rewriteRun(
          java(
            """
              import lombok.Getter;

              public class GetterLazyExample {
                @Getter(lazy=true) private final double[] cached = expensive();

                private double[] expensive() {
                  double[] result = new double[1000000];
                  for (int i = 0; i < result.length; i++) {
                    result[i] = Math.asin(i);
                  }
                  return result;
                }
              }
              """
          )
        );
    }

    /**
     * The field of a lazy getter is an {@code AtomicReference<Object>}, as Lombok makes it, and keeps its own type
     * and initializer in the LST, with the types javac attributed them with in the getter.
     */
    @Test
    void lazyGetterFieldTypes() {
        rewriteRun(
          java(
            """
              import lombok.Getter;

              class Lazy {
                  @Getter(lazy = true) private final String value = compute();
                  @Getter(lazy = true) private final int number = 4;

                  private String compute() {
                      return "v";
                  }

                  int use() {
                      return value.get() == null ? getValue().length() : getNumber();
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<Statement> statements = cu.getClasses().get(0).getBody().getStatements();
                J.VariableDeclarations value = (J.VariableDeclarations) statements.get(0);
                assertThat(TypeUtils.isOfClassType(value.getTypeExpression().getType(), "java.lang.String")).isTrue();
                JavaType.Variable valueType = value.getVariables().get(0).getVariableType();
                assertThat(valueType).isNotNull();
                assertThat(TypeUtils.isOfClassType(valueType.getType(), "java.util.concurrent.atomic.AtomicReference")).isTrue();
                Expression init = value.getVariables().get(0).getInitializer();
                assertThat(init).isInstanceOf(J.MethodInvocation.class);
                assertThat(((J.MethodInvocation) init).getMethodType()).isNotNull();
                assertThat(TypeUtils.isOfClassType(init.getType(), "java.lang.String")).isTrue();
                J.VariableDeclarations number = (J.VariableDeclarations) statements.get(1);
                assertThat(number.getTypeExpression().getType()).isEqualTo(JavaType.Primitive.Int);
                assertThat(number.getVariables().get(0).getInitializer().getType()).isEqualTo(JavaType.Primitive.Int);
            })
          )
        );
    }

    /**
     * {@code @Getter} moves the field's {@code @Delegate} to the getter, as Lombok does, and the field keeps it in
     * the LST.
     */
    @Test
    void getterAndDelegateOnOneField() {
        rewriteRun(
          java(
            """
              import lombok.Getter;
              import lombok.experimental.Delegate;

              class Holder {
                  @Getter
                  @Delegate
                  private Runnable runnable;

                  void use() {
                      run();
                      getRunnable().run();
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.VariableDeclarations field = (J.VariableDeclarations) cu.getClasses().get(0).getBody().getStatements().get(0);
                assertThat(field.getLeadingAnnotations()).hasSize(2);
                assertThat(field.getLeadingAnnotations().get(1).getType()).isNotNull();
                assertThat(TypeUtils.isOfClassType(field.getLeadingAnnotations().get(1).getType(),
                  "lombok.experimental.Delegate")).isTrue();
            })
          )
        );
    }

    @Test
    void singular() {
        rewriteRun(
          java(
            """
              import lombok.Builder;
              import lombok.Singular;
              import java.util.Collection;
              import java.util.Set;
              import java.util.SortedMap;

              @Builder
              public class SingularExample<T extends Number> {
                  private @Singular Set<String> occupations;
                  private @Singular SortedMap<Integer, T> elves;
                  private @Singular Collection<?> minutiae;
              }
              """
          )
        );
    }

    @Test
    void log() {
        rewriteRun(
          java(
            """
              import lombok.extern.java.Log;

              import java.util.Map;

              @Log
              class A {
                  String string;
                  Map<String, String> map;
                  void m() {
                      log.info("string = " + string);
                      log.info(() -> String.format("map = %s", map));
                  }
              }
              """
          )
        );
    }

    @Test
    void var() {
        rewriteRun(
          java(
            """
              import lombok.var;

              class Test {
                  void test() {
                      var s = "foo";
                  }
              }
              """
          )
        );
    }

    @Test
    void val() {
        rewriteRun(
          java(
            """
              import lombok.val;

              class A {
                  void m() {
                      val foo = "foo";
                  }
              }
              """
          )
        );
    }

    @Test
    void sneakyThrows() {
        rewriteRun(
          java(
            """
              import lombok.SneakyThrows;

              import java.io.UnsupportedEncodingException;
              import java.nio.charset.StandardCharsets;

              public class SneakyThrowsExample implements Runnable {
                  @SneakyThrows(UnsupportedEncodingException.class)
                  public String utf8ToString(byte[] bytes) {
                      return new String(bytes, StandardCharsets.UTF_8);
                  }

                  @SneakyThrows
                  public void run() {
                      try {
                          throw new Throwable();
                      } catch (RuntimeException e) {
                          throw e;
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void accessors() {
        rewriteRun(
          java(
            """
              import lombok.experimental.Accessors;
              import lombok.Getter;
              import lombok.Setter;

              @Accessors(fluent = true)
              public class AccessorsExample {
                  @Getter @Setter
                  private int age = 10;
                  public static void test() {
                        new AccessorsExample().age(20);
                  }
              }

              class PrefixExample {
                  @Accessors(prefix = "f") @Getter
                  private String fName = "Hello, World!";
                  public static String test() {
                      return new PrefixExample().getName();
                  }
              }
              """
          )
        );
    }

    @Test
    void fieldDefaults() {
        rewriteRun(
          java(
            """
              import lombok.AccessLevel;
              import lombok.experimental.FieldDefaults;
              import lombok.experimental.NonFinal;
              import lombok.experimental.PackagePrivate;

              @FieldDefaults(makeFinal=true, level=AccessLevel.PRIVATE)
              public class FieldDefaultsExample {
                public final int a;
                int b;
                @NonFinal int c;
                @PackagePrivate int d;
                FieldDefaultsExample() {
                  a = 0;
                  b = 0;
                  d = 0;
                }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<Statement> statements = cu.getClasses().get(0).getBody().getStatements();
                assertThatCollection(requireNonNull(((J.VariableDeclarations) statements.get(0)).getVariables().get(0).getVariableType()).getFlags())
                  .as("Field 'a' explicitly specifies its modifiers, overriding the lombok defaults")
                  .containsExactlyInAnyOrder(Flag.Public, Flag.Final);
                assertThatCollection(requireNonNull(((J.VariableDeclarations) statements.get(1)).getVariables().get(0).getVariableType()).getFlags())
                  .as("Field 'b' does not specify its modifiers, so it should use the lombok defaults")
                  .containsExactlyInAnyOrder(Flag.Private, Flag.Final);
                assertThatCollection(requireNonNull(((J.VariableDeclarations) statements.get(2)).getVariables().get(0).getVariableType()).getFlags())
                  .as("Field 'c' is annotated with @NonFinal, so it should not be final")
                  .containsExactlyInAnyOrder(Flag.Private);
                assertThatCollection(requireNonNull(((J.VariableDeclarations) statements.get(3)).getVariables().get(0).getVariableType()).getFlags())
                  .as("Field 'd' is annotated with @PackagePrivate, so it should be package-private")
                  .containsExactlyInAnyOrder(Flag.Final);
            })
          )
        );
    }

    @Test
    void delegate() {
        rewriteRun(
          java(
            """
              import java.util.ArrayList;
              import java.util.Collection;

              import lombok.experimental.Delegate;

              public class DelegationExample {
                  private interface SimpleCollection {
                      boolean add(String item);
                      boolean remove(Object item);
                  }
                  @Delegate(types=SimpleCollection.class)
                  private final Collection<String> collection = new ArrayList<>();

                  static void test() {
                      DelegationExample example = new DelegationExample();
                      example.add("s");
                      example.remove("s");
                  }
              }

              class ExcludesDelegateExample {
                  long counter = 0L;
                  private interface Add {
                      boolean add(String x);
                      boolean addAll(Collection<? extends String> x);
                  }
                  @Delegate(excludes=Add.class)
                  private final Collection<String> collection = new ArrayList<>();
                  public boolean add(String item) {
                      counter++;
                      return collection.add(item);
                  }
                  public boolean addAll(Collection<? extends String> col) {
                      counter += col.size();
                      return collection.addAll(col);
                  }
              }
              """
          )
        );
    }

    @Test
    void delegateByItsOldName() {
        rewriteRun(
          // Lombok 1.18 has no lombok.Delegate any more, but still delegates for it
          spec -> spec.typeValidationOptions(TypeValidation.none()),
          java(
            """
              import java.io.DataOutputStream;
              import java.io.OutputStream;

              public class Writer extends OutputStream {
                  @lombok.Delegate
                  private DataOutputStream out;

                  void test() throws Exception {
                      writeInt(1);
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<String> calls = new java.util.ArrayList<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                        calls.add(String.valueOf(method.getMethodType()));
                        return super.visitMethodInvocation(method, p);
                    }
                }.visit(cu, 0);
                assertThat(calls).containsExactly("Writer{name=writeInt,return=void,parameters=[int]}");
            })
          )
        );
    }

    @Test
    void utilityClass() {
        rewriteRun(
          java(
            """
              import lombok.experimental.UtilityClass;

              @UtilityClass
              public class UtilityClassExample {
                private final int CONSTANT = 5;

                public int addSomething(int in) {
                  return in + CONSTANT;
                }
              }
              """
          )
        );
    }

    @Test
    void fieldNameConstants() {
        rewriteRun(
          java(
            """
              import lombok.experimental.FieldNameConstants;

              @FieldNameConstants
              public class FieldNameConstantsExample {
                  private final String iAmAField;
                  private final int andSoAmI;
                  @FieldNameConstants.Exclude private final int asAmI;

                  public void test() {
                      System.out.println(FieldNameConstantsExample.Fields.iAmAField);
                      System.out.println(FieldNameConstantsExample.Fields.andSoAmI);
                  }
              }
              """
          )
        );
    }

    @Test
    void tolerate() {
        rewriteRun(
          java(
            """
              import lombok.experimental.Tolerate;
              import lombok.Setter;

              public class TolerateExample {
                  @Setter
                  private String s;

                  @Tolerate
                  public void setS(Object s) {
                      this.s = s.toString();
                  }

                  public void both(String s) {
                      setS(s);
                      setS((Object)s);
                  }
              }
              """
          )
        );
    }

    @Test
    void jacksonized() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("jackson-annotations", "jackson-databind", "lombok")),
          java(
            """
              import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
              import lombok.Builder;
              import lombok.extern.jackson.Jacksonized;

              import java.util.List;

              @Jacksonized
              @Builder
              @JsonIgnoreProperties(ignoreUnknown = true)
              public class JacksonExample {
                  private List<String> strings;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.ClassDeclaration example = cu.getClasses().get(0);
                assertThat(example.getLeadingAnnotations()).hasSize(3);
                JavaType.FullyQualified type = requireNonNull(example.getType());
                assertThat(type.getAnnotations()).anyMatch(a ->
                  a.getFullyQualifiedName().equals("com.fasterxml.jackson.databind.annotation.JsonDeserialize"));
            })
          )
        );
    }

    /**
     * {@code @Jacksonized} annotates a builder class of the user's own for javac, as Lombok does, and the LST keeps
     * the class as written.
     */
    @Test
    void jacksonizedOwnBuilderClass() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("jackson-annotations", "jackson-databind", "lombok")),
          java(
            """
              import lombok.Builder;
              import lombok.extern.jackson.Jacksonized;

              @Jacksonized
              @Builder
              public class Dto {
                  private final String name;

                  public static class DtoBuilder {
                      private String name = "default";
                  }

                  static Dto make() {
                      return builder().name("n").build();
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.ClassDeclaration builder = (J.ClassDeclaration) cu.getClasses().get(0).getBody().getStatements().get(1);
                assertThat(builder.getLeadingAnnotations()).isEmpty();
                assertThat(requireNonNull(builder.getType()).getAnnotations()).anyMatch(a ->
                  a.getFullyQualifiedName().equals("com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder"));
            })
          )
        );
    }

    @Test
    void standardException() {
        rewriteRun(
          java(
            """
              import lombok.experimental.StandardException;

              @StandardException
              public class ExampleException extends Exception {
                  public void test() {
                      new ExampleException("message");
                      new ExampleException(new RuntimeException("message"));
                      new ExampleException("message", new RuntimeException("message"));
                  }
              }
              """
          )
        );
    }

    @Test
    void onConstructor() {
        rewriteRun(
          java(
            """
              public @interface Inject {}
              public @interface Id {}
              public @interface Column { String name(); }
              public @interface Max { long value(); }
              """
          ),
          java(
            """
              import lombok.AllArgsConstructor;
              import lombok.Getter;
              import lombok.Setter;

              @AllArgsConstructor(onConstructor_=@Inject)
              public class OnXExample {
                  @Getter(onMethod_={@Id, @Column(name="unique-id")})
                  @Setter(onParam_=@Max(10000))
                  private long unid;

                  public void test() {
                      OnXExample x = new OnXExample(1L);
                      x.setUnid(2L);
                      System.out.println(x.getUnid());
                  }
              }
              """
          )
        );
    }

    @Test
    void onConstructorNoArgs() {
        rewriteRun(
          java(
            """
              public @interface Inject {}
              """
          ),
          java(
            """
              import lombok.NoArgsConstructor;
              import lombok.NonNull;
              import lombok.RequiredArgsConstructor;

              import javax.inject.Inject;

              @NoArgsConstructor(onConstructor_ = @Inject)
              @RequiredArgsConstructor(onConstructor_ = @Inject)
              public class OnXExample {
                  @NonNull private Long unid;

                  public void test() {
                      new OnXExample();
                      new OnXExample(1L);
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "AllArgsConstructor",
      "Builder",
      "Data",
      "EqualsAndHashCode",
      "NoArgsConstructor",
      "RequiredArgsConstructor",
      "ToString",
      "Value",
      "With"
    })
    void npeSeenOnMultipleAnnotations(String annotation) {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath(JavaParser.runtimeClasspath())),
          java(
            //language=java
            String.format("""
              import lombok.%s;
              import org.jspecify.annotations.Nullable;

              @%1$s
              public class Foo {
                  @Nullable
                  String bar;
              }
              """, annotation)
          )
        );
    }

    /**
     * These test lombok features that we do not fully support.
     * Code should still parse and print back to its original source code but type information may be missing.
     */
    @Nested
    @SuppressWarnings("MismatchedReadAndWriteOfArray")
    class LessSupported {
        @Test
        void extensionMethod() {
            rewriteRun(
              spec -> spec.typeValidationOptions(TypeValidation.all().methodInvocations(false)),
              java(
                """
                  import lombok.experimental.ExtensionMethod;

                  @ExtensionMethod({java.util.Arrays.class, Extensions.class})
                  public class ExtensionMethodExample {
                      public String test() {
                          int[] intArray = {5, 3, 8, 2};
                          intArray.sort();
                          String iAmNull = null;
                          return iAmNull.or("hELlO, WORlD!".toTitleCase());
                      }
                  }

                  class Extensions {
                      public static <T> T or(T obj, T ifNull) {
                          return obj != null ? obj : ifNull;
                      }
                      public static String toTitleCase(String in) {
                          if (in.isEmpty()) return in;
                          return "" + Character.toTitleCase(in.charAt(0)) + in.substring(1).toLowerCase();
                      }
                  }
                  """
              )
            );
        }

        @Test
        void helper() {
            rewriteRun(
              spec -> spec.typeValidationOptions(TypeValidation.all().methodInvocations(false)),
              java(
                """
                  import lombok.experimental.Helper;

                  public class HelperExample {
                      int someMethod(int arg1) {
                          int localVar = 5;

                          @Helper
                          class Helpers {
                              int helperMethod(int arg) {
                                  return arg + localVar;
                              }
                          }

                          // helperMethod missing type attribution
                          return helperMethod(10);
                      }
                  }
                  """
              )
            );
        }
    }
}
