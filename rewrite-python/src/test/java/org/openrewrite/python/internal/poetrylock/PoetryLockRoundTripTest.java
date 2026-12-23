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
package org.openrewrite.python.internal.poetrylock;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.python.internal.poetrylock.PoetryLockFixtures.lockEdit;
import static org.openrewrite.python.internal.poetrylock.PoetryLockFixtures.resource;

class PoetryLockRoundTripTest {

    static Stream<String> locks() {
        return Arrays.stream(PoetryLockFixtures.ALL_LOCKS);
    }

    @ParameterizedTest
    @MethodSource("locks")
    void readWriteByteIdentical(String fixture) {
        String lock = resource(fixture);
        assertThat(PoetryLockWriter.write(PoetryLockReader.parse(lock))).isEqualTo(lock);
    }

    @ParameterizedTest
    @ValueSource(strings = {"poetry-1.8/after.lock", "poetry-1.4/after.lock"})
    void poetry1LockReadWriteByteIdentical(String fixture) {
        String lock = lockEdit(fixture);
        assertThat(PoetryLockWriter.write(PoetryLockReader.parse(lock))).isEqualTo(lock);
    }
}
