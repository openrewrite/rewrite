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
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.java.search.FindTypes;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.test.RewriteTest;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.csharp.Assertions.csharp;

/**
 * Whether the attribution is real or a name lookup.
 * <p>
 * Every recipe result in this document rests on the model having recorded a type, and every
 * conformance fact rests on the same. If a mapper resolved a reference by matching its simple name
 * against something in scope, rather than by taking what the compiler resolved, then the
 * attribution is a plausible guess and both sets of results would be measuring the guess.
 * <p>
 * Two distinct types sharing a simple name is the case that separates the two. A name lookup cannot
 * tell {@code A.Thing} from {@code B.Thing}; a type taken from the compiler can.
 * <p>
 * It is the compiler's. A pattern for {@code A.Thing} marks that namespace's declaration and the
 * field declared with it, and leaves {@code B.Thing} and its field alone; a pattern for a namespace
 * nothing declares reaches neither; and the stored types read directly carry {@code A.Thing} and
 * {@code B.Thing} respectively. So the attribution is not a plausible guess, and the conformance
 * facts and the recipe results both rest on what the compiler resolved.
 * <p>
 * That matters most where the model is wrong. A Kotlin value type recorded as a primitive, a Scala
 * top type recorded as {@code java.lang.Object}, a Go pointer recorded as its pointee: each of
 * those is a definite answer the model holds and recipes act on, not an absence a recipe papers
 * over with a name.
 */
class IsTheAttributionRealTest implements RewriteTest {

    @BeforeAll
    static void setUpFactory() {
        CSharpPrinterParityTest.setUpFactory();
    }

    @AfterEach
    void tearDown() {
        org.openrewrite.csharp.rpc.CSharpRewriteRpc.resetCurrent();
    }

    private static final String TWO_NAMESPACES = """
      namespace A { class Thing { } }
      namespace B { class Thing { } }

      class Probe
      {
          A.Thing fromA;
          B.Thing fromB;
      }
      """;

    /**
     * A pattern naming one of them. Reaching only its own declaration means the model recorded
     * which namespace each reference resolved to.
     */
    @Test
    void aPatternForOneOfTwoTypesSharingASimpleName() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("A.Thing", false)),
                csharp(TWO_NAMESPACES,
                        """
                          namespace A { class /*~~>*/Thing { } }
                          namespace B { class Thing { } }

                          class Probe
                          {
                              /*~~>*/A.Thing fromA;
                              B.Thing fromB;
                          }
                          """)
        );
    }

    /**
     * A namespace nothing declares, which rules out the other way a name match could look like a
     * type match: reaching everything called {@code Thing} regardless of the qualifier.
     */
    @Test
    void aPatternForANamespaceNothingDeclaresReachesNothing() {
        rewriteRun(
                spec -> spec.recipe(new FindTypes("Z.Thing", false)),
                csharp(TWO_NAMESPACES)
        );
    }

    /**
     * The stored types read directly, so that what the recipe matched on is on the record rather
     * than inferred from whether it matched.
     */
    @Test
    void theStoredTypesCarryTheirNamespaces() {
        Map<String, String> stored = storedTypesOf(TWO_NAMESPACES);
        assertThat(stored.get("fromA")).isEqualTo("A.Thing");
        assertThat(stored.get("fromB")).isEqualTo("B.Thing");
    }

    private static Map<String, String> storedTypesOf(String source) {
        SourceFile parsed = CSharpParser.builder().build()
                .parse(new InMemoryExecutionContext(Throwable::printStackTrace), source)
                .findFirst().orElseThrow();
        Map<String, String> types = new LinkedHashMap<>();
        new CSharpIsoVisitor<Integer>() {
            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(
                    J.VariableDeclarations.NamedVariable v, Integer p) {
                if (v.getVariableType() != null && v.getVariableType().getType() != null) {
                    JavaType t = v.getVariableType().getType();
                    types.put(v.getSimpleName(), t instanceof JavaType.FullyQualified ?
                            ((JavaType.FullyQualified) t).getFullyQualifiedName() : t.toString());
                }
                return super.visitVariable(v, p);
            }
        }.visit(parsed, 0);
        return types;
    }
}
