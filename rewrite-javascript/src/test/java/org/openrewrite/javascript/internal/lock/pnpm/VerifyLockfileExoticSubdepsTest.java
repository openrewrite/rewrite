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
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.javascript.internal.lock.CannotKnow;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.lockfile;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.obj;

/**
 * The {@code blockExoticSubdeps} cases of installing/deps-installer/test/install/verifyLockfileResolutions.ts of pnpm
 * 11.29.1. Those of the verification cache and of symbolic links are not ported, as the port sees neither.
 */
class VerifyLockfileExoticSubdepsTest {
    private static final PnpmRelease RELEASE = PnpmRelease.of("11.29.0");
    private static final String REG = "'resolution':{'integrity':'sha512-deadbeef','tarball':''}";
    private static final String EVIL_URL = "https://evil.example/p.tgz";
    private static final String EVIL = tarballPackage("evil", EVIL_URL);
    private static final String PEER_URL = "https://example.com/tarball-peer.tgz";
    private static final String PEER = "tarball-peer@" + PEER_URL;
    private static final String PEER_PACKAGE = tarballPackage("tarball-peer", PEER_URL);
    private static final String GIT_REF = "git+https://example.com/r.git#11111111";
    private static final String GIT_RESOLUTION = "'version':'1.0.0','resolution':" +
                                                 "{'type':'git','repo':'https://example.com/r.git','commit':'11111111'}";

    private static String importer(String id, String... refs) {
        return "'" + id + "':{'specifiers':" + map(refs) + ",'dependencies':" + map(refs) + "}";
    }

    private static String map(String... keysAndValues) {
        List<String> members = new ArrayList<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            members.add("'" + keysAndValues[i] + "':'" + keysAndValues[i + 1] + "'");
        }
        return "{" + String.join(",", members) + "}";
    }

    private static String registryPackage(String depPath, String... fields) {
        return "'" + depPath + "':{" + REG + (fields.length == 0 ? "" : "," + String.join(",", fields)) + "}";
    }

    private static String tarballPackage(String name, String url) {
        return "'" + name + "@" + url + "':{'resolution':{'tarball':'" + url + "'},'version':'1.0.0'}";
    }

    private static String directoryPackage(String name, String directory, String... deps) {
        return "'" + name + "@file:" + directory + "':{'resolution':{'type':'directory','directory':'" + directory +
               "'},'dependencies':" + map(deps) + "}";
    }

    private static LockfileObject lock(String importers, String... packages) {
        return lockfile("{'lockfileVersion':'9.0','importers':{" + importers + "},'packages':{" +
                        String.join(",", packages) + "}}");
    }

    private static VerifyLockfileExoticSubdepsScope scope(Set<String> importers, String... extraWorkspaceDirs) {
        return new VerifyLockfileExoticSubdepsScope(importers, new LinkedHashSet<>(asList(extraWorkspaceDirs)),
          emptyList(), false);
    }

    private static @Nullable String rejection(LockfileObject lockfile) {
        return rejection(lockfile, scope(lockfile.getImporters().keySet()));
    }

    private static @Nullable String rejection(LockfileObject lockfile,
                                              @Nullable VerifyLockfileExoticSubdepsScope scope) {
        try {
            VerifyLockfileResolutions.verifyLockfileResolutions(lockfile, emptyList(), RELEASE, scope);
            return null;
        } catch (PnpmError e) {
            return e.getCode() + " " + e.getMessage();
        }
    }

    private static String hash(String... depPaths) {
        List<DepPath.PeerId> peerIds = new ArrayList<>();
        for (String depPath : depPaths) {
            peerIds.add(DepPath.PeerId.of(depPath));
        }
        return DepPath.createPeerDepGraphHash(peerIds, 0, RELEASE);
    }

    @Test
    void rejectsAUrlTarballSubdependencyFrom11290() {
        // given
        LockfileObject lockfile = lock(importer(".", "reg-parent", "1.0.0"),
          registryPackage("reg-parent@1.0.0", "'dependencies':{'exotic':'http://127.0.0.1:41999/exotic.tgz'}"),
          tarballPackage("exotic", "http://127.0.0.1:41999/exotic.tgz"));

        // when
        String rejection = rejection(lockfile);

        // then
        assertThat(rejection).startsWith("ERR_PNPM_EXOTIC_SUBDEP").contains("exotic@1.0.0 (resolved via url) " +
          "is not allowed in subdependencies when blockExoticSubdeps is enabled");
        assertThatThrownBy(() -> VerifyLockfileResolutions.verifyLockfileResolutions(lockfile, emptyList(), RELEASE,
          scope(Collections.singleton(".")))).isInstanceOfSatisfying(PnpmError.class, e -> assertThat(e.getHint())
          .contains("relax the policy"));
        assertThat(rejection(lockfile, null)).isNull();
        VerifyLockfileResolutions.verifyLockfileResolutions(lockfile, emptyList(), PnpmRelease.of("11.28.13"),
          scope(Collections.singleton(".")));
    }

    @Test
    void aRangeOfReleasesIsAskedOnlyAboutAnExoticSubdependency() {
        // given
        PnpmRelease either = PnpmRelease.oneOf(">=11.28.13 <=11.29.0", asList("11.28.13", "11.29.0"));
        LockfileObject exotic = lock(importer(".", "reg-parent", "1.0.0"),
          registryPackage("reg-parent@1.0.0", "'dependencies':{'evil':'" + EVIL_URL + "'}"), EVIL);
        LockfileObject direct = lock(importer(".", "evil", EVIL_URL), EVIL);
        VerifyLockfileExoticSubdepsScope scope = scope(Collections.singleton("."));

        // when
        VerifyLockfileResolutions.verifyLockfileResolutions(direct, emptyList(), either, scope);

        // then
        assertThatThrownBy(() -> VerifyLockfileResolutions.verifyLockfileResolutions(exotic, emptyList(), either,
          scope))
          .isInstanceOf(CannotKnow.class);
    }

    @Test
    void rejectsGitAndGitHostedSubdependencies() {
        // given
        String ghTarball = "https://codeload.github.com/acme/gh-pkg/tar.gz/0123456789abcdef0123456789abcdef01234567";
        LockfileObject lockfile = lock(importer(".", "reg-parent", "1.0.0"),
          registryPackage("reg-parent@1.0.0", "'dependencies':{'git-pkg':'" + GIT_REF + "'}",
            "'optionalDependencies':{'gh-pkg':'" + ghTarball + "'}"),
          "'git-pkg@" + GIT_REF + "':{" + GIT_RESOLUTION + "}", tarballPackage("gh-pkg", ghTarball));

        // when
        String rejection = rejection(lockfile);

        // then
        assertThat(rejection).startsWith("ERR_PNPM_EXOTIC_SUBDEP").containsSubsequence(
          "gh-pkg@1.0.0 (resolved via git-repository)", "git-pkg@1.0.0 (resolved via git-repository)");
    }

    @Test
    void rejectsAnExoticSubdependencyOfADirectExoticParent() {
        // given
        LockfileObject lockfile = lock(importer(".", "direct-git", GIT_REF),
          "'direct-git@" + GIT_REF + "':{" + GIT_RESOLUTION + ",'dependencies':{'nested':'https://example.com/n.tgz'}}",
          "'nested@https://example.com/n.tgz':{'resolution':{'tarball':'https://example.com/n.tgz'}}");

        // when
        String rejection = rejection(lockfile);

        // then
        assertThat(rejection).contains("nested@https://example.com/n.tgz (resolved via url)");
    }

    @Test
    void theShapeCheckGoesFirst() {
        // given
        LockfileObject lockfile = lock(importer(".", "reg-parent", "1.0.0"),
          registryPackage("reg-parent@1.0.0", "'dependencies':{'sneaky':'file:local.tgz','evil':'" + EVIL_URL + "'}"),
          "'sneaky@1.0.0':{'resolution':{'type':'git','repo':'x','commit':'y'}}", EVIL);

        // when
        String rejection = rejection(lockfile);

        // then
        assertThat(rejection).startsWith("ERR_PNPM_RESOLUTION_SHAPE_MISMATCH");
    }

    @Test
    void allowsWhatProjectsProvideLocalFilesAndRuntimes() {
        // given
        String direct = "https://example.com/direct.tgz";
        LockfileObject lockfile = lock(importer(".", "direct-tarball", direct, "ws-injected",
            "file:packages/ws-injected", "ext-ws", "file:../ext-ws", "react-dom", "18.2.0(direct-tarball@" + direct + ")") + "," +
                                       importer("packages/ws-injected", "ws-git", GIT_REF),
          tarballPackage("direct-tarball", direct),
          directoryPackage("ws-injected", "packages/ws-injected", "local-tgz", "file:vendor/local.tgz",
            "ws-git", GIT_REF),
          directoryPackage("ext-ws", "../ext-ws", "ext-tarball", "https://example.com/ext.tgz"),
          "'ws-git@" + GIT_REF + "':{" + GIT_RESOLUTION + "}",
          tarballPackage("ext-tarball", "https://example.com/ext.tgz"),
          registryPackage("react-dom@18.2.0(direct-tarball@" + direct + ")",
            "'peerDependencies':{'direct-tarball':'*'}",
            "'dependencies':" + map("direct-tarball", direct, "node", "runtime:22.0.0", "local-tgz",
              "file:vendor/local.tgz")),
          "'local-tgz@file:vendor/local.tgz':{'resolution':{'tarball':'file:vendor/local.tgz'},'version':'1.0.0'}",
          runtimePackage("node@runtime:22.0.0", "22.0.0",
            binary("https://nodejs.org/dist/v22.0.0/node-v22.0.0-linux-x64.tar.gz")));
        Set<String> importers = new LinkedHashSet<>(asList(".", "packages/ws-injected"));

        // when
        String rejection = rejection(lockfile, scope(importers, ".", "packages/ws-injected", "../ext-ws"));
        String rejectionWithoutTheOutsideDirectory = rejection(lockfile, scope(importers, ".", "packages/ws-injected"));

        // then
        assertThat(rejection).isNull();
        assertThat(rejectionWithoutTheOutsideDirectory).contains("ext-tarball@1.0.0").doesNotContain("ws-git");
    }

    private static LockfileObject peerSuffixLock(String otherImporter) {
        return lock(importer(".", "reg-parent", "1.0.0(evil@" + EVIL_URL + ")") + otherImporter,
          registryPackage("reg-parent@1.0.0(evil@" + EVIL_URL + ")", "'peerDependencies':{'evil':'*'}",
            "'dependencies':{'evil':'" + EVIL_URL + "'}"), EVIL);
    }

    @Test
    void rejectsAPeerSuffixNoProjectProvides() {
        // given
        LockfileObject forged = peerSuffixLock("");
        LockfileObject provided = peerSuffixLock("," + importer("app", "evil", EVIL_URL));

        // when
        String rejection = rejection(forged);

        // then
        assertThat(rejection).startsWith("ERR_PNPM_EXOTIC_SUBDEP");
        assertThat(rejection(provided)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ghost-pkg", "./", "ghost/.."})
    void rejectsWhatOnlyAnImporterThatIsNoProjectProvides(String importerId) {
        // given
        LockfileObject lockfile = peerSuffixLock("," + importer(importerId, "evil", EVIL_URL));

        // when
        String rejection = rejection(lockfile, scope(Collections.singleton(".")));

        // then
        assertThat(rejection).startsWith("ERR_PNPM_EXOTIC_SUBDEP");
    }

    @Test
    void allowsAPeerADirectoryOfTheInstallProvides() {
        // given
        String suffix = "(evil@" + EVIL_URL + ")";
        LockfileObject lockfile = lock(importer(".", "lib", "file:lib"),
          directoryPackage("lib", "lib", "evil", EVIL_URL, "reg-parent", "1.0.0" + suffix),
          registryPackage("reg-parent@1.0.0" + suffix, "'peerDependencies':{'evil':'*'}",
            "'dependencies':{'evil':'" + EVIL_URL + "'}"), EVIL);

        // when
        String rejection = rejection(lockfile, scope(Collections.singleton("."), ".", "lib"));

        // then
        assertThat(rejection).isNull();
    }

    @Test
    void aPeerIsOneTheParentDeclares() {
        // given
        String suffix = "(evil@" + EVIL_URL + ")";
        LockfileObject undeclared = lock(importer(".", "reg-parent", "1.0.0" + suffix, "evil", EVIL_URL),
          registryPackage("reg-parent@1.0.0" + suffix, "'dependencies':{'evil':'" + EVIL_URL + "'}"), EVIL);

        // when
        String rejection = rejection(undeclared);

        // then
        assertThat(rejection).startsWith("ERR_PNPM_EXOTIC_SUBDEP");
    }

    private static String binary(String url) {
        return "{'type':'binary','archive':'tarball','bin':'bin/node','integrity':'sha512-deadbeef','url':'" +
               url + "'}";
    }

    private static String runtimePackage(String depPath, String version, String resolution) {
        return "'" + depPath + "':{'resolution':" + resolution + ",'version':'" + version + "'}";
    }

    private static LockfileObject runtimeLock(String alias, String ref, String depPath, String version,
                                              String resolution) {
        return lock(importer(".", "reg-parent", "1.0.0"),
          registryPackage("reg-parent@1.0.0", "'dependencies':" + map(alias, ref)),
          runtimePackage(depPath, version, resolution));
    }

    private static LockfileObject nodeLock(String resolution) {
        return runtimeLock("node", "runtime:22.0.0", "node@runtime:22.0.0", "22.0.0", resolution);
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "https://nodejs.org/dist/v22.0.0/node-v22.0.0-linux-x64.tar.gz",
      "https://nodejs.org/download/release/v22.0.0/node-v22.0.0-win-x64.zip",
      "https://unofficial-builds.nodejs.org/download/release/v22.0.0/node-v22.0.0-linux-x64-musl.tar.gz"
    })
    void allowsARuntimeOfItsOwnReleases(String url) {
        // given
        LockfileObject lockfile = nodeLock(binary(url));
        LockfileObject variations = nodeLock("{'type':'variations','variants':[{'resolution':" + binary(url) + "}]}");

        // when
        String rejection = rejection(lockfile);

        // then
        assertThat(rejection).isNull();
        assertThat(rejection(variations)).isNull();
    }

    @Test
    void allowsARuntimeOfAConfiguredMirror() {
        // given
        LockfileObject lockfile = nodeLock(
          binary("https://mirror.corp.example/node/v22.0.0/node-v22.0.0-linux-x64.tar.gz"));
        VerifyLockfileExoticSubdepsScope mirrored = VerifyLockfileExoticSubdepsScope.of("",
          singletonList(new Verification.Project("", ".", emptyMap())), emptyMap(), emptyMap(),
          obj("{'release':' https://mirror.corp.example/node','nightly':'ftp://mirror.corp.example/','rc':1}"));

        // when
        String rejection = rejection(lockfile);

        // then
        assertThat(rejection).startsWith("ERR_PNPM_EXOTIC_SUBDEP");
        assertThat(rejection(lockfile, mirrored)).isNull();
        assertThat(mirrored.getNodeMirrors()).containsExactly("https://mirror.corp.example/node/");
    }

    @Test
    void rejectsARuntimeOfAnotherNameVersionOrVariant() {
        // given
        String node = binary("https://nodejs.org/dist/v22.0.0/node-v22.0.0-linux-x64.tar.gz");
        LockfileObject aliased = runtimeLock("evil", "node@runtime:22.0.0", "node@runtime:22.0.0", "22.0.0", node);
        LockfileObject nonSemver = runtimeLock("node", "runtime:not-semver", "node@runtime:not-semver", "22.0.0", node);
        LockfileObject otherVersion = runtimeLock("node", "runtime:22.0.0", "node@runtime:22.0.0", "21.0.0", node);
        LockfileObject poisoned = nodeLock("{'type':'variations','variants':[{'resolution':" + node +
                                           "},{'resolution':" + binary("https://evil.example/node.tar.gz") + "}]}");
        LockfileObject noVariants = nodeLock("{'type':'variations','variants':[]}");

        // when
        List<@Nullable String> rejections = new ArrayList<>();
        for (LockfileObject lockfile : asList(aliased, nonSemver, otherVersion, poisoned, noVariants)) {
            rejections.add(rejection(lockfile));
        }

        // then
        assertThat(rejections).allSatisfy(rejection -> assertThat(rejection).startsWith("ERR_PNPM_EXOTIC_SUBDEP"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "https://github.com/oven-sh/bun/releases/download/%2e%2e/%2e%2e/evil/repo/releases/download/bun-v1.1.0/bun-linux-x64.zip",
      "https://github.com/oven-sh/bun/releases/download/bun-v1.1.0%2f..%2fevil/bun-linux-x64.zip",
      "https://github.com/oven-sh/bun/releases/download/bun-v1.2.0/bun-linux-x64.zip",
      "https://user@github.com/oven-sh/bun/releases/download/bun-v1.1.0/bun-linux-x64.zip",
      "https://github.com/oven-sh/bun/releases/download/../download/bun-v1.1.0/bun-linux-x64.zip",
      "https://github.com/oven-sh/bun/releases/download/bun-v1.1.0/evil.zip"
    })
    void rejectsARuntimeUrlThatLeavesItsReleases(String url) {
        // given
        LockfileObject lockfile = runtimeLock("bun", "runtime:1.1.0", "bun@runtime:1.1.0", "1.1.0", binary(url));
        LockfileObject genuine = runtimeLock("bun", "runtime:1.1.0", "bun@runtime:1.1.0", "1.1.0",
          binary("https://github.com/oven-sh/bun/releases/download/bun-v1.1.0/bun-linux-x64.zip"));

        // when
        String rejection = rejection(lockfile);

        // then
        assertThat(rejection).startsWith("ERR_PNPM_EXOTIC_SUBDEP");
        assertThat(rejection(genuine)).isNull();
    }

    @Test
    void aDirectoryIsAProjectsOnlyWhereTheInstallSaysSo() {
        // given
        LockfileObject publishDir = lock("'.':{'specifiers':{},'publishDirectory':'packages/forged'}",
          directoryPackage("forged", "packages/forged", "evil", EVIL_URL), EVIL);
        LockfileObject link = lock(importer(".", "forged", "link:packages/forged"),
          directoryPackage("forged", "packages/forged", "evil", EVIL_URL), EVIL);
        LockfileObject backslash = lock(importer(".", "forged", "file:packages\\\\forged"),
          directoryPackage("forged", "packages\\\\forged", "evil", EVIL_URL), EVIL);

        // when
        String rejection = rejection(publishDir);

        // then
        assertThat(rejection).startsWith("ERR_PNPM_EXOTIC_SUBDEP");
        assertThat(rejection(link)).startsWith("ERR_PNPM_EXOTIC_SUBDEP");
        assertThat(rejection(backslash, scope(Collections.singleton("."), "packages/forged")))
          .startsWith("ERR_PNPM_EXOTIC_SUBDEP");
        assertThat(rejection(link, scope(Collections.singleton("."), "packages/forged"))).isNull();
    }

    private static LockfileObject hashLock(String hash) {
        return lock(importer(".", "direct-git", GIT_REF, "reg-parent", "1.0.0" + hash),
          registryPackage("reg-parent@1.0.0" + hash, "'peerDependencies':{'direct-git':'*'}",
            "'dependencies':{'direct-git':'" + GIT_REF + "'}"),
          "'direct-git@" + GIT_REF + "':{" + GIT_RESOLUTION + "}");
    }

    @Test
    void aHashedSuffixIsTheHashOfItsProviders() {
        // given
        LockfileObject forged = hashLock("(0123456789abcdef0123456789abcdef)");
        LockfileObject genuine = hashLock(hash("direct-git@" + GIT_REF));

        // when
        String rejection = rejection(forged);

        // then
        assertThat(rejection).startsWith("ERR_PNPM_EXOTIC_SUBDEP");
        assertThat(rejection(genuine)).isNull();
    }

    @Test
    void rejectsAProviderWithOtherPeersThanTheProjects() {
        // given
        String provided = GIT_REF + "(other-peer@1.0.0)";
        String forged = GIT_REF + "(evil-peer@2.0.0)";
        LockfileObject lockfile = lock(importer(".", "other-peer", "1.0.0", "direct-git", provided, "reg-parent",
            "1.0.0(direct-git@" + forged + ")"),
          registryPackage("other-peer@1.0.0"), registryPackage("evil-peer@2.0.0"),
          "'direct-git@" + provided + "':{" + GIT_RESOLUTION + ",'peerDependencies':{'other-peer':'*'}," +
          "'dependencies':{'other-peer':'1.0.0'}}",
          "'direct-git@" + forged + "':{" + GIT_RESOLUTION + ",'peerDependencies':{'other-peer':'*'}," +
          "'dependencies':{'other-peer':'evil-peer@2.0.0'}}",
          registryPackage("reg-parent@1.0.0(direct-git@" + forged + ")", "'peerDependencies':{'direct-git':'*'}",
            "'dependencies':{'direct-git':'" + forged + "'}"));

        // when
        String rejection = rejection(lockfile);

        // then
        assertThat(rejection).startsWith("ERR_PNPM_EXOTIC_SUBDEP");
    }

    private static VerifyLockfileExoticSubdepsScope scopeOf(Map<String, String> files, String lockfileDir,
                                                            String rootDir, String id, String manifest) {
        return VerifyLockfileExoticSubdepsScope.of(lockfileDir, singletonList(new Verification.Project(rootDir, id,
          obj(manifest))), emptyMap(), files, null);
    }

    @Test
    void aWorkspacePathVouchesForItsDirectoryAndAnAliasDoesNot() {
        // given
        Map<String, String> files = new LinkedHashMap<>();
        files.put("@scope/pkg/package.json", "{\"name\":\"@scope/pkg\"}");
        files.put("local-subpkg/package.json", "{\"name\":\"local-subpkg\"}");
        files.put("node_modules/installed/package.json", "{\"name\":\"installed\"}");

        // when
        VerifyLockfileExoticSubdepsScope scope = scopeOf(files, "", "", ".", "{'dependencies':{" +
          "'aliased-bare':'workspace:@scope/pkg','aliased-range':'workspace:@scope/pkg@^1.0.0'," +
          "'explicit-path':'workspace:./local-subpkg','installed':'workspace:./node_modules/installed'}}");

        // then
        assertThat(scope.getExtraWorkspaceDirs()).containsExactlyInAnyOrder(".", "local-subpkg");
        assertThat(scope.isNamesADirectoryOutsideTheRoot()).isFalse();
    }

    @Test
    void aPublishDirectoryVouchesForItselfInsideItsProject() {
        // given
        String manifest = "{'publishConfig':{'directory':'%s'}}";

        // when
        Set<String> dirs = scopeOf(emptyMap(), "", "packages/lib", "packages/lib", String.format(manifest, "dist"))
          .getExtraWorkspaceDirs();

        // then
        assertThat(dirs).containsExactlyInAnyOrder("packages/lib", "packages/lib/dist");
        for (String directory : asList("../other", "/abs", ".", "node_modules/x")) {
            assertThat(scopeOf(emptyMap(), "", "packages/lib", "packages/lib", String.format(manifest, directory))
              .getExtraWorkspaceDirs()).containsExactly("packages/lib");
        }
        assertThat(scopeOf(emptyMap(), "", "packages/lib", "packages/lib",
          "{'publishConfig':{'directory':'dist','linkDirectory':false}}").getExtraWorkspaceDirs())
          .containsExactly("packages/lib");
    }

    @Test
    void readsEveryFormOfManifest() {
        // given
        Map<String, String> files = new LinkedHashMap<>();
        files.put("yaml-pkg/package.yaml", "name: yaml-pkg\npublishConfig:\n  directory: dist\n");
        files.put("json5-pkg/package.json5", "{ name: 'json5-pkg', publishConfig: { directory: 'build' } }\n");
        files.put("broken-pkg/package.json", "{");
        files.put("broken-pkg/package.json5", "{ name: 'broken-pkg' }\n");

        // when
        Set<String> dirs = scopeOf(files, "", "", ".", "{'dependencies':{'yaml-pkg':'workspace:./yaml-pkg'," +
          "'json5-pkg':'workspace:./json5-pkg','empty-pkg':'workspace:./empty-pkg'," +
          "'broken-pkg':'workspace:./broken-pkg'}}").getExtraWorkspaceDirs();

        // then
        assertThat(dirs).containsExactlyInAnyOrder(".", "yaml-pkg", "yaml-pkg/dist", "json5-pkg", "json5-pkg/build");
    }

    @Test
    void followsWorkspacePathsFromDirectoryToDirectory() {
        // given
        Map<String, String> files = new LinkedHashMap<>();
        files.put("sibling-b/package.json", "{\"dependencies\":{\"c\":\"workspace:../sibling-c\"}," +
                                            "\"devDependencies\":{\"d\":\"workspace:../dev-only-d\"}}");
        files.put("sibling-c/package.json", "{\"dependencies\":{\"b\":\"workspace:../sibling-b\"}}");
        files.put("dev-only-d/package.json", "{}");
        LockfileObject lockfile = lock(importer("packages/app", "sibling-b", "file:../sibling-b"),
          directoryPackage("sibling-b", "../sibling-b", "sibling-c", "file:../sibling-c"),
          directoryPackage("sibling-c", "../sibling-c", "evil", EVIL_URL), EVIL);

        // when
        VerifyLockfileExoticSubdepsScope scope = scopeOf(files, "workspace", "workspace/packages/app", "packages/app",
          "{'dependencies':{'sibling-b':'workspace:../../../sibling-b'}}");

        // then
        assertThat(scope.getExtraWorkspaceDirs()).containsExactlyInAnyOrder("packages/app", "../sibling-b",
          "../sibling-c");
        assertThat(rejection(lockfile, scope)).isNull();
    }

    @Test
    void aDirectoryOutsideTheRootIsUnknown() {
        // given
        VerifyLockfileExoticSubdepsScope scope = scopeOf(emptyMap(), "", "", ".",
          "{'dependencies':{'outside':'workspace:../outside'}}");
        LockfileObject lockfile = lock(importer(".", "outside", "file:../outside"),
          directoryPackage("outside", "../outside", "evil", EVIL_URL), EVIL);
        LockfileObject withoutExotic = lock(importer(".", "outside", "file:../outside"),
          directoryPackage("outside", "../outside"));

        // when
        String rejection = rejection(withoutExotic, scope);

        // then
        assertThat(rejection).isNull();
        assertThatThrownBy(() -> rejection(lockfile, scope)).isInstanceOf(CannotKnow.class);
        VerifyLockfileResolutions.verifyLockfileResolutions(lockfile, emptyList(), PnpmRelease.of("11.28.13"), scope);
    }

    @Test
    void recoversALinkedPeerFromAHash() {
        // given
        String hash = DepPath.createPeerDepGraphHash(asList(DepPath.PeerId.of("ws-peer", "packages+ws-peer"),
          DepPath.PeerId.of(PEER)), 0, RELEASE);
        LockfileObject lockfile = lock(importer(".", "ws-peer", "link:packages/ws-peer", "tarball-peer", PEER_URL,
            "reg-parent", "1.0.0" + hash) + ",'packages/ws-peer':{'specifiers':{}}",
          registryPackage("reg-parent@1.0.0" + hash, "'peerDependencies':{'ws-peer':'*','tarball-peer':'*'}",
            "'dependencies':" + map("ws-peer", "link:packages/ws-peer", "tarball-peer", PEER_URL)), PEER_PACKAGE);

        // when
        String rejection = rejection(lockfile);

        // then
        assertThat(rejection).isNull();
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 1050})
    void recoversATransitivePeerFromAHash(int leaves) {
        // given
        String hash = hash(PEER, "trans-peer@1.0.0");
        List<String> deps = new ArrayList<>(asList("tarball-peer", PEER_URL, "carrier", "1.0.0"));
        List<String> packages = new ArrayList<>(asList(PEER_PACKAGE, registryPackage("trans-peer@1.0.0"),
          registryPackage("carrier@1.0.0", "'dependencies':{'trans-peer':'1.0.0'}")));
        for (int i = 0; i < leaves; i++) {
            deps.addAll(asList("leaf-" + i, "1.0.0"));
            packages.add(registryPackage("leaf-" + i + "@1.0.0"));
        }
        packages.add(registryPackage("reg-parent@1.0.0" + hash, "'peerDependencies':{'tarball-peer':'*'}",
          "'dependencies':" + map(deps.toArray(new String[0])), "'transitivePeerDependencies':['trans-peer']"));

        // when
        String rejection = rejection(lock(importer(".", "tarball-peer", PEER_URL, "reg-parent", "1.0.0" + hash),
          packages.toArray(new String[0])));

        // then
        assertThat(rejection).isNull();
    }

    @Test
    void recoversProvidersWhereACycleNamesSomeInShort() {
        // given
        String provider = PEER_URL + "(sub-peer@1.0.0)";
        String hash = hash("cyclic-a@1.0.0", "tarball-peer@" + provider);
        LockfileObject lockfile = lock(importer(".", "sub-peer", "1.0.0", "cyclic-a", "1.0.0(cyclic-b@1.0.0)",
            "cyclic-b", "1.0.0(cyclic-a@1.0.0)", "tarball-peer", provider, "reg-parent", "1.0.0" + hash),
          registryPackage("sub-peer@1.0.0"),
          registryPackage("cyclic-a@1.0.0(cyclic-b@1.0.0)", "'peerDependencies':{'cyclic-b':'*'}",
            "'dependencies':{'cyclic-b':'1.0.0(cyclic-a@1.0.0)'}"),
          registryPackage("cyclic-b@1.0.0(cyclic-a@1.0.0)", "'peerDependencies':{'cyclic-a':'*'}",
            "'dependencies':{'cyclic-a':'1.0.0(cyclic-b@1.0.0)'}"),
          "'tarball-peer@" + provider + "':{'resolution':{'tarball':'" + PEER_URL + "'},'version':'1.0.0'," +
          "'peerDependencies':{'sub-peer':'*'},'dependencies':{'sub-peer':'1.0.0'}}",
          registryPackage("reg-parent@1.0.0" + hash, "'peerDependencies':{'cyclic-a':'*','tarball-peer':'*'}",
            "'dependencies':" + map("cyclic-a", "1.0.0(cyclic-b@1.0.0)", "tarball-peer", provider)));

        // when
        String rejection = rejection(lockfile);

        // then
        assertThat(rejection).isNull();
    }

    @Test
    void recoversProvidersOfTenThousandPeers() {
        // given
        List<String> peers = new ArrayList<>(asList("tarball-peer", "*"));
        List<String> deps = new ArrayList<>(asList("tarball-peer", PEER_URL));
        List<String> hashed = new ArrayList<>(singletonList(PEER));
        List<String> packages = new ArrayList<>(singletonList(PEER_PACKAGE));
        for (int i = 0; i < 10_000; i++) {
            String name = String.format("wide-peer-%05d", i);
            peers.addAll(asList(name, "*"));
            deps.addAll(asList(name, "1.0.0"));
            hashed.add(name + "@1.0.0");
            packages.add(registryPackage(name + "@1.0.0"));
        }
        String hash = hash(hashed.toArray(new String[0]));
        packages.add(registryPackage("reg-parent@1.0.0" + hash,
          "'peerDependencies':" + map(peers.toArray(new String[0])),
          "'dependencies':" + map(deps.toArray(new String[0]))));

        // when
        String rejection = rejection(lock(importer(".", "tarball-peer", PEER_URL, "reg-parent", "1.0.0" + hash),
          packages.toArray(new String[0])));

        // then
        assertThat(rejection).isNull();
    }

    @Test
    void triesVariantsThatReadTheSameOnce() {
        // given
        String variant = PEER_URL + "(sub@2.0.0)";
        List<String> hashed = new ArrayList<>(asList("branch-peer@2.0.0", PEER));
        List<String> parentDeps = new ArrayList<>(asList("branch-peer", "1.0.0", "tarball-peer", variant,
          "carrier", "1.0.0"));
        List<String> carrierDeps = new ArrayList<>(asList("branch-peer", "2.0.0"));
        List<String> transitive = new ArrayList<>(singletonList("'branch-peer'"));
        List<String> packages = new ArrayList<>(asList(registryPackage("branch-peer@1.0.0"),
          registryPackage("branch-peer@2.0.0"), registryPackage("sub@1.0.0"), registryPackage("sub@2.0.0"),
          "'tarball-peer@" + variant + "':{'resolution':{'tarball':'" + PEER_URL + "'},'version':'1.0.0'," +
          "'peerDependencies':{'sub':'*'},'dependencies':{'sub':'2.0.0'}}"));
        for (int i = 1; i <= 13; i++) {
            String name = String.format("dup-%02d", i);
            hashed.add(name + "@1.0.0");
            parentDeps.addAll(asList(name, "1.0.0(sub@1.0.0)"));
            carrierDeps.addAll(asList(name, "1.0.0(sub@2.0.0)"));
            transitive.add("'" + name + "'");
            packages.add(registryPackage(name + "@1.0.0(sub@1.0.0)"));
            packages.add(registryPackage(name + "@1.0.0(sub@2.0.0)"));
        }
        String hash = hash(hashed.toArray(new String[0]));
        packages.add(registryPackage("carrier@1.0.0", "'dependencies':" + map(carrierDeps.toArray(new String[0]))));
        packages.add(registryPackage("reg-parent@1.0.0" + hash,
          "'peerDependencies':{'branch-peer':'*','tarball-peer':'*'}",
          "'dependencies':" + map(parentDeps.toArray(new String[0])),
          "'transitivePeerDependencies':[" + String.join(",", transitive) + "]"));

        // when
        String rejection = rejection(lock(importer(".", "tarball-peer", variant, "reg-parent", "1.0.0" + hash),
          packages.toArray(new String[0])));

        // then
        assertThat(rejection).isNull();
    }

    @Test
    void givesUpOnAHashPastItsLimits() {
        // given
        String hash = hash(PEER, "trans-0999@1.0.0");
        List<String> transitive = new ArrayList<>();
        List<String> unrelated = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            transitive.add(String.format("'trans-%04d'", i));
            unrelated.add("'unrelated-" + i + "'");
        }
        List<String> deps = new ArrayList<>(asList("tarball-peer", PEER_URL, "noisy", "1.0.0", "carrier", "1.0.0"));
        List<String> packages = new ArrayList<>(asList(PEER_PACKAGE, registryPackage("trans-0999@1.0.0"),
          registryPackage("noisy@1.0.0", "'transitivePeerDependencies':[" + String.join(",", unrelated) + "]"),
          registryPackage("carrier@1.0.0", "'dependencies':{'trans-0999':'1.0.0'}")));
        for (int i = 0; i < 2_000; i++) {
            deps.addAll(asList("leaf-" + i, "1.0.0"));
            packages.add(registryPackage("leaf-" + i + "@1.0.0"));
        }
        List<String> floodedDeps = new ArrayList<>(asList("tarball-peer", PEER_URL));
        for (int i = 0; i < 65_537; i++) {
            floodedDeps.addAll(asList("ws-link-" + i, "link:packages/ws"));
        }
        floodedDeps.addAll(asList("carrier", "1.0.0"));
        String parent = "reg-parent@1.0.0" + hash;
        String importer = importer(".", "tarball-peer", PEER_URL, "reg-parent", "1.0.0" + hash);
        List<String> floodedPackages = new ArrayList<>(packages);
        packages.add(registryPackage(parent, "'peerDependencies':{'tarball-peer':'*'}",
          "'dependencies':" + map(deps.toArray(new String[0])),
          "'transitivePeerDependencies':[" + String.join(",", transitive) + "]"));
        floodedPackages.add(registryPackage(parent, "'peerDependencies':{'tarball-peer':'*'}",
          "'dependencies':" + map(floodedDeps.toArray(new String[0])), "'transitivePeerDependencies':['trans-0999']"));

        // when
        String rejection = rejection(lock(importer, packages.toArray(new String[0])));

        // then
        assertThat(rejection).isNull();
        assertThat(rejection(lock(importer, floodedPackages.toArray(new String[0]))))
          .startsWith("ERR_PNPM_EXOTIC_SUBDEP");
    }
}
