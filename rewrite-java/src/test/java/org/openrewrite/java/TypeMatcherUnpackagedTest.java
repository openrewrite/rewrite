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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A type in no package cannot be addressed by its own name when that name is also a
 * {@code java.lang} type's.
 * <p>
 * {@link TypeMatcher} rewrites an unqualified pattern to {@code java.lang.<name>} whenever such a
 * type exists, which is a convenience for Java — a pattern can say {@code String} rather than
 * {@code java.lang.String}. It is applied unconditionally, so a type that genuinely has no package
 * and is named {@code Readable}, {@code Number} or {@code Record} is unreachable: the pattern
 * naming it resolves to the JDK's type instead, matches nothing, and reports no error.
 * <p>
 * The rewrite lives in the pattern parser {@code MethodMatcher} shares, so both are affected. It
 * reaches every language OpenRewrite parses, and reaches the peers hardest: a model that stores a
 * peer type without a package gives a source-declared {@code Iterable} or {@code Error} no name a
 * recipe can use. This test records the behaviour rather than asserting it is right.
 */
class TypeMatcherUnpackagedTest {

    @Test
    void anUnpackagedNameThatIsAlsoAJavaLangNameIsUnreachable() {
        for (String shadowed : new String[]{"Readable", "Iterable", "Comparable", "Number",
                "Record", "Runnable", "Character", "Thread", "Exception"}) {
            JavaType.FullyQualified stored = JavaType.ShallowClass.build(shadowed);
            assertThat(new TypeMatcher(shadowed).matches(stored))
                    .as("a pattern naming the unpackaged type %s reaches it", shadowed)
                    .isFalse();
            assertThat(stored.getFullyQualifiedName())
                    .as("the stored type's own name is exactly the pattern")
                    .isEqualTo(shadowed);
        }
    }

    @Test
    void anUnpackagedNameWithNoJavaLangCounterpartIsReachable() {
        for (String free : new String[]{"Readable2", "Probe", "Concrete", "Widget", "Store",
                "Any", "Int", "Unit"}) {
            assertThat(new TypeMatcher(free).matches(JavaType.ShallowClass.build(free)))
                    .as("a pattern naming the unpackaged type %s reaches it", free)
                    .isTrue();
        }
    }

    /**
     * The rewrite consults a list that does not hold every {@code java.lang} type, so which names
     * are unreachable is not predictable from the JDK: {@code java.lang.Process} exists and a bare
     * {@code Process} still reaches a type of that name.
     */
    @Test
    void theJavaLangListIsPartial() {
        assertThat(new TypeMatcher("Process").matches(JavaType.ShallowClass.build("Process")))
                .as("a bare Process reaches an unpackaged type of that name")
                .isTrue();
    }

    @Test
    void qualifyingTheNameIsTheWayOut() {
        for (String shadowed : new String[]{"Readable", "Number", "Record"}) {
            assertThat(new TypeMatcher("a.b." + shadowed)
                    .matches(JavaType.ShallowClass.build("a.b." + shadowed)))
                    .as("a qualified pattern reaches a.b.%s", shadowed)
                    .isTrue();
        }
    }
}
