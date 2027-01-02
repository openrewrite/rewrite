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

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.marker.Markers;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.Collections.emptyList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.test.RewriteTest.toRecipe;

class ArrayTypeTest implements RewriteTest {

    @DocumentExample
    @Test
    void javaTypesFromJsonCreatorConstructor() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public TypeTree visitArrayType(J.ArrayType arrayType, ExecutionContext ctx) {
                  //noinspection SimplifyOptionalCallChains
                  if (!arrayType.getMarkers().findFirst(SearchResult.class).isPresent()) {
                      // Construct a new J.ArrayType from an old LST model.
                      List<JRightPadded<Space>> dimensions = new ArrayList<>();
                      assert arrayType.getDimension() != null;
                      dimensions.add(0, JRightPadded.build(arrayType.getDimension().getBefore()).withAfter(arrayType.getDimension().getElement()));
                      TypeTree elementType = arrayType.getElementType();
                      while (elementType instanceof J.ArrayType elementArrayType) {
                          assert elementArrayType.getDimension() != null;
                          dimensions.add(0, JRightPadded.build(elementArrayType.getDimension().getBefore()).withAfter(elementArrayType.getDimension().getElement()));
                          elementType = elementArrayType.getElementType();
                      }
                      //noinspection deprecation
                      return J.ArrayType.create(
                        Tree.randomId(),
                        Space.EMPTY,
                        Markers.EMPTY.addIfAbsent(new SearchResult(Tree.randomId(), "arr")),
                        elementType,
                        dimensions,
                        null,
                        null,
                        null
                      );
                  }
                  return arrayType;
              }
          })),
          java(
            """
              class Test {
                  Integer[ ] n1 = new Integer[0];
                  Integer[] [ ] n2 = new Integer[0][0];
                  Integer[][] [  ] n3 = new Integer[0][0][0];
              }
              """,
            """
              class Test {
                  /*~~(arr)~~>*/Integer[ ] n1 = new Integer[0];
                  /*~~(arr)~~>*/Integer[] [ ] n2 = new Integer[0][0];
                  /*~~(arr)~~>*/Integer[][] [  ] n3 = new Integer[0][0][0];
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.ArrayType visitArrayType(J.ArrayType arrayType, Integer p) {
                    assertThat(arrayType.getType()).isNotNull();
                    assertThat(arrayType.getType()).isInstanceOf(JavaType.Array.class);
                    assertThat(arrayType.getElementType().getType()).isEqualTo(((JavaType.Array) arrayType.getType()).getElemType());
                    return super.visitArrayType(arrayType, p);
                }
            }.visit(cu, 0))
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "String [] [ ] s;",
      """
        String [] [ ] method() {
            return null;
        }
        """
    })
    void arrayType(String input) {
        rewriteRun(
          java(
            String.format("""
              class Test {
                %s
              }
              """, input), spec -> spec.afterRecipe(cu -> {
                AtomicBoolean firstDimension = new AtomicBoolean(false);
                AtomicBoolean secondDimension = new AtomicBoolean(false);
                new JavaIsoVisitor<>() {
                    @Override
                    public J.ArrayType visitArrayType(J.ArrayType arrayType, Object o) {
                        if (arrayType.getElementType() instanceof J.ArrayType) {
                            assertThat(arrayType.toString()).isEqualTo("String [] [ ]");
                            secondDimension.set(true);
                        } else {
                            assertThat(arrayType.toString()).isEqualTo("String [ ]");
                            firstDimension.set(true);
                        }
                        return super.visitArrayType(arrayType, o);
                    }
                }.visit(cu, 0);
                assertThat(firstDimension.get()).isTrue();
                assertThat(secondDimension.get()).isTrue();
            })
          )
        );
    }

    @Test
    void arrayTypeWithoutDimensions() {
        J.Identifier elementType = new J.Identifier(
          Tree.randomId(),
          Space.EMPTY,
          Markers.EMPTY,
          emptyList(),
          "String",
          JavaType.ShallowClass.build("java.lang.String"),
          null
        );
        //noinspection deprecation
        J.ArrayType migratedArrayType = J.ArrayType.create(
          Tree.randomId(),
          Space.EMPTY,
          Markers.EMPTY,
          elementType,
          emptyList(),
          null,
          null,
          null
        );
        assertThat(migratedArrayType.toString()).isEqualTo("String");
    }

    @Test
    void annotatedVarargsParameter() {
        rewriteRun(
          java(
            """
              class Test {
                  void m1(String @Deprecated... s) {}
              }
              """
          )
        );
    }

    @SuppressWarnings("CStyleArrayDeclaration")
    @Test
    void annotatedCStyleArrayParameter() {
        rewriteRun(
          java(
            """
              class Test {
                  void m2(String  s @Deprecated[]) {}
              }
              """
          )
        );
    }

    @SuppressWarnings({"CStyleArrayDeclaration", "RedundantCast"})
    @ParameterizedTest
    @ValueSource(strings = {
      "Object o = new int @A [2];",
      "Object o = new int @A(\"a//b\") [2] @A [3];",
      "Object o = new int[2] @A [];",
      "Object o = new int @A [] {1};",
      "Object o = new int @A [] @A [] {{1}};",
      "Object o = new @A Object @A [2] @A [3] @A [];",
      "Object o = new java.lang. @A String @A [2];",
      "Object o = new int /*c*/ @A /*c*/ [ /*c*/ 2 /*c*/ ];",
      "Object o = new int @A // c\n [2];",
      "Object o = new int @A @B(1) [2];",
      "int a @A [];",
      "int a @A [] @A [], b, c @A [] = {1};",
      "int a[] @A [], b @A [];",
      "int @A [] a @A [];",
      "java.lang. @A String a @A [];",
      "int m() @A [] { return null; }",
      "int m(int p) @A [] @A [] throws Exception { return null; }",
      "int @A [] m() @A [] { return null; }",
      "void m(int p @A [], int q @A [] @A []) { }",
      "void m() { int l @A [] = null; for (int q @A [] : new int @A [1][1]) { } }",
      // annotations on the brackets of a type
      "int @A [] @A [] a;",
      "@A int @A [] a;",
      "void m(int @A [] @A ... p) { }",
      "Object o = (int @A []) null;",
      "java.util.function.IntFunction<int[][]> f = int @A [] @A [] :: new;"
    })
    void annotatedBrackets(String member) {
        rewriteRun(
          java(
            """
              import java.lang.annotation.*;

              @Target(ElementType.TYPE_USE)
              @interface A {
                  String value() default "";
              }
              """
          ),
          java(
            """
              import java.lang.annotation.*;

              @Target(ElementType.TYPE_USE)
              @interface B {
                  int value();
              }
              """
          ),
          java(
            """
              class Test {
                  MEMBER
                  int last;
              }
              """.replace("MEMBER", member),
            spec -> spec.afterRecipe(cu -> {
                assertThat(cu.getClasses().get(0).getBody().getStatements()).hasSize(2);
                List<J.Annotation> annotations = new ArrayList<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.Annotation visitAnnotation(J.Annotation annotation, Integer p) {
                        annotations.add(annotation);
                        return super.visitAnnotation(annotation, p);
                    }

                    @Override
                    public Space visitSpace(Space space, Space.Location loc, Integer p) {
                        assertThat(space.getWhitespace()).isBlank();
                        return super.visitSpace(space, loc, p);
                    }
                }.visit(cu, 0);
                assertThat(annotations).hasSize(member.split("@", -1).length - 1)
                  .allSatisfy(a -> assertThat(a.getType()).isInstanceOf(JavaType.Class.class));
            })
          )
        );
    }

    @Test
    void removeAnnotationOnBrackets() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public @Nullable J visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                  return "Deprecated".equals(annotation.getSimpleName()) ? null : super.visitAnnotation(annotation, ctx);
              }
          })),
          java(
            """
              class Test {
                  Object o = new Object @Deprecated [2] @Deprecated [3];
                  Object a @Deprecated [];
                  Object m() @Deprecated [] {
                      return null;
                  }
              }
              """,
            """
              class Test {
                  Object o = new Object [2] [3];
                  Object a [];
                  Object m() [] {
                      return null;
                  }
              }
              """
          )
        );
    }
}
