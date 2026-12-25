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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.internal.lock.RootRelativePath;
import org.openrewrite.javascript.internal.lock.V8Sort;
import org.openrewrite.javascript.semver.NodeSemver;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Port of @pnpm/hooks.read-package-hook (pnpm 11.2.2), with @pnpm/deps.peer-range.
 */
final class ReadPackageHook {

    private static final String COMPAT_DB = "compat-db.json.gz";
    private static final String COMPAT_DB_207 = "compat-db-2.0.7.json.gz";
    private static @Nullable Map<String, @Nullable Object> compatPackageExtensions;
    private static final Map<String, Map<String, @Nullable Object>> olderCompatPackageExtensions = new HashMap<>();
    private static @Nullable List<Map.Entry<String, @Nullable Object>> compatPackageExtensionEntries;
    private static @Nullable List<Map.Entry<String, @Nullable Object>> compatPackageExtensionEntries207;
    private static final Map<String, Set<@Nullable String>> compatPackageNamesChanged = new HashMap<>();

    private final List<Hook> hooks;

    /**
     * The hooks of a project's manifest (11.28.1), the same as {@link #hooks} where null.
     */
    private final @Nullable List<Hook> projectHooks;

    private interface Hook {
        Map<String, @Nullable Object> apply(Map<String, @Nullable Object> manifest, @Nullable String dir);
    }

    private ReadPackageHook(List<Hook> hooks) {
        this(hooks, null);
    }

    private ReadPackageHook(List<Hook> hooks, @Nullable List<Hook> projectHooks) {
        this.hooks = hooks;
        this.projectHooks = projectHooks;
    }

    /**
     * {@code createReadPackageHook}, null when no hook applies; {@code lockfileDir} is where relative override
     * targets start.
     */
    static @Nullable ReadPackageHook createReadPackageHook(boolean ignoreCompatibilityDb, String lockfileDir,
                                                           List<ParseOverrides.VersionOverride> overrides,
                                                           @Nullable Object ignoredOptionalDependencies,
                                                           @Nullable Object packageExtensions) {
        return createReadPackageHook(ignoreCompatibilityDb, lockfileDir, overrides, ignoredOptionalDependencies,
                packageExtensions, PnpmRelease.PORTED);
    }

    /**
     * {@link #createReadPackageHook(boolean, String, List, Object, Object)} as {@code release} makes it.
     */
    static @Nullable ReadPackageHook createReadPackageHook(boolean ignoreCompatibilityDb, String lockfileDir,
                                                           List<ParseOverrides.VersionOverride> overrides,
                                                           @Nullable Object ignoredOptionalDependencies,
                                                           @Nullable Object packageExtensions,
                                                           PnpmRelease release) {
        return createReadPackageHook(ignoreCompatibilityDb, lockfileDir, lockfileDir, overrides, null,
                ignoredOptionalDependencies, packageExtensions, release);
    }

    /**
     * {@link #createReadPackageHook(boolean, String, List, Object, Object, PnpmRelease)} whose relative override
     * targets start at {@code overridesRootDir} from 11.28.11
     * ({@link PnpmRelease#startsOverridePathsAtTheWorkspaceRoot}), and whose selectors match a {@code catalog:}
     * dependency by {@code catalogs} from 11.28.12 ({@link PnpmRelease#matchesAnOverrideByTheCatalogEntry}).
     */
    static @Nullable ReadPackageHook createReadPackageHook(
            boolean ignoreCompatibilityDb, String lockfileDir, String overridesRootDir,
            List<ParseOverrides.VersionOverride> overrides,
            @Nullable Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
            @Nullable Object ignoredOptionalDependencies, @Nullable Object packageExtensions, PnpmRelease release) {
        List<Hook> hooks = new ArrayList<>();
        @SuppressWarnings("unchecked")
        Map<String, @Nullable Object> userExtensions = packageExtensions instanceof Map &&
                                                       !((Map<?, ?>) packageExtensions).isEmpty() ?
                (Map<String, @Nullable Object>) packageExtensions : null;
        Hook extender = packageExtender(ignoreCompatibilityDb, userExtensions, release,
                CompatibilityDatabase.V2_0_6);
        if (extender != null && !ignoreCompatibilityDb && release.usesCompatibilityDatabase206()) {
            extender = compatibilityDatabaseOfTheRelease(extender,
                    packageExtender(false, userExtensions, release, CompatibilityDatabase.V2_0_7),
                    packageExtender(false, userExtensions, release, CompatibilityDatabase.V2_0_7_AND_PNPM), release);
        }
        List<Hook> projectHooks = null;
        if (!ignoreCompatibilityDb && release.extendsOnlyDependenciesByTheCompatibilityDatabase()) {
            projectHooks = new ArrayList<>();
            Hook userExtender = packageExtender(true, userExtensions, release, CompatibilityDatabase.V2_0_6);
            if (userExtender != null) {
                projectHooks.add(userExtender);
            }
        }
        if (extender != null) {
            hooks.add(extender);
        }
        List<Hook> rest = new ArrayList<>();
        if (!overrides.isEmpty()) {
            rest.add(createVersionsOverrider(overrides, catalogs, lockfileDir, overridesRootDir, release));
        }
        if (ignoredOptionalDependencies instanceof List && !((List<?>) ignoredOptionalDependencies).isEmpty()) {
            List<String> toBeRemoved = new ArrayList<>();
            for (Object pattern : (List<?>) ignoredOptionalDependencies) {
                toBeRemoved.add(Js.string(pattern));
            }
            rest.add(createOptionalDependenciesRemover(toBeRemoved, release));
        }
        hooks.addAll(rest);
        if (projectHooks != null) {
            projectHooks.addAll(rest);
        }
        return hooks.isEmpty() ? null : new ReadPackageHook(hooks, projectHooks);
    }

    private static final String[] PACKAGE_EXTENSION_FIELDS = {"dependencies", "optionalDependencies",
            "peerDependencies", "peerDependenciesMeta"};

    /**
     * The compatibility database a pnpm 11 release applies: @yarnpkg/extensions 2.0.6, 2.0.7 from 11.19.0, and from
     * 11.21.0 pnpm's own entries after it (pnpm/pnpm#13727).
     */
    enum CompatibilityDatabase {
        V2_0_6, V2_0_7, V2_0_7_AND_PNPM
    }

    // createReadPackageHook.ts' pnpmCompatPackageExtensions (11.21.0)
    private static final List<Map.Entry<String, @Nullable Object>> PNPM_COMPAT_PACKAGE_EXTENSIONS = Arrays.asList(
            new AbstractMap.SimpleImmutableEntry<>("@angular/build@*", dependencies("tslib", "^2.3.0")),
            new AbstractMap.SimpleImmutableEntry<>("@nuxt/vite-builder@>=4.0.0 <4.5.0",
                    dependencies("unplugin", "^2.3.5")),
            new AbstractMap.SimpleImmutableEntry<>("@nuxt/vite-builder@>=4.5.0", dependencies("unplugin", "^3.3.0")));

    private static Map<String, @Nullable Object> dependencies(String name, String range) {
        Map<String, @Nullable Object> extension = new LinkedHashMap<>();
        extension.put("dependencies", Collections.singletonMap(name, range));
        return extension;
    }

    private static @Nullable Hook packageExtender(boolean ignoreCompatibilityDb,
                                                  @Nullable Map<String, @Nullable Object> userExtensions,
                                                  PnpmRelease release, CompatibilityDatabase database) {
        List<Hook> extenders = new ArrayList<>();
        if (!ignoreCompatibilityDb) {
            extenders.add(createPackageExtender(database == CompatibilityDatabase.V2_0_6 ?
                    compatPackageExtensions(release) : toMap(compatPackageExtensionEntries(database)), release));
        }
        if (userExtensions != null) {
            extenders.add(createPackageExtender(userExtensions, release));
        }
        return extenders.isEmpty() ? null : mergedPackageExtender(extenders, ignoreCompatibilityDb, userExtensions,
                release, database);
    }

    /**
     * The extender of @yarnpkg/extensions 2.0.6, from 11.19.0 2.0.7 ({@link PnpmRelease#usesCompatibilityDatabase207})
     * and from 11.21.0 pnpm's own entries after it ({@link PnpmRelease#addsPnpmsOwnCompatibilityEntries}), the release
     * asked only for a package a selector they change names, where they extend it differently.
     */
    private static Hook compatibilityDatabaseOfTheRelease(Hook extender206, @Nullable Hook extender207,
                                                          @Nullable Hook extender207AndPnpm, PnpmRelease release) {
        Set<@Nullable String> changedIn207 = compatPackageNamesChanged(CompatibilityDatabase.V2_0_6,
                CompatibilityDatabase.V2_0_7);
        Set<@Nullable String> changedByPnpm = compatPackageNamesChanged(CompatibilityDatabase.V2_0_7,
                CompatibilityDatabase.V2_0_7_AND_PNPM);
        return (manifest, dir) -> {
            Object name = manifest.get("name");
            String pkgName = name instanceof String ? (String) name : null;
            if (extender207 == null || extender207AndPnpm == null ||
                !changedIn207.contains(pkgName) && !changedByPnpm.contains(pkgName)) {
                return extender206.apply(manifest, dir);
            }
            Map<String, @Nullable Object> via206 = extender206.apply(deepCopy(manifest), dir);
            Map<String, @Nullable Object> via207 = extender207.apply(deepCopy(manifest), dir);
            Map<String, @Nullable Object> via207AndPnpm = extender207AndPnpm.apply(deepCopy(manifest), dir);
            if (!Js.jsonStringify(via207).equals(Js.jsonStringify(via207AndPnpm)) &&
                release.addsPnpmsOwnCompatibilityEntries()) {
                return via207AndPnpm;
            }
            return Js.jsonStringify(via206).equals(Js.jsonStringify(via207)) ||
                   release.usesCompatibilityDatabase207() ? via207 : via206;
        };
    }

    /**
     * The package extensions' hook: 11.2.2's compatibility database extender (its last entry of a selector) and the
     * project's after it; from 11.7.0 one extender over getEffectivePackageExtensions, which merges the entries of a
     * selector, the first one's keys winning (PnpmRelease#mergesThePackageExtensionsOfASelector). The two differ
     * only for a package a selector named more than once matches, the release asked where they extend it otherwise.
     */
    @SuppressWarnings("unchecked")
    private static Hook mergedPackageExtender(List<Hook> extenders, boolean ignoreCompatibilityDb,
                                              @Nullable Map<String, @Nullable Object> userExtensions,
                                              PnpmRelease release, CompatibilityDatabase database) {
        if (!release.usesCompatibilityDatabase206()) {
            return (manifest, dir) -> {
                Map<String, @Nullable Object> extended = manifest;
                for (Hook extender : extenders) {
                    extended = extender.apply(extended, dir);
                }
                return extended;
            };
        }
        List<Map.Entry<String, @Nullable Object>> entries = new ArrayList<>();
        if (!ignoreCompatibilityDb) {
            entries.addAll(compatPackageExtensionEntries(database));
        }
        if (userExtensions != null) {
            for (String selector : Js.keys(userExtensions)) {
                entries.add(new AbstractMap.SimpleEntry<>(selector, userExtensions.get(selector)));
            }
        }
        Set<String> seen = new HashSet<>();
        Set<@Nullable String> mergedNames = new HashSet<>();
        for (Map.Entry<String, @Nullable Object> entry : entries) {
            if (!seen.add(entry.getKey())) {
                mergedNames.add(ParseOverrides.parseWantedDependency(entry.getKey()).getAlias());
            }
        }
        Hook legacy = (manifest, dir) -> {
            Map<String, @Nullable Object> extended = manifest;
            for (Hook extender : extenders) {
                extended = extender.apply(extended, dir);
            }
            return extended;
        };
        if (mergedNames.isEmpty()) {
            return legacy;
        }
        Map<String, @Nullable Object> effective = new LinkedHashMap<>();
        RuntimeException failure = null;
        try {
            for (Map.Entry<String, @Nullable Object> entry : entries) {
                effective.put(entry.getKey(), mergePackageExtension(
                        (Map<String, @Nullable Object>) effective.get(entry.getKey()), entry.getValue()));
            }
        } catch (JsError e) {
            failure = e;
        }
        RuntimeException mergeFailure = failure;
        Hook merged = mergeFailure == null ? createPackageExtender(effective, release) : null;
        return (manifest, dir) -> {
            Object name = manifest.get("name");
            if (!mergedNames.contains(name instanceof String ? (String) name : null)) {
                return legacy.apply(manifest, dir);
            }
            if (mergeFailure != null) {
                if (release.mergesThePackageExtensionsOfASelector()) {
                    throw mergeFailure;
                }
                return legacy.apply(manifest, dir);
            }
            Map<String, @Nullable Object> viaLegacy = legacy.apply(deepCopy(manifest), dir);
            Map<String, @Nullable Object> viaMerged = merged.apply(deepCopy(manifest), dir);
            return Js.jsonStringify(viaLegacy).equals(Js.jsonStringify(viaMerged)) ||
                   release.mergesThePackageExtensionsOfASelector() ? viaMerged : viaLegacy;
        };
    }

    // createReadPackageHook.ts' mergePackageExtension of 11.7.0: the earlier entry's keys win
    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> mergePackageExtension(@Nullable Map<String, @Nullable Object> previous,
                                                                      @Nullable Object next) {
        if (previous == null) {
            return clonePackageExtension(next);
        }
        Map<String, @Nullable Object> merged = clonePackageExtension(previous);
        for (String field : PACKAGE_EXTENSION_FIELDS) {
            Object nextField = property(next, field);
            if (nextField == null || nextField == Js.UNDEFINED) {
                continue;
            }
            Map<String, @Nullable Object> values = new LinkedHashMap<>();
            spread(values, nextField);
            spread(values, merged.get(field));
            merged.put(field, values);
        }
        return merged;
    }

    private static Map<String, @Nullable Object> clonePackageExtension(@Nullable Object packageExtension) {
        Map<String, @Nullable Object> cloned = new LinkedHashMap<>();
        for (String field : PACKAGE_EXTENSION_FIELDS) {
            Object value = property(packageExtension, field);
            if (value == null || value == Js.UNDEFINED) {
                continue;
            }
            Map<String, @Nullable Object> values = new LinkedHashMap<>();
            spread(values, value);
            cloned.put(field, values);
        }
        return cloned;
    }

    // packageExtension[field]: undefined of anything but null and undefined, which throw
    @SuppressWarnings("unchecked")
    private static @Nullable Object property(@Nullable Object packageExtension, String field) {
        if (packageExtension == null || packageExtension == Js.UNDEFINED) {
            throw new JsError(JsError.TYPE_ERROR, "Cannot read properties of " +
                                                  (packageExtension == null ? "null" : "undefined") +
                                                  " (reading '" + field + "')");
        }
        return packageExtension instanceof Map ? ((Map<String, @Nullable Object>) packageExtension).get(field) : null;
    }

    static ReadPackageHook packageExtender(Map<String, @Nullable Object> packageExtensions) {
        return new ReadPackageHook(Collections.singletonList(createPackageExtender(packageExtensions,
                PnpmRelease.PORTED)));
    }

    static ReadPackageHook versionsOverrider(List<ParseOverrides.VersionOverride> overrides, String rootDir) {
        return versionsOverrider(overrides, null, rootDir, PnpmRelease.PORTED);
    }

    static ReadPackageHook versionsOverrider(
            List<ParseOverrides.VersionOverride> overrides,
            @Nullable Map<String, @Nullable Map<String, @Nullable Object>> catalogs, String rootDir,
            PnpmRelease release) {
        return new ReadPackageHook(Collections.singletonList(createVersionsOverrider(overrides, catalogs, rootDir,
                rootDir, release)));
    }

    static ReadPackageHook optionalDependenciesRemover(List<String> toBeRemoved) {
        return new ReadPackageHook(Collections.singletonList(createOptionalDependenciesRemover(toBeRemoved,
                PnpmRelease.PORTED)));
    }

    static ReadPackageHook of(UnaryOperator<Map<String, @Nullable Object>> hook) {
        return new ReadPackageHook(Collections.singletonList((manifest, dir) -> hook.apply(manifest)));
    }

    ReadPackageHook then(UnaryOperator<Map<String, @Nullable Object>> hook) {
        List<Hook> all = new ArrayList<>(hooks);
        all.add((manifest, dir) -> hook.apply(manifest));
        List<Hook> allOfAProject = null;
        if (projectHooks != null) {
            allOfAProject = new ArrayList<>(projectHooks);
            allOfAProject.add((manifest, dir) -> hook.apply(manifest));
        }
        return new ReadPackageHook(all, allOfAProject);
    }

    /**
     * The hooks over a copy of the manifest ({@code clone(manifest)}), each over the one before's result.
     */
    Map<String, @Nullable Object> apply(Map<String, @Nullable Object> manifest, @Nullable String dir) {
        Map<String, @Nullable Object> pkg = deepCopy(manifest);
        for (Hook hook : dir != null && projectHooks != null ? projectHooks : hooks) {
            pkg = hook.apply(pkg, dir);
        }
        return pkg;
    }

    @SuppressWarnings("unchecked")
    static Map<String, @Nullable Object> deepCopy(Map<String, @Nullable Object> manifest) {
        return (Map<String, @Nullable Object>) copy(manifest);
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Object copy(@Nullable Object value) {
        if (value instanceof Map) {
            Map<String, @Nullable Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, @Nullable Object> entry : ((Map<String, @Nullable Object>) value).entrySet()) {
                out.put(entry.getKey(), copy(entry.getValue()));
            }
            return out;
        }
        if (value instanceof List) {
            List<@Nullable Object> out = new ArrayList<>();
            for (Object item : (List<?>) value) {
                out.add(copy(item));
            }
            return out;
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    static synchronized Map<String, @Nullable Object> compatPackageExtensions(PnpmRelease release) {
        if (release.usesCompatibilityDatabase206()) {
            return compatPackageExtensions();
        }
        String resource = release.usesCompatibilityDatabase203() ? "compat-db-2.0.3.json.gz" :
                release.usesCompatibilityDatabase201() ? "compat-db-2.0.1.json.gz" : "compat-db-2.0.0-rc.22.json.gz";
        return olderCompatPackageExtensions.computeIfAbsent(resource, name -> {
            Map<String, @Nullable Object> extensions = new LinkedHashMap<>();
            for (Object entry : (List<Object>) Manifests.parseValue(readResource(name), name)) {
                List<Object> pair = (List<Object>) entry;
                extensions.put((String) pair.get(0), pair.get(1));
            }
            return extensions;
        });
    }

    static synchronized Map<String, @Nullable Object> compatPackageExtensions() {
        if (compatPackageExtensions == null) {
            compatPackageExtensions = toMap(compatPackageExtensionEntries());
        }
        return compatPackageExtensions;
    }

    private static Map<String, @Nullable Object> toMap(List<Map.Entry<String, @Nullable Object>> entries) {
        Map<String, @Nullable Object> extensions = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> entry : entries) {
            extensions.put(entry.getKey(), entry.getValue());
        }
        return extensions;
    }

    /**
     * The compatibility database's entries as @yarnpkg/extensions lists them, a selector more than once among them.
     */
    static synchronized List<Map.Entry<String, @Nullable Object>> compatPackageExtensionEntries() {
        if (compatPackageExtensionEntries == null) {
            compatPackageExtensionEntries = readEntries(COMPAT_DB);
        }
        return compatPackageExtensionEntries;
    }

    static synchronized List<Map.Entry<String, @Nullable Object>> compatPackageExtensionEntries(
            CompatibilityDatabase database) {
        if (database == CompatibilityDatabase.V2_0_6) {
            return compatPackageExtensionEntries();
        }
        if (compatPackageExtensionEntries207 == null) {
            compatPackageExtensionEntries207 = readEntries(COMPAT_DB_207);
        }
        if (database == CompatibilityDatabase.V2_0_7) {
            return compatPackageExtensionEntries207;
        }
        List<Map.Entry<String, @Nullable Object>> withPnpm = new ArrayList<>(compatPackageExtensionEntries207);
        withPnpm.addAll(PNPM_COMPAT_PACKAGE_EXTENSIONS);
        return withPnpm;
    }

    // the package names of the selectors whose entries the two databases do not share
    private static synchronized Set<@Nullable String> compatPackageNamesChanged(CompatibilityDatabase from,
                                                                                CompatibilityDatabase to) {
        return compatPackageNamesChanged.computeIfAbsent(from + " " + to, key -> {
            Set<String> fromEntries = entryKeys(compatPackageExtensionEntries(from));
            Set<String> toEntries = entryKeys(compatPackageExtensionEntries(to));
            Set<@Nullable String> names = new HashSet<>();
            for (Map.Entry<String, @Nullable Object> entry : compatPackageExtensionEntries(to)) {
                if (!fromEntries.contains(entry.getKey() + " " + Js.jsonStringify(entry.getValue()))) {
                    names.add(ParseOverrides.parseWantedDependency(entry.getKey()).getAlias());
                }
            }
            for (Map.Entry<String, @Nullable Object> entry : compatPackageExtensionEntries(from)) {
                if (!toEntries.contains(entry.getKey() + " " + Js.jsonStringify(entry.getValue()))) {
                    names.add(ParseOverrides.parseWantedDependency(entry.getKey()).getAlias());
                }
            }
            return names;
        });
    }

    private static Set<String> entryKeys(List<Map.Entry<String, @Nullable Object>> entries) {
        Set<String> keys = new HashSet<>();
        for (Map.Entry<String, @Nullable Object> entry : entries) {
            keys.add(entry.getKey() + " " + Js.jsonStringify(entry.getValue()));
        }
        return keys;
    }

    @SuppressWarnings("unchecked")
    private static List<Map.Entry<String, @Nullable Object>> readEntries(String resource) {
        List<Map.Entry<String, @Nullable Object>> list = new ArrayList<>();
        for (Object entry : (List<Object>) Manifests.parseValue(readResource(resource), resource)) {
            List<Object> pair = (List<Object>) entry;
            list.add(new AbstractMap.SimpleImmutableEntry<>((String) pair.get(0), pair.get(1)));
        }
        return Collections.unmodifiableList(list);
    }

    private static String readResource(String resource) {
        try (InputStream raw = ReadPackageHook.class.getResourceAsStream(resource)) {
            if (raw == null) {
                throw new IllegalStateException(resource + " is missing from the classpath");
            }
            try (InputStream in = new GZIPInputStream(raw)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Value
    private static class PackageExtension {
        @Nullable
        Object extension;

        @Nullable
        String range;
    }

    // createPackageExtender: extensions by package name, each with its range
    @SuppressWarnings("unchecked")
    private static Hook createPackageExtender(Map<String, @Nullable Object> packageExtensions, PnpmRelease release) {
        Map<@Nullable String, List<PackageExtension>> extensionsByPkgName = new LinkedHashMap<>();
        for (String selector : Js.keys(packageExtensions)) {
            Object packageExtension = packageExtensions.get(selector);
            ParseOverrides.ParsedWantedDependency wanted = ParseOverrides.parseWantedDependency(selector);
            extensionsByPkgName.computeIfAbsent(wanted.getAlias(), a -> new ArrayList<>())
                    .add(new PackageExtension(packageExtension, wanted.getBareSpecifier()));
        }
        return (manifest, dir) -> {
            Object name = manifest.get("name");
            List<PackageExtension> extensions = extensionsByPkgName.get(name instanceof String ? (String) name :
                    null);
            if (extensions == null) {
                return manifest;
            }
            for (PackageExtension extension : extensions) {
                String range = extension.getRange();
                if (range != null && !release.underSemver(semver -> NodeSemver.satisfies(manifest.get("version"),
                        range, NodeSemver.Options.DEFAULT.release(semver)))) {
                    continue;
                }
                if (!(extension.getExtension() instanceof Map)) {
                    continue;
                }
                Map<String, @Nullable Object> packageExtension =
                        (Map<String, @Nullable Object>) extension.getExtension();
                for (String field : new String[]{"dependencies", "optionalDependencies", "peerDependencies",
                        "peerDependenciesMeta"}) {
                    Object fromExtension = packageExtension.get(field);
                    if (!Js.truthy(fromExtension)) {
                        continue;
                    }
                    Map<String, @Nullable Object> merged = new LinkedHashMap<>();
                    spread(merged, fromExtension);
                    spread(merged, manifest.get(field));
                    manifest.put(field, Js.ordered(merged));
                }
            }
            return manifest;
        };
    }

    @SuppressWarnings("unchecked")
    private static void spread(Map<String, @Nullable Object> into, @Nullable Object value) {
        if (value instanceof Map) {
            for (String key : Js.keys((Map<String, @Nullable Object>) value)) {
                into.put(key, ((Map<String, @Nullable Object>) value).get(key));
            }
        } else if (value instanceof String) {
            for (int i = 0; i < ((String) value).length(); i++) {
                into.put(String.valueOf(i), String.valueOf(((String) value).charAt(i)));
            }
        } else if (value instanceof List) {
            for (int i = 0; i < ((List<?>) value).size(); i++) {
                into.put(String.valueOf(i), ((List<?>) value).get(i));
            }
        }
    }

    private static final class VersionOverride {
        private static final Pattern FILESPEC = Pattern.compile("^(?:[./]|~/|[a-z]:)", Pattern.CASE_INSENSITIVE);
        private static final Pattern DRIVE_LETTER_PREFIX = Pattern.compile("^[a-z]:", Pattern.CASE_INSENSITIVE);
        private static final Pattern TARBALL_FILENAME = Pattern.compile("\\.(?:tgz|tar\\.gz|tar)$",
                Pattern.CASE_INSENSITIVE);
        private static final Pattern HOME_RELATIVE = Pattern.compile("^~[/\\\\]");

        final ParseOverrides.VersionOverride override;
        final @Nullable String protocol;
        final @Nullable String pkgPath;
        final String lockfileDir;
        final String overridesRootDir;
        final PnpmRelease release;

        VersionOverride(ParseOverrides.VersionOverride override, String lockfileDir, String overridesRootDir,
                        PnpmRelease release) {
            this.override = override;
            this.lockfileDir = lockfileDir;
            this.overridesRootDir = overridesRootDir;
            this.release = release;
            String spec = override.getNewBareSpecifier();
            if (spec.startsWith("file:")) {
                protocol = "file:";
            } else if (spec.startsWith("link:")) {
                protocol = "link:";
            } else if (spec.startsWith("workspace:.") && release.anchorsAWorkspacePathOverrideAtTheRoot()) {
                protocol = "workspace:";
            } else if (!DRIVE_LETTER_PREFIX.matcher(spec).find() && FILESPEC.matcher(spec).find()) {
                protocol = "";
            } else {
                protocol = null;
            }
            pkgPath = protocol == null ? null : spec.substring(protocol.length());
        }

        /**
         * resolveOverriddenBareSpecifier: the override's specifier as the package in {@code pkgDir} takes it; from
         * 11.27.1 a bare path is anchored at the root like a {@code file:} or {@code link:} one, a {@code ~} path is
         * not, and the package's own directory renders {@code .}
         * (PnpmRelease#measuresABarePathOverrideFromTheWorkspace), asked where the two differ.
         */
        String resolve(@Nullable String pkgDir) {
            String fromLockfileDir = resolve(lockfileDir, pkgDir);
            if (lockfileDir.equals(overridesRootDir)) {
                return fromLockfileDir;
            }
            String fromOverridesRootDir = resolve(overridesRootDir, pkgDir);
            return fromLockfileDir.equals(fromOverridesRootDir) ||
                   !release.startsOverridePathsAtTheWorkspaceRoot() ? fromLockfileDir : fromOverridesRootDir;
        }

        private String resolve(String rootDir, @Nullable String pkgDir) {
            String spec = override.getNewBareSpecifier();
            if (protocol == null) {
                return spec;
            }
            // 11.28.7's workspace: path, which renders absolute nowhere, a version range as it would read then,
            // and opens with . so the resolver reads it as a path (PnpmRelease#anchorsAWorkspacePathOverrideAtTheRoot)
            if ("workspace:".equals(protocol)) {
                if (pkgDir == null) {
                    return release.anchorsAWorkspacePathOverrideOfADependency() ?
                            protocol + anchored(rootDir, pkgPath) : spec;
                }
                String resolved = resolveLocalOverride(rootDir, pkgPath, !pkgPath.startsWith("/") &&
                                                                         !HOME_RELATIVE.matcher(pkgPath).find(),
                        true, pkgDir);
                return protocol + (resolved.startsWith(".") ? resolved : "./" + resolved);
            }
            boolean specifiedViaRelativePath = !pkgPath.startsWith("/") && !HOME_RELATIVE.matcher(pkgPath).find();
            if (pkgDir == null && specifiedViaRelativePath) {
                return protocol + anchored(rootDir, pkgPath);
            }
            String before = protocol.isEmpty() ? spec : protocol + resolveLocalOverride(rootDir, pkgPath,
                    !pkgPath.startsWith("/"), false, pkgDir);
            String resolved = resolveLocalOverride(rootDir, pkgPath, specifiedViaRelativePath, true, pkgDir);
            String after = protocol + (protocol.isEmpty() ? renderBarePath(resolved) : resolved);
            return before.equals(after) || !release.measuresABarePathOverrideFromTheWorkspace() ? before : after;
        }

        // the absolute path pnpm gives a package without a directory, which names the same place from every one
        private static String anchored(String rootDir, String pkgPath) {
            return PackageRequester.WORKSPACE_ANCHOR + RootRelativePath.join(rootDir, pkgPath);
        }

        private static String resolveLocalOverride(String rootDir, String pkgPath, boolean specifiedViaRelativePath,
                                                   boolean ownDirIsDot, @Nullable String pkgDir) {
            String targetPath = specifiedViaRelativePath ? RootRelativePath.join(rootDir, pkgPath) : pkgPath;
            String relative = specifiedViaRelativePath && pkgDir != null ?
                    RootRelativePath.relative(pkgDir, targetPath) : targetPath;
            return ownDirIsDot && relative.isEmpty() ? "." : relative;
        }

        private static String renderBarePath(String path) {
            String spec = path.replace('\\', '/');
            if (DRIVE_LETTER_PREFIX.matcher(spec).find()) {
                return TARBALL_FILENAME.matcher(spec).find() ? "file:" + spec : spec;
            }
            return FILESPEC.matcher(spec).find() ? spec : "./" + spec;
        }
    }

    @SuppressWarnings("unchecked")
    private static Hook createVersionsOverrider(
            List<ParseOverrides.VersionOverride> overrides,
            @Nullable Map<String, @Nullable Map<String, @Nullable Object>> catalogs, String lockfileDir,
            String overridesRootDir, PnpmRelease release) {
        List<VersionOverride> versionOverrides = new ArrayList<>();
        List<VersionOverride> genericVersionOverrides = new ArrayList<>();
        // 11.13.0's convergence overrides, by package name; only a release from 11.13.0 marks any
        // (PnpmRelease#convergesAnEmptyRangeOverride)
        Map<String, String> convergeVersions = new LinkedHashMap<>();
        for (ParseOverrides.VersionOverride override : overrides) {
            if (override.isConverge()) {
                convergeVersions.put(override.getTargetPkg().getName(), override.getNewBareSpecifier());
                continue;
            }
            VersionOverride withTarget = new VersionOverride(override, lockfileDir, overridesRootDir, release);
            if (override.getParentPkg() != null) {
                versionOverrides.add(withTarget);
            } else {
                genericVersionOverrides.add(withTarget);
            }
        }
        return (manifest, dir) -> {
            List<VersionOverride> versionOverridesWithParent = new ArrayList<>();
            for (VersionOverride override : versionOverrides) {
                ParseOverrides.PackageSelector parentPkg = override.override.getParentPkg();
                if (parentPkg.getName().equals(manifest.get("name")) &&
                    (!Js.truthy(parentPkg.getBareSpecifier()) ||
                     release.underSemver(semver -> NodeSemver.satisfies(manifest.get("version"),
                             parentPkg.getBareSpecifier(), NodeSemver.Options.DEFAULT.release(semver))))) {
                    versionOverridesWithParent.add(override);
                }
            }
            Object dependencies = manifest.get("dependencies");
            Object optionalDependencies = manifest.get("optionalDependencies");
            Object devDependencies = manifest.get("devDependencies");
            Object peerDependencies = manifest.get("peerDependencies");
            boolean peersApart = release.movesAnOverrideThatIsNoPeerRangeToDependencies();
            for (Object deps : peersApart ? new Object[]{dependencies, optionalDependencies, devDependencies} :
                    new Object[]{dependencies, optionalDependencies, devDependencies, peerDependencies}) {
                if (Js.truthy(deps)) {
                    overrideDeps(versionOverridesWithParent, genericVersionOverrides, catalogs, convergeVersions, dir,
                            (Map<String, @Nullable Object>) deps, null, null, release);
                }
            }
            if (peersApart && Js.truthy(peerDependencies)) {
                if (!Js.truthy(manifest.get("dependencies"))) {
                    manifest.put("dependencies", new LinkedHashMap<>());
                }
                Object peerDependenciesMeta = manifest.get("peerDependenciesMeta");
                overrideDeps(versionOverridesWithParent, genericVersionOverrides, catalogs, convergeVersions, dir,
                        (Map<String, @Nullable Object>) manifest.get("dependencies"),
                        (Map<String, @Nullable Object>) peerDependencies,
                        peerDependenciesMeta instanceof Map ? (Map<String, @Nullable Object>) peerDependenciesMeta :
                                null, release);
            }
            Object meta = manifest.get("peerDependenciesMeta");
            if (meta instanceof Map && release.removesAMetaOnlyPeerAnOverrideRemoves()) {
                removeMetaOnlyPeers(versionOverridesWithParent, genericVersionOverrides,
                        (Map<String, @Nullable Object>) meta, manifest.get("peerDependencies"), release);
            }
            return manifest;
        };
    }

    // removeMetaOnlyPeers (11.28.6): a removal override of a peerDependenciesMeta name peerDependencies does not
    // declare, which the resolver reads as an optional * peer, removes its meta
    private static void removeMetaOnlyPeers(List<VersionOverride> versionOverrides,
                                            List<VersionOverride> genericVersionOverrides,
                                            Map<String, @Nullable Object> peerDependenciesMeta,
                                            @Nullable Object peerDependencies, PnpmRelease release) {
        for (String peerName : new ArrayList<>(Js.keys(peerDependenciesMeta))) {
            Object declared = peerDependencies instanceof Map ? ((Map<?, ?>) peerDependencies).get(peerName) : null;
            if (declared != null && declared != Js.UNDEFINED) {
                continue;
            }
            VersionOverride versionOverride = pickVersionOverride(versionOverrides, genericVersionOverrides, null,
                    peerName, "*", release);
            if (versionOverride != null && "-".equals(versionOverride.override.getNewBareSpecifier())) {
                peerDependenciesMeta.remove(peerName);
            }
        }
    }

    /**
     * createVersionsOverrider.ts' {@code DependencyOverrider} (11.18.0): the specifier an override imposes on one
     * dependency edge no manifest declares, {@code "-"} removing it, null where none claims it.
     */
    interface DependencyOverrider {
        @Nullable
        String overrideBareSpecifier(String name, String bareSpecifier, @Nullable String dir);
    }

    /**
     * createVersionsOverrider.ts' {@code createDependencyOverrider} (11.18.0): null where no override could claim an
     * undeclared dependency, the parent-scoped ones never doing.
     */
    static @Nullable DependencyOverrider createDependencyOverrider(
            List<ParseOverrides.VersionOverride> overrides,
            @Nullable Map<String, @Nullable Map<String, @Nullable Object>> catalogs, String lockfileDir,
            String overridesRootDir, PnpmRelease release) {
        List<VersionOverride> genericVersionOverrides = new ArrayList<>();
        Map<String, String> convergeVersions = new LinkedHashMap<>();
        for (ParseOverrides.VersionOverride override : overrides) {
            if (override.isConverge()) {
                convergeVersions.put(override.getTargetPkg().getName(), override.getNewBareSpecifier());
            } else if (override.getParentPkg() == null) {
                genericVersionOverrides.add(new VersionOverride(override, lockfileDir, overridesRootDir, release));
            }
        }
        if (genericVersionOverrides.isEmpty() && convergeVersions.isEmpty()) {
            return null;
        }
        return (name, bareSpecifier, dir) -> {
            VersionOverride versionOverride = pickVersionOverride(Collections.emptyList(), genericVersionOverrides,
                    catalogs, name, bareSpecifier, release);
            if (versionOverride != null) {
                return "-".equals(versionOverride.override.getNewBareSpecifier()) ? "-" :
                        versionOverride.resolve(dir);
            }
            String convergeVersion = convergeVersions.get(name);
            if (convergeVersion == null || release.underSemver(semver -> NodeSemver.validRange(bareSpecifier,
                    NodeSemver.Options.LOOSE.release(semver))) == null) {
                return null;
            }
            return release.underSemver(semver -> NodeSemver.satisfies(convergeVersion, bareSpecifier,
                    NodeSemver.Options.LOOSE.release(semver))) ? convergeVersion : null;
        };
    }

    private static void overrideDeps(List<VersionOverride> versionOverrides,
                                     List<VersionOverride> genericVersionOverrides,
                                     @Nullable Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
                                     Map<String, String> convergeVersions,
                                     @Nullable String dir, Map<String, @Nullable Object> deps,
                                     @Nullable Map<String, @Nullable Object> peerDeps,
                                     @Nullable Map<String, @Nullable Object> peerDependenciesMeta,
                                     PnpmRelease release) {
        Map<String, @Nullable Object> source = peerDeps != null ? peerDeps : deps;
        for (String name : new ArrayList<>(Js.keys(source))) {
            String bareSpecifier = Js.string(source.get(name));
            VersionOverride versionOverride = pickVersionOverride(versionOverrides, genericVersionOverrides, catalogs,
                    name, bareSpecifier, release);
            if (versionOverride == null) {
                convergeDep(convergeVersions, deps, peerDeps, name, source.get(name), release);
                continue;
            }
            String targetName = versionOverride.override.getTargetPkg().getName();
            // before 9.12.0 "-" is a specifier like any other (PnpmRelease#removesADependencyAnOverrideSetsToADash)
            if ("-".equals(versionOverride.override.getNewBareSpecifier()) &&
                release.removesADependencyAnOverrideSetsToADash()) {
                if (peerDeps != null) {
                    peerDeps.remove(targetName);
                    if (peerDependenciesMeta != null && peerDependenciesMeta.containsKey(targetName) &&
                        release.dropsTheMetaOfAPeerAnOverrideRemoves()) {
                        peerDependenciesMeta.remove(targetName);
                    }
                } else {
                    deps.remove(targetName);
                }
                continue;
            }
            String newBareSpecifier = versionOverride.resolve(dir);
            if (peerDeps == null || !isValidPeerRange(newBareSpecifier, release)) {
                deps.put(targetName, newBareSpecifier);
            } else if (newBareSpecifier.startsWith("workspace:" + PackageRequester.WORKSPACE_ANCHOR)) {
                throw new CannotKnow("the absolute path pnpm records for the peer " + targetName +
                                     ", overridden with " + versionOverride.override.getNewBareSpecifier());
            } else {
                peerDeps.put(targetName, newBareSpecifier);
            }
        }
    }

    // convergeDep (11.13.0): where no other override matched, a convergence override's exact version replaces a
    // declared range (loose) it satisfies, a peer's in the peers; the ranges it records serve only a warning
    private static void convergeDep(Map<String, String> convergeVersions, Map<String, @Nullable Object> deps,
                                    @Nullable Map<String, @Nullable Object> peerDeps, String name,
                                    @Nullable Object bareSpecifier, PnpmRelease release) {
        String convergeVersion = convergeVersions.get(name);
        if (convergeVersion == null || !(bareSpecifier instanceof String) ||
            release.underSemver(semver -> NodeSemver.validRange((String) bareSpecifier,
                    NodeSemver.Options.LOOSE.release(semver))) == null) {
            return;
        }
        if (!release.underSemver(semver -> NodeSemver.satisfies(convergeVersion, (String) bareSpecifier,
                NodeSemver.Options.LOOSE.release(semver)))) {
            return;
        }
        (peerDeps == null ? deps : peerDeps).put(name, convergeVersion);
    }

    // from 11.28.12 a catalog: specifier is matched by its catalog's entry
    // (PnpmRelease#matchesAnOverrideByTheCatalogEntry), asked where that picks another override
    private static @Nullable VersionOverride pickVersionOverride(
            List<VersionOverride> versionOverrides, List<VersionOverride> genericVersionOverrides,
            @Nullable Map<String, @Nullable Map<String, @Nullable Object>> catalogs, String name, String bareSpecifier,
            PnpmRelease release) {
        VersionOverride asWritten = pickVersionOverride(versionOverrides, genericVersionOverrides, name, bareSpecifier,
                release);
        if (catalogs == null || !bareSpecifier.startsWith("catalog:")) {
            return asWritten;
        }
        Catalogs.Resolution catalogResult = Catalogs.resolveFromCatalog(catalogs, name, bareSpecifier, release);
        if (!"found".equals(catalogResult.getType())) {
            return asWritten;
        }
        VersionOverride byTheEntry = pickVersionOverride(versionOverrides, genericVersionOverrides, name,
                catalogResult.getSpecifier(), release);
        return asWritten == byTheEntry || !release.matchesAnOverrideByTheCatalogEntry() ? asWritten : byTheEntry;
    }

    private static @Nullable VersionOverride pickVersionOverride(List<VersionOverride> versionOverrides,
                                                                List<VersionOverride> genericVersionOverrides,
                                                                String name, String bareSpecifier,
                                                                PnpmRelease release) {
        VersionOverride versionOverride = pickMostSpecificVersionOverride(
                matching(versionOverrides, name, bareSpecifier, release), release);
        return versionOverride != null ? versionOverride : pickMostSpecificVersionOverride(
                matching(genericVersionOverrides, name, bareSpecifier, release), release);
    }

    private static List<VersionOverride> matching(List<VersionOverride> overrides, String name, String bareSpecifier,
                                                  PnpmRelease release) {
        List<VersionOverride> out = new ArrayList<>();
        for (VersionOverride override : overrides) {
            ParseOverrides.PackageSelector target = override.override.getTargetPkg();
            if (target.getName().equals(name) &&
                isIntersectingRange(target.getBareSpecifier(), bareSpecifier, release)) {
                out.add(override);
            }
        }
        return out;
    }

    private static @Nullable VersionOverride pickMostSpecificVersionOverride(List<VersionOverride> versionOverrides,
                                                                            PnpmRelease release) {
        if (versionOverrides.size() <= 1) {
            return versionOverrides.isEmpty() ? null : versionOverrides.get(0);
        }
        List<VersionOverride> sorted = new ArrayList<>(versionOverrides);
        V8Sort.sort(sorted, (a, b) -> isIntersectingRange(
                orEmpty(b.override.getTargetPkg().getBareSpecifier()),
                orEmpty(a.override.getTargetPkg().getBareSpecifier()), release) ? -1 : 1);
        VersionOverride narrowest = narrowest(versionOverrides, release);
        return sorted.get(0) == narrowest || !release.takesTheNarrowestOverrideSelector() ? sorted.get(0) : narrowest;
    }

    private static @Nullable VersionOverride narrowest(List<VersionOverride> versionOverrides, PnpmRelease release) {
        for (VersionOverride candidate : versionOverrides) {
            boolean dominated = false;
            for (VersionOverride other : versionOverrides) {
                dominated |= other != candidate && selectorCovers(candidate, other, release) &&
                             !selectorCovers(other, candidate, release);
            }
            if (!dominated) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean selectorCovers(VersionOverride broad, VersionOverride narrow, PnpmRelease release) {
        ParseOverrides.PackageSelector broadParent = broad.override.getParentPkg();
        ParseOverrides.PackageSelector narrowParent = narrow.override.getParentPkg();
        return IsSubRange.isSubRange(broadParent == null ? null : broadParent.getBareSpecifier(),
                       narrowParent == null ? null : narrowParent.getBareSpecifier(), release) &&
               IsSubRange.isSubRange(broad.override.getTargetPkg().getBareSpecifier(),
                       narrow.override.getTargetPkg().getBareSpecifier(), release);
    }

    private static String orEmpty(@Nullable String s) {
        return s == null ? "" : s;
    }

    // semver's range functions under the node-semver the release bundles; before 8.6.12 isSubRange
    // (PnpmRelease#matchesAnOverrideByIntersectingRanges)
    static boolean isIntersectingRange(@Nullable String range1, String range2, PnpmRelease release) {
        return range1 == null || range1.isEmpty() || range2.equals(range1) ||
               release.underSemver(semver -> {
                   NodeSemver.Options options = NodeSemver.Options.DEFAULT.release(semver);
                   return NodeSemver.validRange(range2, options) != null &&
                          NodeSemver.validRange(range1, options) != null &&
                          (release.matchesAnOverrideByIntersectingRanges() ?
                                  NodeSemver.intersects(range2, range1, options) :
                                  NodeSemver.subset(range2, range1, options));
               });
    }

    /**
     * @pnpm/deps.peer-range {@code isValidPeerRange}.
     */
    static boolean isValidPeerRange(String version, PnpmRelease release) {
        return release.underSemver(semver -> NodeSemver.validRange(version,
                NodeSemver.Options.DEFAULT.release(semver))) != null || version.contains("workspace:") ||
               version.contains("catalog:");
    }

    /**
     * @pnpm/deps.peer-range {@code isAcceptablePeerSpec} (11.14.0): a peer range, or a dependency specifier.
     */
    static boolean isAcceptablePeerSpec(String version, PnpmRelease release) {
        return isValidPeerRange(version, release) || version.contains(":");
    }

    /**
     * @pnpm/deps.peer-range {@code getPeerVersionRange} (11.14.0): the range a peer spec gives, each of its
     * {@code ||} parts read apart: a peer range less its {@code workspace:} prefix, the range after a specifier's
     * protocol ({@code <registry>:^1}) or after the last {@code @} of what follows it ({@code npm:x@^1}), else any.
     */
    static String getPeerVersionRange(String version, PnpmRelease release) {
        if (version.contains("||")) {
            List<String> parts = new ArrayList<>();
            for (String part : version.split("\\|\\|", -1)) {
                parts.add(getPeerVersionRange(Js.trim(part), release));
            }
            return String.join(" || ", parts);
        }
        if (isValidPeerRange(version, release)) {
            if (!version.startsWith("workspace:")) {
                return version;
            }
            String stripped = version.substring("workspace:".length());
            return !release.takesAWorkspaceShorthandPeerAsAnyVersion() || !stripped.isEmpty() &&
                   release.underSemver(semver -> NodeSemver.validRange(stripped,
                           NodeSemver.Options.DEFAULT.release(semver))) != null ? stripped : "*";
        }
        int colon = version.indexOf(':');
        if (colon > 0) {
            String body = version.substring(colon + 1);
            if (release.underSemver(semver -> NodeSemver.validRange(body,
                    NodeSemver.Options.DEFAULT.release(semver))) != null) {
                return body;
            }
            int at = body.lastIndexOf('@');
            if (at > 0 && release.underSemver(semver -> NodeSemver.validRange(body.substring(at + 1),
                    NodeSemver.Options.DEFAULT.release(semver))) != null) {
                return body.substring(at + 1);
            }
        }
        return "*";
    }

    @SuppressWarnings("unchecked")
    private static Hook createOptionalDependenciesRemover(List<String> toBeRemoved, PnpmRelease release) {
        if (toBeRemoved.isEmpty()) {
            return (manifest, dir) -> manifest;
        }
        Predicate<String> shouldBeRemoved = Matcher.createMatcher(toBeRemoved, release);
        return (manifest, dir) -> {
            Object optionalDependencies = manifest.get("optionalDependencies");
            if (!(optionalDependencies instanceof Map)) {
                return manifest;
            }
            Map<String, @Nullable Object> optional = (Map<String, @Nullable Object>) optionalDependencies;
            for (String optionalDependency : new ArrayList<>(Js.keys(optional))) {
                if (shouldBeRemoved.test(optionalDependency)) {
                    optional.remove(optionalDependency);
                    Object dependencies = manifest.get("dependencies");
                    if (dependencies instanceof Map) {
                        ((Map<String, @Nullable Object>) dependencies).remove(optionalDependency);
                    }
                }
            }
            return manifest;
        };
    }
}
