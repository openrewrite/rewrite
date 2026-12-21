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
package org.openrewrite.ruby.tree;

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.ruby.RubyParser;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RewriteTest;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;
import static org.openrewrite.test.RewriteTest.toRecipe;

/**
 * A heredoc's body lives outside its node's span, which makes both ends of it — the terminator scan
 * in the parser and the replay in the printer — worth pinning down on their own.
 */
class HeredocTest implements RewriteTest {

    @Test
    void bodyLineBeginningWithTheTerminator() {
        rewriteRun(
          ruby(
            """
              sql = <<~SQL
                SQL fragment
              SQL
              puts sql
              """
          )
        );
    }

    @Test
    void bodyLineBeginningWithTheTerminatorAsAPrefix() {
        rewriteRun(
          ruby(
            """
              q = <<~SQL
                SQL_MODE = 1
              SQL
              puts q
              """
          )
        );
    }

    @Test
    void plainHeredoc() {
        rewriteRun(
          ruby(
            """
              x = <<EOS
                hello
              EOS
              puts x
              """
          )
        );
    }

    /**
     * Only {@code <<~} and {@code <<-} may indent the terminator; for a plain {@code <<ID} an
     * indented line that reads exactly like the id is body text.
     */
    @Test
    void plainHeredocTerminatesOnlyAtColumnZero() {
        rewriteRun(
          ruby(
            """
              x = <<EOS
                EOS
              EOS
              puts x
              """
          )
        );
    }

    @Test
    void indentedTerminator() {
        rewriteRun(
          ruby(
            """
              def sql
                x = <<-SQL
                  SELECT 1
                  SQL
                puts x
              end
              """
          )
        );
    }

    @Test
    void heredocEndsTheFile() {
        rewriteRun(
          ruby(
            """
              puts <<~MSG
                MSG is broken
              MSG
              """
          )
        );
    }

    @Test
    void emptyBody() {
        rewriteRun(
          ruby(
            """
              x = <<~SQL
              SQL
              puts x
              """
          )
        );
    }

    /**
     * Serialization and any prefix-rewriting recipe hand back an equal-but-distinct {@link Space},
     * which must not cost the heredoc its body.
     */
    @Test
    void rebuildingEverySpaceKeepsTheBody() {
        String source = "x = <<~A # note\n  body\nA\nputs x\n";
        SourceFile rebuilt = (SourceFile) new RubyIsoVisitor<Integer>() {
            @Override
            public Space visitSpace(Space space, Space.Location loc, Integer p) {
                return Space.build(space.getWhitespace(), space.getComments());
            }
        }.visitNonNull(parse(source), 0);
        assertThat(rebuilt.printAll()).isEqualTo(source);
    }

    /**
     * The body has no following statement to hang off of any more, and dropping it would leave the
     * file unparseable.
     */
    @Test
    void deletingTheLastStatementDrainsTheBody() {
        Rb.CompilationUnit cu = parse("x = <<-SQL\n  SELECT 1\nSQL\ny = 2\n");
        assertThat(cu.withStatements(cu.getStatements().subList(0, 1)).printAll())
                .isEqualTo("x = <<-SQL\n  SELECT 1\nSQL\n");
    }

    @Test
    void insertingAStatementAfterAHeredocKeepsTheBodyInPlace() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.Block visitBlock(J.Block block, ExecutionContext ctx) {
                  J.Block b = super.visitBlock(block, ctx);
                  if (b.getStatements().size() != 1) {
                      return b;
                  }
                  Statement puts = parseStatement("puts \"x\"").withPrefix(Space.format("\n  "));
                  return b.withStatements(ListUtils.concat(b.getStatements(), puts));
              }
          })),
          ruby(
            """
              def sql
                <<-SQL
                  SELECT 1
                SQL
              end
              """,
            """
              def sql
                <<-SQL
                  SELECT 1
                SQL
                puts "x"
              end
              """
          )
        );
    }

    @Test
    void deletingTheStatementAfterAHeredocKeepsTheBody() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public Rb.CompilationUnit visitCompilationUnit(Rb.CompilationUnit cu, ExecutionContext ctx) {
                  List<Statement> statements = cu.getStatements();
                  return statements.size() != 3 ? cu :
                          cu.withStatements(Arrays.asList(statements.get(0), statements.get(2)));
              }
          })),
          ruby(
            """
              x = <<-SQL
                SELECT 1
              SQL
              y = 2
              puts x
              """,
            """
              x = <<-SQL
                SELECT 1
              SQL
              puts x
              """
          )
        );
    }

    /**
     * The body is an ordinary {@link J.Literal}, so a recipe that has never heard of heredocs
     * rewrites it and the marker and terminator have to survive.
     */
    @Test
    void rewritingTheBodyLiteral() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.Literal visitLiteral(J.Literal literal, ExecutionContext ctx) {
                  return literal.getValue() != null && literal.getValue().toString().contains("SELECT 1") ?
                          literal.withValue("SELECT 2\n").withValueSource("  SELECT 2\n") : literal;
              }
          })),
          ruby(
            """
              x = <<~SQL
                SELECT 1
              SQL
              """,
            """
              x = <<~SQL
                SELECT 2
              SQL
              """
          )
        );
    }

    /**
     * The naive literal idiom writes a quoted, newline-free source; the terminator still has to
     * start a line of its own so that the output parses.
     */
    @Test
    void rewritingTheBodyLiteralWithoutATrailingNewline() {
        rewriteRun(
          // the naive idiom replaces the body's indentation along with its text
          spec -> spec.recipeQualityValidation(RecipeQualityValidation.builder().keepEditedLineIndentation(false).build())
            .recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.Literal visitLiteral(J.Literal literal, ExecutionContext ctx) {
                  return literal.getValue() != null && literal.getValue().toString().contains("SELECT 1") ?
                          literal.withValue("SELECT 2").withValueSource("\"SELECT 2\"") : literal;
              }
          })),
          ruby(
            """
              x = <<~SQL
                SELECT 1
              SQL
              """,
            """
              x = <<~SQL
              "SELECT 2"
              SQL
              """
          )
        );
    }

    private static Rb.CompilationUnit parse(String source) {
        return (Rb.CompilationUnit) RubyParser.builder().build().parse(source)
                .findFirst().orElseThrow();
    }

    private static Statement parseStatement(String source) {
        return parse(source).getStatements().get(0);
    }

    @Test
    void interpolatedBodyIsAComplexString() {
        rewriteRun(
          ruby(
            """
              items.each { |arg| puts <<~TEXT }
                value #{arg}
              TEXT
              """,
            spec -> spec.afterRecipe(cu -> new RubyIsoVisitor<Integer>() {
                @Override
                public Rb.Heredoc visitHeredoc(Rb.Heredoc heredoc, Integer p) {
                    assertThat(heredoc.getValue()).isInstanceOfSatisfying(Rb.ComplexString.class,
                      body -> assertThat(body.getDelimiter()).isEmpty());
                    return super.visitHeredoc(heredoc, p);
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void backtickHeredoc() {
        rewriteRun(
          ruby(
            """
              command = <<~`SHELL`
                echo hello
              SHELL
              """
          )
        );
    }

    @Test
    void editsInterpolationAcrossHeredocStyles() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, ExecutionContext ctx) {
                  J.MethodInvocation m = super.visitMethodInvocation(call, ctx);
                  return m.getSimpleName().equals("old_api") ? m.withName(m.getName().withSimpleName("new_api")) : m;
              }
          })),
          ruby(
            """
              plain = <<TEXT
              #{old_api(1)}
              TEXT
              indented = <<-TEXT
                #{old_api(1)}
                TEXT
              quoted = <<~"TEXT"
                a #{old_api(1)} b
              TEXT
              command = <<~`SHELL`
                echo #{old_api(1)}
              SHELL
              """,
            """
              plain = <<TEXT
              #{new_api(1)}
              TEXT
              indented = <<-TEXT
                #{new_api(1)}
                TEXT
              quoted = <<~"TEXT"
                a #{new_api(1)} b
              TEXT
              command = <<~`SHELL`
                echo #{new_api(1)}
              SHELL
              """
          )
        );
    }

    @Test
    void editsAdjacentAndNestedBodies() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, ExecutionContext ctx) {
                  J.MethodInvocation m = super.visitMethodInvocation(call, ctx);
                  return m.getSimpleName().equals("old_api") ? m.withName(m.getName().withSimpleName("new_api")) : m;
              }
          })),
          ruby(
            """
              puts(<<~A, <<~B)
                #{old_api(<<~C)}
                  #{old_api(1)}
                C
              A
                #{old_api(2)}
              B
              """,
            """
              puts(<<~A, <<~B)
                #{new_api(<<~C)}
                  #{new_api(1)}
                C
              A
                #{new_api(2)}
              B
              """
          )
        );
    }

    @Test
    void editsNestedBodiesWithTheSameDelimiter() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, ExecutionContext ctx) {
                  J.MethodInvocation m = super.visitMethodInvocation(call, ctx);
                  return m.getSimpleName().equals("old_api") ? m.withName(m.getName().withSimpleName("new_api")) : m;
              }
          })),
          ruby(
            """
              value = <<~TEXT
                #{old_api(<<~TEXT)}
                  #{old_api(1)}
                TEXT
              TEXT
              """,
            """
              value = <<~TEXT
                #{new_api(<<~TEXT)}
                  #{new_api(1)}
                TEXT
              TEXT
              """
          )
        );
    }

    @Test
    void editsMultilineInterpolation() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, ExecutionContext ctx) {
                  J.MethodInvocation m = super.visitMethodInvocation(call, ctx);
                  return m.getSimpleName().equals("old_api") ? m.withName(m.getName().withSimpleName("new_api")) : m;
              }
          })),
          ruby(
            """
              value = <<~TEXT
                あ #{ # comment
                  old_api(1); old_api(2)
                }
              TEXT
              """,
            """
              value = <<~TEXT
                あ #{ # comment
                  new_api(1); new_api(2)
                }
              TEXT
              """
          )
        );
    }

    @Test
    void editsAfterNestedMultilineBodies() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, ExecutionContext ctx) {
                  J.MethodInvocation m = super.visitMethodInvocation(call, ctx);
                  return m.getSimpleName().equals("old_api") ? m.withName(m.getName().withSimpleName("new_api")) : m;
              }
          })),
          ruby(
            """
              value = <<~TEXT
                #{old_api(<<~INNER)
                  first
                INNER
                }
              TEXT
              """,
            """
              value = <<~TEXT
                #{new_api(<<~INNER)
                  first
                INNER
                }
              TEXT
              """
          ),
          ruby(
            """
              value = <<~TEXT
                #{<<~INNER if flag}
                  first
                  second
                INNER
                after #{old_api(1)}
              TEXT
              """,
            """
              value = <<~TEXT
                #{<<~INNER if flag}
                  first
                  second
                INNER
                after #{new_api(1)}
              TEXT
              """
          )
        );
    }

    @Test
    void literalTextDoesNotBecomeAnExpression() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, ExecutionContext ctx) {
                  J.MethodInvocation m = super.visitMethodInvocation(call, ctx);
                  return m.getSimpleName().equals("old_api") ? m.withName(m.getName().withSimpleName("new_api")) : m;
              }
          })),
          ruby(
            """
              quoted = <<~'TEXT'
                #{old_api(1)}
              TEXT
              escaped = <<~TEXT
                \\#{old_api(1)}
              TEXT
              plain = <<~TEXT
                literal text
              TEXT
              """
          )
        );
    }

    @Test
    void shortInterpolationsKeepTheirSource() {
        rewriteRun(
          ruby(
            """
              value = <<~TEXT
                #@name / #$global / #$1
              TEXT
              """
          )
        );
    }

    @Test
    void nestedBlockInInterpolation() {
        rewriteRun(
          ruby(
            """
              outer = 1
              items.each { |arg| puts <<~TEXT }
                #{proc { arg + outer }}
              TEXT
              """
          )
        );
    }

    @Test
    void quotedTerminatorPunctuation() {
        rewriteRun(
          ruby(
            """
              value = <<'begin;'
              body
              begin;
              puts value
              """,
            spec -> spec.afterRecipe(cu -> {
                J.Assignment assignment = (J.Assignment) cu.getStatements().getFirst();
                assertThat(assignment.getAssignment()).isInstanceOfSatisfying(Rb.Heredoc.class,
                  h -> assertThat(h.getDelimiter()).isEqualTo("begin;"));
            })
          )
        );
    }

    @Test
    void quotedTerminatorSpaces() {
        rewriteRun(
          ruby(
            """
              value = <<-"END DOC"
              body
                END DOC
              puts value
              """
          )
        );
    }

    @Test
    void quotedTerminatorUnicode() {
        rewriteRun(
          ruby(
            """
              value = <<~"終わり！"
                body
              終わり！
              puts value
              """
          )
        );
    }

    @Test
    void quotedTerminatorEmpty() {
        rewriteRun(
          ruby(
            """
              value = <<''
              body

              puts value
              """
          )
        );
    }

    @Test
    void quotedTerminatorLeadingWhitespace() {
        rewriteRun(
          ruby(
            """
              value = <<-"  END"
              body
                  END
              puts value
              """
          )
        );
    }

    @Test
    void quotedTerminatorTrailingWhitespace() {
        rewriteRun(
          ruby(
            """
              value = <<~"END\s\s"
                body
                END\s\s
              puts value
              """
          )
        );
    }

    @Test
    void quotedTerminatorWithCrLf() {
        rewriteRun(
          ruby("value = <<-\"END DOC;\"\r\nbody\r\n  END DOC;\r\nputs value\r\n")
        );
    }
}
