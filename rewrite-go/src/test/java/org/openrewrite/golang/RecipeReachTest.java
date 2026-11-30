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
package org.openrewrite.golang;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.openrewrite.golang.rpc.GoRewriteRpc;
import org.openrewrite.java.search.FindTypes;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.golang.Assertions.go;

/**
 * Whether a recipe can tell a Go pointer from the thing it points at.
 * <p>
 * The conformance column reports that a pointer holds no component: {@code *Store} has one to
 * {@code go/types} and none to the model, which stores the pointee's class directly because there
 * is no pointer node. Losing a component is a quiet kind of defect, and the question a recipe asks
 * is whether the two declarations are now the same thing.
 * <p>
 * They are. A search for the value's name marks both declarations, and marks the pointer twice —
 * once for the whole {@code *Store} and once for the {@code Store} inside it. So this is the second
 * finding of its kind, after Scala's top type answering to Java's name: a defect that costs an edit
 * which should not happen rather than one which should.
 * <p>
 * It matters more in Go than the loss of a component sounds. A {@code *Store} and a {@code Store}
 * have different method sets — only the pointer carries pointer-receiver methods — and only the
 * pointer admits nil. A migration written for one reaches the other, and a recipe counting
 * occurrences counts the pointer twice.
 */
@EnabledIf("org.openrewrite.golang.MultiPackageAttributionTest#goIsAvailable")
class RecipeReachTest implements RewriteTest {

    @BeforeAll
    static void startEngine() throws Exception {
        BundledEngine.use();
    }

    @AfterAll
    static void stopEngine() {
        GoRewriteRpc.shutdownCurrent();
    }

    /**
     * A rename, where reaching both is the right answer: renaming {@code Store} must rewrite
     * {@code *Store} too. This is here to keep the finding above from being read as worse than it
     * is — the collapse is a defect of what the model can say, and whether it costs a user anything
     * depends on whether the recipe's correctness turns on the distinction.
     */
    @Test
    void renamingTheValueTypeCorrectlyRewritesThePointerToo() {
        rewriteRun(
                spec -> spec.recipe(new org.openrewrite.java.ChangeType(
                        "conformance.Store", "conformance.Vault", false)),
                go(
                        """
                          package conformance

                          type Store struct{ held int }

                          var aValue Store
                          var aPointer *Store
                          """,
                        """
                          package conformance

                          type Vault struct{ held int }

                          var aValue Vault
                          var aPointer *Vault
                          """
                )
        );
    }

    /**
     * A value and a pointer to it, in one source, searched for by the value's name.
     */
    @Test
    void searchingForAValueTypeAlsoReachesAPointerToIt() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("conformance.Store", false)),
                go(
                        """
                          package conformance

                          type Store struct{ held int }

                          var aValue Store
                          var aPointer *Store
                          var anInt int
                          """,
                        """
                          package conformance

                          type /*~~>*/Store struct{ held int }

                          var aValue /*~~>*/Store
                          var aPointer /*~~>*/*/*~~>*/Store
                          var anInt int
                          """
                )
        );
    }
}
