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

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.Recipe;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.kotlin.Assertions.kotlin;
import static org.openrewrite.test.RewriteTest.toRecipe;

class RemoveImportTest implements RewriteTest {

    static Recipe removeTypeImportRecipe(String type) {
        return toRecipe(() -> new KotlinIsoVisitor<>() {
            @Override
            public K.CompilationUnit visitCompilationUnit(K.CompilationUnit cu, ExecutionContext ctx) {
                maybeRemoveImport(type);
                return cu;
            }
        });
    }

    static Recipe removeMemberImportRecipe(String type, String member) {
        return toRecipe(() -> new KotlinIsoVisitor<>() {
            @Override
            public K.CompilationUnit visitCompilationUnit(K.CompilationUnit cu, ExecutionContext ctx) {
                maybeRemoveImport(type + '.' + member);
                return cu;
            }
        });
    }

    @Test
    void commentInTypeImport() {
        rewriteRun(
          spec -> spec.recipe(removeTypeImportRecipe("java.util.ArrayList")),
          kotlin(
            """
              import java.util./*type*/ArrayList

              class A
              """,
            """
              class A
              """
          )
        );
    }

    @Test
    void commentInFunctionImport() {
        rewriteRun(
          spec -> spec.recipe(removeMemberImportRecipe("kotlin.collections", "emptyList")),
          kotlin(
            """
              import kotlin.collections./*extension*/emptyList

              class A
              """,
            """
              class A
              """
          )
        );
    }

    @Issue("https://github.com/moderneinc/customer-requests/issues/2437")
    @Test
    void preservesKtlintSuppressionCommentOnLineBeforeRemovedImport() {
        rewriteRun(
          spec -> spec.recipe(removeTypeImportRecipe("java.util.List")),
          kotlin(
            """
              import java.util.Date // ktlint-disable no-wildcard-imports
              import java.util.List
              import java.util.UUID

              class A
              """,
            """
              import java.util.Date // ktlint-disable no-wildcard-imports
              import java.util.UUID

              class A
              """
          )
        );
    }

    @Issue("https://github.com/moderneinc/customer-requests/issues/2437")
    @Test
    void preservesPreviousLineCommentWhenLastImportRemoved() {
        rewriteRun(
          spec -> spec.recipe(removeTypeImportRecipe("java.util.List")),
          kotlin(
            """
              import java.util.Date // ktlint-disable no-wildcard-imports
              import java.util.List

              class A
              """,
            """
              import java.util.Date // ktlint-disable no-wildcard-imports

              class A
              """
          )
        );
    }

    @DocumentExample
    @Test
    void jvmStaticMember() {
        rewriteRun(
          spec -> spec.recipe(removeMemberImportRecipe("java.lang.Integer", "MAX_VALUE")),
          kotlin(
            """
              import java.lang.Integer
              import java.lang.Long

              import java.lang.Integer.MAX_VALUE

              class A
              """,
            """
              import java.lang.Integer
              import java.lang.Long

              class A
              """
          )
        );
    }

    @Test
    void removeStarFoldPackage() {
        rewriteRun(
          spec -> spec.recipe(removeTypeImportRecipe("java.io.OutputStream")),
          kotlin(
            """
              import java.io.*

              class A {
                  val f = File("foo")
              }
              """,
            """
              import java.io.File

              class A {
                  val f = File("foo")
              }
              """
          )
        );
    }

    @Test
    void removeStarFoldTypeMembers() {
        rewriteRun(
          spec -> spec.recipe(removeMemberImportRecipe("java.util.regex.Pattern", "MULTILINE")),
          kotlin(
            """
              import java.util.regex.Pattern.*

              class A {
                  val i = CASE_INSENSITIVE
                  val x = COMMENTS
              }
              """,
            """
              import java.util.regex.Pattern.CASE_INSENSITIVE
              import java.util.regex.Pattern.COMMENTS

              class A {
                  val i = CASE_INSENSITIVE
                  val x = COMMENTS
              }
              """
          )
        );
    }

    @Test
    void removeImportAlias() {
        // TODO check if this is really what we want to happen
        rewriteRun(
          // Identifiers are not validated until https://github.com/openrewrite/rewrite-kotlin/issues/545 is implemented.
          spec -> spec.typeValidationOptions(TypeValidation.all().identifiers(false))
            .recipe(removeMemberImportRecipe("java.util.regex.Pattern", "COMMENTS")),
          kotlin(
            """
              import java.util.regex.Pattern.CASE_INSENSITIVE as i
              import java.util.regex.Pattern.COMMENTS as x

              class A {
                  val f = arrayOf(i)
              }
              """,
            """
              import java.util.regex.Pattern.CASE_INSENSITIVE as i

              class A {
                  val f = arrayOf(i)
              }
              """
          )
        );
    }

    @Test
    void removeNestedTypeImportUsedOnlyQualified() {
        rewriteRun(
          spec -> spec.recipe(removeTypeImportRecipe("java.util.Map$Entry")),
          kotlin(
            """
              import java.util.Map
              import java.util.Map.Entry

              class A {
                  val e: Map.Entry<String, String>? = null
              }
              """,
            """
              import java.util.Map

              class A {
                  val e: Map.Entry<String, String>? = null
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/10198")
    @Test
    void keepNestedAnnotationImportWhenRemovingUnusedOuterType() {
        rewriteRun(
          spec -> spec.recipe(removeTypeImportRecipe("a.Outer")),
          kotlin(
            """
              package a

              class Outer {
                  annotation class Param
              }
              """
          ),
          kotlin(
            """
              import a.Outer
              import a.Outer.Param

              class B {
                  @Param
                  var type: String = ""
              }
              """,
            """
              import a.Outer.Param

              class B {
                  @Param
                  var type: String = ""
              }
              """
          )
        );
    }

    @Test
    void removeUnusedNestedClassImportWithOuterType() {
        rewriteRun(
          spec -> spec.recipe(removeTypeImportRecipe("java.util.AbstractMap")),
          kotlin(
            """
              import java.util.AbstractMap
              import java.util.AbstractMap.SimpleEntry

              class A
              """,
            """
              class A
              """
          )
        );
    }

    @Nested
    class NoChange {

        @Test
        void keepStarFoldPackage() {
            rewriteRun(
              spec -> spec.recipe(removeTypeImportRecipe("java.io.OutputStream")),
              kotlin(
                """
                  import java.io.*

                  class A {
                      val c : Closeable? = null
                      val f : File? = null
                      val ff : FileFilter? = null
                      val fin : FileInputStream? = null
                      val fos : FileOutputStream? = null
                  }
                  """
              )
            );
        }

        @Test
        void keepStarFoldTypeMembers() {
            rewriteRun(
              spec -> spec.recipe(removeMemberImportRecipe("java.util.regex.Pattern", "DOTALL")),
              kotlin(
                """
                  import java.util.regex.Pattern.*

                  class A {
                      val i = CASE_INSENSITIVE
                      val x = COMMENTS
                      val m = MULTILINE
                  }
                  """
              )
            );
        }

        @Test
        void keepImportAlias() {
            rewriteRun(
              spec -> spec.typeValidationOptions(TypeValidation.all().identifiers(false))
                .recipe(removeMemberImportRecipe("java.util.regex.Pattern", "COMMENTS")),
              kotlin(
                """
                  import java.util.regex.Pattern.CASE_INSENSITIVE as i
                  import java.util.regex.Pattern.COMMENTS as x

                  class A {
                      val f = arrayOf(i, x)
                  }
                  """
              )
            );
        }

        @Test
        void keepTypeImportAlias() {
            rewriteRun(
              spec -> spec.recipe(removeTypeImportRecipe("java.util.ArrayList")),
              kotlin(
                """
                  import java.util.ArrayList as AL

                  class A {
                      val list = AL<String>()
                  }
                  """
              )
            );
        }

        @Test
        void keepImportOfConstructorReference() {
            rewriteRun(
              spec -> spec.recipe(removeTypeImportRecipe("a.b.Original")),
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
                  """
              )
            );
        }

        @Test
        void noImportOfImplicitTypes() {
            rewriteRun(
              spec -> spec.recipe(removeTypeImportRecipe("kotlin.Pair")),
              kotlin(
                """
                  class A
                  """
              )
            );
            rewriteRun(
              spec -> spec.recipe(removeTypeImportRecipe("java.lang.Integer")),
              kotlin(
                """
                  class A
                  """
              )
            );
        }

        @Test
        void keepUsedNestedTypeImport() {
            rewriteRun(
              spec -> spec.recipe(removeTypeImportRecipe("java.util.Map$Entry")),
              kotlin(
                """
                  import java.util.Map.Entry

                  class A {
                      val e: Entry<String, String>? = null
                  }
                  """
              )
            );
        }

        @Test
        void keepUsedAliasedNestedTypeImport() {
            rewriteRun(
              spec -> spec.recipe(removeTypeImportRecipe("java.util.Map$Entry")),
              kotlin(
                """
                  import java.util.Map.Entry as E

                  class A {
                      val e: E<String, String>? = null
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/10198")
        @Test
        void keepNestedClassImportWhenRemovingOuterType() {
            rewriteRun(
              spec -> spec.recipe(removeTypeImportRecipe("java.util.AbstractMap")),
              kotlin(
                """
                  import java.util.AbstractMap
                  import java.util.AbstractMap.SimpleEntry

                  class A {
                      val m: AbstractMap<String, String>? = null
                      val e = SimpleEntry("a", "b")
                  }
                  """
              )
            );
        }

        @Test
        void keepAliasedNestedClassImportWhenRemovingOuterType() {
            rewriteRun(
              spec -> spec.recipe(removeTypeImportRecipe("a.Outer")),
              kotlin(
                """
                  package a

                  class Outer {
                      annotation class Param
                  }
                  """
              ),
              kotlin(
                """
                  import a.Outer.Param as P

                  class B {
                      @P
                      var type: String = ""
                  }
                  """
              )
            );
        }

        @Test
        void keepWhenParentMembersAreUsed() {
            rewriteRun(
              spec -> spec.recipe(removeTypeImportRecipe("org.example.Child.Companion.one")),
              kotlin(
                """
                  package org.example
                  interface Shared {
                      fun one() = "one"
                  }
                  open class Parent {
                      companion object : Shared
                  }
                  class Child : Parent() {
                      companion object : Shared {
                          fun two() = "two"
                      }
                  }
                  """
              ),
              kotlin(
                """
                  import org.example.Child.Companion.one
                  import org.example.Child.Companion.two
              
                  class A {
                      fun test() {
                          one()
                          two()
                      }
                  }
                  """
              )
            );
        }

        @Test
        void keepWhenUsingTopLevelFunctions() {
            rewriteRun(
              spec -> spec.recipe(removeTypeImportRecipe("org.example.one")),
              kotlin(
                """
                  package org.example
              
                  fun one() = "one"
                  fun two() = "two"
                  """
              ),
              kotlin(
                """
                  package org.example2
              
                  import org.example.one
                  import org.example.two
              
                  class Aassss {
                      fun test() {
                          one()
                          two()
                      }
                  }
                  """
              )
            );
        }

        @Disabled("We cannot use Java sources as dependencies in Kotlin sources yet")
        @Test
        void keepStarFoldWhenUsingStaticChildAndParentMembersFromJavaClasses() {
            rewriteRun(
              // This kind of setup is only possible with a Java <> Kotlin mix, as you cannot use star imports for companion object members
              java(
                """
                  package org.example;
                  public class Parent {
                      public static void a() {}
                      public static void b() {}
                  }
                  public class Child extends Parent {
                       public static void x() {}
                       public static void y() {}
                  }
                  """
              ),
              kotlin(
                """
                  import org.example.Child.*
                  import org.example.Child.a
              
                  class A {
                      fun test() {
                          a()
                          b()
                          x()
                          y()
                      }
                  }
                  """
              )
            );
        }
    }
}
