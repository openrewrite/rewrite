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
package org.openrewrite.kotlin;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.Issue;
import org.openrewrite.java.ChangeType;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpec;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.kotlin.Assertions.kotlin;

class ChangeTypeTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new ChangeType("a.b.Original", "x.y.Target", true));
    }

    @DocumentExample
    @Test
    void changeDefinition() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("file", "newFile", false)),
          kotlin(
            """
              class file {
              }
              """,
            """
              class newFile {
              }
              """,
            spec -> spec.path("file.kt").afterRecipe(cu ->
              assertThat(TypeUtils.isOfClassType(cu.getClasses().getFirst().getType(), "newFile")).isTrue())
          )
        );
    }

    @Test
    void changeImport() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original
              """
          ),
          kotlin(
            """
              import a.b.Original

              class A {
                  val type : Original = Original()
              }
              """,
            """
              import x.y.Target

              class A {
                  val type : Target = Target()
              }
              """
          )
        );
    }

    @Test
    void changeTypeOfVararg() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original
              """
          ),
          kotlin(
            """
              import a.b.Original

              fun direct(vararg xs: Original) = xs.size
              fun nullable(vararg xs: Original?) = xs.size
              fun list(vararg xs: List<Original>) = xs.size
              """,
            """
              import x.y.Target

              fun direct(vararg xs: Target) = xs.size
              fun nullable(vararg xs: Target?) = xs.size
              fun list(vararg xs: List<Target>) = xs.size
              """
          )
        );
    }

    @Test
    void changeEscapedType() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original
              """
          ),
          kotlin(
            """
              import a.b.Original

              class A {
                  val type : `Original` = Original()
              }
              """,
            """
              import x.y.Target

              class A {
                  val type : `Target` = Target()
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/493")
    @Test
    void changeEscapedImport() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original
              """
          ),
          kotlin(
            """
              import a.b.`Original`

              class A {
                  val type : Original = Original()
              }
              """,
            """
              import x.y.Target

              class A {
                  val type : Target = Target()
              }
              """
          )
        );
    }

    @Test
    void changeImportAlias() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original
              """
          ),
          kotlin(
            """
              import a.b.Original as MyAlias

              class A {
                  val type : MyAlias = MyAlias()
              }
              """,
            """
              import x.y.Target as MyAlias

              class A {
                  val type : MyAlias = MyAlias()
              }
              """
          )
        );
    }

    @Test
    void importAliasOfANestedTarget() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("a.b.Original", "x.y.Outer$Target", true)),
          kotlin(
            """
              package a.b
              class Original
              """
          ),
          kotlin(
            """
              import a.b.Original as MyAlias

              class A {
                  val type : MyAlias = MyAlias()
              }
              """,
            """
              import x.y.Outer.Target as MyAlias

              class A {
                  val type : MyAlias = MyAlias()
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/42")
    @Test
    void changeTypeWithGenericArgument() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original<A>
              """
          ),
          kotlin(
            """
              package x.y
              class Target<A>
              """
          ),
          kotlin(
            """
              package example

              import a.b.Original

              fun test(original: Original<String>) { }
              """,
            """
              package example

              import x.y.Target

              fun test(original: Target<String>) { }
              """
          )
        );
    }


    @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/42")
    @Test
    void changeTypeWithGenericArgumentAlias() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original<A>
              """
          ),
          kotlin(
            """
              package x.y
              class Target<A>
              """
          ),
          kotlin(
            """
              package example

              import a.b.Original as MyAlias

              fun test(original: MyAlias<String>) { }
              """,
            """
              package example

              import x.y.Target as MyAlias

              fun test(original: MyAlias<String>) { }
              """
          )
        );
    }

    @Test
    void changeTypeWithGenericArgumentFullyQualified() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original<A>
              """
          ),
          kotlin(
            """
              package x.y
              class Target<A>
              """
          ),
          kotlin(
            """
              package example

              fun test(original: a.b.Original<String>) { }
              """,
            """
              package example

              import x.y.Target

              fun test(original: Target<String>) { }
              """
          )
        );
    }

    @Test
    void changeType() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original
              """
          ),
          kotlin(
            """
              class A {
                  val type : a.b.Original = a.b.Original()
              }
              """,
            """
              import x.y.Target

              class A {
                  val type : Target = Target()
              }
              """
          )
        );
    }

    @Test
    void addImportAlias() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.ArrayList", "java.util.LinkedList", true)),
          kotlin(
            """
              import java.util.ArrayList as MyList
              import java.util.ArrayList

              fun main() {
                  val list = ArrayList<String>()
                  val list2 = MyList<String>()
              }
              """,
            """
              import java.util.LinkedList as MyList
              import java.util.LinkedList

              fun main() {
                  val list = LinkedList<String>()
                  val list2 = MyList<String>()
              }
              """
          )
        );
    }

    @Test
    void updateImportAlias() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.ArrayList", "java.util.LinkedList", true)),
          kotlin(
            """
              import java.util.ArrayList as MyList
              import java.util.ArrayList

              fun main() {
                  val list = ArrayList<String>()
                  val list2 = MyList<String>()
              }
              """,
            """
              import java.util.LinkedList as MyList
              import java.util.LinkedList

              fun main() {
                  val list = LinkedList<String>()
                  val list2 = MyList<String>()
              }
              """
          )
        );
    }

    @Test
    void usingAliasOnly() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.ArrayList", "java.util.LinkedList", true)),
          kotlin(
            """
              import java.util.ArrayList as MyList

              fun main() {
                  val list2 = MyList<String>()
              }
              """,
            """
              import java.util.LinkedList as MyList

              fun main() {
                  val list2 = MyList<String>()
              }
              """
          )
        );
    }

    @Test
    void implicitImport() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.ArrayList", "java.util.LinkedList", true)),
          kotlin(
            """
              fun main() {
                  val list = ArrayList<String>()
              }
              """,
            """
              import java.util.LinkedList

              fun main() {
                  val list = LinkedList<String>()
              }
              """
          )
        );
    }

    @Test
    void qualifiedReference() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.ArrayList", "java.util.LinkedList", true)),
          kotlin(
            """
              import java.util.ArrayList as MyList

              fun main() {
                  val list2 = java.util.ArrayList<String>()
              }
              """,
            """
              import java.util.LinkedList

              fun main() {
                  val list2 = LinkedList<String>()
              }
              """
          )
        );
    }

    @Test
    void replaceWithNestedTypeQualifyingStaticMember() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("a.Old", "a.Holder$New", true)),
          kotlin(
            """
              package a

              enum class Old { X }
              """
          ),
          kotlin(
            """
              import a.Old

              class A {
                  val o: Any = Old.X
              }
              """,
            """
              import a.Holder

              class A {
                  val o: Any = Holder.New.X
              }
              """
          )
        );
    }

    @Test
    void constructorReference() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original
              """
          ),
          kotlin(
            """
              import a.b.Original

              val f = ::Original
              """,
            """
              import x.y.Target

              val f = ::Target
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/433")
    @Test
    void changeImportSecondaryConstructor() {
        rewriteRun(
          kotlin(
            """
              package a.b

              open class Original
              """
          ),
          kotlin(
            """
              import a.b.Original

              class A() : Original() {
                    constructor(s1: String): this()
              }
              """,
            """
              import x.y.Target

              class A() : Target() {
                    constructor(s1: String): this()
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/433")
    @Test
    void changeAnnotationImport() {
        rewriteRun(
          kotlin(
            """
              package a.b

              annotation class Original
              """
          ),
          kotlin(
            """
              import a.b.Original

              @Original
              class A
              """,
            """
              import x.y.Target

              @Target
              class A
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-kotlin/issues/576")
    @Test
    void changeAnnotationWithUseSiteTargetImport() {
        rewriteRun(
          kotlin(
            """
              package a.b
              annotation class Original
              """,
            SourceSpec::skip
          ),
          kotlin(
            """
              import a.b.Original

              class A (
                @get:Original
                val field: String
              )
              """,
            """
              import x.y.Target

              class A (
                @get:Target
                val field: String
              )
              """
          )
        );
    }

    @Test
    void changeTypeOnUnusedImport() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original
              """
          ),
          kotlin(
            """
              import a.b.Original

              class A {
              }
              """,
            """
              class A {
              }
              """
          )
        );
    }

    @Test
    void methodDeclarationWithTypeConstraints() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original
              """
          ),
          kotlin(
            """
              import a.b.Original

              class A {
                  fun <T> foo(t: T): Original where T : CharSequence = Original()
              }
              """,
            """
              import x.y.Target

              class A {
                  fun <T> foo(t: T): Target where T : CharSequence = Target()
              }
              """
          )
        );
    }

    @Test
    void methodReference() {
        rewriteRun(
          kotlin(
            """
              package a.b
              class Original {
                  fun foo() {}
              }
              """
          ),
          kotlin(
            """
              import a.b.Original

              val f = Original::foo
              """,
            """
              import x.y.Target

              val f = Target::foo
              """,
            spec -> spec.afterRecipe(cu -> {
                List<J.MemberReference> refs = new ArrayList<>();
                new KotlinIsoVisitor<List<J.MemberReference>>() {
                    @Override
                    public J.MemberReference visitMemberReference(J.MemberReference memberRef,
                                                                  List<J.MemberReference> found) {
                        found.add(memberRef);
                        return memberRef;
                    }
                }.visit(cu, refs);
                assertThat(refs).singleElement()
                  .extracting(ref -> ref.getReference().getType())
                  .isInstanceOfSatisfying(JavaType.Method.class, method ->
                    assertThat(method.getDeclaringType().getFullyQualifiedName()).isEqualTo("x.y.Target"));
            })
          )
        );
    }
}
