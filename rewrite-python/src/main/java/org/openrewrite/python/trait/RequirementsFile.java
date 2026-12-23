/*
 * Copyright 2026 the original author or authors.
 *
 * Moderne Proprietary. Only for use by Moderne customers under the terms of a commercial contract.
 */
package org.openrewrite.python.trait;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.python.RequirementsTxtParser;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.text.Find;
import org.openrewrite.text.PlainText;
import org.openrewrite.text.PlainTextVisitor;
import org.openrewrite.trait.SimpleTraitMatcher;

import java.util.*;
import java.util.regex.Pattern;

@Value
public class RequirementsFile implements PythonDependencyFile {
    private static final RequirementsTxtParser PARSER = new RequirementsTxtParser();
    private static final Pattern SCOPE_PATTERN = Pattern.compile("requirements(?:-([\\w-]+))?\\.(?:txt|in)");

    Cursor cursor;
    PythonResolutionResult marker;

    /**
     * Check whether this file matches the given scope.
     * <ul>
     *   <li>{@code null} → matches all requirements files</li>
     *   <li>{@code ""} (empty) → matches only {@code requirements.txt} / {@code requirements.in}</li>
     *   <li>{@code "dev"} → matches only {@code requirements-dev.txt} / {@code requirements-dev.in}</li>
     * </ul>
     */
    private boolean matchesScope(@Nullable String scope) {
        if (scope == null) {
            return true;
        }
        String filename = getTree().getSourcePath().getFileName().toString();
        java.util.regex.Matcher m = SCOPE_PATTERN.matcher(filename);
        if (!m.matches()) {
            return false;
        }
        String fileSuffix = m.group(1); // null for requirements.txt, "dev" for requirements-dev.txt
        if (scope.isEmpty()) {
            return fileSuffix == null;
        }
        return scope.equals(fileSuffix);
    }

    @Override
    public RequirementsFile withUpgradedVersions(Map<String, String> upgrades, @Nullable String scope, @Nullable String groupName) {
        if (!matchesScope(scope)) {
            return this;
        }
        PlainText pt = (PlainText) getTree();
        String text = pt.getText();
        String[] lines = text.split("\n", -1);
        boolean changed = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("-")) {
                continue;
            }

            String packageName = PyProjectHelper.extractPackageName(trimmed);
            if (packageName == null) {
                continue;
            }

            String fixVersion = PythonDependencyFile.getByNormalizedName(upgrades, packageName);
            if (fixVersion == null) {
                continue;
            }

            String newSpec = PythonDependencyFile.rewritePep508Spec(trimmed, packageName, fixVersion);
            if (!newSpec.equals(trimmed)) {
                // Preserve leading whitespace from the original line
                int leadingWs = 0;
                while (leadingWs < line.length() && Character.isWhitespace(line.charAt(leadingWs))) {
                    leadingWs++;
                }
                lines[i] = line.substring(0, leadingWs) + newSpec;
                changed = true;
            }
        }

        if (changed) {
            PythonResolutionResult updatedMarker = PythonDependencyFile.updateResolvedVersions(marker, upgrades);
            PlainText newPt = pt.withText(String.join("\n", lines));
            newPt = newPt.withMarkers(newPt.getMarkers().setByType(updatedMarker));
            return new RequirementsFile(new Cursor(cursor.getParentOrThrow(), newPt), updatedMarker);
        }
        return this;
    }

    @Override
    public RequirementsFile withAddedDependencies(Map<String, String> additions, @Nullable String scope, @Nullable String groupName) {
        if (!matchesScope(scope)) {
            return this;
        }
        PlainText pt = (PlainText) getTree();
        String text = pt.getText();
        String[] lines = text.split("\n", -1);

        Set<String> existingPackages = new HashSet<>();
        for (String line : lines) {
            String pkg = PyProjectHelper.extractPackageName(line.trim());
            if (pkg != null) {
                existingPackages.add(PythonResolutionResult.normalizeName(pkg));
            }
        }

        StringBuilder sb = new StringBuilder(text);
        boolean changed = false;
        for (Map.Entry<String, String> entry : additions.entrySet()) {
            String constraint = PyProjectHelper.normalizeVersionConstraint(entry.getValue());
            if (constraint != null && !existingPackages.contains(PythonResolutionResult.normalizeName(entry.getKey()))) {
                sb.append("\n").append(entry.getKey()).append(constraint);
                changed = true;
            }
        }

        if (changed) {
            PythonResolutionResult updatedMarker = PythonDependencyFile.updateResolvedVersions(marker, additions);
            PlainText newPt = pt.withText(sb.toString());
            newPt = newPt.withMarkers(newPt.getMarkers().setByType(updatedMarker));
            return new RequirementsFile(new Cursor(cursor.getParentOrThrow(), newPt), updatedMarker);
        }
        return this;
    }

    @Override
    public RequirementsFile withRemovedDependencies(Set<String> packageNames, @Nullable String scope, @Nullable String groupName) {
        if (!matchesScope(scope)) {
            return this;
        }
        Set<String> normalizedNames = new HashSet<>();
        for (String name : packageNames) {
            normalizedNames.add(PythonResolutionResult.normalizeName(name));
        }
        PlainText pt = (PlainText) getTree();
        String[] lines = pt.getText().split("\n", -1);
        List<String> kept = new ArrayList<>();
        boolean changed = false;

        for (String line : lines) {
            String pkg = PyProjectHelper.extractPackageName(line.trim());
            if (pkg != null && normalizedNames.contains(PythonResolutionResult.normalizeName(pkg))) {
                changed = true;
            } else {
                kept.add(line);
            }
        }

        if (changed) {
            PlainText newPt = pt.withText(String.join("\n", kept));
            return new RequirementsFile(new Cursor(cursor.getParentOrThrow(), newPt), marker);
        }
        return this;
    }

    @Override
    public RequirementsFile withChangedDependency(String oldPackageName, String newPackageName, @Nullable String newVersion, @Nullable String scope, @Nullable String groupName) {
        String newConstraint = newVersion == null ? null : PyProjectHelper.normalizeVersionConstraint(newVersion);
        if (!matchesScope(scope) || newVersion != null && newConstraint == null ||
            whyNotDeclared(newPackageName, oldPackageName, scope) != null) {
            return this;
        }
        PlainText pt = (PlainText) getTree();
        String[] lines = pt.getText().split("\n", -1);
        boolean changed = false;
        String normalizedOld = PythonResolutionResult.normalizeName(oldPackageName);
        String normalizedNew = PythonResolutionResult.normalizeName(newPackageName);
        Set<Integer> dropped = new HashSet<>();

        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            String pkg = PyProjectHelper.extractPackageName(trimmed);
            if (pkg != null && PythonResolutionResult.normalizeName(pkg).equals(normalizedOld)) {
                int existing = normalizedOld.equals(normalizedNew) ? -1 : coveringLine(lines, i, normalizedNew);
                if (existing >= 0) {
                    lines[existing] = newVersion == null || newConstraint.isEmpty() ? lines[existing] : raise(lines[existing], newVersion);
                    dropped.add(i);
                    changed = true;
                    continue;
                }
                // Preserve leading whitespace
                int leadingWs = 0;
                while (leadingWs < lines[i].length() && Character.isWhitespace(lines[i].charAt(leadingWs))) {
                    leadingWs++;
                }
                String newSpec;
                if (newConstraint != null) {
                    newSpec = newPackageName + newConstraint;
                } else {
                    // Replace just the name, keep the rest
                    newSpec = newPackageName + trimmed.substring(pkg.length());
                }
                lines[i] = lines[i].substring(0, leadingWs) + newSpec;
                changed = true;
            }
        }

        if (changed) {
            StringJoiner kept = new StringJoiner("\n");
            for (int i = 0; i < lines.length; i++) {
                if (!dropped.contains(i)) {
                    kept.add(lines[i]);
                }
            }
            PlainText newPt = pt.withText(kept.toString());
            return new RequirementsFile(new Cursor(cursor.getParentOrThrow(), newPt), marker);
        }
        return this;
    }

    @Override
    public @Nullable String whyNotDeclared(String packageName, @Nullable String insteadOf, @Nullable String scope) {
        if (insteadOf == null || !matchesScope(scope) ||
            PythonResolutionResult.normalizeName(insteadOf).equals(PythonResolutionResult.normalizeName(packageName))) {
            return null;
        }
        String[] lines = ((PlainText) getTree()).getText().split("\n", -1);
        List<String> existing = declarations(lines, packageName);
        List<String> replaced = declarations(lines, insteadOf);
        return !existing.isEmpty() && !replaced.isEmpty() &&
               (existing.stream().anyMatch(RequirementsFile::hasOptions) || replaced.stream().anyMatch(RequirementsFile::hasOptions)) ?
                "it already declares " + packageName + ", and hashes or options of these requirements can't be merged" : null;
    }

    private static List<String> declarations(String[] lines, String packageName) {
        List<String> declarations = new ArrayList<>();
        for (String line : lines) {
            String name = PyProjectHelper.extractPackageName(line.trim());
            if (name != null && PythonResolutionResult.normalizeName(name).equals(PythonResolutionResult.normalizeName(packageName))) {
                declarations.add(line);
            }
        }
        return declarations;
    }

    private static final Pattern COMMENT = Pattern.compile("\\s+#.*$");

    /**
     * The line that declares {@code normalizedName} and covers the requirement of line {@code i}, or -1.
     */
    private static int coveringLine(String[] lines, int i, String normalizedName) {
        PythonDependency.Conditions replaced = PythonDependency.Conditions.of(COMMENT.matcher(lines[i]).replaceFirst("").trim());
        for (int j = 0; j < lines.length; j++) {
            String requirement = COMMENT.matcher(lines[j]).replaceFirst("").trim();
            String name = PyProjectHelper.extractPackageName(requirement);
            if (name != null && PythonResolutionResult.normalizeName(name).equals(normalizedName) &&
                PythonDependency.Conditions.of(requirement).cover(replaced)) {
                return j;
            }
        }
        return -1;
    }

    private static boolean hasOptions(String line) {
        return line.trim().endsWith("\\") || line.contains(" --");
    }

    private static String raise(String line, String version) {
        String requirement = COMMENT.matcher(line).replaceFirst("").trim();
        int start = line.indexOf(requirement);
        return line.substring(0, start) + PythonDependency.raise(requirement, version) + line.substring(start + requirement.length());
    }

    @Override
    public RequirementsFile withPinnedTransitiveDependencies(Map<String, String> pins, @Nullable String scope, @Nullable String groupName) {
        return withAddedDependencies(pins, scope, groupName);
    }

    @Override
    public RequirementsFile withDependencySearchMarkers(Map<String, String> packageMessages, @Nullable String scope, @Nullable String groupName, ExecutionContext ctx) {
        if (!matchesScope(scope)) {
            return this;
        }
        PlainText result = (PlainText) getTree();
        Set<Marker> existingMarkers = new PlainTextVisitor<Set<Marker>>() {
            @Override
            public <M extends Marker> M visitMarker(Marker marker, Set<Marker> ctx) {
                ctx.add(marker);
                return (M) marker;
            }
        }.reduce(result, new HashSet<>());
        for (Map.Entry<String, String> entry : packageMessages.entrySet()) {
            Find find = new Find(entry.getKey(), null, false, null, null, null, null, null);
            PlainText markedResult = (PlainText) find.getVisitor().visitNonNull(result, ctx);
            if (markedResult != result) {
                result = new PlainTextVisitor<ExecutionContext>() {
                    @Override
                    public <M extends Marker> M visitMarker(Marker marker, ExecutionContext executionContext) {
                        if (!existingMarkers.contains(marker) && marker instanceof SearchResult && ((SearchResult) marker).getDescription() == null) {
                            return (M) ((SearchResult) marker).withDescription(entry.getValue());
                        }
                        return super.visitMarker(marker, executionContext);
                    }
                }.visitText(markedResult, ctx);
            }
        }
        if (result != getTree()) {
            return new RequirementsFile(new Cursor(cursor.getParentOrThrow(), result), marker);
        }
        return this;
    }

    public static class Matcher extends SimpleTraitMatcher<RequirementsFile> {
        @Override
        protected @Nullable RequirementsFile test(Cursor cursor) {
            Object value = cursor.getValue();
            if (value instanceof PlainText) {
                PlainText pt = (PlainText) value;
                if (PARSER.accept(pt.getSourcePath())) {
                    PythonResolutionResult marker = pt.getMarkers()
                            .findFirst(PythonResolutionResult.class).orElse(null);
                    if (marker != null) {
                        return new RequirementsFile(cursor, marker);
                    }
                }
            }
            return null;
        }
    }
}
