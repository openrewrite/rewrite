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
package org.openrewrite.javascript.internal.lock.pnpm;

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.EcmaScript;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.internal.lock.JsYaml;
import org.openrewrite.javascript.internal.lock.JsYamlDumper;
import org.openrewrite.javascript.internal.lock.YamlDocument;
import org.openrewrite.yaml.tree.Yaml;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Port of @pnpm/workspace.workspace-manifest-writer src/index.ts (pnpm 11.2.2, the release's writer otherwise): where
 * it puts a new key and its blank line; and of @pnpm/workspace.manifest-writer's updateWorkspaceManifest from 10.5.1
 * to 10.30.x, which writes the whole manifest anew with write-yaml-file.
 */
public final class WorkspaceManifestWriter {

    private static final List<String> DEPENDENCY_TYPES = Arrays.asList("dependencies", "devDependencies",
            "optionalDependencies", "peerDependencies");

    private final int release;

    /**
     * The pnpm 11 release, or range of them, that writes, whose yaml writes the numbers; null for pnpm 10's writer.
     */
    private final @Nullable PnpmRelease installs;

    /**
     * The writer of pnpm {@code release} (a major): 11 keeps an unsorted level's order, 10 sorts every level.
     */
    public WorkspaceManifestWriter(int release) {
        this(release, null);
    }

    /**
     * The writer of pnpm {@code release} (a major) as {@code installs}, a pnpm 11 release or range, runs it, its
     * numbers as that release's yaml writes them ({@link PnpmRelease#padsTheFractionDigitsOfANegativeNumber}).
     */
    public WorkspaceManifestWriter(int release, @Nullable PnpmRelease installs) {
        this.release = release;
        this.installs = installs;
    }

    /**
     * Whether the release writes the file anew from the manifest it read (pnpm 10 from 10.5.1 to 10.30.x), its comments
     * and formatting not kept; {@link #read} and {@link #dump} then stand for {@link #write}.
     */
    public boolean rewritesTheFile() {
        return installs != null && !patchesTheWorkspaceManifestDocument(installs);
    }

    /**
     * What an install changes of the manifest it read.
     */
    public interface Edit {
        /**
         * Whether it changed the manifest pnpm read.
         */
        boolean apply(Map<String, @Nullable Object> manifest);
    }

    /**
     * updateWorkspaceManifest: {@code file} with the manifest pnpm reads from it as {@code edit} leaves it, null when
     * the edit changes nothing; an {@link IllegalArgumentException} names why it is not written as pnpm writes it.
     */
    public @Nullable String update(Yaml.Documents file, Edit edit) {
        if (rewritesTheFile()) {
            Map<String, @Nullable Object> manifest = read(file.printAll());
            return changed(manifest, edit) ? dump(manifest) : null;
        }
        YamlDocument document = YamlDocument.parse(file);
        Object read = document.toJs();
        if (read != null && !(read instanceof Map)) {
            throw new IllegalArgumentException("pnpm-workspace.yaml is not a mapping");
        }
        Map<String, @Nullable Object> manifest = read == null ? new LinkedHashMap<>() : asMap(read);
        Object original = captureKeyOrder(manifest);
        if (!changed(manifest, edit)) {
            return null;
        }
        write(document, original, manifest);
        return document.toString();
    }

    private static boolean changed(Map<String, @Nullable Object> manifest, Edit edit) {
        if (!edit.apply(manifest)) {
            return false;
        }
        if (manifest.isEmpty()) {
            throw new IllegalArgumentException("pnpm would delete pnpm-workspace.yaml, which it leaves empty");
        }
        return true;
    }

    private static @Nullable Object captureKeyOrder(@Nullable Object value) {
        if (!(value instanceof Map)) {
            return null;
        }
        Map<String, @Nullable Object> order = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> entry : asMap(value).entrySet()) {
            order.put(entry.getKey(), captureKeyOrder(entry.getValue()));
        }
        return order;
    }

    /**
     * {@code readWorkspaceManifest} as the release reads {@code text}, empty for an empty file; an
     * {@link IllegalArgumentException} where pnpm rejects it.
     */
    public Map<String, @Nullable Object> read(String text) {
        try {
            Map<String, @Nullable Object> manifest = WorkspaceManifest.readWorkspaceManifest(text,
                    requireInstalls());
            return manifest == null ? new LinkedHashMap<>() : manifest;
        } catch (PnpmError | JsYaml.YamlException e) {
            throw new IllegalArgumentException("pnpm-workspace.yaml is not YAML pnpm reads: " + e.getMessage(), e);
        }
    }

    /**
     * writeManifestFile: the manifest sorted where the release sorts it ({@code sortKeysByPriority}, packages first),
     * dumped by write-yaml-file under the release's options.
     */
    public String dump(Map<String, @Nullable Object> manifest) {
        PnpmRelease release = requireInstalls();
        try {
            Map<String, @Nullable Object> sorted = sortsTheWorkspaceManifest(release) ?
                    KeySorting.sortKeysByPriority(Collections.singletonMap("packages", 0),
                            sortsEveryLevelOfTheWorkspaceManifest(release), manifest) : manifest;
            Supplier<JsYamlDumper.Release> jsYaml = () -> bundlesJsYaml007(release) ? JsYamlDumper.Release.V0_0_7 :
                    JsYamlDumper.Release.V0_0_9;
            return dumpsUnderOptions(release) ?
                    JsYamlDumper.dump(sorted, separatesTheWorkspaceManifestPairsByBlankLines(release), jsYaml) :
                    JsYamlDumper.dumpWithTheDefaultOptions(sorted, jsYaml);
        } catch (CannotKnow e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private PnpmRelease requireInstalls() {
        if (installs == null) {
            throw new IllegalStateException("pnpm 10's writer before 10.31.0 is asked of the release");
        }
        return installs;
    }

    /**
     * {@code reorderRecursive}: the index among a level's {@code keys} a new {@code key} takes, sorted in where the
     * keys are sorted (packages first or not) and last otherwise; pnpm 10 sorts every level, packages first.
     */
    public int insertionIndex(List<String> keys, String key) {
        if (release >= 11 && !sorted(keys)) {
            return keys.size();
        }
        boolean packagesFirst = release < 11 || keys.isEmpty() || "packages".equals(keys.get(0));
        int at = 0;
        for (String existing : keys) {
            if (compare(existing, key, packagesFirst) < 0) {
                at++;
            }
        }
        return at;
    }

    /**
     * The rest of updateWorkspaceManifest ({@code original} is captureKeyOrder's): pnpm 10's sortKeysByPriority or 11's
     * reorderRecursive, patchDocument, then for 11 propagateBlankLinesToNewPairs; the document then written by the
     * release's yaml.
     */
    public void write(YamlDocument document, @Nullable Object original, Map<String, @Nullable Object> manifest) {
        document.writtenBy(this::writes);
        if (release < 11) {
            document.patch(sorted(manifest));
            return;
        }
        document.patch(reordered(original, manifest));
        propagateBlankLinesToNewPairs(document, original instanceof Map ? EcmaScript.keys(asMap(original)) :
                Collections.emptyList());
    }

    // whether the yaml that writes the document is {@code yaml}, asked of a release only where the releases write
    // otherwise, which where its releases differ is no document written as pnpm writes it; without a release, pnpm
    // 11.2.2's 2.9.0, and for pnpm 10's writer 2.8.3 (10.33.4 and later bundle 2.8.4, not told apart here)
    private boolean writes(YamlDocument.Release yaml) {
        if (installs == null) {
            return yaml == (release < 11 ? YamlDocument.Release.V2_8_3 : YamlDocument.Release.V2_9_0);
        }
        try {
            switch (yaml) {
                case V2_8_1:
                    return !installs.writesNegativeZero();
                case V2_9_0:
                    return installs.padsTheFractionDigitsOfANegativeNumber();
                default:
                    return installs.writesNegativeZero() && !installs.padsTheFractionDigitsOfANegativeNumber();
            }
        } catch (CannotKnow e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private @Nullable Object sorted(@Nullable Object value) {
        if (value instanceof List) {
            List<@Nullable Object> items = new ArrayList<>();
            for (Object item : (List<?>) value) {
                items.add(sorted(item));
            }
            return items;
        }
        if (!(value instanceof Map)) {
            return value;
        }
        List<String> keys = new ArrayList<>();
        for (String key : EcmaScript.keys(asMap(value))) {
            keys.add(insertionIndex(keys, key), key);
        }
        Map<String, @Nullable Object> result = new LinkedHashMap<>();
        for (String key : keys) {
            result.put(key, sorted(asMap(value).get(key)));
        }
        return result;
    }

    private @Nullable Object reordered(@Nullable Object original, @Nullable Object current) {
        if (!(current instanceof Map)) {
            return current;
        }
        Map<String, @Nullable Object> order = original instanceof Map ? asMap(original) : new LinkedHashMap<>();
        List<String> keys = new ArrayList<>();
        for (String key : EcmaScript.keys(order)) {
            if (asMap(current).containsKey(key)) {
                keys.add(key);
            }
        }
        for (String key : EcmaScript.keys(asMap(current))) {
            if (!order.containsKey(key)) {
                keys.add(insertionIndex(keys, key), key);
            }
        }
        Map<String, @Nullable Object> result = new LinkedHashMap<>();
        for (String key : keys) {
            result.put(key, reordered(order.get(key), asMap(current).get(key)));
        }
        return result;
    }

    /**
     * {@code propagateBlankLinesToNewPairs}: a top-level pair the document did not hold before gets a blank line where
     * the document separates its pairs by them, or where its neighbour has one.
     */
    void propagateBlankLinesToNewPairs(YamlDocument document, List<String> originalKeys) {
        List<String> items = document.keys();
        Set<String> original = new HashSet<>(originalKeys);
        String originalFirst = originalKeys.isEmpty() ? null : originalKeys.get(0);
        int nonFirst = 0;
        int nonFirstWithBlank = 0;
        for (int i = 0; i < items.size(); i++) {
            if (original.contains(items.get(i)) && !items.get(i).equals(originalFirst)) {
                nonFirst++;
                nonFirstWithBlank += document.blankBefore(i) ? 1 : 0;
            }
        }
        boolean blankLineStyle = nonFirst > 0 && nonFirstWithBlank == nonFirst;
        for (int i = 1; i < items.size(); i++) {
            if (document.blankBefore(i) || !blankLineStyle && original.contains(items.get(i))) {
                continue;
            }
            boolean last = i + 1 == items.size();
            if (blankLineStyle || !last && document.blankBefore(i + 1) || last && document.blankBefore(i - 1)) {
                document.blankLineBefore(i);
            }
        }
    }

    /**
     * {@code updateWorkspaceManifest} patches the manifest into pnpm-workspace.yaml's document, its comments and
     * formatting kept, from 10.31.0 (pnpm/pnpm#10402); before, write-yaml-file writes the whole manifest anew with
     * js-yaml's dump.
     */
    private static boolean patchesTheWorkspaceManifestDocument(PnpmRelease release) {
        return release.atLeast(10, 31, 0);
    }

    /**
     * Before 10.31.0, write-yaml-file dumps pnpm-workspace.yaml without wrapping a line, in no compat mode and without
     * anchors ({@code lineWidth: -1}, {@code noCompatMode}, {@code noRefs}) from 10.8.0; before, under js-yaml's
     * defaults.
     */
    private static boolean dumpsUnderOptions(PnpmRelease release) {
        return release.atLeast(10, 8, 0);
    }

    /**
     * Before 10.31.0, write-yaml-file's dump of pnpm-workspace.yaml puts a blank line before each top-level pair
     * ({@code blankLines}) in 10.8.0 to 10.9.x and from 10.12.0; 10.10.0 dropped it, and the writer
     * {@code pnpm add} gained for catalogs took it again.
     */
    private static boolean separatesTheWorkspaceManifestPairsByBlankLines(PnpmRelease release) {
        return release.atLeast(10, 12, 0) || release.atLeast(10, 8, 0) && !release.atLeast(10, 10, 0);
    }

    /**
     * Before 10.31.0, the manifest is sorted before it is dumped ({@code sortKeysByPriority}, packages first) from
     * 10.10.0 (pnpm/pnpm#9453); before, it is dumped in the order it was read in, a new key last.
     */
    private static boolean sortsTheWorkspaceManifest(PnpmRelease release) {
        return release.atLeast(10, 10, 0);
    }

    /**
     * That sort is {@code deep}, every level of the manifest, from 10.13.0 (pnpm/pnpm#9701); before, its top level
     * alone.
     */
    private static boolean sortsEveryLevelOfTheWorkspaceManifest(PnpmRelease release) {
        return release.atLeast(10, 13, 0);
    }

    /**
     * pnpm bundles @zkochan/js-yaml 0.0.7 below 10.14.0, whose dump writes every {@code resolution} value on one
     * line; from 10.14.0, 0.0.9 all but a {@code variations} or {@code binary} one.
     */
    private static boolean bundlesJsYaml007(PnpmRelease release) {
        return !release.atLeast(10, 14, 0);
    }

    /**
     * {@code pnpm add} and {@code pnpm update} write the catalog entries they add or update into
     * pnpm-workspace.yaml from 10.12.0 (pnpm/pnpm#9484, addCatalogs); before, pnpm writes no catalog.
     */
    public static boolean writesCatalogEntries(PnpmRelease release) {
        return release.atLeast(10, 12, 0);
    }

    /**
     * An install applies {@code cleanupUnusedCatalogs} from 10.15.0 (pnpm/pnpm#9793); before, the setting is not
     * read.
     */
    public static boolean cleansUpUnusedCatalogs(PnpmRelease release) {
        return release.atLeast(10, 15, 0);
    }

    /**
     * That cleanup over no projects removes nothing from 10.18.0 (pnpm/pnpm#10005); before, it removes every entry.
     */
    private static boolean keepsTheCatalogsOfNoProjects(PnpmRelease release) {
        return release.atLeast(10, 18, 0);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> asMap(Object value) {
        return (Map<String, @Nullable Object>) value;
    }

    /**
     * updateWorkspaceManifest's {@code cleanupUnusedCatalogs} over installDeps' allProjects, those of {@code projects}
     * (by directory, null unread) the manifest's packages match; true when it removed anything from {@code manifest}.
     */
    public boolean cleanupUnusedCatalogs(Map<String, @Nullable Object> manifest,
                                         Map<String, @Nullable Map<String, @Nullable Object>> projects) {
        List<Map<String, @Nullable Object>> allProjects = new ArrayList<>();
        for (String dir : FindPackages.workspaceProjects(manifest, projects.keySet())) {
            Map<String, @Nullable Object> project = projects.get(dir);
            if (project == null) {
                throw CannotKnow.unread(dir.isEmpty() ? "the root project's manifest" : dir + "'s manifest");
            }
            allProjects.add(project);
        }
        return removePackagesFromWorkspaceCatalog(manifest, allProjects,
                installs == null || keepsTheCatalogsOfNoProjects(installs),
                installs == null ? PnpmRelease.PORTED : installs);
    }

    @SuppressWarnings("unchecked")
    static boolean removePackagesFromWorkspaceCatalog(Map<String, @Nullable Object> manifest,
                                                      List<Map<String, @Nullable Object>> packagesJson,
                                                      boolean keepsTheCatalogsOfNoProjects,
                                                      PnpmRelease release) {
        boolean shouldBeUpdated = false;
        if (packagesJson.isEmpty() && keepsTheCatalogsOfNoProjects ||
            manifest.get("catalog") == null && manifest.get("catalogs") == null) {
            return shouldBeUpdated;
        }
        Map<String, Set<Object>> packageReferences = new HashMap<>();
        for (Map<String, @Nullable Object> pkg : packagesJson) {
            for (String type : DEPENDENCY_TYPES) {
                Object deps = pkg.get(type);
                if (!Js.truthy(deps) || !(deps instanceof Map)) {
                    continue;
                }
                for (String pkgName : Js.keys(deps)) {
                    addPackageReference(packageReferences, pkgName, ((Map<String, ?>) deps).get(pkgName));
                }
            }
        }
        Object overrides = manifest.get("overrides");
        if (overrides instanceof Map) {
            for (String selector : Js.keys(overrides)) {
                Object version = ((Map<String, ?>) overrides).get(selector);
                if (!(version instanceof String)) {
                    throw new JsError(JsError.TYPE_ERROR, "version.startsWith is not a function");
                }
                if (!((String) version).startsWith("catalog:")) {
                    continue;
                }
                String pkgName;
                try {
                    pkgName = ParseOverrides.parsePkgAndParentSelector(selector, release)[1].getName();
                } catch (PnpmError e) {
                    continue;
                }
                addPackageReference(packageReferences, pkgName, version);
            }
        }
        Object catalog = manifest.get("catalog");
        if (Js.truthy(catalog) && catalog instanceof Map) {
            for (String pkg : Js.keys(catalog)) {
                Set<Object> references = packageReferences.get(pkg);
                if (references == null || !references.contains("catalog:")) {
                    ((Map<String, ?>) catalog).remove(pkg);
                    shouldBeUpdated = true;
                }
            }
            if (((Map<?, ?>) catalog).isEmpty()) {
                manifest.remove("catalog");
                shouldBeUpdated = true;
            }
        }
        Object catalogs = manifest.get("catalogs");
        if (Js.truthy(catalogs) && catalogs instanceof Map) {
            List<String> catalogsToRemove = new ArrayList<>();
            for (String catalogName : Js.keys(catalogs)) {
                Object named = ((Map<String, ?>) catalogs).get(catalogName);
                if (!Js.truthy(named) || !(named instanceof Map)) {
                    continue;
                }
                for (String pkg : Js.keys(named)) {
                    Set<Object> references = packageReferences.get(pkg);
                    if (references == null || !references.contains("catalog:" + catalogName) &&
                                              !references.contains("catalog:")) {
                        ((Map<String, ?>) named).remove(pkg);
                        shouldBeUpdated = true;
                    }
                }
                if (((Map<?, ?>) named).isEmpty()) {
                    catalogsToRemove.add(catalogName);
                    shouldBeUpdated = true;
                }
            }
            for (String catalogName : catalogsToRemove) {
                ((Map<String, ?>) catalogs).remove(catalogName);
            }
            if (((Map<?, ?>) catalogs).isEmpty()) {
                manifest.remove("catalogs");
                shouldBeUpdated = true;
            }
        }
        return shouldBeUpdated;
    }

    private static void addPackageReference(Map<String, Set<Object>> packageReferences, String pkgName,
                                            @Nullable Object version) {
        packageReferences.computeIfAbsent(pkgName, k -> new HashSet<>()).add(version == null ? "undefined" : version);
    }

    // detectKeyLayout: alphabetical after an optional leading `packages`, by lexCompare
    private static boolean sorted(List<String> keys) {
        int start = !keys.isEmpty() && "packages".equals(keys.get(0)) ? 1 : 0;
        for (int i = start + 1; i < keys.size(); i++) {
            if (KeySorting.lexCompare(keys.get(i - 1), keys.get(i)) > 0) {
                return false;
            }
        }
        return true;
    }

    private static int compare(String left, String right, boolean packagesFirst) {
        if (packagesFirst && "packages".equals(left) != "packages".equals(right)) {
            return "packages".equals(left) ? -1 : 1;
        }
        return KeySorting.lexCompare(left, right);
    }
}
