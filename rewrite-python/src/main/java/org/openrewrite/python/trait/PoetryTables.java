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

import lombok.AllArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.python.internal.PyprojectData;
import org.openrewrite.python.internal.pep508.Pep508Requirement;
import org.openrewrite.toml.tree.*;

import java.util.*;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.internal.ListUtils.concat;
import static org.openrewrite.internal.ListUtils.map;
import static org.openrewrite.marker.Markers.EMPTY;
import static org.openrewrite.python.trait.PythonDependency.POETRY_DEPENDENCIES;
import static org.openrewrite.python.trait.PythonDependency.POETRY_GROUP;

/**
 * Adds and removes entries of the dependency tables that Poetry reads in a pyproject.toml.
 */
@AllArgsConstructor
class PoetryTables {
    private final Toml.Document doc;

    /**
     * Whether Poetry takes the project's main dependencies from {@code [tool.poetry.dependencies]}. It does until
     * {@code [project]} declares one, and {@code poetry add} writes to {@code [project]} once that has the key.
     */
    boolean holdMainDependencies() {
        Map<String, Object> pyproject = PyprojectData.toNestedMap(doc);
        Map<?, ?> project = table(pyproject, "project");
        if (!(table(pyproject, "tool", "poetry").get("dependencies") instanceof Map) || !isEmpty(project.get("optional-dependencies"))) {
            return false;
        }
        return !project.containsKey("dependencies") ||
               isEmpty(project.get("dependencies")) && !names(POETRY_DEPENDENCIES, null).isEmpty();
    }

    /**
     * Whether a dependency added in {@code scope} goes to one of these tables.
     */
    boolean takeAdditions(@Nullable String scope) {
        return scope == null ? holdMainDependencies() : scope.startsWith("tool.poetry.");
    }

    /**
     * Whether the document has the table that {@code scope} names, in any form that TOML allows.
     */
    boolean hasTable(@Nullable String scope, @Nullable String groupName) {
        List<String> path = PyprojectData.splitKey(scope == null ? POETRY_DEPENDENCIES : scope);
        String[] parent = path.subList(0, path.size() - 1).toArray(new String[0]);
        Map<String, Object> pyproject = PyprojectData.toNestedMap(doc);
        return POETRY_GROUP.equals(scope) ? table(pyproject, "tool", "poetry", "group", groupName).get("dependencies") instanceof Map :
                table(pyproject, parent).get(path.get(path.size() - 1)) instanceof Map;
    }

    private static boolean isEmpty(@Nullable Object declarations) {
        return declarations == null || declarations instanceof Collection && ((Collection<?>) declarations).isEmpty() ||
               declarations instanceof Map && ((Map<?, ?>) declarations).isEmpty();
    }

    /**
     * Whether a Poetry table declares {@code packageName}, in any form that TOML allows.
     */
    boolean declare(String packageName, @Nullable String scope, @Nullable String groupName) {
        return names(scope, groupName).contains(Pep508Requirement.canonicalize(packageName));
    }

    private Set<String> names(@Nullable String scope, @Nullable String groupName) {
        Map<?, ?> poetry = table(PyprojectData.toNestedMap(doc), "tool", "poetry");
        List<Map<?, ?>> tables = new ArrayList<>();
        for (String table : Arrays.asList("dependencies", "dev-dependencies")) {
            if (scope == null || scope.equals("tool.poetry." + table)) {
                tables.add(table(poetry, table));
            }
        }
        if (scope == null || POETRY_GROUP.equals(scope)) {
            for (Object group : table(poetry, "group").keySet()) {
                if (groupName == null || groupName.equals(group)) {
                    tables.add(table(poetry, "group", (String) group, "dependencies"));
                }
            }
        }
        Set<String> names = new HashSet<>();
        for (Map<?, ?> table : tables) {
            for (Object name : table.keySet()) {
                if (!"python".equals(name)) {
                    names.add(Pep508Requirement.canonicalize((String) name));
                }
            }
        }
        return names;
    }

    private static Map<?, ?> table(Map<?, ?> root, String... path) {
        Map<?, ?> table = root;
        for (String key : path) {
            Object value = table.get(key);
            if (!(value instanceof Map)) {
                return emptyMap();
            }
            table = (Map<?, ?>) value;
        }
        return table;
    }

    /**
     * @param constraint what to declare in PEP 440 form, or empty for any version
     * @param caret      write a lower bound with {@code ^} where the table does, as {@code poetry add} does
     */
    Toml.Document add(String packageName, String constraint, String scope, @Nullable String groupName, boolean caret) {
        List<String> declared = new ArrayList<>();
        new PythonDependency.Matcher().scope(scope).groupName(groupName).lower(doc).forEach(dependency -> {
            if (dependency.getDeclaredVersion() != null && !"*".equals(dependency.getDeclaredVersion())) {
                declared.add(dependency.getDeclaredVersion());
            }
        });
        boolean carets = 2 * declared.stream().filter(version -> version.startsWith("^")).count() >= declared.size();
        String version = constraint.isEmpty() ? "*" : caret && carets ? PythonDependency.inStyleOf("^", constraint) : constraint;

        List<TomlValue> values = new ArrayList<>(doc.getValues());
        for (int i = 0; i < values.size(); i++) {
            if (!(values.get(i) instanceof Toml.Table) || !isTable((Toml.Table) values.get(i), scope, groupName)) {
                continue;
            }
            Toml.Table table = (Toml.Table) values.get(i);
            List<Toml> entries = table.getValues();
            boolean last = i == values.size() - 1;
            Space next = last ? doc.getEof() : values.get(i + 1).getPrefix();
            // a comment at the end of the line belongs to the entry already there
            Space lineEnd = lineEnd(next);
            Space entryPrefix = concatenate(lineEnd, Space.format(lineBreak(entries, next) +
                                                                  (entries.isEmpty() ? "" : entries.get(entries.size() - 1).getPrefix().getIndent())));
            Toml.KeyValue entry = new Toml.KeyValue(randomId(), entryPrefix, EMPTY,
                    new TomlRightPadded<>(new Toml.Identifier(randomId(), Space.EMPTY, EMPTY, PythonDependency.key(packageName), packageName),
                            Space.SINGLE_SPACE, EMPTY),
                    new Toml.Literal(randomId(), Space.SINGLE_SPACE, EMPTY, TomlType.Primitive.String,
                            PythonDependency.quote(version), version));
            values.set(i, table.withValues(concat(entries, entry)));
            return withPrefixAt(doc.withValues(values), i + 1, afterLineEnd(next));
        }
        return doc;
    }

    private static boolean isTable(Toml.Table table, String scope, @Nullable String groupName) {
        if (table.getName() == null) {
            return false;
        }
        List<String> path = PyprojectData.splitKey(table.getName().getSource());
        return POETRY_GROUP.equals(scope) ? path.equals(Arrays.asList("tool", "poetry", "group", groupName, "dependencies")) :
                scope.equals(String.join(".", path));
    }

    private static String lineBreak(List<Toml> entries, Space next) {
        String whitespace = entries.isEmpty() ? next.getWhitespace() : entries.get(entries.size() - 1).getPrefix().getLastWhitespace();
        return whitespace.contains("\r\n") ? "\r\n" : "\n";
    }

    /**
     * Remove the declarations that {@code removed} picks. A comment on its line goes with one, and any above it stays,
     * as {@code poetry remove} has it.
     */
    Toml.Document remove(PythonDependency.Matcher declaration, Predicate<PythonDependency> removed) {
        Cursor cursor = new Cursor(new Cursor(null, Cursor.ROOT_VALUE), doc);
        List<TomlValue> values = new ArrayList<>();
        boolean changed = false;
        // the whitespace and comments before an entry just removed
        Space carried = null;
        for (TomlValue value : doc.getValues()) {
            TomlValue v = carried == null ? value : value.withPrefix(withoutEntry(carried, value.getPrefix()));
            carried = null;
            if (v instanceof Toml.Table) {
                Toml.Table table = (Toml.Table) v;
                if (isRemoved(new Cursor(cursor, table), declaration, removed)) {
                    carried = table.getPrefix();
                    changed = true;
                    continue;
                }
                List<TomlRightPadded<Toml>> kept = new ArrayList<>();
                for (TomlRightPadded<Toml> padded : table.getPadding().getValues()) {
                    Space before = carried;
                    TomlRightPadded<Toml> entry = before == null ? padded :
                            padded.map(e -> e.withPrefix(withoutEntry(before, e.getPrefix())));
                    carried = null;
                    if (isRemoved(new Cursor(new Cursor(cursor, table), entry.getElement()), declaration, removed)) {
                        carried = entry.getElement().getPrefix();
                        changed = true;
                    } else {
                        kept.add(entry);
                    }
                }
                if (kept.size() < table.getValues().size()) {
                    v = table.getPadding().withValues(kept);
                }
            }
            values.add(v);
        }
        return !changed ? doc : doc.withValues(values)
                .withEof(carried == null ? doc.getEof() : withoutEntry(carried, doc.getEof()));
    }

    private static boolean isRemoved(Cursor entry, PythonDependency.Matcher declaration, Predicate<PythonDependency> removed) {
        return declaration.get(entry).filter(PythonDependency::isPoetry).filter(removed).isPresent();
    }

    /**
     * Whether this is a name in a {@code [tool.poetry.extras]} array, which lists packages of the main dependencies.
     */
    static boolean isInExtra(Cursor name) {
        List<String> path = PythonDependency.Matcher.path(name);
        return path.size() == 4 && "tool.poetry.extras".equals(String.join(".", path.subList(0, 3))) &&
               name.getValue() instanceof Toml.Literal && ((Toml.Literal) name.getValue()).getValue() instanceof String;
    }

    private static Toml.Document withPrefixAt(Toml.Document doc, int index, Space prefix) {
        return index == doc.getValues().size() ? doc.withEof(prefix) :
                doc.withValues(mapAt(doc.getValues(), index, value -> value.withPrefix(prefix)));
    }

    private static List<TomlValue> mapAt(List<TomlValue> values, int index, UnaryOperator<TomlValue> change) {
        return map(values, (i, value) -> i == index ? change.apply(value) : value);
    }

    /**
     * The comment that ends the line before {@code next}.
     */
    private static Space lineEnd(Space next) {
        return next.getComments().isEmpty() || next.getWhitespace().contains("\n") ? Space.EMPTY :
                Space.build(next.getWhitespace(), singletonList(next.getComments().get(0).withSuffix("")));
    }

    private static Space afterLineEnd(Space next) {
        return lineEnd(next).isEmpty() ? next : Space.build(next.getComments().get(0).getSuffix(),
                new ArrayList<>(next.getComments().subList(1, next.getComments().size())));
    }

    private static Space concatenate(Space first, Space second) {
        if (first.getComments().isEmpty()) {
            return Space.build(first.getWhitespace() + second.getWhitespace(), second.getComments());
        }
        List<Comment> comments = new ArrayList<>(first.getComments());
        Comment last = comments.remove(comments.size() - 1);
        comments.add(last.withSuffix(last.getSuffix() + second.getWhitespace()));
        comments.addAll(second.getComments());
        return Space.build(first.getWhitespace(), comments);
    }

    /**
     * What comes between the entries before and after a removed one.
     */
    private static Space withoutEntry(Space before, Space after) {
        Space next = afterLineEnd(after);
        String gap = lines(before.getLastWhitespace()) > lines(next.getWhitespace()) ? before.getLastWhitespace() : next.getWhitespace();
        if (before.getComments().isEmpty()) {
            return Space.build(gap, next.getComments());
        }
        List<Comment> comments = new ArrayList<>(before.getComments());
        comments.add(comments.remove(comments.size() - 1).withSuffix(""));
        return concatenate(Space.build(before.getWhitespace(), comments), Space.build(gap, next.getComments()));
    }

    private static long lines(String whitespace) {
        return whitespace.chars().filter(c -> c == '\n').count();
    }
}
