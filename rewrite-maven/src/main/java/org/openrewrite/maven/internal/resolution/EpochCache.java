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

import com.github.benmanes.caffeine.cache.Cache;
import lombok.RequiredArgsConstructor;

/**
 * A cache keyed on the reactor epoch. Entries of an earlier epoch can never be hit again, so it drops them as soon as
 * it is used at a later one.
 */
@RequiredArgsConstructor
final class EpochCache<K, V> {

    private final Cache<K, V> cache;
    private int epoch;

    synchronized Cache<K, V> at(int currentEpoch) {
        if (currentEpoch > epoch) {
            cache.invalidateAll();
            epoch = currentEpoch;
        }
        return cache;
    }

    /** Adds a value built at {@code entryEpoch}, unless the epoch has moved on since the build started. */
    synchronized void put(int entryEpoch, K key, V value) {
        if (entryEpoch >= epoch) {
            cache.put(key, value);
        }
    }

    Cache<K, V> current() {
        return cache;
    }
}
