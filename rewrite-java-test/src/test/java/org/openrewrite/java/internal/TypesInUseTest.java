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
package org.openrewrite.java.internal;

import org.junit.jupiter.api.Test;
import org.openrewrite.Issue;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.TypeNameMatcher;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.test.RewriteTest;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptySet;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

@SuppressWarnings("ConstantConditions")
class TypesInUseTest implements RewriteTest {

    @Test
    void changingMarkersKeepsTypesInUse() {
        rewriteRun(
          java(
            "class A { java.util.List<String> l; }",
            spec -> spec.afterRecipe(cu -> {
                TypesInUse before = cu.getTypesInUse();
                J.CompilationUnit marked = SearchResult.found(cu);

                TypesInUse after = marked.getTypesInUse();
                assertThat(after).isNotSameAs(before);
                assertThat(after.getCu()).isSameAs(marked);
                assertThat(after.getTypesInUse()).isSameAs(before.getTypesInUse());
                assertThat(after.hasType("java.util.List", false)).isTrue();
                assertThat(marked.withMarkers(marked.getMarkers())).isSameAs(marked);
            })
          )
        );
    }

    @Test
    void methodIndexIgnoresUnknownDeclaringTypes() {
        rewriteRun(
          java(
            "class A { void known() {} }",
            spec -> spec.afterRecipe(cu -> {
                // Foreign-language method types can have no Java declaring type.
                var unknown = new JavaType.Method(null, 0, null, "rubyCall", JavaType.Primitive.Void,
                  emptyList(), emptyList(), emptyList(), emptyList(), null, emptyList()) {
                    @Override
                    public JavaType.FullyQualified getDeclaringType() {
                        return null;
                    }
                };
                var known = cu.getTypesInUse().getDeclaredMethods().stream()
                  .filter(method -> "known".equals(method.getName())).findFirst().orElseThrow();
                Set<JavaType.Method> methods = new LinkedHashSet<>();
                methods.add(unknown);
                methods.add(known);
                TypesInUse types = TypesInUse.of(cu, emptySet(), methods, methods, emptySet());

                assertThat(types.hasMethodUse(new MethodMatcher("java.lang.Runtime exec(..)"))).isFalse();
                assertThat(types.declaresMethod(new MethodMatcher("java.lang.Runtime exec(..)"))).isFalse();
                assertThat(types.hasMethodUse(new MethodMatcher("A known()"))).isTrue();
                assertThat(types.declaresMethod(new MethodMatcher("A known()"))).isTrue();

                methods.remove(known);
                TypesInUse onlyUnknown = TypesInUse.of(cu, emptySet(), methods, methods, emptySet());
                assertThat(onlyUnknown.hasMethodUse(new MethodMatcher("java.lang.Runtime exec(..)"))).isFalse();
                assertThat(onlyUnknown.declaresMethod(new MethodMatcher("A known()"))).isFalse();
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/617")
    @Test
    void findAnnotationArgumentType() {
        rewriteRun(
          java(
            """
              package org.openrewrite.test;

              public @interface YesOrNo {
                  Status status();
                  enum Status {
                      YES, NO
                  }
              }
              """
          ),
          java(
            """
              package org.openrewrite.test;

              import static org.openrewrite.test.YesOrNo.Status.YES;

              @YesOrNo(status = YES)
              public class Foo {}
              """,
            spec -> spec.afterRecipe(cu -> {
                var foundTypes = cu.getTypesInUse().getVariables().stream()
                  .map(v -> TypeUtils.asFullyQualified(v.getType()).getFullyQualifiedName())
                  .toList();
                assertThat(foundTypes).containsExactlyInAnyOrder("org.openrewrite.test.YesOrNo$Status");
            })
          )
        );
    }

    @Test
    void recordsFullyQualifiedJavadocReferencesSeparately() {
        rewriteRun(
          java(
            """
              package org.openrewrite.other;
              public class Target {}
              """
          ),
          java(
            """
              package com.example;
              /**
               * See {@link org.openrewrite.other.Target} for details.
               */
              public class Bar {}
              """,
            spec -> spec.afterRecipe(cu -> {
                TypesInUse tiu = cu.getTypesInUse();

                // Fully qualified Javadoc references stay out of the import-retention set (#5738)...
                assertThat(tiu.getTypesInUse().stream()
                  .filter(t -> t instanceof JavaType.FullyQualified)
                  .map(t -> ((JavaType.FullyQualified) t).getFullyQualifiedName()))
                  .doesNotContain("org.openrewrite.other.Target");

                // ...but their packages are recorded separately so package-renaming recipes can find them.
                assertThat(tiu.hasDocReferenceInPackage("org.openrewrite.other", false)).isTrue();
                assertThat(tiu.hasDocReferenceInPackage("org.openrewrite", false)).isFalse();
                assertThat(tiu.hasDocReferenceInPackage("org.openrewrite", true)).isTrue();
                assertThat(tiu.hasDocReferenceInPackage("com.other", true)).isFalse();
                assertThat(tiu.hasDocReference("org.openrewrite.other.Target")).isTrue();
                assertThat(tiu.hasDocReference("org.openrewrite.other.Other")).isFalse();
            })
          )
        );
    }

    @Test
    void methodMatchingAcrossPatternShapes() {
        rewriteRun(
          java(
            """
              import java.util.Collections;
              import java.util.List;
              class A {
                  void f(List<String> l) {
                      l.add("x");
                      l.get(0);
                      Collections.emptyList();
                      "a".concat("b");
                  }
                  int g() {
                      return 1;
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                TypesInUse tiu = cu.getTypesInUse();

                // Exact method name on a concrete type.
                assertThat(tiu.hasMethodUse(new MethodMatcher("java.util.List add(..)"))).isTrue();
                // Wildcard method name on a concrete type — the case the declaring-type prefix index must cover.
                assertThat(tiu.hasMethodUse(new MethodMatcher("java.util.List *(..)"))).isTrue();
                // Subpackage prefix matches both List and Collections.
                assertThat(tiu.hasMethodUse(new MethodMatcher("java.util..* *(..)"))).isTrue();
                // Mid-string type wildcard yields the weak "java." prefix but still matches.
                assertThat(tiu.hasMethodUse(new MethodMatcher("java.*.List add(..)"))).isTrue();
                // Full type wildcard with a pinned name falls back to a full scan.
                assertThat(tiu.hasMethodUse(new MethodMatcher("*..* concat(..)"))).isTrue();

                // Negative: declaring type is referenced, but the method is not used.
                assertThat(tiu.hasMethodUse(new MethodMatcher("java.util.List remove(..)"))).isFalse();
                // Negative: declaring type is not referenced at all (sorts past every key).
                assertThat(tiu.hasMethodUse(new MethodMatcher("java.util.Map put(..)"))).isFalse();

                // matchOverrides bypasses the prefix index: List.add matches the Collection#add supertype pattern.
                assertThat(tiu.hasMethodUse(new MethodMatcher("java.util.Collection add(..)", true))).isTrue();
                assertThat(tiu.hasMethodUse(new MethodMatcher("java.util.Collection add(..)", false))).isFalse();

                // Declared methods go through the same path.
                assertThat(tiu.declaresMethod(new MethodMatcher("A g()"))).isTrue();
                assertThat(tiu.declaresMethod(new MethodMatcher("A *(..)"))).isTrue();
                assertThat(tiu.declaresMethod(new MethodMatcher("A nonexistent()"))).isFalse();
            })
          )
        );
    }

    @Test
    void genericNamesakesAreDistinctInTypeIndex() {
        rewriteRun(
          java(
            "class A {}",
            spec -> spec.afterRecipe(cu -> {
                JavaType.Class plain = JavaType.ShallowClass.build("System.Action");
                JavaType.Parameterized generic = new JavaType.Parameterized(null,
                  JavaType.ShallowClass.build("System.Action`1"), List.of(JavaType.Primitive.Int));
                TypesInUse plainOnly = TypesInUse.of(cu, Set.of(plain), emptySet(), emptySet(), emptySet());
                TypesInUse genericOnly = TypesInUse.of(cu, Set.of(generic), emptySet(), emptySet(), emptySet());

                assertThat(plainOnly.hasType("System.Action", false)).isTrue();
                assertThat(plainOnly.hasType("System.Action`1", false)).isFalse();
                assertThat(genericOnly.hasType("System.Action`1", false)).isTrue();
                assertThat(genericOnly.hasType("System.Action", false)).isFalse();
                assertThat(plainOnly.hasTypeMatching(TypeNameMatcher.fromPattern("*..Action`1"), false)).isFalse();
                assertThat(genericOnly.hasTypeMatching(TypeNameMatcher.fromPattern("*..Action`1"), false)).isTrue();
                assertThat(genericOnly.hasTypeMatching(TypeNameMatcher.fromPattern("*..Action"), false)).isFalse();
            })
          )
        );
    }

    @Test
    void genericTypeHasNonGenericSupertypeInTypeIndex() {
        rewriteRun(
          java(
            "class A {}",
            spec -> spec.afterRecipe(cu -> {
                JavaType.Class task = JavaType.ShallowClass.build("System.Threading.Tasks.Task");
                JavaType.Parameterized generic = new JavaType.Parameterized(null,
                  JavaType.ShallowClass.build("System.Threading.Tasks.Task`1").withSupertype(task),
                  List.of(JavaType.Primitive.Int));
                TypesInUse genericOnly = TypesInUse.of(cu, Set.of(generic), emptySet(), emptySet(), emptySet());
                TypesInUse plainOnly = TypesInUse.of(cu, Set.of(task), emptySet(), emptySet(), emptySet());

                assertThat(genericOnly.hasType("System.Threading.Tasks.Task`1", false)).isTrue();
                assertThat(genericOnly.hasType("System.Threading.Tasks.Task", false)).isTrue();
                assertThat(plainOnly.hasType("System.Threading.Tasks.Task`1", false)).isFalse();
            })
          )
        );
    }

    @Test
    void genericDeclaringTypesAreDistinctInMethodIndex() {
        rewriteRun(
          java(
            "class A {}",
            spec -> spec.afterRecipe(cu -> {
                JavaType.Method plain = new JavaType.Method(null, 0, JavaType.ShallowClass.build("N.Box"),
                  "Put", JavaType.Primitive.Void, emptyList(), emptyList(), emptyList(), emptyList(), null, emptyList());
                JavaType.Method generic = plain.withDeclaringType(JavaType.ShallowClass.build("N.Box`1"));
                TypesInUse plainOnly = TypesInUse.of(cu, emptySet(), Set.of(plain), Set.of(plain), emptySet());
                TypesInUse genericOnly = TypesInUse.of(cu, emptySet(), Set.of(generic), Set.of(generic), emptySet());
                MethodMatcher plainMatcher = new MethodMatcher("N.Box Put(..)");
                MethodMatcher genericMatcher = new MethodMatcher("N.Box`1 Put(..)");

                assertThat(plainOnly.hasMethodUse(plainMatcher)).isTrue();
                assertThat(plainOnly.hasMethodUse(genericMatcher)).isFalse();
                assertThat(genericOnly.hasMethodUse(genericMatcher)).isTrue();
                assertThat(genericOnly.hasMethodUse(plainMatcher)).isFalse();
                assertThat(plainOnly.declaresMethod(plainMatcher)).isTrue();
                assertThat(plainOnly.declaresMethod(genericMatcher)).isFalse();
                assertThat(genericOnly.declaresMethod(genericMatcher)).isTrue();
                assertThat(genericOnly.declaresMethod(plainMatcher)).isFalse();
            })
          )
        );
    }

    @Test
    void publicFactoryReturnsInstanceWithSuppliedSets() {
        rewriteRun(
          java(
            """
              package org.openrewrite.test;
              public class Foo {}
              """,
            spec -> spec.afterRecipe(cu -> {
                Set<JavaType> types = emptySet();
                Set<JavaType.Method> declaredMethods = emptySet();
                Set<JavaType.Method> usedMethods = emptySet();
                Set<JavaType.Variable> variables = emptySet();

                TypesInUse tiu = TypesInUse.of(cu, types, declaredMethods, usedMethods, variables);

                assertThat(tiu.getCu()).isSameAs(cu);
                assertThat(tiu.getTypesInUse()).isSameAs(types);
                assertThat(tiu.getDeclaredMethods()).isSameAs(declaredMethods);
                assertThat(tiu.getUsedMethods()).isSameAs(usedMethods);
                assertThat(tiu.getVariables()).isSameAs(variables);
            })
          )
        );
    }

    @Test
    void stringLiteralBeforeStringClassKeepsStringSupertypes() {
        rewriteRun(
          java(
            """
              class A {
                  String s() { return "s"; }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType stringClass = cu.getTypesInUse().getTypesInUse().stream()
                  .filter(t -> TypeUtils.isOfClassType(t, "java.lang.String"))
                  .findFirst().orElseThrow();
                // `getTypesInUse()` is identity-hashed, so pin the order in which the literal comes first
                Set<JavaType> types = new LinkedHashSet<>();
                types.add(JavaType.Primitive.String);
                types.add(stringClass);

                TypesInUse tiu = TypesInUse.of(cu, types, emptySet(), emptySet(), emptySet());

                assertThat(tiu.hasType("java.io.Serializable", false)).isTrue();
            })
          )
        );
    }

}
