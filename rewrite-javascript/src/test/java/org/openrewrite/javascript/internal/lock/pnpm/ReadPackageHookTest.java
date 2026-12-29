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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.json;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.obj;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.sortedJson;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.strings;

/**
 * pnpm 11.2.2's hooks/read-package-hook tests, less the overrider's absolute-path cases: the port works on paths
 * relative to the lock's directory.
 */
class ReadPackageHookTest {

    private static String sorted(ReadPackageHook hook, String manifest, @Nullable String dir) {
        return json(KeySorting.sortDeepKeys(hook.apply(obj(manifest), dir)));
    }

    private static final ReadPackageHook PACKAGE_EXTENDER = ReadPackageHook.packageExtender(obj(
      "{'foo':{'dependencies':{'a':'1'},'optionalDependencies':{'b':'2'},'peerDependencies':{'c':'3'}," +
      "'peerDependenciesMeta':{'c':{'optional':true}}},'bar@1':{'dependencies':{'d':'1'}}," +
      "'qar':{'dependencies':{'e':'1','f':'1'}}}"));

    @Test
    void createPackageExtenderExtendsTheSupportedFields() {
        assertThat(sorted(PACKAGE_EXTENDER, "{'name':'foo','dependencies':{'bar':'^1.0.0'}}", null))
          .isEqualTo(sortedJson("{'name':'foo','dependencies':{'bar':'^1.0.0','a':'1'}," +
                                "'optionalDependencies':{'b':'2'},'peerDependencies':{'c':'3'}," +
                                "'peerDependenciesMeta':{'c':{'optional':true}}}"));
    }

    @Test
    void createPackageExtenderDoesNotChangePackagesThatShouldNotBeExtended() {
        assertThat(sorted(PACKAGE_EXTENDER, "{'name':'ignore'}", null)).isEqualTo(sortedJson("{'name':'ignore'}"));
    }

    @Test
    void createPackageExtenderMatchesByVersion() {
        assertThat(sorted(PACKAGE_EXTENDER, "{'name':'bar','version':'1.0.0'}", null))
          .isEqualTo(sortedJson("{'name':'bar','version':'1.0.0','dependencies':{'d':'1'}}"));
    }

    @Test
    void createPackageExtenderDoesNotOverrideExistingFields() {
        assertThat(sorted(PACKAGE_EXTENDER, "{'name':'qar','version':'1.0.0','dependencies':{'e':'100'}}", null))
          .isEqualTo(sortedJson("{'name':'qar','version':'1.0.0','dependencies':{'e':'100','f':'1'}}"));
    }

    @Test
    void createPackageExtenderShouldWorkForOddNames() {
        ReadPackageHook extender = ReadPackageHook.packageExtender(obj("{'constructor':{'dependencies':{'foo':'1'}}}"));
        assertThat(sorted(extender, "{'name':'constructor','dependencies':{}}", null))
          .isEqualTo(sortedJson("{'name':'constructor','dependencies':{'foo':'1'}}"));
    }

    private static final String ALL = "{'dependencies':{'foo':'0.1.2','bar':'2.1.0','baz':'1.0.0','qux':'2.0.0'}," +
                                      "'optionalDependencies':{'foo':'0.1.2','bar':'2.1.0','baz':'1.0.0'}}";

    @Test
    void createOptionalDependenciesRemover() {
        assertThat(sorted(ReadPackageHook.optionalDependenciesRemover(Arrays.asList("foo", "bar")), ALL, null))
          .isEqualTo(sortedJson("{'dependencies':{'baz':'1.0.0','qux':'2.0.0'}," +
                                "'optionalDependencies':{'baz':'1.0.0'}}"));
        assertThat(sorted(ReadPackageHook.optionalDependenciesRemover(Arrays.asList("foo", "bar")),
          "{'dependencies':{'foo':'0.1.2','bar':'2.1.0','baz':'1.0.0','qux':'2.0.0'}," +
          "'optionalDependencies':{'foo':'0.1.2','baz':'1.0.0'}}", null))
          .isEqualTo(sortedJson("{'dependencies':{'bar':'2.1.0','baz':'1.0.0','qux':'2.0.0'}," +
                                "'optionalDependencies':{'baz':'1.0.0'}}"));
        assertThat(sorted(ReadPackageHook.optionalDependenciesRemover(Collections.singletonList("*")), ALL, null))
          .isEqualTo(sortedJson("{'dependencies':{'qux':'2.0.0'},'optionalDependencies':{}}"));
        assertThat(sorted(ReadPackageHook.optionalDependenciesRemover(Arrays.asList("@foo/*", "@bar/*")),
          "{'dependencies':{'@foo/abc':'0.0.0','@foo/def':'0.0.0','@foo/not-optional':'0.0.0','@bar/ghi':'0.0.0'," +
          "'@bar/required':'0.0.0','@baz/jkl':'0.0.0'}," +
          "'optionalDependencies':{'@foo/abc':'0.0.0','@foo/def':'0.0.0','@bar/ghi':'0.0.0'," +
          "'@baz/jkl':'0.0.0'}}", null))
          .isEqualTo(sortedJson("{'dependencies':{'@foo/not-optional':'0.0.0','@bar/required':'0.0.0'," +
                                "'@baz/jkl':'0.0.0'},'optionalDependencies':{'@baz/jkl':'0.0.0'}}"));
    }

    private static ParseOverrides.VersionOverride override(@Nullable String parent, @Nullable String parentSpec,
                                                           String target, @Nullable String targetSpec, String newSpec) {
        return new ParseOverrides.VersionOverride("",
          parent == null ? null : new ParseOverrides.PackageSelector(parent, parentSpec),
          new ParseOverrides.PackageSelector(target, targetSpec), newSpec);
    }

    // PackageRequester.WORKSPACE_ANCHOR, as JSON
    private static final String ANCHOR = "/\\u0000/";

    private static ReadPackageHook overrider(ParseOverrides.VersionOverride... overrides) {
        return ReadPackageHook.versionsOverrider(new ArrayList<>(Arrays.asList(overrides)), "");
    }

    @Test
    void createVersionsOverriderMatchesSubRanges() {
        ReadPackageHook overrider = overrider(override(null, null, "foo", "2", "2.12.0"),
          override(null, null, "qar", ">2", "1.0.0"));
        assertThat(sorted(overrider, "{'dependencies':{'foo':'^2.10.0'},'optionalDependencies':{'qar':'^4.0.0'}}",
          null)).isEqualTo(sortedJson("{'dependencies':{'foo':'2.12.0'},'optionalDependencies':{'qar':'1.0.0'}}"));
    }

    @Test
    void createVersionsOverriderDoesNotFailOnNonRangeSelectors() {
        ReadPackageHook overrider = overrider(override(null, null, "foo", "2", "2.12.0"),
          override(null, null, "bar", "github:org/bar", "2.12.0"));
        assertThat(sorted(overrider, "{'dependencies':{'foo':'github:org/foo','bar':'github:org/bar'}}", null))
          .isEqualTo(sortedJson("{'dependencies':{'foo':'github:org/foo','bar':'2.12.0'}}"));
    }

    @Test
    void createVersionsOverriderOverridesDependenciesOfSpecifiedPackagesOnly() {
        ReadPackageHook overrider = overrider(override("foo", "1", "bar", "^1.2.0", "3.0.0"),
          override("qar", "1", "bar", ">4", "3.0.0"));
        assertThat(sorted(overrider, "{'name':'foo','version':'1.2.0','dependencies':{'bar':'^1.2.0'}}", null))
          .isEqualTo(sortedJson("{'name':'foo','version':'1.2.0','dependencies':{'bar':'3.0.0'}}"));
        assertThat(sorted(overrider, "{'name':'foo','version':'2.0.0','dependencies':{'bar':'^1.2.0'}}", null))
          .isEqualTo(sortedJson("{'name':'foo','version':'2.0.0','dependencies':{'bar':'^1.2.0'}}"));
        assertThat(sorted(overrider, "{'name':'qar','version':'1.0.0','dependencies':{'bar':'^10.0.0'}}", null))
          .isEqualTo(sortedJson("{'name':'qar','version':'1.0.0','dependencies':{'bar':'3.0.0'}}"));
        assertThat(sorted(overrider, "{'name':'qar','version':'1.0.0','dependencies':{'bar':'^4.0.0'}}", null))
          .isEqualTo(sortedJson("{'name':'qar','version':'1.0.0','dependencies':{'bar':'^4.0.0'}}"));
    }

    @Test
    void createVersionsOverriderOverridesAllTypesOfDependencies() {
        ReadPackageHook overrider = overrider(override(null, null, "foo", null, "3.0.0"),
          override(null, null, "bar", null, "3.0.0"), override(null, null, "qar", null, "3.0.0"));
        assertThat(sorted(overrider, "{'name':'foo','version':'1.2.0','dependencies':{'foo':'^1.2.0'}," +
                                     "'optionalDependencies':{'bar':'^1.2.0'}," +
                                     "'devDependencies':{'qar':'^1.2.0'}}", null))
          .isEqualTo(sortedJson("{'name':'foo','version':'1.2.0','dependencies':{'foo':'3.0.0'}," +
                                "'optionalDependencies':{'bar':'3.0.0'},'devDependencies':{'qar':'3.0.0'}}"));
    }

    @Test
    void createVersionsOverriderOverridesDependenciesWithLinks() {
        assertThat(sorted(overrider(override(null, null, "qar", null, "link:../qar")),
          "{'name':'foo','version':'1.2.0','dependencies':{'qar':'3.0.0'}}", "pkg"))
          .isEqualTo(sortedJson("{'name':'foo','version':'1.2.0','dependencies':{'qar':'link:../../qar'}}"));
    }

    @Test
    void createVersionsOverriderOverridesDependencyOfPkgMatchedByNameAndVersion() {
        assertThat(sorted(overrider(override("yargs", "^7.1.0", "yargs-parser", null, "^20.0.0")),
          "{'name':'yargs','version':'7.1.0','dependencies':{'yargs-parser':'19'}}", null))
          .isEqualTo(sortedJson("{'name':'yargs','version':'7.1.0','dependencies':{'yargs-parser':'^20.0.0'}}"));
        assertThat(sorted(overrider(override("yargs", "^8.1.0", "yargs-parser", null, "^20.0.0")),
          "{'name':'yargs','version':'7.1.0','dependencies':{'yargs-parser':'19'}}", null))
          .isEqualTo(sortedJson("{'name':'yargs','version':'7.1.0','dependencies':{'yargs-parser':'19'}}"));
    }

    @Test
    void createVersionsOverriderWorksForScopedAndUnscopedNames() {
        assertThat(sorted(overrider(override("@scoped/package", null, "unscoped-package", null, "workspace:*")),
          "{'name':'@scoped/package','version':'1.0.0','dependencies':{'unscoped-package':'1.0.0'}}", null))
          .isEqualTo(sortedJson("{'name':'@scoped/package','version':'1.0.0','dependencies':" +
                                "{'unscoped-package':'workspace:*'}}"));
        assertThat(sorted(overrider(override("unscoped-package", null, "@scoped/package", null, "workspace:*")),
          "{'name':'unscoped-package','version':'1.0.0','dependencies':{'@scoped/package':'1.0.0'}}", null))
          .isEqualTo(sortedJson("{'name':'unscoped-package','version':'1.0.0','dependencies':" +
                                "{'@scoped/package':'workspace:*'}}"));
        assertThat(sorted(overrider(override("@scoped/package", null, "@scoped/package2", null, "workspace:*")),
          "{'name':'@scoped/package','version':'1.0.0','dependencies':{'@scoped/package2':'1.0.0'}}", null))
          .isEqualTo(sortedJson("{'name':'@scoped/package','version':'1.0.0','dependencies':" +
                                "{'@scoped/package2':'workspace:*'}}"));
    }

    @Test
    void createVersionsOverriderOverridesDependenciesWithFileWithRelativePath() {
        ReadPackageHook overrider = overrider(override(null, null, "qar", null, "file:../qar"));
        assertThat(sorted(overrider, "{'name':'foo','version':'1.2.0','dependencies':{'qar':'3.0.0'}}", ""))
          .isEqualTo(sortedJson("{'name':'foo','version':'1.2.0','dependencies':{'qar':'file:../qar'}}"));
        assertThat(sorted(overrider, "{'name':'foo','version':'1.2.0','dependencies':{'qar':'3.0.0'}}", "packages/pkg"))
          .isEqualTo(sortedJson("{'name':'foo','version':'1.2.0','dependencies':{'qar':'file:../../../qar'}}"));
    }

    @Test
    void createVersionOverrideShouldUseTheMostSpecificRule() {
        ReadPackageHook overrider = overrider(override(null, null, "foo", null, "3.0.0"),
          override(null, null, "foo", "3", "4.0.0"), override(null, null, "foo", "2", "2.12.0"),
          override("bar", null, "foo", "2", "github:org/foo"), override("bar", null, "foo", "3", "5.0.0"));
        assertThat(sorted(overrider, "{'dependencies':{'foo':'^3.0.0'}}", null))
          .isEqualTo(sortedJson("{'dependencies':{'foo':'4.0.0'}}"));
        assertThat(sorted(overrider, "{'dependencies':{'foo':'^4.0.0'}}", null))
          .isEqualTo(sortedJson("{'dependencies':{'foo':'3.0.0'}}"));
        assertThat(sorted(overrider, "{'dependencies':{'foo':'^2.0.0'}}", null))
          .isEqualTo(sortedJson("{'dependencies':{'foo':'2.12.0'}}"));
        assertThat(sorted(overrider, "{'name':'bar','version':'1.0.0','dependencies':{'foo':'^2.0.0'}}", null))
          .isEqualTo(sortedJson("{'name':'bar','version':'1.0.0','dependencies':{'foo':'github:org/foo'}}"));
        assertThat(sorted(overrider, "{'name':'bar','version':'1.0.0','dependencies':{'foo':'^3.0.0'}}", null))
          .isEqualTo(sortedJson("{'name':'bar','version':'1.0.0','dependencies':{'foo':'5.0.0'}}"));
    }

    @Test
    void createVersionsOverriderMatchesIntersections() {
        assertThat(sorted(overrider(override(null, null, "foo", "<1.2.4", ">=1.2.4")),
          "{'dependencies':{'foo':'^1.2.3'}}", null)).isEqualTo(sortedJson("{'dependencies':{'foo':'>=1.2.4'}}"));
    }

    @Test
    void createVersionsOverriderOverridesPeerDependenciesOfAnotherDependency() {
        assertThat(sorted(overrider(override("react-dom", null, "react", null, "18.1.0")),
          "{'name':'react-dom','version':'18.2.0','peerDependencies':{'react':'18.2.0'}}", null))
          .isEqualTo(sortedJson("{'name':'react-dom','version':'18.2.0','dependencies':{}," +
                                "'peerDependencies':{'react':'18.1.0'}}"));
    }

    @Test
    void createVersionsOverriderRemovesDependencies() {
        ReadPackageHook overrider = overrider(override(null, null, "foo", null, "-"),
          override("bar", null, "baz", null, "-"), override(null, null, "qux", "2", "-"));
        assertThat(sorted(overrider, "{'dependencies':{'foo':'0.1.2','bar':'1.2.3','baz':'1.0.0','qux':'2.1.0'}}",
          null)).isEqualTo(sortedJson("{'dependencies':{'bar':'1.2.3','baz':'1.0.0'}}"));
        assertThat(sorted(overrider, "{'name':'bar','dependencies':{'foo':'0.1.2','bar':'1.2.3','baz':'1.0.0'," +
                                     "'qux':'2.1.0'}}", null))
          .isEqualTo(sortedJson("{'name':'bar','dependencies':{'bar':'1.2.3'}}"));
        assertThat(sorted(overrider, "{'dependencies':{'foo':'0.1.2','bar':'1.2.3','baz':'1.0.0','qux':'3.2.1'}}",
          null)).isEqualTo(sortedJson("{'dependencies':{'bar':'1.2.3','baz':'1.0.0','qux':'3.2.1'}}"));
    }

    @Test
    void createVersionsOverriderMovesInvalidVersionsFromPeerDependenciesToDependencies() {
        ReadPackageHook overrider = overrider(override(null, null, "foo", null, "link:foo"),
          override(null, null, "bar", null, "file:bar"), override(null, null, "baz", null, "7.7.7"));
        assertThat(sorted(overrider, "{'peerDependencies':{'foo':'^1.0.0 || ^2.0.0','bar':'^1.0.0 || ^2.0.0'," +
                                     "'baz':'^1.0.0 || ^2.0.0','qux':'^1.0.0 || ^2.0.0'}}", null))
          .isEqualTo(sortedJson("{'dependencies':{'foo':'link:" + ANCHOR + "foo','bar':'file:" + ANCHOR + "bar'}," +
                                "'peerDependencies':{" +
                                "'bar':'^1.0.0 || ^2.0.0','baz':'7.7.7','foo':'^1.0.0 || ^2.0.0'," +
                                "'qux':'^1.0.0 || ^2.0.0'}}"));
        assertThat(sorted(overrider, "{'dependencies':{'foo':'^1.0.0','bar':'^2.0.0','baz':'^1.2.3','qux':'^2.1.0'}," +
                                     "'peerDependencies':{'foo':'^1.0.0 || ^2.0.0','bar':'^1.0.0 || ^2.0.0'," +
                                     "'baz':'^1.0.0 || ^2.0.0','qux':'^1.0.0 || ^2.0.0'}}", null))
          .isEqualTo(sortedJson("{'dependencies':{'foo':'link:" + ANCHOR + "foo','bar':'file:" + ANCHOR + "bar'," +
                                "'baz':'7.7.7','qux':'^2.1.0'}," +
                                "'peerDependencies':{'bar':'^1.0.0 || ^2.0.0','baz':'7.7.7','foo':'^1.0.0 || ^2.0.0'," +
                                "'qux':'^1.0.0 || ^2.0.0'}}"));
    }

    private static ReadPackageHook overrider(String release, String overrides) {
        return overrider(release, overrides, "{}");
    }

    private static ReadPackageHook overrider(String release, String overrides, String catalogs) {
        PnpmRelease pnpm = PnpmRelease.of(release);
        return ReadPackageHook.versionsOverrider(
          ParseOverrides.parseOverrides(strings(overrides), catalogs(catalogs), pnpm), catalogs(catalogs), "", pnpm);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Map<String, @Nullable Object>> catalogs(String catalogs) {
        return (Map<String, @Nullable Map<String, @Nullable Object>>) (Map<?, ?>) obj(catalogs);
    }

    private static void overridden(ReadPackageHook overrider, String manifest, String expected) {
        assertThat(sorted(overrider, manifest, null)).isEqualTo(sortedJson(expected));
    }

    private static void overridden(String overrides, String foo, String expectedFoo) {
        overridden(overrider("11.28.13", overrides), "{'dependencies':{'foo':'" + foo + "'}}",
          "{'dependencies':{'foo':'" + expectedFoo + "'}}");
    }

    @Test
    void createVersionsOverriderAnchorsAWorkspaceRelativePathForAPackageWithoutADirectoryFrom112812() {
        String overrides = "{'qar':'workspace:./packages/qar'}";
        String manifest = "{'name':'foo','version':'1.2.0','dependencies':{'qar':'3.0.0'}}";
        overridden(overrider("11.28.12", overrides), manifest,
          "{'name':'foo','version':'1.2.0','dependencies':{'qar':'workspace:" + ANCHOR + "packages/qar'}}");
        overridden(overrider("11.28.11", overrides), manifest,
          "{'name':'foo','version':'1.2.0','dependencies':{'qar':'workspace:./packages/qar'}}");
    }

    @Test
    void createVersionsOverriderMatchesVersionSelectorOverridesAgainstCatalogDependenciesFrom112812() {
        String catalogs = "{'default':{'ms':'~2.1.0','foo':'^1.1.0'},'legacy':{'ms':'^1.0.0'}}";
        String overrides = "{'ms@^2.0.0':'2.1.1','app>foo@^1.0.0':'1.2.3'}";
        String app = "{'name':'app','version':'1.0.0','dependencies':{'ms':'catalog:','foo':'catalog:'}}";
        overridden(overrider("11.28.12", overrides, catalogs), app,
          "{'name':'app','version':'1.0.0','dependencies':{'ms':'2.1.1','foo':'1.2.3'}}");
        overridden(overrider("11.28.11", overrides, catalogs), app, app);

        String other = "{'name':'other','version':'1.0.0','dependencies':{'ms':'catalog:legacy','foo':'catalog:'}}";
        overridden(overrider("11.28.12", overrides, catalogs), other, other);

        PnpmRelease release = PnpmRelease.of("11.28.12");
        ReadPackageHook.DependencyOverrider depOverrider = ReadPackageHook.createDependencyOverrider(
          ParseOverrides.parseOverrides(strings(overrides), catalogs(catalogs), release), catalogs(catalogs), "", "",
          release);
        assertThat(depOverrider).isNotNull();
        assertThat(depOverrider.overrideBareSpecifier("ms", "catalog:", "")).isEqualTo("2.1.1");
        assertThat(depOverrider.overrideBareSpecifier("ms", "catalog:legacy", "")).isNull();
        assertThat(depOverrider.overrideBareSpecifier("ms", "catalog:missing", "")).isNull();

        overridden(overrider("11.28.12", "{'ms@^2.0.0':'2.1.1','bar':'1.0.0'}", catalogs),
          "{'name':'app','version':'1.0.0','dependencies':{'ms':'catalog:missing','bar':'catalog:missing'}}",
          "{'name':'app','version':'1.0.0','dependencies':{'ms':'catalog:missing','bar':'1.0.0'}}");
    }

    @Test
    void exactTargetRangeBeatsEnclosingCaretRangeFrom112813() {
        for (String overrides : Arrays.asList("{'foo@^1.0.0':'1.9.0','foo@1.0.0':'1.0.1'}",
          "{'foo@1.0.0':'1.0.1','foo@^1.0.0':'1.9.0'}")) {
            overridden(overrides, "1.0.0", "1.0.1");
            overridden(overrides, "1.2.0", "1.9.0");
        }
        overridden(overrider("11.28.12", "{'foo@1.0.0':'1.0.1','foo@^1.0.0':'1.9.0'}"),
          "{'dependencies':{'foo':'1.0.0'}}", "{'dependencies':{'foo':'1.9.0'}}");
    }

    @Test
    void tildeTargetRangeBeatsEnclosingCaretRangeFrom112813() {
        overridden("{'foo@^1.0.0':'1.9.0','foo@~1.2.0':'1.2.5'}", "1.2.3", "1.2.5");
        overridden("{'foo@~1.2.0':'1.2.5','foo@^1.0.0':'1.9.0'}", "1.2.3", "1.2.5");
    }

    @Test
    void upperOnlyTargetRangeBeatsStarFrom112813() {
        for (String overrides : Arrays.asList("{'foo@*':'2.0.0','foo@<1.0.0':'0.9.9'}",
          "{'foo@<1.0.0':'0.9.9','foo@*':'2.0.0'}")) {
            overridden(overrides, "0.5.0", "0.9.9");
            overridden(overrides, "1.5.0", "2.0.0");
        }
    }

    @Test
    void versionedTargetBeatsStarAndUnversionedTargetFrom112813() {
        for (String overrides : Arrays.asList("{'foo':'3.0.0','foo@*':'3.5.0','foo@^3.0.0':'4.0.0'}",
          "{'foo@^3.0.0':'4.0.0','foo@*':'3.5.0','foo':'3.0.0'}")) {
            overridden(overrides, "^3.0.0", "4.0.0");
            overridden(overrides, "^2.0.0", "3.5.0");
            overridden(overrides, "github:org/foo", "3.0.0");
        }
    }

    @Test
    void singleBranchRangeBeatsEnclosingUnionRangeFrom112813() {
        for (String overrides : Arrays.asList("{'foo@^1.0.0 || ^2.0.0':'2.5.0','foo@^1.0.0':'1.5.0'}",
          "{'foo@^1.0.0':'1.5.0','foo@^1.0.0 || ^2.0.0':'2.5.0'}")) {
            overridden(overrides, "^1.2.0", "1.5.0");
            overridden(overrides, "^2.1.0", "2.5.0");
        }
    }

    @Test
    void narrowerParentRangeBeatsBroaderParentRangeFrom112813() {
        for (String overrides : Arrays.asList("{'parent>dep':'1.0.0','parent@^1.0.0>dep':'2.0.0'," +
                                              "'parent@1.2.0>dep':'3.0.0'}",
          "{'parent@1.2.0>dep':'3.0.0','parent@^1.0.0>dep':'2.0.0','parent>dep':'1.0.0'}")) {
            ReadPackageHook overrider = overrider("11.28.13", overrides);
            overridden(overrider, "{'name':'parent','version':'1.2.0','dependencies':{'dep':'^1.0.0'}}",
              "{'name':'parent','version':'1.2.0','dependencies':{'dep':'3.0.0'}}");
            overridden(overrider, "{'name':'parent','version':'1.5.0','dependencies':{'dep':'^1.0.0'}}",
              "{'name':'parent','version':'1.5.0','dependencies':{'dep':'2.0.0'}}");
            overridden(overrider, "{'name':'parent','version':'2.0.0','dependencies':{'dep':'^1.0.0'}}",
              "{'name':'parent','version':'2.0.0','dependencies':{'dep':'1.0.0'}}");
        }
    }

    @Test
    void incomparableOverlappingRangesKeepDeclarationOrderFrom112813() {
        overridden("{'foo@>=1.0.0 <2.0.0':'1.8.0','foo@>=1.5.0 <3.0.0':'2.8.0'}", "1.6.0", "1.8.0");
        overridden("{'foo@>=1.5.0 <3.0.0':'2.8.0','foo@>=1.0.0 <2.0.0':'1.8.0'}", "1.6.0", "2.8.0");
        overridden("{'foo@>=1.0.0 <2.0.0':'broad','foo@>=1.2.0 <2.5.0':'incomparable'," +
                   "'foo@>=1.0.0 <1.5.0':'narrow'}", "1.3.0", "incomparable");
        overridden("{'foo@* || 1.0.0-alpha.1':'1.0.0','foo@*':'2.0.0'}", "^1.0.0", "1.0.0");
        overridden("{'foo@*':'2.0.0','foo@* || 1.0.0-alpha.1':'1.0.0'}", "^1.0.0", "2.0.0");
    }

    @Test
    void exactPrereleaseAndPrereleaseUnionBeatEnclosingPrereleaseCaretRangeFrom112813() {
        overridden("{'foo@^1.0.0-alpha.0':'1.9.0','foo@1.0.0-alpha.1':'1.0.0-alpha.2'}", "1.0.0-alpha.1",
          "1.0.0-alpha.2");
        overridden("{'foo@1.0.0-alpha.1':'1.0.0-alpha.2','foo@^1.0.0-alpha.0':'1.9.0'}", "1.0.0-alpha.1",
          "1.0.0-alpha.2");
        overridden("{'foo@^1.0.0-alpha.0':'1.9.0','foo@1.0.0-alpha.1 || 1.0.0':'1.0.0-alpha.2'}", "1.0.0-alpha.1",
          "1.0.0-alpha.2");
        overridden("{'foo@1.0.0-alpha.1 || 1.0.0':'1.0.0-alpha.2','foo@^1.0.0-alpha.0':'1.9.0'}", "1.0.0-alpha.1",
          "1.0.0-alpha.2");
    }

    @Test
    void crossBranchNarrowerRangeBeatsEnclosingUnionRangeFrom112813() {
        for (String overrides : Arrays.asList("{'foo@^1.0.0 || ^2.0.0':'2.9.0','foo@>=1.5.0 <2.5.0':'2.4.0'}",
          "{'foo@>=1.5.0 <2.5.0':'2.4.0','foo@^1.0.0 || ^2.0.0':'2.9.0'}")) {
            overridden(overrides, "2.1.0", "2.4.0");
            overridden(overrides, "2.6.0", "2.9.0");
        }
    }

    @Test
    void largeNumericPrereleaseBoundsSelectNarrowerRangeFrom112813() {
        overridden("{'foo@>=1.0.0-9007199254740992':'1.0.0-broad'," +
                   "'foo@>=1.0.0-9007199254740992 <1.0.0-10000000000000000':'1.0.0-narrow'}",
          "1.0.0-9007199254740992", "1.0.0-narrow");
        overridden("{'foo@>=1.0.0-9007199254740992 <1.0.0-10000000000000000':'1.0.0-narrow'," +
                   "'foo@>=1.0.0-9007199254740992':'1.0.0-broad'}", "1.0.0-9007199254740992", "1.0.0-narrow");
    }

    /**
     * The compatibility database is applied unless ignored: {@code debug@<4.2.0} gains {@code supports-color} as an
     * optional peer, as pnpm 11.2.2 installed it (recorded).
     */
    @Test
    void createReadPackageHookAppliesTheCompatibilityDatabase() {
        List<ParseOverrides.VersionOverride> none = new ArrayList<>();
        ReadPackageHook hook = ReadPackageHook.createReadPackageHook(false, "", none, null, null);
        assertThat(sorted(hook, "{'name':'debug','version':'2.6.9','dependencies':{'ms':'2.0.0'}}", null))
          .isEqualTo(sortedJson("{'name':'debug','version':'2.6.9','dependencies':{'ms':'2.0.0'}," +
                                "'peerDependenciesMeta':{'supports-color':{'optional':true}}}"));
        assertThat(ReadPackageHook.createReadPackageHook(true, "", none, null, null)).isNull();
    }
}
