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
package org.openrewrite.java.lombok;

import org.junit.jupiter.api.Test;

import static org.openrewrite.java.lombok.LombokEmulationAssertions.assertEmulationMatchesLombok;

/**
 * Each test compiles its sources twice, once with Lombok and once with rewrite's emulation of it, and expects the
 * same types.
 */
class LombokEmulationTest {

    @Test
    void getterOnField() {
        assertEmulationMatchesLombok(
          """
            import lombok.Getter;

            class Person {
                @Getter private String name;
                @Getter private boolean active;
            }
            """,
          """
            class Use {
                String use(Person p) {
                    return p.getName() + p.isActive();
                }
            }
            """
        );
    }
}
