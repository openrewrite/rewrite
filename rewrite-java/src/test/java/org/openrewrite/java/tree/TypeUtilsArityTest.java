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
package org.openrewrite.java.tree;

import org.junit.jupiter.api.Test;

import java.util.List;

import static java.util.Collections.emptyList;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A .NET generic type's name ends in its arity, as in {@code System.Collections.Generic.List`1}. Names compare
 * exactly, so a name without arity names only the non-generic type.
 */
class TypeUtilsArityTest {

    private static final JavaType.Class LIST = JavaType.ShallowClass.build("System.Collections.Generic.List`1");
    private static final JavaType.Class TASK = JavaType.ShallowClass.build("System.Threading.Tasks.Task");
    private static final JavaType.Class GENERIC_TASK = JavaType.ShallowClass.build("System.Threading.Tasks.Task`1");

    @Test
    void namesCompareExactly() {
        assertThat(TypeUtils.isOfClassType(LIST, "System.Collections.Generic.List`1")).isTrue();
        assertThat(TypeUtils.isOfClassType(LIST, "System.Collections.Generic.List")).isFalse();
        assertThat(TypeUtils.isOfClassType(new JavaType.Parameterized(null, LIST, List.of(JavaType.Primitive.Int)),
          "System.Collections.Generic.List`1")).isTrue();
        assertThat(TypeUtils.isOfClassType(TASK, "System.Threading.Tasks.Task")).isTrue();
        assertThat(TypeUtils.isOfClassType(TASK, "System.Threading.Tasks.Task`1")).isFalse();
        assertThat(TypeUtils.isOfClassType(GENERIC_TASK, "System.Threading.Tasks.Task")).isFalse();
        assertThat(TypeUtils.isOfType(TASK, GENERIC_TASK)).isFalse();
        assertThat(TypeUtils.fullyQualifiedNamesAreEqual("N.Outer`1$Inner", "N.Outer`1.Inner")).isTrue();
        assertThat(TypeUtils.fullyQualifiedNamesAreEqual("N.Outer`1$Inner", "N.Outer.Inner")).isFalse();
    }

    @Test
    void assignabilityComparesNamesExactly() {
        JavaType.Class enumerable = JavaType.ShallowClass.build("System.Collections.Generic.IEnumerable`1");
        JavaType.Class bag = new JavaType.Class(null, 1, "N.Bag", JavaType.FullyQualified.Kind.Class, null,
          null, null, emptyList(), List.of(enumerable), emptyList(), emptyList());

        assertThat(TypeUtils.isAssignableTo("System.Collections.Generic.IEnumerable`1", bag)).isTrue();
        assertThat(TypeUtils.isAssignableTo("System.Collections.Generic.IEnumerable", bag)).isFalse();
        assertThat(bag.isAssignableTo("System.Collections.Generic.IEnumerable`1")).isTrue();
        assertThat(bag.isAssignableTo("System.Collections.Generic.IEnumerable")).isFalse();
    }

    @Test
    void classNameIsTheNameSourceWrites() {
        assertThat(LIST.getClassName()).isEqualTo("List");
        assertThat(LIST.getRawClassName()).isEqualTo("List`1");
        assertThat(LIST.getFullyQualifiedName()).isEqualTo("System.Collections.Generic.List`1");
        assertThat(JavaType.ShallowClass.build("N.Outer`1$Inner`2").getClassName()).isEqualTo("Outer.Inner");
        assertThat(JavaType.ShallowClass.build("java.util.Map$Entry").getClassName()).isEqualTo("Map.Entry");
    }

    @Test
    void withoutArity() {
        assertThat(TypeUtils.withoutArity("N.Outer`1$Inner`2")).isEqualTo("N.Outer$Inner");
        assertThat(TypeUtils.withoutArity("N.Outer`1.Inner")).isEqualTo("N.Outer.Inner");
        assertThat(TypeUtils.withoutArity("OneOf.OneOf`10")).isEqualTo("OneOf.OneOf");
        // a backtick that doesn't end a name in digits is no arity
        assertThat(TypeUtils.withoutArity("N.Odd`Name")).isEqualTo("N.Odd`Name");
        assertThat(TypeUtils.withoutArity("N.Odd`1Name")).isEqualTo("N.Odd`1Name");
        String jvmName = "java.util.Map$Entry";
        assertThat(TypeUtils.withoutArity(jvmName)).isSameAs(jvmName);
    }
}
