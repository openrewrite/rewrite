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
package org.openrewrite.python.internal;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.internal.pipfilelock.PipfileProjection;
import org.openrewrite.python.marker.PythonResolutionResult.PackageManager;
import org.openrewrite.toml.tree.Toml;

import java.nio.file.Path;
import java.util.*;

import static java.util.Objects.requireNonNull;

/**
 * The parsed values of a pyproject.toml or Pipfile that a dependency edit or a lock engine reads. The dependency
 * recipes keep this between files in place of the manifest's text or tree.
 */
@Value
@AllArgsConstructor(access = AccessLevel.PRIVATE)
class ManifestFacts {
    private static final List<String> PROJECT_KEYS =
            Arrays.asList("name", "version", "requires-python", "dependencies", "optional-dependencies");
    private static final List<String> TOOLS = Arrays.asList("uv", "poetry", "pdm");
    // what a lock follows, by package manager: Poetry and PDM hash these, and uv records them or resolves by them
    private static final List<String> POETRY_LOCKED =
            Arrays.asList("dependencies", "source", "extras", "dev-dependencies", "group");
    private static final List<String> PDM_LOCKED = Arrays.asList("source", "dev-dependencies", "resolution");
    private static final List<String> UV_LOCKED = Arrays.asList("package", "dev-dependencies", "dependency-groups", "sources",
            "workspace", "constraint-dependencies", "override-dependencies", "exclude-dependencies", "build-constraint-dependencies",
            "environments", "required-environments", "conflicts", "dependency-metadata", "index", "index-url",
            "extra-index-url", "find-links", "no-index", "no-sources", "index-strategy", "resolution", "prerelease",
            "fork-strategy", "exclude-newer", "exclude-newer-package");
    private static final Set<String> ARRAYS_OF_TABLES =
            new HashSet<>(Arrays.asList("source", "tool.uv.index", "tool.poetry.source", "tool.pdm.source"));
    private static final Set<String> TABLES_OF_ENTRIES =
            new HashSet<>(Arrays.asList("dependencies", "dev-dependencies", "sources"));

    Path path;
    PackageManager packageManager;
    Map<String, ManifestValue> values;
    LockInputs<?> inputs;

    static ManifestFacts of(Toml.Document manifest, PackageManager packageManager, LockFileRegeneration regeneration) {
        return new ManifestFacts(manifest.getSourcePath(), packageManager,
                packageManager == PackageManager.Pipenv ? pipfile(PipfileProjection.of(manifest)) : pyproject(manifest),
                regeneration.inputs(manifest));
    }

    /**
     * The same pyproject.toml, with the inputs {@code packageManager} locks from.
     */
    ManifestFacts withPackageManager(PackageManager packageManager) {
        LockFileRegeneration regeneration = requireNonNull(LockFileRegeneration.forPackageManager(packageManager));
        return new ManifestFacts(path, packageManager, values, regeneration.inputs(requireNonNull(toDocument())));
    }

    /**
     * The values that the package manager's lock follows. An edit of any other leaves the lock as it is.
     */
    Map<String, ManifestValue> lockedValues() {
        if (packageManager == PackageManager.Pipenv) {
            return values;
        }
        boolean uv = packageManager == PackageManager.Uv;
        Map<String, ManifestValue> locked = new HashMap<>();
        for (Map.Entry<String, ManifestValue> value : entriesOf(values.get("project")).entrySet()) {
            // of these only uv.lock records a name and a version
            if (uv || !"name".equals(value.getKey()) && !"version".equals(value.getKey())) {
                locked.put("project." + value.getKey(), value.getValue());
            }
        }
        if (values.containsKey("dependency-groups")) {
            locked.put("dependency-groups", values.get("dependency-groups"));
        }
        if (uv && values.containsKey("build-system")) {
            // uv.lock tells only whether the project is built
            locked.put("build-system", ManifestValue.of(true));
        }
        String tool = uv ? "uv" : packageManager == PackageManager.Poetry ? "poetry" : "pdm";
        List<String> keys = uv ? UV_LOCKED : packageManager == PackageManager.Poetry ? POETRY_LOCKED : PDM_LOCKED;
        for (Map.Entry<String, ManifestValue> value : entriesOf(entriesOf(values.get("tool")).get(tool)).entrySet()) {
            if (keys.contains(value.getKey())) {
                locked.put("tool." + value.getKey(), value.getValue());
            }
        }
        return locked;
    }

    private static Map<String, ManifestValue> entriesOf(@Nullable ManifestValue table) {
        return table instanceof ManifestValue.Table ? ((ManifestValue.Table) table).getEntries() : Collections.emptyMap();
    }

    private static Map<String, ManifestValue> pyproject(Toml.Document manifest) {
        Map<String, Object> root = PyprojectData.toNestedMap(manifest);
        Map<String, Object> kept = new LinkedHashMap<>();
        keep(root, "project", PROJECT_KEYS, kept);
        for (String table : Arrays.asList("dependency-groups", "build-system")) {
            if (root.containsKey(table)) {
                kept.put(table, root.get(table));
            }
        }
        keep(root, "tool", TOOLS, kept);
        return entries(kept);
    }

    private static void keep(Map<String, Object> root, String table, List<String> keys, Map<String, Object> kept) {
        if (root.get(table) instanceof Map) {
            Map<String, Object> body = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) root.get(table)).entrySet()) {
                if (keys.contains((String) entry.getKey())) {
                    body.put((String) entry.getKey(), entry.getValue());
                }
            }
            kept.put(table, body);
        }
    }

    private static Map<String, ManifestValue> pipfile(PipfileProjection pipfile) {
        Map<String, Object> root = new LinkedHashMap<>();
        List<Object> sources = new ArrayList<>();
        for (ManifestValue.Table source : pipfile.getSources()) {
            sources.add(source.toJava());
        }
        root.put("source", sources);
        if (pipfile.getRequires() != null) {
            root.put("requires", ManifestValue.toJava(pipfile.getRequires()));
        }
        for (Map.Entry<String, Map<String, ManifestValue>> category : pipfile.getCategories().entrySet()) {
            root.put(category.getKey(), ManifestValue.toJava(category.getValue()));
        }
        return entries(root);
    }

    private static Map<String, ManifestValue> entries(Map<String, Object> root) {
        return ((ManifestValue.Table) ManifestValue.of(root)).getEntries();
    }

    /**
     * A document holding these values, for a recipe to make its edit on before the manifest itself is in hand.
     */
    Toml.@Nullable Document toDocument() {
        StringBuilder toml = new StringBuilder();
        for (Map.Entry<String, ManifestValue> table : values.entrySet()) {
            printTable(toml, key(table.getKey()), table.getKey(), table.getValue());
        }
        return PyProjectHelper.parseToml(path, toml.toString());
    }

    private void printTable(StringBuilder toml, String header, String name, ManifestValue value) {
        if (value instanceof ManifestValue.Array) {
            for (ManifestValue element : ((ManifestValue.Array) value).getValues()) {
                toml.append("[[").append(header).append("]]\n");
                for (Map.Entry<String, ManifestValue> entry : ((ManifestValue.Table) element).getEntries().entrySet()) {
                    printEntry(toml, entry);
                }
            }
            return;
        }
        Map<String, ManifestValue> tables = new LinkedHashMap<>();
        toml.append('[').append(header).append("]\n");
        for (Map.Entry<String, ManifestValue> entry : ((ManifestValue.Table) value).getEntries().entrySet()) {
            boolean ownTable = entry.getValue() instanceof ManifestValue.Table &&
                               packageManager != PackageManager.Pipenv && !TABLES_OF_ENTRIES.contains(name);
            if (ownTable || isArrayOfTables(header + "." + entry.getKey(), entry.getValue())) {
                tables.put(entry.getKey(), entry.getValue());
            } else {
                printEntry(toml, entry);
            }
        }
        for (Map.Entry<String, ManifestValue> table : tables.entrySet()) {
            printTable(toml, header + "." + key(table.getKey()), table.getKey(), table.getValue());
        }
    }

    private static boolean isArrayOfTables(String path, ManifestValue value) {
        return value instanceof ManifestValue.Array && ARRAYS_OF_TABLES.contains(path) &&
               ((ManifestValue.Array) value).getValues().stream().allMatch(ManifestValue.Table.class::isInstance);
    }

    private static void printEntry(StringBuilder toml, Map.Entry<String, ManifestValue> entry) {
        toml.append(key(entry.getKey())).append(" = ");
        printValue(toml, entry.getValue());
        toml.append('\n');
    }

    private static void printValue(StringBuilder toml, ManifestValue value) {
        if (value instanceof ManifestValue.Array) {
            String separator = "[";
            for (ManifestValue element : ((ManifestValue.Array) value).getValues()) {
                toml.append(separator);
                printValue(toml, element);
                separator = ", ";
            }
            toml.append("[".equals(separator) ? "[]" : "]");
        } else if (value instanceof ManifestValue.Table) {
            String separator = "{ ";
            for (Map.Entry<String, ManifestValue> entry : ((ManifestValue.Table) value).getEntries().entrySet()) {
                toml.append(separator).append(key(entry.getKey())).append(" = ");
                printValue(toml, entry.getValue());
                separator = ", ";
            }
            toml.append("{ ".equals(separator) ? "{}" : " }");
        } else {
            Object literal = value.toJava();
            toml.append(literal instanceof String ? quote((String) literal) : String.valueOf(literal));
        }
    }

    private static String key(String key) {
        return key.matches("[A-Za-z0-9_-]+") ? key : quote(key);
    }

    private static String quote(String value) {
        StringBuilder quoted = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                quoted.append('\\').append(c);
            } else if (c < 0x20 || c == 0x7f) {
                quoted.append(String.format("\\u%04x", (int) c));
            } else {
                quoted.append(c);
            }
        }
        return quoted.append('"').toString();
    }
}
