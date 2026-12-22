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
package org.openrewrite.python.internal.uvlock;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.internal.LockFileRegeneration.Kind;
import org.openrewrite.python.internal.LockFileRegeneration.Reason;
import org.openrewrite.python.internal.index.UvIndexDiscovery;
import org.openrewrite.python.internal.index.UvIndexSettings;
import org.openrewrite.python.internal.pep508.Pep508Requirement;
import org.openrewrite.toml.tree.Toml;

import java.util.*;

import static java.util.Collections.*;

/**
 * What the uv engine reads from a pyproject.toml. Declarations keep their written PEP 508 text, because uv records
 * the root's requirements from every declaration whenever the lock changes.
 */
@Value
public class UvProjection {

    /**
     * Null when the manifest has no {@code [project]} table.
     */
    @Nullable
    Project project;

    /**
     * Each {@code [dependency-groups]} group by its normalized name, with {@code include-group}s expanded.
     */
    Map<String, List<String>> dependencyGroups;

    boolean buildSystem;

    /**
     * Null when the manifest's {@code [tool.uv]} sets none of these.
     */
    @Nullable
    Uv uv;

    UvIndexSettings indexSettings;

    /**
     * Normalized package name to the indexes {@code [tool.uv.sources]} pins it to.
     */
    Map<String, List<String>> sourceIndexPins;

    /**
     * Normalized names of packages {@code [tool.uv.sources]} takes from git, a path, a workspace or a URL.
     */
    Set<String> nonRegistrySources;

    @Value
    public static class Project {
        @Nullable
        String name;

        @Nullable
        String version;

        @Nullable
        String requiresPython;

        List<String> dependencies;

        /**
         * Each extra by its name as written.
         */
        Map<String, List<String>> optionalDependencies;
    }

    @Value
    public static class Uv {
        private static final Uv UNSET = new Uv(null, null, emptyList(), emptyList(), null, false, false, null);

        /**
         * {@code package}, or null when unset or not a boolean.
         */
        @Nullable
        Boolean packaged;

        /**
         * The legacy dev group, or null when not declared.
         */
        @Nullable
        List<String> devDependencies;

        List<String> constraintDependencies;
        List<String> overrideDependencies;

        @Nullable
        List<String> environments;

        boolean requiredEnvironments;

        /**
         * True for {@code default-groups = "all"}.
         */
        boolean allDefaultGroups;

        /**
         * The listed default groups as written, or null when unset or {@code "all"}.
         */
        @Nullable
        List<String> defaultGroups;
    }

    /**
     * Fails as the engine does, with a malformed-manifest or resolution-required failure, when a section uv reads has
     * a shape the engine cannot read.
     */
    public static UvProjection of(Toml.Document pyproject) {
        // read in the order the engine used to, so a malformed manifest reports the same first failure
        Toml.Table uvTable = UvLockToml.findTable(pyproject, "tool.uv");
        List<String> constraints = uvTable == null ? emptyList() : UvLockToml.stringArray(uvTable, "constraint-dependencies");
        List<String> overrides = uvTable == null ? emptyList() : UvLockToml.stringArray(uvTable, "override-dependencies");

        Toml.Table projectTable = UvLockToml.findTable(pyproject, "project");
        Project project = null;
        Map<String, List<String>> dependencyGroups = emptyMap();
        Uv uv = null;
        // without [project] the engine refuses the manifest, so nothing else is read
        if (projectTable != null) {
            project = new Project(
                    UvLockToml.literalString(projectTable, "name"),
                    UvLockToml.literalString(projectTable, "version"),
                    UvLockToml.literalString(projectTable, "requires-python"),
                    UvLockToml.stringArray(projectTable, "dependencies"),
                    optionalDependencies(pyproject));
            Toml.Table groups = UvLockToml.findTable(pyproject, "dependency-groups");
            if (groups != null) {
                dependencyGroups = unmodifiableMap(UvLockToml.dependencyGroups(groups));
            }
            if (uvTable != null) {
                List<String> devDependencies = UvLockToml.hasKey(uvTable, "dev-dependencies") ?
                        UvLockToml.stringArray(uvTable, "dev-dependencies") : null;
                List<String> environments = environments(uvTable);
                boolean allDefaultGroups = "all".equals(UvLockToml.literalString(uvTable, "default-groups"));
                List<String> defaultGroups = UvLockToml.hasKey(uvTable, "default-groups") && !allDefaultGroups ?
                        UvLockToml.stringArray(uvTable, "default-groups") : null;
                uv = new Uv(UvLockToml.literalBoolean(uvTable, "package"), devDependencies, constraints, overrides,
                        environments, UvLockToml.hasKey(uvTable, "required-environments"), allDefaultGroups, defaultGroups);
            }
        } else if (uvTable != null) {
            uv = new Uv(null, null, constraints, overrides, null, false, false, null);
        }

        return new UvProjection(project, dependencyGroups,
                UvLockToml.findTable(pyproject, "build-system") != null,
                // so that a [tool.uv] with none of these equals the one that [tool.uv.sources] alone implies
                Uv.UNSET.equals(uv) ? null : uv,
                UvIndexSettings.of(pyproject, "tool.uv"),
                unmodifiableMap(UvIndexDiscovery.sourceIndexPins(pyproject)),
                unmodifiableSet(nonRegistrySources(pyproject)));
    }

    private static @Nullable List<String> environments(Toml.Table uv) {
        if (!UvLockToml.hasKey(uv, "environments")) {
            return null;
        }
        String single = UvLockToml.literalString(uv, "environments");
        return single != null ? singletonList(single) : UvLockToml.stringArray(uv, "environments");
    }

    private static Map<String, List<String>> optionalDependencies(Toml.Document pyproject) {
        Toml.Table optional = UvLockToml.findTable(pyproject, "project.optional-dependencies");
        if (optional == null) {
            return emptyMap();
        }
        Map<String, List<String>> extras = new LinkedHashMap<>();
        for (Toml value : optional.getValues()) {
            if (!(value instanceof Toml.KeyValue)) {
                continue;
            }
            Toml.KeyValue kv = (Toml.KeyValue) value;
            String extra = UvLockToml.keyName(kv);
            if (extra == null || !(kv.getValue() instanceof Toml.Array)) {
                throw new EngineFailure(Kind.PM_REJECTS, Reason.MALFORMED_MANIFEST, null,
                        "Unreadable [project.optional-dependencies] entry");
            }
            extras.put(extra, UvLockToml.stringArrayValues((Toml.Array) kv.getValue(), "optional-dependencies"));
        }
        return unmodifiableMap(extras);
    }

    private static Set<String> nonRegistrySources(Toml.Document pyproject) {
        Set<String> nonRegistry = new HashSet<>();
        Toml.Table sources = UvLockToml.findTable(pyproject, "tool.uv.sources");
        for (Toml sourceValue : sources != null ? sources.getValues() : Collections.<Toml>emptyList()) {
            if (sourceValue instanceof Toml.KeyValue) {
                Toml.KeyValue kv = (Toml.KeyValue) sourceValue;
                String pkg = UvLockToml.keyName(kv);
                if (pkg != null && !UvLockToml.hasIndexKey(kv.getValue())) {
                    nonRegistry.add(Pep508Requirement.canonicalize(pkg));
                }
            }
        }
        for (org.openrewrite.toml.tree.TomlValue value : pyproject.getValues()) {
            if (!(value instanceof Toml.Table)) {
                continue;
            }
            String name = UvLockToml.tableName((Toml.Table) value);
            if (name != null && name.startsWith("tool.uv.sources.") &&
                UvLockToml.literalString((Toml.Table) value, "index") == null) {
                nonRegistry.add(Pep508Requirement.canonicalize(UvLockToml.unquote(name.substring("tool.uv.sources.".length()))));
            }
        }
        return nonRegistry;
    }
}
