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
package org.openrewrite.python.internal.poetrylock;

import org.jspecify.annotations.Nullable;
import org.openrewrite.python.internal.pep440.PythonVersionSpecifier;
import org.openrewrite.python.internal.pep508.Marker;
import org.openrewrite.python.internal.pep508.Pep508Requirement;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.stream.Collectors.joining;

/**
 * Writes a package's optional requirements the way poetry's {@code [package.extras]} does.
 */
final class PoetryExtras {

    private static final Pattern RELEASE = Pattern.compile("\\d+(\\.\\d+)*");

    // Other comparisons are ones poetry may rewrite, such as python_version against a patch release
    private static final Pattern VERBATIM_MARKER = Pattern.compile(
            "(python_version (?:<|>=) '\\d+\\.\\d+'|(?:sys_platform|platform_system|os_name|platform_python_implementation|implementation_name) [!=]= '[^'\"]*')");

    private PoetryExtras() {
    }

    /**
     * @param withMarkers false for Poetry before 2.0, which leaves a requirement's marker out
     * @return Requirements by extra, or null when one is not behind an extra or is in a form poetry may reword.
     */
    static @Nullable Map<String, List<String>> of(List<String> requiresDist, boolean withMarkers) {
        Map<String, List<String>> extras = new TreeMap<>();
        for (String requirement : requiresDist) {
            Pep508Requirement parsed = Pep508Requirement.parse(requirement);
            String extra = parsed == null || parsed.getMarker() == null ? null : parsed.getMarker().getRequiredExtra();
            String written = extra == null ? null : write(parsed, withMarkers);
            if (written == null) {
                return null;
            }
            extras.computeIfAbsent(extra, e -> new ArrayList<>()).add(written);
        }
        extras.values().forEach(Collections::sort);
        return extras;
    }

    private static @Nullable String write(Pep508Requirement requirement, boolean withMarkers) {
        if (requirement.getUrl() != null) {
            return null;
        }
        StringBuilder written = new StringBuilder(requirement.getName());
        if (!requirement.getExtras().isEmpty()) {
            written.append(requirement.getExtras().stream().map(Pep508Requirement::canonicalize).sorted()
                    .collect(joining(",", "[", "]")));
        }
        if (requirement.getSpecifiers() != null) {
            String constraint = constraint(requirement.getSpecifiers().getSpecifiers());
            if (constraint == null) {
                return null;
            }
            written.append(" (").append(constraint).append(')');
        }
        Marker rest = !withMarkers || requirement.getMarker() == null ? null : requirement.getMarker().withoutRequiredExtra();
        if (rest != null) {
            Matcher marker = VERBATIM_MARKER.matcher(rest.toString());
            if (!marker.matches()) {
                return null;
            }
            written.append(" ; ").append(marker.group(1).replace('\'', '"'));
        }
        return written.toString();
    }

    /**
     * One clause, or a lower and an upper bound, which poetry writes in that order.
     */
    private static @Nullable String constraint(List<PythonVersionSpecifier> clauses) {
        String lower = null;
        String upper = null;
        for (PythonVersionSpecifier clause : clauses) {
            String operator = clause.getOperator();
            String written = operator + clause.getVersion();
            if (!RELEASE.matcher(clause.getVersion()).matches()) {
                return null;
            } else if (clauses.size() == 1 && ("==".equals(operator) || "!=".equals(operator))) {
                return written;
            } else if (operator.startsWith(">") && lower == null) {
                lower = written;
            } else if (operator.startsWith("<") && upper == null) {
                upper = written;
            } else {
                return null;
            }
        }
        return lower == null ? upper : upper == null ? lower : lower + "," + upper;
    }
}
