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

import lombok.AllArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.internal.pep440.PythonVersion;
import org.openrewrite.python.internal.pep440.PythonVersionSpecifier;
import org.openrewrite.python.internal.pep440.PythonVersionSpecifierSet;

import java.util.ArrayList;
import java.util.List;

import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;

/**
 * The Python versions a project supports. poetry and pdm lock only a release that supports every one of them.
 */
@AllArgsConstructor(staticName = "of")
public final class SupportedPythons {

    /**
     * No version in particular, so every release will do.
     */
    public static final SupportedPythons ANY = of(emptyList(), false);

    private static final PythonVersion PYTHON_4 = requireNonNull(PythonVersion.parse("4.0"));

    private static final List<String> MINORS = new ArrayList<>();

    static {
        MINORS.add("2.7");
        for (int minor = 0; minor < 40; minor++) {
            MINORS.add("3." + minor);
        }
        MINORS.add("4.0");
    }

    /**
     * Ranges any one of which a supported version is in.
     */
    private final List<PythonVersionSpecifierSet> ranges;

    /**
     * Whether a release that stops at Python 4 counts as one that never stops, as pdm has it.
     */
    private final boolean cappingAtPython4Ignored;

    /**
     * Whether a release that declares {@code requiresPython} supports them all. One that declares nothing readable does.
     */
    public boolean allIn(@Nullable String requiresPython) {
        PythonVersionSpecifierSet release = PythonVersionSpecifierSet.parse(requiresPython);
        if (release == null) {
            return true;
        }
        // Whether one range covers another can only change at a version either names, or just after it
        List<String> versions = new ArrayList<>(MINORS);
        addBounds(release, versions);
        for (PythonVersionSpecifierSet range : ranges) {
            addBounds(range, versions);
        }
        boolean ignoresPython4 = cappingAtPython4Ignored && release.getSpecifiers().stream().anyMatch(clause ->
                "<".equals(clause.getOperator()) && PYTHON_4.equals(PythonVersion.parse(clause.getVersion())));
        for (String candidate : versions) {
            PythonVersion version = PythonVersion.parse(candidate);
            if (version != null && !(ignoresPython4 && version.compareTo(PYTHON_4) >= 0) && !release.contains(version, true) &&
                    ranges.stream().anyMatch(range -> range.contains(version, true))) {
                return false;
            }
        }
        return true;
    }

    private static void addBounds(PythonVersionSpecifierSet range, List<String> versions) {
        for (PythonVersionSpecifier clause : range.getSpecifiers()) {
            String version = clause.getVersion();
            String bound = version.endsWith(".*") ? version.substring(0, version.length() - 2) : version;
            versions.add(bound);
            versions.add(bound + ".1");
        }
    }
}
