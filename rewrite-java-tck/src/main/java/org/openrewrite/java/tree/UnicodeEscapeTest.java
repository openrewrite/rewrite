/*
 * Copyright 2027 the original author or authors.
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
package org.openrewrite.java.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MinimumJava17;
import org.openrewrite.java.marker.UnicodeEscapes;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

/**
 * Java translates unicode escapes before it looks for tokens (JLS 3.3).
 */
@SuppressWarnings({"UnnecessaryUnicodeEscape", "ResultOfMethodCallIgnored"})
class UnicodeEscapeTest implements RewriteTest {

    private static String escape(String token) {
        StringBuilder escaped = new StringBuilder();
        token.chars().forEach(c -> escaped.append(String.format("\\u%04x", c)));
        return escaped.toString();
    }

    private static List<String> literals(J.CompilationUnit cu) {
        List<String> literals = new ArrayList<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.Literal visitLiteral(J.Literal literal, Integer p) {
                literals.add(literal.getValueSource());
                return literal;
            }
        }.visit(cu, 0);
        return literals;
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "package", "a.b", "import", "java.util.List", "@", "Deprecated", "public", "abstract", "class", "Test", "<", "extends", ">", "implements",
      "{", "}", "private", "static", "final", "int", "count", "=", "1", ";", "(", ")", "...", "String", "[", "]", "for", "if", "==", "else", "return",
      "->", "::", "?", ":", "++", "+", "!", "&&", "while", "do", "try", "catch", "finally", "throw", "new", "instanceof", "null", "true"
    })
    void escapedToken(String token) {
        String source = """
          package a.b ;
          import java.util.List ;
          @ Deprecated
          public abstract class Test < T extends Object > implements Runnable {
              private static final int count = 1 ;
              int [ ] a ( int x , String ... y ) {
                  for ( int i = 0 ; i < x ; i ++ ) { if ( i == 1 ) x = i + 1 ; else return null ; }
                  Runnable r = ( ) -> { } ; Runnable q = this :: run ; boolean b = x == 1 ? true : ! ( y instanceof Object && true ) ;
                  while ( b ) do x ++ ; while ( b ) ;
                  try { x ++ ; } catch ( RuntimeException e ) { throw e ; } finally { x ++ ; }
                  return new int [ ] { 1 , x } ;
              }
              @ Deprecated public void run ( ) { }
          }
          """;
        int members = 3;
        for (int at = source.indexOf(token); at >= 0; at = source.indexOf(token, at + 1)) {
            if (Character.isLetter(token.charAt(0)) && (at > 0 && Character.isLetterOrDigit(source.charAt(at - 1)) ||
                                                        Character.isLetterOrDigit(source.charAt(at + token.length())))) {
                continue;
            }
            rewriteRun(
              java(
                source.substring(0, at).concat(escape(token)).concat(source.substring(at + token.length())),
                spec -> spec.afterRecipe(cu -> {
                    assertThat(cu.getPackageDeclaration().getPackageName()).isEqualTo("a.b");
                    assertThat(cu.getImports().get(0).getTypeName()).isEqualTo("java.util.List");
                    J.ClassDeclaration test = cu.getClasses().get(0);
                    assertThat(test.getSimpleName()).isEqualTo("Test");
                    assertThat(test.getLeadingAnnotations()).hasSize(1);
                    assertThat(test.getModifiers()).extracting(J.Modifier::getType)
                      .containsExactly(J.Modifier.Type.Public, J.Modifier.Type.Abstract);
                    assertThat(test.getBody().getStatements()).hasSize(members);
                    assertThat(literals(cu)).containsExactly("1", "0", "1", "1", "null", "1", "true", "true", "1");
                    assertThat(((J.MethodDeclaration) test.getBody().getStatements().get(1)).getBody().getStatements()).hasSize(7);
                })
              )
            );
        }
    }

    @Test
    void codeAfterAnEscapedBraceIsInTheClass() {
        rewriteRun(
          java(
            """
              public class C {
                  public C() { \\u007d
                  public String toString() { return "mine"; }
                  void other() { }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<Statement> members = cu.getClasses().get(0).getBody().getStatements();
                assertThat(members).extracting(m -> ((J.MethodDeclaration) m).getSimpleName())
                  .containsExactly("C", "toString", "other");
                assertThat(((J.MethodDeclaration) members.get(0)).getBody().getStatements()).isEmpty();
            })
          )
        );
    }

    @Test
    void escapedParenthesisHidesNoAssignment() {
        rewriteRun(
          java(
            """
              class X {
                  static int f(int x) { f\\u0028 x); x = x + 1; f(x\\u0029; return x; }
              }
              """,
            spec -> spec.afterRecipe(cu -> assertThat(((J.MethodDeclaration) cu.getClasses().get(0).getBody().getStatements().get(0))
              .getBody().getStatements()).hasSize(4))
          )
        );
    }

    @Test
    void whitespace() {
        rewriteRun(
          java(
            """
              class\\u0020A\\u000a{\\u0009int\\uu0020a;\\u000d\\u000aint b;\\u000c}\\u000a
              """,
            spec -> spec.afterRecipe(cu -> assertThat(cu.getClasses().get(0).getBody().getStatements()).hasSize(2))
          )
        );
    }

    @Test
    void namesBeyondAscii() {
        rewriteRun(
          java(
            """
              class A {
                  int \\u4e2d\\u6587 = 1, \\ud835\\udc00 = 2;
                  int b = \\u4e2d\\uuu6587 + this.\\ud835\\udc00;
              }
              """,
            spec -> spec.afterRecipe(cu -> assertThat(((J.VariableDeclarations) cu.getClasses().get(0).getBody().getStatements().get(0))
              .getVariables().get(0).getSimpleName()).isEqualTo("\u4e2d\u6587"))
          )
        );
    }

    @Test
    void literalsKeepTheEscapesInTheirText() {
        rewriteRun(
          java(
            """
              class A {
                  String a = \\u0022x\\u0041\\u0022, b = "\\u005c"", c = "\\\\u0041", d = "\\u005c\\u005c";
                  char e = \\u0027\\u0041', f = '\\u005c'';
                  int g = \\u0031\\u0032;
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.Literal visitLiteral(J.Literal literal, Integer p) {
                    if ("xA".equals(literal.getValue())) {
                        assertThat(literal.getValueSource()).isEqualTo("\"x\\u0041\"");
                        assertThat(literal.getMarkers().findFirst(UnicodeEscapes.class)).isPresent();
                    }
                    if (literal.getValue() instanceof Integer) {
                        assertThat(literal.getValueSource()).isEqualTo("12");
                    }
                    return literal;
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void nothingToMark() {
        rewriteRun(
          java(
            """
              /** \\u0041 */
              class A {
                  // \\u0041
                  String a = "\\u0041\\u0022";
              }
              """.replace("\\u0041\\u0022", "\\u0041"),
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J postVisit(J tree, Integer p) {
                    assertThat(tree.getMarkers().findFirst(UnicodeEscapes.class)).isEmpty();
                    return tree;
                }
            }.visit(cu, 0))
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "instanceof\\u0020final String", "instanceof \\u0066inal String", "instanceof /* x *\\u002f final String",
      "instanceof // x \\u000a final String", "instanceof final\\u0020String", "\\u0069nstanceof final String"
    })
    @MinimumJava17
    void instanceofFinal(String pattern) {
        rewriteRun(
          java(
            """
              class A {
                  void m(Object o) {
                      if (o %s l) { }
                  }
              }
              """.formatted(pattern)
          )
        );
    }
}
