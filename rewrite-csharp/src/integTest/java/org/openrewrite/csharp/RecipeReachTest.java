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
package org.openrewrite.csharp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.openrewrite.java.search.FindTypes;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.csharp.Assertions.csharp;

/**
 * Whether a recipe reaches a C# type the parse could not represent.
 * <p>
 * The conformance column reports that a nested generic is stored as {@code JavaType.Unknown}:
 * {@code List<List<int>>} has the right kind and arity to roslyn and nothing at all to the model.
 * A declaration stored as {@code Unknown} carries no name, so there should be nothing for a pattern
 * to match. There is: the search reaches both levels. The variable's type and the type expression's
 * own nodes are attributed separately, and only one of them is {@code Unknown}.
 */
class RecipeReachTest implements RewriteTest {

    @BeforeAll
    static void setUpFactory() {
        CSharpPrinterParityTest.setUpFactory();
    }

    @AfterEach
    void tearDown() {
        org.openrewrite.csharp.rpc.CSharpRewriteRpc.resetCurrent();
    }

    /**
     * A generic at one level, which the parse represents.
     */
    @Test
    void searchingForAGenericAtOneLevel() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("System.Collections.Generic.List", false)),
                csharp(
                        """
                          using System.Collections.Generic;

                          class Probe
                          {
                              List<int> single;
                          }
                          """,
                        """
                          using System.Collections.Generic;

                          class Probe
                          {
                              /*~~>*/List<int> single;
                          }
                          """
                )
        );
    }

    /**
     * The same generic nested, which the parse stores as {@code Unknown} on the variable — and the
     * search reaches it anyway, marking both levels.
     * <p>
     * That makes the finding narrower and more exact than the conformance column could state it.
     * The model holds two attributions for this one piece of source: the variable's declared type
     * is {@code Unknown}, and the nodes of the type expression naming {@code List} are attributed
     * correctly. A recipe walking the tree reads the second and works; a question asked of the
     * variable reads the first and gets nothing. Two attributions of the same text that disagree is
     * a different defect from a type that is simply absent, and only running the recipe
     * distinguished them.
     */
    @Test
    void searchingForANestedGeneric() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("System.Collections.Generic.List", false)),
                csharp(
                        """
                          using System.Collections.Generic;

                          class Probe
                          {
                              List<List<int>> nested;
                          }
                          """,
                        """
                          using System.Collections.Generic;

                          class Probe
                          {
                              /*~~>*/List</*~~>*/List<int>> nested;
                          }
                          """
                )
        );
    }
}
