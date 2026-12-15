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
import org.openrewrite.javascript.internal.lock.Host;
import org.openrewrite.javascript.internal.lock.pnpm.NonLocalSubdeps.ParentIdentity;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ChildId;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ImporterToResolve;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.MissingPeerInfo;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.NodeId;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ParentPkg;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ParentPkgAliases;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.PkgAddress;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolutionContext;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolveDependencyOptions;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolvedDependenciesOptions;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolvedPackage;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.RootDep;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.WantedDependency;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.lockfile;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.obj;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.strings;

/**
 * What {@link NonLocalSubdeps}, {@link NonLocalPeerTracking} and {@link NonLocalPeerClosure} answer where no install
 * of the recordings asks: pnpm 11.29.1's own tests of them install.
 */
class NonLocalSubdepsTest {
    private static final String SPEC = "link:./b";
    private static final String PEER = "'peerDependencies':{'b':'" + SPEC + "'}";
    private static final String P = "{'name':'p','version':'1.0.0'," + PEER + "}";

    private static ResolutionContext context(String overrides, LockfileObject lock) {
        ResolutionContext ctx = new ResolutionContext(lock, "",
          new PackageRequester(null, new LinkedHashMap<>(), Host.UNKNOWN, false, false, null, null, null, null));
        ctx.setRelease(PnpmRelease.of("11.29.0"));
        ctx.setParsedOverrides(ParseOverrides.parseOverrides(strings(overrides), emptyMap(), ctx.getRelease()));
        return ctx;
    }

    private static ResolutionContext context(String overrides) {
        return context(overrides, new LockfileObject());
    }

    private static PackageRequester.PackageResponse response(String id, String resolution, String resolvedVia) {
        NpmResolver.ResolveResult result = new NpmResolver.ResolveResult();
        result.id = id;
        result.resolution = obj(resolution);
        result.resolvedVia = resolvedVia;
        return new PackageRequester.PackageResponse(result, false, true, null, false);
    }

    private static PackageRequester.PackageResponse registry(String id) {
        return response(id, "{}", "npm-registry");
    }

    private static void record(ResolutionContext ctx, PackageRequester.PackageResponse response, String preHook,
                               String hooked) {
        NonLocalSubdeps.validateAndRecordNonLocalManifest(ctx, response, obj(preHook), obj(hooked));
    }

    private static void record(ResolutionContext ctx, PackageRequester.PackageResponse response, String manifest) {
        record(ctx, response, manifest, manifest);
    }

    private static NonLocalPeerTracking tracking(ResolutionContext ctx, List<RootDep> rootDeps,
                                                 List<WantedDependency> wanted, String... pkgIds) {
        List<PkgAddress> addresses = new ArrayList<>();
        for (String pkgId : pkgIds) {
            addresses.add(new PkgAddress(pkgId.substring(0, pkgId.indexOf('@')), pkgId));
        }
        return tracking(ctx, rootDeps, wanted, addresses);
    }

    private static NonLocalPeerTracking tracking(ResolutionContext ctx, List<RootDep> rootDeps,
                                                 List<WantedDependency> wanted, List<PkgAddress> addresses) {
        ResolvedDependenciesOptions options = new ResolvedDependenciesOptions(
          new ParentPkg(NodeId.of(0), true, "", false, "", null));
        options.setParentIds(singletonList("."));
        return new NonLocalPeerTracking(ctx, new ImporterToResolve(PreferredVersions.ByName.of(new LinkedHashMap<>()),
          new ParentPkgAliases(), wanted, options), addresses, rootDeps);
    }

    private static NonLocalPeerTracking tracking(ResolutionContext ctx, String... pkgIds) {
        return tracking(ctx, emptyList(), emptyList(), pkgIds);
    }

    private static @Nullable String hoisting(NonLocalPeerTracking tracking) {
        return hoisting(tracking, SPEC, SPEC);
    }

    private static @Nullable String hoisting(NonLocalPeerTracking tracking, String range, String spec) {
        try {
            tracking.assertHoistedPeersAllowed(
              singletonList(new AbstractMap.SimpleEntry<>("b", new MissingPeerInfo(range, false))),
              Collections.singletonMap("b", spec));
            return null;
        } catch (PnpmError e) {
            return e.getCode() + " " + e.getMessage();
        }
    }

    private static String rejected(String parent) {
        return "ERR_PNPM_LOCAL_SUBDEP_NOT_ALLOWED Cannot resolve local filesystem dependency \"" + SPEC +
               "\" for \"b\" declared by non-local package \"" + parent + "\"";
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', value = {"p@1.0.0, {'name':'p'}, p", "p@1.0.0, {}, p@1.0.0",
      "p@1.0.0, {'name':'p'|'version':'2.0.0'}, p@2.0.0"})
    void namesTheRejectedPackageByItsManifest(String id, String identity, String parent) {
        // given
        Map<String, @Nullable Object> manifest = obj(identity.replace('|', ','));
        manifest.put("dependencies", obj("{'b':'" + SPEC + "'}"));

        // when, then
        assertThatThrownBy(() -> NonLocalSubdeps.validateAndRecordNonLocalManifest(context("{}"), registry(id),
          manifest, manifest))
          .isInstanceOf(PnpmError.class)
          .hasMessage("Cannot resolve local filesystem dependency \"" + SPEC +
                      "\" for \"b\" declared by non-local package \"" + parent + "\"");
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', value = {"{}, true", "{'b':'link:./b'}, false", "{'b@*':'link:./b'}, false",
      "{'b@^1':'link:./b'}, true", "{'b':'link:./c'}, true", "{'c':'link:./b'}, true", "{'a>b':'link:./b'}, false",
      "{'x>b':'link:./b'}, true", "{'a@1>b':'link:./b'}, false", "{'a@2>b':'link:./b'}, true"})
    void anOverrideThatRepeatsTheSpecifierAllowsIt(String overrides, boolean rejected) {
        // given
        String manifest = "{'name':'a','version':'1.0.0','dependencies':{'b':'" + SPEC + "'}}";
        ResolutionContext ctx = context(overrides);

        // when
        boolean threw = false;
        try {
            record(ctx, registry("a@1.0.0"), manifest);
        } catch (PnpmError e) {
            threw = true;
        }

        // then
        assertThat(threw).isEqualTo(rejected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:../b", "link:../b"})
    void aLocalPackageKeepsItsLocalDependencies(String spec) {
        // given
        String manifest = "{'name':'a','version':'1.0.0','dependencies':{'b':'" + spec + "'}}";
        ResolutionContext ctx = context("{}");

        // when
        record(ctx, response("file:a", "{}", "x"), manifest);
        record(ctx, response("link:a", "{}", "x"), manifest);
        record(ctx, response("a@1.0.0", "{'type':'directory'}", "x"), manifest);
        record(ctx, response("a@1.0.0", "{}", "local-filesystem"), manifest);
        record(ctx, response("a@1.0.0", "{}", "workspace"), manifest);
        record(ctx, response("a@1.0.0", "{}", PackageRequester.RESOLVED_VIA_WORKSPACE_PATH), manifest);

        // then
        assertThat(ctx.getHookAuthorizedLocalChildrenByPkgId()).isEmpty();
        assertThatThrownBy(() -> record(ctx, response("link:<root>/a", "{}", "x"), manifest))
          .isInstanceOf(PnpmError.class);
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', value = {"a@git+file:///r#1, {}, git+file:///s, false",
      "a@git+file:///r#1, {}, npm:b@git+file:///s, false", "a@git+file:///r#1, {}, file:../b, true",
      "x, {'type':'git'|'repo':'FILE:///r'}, git+file:///s, false",
      "x, {'type':'git'|'repo':'https://r'}, git+file:///s, true", "a@1.0.0, {}, git+file:///s, true"})
    void onlyALocalRepositoryMayDependOnAnother(String id, String resolution, String spec, boolean rejected) {
        // given
        PackageRequester.PackageResponse response = response(id, resolution.replace('|', ','), "git-repository");
        String manifest = "{'name':'a','version':'1.0.0','dependencies':{'b':'" + spec + "'}}";

        // when
        boolean threw = false;
        try {
            record(context("{}"), response, manifest);
        } catch (PnpmError e) {
            threw = true;
        }

        // then
        assertThat(threw).isEqualTo(rejected);
    }

    @Test
    void aLocalRepositorysDependencyMayResolveToAnother() {
        // given
        ResolutionContext ctx = context("{}");
        record(ctx, response("a@git+file:///r#1", "{}", "git-repository"), "{'name':'a','version':'1.0.0'}");
        ResolveDependencyOptions options = new ResolveDependencyOptions();
        options.currentDepth = 1;
        options.parentPkg = new ParentPkg(NodeId.of(1), true, "", false, "a@git+file:///r#1", "git-repository");
        PackageRequester.PackageResponse response = response("git+file:///s#1", "{}", "git-repository");

        // when, then
        assertThatCode(() -> NonLocalSubdeps.assertLocalSubdepAllowed(ctx, options,
          new WantedDependency("b", "git+file:///s", false, false), response)).doesNotThrowAnyException();
        assertThatThrownBy(() -> NonLocalSubdeps.assertLocalSubdepAllowed(ctx, options,
          new WantedDependency("b", SPEC, false, false), response)).isInstanceOf(PnpmError.class);
    }

    @ParameterizedTest
    @CsvSource({"link:<root>/lib/b, false", "link:<root>/../b, true", "c:b@1.0.0, false", "c:/b, true",
      "d:b@1.0.0, true"})
    void aDirectoryInsideThePackageAndANamedRegistryAreNotOfTheFileSystem(String spec, boolean rejected) {
        // given
        ResolutionContext ctx = context("{}");
        ctx.setNamedRegistryPrefixes(singletonList("c:"));

        // when
        boolean threw = false;
        try {
            record(ctx, registry("a@1.0.0"), "{'name':'a','version':'1.0.0','dependencies':{'b':'" + spec + "'}}");
        } catch (PnpmError e) {
            threw = true;
        }

        // then
        assertThat(threw).isEqualTo(rejected);
    }

    @Test
    void recordsTheDependenciesTheConfigurationGivesAPackage() {
        // given
        ResolutionContext ctx = context("{'b':'" + SPEC + "'}");

        // when
        record(ctx, registry("a@1.0.0"), "{'name':'a','dependencies':{'b':'" + SPEC + "','c':'1','d':'1'}}",
          "{'name':'a','dependencies':{'b':'" + SPEC + "','c':'2','d':'1'},'optionalDependencies':{'e':'1'}}");

        // then
        assertThat(ctx.getHookAuthorizedLocalChildrenByPkgId().get("a@1.0.0")).containsExactlyInAnyOrder("b", "c",
          "e");
    }

    @Test
    void asksTheReleaseOnlyAboutALocalDependency() {
        // given
        ResolutionContext ctx = context("{}");
        ctx.setRelease(PnpmRelease.oneOf(">=11.28.13 <=11.29.0", Arrays.asList("11.28.13", "11.29.0")));

        // when
        record(ctx, registry("a@1.0.0"), "{'name':'a','version':'1.0.0','dependencies':{'b':'^1.0.0'}}");

        // then
        assertThatThrownBy(() -> record(ctx, registry("a@1.0.0"),
          "{'name':'a','version':'1.0.0','dependencies':{'b':'" + SPEC + "'}}")).isInstanceOf(CannotKnow.class);
    }

    @ParameterizedTest
    @CsvSource({"b, 1.0.0, local-filesystem, 1, true", "b, 1.0.0, local-filesystem, 0, false",
      "c, 1.0.0, local-filesystem, 1, false", "b, 1.0.0, npm-registry, 1, false", "b, link:./b, npm-registry, 1, true",
      "b, link:<root>/b, local-filesystem, 1, false", "b, ^1.0.0, workspace, 1, false", "b, ^1.0.0, workspace, 2, true",
      "b, workspace:*, workspace, 2, false", "b, WORKSPACE:*, local-filesystem, 2, false"})
    void aDependencyThatResolvesToTheFileSystemIsRejected(String alias, String spec, String resolvedVia, int depth,
                                                          boolean rejected) {
        // given
        ResolutionContext ctx = context("{}");
        ctx.setLinkWorkspacePackagesDepth(1);
        record(ctx, registry("a@1.0.0"), "{'name':'a','version':'1.0.0','dependencies':{'c':'1.0.0'}}",
          "{'name':'a','version':'1.0.0','dependencies':{'c':'" + SPEC + "','b':'" + spec.replace("link:./b", "1") +
          "'}}");
        ctx.getHookAuthorizedLocalChildrenByPkgId().get("a@1.0.0").remove("b");
        ResolveDependencyOptions options = new ResolveDependencyOptions();
        options.currentDepth = depth;
        options.parentPkg = new ParentPkg(NodeId.of(1), true, "", false, "a@1.0.0", "npm-registry");

        // when
        boolean threw = false;
        try {
            NonLocalSubdeps.assertLocalSubdepAllowed(ctx, options, new WantedDependency(alias, spec, false, false),
              response("x", "{}", resolvedVia));
        } catch (PnpmError e) {
            threw = true;
        }

        // then
        assertThat(threw).isEqualTo(rejected);
    }

    @Test
    void aDependencyOfALocalPackageMayResolveToTheFileSystem() {
        // given
        ResolutionContext ctx = context("{}");
        ResolveDependencyOptions options = new ResolveDependencyOptions();
        options.currentDepth = 1;
        options.parentPkg = new ParentPkg(NodeId.of(1), true, "", false, "file:a", "local-filesystem");
        WantedDependency wanted = new WantedDependency("b", SPEC, false, false);

        // when, then
        assertThatCode(() -> NonLocalSubdeps.assertLocalSubdepAllowed(ctx, options, wanted,
          response("link:b", "{}", "local-filesystem"))).doesNotThrowAnyException();
    }

    @Test
    void aPeerTheLockRecordsMayBeAHooks() {
        // given
        ResolutionContext ctx = context("{}");
        PackageRequester.PackageResponse response = response("https://e.com/p.tgz", "{}", "url");
        response.manifestOfTheLock = true;

        // when, then
        assertThatThrownBy(() -> record(ctx, response, P)).isInstanceOf(CannotKnow.class)
          .hasMessageContaining("https://e.com/p.tgz declares the peer b@" + SPEC);
        ctx.setRelease(PnpmRelease.of("11.28.13"));
        assertThatCode(() -> record(ctx, response, P)).doesNotThrowAnyException();
    }

    @Test
    void aLocalPeerIsHoistedWhereTheRootDependsOnIt() {
        // given
        ResolutionContext ctx = context("{}");
        record(ctx, registry("p@1.0.0"), P);

        // when
        String alone = hoisting(tracking(ctx, "p@1.0.0"));
        String byAlias = hoisting(tracking(ctx, singletonList(new RootDep("b", "x", SPEC, "1.0.0")), emptyList(),
          "p@1.0.0"));
        String byName = hoisting(tracking(ctx, singletonList(new RootDep("x", "b", SPEC, "1.0.0")), emptyList(),
          "p@1.0.0"));
        String ofAnotherSpecifier = hoisting(tracking(ctx, singletonList(new RootDep("b", "b", "link:./c", "1.0.0")),
          emptyList(), "p@1.0.0"));

        // then
        assertThat(alone).isEqualTo(rejected("p@1.0.0"));
        assertThat(byAlias).isNull();
        assertThat(byName).isNull();
        assertThat(ofAnotherSpecifier).isEqualTo(rejected("p@1.0.0"));
    }

    @Test
    void aLocalPeerIsHoistedWhereALocalPackageTheImporterReachesDeclaresIt() {
        // given
        ResolutionContext ctx = context("{}");
        record(ctx, registry("p@1.0.0"), P);
        record(ctx, response("file:h", "{'type':'directory'}", "local-filesystem"),
          "{'name':'h','version':'1.0.0'," + PEER + "}");
        ctx.getChildrenByParentId().put("c@1.0.0",
          singletonList(new ChildId("h", "file:h", false, null, null)));

        // when
        String unreached = hoisting(tracking(ctx, "p@1.0.0"));
        String reached = hoisting(tracking(ctx, "p@1.0.0", "c@1.0.0"));

        // then
        assertThat(unreached).isEqualTo(rejected("p@1.0.0"));
        assertThat(reached).isNull();
    }

    private static String lockedImporter(String alias, String ref) {
        return "{'lockfileVersion':'9.0','importers':{'.':{'specifiers':{'" + alias + "':'1'},'dependencies':{'" +
               alias + "':'" + ref + "'}}},'packages':{";
    }

    @Test
    void aLocalPeerTheLockRecordsIsItsPackages() {
        // given
        String lock = lockedImporter("c", "1.0.0") + "'c@1.0.0':{'resolution':{},'dependencies':{'p':'1.0.0(b@b)'}}," +
                      "'p@1.0.0(b@b)':{'resolution':{}," + PEER + "}}}";
        ResolutionContext ctx = context("{}", lockfile(lock));
        ResolutionContext overridden = context("{'p@1>b':'" + SPEC + "'}", lockfile(lock));
        ResolutionContext hooked = context("{}", lockfile(lock));
        record(hooked, registry("p@1.0.0"), "{'name':'p','version':'1.0.0'}", P);

        // when
        String ofTheLock = hoisting(tracking(ctx, "c@1.0.0"));
        String notReached = hoisting(tracking(ctx, "d@1.0.0"));
        String ofAnOverride = hoisting(tracking(overridden, "c@1.0.0"));
        String ofAHook = hoisting(tracking(hooked, "c@1.0.0"));

        // then
        assertThat(ofTheLock).isEqualTo(rejected("p@1.0.0(b@b)"));
        assertThat(notReached).isNull();
        assertThat(ofAnOverride).isNull();
        assertThat(ofAHook).isNull();
    }

    @Test
    void anOverrideOfThePeersRangeAllowsIt() {
        // given
        ResolutionContext ctx = context("{}");
        record(ctx, registry("p@1.0.0"), P);
        ctx.setOverrideBareSpecifier((name, range, dir) -> "^1.0.0".equals(range) ? SPEC : null);

        // when
        String ofTheRange = hoisting(tracking(ctx, "p@1.0.0"), "^1.0.0", SPEC);
        String ofAnother = hoisting(tracking(ctx, "p@1.0.0"), "^2.0.0", SPEC);

        // then
        assertThat(ofTheRange).isNull();
        assertThat(ofAnother).isEqualTo(rejected("p@1.0.0"));
    }

    @Test
    void aPeerOfARangeIsAnyPackagesToDeclare() {
        // given
        ResolutionContext ctx = context("{}", lockfile(lockedImporter("p", "1.0.0") +
                                                       "'p@1.0.0':{'resolution':{}," +
                                                       "'peerDependencies':{'b':'^1.0.0'}}}}"));

        // when
        String hoisting = hoisting(tracking(ctx, "p@1.0.0"), "^1.0.0", "^1.0.0");

        // then
        assertThat(hoisting).isNull();
    }

    @Test
    void aLocalPackageOfTheLockBehindANonLocalOneRejectsNoPeer() {
        // given
        ResolutionContext ctx = context("{}", lockfile(lockedImporter("c", "1.0.0") +
                                                       "'c@1.0.0':{'resolution':{},'optionalDependencies':{" +
                                                       "'h':'file:h'}},'h@file:h':{'resolution':{'type':'directory'," +
                                                       "'directory':'h'}," + PEER + "}}}"));

        // when
        String unrecorded = hoisting(tracking(ctx, "c@1.0.0"));
        record(ctx, registry("p@1.0.0"), P);
        String besideAnother = hoisting(tracking(ctx, "c@1.0.0", "p@1.0.0"));

        // then
        assertThat(unrecorded).isNull();
        assertThat(besideAnother).isEqualTo(rejected("p@1.0.0"));
    }

    @Test
    void anOptionalDependencyOfTheLockIsReached() {
        // given
        ResolutionContext ctx = context("{}", lockfile(lockedImporter("c", "1.0.0") +
                                                       "'c@1.0.0':{'resolution':{},'optionalDependencies':{" +
                                                       "'p':'1.0.0'}},'p@1.0.0':{'resolution':{}," + PEER + "}}}"));

        // when
        String hoisting = hoisting(tracking(ctx, "c@1.0.0"));

        // then
        assertThat(hoisting).isEqualTo(rejected("p@1.0.0"));
    }

    @ParameterizedTest
    @CsvSource({"h@file:h, , , true", "h@link:h, , , true", "file:h, , , true", "link:h, , , true",
      "link:<root>/h, , , false", "h@1.0.0, , , false", "h@1.0.0, linked, , true", "h@1.0.0, depIsLinked, , true",
      "h@1.0.0, , local-filesystem, true", "h@1.0.0, , workspace, true", "h@1.0.0, , npm-registry, false"})
    void aDependencyResolvedLocallySharesThePeerTheLockRecordsOfIt(String pkgId, @Nullable String linked,
                                                                    @Nullable String resolvedVia, boolean shares) {
        // given
        ResolutionContext ctx = context("{}", lockfile(lockedImporter("h", "file:h") +
                                                       "'h@file:h':{'resolution':{'type':'directory'," +
                                                       "'directory':'h'}," + PEER + "}}}"));
        record(ctx, registry("p@1.0.0"), P);
        PkgAddress h = new PkgAddress("h", pkgId);
        h.setLinkedDependency("linked".equals(linked));
        h.setDepIsLinked("depIsLinked".equals(linked));
        h.setResolvedVia(resolvedVia);

        // when
        String hoisting = hoisting(tracking(ctx, emptyList(),
          singletonList(new WantedDependency("h", "file:h", false, false)),
          Arrays.asList(h, new PkgAddress("p", "p@1.0.0"))));

        // then
        assertThat(hoisting).isEqualTo(shares ? null : rejected("p@1.0.0"));
    }

    @Test
    void aLocalPackageResolvedFromADirectorySharesThePeerTheLockRecordsOfIt() {
        // given
        ResolutionContext ctx = context("{}", lockfile(lockedImporter("h", "file:h") +
                                                       "'h@file:h':{'resolution':{'type':'directory'," +
                                                       "'directory':'h'}," + PEER + "}}}"));
        record(ctx, registry("p@1.0.0"), P);
        ResolvedPackage h = new ResolvedPackage("h@1.0.0", "h", "1.0.0");
        h.setResolution(obj("{'type':'directory'}"));
        ctx.getResolvedPkgsById().put("h@1.0.0", h);

        // when
        String hoisting = hoisting(tracking(ctx, "h@1.0.0", "p@1.0.0"));

        // then
        assertThat(hoisting).isNull();
    }

    @Test
    void aLocalPackageBehindANonLocalOneOfTheLockSharesNoPeer() {
        // given
        ResolutionContext ctx = context("{}", lockfile(lockedImporter("h", "1.0.0") +
                                                       "'h@1.0.0':{'resolution':{},'dependencies':{'i':'file:i'}}," +
                                                       "'i@file:i':{'resolution':{'type':'directory'," +
                                                       "'directory':'i'}," + PEER + "}}}"));
        record(ctx, registry("p@1.0.0"), P);

        // when
        String hoisting = hoisting(tracking(ctx, emptyList(),
          singletonList(new WantedDependency("h", "workspace:*", false, false)), "p@1.0.0"));

        // then
        assertThat(hoisting).isEqualTo(rejected("p@1.0.0"));
    }

    @Test
    void aHooksPeerOfALockedTarballIsFoundByItsUrl() {
        // given
        String url = "https://e.com/p.tgz";
        ResolutionContext ctx = context("{}", lockfile(lockedImporter("p", url) + "'p@" + url +
                                                       "':{'resolution':{},'version':'1.0.0'," + PEER + "}}}"));

        // when
        String unrecorded = hoisting(tracking(ctx, "p@x"));
        record(ctx, response(url, "{}", "url"), "{'name':'p','version':'1.0.0'}", P);
        String recorded = hoisting(tracking(ctx, "p@x"));

        // then
        assertThat(unrecorded).isEqualTo(rejected("p@" + url));
        assertThat(recorded).isNull();
    }

    @ParameterizedTest
    @CsvSource({"file:h, true", "file:../h, true", "link:h, true", "workspace:*, true", "^1.0.0, false"})
    void aLocalPackageOfTheLockSharesItsPeerWhileTheImporterDependsOnItLocally(String spec, boolean shares) {
        // given
        ResolutionContext ctx = context("{}", lockfile(lockedImporter("h", "file:h(b@b)") +
                                                       "'h@file:h(b@b)':{'resolution':{'type':'directory'," +
                                                       "'directory':'h'}," + PEER + "}}}"));
        record(ctx, registry("p@1.0.0"), P);

        // when
        String hoisting = hoisting(tracking(ctx, emptyList(),
          singletonList(new WantedDependency("h", spec, false, false)), "p@1.0.0"));

        // then
        assertThat(hoisting).isEqualTo(shares ? null : rejected("p@1.0.0"));
    }

    @Test
    void theImportersOwnDirectoryInTheLockSharesItsPeer() {
        // given
        ResolutionContext ctx = context("{}", lockfile("{'lockfileVersion':'9.0','importers':{'.':{'specifiers':{}}}," +
                                                       "'packages':{'r@file:(b@b)':{'resolution':{'type':'directory'," +
                                                       "'directory':'.'}," + PEER + "}}}"));
        record(ctx, registry("p@1.0.0"), P);

        // when
        String hoisting = hoisting(tracking(ctx, "p@1.0.0"));

        // then
        assertThat(hoisting).isNull();
    }

    private static boolean detached(NonLocalPeerTracking tracking, ParentIdentity... parents) {
        return tracking.isDetachedPeerSpecAllowed(SPEC, "b", SPEC, Arrays.asList(parents));
    }

    @Test
    void aCandidatesLocalPeerNeedsEveryPackageThatDeclaresItAllowed() {
        // given
        ParentIdentity p = new ParentIdentity("p", "1.0.0");
        ParentIdentity t = new ParentIdentity("t", "1.0.0");
        ResolutionContext ctx = context("{}");
        record(ctx, registry("p@1.0.0"), P);
        record(ctx, registry("t@1.0.0"), "{'name':'t','version':'1.0.0'}", P.replace("'p'", "'t'"));

        // when, then
        assertThat(detached(tracking(ctx))).isFalse();
        assertThat(detached(tracking(ctx), p)).isFalse();
        assertThat(detached(tracking(ctx), t)).isTrue();
        assertThat(detached(tracking(ctx), t, p)).isFalse();
        assertThat(detached(tracking(ctx), new ParentIdentity("u", "1.0.0"))).isFalse();
        assertThat(detached(tracking(context("{'p@1>b':'" + SPEC + "'}")), p)).isTrue();
        assertThat(detached(tracking(context("{'b':'" + SPEC + "'}")))).isTrue();
        assertThat(detached(tracking(ctx, singletonList(new RootDep("b", "b", SPEC, "1.0.0")), emptyList()), p))
          .isTrue();
        assertThat(tracking(ctx).isDetachedPeerSpecAllowed("^1.0.0", "b", "^1.0.0", singletonList(p))).isTrue();
    }

    @Test
    void aCandidateOfTwoSourcesIsAllowedOnlyWhereNeitherDeclaresThePeerItself() {
        // given
        ResolutionContext ctx = context("{}");
        record(ctx, registry("p@1.0.0"), "{'name':'p','version':'1.0.0'}", P);
        ParentIdentity p = new ParentIdentity("p", "1.0.0");

        // when
        boolean before = detached(tracking(ctx), p);
        record(ctx, response("https://e.com/p.tgz", "{}", "url"), P);
        boolean after = detached(tracking(ctx), p);

        // then
        assertThat(before).isTrue();
        assertThat(after).isFalse();
    }

    @Test
    void aCandidateThatIsALocalPackageOfAnotherImporterIsAllowed() {
        // given
        ResolutionContext ctx = context("{}");
        record(ctx, response("file:h", "{'type':'directory'}", "local-filesystem"), P);

        // when
        boolean allowed = detached(tracking(ctx), new ParentIdentity("p", "1.0.0"));

        // then
        assertThat(allowed).isTrue();
    }

    @Test
    void onlyThePackagesThatRequireAPeerDeclareIt() {
        // given
        Map<String, MissingPeerInfo> required = Collections.singletonMap("b", new MissingPeerInfo("^1.0.0", false));
        Map<String, MissingPeerInfo> optional = Collections.singletonMap("b", new MissingPeerInfo("^1.0.0", true));
        ParentIdentity p = new ParentIdentity("p", "1.0.0");
        List<List<ParentIdentity>> declaring = new ArrayList<>();

        // when
        OptionalPeerCandidates.pickMergedPeerVersions(required, Arrays.asList(optional, required, emptyMap()),
          Arrays.asList(new ParentIdentity("o", "1.0.0"), p, new ParentIdentity("q", "1.0.0")),
          (name, range, declaringParents) -> {
              declaring.add(declaringParents);
              return OptionalPeerCandidates.HoistedVersion.UNKNOWN;
          });

        // then
        assertThat(declaring).containsExactly(singletonList(p));
    }

    @Test
    void aPackageWithoutANameIsKnownByItsId() {
        // given
        ResolutionContext ctx = context("{}");
        record(ctx, registry("p@1.0.0"), "{}", "{" + PEER + "}");

        // when
        boolean allowed = detached(tracking(ctx), new ParentIdentity("p", "1.0.0"));

        // then
        assertThat(allowed).isTrue();
    }
}
