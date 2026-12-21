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
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Space;

import static java.util.Collections.emptyList;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A .NET generic type's name ends in its arity. A target named without arity takes the arity of the type it replaces.
 */
class ChangeTypeArityTest {

    @Test
    void targetWithoutArityTakesTheArityOfTheTypeItReplaces() {
        ChangeType changeType = new ChangeType("N.Box`1", "N.Crate", null);
        assertThat(changeType.rename("N.Box`1")).isEqualTo("N.Crate`1");
        assertThat(changeType.rename("N.Box`1$Inner")).isEqualTo("N.Crate`1.Inner");
        // the old name matches exactly
        assertThat(changeType.rename("N.Box")).isEqualTo("N.Box");
    }

    @Test
    void targetWithArityKeepsIt() {
        assertThat(new ChangeType("N.Box`1", "N.Crate`2", null).rename("N.Box`1")).isEqualTo("N.Crate`2");
    }

    @Test
    void namesWithoutArityAreUnchanged() {
        assertThat(new ChangeType("N.Box", "N.Crate", null).rename("N.Box")).isEqualTo("N.Crate");
        assertThat(new ChangeType("N.Box", "N.Crate", null).rename("N.Box`1")).isEqualTo("N.Box`1");
        assertThat(new ChangeType("a.A", "b.B", null).rename("a.A")).isEqualTo("b.B");
        assertThat(new ChangeType("N.Box`1", "int", null).rename("N.Box`1")).isEqualTo("int");
    }

    @Test
    void qualifiedNameIsWrittenAsSourceWritesIt() {
        JavaType.FullyQualified inner = JavaType.ShallowClass.build("N.Outer`1$Inner`2");
        Expression name = FullyQualifyTypeReference.qualifiedName(inner, Space.EMPTY, emptyList());
        assertThat(name.printTrimmed(new JavaPrinter<>())).isEqualTo("N.Outer.Inner");
        assertThat(name.getType()).isSameAs(inner);
    }
}
