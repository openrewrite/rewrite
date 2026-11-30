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
 * The conformance column reported a nested generic stored as {@code JavaType.Unknown}, and this
 * search reaching it is what showed that report to be wrong. Reading the LST settled it: the
 * variable is attributed {@code Parameterized List<List<int>>}. The {@code Unknown} came from the
 * corpus source, which carried {@code using System;} and not the collections import, so
 * {@code List} was genuinely unresolvable.
 * <p>
 * The corpus is fixed and its generator now asserts that every source compiles, which is what was
 * missing. This test stays as the thing that caught it: a recipe reaching a type the column calls
 * absent is a contradiction worth chasing, and chasing it found my own source and not a defect.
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
     * The same generic nested, which is attributed correctly and reached at both levels. The
     * column's {@code Unknown} was a missing import in its own source.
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
