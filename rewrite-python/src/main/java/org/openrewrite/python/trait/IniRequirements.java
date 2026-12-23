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
package org.openrewrite.python.trait;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.internal.StringUtils;

import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.stream.Collectors.toList;

/**
 * The requirements that an ini file such as setup.cfg or tox.ini lists, one on a line, under some of its keys.
 */
@Value
class IniRequirements {
    private static final Pattern SECTION = Pattern.compile("^\\s*\\[([^]]+)]\\s*$");
    private static final Pattern KEY = Pattern.compile("^([A-Za-z0-9_.-]+)\\s*[=:](.*)$");
    /**
     * The tox environments that a requirement is for, as in {@code py38,py39: mock}.
     */
    private static final Pattern FACTORS = Pattern.compile("^[\\w{},!.-]+\\s*:\\s+");

    @Value
    private static class Entry {
        int line;
        int start;
        int end;
        boolean onKeyLine;
    }

    List<String> lines;

    /**
     * The entries of each list, and the list's section and key.
     */
    Map<List<String>, List<Entry>> lists;

    /**
     * @param holdsRequirements whether a section and key hold a list of requirements
     */
    static IniRequirements of(String text, BiPredicate<String, String> holdsRequirements) {
        List<String> lines = Arrays.asList(text.split("\n", -1));
        Map<List<String>, List<Entry>> lists = new LinkedHashMap<>();
        String section = "";
        List<Entry> list = null;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            Matcher header = SECTION.matcher(line);
            Matcher key = KEY.matcher(line.replace("\r", ""));
            int valueStart = 0;
            if (header.matches()) {
                section = header.group(1).trim();
                list = null;
                continue;
            } else if (key.matches()) {
                list = holdsRequirements.test(section, key.group(1)) ?
                        lists.computeIfAbsent(Arrays.asList(section, key.group(1)), k -> new ArrayList<>()) : null;
                valueStart = key.start(2);
            } else if (line.isEmpty() || !Character.isWhitespace(line.charAt(0))) {
                list = StringUtils.isBlank(line) ? list : null;
            }
            String value = line.substring(valueStart).trim();
            if (list == null || value.isEmpty() || value.startsWith("#") || value.startsWith(";")) {
                continue;
            }
            int start = line.indexOf(value, valueStart);
            Matcher factors = FACTORS.matcher(value);
            list.add(new Entry(i, factors.lookingAt() ? start + factors.end() : start, start + value.length(), valueStart > 0));
        }
        return new IniRequirements(lines, lists);
    }

    List<String> requirements() {
        return lists.values().stream().flatMap(this::requirementsOf).collect(toList());
    }

    private java.util.stream.Stream<String> requirementsOf(List<Entry> list) {
        return list.stream().map(entry -> lines.get(entry.line).substring(entry.start, entry.end));
    }

    /**
     * @param edit what the requirements of a list become, in the order of the list
     * @return the edited text, or null when nothing changes
     */
    @Nullable String edited(BiPredicate<String, String> inScope, Function<List<String>, List<List<String>>> edit) {
        Map<Integer, List<String>> edits = new HashMap<>();
        lists.forEach((sectionAndKey, list) -> {
            if (!inScope.test(sectionAndKey.get(0), sectionAndKey.get(1))) {
                return;
            }
            List<String> requirements = requirementsOf(list).collect(toList());
            List<List<String>> edited = edit.apply(requirements);
            for (int i = 0; i < list.size(); i++) {
                if (!edited.get(i).equals(Collections.singletonList(requirements.get(i)))) {
                    edits.put(list.get(i).line, edited(list.get(i), edited.get(i)));
                }
            }
        });
        if (edits.isEmpty()) {
            return null;
        }
        StringJoiner text = new StringJoiner("\n");
        for (int i = 0; i < lines.size(); i++) {
            edits.getOrDefault(i, Collections.singletonList(lines.get(i))).forEach(text::add);
        }
        return text.toString();
    }

    private List<String> edited(Entry entry, List<String> requirements) {
        String line = lines.get(entry.line);
        String before = line.substring(0, entry.start);
        String after = line.substring(entry.end);
        List<String> edited = new ArrayList<>();
        if (requirements.isEmpty() && entry.onKeyLine) {
            // the key stays, for the lines that may follow it
            edited.add(before.replaceAll("\\s+$", "") + after);
        }
        for (String requirement : requirements) {
            edited.add((edited.isEmpty() || !entry.onKeyLine ? before : "    ") + requirement + after);
        }
        return edited;
    }
}
