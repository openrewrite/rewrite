/*
 * Copyright 2022 the original author or authors.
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

import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.tree.Flag;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.JavaType.Parameterized;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.java.tree.TypeUtils.*;
import static org.openrewrite.test.RewriteTest.toRecipe;

@SuppressWarnings({"ConstantConditions", "PatternVariableCanBeUsed", "StatementWithEmptyBody"})
class JavaParserTypeMappingTest implements JavaTypeMappingTest, RewriteTest {

    // Every test reads the same compilation unit, so none may change its types, as `unsafeSet` would.
    private static J.@Nullable CompilationUnit goatCu;

    private static J.CompilationUnit goatCu() {
        if (goatCu == null) {
            goatCu = JavaParser.fromJavaVersion().build()
              .parse(StringUtils.readFully(JavaParserTypeMappingTest.class.getResourceAsStream("/JavaTypeGoat.java")))
              .findFirst()
              .map(J.CompilationUnit.class::cast)
              .orElseThrow(() -> new IllegalArgumentException("Could not parse as Java"));
        }
        return goatCu;
    }

    @Override
    public JavaType.FullyQualified classType(String fqn) {
        var type = new AtomicReference<JavaType.FullyQualified>();
        new JavaVisitor<>() {
            @Override
            public J visitClassDeclaration(J.ClassDeclaration classDecl, Object o) {
                if (requireNonNull(classDecl.getType()).getFullyQualifiedName().equals(fqn)) {
                    type.set(classDecl.getType());
                    return classDecl;
                }
                return super.visitClassDeclaration(classDecl, o);
            }
        }.visit(goatCu(), 0);
        return type.get();
    }

    @Test
    void flagsHoldOnlyWhatTheSourceDeclares() {
        // javac marks its symbols as it works through them (FROM_SOURCE, ACYCLIC, ...), which says nothing about the code
        rewriteRun(
          java(
            """
              class Base {
              }
              public class Sub extends Base {
                  private int count;
                  public void run() {
                  }
                  static class Nested extends Sub {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType.Class sub = asClass(cu.getClasses().get(1).getType());
                assertThat(sub.getFlagsBitMap()).isEqualTo(Flag.Public.getBitMask());
                assertThat(asClass(sub.getSupertype()).getFlagsBitMap()).isZero();
                assertThat(asClass(cu.getClasses().get(0).getType()).getFlagsBitMap()).isZero();
                JavaType.Class nested = asClass(((J.ClassDeclaration) cu.getClasses().get(1).getBody().getStatements().get(2)).getType());
                assertThat(nested.getFlagsBitMap()).isEqualTo(Flag.Static.getBitMask());
                assertThat(sub.getMembers()).singleElement()
                  .satisfies(f -> assertThat(f.getFlagsBitMap()).isEqualTo(Flag.Private.getBitMask()));
                assertThat(sub.getMethods()).filteredOn(m -> "run".equals(m.getName())).singleElement()
                  .satisfies(m -> assertThat(m.getFlagsBitMap()).isEqualTo(Flag.Public.getBitMask()));
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2445")
    @Test
    void annotationParameterDefaults() {
        rewriteRun(
          java(
            """
              @AnAnnotation
              class Test {
              }
              @interface AnAnnotation {
                  int scalar() default 1;
                  String[] array() default {"a", "b"};
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType.Class t = asClass(cu.getClasses().get(0).getAllAnnotations().get(0).getType());
                assertThat(t.getMethods().stream().filter(m -> "scalar".equals(m.getName()))
                  .map(JavaType.Method::getDefaultValue).map(dv -> dv.get(0))).containsExactly("1");
                assertThat(t.getMethods().stream().filter(m -> "array".equals(m.getName()))
                  .map(JavaType.Method::getDefaultValue).flatMap(dv -> dv.stream())).hasSize(2);
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1782")
    @Test
    void parameterizedTypesAreDeeplyBasedOnBounds() {
        // The sources intentionally do not import to prevent the import from being processed first.
        rewriteRun(
          java(
            "abstract class TypeA<T extends Number> extends java.util.ArrayList<T> {}",
            spec -> spec.afterRecipe(cu -> {
                Parameterized typeA = asParameterized(cu.getClasses().get(0).getType());
                assertThat(asGeneric(typeA.getTypeParameters().get(0)).toString())
                  .isEqualTo("Generic{T extends java.lang.Number}");
                Parameterized typeASuperType = asParameterized(typeA.getSupertype());
                assertThat(typeASuperType.toString()).isEqualTo("java.util.ArrayList<Generic{T extends java.lang.Number}>");
                assertThat(asClass(typeASuperType.getType()).getTypeParameters().get(0).toString()).isEqualTo("Generic{E}");
            })
          ),
          java(
            """
              class TypeB extends TypeA<Integer> {
                  // Attempt to force the JavaTypeCache to cache the wrong parameterized super type.
                  java.util.List<String> list = new java.util.ArrayList<>();
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType.Class typeB = asClass(cu.getClasses().get(0).getType());
                assertThat(typeB.getSupertype().toString()).isEqualTo("TypeA<java.lang.Integer>");
                Parameterized typeBSuperType = asParameterized(typeB.getSupertype());
                assertThat(asClass(typeBSuperType.getType()).getTypeParameters().get(0).toString())
                  .isEqualTo("Generic{T extends java.lang.Number}");
            })
          ),
          java(
            """
              class TypeC<T extends String> extends java.util.ArrayList<T> {
                  // Attempt to force the JavaTypeCache to cache the wrong parameterized super type.
                  java.util.List<Object> list = new java.util.ArrayList<>();
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Parameterized typeC = asParameterized(cu.getClasses().get(0).getType());
                assertThat(asGeneric(typeC.getTypeParameters().get(0)).toString())
                  .isEqualTo("Generic{T extends java.lang.String}");
                Parameterized typeCSuperType = asParameterized(typeC.getSupertype());
                assertThat(typeCSuperType.toString()).isEqualTo("java.util.ArrayList<Generic{T extends java.lang.String}>");
                assertThat(asClass(typeCSuperType.getType()).getTypeParameters().get(0).toString())
                  .isEqualTo("Generic{E}");
            })
          )
        );
    }

    @Test
    void boundedCapturedWildcardMapsToQuestionMark() {
        // Inferring `wrap`'s type variable from a bounded wildcard argument involves capture conversion
        // (`List<CAP of (? extends Number)>`). javac names a captured wildcard "<captured wildcard>",
        // which is not valid Java. Whether the capture reaches the type mapper depends on the JDK: modern
        // javac upward-projects it back to a `?` wildcard, while older builders leave the capture in place,
        // where the mapper must normalize it. Either way the LST must never surface "<captured wildcard>".
        rewriteRun(
          java(
            """
              import java.util.List;

              class Test {
                  static <T> List<T> wrap(List<T> list) {
                      return list;
                  }

                  void test(List<? extends Number> list) {
                      Object o = wrap(list);
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                AtomicReference<JavaType> wrapInvocationType = new AtomicReference<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                        if ("wrap".equals(method.getSimpleName())) {
                            wrapInvocationType.set(method.getType());
                        }
                        return super.visitMethodInvocation(method, p);
                    }
                }.visit(cu, 0);
                Parameterized list = asParameterized(wrapInvocationType.get());
                assertThat(list.getTypeParameters().get(0).toString())
                  .isEqualTo("Generic{? extends java.lang.Number}")
                  .doesNotContain("captured wildcard");
            })
          )
        );
    }

    @Test
    void capturedWildcardKeepsItsBounds() {
        // javac captures the wildcard of a variable read as an argument or a receiver
        rewriteRun(
          java(
            """
              class Test {
                  static class Box<T extends Number> {
                      T get() {
                          return null;
                      }
                  }

                  static <T> int frequency(Iterable<T> iterable, T value) {
                      return 0;
                  }

                  int test(Iterable<? super String> values, String value, Box<?> box) {
                      box.get();
                      return frequency(values, value);
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                AtomicReference<JavaType> argumentType = new AtomicReference<>();
                AtomicReference<JavaType> receiverBoundType = new AtomicReference<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                        if ("frequency".equals(method.getSimpleName())) {
                            argumentType.set(method.getArguments().get(0).getType());
                        } else {
                            receiverBoundType.set(method.getType());
                        }
                        return super.visitMethodInvocation(method, p);
                    }
                }.visit(cu, 0);
                assertThat(argumentType.get()).hasToString("java.lang.Iterable<Generic{? super java.lang.String}>");

                assertThat(receiverBoundType.get()).hasToString("Generic{? extends java.lang.Number}");
            })
          )
        );
    }

    @Test
    void captureBoundedByCaptureOfCapture() {
        rewriteRun(
          java(
            """
              class Test {
                  static class Box<A extends Number, B extends A, C extends B> {
                      C c() {
                          return null;
                      }
                  }

                  void test(Box<?, ?, ?> box) {
                      box.c();
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                AtomicReference<JavaType> type = new AtomicReference<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                        type.set(method.getType());
                        return super.visitMethodInvocation(method, p);
                    }
                }.visit(cu, 0);
                assertThat(type.get()).hasToString("Generic{? extends Generic{? extends Generic{? extends java.lang.Number}}}");
            })
          )
        );
    }

    @Test
    void captureBoundedThroughParameterizedCaptureOfCapture() {
        rewriteRun(
          java(
            """
              import java.util.List;

              class Test {
                  static class Box<A, B extends List<A>, C extends List<B>> {
                      C c() {
                          return null;
                      }
                  }

                  void test(Box<?, ?, ?> box) {
                      box.c();
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                AtomicReference<JavaType> type = new AtomicReference<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                        type.set(method.getType());
                        return super.visitMethodInvocation(method, p);
                    }
                }.visit(cu, 0);
                JavaType.GenericTypeVariable captureOfC = (JavaType.GenericTypeVariable) type.get();
                Parameterized bound = (Parameterized) captureOfC.getBounds().get(0);
                assertThat(bound.getTypeParameters().get(0)).as("capture of B")
                  .hasToString("Generic{? extends java.util.List<Generic{?}>}");
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1762")
    @MinimumJava11
    @Test
    void methodInvocationWithUnknownTypeSymbol() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.builder().constructorInvocations(false).build()),
          java(
            """
              import java.util.ArrayList;
              import java.util.List;
              import java.util.stream.Collectors;

              class Test {
                  class Parent {
                  }
                  class Child extends Parent {
                  }

                  List<Parent> method(List<Parent> values) {
                      return values.stream()
                              .map(o -> {
                                  if (o instanceof Child) {
                                      return new UnknownType(((Child) o).toString());
                                  }
                                  return o;
                              })
                              .collect(Collectors.toList());
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1318")
    @Test
    void methodInvocationOnUnknownType() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().identifiers(false).methodDeclarations(false)),
          java(
            """
              import java.util.ArrayList;
              // do not import List to create an UnknownType

              class Test {
                  class Base {
                      private int foo;
                      public boolean setFoo(int foo) {
                          this.foo = foo;
                      }
                      public int getFoo() {
                          return foo;
                      }
                  }
                  List<Base> createUnknownType(List<Integer> values) {
                      List<Base> bases = new ArrayList<>();
                      values.forEach((v) -> {
                          Base b = new Base();
                          b.setFoo(v);
                          bases.add(b);
                      });
                      return bases;
                  }
              }
              """
          )
        );
    }

    @Test
    void initializerBlockLocalIsOwnedByTheInitializer() {
        rewriteRun(
          java(
            """
              class C {
                  { int block = 1; block++; }
                  static { int sblock = 1; sblock++; }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<J.Identifier> locals = new ArrayList<>();
                new JavaIsoVisitor<List<J.Identifier>>() {
                    @Override
                    public J.Identifier visitIdentifier(J.Identifier identifier, List<J.Identifier> found) {
                        if (identifier.getSimpleName().endsWith("block")) {
                            found.add(identifier);
                        }
                        return identifier;
                    }
                }.visit(cu, locals);

                assertThat(locals).hasSize(4).allSatisfy(local ->
                  assertThat(local.getFieldType().getOwner()).isInstanceOfSatisfying(JavaType.Method.class, owner -> {
                      assertThat(owner.getDeclaringType().getFullyQualifiedName()).isEqualTo("C");
                      assertThat(owner.getName()).isEmpty();
                      assertThat(owner.getReturnType()).isEqualTo(JavaType.Primitive.Void);
                      assertThat(owner.getParameterTypes()).isEmpty();
                  }));
            })
          )
        );
    }

    @Test
    void typeVariableShadowingEnclosingClassTypeVariableIsItsOwnType() {
        rewriteRun(
          java(
            """
              import java.util.List;
              import java.util.function.Supplier;

              class Outer<T, V extends Comparable<V> & List<T>> {
                  Inner<String> inner;
                  Supplier<V> supplier = inner;

                  class Inner<T> implements Supplier<V> {
                      public V get() {
                          return null;
                      }
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Map<String, JavaType.FullyQualified> classes = declaredClassTypes(cu);
                JavaType outerT = classes.get("Outer").getTypeParameters().get(0);
                JavaType.GenericTypeVariable outerV = (JavaType.GenericTypeVariable) classes.get("Outer").getTypeParameters().get(1);
                JavaType innerT = classes.get("Inner").getTypeParameters().get(0);

                assertThat(innerT).isNotSameAs(outerT);
                assertThat(((Parameterized) outerV.getBounds().get(1)).getTypeParameters().get(0)).isSameAs(outerT);
                assertThat(innerT).hasToString("Generic{T}");
            })
          )
        );
    }

    @Test
    void methodTypeVariableShadowingClassTypeVariableIsItsOwnType() {
        rewriteRun(
          java(
            """
              class Test<T> {
                  <T> void method(T t) {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType classT = declaredClassTypes(cu).get("Test").getTypeParameters().get(0);
                JavaType methodT = ((J.MethodDeclaration) cu.getClasses().get(0).getBody().getStatements().get(0))
                  .getMethodType().getParameterTypes().get(0);

                assertThat(methodT).isNotSameAs(classT);
            })
          )
        );
    }

    @Test
    void localClassTypeVariableShadowingMethodTypeVariableIsItsOwnType() {
        rewriteRun(
          java(
            """
              class Test {
                  <T> void method(T t) {
                      class Local<T> {
                      }
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType methodT = ((J.MethodDeclaration) cu.getClasses().get(0).getBody().getStatements().get(0))
                  .getMethodType().getParameterTypes().get(0);
                JavaType localT = declaredClassTypes(cu).get("Local").getTypeParameters().get(0);

                assertThat(localT).isNotSameAs(methodT);
            })
          )
        );
    }

    @Test
    void anonymousClassMethodTypeVariableShadowingStaticMethodTypeVariableIsItsOwnType() {
        rewriteRun(
          java(
            """
              class Test {
                  static <T> void method(T t) {
                      new Object() {
                          <T> void inner(T t) {
                          }
                      };
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Map<String, JavaType.Method> methods = new HashMap<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, Integer p) {
                        methods.put(method.getSimpleName(), method.getMethodType());
                        return super.visitMethodDeclaration(method, p);
                    }
                }.visit(cu, 0);
                JavaType methodT = methods.get("method").getParameterTypes().get(0);
                JavaType innerT = methods.get("inner").getParameterTypes().get(0);

                assertThat(innerT).isNotSameAs(methodT);
            })
          )
        );
    }

    private static Map<String, JavaType.FullyQualified> declaredClassTypes(J.CompilationUnit cu) {
        Map<String, JavaType.FullyQualified> classes = new HashMap<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, Integer p) {
                classes.put(classDecl.getSimpleName(), classDecl.getType());
                return super.visitClassDeclaration(classDecl, p);
            }
        }.visit(cu, 0);
        return classes;
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2118")
    @Test
    void variousMethodScopeIdentifierTypes() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.Binary visitBinary(J.Binary binary, ExecutionContext executionContext) {
                  if (binary.getLeft() instanceof J.Identifier) {
                      var left = (J.Identifier) binary.getLeft();
                      if ("i".equals(left.getSimpleName())) {
                          assertThat(left.getFieldType().getType().toString())
                            .isEqualTo("java.lang.Integer");
                      } else if ("m".equals(left.getSimpleName())) {
                          assertThat(left.getFieldType().getType().toString())
                            .isEqualTo("MakeEasyToFind$MultiMap");
                      }
                  }
                  return binary;
              }

              @Override
              public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, ExecutionContext executionContext) {
                  if ("l".equals(variable.getSimpleName())) {
                      assertThat(variable.getType().toString()).isEqualTo("java.lang.Long");
                  }
                  return super.visitVariable(variable, executionContext);
              }
          })),
          java(
            """
              import java.util.List;
              import java.util.stream.Collectors;

              @SuppressWarnings("ALL")
              class MakeEasyToFind {
                  void method(List<MultiMap> multiMaps) {
                      List<Integer> ints;
                      ints.forEach(i -> {
                          if (i != null) {
                          }
                      });

                      multiMaps.forEach(m -> {
                          if (m != null) {
                          }
                      });

                      while (true) {
                          if (multiMaps.isEmpty()) {
                              Long l;
                              break;
                          }
                      }
                  }

                  static class MultiMap {
                      List<Inner> inners;
                      public List<Inner> getInners() {
                          return inners;
                      }

                      static class Inner {
                          List<Number> numbers;
                          public List<Number> getNumbers() {
                              return numbers;
                          }
                      }
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2118")
    @SuppressWarnings("Convert2MethodRef")
    @Test
    void multiMapWithSameLambdaParamNames() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.Lambda visitLambda(J.Lambda lambda, ExecutionContext executionContext) {
                  J.Identifier param = ((J.VariableDeclarations) lambda.getParameters().getParameters().get(0))
                    .getVariables().get(0).getName();
                  if ("it1".equals(param.getSimpleName())) {
                      assertThat(param.getType().toString()).isEqualTo("MakeEasyToFind$MultiMap");
                  } else if ("it2".equals(param.getSimpleName())) {
                      assertThat(TypeUtils.asParameterized(param.getType()).getTypeParameters().get(0).toString())
                        .isEqualTo("MakeEasyToFind$MultiMap$Inner");
                  }
                  return super.visitLambda(lambda, executionContext);
              }
          })),
          java(
            """
              import java.util.List;
              import java.util.stream.Collectors;

              @SuppressWarnings("ALL")
              class MakeEasyToFind {
                  void method(List<MultiMap> multiMaps) {
                      Object obj = multiMaps.stream()
                          .map(it1 -> it1.getInners())
                          .map(it2 -> it2.stream().map(i -> i.getNumbers()))
                          .collect(Collectors.toList());
                  }

                  static class MultiMap {
                      List<Inner> inners;
                      public List<Inner> getInners() {
                          return inners;
                      }

                      static class Inner {
                          List<Number> numbers;
                          public List<Number> getNumbers() {
                              return numbers;
                          }
                      }
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3453")
    @Test
    void annotatedArrayType() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              class TypeAnnotationTest {
                  Integer @A1 [] @A2 [ ] annotatedArray;

                  @Target(ElementType.TYPE_USE)
                  private @interface A1 {
                  }

                  @Target(ElementType.TYPE_USE)
                  private @interface A2 {
                  }
              }
              """,
                spec -> spec.afterRecipe(cu -> {
                    AtomicBoolean firstDimension = new AtomicBoolean(false);
                    AtomicBoolean secondDimension = new AtomicBoolean(false);
                    new JavaIsoVisitor<Integer>() {
                        @Override
                        public J.ArrayType visitArrayType(J.ArrayType arrayType, Integer n) {
                            assert arrayType.getType() instanceof JavaType.Array;
                            var array = (JavaType.Array) arrayType.getType();
                            if (arrayType.getElementType() instanceof J.ArrayType) {
                                List<JavaType.FullyQualified> annotations = collectAnnotations(array, new ArrayList<>());
                                assertThat(annotations).satisfiesExactly(
                                        ann1 -> assertThat(ann1.getFullyQualifiedName()).isEqualTo("TypeAnnotationTest$A1"),
                                        ann2 -> assertThat(ann2.getFullyQualifiedName()).isEqualTo("TypeAnnotationTest$A2")
                                );
                                firstDimension.set(true);
                            } else {
                                List<JavaType.FullyQualified> annotations = collectAnnotations(array, new ArrayList<>());
                                assertThat(annotations).satisfiesExactly(
                                        ann -> assertThat(ann.getFullyQualifiedName()).isEqualTo("TypeAnnotationTest$A2")
                                );
                                secondDimension.set(true);
                            }
                            return super.visitArrayType(arrayType, n);
                        }

                        private List<JavaType.FullyQualified> collectAnnotations(JavaType type, List<JavaType.FullyQualified> annotations) {
                            if (type instanceof JavaType.Array) {
                                annotations.addAll(((JavaType.Array) type).getAnnotations());
                                collectAnnotations(((JavaType.Array) type).getElemType(), annotations);
                            }
                            return annotations;
                        }
                    }.visit(cu, 0);
                    assertThat(firstDimension.get()).isTrue();
                    assertThat(secondDimension.get()).isTrue();
                })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-testing-frameworks/issues/1061")
    @MinimumJava11
    @Test
    void methodInvocationTypeBoundWhenArgumentTypeUnresolvable() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().identifiers(false)),
          java(
            """
              import static java.util.Objects.requireNonNull;
              class MyTest {
                  void test() {
                      requireNonNull(UnknownType.unknownMethod());
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                AtomicBoolean asserted = new AtomicBoolean(false);
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer n) {
                        if ("requireNonNull".equals(method.getSimpleName())) {
                            assertThat(method.getMethodType()).isNotNull();
                            assertThat(method.getMethodType().getName()).isEqualTo("requireNonNull");
                            assertThat(method.getMethodType().getDeclaringType().getFullyQualifiedName())
                                    .isEqualTo("java.util.Objects");
                            asserted.set(true);
                        }
                        return super.visitMethodInvocation(method, n);
                    }
                }.visit(cu, 0);
                assertThat(asserted.get()).isTrue();
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/pull/8318")
    @MinimumJava25
    @Test
    void methodInvocationTypeResolvedFromRecoveredInvocationTypeWhenArgumentTypeUnresolvable() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().identifiers(false)),
          java(
            """
              import static java.util.Objects.requireNonNull;
              class MyTest {
                  void test() {
                      requireNonNull(UnknownType.unknownMethod());
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                AtomicBoolean asserted = new AtomicBoolean(false);
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer n) {
                        if ("requireNonNull".equals(method.getSimpleName())) {
                            JavaType.Method methodType = method.getMethodType();
                            assertThat(methodType).isNotNull();
                            assertThat(TypeUtils.asFullyQualified(methodType.getReturnType()).getFullyQualifiedName())
                                    .isEqualTo("java.lang.Object");
                            assertThat(methodType.getParameterTypes()).hasSize(1);
                            assertThat(TypeUtils.asFullyQualified(methodType.getParameterTypes().get(0)).getFullyQualifiedName())
                                    .isEqualTo("java.lang.Object");
                            asserted.set(true);
                        }
                        return super.visitMethodInvocation(method, n);
                    }
                }.visit(cu, 0);
                assertThat(asserted.get()).isTrue();
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/pull/8318")
    @MinimumJava11
    @Test
    void methodInvocationTypeBoundOnOverloadedCalleeWithUnresolvableArgument() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().identifiers(false)),
          java(
            """
              class MyTest {
                  Object test() {
                      return String.valueOf(UnknownType.unknownMethod());
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                AtomicBoolean asserted = new AtomicBoolean(false);
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer n) {
                        if ("valueOf".equals(method.getSimpleName())) {
                            // With an unresolvable argument, overload resolution cannot pick a
                            // principled winner; we bind javac's recovery candidate rather than
                            // leaving the method type null, so only name and declaring type are
                            // stable across JDKs.
                            assertThat(method.getMethodType()).isNotNull();
                            assertThat(method.getMethodType().getName()).isEqualTo("valueOf");
                            assertThat(method.getMethodType().getDeclaringType().getFullyQualifiedName())
                                    .isEqualTo("java.lang.String");
                            asserted.set(true);
                        }
                        return super.visitMethodInvocation(method, n);
                    }
                }.visit(cu, 0);
                assertThat(asserted.get()).isTrue();
            })
          )
        );
    }

    @TempDir
    Path fixtureClasses;

    @Test
    void kindOfClasspathTypesFollowsTheirClassFileFlags() throws Exception {
        JavaType.Class holder = parseClasspathHolder("""
          package fixture;
          public class Holder {
              public Ann ann() { return null; }
              public Iface iface() { return null; }
              public Enm enm() { return null; }
              public Cls cls() { return null; }
              public Outer<String>.Inner inner() { return null; }
          }
          @interface Ann {}
          interface Iface {}
          enum Enm {}
          class Cls {}
          class Outer<T> { class Inner {} }
          """);

        assertThat(returnTypeOf(holder, "ann").getKind()).isEqualTo(JavaType.FullyQualified.Kind.Annotation);
        assertThat(returnTypeOf(holder, "iface").getKind()).isEqualTo(JavaType.FullyQualified.Kind.Interface);
        assertThat(returnTypeOf(holder, "enm").getKind()).isEqualTo(JavaType.FullyQualified.Kind.Enum);
        assertThat(returnTypeOf(holder, "cls").getKind()).isEqualTo(JavaType.FullyQualified.Kind.Class);
        assertThat(returnTypeOf(holder, "iface").getFlags()).contains(Flag.Interface, Flag.Abstract);

        JavaType.FullyQualified innerOwner = returnTypeOf(holder, "inner").getOwningClass();
        assertThat(innerOwner).isInstanceOf(JavaType.Parameterized.class);
        assertThat(innerOwner.getFullyQualifiedName()).isEqualTo("fixture.Outer");
    }

    @MinimumJava17
    @Test
    void kindOfClasspathRecordFollowsItsClassFileFlags() throws Exception {
        JavaType.Class holder = parseClasspathHolder("""
          package fixture;
          public class Holder {
              public Rec rec() { return null; }
          }
          record Rec() {}
          """);

        assertThat(returnTypeOf(holder, "rec").getKind()).isEqualTo(JavaType.FullyQualified.Kind.Record);
    }

    private JavaType.Class parseClasspathHolder(@Language("java") String fixture) throws Exception {
        Path source = fixtureClasses.resolve("Holder.java");
        Files.write(source, fixture.getBytes(StandardCharsets.UTF_8));
        int exit = ToolProvider.getSystemJavaCompiler().run(null, null, null,
          "-d", fixtureClasses.toString(), source.toString());
        assertThat(exit).isZero();

        // The source uses only Holder, so the other fixture types are reached through Holder's member signatures.
        J.CompilationUnit cu = JavaParser.fromJavaVersion().classpath(singletonList(fixtureClasses)).build()
          .parse("class A { fixture.Holder h; }")
          .findFirst()
          .map(J.CompilationUnit.class::cast)
          .orElseThrow(() -> new IllegalStateException("Could not parse the Holder use"));
        J.VariableDeclarations field =
          (J.VariableDeclarations) cu.getClasses().get(0).getBody().getStatements().get(0);
        return (JavaType.Class) field.getType();
    }

    private static JavaType.Class returnTypeOf(JavaType.Class type, String methodName) {
        return (JavaType.Class) type.getMethods().stream()
          .filter(m -> m.getName().equals(methodName))
          .findFirst()
          .orElseThrow(() -> new IllegalStateException("No method " + methodName))
          .getReturnType();
    }
}
