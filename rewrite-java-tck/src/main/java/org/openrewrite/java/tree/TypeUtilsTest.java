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
package org.openrewrite.java.tree;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MinimumJava11;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpec;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.function.Consumer;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.java.tree.TypeUtils.ComparisonContext.BOUND;
import static org.openrewrite.java.tree.TypeUtils.ComparisonContext.INFER;
import static org.openrewrite.test.RewriteTest.toRecipe;

@SuppressWarnings("ConstantConditions")
class TypeUtilsTest implements RewriteTest {

    static Consumer<SourceSpec<J.CompilationUnit>> typeIsPresent() {
        return s -> s.afterRecipe(cu -> {
            var fooMethodType = ((J.MethodDeclaration) cu.getClasses().get(0).getBody().getStatements().get(0)).getMethodType();
            assertThat(TypeUtils.findOverriddenMethod(fooMethodType)).isPresent();
        });
    }

    @Test
    void assignabilityWithRecursiveIntersectionBounds() {
        rewriteRun(
          java(
            """
              interface Type<T extends Type<T>> {}
              interface NumericType<T extends NumericType<T>> extends Type<T> {}
              interface RealType<T extends RealType<T>> extends NumericType<T> {}
              interface NativeType<T extends NativeType<T>> extends Type<T> {}
              class UnsignedShortType implements RealType<UnsignedShortType>, NativeType<UnsignedShortType> {}
              class Test {
                  static <T> T type(T value) { return value; }
                  <T extends RealType<T> & NativeType<T>> boolean test(T value) {
                      return UnsignedShortType.class.isInstance(type(value));
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                    J.MethodInvocation m = super.visitMethodInvocation(method, p);
                    if ("isInstance".equals(m.getSimpleName())) {
                        var target = ((J.FieldAccess) m.getSelect()).getTarget().getType();
                        var operand = (JavaType.GenericTypeVariable) m.getArguments().get(0).getType();
                        for (var bound : operand.getBounds()) {
                            assertThat(TypeUtils.isAssignableTo(target, bound)).isFalse();
                            assertThat(TypeUtils.isAssignableTo(bound, target)).isFalse();
                        }
                    }
                    return m;
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void comparisonContextUsesIdentityForRecursiveTypeGraphs() {
        var first = recursiveTypeVariable();
        var second = recursiveTypeVariable();
        var context = BOUND.enterComparison(first, first);

        assertThat(context.isComparing(first, first)).isTrue();
        assertThat(context.isComparing(second, second)).isFalse();
        assertThat(context.enterComparison(second, second).isComparing(first, first)).isTrue();
        assertThat(context.enterComparison(second, second).isComparing(second, second)).isTrue();
        assertThat(TypeUtils.isOfType(first, second)).isTrue();
        assertThat(first).isEqualTo(second);
        assertThat(second).isEqualTo(first);
        assertThat(first).isNotEqualTo(recursiveTypeVariable("NativeType"));
        assertThat(first).isNotEqualTo(second.withName("U"));
        assertThat(first).isNotEqualTo(second.withVariance(JavaType.GenericTypeVariable.Variance.INVARIANT));
    }

    @Test
    void inferenceContextRecognizesRebuiltRecursiveGraphs() {
        var first = recursiveTypeVariable();
        var second = recursiveTypeVariable();
        var rebuiltFirst = recursiveTypeVariable();
        var rebuiltSecond = recursiveTypeVariable();
        var context = TypeUtils.ComparisonContext.INFER.enterComparison(first, second);

        assertThat(context.isComparing(rebuiltFirst, rebuiltSecond)).isTrue();
        assertThat(context.flipInference().isComparing(rebuiltFirst, rebuiltSecond)).isTrue();
        assertThat(context.isComparing(rebuiltFirst, recursiveTypeVariable("NativeType"))).isFalse();
        assertThat(context.isComparing(rebuiltFirst.withName("U"), rebuiltSecond)).isFalse();
        assertThat(context.isComparing(rebuiltFirst.withVariance(JavaType.GenericTypeVariable.Variance.INVARIANT), rebuiltSecond)).isFalse();
    }

    private static JavaType.GenericTypeVariable recursiveTypeVariable() {
        return recursiveTypeVariable("RealType");
    }

    private static JavaType.GenericTypeVariable recursiveTypeVariable(String boundName) {
        var variable = new JavaType.GenericTypeVariable(null, "T",
          JavaType.GenericTypeVariable.Variance.COVARIANT, emptyList());
        var bound = new JavaType.Parameterized(null, JavaType.ShallowClass.build(boundName), singletonList(variable));
        return variable.unsafeSet("T", JavaType.GenericTypeVariable.Variance.COVARIANT, singletonList(bound));
    }

    @Test
    void isOverrideBasicInterface() {
        rewriteRun(
          java(
            """
              interface Interface {
                  void foo();
              }
              """
          ),
          java(
            """
              class Clazz implements Interface {
                  @Override void foo() { }
              }
              """,
            typeIsPresent()
          )
        );
    }

    @Test
    void isOverrideBasicInheritance() {
        rewriteRun(
          java(
            """
              class Superclass {
                  void foo() { }
              }
              """
          ),
          java(
            """
              class Clazz extends Superclass {
                  @Override void foo() { }
              }
              """,
            typeIsPresent()
          )
        );
    }

    @Test
    void isOverrideOnlyVisible() {
        rewriteRun(
          java(
            """
              package foo;
              public class Superclass {
                  void foo() { }
              }
              """
          ),
          java(
            """
              package bar;
              import foo.Superclass;
              class Clazz extends Superclass {
                  public void foo() { }
              }
              """,
            s -> s.afterRecipe(cu -> {
                var fooMethodType = ((J.MethodDeclaration) cu.getClasses().get(0).getBody().getStatements().get(0)).getMethodType();
                assertThat(TypeUtils.findOverriddenMethod(fooMethodType)).isEmpty();
            })
          )
        );
    }

    @Test
    void isOverrideProtectedInDifferentPackage() {
        rewriteRun(
          java(
            """
              package foo;
              public class Superclass {
                  protected void foo() { }
              }
              """
          ),
          java(
            """
              package bar;
              import foo.Superclass;
              class Clazz extends Superclass {
                  @Override protected void foo() { }
              }
              """,
            typeIsPresent()
          )
        );
    }

    @Test
    void isNotOverrideOfProtectedObjectMethodFromInterface() {
        rewriteRun(
          java(
            """
              interface Reproducer extends Cloneable {
                  Reproducer clone();
              }
              """,
            s -> s.afterRecipe(cu -> {
                var cloneMethodType = ((J.MethodDeclaration) cu.getClasses().get(0).getBody().getStatements().get(0)).getMethodType();
                assertThat(TypeUtils.findOverriddenMethod(cloneMethodType)).isEmpty();
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1759")
    @Test
    void isOverrideParameterizedInterface() {
        rewriteRun(
          java(
            """
              import java.util.Comparator;

              class TestComparator implements Comparator<String> {
                  @Override public int compare(String o1, String o2) {
                      return 0;
                  }
              }
              """,
            typeIsPresent()
          )
        );
    }

    @Test
    void isOverrideParameterizedMethod() {
        rewriteRun(
          java(
            """
              interface Interface {
                  <T> void foo(T t);
              }
              """
          ),
          java(
            """
              class Clazz implements Interface {
                  @Override <T> void foo(T t) { }
              }
              """,
            typeIsPresent()
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1782")
    @Test
    void isOverrideConsidersTypeParameterPositions() {
        rewriteRun(
          java(
            """
              interface Interface <T, Y> {
                   void foo(Y y, T t);
              }
              """
          ),
          java(
            """
              class Clazz implements Interface<Integer, String> {
                  void foo(Integer t, String y) { }

                  @Override
                  void foo(String y, Integer t) { }
              }
              """,
            s -> s.afterRecipe(cu -> {
                var methods = cu.getClasses().get(0).getBody().getStatements();
                assertThat(TypeUtils.findOverriddenMethod(((J.MethodDeclaration) methods.get(0)).getMethodType())).isEmpty();
                assertThat(TypeUtils.findOverriddenMethod(((J.MethodDeclaration) methods.get(1)).getMethodType())).isPresent();
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-static-analysis/issues/877")
    @Test
    void qualifiedAndSimpleNamesOfAConstant() {
        rewriteRun(
          java(
            """
              import java.nio.charset.Charset;
              import static java.nio.charset.StandardCharsets.UTF_8;

              class Test {
                  Charset qualified = java.nio.charset.StandardCharsets.UTF_8;
                  Charset simple = UTF_8;
                  Charset other = java.nio.charset.StandardCharsets.US_ASCII;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<Expression> initializers = initializers(cu);
                for (Expression e : initializers) {
                    assertThat(TypeUtils.isFieldDeclaredBy(e, "java.nio.charset.StandardCharsets")).isTrue();
                    assertThat(TypeUtils.isFieldDeclaredBy(e, "java.nio.charset.Charset")).isFalse();
                }
                assertThat(TypeUtils.isFieldDeclaredBy(initializers.get(0), "java.nio.charset.StandardCharsets", "UTF_8")).isTrue();
                assertThat(TypeUtils.isFieldDeclaredBy(initializers.get(1), "java.nio.charset.StandardCharsets", "UTF_8")).isTrue();
                assertThat(TypeUtils.isFieldDeclaredBy(initializers.get(2), "java.nio.charset.StandardCharsets", "UTF_8")).isFalse();
            })
          )
        );
    }

    @Test
    void enumValue() {
        rewriteRun(
          java(
            """
              import java.util.concurrent.TimeUnit;

              class Test {
                  TimeUnit unit = TimeUnit.SECONDS;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Expression e = initializers(cu).get(0);
                J.Identifier name = ((J.FieldAccess) e).getName();
                assertThat(TypeUtils.isFieldDeclaredBy(e, "java.util.concurrent.TimeUnit", "SECONDS")).isTrue();
                assertThat(TypeUtils.isFieldDeclaredBy(name.getFieldType(), "java.util.concurrent.TimeUnit")).isTrue();
                assertThat(TypeUtils.isFieldDeclaredBy(name.getFieldType(), "java.util.concurrent.TimeUnit", "MINUTES")).isFalse();
            })
          )
        );
    }

    @Test
    void localVariableIsNotAFieldEvenWhenItsMethodReturnsTheClass() {
        rewriteRun(
          java(
            """
              import java.util.concurrent.TimeUnit;

              class Test {
                  TimeUnit unit() {
                      TimeUnit u = TimeUnit.SECONDS;
                      TimeUnit copy = u;
                      return copy;
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Expression u = initializers(cu).get(1);
                assertThat(u).isInstanceOf(J.Identifier.class);
                // The owner of a local variable is its method, whose return type is TimeUnit
                assertThat(TypeUtils.isOfClassType(((J.Identifier) u).getFieldType().getOwner(), "java.util.concurrent.TimeUnit")).isTrue();
                assertThat(TypeUtils.isFieldDeclaredBy(u, "java.util.concurrent.TimeUnit")).isFalse();
            })
          )
        );
    }

    @Test
    void constantStaticallyImportedThroughASubtype() {
        rewriteRun(
          java(
            """
              package a;

              public class Parent {
                  public static final String INHERITED = "inherited";
                  public static final String HIDDEN = "parent";
              }
              """
          ),
          java(
            """
              package a;

              public class Child extends Parent {
                  public static final String HIDDEN = "child";
              }
              """
          ),
          java(
            """
              import a.Child;

              import static a.Child.HIDDEN;
              import static a.Child.INHERITED;

              class Test {
                  String inherited = INHERITED;
                  String hidden = HIDDEN;
                  String qualified = Child.INHERITED;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                // Child inherits the field without declaring it, however the code reaches it
                for (Expression inherited : asList(initializers(cu).get(0), initializers(cu).get(2))) {
                    assertThat(TypeUtils.isFieldDeclaredBy(inherited, "a.Parent")).isTrue();
                    assertThat(TypeUtils.isFieldDeclaredBy(inherited, "a.Parent", "INHERITED")).isTrue();
                    assertThat(TypeUtils.isFieldDeclaredBy(inherited, "a.Child", "INHERITED")).isFalse();
                }

                Expression hidden = initializers(cu).get(1);
                assertThat(TypeUtils.isFieldDeclaredBy(hidden, "a.Parent", "HIDDEN")).isFalse();
                assertThat(TypeUtils.isFieldDeclaredBy(hidden, "a.Child", "HIDDEN")).isTrue();
            })
          )
        );
    }

    @Test
    void constantStaticallyImportedPastAFieldTheSubtypeDoesNotInherit() {
        rewriteRun(
          java(
            """
              package a;

              public interface Settings {
                  String KEY = "settings";
              }
              """
          ),
          java(
            """
              package a;

              public class Root {
                  public static final String KEY = "root";
              }
              """
          ),
          java(
            """
              package a;

              public class PrivateKey extends Root {
                  private static final String KEY = "private";
              }
              """
          ),
          java(
            """
              package b;

              public class PackagePrivateKey {
                  static final String KEY = "package-private";
              }
              """
          ),
          java(
            """
              package a;

              public class BelowPrivate extends PrivateKey implements Settings {
              }
              """
          ),
          java(
            """
              package a;

              public class BelowPackagePrivate extends b.PackagePrivateKey implements Settings {
              }
              """
          ),
          java(
            """
              import static a.BelowPrivate.KEY;

              class Test {
                  String key = KEY;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Expression key = initializers(cu).get(0);
                assertThat(TypeUtils.isFieldDeclaredBy(key, "a.Settings", "KEY")).isTrue();
                assertThat(TypeUtils.isFieldDeclaredBy(key, "a.PrivateKey", "KEY")).isFalse();
                assertThat(TypeUtils.isFieldDeclaredBy(key, "a.Root", "KEY")).isFalse();
            })
          ),
          java(
            """
              import static a.BelowPackagePrivate.KEY;

              class OtherTest {
                  String key = KEY;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                Expression key = initializers(cu).get(0);
                assertThat(TypeUtils.isFieldDeclaredBy(key, "a.Settings", "KEY")).isTrue();
                assertThat(TypeUtils.isFieldDeclaredBy(key, "b.PackagePrivateKey", "KEY")).isFalse();
            })
          )
        );
    }

    @Test
    void notAField() {
        rewriteRun(
          java(
            """
              class Test {
                  String s = "x".trim();
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(TypeUtils.isFieldDeclaredBy(initializers(cu).get(0), "java.lang.String")).isFalse();
                assertThat(TypeUtils.isFieldDeclaredBy((Expression) null, "java.lang.String")).isFalse();
                assertThat(TypeUtils.isFieldDeclaredBy((JavaType.Variable) null, "java.lang.String")).isFalse();
            })
          )
        );
    }

    private static List<Expression> initializers(J.CompilationUnit cu) {
        List<Expression> initializers = new ArrayList<>();
        new JavaIsoVisitor<List<Expression>>() {
            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, List<Expression> list) {
                if (variable.getInitializer() != null) {
                    list.add(variable.getInitializer());
                }
                return super.visitVariable(variable, list);
            }
        }.visit(cu, initializers);
        return initializers;
    }

    @Test
    void everySupertypeNearestFirst() {
        rewriteRun(
          java(
            """
              interface I { void foo(); }
              interface J { void foo(); }
              abstract class A implements I { public void foo() {} }
              abstract class B extends A { public void foo() {} }
              class C extends B implements J {
                  public void foo() {}
              }
              """,
            overriddenBy("C", "foo", "B", "J", "A", "I")
          )
        );
    }

    @Test
    void sharedSupertypeOnce() {
        rewriteRun(
          java(
            """
              interface I { void foo(); }
              interface J extends I {}
              interface K extends I {}
              class C implements J, K {
                  public void foo() {}
              }
              """,
            overriddenBy("C", "foo", "I")
          )
        );
    }

    @Test
    void methodsOfObject() {
        rewriteRun(
          java(
            """
              class A { public String toString() { return "A"; } }
              class C extends A {
                  public String toString() { return "C"; }
              }
              """,
            overriddenBy("C", "toString", "A", "java.lang.Object")
          )
        );
    }

    @Test
    void genericParameter() {
        rewriteRun(
          java(
            """
              abstract class Base<T> { abstract void accept(T t); }
              class C extends Base<String> {
                  void accept(String s) {}
              }
              """,
            overriddenBy("C", "accept", "Base")
          )
        );
    }

    @Test
    void sameVisibilityRulesAsFindOverriddenMethod() {
        rewriteRun(
          java(
            """
              package foo;
              public class A {
                  void packagePrivate() {}
                  private void hidden() {}
                  static void utility() {}
                  protected void prot() {}
              }
              """
          ),
          java(
            """
              package bar;
              public class B extends foo.A {
                  void packagePrivate() {}
                  void hidden() {}
                  static void utility() {}
                  protected void prot() {}
              }
              """
          ),
          java(
            """
              package bar;
              class C extends B {
                  void packagePrivate() {}
                  void hidden() {}
                  protected void prot() {}
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                // foo.A's package-private method is invisible from bar, B's is not
                assertThat(declaringTypes(declaredMethod(cu, "C", "packagePrivate"))).containsExactly("bar.B");
                assertThat(declaringTypes(declaredMethod(cu, "C", "hidden"))).containsExactly("bar.B");
                assertThat(declaringTypes(declaredMethod(cu, "C", "prot"))).containsExactly("bar.B", "foo.A");
            })
          )
        );
    }

    @Test
    void replacesClimbingFindOverriddenMethod() {
        rewriteRun(
          java(
            """
              class A { void foo() {} }
              class B extends A { void foo() {} }
              class C extends B {
                  void foo() {}
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                JavaType.Method foo = declaredMethod(cu, "C", "foo");
                List<JavaType.Method> overridden = TypeUtils.findOverriddenMethods(foo);
                JavaType.Method current = foo;
                for (JavaType.Method m : overridden) {
                    current = TypeUtils.findOverriddenMethod(current).get();
                    assertThat(m).isSameAs(current);
                }
                assertThat(TypeUtils.findOverriddenMethod(current)).isEmpty();
            })
          )
        );
    }

    @Test
    void noneOverridden() {
        rewriteRun(
          java(
            """
              class C {
                  void foo() {}
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(TypeUtils.findOverriddenMethods(declaredMethod(cu, "C", "foo"))).isEmpty();
                assertThat(TypeUtils.findOverriddenMethods(null)).isEmpty();
            })
          )
        );
    }

    private static Consumer<SourceSpec<J.CompilationUnit>> overriddenBy(String clazz, String method, String... declaringTypes) {
        return spec -> spec.afterRecipe(cu ->
          assertThat(declaringTypes(declaredMethod(cu, clazz, method))).containsExactly(declaringTypes));
    }

    private static List<String> declaringTypes(JavaType.Method method) {
        return TypeUtils.findOverriddenMethods(method).stream()
          .map(m -> m.getDeclaringType().getFullyQualifiedName())
          .collect(toList());
    }

    private static JavaType.Method declaredMethod(J.CompilationUnit cu, String clazz, String name) {
        JavaType.Method[] found = new JavaType.Method[1];
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration m, Integer p) {
                J.ClassDeclaration c = getCursor().firstEnclosing(J.ClassDeclaration.class);
                if (c != null && c.getSimpleName().equals(clazz) && m.getSimpleName().equals(name)) {
                    found[0] = m.getMethodType();
                }
                return m;
            }
        }.visit(cu, 0);
        assertThat(found[0]).as("%s.%s", clazz, name).isNotNull();
        return found[0];
    }

    @Test
    void overrideThroughTypeArgumentsBoundOverSeveralLevels() {
        rewriteRun(
          java(
            """
              class A<T> { void f(T t) {} }
              class B<U> extends A<U> {}
              class B2<V> extends B<V> {}
              class C extends B<String> { void f(String s) {} }
              class D extends B2<String> { void f(String s) {} }
              class E<W> extends B<W> { void f(W w) {} }
              class F extends B<Integer> { void f(String s) {} }
              interface I<T> { void g(T t); }
              interface J<U> extends I<U> {}
              class G implements J<String> { public void g(String s) {} }
              """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(declaringTypes(declaredMethod(cu, "C", "f"))).containsExactly("A");
                assertThat(declaringTypes(declaredMethod(cu, "D", "f"))).containsExactly("A");
                assertThat(declaringTypes(declaredMethod(cu, "E", "f"))).containsExactly("A");
                assertThat(declaringTypes(declaredMethod(cu, "G", "g"))).containsExactly("I");
                assertThat(TypeUtils.findOverriddenMethod(declaredMethod(cu, "C", "f"))).isPresent();
                assertThat(TypeUtils.isOverride(declaredMethod(cu, "D", "f"))).isTrue();
                assertThat(TypeUtils.isOverride(declaredMethod(cu, "G", "g"))).isTrue();
                // B<Integer> binds T to Integer, so f(String) overloads rather than overrides
                assertThat(TypeUtils.isOverride(declaredMethod(cu, "F", "f"))).isFalse();
                assertThat(TypeUtils.findOverriddenMethods(declaredMethod(cu, "F", "f"))).isEmpty();
            })
          )
        );
    }

    @Test
    void isOfTypeIgnoringGenericsMatchesRawCollectionInvocation() {
        rewriteRun(
          java(
            """
              import java.util.Collection;
              import java.util.Map;
              import java.util.Set;

              class Main {
                  Main(Map templates) {
                      compileTemplates(templates.keySet(), templates.values());
                  }

                  private Set<String> compileTemplates(Set<String> compiledParam, Collection<String> toCheck) {
                      return compiledParam;
                  }
              }
              """,
            s -> s.afterRecipe(cu -> {
                // `templates` is raw, so the call is an unchecked invocation: javac erases the
                // result type of `compileTemplates` to raw `Set`, so the recorded usage is neither
                // `==` nor `.equals` to the declaration, but it is the same method ignoring generics.
                JavaType.Method declaration = methodType(cu, "compileTemplates");
                JavaType.Method use = usedMethod(cu, "compileTemplates");
                assertThat(declaration).isNotEqualTo(use);
                assertThat(TypeUtils.isOfTypeIgnoringGenerics(declaration, use)).isTrue();
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-static-analysis/issues/877")
    @Test
    void isOfTypeIgnoringGenericsMatchesParameterizedMapInvocation() {
        rewriteRun(
          java(
            """
              import java.util.Collection;
              import java.util.Map;
              import java.util.Set;

              class Main {
                  Main(Map<String, String> templates) {
                      compileTemplates(templates.keySet(), templates.values());
                  }

                  private Set<String> compileTemplates(Set<String> compiledParam, Collection<String> toCheck) {
                      return compiledParam;
                  }
              }
              """,
            s -> s.afterRecipe(cu -> {
                JavaType.Method declaration = methodType(cu, "compileTemplates");
                assertThat(TypeUtils.isOfTypeIgnoringGenerics(declaration, usedMethod(cu, "compileTemplates"))).isTrue();
            })
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1536")
    @Test
    void isOfTypeIgnoringGenericsMatchesGenericOverloads() {
        rewriteRun(
          java(
            """
              public class TestClass {
                  void method() {
                      checkMethodInUse("String", "String");
                  }

                  private static void checkMethodInUse(String arg0, String arg1) {
                  }

                  private static <T> void checkMethodInUse(String arg0, T arg1) {
                  }
              }
              """,
            s -> s.afterRecipe(cu -> {
                var statements = cu.getClasses().get(0).getBody().getStatements();
                JavaType.Method nonGenericOverload = ((J.MethodDeclaration) statements.get(1)).getMethodType();
                JavaType.Method genericOverload = ((J.MethodDeclaration) statements.get(2)).getMethodType();
                JavaType.Method use = usedMethod(cu, "checkMethodInUse");

                // The call binds to the non-generic overload, but a use ignoring generics matches
                // both overloads: the generic parameter `T` is treated as a wildcard. This keeps a
                // generic method that is actually invoked from looking unused.
                assertThat(TypeUtils.isOfTypeIgnoringGenerics(nonGenericOverload, use)).isTrue();
                assertThat(TypeUtils.isOfTypeIgnoringGenerics(genericOverload, use)).isTrue();
            })
          )
        );
    }

    @Test
    void isOfTypeIgnoringGenericsDistinguishesDifferentMethods() {
        rewriteRun(
          java(
            """
              class Main {
                  void method() {
                      a("x");
                  }

                  private void a(String s) {
                  }

                  private void a(Integer i) {
                  }

                  private void b(String s) {
                  }
              }
              """,
            s -> s.afterRecipe(cu -> {
                var statements = cu.getClasses().get(0).getBody().getStatements();
                JavaType.Method aString = ((J.MethodDeclaration) statements.get(1)).getMethodType();
                JavaType.Method aInteger = ((J.MethodDeclaration) statements.get(2)).getMethodType();
                JavaType.Method b = ((J.MethodDeclaration) statements.get(3)).getMethodType();
                JavaType.Method use = usedMethod(cu, "a");

                assertThat(TypeUtils.isOfTypeIgnoringGenerics(aString, use)).isTrue();
                // Differing parameter type and differing name are not matched.
                assertThat(TypeUtils.isOfTypeIgnoringGenerics(aInteger, use)).isFalse();
                assertThat(TypeUtils.isOfTypeIgnoringGenerics(b, use)).isFalse();
            })
          )
        );
    }

    private static JavaType.Method methodType(J.CompilationUnit cu, String name) {
        return cu.getClasses().get(0).getBody().getStatements().stream()
          .filter(J.MethodDeclaration.class::isInstance)
          .map(J.MethodDeclaration.class::cast)
          .map(J.MethodDeclaration::getMethodType)
          .filter(m -> m != null && name.equals(m.getName()))
          .findFirst()
          .orElseThrow(() -> new AssertionError("No method declaration named " + name));
    }

    private static JavaType.Method usedMethod(J.CompilationUnit cu, String name) {
        return cu.getTypesInUse().getUsedMethods().stream()
          .filter(m -> name.equals(m.getName()))
          .findFirst()
          .orElseThrow(() -> new AssertionError("No used method named " + name));
    }

    @Test
    void arrayIsFullyQualifiedOfType() {
        rewriteRun(
          java(
            """
              class Test {
                  Integer[][] integer1;
                  Integer[] integer2;
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, Object o) {
                    assertThat(multiVariable.getTypeExpression().getType()).isInstanceOf(JavaType.Array.class);
                    assertThat(TypeUtils.isOfClassType(multiVariable.getTypeExpression().getType(), "java.lang.Integer")).isTrue();
                    return super.visitVariableDeclarations(multiVariable, o);
                }

                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Object o) {
                    assertThat(variable.getVariableType().getType()).isInstanceOf(JavaType.Array.class);
                    return super.visitVariable(variable, o);
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @Test
    void isFullyQualifiedOfType() {
        rewriteRun(
          java(
            """
              class Test {
                  Integer integer1;
                  Integer integer2;
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Object o) {
                    assertThat(variable.getVariableType().getType()).isInstanceOf(JavaType.Class.class);
                    return super.visitVariable(variable, o);
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @Test
    void methodWithAnnotationsIsOfType() {
        rewriteRun(
          java(
            """
              class Test {
                  @Deprecated
                  void foo() {}
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, Object o) {
                    assertThat(TypeUtils.isOfType(method.getMethodType(), method.getMethodType())).isTrue();
                    assertThat(TypeUtils.isOfType(method.getMethodType().withAnnotations(emptyList()), method.getMethodType())).isTrue();
                    assertThat(TypeUtils.isOfType(method.getMethodType(), method.getMethodType().withAnnotations(emptyList()))).isTrue();
                    return method;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @Test
    void annotationArrayElementValuesWithoutValuesAreOfSameType() {
        // Hand-built because the parser routes through `ArrayElementValue.from`, which sets
        // exactly one of the two arrays; an RPC peer builds the type directly and can set neither.
        JavaType.Method element = new JavaType.Method(null, 0L, JavaType.ShallowClass.build("com.example.Foo"),
          "value", JavaType.Primitive.String, emptyList(), emptyList(), emptyList(), emptyList(), null, emptyList());
        JavaType.Annotation neither = annotationWithArray(element, null, null);
        JavaType.Annotation empty = annotationWithArray(element, new Object[0], null);
        JavaType.Annotation constants = annotationWithArray(element, new Object[]{"a"}, null);
        JavaType.Annotation references = annotationWithArray(element, null,
          new JavaType[]{JavaType.ShallowClass.build("java.lang.String")});

        assertTrue(TypeUtils.isOfType(neither, annotationWithArray(element, null, null)));
        assertTrue(TypeUtils.isOfType(neither, empty));
        assertTrue(TypeUtils.isOfType(empty, neither));

        assertFalse(TypeUtils.isOfType(neither, constants));
        assertFalse(TypeUtils.isOfType(neither, references));
    }

    private static JavaType.Annotation annotationWithArray(JavaType.Method element, Object @Nullable [] constantValues,
                                                           JavaType @Nullable [] referenceValues) {
        return new JavaType.Annotation(JavaType.ShallowClass.build("com.example.Foo"),
          singletonList(new JavaType.Annotation.ArrayElementValue(element, constantValues, referenceValues)));
    }

    @Test
    void isParameterizedTypeOfType() {
        rewriteRun(
          java(
            """
              class Test {
                  java.util.List<Integer> li;
                  java.util.List<Object> lo;
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, Object o) {
                    J.VariableDeclarations.NamedVariable li = ((J.VariableDeclarations) classDecl.getBody().getStatements().get(0)).getVariables().get(0);
                    J.VariableDeclarations.NamedVariable lo = ((J.VariableDeclarations) classDecl.getBody().getStatements().get(1)).getVariables().get(0);
                    var listIntegerType = ((JavaType.Parameterized) li.getVariableType().getType());
                    var listObjectType = ((JavaType.Parameterized) lo.getVariableType().getType());

                    assertThat(TypeUtils.isAssignableTo(listIntegerType.getType(), listIntegerType)).isTrue();
                    assertThat(TypeUtils.isAssignableTo(listObjectType, listIntegerType)).isFalse();
                    assertThat(TypeUtils.isAssignableTo(listIntegerType, listObjectType)).isFalse();
                    return classDecl;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @Test
    void isAssignableToWildcard() {
        rewriteRun(
          java(
            """
              class Test {
                  java.util.List<?> l = new java.util.ArrayList<String>();
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Object o) {
                    var wildcardList = (JavaType.Parameterized) variable.getVariableType().getType();
                    JavaType.FullyQualified rawList = wildcardList.getType();
                    var stringArrayList = (JavaType.Parameterized) variable.getInitializer().getType();
                    assertThat(TypeUtils.isAssignableTo(wildcardList, stringArrayList)).isTrue();
                    assertThat(TypeUtils.isAssignableTo(wildcardList, stringArrayList)).isTrue();
                    assertThat(TypeUtils.isAssignableTo(wildcardList, rawList)).isTrue();
                    return variable;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1857")
    @Test
    void isParameterizedTypeWithShallowClassesOfType() {
        rewriteRun(
          java(
            """
              class Test {
                  java.util.List<Integer> integer1;
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Object o) {
                    JavaType varType = variable.getVariableType().getType();
                    assertThat(varType).isInstanceOf(JavaType.Parameterized.class);
                    var shallowParameterizedType = new JavaType.Parameterized(null, JavaType.ShallowClass.build("java.util.List"),
                      singletonList(JavaType.ShallowClass.build("java.lang.Integer")));
                    assertThat(TypeUtils.isOfType(varType, shallowParameterizedType)).isTrue();
                    return super.visitVariable(variable, o);
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @Test
    void isAssignableToGenericTypeVariable1() {
        rewriteRun(
          java(
            """
              import java.util.Map;
              import java.util.function.Supplier;

              class Test {
                  <K, V> void m(Supplier<? extends Map<K, ? extends V>> map) {
                  }
                  void foo() {
                      Map<String, Integer> map = null;
                      m(() -> map);
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Object o) {
                    JavaType paramType = method.getMethodType().getParameterTypes().get(0);
                    assertThat(paramType).isInstanceOf(JavaType.Parameterized.class);
                    JavaType argType = method.getArguments().get(0).getType();
                    assertThat(argType).isInstanceOf(JavaType.Parameterized.class);
                    assertThat(TypeUtils.isAssignableTo(paramType, argType)).isTrue();
                    return method;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @MinimumJava11
    @Test
    void isAssignableToGenericTypeVariable2() {
        rewriteRun(
          java(
            """
              import java.util.Collection;
              import java.util.List;

              class Test {
                  public <T extends Collection<String>> T test() {
                      return (T) get();
                  }
                  public List<String> get() {
                      return List.of("a", "b", "c");
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, Object o) {
                    if ("test".equals(method.getSimpleName())) {
                        var return_ = (J.Return) method.getBody().getStatements().get(0);
                        var cast = (J.TypeCast) return_.getExpression();
                        assertThat(TypeUtils.isAssignableTo(cast.getType(), cast.getExpression().getType(), BOUND)).isFalse();
                        assertThat(TypeUtils.isAssignableTo(cast.getType(), cast.getExpression().getType(), INFER)).isTrue();
                    }
                    return method;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @Test
    void isAssignableToGenericTypeVariable3() {
        rewriteRun(
          java(
            """
              import java.util.Collection;
              import java.util.List;

              import static java.util.Collections.singletonList;

              class Test<T extends Collection<String>> {

                  void consumeClass(T collection) {
                  }

                  <T extends Collection<String>> void consumeMethod(T collection) {
                  }

                  void test() {
                      List<String> list = singletonList("hello");
                      consumeMethod(null);
                      consumeClass(null);
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, Object o) {
                    if ("test".equals(method.getSimpleName())) {
                        J.Block block = getCursor().getParentTreeCursor().getValue();
                        var consumeClass = (J.MethodDeclaration) block.getStatements().get(0);
                        var consumeMethod = (J.MethodDeclaration) block.getStatements().get(1);
                        J.VariableDeclarations.NamedVariable list = ((J.VariableDeclarations) method.getBody().getStatements().get(0)).getVariables().get(0);
                        JavaType consumeClassParamType = ((J.VariableDeclarations) consumeClass.getParameters().get(0)).getVariables().get(0).getType();
                        JavaType consumeMethodParamType = ((J.VariableDeclarations) consumeMethod.getParameters().get(0)).getVariables().get(0).getType();

                        assertThat(TypeUtils.isAssignableTo(consumeClassParamType, list.getType(), INFER)).isTrue();
                        assertThat(TypeUtils.isAssignableTo(consumeMethodParamType, list.getType(), INFER)).isTrue();
                    }
                    return method;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @Test
    void isAssignableToLong() {
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.Long));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.Int));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.Short));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.Char));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.Byte));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.Double));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.Float));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.Boolean));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.None));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.Void));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.String));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Long, JavaType.Primitive.Null));
    }

    @Test
    void isAssignableToInt() {
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.Long));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.Int));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.Short));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.Char));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.Byte));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.Double));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.Float));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.Boolean));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.None));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.Void));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.String));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Int, JavaType.Primitive.Null));
    }

    @Test
    void isAssignableToShort() {
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.Long));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.Int));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.Short));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.Char));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.Byte));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.Double));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.Float));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.Boolean));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.None));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.Void));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.String));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Short, JavaType.Primitive.Null));
    }

    @Test
    void isAssignableToChar() {
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.Long));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.Int));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.Short));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.Char));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.Byte));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.Double));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.Float));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.Boolean));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.None));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.Void));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.String));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Char, JavaType.Primitive.Null));
    }

    @Test
    void isAssignableToByte() {
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.Long));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.Int));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.Short));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.Char));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.Byte));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.Double));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.Float));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.Boolean));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.None));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.Void));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.String));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Byte, JavaType.Primitive.Null));
    }

    @Test
    void isAssignableToDouble() {
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.Long));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.Int));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.Short));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.Char));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.Byte));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.Double));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.Float));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.Boolean));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.None));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.Void));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.String));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Double, JavaType.Primitive.Null));
    }

    @Test
    void isAssignableToFloat() {
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.Long));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.Int));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.Short));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.Char));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.Byte));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.Double));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.Float));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.Boolean));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.None));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.Void));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.String));
        assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Float, JavaType.Primitive.Null));
    }

    @Test
    void isAssignableToBoolean() {
        EnumSet<JavaType.Primitive> others = EnumSet.complementOf(EnumSet.of(JavaType.Primitive.Boolean));
        for (JavaType.Primitive other : others) {
            assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Boolean, other));
        }
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Boolean, JavaType.Primitive.Boolean));
    }

    @Test
    void arrayIsAssignableToObject() {
        rewriteRun(
          java(
            """
              class Test {
                  Object o;
                  Object[] oa;
                  String[] sa;
                  int[] ia;
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<ExecutionContext>() {
                @Override
                public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, ExecutionContext ctx) {
                    var o = (J.VariableDeclarations) classDecl.getBody().getStatements().get(0);
                    var oa = (J.VariableDeclarations) classDecl.getBody().getStatements().get(1);
                    var sa = (J.VariableDeclarations) classDecl.getBody().getStatements().get(2);
                    var ia = (J.VariableDeclarations) classDecl.getBody().getStatements().get(3);
                    JavaType object = o.getType();
                    JavaType objectArray = oa.getType();
                    JavaType stringArray = sa.getType();
                    JavaType intArray = ia.getType();
                    assertThat(TypeUtils.isAssignableTo(object, objectArray)).isTrue();
                    assertThat(TypeUtils.isAssignableTo(object, stringArray)).isTrue();
                    assertThat(TypeUtils.isAssignableTo(objectArray, stringArray)).isTrue();
                    assertThat(TypeUtils.isAssignableTo(stringArray, objectArray)).isFalse();
                    assertThat(TypeUtils.isAssignableTo(object, intArray)).isTrue();
                    assertThat(TypeUtils.isAssignableTo(objectArray, intArray)).isFalse();
                    return classDecl;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @Test
    void isAssignableToNone() {
        EnumSet<JavaType.Primitive> others = EnumSet.complementOf(EnumSet.of(JavaType.Primitive.None));
        for (JavaType.Primitive other : others) {
            assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.None, other));
        }
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.None, JavaType.Primitive.None));
    }

    @Test
    void isAssignableToVoid() {
        EnumSet<JavaType.Primitive> others = EnumSet.complementOf(EnumSet.of(JavaType.Primitive.Void));
        for (JavaType.Primitive other : others) {
            assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.Void, other));
        }
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.Void, JavaType.Primitive.Void));
    }

    @Test
    void isAssignableToString() {
        EnumSet<JavaType.Primitive> others = EnumSet.complementOf(EnumSet.of(JavaType.Primitive.String, JavaType.Primitive.Null));
        for (JavaType.Primitive other : others) {
            assertFalse(TypeUtils.isAssignableTo(JavaType.Primitive.String, other));
        }
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.String, JavaType.Primitive.String));
        assertTrue(TypeUtils.isAssignableTo(JavaType.Primitive.String, JavaType.Primitive.Null));
    }

    @Test
    void isAssignableToPrimitiveArrays() {
        JavaType.Array intArray = new JavaType.Array(null, JavaType.Primitive.Int, null);
        JavaType.Array longArray = new JavaType.Array(null, JavaType.Primitive.Long, null);
        assertTrue(TypeUtils.isAssignableTo(intArray, intArray));
        assertFalse(TypeUtils.isAssignableTo(longArray, intArray));
        assertFalse(TypeUtils.isAssignableTo(intArray, longArray));
    }

    @Test
    void isAssignableToNonPrimitiveArrays() {
        rewriteRun(
          java(
            """
              class Test {
                  Object[] oa;
                  String[] sa;
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, Object o) {
                    var oa = (J.VariableDeclarations) classDecl.getBody().getStatements().get(0);
                    var sa = (J.VariableDeclarations) classDecl.getBody().getStatements().get(1);
                    JavaType objectArray = oa.getType();
                    JavaType stringArray = sa.getType();
                    assertTrue(TypeUtils.isAssignableTo(objectArray, objectArray));
                    assertFalse(TypeUtils.isAssignableTo(stringArray, objectArray));
                    assertTrue(TypeUtils.isAssignableTo(objectArray, stringArray));
                    return classDecl;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @SuppressWarnings("RedundantCast")
    @Test
    void isAssignableFromIntersection() {
        rewriteRun(
          java(
            """
              import java.io.Serializable;

              class Test {
                  Object o1 = (Serializable & Runnable) null;
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Object o) {
                    JavaType variableType = variable.getVariableType().getType();
                    assertThat(variableType).satisfies(
                      type -> assertThat(type).isInstanceOf(JavaType.Class.class),
                      type -> assertThat(((JavaType.Class) type).getFullyQualifiedName()).isEqualTo("java.lang.Object")
                    );
                    var typeCast = (J.TypeCast) variable.getInitializer();
                    assertThat(typeCast.getType()).satisfies(
                      type -> assertThat(type).isInstanceOf(JavaType.Intersection.class),
                      type -> assertThat(((JavaType.Intersection) type).getBounds()).satisfiesExactly(
                        bound -> assertThat(((JavaType.Class) bound).getFullyQualifiedName()).isEqualTo("java.io.Serializable"),
                        bound -> assertThat(((JavaType.Class) bound).getFullyQualifiedName()).isEqualTo("java.lang.Runnable")
                      ),
                      type -> assertThat(((JavaType.Intersection) type).getBounds()).allSatisfy(
                        bound -> {
                            assertThat(TypeUtils.isAssignableTo(bound, type)).isTrue();
                            assertThat(TypeUtils.isAssignableTo(((JavaType.FullyQualified) bound).getFullyQualifiedName(), type)).isTrue();
                        }
                      ),
                      type -> assertThat(TypeUtils.isAssignableTo(JavaType.ShallowClass.build("java.lang.Object"), type)).isTrue(),
                      type -> assertThat(TypeUtils.isAssignableTo("java.lang.Object", type)).isTrue()
                    );
                    return variable;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4405")
    @Test
    void isWellFormedType() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, ExecutionContext ctx) {
                  assertThat(cu.getTypesInUse().getTypesInUse()).allMatch(TypeUtils::isWellFormedType);
                  return cu;
              }
          })),
          java(
            """
              import java.io.Serializable;

              class Test {
                  static <T extends Serializable &
                          Comparable<T>> T method0() {
                      return null;
                  }

                  static <T extends Serializable> T method1() {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void typeToString() {
        rewriteRun(
          java(
            """
              import java.io.*;
              import java.util.*;

              @SuppressWarnings("all")
              public class Test<A extends B, B extends Number, C extends Comparable<? super C> & Serializable> {

                  // Plain generics
                  A a;
                  B b;
                  C c;

                  // Parameterized
                  Optional<A> oa;
                  Optional<B> ob;
                  Optional<C> oc;

                  // Wildcards
                  Optional<?> ow;
                  Optional<? extends A> oea;
                  Optional<? extends B> oeb;
                  Optional<? extends C> oec;
                  Optional<? super A> osa;
                  Optional<? super B> osb;
                  Optional<? super C> osc;

                  // === Raw types ===
                  List rawList;
                  Map rawMap;

                  // === Recursive generic ===
                  static class Recursive<T extends Comparable<T>> {}
                  Recursive<Recursive<String>> rec;

                  // === Arrays ===
                  int[] intArray;
                  boolean[] boolArray;
                  String[] stringArray;
                  Map<?, String>[][] wildcardArray;
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, Object o) {
                    try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                        assertions.toGenericTypeString("A").isEqualTo("A extends B");
                        assertions.toGenericTypeString("B").isEqualTo("B extends java.lang.Number");
                        assertions.toGenericTypeString("C").isEqualTo("C extends java.lang.Comparable<? super C> & java.io.Serializable");

                        assertions.toString("int").isEqualTo("int");
                        assertions.toString("long").isEqualTo("long");
                        assertions.toString("double").isEqualTo("double");
                        assertions.toString("boolean").isEqualTo("boolean");

                        assertions.toString("A").isEqualTo("A");
                        assertions.toString("B").isEqualTo("B");
                        assertions.toString("C").isEqualTo("C");

                        assertions.toString("Optional<A>").isEqualTo("java.util.Optional<A>");
                        assertions.toString("Optional<B>").isEqualTo("java.util.Optional<B>");
                        assertions.toString("Optional<C>").isEqualTo("java.util.Optional<C>");

                        assertions.toString("Optional<?>").isEqualTo("java.util.Optional<?>");
                        assertions.toString("Optional<? extends A>").isEqualTo("java.util.Optional<? extends A>");
                        assertions.toString("Optional<? extends B>").isEqualTo("java.util.Optional<? extends B>");
                        assertions.toString("Optional<? extends C>").isEqualTo("java.util.Optional<? extends C>");
                        assertions.toString("Optional<? super A>").isEqualTo("java.util.Optional<? super A>");
                        assertions.toString("Optional<? super B>").isEqualTo("java.util.Optional<? super B>");
                        assertions.toString("Optional<? super C>").isEqualTo("java.util.Optional<? super C>");

                        assertions.toString("List").isEqualTo("java.util.List");
                        assertions.toString("Map").isEqualTo("java.util.Map");

                        assertions.toString("Recursive<Recursive<String>>").isEqualTo("Test$Recursive<Test$Recursive<java.lang.String>>");

                        assertions.toString("int[]").isEqualTo("int[]");
                        assertions.toString("boolean[]").isEqualTo("boolean[]");
                        assertions.toString("String[]").isEqualTo("java.lang.String[]");
                        assertions.toString("Map<?, String>[][]").isEqualTo("java.util.Map<?, java.lang.String>[][]");
                    }
                    return cu;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @MinimumJava11
    @Test
    void typeToString2() {
        rewriteRun(
          java(
            """
              import java.io.*;
              import java.util.*;

              @SuppressWarnings("all")
              public class Test {
                  void test() {
                      var intersection = (Cloneable & Serializable) null;
                      try {} catch (NullPointerException | IllegalArgumentException exception) {}
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, Object o) {
                    try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                        assertions.toString("intersection").isEqualTo("java.lang.Cloneable & java.io.Serializable");
                        assertions.toString("exception").isEqualTo("java.lang.RuntimeException");
                        assertions.toString("NullPointerException | IllegalArgumentException").isEqualTo("java.lang.NullPointerException | java.lang.IllegalArgumentException");
                    }
                    return cu;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5289")
    @Test
    void toStringRecursiveType() {
        rewriteRun(
          java(
            """
              import java.io.*;
              import java.util.*;

              abstract class Rec<T extends Rec<T>> {}

              abstract class One<TwoT extends Two<TwoT, OneT>, OneT extends One<TwoT, OneT>> {}
              abstract class Two<TwoT extends Two<TwoT, OneT>, OneT extends One<TwoT, OneT>> {}

              @SuppressWarnings("all")
              public class Test {
                  void run(Rec<?> r, One<?, ?> m) {
                      Optional.of(r).get();
                      Optional.of(m).get();

                      Optional.of(r).ifPresent(sr -> {});
                      Optional.of(m).ifPresent(sm -> {});
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, Object o) {
                    try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                        assertions.toString("r").isEqualTo("Rec<?>");
                        assertions.toString("Optional.of(r)").isEqualTo("java.util.Optional<Rec<?>>");
                        assertions.toString("Optional.of(r).get()").isEqualTo("Rec<?>");
                        assertions.toString("sr").isEqualTo("Rec<?>");

                        assertions.toString("m").isEqualTo("One<?, ?>");
                        assertions.toString("Optional.of(m)").isEqualTo("java.util.Optional<One<?, ?>>");
                        assertions.toString("Optional.of(m).get()").isEqualTo("One<?, ?>");
                        assertions.toString("sm").isEqualTo("One<?, ?>");
                    }
                    return cu;
                }
            }.visit(cu, new InMemoryExecutionContext()))
          )
        );
    }

    @SuppressWarnings("rawtypes")
    @Test
    void isOfType() {
        rewriteRun(
          java(
            """
              import java.util.List;
              import java.util.Map;

              class Test<T extends Number, U extends List<String>, V extends U, X> {
                  Integer integer;
                  int[] intArray;
                  Integer[] integerArray;
                  String[] stringArray;
                  List<String>[] genericArray;
                  Integer[][] nestedArray;
                  T[] tArray;
                  U[] uArray;
                  V[] vArray;
                  X[] xArray;

                  T numberType;
                  U listType;
                  V nestedListType;
                  X generic;

                  List<T> numberList;
                  List<String> listString;
                  Map<String, T> stringToNumberMap;
                  Map<String, X> stringToGenericMap;

                  List<? extends Number> extendsNumberList;
                  List<? super Integer> superIntegerList;

                  Map<String, List<Map<Integer, String>>> complexNested;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                  try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                      // 1. Primitive exact matches
                      assertions.isOfType("int", "int").isTrue();
                      assertions.isOfType("int", "Integer").isFalse();
                      assertions.isOfType("Integer", "int").isFalse();

                      // 2. Array matches
                      assertions.isOfType("int[]", "int[]").isTrue();
                      assertions.isOfType("Integer[]", "Integer[]").isTrue();
                      assertions.isOfType("Integer[]", "int[]").isFalse();
                      assertions.isOfType("int[]", "Integer[]").isFalse();
                      assertions.isOfType("Integer[][]", "Integer[][]").isTrue();
                      assertions.isOfType("List<String>[]", "List<String>[]").isTrue();
                      assertions.isOfType("List<String>[]", "String[]").isFalse();
                      assertions.isOfType("int[]", "String[]").isFalse();
                      assertions.isOfType("List<String>[]", "String[]").isFalse();

                      // 3. Generic array matches
                      assertions.isOfType("T[]", "T[]").isTrue();
                      assertions.isOfType("U[]", "U[]").isTrue();
                      assertions.isOfType("T[]", "Integer[]").isFalse();
                      assertions.isOfType("U[]", "List<String>[]").isFalse();
                      assertions.isOfType("Integer[][]", "T[]").isFalse();
                      assertions.isOfType("T[]", "Integer[][]").isFalse();
                      assertions.isOfType("U[]", "Integer[][]").isFalse();
                      assertions.isOfType("U[]", "V[]").isFalse();
                      assertions.isOfType("V[]", "U[]").isFalse();
                      assertions.isOfType("Integer[][]", "int[]").isFalse();

                      // 4. Type variable matches <T extends Number, U extends List<String>, V extends U>
                      assertions.isOfType("T", "T").isTrue();
                      assertions.isOfType("U", "U").isTrue();
                      assertions.isOfType("V", "V").isTrue();
                      assertions.isOfType("T", "Integer").isFalse();
                      assertions.isOfType("T", "Integer").isFalse();
                      assertions.isOfType("U", "V").isFalse();
                      assertions.isOfType("T", "U").isFalse();

                      // 5. Parameterized types
                      assertions.isOfType("List<T>", "List<T>").isTrue();
                      assertions.isOfType("List<? extends Number>", "List<? extends Number>").isTrue();
                      assertions.isOfType("Map<String, List<Map<Integer, String>>>", "Map<String, List<Map<Integer, String>>>").isTrue();
                      assertions.isOfType("List<T>", "List<? extends Number>").isFalse();
                      assertions.isOfType("List<? extends Number>", "List<T>").isFalse();

                      // 6. With INFER mode <T extends Number, U extends List<String>, V extends U>
                      assertions.isOfType("T", "Integer", INFER).isTrue();
                      assertions.isOfType("U", "Integer", INFER).isFalse();
                      assertions.isOfType("U", "List<String>", INFER).isTrue();
                      assertions.isOfType("V", "List<String>", INFER).isTrue();
                      assertions.isOfType("T", "Integer[]", INFER).isFalse();
                      assertions.isOfType("X", "Integer[]", INFER).isTrue();
                      assertions.isOfType("T", "int[]", INFER).isFalse();
                      assertions.isOfType("X", "int[]", INFER).isTrue();
                      assertions.isOfType("T[]", "int[]", INFER).isFalse();
                      assertions.isOfType("X[]", "int[]", INFER).isFalse();
                      assertions.isOfType("T[]", "Integer[]", INFER).isTrue();
                      assertions.isOfType("X[]", "Integer[]", INFER).isTrue();
                      assertions.isOfType("U[]", "List<String>[]", INFER).isTrue();
                      assertions.isOfType("V[]", "List<String>[]", INFER).isTrue();
                      assertions.isOfType("Integer[][]", "T[]", INFER).isFalse();
                      assertions.isOfType("X[]", "Integer[][]", INFER).isTrue();
                      assertions.isOfType("T[]", "Integer[][]", INFER).isFalse();
                      assertions.isOfType("U[]", "V[]", INFER).isTrue();
                      assertions.isOfType("V[]", "U[]", INFER).isTrue();
                      assertions.isOfType("Integer[][]", "int[]", INFER).isFalse();
                      assertions.isOfType("Map<String, T>", "Map<String, List<Map<Integer, String>>>", INFER).isFalse();
                      assertions.isOfType("Map<String, X>", "Map<String, List<Map<Integer, String>>>", INFER).isTrue();
                      assertions.isOfType("Map<String, List<Map<Integer, String>>>", "Map<String, T>", INFER).isFalse();
                  }
              }
            )
          )
        );
    }

    @Test
    void isClassAssignableTo() {
        rewriteRun(
          java(
            """
              import java.io.Serializable;
              import java.util.ArrayList;
              import java.util.Collection;
              import java.util.List;

              @SuppressWarnings("all")
              class Test<T extends Number & Serializable, U> {
                  Integer integer;
                  Boolean bool;
                  Double bool;
                  Number number;
                  Cloneable cloneable;
                  Serializable serializable;
                  String[] array;

                  Object obj;
                  String str;
                  List listRaw;
                  Collection collectionRaw;
                  ArrayList arrayListRaw;
                  List<String> listString;
                  T genericBounded;
                  U generic;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                  try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                      // Boxed from primitives
                      assertions.isAssignableTo("Integer", "int").isTrue();
                      assertions.isAssignableTo("Number", "int").isTrue();
                      assertions.isAssignableTo("Serializable", "int").isTrue();
                      assertions.isAssignableTo("Boolean", "boolean").isTrue();
                      assertions.isAssignableTo("Number", "boolean").isFalse();
                      assertions.isAssignableTo("Serializable", "boolean").isTrue();
                      assertions.isAssignableTo("Double", "double").isTrue();
                      assertions.isAssignableTo("Number", "double").isTrue();
                      assertions.isAssignableTo("Serializable", "double").isTrue();
                      assertions.isAssignableTo("String", "int").isFalse();

                      // FullyQualified direct
                      assertions.isAssignableTo("Object", "String").isTrue();
                      assertions.isAssignableTo("String", "Object").isFalse();
                      assertions.isAssignableTo("List", "String").isFalse();

                      // Null type (assignable to any reference type)
                      assertions.isAssignableTo("String", "null").isTrue();
                      assertions.isAssignableTo("List", "null").isTrue();

                      // Parameterized type to raw type
                      assertions.isAssignableTo("List", "List<String>").isTrue();

                      // Class to interface
                      assertions.isAssignableTo("Serializable", "String").isTrue();
                      assertions.isAssignableTo("Collection", "ArrayList").isTrue();

                      // Interface to class
                      assertions.isAssignableTo("String", "Serializable").isFalse();

                      // Array assignability
                      assertions.isAssignableTo("Object", "String[]").isTrue();
                      assertions.isAssignableTo("Cloneable", "String[]").isTrue();
                      assertions.isAssignableTo("Serializable", "String[]").isTrue();

                      // Generic type <T extends Number & Serializable, U>
                      assertions.isAssignableTo("Serializable", "T").isTrue();
                      assertions.isAssignableTo("Number", "T").isTrue();
                      assertions.isAssignableTo("String", "T").isFalse();
                      assertions.isAssignableTo("Object", "T").isTrue();
                      assertions.isAssignableTo("Number", "U").isFalse();
                      assertions.isAssignableTo("Number", "U").isFalse();
                      assertions.isAssignableTo("Object", "U").isTrue();
                  }
              }
            )
          )
        );
    }

    @SuppressWarnings("rawtypes")
    @Test
    void isParameterizedAssignableTo() {
        rewriteRun(
          java(
            """
              import java.util.*;
              import java.util.function.Supplier;

              class Test<T, U extends T, N extends Number, CS extends CharSequence> {
                  ArrayList v1;
                  Comparable<?> v2;
                  Comparable<ImplementsComparable> v3;
                  Comparable<Number> v4;
                  Comparable<String> v5;
                  ComparableSupplier<String, Number> v6;
                  ExtendsComparable v7;
                  List v8;
                  List<? extends CharSequence> v9;
                  List<? extends List<? extends CharSequence>> v10;
                  List<? super String> v11;
                  List<? super CharSequence> v25;
                  List<? super T> v26;
                  List<? super U> v27;
                  List<?> v12;
                  List<CS> v13;
                  List<CharSequence> v14;
                  List<List<? extends CharSequence>> v15;
                  List<List<String>> v16;
                  List<N> v17;
                  List<String> v18;
                  List<T> v19;
                  List<U> v20;
                  MySupplier<Number> v21;
                  Supplier<Number> v22;
                  Supplier<String> v23;
                  ImplementsComparable v24;
                  Map<N, N> mapNN;
                  Map<String, String> mapSS;
                  Map<Integer, Integer> mapII;
                  Map<Long, Integer> mapLI;

                  static abstract class ImplementsComparable implements Comparable<ImplementsComparable> {}
                  static abstract class ExtendsComparable extends ImplementsComparable {}
                  static abstract class MySupplier<T> implements Supplier<T> {}
                  static abstract class ComparableSupplier<T, U> extends MySupplier<U> implements Comparable<T> {}
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                  try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                      // 1. Generic Variance
                      assertions.isAssignableTo("List<? extends CharSequence>", "List<String>").isTrue();
                      assertions.isAssignableTo("List<String>", "List<? extends CharSequence>").isFalse();
                      assertions.isAssignableTo("List<? super String>", "List<CharSequence>").isTrue();

                      // 2. Wildcards and Raw Types
                      assertions.isAssignableTo("List<?>", "List<String>").isTrue();
                      assertions.isAssignableTo("List<?>", "ArrayList").isTrue();
                      assertions.isAssignableTo("List<String>", "List").isFalse(); // We don't allow unsafe assignments
                      assertions.isAssignableTo("List<?>", "List").isTrue(); // Except for wildcards

                      // 3. Type Hierarchy with Generics (String, Number)
                      assertions.isAssignableTo("Comparable<?>", "ImplementsComparable").isTrue();
                      assertions.isAssignableTo("Comparable<ImplementsComparable>", "ImplementsComparable").isTrue();
                      assertions.isAssignableTo("Comparable<ImplementsComparable>", "ExtendsComparable").isTrue();
                      assertions.isAssignableTo("Comparable<?>", "ExtendsComparable").isTrue();
                      assertions.isAssignableTo("Comparable<String>", "ExtendsComparable").isFalse();

                      assertions.isAssignableTo("Comparable<String>", "ComparableSupplier<String, Number>").isTrue();
                      assertions.isAssignableTo("Comparable<Number>", "ComparableSupplier<String, Number>").isFalse();
                      assertions.isAssignableTo("Supplier<Number>", "ComparableSupplier<String, Number>").isTrue();
                      assertions.isAssignableTo("Supplier<String>", "ComparableSupplier<String, Number>").isFalse();
                      assertions.isAssignableTo("MySupplier<Number>", "ComparableSupplier<String, Number>").isTrue();
                      assertions.isAssignableTo("Comparable<?>", "ComparableSupplier<String, Number>").isTrue();

                      // 4. Type Variables
                      assertions.isAssignableTo("List<T>", "List<String>").isFalse();
                      assertions.isAssignableTo("List<T>", "List<U>").isFalse();
                      assertions.isAssignableTo("List<? extends CharSequence>", "List<CS>").isTrue();
                      assertions.isAssignableTo("List<? super U>", "List<? super T>").isTrue();
                      assertions.isAssignableTo("List<? super String>", "List<? super CharSequence>").isTrue();
                      assertions.isAssignableTo("List<? super T>", "List<? super U>").isFalse();
                      assertions.isAssignableTo("List<? super CharSequence>", "List<? super String>").isFalse();

                      // 5. Edge Cases
                      assertions.isAssignableTo("List<? extends List<? extends CharSequence>>", "List<List<String>>").isTrue();
                      assertions.isAssignableTo("List<List<? extends CharSequence>>", "List<List<String>>").isFalse();

                      // 6. Inference Mode
                      assertions.isAssignableTo("List<T>", "List<String>", INFER).isTrue();
                      assertions.isAssignableTo("List<CS>", "List<String>", INFER).isTrue();
                      assertions.isAssignableTo("List<N>", "List<String>", INFER).isFalse();
                      assertions.isAssignableTo("List<? super T>", "List<? super String>", INFER).isTrue();
                      assertions.isAssignableTo("Map<N, N>", "Map<String, String>", INFER).isFalse();
                      assertions.isAssignableTo("Map<N, N>", "Map<Integer, Integer>", INFER).isTrue();
                      assertions.isAssignableTo("Map<N, N>", "Map<Long, Integer>", INFER).isTrue(); // This should be false
                  }
              }
            )
          )
        );
    }

    @Test
    void isAssignableToArray() {
        rewriteRun(
          java(
            """
              class Test<T extends CharSequence, U, V extends Number> {
                  Object[] objectArray;
                  String[] stringArray;
                  CharSequence[] charSequenceArray;
                  int[] intArray;
                  double[] doubleArray;
                  Integer[] integerArray;
                  Double[][] double2DArray;
                  Number[][] number2DArray;
                  Object[][] object2DArray;
                  String[][] string2DArray;
                  T[] genericCsArray;
                  U[] genericArray;
                  V[] genericNumericArray;
                  U generic;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                  try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                      // Identity and exact match
                      assertions.isAssignableTo("String[]", "String[]").isTrue();

                      // Covariant assignability of reference types
                      assertions.isAssignableTo("Object[]", "String[]").isTrue();
                      assertions.isAssignableTo("CharSequence[]", "String[]").isTrue();

                      // Reverse should fail
                      assertions.isAssignableTo("String[]", "Object[]").isFalse();
                      assertions.isAssignableTo("String[]", "CharSequence[]").isFalse();

                      // Primitive arrays are not assignable to Object[]
                      assertions.isAssignableTo("Object[]", "int[]").isFalse();
                      assertions.isAssignableTo("Object[]", "Integer[]").isTrue();

                      // Primitive identity
                      assertions.isAssignableTo("int[]", "int[]").isTrue();
                      assertions.isAssignableTo("int[]", "Integer[]").isFalse();
                      assertions.isAssignableTo("Integer[]", "int[]").isFalse();

                      // Different primitives are not assignable
                      assertions.isAssignableTo("int[]", "double[]").isFalse();

                      // 2D array covariance
                      assertions.isAssignableTo("Object[][]", "String[][]").isTrue();
                      assertions.isAssignableTo("Number[][]", "Double[][]").isTrue();
                      assertions.isAssignableTo("Double[][]", "Number[][]").isFalse();

                      // Incompatible inner dimension
                      assertions.isAssignableTo("Number[][]", "Integer[]").isFalse();

                      // Generics: <T extends CharSequence, U>
                      assertions.isAssignableTo("T[]", "String[]").isFalse();
                      assertions.isAssignableTo("T[]", "CharSequence[]").isFalse();
                      assertions.isAssignableTo("Object[]", "T[]").isTrue();
                      assertions.isAssignableTo("CharSequence[]", "T[]").isTrue();
                      assertions.isAssignableTo("U[]", "CharSequence[]").isFalse();
                      assertions.isAssignableTo("Object[]", "U[]").isTrue();

                      // Infer mode: <T extends CharSequence, U>
                      assertions.isAssignableTo("T[]", "String[]", INFER).isTrue();
                      assertions.isAssignableTo("T[]", "CharSequence[]", INFER).isTrue();
                      assertions.isAssignableTo("T[]", "String[][]", INFER).isFalse();

                      assertions.isAssignableTo("U", "String[]", INFER).isTrue();
                      assertions.isAssignableTo("U", "CharSequence[]", INFER).isTrue();
                      assertions.isAssignableTo("U", "String[][]", INFER).isTrue();
                      assertions.isAssignableTo("U", "int[]", INFER).isTrue();
                      assertions.isAssignableTo("U", "double[]", INFER).isTrue();

                      assertions.isAssignableTo("U[]", "String[]", INFER).isTrue();
                      assertions.isAssignableTo("U[]", "CharSequence[]", INFER).isTrue();
                      assertions.isAssignableTo("U[]", "String[][]", INFER).isTrue();
                      assertions.isAssignableTo("U[]", "int[]", INFER).isFalse();
                      assertions.isAssignableTo("V[]", "int[]", INFER).isFalse();
                      assertions.isAssignableTo("V[]", "Integer[]", INFER).isTrue();
                      assertions.isAssignableTo("U[]", "double[]", INFER).isFalse();
                  }
              }
            )
          )
        );
    }

    @Test
    void isAssignableToPrimitive() {
        rewriteRun(
          java(
            """
              class Test<T, U extends Number> {
                  Byte boxedByte;
                  Character boxedChar;
                  Short boxedShort;
                  Integer boxedInt;
                  Long boxedLong;
                  Float boxedFloat;
                  Double boxedDouble;
                  Boolean boxedBoolean;

                  T genericT;
                  U genericU;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                  try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                      // Direct primitive assignability
                      assertions.isAssignableTo("int", "byte").isTrue();
                      assertions.isAssignableTo("int", "char").isTrue();
                      assertions.isAssignableTo("int", "short").isTrue();
                      assertions.isAssignableTo("int", "int").isTrue();
                      assertions.isAssignableTo("int", "long").isFalse();
                      assertions.isAssignableTo("float", "int").isTrue();
                      assertions.isAssignableTo("double", "float").isTrue();
                      assertions.isAssignableTo("float", "double").isFalse();

                      // Boolean isn't compatible with numeric types
                      assertions.isAssignableTo("int", "boolean").isFalse();
                      assertions.isAssignableTo("boolean", "boolean").isTrue();
                      assertions.isAssignableTo("boolean", "int").isFalse();

                      // Auto-unboxing
                      assertions.isAssignableTo("int", "Integer").isTrue();
                      assertions.isAssignableTo("double", "Double").isTrue();
                      assertions.isAssignableTo("boolean", "Boolean").isTrue();
                      assertions.isAssignableTo("Integer", "int").isTrue();
                      assertions.isAssignableTo("Double", "double").isTrue();
                      assertions.isAssignableTo("Boolean", "boolean").isTrue();

                      // Mismatched boxed types
                      assertions.isAssignableTo("int", "Boolean").isFalse();
                      assertions.isAssignableTo("boolean", "Integer").isFalse();
                      assertions.isAssignableTo("Boolean", "int").isFalse();
                      assertions.isAssignableTo("Integer", "boolean").isFalse();

                      // Generics <T, U extends Number>
                      assertions.isAssignableTo("T", "byte", INFER).isTrue();
                      assertions.isAssignableTo("T", "short", INFER).isTrue();
                      assertions.isAssignableTo("T", "char", INFER).isTrue();
                      assertions.isAssignableTo("T", "int", INFER).isTrue();
                      assertions.isAssignableTo("T", "long", INFER).isTrue();
                      assertions.isAssignableTo("T", "float", INFER).isTrue();
                      assertions.isAssignableTo("T", "double", INFER).isTrue();
                      assertions.isAssignableTo("T", "boolean", INFER).isTrue();

                      assertions.isAssignableTo("U", "byte", INFER).isTrue();
                      assertions.isAssignableTo("U", "short", INFER).isTrue();
                      assertions.isAssignableTo("U", "int", INFER).isTrue();
                      assertions.isAssignableTo("U", "long", INFER).isTrue();
                      assertions.isAssignableTo("U", "float", INFER).isTrue();
                      assertions.isAssignableTo("U", "double", INFER).isTrue();
                      assertions.isAssignableTo("U", "char", INFER).isFalse();
                      assertions.isAssignableTo("U", "boolean", INFER).isFalse();
                  }
              }
            )
          )
        );
    }

    @Test
    void isAssignableToLeavesTheTypesItResolvesUnchanged() {
        rewriteRun(
          java(
            """
              import java.util.List;

              abstract class Box<T> implements Comparable<List<? extends T>> {
                  void test(Box<? extends T> other) {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.ClassDeclaration box = cu.getClasses().get(0);
                JavaType.FullyQualified comparable = box.getType().getInterfaces().get(0);
                J.MethodDeclaration test = (J.MethodDeclaration) box.getBody().getStatements().get(0);
                JavaType other = test.getMethodType().getParameterTypes().get(0);

                assertThat(TypeUtils.isAssignableTo(comparable, other)).isFalse();
                assertThat(comparable).hasToString("java.lang.Comparable<java.util.List<Generic{? extends Generic{T}}>>");
                assertThat(other).hasToString("Box<Generic{? extends Generic{T}}>");
            })
          )
        );
    }

    @Test
    void isAssignableToResolvesRepeatedTypeArguments() {
        rewriteRun(
          java(
            """
              import java.util.*;

              class Test {
                  Comparable<Map<List<String>, List<String>>> nested;
                  Comparable<Map<String, String>> flat;
                  NestedBox<String> nestedBox;
                  FlatBox<String> flatBox;

                  static abstract class NestedBox<T> implements Comparable<Map<List<T>, List<T>>> {}
                  static abstract class FlatBox<T> implements Comparable<Map<T, T>> {}
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                    assertions.isAssignableTo("Comparable<Map<List<String>, List<String>>>", "NestedBox<String>").isTrue();
                    assertions.isAssignableTo("Comparable<Map<String, String>>", "FlatBox<String>").isTrue();
                }
            })
          )
        );
    }

    @Test
    void isAssignableToSupertypeUsingEnclosingTypeVariable() {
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
                J.ClassDeclaration outer = cu.getClasses().get(0);
                J.VariableDeclarations supplier = (J.VariableDeclarations) outer.getBody().getStatements().get(1);
                JavaType inner = supplier.getVariables().get(0).getInitializer().getType();

                assertThat(TypeUtils.isAssignableTo(supplier.getType(), inner)).isTrue();
            })
          )
        );
    }

    @Test
    void isAssignableToGenericTypeVariable() {
        rewriteRun(
          java(
            """
              class Test {
                  class A<T, U extends T, V extends U, X> {
                      T t;
                      U u;
                      V v;
                      X x;
                  }

                  class B<T, U extends T, V extends U, X> {
                      T t;
                      U u;
                      V v;
                      X x;
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                  try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                      // 1. Same variable name
                      assertions.isAssignableTo("T", "T").isTrue();
                      assertions.isAssignableTo("U", "U").isTrue();
                      assertions.isOfType("T", "T").isTrue();

                      // 2. Different variables with compatible bounds
                      // class <T, U extends T, V extends U>
                      assertions.isAssignableTo("T", "U").isTrue(); // U is assignable to T
                      assertions.isAssignableTo("U", "T").isFalse(); // T not assignable to U (U more specific)
                      assertions.isAssignableTo("T", "V").isTrue(); // V -> U -> T
                      assertions.isAssignableTo("U", "V").isTrue(); // V -> U
                      assertions.isAssignableTo("V", "T").isFalse(); // T is more general

                      // 3. Unrelated variables
                      // class <T, X>
                      assertions.isAssignableTo("T", "X").isFalse();
                      assertions.isAssignableTo("X", "T").isFalse();

                      // 4. isOfType tests for completeness
                      assertions.isOfType("T", "T").isTrue();
                      assertions.isOfType("U", "U").isTrue();
                      assertions.isOfType("T", "U").isFalse();
                      assertions.isOfType("U", "T").isFalse();
                  }
              }
            )
          )
        );
    }

    @Test
    void recursiveTypes() {
        rewriteRun(
          java(
            """
              abstract class Comp implements Comparable<Comp> {}
              abstract class Ext extends Comp {}
              enum EnumType { A, B, C }
              abstract class CompT<T extends CompT<T>> implements Comparable<T> {}
              abstract class ExtT<T> extends CompT<ExtT<T>> {}
              abstract class One<TwoT extends Two<TwoT, OneT>, OneT extends One<TwoT, OneT>> {}
              abstract class Two<TwoT extends Two<TwoT, OneT>, OneT extends One<TwoT, OneT>> {}
              class OneType extends One<TwoType, OneType> {}
              class TwoType extends Two<TwoType, OneType> {}

              class Test<E extends Enum<E>, C extends Comparable<? super C>, T> {
                  E e;
                  C c;
                  T free;
                  Comp comp;
                  Ext ext;
                  EnumType enumType;
                  Comparable<Comp> comparable;
                  CompT<?> compT;
                  CompT<ExtT<Integer>> compExtT;
                  ExtT<Integer> extT;
                  One<?, ?> oneWildcard;
                  Two<?, ?> twoWildcard;
                  OneType oneType;
                  TwoType twoType;
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                  try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                      assertions.isOfType("Comp", "Comp").isTrue();
                      assertions.isOfType("Ext", "Ext").isTrue();
                      assertions.isOfType("EnumType", "EnumType").isTrue();

                      assertions.isOfType("CompT<?>", "CompT<?>").isTrue();
                      assertions.isOfType("CompT<ExtT<Integer>>", "CompT<ExtT<Integer>>").isTrue();
                      assertions.isOfType("ExtT<Integer>", "ExtT<Integer>").isTrue();
                      assertions.isOfType("CompT<ExtT<Integer>>", "ExtT<Integer>").isFalse();

                      assertions.isOfType("OneType", "OneType").isTrue();
                      assertions.isOfType("TwoType", "TwoType").isTrue();

                      assertions.isAssignableTo("E", "EnumType", BOUND).isFalse();
                      assertions.isAssignableTo("E", "EnumType", INFER).isTrue();

                      assertions.isAssignableTo("C", "Comp", BOUND).isFalse();
                      assertions.isAssignableTo("C", "Ext", BOUND).isFalse();

                      assertions.isAssignableTo("C", "Comp", INFER).isTrue();
                      assertions.isAssignableTo("C", "Ext", INFER).isTrue();

                      assertions.isAssignableTo("C", "Comparable<Comp>", BOUND).isFalse();
                      assertions.isAssignableTo("C", "Comparable<Comp>", INFER).isTrue();

                      assertions.isAssignableTo("Comparable<Comp>", "Comp").isTrue();
                      assertions.isAssignableTo("Comparable<Comp>", "Ext").isTrue();

                      assertions.isAssignableTo("CompT<?>", "CompT<ExtT<Integer>>").isTrue();
                      assertions.isAssignableTo("CompT<ExtT<Integer>>", "CompT<ExtT<Integer>>").isTrue();
                      assertions.isAssignableTo("CompT<ExtT<Integer>>", "CompT<?>").isFalse();
                      assertions.isAssignableTo("CompT<?>", "ExtT<Integer>").isTrue();
                      assertions.isAssignableTo("CompT<ExtT<Integer>>", "ExtT<Integer>").isTrue();
                      assertions.isAssignableTo("ExtT<Integer>", "ExtT<Integer>").isTrue();

                      assertions.isAssignableTo("One<?, ?>", "OneType").isTrue();
                      assertions.isAssignableTo("Two<?, ?>", "TwoType").isTrue();
                      assertions.isAssignableTo("OneType", "OneType").isTrue();
                      assertions.isAssignableTo("TwoType", "TwoType").isTrue();
                  }
              }
            )
          )
        );
    }

    @MinimumJava11
    @Test
    void intersectionTypes() {
        rewriteRun(
          java(
            """
              import java.io.*;
              import java.util.*;

              @SuppressWarnings("all")
              public class Test {
                  void test() {
                      var intersection1 = (Cloneable & Serializable) null;
                      var intersection2 = (Serializable & Cloneable) null;
                      Serializable serializable;
                      Cloneable cloneable;
                      int[] arrayPrimitive;
                      DuplicateFormatFlagsException extendIllegal;
                      RuntimeException exception;
                      try {} catch (NullPointerException | IllegalArgumentException exception1) {}
                      try {} catch (IllegalArgumentException | NullPointerException exception2) {}
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                  try (TypeUtilsAssertions assertions = new TypeUtilsAssertions(cu)) {
                      assertions.isOfType("intersection1", "intersection2").isTrue();
                      assertions.isAssignableTo("intersection1", "int[]").isTrue();
                      assertions.isAssignableTo("int[]", "intersection1").isFalse();
                      assertions.isAssignableTo("Serializable", "intersection1").isTrue();
                      assertions.isAssignableTo("Cloneable", "intersection1").isTrue();

                      assertions.isOfType("NullPointerException | IllegalArgumentException", "IllegalArgumentException | NullPointerException").isTrue();
                      assertions.isAssignableTo("NullPointerException | IllegalArgumentException", "DuplicateFormatFlagsException").isTrue();
                      assertions.isAssignableTo("DuplicateFormatFlagsException", "NullPointerException | IllegalArgumentException").isFalse();
                      assertions.isAssignableTo("NullPointerException | IllegalArgumentException", "RuntimeException").isFalse();
                      assertions.isAssignableTo("RuntimeException", "NullPointerException | IllegalArgumentException").isTrue();
                      assertions.isAssignableTo("exception2", "NullPointerException | IllegalArgumentException").isTrue();
                  }
              }
            )
          )
        );
    }
}
