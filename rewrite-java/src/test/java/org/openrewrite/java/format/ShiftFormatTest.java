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

import org.junit.jupiter.api.Nested;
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
import org.openrewrite.test.SourceSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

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
    void shiftLeftKeepsAlignmentAfterTheIndent() {
        assertThat(ShiftFormat.shiftLeft(IntelliJ.tabsAndIndents().withUseTabCharacter(true), "\t\t *", 1))
            .isEqualTo("\t *");
    }

    @Test
    void shiftRightKeepsAlignmentAfterTheIndent() {
        assertThat(ShiftFormat.shiftRight(IntelliJ.tabsAndIndents().withUseTabCharacter(true), "\t *", 1))
            .isEqualTo("\t\t *");
    }

    @Nested
    class TextBlocks {

        @Test
        void shiftRight() {
            rewriteRun(
              spec -> shiftMethods(spec, 1),
              java(
                """
                  class Test {
                      String s() {
                          return \"""
                              first \\
                              continued

                              second
                              \""";
                      }
                  }
                  """,
                """
                  class Test {
                          String s() {
                              return \"""
                                  first \\
                                  continued

                                  second
                                  \""";
                          }
                  }
                  """,
                keepsTextBlockValues()
              )
            );
        }

        @Test
        void closingDelimiterOnLastContentLine() {
            rewriteRun(
              spec -> shiftMethods(spec, 2),
              java(
                """
                  class Test {
                      String s() {
                          return \"""
                              first
                                second\""";
                      }
                  }
                  """,
                """
                  class Test {
                              String s() {
                                  return \"""
                                      first
                                        second\""";
                              }
                  }
                  """,
                keepsTextBlockValues()
              )
            );
        }

        @Test
        void shiftLeft() {
            rewriteRun(
              spec -> shiftMethods(spec, -1),
              java(
                """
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
                  """,
                """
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
                  """,
                keepsTextBlockValues()
              )
            );
        }

        @Test
        void shiftLeftKeepsAlignmentOfLinesWithLittleIndent() {
            rewriteRun(
              spec -> shiftMethods(spec, -1),
              java(
                """
                  class Test {
                          String s() {
                              return \"""
                    first
                      second
                    \""";
                          }
                  }
                  """,
                """
                  class Test {
                      String s() {
                          return \"""
                  first
                    second
                  \""";
                      }
                  }
                  """,
                keepsTextBlockValues()
              )
            );
        }

        @Test
        void shiftLeftKeepsAlignmentOfTabsAndSpaces() {
            rewriteRun(
              spec -> shiftMethods(spec, -1),
              java(
                """
                  class Test {
                          String s() {
                              return \"""
                  \tfirst
                      second
                  \t\""";
                          }
                  }
                  """,
                """
                  class Test {
                      String s() {
                          return \"""
                  \tfirst
                      second
                  \t\""";
                      }
                  }
                  """,
                keepsTextBlockValues()
              )
            );
        }

        @Test
        void whitespaceOnlyLinesDoNotSetTheLeftColumn() {
            rewriteRun(
              spec -> shiftMethods(spec, 1),
              java(
                """
                  class Test {
                      String s() {
                          return \"""
                              first
                   \s
                                     \s
                              second
                              \""";
                      }
                  }
                  """,
                """
                  class Test {
                          String s() {
                              return \"""
                                  first
                   \s
                                     \s
                                  second
                                  \""";
                          }
                  }
                  """,
                keepsTextBlockValues()
              )
            );
        }

        @Test
        void shiftRightWithTabs() {
            rewriteRun(
              spec -> tabs(shiftMethods(spec, 1)),
              java(
                """
                  class Test {
                  \tString s() {
                  \t\treturn \"""
                  \t\t\tfirst

                  \t\t\tsecond
                  \t\t\t\""";
                  \t}
                  }
                  """,
                """
                  class Test {
                  \t\tString s() {
                  \t\t\treturn \"""
                  \t\t\t\tfirst

                  \t\t\t\tsecond
                  \t\t\t\t\""";
                  \t\t}
                  }
                  """,
                keepsTextBlockValues()
              )
            );
        }

        @Test
        void shiftLeftWithTabs() {
            rewriteRun(
              spec -> tabs(shiftMethods(spec, -1)),
              java(
                """
                  class Test {
                  \t\tString s() {
                  \t\t\treturn \"""
                  \t\t\t\tfirst

                  \t\t\t\tsecond
                  \t\t\t\t\""";
                  \t\t}
                  }
                  """,
                """
                  class Test {
                  \tString s() {
                  \t\treturn \"""
                  \t\t\tfirst

                  \t\t\tsecond
                  \t\t\t\""";
                  \t}
                  }
                  """,
                keepsTextBlockValues()
              )
            );
        }

        @Test
        void keepsWindowsLineEndings() {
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
            assertThat(textBlockValues(parse(after))).isEqualTo(textBlockValues(cu));
        }
    }

    @Nested
    class BlockComments {

        @Test
        void shiftRight() {
            rewriteRun(
              spec -> shiftMethods(spec, 1),
              java(
                """
                  class Test {
                      void m() {
                          /*
                           * Block comment

                           * after a blank line
                           */
                          int a = 1;
                      }
                  }
                  """,
                """
                  class Test {
                          void m() {
                              /*
                               * Block comment

                               * after a blank line
                               */
                              int a = 1;
                          }
                  }
                  """
              )
            );
        }

        @Test
        void shiftLeft() {
            rewriteRun(
              spec -> shiftMethods(spec, -1),
              java(
                """
                  class Test {
                      void m() {
                          /*
                           * Block comment
                           */
                      }
                  }
                  """,
                """
                  class Test {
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
        void shiftRightWithTabs() {
            rewriteRun(
              spec -> tabs(shiftMethods(spec, 1)),
              java(
                """
                  class Test {
                  \tvoid m() {
                  \t\t/*
                  \t\t * Block comment
                  \t\t */
                  \t}
                  }
                  """,
                """
                  class Test {
                  \t\tvoid m() {
                  \t\t\t/*
                  \t\t\t * Block comment
                  \t\t\t */
                  \t\t}
                  }
                  """
              )
            );
        }

        @Test
        void shiftLeftWithTabs() {
            rewriteRun(
              spec -> tabs(shiftMethods(spec, -1)),
              java(
                """
                  class Test {
                  \t\tvoid m() {
                  \t\t\t/*
                  \t\t\t * Block comment
                  \t\t\t */
                  \t\t}
                  }
                  """,
                """
                  class Test {
                  \tvoid m() {
                  \t\t/*
                  \t\t * Block comment
                  \t\t */
                  \t}
                  }
                  """
              )
            );
        }
    }

    @Nested
    class JavadocComments {

        @Test
        void shiftRight() {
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
                          }
                  }
                  """
              )
            );
        }

        @Test
        void shiftLeft() {
            rewriteRun(
              spec -> shiftMethods(spec, -1),
              java(
                """
                  class Test {
                      /**
                       * Javadoc.
                       */
                      void m() {
                      }
                  }
                  """,
                """
                  class Test {
                  /**
                   * Javadoc.
                   */
                  void m() {
                  }
                  }
                  """
              )
            );
        }

        @Test
        void shiftRightWithTabs() {
            rewriteRun(
              spec -> tabs(shiftMethods(spec, 1)),
              java(
                """
                  class Test {
                  \t/**
                  \t * Javadoc.
                  \t */
                  \tvoid m() {
                  \t}
                  }
                  """,
                """
                  class Test {
                  \t\t/**
                  \t\t * Javadoc.
                  \t\t */
                  \t\tvoid m() {
                  \t\t}
                  }
                  """
              )
            );
        }

        @Test
        void shiftLeftWithTabs() {
            rewriteRun(
              spec -> tabs(shiftMethods(spec, -1)),
              java(
                """
                  class Test {
                  \t\t/**
                  \t\t * Javadoc.
                  \t\t */
                  \t\tvoid m() {
                  \t\t}
                  }
                  """,
                """
                  class Test {
                  \t/**
                  \t * Javadoc.
                  \t */
                  \tvoid m() {
                  \t}
                  }
                  """
              )
            );
        }
    }

    private static RecipeSpec shiftMethods(RecipeSpec spec, int shift) {
        return spec.recipe(toRecipe(() -> shiftMethods(shift)))
          .cycles(1)
          .expectedCyclesThatMakeChanges(1);
    }

    private static RecipeSpec tabs(RecipeSpec spec) {
        return spec.parser(JavaParser.fromJavaVersion().styles(singletonList(
          new NamedStyles(randomId(), "test", "test", "test", emptySet(),
            singletonList(IntelliJ.tabsAndIndents().withUseTabCharacter(true))))));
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

    // The literal's value is carried over into the after tree, so only reparsing the printed source shows a change
    private static Consumer<SourceSpec<J.CompilationUnit>> keepsTextBlockValues() {
        List<Object> before = new ArrayList<>();
        return spec -> spec
          .beforeRecipe(cu -> before.addAll(textBlockValues(cu)))
          .afterRecipe(cu -> assertThat(textBlockValues(parse(cu.printAll())))
            .isNotEmpty()
            .isEqualTo(before));
    }

    private static List<Object> textBlockValues(J.CompilationUnit cu) {
        List<Object> values = new ArrayList<>();
        new JavaIsoVisitor<List<Object>>() {
            @Override
            public J.Literal visitLiteral(J.Literal literal, List<Object> values) {
                if (literal.getValueSource() != null && literal.getValueSource().startsWith("\"\"\"")) {
                    values.add(literal.getValue());
                }
                return literal;
            }
        }.visit(cu, values);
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
