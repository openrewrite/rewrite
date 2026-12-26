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

import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.stream.Collectors.toList;

@Value
public class RequirementsFile implements PythonDependencyFile {
    private static final RequirementsTxtParser PARSER = new RequirementsTxtParser();
    private static final Pattern SCOPE_PATTERN = Pattern.compile("requirements(?:-([\\w-]+))?\\.(?:txt|in)");
    private static final Pattern COMMENT = Pattern.compile("\\s+#.*$");
    private static final Pattern OPTIONS = Pattern.compile("\\s*(\\s--.*|\\\\)$");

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
            if (fixVersion == null || !isRaised(trimmed, packageName, fixVersion) || pinsHashes(lines, i)) {
                continue;
            }

            String newSpec = upgraded(trimmed, packageName, fixVersion);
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

        for (int i = 0; i < lines.length; i++) {
            String pkg = PyProjectHelper.extractPackageName(lines[i].trim());
            if (pkg != null && normalizedNames.contains(PythonResolutionResult.normalizeName(pkg))) {
                changed = true;
                if (pinsHashes(lines, i)) {
                    i = lastLine(lines, i);
                }
            } else {
                kept.add(lines[i]);
            }
        }

        if (changed) {
            PlainText newPt = pt.withText(String.join("\n", kept));
            return new RequirementsFile(new Cursor(cursor.getParentOrThrow(), newPt), marker);
        }
        return this;
    }

    @Override
    public boolean lists(String packageName) {
        return requirements(((PlainText) getTree()).getText().split("\n", -1)).stream()
                .anyMatch(requirement -> RequirementEdit.declares(requirement.text, packageName));
    }

    @Override
    public RequirementsFile withRequirementEdit(RequirementEdit edit) {
        PlainText file = (PlainText) getTree();
        String[] lines = file.getText().split("\n", -1);
        List<Requirement> requirements = requirements(lines);
        if (!edit.isAddition() && isExported(lines, requirements, edit) && (edit.isRemoval() || edit.isReplacement())) {
            if (edit.isRemoval()) {
                return this;
            }
            edit = edit.keepingPackage();
        }
        List<List<String>> edited = edit.applyTo(requirements.stream().map(r -> r.text).collect(toList()));
        Map<Integer, List<String>> edits = new HashMap<>();
        for (int i = 0; i < requirements.size(); i++) {
            Requirement requirement = requirements.get(i);
            List<String> becomes = edited.get(i);
            if (becomes.equals(Collections.singletonList(requirement.text))) {
                continue;
            }
            for (String text : becomes) {
                if (edit.declaresNewPackage(text) && requirements.stream().anyMatch(r -> r.hashed)) {
                    // pip installs none of a file that has hashes for only some of it
                    return this;
                }
            }
            edits.put(i, becomes);
        }
        if (edits.isEmpty()) {
            return this;
        }
        List<String> kept = new ArrayList<>();
        int next = 0;
        for (int i = 0; i < requirements.size(); i++) {
            Requirement requirement = requirements.get(i);
            List<String> becomes = edits.get(i);
            if (becomes == null) {
                continue;
            }
            kept.addAll(Arrays.asList(lines).subList(next, requirement.first));
            next = requirement.last + 1;
            String line = lines[requirement.first];
            int start = line.indexOf(requirement.text);
            for (int j = 0; j < becomes.size(); j++) {
                if (j == 0) {
                    kept.add(line.substring(0, start) + becomes.get(0) + line.substring(start + requirement.text.length()));
                    kept.addAll(Arrays.asList(lines).subList(requirement.first + 1, next));
                } else {
                    kept.add(becomes.get(j) + (line.endsWith("\r") ? "\r" : ""));
                }
            }
        }
        kept.addAll(Arrays.asList(lines).subList(next, lines.length));
        return new RequirementsFile(new Cursor(cursor.getParentOrThrow(), file.withText(String.join("\n", kept))), marker);
    }

    /**
     * A requirement without its options and comment, and the lines it takes up with them.
     */
    @Value
    private static class Requirement {
        int first;
        int last;
        String text;
        boolean hashed;
    }

    private static List<Requirement> requirements(String[] lines) {
        List<Requirement> requirements = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            int first = i;
            i = lastLine(lines, first);
            String line = lines[first].trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("-")) {
                continue;
            }
            String text = OPTIONS.matcher(COMMENT.matcher(line).replaceFirst("")).replaceFirst("").trim();
            if (!text.isEmpty()) {
                requirements.add(new Requirement(first, i, text, pinsHashes(lines, first)));
            }
        }
        return requirements;
    }

    private static final Pattern EXPORT_HEADER = Pattern.compile(
            "^\\s*#(?:.*(?:pip-compile|uv pip compile|uv export|poetry export|pdm export|pip freeze)|\\s+via\\b)");
    private static final Pattern PINNED = Pattern.compile(
            "[A-Za-z0-9][A-Za-z0-9._-]*\\s*(?:\\[[^]]*])?\\s*===?\\s*[^\\s,;*]+\\s*(?:;.*)?");

    /**
     * Whether the file lists a whole environment: every requirement is pinned, and a tool's comments say that it wrote
     * them or each has a marker, as {@code poetry export} writes. The new package may have been added by hand since.
     */
    private static boolean isExported(String[] lines, List<Requirement> requirements, RequirementEdit edit) {
        List<Requirement> exported = requirements.stream().filter(r -> !edit.declaresNewPackage(r.text)).collect(toList());
        return exported.size() > 1 && exported.stream().allMatch(r -> PINNED.matcher(r.text).matches()) &&
               (exported.stream().allMatch(r -> r.text.contains(";")) ||
                Arrays.stream(lines).anyMatch(line -> EXPORT_HEADER.matcher(line).find()));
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
        if (insteadOf == null || !matchesScope(scope)) {
            return null;
        }
        String[] lines = ((PlainText) getTree()).getText().split("\n", -1);
        List<Integer> replaced = declarations(lines, insteadOf);
        List<Integer> existing = PythonResolutionResult.normalizeName(insteadOf).equals(PythonResolutionResult.normalizeName(packageName)) ?
                Collections.emptyList() : declarations(lines, packageName);
        if (!existing.isEmpty() && !replaced.isEmpty() &&
            Stream.concat(existing.stream(), replaced.stream()).anyMatch(i -> hasOptions(lines[i]))) {
            return "it already declares " + packageName + ", and hashes or options of these requirements can't be merged";
        }
        return replaced.stream().anyMatch(i -> pinsHashes(lines, i)) ?
                "it pins hashes of " + insteadOf + ", which would not match the changed requirement" : null;
    }

    @Override
    public @Nullable String whyNotUpgraded(String packageName, String newVersion, @Nullable String scope) {
        if (!matchesScope(scope)) {
            return null;
        }
        String[] lines = ((PlainText) getTree()).getText().split("\n", -1);
        return declarations(lines, packageName).stream()
                .anyMatch(i -> pinsHashes(lines, i) && isRaised(lines[i].trim(), PyProjectHelper.extractPackageName(lines[i]), newVersion)) ?
                "it pins hashes of " + packageName + ", which would not match the upgraded requirement" : null;
    }

    /**
     * Whether {@code version} is above what {@code line} asks for, leaving out the options and the backslash after it.
     */
    private static boolean isRaised(String line, String packageName, String version) {
        String requirement = OPTIONS.matcher(COMMENT.matcher(line).replaceFirst("")).replaceFirst("");
        return !PythonDependencyFile.rewritePep508Spec(requirement, packageName, version).equals(requirement);
    }

    /**
     * The lines on which a requirement of {@code packageName} starts.
     */
    private static List<Integer> declarations(String[] lines, String packageName) {
        List<Integer> declarations = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String name = PyProjectHelper.extractPackageName(lines[i].trim());
            if (name != null && PythonResolutionResult.normalizeName(name).equals(PythonResolutionResult.normalizeName(packageName))) {
                declarations.add(i);
            }
        }
        return declarations;
    }

    private static int lastLine(String[] lines, int start) {
        int last = start;
        while (last < lines.length - 1 && lines[last].trim().endsWith("\\")) {
            last++;
        }
        return last;
    }

    private static boolean pinsHashes(String[] lines, int start) {
        for (int i = start; i <= lastLine(lines, start); i++) {
            if (COMMENT.matcher(lines[i]).replaceFirst("").contains("--hash")) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code line} with its requirement raised and its comment kept.
     */
    private static String upgraded(String line, String packageName, String version) {
        String requirement = COMMENT.matcher(line).replaceFirst("");
        return PythonDependencyFile.rewritePep508Spec(requirement, packageName, version) + line.substring(requirement.length());
    }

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

    /**
     * The names pip's users give these files, and those in a directory of them.
     */
    private static final Pattern FILE_NAME = Pattern.compile("(?:[\\w.-]*[-_.])?requirements(?:[-_.][\\w.-]*)?\\.(?:txt|in|lock)");
    private static final Pattern DIRECTORY_NAME = Pattern.compile("(?:[\\w.-]*[-_.])?requirements(?:[-_.][\\w.-]*)?");
    private static final Pattern PROSE = Pattern.compile(
            "(?i)(?:readme|licen[cs]e|notice|notes?|changelog|changes|history|authors|contributing|todo)(?:[-_.][\\w.-]*)?\\.(?:txt|in)");

    /**
     * Whether the file is in a directory of requirements files, such as {@code requirements/dev.txt}, which belong to
     * the project in the directory above.
     */
    public boolean isInRequirementsDirectory() {
        return isInRequirementsDirectory(getTree().getSourcePath());
    }

    private static boolean isInRequirementsDirectory(Path path) {
        Path directory = path.getParent();
        return directory != null && directory.getFileName() != null &&
               DIRECTORY_NAME.matcher(directory.getFileName().toString()).matches();
    }

    private static boolean isRequirementsFile(Path path) {
        String name = path.getFileName().toString();
        return FILE_NAME.matcher(name).matches() || isInRequirementsDirectory(path) &&
               (name.endsWith(".txt") || name.endsWith(".in")) && !PROSE.matcher(name).matches();
    }

    public static class Matcher extends SimpleTraitMatcher<RequirementsFile> {
        private boolean unresolved;

        /**
         * Match a file that the parser left without a marker too, whatever users call one. The trait's marker is then
         * empty.
         */
        public Matcher unresolved() {
            unresolved = true;
            return this;
        }

        @Override
        protected @Nullable RequirementsFile test(Cursor cursor) {
            Object value = cursor.getValue();
            if (value instanceof PlainText) {
                PlainText pt = (PlainText) value;
                if (unresolved && isRequirementsFile(pt.getSourcePath())) {
                    return new RequirementsFile(cursor, RequirementLists.markerOf(pt));
                }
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
