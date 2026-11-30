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
package org.openrewrite.java;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.search.FindTypes;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

/**
 * What a recipe does with an answer, rather than what the answer is.
 * <p>
 * Every other measurement here compares an answer the relation gives. These run a recipe and ask
 * what the user gets, and they settle how far the {@link TypeMatcher} defect recorded by
 * {@link TypeMatcherUnpackagedTest} actually reaches — which is less far than the defect alone
 * suggests, and that is worth knowing in both directions.
 * <p>
 * The answer is that it does not reach either recipe tried. {@code TypeMatcher.matches(JavaType)}
 * is wrong about an unqualified name {@code java.lang} also uses, and that is a real behaviour of a
 * public API. But {@link ChangeType} compares qualified names itself, and {@link FindTypes}, which
 * does build a {@code TypeMatcher}, does not rely on it for a reference whose type it can compare
 * directly. Both reach the type and do the right thing.
 * <p>
 * So the defect is a defect of the matcher and not yet of any recipe. It is recorded here because a
 * finding whose consequence could not be produced should say so: the conformance columns ask a
 * public API directly, which is a fair question, but a wrong answer there is not evidence that a
 * user's migration breaks. Whether some other recipe depends on the path that is wrong is not
 * known, and these tests are where that would be shown.
 */
class SilentNoOpTest implements RewriteTest {

    /**
     * The search reaches it, even though a {@code TypeMatcher} built from the same pattern does
     * not. {@link FindTypes} constructs one but does not rely on it for a reference whose type it
     * can compare directly, so the pattern rewrite never decides the outcome.
     */
    @Test
    void findingAnUnpackagedTypeNamedLikeAJavaLangTypeStillReachesIt() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("Readable", false)),
                java(
                        """
                          interface Readable {
                              int read();
                          }
                          """
                ),
                java(
                        """
                          class Reader {
                              Readable source;
                          }
                          """,
                        """
                          class Reader {
                              /*~~>*/Readable source;
                          }
                          """
                )
        );
    }

    /**
     * The same search on a name {@code java.lang} does not use marks every reference, which is what
     * makes the emptiness above about the name rather than about the recipe or the parse.
     */
    @Test
    void findingAnUnpackagedTypeNamedAnythingElseMarksIt() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("Scanner2", false)),
                java(
                        """
                          interface Scanner2 {
                              int read();
                          }
                          """
                ),
                java(
                        """
                          class Reader2 {
                              Scanner2 source;
                          }
                          """,
                        """
                          class Reader2 {
                              /*~~>*/Scanner2 source;
                          }
                          """
                )
        );
    }

    /**
     * {@link ChangeType} reaches the same type and renames both its declaration and its reference,
     * so the defect belongs to the pattern matcher rather than to every recipe that moves a type.
     */
    @Test
    void renamingTheSameTypeWorks() {
        rewriteRun(
                spec -> spec.recipe(new ChangeType("Readable", "Scannable", false)),
                java(
                        """
                          interface Readable {
                              int read();
                          }
                          """,
                        """
                          interface Scannable {
                              int read();
                          }
                          """
                ),
                java(
                        """
                          class Reader {
                              Readable source;
                          }
                          """,
                        """
                          class Reader {
                              Scannable source;
                          }
                          """
                )
        );
    }
}
