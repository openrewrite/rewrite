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
package org.openrewrite.kotlin;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.ChangeType;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

/**
 * Which attribution defect a recipe depends on.
 * <p>
 * A rename of an unpackaged Java type works, which might suggest {@link ChangeType} is robust to a
 * bad answer. It is not: that source was attributed correctly and the only defect was in the
 * pattern parser, which {@code ChangeType} does not use. Asked where the attribution itself is
 * wrong, it fails the same way a search does — silently.
 * <p>
 * "Incorrect attribution" is not one thing, and these three cases separate it. A recipe breaks on
 * the part of a type it consumes and not on the rest: {@code ChangeType} needs a type's identity,
 * so a value type stored as a {@link org.openrewrite.java.tree.JavaType.Primitive} defeats it,
 * while a class whose members were dropped renames fine because a rename never asks for members.
 */
class ChangeTypeReachTest implements RewriteTest {

    @Test
    void renamingAValueTypeWhoseAttributionIsAPrimitive() {
        rewriteRun(
                spec -> spec.recipe(new ChangeType("kotlin.Byte", "kotlin.Short", false)),
                kotlin(
                        """
                          val aByte: Byte = 1
                          val aString: String = ""
                          """
                )
        );
    }

    @Test
    void renamingAReferenceTypeWhoseAttributionIsFaithful() {
        rewriteRun(
                spec -> spec.recipe(new ChangeType("kotlin.String", "kotlin.CharSequence", false)),
                kotlin(
                        """
                          val aString: String = ""
                          val aByte: Byte = 1
                          """,
                        """
                          val aString: CharSequence = ""
                          val aByte: Byte = 1
                          """
                )
        );
    }

    @Test
    void renamingASourceDeclaredTypeWhoseMembersWereDropped() {
        rewriteRun(
                spec -> spec.recipe(new ChangeType("Bounded", "Carrier", false)),
                kotlin(
                        """
                          class Bounded<T>(val held: T)

                          val aBounded: Bounded<String> = Bounded("")
                          """,
                        """
                          class Carrier<T>(val held: T)

                          val aBounded: Carrier<String> = Carrier("")
                          """
                )
        );
    }
}
