/*
 * Copyright 2023 the original author or authors.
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
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.java.service.ImportService;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.addTypesToSourceSet;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.java.Assertions.srcMainJava;
import static org.openrewrite.java.Assertions.withSourceTypesOnClasspath;
import static org.openrewrite.test.RewriteTest.toRecipe;

class ShortenFullyQualifiedTypeReferencesTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new ShortenFullyQualifiedTypeReferences());
    }

    @DocumentExample
    @Test
    void redundantImport() {
        rewriteRun(
          //language=java
          java(
            """
              import java.util.List;

              class T {
                  java.util.List<String> list;
              }
              """,
            """
              import java.util.List;

              class T {
                  List<String> list;
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedStaticMethodWhenVariableShadowsType() {
        rewriteRun(
          java(
            """
              class T {
                  Object m(Object Collections) {
                      return java.util.Collections.emptyList();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedStaticFieldWhenFieldShadowsType() {
        rewriteRun(
          java(
            """
              class T {
                  int flags = java.util.regex.Pattern.DOTALL;
                  Object Pattern;
              }
              """
          )
        );
    }

    @Test
    void variableDoesNotConflictWithTypePosition() {
        rewriteRun(
          java(
            """
              class T {
                  java.util.List<String> List;
              }
              """,
            """
              import java.util.List;

              class T {
                  List<String> List;
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedMethodReferenceWhenVariableShadowsType() {
        rewriteRun(
          java(
            """
              import java.util.function.Supplier;

              class T {
                  Supplier<?> m(Object Collections) {
                      return java.util.Collections::emptyList;
                  }
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedStaticMethodEvenWhenTypeIsImported() {
        rewriteRun(
          java(
            """
              import java.util.Collections;

              class T {
                  Object m(Object Collections) {
                      return java.util.Collections.emptyList();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedStaticFieldWhenInheritedFieldShadowsType() {
        rewriteRun(
          java(
            """
              class Base {
                  protected Object Pattern;
              }
              class T extends Base {
                  int flags = java.util.regex.Pattern.DOTALL;
              }
              """
          )
        );
    }

    @Test
    void shortenOnlyWhereVariableDoesNotObscureType() {
        rewriteRun(
          // This recipe deliberately changes the qualification, so a static import is already in the desired form.
          spec -> spec.recipeQualityValidation(RecipeQualityValidation.builder().matchByTypeNotName(false).build()),
          java(
            """
              class T {
                  Object m(Object Collections) {
                      return java.util.Collections.emptyList();
                  }
                  Object n() {
                      return java.util.Collections.emptyList();
                  }
              }
              """,
            """
              import java.util.Collections;

              class T {
                  Object m(Object Collections) {
                      return java.util.Collections.emptyList();
                  }
                  Object n() {
                      return Collections.emptyList();
                  }
              }
              """
          )
        );
    }

    @Test
    void variableDoesNotObscureNestedTypeOrClassLiteral() {
        rewriteRun(
          java(
            """
              class T {
                  Object Map;
                  java.util.Map.Entry<?, ?> entry;
                  Class<?> type = java.util.Map.class;
              }
              """,
            """
              import java.util.Map;

              class T {
                  Object Map;
                  Map.Entry<?, ?> entry;
                  Class<?> type = Map.class;
              }
              """
          )
        );
    }

    @SuppressWarnings("TypeParameterHidesVisibleType")
    @Test
    void typeParameterConflictIsNotOverwrittenByAnotherScope() {
        rewriteRun(
          java(
            """
              import java.util.List;

              class T<List> {
                  java.util.List<?> values;
              }
              class U {
                  List<?> values;
              }
              """
          )
        );
    }

    @Test
    void variableDoesNotObscureConstructorReference() {
        rewriteRun(
          java(
            """
              import java.util.function.Supplier;

              class T {
                  Object ArrayList;
                  Supplier<java.util.ArrayList<Object>> supplier = java.util.ArrayList::new;
              }
              """,
            """
              import java.util.ArrayList;
              import java.util.function.Supplier;

              class T {
                  Object ArrayList;
                  Supplier<ArrayList<Object>> supplier = ArrayList::new;
              }
              """
          )
        );
    }

    @Test
    void nestedTypeReference() {
        rewriteRun(
          //language=java
          java(
            """
              class T {
                  java.util.Map.Entry<String, String> mapEntry;
              }
              """,
            """
              import java.util.Map;

              class T {
                  Map.Entry<String, String> mapEntry;
              }
              """
          )
        );
    }

    @Test
    void shortenJavaLangAnnotationInSubtree() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(ShortenFullyQualifiedTypeReferencesTest::shortenClassDeclarationReferences)),
          java(
            """
              class Foo {
                  @java.lang.Deprecated
                  void test() {
                  }
              }
              """,
            """
              class Foo {
                  @Deprecated
                  void test() {
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotShortenJavaLangAnnotationWhenSamePackageTypeConflicts() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSourceTypesOnClasspath())
            .recipe(toRecipe(ShortenFullyQualifiedTypeReferencesTest::shortenClassDeclarationReferences)),
          java(
            """
              package a;

              class Deprecated {
              }
              """
          ),
          java(
            """
              package a;

              class Foo {
                  @java.lang.Deprecated
                  void test() {
                  }
              }
              """
          )
        );
    }

    private static JavaIsoVisitor<ExecutionContext> shortenClassDeclarationReferences() {
        return new JavaIsoVisitor<>() {
            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, ExecutionContext ctx) {
                doAfterVisit(service(ImportService.class).shortenFullyQualifiedTypeReferencesIn(classDecl));
                return super.visitClassDeclaration(classDecl, ctx);
            }
        };
    }

    @Test
    void conflictingTypeInSamePackage() {
        rewriteRun(
          //language=java
          java(
            """
              package a;

              class String {
              }
              """
          ),
          //language=java
          java(
            """
              package a;

              class T {
                  String s1;
                  java.lang.String s2;
              }
              """
          )
        );
    }

    @Test
    void withinStaticFieldAccess() {
        rewriteRun(
          //language=java
          java(
            """
              class T {
                  int dotall = java.util.regex.Pattern.DOTALL;
              }
              """,
            """
              import java.util.regex.Pattern;

              class T {
                  int dotall = Pattern.DOTALL;
              }
              """
          )
        );
    }

    @Test
    void inGenericTypeParameter() {
        rewriteRun(
          //language=java
          java(
            """
              import java.util.List;

              class T {
                  List<java.util.List<String>> list;
              }
              """,
            """
              import java.util.List;

              class T {
                  List<List<String>> list;
              }
              """
          )
        );
    }

    @Test
    void equalType() {
        rewriteRun(
          java(
            //language=java
            """
              import java.util.List;

              class T {
                  java.util.List list;
              }
              """,
            """
              import java.util.List;

              class T {
                  List list;
              }
              """,
            spec -> spec.mapBeforeRecipe(cu -> (J.CompilationUnit) new JavaIsoVisitor<>() {
                @Override
                public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, Object o) {
                    return multiVariable.withType(JavaType.ShallowClass.build("java.util.List"));
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void noImport() {
        rewriteRun(
          //language=java
          java(
            """
              class T {
                  java.util.List<String> list;
              }
              """,
            """
              import java.util.List;

              class T {
                  List<String> list;
              }
              """
          )
        );
    }

    @Test
    void multipleConflictingTypesWithoutImport() {
        rewriteRun(
          //language=java
          java(
            """
              class T {
                  java.util.List<String> list;
                  java.awt.List list2;
              }
              """,
            """
              import java.util.List;

              class T {
                  List<String> list;
                  java.awt.List list2;
              }
              """
          )
        );
    }

    @Test
    void visitSubtreeOnly() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                  if ("m1".equals(method.getSimpleName())) {
                      doAfterVisit(ShortenFullyQualifiedTypeReferences.modifyOnly(method));
                  }
                  return super.visitMethodDeclaration(method, ctx);
              }
          })),
          //language=java
          java(
            """
              class T {
                  void m1(java.util.List<String> list) {
                  }
                  void m2(java.util.Map<String, String> map) {
                  }
              }
              """,
            """
              import java.util.List;

              class T {
                  void m1(List<String> list) {
                  }
                  void m2(java.util.Map<String, String> map) {
                  }
              }
              """
          )
        );
    }

    @Test
    void qualifierWhoseNameHasNoTypeKeepsItsImport() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                  J.FieldAccess fa = super.visitFieldAccess(fieldAccess, ctx);
                  if ("Entry".equals(fa.getSimpleName()) && fa.getTarget() instanceof J.FieldAccess map &&
                      map.getName().getType() != null) {
                      // a qualified name a recipe builds can have its type on the field access only
                      fa = fa.withTarget(map.withName(map.getName().withType(null)));
                      doAfterVisit(ShortenFullyQualifiedTypeReferences.modifyOnly(fa));
                  }
                  return fa;
              }
          })),
          //language=java
          java(
            """
              class T {
                  java.util.Map.Entry<String, String> entry;
              }
              """,
            """
              import java.util.Map;

              class T {
                  Map.Entry<String, String> entry;
              }
              """
          )
        );
    }

    @Test
    void conflictWithLocalType() {
        rewriteRun(
          //language=java
          java(
            """
              class T {
                  java.util.List<String> list;
                  class List {
                  }
              }
              """
          )
        );
    }

    @Test
    void dontModifyThisReference() {
        rewriteRun(
          //language=java
          java(
            """
              class T {
                  Object f;
                  T() {
                      this.f = null;
                  }
              }
              """
          )
        );
    }

    @Test
    void dontModifyJavadoc() {
        rewriteRun(
          //language=java
          java(
            """
              /**
               * See {@link java.util.List}.
               *
               * @see java.util.List
               */
              class T {
              }
              """
          )
        );
    }

    @Test
    void dontModifyQualifiedJavaLangTypes() {
        rewriteRun(
          //language=java
          java(
            """
              class T {
                  java.lang.String s;
                  java.lang.Integer i;
                  java.lang.Object o;
              }
              """
          )
        );
    }

    @Test
    void shortenQualifiedJavaLangTypesWhenAlreadyPresentElsewhere() {
        rewriteRun(
          //language=java
          java(
            """
              class T {
                  java.lang.String s1;
                  String s2;
              }
              """,
            """
              class T {
                  String s1;
                  String s2;
              }
              """
          )
        );
    }

    @Test
    void importJavaLangSubpackageTypes() {
        rewriteRun(
          //language=java
          java(
            """
              class T {
                  java.lang.ref.WeakReference<Object> reference;
                  java.lang.reflect.Method method;
              }
              """,
            """
              import java.lang.ref.WeakReference;
              import java.lang.reflect.Method;

              class T {
                  WeakReference<Object> reference;
                  Method method;
              }
              """
          )
        );
    }

    @Test
    void importJavaLangSubpackageAnnotation() {
        rewriteRun(
          //language=java
          java(
            """
              @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
              @interface A {
              }
              """,
            """
              import java.lang.annotation.Retention;
              import java.lang.annotation.RetentionPolicy;

              @Retention(RetentionPolicy.RUNTIME)
              @interface A {
              }
              """
          )
        );
    }

    @Test
    void conflictExistingImport() {
        rewriteRun(
          //language=java
          java(
            """
              import java.awt.List;
              class T {
                  java.util.List<String> list;
              }
              """
          )
        );
    }

    @Test
    void conflictGenericVariable() {
        rewriteRun(
          //language=java
          java(
            """
              import java.util.List;

              class T<String> {
                  java.lang.String s;
                  List<String> list;
              }
              """
          )
        );
    }

    @SuppressWarnings("TypeParameterHidesVisibleType")
    @Test
    void conflictGenericVariableOnMethod() {
        rewriteRun(
          //language=java
          java(
            """
              import java.util.List;

              class T {
                  <String> void m(java.lang.String s, List<String> list) {
                  }
              }
              """
          )
        );
    }

    @Test
    void qualifiedMethodReference() {
        rewriteRun(
          java(
            //language=java
            """
              import java.util.Collection;
              import java.util.function.Function;

              class T {
                  Function<Collection<?>, Integer> m() {
                      return java.util.Collection::size;
                  }
              }
              """,
            """
              import java.util.Collection;
              import java.util.function.Function;

              class T {
                  Function<Collection<?>, Integer> m() {
                      return Collection::size;
                  }
              }
              """
          )
        );
    }

    @Test
    void subtree() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                  if ("m1".equals(method.getSimpleName())) {
                      doAfterVisit(service(ImportService.class).shortenFullyQualifiedTypeReferencesIn(method));
                  }
                  return super.visitMethodDeclaration(method, ctx);
              }
          })),
          java(
            """
              import java.util.Collection;
              import java.util.function.Function;

              class T {
                  Function<Collection<?>, Integer> m() {
                      return java.util.Collection::size;
                  }
                  Function<Collection<?>, Integer> m1() {
                      return java.util.Collection::size;
                  }
              }
              """,
            """
              import java.util.Collection;
              import java.util.function.Function;

              class T {
                  Function<Collection<?>, Integer> m() {
                      return java.util.Collection::size;
                  }
                  Function<Collection<?>, Integer> m1() {
                      return Collection::size;
                  }
              }
              """
          )
        );
    }

    @Test
    void nestedReferenceCollision() {
        rewriteRun(
          java(
            """
              class List {
                  class A {
                  }
              }
              """
          ),
          java(
            """
              import java.util.ArrayList;

              class Test {
                  void test(List.A l1) {
                      java.util.List<Integer> l2 = new ArrayList<>();
                  }
              }
              """
          )
        );
    }

    @Test
    void deeperNestedReferenceCollision() {
        rewriteRun(
          java(
            """
              class List {
                  class A {
                      class B {
                      }
                  }
              }
              """
          ),
          java(
            """
              import java.util.ArrayList;

              class Test {
                  void test(List.A.B l1) {
                      java.util.List<Integer> l2 = new ArrayList<>();
                  }
              }
              """
          )
        );
    }

    @Test
    void importWithLeadingComment() {
        rewriteRun(
          java(
            """
              package foo;

              /* comment */
              import java.util.List;

              class Test {
                  List<String> l = new java.util.ArrayList<>();
              }
              """,
            """
              package foo;

              /* comment */
              import java.util.ArrayList;
              import java.util.List;

              class Test {
                  List<String> l = new ArrayList<>();
              }
              """
          )
        );
    }

    @Test
    void annotatedFieldAccess() {
        rewriteRun(
          //language=java
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              class Test {
                  java.util. @Anno List<String> l;
              }
              @Target(ElementType.TYPE_USE)
              @interface Anno {}
              """,
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;
              import java.util.List;

              class Test {
                  @Anno List<String> l;
              }
              @Target(ElementType.TYPE_USE)
              @interface Anno {}
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3870")
    @Test
    void typeFullyQualifiedAnnotatedField() {
        rewriteRun(
          java(
            """
              import java.sql.DatabaseMetaData;
              import java.util.List;
              import java.lang.annotation.*;

              class TypeAnnotationTest {
                  protected java.sql.@A DatabaseMetaData metadata;

                  @Target({ElementType.FIELD, ElementType.TYPE_USE, ElementType.TYPE_PARAMETER})
                  private @interface A {
                  }
              }
              """,
            """
              import java.sql.DatabaseMetaData;
              import java.util.List;
              import java.lang.annotation.*;

              class TypeAnnotationTest {
                  protected @A DatabaseMetaData metadata;

                  @Target({ElementType.FIELD, ElementType.TYPE_USE, ElementType.TYPE_PARAMETER})
                  private @interface A {
                  }
              }
              """
          )
        );
    }

    @Test
    void annotation() {
        rewriteRun(
          java(
            """
              class TypeAnnotationTest {
                  @org.jetbrains.annotations.NotNull
                  String test() {}
              }
              """,
            """
              import org.jetbrains.annotations.NotNull;

              class TypeAnnotationTest {
                  @NotNull
                  String test() {}
              }
              """
          )
        );
    }

    @Test
    void inheritedMemberTypeHidesImport() {
        rewriteRun(
          spec -> spec.beforeRecipe(addTypesToSourceSet("main")),
          srcMainJava(java("package a; public class Entry { public static int v() { return 1; } }")),
          // `Entry` in the body is `Map.Entry`, which `AbstractMap` inherits
          srcMainJava(java(
            """
              import java.util.AbstractMap;

              abstract class T extends AbstractMap<String, String> {
                  int v = a.Entry.v();
                  Runnable r = new Runnable() {
                      a.Entry e;

                      @Override
                      public void run() {
                      }
                  };
              }
              """
          )),
          srcMainJava(java(
            """
              import java.util.AbstractMap;

              class U {
                  int v = a.Entry.v();
                  AbstractMap<String, String> m;
              }
              """,
            """
              import a.Entry;

              import java.util.AbstractMap;

              class U {
                  int v = Entry.v();
                  AbstractMap<String, String> m;
              }
              """
          ))
        );
    }

    @Test
    void inheritedMemberTypeInAnonymousClass() {
        rewriteRun(
          spec -> spec.beforeRecipe(addTypesToSourceSet("main")),
          // the raw `Set` keeps the file from naming the inherited type
          srcMainJava(java("package a; public class Entry {}")),
          srcMainJava(java(
            """
              import java.util.AbstractMap;
              import java.util.Set;

              class T {
                  Object m = new AbstractMap<String, String>() {
                      a.Entry e;

                      @Override
                      public Set entrySet() {
                          return null;
                      }
                  };
              }
              """
          ))
        );
    }
}
