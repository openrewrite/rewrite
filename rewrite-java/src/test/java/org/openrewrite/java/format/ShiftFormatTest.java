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
package org.openrewrite.java.format;

import org.junit.jupiter.api.Test;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.style.IntelliJ;
import org.openrewrite.java.tree.J;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static java.util.Collections.emptySet;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.test.RewriteTest.toRecipe;

class ShiftFormatTest implements RewriteTest {

    @Test
    void shiftLeft() {
        assertThat(ShiftFormat.shiftLeft(IntelliJ.tabsAndIndents(), "        ", 1))
            .isEqualTo("    ");
    }

    @Test
    void shiftLeftTab() {
        assertThat(ShiftFormat.shiftLeft(IntelliJ.tabsAndIndents(), "\t\t", 1))
            .isEqualTo("	");
    }

    @Test
    void shiftLeftTabWithRemainder() {
        assertThat(ShiftFormat.shiftLeft(IntelliJ.tabsAndIndents(), "\t\t ", 1))
            .isEqualTo("\t ");
    }

    @Test
    void shiftRight() {
        assertThat(ShiftFormat.shiftRight(IntelliJ.tabsAndIndents(), "    ", 1))
            .isEqualTo("        ");
    }

    @Test
    void shiftRightTab() {
        assertThat(ShiftFormat.shiftRight(IntelliJ.tabsAndIndents().withUseTabCharacter(true), "\t", 1))
            .isEqualTo("\t\t");
    }

    @Test
    void shiftTextBlockRight() {
        String before = """
          class Test {
              String s() {
                  return \"""
                      first \\
                      continued

                      second
                      \""";
              }
          }
          """;
        String after = """
          class Test {
                  String s() {
                      return \"""
                          first \\
                          continued

                          second
                          \""";
                  }
          }
          """;
        rewriteRun(
          spec -> shiftMethods(spec, 1),
          java(before, after)
        );
        assertSameTextBlockValues(before, after);
    }

    @Test
    void shiftTextBlockClosedOnLastContentLineRightTwice() {
        String before = """
          class Test {
              String s() {
                  return \"""
                      first
                        second\""";
              }
          }
          """;
        String after = """
          class Test {
                      String s() {
                          return \"""
                              first
                                second\""";
                      }
          }
          """;
        rewriteRun(
          spec -> shiftMethods(spec, 2),
          java(before, after)
        );
        assertSameTextBlockValues(before, after);
    }

    @Test
    void shiftTextBlockLeft() {
        String before = """
          class Test {
              class Inner {
                  String s() {
                      return \"""
                          first

                            second
                          \""";
                  }
              }
          }
          """;
        String after = """
          class Test {
              class Inner {
              String s() {
                  return \"""
                      first

                        second
                      \""";
              }
              }
          }
          """;
        rewriteRun(
          spec -> shiftMethods(spec, -1),
          java(before, after)
        );
        assertSameTextBlockValues(before, after);
    }

    @Test
    void shiftCommentsRight() {
        rewriteRun(
          spec -> shiftMethods(spec, 1),
          java(
            """
              class Test {
                  /**
                   * Javadoc.
                   *
                   * @return nothing
                   */
                  void m() {
                      /*
                       * Block comment

                       * after a blank line
                       */
                      int a = 1; // trailing
                  }
              }
              """,
            """
              class Test {
                      /**
                       * Javadoc.
                       *
                       * @return nothing
                       */
                      void m() {
                          /*
                           * Block comment

                           * after a blank line
                           */
                          int a = 1; // trailing
                      }
              }
              """
          )
        );
    }

    @Test
    void shiftCommentsLeft() {
        rewriteRun(
          spec -> shiftMethods(spec, -1),
          java(
            """
              class Test {
                  /**
                   * Javadoc.
                   */
                  void m() {
                      /*
                       * Block comment
                       */
                  }
              }
              """,
            """
              class Test {
              /**
               * Javadoc.
               */
              void m() {
                  /*
                   * Block comment
                   */
              }
              }
              """
          )
        );
    }

    @Test
    void shiftLeftRemovesOnlyAvailableWhitespace() {
        rewriteRun(
          spec -> shiftMethods(spec, -1),
          java(
            """
              class Test {
                  void m() {
                      /*
                ok
                       */
                  }
              }
              """,
            """
              class Test {
              void m() {
                  /*
              ok
                   */
              }
              }
              """
          )
        );
    }

    @Test
    void shiftWithTabs() {
        String before = """
          class Test {
          \t/**
          \t * Javadoc.
          \t */
          \tString s() {
          \t\t/*
          \t\t * Block comment
          \t\t */
          \t\treturn \"""
          \t\t\tfirst

          \t\t\tsecond
          \t\t\t\""";
          \t}
          }
          """;
        String after = """
          class Test {
          \t\t/**
          \t\t * Javadoc.
          \t\t */
          \t\tString s() {
          \t\t\t/*
          \t\t\t * Block comment
          \t\t\t */
          \t\t\treturn \"""
          \t\t\t\tfirst

          \t\t\t\tsecond
          \t\t\t\t\""";
          \t\t}
          }
          """;
        rewriteRun(
          spec -> shiftMethods(spec, 1).parser(JavaParser.fromJavaVersion().styles(singletonList(
            new NamedStyles(randomId(), "test", "test", "test", emptySet(),
              singletonList(IntelliJ.tabsAndIndents().withUseTabCharacter(true)))))),
          java(before, after)
        );
        rewriteRun(
          spec -> shiftMethods(spec, -1).parser(JavaParser.fromJavaVersion().styles(singletonList(
            new NamedStyles(randomId(), "test", "test", "test", emptySet(),
              singletonList(IntelliJ.tabsAndIndents().withUseTabCharacter(true)))))),
          java(after, before)
        );
        assertSameTextBlockValues(before, after);
    }

    @Test
    void keepsWindowsLineEndingsInTextBlocks() {
        String before = "class Test {\r\n" +
                        "    String s() {\r\n" +
                        "        return \"\"\"\r\n" +
                        "            first\r\n" +
                        "\r\n" +
                        "            second\r\n" +
                        "            \"\"\";\r\n" +
                        "    }\r\n" +
                        "}\r\n";
        String after = "class Test {\r\n" +
                       "        String s() {\r\n" +
                       "            return \"\"\"\r\n" +
                       "                first\r\n" +
                       "\r\n" +
                       "                second\r\n" +
                       "                \"\"\";\r\n" +
                       "        }\r\n" +
                       "}\r\n";
        J.CompilationUnit cu = parse(before);
        J.CompilationUnit shifted = (J.CompilationUnit) shiftMethods(1).visitNonNull(cu, new InMemoryExecutionContext());
        assertThat(shifted.printAll()).isEqualTo(after);
        assertSameTextBlockValues(before, after);
    }

    private static RecipeSpec shiftMethods(RecipeSpec spec, int shift) {
        return spec.recipe(toRecipe(() -> shiftMethods(shift)))
          .cycles(1)
          .expectedCyclesThatMakeChanges(1);
    }

    private static JavaIsoVisitor<ExecutionContext> shiftMethods(int shift) {
        return new JavaIsoVisitor<>() {
            @Override
            public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                Cursor parent = getCursor().getParentOrThrow();
                return ShiftFormat.indent(method, parent, shift);
            }
        };
    }

    private static void assertSameTextBlockValues(String before, String after) {
        List<Object> values = textBlockValues(before);
        assertThat(values).isNotEmpty();
        assertThat(textBlockValues(after)).isEqualTo(values);
    }

    private static List<Object> textBlockValues(String source) {
        List<Object> values = new ArrayList<>();
        new JavaIsoVisitor<List<Object>>() {
            @Override
            public J.Literal visitLiteral(J.Literal literal, List<Object> values) {
                if (literal.getValueSource() != null && literal.getValueSource().startsWith("\"\"\"")) {
                    values.add(literal.getValue());
                }
                return literal;
            }
        }.visit(parse(source), values);
        return values;
    }

    private static J.CompilationUnit parse(String source) {
        return JavaParser.fromJavaVersion().build()
          .parse(new InMemoryExecutionContext(), source)
          .map(J.CompilationUnit.class::cast)
          .findFirst()
          .orElseThrow();
    }
}
