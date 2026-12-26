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
package org.openrewrite.javascript.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.LockPrinter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What a regeneration changes of a lock, as the values its package manager prints the lock from. The next cycle edits
 * the lock in hand with it in place of resolving the same edit again.
 */
final class LockDelta {

    // null for a lock left as it is
    private final @Nullable LockPrinter printer;
    private final MapDelta changes;

    private LockDelta(@Nullable LockPrinter printer, MapDelta changes) {
        this.printer = printer;
        this.changes = changes;
    }

    /**
     * Null when none of the package manager's {@code printers} makes {@code after} of the edited values, so that the
     * lock has to be regenerated again.
     */
    static @Nullable LockDelta between(String before, String after, List<LockPrinter> printers) {
        if (before.equals(after)) {
            return new LockDelta(null, new MapDelta());
        }
        for (LockPrinter printer : printers) {
            try {
                MapDelta changes = MapDelta.between(printer.read(before), printer.read(after));
                LockDelta delta = new LockDelta(printer, changes);
                if (after.equals(delta.applyTo(before))) {
                    return delta;
                }
            } catch (RuntimeException ignored) {
                // a lock this printer does not read is none it wrote
            }
        }
        return null;
    }

    /**
     * {@code before}, the lock the delta was made from, as the regeneration leaves it.
     */
    String applyTo(String before) {
        return printer == null ? before : printer.print(changes.applyTo(printer.read(before)));
    }

    // the members a map loses, those that differ, by value or by a delta of their own, and the added ones after the
    // member each follows, null for the first
    private static final class MapDelta {
        final Set<String> removed = new HashSet<>();
        final Map<String, @Nullable Object> changed = new HashMap<>();
        final Map<@Nullable String, Map<String, @Nullable Object>> added = new HashMap<>();

        static MapDelta between(Map<String, @Nullable Object> before, Map<String, @Nullable Object> after) {
            MapDelta delta = new MapDelta();
            for (String key : before.keySet()) {
                if (!after.containsKey(key)) {
                    delta.removed.add(key);
                }
            }
            String last = null;
            for (Map.Entry<String, @Nullable Object> member : after.entrySet()) {
                String key = member.getKey();
                Object value = member.getValue();
                if (!before.containsKey(key)) {
                    delta.added.computeIfAbsent(last, k -> new LinkedHashMap<>()).put(key, value);
                    continue;
                }
                last = key;
                Object was = before.get(key);
                if (!same(was, value)) {
                    delta.changed.put(key, was instanceof Map && value instanceof Map ?
                            between(members(was), members(value)) : value);
                }
            }
            return delta;
        }

        Map<String, @Nullable Object> applyTo(Map<String, @Nullable Object> before) {
            Map<String, @Nullable Object> after = new LinkedHashMap<>();
            after.putAll(addedAfter(null));
            for (Map.Entry<String, @Nullable Object> member : before.entrySet()) {
                String key = member.getKey();
                if (removed.contains(key)) {
                    continue;
                }
                Object change = changed.get(key);
                after.put(key, change instanceof MapDelta ? ((MapDelta) change).applyTo(members(member.getValue())) :
                        changed.containsKey(key) ? change : member.getValue());
                after.putAll(addedAfter(key));
            }
            return after;
        }

        private Map<String, @Nullable Object> addedAfter(@Nullable String key) {
            Map<String, @Nullable Object> members = added.get(key);
            return members == null ? new LinkedHashMap<>() : members;
        }

        @SuppressWarnings("unchecked")
        private static Map<String, @Nullable Object> members(@Nullable Object map) {
            return (Map<String, @Nullable Object>) Objects.requireNonNull(map);
        }
    }

    // equal with their members in the same order, which a lock is printed in
    private static boolean same(@Nullable Object a, @Nullable Object b) {
        if (a instanceof Map && b instanceof Map) {
            return same(new ArrayList<Object>(((Map<?, ?>) a).keySet()), new ArrayList<Object>(((Map<?, ?>) b).keySet())) &&
                   same(new ArrayList<Object>(((Map<?, ?>) a).values()), new ArrayList<Object>(((Map<?, ?>) b).values()));
        }
        if (a instanceof List && b instanceof List) {
            if (((List<?>) a).size() != ((List<?>) b).size()) {
                return false;
            }
            Iterator<?> other = ((List<?>) b).iterator();
            for (Object item : (List<?>) a) {
                if (!same(item, other.next())) {
                    return false;
                }
            }
            return true;
        }
        return Objects.equals(a, b);
    }
}
