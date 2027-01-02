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

import org.openrewrite.python.internal.poetrylock.PoetryLock;
import org.openrewrite.python.internal.poetrylock.PoetryLockDependency;
import org.openrewrite.python.internal.poetrylock.PoetryLockFormatException;
import org.openrewrite.python.internal.poetrylock.PoetryLockPackage;
import org.openrewrite.python.internal.poetrylock.PoetryLockReader;
import org.openrewrite.python.internal.poetrylock.PoetryLockSource;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.marker.PythonResolutionResult.ResolvedDependency;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static java.util.Collections.emptyList;

/**
 * Extracts resolved-dependency information from poetry.lock for overlay onto the
 * {@link PythonResolutionResult} marker. Python resolution is flat, so each package name maps to
 * exactly one {@link ResolvedDependency}; {@code [package.dependencies]} edges link the graph.
 */
public class PoetryLockParser {

    /**
     * Find and parse the poetry.lock beside (or above) the given pyproject directory.
     */
    public static List<ResolvedDependency> findAndParse(Path pyprojectDir, @Nullable Path boundary) {
        Path lockFile = UvLockParser.findLockFile(pyprojectDir, boundary, "poetry.lock");
        if (lockFile == null) {
            return emptyList();
        }
        try {
            return parse(new String(Files.readAllBytes(lockFile), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return emptyList();
        }
    }

    public static List<ResolvedDependency> parse(String content) {
        PoetryLock lock;
        try {
            lock = PoetryLockReader.parse(content);
        } catch (PoetryLockFormatException e) {
            return PythonResolutionLinker.buildGraph(packagesOfAnyLockVersion(content));
        }

        List<PythonResolutionLinker.UnlinkedPackage> packages = new ArrayList<>(lock.getPackages().size());
        for (PoetryLockPackage pkg : lock.getPackages()) {
            PoetryLockSource source = pkg.getSource();
            List<String> depNames = new ArrayList<>();
            if (pkg.getDependencies() != null) {
                for (PoetryLockDependency dep : pkg.getDependencies()) {
                    depNames.add(dep.getName());
                }
            }
            packages.add(new PythonResolutionLinker.UnlinkedPackage(
                    pkg.getName(), pkg.getVersion(),
                    source != null ? source.getUrl() : null, depNames));
        }
        return PythonResolutionLinker.buildGraph(packages);
    }

    /**
     * The packages of a lock that {@link PoetryLockReader} does not read, which is every lock Poetry wrote before
     * release 2.0. That reader takes only the lock-version the engine can write back. Resolution needs far less:
     * each package's name, version and source, and the names it depends on, which every lock-version writes alike.
     */
    private static List<PythonResolutionLinker.UnlinkedPackage> packagesOfAnyLockVersion(String content) {
        List<PythonResolutionLinker.UnlinkedPackage> packages = new ArrayList<>();
        String[] lines = content.replace("\r\n", "\n").split("\n", -1);
        int[] pos = {0};
        try {
            Map<String, Object> current = null;
            String source = null;
            List<String> dependencyNames = new ArrayList<>();
            while (skipToTableHeader(lines, pos)) {
                String header = lines[pos[0]++].trim();
                Map<String, Object> table = MachineTomlReader.readKeyValues(lines, pos);
                if ("[[package]]".equals(header)) {
                    addPackage(packages, current, source, dependencyNames);
                    current = table;
                    source = null;
                    dependencyNames = new ArrayList<>();
                } else if ("[package.dependencies]".equals(header)) {
                    dependencyNames.addAll(table.keySet());
                } else if ("[package.source]".equals(header) && table.get("url") instanceof String) {
                    source = (String) table.get("url");
                }
            }
            addPackage(packages, current, source, dependencyNames);
            return packages;
        } catch (MachineTomlException e) {
            return emptyList();
        }
    }

    /**
     * Whether a table follows. What stands between two tables, such as the rest of a table that a blank line
     * divides, is passed over, where {@link MachineTomlReader#nextTableHeader} fails on it.
     */
    private static boolean skipToTableHeader(String[] lines, int[] pos) {
        while (pos[0] < lines.length && !lines[pos[0]].startsWith("[")) {
            pos[0]++;
        }
        return pos[0] < lines.length;
    }

    private static void addPackage(List<PythonResolutionLinker.UnlinkedPackage> packages, @Nullable Map<String, Object> pkg,
                                   @Nullable String source, List<String> dependencyNames) {
        if (pkg != null && pkg.get("name") instanceof String) {
            Object version = pkg.get("version");
            packages.add(new PythonResolutionLinker.UnlinkedPackage((String) pkg.get("name"),
                    version instanceof String ? (String) version : null, source, dependencyNames));
        }
    }
}
