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
package org.openrewrite.golang;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.golang.internal.GoExecutor;
import org.openrewrite.golang.rpc.GoRewriteRpc;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.test.RewriteTest;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.golang.Assertions.go;
import static org.openrewrite.golang.Assertions.goMod;
import static org.openrewrite.golang.Assertions.goProject;


/**
 * Whether the parser attributes a type declared in a sibling package of the same module.
 * <p>
 * Several of Go's rules are package-scoped and cannot be stated in one file: an interface with an
 * unexported method is satisfiable only inside the package that declares it, and a type's identity
 * carries the package that declared it. A conformance corpus can only reach those rules if a
 * multi-package parse attributes across the package boundary, so this establishes whether it does.
 */
@EnabledIf("org.openrewrite.golang.MultiPackageAttributionTest#goIsAvailable")
class MultiPackageAttributionTest implements RewriteTest {

    @BeforeAll
    static void startEngine() throws Exception {
        BundledEngine.use();
    }

    @AfterAll
    static void stopEngine() {
        GoRewriteRpc.shutdownCurrent();
    }

    @SuppressWarnings("unused")
    static boolean goIsAvailable() {
        return GoExecutor.GO.find() != null;
    }

    /**
     * The same two packages as {@link #aTypeFromASiblingPackageIsAttributed()}, staged as real files with
     * {@code relativeTo} at the module root, which is what the Go-side cross-package tests do. This
     * separates the parser's capability from how the {@code goProject} fixtures reach it.
     */
    @Test
    void aTypeFromASiblingPackageIsAttributedWhenStagedOnDisk(@TempDir Path root) throws Exception {
        String goMod = """
          module example.com/shop

          go 1.21
          """;
        Files.writeString(root.resolve("go.mod"), goMod);
        Files.createDirectories(root.resolve("store"));
        Files.writeString(root.resolve("store/store.go"), """
          package store

          type Store interface {
          	Get(key string) string
          }
          """);
        Files.writeString(root.resolve("app.go"), """
          package main

          import "example.com/shop/store"

          var s store.Store

          func main() {
          	_ = s
          }
          """);

        List<SourceFile> parsed = GolangParser.builder()
                .module("example.com/shop")
                .goMod(goMod)
                .build()
                .parseInputs(List.of(
                        new Parser.Input(root.resolve("store/store.go"), () -> read(root.resolve("store/store.go"))),
                        new Parser.Input(root.resolve("app.go"), () -> read(root.resolve("app.go")))),
                        root, new InMemoryExecutionContext())
                .toList();

        assertThat(parsed).as("both files parse").hasSize(2);
        SourceFile appCu = parsed.stream()
                .filter(sf -> sf.getSourcePath().getFileName().toString().equals("app.go"))
                .findFirst().orElseThrow();

        Map<String, JavaType> onDisk = new HashMap<>();
        new GolangVisitor<Integer>() {
            @Override
            public J visitIdentifier(J.Identifier ident, Integer p) {
                if (ident.getType() != null) {
                    onDisk.putIfAbsent(ident.getSimpleName(), ident.getType());
                }
                return super.visitIdentifier(ident, p);
            }
        }.visit(appCu, 0);

        JavaType s = onDisk.get("s");
        assertThat(s).as("`s` carries a type; attributed names were %s", onDisk.keySet()).isNotNull();
        assertThat(s.toString())
          .as("the type of `s` names the sibling package, but was %s %s", s.getClass().getSimpleName(), s)
          .contains("store");
    }

    /**
     * The same module one directory below {@code relativeTo}, which is the layout a
     * {@code goProject("shop", ...)} fixture produces. Source paths then relativize to
     * {@code shop/store/store.go}, and the import path the importer derives carries the project
     * directory the module root does not.
     */
    @Test
    void aTypeFromASiblingPackageIsAttributedWhenTheModuleIsBelowTheRoot(@TempDir Path root) throws Exception {
        Path module = root.resolve("shop");
        String goMod = """
          module example.com/shop

          go 1.21
          """;
        Files.createDirectories(module.resolve("store"));
        Files.writeString(module.resolve("go.mod"), goMod);
        Files.writeString(module.resolve("store/store.go"), """
          package store

          type Store interface {
          	Get(key string) string
          }
          """);
        Files.writeString(module.resolve("app.go"), """
          package main

          import "example.com/shop/store"

          var s store.Store

          func main() {
          	_ = s
          }
          """);

        SourceFile appCu = GolangParser.builder()
                .module("example.com/shop")
                .goMod(goMod)
                .build()
                .parseInputs(List.of(
                        new Parser.Input(module.resolve("store/store.go"), () -> read(module.resolve("store/store.go"))),
                        new Parser.Input(module.resolve("app.go"), () -> read(module.resolve("app.go")))),
                        root, new InMemoryExecutionContext())
                .filter(sf -> sf.getSourcePath().getFileName().toString().equals("app.go"))
                .findFirst().orElseThrow();

        Map<String, JavaType> nested = new HashMap<>();
        new GolangVisitor<Integer>() {
            @Override
            public J visitIdentifier(J.Identifier ident, Integer p) {
                if (ident.getType() != null) {
                    nested.putIfAbsent(ident.getSimpleName(), ident.getType());
                }
                return super.visitIdentifier(ident, p);
            }
        }.visit(appCu, 0);

        JavaType s = nested.get("s");
        assertThat(s).as("`s` carries a type; attributed names were %s", nested.keySet()).isNotNull();
        assertThat(s.toString())
          .as("the type of `s` names the sibling package when the module is below relativeTo, but was %s %s",
                  s.getClass().getSimpleName(), s)
          .contains("store");
    }

    private static InputStream read(Path path) {
        try {
            return Files.newInputStream(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void aTypeFromASiblingPackageIsAttributed() {
        Map<String, JavaType> attributed = new HashMap<>();
        rewriteRun(
          goProject("shop",
            goMod(
              """
                module example.com/shop

                go 1.21
                """
            ),
            go(
              """
                package store

                type Store interface {
                	Get(key string) string
                }
                """,
              spec -> spec.path("store/store.go")
            ),
            go(
              """
                package main

                import "example.com/shop/store"

                var s store.Store

                func main() {
                	_ = s
                }
                """,
              spec -> spec.afterRecipe(cu -> new GolangVisitor<Integer>() {
                  @Override
                  public J visitIdentifier(J.Identifier ident, Integer p) {
                      if (ident.getType() != null) {
                          attributed.putIfAbsent(ident.getSimpleName(), ident.getType());
                      }
                      return super.visitIdentifier(ident, p);
                  }
              }.visit(cu, 0))
            )
          )
        );

        JavaType s = attributed.get("s");
        assertThat(s).as("`s` carries a type; attributed names were %s", attributed.keySet()).isNotNull();
        assertThat(s.toString())
          .as("the type of `s` names the sibling package that declares Store, but was %s %s",
                  s.getClass().getSimpleName(), s)
          .contains("store");
    }

    @Test
    void aTypeFromASiblingFileOfTheSamePackageIsAttributed() {
        Map<String, JavaType> attributed = new HashMap<>();
        rewriteRun(
          goProject("shop",
            goMod(
              """
                module example.com/shop

                go 1.21
                """
            ),
            go(
              """
                package main

                type Store interface {
                	Get(key string) string
                }
                """
            ),
            go(
              """
                package main

                var s Store

                func main() {
                	_ = s
                }
                """,
              spec -> spec.path("app.go").afterRecipe(cu -> new GolangVisitor<Integer>() {
                  @Override
                  public J visitIdentifier(J.Identifier ident, Integer p) {
                      if (ident.getType() != null) {
                          attributed.putIfAbsent(ident.getSimpleName(), ident.getType());
                      }
                      return super.visitIdentifier(ident, p);
                  }
              }.visit(cu, 0))
            )
          )
        );

        JavaType s = attributed.get("s");
        assertThat(s).as("`s` carries a type; attributed names were %s", attributed.keySet()).isNotNull();
        assertThat(s.toString())
          .as("the type of `s` names Store from the sibling file, but was %s %s",
                  s.getClass().getSimpleName(), s)
          .contains("Store");
    }
}
