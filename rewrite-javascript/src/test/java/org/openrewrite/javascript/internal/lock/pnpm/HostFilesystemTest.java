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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * resolving/local-resolver/test/hostFilesystem.test.ts of pnpm 11.29.1.
 */
class HostFilesystemTest {

    @ParameterizedTest
    @ValueSource(strings = {"file:/path/on/server", "file:../dir", "file:./local.tgz", "file:///path/on/server",
      "FILE:/path/on/server", "link:/path/on/server", "link:../dir", "git+file:/path/on/server", "./foo", "../foo",
      "/foo", "~/foo", "\\foo", "C:/foo", "C:\\foo", "C:tools", "packages/foo/bar", "a/../../outside",
      "workspace:/path/on/server", "workspace:../outside", "workspace:~/outside", "npm:pkg@file:../outside",
      "lib@file:///workspace/packages/lib", "@scope/lib@link:../lib"})
    void readsALocalSpecifierAsTheHosts(String specifier) {
        // when
        boolean local = HostFilesystem.isHostFilesystemSpecifier(specifier, ".", prefix -> false);

        // then
        assertThat(local).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"^1.0.0", "~1.2.3", "~", "*", "latest", "npm:lodash@^4.17.21", "jsr:@std/path@^1.0.0",
      "catalog:", "workspace:*", "workspace:~", "workspace:^1.0.0", "workspace:@scope/pkg@^1.0.0",
      "workspace:./packages/target", "https://registry.npmjs.org/foo/-/foo-1.0.0.tgz",
      "git+https://github.com/org/repo.git#main", "github:org/repo", "org/repo", "lib@1.0.0", "@scope/lib@^1.0.0"})
    void readsNoOtherSpecifierAsTheHosts(String specifier) {
        // when
        boolean local = HostFilesystem.isHostFilesystemSpecifier(specifier, ".", prefix -> false);

        // then
        assertThat(local).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"workspace:../lib, packages/app, false", "workspace:../../../outside, packages/app, true",
      "c:pkg@1.0.0, ., false", "c:/pkg, ., true"})
    void readsASpecifierFromItsImporterAndTheRegistries(String specifier, String importerDir, boolean expected) {
        // when
        boolean local = HostFilesystem.isHostFilesystemSpecifier(specifier, importerDir, "c"::equals);

        // then
        assertThat(local).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:~/.config/gh", "file:/etc", "file:../secret", "file:./sub.tgz", "file:a/../../b",
      "file:C:\\secret", "FILE:../secret", "link:~/.config/gh", "link:../secret", "path:../secret",
      "npm:alias@file:~/.config/gh", "npm:outer@npm:inner@link:../secret", "workspace:../secret",
      "workspace:./packages/a", "workspace:/etc", "workspace:~/.config/gh", "workspace:~\\.config\\gh",
      "workspace:C:\\secret", "workspace:pkg@file:../secret", "git+file:///tmp/repo", "GIT+FILE:///tmp/repo",
      "npm:alias@git+file:///tmp/repo", "../secret", "./secret", "/etc", "\\etc", "file:~", "~/.config/gh",
      "~\\.config\\gh", "C:/secret", "C:\\secret", "C:secret", "a/b/c", "a/../../secret", "host@file:~/.config/gh",
      "@scope/host@link:../secret"})
    void forbidsALocalSpecifierOfANonLocalPackage(String specifier) {
        // when
        boolean forbidden = HostFilesystem.isNonLocalFilesystemSubdepSpec(specifier, prefix -> false);

        // then
        assertThat(forbidden).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"^1.0.0", "~1.2.3", "~", "*", "latest", "npm:lodash@^4.17.21", "jsr:@std/path@^1.0.0",
      "workspace:*", "workspace:^", "workspace:~", "workspace:^1.0.0", "workspace:@scope/pkg@~",
      "https://example.com/pkg.tgz", "git+https://github.com/org/repo.git", "github:org/repo", "org/repo"})
    void allowsAnyOtherSpecifierOfANonLocalPackage(String specifier) {
        // when
        boolean forbidden = HostFilesystem.isNonLocalFilesystemSubdepSpec(specifier, prefix -> false);

        // then
        assertThat(forbidden).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"c:pkg@1.0.0, false", "c:/pkg, true", "c:\\pkg, true", "d:pkg@1.0.0, true"})
    void tellsANamedRegistryFromADrive(String specifier, boolean expected) {
        // when
        boolean forbidden = HostFilesystem.isNonLocalFilesystemSubdepSpec(specifier, "c"::equals);

        // then
        assertThat(forbidden).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"., ../secret, true", "., a/../../secret, true", "., /etc, true", "., ~/.config/gh, true",
      "., packages/a, false", "packages/a, ../../inside, false", "packages/a, ../../../outside, true",
      "packages/../app, ../../secret, true", "packages/../app, ../inside, false", "../outside, inside, true"})
    void tellsAPathThatLeavesTheWorkspace(String importerDir, String relPath, boolean expected) {
        // when
        boolean escapes = HostFilesystem.escapesWorkspaceRoot(importerDir, relPath);

        // then
        assertThat(escapes).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"lib@file:///workspace/lib, file:///workspace/lib", "@scope/lib@link:../lib, link:../lib",
      "lib@path:../lib, path:../lib"})
    void readsTheLocalSpecifierAfterAPackageName(String specifier, String expected) {
        // when
        String local = HostFilesystem.stripPackageNameFromLocalSpec(specifier);

        // then
        assertThat(local).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "@", "lib@1.0.0", "@scope/lib@^1.0.0", "@scope@file:../lib", "a/b@file:../lib",
      "npm:lib@file:../lib", "./lib@file:../lib", "file:../lib@file:../other"})
    void readsNoLocalSpecifierAfterAnythingElse(String specifier) {
        // when
        String local = HostFilesystem.stripPackageNameFromLocalSpec(specifier);

        // then
        assertThat(local).isNull();
    }
}
