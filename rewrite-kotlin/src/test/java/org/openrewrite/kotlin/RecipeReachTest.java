/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.kotlin;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.search.FindTypes;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

/**
 * Whether a recipe reaches a Kotlin type by the name Kotlin gives it.
 * <p>
 * The conformance column asks {@code TypeMatcher} directly and finds that a pattern on
 * {@code kotlin.Byte} reaches nothing, because the parse stored a {@code JavaType.Primitive} whose
 * name is {@code byte}. That is an answer from a public API. This asks the question a user asks
 * instead: run a search for the type and see whether the code is found.
 * <p>
 * The answer here is the opposite of the Java column's. A search for a Kotlin value type finds
 * nothing, and finds nothing by either name: not by {@code kotlin.Byte}, which is what the language
 * calls it, and not by {@code byte}, which is what the parse stored. The cause is the node rather
 * than the name — {@link org.openrewrite.java.tree.JavaType.Primitive} is an enum constant with no
 * qualified name for a search to compare, so no spelling reaches it. A reference type in the same
 * source is found, which is what makes the emptiness about the kind of type and not about the
 * recipe or the parse.
 * <p>
 * This is the recipe-level consequence the matcher's own defect did not have. A recipe searching
 * Kotlin for {@code Byte}, {@code Int} or {@code Long} reports no results, and a reader cannot tell
 * that from a codebase which genuinely uses none.
 */
class RecipeReachTest implements RewriteTest {

    /**
     * A search for the name Kotlin gives the type, which is what a reader of the source would
     * write into a recipe.
     */
    @Test
    void searchingForTheKotlinNameOfAValueType() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("kotlin.Byte", false)),
                kotlin(
                        """
                          val aByte: Byte = 1
                          val anInt: Int = 1
                          """
                )
        );
    }

    /**
     * The same search by the name the parse stored, which a reader of the model would write and a
     * reader of the source would not.
     */
    @Test
    void searchingForTheStoredNameOfAValueType() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("byte", false)),
                kotlin(
                        """
                          val aByte: Byte = 1
                          val anInt: Int = 1
                          """
                )
        );
    }

    /**
     * A reference type, to show that a search reaches a Kotlin type at all and that an empty result
     * above is about which name was asked for.
     */
    @Test
    void searchingForAReferenceType() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("kotlin.String", false)),
                kotlin(
                        """
                          val aString: String = ""
                          val anInt: Int = 1
                          """,
                        """
                          val aString: /*~~>*/String = ""
                          val anInt: Int = 1
                          """
                )
        );
    }
}
