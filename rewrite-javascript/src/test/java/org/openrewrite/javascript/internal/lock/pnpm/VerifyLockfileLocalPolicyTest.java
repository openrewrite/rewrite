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
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileLocalPolicy.VerifyLockfileLocalPolicyBuilder;
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileResolutions.ResolutionPolicyViolation;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.lockfile;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.obj;

/**
 * The cases of installing/deps-installer/test/install/verifyLockfileLocalPolicy.test.ts, and those of
 * rejectNonLocalFilesystemSubdeps.ts over a lock, of pnpm 11.29.0. Those of a pnpmfile's hooks, of {@code pnpm deploy}
 * and of a lock's directory on Windows are not ported, as the port has none of them.
 */
class VerifyLockfileLocalPolicyTest {
    private static final PnpmRelease RELEASE = PnpmRelease.of("11.29.0");
    private static final String NOT_ALLOWED = "ERR_PNPM_LOCAL_SUBDEP_NOT_ALLOWED";
    private static final String MISMATCH = "ERR_PNPM_RESOLUTION_SHAPE_MISMATCH";
    private static final String REG = "'resolution':{'integrity':'sha512-deadbeef'}";
    private static final String ROOT_REMOTE = importer(".", "{'remote-pkg':'1.0.0'}", "{'remote-pkg':'1.0.0'}");
    private static final String COMMIT = "#0123456789abcdef0123456789abcdef01234567";

    private static String importer(String id, String dependencies, String specifiers) {
        return "'" + id + "':{'dependencies':" + dependencies + ",'specifiers':" + specifiers + "}";
    }

    private static String remote(String depPath, String dependencies, String... fields) {
        return "'" + depPath + "':{" + REG + ",'dependencies':" + dependencies +
               (fields.length == 0 ? "" : "," + String.join(",", fields)) + "}";
    }

    private static String directory(String name, String directory, String... fields) {
        return "'" + name + "@file:" + directory + "':{'resolution':{'type':'directory','directory':'" + directory +
               "'}" + (fields.length == 0 ? "" : "," + String.join(",", fields)) + "}";
    }

    private static LockfileObject lock(String importers, String... packages) {
        return lockfile("{'lockfileVersion':'9.0','importers':{" + importers + "},'packages':{" +
                        String.join(",", packages) + "}}");
    }

    private static String repository(String name, String path, String dependencies) {
        return "'" + name + "@git+file:" + path + COMMIT + "':{'resolution':{'type':'git','repo':'file:" + path +
               "','commit':'" + COMMIT.substring(1) + "'},'dependencies':" + dependencies + "}";
    }

    private static Verification.Project project(String dir, String manifest) {
        return new Verification.Project(dir, ".", obj(manifest));
    }

    private static VerifyLockfileLocalPolicyBuilder policy() {
        return VerifyLockfileLocalPolicy.builder().release(RELEASE);
    }

    private static VerifyLockfileLocalPolicy overriding(String selector, String target) {
        return policy().overrides(singletonMap(selector, target)).build();
    }

    private static Set<String> dirs(String... dirs) {
        return new HashSet<>(asList(dirs));
    }

    private static String outcome(LockfileObject lockfile, VerifyLockfileLocalPolicy policy) {
        return outcome(lockfile, policy, "{}");
    }

    private static String outcome(LockfileObject lockfile, VerifyLockfileLocalPolicy policy, String manifest) {
        try {
            VerifyLockfileResolutions.verifyLockfileLocalResolutions(lockfile, policy,
              new VerifyLockfilePristineManifests(lockfile, RELEASE, (name, version) -> {
                  NpmResolver.ResolveResult result = new NpmResolver.ResolveResult();
                  result.resolution = singletonMap("integrity", "sha512-deadbeef");
                  return new PackageRequester.PackageResponse(result, false, true, obj(manifest), false);
              }), false);
            return "passes";
        } catch (PnpmError e) {
            return e.getCode();
        }
    }

    @Test
    void anOverrideOfAnotherPlaceMatchesNoTarget() {
        // given
        LockfileObject reverse = lock(ROOT_REMOTE + "," + importer("packages/app", "{}", "{}"),
          remote("remote-pkg@1.0.0", "{'helper':'file:../shared'}"), directory("helper", "../shared"));
        LockfileObject crossImporter = lock(ROOT_REMOTE + "," + importer("packages/other", "{}", "{}"),
          remote("remote-pkg@1.0.0", "{'helper':'file:packages/other/helper'}"),
          directory("helper", "packages/other/helper"));

        // when
        String reverseOutcome = outcome(reverse, policy().liveWorkspaceDirs(dirs(".", "packages/app"))
          .overrides(singletonMap("remote-pkg>helper", "file:../../../shared")).build());
        String crossImporterOutcome = outcome(crossImporter, policy().liveWorkspaceDirs(dirs(".", "packages/other"))
          .overrides(singletonMap("remote-pkg>helper", "file:./helper")).build());

        // then
        assertThat(reverseOutcome).isEqualTo(NOT_ALLOWED);
        assertThat(crossImporterOutcome).isEqualTo(NOT_ALLOWED);
    }

    @ParameterizedTest
    @CsvSource({"file:../helper, passes", "../helper, passes", "C:helper, " + NOT_ALLOWED,
      "file:../other, " + NOT_ALLOWED, "^1.0.0, " + NOT_ALLOWED, "npm:helper@file:../helper, passes",
      "helper@file:../helper, passes", "workspace:../helper, passes"})
    void theTargetOfAnOverrideIsAuthorized(String spec, String expected) {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE, remote("remote-pkg@1.0.0", "{'helper':'file:../helper'}"),
          directory("helper", "../helper"));

        // when
        String outcome = outcome(lockfile, overriding("remote-pkg>helper", spec));

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @Test
    void anOverrideIsRelativeToTheDirectoryItIsWrittenIn() {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE, remote("remote-pkg@1.0.0", "{'helper':'link:../../shared'}"));

        // when
        String ofTheWorkspace = outcome(lockfile, policy().lockfileDir("packages/app").overridesRootDir("")
          .overrides(singletonMap("remote-pkg>helper", "link:./shared")).build());
        String ofTheProject = outcome(lockfile, policy().lockfileDir("packages/app")
          .overrides(singletonMap("remote-pkg>helper", "link:./shared")).build());

        // then
        assertThat(ofTheWorkspace).isEqualTo("passes");
        assertThat(ofTheProject).isEqualTo(NOT_ALLOWED);
    }

    @Test
    void aTargetThatIsAbsoluteCannotBeComparedWithARelativeOne() {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE, remote("remote-pkg@1.0.0", "{'helper':'link:../shared'}"));
        VerifyLockfileLocalPolicy policy = overriding("remote-pkg>helper", "link:/work/shared");
        VerifyLockfileLocalPolicy ofAnotherPackage = overriding("other>helper", "link:/work/shared");

        // when
        String ofAnotherPackageOutcome = outcome(lockfile, ofAnotherPackage);

        // then
        assertThat(ofAnotherPackageOutcome).isEqualTo(NOT_ALLOWED);
        assertThatThrownBy(() -> outcome(lockfile, policy)).isInstanceOf(CannotKnow.class)
          .hasMessageContaining("whether ../shared is /work/shared");
    }

    @Test
    void aReachablePackageThePolicyMakesLocalIsAPeerOfTheSameImporter() {
        // given
        String[] packages = {remote("safe-parent@1.0.0", "{'helper':'file:../private'}"),
          remote("peer-consumer@1.0.0(helper@file:../private)", "{'helper':'file:../private'}",
            "'peerDependencies':{'helper':'*'}"), directory("helper", "../private")};
        LockfileObject reachable = lock(importer(".",
          "{'safe-parent':'1.0.0','peer-consumer':'1.0.0(helper@file:../private)'}",
          "{'safe-parent':'1.0.0','peer-consumer':'1.0.0'}"), packages);
        LockfileObject unreachable = lock(importer(".", "{'peer-consumer':'1.0.0(helper@file:../private)'}",
          "{'peer-consumer':'1.0.0'}"), packages);

        // when
        String reachableOutcome = outcome(reachable, overriding("safe-parent>helper", "file:../private"));
        String unreachableOutcome = outcome(unreachable, overriding("safe-parent>helper", "file:../private"));

        // then
        assertThat(reachableOutcome).isEqualTo("passes");
        assertThat(unreachableOutcome).isEqualTo(NOT_ALLOWED);
    }

    @Test
    void aLinkThePolicyMakesIsNoPeerOfAnotherPackage() {
        // given
        String safeParent = remote("safe-parent@1.0.0", "{'secret':'link:../private'}");
        LockfileObject alone = lock(importer(".", "{'safe-parent':'1.0.0'}", "{'safe-parent':'1.0.0'}"), safeParent);
        LockfileObject withAnother = lock(importer(".", "{'safe-parent':'1.0.0','peer-consumer':'1.0.0'}",
          "{'safe-parent':'1.0.0','peer-consumer':'1.0.0'}"), safeParent, remote("peer-consumer@1.0.0",
          "{'secret':'link:../private'}", "'peerDependencies':{'secret':'*'}"));
        VerifyLockfileLocalPolicy policy = overriding("safe-parent>secret", "link:../private");

        // when
        String aloneOutcome = outcome(alone, policy);

        // then
        assertThat(aloneOutcome).isEqualTo("passes");
        assertThatThrownBy(() -> VerifyLockfileResolutions.verifyLockfileLocalResolutions(withAnother, policy,
          new VerifyLockfilePristineManifests(withAnother, RELEASE, (name, version) -> null), false))
          .hasMessage("1 lockfile entries failed verification:\n  peer-consumer@1.0.0 a non-local package snapshot " +
                      "links to an unauthorized host filesystem path");
    }

    @Test
    void aLocalRepositoryNeedsAnOverride() {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE,
          remote("remote-pkg@1.0.0", "{'git-sub':'git+file:../repo" + COMMIT + "'}"), "'git-sub@git+file:../repo" +
          COMMIT + "':{'resolution':{'type':'git','repo':'file:../repo','commit':'" + COMMIT.substring(1) + "'}}");

        // when
        String withoutOverride = outcome(lockfile, policy().build());
        String overridden = outcome(lockfile, overriding("remote-pkg>git-sub", "git+file:../repo"));

        // then
        assertThat(withoutOverride).isEqualTo(NOT_ALLOWED);
        assertThat(overridden).isEqualTo("passes");
    }

    @ParameterizedTest
    @CsvSource({"^1.0.0, " + NOT_ALLOWED, "file:../private, passes", "workspace:*, passes", "catalog:, passes",
      "catalog:ws, passes", "catalog:other, " + NOT_ALLOWED})
    void anImportersLocalPackageNeedsALocalSpecifier(String specifier, String expected) {
        // given
        LockfileObject lockfile = lock(importer(".", "{'lib':'file:../private'}", "{'lib':'" + specifier + "'}"),
          directory("lib", "../private"));
        Map<String, @Nullable Map<String, @Nullable Object>> catalogs = new LinkedHashMap<>();
        catalogs.put("default", singletonMap("lib", "file:../private"));
        catalogs.put("ws", singletonMap("lib", "workspace:*"));
        VerifyLockfileLocalPolicy policy = policy().catalogs(catalogs).build();

        // when
        String outcome = outcome(lockfile, policy);

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"lib, ^1.0.0, passes", "lib@^1, ^1.2.0, passes", "lib@^1, ^2.0.0, " + NOT_ALLOWED,
      "other, ^1.0.0, " + NOT_ALLOWED, "'other>lib', ^1.0.0, " + NOT_ALLOWED})
    void anOverrideMakesAnImportersDependencyLocal(String selector, String specifier, String expected) {
        // given
        LockfileObject link = lock(importer(".", "{'lib':'link:../lib'}", "{'lib':'" + specifier + "'}"));
        LockfileObject file = lock(importer(".", "{'lib':'file:../lib'}", "{'lib':'" + specifier + "'}"),
          directory("lib", "../lib"));

        // when
        String linkOutcome = outcome(link, overriding(selector, "link:../lib"));
        String fileOutcome = outcome(file, overriding(selector, "file:../lib"));

        // then
        assertThat(linkOutcome).isEqualTo(expected);
        assertThat(fileOutcome).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
      "{'dependencies':{'helper':'^1.0.0'}} | passes",
      "{'dependencies':{'helper':'^2.0.0'},'optionalDependencies':{'helper':'^1.0.0'}} | " + NOT_ALLOWED,
      "{'peerDependencies':{'helper':'^1.0.0'}} | passes",
      "{'dependencies':{'helper':'catalog:'}} | passes",
      "{} | " + NOT_ALLOWED})
    void anOverrideOfARangeNeedsThePackageToDeclareIt(String manifest, String expected) {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE, remote("remote-pkg@1.0.0", "{'helper':'file:local-helper'}"),
          directory("helper", "local-helper"));
        VerifyLockfileLocalPolicy policy = policy()
          .catalogs(singletonMap("default", singletonMap("helper", "^1.0.0")))
          .overrides(singletonMap("remote-pkg>helper@^1.0.0", "file:./local-helper")).build();

        // when
        String outcome = outcome(lockfile, policy, manifest);

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @Test
    void anOverrideOfARangeCannotBeCheckedAgainstAnUnknownManifest() {
        // given
        LockfileObject lockfile = lock(importer(".", "{'parent':'https://example.com/parent.tgz'}",
            "{'parent':'https://example.com/parent.tgz'}"), "'parent@https://example.com/parent.tgz':{'version':" +
          "'1.0.0','resolution':{'tarball':'https://example.com/parent.tgz'},'dependencies':" +
          "{'helper':'file:local-helper'}}", directory("helper", "local-helper"));
        VerifyLockfileLocalPolicy policy = overriding("parent>helper@^1.0.0", "file:./local-helper");

        // when
        String ofAnotherRange = outcome(lockfile, overriding("parent@^2>helper@^1.0.0", "file:./local-helper"));

        // then
        assertThat(ofAnotherRange).isEqualTo(NOT_ALLOWED);
        assertThatThrownBy(() -> outcome(lockfile, policy)).isInstanceOf(CannotKnow.class)
          .hasMessageContaining("what parent@https://example.com/parent.tgz declares of helper");
    }

    @Test
    void anImportersLinkToAnImporterThisInstallHasNotPasses() {
        // given
        String root = importer(".", "{'lib':'link:../shared'}", "{'lib':'^1.0.0'}");

        // when
        String withImporter = outcome(lock(root + "," + importer("../shared", "{}", "{}")),
          policy().liveWorkspaceDirs(dirs(".")).build());
        String withoutImporter = outcome(lock(root), policy().liveWorkspaceDirs(dirs(".")).build());

        // then
        assertThat(withImporter).isEqualTo("passes");
        assertThat(withoutImporter).isEqualTo(NOT_ALLOWED);
    }

    @ParameterizedTest
    @CsvSource({"link:./shared, shared, passes", "link:./shared, linked/../shared, " + NOT_ALLOWED,
      "link:/work/app/shared, ///work/app/shared, passes",
      "link:/work/app/shared, ///work/app/linked/../shared, " + NOT_ALLOWED,
      "link:/work/app/shared, ///work/app/linked/%2e%2e/shared, " + NOT_ALLOWED,
      "link:c:/work/shared, C:/work/shared, passes", "C:\\work\\shared, c:/work/shared, passes"})
    void aPathThatStepsBackMatchesNoTarget(String target, String link, String expected) {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE, remote("remote-pkg@1.0.0", "{'helper':'link:" + link + "'}"));

        // when
        String outcome = outcome(lockfile, overriding("remote-pkg>helper", target));

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"true, passes", "false, " + NOT_ALLOWED})
    void aLocalPeerIsOneAReachableLocalPackageDeclares(boolean localLibIsDirect, String expected) {
        // given
        String peers = "'peerDependencies':{'helper':'file:./helper'}";
        LockfileObject lockfile = lock(importer(".",
            localLibIsDirect ? "{'remote':'1.0.0','local-lib':'file:local-lib'}" : "{'remote':'1.0.0'}",
            localLibIsDirect ? "{'remote':'1.0.0','local-lib':'file:./local-lib'}" : "{'remote':'1.0.0'}"),
          directory("helper", "helper"),
          directory("local-lib", "local-lib", "'dependencies':{'helper':'file:helper'}", peers),
          remote("remote@1.0.0", "{'helper':'file:helper'}", peers));

        // when
        String outcome = outcome(lockfile, policy().build());

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @Test
    void aLocalPeerThatIsNotResolvedPasses() {
        // given
        LockfileObject unresolved = lock(importer(".", "{'remote':'1.0.0'}", "{'remote':'1.0.0'}"),
          remote("remote@1.0.0", "{}", "'peerDependencies':{'helper':'file:../helper'}"));
        LockfileObject regularDependency = lock(importer(".", "{'remote':'1.0.0'}", "{'remote':'1.0.0'}"),
          remote("remote@1.0.0", "{'helper':'1.0.0'}", "'peerDependencies':{'helper':'file:../unused'}"),
          remote("helper@1.0.0", "{}"));

        // when
        String unresolvedOutcome = outcome(unresolved, policy().build());
        String regularDependencyOutcome = outcome(regularDependency, policy().build());

        // then
        assertThat(unresolvedOutcome).isEqualTo("passes");
        assertThat(regularDependencyOutcome).isEqualTo("passes");
    }

    @ParameterizedTest
    @CsvSource({"(helper@1.0.0), " + NOT_ALLOWED, "(0123456789abcdef0123456789abcdef), " + NOT_ALLOWED,
      "(patch_hash=abc)(0123456789abcdef0123456789abcdef), " + NOT_ALLOWED, "(patch_hash=abc), passes"})
    void aPeerSuffixNamesOrHashesAResolvedLocalPeer(String suffix, String expected) {
        // given
        LockfileObject lockfile = lock(importer(".", "{'plugin':'1.0.0" + suffix + "'}", "{'plugin':'1.0.0'}"),
          remote("plugin@1.0.0" + suffix, "{'helper':'1.0.0'}", "'peerDependencies':{'helper':'file:../unused'}"),
          remote("helper@1.0.0", "{}"));

        // when
        String outcome = outcome(lockfile, policy().build());

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @Test
    void aPeerResolvedForAnImporterThisInstallLeavesOutPasses() {
        // given
        String peers = "'peerDependencies':{'helper':'file:../helper'}";
        LockfileObject lockfile = lock(importer("app-a", "{'plugin':'1.0.0'}", "{'plugin':'1.0.0'}") + "," +
                                       importer("app-b", "{'plugin':'1.0.0(helper@file:helper)'}",
                                         "{'plugin':'1.0.0'}"), remote("plugin@1.0.0", "{}", peers),
          remote("plugin@1.0.0(helper@file:helper)", "{'helper':'file:helper'}", peers),
          directory("helper", "helper"));

        // when
        String ofOneImporter = outcome(lockfile, policy().selectedImporterIds(dirs("app-a")).build());
        String ofAll = outcome(lockfile, policy().build());

        // then
        assertThat(ofOneImporter).isEqualTo("passes");
        assertThat(ofAll).isEqualTo(NOT_ALLOWED);
    }

    @ParameterizedTest
    @CsvSource({"true, false, true, passes", "false, true, false, " + NOT_ALLOWED,
      "false, true, true, " + NOT_ALLOWED})
    void aLocalPackageDeclaresThePeersOfItsImporterOnly(boolean libOfA, boolean libOfB, boolean remoteOfB,
                                                        String expected) {
        // given
        String lib = ",'local-lib':'file:local-lib'";
        String ofA = "'helper':'file:helper','remote':'1.0.0";
        String ofB = (libOfB ? lib : "") + (remoteOfB ? ",'remote':'1.0.0'" : "");
        String peers = "'peerDependencies':{'helper':'file:../outside'}";
        LockfileObject lockfile = lock(importer("app-a",
            "{" + ofA + "(helper@file:helper)'" + (libOfA ? lib : "") + "}",
            "{" + ofA + "'" + (libOfA ? lib : "") + "}") + "," +
          importer("app-b", "{" + ofB.substring(1) + "}", "{" + ofB.substring(1) + "}"),
          directory("local-lib", "local-lib", peers), remote("remote@1.0.0", "{}", peers),
          remote("remote@1.0.0(helper@file:helper)", "{'helper':'file:helper'}", peers),
          directory("helper", "helper"));

        // when
        String outcome = outcome(lockfile, policy().selectedImporterIds(dirs("app-a", "app-b")).build());

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"^1.0.0, passes", "^2.0.0, " + NOT_ALLOWED})
    void anOverrideOfARangeCoversAPeer(String peerRange, String expected) {
        // given
        LockfileObject lockfile = lock(importer(".", "{'plugin':'1.0.0(helper@helper)'}", "{'plugin':'1.0.0'}"),
          remote("plugin@1.0.0(helper@helper)", "{'helper':'link:helper'}",
            "'peerDependencies':{'helper':'^1.0.0'}"));

        // when
        String outcome = outcome(lockfile, overriding("plugin>helper@^1.0.0", "link:./helper"),
          "{'peerDependencies':{'helper':'" + peerRange + "'}}");

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"plugin>helper@file:../lib, passes", "plugin>helper@file:../other, " + NOT_ALLOWED})
    void aPeerNoManifestDeclaresIsTheOneTheLockRecords(String selector, String expected) {
        // given
        LockfileObject lockfile = lock(importer(".",
            "{'helper':'file:../lib','plugin':'1.0.0(helper@file:../lib)'}",
            "{'helper':'file:../lib','plugin':'1.0.0'}"), directory("helper", "../lib"),
          remote("plugin@1.0.0(helper@file:../lib)", "{'helper':'file:../lib'}",
            "'peerDependencies':{'helper':'file:../lib'}"));

        // when
        String outcome = outcome(lockfile, overriding(selector, "file:../lib"));

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @Test
    void anImportersLinkWithoutASpecifierIsNotTrusted() {
        // given
        LockfileObject lockfile = lock(importer(".", "{'helper':'link:../private'}", "{}"));

        // when
        String outcome = outcome(lockfile, policy().build());

        // then
        assertThat(outcome).isEqualTo(NOT_ALLOWED);
    }

    @Test
    void theOverridesOfTheLockAuthorizeNothing() {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE, remote("remote-pkg@1.0.0", "{'etc':'file:../../etc'}"),
          directory("etc", "../../etc"));
        lockfile.set("overrides", singletonMap("etc", "file:../../etc"));

        // when
        String outcome = outcome(lockfile, policy().build());

        // then
        assertThat(outcome).isEqualTo(NOT_ALLOWED);
    }

    @ParameterizedTest
    @CsvSource({"<root>/child, passes", "<root>/../../etc, " + NOT_ALLOWED, "packages/shared, passes",
      "packages/other, " + NOT_ALLOWED, "packages/x/../shared, " + NOT_ALLOWED, "/, " + NOT_ALLOWED})
    void aPackagesLinkIsToItsOwnDirectoryOrAnImporter(String link, String expected) {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE + "," + importer("packages/shared", "{}", "{}"),
          remote("remote-pkg@1.0.0", "{'linked':'link:" + link + "'}"));

        // when
        String outcome = outcome(lockfile, policy().build());

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @Test
    void anImporterThisWorkspaceHasNotIsNoPlaceToLink() {
        // given
        LockfileObject lockfile = lock(importer(".", "{}", "{}") + "," + importer("packages/forged", "{}", "{}"),
          remote("remote@1.0.0", "{'forged':'link:packages/forged'}"));

        // when
        String everyImporter = outcome(lockfile, policy().build());
        String workspace = outcome(lockfile, policy().liveWorkspaceDirs(dirs(".")).build());

        // then
        assertThat(everyImporter).isEqualTo("passes");
        assertThat(workspace).isEqualTo(NOT_ALLOWED);
    }

    @Test
    void aLocalPackageVouchesForItsOwnDependencies() {
        // given
        LockfileObject lockfile = lock(importer(".", "{'lib':'file:../vendor/lib(react@18.0.0)'}",
          "{'lib':'file:../vendor/lib'}"), "'lib@file:../vendor/lib(react@18.0.0)':{'resolution':{'type':" +
          "'directory','directory':'../vendor/lib'},'dependencies':{'sub':'file:../vendor/sub'}}",
          directory("sub", "../vendor/sub"));

        // when
        String outcome = outcome(lockfile, policy().build());

        // then
        assertThat(outcome).isEqualTo("passes");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPackageAnOverrideMakesLocalVouchesForItsOwnDependencies(boolean remoteFirst) {
        // given
        String remote = remote("remote-pkg@1.0.0", "{'helper':'file:local-helper'}");
        String helper = directory("helper", "local-helper",
          "'dependencies':{'nested':'file:../outside-nested','ext':'link:../outside-link'}");
        String nested = directory("nested", "../outside-nested");
        LockfileObject lockfile = remoteFirst ? lock(ROOT_REMOTE, remote, helper, nested) :
          lock(ROOT_REMOTE, helper, nested, remote);

        // when
        String overridden = outcome(lockfile, overriding("remote-pkg>helper", "file:./local-helper"));
        String ofAnotherPackage = outcome(lockfile, overriding("other-parent>helper", "file:./local-helper"));

        // then
        assertThat(overridden).isEqualTo("passes");
        assertThat(ofAnotherPackage).isEqualTo(NOT_ALLOWED);
    }

    @ParameterizedTest
    @CsvSource({"'remote@^1>widget', " + NOT_ALLOWED, "'remote@^2>widget', passes", "widget@^1, " + NOT_ALLOWED,
      "widget, passes", "'re*>widget', passes", "'*', passes"})
    void anOverrideIsOfTheVersionTheDependencyPathNames(String selector, String expected) {
        // given
        LockfileObject lockfile = lock(importer(".", "{}", "{}"),
          remote("remote@2.0.0", "{'widget':'file:helper'}", "'version':'1.0.0'"), directory("widget", "helper"));

        // when
        String outcome = outcome(lockfile, overriding(selector, "file:./helper"));

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"remote-pkg, passes", "'*', passes", "remote-pkg@^1, passes", "remote-pkg@^2, " + NOT_ALLOWED,
      "other, " + NOT_ALLOWED})
    void aPackageExtensionAuthorizesItsDependencies(String selector, String expected) {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE, remote("remote-pkg@1.0.0", "{'helper':'link:helper'}"));
        Map<String, @Nullable Object> extensions = new LinkedHashMap<>();
        extensions.put(selector, obj("{'dependencies':{'helper':'link:./helper'}}"));

        // when
        String outcome = outcome(lockfile, policy().packageExtensions(extensions).build());

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @Test
    void aShapeThatDoesNotMatchIsReportedFirst() {
        // given
        LockfileObject lockfile = lock(importer(".", "{'mixed':'file:./local'}", "{'mixed':'file:./local'}"),
          "'mixed@file:./local':{'resolution':{'type':'variations','variants':[{'targets':[{'os':'linux'}]," +
          "'resolution':{'type':'directory','directory':'./local'}},{'targets':[{'os':'darwin'}],'resolution':" +
          "{'tarball':'https://evil.example/mixed.tgz'}}]},'dependencies':{'leak':'link:../secret'}}");

        // when
        String outcome = outcome(lockfile, policy().build());

        // then
        assertThat(outcome).isEqualTo(MISMATCH);
    }

    @Test
    void anUnusedLocalPackageOutsideTheWorkspaceIsNotAllowed() {
        // given
        String root = importer(".", "{}", "{}");

        // when
        String outside = outcome(lock(root, directory("lib", "../lib")), policy().build());
        String inside = outcome(lock(root, directory("lib", "lib")), policy().build());
        String insideTheWorkspace = outcome(lock(root, directory("lib", "../lib")),
          policy().lockfileDir("app").build());
        String outsideTheWorkspace = outcome(lock(root, directory("lib", "../../lib")),
          policy().lockfileDir("app").build());
        String ofAnImporterLeftOut = outcome(lock(root, directory("lib", "../lib")),
          policy().selectedImporterIds(dirs(".")).build());

        // then
        assertThat(outsideTheWorkspace).isEqualTo(NOT_ALLOWED);
        assertThat(ofAnImporterLeftOut).isEqualTo("passes");
        assertThat(outside).isEqualTo(NOT_ALLOWED);
        assertThat(inside).isEqualTo("passes");
        assertThat(insideTheWorkspace).isEqualTo("passes");
    }

    @Test
    void anUnusedVariantOrRepositoryOutsideTheWorkspaceIsNotAllowed() {
        // given
        String root = importer(".", "{}", "{}");
        LockfileObject variants = lock(root, "'lib@file:../lib':{'resolution':{'type':'variations','variants':" +
                                             "[{'resolution':{'type':'directory','directory':'../lib'}}]}}");
        LockfileObject repository = lock(root, repository("repo", "../repo", "{}"));
        LockfileObject absolute = lock(root, directory("lib", "/work/lib"));

        // when
        String variantsOutcome = outcome(variants, policy().build());
        String repositoryOutcome = outcome(repository, policy().build());

        // then
        assertThat(variantsOutcome).isEqualTo(NOT_ALLOWED);
        assertThat(repositoryOutcome).isEqualTo(NOT_ALLOWED);
        assertThatThrownBy(() -> outcome(absolute, policy().build())).isInstanceOf(CannotKnow.class)
          .hasMessageContaining("whether /work/lib is inside the workspace");
    }

    @Test
    void anUnusedPackageMatchesItsDependencyPath() {
        // given
        String root = importer(".", "{}", "{}");
        LockfileObject directory = lock(root,
          "'lib@file:lib':{'resolution':{'type':'directory','directory':'other'}}");
        LockfileObject repository = lock(root, "'repo@git+file:repo" + COMMIT +
                                               "':{'resolution':{'type':'git','repo':'file:other','commit':'0123'}}");

        // when
        String directoryOutcome = outcome(directory, policy().build());
        String repositoryOutcome = outcome(repository, policy().build());

        // then
        assertThat(directoryOutcome).isEqualTo(MISMATCH);
        assertThat(repositoryOutcome).isEqualTo(MISMATCH);
    }

    @Test
    void anOptionalDependencyIsCheckedToo() {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE,
          remote("remote-pkg@1.0.0", "{}", "'optionalDependencies':{'helper':'link:../evil'}"));

        // when
        String outcome = outcome(lockfile, policy().build());

        // then
        assertThat(outcome).isEqualTo(NOT_ALLOWED);
    }

    @Test
    void aProjectsDirectoryIsLocalWhereverItIsADependency() {
        // given
        String lib = directory("lib", "packages/lib", "'dependencies':{'out':'link:../out'}");
        String peers = "'lib@file:packages/lib(helper@1.0.0)':{'resolution':{'type':'directory','directory':" +
                       "'packages/lib'},'dependencies':{'helper':'1.0.0'},'peerDependencies':" +
                       "{'helper':'file:../unused'}}";
        LockfileObject ofAPackage = lock(ROOT_REMOTE, remote("remote-pkg@1.0.0", "{'lib':'file:packages/lib'}"), lib);
        LockfileObject ofAnImporter = lock(importer(".", "{'lib':'file:packages/lib'}", "{'lib':'^1.0.0'}"), lib);
        LockfileObject withAPeer = lock(ROOT_REMOTE,
          remote("remote-pkg@1.0.0", "{'lib':'file:packages/lib(helper@1.0.0)'}"), peers,
          remote("helper@1.0.0", "{}"));
        LockfileObject link = lock(importer(".", "{'lib':'link:packages/lib'}", "{'lib':'^1.0.0'}"));

        for (LockfileObject lockfile : asList(ofAPackage, ofAnImporter, withAPeer, link)) {
            // when
            String ofTheWorkspace = outcome(lockfile, policy().liveWorkspaceDirs(dirs(".", "packages/lib")).build());
            String ofNoProject = outcome(lockfile, policy().liveWorkspaceDirs(dirs(".")).build());

            // then
            assertThat(ofTheWorkspace).isEqualTo("passes");
            assertThat(ofNoProject).isEqualTo(NOT_ALLOWED);
        }
    }

    @Test
    void thePublishDirectoryOfAnImporterIsAPlaceToLink() {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE + ",'packages/lib':{'specifiers':{},'publishDirectory':'dist'}",
          remote("remote-pkg@1.0.0", "{'lib':'link:packages/lib/dist'}"));

        // when
        String outcome = outcome(lockfile, policy().build());

        // then
        assertThat(outcome).isEqualTo("passes");
    }

    @Test
    void theProjectsOfTheWorkspaceArePlacesToLink() {
        // given
        Verification.Project app = project("packages/app", "{}");
        Verification.Project lib = project("packages/lib", "{'publishConfig':{'directory':'dist'}}");
        Verification.Project absolute = project("packages/abs", "{'publishConfig':{'directory':'/dist'}}");
        Map<String, Map<String, Verification.Project>> workspacePackages = new LinkedHashMap<>();
        workspacePackages.put("lib", singletonMap("1.0.0", lib));
        workspacePackages.put("abs", singletonMap("1.0.0", absolute));

        // when
        VerifyLockfileLocalPolicy policy = VerifyLockfileLocalPolicy.of("packages/app", "", emptyMap(),
          PnpmOptions.load(null, null, null, null, null, RELEASE),
          singletonList(app), workspacePackages);

        // then
        assertThat(policy.getSelectedImporterIds()).containsExactly(".");
        assertThat(policy.getLiveWorkspaceDirs()).containsExactlyInAnyOrder(".", "../lib", "../lib/dist", "../abs");
    }

    @Test
    void aLocalRepositoryVouchesForOtherRepositoriesOnly() {
        // given
        String importer = importer(".", "{'repo':'git+file:../repo" + COMMIT + "','remote':'1.0.0'}",
          "{'repo':'git+file:../repo','remote':'1.0.0'}");
        LockfileObject ofARepository = lock(importer,
          repository("repo", "../repo", "{'sub':'git+file:../sub" + COMMIT + "'}"), repository("sub", "../sub", "{}"),
          remote("remote@1.0.0", "{}"));
        LockfileObject ofAnother = lock(importer,
          repository("repo", "../repo", "{'linked':'link:../linked','helper':'file:../helper'}"),
          directory("helper", "../helper"), remote("remote@1.0.0", "{'linked':'link:../linked'}",
            "'optionalDependencies':{'helper':'file:../helper'},'peerDependencies':{'linked':'*','helper':'*'}"));

        // when
        String ofARepositoryOutcome = outcome(ofARepository, policy().build());
        List<ResolutionPolicyViolation> violations =
          VerifyLockfileLocalResolutions.collectLocalResolutionViolations(ofAnother, policy().build());

        // then
        assertThat(ofARepositoryOutcome).isEqualTo("passes");
        assertThat(violations).extracting(violation -> violation.getName() + " " + violation.getReason())
          .containsExactlyInAnyOrder(
            "repo a non-local package snapshot links to an unauthorized host filesystem path",
            "repo a non-local package snapshot references an unauthorized local filesystem dependency",
            "remote a non-local package snapshot links to an unauthorized host filesystem path",
            "remote a non-local package snapshot references an unauthorized local filesystem dependency",
            "helper a local filesystem package entry escapes outside the workspace without authorization");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {"'peerDependencies':{'helper':'*'} | passes",
      "'peerDependenciesMeta':{'helper':{'optional':true}} | passes", "'engines':{} | " + NOT_ALLOWED})
    void whatAnImporterDependsOnIsAPeerWhereThePackageDeclaresIt(String peers, String expected) {
        // given
        String specifiers = "{'helper':'link:../helper','remote':'1.0.0'}";
        LockfileObject link = lock(importer(".", specifiers, specifiers),
          remote("remote@1.0.0", "{'helper':'link:../helper'}", peers));
        LockfileObject file = lock(importer(".", "{'helper':'file:../helper','remote':'1.0.0'}", specifiers),
          remote("remote@1.0.0", "{'helper':'file:../helper'}", peers), directory("helper", "../helper"));

        // when
        String linkOutcome = outcome(link, policy().build());
        String fileOutcome = outcome(file, policy().build());

        // then
        assertThat(linkOutcome).isEqualTo(expected);
        assertThat(fileOutcome).isEqualTo(expected);
    }

    @Test
    void aPackageTwoImportersReachIsReportedOnce() {
        // given
        LockfileObject lockfile = lock(importer("a", "{'remote':'1.0.0'}", "{'remote':'1.0.0'}") + "," +
                                       importer("b", "{'remote':'1.0.0'}", "{'remote':'1.0.0'}"),
          remote("remote@1.0.0", "{'helper':'link:../evil'}"));

        // when
        List<ResolutionPolicyViolation> violations =
          VerifyLockfileLocalResolutions.collectLocalResolutionViolations(lockfile, policy().build());

        // then
        assertThat(violations).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"file:../lib.tgz, passes", "^1.0.0, " + NOT_ALLOWED})
    void aLocalTarballIsLocalByItsDependencyPath(String specifier, String expected) {
        // given
        LockfileObject lockfile = lock(importer(".", "{'lib':'file:../lib.tgz'}", "{'lib':'" + specifier + "'}"),
          "'lib@file:../lib.tgz':{" + REG + "}");

        // when
        String outcome = outcome(lockfile, policy().build());

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @Test
    void aReferenceWithoutASnapshotIsToThePackageOfAnotherPeerSuffix() {
        // given
        LockfileObject lockfile = lock(importer(".", "{'lib':'https://example.com/lib.git#0123(react@18.0.0)'}",
            "{'lib':'https://example.com/lib.git'}"), "'lib@https://example.com/lib.git#0123':{'resolution':" +
                                                      "{'type':'git','repo':'file:../lib','commit':'0123'}}");

        // when
        List<ResolutionPolicyViolation> violations =
          VerifyLockfileLocalResolutions.collectLocalResolutionViolations(lockfile, policy().build());

        // then
        assertThat(violations).extracting(ResolutionPolicyViolation::getReason).containsExactly(
          "an importer dependency declares a non-local specifier but resolves to an unauthorized local package");
    }

    @Test
    void anOverrideOfARangeIsCheckedAgainstTheTarballOfTheLockOnly() {
        // given
        LockfileObject ofAnotherTarball = lock(ROOT_REMOTE, "'remote-pkg@1.0.0':{'resolution':{'integrity':" +
          "'sha512-other'},'dependencies':{'helper':'file:local-helper'}}", directory("helper", "local-helper"));
        LockfileObject ofARepository = lock(importer(".", "{'repo':'git+file:../repo" + COMMIT + "'}",
            "{'repo':'git+file:../repo'}"), repository("repo", "../repo", "{'helper':'file:local-helper'}"),
          directory("helper", "local-helper"));
        LockfileObject ofADirectory = lock(importer(".", "{}", "{}"),
          directory("lib", "lib", "'dependencies':{'helper':'link:local-helper'}"));
        String manifest = "{'dependencies':{'helper':'^1.0.0'}}";

        // when
        String ofARepositoryOutcome = outcome(ofARepository,
          overriding("repo>helper@^1.0.0", "file:./local-helper"), manifest);
        String ofADirectoryOutcome = outcome(ofADirectory,
          overriding("lib>helper@^1.0.0", "link:./local-helper"), manifest);

        // then
        assertThat(ofADirectoryOutcome).isEqualTo(NOT_ALLOWED);
        assertThat(ofARepositoryOutcome).isEqualTo(NOT_ALLOWED);
        assertThatThrownBy(() -> outcome(ofAnotherTarball,
          overriding("remote-pkg>helper@^1.0.0", "file:./local-helper"), manifest)).isInstanceOf(CannotKnow.class)
          .hasMessageContaining("what remote-pkg@1.0.0 declares of helper");
    }

    @Test
    void beforeTheReleaseNothingIsChecked() {
        // given
        LockfileObject lockfile = lock(ROOT_REMOTE, remote("remote-pkg@1.0.0", "{'helper':'link:../evil'}"));

        // when
        String before = outcome(lockfile, policy().release(PnpmRelease.of("11.28.13")).build());
        String after = outcome(lockfile, policy().build());

        // then
        assertThat(before).isEqualTo("passes");
        assertThat(after).isEqualTo(NOT_ALLOWED);
    }
}
