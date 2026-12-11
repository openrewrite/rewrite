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
package org.openrewrite.kotlin.tree;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.kotlin.KotlinIsoVisitor;
import org.openrewrite.kotlin.KotlinParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.kotlin.Assertions.kotlin;

/**
 * Syntax introduced in Kotlin 2.5.0, both stable and the opt-in features the parser enables by default.
 */
class Kotlin25SyntaxTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.parser(KotlinParser.builder().languageLevel(KotlinParser.KotlinLanguageLevel.KOTLIN_2_5));
    }

    @Disabled("Companion blocks are opt-in (-Xcompanion-blocks) and not yet supported; the block is dropped when printing")
    @Test
    void companionBlock() {
        rewriteRun(
          kotlin(
            """
              data class Vector(val x: Double, val y: Double) {
                  companion {
                      val Zero: Vector get() = Vector(0.0, 0.0)
                  }
              }
              """
          )
        );
    }

    @Test
    void companionExtension() {
        rewriteRun(
          kotlin(
            """
              data class Vector(val x: Double, val y: Double)

              companion val Vector.UnitX get() = Vector(1.0, 0.0)
              """
          )
        );
    }

    @Test
    void fullValueClass() {
        rewriteRun(
          kotlin(
            """
              value class Complex(val real: Double, val imaginary: Double)
              """
          )
        );
    }

    @Test
    void valueObject() {
        rewriteRun(
          kotlin(
            """
              interface UserResponse
              value object UserUnknown : UserResponse
              """
          )
        );
    }

    @Test
    void nameBasedDestructuring() {
        rewriteRun(
          kotlin(
            """
              data class Point(val x: Int, val y: Int)

              fun test(p: Point) {
                  (val x, val y) = p
              }
              """
          )
        );
    }

    @Test
    void positionalDestructuringStillWorks() {
        rewriteRun(
          kotlin(
            """
              data class Point(val x: Int, val y: Int)

              fun test(p: Point) {
                  val (a, b) = p
              }
              """
          )
        );
    }

    @Test
    void nameBasedDestructuringMixedWithTypes() {
        rewriteRun(
          kotlin(
            """
              data class Point(val x: Int, val y: Int)

              fun test(p: Point) {
                  ( var x : Int , val  y ) = p
              }
              """
          )
        );
    }

    @Test
    void annotatedNameBasedDestructuring() {
        rewriteRun(
          kotlin(
            """
              data class Point(val x: Int, val y: Int)

              fun test(p: Point) {
                  @Suppress("UNUSED_VARIABLE")  (val x, val y) = p
              }
              """
          )
        );
    }

    @Test
    void unnamedLocalVariable() {
        rewriteRun(
          kotlin(
            """
              fun compute(): Int = 1

              fun test() {
                  val _ = compute()
                  val  _ : Int = compute()
              }
              """
          )
        );
    }

    @Test
    void companionExtensionIsTyped() {
        rewriteRun(
          kotlin(
            """
              data class Vector(val x: Double, val y: Double)

              companion val Vector.UnitX get() = Vector(1.0, 0.0)

              fun use() = Vector.UnitX
              """,
            spec -> spec.afterRecipe(cu -> {
                List<J.Identifier> unitX = new ArrayList<>();
                new KotlinIsoVisitor<List<J.Identifier>>() {
                    @Override
                    public J.Identifier visitIdentifier(J.Identifier identifier, List<J.Identifier> found) {
                        if ("UnitX".equals(identifier.getSimpleName())) {
                            found.add(identifier);
                        }
                        return identifier;
                    }
                }.visit(cu, unitX);
                assertThat(unitX)
                  .hasSize(2)
                  .allSatisfy(id -> assertThat(TypeUtils.isOfClassType(id.getType(), "Vector")).isTrue());
            })
          )
        );
    }

    @Test
    void squareBracketDestructuring() {
        rewriteRun(
          kotlin(
            """
              data class Point(val x: Int, val y: Int)

              fun test(p: Point, ps: List<Point>) {
                  val [a, b] = p
                  var [ c , d : Int ] = p
                  for ([x, y] in ps) println(x + y)
                  ps.forEach { [x, y] -> println(x - y) }
                  println(a + b + c + d)
              }
              """
          )
        );
    }
}
