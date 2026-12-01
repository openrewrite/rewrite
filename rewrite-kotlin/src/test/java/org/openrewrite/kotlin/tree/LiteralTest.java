/*
 * Copyright 2023 the original author or authors.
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

import org.junit.jupiter.api.Test;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.kotlin.KotlinIsoVisitor;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.kotlin.Assertions.kotlin;

class LiteralTest implements RewriteTest {

    @Test
    void intentionallyBadUnicodeCharacter() {
        rewriteRun(
          kotlin(
            """
              val s1 = "\\\\u{U1}"
              val s2 = "\\\\u1234"
              val s3 = "\\\\u{00AUF}"
              """
          )
        );
    }

    @Test
    void literalField() {
        rewriteRun(
          kotlin("val n : Int = 0 ")
        );
    }

    @Test
    void literalCharacter() {
        rewriteRun(
          kotlin("val c : Char = '\\n'", spec -> spec.afterRecipe(cu -> {
              var vd = (J.VariableDeclarations) cu.getStatements().getFirst();
              J.VariableDeclarations.NamedVariable c = vd.getVariables().getFirst();
              var lit = (J.Literal) c.getInitializer();
              assertThat(lit).isNotNull();
              assertThat(lit.getValueSource()).isEqualTo("'\\n'");
              assertThat(lit.getValue()).isEqualTo('\n');
          }))
        );
    }

    @Test
    void literalUnicodeCharacter() {
        rewriteRun(
          kotlin("val c : Char = '\\u2605'", spec -> spec.afterRecipe(cu -> {
              var vd = (J.VariableDeclarations) cu.getStatements().getFirst();
              J.VariableDeclarations.NamedVariable c = vd.getVariables().getFirst();
              var lit = (J.Literal) c.getInitializer();
              assertThat(lit).isNotNull();
              assertThat(lit.getValueSource()).isEqualTo("'\\u2605'");
              assertThat(lit.getValue()).isEqualTo('★');
          }))
        );
    }

    @Test
    void literalNumerics() {
        rewriteRun(
          kotlin(
            """
              val d : Double = 1.0
              val f : Float = 1.0F
              val l1 : Long = 1
              val l2 : Long = 1L
              """
          )
        );
    }

    @Test
    void nullLiteral() {
        rewriteRun(
          kotlin(
            """
              val n1 = null
              val n2: Any = null!!
              """
          )
        );
    }

    @Test
    void literalBinary() {
        rewriteRun(
          kotlin(
            """
              val l : Long = 0b10L
              val b : Byte = 0b10
              val s : Short = 0b10
              val i : Int = 0b10
              """
          )
        );
    }

    @Test
    void literalHex() {
        rewriteRun(
          kotlin(
            """
              val l : Long = 0xA0L
              val s : Short = 0xA0
              val i : Int = 0xA0
              """
          )
        );
    }

    @Test
    void unmatchedSurrogatePair() {
        rewriteRun(
          kotlin(
            """
              val c1 : Char = '\uD800'
              val c2 : Char = '\uDfFf'
              """
          )
        );
    }

    @Test
    void unmatchedSurrogatePairInString() {
        rewriteRun(
          kotlin(
            """
              val s1 : String = "\uD800"
              val s2 : String = "\uDfFf"
              """
          )
        );
    }

    @Test
    void escapeSequencesInString() {
        rewriteRun(
          kotlin("val s = \"a\\nb\\tc\\u2605d\\\\e\\$f\"", spec -> spec.afterRecipe(cu -> {
              J.Literal lit = initializerOf(cu);
              assertThat(lit.getValue()).isEqualTo("a\nb\tc★d\\e$f");
              assertThat(lit.getValueSource()).isEqualTo("\"a\\nb\\tc\\u2605d\\\\e\\$f\"");
          }))
        );
    }

    @Test
    void rawStringHasNoEscapeSequences() {
        rewriteRun(
          kotlin("val s = \"\"\"a\\nb\"\"\"", spec -> spec.afterRecipe(cu ->
            assertThat(initializerOf(cu).getValue()).isEqualTo("a\\nb")))
        );
    }

    @Test
    void surrogateEscapes() {
        rewriteRun(
          kotlin("val paired = \"\\uD83D\\uDE00\"", spec -> spec.afterRecipe(cu ->
            assertThat(initializerOf(cu).getValue()).isEqualTo("\uD83D\uDE00"))),

          kotlin("val unpaired = \"x\\uD800y\"", spec -> spec.afterRecipe(cu ->
            assertThat(initializerOf(cu).getValue()).isEqualTo("x\\uD800y"))),

          kotlin("val id = 1\nval fragment = \"\\uD800${id}\"", spec -> spec.afterRecipe(cu -> {
              J.VariableDeclarations vd = (J.VariableDeclarations) cu.getStatements().get(1);
              K.StringTemplate template = (K.StringTemplate) vd.getVariables().getFirst().getInitializer();
              assertThat(((J.Literal) template.getStrings().getFirst()).getValue()).isEqualTo("\\uD800");
          }))
        );
    }

    @Test
    void integerLiteralArithmeticInUnresolvedCall() {
        AtomicInteger asserted = new AtomicInteger();
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().variableDeclarations(false).identifiers(false)),
          kotlin(
            //language=none
            """
              val a = (-13).scaled
              val b = (10 * 8).scaled
              """,
            spec -> spec.afterRecipe(cu -> {
                new KotlinIsoVisitor<Integer>() {
                    @Override
                    public J.Unary visitUnary(J.Unary unary, Integer p) {
                        assertThat(unary.getType()).isEqualTo(JavaType.Primitive.Int);
                        asserted.incrementAndGet();
                        return super.visitUnary(unary, p);
                    }

                    @Override
                    public J.Binary visitBinary(J.Binary binary, Integer p) {
                        assertThat(binary.getType()).isEqualTo(JavaType.Primitive.Int);
                        asserted.incrementAndGet();
                        return super.visitBinary(binary, p);
                    }
                }.visit(cu, 0);
                assertThat(asserted).hasValue(2);
            })
          )
        );
    }

    @Test
    void byteAndShortLiteralsHoldTheirOwnBoxClass() {
        rewriteRun(
          kotlin("val b: Byte = 1", spec -> spec.afterRecipe(cu ->
            assertThat(initializerOf(cu).getValue()).isEqualTo((byte) 1))),
          kotlin("val s: Short = 0xA0", spec -> spec.afterRecipe(cu ->
            assertThat(initializerOf(cu).getValue()).isEqualTo((short) 0xA0)))
        );
    }

    @Test
    void unsignedLiteralTakesTheNextWiderSignedType() {
        rewriteRun(
          kotlin("val b: UByte = 0xBFu", spec -> spec.afterRecipe(cu ->
            assertValueAndType(initializerOf(cu), (short) 191, JavaType.Primitive.Short))),
          kotlin("val s: UShort = 0xFFFFu", spec -> spec.afterRecipe(cu ->
            assertValueAndType(initializerOf(cu), 65535, JavaType.Primitive.Int))),
          kotlin("val i: UInt = 3_000_000_000u", spec -> spec.afterRecipe(cu ->
            assertValueAndType(initializerOf(cu), 3_000_000_000L, JavaType.Primitive.Long))),
          kotlin("val l: ULong = 0xFFFF_FFFF_FFFF_FFFFuL", spec -> spec.afterRecipe(cu ->
            assertValueAndType(initializerOf(cu), -1L, JavaType.Primitive.Long)))
        );
    }

    private static void assertValueAndType(J.Literal literal, Object value, JavaType.Primitive type) {
        assertThat(literal.getValue()).isEqualTo(value);
        assertThat(literal.getType()).isEqualTo(type);
    }

    private static J.Literal initializerOf(K.CompilationUnit cu) {
        J.VariableDeclarations vd = (J.VariableDeclarations) cu.getStatements().getFirst();
        return (J.Literal) vd.getVariables().getFirst().getInitializer();
    }
}
