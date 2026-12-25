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
package org.openrewrite.maven.internal.resolution;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EpochCacheTest {

    @Test
    void ignoresAValueBuiltBeforeTheEpochMovedOn() {
        // given
        EpochCache<String, String> cache = new EpochCache<>(Caffeine.newBuilder().build());
        cache.at(1);
        cache.at(2);

        // when
        cache.put(1, "late", "value");
        cache.put(2, "current", "value");

        // then
        assertThat(cache.current().asMap()).containsOnlyKeys("current");
    }
}
