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
import org.openrewrite.kotlin.KotlinParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

/**
 * Syntax introduced or stabilized in Kotlin 2.5.0. Most of it is experimental in the compiler,
 * so these tests check that the parser still produces a complete, idempotent LST.
 */
class Kotlin25SyntaxTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.parser(KotlinParser.builder().languageLevel(KotlinParser.KotlinLanguageLevel.KOTLIN_2_5));
    }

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
    void companionBlockAmongOtherMembers() {
        rewriteRun(
          kotlin(
            """
              class Config(val name: String) {
                  val id = 1

                  companion  {
                      val Default: Config get() = Config("default")
                      fun of(name: String) = Config(name)
                  }

                  init {
                      println(name)
                  }

                  fun describe() = name
              }
              """
          )
        );
    }
}
