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

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.WhatwgUrl;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The registry the key of a locked package names, a {@code RegistryContext} and the release that reads it: port of
 * the key prefixes of @pnpm/config.pick-registry-for-package src/index.ts, of @pnpm/lockfile.utils
 * src/registryKeys.ts and of @pnpm/installing.deps-resolver src/lockedRegistryKey.ts (pnpm 11.28.11).
 */
@RequiredArgsConstructor
final class RegistryKeys {
    private static final Map<String, String> BUILTIN_REGISTRIES_BY_PREFIX = new LinkedHashMap<>();

    static {
        BUILTIN_REGISTRIES_BY_PREFIX.putAll(PickPackageFromMeta.BUILTIN_NAMED_REGISTRIES);
        BUILTIN_REGISTRIES_BY_PREFIX.put(NpmResolver.NPMJS_NAMED_REGISTRY, PickPackageFromMeta.NPMJS_REGISTRY);
    }

    /**
     * {@code registriesByScope}: the registry of each scope, and the {@code default} one.
     */
    @Getter
    private final Map<String, String> registries;

    /**
     * {@code registriesByPrefix}: the named registries the project declares, without the built-in ones.
     */
    private final Map<String, String> declared;

    @Getter
    private final PnpmRelease release;

    static RegistryKeys of(PnpmOptions options) {
        Map<String, String> declared = new LinkedHashMap<>();
        Map<String, @Nullable Object> named = options.getNamedRegistries();
        if (named != null) {
            for (String prefix : Js.keys(named)) {
                declared.put(prefix, Js.string(named.get(prefix)));
            }
        }
        return new RegistryKeys(options.getRegistries(), declared, options.getRelease());
    }

    /**
     * {@code DEFAULT_REGISTRIES_BY_SCOPE}, which declare no prefix.
     */
    static RegistryKeys defaults(PnpmRelease release) {
        Map<String, String> registries = new LinkedHashMap<>();
        registries.put("default", PickPackageFromMeta.NPMJS_REGISTRY);
        registries.put("@jsr", "https://npm.jsr.io/");
        return new RegistryKeys(registries, Collections.emptyMap(), release);
    }

    // normalizeRegistryKey: scheme and host in lower case, the path as written and ending in a slash
    private static @Nullable String normalizeRegistryKey(String registry) {
        WhatwgUrl parsed = WhatwgUrl.tryParse(registry);
        if (parsed == null) {
            return null;
        }
        String path = parsed.getPathname();
        return parsed.getOrigin() + (path.endsWith("/") ? path : path + "/");
    }

    static boolean isSameRegistry(String left, String right) {
        String leftKey = normalizeRegistryKey(left);
        String rightKey = normalizeRegistryKey(right);
        return leftKey != null && rightKey != null ? leftKey.equals(rightKey) : left.equals(right);
    }

    private String registryOfScope(String name) {
        return PickRegistryForPackage.pickRegistryForPackage(registries, name, null);
    }

    private boolean isDefaultRegistry(String registry) {
        return isSameRegistry(registry, registries.get("default"));
    }

    // the smallest of the prefixes declared for one registry
    private @Nullable String declaredPrefix(String registry) {
        if (declared.isEmpty()) {
            return null;
        }
        String registryKey = normalizeRegistryKey(registry);
        String smallest = null;
        for (Map.Entry<String, String> entry : declared.entrySet()) {
            if (registryKey != null && registryKey.equals(normalizeRegistryKey(entry.getValue())) &&
                (smallest == null || entry.getKey().compareTo(smallest) < 0)) {
                smallest = entry.getKey();
            }
        }
        return smallest;
    }

    /**
     * {@code pickDeclaredRegistryPrefix}: the prefix the key of a package a plain specifier resolves from
     * {@code registry} carries, null for a plain key, as always before 11.28.9
     * ({@link PnpmRelease#keysAPackageByTheRegistryItResolvesFrom}) and from 11.28.11 for the default registry
     * ({@link PnpmRelease#keepsPlainKeysForTheDefaultRegistry}).
     */
    @Nullable
    String keyPrefixForRegistry(String registry) {
        String prefix = declaredPrefix(registry);
        if (prefix == null ||
            isDefaultRegistry(registry) && release.keepsPlainKeysForTheDefaultRegistry() ||
            !release.keysAPackageByTheRegistryItResolvesFrom()) {
            return null;
        }
        return prefix;
    }

    /**
     * The prefix the key of {@code name} an {@code <alias>:} specifier resolves from {@code registry} carries: the
     * alias from 11.20.0, the smallest prefix declared for the registry from 11.28.9, and none from 11.28.11 where
     * both the registry and the one a plain range of {@code name} takes are the default ({@code pickAliasKeyPrefix});
     * before 11.20.0 none.
     */
    @Nullable
    String keyPrefixForAlias(String alias, String name, String registry) {
        if (isDefaultRegistry(registry) && isDefaultRegistry(registryOfScope(name)) &&
            release.keepsPlainKeysForTheDefaultRegistry()) {
            return null;
        }
        String prefix = declaredPrefix(registry);
        if (prefix != null && !prefix.equals(alias) && release.keysAPackageByTheRegistryItResolvesFrom()) {
            return prefix;
        }
        return release.keysANamedRegistryPackageByItsRegistry() ? alias : null;
    }

    static String packageId(String name, String version, @Nullable String keyPrefix) {
        return name + "@" + (keyPrefix == null ? "" : keyPrefix + ":") + version;
    }

    private @Nullable String registryOfPrefix(String prefix) {
        String registry = declared.get(prefix);
        return registry != null ? registry : BUILTIN_REGISTRIES_BY_PREFIX.get(prefix);
    }

    /**
     * {@code rekeyDepPath}: the key the configuration writes for the package of {@code depPath}, null where that is
     * {@code depPath} itself, no registry version, or qualified by a prefix nothing declares.
     */
    @Nullable
    String rekeyDepPath(String depPath) {
        DepPath.DependencyPath parsed = DepPath.parse(depPath, release);
        String name = parsed.getName();
        String registryName = parsed.getRegistryName();
        if (name == null || parsed.getVersion() == null) {
            return null;
        }
        String currentPrefix;
        if (registryName == null) {
            currentPrefix = keyPrefixForRegistry(registryOfScope(name));
        } else {
            String registry = registryOfPrefix(registryName);
            if (registry == null) {
                return null;
            }
            currentPrefix = keyPrefixForAlias(registryName, name, registry);
        }
        return Objects.equals(currentPrefix, registryName) ? null :
                packageId(name, parsed.getVersion(), currentPrefix) +
                depPath.substring(DepPath.removeSuffix(depPath).length());
    }

    /**
     * {@code findOutdatedRegistryKey}: the smallest {@code packages:} key that is not the one the configuration writes
     * for its package, which makes an install resolve.
     */
    @Nullable
    String findOutdatedRegistryKey(LockfileObject lockfile) {
        String outdated = null;
        if (lockfile.getPackages() != null) {
            for (String key : lockfile.getPackages().keySet()) {
                if ((outdated == null || key.compareTo(outdated) < 0) &&
                    (!declared.isEmpty() || key.indexOf(':') != -1) && rekeyDepPath(key) != null) {
                    outdated = key;
                }
            }
        }
        return outdated;
    }

    /**
     * {@code getRangeOfLockedPackage} of 11.28.9: the selector the locked package's version is checked against, null
     * where the package is not of the name the specifier names or not from the registry it resolves against. A
     * specifier that names no registry package (git, a tarball) may resolve to a package of any name.
     */
    @Nullable
    String getRangeOfLockedPackage(String alias, String bareSpecifier, String name, @Nullable String registryName) {
        WantedRegistrySpec wanted = parseWantedRegistrySpec(alias, bareSpecifier);
        if (wanted == null) {
            return registryName == null ? bareSpecifier : null;
        }
        String lockedRegistry = registryName == null ? registryOfScope(name) : registryOfPrefix(registryName);
        return wanted.getName().equals(name) && lockedRegistry != null &&
               isSameRegistry(lockedRegistry, wanted.getRegistry()) ? wanted.getRange() : null;
    }

    boolean isNamedRegistrySpecifier(String alias, String bareSpecifier) {
        return parsePrefixedSpec(alias, bareSpecifier) != null;
    }

    // the package a registry specifier names, the registry it resolves against and its selector
    @Value
    private static class WantedRegistrySpec {
        String name;
        String registry;
        String range;
    }

    private @Nullable WantedRegistrySpec parseWantedRegistrySpec(String alias, String bareSpecifier) {
        if (bareSpecifier.startsWith("npm:")) {
            String[] target = ResolveDependencies.unwrapPackageName(alias, bareSpecifier);
            return new WantedRegistrySpec(target[0], registryOfScope(target[0]), target[1]);
        }
        if (bareSpecifier.startsWith("jsr:")) {
            JsrSpecifierParser.JsrSpec jsr;
            try {
                jsr = JsrSpecifierParser.parseJsrSpecifier(bareSpecifier, alias, release);
            } catch (PnpmError e) {
                return null;
            }
            return jsr == null ? null : new WantedRegistrySpec(jsr.getNpmPkgName(),
                    registryOfScope(jsr.getNpmPkgName()),
                    jsr.getVersionSelector() == null ? "latest" : jsr.getVersionSelector());
        }
        WantedRegistrySpec prefixed = parsePrefixedSpec(alias, bareSpecifier);
        if (prefixed != null) {
            return prefixed;
        }
        return Verification.versionSelectorType(bareSpecifier, release) == null ? null :
                new WantedRegistrySpec(alias, registryOfScope(alias), bareSpecifier);
    }

    private @Nullable WantedRegistrySpec parsePrefixedSpec(String alias, String bareSpecifier) {
        int colon = bareSpecifier.indexOf(':');
        if (colon <= 0) {
            return null;
        }
        String registry = registryOfPrefix(bareSpecifier.substring(0, colon));
        if (registry == null) {
            return null;
        }
        String body = bareSpecifier.substring(colon + 1);
        int versionDelimiter = body.lastIndexOf('@');
        return versionDelimiter > 0 ?
                new WantedRegistrySpec(body.substring(0, versionDelimiter), registry,
                        body.substring(versionDelimiter + 1)) :
                new WantedRegistrySpec(alias, registry, body);
    }
}
