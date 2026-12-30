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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.JsYamlDumper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.json;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.obj;

/**
 * The lockfile v6 pnpm 8 reads and writes (@pnpm/lockfile-file 8.0.0 to 8.15.9), over locks real pnpm 8 releases
 * wrote in the fixtures' sweep ({@code src/test/resources/pnpm/pnpm8/lockfile-v6/<release>-<scenario>-<phase>.yaml}),
 * and the rules of read.ts, write.ts, sortLockfileKeys.ts and js-yaml 0.0.6 they do not reach.
 */
class Pnpm8LockfileTest {

    private static final PnpmRelease PNPM_8 = PnpmRelease.of("8.15.9");

    static Stream<String> locks() {
        try (Stream<Path> files = Files.list(lockfileV6())) {
            return files.map(file -> file.getFileName().toString()).sorted().collect(Collectors.toList()).stream();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path lockfileV6() {
        URL url = Pnpm8LockfileTest.class.getResource("/pnpm/pnpm8/lockfile-v6");
        assertThat(url).isNotNull();
        try {
            return Paths.get(url.toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    @ParameterizedTest
    @MethodSource("locks")
    void writesBackTheLockItsReleaseWrote(String name) throws IOException {
        // given
        String text = new String(Files.readAllBytes(lockfileV6().resolve(name)), StandardCharsets.UTF_8);
        PnpmRelease release = PnpmRelease.of(name.substring(0, name.indexOf('-')));
        boolean workspace = text.contains("\nimporters:");

        // when
        LockfileObject read = LockfileReader.read(text, release).getLockfile();
        String written = LockfileWriter.writeWantedLockfile(read, null, release, workspace);

        // then
        assertThat(written).isEqualTo(text);
    }

    @Test
    void readsTheLockfileV6InTheLockfileV9Form() {
        // given
        String text = "lockfileVersion: '6.0'\n\nsettings:\n  autoInstallPeers: true\n  excludeLinksFromLockfile: false\n\n" +
                      "dependencies:\n  bar:\n    specifier: npm:foo@^1.0.0\n    version: /foo@1.0.0\n" +
                      "  peer-user:\n    specifier: ^1.0.0\n    version: 1.0.0(peer@2.0.0)\n\n" +
                      "devDependencies:\n  peer:\n    specifier: ^2.0.0\n    version: 2.0.0\n\n" +
                      "packages:\n\n  /foo@1.0.0:\n    resolution: {integrity: sha512-a}\n    requiresBuild: true\n" +
                      "    dev: false\n\n  /peer-user@1.0.0(peer@2.0.0):\n    resolution: {integrity: sha512-b}\n" +
                      "    peerDependencies:\n      peer: ^2.0.0\n    dependencies:\n      peer: 2.0.0\n" +
                      "    dev: false\n\n  /peer@2.0.0:\n    resolution: {integrity: sha512-c}\n    dev: true\n";

        // when
        LockfileObject lockfile = LockfileReader.read(text, PNPM_8).getLockfile();

        // then
        assertThat(lockfile.getLockfileVersion()).isEqualTo("6.0");
        assertThat(lockfile.getImporters()).containsOnlyKeys(".");
        ProjectSnapshot root = lockfile.getImporters().get(".");
        assertThat(root.getSpecifiers()).containsExactly(entry("bar", "npm:foo@^1.0.0"), entry("peer-user", "^1.0.0"),
          entry("peer", "^2.0.0"));
        assertThat(root.getDependencies()).containsExactly(entry("bar", "foo@1.0.0"),
          entry("peer-user", "1.0.0(peer@2.0.0)"));
        assertThat(root.getDevDependencies()).containsExactly(entry("peer", "2.0.0"));
        assertThat(lockfile.getPackages()).containsOnlyKeys("foo@1.0.0", "peer-user@1.0.0(peer@2.0.0)", "peer@2.0.0");
        assertThat(lockfile.getPackages().get("foo@1.0.0").getRequiresBuild()).isEqualTo(true);
        assertThat(lockfile.getPackages().get("foo@1.0.0").getDev()).isEqualTo(false);
        assertThat(lockfile.getPackages().get("peer@2.0.0").getDev()).isEqualTo(true);
        assertThat(lockfile.getRest()).containsOnlyKeys("settings", "lockfileVersion");
    }

    @Test
    void ignoresALockfileV9() {
        // given
        String text = "lockfileVersion: '9.0'\n\nimporters:\n\n  .:\n    dependencies:\n      foo:\n" +
                      "        specifier: ^1.0.0\n        version: 1.0.0\n\npackages:\n\n  foo@1.0.0:\n" +
                      "    resolution: {integrity: sha512-a}\n\nsnapshots:\n\n  foo@1.0.0: {}\n";

        // when, then
        assertThatThrownBy(() -> LockfileReader.read(text, PNPM_8))
          .isInstanceOf(LockfileReader.IgnoredLockfile.class)
          .hasMessage("Lockfile pnpm-lock.yaml not compatible with current pnpm");
    }

    @Test
    void cannotKnowWhatItMakesOfALockfileV5() {
        // given
        String text = "lockfileVersion: 5.4\n\nspecifiers:\n  foo: ^1.0.0\n\ndependencies:\n  foo: 1.0.0\n\n" +
                      "packages:\n\n  /foo/1.0.0:\n    resolution: {integrity: sha512-a}\n    dev: false\n";

        // when, then
        assertThatThrownBy(() -> LockfileReader.read(text, PNPM_8))
          .isInstanceOf(CannotKnow.class)
          .hasMessageContaining("lockfile v5");
        assertThatThrownBy(() -> LockfileReader.read("lockfileVersion: 5.4-inlineSpecifiers\n", PNPM_8))
          .isInstanceOf(CannotKnow.class)
          .hasMessageContaining("lockfile v5");
    }

    @Test
    void revertsTheDepPathsOfALockfileV61From860() {
        // given
        String text = "lockfileVersion: '6.1'\n\ndependencies:\n  foo:\n    specifier: ^1.0.0\n    version: 1.0.0\n\n" +
                      "packages:\n\n  /foo@1.0.0:\n    resolution: {integrity: sha512-a}\n    dev: false\n";

        // when
        LockfileObject read = LockfileReader.read(text, PnpmRelease.of("8.6.0")).getLockfile();

        // then
        assertThat(read.getPackages()).containsOnlyKeys("foo@1.0.0");
        assertThatThrownBy(() -> LockfileReader.read(text, PnpmRelease.of("8.5.1")))
          .isInstanceOf(CannotKnow.class)
          .hasMessageContaining("lockfile 6.1");
    }

    @Test
    void aLockWithoutALockfileVersionIsBroken() {
        // when, then
        assertThatThrownBy(() -> LockfileReader.read("dependencies:\n  foo:\n    specifier: 1.0.0\n" +
                                                     "    version: 1.0.0\n", PNPM_8))
          .isInstanceOf(LockfileReader.IgnoredLockfile.class)
          .hasMessage("The lockfile at \"pnpm-lock.yaml\" is broken: Cannot read properties of undefined " +
                      "(reading 'toString')");
    }

    @Test
    void cannotKnowWhatItMergesOfAConflictedLock() {
        // given
        String text = "lockfileVersion: '6.0'\n\ndependencies:\n  foo:\n    specifier: ^1.0.0\n" +
                      "<<<<<<< HEAD\n    version: 1.0.0\n=======\n    version: 1.0.1\n>>>>>>> branch\n";

        // when, then
        assertThatThrownBy(() -> LockfileReader.read(text, PNPM_8))
          .isInstanceOf(CannotKnow.class)
          .hasMessageContaining("merge conflicts");
    }

    @ParameterizedTest
    @CsvSource({"8.0.0, 6.0", "8.5.1, 6.0", "8.6.0, 6.1", "8.6.1, 6.1", "8.6.2, 6.0", "8.15.9, 6.0", "9.0.0, 9.0",
      "11.2.2, 9.0"})
    void writesTheLockfileVersionOfItsRelease(String version, String lockfileVersion) {
        assertThat(LockfileObject.lockfileVersion(PnpmRelease.of(version))).isEqualTo(lockfileVersion);
    }

    @ParameterizedTest
    @CsvSource({"8.5.1, 6.0, true", "8.5.1, 6.1, false", "8.6.0, 6.0, false", "8.6.0, 6.1, true", "8.6.2, 6.0, true",
      "8.6.2, 6.1, true", "8.15.9, 9.0, false", "9.0.0, 6.0, false", "9.0.0, 9.0, true"})
    void takesALockOfItsLockfileVersionAsUpToDate(String version, String lockfileVersion, boolean upToDate) {
        assertThat(LockfileObject.isUpToDateLockfileVersion(lockfileVersion, PnpmRelease.of(version)))
          .isEqualTo(upToDate);
    }

    @Test
    void writesASingleProjectWithImportersOnlyWhenForced() {
        // given
        String single = "lockfileVersion: '6.0'\n\nsettings:\n  autoInstallPeers: true\n  excludeLinksFromLockfile: false\n" +
                        "\ndependencies:\n  foo:\n    specifier: ^1.0.0\n    version: 1.0.0\n\npackages:\n\n" +
                        "  /foo@1.0.0:\n    resolution: {integrity: sha512-a}\n    dev: false\n";
        LockfileObject lockfile = LockfileReader.read(single, PNPM_8).getLockfile();

        // when
        String unforced = LockfileWriter.writeWantedLockfile(lockfile, null, PNPM_8, false);
        String forced = LockfileWriter.writeWantedLockfile(lockfile, null, PNPM_8, true);

        // then
        assertThat(unforced).isEqualTo(single);
        assertThat(forced).isEqualTo("lockfileVersion: '6.0'\n\nsettings:\n  autoInstallPeers: true\n" +
                                     "  excludeLinksFromLockfile: false\n\nimporters:\n\n  .:\n    dependencies:\n" +
                                     "      foo:\n        specifier: ^1.0.0\n        version: 1.0.0\n\npackages:\n\n" +
                                     "  /foo@1.0.0:\n    resolution: {integrity: sha512-a}\n    dev: false\n");
    }

    @Test
    void normalizesTheBuiltDependencyLists() {
        // given
        LockfileObject lockfile = LockfileReader.read("lockfileVersion: '6.0'\n", PNPM_8).getLockfile();
        lockfile.set("neverBuiltDependencies", new ArrayList<>());
        lockfile.set("onlyBuiltDependencies", new ArrayList<>());
        LockfileObject sorted = LockfileReader.read("lockfileVersion: '6.0'\n", PNPM_8).getLockfile();
        sorted.set("neverBuiltDependencies", new ArrayList<>(Arrays.asList("b", "a")));
        sorted.set("packageExtensionsChecksum", "");

        // when
        String empty = LockfileWriter.writeWantedLockfile(lockfile, null, PNPM_8);
        String nonEmpty = LockfileWriter.writeWantedLockfile(sorted, null, PNPM_8);

        // then
        assertThat(empty).isEqualTo("lockfileVersion: '6.0'\n\nonlyBuiltDependencies: []\n");
        assertThat(nonEmpty).isEqualTo("lockfileVersion: '6.0'\n\nneverBuiltDependencies:\n  - a\n  - b\n");
    }

    /**
     * write.ts' LOCKFILE_YAML_FORMAT has {@code lineWidth: 1000} before 8.15.2 and {@code -1} from it; the expected
     * text is what @zkochan/js-yaml 0.0.6 dumps of the lock under each.
     */
    @Test
    void foldsALineWiderThan1000ColumnsBefore8152() {
        // given
        List<String> words = new ArrayList<>();
        for (int i = 0; i < 130; i++) {
            words.add(String.format("word%04d", i));
        }
        String deprecated = String.join(" ", words);
        String unwrapped = "lockfileVersion: '6.0'\n\npackages:\n\n  /a@1.0.0:\n" +
                           "    resolution: {integrity: sha512-x}\n    deprecated: " + deprecated + "\n    dev: false\n";
        LockfileObject lockfile = LockfileReader.read(unwrapped, PnpmRelease.of("8.15.2")).getLockfile();

        // when
        String before = LockfileWriter.writeWantedLockfile(lockfile, null, PnpmRelease.of("8.15.1"));
        String from = LockfileWriter.writeWantedLockfile(lockfile, null, PnpmRelease.of("8.15.2"));

        // then
        assertThat(before).isEqualTo("lockfileVersion: '6.0'\n\npackages:\n\n  /a@1.0.0:\n" +
                                     "    resolution: {integrity: sha512-x}\n    deprecated: >-\n" +
                                     "      " + String.join(" ", words.subList(0, 110)) + "\n" +
                                     "      " + String.join(" ", words.subList(110, 130)) + "\n    dev: false\n");
        assertThat(from).isEqualTo(unwrapped);
    }

    /**
     * @zkochan/js-yaml 0.0.6, which pnpm 8 bundles, writes no blank lines between the pairs under a key named
     * {@code snapshots}, here a dependency of that name; 0.0.7 does. The expected texts are what each dumps.
     */
    @Test
    void writesNoBlankLinesUnderASnapshotsKey() {
        // given
        String text = "lockfileVersion: '6.0'\n\nimporters:\n\n  .:\n    dependencies:\n      a:\n" +
                      "        specifier: 1.0.0\n        version: 1.0.0\n      snapshots:\n        specifier: 1.0.0\n" +
                      "        version: 1.0.0\n";
        LockfileObject lockfile = LockfileReader.read(text, PNPM_8).getLockfile();
        Map<String, Object> file = obj("{'lockfileVersion':'6.0','importers':{'.':{'dependencies':{'a':" +
                                       "{'specifier':'1.0.0','version':'1.0.0'},'snapshots':{'specifier':'1.0.0'," +
                                       "'version':'1.0.0'}}}}}");

        // when
        String written = LockfileWriter.writeWantedLockfile(lockfile, null, PNPM_8, true);
        String byV007 = JsYamlDumper.dump(file, true, JsYamlDumper.Release.V0_0_7, -1);

        // then
        assertThat(written).isEqualTo(text);
        assertThat(byV007).isEqualTo("lockfileVersion: '6.0'\n\nimporters:\n\n  .:\n    dependencies:\n      a:\n" +
                                     "        specifier: 1.0.0\n        version: 1.0.0\n      snapshots:\n\n" +
                                     "        specifier: 1.0.0\n\n        version: 1.0.0\n");
    }

    @Test
    void writesTheLockfileV6KeysAndRefsOfTheLockfileV9Form() {
        assertThat(DepPath.toLockfileV6DepPath("foo@1.0.0(peer@2.0.0)")).isEqualTo("/foo@1.0.0(peer@2.0.0)");
        assertThat(DepPath.toLockfileV6DepPath("@scope/foo@1.0.0")).isEqualTo("/@scope/foo@1.0.0");
        assertThat(DepPath.toLockfileV6DepPath("file:packages/a")).isEqualTo("file:packages/a");
        assertThat(DepPath.toLockfileV6DepPath("registry.npmjs.org/abbrev@1.1.1"))
          .isEqualTo("registry.npmjs.org/abbrev@1.1.1");
        assertThat(DepPath.toLockfileV6DepPath("github.com/a/b/98e8ff1")).isEqualTo("github.com/a/b/98e8ff1");
        assertThat(DepPath.toLockfileV6Ref("1.0.0(@scope/peer@2.0.0)")).isEqualTo("1.0.0(@scope/peer@2.0.0)");
        assertThat(DepPath.toLockfileV6Ref("@scope/foo@1.0.0")).isEqualTo("/@scope/foo@1.0.0");
        assertThat(DepPath.toLockfileV6Ref("foo@1.0.0(peer@2.0.0)")).isEqualTo("/foo@1.0.0(peer@2.0.0)");
        assertThat(DepPath.toLockfileV6Ref("link:../a")).isEqualTo("link:../a");
        assertThat(DepPath.fromLockfileV6Ref("/foo@1.0.0")).isEqualTo("foo@1.0.0");
        assertThat(DepPath.fromLockfileV6DepPath("/@scope/foo@1.0.0")).isEqualTo("@scope/foo@1.0.0");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
      "lockfileVersion: 5.4\\n|a lockfile v5",
      "lockfileVersion: 6\\n|a lockfileVersion that is no string",
      "lockfileVersion: '6.0'\\npackages:\\n  registry.npmjs.org/abbrev@1.1.1:\\n    resolution: {integrity: x}\\n|no registry package's",
      "lockfileVersion: '6.0'\\npackages:\\n  file:local:\\n    resolution: {directory: local, type: directory}\\n|no registry package's",
      "lockfileVersion: '6.0'\\npackages:\\n  /a@1.0.0_b@1.0.0:\\n    resolution: {integrity: x}\\n|peer suffix",
      "lockfileVersion: '6.0'\\npackages:\\n  /a@1.0.0(b@1.0.0(c@1.0.0)):\\n    resolution: {integrity: x}\\n|peer suffix",
      "lockfileVersion: '6.0'\\n<<<<<<< HEAD\\nx: 1\\n=======\\nx: 2\\n>>>>>>> b\\n|merge conflicts"
    })
    void leavesOutLocksWhoseLockfileV6FormThePortDoesNotHold(String lock, String refused) {
        // given
        PnpmLockRegenerator.Inputs inputs = inputs(lock.replace("\\n", "\n"), "{\"name\":\"root\"}", null);

        // when
        String unsupported = Pnpm10Profile.unsupported(inputs, PNPM_8);

        // then
        assertThat(unsupported).startsWith("the pnpm 8 native profile for").contains(refused);
    }

    @Test
    void leavesOutALockfileV61Before860() {
        // given
        PnpmLockRegenerator.Inputs inputs = inputs("lockfileVersion: '6.1'\n", "{\"name\":\"root\"}", null);

        // when, then
        assertThat(Pnpm10Profile.unsupported(inputs, PnpmRelease.of("8.5.1"))).contains("a lockfile 6.1");
        assertThat(Pnpm10Profile.unsupported(inputs, PnpmRelease.of("8.6.0"))).isNull();
    }

    @Test
    void takesALockfileV6AndALockfileV9AsPnpm8() {
        // given
        PnpmLockRegenerator.Inputs v6 = inputs("lockfileVersion: '6.0'\n\ndependencies:\n  foo:\n" +
                                               "    specifier: ^1.0.0\n    version: 1.0.0\n", "{\"name\":\"root\"}", null);
        PnpmLockRegenerator.Inputs v9 = inputs("lockfileVersion: '9.0'\n\nimporters:\n\n  .: {}\n",
          "{\"name\":\"root\"}", null);

        // when, then
        assertThat(Pnpm10Profile.unsupported(v6, PNPM_8)).isNull();
        assertThat(Pnpm10Profile.unsupported(v9, PNPM_8)).isNull();
        assertThat(Pnpm10Profile.unsupported(v6, PnpmRelease.of("9.0.0"))).contains("a lockfile v6");
    }

    @Test
    void leavesOutInjectedDependencies() {
        // given
        PnpmLockRegenerator.Inputs inputs = inputs(null, "{\"name\":\"root\",\"dependencies\":{\"a\":\"workspace:*\"}," +
                                                         "\"dependenciesMeta\":{\"a\":{\"injected\":true}}}", null);

        // when, then
        assertThat(Pnpm10Profile.unsupported(inputs, PNPM_8)).contains("injected dependencies");
    }

    @Test
    void leavesOutAnAliasUnderAScopeWithItsOwnRegistry() {
        // given
        String manifest = "{\"name\":\"root\",\"dependencies\":{\"@my/bar\":\"npm:bar@^1.0.0\"," +
                          "\"@my/own\":\"npm:@my/other@^1.0.0\"}}";
        String npmrc = "@my:registry=https://my.reg/\n";

        // when
        String refused = Pnpm10Profile.unsupported(inputs(null, manifest, npmrc), PNPM_8);
        String withoutTheScopesRegistry = Pnpm10Profile.unsupported(inputs(null, manifest, null), PNPM_8);

        // then
        assertThat(refused).contains("an npm: alias under a scope with its own registry");
        assertThat(withoutTheScopesRegistry).isNull();
    }

    private static PnpmLockRegenerator.Inputs inputs(@Nullable String lock, String manifest, @Nullable String npmrc) {
        Map<String, String> manifests = Collections.singletonMap("", manifest);
        Map<String, String> files = npmrc == null ? Collections.emptyMap() : Collections.singletonMap(".npmrc", npmrc);
        return PnpmLockRegenerator.Inputs.builder()
          .lock(lock)
          .manifests(manifests)
          .files(files)
          .paths(PnpmScenarios.paths(files, manifests, ""))
          .release(PNPM_8)
          .build();
    }
}
