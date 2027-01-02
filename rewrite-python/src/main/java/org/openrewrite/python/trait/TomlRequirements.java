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

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.toml.TomlIsoVisitor;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.internal.TomlPrinter;
import org.openrewrite.toml.tree.Space;
import org.openrewrite.toml.tree.Toml;
import org.openrewrite.toml.tree.TomlRightPadded;
import org.openrewrite.toml.tree.TomlValue;

import java.util.*;

import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.marker.Markers.EMPTY;

/**
 * Makes a {@link RequirementEdit} in the arrays and tables of a pyproject.toml or Pipfile that declare dependencies.
 */
final class TomlRequirements {
    /**
     * These limit versions, and declare no dependency.
     */
    private static final Set<String> CONSTRAINTS = new HashSet<>(Arrays.asList("tool.uv.constraint-dependencies",
            "tool.uv.override-dependencies", "tool.uv.exclude-dependencies", "tool.uv.build-constraint-dependencies"));

    private TomlRequirements() {
    }

    static boolean list(Toml.Document doc, String packageName) {
        return new PythonDependency.Matcher().packageName(packageName).lower(doc)
                .anyMatch(dependency -> !CONSTRAINTS.contains(dependency.getScope()));
    }

    static Toml.Document inArrays(Toml.Document doc, RequirementEdit edit) {
        return (Toml.Document) new TomlIsoVisitor<Integer>() {
            @Override
            public Toml.Array visitArray(Toml.Array array, Integer p) {
                Toml.Array a = super.visitArray(array, p);
                boolean declares = a.getValues().stream().anyMatch(element -> new PythonDependency.Matcher()
                        .packageName(edit.getPackageName()).get(element, getCursor())
                        .filter(dependency -> !CONSTRAINTS.contains(dependency.getScope())).isPresent());
                return declares ? edited(a, edit) : a;
            }
        }.visitNonNull(doc, 0);
    }

    private static Toml.Array edited(Toml.Array array, RequirementEdit edit) {
        List<TomlRightPadded<Toml>> values = new ArrayList<>(array.getPadding().getValues());
        List<@Nullable String> requirements = new ArrayList<>();
        for (TomlRightPadded<Toml> value : values) {
            Toml element = value.getElement();
            requirements.add(element instanceof Toml.Literal && ((Toml.Literal) element).getValue() instanceof String ?
                    (String) ((Toml.Literal) element).getValue() : null);
        }
        List<List<String>> edited = edit.applyTo(requirements);
        boolean changed = false;
        for (int i = values.size() - 1; i >= 0; i--) {
            String requirement = requirements.get(i);
            List<String> becomes = edited.get(i);
            if (requirement == null || becomes.equals(singletonList(requirement)) ||
                !RequirementEdit.isPlainString(((Toml.Literal) values.get(i).getElement()).getSource())) {
                continue;
            }
            changed = true;
            if (becomes.isEmpty()) {
                remove(values, i);
                continue;
            }
            Toml.Literal literal = (Toml.Literal) values.get(i).getElement();
            if (!becomes.get(0).equals(requirement)) {
                values.set(i, values.get(i).withElement(withValue(literal, becomes.get(0))));
            }
            if (becomes.size() > 1) {
                insertAfter(values, i, withValue(literal, becomes.get(1)).withId(randomId()));
            }
        }
        return changed ? array.getPadding().withValues(values) : array;
    }

    private static Toml.Literal withValue(Toml.Literal literal, String value) {
        String source = RequirementEdit.quoted(value, literal.getSource().charAt(0));
        return literal.withSource(source).withValue(source.substring(1, source.length() - 1));
    }

    private static void remove(List<TomlRightPadded<Toml>> values, int i) {
        TomlRightPadded<Toml> removed = values.remove(i);
        Space before = removed.getElement().getPrefix();
        if (i < values.size()) {
            TomlRightPadded<Toml> next = values.get(i);
            // the comment that ends the removed one's line goes with it
            Space after = PoetryTables.afterLineEnd(next.getElement().getPrefix());
            Space prefix = i > 0 ? PoetryTables.concatenate(PoetryTables.lineEnd(before), after) :
                    after.getComments().isEmpty() ? before : after;
            values.set(i, next.withElement(next.getElement().withPrefix(prefix)));
        } else if (i > 0) {
            values.set(i - 1, values.get(i - 1).withMarkers(removed.getMarkers())
                    .withAfter(PoetryTables.concatenate(PoetryTables.lineEnd(before), PoetryTables.afterLineEnd(removed.getAfter()))));
        }
    }

    private static void insertAfter(List<TomlRightPadded<Toml>> values, int i, Toml.Literal added) {
        TomlRightPadded<Toml> old = values.get(i);
        Space prefix = old.getElement().getPrefix();
        String whitespace = prefix.getComments().isEmpty() ? prefix.getWhitespace() : prefix.getLastWhitespace();
        Space own = Space.format(whitespace.isEmpty() ? " " : whitespace);
        if (i == values.size() - 1) {
            Space after = old.getAfter();
            values.set(i, old.withAfter(Space.EMPTY));
            values.add(new TomlRightPadded<>(added.withPrefix(PoetryTables.concatenate(PoetryTables.lineEnd(after), own)),
                    PoetryTables.afterLineEnd(after), old.getMarkers()));
        } else {
            TomlRightPadded<Toml> next = values.get(i + 1);
            Space after = next.getElement().getPrefix();
            values.set(i + 1, next.withElement(next.getElement().withPrefix(PoetryTables.afterLineEnd(after))));
            values.add(i + 1, new TomlRightPadded<>(added.withPrefix(
                    PoetryTables.concatenate(PoetryTables.lineEnd(after), own)), Space.EMPTY, EMPTY));
        }
    }

    /**
     * Any edit but a removal, in the tables that have an entry for each package.
     *
     * @param pythonKey    the key of an entry that limits it to some Pythons
     * @param pythonLimits what that key says for Pythons before {@link RequirementEdit#getBelowPython()}
     */
    static Toml.Document inTables(Toml.Document doc, RequirementEdit edit, String pythonKey, String pythonLimits) {
        PythonDependency.Matcher declaration = new PythonDependency.Matcher().packageName(edit.getPackageName());
        Cursor cursor = new Cursor(new Cursor(null, Cursor.ROOT_VALUE), doc);
        Toml.Document d = doc;
        for (int i = 0; i < d.getValues().size(); i++) {
            TomlValue value = d.getValues().get(i);
            if (!(value instanceof Toml.Table)) {
                continue;
            }
            Toml.Table table = (Toml.Table) value;
            if (edit.isReplacement() && declaration.get(new Cursor(cursor, table)).isPresent()) {
                PythonDependency own = declaration.require(new Cursor(cursor, table));
                d = withValue(d, i, (TomlValue) own.withDeclaredName(edit.getNewPackageName())
                        .withDeclaredVersion(edit.getTableVersion()).getTree());
                continue;
            }
            for (int j = 0; j < table.getValues().size(); j++) {
                Toml entry = table.getValues().get(j);
                if (!(entry instanceof Toml.KeyValue) || !declaration.get(entry, new Cursor(cursor, table)).isPresent()) {
                    continue;
                }
                Toml.KeyValue kv = (Toml.KeyValue) entry;
                if (!edit.isAddition()) {
                    Toml.KeyValue edited = edit.isReplacement() ?
                            keyValue(edit.getNewPackageName(), replaced(kv.getValue(), edit, pythonKey, pythonLimits)) :
                            limited(kv, edit, pythonKey, pythonLimits);
                    int at = j;
                    d = withValue(d, i, table.withValues(ListUtils.map(table.getValues(), (index, e) ->
                            index == at ? edited.withPrefix(kv.getPrefix()) : e)));
                } else if (table.getValues().stream().noneMatch(e -> e instanceof Toml.KeyValue &&
                        RequirementEdit.declares(String.valueOf(PyProjectHelper.extractKeyName((Toml.KeyValue) e)), edit.getNewPackageName()))) {
                    d = insertAfter(d, i, j, keyValue(edit.getNewPackageName(), entryValue(new ArrayList<>(), edit, pythonKey, pythonLimits)));
                }
                break;
            }
        }
        return d;
    }

    private static Toml.Document withValue(Toml.Document doc, int index, TomlValue value) {
        return doc.withValues(ListUtils.map(doc.getValues(), (i, v) -> i == index ? value : v));
    }

    private static Toml.Document insertAfter(Toml.Document doc, int tableIndex, int index, Toml.KeyValue added) {
        Toml.Table table = (Toml.Table) doc.getValues().get(tableIndex);
        List<Toml> entries = new ArrayList<>(table.getValues());
        boolean last = index == entries.size() - 1;
        Space next = !last ? entries.get(index + 1).getPrefix() :
                tableIndex == doc.getValues().size() - 1 ? doc.getEof() : doc.getValues().get(tableIndex + 1).getPrefix();
        String whitespace = entries.get(index).getPrefix().getLastWhitespace();
        int lineStart = whitespace.lastIndexOf('\n');
        Space own = Space.format((whitespace.contains("\r\n") ? "\r\n" : "\n") + whitespace.substring(lineStart + 1));
        entries.add(index + 1, added.withPrefix(PoetryTables.concatenate(PoetryTables.lineEnd(next), own)));
        if (!last) {
            entries.set(index + 2, entries.get(index + 2).withPrefix(PoetryTables.afterLineEnd(next)));
        }
        Toml.Document d = withValue(doc, tableIndex, table.withValues(entries));
        return last ? PoetryTables.withPrefixAt(d, tableIndex + 1, PoetryTables.afterLineEnd(next)) : d;
    }

    /**
     * An entry's value for the new package: its version, and the Pythons and platforms the old one was for.
     */
    private static String replaced(Toml value, RequirementEdit edit, String pythonKey, String pythonLimits) {
        List<Toml> kept = !(value instanceof Toml.Table) ? new ArrayList<>() : ((Toml.Table) value).getValues().stream()
                .filter(entry -> entry instanceof Toml.KeyValue && PythonDependency.isCondition(PyProjectHelper.extractKeyName((Toml.KeyValue) entry)))
                .collect(toList());
        return entryValue(kept, edit, pythonKey, pythonLimits);
    }

    private static String entryValue(List<Toml> conditions, RequirementEdit edit, String pythonKey, String pythonLimits) {
        List<String> entries = conditions.stream().map(TomlRequirements::print).collect(toList());
        if (edit.getBelowPython() != null && conditions.stream().noneMatch(condition -> hasKey(condition, pythonKey))) {
            entries.add(pythonKey + " = \"" + pythonLimits + "\"");
        }
        String version = "\"" + edit.getTableVersion() + "\"";
        return entries.isEmpty() ? version : "{ version = " + version + ", " + String.join(", ", entries) + " }";
    }

    private static boolean hasKey(Toml entry, String key) {
        return entry instanceof Toml.KeyValue && key.equals(PyProjectHelper.extractKeyName((Toml.KeyValue) entry));
    }

    private static Toml.KeyValue limited(Toml.KeyValue kv, RequirementEdit edit, String pythonKey, String pythonLimits) {
        Toml value = kv.getValue();
        String limit = pythonKey + " = \"" + pythonLimits + "\"";
        if (value instanceof Toml.Literal) {
            return kv.withValue(value("{ version = " + ((Toml.Literal) value).getSource() + ", " + limit + " }").withPrefix(value.getPrefix()));
        }
        // two limits on the Python can't always be said as one
        if (!(value instanceof Toml.Table) || ((Toml.Table) value).getValues().stream().anyMatch(entry -> hasKey(entry, pythonKey))) {
            return kv;
        }
        String table = print(value);
        return kv.withValue(value(table.substring(0, table.lastIndexOf('}')).replaceAll("\\s+$", "") + ", " + limit + " }")
                .withPrefix(value.getPrefix()));
    }

    private static String print(Toml tree) {
        PrintOutputCapture<Integer> printed = new PrintOutputCapture<>(0);
        new TomlPrinter<Integer>().visit((Tree) tree.withPrefix(Space.EMPTY), printed);
        return printed.getOut();
    }

    private static Toml value(String source) {
        return keyValue("value", source).getValue();
    }

    private static Toml.KeyValue keyValue(String name, String value) {
        Toml.Document parsed = requireNonNull((Toml.Document) new TomlParser().parse(PythonDependency.key(name) + " = " + value)
                .findFirst().orElse(null));
        return (Toml.KeyValue) parsed.getValues().get(0);
    }
}
