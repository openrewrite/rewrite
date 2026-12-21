/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.csharp;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.openrewrite.csharp.rpc.CSharpRewriteRpc;
import org.openrewrite.csharp.tree.Cs;
import org.openrewrite.java.ChangeMethodName;
import org.openrewrite.java.ChangeType;
import org.openrewrite.java.search.FindAnnotations;
import org.openrewrite.java.search.FindFieldsOfType;
import org.openrewrite.java.search.FindImplementations;
import org.openrewrite.java.search.FindMethods;
import org.openrewrite.java.search.FindTypes;
import org.openrewrite.java.search.HasType;
import org.openrewrite.java.search.UsesType;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.test.RewriteTest;

import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.csharp.Assertions.csharp;
import static org.openrewrite.csharp.Assertions.csproj;
import static org.openrewrite.test.RewriteTest.toRecipe;

/**
 * Java recipes run on C# whose generic types are named with their arity, as in {@code System.Threading.Tasks.Task`1}.
 * Names compare exactly, so a name without arity names only the non-generic type, and namesakes such as {@code Task}
 * and {@code Task<T>} stay apart.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class CSharpGenericArityRecipeTest implements RewriteTest {

    private static final String PROJECT = """
      <Project Sdk="Microsoft.NET.Sdk">
        <PropertyGroup>
          <TargetFramework>net9.0</TargetFramework>
        </PropertyGroup>
      </Project>
      """;

    private static final String TASKS = """
      using System.Threading.Tasks;
      class Foo {
          async Task Test(Task plain, Task<int> generic) {
              await plain.ConfigureAwait(false);
              await generic.ConfigureAwait(false);
          }
      }
      """;

    private static final String BOXES = """
      namespace N {
          class Box {
              public void Put() {
              }
          }
          class Box<T> {
              public void Put(T item) {
              }
          }
          class Foo {
              void Test(Box plain, Box<int> generic) {
                  plain.Put();
                  generic.Put(1);
              }
          }
      }
      """;

    private static final String ACTIONS = """
      using System;
      class Foo {
          void Test() {
              Action plain = () => { };
              Action<int> generic = x => { };
          }
      }
      """;

    @BeforeAll
    static void setUpFactory() {
        CSharpRewriteRpc.setFactory(
          CSharpRewriteRpc.builder()
            .csharpServerEntry(CSharpServer.entry())
            .log(Paths.get("/tmp/csharp-rpc.log"))
        );
    }

    @AfterEach
    void tearDown() {
        CSharpRewriteRpc.resetCurrent();
    }

    @AfterAll
    static void shutDown() {
        CSharpRewriteRpc.shutdownCurrent();
    }

    @Test
    void changeTypeWithoutArityChangesOnlyTheNonGenericType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("N.Box", "N.Crate", false)),
          csproj(PROJECT),
          csharp(
            BOXES,
            """
              namespace N {
                  class Crate {
                      public void Put() {
                      }
                  }
                  class Box<T> {
                      public void Put(T item) {
                      }
                  }
                  class Foo {
                      void Test(Crate plain, Box<int> generic) {
                          plain.Put();
                          generic.Put(1);
                      }
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(rawName(typeOfVariable(cu, "plain"))).isEqualTo("N.Crate");
                assertThat(rawName(typeOfVariable(cu, "generic"))).isEqualTo("N.Box`1");
            })
          )
        );
    }

    @Test
    void changeTypeWithoutArityLeavesQualifiedGenericNamesakeAlone() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("Old.Box", "New.Crate", true)),
          csproj(PROJECT),
          csharp(
            """
              namespace New {
                  class Crate {
                  }
              }
              namespace Old {
                  class Box {
                  }
                  class Box<T> {
                      public static int Count;
                  }
              }
              class Foo {
                  Old.Box plain;
                  Old.Box<int> generic;
                  Old.Box<Old.Box> nested;
                  int count = Old.Box<int>.Count;
              }
              """,
            """
              namespace New {
                  class Crate {
                  }
              }
              namespace Old {
                  class Box {
                  }
                  class Box<T> {
                      public static int Count;
                  }
              }
              class Foo {
                  New.Crate plain;
                  Old.Box<int> generic;
                  Old.Box<New.Crate> nested;
                  int count = Old.Box<int>.Count;
              }
              """
          )
        );
    }

    @Test
    void changeTypeTargetWithoutArityTakesTheArityOfTheTypeItReplaces() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("N.Box`1", "N.Crate", false)),
          csproj(PROJECT),
          csharp(
            BOXES,
            """
              namespace N {
                  class Box {
                      public void Put() {
                      }
                  }
                  class Crate<T> {
                      public void Put(T item) {
                      }
                  }
                  class Foo {
                      void Test(Box plain, Crate<int> generic) {
                          plain.Put();
                          generic.Put(1);
                      }
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(rawName(typeOfVariable(cu, "plain"))).isEqualTo("N.Box");
                assertThat(rawName(typeOfVariable(cu, "generic"))).isEqualTo("N.Crate`1");
            })
          )
        );
    }

    @Test
    void changeTypeOfGenericTask() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("System.Threading.Tasks.Task`1", "System.Threading.Tasks.ValueTask", true)),
          csproj(PROJECT),
          csharp(
            TASKS,
            """
              using System.Threading.Tasks;
              class Foo {
                  async Task Test(Task plain, ValueTask<int> generic) {
                      await plain.ConfigureAwait(false);
                      await generic.ConfigureAwait(false);
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(rawName(typeOfVariable(cu, "plain"))).isEqualTo("System.Threading.Tasks.Task");
                assertThat(rawName(typeOfVariable(cu, "generic"))).isEqualTo("System.Threading.Tasks.ValueTask`1");
            })
          )
        );
    }

    /**
     * The qualifier of {@code Outer<int>.Inner} is the outer type with its type arguments, so ChangeType renames it as it
     * does the declaration. The nested type's name follows the outer type, arity and all.
     */
    @Test
    void changeTypeOfGenericOuterTypeMovesItsNestedType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("N.Outer`1", "N.Shell", false)),
          csproj(PROJECT),
          csharp(
            """
              namespace N {
                  class Outer<T> {
                      public class Inner {
                      }
                  }
                  class Foo {
                      void Test(Outer<int>.Inner inner) {
                      }
                  }
              }
              """,
            """
              namespace N {
                  class Shell<T> {
                      public class Inner {
                      }
                  }
                  class Foo {
                      void Test(Shell<int>.Inner inner) {
                      }
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> assertThat(rawName(typeOfVariable(cu, "inner"))).isEqualTo("N.Shell`1$Inner"))
          )
        );
    }

    @Test
    void findTypesTellsTaskNamesakesApart() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("System.Threading.Tasks.Task", null)),
          csproj(PROJECT),
          csharp(
            TASKS,
            """
              using System.Threading.Tasks;
              class Foo {
                  async /*~~>*/Task Test(/*~~>*/Task plain, Task<int> generic) {
                      await plain.ConfigureAwait(false);
                      await generic.ConfigureAwait(false);
                  }
              }
              """
          )
        );
        rewriteRun(
          spec -> spec.recipe(new FindTypes("System.Threading.Tasks.Task`1", null)),
          csproj(PROJECT),
          csharp(
            TASKS,
            """
              using System.Threading.Tasks;
              class Foo {
                  async Task Test(Task plain, /*~~>*/Task<int> generic) {
                      await plain.ConfigureAwait(false);
                      await generic.ConfigureAwait(false);
                  }
              }
              """
          )
        );
    }

    @Test
    void findTypesTellsBoxNamesakesApart() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("N.Box", null)),
          csproj(PROJECT),
          csharp(
            BOXES,
            """
              namespace N {
                  class /*~~>*/Box {
                      public void Put() {
                      }
                  }
                  class Box<T> {
                      public void Put(T item) {
                      }
                  }
                  class Foo {
                      void Test(/*~~>*/Box plain, Box<int> generic) {
                          plain.Put();
                          generic.Put(1);
                      }
                  }
              }
              """
          )
        );
        rewriteRun(
          spec -> spec.recipe(new FindTypes("N.Box`1", null)),
          csproj(PROJECT),
          csharp(
            BOXES,
            """
              namespace N {
                  class Box {
                      public void Put() {
                      }
                  }
                  class /*~~>*/Box<T> {
                      public void Put(T item) {
                      }
                  }
                  class Foo {
                      void Test(Box plain, /*~~>*/Box<int> generic) {
                          plain.Put();
                          generic.Put(1);
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void findTypesTellsActionNamesakesApart() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("System.Action", null)),
          csproj(PROJECT),
          csharp(
            ACTIONS,
            """
              using System;
              class Foo {
                  void Test() {
                      /*~~>*/Action plain = () => { };
                      Action<int> generic = x => { };
                  }
              }
              """
          )
        );
        rewriteRun(
          spec -> spec.recipe(new FindTypes("System.Action`1", null)),
          csproj(PROJECT),
          csharp(
            ACTIONS,
            """
              using System;
              class Foo {
                  void Test() {
                      Action plain = () => { };
                      /*~~>*/Action<int> generic = x => { };
                  }
              }
              """
          )
        );
    }

    @Test
    void findMethodsTellsTaskNamesakesApart() {
        rewriteRun(
          spec -> spec.recipe(new FindMethods("System.Threading.Tasks.Task ConfigureAwait(..)", null)),
          csproj(PROJECT),
          csharp(
            TASKS,
            """
              using System.Threading.Tasks;
              class Foo {
                  async Task Test(Task plain, Task<int> generic) {
                      await /*~~>*/plain.ConfigureAwait(false);
                      await generic.ConfigureAwait(false);
                  }
              }
              """
          )
        );
        rewriteRun(
          spec -> spec.recipe(new FindMethods("System.Threading.Tasks.Task`1 ConfigureAwait(..)", null)),
          csproj(PROJECT),
          csharp(
            TASKS,
            """
              using System.Threading.Tasks;
              class Foo {
                  async Task Test(Task plain, Task<int> generic) {
                      await plain.ConfigureAwait(false);
                      await /*~~>*/generic.ConfigureAwait(false);
                  }
              }
              """
          )
        );
    }

    @Test
    void findMethodsTellsBoxNamesakesApart() {
        rewriteRun(
          spec -> spec.recipe(new FindMethods("N.Box Put(..)", null)),
          csproj(PROJECT),
          csharp(
            BOXES,
            """
              namespace N {
                  class Box {
                      public void /*~~>*/Put() {
                      }
                  }
                  class Box<T> {
                      public void Put(T item) {
                      }
                  }
                  class Foo {
                      void Test(Box plain, Box<int> generic) {
                          /*~~>*/plain.Put();
                          generic.Put(1);
                      }
                  }
              }
              """
          )
        );
        rewriteRun(
          spec -> spec.recipe(new FindMethods("N.Box`1 Put(..)", null)),
          csproj(PROJECT),
          csharp(
            BOXES,
            """
              namespace N {
                  class Box {
                      public void Put() {
                      }
                  }
                  class Box<T> {
                      public void /*~~>*/Put(T item) {
                      }
                  }
                  class Foo {
                      void Test(Box plain, Box<int> generic) {
                          plain.Put();
                          /*~~>*/generic.Put(1);
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void findImplementationsTellsBoxNamesakesApart() {
        String boxes = """
          namespace N {
              abstract class Box {
              }
              abstract class Box<T> {
              }
              class SmallBox : Box {
              }
              class BigBox : Box<int> {
              }
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new FindImplementations("N.Box")),
          csproj(PROJECT),
          csharp(
            boxes,
            """
              namespace N {
                  abstract class Box {
                  }
                  abstract class Box<T> {
                  }
                  /*~~>*/class SmallBox : Box {
                  }
                  class BigBox : Box<int> {
                  }
              }
              """
          )
        );
        rewriteRun(
          spec -> spec.recipe(new FindImplementations("N.Box`1")),
          csproj(PROJECT),
          csharp(
            boxes,
            """
              namespace N {
                  abstract class Box {
                  }
                  abstract class Box<T> {
                  }
                  class SmallBox : Box {
                  }
                  /*~~>*/class BigBox : Box<int> {
                  }
              }
              """
          )
        );
    }

    /**
     * HasType finds a type that any type in use is assignable to. {@code Task<T>} derives from {@code Task}, so a file
     * that uses only {@code Task<T>} has {@code Task} too, while one that uses only {@code Task} hasn't {@code Task<T>}.
     */
    @Test
    void hasTypeTellsTaskNamesakesApart() {
        String plain = """
          using System.Threading.Tasks;
          class Foo {
              Task Test() => null;
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new HasType("System.Threading.Tasks.Task`1", false)),
          csproj(PROJECT),
          csharp(plain)
        );
        rewriteRun(
          spec -> spec.recipe(new HasType("System.Threading.Tasks.Task", false)),
          csproj(PROJECT),
          csharp(
            plain,
            """
              /*~~>*/using System.Threading.Tasks;
              class Foo {
                  Task Test() => null;
              }
              """
          )
        );
        rewriteRun(
          spec -> spec.recipe(new HasType("System.Threading.Tasks.Task", false)),
          csproj(PROJECT),
          csharp(
            """
              using System.Threading.Tasks;
              class Foo {
                  Task<int> Test() => null;
              }
              """,
            """
              /*~~>*/using System.Threading.Tasks;
              class Foo {
                  Task<int> Test() => null;
              }
              """
          )
        );
    }

    @Test
    void usesTypeTellsActionNamesakesApart() {
        String generic = """
          using System;
          class Foo {
              void Test(Action<int> generic) {
              }
          }
          """;
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new UsesType<>("System.Action", false))),
          csproj(PROJECT),
          csharp(generic)
        );
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new UsesType<>("System.Action`1", false))),
          csproj(PROJECT),
          csharp(
            generic,
            """
              /*~~>*/using System;
              class Foo {
                  void Test(Action<int> generic) {
                  }
              }
              """
          )
        );
    }

    @Test
    void findFieldsOfGenericType() {
        rewriteRun(
          spec -> spec.recipe(new FindFieldsOfType("System.Collections.Generic.List`1", null)),
          csproj(PROJECT),
          csharp(
            """
              using System.Collections.Generic;
              class Foo {
                  private List<int> items;
              }
              """,
            """
              using System.Collections.Generic;
              class Foo {
                  /*~~>*/private List<int> items;
              }
              """
          )
        );
    }

    @Test
    void changeMethodNameOnGenericType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("N.Box`1 Put(..)", "Store", null, null)),
          csproj(PROJECT),
          csharp(
            BOXES,
            """
              namespace N {
                  class Box {
                      public void Put() {
                      }
                  }
                  class Box<T> {
                      public void Store(T item) {
                      }
                  }
                  class Foo {
                      void Test(Box plain, Box<int> generic) {
                          plain.Put();
                          generic.Store(1);
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void findGenericAttribute() {
        String source = """
          namespace N {
              class GenAttribute<T> : System.Attribute {
              }
              [Gen<int>]
              class Foo {
              }
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new FindAnnotations("@N.GenAttribute`1", null)),
          csproj(PROJECT),
          csharp(
            source,
            """
              namespace N {
                  class GenAttribute<T> : System.Attribute {
                  }
                  [/*~~>*/Gen<int>]
                  class Foo {
                  }
              }
              """
          )
        );
        rewriteRun(
          spec -> spec.recipe(new FindAnnotations("@N.GenAttribute", null)),
          csproj(PROJECT),
          csharp(source)
        );
    }

    private static String rawName(JavaType type) {
        JavaType.FullyQualified fq = TypeUtils.asFullyQualified(type);
        assertThat(fq).as("a class type").isNotNull();
        return fq.getFullyQualifiedName();
    }

    private static JavaType typeOfVariable(Cs.CompilationUnit cu, String name) {
        AtomicReference<JavaType> found = new AtomicReference<>();
        new CSharpIsoVisitor<Integer>() {
            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                if (found.get() == null && variable.getSimpleName().equals(name)) {
                    found.set(variable.getType());
                }
                return super.visitVariable(variable, p);
            }
        }.visit(cu, 0);
        assertThat(found.get()).as("the type of " + name).isNotNull();
        return found.get();
    }
}
