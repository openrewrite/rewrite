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
import org.openrewrite.java.tree.JavaType;

import java.util.List;

import static java.util.Collections.emptyList;
import static org.assertj.core.api.Assertions.assertThat;

class TypeReplacerTest {

    @Test
    void classThatIsItsOwnSupertype() {
        // given
        JavaType.Class looped = new JavaType.Class(null, 1, "a.Looped", JavaType.FullyQualified.Kind.Interface,
          emptyList(), null, null, emptyList(), emptyList(), emptyList(), emptyList());
        looped.unsafeSet(emptyList(), null, null, emptyList(), List.of(looped), emptyList(), emptyList());

        // when
        JavaType replaced = new TypeReplacer(fq -> null).replace(looped);

        // then
        assertThat(replaced).isSameAs(looped);
    }
}
