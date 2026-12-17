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
package org.openrewrite.xml.tree;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class JspDirectives {
    private JspDirectives() {
    }

    /// Matches `directives` to the ones among `items` by id. A directive whose id is still in the list keeps its
    /// place, and one whose id is not is removed, handing a leading item's prefix to what follows. New directives
    /// follow the last of those kept, or take the place of the first directive if none is kept, or else go first
    /// or last as `newFirst` says. Going first, the first of them swaps prefixes with what was first, so the file
    /// keeps its leading whitespace.
    @SuppressWarnings("unchecked")
    static <T extends Xml> List<T> replace(List<T> items, List<Xml.JspDirective> directives, boolean newFirst) {
        Map<UUID, Xml.JspDirective> remaining = new LinkedHashMap<>();
        for (Xml.JspDirective directive : directives) {
            remaining.put(directive.getId(), directive);
        }
        List<T> replaced = new ArrayList<>(items.size() + directives.size());
        int insertAt = -1;
        String removedLeadingPrefix = null;
        for (T item : items) {
            T kept = item;
            if (item instanceof Xml.JspDirective) {
                if (insertAt < 0) {
                    insertAt = replaced.size();
                }
                kept = (T) remaining.remove(item.getId());
                if (kept == null) {
                    if (replaced.isEmpty() && removedLeadingPrefix == null) {
                        removedLeadingPrefix = item.getPrefix();
                    }
                    continue;
                }
            }
            if (removedLeadingPrefix != null) {
                kept = (T) kept.withPrefix(removedLeadingPrefix);
                removedLeadingPrefix = null;
            }
            replaced.add(kept);
            if (kept instanceof Xml.JspDirective) {
                insertAt = replaced.size();
            }
        }
        List<T> added = new ArrayList<>(remaining.size());
        for (Xml.JspDirective directive : remaining.values()) {
            added.add((T) directive);
        }
        if (removedLeadingPrefix != null && !added.isEmpty()) {
            added.set(0, (T) added.get(0).withPrefix(removedLeadingPrefix));
        }
        if (insertAt < 0 && newFirst && !added.isEmpty() && !replaced.isEmpty()) {
            T first = replaced.get(0);
            replaced.set(0, (T) first.withPrefix(added.get(0).getPrefix()));
            added.set(0, (T) added.get(0).withPrefix(first.getPrefix()));
        }
        replaced.addAll(insertAt >= 0 ? insertAt : newFirst ? 0 : replaced.size(), added);
        boolean unchanged = replaced.size() == items.size();
        for (int i = 0; unchanged && i < items.size(); i++) {
            unchanged = replaced.get(i) == items.get(i);
        }
        return unchanged ? items : replaced;
    }
}
