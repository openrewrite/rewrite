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
package org.openrewrite.javascript.internal.lock.yarnclassic;

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.LockPrinter;

import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Yarn classic lock in the line endings yarn keeps of it, with the versions yarn-enable-lockfile-versions adds. The
 * patterns that resolve to one entry are one key.
 */
public final class YarnClassicLockPrinter implements LockPrinter {

    private static final Pattern VERSIONS = Pattern.compile("# yarn v(\\S+)\r?\n# node (\\S+)\r?\n");
    private static final String BETWEEN_PATTERNS = "\0";

    private final String eol;
    private final String @Nullable [] versions;

    public YarnClassicLockPrinter(String written, String eol) {
        this.eol = eol;
        Matcher matcher = VERSIONS.matcher(written);
        this.versions = matcher.find() ? new String[]{matcher.group(1), matcher.group(2)} : null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, @Nullable Object> read(String lock) {
        Object parsed = LockfileParser.parseLockfile(lock).getObject();
        Map<Object, String> patterns = new IdentityHashMap<>();
        for (Map.Entry<String, Object> entry : ((Map<String, Object>) parsed).entrySet()) {
            patterns.merge(entry.getValue(), entry.getKey(), (before, more) -> before + BETWEEN_PATTERNS + more);
        }
        Map<String, @Nullable Object> entries = new LinkedHashMap<>();
        for (Object entry : ((Map<String, Object>) parsed).values()) {
            entries.put(patterns.get(entry), entry);
        }
        return entries;
    }

    @Override
    public String print(Map<String, @Nullable Object> lock) {
        Map<String, @Nullable Object> entries = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> entry : lock.entrySet()) {
            for (String pattern : entry.getKey().split(BETWEEN_PATTERNS)) {
                entries.put(pattern, entry.getValue());
            }
        }
        String text = LockfileStringifier.withHeader(LockfileStringifier.stringify(entries, true, false, null),
                versions == null ? null : versions[0], versions == null ? null : versions[1]);
        return "\n".equals(eol) ? text : text.replace("\n", eol);
    }
}
