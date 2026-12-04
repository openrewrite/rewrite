/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.java.format;

import org.junit.jupiter.api.Test;
import org.openrewrite.config.Environment;
import org.openrewrite.java.JavaParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.function.Consumer;

import static org.openrewrite.java.Assertions.java;

/**
 * Each source here is code that palantir-java-format 2.103.0 leaves as it is, taken from the layouts it produced
 * for public repositories. {@code AutoFormat} with the named style must leave it alone too.
 */
class PalantirJavaFormatTest implements RewriteTest {

    private static Consumer<RecipeSpec> palantir() {
        return spec -> spec
          .recipe(new AutoFormat(null))
          .parser(JavaParser.fromJavaVersion().styles(
            Environment.builder().scanRuntimeClasspath().build().activateStyles("org.openrewrite.java.PalantirJavaFormat")));
    }

    @Test
    void emptyBodiesAndArrayInitializerSpacing() {
        rewriteRun(
          palantir(),
          java(
            """
              class A {
                  private A() {}

                  void m() {
                      Runnable r = () -> {};
                      if (r == null) {}
                      byte[] bytes = {1, 2};
                      int[][] grid = {{1}, {2}};
                      byte[] other = new byte[] {1};
                  }

                  static class B {}
              }
              """
          )
        );
    }

    @Test
    void wrappedTryResourcesAndForClausesAreIndented() {
        rewriteRun(
          palantir(),
          java(
            """
              import java.io.StringReader;
              import java.util.Iterator;
              import java.util.List;

              class A {
                  void m(String query) throws Exception {
                      try (StringReader a = new StringReader(query);
                              StringReader b = new StringReader(query)) {
                          a.read();
                      }
                      for (Iterator<String> it = List.of(query, query, query).iterator();
                              it.hasNext(); ) {
                          it.next();
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void noBlankLinesAreAdded() {
        rewriteRun(
          palantir(),
          java(
            """
              /** License. */
              import java.util.List;

              class A {
                  void a() {}
                  /** The next method. */
                  void b() {}
                  // region
                  void c() {}
                  // endregion
              }
              """
          )
        );
    }

    @Test
    void argumentsOfTheFirstCallOfABrokenChain() {
        rewriteRun(
          palantir(),
          java(
            """
              import java.util.List;
              import java.util.stream.Collectors;
              import java.util.stream.Stream;

              class A {
                  List<String> m(List<String> first, List<String> second) {
                      return Stream.concat(
                                      first.stream().map(String::trim),
                                      second.stream().map(String::strip))
                              .collect(Collectors.toList());
                  }

                  String n() {
                      return new StringBuilder(
                                      "a very long initial value that does not fit on the line with the constructor call")
                              .append("b")
                              .toString();
                  }

                  int o() {
                      return Math.max(
                                      Integer.parseInt("1"),
                                      Integer.parseInt("2"))
                              - 3;
                  }
              }
              """
          )
        );
    }

    @Test
    void nestedOperatorsAndTernaries() {
        rewriteRun(
          palantir(),
          java(
            """
              class A {
                  boolean m(Object a, Object b) {
                      return (a == b)
                              || (b instanceof String
                                      && a.equals(b));
                  }

                  String n(String a) {
                      return a == null
                              ? "null"
                              : "x".equals(a)
                                      ? "x"
                                      : "other";
                  }

                  String o() {
                      String s = String.valueOf("a"
                              + "b"
                              + "c");
                      return s;
                  }
              }
              """
          )
        );
    }

    @Test
    void keywordListsAndWrappedDeclarations() {
        rewriteRun(
          palantir(),
          java(
            """
              abstract class A
                      implements Runnable,
                              Comparable<A>,
                              java.io.Serializable {
                  abstract void m()
                          throws java.io.IOException,
                                  InterruptedException,
                                  IllegalStateException;

                  private java.util.Map<String, java.util.Map<String, java.util.List<String>>>
                          getTheMap() {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void arrayInitializerElements() {
        rewriteRun(
          palantir(),
          java(
            """
              class A {
                  String[] names = {
                      "a", "b",
                      "c"
                  };
              }
              """
          )
        );
    }
}
