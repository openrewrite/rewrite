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
import org.openrewrite.java.search.FindImplementations;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.golang.Assertions.go;

/**
 * A recipe whose decision runs through the subtyping relation, on a language whose subtyping is not
 * Java's.
 * <p>
 * The earlier edit-phase probes all took the identity path — {@code FindTypes}, {@code ChangeType},
 * {@code FindFields} reach a type by its name — and that is the path with few defects in it. The
 * largest group of facts in this document is about the relation instead:
 * {@code TypeUtils.isAssignableTo} and {@code isOfType}, which forty files in {@code rewrite-java}
 * and {@code rewrite-static-analysis} decide with. Nothing had been run against those.
 * <p>
 * {@link FindImplementations} is one of them, and Go's satisfaction rule looked like the sharpest
 * case for it: a Go type implements an interface by having its methods, with no declaration to
 * read, where Java requires one.
 * <p>
 * The attempt is inconclusive, and recording why is the point. Both cases below find nothing —
 * including the embedding case meant as a control — and the reason is not the relation. The recipe
 * decides inside {@code visitClassDeclaration}, and no {@code J.ClassDeclaration} reaches it: a Go
 * {@code type Store interface} and {@code type Memory struct} are not that node. The recipe never
 * fires, so it cannot report on what {@code isAssignableTo} would have said.
 * <p>
 * Two things follow. The subtyping relation — the largest group of facts in this document, and the
 * one forty files in {@code rewrite-java} and {@code rewrite-static-analysis} decide with — is
 * still unprobed at the recipe level, and this was the attempt. And separately, a class of Java
 * recipes is structurally inapplicable to Go for a reason that has nothing to do with the type
 * model: they visit a node Go's LST does not produce.
 */
@EnabledIf("org.openrewrite.golang.MultiPackageAttributionTest#goIsAvailable")
class SubtypingRecipeTest implements RewriteTest {

    @BeforeAll
    static void startEngine() throws Exception {
        BundledEngine.use();
    }

    @AfterAll
    static void stopEngine() {
        GoRewriteRpc.shutdownCurrent();
    }

    /**
     * The same question where the source does say so. Embedding the interface is the nearest Go has
     * to a declaration, and it is the control: if this is found and the structural case is not,
     * the recipe works and the relation is what cannot see the structural one.
     */
    @Test
    void findingATypeThatEmbedsTheInterface() {
        rewriteRun(
                spec -> spec.recipe(new FindImplementations("conformance.Store")),
                go(
                        """
                          package conformance

                          type Store interface {
                          	Get(key string) string
                          }

                          type Wrapper struct {
                          	Store
                          }
                          """
                )
        );
    }

    /**
     * {@code Memory} has {@code Get}, so it satisfies {@code Store} and Go would accept it
     * anywhere a {@code Store} is wanted. Nothing in the source says so.
     */
    @Test
    void findingATypeThatSatisfiesAnInterfaceStructurally() {
        rewriteRun(
                spec -> spec.recipe(new FindImplementations("conformance.Store")),
                go(
                        """
                          package conformance

                          type Store interface {
                          	Get(key string) string
                          }

                          type Memory struct {
                          	held map[string]string
                          }

                          func (m Memory) Get(key string) string {
                          	return m.held[key]
                          }
                          """
                )
        );
    }
}
