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

    /**
     * A requirement as the line it starts on holds it: indentation, the requirement, and what follows it
     * there, which is any of its own options, a comment, the backslash that continues it on the next line,
     * and the carriage return of a Windows line ending.
     */
    private static final Pattern REQUIREMENT_LINE = Pattern.compile(
            "^(\\s*)(.*?)((?:\\s+#.*|\\s+--.*|\\s*\\\\)?\\s*)$");

    Cursor cursor;
    PythonResolutionResult marker;

    private static boolean continuesOnNextLine(String line) {
        String content = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
        return content.endsWith("\\") && !content.trim().startsWith("#");
    }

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
            int first = i;
            boolean hashed = lines[i].contains("--hash");
            while (continuesOnNextLine(lines[i]) && i + 1 < lines.length) {
                hashed |= lines[++i].contains("--hash");
            }
            java.util.regex.Matcher line = REQUIREMENT_LINE.matcher(lines[first]);
            if (!line.matches()) {
                continue;
            }
            String spec = line.group(2);
            if (spec.isEmpty() || spec.startsWith("#") || spec.startsWith("-")) {
                continue;
            }

            String packageName = PyProjectHelper.extractPackageName(spec);
            if (packageName == null) {
                continue;
            }

            String fixVersion = PythonDependencyFile.getByNormalizedName(upgrades, packageName);
            // pip installs only the files a pin's hashes name, so another version needs other hashes
            if (fixVersion == null || hashed) {
                continue;
            }

            String newSpec = PythonDependencyFile.rewritePep508Spec(spec, packageName, fixVersion);
            if (!newSpec.equals(spec)) {
                lines[first] = line.group(1) + newSpec + line.group(3);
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
            if (!existingPackages.contains(PythonResolutionResult.normalizeName(entry.getKey()))) {
                sb.append("\n").append(entry.getKey()).append(PyProjectHelper.normalizeVersionConstraint(entry.getValue()));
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
        if (!matchesScope(scope)) {
            return this;
        }
        PlainText pt = (PlainText) getTree();
        String[] lines = pt.getText().split("\n", -1);
        boolean changed = false;
        String normalizedOld = PythonResolutionResult.normalizeName(oldPackageName);

        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            String pkg = PyProjectHelper.extractPackageName(trimmed);
            if (pkg != null && PythonResolutionResult.normalizeName(pkg).equals(normalizedOld)) {
                // Preserve leading whitespace
                int leadingWs = 0;
                while (leadingWs < lines[i].length() && Character.isWhitespace(lines[i].charAt(leadingWs))) {
                    leadingWs++;
                }
                String newSpec;
                if (newVersion != null) {
                    newSpec = newPackageName + PyProjectHelper.normalizeVersionConstraint(newVersion);
                } else {
                    // Replace just the name, keep the rest
                    newSpec = newPackageName + trimmed.substring(pkg.length());
                }
                lines[i] = lines[i].substring(0, leadingWs) + newSpec;
                changed = true;
            }
        }

        if (changed) {
            PlainText newPt = pt.withText(String.join("\n", lines));
            return new RequirementsFile(new Cursor(cursor.getParentOrThrow(), newPt), marker);
        }
        return this;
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
