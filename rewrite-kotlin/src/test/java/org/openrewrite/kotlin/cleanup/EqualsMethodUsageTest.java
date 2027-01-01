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
package org.openrewrite.kotlin.cleanup;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.Issue;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.kotlin.KotlinIsoVisitor;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.kotlin.Assertions.kotlin;

class EqualsMethodUsageTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new EqualsMethodUsage());
    }

    @DocumentExample
    @Test
    void replace() {
        rewriteRun(
          kotlin(
            """
              fun isSame(obj1 : String, obj2: String) : Boolean {
                  val isSame = obj1.equals(obj2)
              }
              """,
            """
              fun isSame(obj1 : String, obj2: String) : Boolean {
                  val isSame = obj1 == obj2
              }
              """
          )
        );
    }

    @Test
    void replaceWithComment() {
        rewriteRun(
          kotlin(
            """
              fun isSame(obj1 : String, obj2: String) : Boolean {
                  val isSame = obj1.equals( /*comment*/ obj2)
              }
              """,
            """
              fun isSame(obj1 : String, obj2: String) : Boolean {
                  val isSame = obj1 == /*comment*/ obj2
              }
              """
          )
        );
    }

    @Test
    void replaceWithNotEqual() {
        rewriteRun(
          kotlin(
            """
              fun method(obj1 : String, obj2: String) {
                  val isNotSame = !obj1.equals(obj2)
              }
              """,
            """
              fun method(obj1 : String, obj2: String) {
                  val isNotSame = obj1 != obj2
              }
              """
          )
        );
    }

    @Test
    void replaceWithNotEqualWithComments() {
        rewriteRun(
          kotlin(
            """
              fun method(obj1 : String, obj2: String) {
                  val isNotSame = !obj1.equals( /*comment*/ obj2)
              }
              """,
            """
              fun method(obj1 : String, obj2: String) {
                  val isNotSame = obj1 != /*comment*/ obj2
              }
              """
          )
        );
    }

    @Test
    void replaceWithNotEqualInParentheses() {
        rewriteRun(
          kotlin(
            """
              fun method(obj1 : String, obj2: String) {
                  val isNotSame = !(obj1.equals(obj2))
              }
              """,
            """
              fun method(obj1 : String, obj2: String) {
                  val isNotSame = obj1 != obj2
              }
              """
          )
        );
    }

    @Test
    void equalsInBlock() {
        rewriteRun(
          kotlin(
            """
              val v = print(listOf("1").filter { e -> e.equals("1") })
              """,
            """
              val v = print(listOf("1").filter { e -> e == "1" })
              """
          )
        );
    }

    @Test
    void negatedEqualsInLambdaBlockRemainsAStatement() {
        rewriteRun(
          kotlin(
            """
              class Session(val accountId: String?, val merchantId: String?) {
                  val onBehalfOf: String?
                      get() = accountId.takeIf { !it.equals(merchantId) }
              }
              """,
            """
              class Session(val accountId: String?, val merchantId: String?) {
                  val onBehalfOf: String?
                      get() = accountId.takeIf { it != merchantId }
              }
              """,
            spec -> spec.afterRecipe(cu -> new KotlinIsoVisitor<Integer>() {
                @Override
                public J.Block visitBlock(J.Block block, Integer p) {
                    assertThat(block.getStatements()).allMatch(Statement.class::isInstance);
                    return super.visitBlock(block, p);
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void parenthesizedNegatedEqualsAsStatementPreservesComments() {
        rewriteRun(
          kotlin(
            """
              fun compare(a: String, b: String) {
                  // Retain the comparison.
                  !(a.equals(b))
              }
              """,
            """
              fun compare(a: String, b: String) {
                  // Retain the comparison.
                  a != b
              }
              """
          )
        );
    }

    /**
     * Safe-call method invocations (obj?.equals(other)) should NOT be transformed to obj == other
     * because they have different null semantics:
     * - obj?.equals(other) returns Boolean? (null if obj is null)
     * - obj == other returns Boolean (false if obj is null)
     */
    @Issue("https://github.com/moderneinc/customer-requests/issues/1709")
    @Test
    void safeCallWithEqualsIsNotTransformed() {
        rewriteRun(
          kotlin(
            """
              fun method(obj: String?) {
                  val result = obj?.equals("test")
              }
              """
          )
        );
    }

    @Issue("https://github.com/moderneinc/customer-requests/issues/1709")
    @Test
    void safeCallWithEqualsAsStatementIsNotTransformed() {
        rewriteRun(
          kotlin(
            """
              fun method(obj: String?) {
                  obj?.equals("test")
              }
              """
          )
        );
    }

    @Issue("https://github.com/moderneinc/customer-requests/issues/1709")
    @Test
    void systemGetenvSafeCallIsNotTransformed() {
        rewriteRun(
          kotlin(
            """
              fun isCI(): Boolean? {
                  return System.getenv("CI")?.equals("true")
              }
              """
          )
        );
    }

    @Test
    void parenthesizeWhereTheComparisonBindsLooser() {
        rewriteRun(
          kotlin(
            """
              fun a(o: Any, p: Any) = "a" + o.equals(p)
              fun b(o: Any, p: Any) = "a" + !o.equals(p)
              fun c(o: Any, p: Any) = o.equals(p).not()
              fun d(o: Any, p: Any, q: Boolean) = q == o.equals(p)
              fun e(o: Any, p: Any) = o.equals(p) to 1
              fun f(o: Any, p: Any, q: Boolean) = o.equals(p) && q
              """,
            """
              fun a(o: Any, p: Any) = "a" + (o == p)
              fun b(o: Any, p: Any) = "a" + (o != p)
              fun c(o: Any, p: Any) = (o == p).not()
              fun d(o: Any, p: Any, q: Boolean) = q == (o == p)
              fun e(o: Any, p: Any) = (o == p) to 1
              fun f(o: Any, p: Any, q: Boolean) = o == p && q
              """
          )
        );
    }

    @Test
    void parenthesizeArgument() {
        rewriteRun(
          kotlin(
            """
              fun a(o: Boolean, p: Boolean, q: Boolean) = o.equals(p && q)
              fun b(o: Boolean, p: Any, q: Any) = o.equals(p == q)
              fun c(o: Any, p: Boolean) = o.equals(if (p) o else 1) && p
              fun d(o: Any, p: Any?) = o.equals(p ?: throw Exception()) || o.equals(1)
              """,
            """
              fun a(o: Boolean, p: Boolean, q: Boolean) = o == (p && q)
              fun b(o: Boolean, p: Any, q: Any) = o == (p == q)
              fun c(o: Any, p: Boolean) = o == (if (p) o else 1) && p
              fun d(o: Any, p: Any?) = o == (p ?: throw Exception()) || o == 1
              """
          )
        );
    }

    @Test
    void nestedCalls() {
        rewriteRun(
          kotlin(
            """
              fun a(o: Any, p: Any, q: Any) = !o.equals(p.equals(q))
              fun b(o: Any, p: Any, q: Any) = o.equals(p).equals(q)
              """,
            """
              fun a(o: Any, p: Any, q: Any) = o != (p == q)
              fun b(o: Any, p: Any, q: Any) = (o == p) == q
              """
          )
        );
    }

    @Test
    void keepWhereTheOperatorDiffersOrIsRejected() {
        rewriteRun(
          kotlin(
            """
              class A {
                  fun equals(o: String): Boolean = true
              }
              class B {
                  override fun equals(other: Any?) = super.equals(other)
                  override fun hashCode() = 1
              }
              fun overload(o: A) = o.equals("x")
              fun doubles(o: Double, p: Double) = o.equals(p)
              fun floats(o: Float, p: Float?) = !o.equals(p)
              fun numbers(o: Int, p: Long) = o.equals(p)
              fun unrelated(o: String, p: Int) = o.equals(p)
              fun named(o: Any, p: Any) = o.equals(other = p)
              """
          )
        );
    }

    @Test
    void keepWhereAnOperandIsNarrowedToAFloatingPointNumber() {
        rewriteRun(
          kotlin(
            """
              fun a(o: Any, p: Any) = o is Double && p is Double && o.equals(p)
              fun b(o: Any, p: Any) = when (o) {
                  is Float -> o.equals(p as Float)
                  else -> false
              }
              fun c(o: Any, p: String) = o.equals(p)
              """,
            """
              fun a(o: Any, p: Any) = o is Double && p is Double && o.equals(p)
              fun b(o: Any, p: Any) = when (o) {
                  is Float -> o.equals(p as Float)
                  else -> false
              }
              fun c(o: Any, p: String) = o == p
              """
          )
        );
    }
}
