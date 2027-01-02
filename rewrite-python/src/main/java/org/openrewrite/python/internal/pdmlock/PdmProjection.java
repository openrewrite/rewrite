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
package org.openrewrite.python.internal.pdmlock;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.internal.ManifestValue;
import org.openrewrite.python.internal.PyprojectData;
import org.openrewrite.python.internal.pep508.Pep508Requirement;
import org.openrewrite.toml.tree.Toml;

import java.util.*;

import static org.openrewrite.python.internal.ManifestValue.*;

/**
 * The parts of a pyproject.toml that PDM hashes into {@code content_hash}, and the project's name, which are all the
 * lock engine reads.
 * A section is null when the manifest does not have it.
 */
@Value
public class PdmProjection {

    // [project]
    @Nullable
    String name;

    @Nullable
    String requiresPython;

    @Nullable
    List<ManifestValue> dependencies;

    @Nullable
    Map<String, List<ManifestValue>> optionalDependencies;

    // [dependency-groups], PEP 735: requirements and include-group tables
    Map<String, List<ManifestValue>> dependencyGroups;

    // [tool.pdm]
    @Nullable
    List<ManifestValue> sources;

    Map<String, List<ManifestValue>> devDependencies;

    @Nullable
    Map<String, ManifestValue> resolution;

    /**
     * @throws IllegalArgumentException when a section PDM reads has the wrong shape
     */
    public static PdmProjection of(Toml.Document pyproject) {
        return of(PyprojectData.toNestedMap(pyproject));
    }

    /**
     * @param root the pyproject as {@link PyprojectData#toNestedMap} reads it
     * @throws IllegalArgumentException when a section PDM reads has the wrong shape
     */
    private static PdmProjection of(Map<String, Object> root) {
        Map<String, ManifestValue> project = root.containsKey("project") ? table(root.get("project"), "project") : Collections.emptyMap();
        Map<String, ManifestValue> tool = root.containsKey("tool") ? table(root.get("tool"), "tool") : Collections.emptyMap();
        Map<String, ManifestValue> pdm = tool.containsKey("pdm") ?
                table(tool.get("pdm").toJava(), "tool.pdm") : Collections.emptyMap();
        return new PdmProjection(
                project.containsKey("name") ? project.get("name").asString() : null,
                project.containsKey("requires-python") ? string(project.get("requires-python").toJava(), "project.requires-python") : null,
                project.containsKey("dependencies") ? array(project.get("dependencies").toJava(), "project.dependencies") : null,
                project.containsKey("optional-dependencies") ?
                        tableOfArrays(project.get("optional-dependencies").toJava(), "project.optional-dependencies") : null,
                root.containsKey("dependency-groups") ?
                        tableOfArrays(root.get("dependency-groups"), "dependency-groups") : Collections.emptyMap(),
                pdm.containsKey("source") ? array(pdm.get("source").toJava(), "tool.pdm.source") : null,
                pdm.containsKey("dev-dependencies") ?
                        tableOfArrays(pdm.get("dev-dependencies").toJava(), "tool.pdm.dev-dependencies") : Collections.emptyMap(),
                pdm.containsKey("resolution") ? table(pdm.get("resolution").toJava(), "tool.pdm.resolution") : null);
    }

    /**
     * PDM's {@code dump_data}, the object {@code content_hash} is the SHA-256 of.
     */
    Map<String, Object> hashInput() {
        Map<String, Object> dumpData = new LinkedHashMap<>();
        dumpData.put("sources", sources != null ? ManifestValue.toJava(sources) : new ArrayList<>());
        dumpData.put("dependencies", dependencies != null ? ManifestValue.toJava(dependencies) : new ArrayList<>());
        dumpData.put("dev-dependencies", arraysToJava(mergedDevGroups()));
        dumpData.put("optional-dependencies", optionalDependencies != null ?
                arraysToJava(optionalDependencies) : new LinkedHashMap<>());
        dumpData.put("requires-python", requiresPython != null ? requiresPython : "");
        dumpData.put("resolution", resolution != null ? ManifestValue.toJava(resolution) : new LinkedHashMap<>());
        return dumpData;
    }

    /**
     * PDM's {@code dev_dependencies}: PEP 735 groups merged with {@code [tool.pdm.dev-dependencies]}, group names
     * PEP 503-normalized, tool groups appended to any same-named PEP 735 group.
     */
    public Map<String, List<ManifestValue>> mergedDevGroups() {
        Map<String, List<ManifestValue>> groups = new LinkedHashMap<>();
        for (Map.Entry<String, List<ManifestValue>> e : dependencyGroups.entrySet()) {
            groups.put(Pep508Requirement.canonicalize(e.getKey()), e.getValue());
        }
        for (Map.Entry<String, List<ManifestValue>> e : devDependencies.entrySet()) {
            String group = Pep508Requirement.canonicalize(e.getKey());
            List<ManifestValue> merged = new ArrayList<>();
            List<ManifestValue> existing = groups.get(group);
            if (existing != null) {
                merged.addAll(existing);
            }
            merged.addAll(e.getValue());
            groups.put(group, merged);
        }
        return groups;
    }
}
