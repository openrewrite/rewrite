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
import org.junit.jupiter.api.Test;
import org.openrewrite.javascript.internal.lock.CannotKnow;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Port of lockfile/utils/test/registryKeys.test.ts and installing/deps-resolver/test/lockedRegistryKey.test.ts (pnpm
 * 11.28.11), and what the releases before key otherwise. The {@code @work} scope routes to {@code WORK}.
 */
class RegistryKeysTest {
    private static final String NPM = "https://registry.npmjs.org/";
    private static final String WORK = "https://npm.example.com/";

    private static RegistryKeys keys(String release, String... declared) {
        return keys(PnpmRelease.of(release), declared);
    }

    private static RegistryKeys keys(PnpmRelease release, String... declared) {
        Map<String, String> registries = new LinkedHashMap<>();
        registries.put("default", NPM);
        registries.put("@work", WORK);
        registries.put("@jsr", "https://npm.jsr.io/");
        Map<String, String> prefixes = new LinkedHashMap<>();
        for (int i = 0; i < declared.length; i += 2) {
            prefixes.put(declared[i], declared[i + 1]);
        }
        return new RegistryKeys(registries, prefixes, release);
    }

    @Test
    void anAliasTakesTheSmallestPrefixOfItsRegistry() {
        RegistryKeys keys = keys("11.28.11", "zeta", WORK, "work", "https://NPM.example.com");
        assertThat(keys.keyPrefixForAlias("zeta", "bar", WORK)).isEqualTo("work");
        assertThat(keys.keyPrefixForAlias("work", "bar", WORK)).isEqualTo("work");
        assertThat(keys.keyPrefixForAlias("gh", "bar", "https://npm.pkg.github.com/")).isEqualTo("gh");
        assertThat(keys("11.28.8", "zeta", WORK, "work", WORK).keyPrefixForAlias("zeta", "bar", WORK))
          .isEqualTo("zeta");
        assertThat(keys("11.19.0", "zeta", WORK, "work", WORK).keyPrefixForAlias("zeta", "bar", WORK)).isNull();
    }

    @Test
    void anAliasOfTheDefaultRegistryKeepsAPlainKeyFrom112811() {
        assertThat(keys("11.28.11").keyPrefixForAlias("npmjs", "bar", NPM)).isNull();
        assertThat(keys("11.28.11", "npmjs", NPM).keyPrefixForAlias("npmjs", "bar", NPM)).isNull();
        assertThat(keys("11.28.11").keyPrefixForAlias("npmjs", "@work/foo", NPM)).isEqualTo("npmjs");
        assertThat(keys("11.28.10").keyPrefixForAlias("npmjs", "bar", NPM)).isEqualTo("npmjs");
        assertThat(keys("11.28.10", "a", NPM).keyPrefixForAlias("npmjs", "bar", NPM)).isEqualTo("a");
    }

    @Test
    void aPlainSpecifierTakesThePrefixOfItsRegistryFrom11289() {
        assertThat(keys("11.28.9", "work", WORK).keyPrefixForRegistry(WORK)).isEqualTo("work");
        assertThat(keys("11.28.9", "work", WORK).keyPrefixForRegistry(NPM)).isNull();
        assertThat(keys("11.28.8", "work", WORK).keyPrefixForRegistry(WORK)).isNull();
        assertThat(keys("11.28.9", "work", NPM).keyPrefixForRegistry(NPM)).isEqualTo("work");
        assertThat(keys("11.28.11", "work", NPM).keyPrefixForRegistry(NPM)).isNull();
    }

    @Test
    void aReleaseRangeMustAgreeOnTheKey() {
        PnpmRelease range = PnpmRelease.oneOf("11.28.7 - 11.28.11", Arrays.asList("11.28.7", "11.28.9", "11.28.11"));
        assertThat(keys(range).keyPrefixForRegistry(WORK)).isNull();
        assertThat(keys(range, "work", WORK).keyPrefixForAlias("work", "bar", WORK)).isEqualTo("work");
        RegistryKeys keys = keys(range, "work", WORK);
        assertThatThrownBy(() -> keys.keyPrefixForRegistry(WORK)).isInstanceOf(CannotKnow.class);
    }

    @Test
    void rekeysAPlainKeyOfARegistryThatDeclaresAPrefix() {
        RegistryKeys keys = keys("11.28.11", "work", WORK);
        assertThat(keys.rekeyDepPath("@work/foo@1.0.0")).isEqualTo("@work/foo@work:1.0.0");
        assertThat(keys.rekeyDepPath("@work/foo@1.0.0(peer@1.0.0)")).isEqualTo("@work/foo@work:1.0.0(peer@1.0.0)");
        assertThat(keys.rekeyDepPath("bar@work:1.0.0")).isNull();
        assertThat(keys.rekeyDepPath("bar@1.0.0")).isNull();
        assertThat(keys.rekeyDepPath("@work/foo@file:../foo")).isNull();
        assertThat(keys("11.28.8", "work", WORK).rekeyDepPath("@work/foo@1.0.0")).isNull();
    }

    @Test
    void rekeysAQualifiedKeyToTheSmallestPrefixOfItsRegistry() {
        RegistryKeys keys = keys("11.28.11", "zeta", WORK, "alpha", WORK);
        assertThat(keys.rekeyDepPath("bar@zeta:1.0.0")).isEqualTo("bar@alpha:1.0.0");
        assertThat(keys.rekeyDepPath("bar@alpha:1.0.0")).isNull();
    }

    @Test
    void rekeysAQualifiedKeyOfTheDefaultRegistryToAPlainOne() {
        assertThat(keys("11.28.11").rekeyDepPath("bar@npmjs:1.0.0(peer@1.0.0)")).isEqualTo("bar@1.0.0(peer@1.0.0)");
        assertThat(keys("11.28.11", "work", NPM).rekeyDepPath("bar@work:1.0.0")).isEqualTo("bar@1.0.0");
        assertThat(keys("11.28.11").rekeyDepPath("@work/foo@npmjs:1.0.0")).isNull();
        assertThat(keys("11.28.10").rekeyDepPath("bar@npmjs:1.0.0")).isNull();
    }

    @Test
    void leavesAKeyOfAnUndeclaredPrefix() {
        assertThat(keys("11.28.11").rekeyDepPath("bar@gh:1.0.0")).isNull();
        assertThat(keys("11.28.11").rekeyDepPath("bar@unknown:1.0.0")).isNull();
    }

    @Test
    void findsTheSmallestOutdatedKey() {
        LockfileObject lockfile = new LockfileObject();
        Map<String, PackageSnapshot> packages = new LinkedHashMap<>();
        packages.put("bar@work:1.0.0", new PackageSnapshot());
        packages.put("@work/foo@1.0.0", new PackageSnapshot());
        lockfile.setPackages(packages);
        assertThat(keys("11.28.11").findOutdatedRegistryKey(lockfile)).isNull();
        assertThat(keys("11.28.11", "work", WORK).findOutdatedRegistryKey(lockfile)).isEqualTo("@work/foo@1.0.0");
        assertThat(keys("11.28.11", "work", WORK, "alpha", WORK).findOutdatedRegistryKey(lockfile))
          .isEqualTo("@work/foo@1.0.0");
        packages.put("baz@npmjs:1.0.0", new PackageSnapshot());
        assertThat(keys("11.28.11").findOutdatedRegistryKey(lockfile)).isEqualTo("baz@npmjs:1.0.0");
        assertThat(keys("11.28.10").findOutdatedRegistryKey(lockfile)).isNull();
    }

    @Test
    void aSpecifierIsSatisfiedByAPackageFromItsRegistry() {
        assertThat(satisfies("11.28.9", "@work/foo", "^1.0.0", "@work/foo", "work")).isTrue();
        assertThat(satisfies("11.28.9", "@work/foo", "^1.0.0", "@work/foo", null)).isTrue();
        assertThat(satisfies("11.28.9", "@work/foo", "work:^1.0.0", "@work/foo", null)).isTrue();
        assertThat(satisfies("11.28.9", "foo", "zeta:^1.0.0", "foo", "work")).isTrue();
        assertThat(satisfies("11.28.9", "foo", "work:^2.0.0", "foo", "work")).isFalse();
        assertThat(satisfies("11.28.9", "foo", "gh:^1.0.0", "foo", "work")).isFalse();
        assertThat(satisfies("11.28.9", "@work/foo", "^1.0.0", "@work/foo", "gh")).isFalse();
        assertThat(satisfies("11.28.9", "foo", "^1.0.0", "foo", "work")).isFalse();
        assertThat(satisfies("11.28.9", "foo", "work:^1.0.0", "foo", null)).isFalse();
        assertThat(satisfies("11.28.9", "foo", "latest", "foo", null)).isNull();
        assertThat(satisfies("11.28.8", "@work/foo", "^1.0.0", "@work/foo", "work")).isFalse();
        assertThat(satisfies("11.28.8", "foo", "zeta:^1.0.0", "foo", "work")).isFalse();
    }

    @Test
    void aSpecifierIsSatisfiedByThePackageItNames() {
        assertThat(satisfies("11.28.9", "foo", "npm:@work/foo@^1.0.0", "@work/foo", "work")).isTrue();
        assertThat(satisfies("11.28.9", "foo", "npm:@work/foo@^1.0.0", "@work/foo", null)).isTrue();
        assertThat(satisfies("11.28.9", "foo", "npm:@work/bar@^1.0.0", "@work/foo", "work")).isFalse();
        assertThat(satisfies("11.28.9", "foo", "work:bar@^1.0.0", "bar", "work")).isTrue();
        assertThat(satisfies("11.28.9", "foo", "work:^1.0.0", "bar", "work")).isFalse();
        assertThat(satisfies("11.28.9", "@x/y", "jsr:^1.0.0", "@jsr/x__y", null)).isTrue();
        assertThat(satisfies("11.28.8", "@x/y", "jsr:^1.0.0", "@jsr/x__y", null)).isNull();
    }

    private static @Nullable Boolean satisfies(String release, String alias, String bareSpecifier, String name,
                                               @Nullable String registryName) {
        return ResolveDependencies.lockedVersionSatisfies(alias, bareSpecifier, name, "1.2.0", registryName,
          keys(release, "work", WORK, "zeta", "https://NPM.example.com"));
    }

    @Test
    void theDefaultRegistriesRouteTheJsrScope() {
        assertThat(ResolveDependencies.lockedVersionSatisfies("@x/y", "jsr:^1.0.0", "@jsr/x__y", "1.2.0", null,
          RegistryKeys.defaults(PnpmRelease.of("11.28.11")))).isTrue();
        assertThat(ResolveDependencies.lockedVersionSatisfies("@x/y", "npmjs:@jsr/x__y@^1.0.0", "@jsr/x__y", "1.2.0",
          null, RegistryKeys.defaults(PnpmRelease.of("11.28.11")))).isFalse();
    }
}
