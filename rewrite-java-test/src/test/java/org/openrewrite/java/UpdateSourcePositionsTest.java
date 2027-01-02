/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.java;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.*;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.Range;

import java.util.List;
import java.util.function.UnaryOperator;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;

class UpdateSourcePositionsTest {

    private static String printWithLines(@Nullable SourceFile sourceFile) {
        if (sourceFile == null) {
            return "";
        }
        return sourceFile.printAll(new PrintOutputCapture<>(0, new PrintOutputCapture.MarkerPrinter() {
            @Override
            public String beforePrefix(Marker marker, Cursor cursor, UnaryOperator<String> commentWrapper) {
                if (marker instanceof Range && cursor.getParentOrThrow().getValue() instanceof J.Identifier) {
                    //noinspection PatternVariableCanBeUsed
                    Range r = (Range) marker;
                    return "[(" + r.getStart().getLine() + ", " + r.getStart().getColumn() + "), (" +
                           r.getEnd().getLine() + ", " + r.getEnd().getColumn() + ")]";
                }
                return "";
            }
        }));
    }

    @SuppressWarnings("CodeBlock2Expr")
    @Test
    void lambdaParameter() {
        List<SourceFile> cus = JavaParser.fromJavaVersion().build().parse(
          """
            package org.test;

            import java.util.function.Consumer;

            public class Application {

                public Consumer<String> demo() {
                    return (args) -> {
                        log.info("");
                    };
                }
            }
            """
        ).collect(toList());
        Result result = new UpdateSourcePositions().run(new InMemoryLargeSourceSet(cus), new InMemoryExecutionContext(), 1).getChangeset().getAllResults().getFirst();
        assertThat(printWithLines(result.getAfter())).isEqualTo(
          """
            package [(1, 8), (1, 11)]org.[(1, 12), (1, 16)]test;

            import [(3, 8), (3, 12)]java.[(3, 13), (3, 17)]util.[(3, 18), (3, 26)]function.[(3, 27), (3, 35)]Consumer;

            public class[(5, 14), (5, 25)] Application {

                public [(7, 12), (7, 20)]Consumer<[(7, 21), (7, 27)]String>[(7, 29), (7, 33)] demo() {
                    return ([(8, 17), (8, 21)]args) -> {
                        [(9, 13), (9, 16)]log.[(9, 17), (9, 21)]info("");
                    };
                }
            }
            """
        );
    }

    @Test
    void enumConstantInitializer() {
        String source = """
          enum E {
              A(1);

              E(int n) {
              }
          }
          """;
        List<SourceFile> cus = JavaParser.fromJavaVersion().build().parse(source).collect(toList());
        Result result = new UpdateSourcePositions().run(new InMemoryLargeSourceSet(cus), new InMemoryExecutionContext(), 1).getChangeset().getAllResults().getFirst();
        J.EnumValueSet enums = (J.EnumValueSet) ((J.CompilationUnit) result.getAfter()).getClasses().getFirst().getBody().getStatements().getFirst();
        J.NewClass initializer = enums.getEnums().getFirst().getInitializer();
        assertThat(initializer.getMarkers().findFirst(Range.class)).hasValueSatisfying(range -> {
            assertThat(range.getStart().getOffset()).isEqualTo(source.indexOf("(1)"));
            assertThat(range.length()).isEqualTo("(1)".length());
        });
    }

    @Test
    void updateSourcePositions() {
        List<SourceFile> cus = JavaParser.fromJavaVersion().build().parse(
          """
            class Test {
                int n;

                void test() {
                }
            }
            """
        ).collect(toList());
        Result result = new UpdateSourcePositions().run(new InMemoryLargeSourceSet(cus), new InMemoryExecutionContext(), 1).getChangeset().getAllResults().getFirst();
        assertThat(printWithLines(result.getAfter())).isEqualTo(
          """
            class[(1, 6), (1, 10)] Test {
                int [(2, 9), (2, 10)]n;

                void[(4, 10), (4, 14)] test() {
                }
            }
            """
        );
    }

    @Test
    void unicodeEscapes() {
        String source = """
          class A \\u007b
              int \\u0061 = 1\\u003b int b = 2;
          }
          """;
        List<SourceFile> cus = JavaParser.fromJavaVersion().build().parse(source).collect(toList());
        Result result = new UpdateSourcePositions().run(new InMemoryLargeSourceSet(cus), new InMemoryExecutionContext(), 1).getChangeset().getAllResults().getFirst();
        List<Statement> fields = ((J.CompilationUnit) result.getAfter()).getClasses().getFirst().getBody().getStatements();
        assertThat(fields.get(0).getMarkers().findFirst(Range.class)).hasValueSatisfying(range -> {
            assertThat(range.getStart().getOffset()).isEqualTo(source.indexOf("int \\u0061"));
            assertThat(range.length()).isEqualTo("int \\u0061 = 1".length());
        });
        assertThat(fields.get(1).getMarkers().findFirst(Range.class)).hasValueSatisfying(range -> {
            assertThat(range.getStart().getOffset()).isEqualTo(source.indexOf("int b"));
            assertThat(range.getStart().getLine()).isEqualTo(2);
            assertThat(range.length()).isEqualTo("int b = 2".length());
        });
    }

    @Test
    void unicodeEscapesInATreeThatHoldsThemAsWritten() {
        String source = """
          class A { long a = 1\\u004c; int b = 2; }
          """;
        // rewrite 8.151 and before gave the literal this source
        SourceFile cu = (SourceFile) new JavaIsoVisitor<Integer>() {
            @Override
            public J.Literal visitLiteral(J.Literal literal, Integer p) {
                return "3L".equals(literal.getValueSource()) ? literal.withValueSource("1\\u004c") : literal;
            }
        }.visitNonNull(JavaParser.fromJavaVersion().build().parse(source.replace("1\\u004c", "3L")).findFirst().orElseThrow(), 0);
        assertThat(cu.printAll()).isEqualTo(source);
        Result result = new UpdateSourcePositions().run(new InMemoryLargeSourceSet(List.of(cu)), new InMemoryExecutionContext(), 1).getChangeset().getAllResults().getFirst();
        List<Statement> fields = ((J.CompilationUnit) result.getAfter()).getClasses().getFirst().getBody().getStatements();
        assertThat(fields.get(0).getMarkers().findFirst(Range.class)).hasValueSatisfying(range ->
          assertThat(range.length()).isEqualTo("long a = 1\\u004c".length()));
        assertThat(fields.get(1).getMarkers().findFirst(Range.class)).hasValueSatisfying(range -> {
            assertThat(range.getStart().getOffset()).isEqualTo(source.indexOf("int b"));
            assertThat(range.length()).isEqualTo("int b = 2".length());
        });
    }
}
