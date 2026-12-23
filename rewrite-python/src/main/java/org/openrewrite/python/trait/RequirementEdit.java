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

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.marker.PythonResolutionResult;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;

/**
 * An edit of every requirement of one package, in each list that declares it.
 */
@AllArgsConstructor(access = AccessLevel.PRIVATE)
final class RequirementEdit {
    private static final Pattern NAME = Pattern.compile("\\s*([A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?)");
    private static final Pattern AFTER_NAME = Pattern.compile("\\s*(?:$|[\\[(<>=!~;@].*)", Pattern.DOTALL);

    private enum Kind {
        REPLACE, ADD_BESIDE, LIMIT
    }

    private final Kind kind;
    private final String packageName;
    private final @Nullable String newPackageName;
    private final String newVersion;
    private final @Nullable String belowPython;

    /**
     * @param newPackageName null to remove the package
     */
    static RequirementEdit replace(String packageName, @Nullable String newPackageName, @Nullable String newVersion,
                                   @Nullable String belowPython) {
        return new RequirementEdit(Kind.REPLACE, packageName, newPackageName, newVersion == null ? "" : newVersion.trim(), belowPython);
    }

    static RequirementEdit addBeside(String packageName, String newPackageName, @Nullable String newVersion,
                                     @Nullable String belowPython) {
        return new RequirementEdit(Kind.ADD_BESIDE, packageName, newPackageName, newVersion == null ? "" : newVersion.trim(), belowPython);
    }

    static RequirementEdit limit(String packageName, String belowPython) {
        return new RequirementEdit(Kind.LIMIT, packageName, null, "", belowPython);
    }

    boolean isRemoval() {
        return kind == Kind.REPLACE && newPackageName == null;
    }

    boolean isReplacement() {
        return kind == Kind.REPLACE && newPackageName != null;
    }

    boolean isAddition() {
        return kind == Kind.ADD_BESIDE;
    }

    /**
     * This edit in a list that has to keep the package.
     */
    RequirementEdit keepingPackage() {
        return kind != Kind.REPLACE || newPackageName == null ? this :
                new RequirementEdit(Kind.ADD_BESIDE, packageName, newPackageName, newVersion, belowPython);
    }

    String getPackageName() {
        return packageName;
    }

    String getNewPackageName() {
        return newPackageName == null ? packageName : newPackageName;
    }

    @Nullable String getBelowPython() {
        return belowPython;
    }

    /**
     * The new constraint as Poetry's tables and a Pipfile write it.
     */
    String getTableVersion() {
        return newVersion.isEmpty() ? "*" : newVersion;
    }

    boolean declaresPackage(String requirement) {
        return declares(requirement, packageName);
    }

    boolean declaresNewPackage(String requirement) {
        return newPackageName != null && declares(requirement, newPackageName);
    }

    static boolean declares(String requirement, String packageName) {
        Matcher name = NAME.matcher(requirement);
        return name.lookingAt() && AFTER_NAME.matcher(requirement.substring(name.end())).matches() &&
               PythonResolutionResult.normalizeName(name.group(1)).equals(PythonResolutionResult.normalizeName(packageName));
    }

    /**
     * What each requirement of a list becomes: itself, nothing, another one, or itself and another after it.
     *
     * @param requirements null for an element that is no requirement
     */
    List<List<String>> applyTo(List<@Nullable String> requirements) {
        boolean declaresNew = requirements.stream().anyMatch(r -> r != null && declaresNewPackage(r));
        List<List<String>> edited = new ArrayList<>();
        List<String> written = new ArrayList<>();
        for (String requirement : requirements) {
            if (requirement == null || !declaresPackage(requirement)) {
                edited.add(requirement == null ? emptyList() : singletonList(requirement));
                continue;
            }
            List<String> becomes = new ArrayList<>();
            if (kind == Kind.LIMIT) {
                becomes.add(limited(requirement));
            } else if (kind == Kind.ADD_BESIDE) {
                becomes.add(requirement);
                if (!declaresNew && written.isEmpty()) {
                    written.add(newRequirement(""));
                    becomes.addAll(written);
                }
            } else if (newPackageName != null && !declaresNew && !written.contains(newRequirement(markerOf(requirement)))) {
                // one for each marker the package was declared with
                written.add(newRequirement(markerOf(requirement)));
                becomes.add(newRequirement(markerOf(requirement)));
            }
            edited.add(becomes);
        }
        return edited;
    }

    private String newRequirement(String marker) {
        String requirement = newPackageName + newVersion + (marker.isEmpty() ? "" : "; " + marker);
        return belowPython == null ? requirement : limited(requirement);
    }

    private static String markerOf(String requirement) {
        int semicolon = requirement.indexOf(';');
        return semicolon < 0 ? "" : requirement.substring(semicolon + 1).trim();
    }

    /**
     * {@code requirement} for Pythons before {@link #belowPython} only.
     */
    private String limited(String requirement) {
        String bound = "python_version < \"" + belowPython + "\"";
        int semicolon = requirement.indexOf(';');
        String beforeMarker = (semicolon < 0 ? requirement : requirement.substring(0, semicolon)).replaceAll("\\s+$", "");
        // a URL takes in a semicolon that no space comes before
        String separator = beforeMarker.indexOf('@') < 0 ? "; " : " ; ";
        if (semicolon < 0) {
            return beforeMarker + separator + bound + requirement.substring(beforeMarker.length());
        }
        String marker = requirement.substring(semicolon + 1).trim();
        boolean alternatives = split(marker, " and ").size() == 1 && split(marker, " or ").size() > 1;
        return !alternatives && split(marker, " and ").stream().anyMatch(this::isBelow) ? requirement :
                beforeMarker + separator + (alternatives ? "(" + marker + ")" : marker) + " and " + bound;
    }

    private static final Pattern PYTHON_BOUND = Pattern.compile("(?:python_(?:full_)?version\\s*)?(<=?)\\s*(['\"]?)(\\d+(?:\\.\\d+)*)\\2");

    /**
     * Whether a marker's clause or a Poetry constraint admits no Python at or after {@link #belowPython}.
     */
    boolean isBelow(String clause) {
        Matcher bound = PYTHON_BOUND.matcher(clause.trim());
        if (belowPython == null || !bound.matches()) {
            return false;
        }
        String[] declared = bound.group(3).split("\\.");
        String[] limit = belowPython.split("\\.");
        for (int i = 0; i < 2; i++) {
            // < 3.11.3 keeps 3.11.0 to 3.11.2, as a source that checks for the same version expects
            int compared = Integer.compare(i < declared.length ? Integer.parseInt(declared[i]) : 0,
                    i < limit.length ? Integer.parseInt(limit[i]) : 0);
            if (compared != 0) {
                return compared < 0;
            }
        }
        return "<".equals(bound.group(1));
    }

    /**
     * {@code marker} split at each {@code operator} outside parentheses and quotes.
     */
    private static List<String> split(String marker, String operator) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        char quote = 0;
        int start = 0;
        for (int i = 0; i < marker.length(); i++) {
            char c = marker.charAt(i);
            if (quote != 0) {
                quote = c == quote ? 0 : quote;
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && marker.startsWith(operator, i)) {
                parts.add(marker.substring(start, i));
                start = i + operator.length();
                i = start - 1;
            }
        }
        parts.add(marker.substring(start));
        return parts;
    }

    /**
     * {@code value} within {@code quote}, with any quotes it holds of the other kind.
     */
    static String quoted(String value, char quote) {
        return quote + value.replace(quote, quote == '"' ? '\'' : '"') + quote;
    }

    /**
     * Whether {@code source} is a plain string, whose value can be replaced between its quotes.
     */
    static boolean isPlainString(@Nullable String source) {
        return source != null && source.length() >= 2 && (source.charAt(0) == '"' || source.charAt(0) == '\'') &&
               !source.startsWith("\"\"\"") && !source.startsWith("'''") && source.indexOf('\\') < 0;
    }
}
