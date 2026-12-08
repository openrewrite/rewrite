/*
 * Copyright 2025 the original author or authors.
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
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.csharp.rpc.CSharpRewriteRpc;
import org.openrewrite.csharp.tree.Cs;
import org.openrewrite.java.*;
import org.openrewrite.java.search.FindMethods;
import org.openrewrite.java.search.FindTypes;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.csharp.Assertions.csharp;
import static org.openrewrite.csharp.Assertions.csproj;

@Timeout(value = 120, unit = TimeUnit.SECONDS)
class CSharpRecipeTest implements RewriteTest {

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
    void verifyMethodTypeAttribution() throws Exception {
        String source = "using Newtonsoft.Json;\nclass Foo {\n    void Test() {\n        var json = JsonConvert.SerializeObject(\"test\");\n    }\n}\n";
        CSharpRewriteRpc rpc = CSharpRewriteRpc.getOrStart();

        List<SourceFile> sourceFiles = parseSolutionWithRefs(rpc, source, "Test.cs",
          "Newtonsoft.Json", "13.0.1");

        List<SourceFile> csFiles = sourceFiles.stream()
          .filter(sf -> sf instanceof Cs.CompilationUnit)
          .toList();
        assertThat(csFiles).hasSize(1);
        SourceFile sf = csFiles.getFirst();
        assertThat(sf).isInstanceOf(Cs.CompilationUnit.class);

        // Find the method invocation
        var cu = (Cs.CompilationUnit) sf;
        J.MethodInvocation invocation = findFirstMethodInvocation(cu);
        assertThat(invocation).as("Should find SerializeObject invocation").isNotNull();
        assertThat(invocation.getSimpleName()).isEqualTo("SerializeObject");

        // Check method type
        JavaType.Method methodType = invocation.getMethodType();
        assertThat(methodType).as("MethodType should be populated").isNotNull();
        assertThat(methodType.getName()).isEqualTo("SerializeObject");
        assertThat(methodType.getDeclaringType()).isNotNull();
        assertThat(methodType.getDeclaringType().getFullyQualifiedName())
          .isEqualTo("Newtonsoft.Json.JsonConvert");
    }

    private static List<SourceFile> parseSolutionWithRefs(CSharpRewriteRpc rpc, String source,
                                                          String fileName, String packageName,
                                                          String packageVersion) throws IOException {
        Path tempDir = Files.createTempDirectory("csharp-recipe-test-");
        Path csFile = tempDir.resolve(fileName);
        try (OutputStream os = Files.newOutputStream(csFile)) {
            os.write(source.getBytes(StandardCharsets.UTF_8));
        }
        String csprojContent =
          "<Project Sdk=\"Microsoft.NET.Sdk\">\n" +
          "  <PropertyGroup>\n" +
          "    <TargetFramework>net10.0</TargetFramework>\n" +
          "  </PropertyGroup>\n" +
          "  <ItemGroup>\n" +
          "    <PackageReference Include=\"" + packageName + "\" Version=\"" + packageVersion + "\" />\n" +
          "  </ItemGroup>\n" +
          "</Project>\n";
        Path csproj = tempDir.resolve("Test.csproj");
        try (OutputStream os = Files.newOutputStream(csproj)) {
            os.write(csprojContent.getBytes(StandardCharsets.UTF_8));
        }
        return rpc.parseSolution(csproj, tempDir, new InMemoryExecutionContext()).toList();
    }

    private static J.MethodInvocation findFirstMethodInvocation(Object tree) {
        if (tree instanceof J.MethodInvocation mi) {
            return mi;
        }
        if (tree instanceof Cs.CompilationUnit cu) {
            for (Statement member : cu.getMembers()) {
                J.MethodInvocation result = findFirstMethodInvocation(member);
                if (result != null) {
                    return result;
                }
            }
        }
        if (tree instanceof Cs.NamespaceDeclaration ns) {
            for (var member : ns.getMembers()) {
                J.MethodInvocation result = findFirstMethodInvocation(member);
                if (result != null) {
                    return result;
                }
            }
        }
        if (tree instanceof J.ClassDeclaration cd) {
            for (Statement stmt : cd.getBody().getStatements()) {
                J.MethodInvocation result = findFirstMethodInvocation(stmt);
                if (result != null) {
                    return result;
                }
            }
        }
        if (tree instanceof J.MethodDeclaration md && md.getBody() != null) {
            for (Statement stmt : md.getBody().getStatements()) {
                J.MethodInvocation result = findFirstMethodInvocation(stmt);
                if (result != null) {
                    return result;
                }
            }
        }
        if (tree instanceof J.VariableDeclarations vd) {
            for (var v : vd.getVariables()) {
                if (v.getInitializer() != null) {
                    J.MethodInvocation result = findFirstMethodInvocation(v.getInitializer());
                    if (result != null) {
                        return result;
                    }
                }
            }
        }
        return null;
    }

    @Test
    void structuredDocCommentSurvivesPrintRoundTrip() throws Exception {
        // A CSharpVisitor pass converts the raw doc comment into a structured CsDocComment tree.
        // When the modified tree is printed (serialized back to the C# side), the structured
        // comment is decomposed over RPC and the C# side must re-flatten it to text without
        // failing to map the type (e.g. "Unexpected comment type ...$DocComment").
        String source = "class Foo {\n    /// <summary>Does <c>x</c>.</summary>\n    void Test() {\n    }\n}\n";
        CSharpRewriteRpc rpc = CSharpRewriteRpc.getOrStart();
        Path tempDir = Files.createTempDirectory("csharp-doc-test-");
        try (OutputStream os = Files.newOutputStream(tempDir.resolve("Test.cs"))) {
            os.write(source.getBytes(StandardCharsets.UTF_8));
        }
        Path csproj = tempDir.resolve("Test.csproj");
        try (OutputStream os = Files.newOutputStream(csproj)) {
            os.write(("<Project Sdk=\"Microsoft.NET.Sdk\">\n  <PropertyGroup>\n" +
              "    <TargetFramework>net10.0</TargetFramework>\n  </PropertyGroup>\n</Project>\n")
              .getBytes(StandardCharsets.UTF_8));
        }
        SourceFile sf = rpc.parseSolution(csproj, tempDir, new InMemoryExecutionContext())
          .filter(f -> f instanceof Cs.CompilationUnit).toList().getFirst();

        SourceFile modified = (SourceFile) new CSharpIsoVisitor<InMemoryExecutionContext>()
          .visit(sf, new InMemoryExecutionContext());

        String printed = rpc.print(modified);
        assertThat(printed).contains("<summary>Does <c>x</c>.</summary>");
    }

    @Test
    void directRecipeApplication() throws Exception {
        String source = "using Newtonsoft.Json;\nclass Foo {\n    void Test() {\n        var json = JsonConvert.SerializeObject(\"test\");\n    }\n}\n";
        CSharpRewriteRpc rpc = CSharpRewriteRpc.getOrStart();

        List<SourceFile> sourceFiles = parseSolutionWithRefs(rpc, source, "Test.cs",
          "Newtonsoft.Json", "13.0.1");

        List<SourceFile> csFiles = sourceFiles.stream()
          .filter(f -> f instanceof Cs.CompilationUnit)
          .toList();
        assertThat(csFiles).hasSize(1);
        SourceFile sf = csFiles.getFirst();

        // Apply ChangeMethodName recipe directly via visitor
        var recipe = new ChangeMethodName(
          "Newtonsoft.Json.JsonConvert SerializeObject(..)", "ToJson", null, null);
        var visitor = recipe.getVisitor();
        var modified = (SourceFile) visitor.visit(sf, new InMemoryExecutionContext());
        assertThat(modified).as("Recipe visitor should produce a modified tree").isNotSameAs(sf);

        String printed = rpc.print(modified);
        assertThat(printed).contains("ToJson");
        assertThat(printed).doesNotContain("SerializeObject");
    }

    @Test
    void changeMethodName() {
        rewriteRun(
          spec -> spec
            .recipe(new ChangeMethodName(
              "Newtonsoft.Json.JsonConvert SerializeObject(..)", "ToJson", null, null))
            .parser(CSharpParser.builder().assemblyReferences("Newtonsoft.Json@13.0.1"))
            .typeValidationOptions(TypeValidation.builder()
              .build()),
          csproj(
            """
              <Project Sdk="Microsoft.NET.Sdk">
                <PropertyGroup>
                  <TargetFramework>net9.0</TargetFramework>
                </PropertyGroup>
                <ItemGroup>
                  <PackageReference Include="Newtonsoft.Json" Version="13.0.1" />
                </ItemGroup>
              </Project>
              """
          ),
          csharp(
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test() {
                      var json = JsonConvert.SerializeObject("test");
                  }
              }
              """,
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test() {
                      var json = JsonConvert.ToJson("test");
                  }
              }
              """
          )
        );
    }

    @Test
    void findMethods() {
        rewriteRun(
          spec -> spec
            .recipe(new FindMethods("Newtonsoft.Json.JsonConvert SerializeObject(..)", null))
            .parser(CSharpParser.builder().assemblyReferences("Newtonsoft.Json@13.0.1"))
            .typeValidationOptions(TypeValidation.builder()
              .build()),
          csproj(
            """
              <Project Sdk="Microsoft.NET.Sdk">
                <PropertyGroup>
                  <TargetFramework>net9.0</TargetFramework>
                </PropertyGroup>
                <ItemGroup>
                  <PackageReference Include="Newtonsoft.Json" Version="13.0.1" />
                </ItemGroup>
              </Project>
              """
          ),
          csharp(
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test() {
                      var json = JsonConvert.SerializeObject("test");
                  }
              }
              """,
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test() {
                      var json = /*~~>*/JsonConvert.SerializeObject("test");
                  }
              }
              """
          )
        );
    }

    @Test
    void findTypes() {
        rewriteRun(
          spec -> spec
            .recipe(new FindTypes("Newtonsoft.Json.JsonConvert", null))
            .parser(CSharpParser.builder().assemblyReferences("Newtonsoft.Json@13.0.1"))
            .typeValidationOptions(TypeValidation.builder()
              .build()),
          csproj(
            """
              <Project Sdk="Microsoft.NET.Sdk">
                <PropertyGroup>
                  <TargetFramework>net9.0</TargetFramework>
                </PropertyGroup>
                <ItemGroup>
                  <PackageReference Include="Newtonsoft.Json" Version="13.0.1" />
                </ItemGroup>
              </Project>
              """
          ),
          csharp(
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test() {
                      var json = JsonConvert.SerializeObject("test");
                  }
              }
              """,
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test() {
                      var json = /*~~>*/JsonConvert.SerializeObject("test");
                  }
              }
              """
          )
        );
    }

    @Test
    void findGenericTypesByNameWithArity() {
        String project = """
          <Project Sdk="Microsoft.NET.Sdk">
            <PropertyGroup>
              <TargetFramework>net9.0</TargetFramework>
            </PropertyGroup>
          </Project>
          """;
        String source = """
          using System.Collections.Generic;
          class Foo {
              void Test(List<int> list) {
                  list.Add(1);
              }
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new FindTypes("System.Collections.Generic.List`1", null)),
          csproj(project),
          csharp(
            source,
            """
              using System.Collections.Generic;
              class Foo {
                  void Test(/*~~>*/List<int> list) {
                      list.Add(1);
                  }
              }
              """
          )
        );

        rewriteRun(
          spec -> spec.recipe(new FindMethods("System.Collections.Generic.List`1 Add(..)", null)),
          csproj(project),
          csharp(
            source,
            """
              using System.Collections.Generic;
              class Foo {
                  void Test(List<int> list) {
                      /*~~>*/list.Add(1);
                  }
              }
              """
          )
        );

        rewriteRun(
          spec -> spec.recipe(new FindTypes("*..List`1", null)),
          csproj(project),
          csharp(
            source,
            """
              using System.Collections.Generic;
              class Foo {
                  void Test(/*~~>*/List<int> list) {
                      list.Add(1);
                  }
              }
              """
          )
        );

        // without arity, the name is that of a non-generic List, which the file doesn't use
        rewriteRun(
          spec -> spec.recipe(new FindTypes("System.Collections.Generic.List", null)),
          csproj(project),
          csharp(source)
        );
        rewriteRun(
          spec -> spec.recipe(new FindMethods("System.Collections.Generic.List Add(..)", null)),
          csproj(project),
          csharp(source)
        );
    }

    @Test
    void findMethodOnTypeNestedInGenericType() {
        rewriteRun(
          spec -> spec.recipe(new FindMethods("Outer`1.Inner M(..)", null)),
          csproj(
            """
              <Project Sdk="Microsoft.NET.Sdk">
                <PropertyGroup>
                  <TargetFramework>net9.0</TargetFramework>
                </PropertyGroup>
              </Project>
              """
          ),
          csharp(
            """
              class Outer<T> {
                  public class Inner {
                      public static void M() {
                      }
                  }
              }
              class Foo {
                  void Test() {
                      Outer<int>.Inner.M();
                  }
              }
              """,
            """
              class Outer<T> {
                  public class Inner {
                      public static void /*~~>*/M() {
                      }
                  }
              }
              class Foo {
                  void Test() {
                      /*~~>*/Outer<int>.Inner.M();
                  }
              }
              """
          )
        );
    }

    @Test
    void deleteMethodArgument() {
        rewriteRun(
          spec -> spec
            .recipe(new DeleteMethodArgument("Newtonsoft.Json.JsonConvert SerializeObject(..)", 1))
            .parser(CSharpParser.builder().assemblyReferences("Newtonsoft.Json@13.0.1"))
            .typeValidationOptions(TypeValidation.builder()
              .build()),
          csproj(
            """
              <Project Sdk="Microsoft.NET.Sdk">
                <PropertyGroup>
                  <TargetFramework>net9.0</TargetFramework>
                </PropertyGroup>
                <ItemGroup>
                  <PackageReference Include="Newtonsoft.Json" Version="13.0.1" />
                </ItemGroup>
              </Project>
              """
          ),
          csharp(
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test() {
                      var json = JsonConvert.SerializeObject("test", Formatting.Indented);
                  }
              }
              """,
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test() {
                      var json = JsonConvert.SerializeObject("test");
                  }
              }
              """
          )
        );
    }

    @Test
    void reorderMethodArguments() {
        rewriteRun(
          spec -> spec
            .recipe(new ReorderMethodArguments(
              "Newtonsoft.Json.JsonConvert SerializeObject(..)",
              new String[]{"formatting", "value"},
              null,
              null, null))
            .parser(CSharpParser.builder().assemblyReferences("Newtonsoft.Json@13.0.1"))
            .typeValidationOptions(TypeValidation.builder()
              .build()),
          csproj(
            """
              <Project Sdk="Microsoft.NET.Sdk">
                <PropertyGroup>
                  <TargetFramework>net9.0</TargetFramework>
                </PropertyGroup>
                <ItemGroup>
                  <PackageReference Include="Newtonsoft.Json" Version="13.0.1" />
                </ItemGroup>
              </Project>
              """
          ),
          csharp(
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test() {
                      var json = JsonConvert.SerializeObject("test", Formatting.Indented);
                  }
              }
              """,
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test() {
                      var json = JsonConvert.SerializeObject(Formatting.Indented, "test");
                  }
              }
              """
          )
        );
    }

    @Test
    void changeTypeOfAUnionsCase() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("Zoo.Cat", "Zoo.Lion", false)),
          csharp(
            """
              namespace Zoo
              {
                  class Cat { }
                  class Dog { }
                  union Pet(Dog, Cat);
              }
              """,
            """
              namespace Zoo
              {
                  class Lion { }
                  class Dog { }
                  union Pet(Dog, Lion);
              }
              """
          )
        );
    }

    @Test
    void changeType() {
        rewriteRun(
          spec -> spec
            .recipe(new ChangeType(
              "Newtonsoft.Json.JsonSerializer",
              "Newtonsoft.Json.JsonWriter", null))
            .parser(CSharpParser.builder().assemblyReferences("Newtonsoft.Json@13.0.1"))
            .typeValidationOptions(TypeValidation.builder()
              .build()),
          csproj(
            """
              <Project Sdk="Microsoft.NET.Sdk">
                <PropertyGroup>
                  <TargetFramework>net9.0</TargetFramework>
                </PropertyGroup>
                <ItemGroup>
                  <PackageReference Include="Newtonsoft.Json" Version="13.0.1" />
                </ItemGroup>
              </Project>
              """
          ),
          csharp(
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test(JsonSerializer s) {
                  }
              }
              """,
            """
              using Newtonsoft.Json;
              class Foo {
                  void Test(JsonWriter s) {
                  }
              }
              """
          )
        );
    }

    @Test
    void changePackage() {
        rewriteRun(
          spec -> spec
            .recipe(new ChangePackage(
              "Newtonsoft.Json", "MyJson", true))
            .parser(CSharpParser.builder().assemblyReferences("Newtonsoft.Json@13.0.1"))
            .typeValidationOptions(TypeValidation.builder()
              .build()),
          csproj(
            """
              <Project Sdk="Microsoft.NET.Sdk">
                <PropertyGroup>
                  <TargetFramework>net9.0</TargetFramework>
                </PropertyGroup>
                <ItemGroup>
                  <PackageReference Include="Newtonsoft.Json" Version="13.0.1" />
                </ItemGroup>
              </Project>
              """
          ),
          csharp(
            """
              class Foo {
                  void Test() {
                      var json = Newtonsoft.Json.JsonConvert.SerializeObject("test");
                  }
              }
              """,
            """
              class Foo {
                  void Test() {
                      var json = MyJson.JsonConvert.SerializeObject("test");
                  }
              }
              """
          )
        );
    }

}
