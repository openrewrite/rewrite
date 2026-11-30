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
package org.openrewrite.scala;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.search.FindTypes;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.scala.Assertions.scala;

/**
 * Whether a recipe reaches a Scala type by the name Scala gives it.
 * <p>
 * The conformance column reports that {@code scala.Any} reaches nothing, because the parse stored
 * {@code java.lang.Object} — the language's top type recorded under Java's name for its own. A
 * value type is stored as a {@code JavaType.Primitive} for the same kind of reason.
 * <p>
 * Whether either matters to a user is a separate question from whether the answer is wrong, and the
 * Java and Kotlin columns have already shown it can go either way. These ask it, and the answer
 * here is worse than in either: {@code scala.Any} reaches nothing, and {@code java.lang.Object}
 * reaches Scala's {@code Any}. The same defect that loses one recipe's edit hands another an edit
 * it should not make.
 */
class RecipeReachTest implements RewriteTest {

    /**
     * The name Scala gives its top type, which is what a reader of the source would write.
     */
    @Test
    void searchingForScalasTopTypeByItsOwnName() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("scala.Any", false)),
                scala(
                        """
                          object Probe:
                            val anAny: Any = 1
                            val aString: String = ""
                          """
                )
        );
    }

    /**
     * The name the parse stored instead, which reaches it — and which is the sharper half of this
     * finding. Scala's top type is not merely unreachable by its own name; it answers to Java's.
     * A migration written for {@code java.lang.Object} and run over a Scala file would mark and
     * rewrite declarations the author of that recipe never meant to touch, which no other finding
     * in this document does. Every other one costs an edit that does not happen; this one can cost
     * an edit that should not.
     */
    @Test
    void searchingForScalasTopTypeByTheStoredName() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("java.lang.Object", false)),
                scala(
                        """
                          object Probe:
                            val anAny: Any = 1
                            val aString: String = ""
                          """,
                        """
                          object Probe:
                            val anAny: /*~~>*/Any = 1
                            val aString: String = ""
                          """
                )
        );
    }

    /**
     * A value class, where the stored node carries no qualified name at all — the case that defeats
     * every recipe in the Kotlin column.
     */
    @Test
    void searchingForAValueClass() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("scala.Int", false)),
                scala(
                        """
                          object Probe:
                            val anInt: Int = 1
                            val aString: String = ""
                          """
                )
        );
    }

    /**
     * A reference type, to show a search reaches a Scala type at all.
     */
    @Test
    void searchingForAReferenceType() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("java.lang.String", false)),
                scala(
                        """
                          object Probe:
                            val aString: String = ""
                            val anInt: Int = 1
                          """,
                        """
                          object Probe:
                            val aString: /*~~>*/String = ""
                            val anInt: Int = 1
                          """
                )
        );
    }
}
