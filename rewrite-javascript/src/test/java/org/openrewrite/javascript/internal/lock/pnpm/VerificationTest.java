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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.lockfile;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.obj;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.strings;

/**
 * lockfile/verification/test/satisfiesPackageManifest.ts, diffFlatRecords.test.ts and allProjectsAreUpToDate.test.ts
 * of pnpm 11.2.2, less allProjectsAreUpToDate's five local tarball cases, whose integrity needs the tarball's bytes.
 */
class VerificationTest {

    private static Verification.Satisfies satisfies(boolean autoInstallPeers, boolean excludeLinks,
                                                    @Nullable String importer, String pkg) {
        ProjectSnapshot snapshot = importer == null ? null :
                lockfile("{'importers':{'.':" + importer + "}}").getImporters().get(".");
        return Verification.satisfiesPackageManifest(autoInstallPeers, excludeLinks, snapshot,
                obj("{'name':'project','version':'1.0.0'" + (pkg.isEmpty() ? "" : "," + pkg) + "}"));
    }

    private static void satisfied(boolean autoInstallPeers, boolean excludeLinks, String importer, String pkg) {
        Verification.Satisfies result = satisfies(autoInstallPeers, excludeLinks, importer, pkg);
        assertThat(result.isSatisfies()).as(String.valueOf(result.getDetailedReason())).isTrue();
        assertThat(result.getDetailedReason()).isNull();
    }

    private static void satisfied(String importer, String pkg) {
        satisfied(false, false, importer, pkg);
    }

    private static void unsatisfied(@Nullable String importer, String pkg, String reason) {
        Verification.Satisfies result = satisfies(false, false, importer, pkg);
        assertThat(result.isSatisfies()).isFalse();
        assertThat(result.getDetailedReason()).isEqualTo(reason);
    }

    @Test
    void satisfiesPackageManifest() {
        satisfied("{'dependencies':{'foo':'1.0.0'},'specifiers':{'foo':'^1.0.0'}}",
          "'dependencies':{'foo':'^1.0.0'}");
        satisfied("{'dependencies':{'foo':'1.0.0'},'devDependencies':{},'specifiers':{'foo':'^1.0.0'}}",
          "'dependencies':{'foo':'^1.0.0'}");
        satisfied("{'devDependencies':{'foo':'1.0.0'},'specifiers':{'foo':'^1.0.0'}}",
          "'devDependencies':{'foo':'^1.0.0'}");
        satisfied("{'optionalDependencies':{'foo':'1.0.0'},'specifiers':{'foo':'^1.0.0'}}",
          "'optionalDependencies':{'foo':'^1.0.0'}");
        unsatisfied("{'dependencies':{'foo':'1.0.0'},'specifiers':{'foo':'^1.0.0'}}",
          "'optionalDependencies':{'foo':'^1.0.0'}",
          "\"optionalDependencies\" in the lockfile ({}) doesn't match the same field in package.json " +
          "({\"foo\":\"^1.0.0\"})");
        unsatisfied("{'dependencies':{'foo':'1.0.0'},'specifiers':{'foo':'^1.0.0'}}",
          "'dependencies':{'foo':'^1.1.0'}",
          "specifiers in the lockfile don't match specifiers in package.json:\n" +
          "* 1 dependencies are mismatched:\n  - foo (lockfile: ^1.0.0, manifest: ^1.1.0)\n");
        unsatisfied("{'dependencies':{'foo':'1.0.0'},'specifiers':{'foo':'^1.0.0'}}",
          "'dependencies':{'foo':'^1.0.0','bar':'2.0.0'}",
          "specifiers in the lockfile don't match specifiers in package.json:\n" +
          "* 1 dependencies were added: bar@2.0.0\n");
        unsatisfied("{'dependencies':{'foo':'1.0.0'},'specifiers':{'foo':'^1.0.0','bar':'2.0.0'}}",
          "'dependencies':{'foo':'^1.0.0','bar':'2.0.0'}",
          "\"dependencies\" in the lockfile ({\"foo\":\"1.0.0\"}) doesn't match the same field in package.json " +
          "({\"foo\":\"^1.0.0\",\"bar\":\"2.0.0\"})");
        satisfied("{'dependencies':{'foo':'1.0.0'},'optionalDependencies':{'bar':'2.0.0'}," +
                  "'specifiers':{'bar':'2.0.0','foo':'^1.0.0'}}",
          "'dependencies':{'bar':'2.0.0','foo':'^1.0.0'},'optionalDependencies':{'bar':'2.0.0'}");
        unsatisfied("{'dependencies':{'bar':'2.0.0','qar':'1.0.0'},'specifiers':{'bar':'2.0.0','qar':'^1.0.0'}}",
          "'dependencies':{'bar':'2.0.0'}",
          "specifiers in the lockfile don't match specifiers in package.json:\n" +
          "* 1 dependencies were removed: qar@^1.0.0\n");
        unsatisfied("{'dependencies':{'bar':'2.0.0','qar':'1.0.0'},'specifiers':{'bar':'2.0.0'}}",
          "'dependencies':{'bar':'2.0.0'}",
          "\"dependencies\" in the lockfile ({\"bar\":\"2.0.0\",\"qar\":\"1.0.0\"}) doesn't match the same field in " +
          "package.json ({\"bar\":\"2.0.0\"})");
        satisfied("{'dependencies':{'foo':'1.0.0','linked':'link:../linked'},'specifiers':{'foo':'^1.0.0'}}",
          "'dependencies':{'foo':'^1.0.0'}");
        unsatisfied(null, "'dependencies':{'foo':'^1.0.0'}", "no importer");
        satisfied("{'dependencies':{'foo':'1.0.0'},'specifiers':{'foo':'1.0.0'}}",
          "'dependencies':{'foo':'1.0.0'},'devDependencies':{'foo':'1.0.0'}");
        satisfied("{'dependencies':{'foo':'1.0.0'},'specifiers':{'foo':'1.0.0'}}",
          "'dependencies':{'foo':'1.0.0'},'devDependencies':{'foo':'1.0.0'},'dependenciesMeta':{}");
        satisfied(true, false, "{'dependencies':{'foo':'1.0.0','bar':'1.0.0'}," +
                               "'specifiers':{'foo':'1.0.0','bar':'^1.0.0'}}",
          "'dependencies':{'foo':'1.0.0'},'peerDependencies':{'bar':'^1.0.0'}");
        satisfied(true, false, "{'dependencies':{'qar':'1.0.0'},'optionalDependencies':{'bar':'1.0.0'}," +
                               "'devDependencies':{'foo':'1.0.0'}," +
                               "'specifiers':{'foo':'1.0.0','bar':'1.0.0','qar':'1.0.0'}}",
          "'dependencies':{'qar':'1.0.0'},'optionalDependencies':{'bar':'1.0.0'}," +
          "'devDependencies':{'foo':'1.0.0'},'peerDependencies':{'foo':'^1.0.0','bar':'^1.0.0','qar':'^1.0.0'}");
        satisfied("{'dependencies':{'foo':'1.0.0'},'specifiers':{'foo':'1.0.0'},'publishDirectory':'dist'}",
          "'dependencies':{'foo':'1.0.0'},'publishConfig':{'directory':'dist'}");
        unsatisfied("{'dependencies':{'foo':'1.0.0'},'specifiers':{'foo':'1.0.0'},'publishDirectory':'dist'}",
          "'dependencies':{'foo':'1.0.0'},'publishConfig':{'directory':'lib'}",
          "\"publishDirectory\" in the lockfile (dist) doesn't match \"publishConfig.directory\" in package.json " +
          "(lib)");
        satisfied(false, true, "{'dependencies':{'foo':'1.0.0'},'specifiers':{'foo':'1.0.0'}}",
          "'dependencies':{'foo':'1.0.0','bar':'link:../bar'}");
        Verification.Satisfies broken = Verification.satisfiesPackageManifest(false, false,
          lockfile("{'importers':{'.':{'dependencies':{'@apollo/client':'3.13.8(@types/react@18.3.23)" +
                   "(graphql@15.8.0)(react-dom@17.0.2(react@17.0.2))(react@17.0.2)" +
                   "(subscriptions-transport-ws@0.11.0(graphql@15.8.0))'}," +
                   "'specifiers':{'@apollo/client':'3.3.7'}}}}").getImporters().get("."),
          obj("{'dependencies':{'@apollo/client':'3.3.7'}}"));
        assertThat(broken.isSatisfies()).isFalse();
        assertThat(broken.getDetailedReason())
          .isEqualTo("The importer resolution is broken at dependency \"@apollo/client\": version \"3.13.8\" " +
                     "doesn't satisfy range \"3.3.7\"");
    }

    @Test
    void diffFlatRecords() {
        Verification.Diff diff = Verification.diffFlatRecords(strings("{'is-positive':'1.0.0','is-negative':'2.0.0'}"),
          strings("{'is-negative':'2.1.0','is-odd':'1.0.0'}"));
        assertThat(diff.getAdded()).containsExactly(new String[]{"is-odd", "1.0.0"});
        assertThat(diff.getRemoved()).containsExactly(new String[]{"is-positive", "1.0.0"});
        assertThat(diff.getModified()).containsExactly(new String[]{"is-negative", "2.0.0", "2.1.0"});
    }

    private static final String FOO_MANIFEST = "{'name':'foo','version':'1.0.0'}";

    private static Verification.Project project(String id, String manifest) {
        return new Verification.Project(id, id, obj(manifest));
    }

    private static Map<String, Map<String, Verification.Project>> workspacePackages(Verification.Project... projects) {
        Map<String, Map<String, Verification.Project>> packages = new LinkedHashMap<>();
        for (Verification.Project project : projects) {
            packages.computeIfAbsent(Js.string(project.getManifest().get("name")), n -> new LinkedHashMap<>())
              .put(Js.string(project.getManifest().get("version")), project);
        }
        return packages;
    }

    private static final Map<String, Map<String, Verification.Project>> WORKSPACE_PACKAGES =
      workspacePackages(project("foo", FOO_MANIFEST));

    private static boolean allProjectsAreUpToDate(List<Verification.Project> projects, boolean linkWorkspacePackages,
                                                  String wantedLockfile,
                                                  Map<String, Map<String, Verification.Project>> workspacePackages,
                                                  Map<String, String> files) {
        return Verification.allProjectsAreUpToDate(projects, new LinkedHashMap<>(), false, false,
          linkWorkspacePackages, lockfile(wantedLockfile), workspacePackages, files, "");
    }

    private static boolean allProjectsAreUpToDate(List<Verification.Project> projects, String wantedLockfile) {
        return allProjectsAreUpToDate(projects, true, wantedLockfile, WORKSPACE_PACKAGES, Collections.emptyMap());
    }

    private static List<Verification.Project> barAndFoo(String barManifest) {
        List<Verification.Project> projects = new ArrayList<>();
        projects.add(project("bar", barManifest));
        projects.add(project("foo", FOO_MANIFEST));
        return projects;
    }

    @Test
    void worksWithPackagesLinkedThroughTheWorkspaceProtocolUsingRelativePath() {
        assertThat(allProjectsAreUpToDate(barAndFoo("{'dependencies':{'foo':'workspace:../foo'}}"),
          "{'importers':{'bar':{'dependencies':{'foo':'link:../foo'},'specifiers':{'foo':'workspace:../foo'}}," +
          "'foo':{'specifiers':{}}},'lockfileVersion':'9.0'}")).isTrue();
    }

    @Test
    void worksWithAliasedLocalDependencies() {
        assertThat(allProjectsAreUpToDate(barAndFoo("{'dependencies':{'alias':'npm:foo'}}"),
          "{'importers':{'bar':{'dependencies':{'alias':'link:../foo'},'specifiers':{'alias':'npm:foo'}}," +
          "'foo':{'specifiers':{}}},'lockfileVersion':'9.0'}")).isTrue();
    }

    @Test
    void worksWithAliasedLocalDependenciesThatSpecifyVersions() {
        assertThat(allProjectsAreUpToDate(barAndFoo("{'dependencies':{'alias':'npm:foo@1'}}"),
          "{'importers':{'bar':{'dependencies':{'alias':'link:../foo'},'specifiers':{'alias':'npm:foo@1'}}," +
          "'foo':{'specifiers':{}}},'lockfileVersion':'9.0'}")).isTrue();
    }

    @Test
    void returnsFalseIfTheAliasedDependencyVersionIsOutOfDate() {
        assertThat(allProjectsAreUpToDate(barAndFoo("{'dependencies':{'alias':'npm:foo@0'}}"),
          "{'importers':{'bar':{'dependencies':{'alias':'link:../foo'},'specifiers':{'alias':'npm:foo@0'}}," +
          "'foo':{'specifiers':{}}},'lockfileVersion':'9.0'}")).isFalse();
    }

    @Test
    void useLinkAndRegistryVersionIfLinkWorkspacePackagesIsFalse() {
        List<Verification.Project> projects = new ArrayList<>();
        projects.add(project("bar",
          "{'dependencies':{'foo':'workspace:*','foo2':'workspace:~','foo3':'workspace:^'}}"));
        projects.add(project("bar2", "{'dependencies':{'foo':'1.0.0'}}"));
        projects.add(project("foo", FOO_MANIFEST));
        projects.add(project("foo2", "{'name':'foo2','version':'1.0.0'}"));
        projects.add(project("foo3", "{'name':'foo3','version':'1.0.0'}"));
        assertThat(allProjectsAreUpToDate(projects, false,
          "{'importers':{'bar':{'dependencies':{'foo':'link:../foo','foo2':'link:../foo2','foo3':'link:../foo3'}," +
          "'specifiers':{'foo':'workspace:*','foo2':'workspace:~','foo3':'workspace:^'}}," +
          "'bar2':{'dependencies':{'foo':'1.0.0'},'specifiers':{'foo':'1.0.0'}}," +
          "'foo':{'specifiers':{}},'foo2':{'specifiers':{}},'foo3':{'specifiers':{}}},'lockfileVersion':'9.0'}",
          WORKSPACE_PACKAGES, Collections.emptyMap())).isTrue();
    }

    @Test
    void returnsFalseIfDependenciesMetaDiffers() {
        assertThat(allProjectsAreUpToDate(barAndFoo("{'dependencies':{'foo':'workspace:../foo'}," +
                                                    "'dependenciesMeta':{'foo':{'injected':true}}}"),
          "{'importers':{'bar':{'dependencies':{'foo':'link:../foo'},'specifiers':{'foo':'workspace:../foo'}}," +
          "'foo':{'specifiers':{}}},'lockfileVersion':'9.0'}")).isFalse();
    }

    @Test
    void returnsTrueIfDependenciesMetaMatches() {
        assertThat(allProjectsAreUpToDate(barAndFoo("{'dependencies':{'foo':'workspace:../foo'}," +
                                                    "'dependenciesMeta':{'foo':{'injected':true}}}"),
          "{'importers':{'bar':{'dependencies':{'foo':'link:../foo'},'dependenciesMeta':{'foo':{'injected':true}}," +
          "'specifiers':{'foo':'workspace:../foo'}},'foo':{'specifiers':{}}},'lockfileVersion':'9.0'}")).isTrue();
    }

    private static final String LOCAL_FILE_LOCKFILE =
      "{'importers':{'bar':{'dependencies':{'local':'file:./local-dir'},'specifiers':{'local':'file:./local-dir'}}," +
      "'foo':{'specifiers':{}}},'packages':{'local@file:./local-dir':{'resolution':{'directory':'./local-dir'," +
      "'type':'directory'},'version':'1.0.0','dependencies':{'is-positive':'2.0.0'},'dev':false}}," +
      "'lockfileVersion':'9.0'}";

    private static boolean localFileDependencyUpToDate(String localDirDependencies) {
        Map<String, String> files = Collections.singletonMap("local-dir/package.json",
          ("{'name':'local-dir','version':'1.0.0','dependencies':" + localDirDependencies + "}").replace('\'', '"'));
        return allProjectsAreUpToDate(barAndFoo("{'dependencies':{'local':'file:./local-dir'}}"), true,
          LOCAL_FILE_LOCKFILE, WORKSPACE_PACKAGES, files);
    }

    @Test
    void localFileDependencyReturnsTrueIfLocalFileNotChanged() {
        assertThat(localFileDependencyUpToDate("{'is-positive':'2.0.0'}")).isTrue();
    }

    @Test
    void localFileDependencyReturnsFalseIfAddNewDependencyToLocalFile() {
        assertThat(localFileDependencyUpToDate("{'is-positive':'2.0.0','is-odd':'1.0.0'}")).isFalse();
    }

    @Test
    void localFileDependencyReturnsFalseIfUpdateDependencyInLocalFile() {
        assertThat(localFileDependencyUpToDate("{'is-positive':'3.0.0'}")).isFalse();
    }

    @Test
    void localFileDependencyReturnsFalseIfRemoveDependencyInLocalFile() {
        assertThat(localFileDependencyUpToDate("{}")).isFalse();
    }

    private static final String LOCAL_DIR_PACKAGES = localDirSnapshot("'dependencies':{'is-positive':'2.0.0'}") +
      ",'is-positive@2.0.0':{'resolution':{'integrity':'sha512-AAAA'}}";

    private static String localDirSnapshot(String fields) {
        return "'local@file:./local-dir':{'resolution':{'directory':'./local-dir','type':'directory'}," +
               "'version':'1.0.0'," + fields + ",'dev':false}";
    }

    private static boolean localDirUpToDate(String release, String localDirFields) {
        return localDirUpToDate(release, localDirFields, LOCAL_DIR_PACKAGES, "{}", "", null);
    }

    private static boolean localDirUpToDate(String release, String localDirFields, String packages) {
        return localDirUpToDate(release, localDirFields, packages, "{}", "", null);
    }

    @SuppressWarnings("unchecked")
    private static boolean localDirUpToDate(String release, String localDirFields, String packages, String catalogs,
                                            String lockfileCatalogs, @Nullable ReadPackageHook readPackageHook) {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("local-dir/package.json",
          ("{'name':'local-dir','version':'1.0.0'," + localDirFields + "}").replace('\'', '"'));
        files.put("other-dir/package.json", "{\"name\":\"other\",\"version\":\"1.0.0\"}");
        return Verification.allProjectsAreUpToDate(barAndFoo("{'dependencies':{'local':'file:./local-dir'}}"),
          (Map<String, @Nullable Map<String, @Nullable Object>>) (Map<?, ?>) obj(catalogs), false, false, true,
          lockfile("{'importers':{'bar':{'dependencies':{'local':'file:./local-dir'}," +
                   "'specifiers':{'local':'file:./local-dir'}},'foo':{'specifiers':{}}},'packages':{" + packages + "}" +
                   lockfileCatalogs + ",'lockfileVersion':'9.0'}"),
          WORKSPACE_PACKAGES, files, "", null, readPackageHook,
          RegistryKeys.defaults(PnpmRelease.of(release)));
    }

    @Test
    void localFileDependencyIsCheckedByTheResolversRulesFrom11287() {
        assertThat(localDirUpToDate("11.28.7", "'dependencies':{'is-positive':'2.0.0'}")).isTrue();
        assertThat(localDirUpToDate("11.28.7", "'dependencies':{'is-positive':'2.0.0','is-odd':'1.0.0'}")).isFalse();
        assertThat(localDirUpToDate("11.28.7", "'dependencies':{'is-positive':'3.0.0'}")).isFalse();
        assertThat(localDirUpToDate("11.28.7", "'dependencies':{}")).isFalse();
        assertThat(localDirUpToDate("11.28.7", "'dependencies':{'is-positive':'^2.0.0'}")).isTrue();
    }

    @Test
    void localFileDependencyIsReadAfterTheReadPackageHookFrom11287() {
        ReadPackageHook hook = ReadPackageHook.of(manifest -> {
            manifest.put("dependencies", obj("{'is-positive':'2.0.0'}"));
            return manifest;
        });
        String fields = "'dependencies':{'is-positive':'3.0.0'}";
        assertThat(localDirUpToDate("11.28.7", fields, LOCAL_DIR_PACKAGES, "{}", "", hook)).isTrue();
        assertThat(localDirUpToDate("11.28.6", fields, LOCAL_DIR_PACKAGES, "{}", "", hook)).isFalse();
    }

    @Test
    void localFileDependencyResolvesACatalogDependencyFrom11287() {
        String fields = "'dependencies':{'is-positive':'catalog:'}";
        assertThat(localDirUpToDate("11.28.7", fields, LOCAL_DIR_PACKAGES, "{'default':{'is-positive':'2.0.0'}}",
          ",'catalogs':{'default':{'is-positive':{'specifier':'2.0.0','version':'2.0.0'}}}", null)).isTrue();
        assertThat(localDirUpToDate("11.28.7", fields, LOCAL_DIR_PACKAGES, "{'default':{'is-positive':'3.0.0'}}",
          ",'catalogs':{'default':{'is-positive':{'specifier':'3.0.0','version':'3.0.0'}}}", null)).isFalse();
        assertThat(localDirUpToDate("11.28.6", fields, LOCAL_DIR_PACKAGES, "{'default':{'is-positive':'2.0.0'}}",
          ",'catalogs':{'default':{'is-positive':{'specifier':'2.0.0','version':'2.0.0'}}}", null)).isFalse();
    }

    @Test
    void localFileDependencyAcceptsAPeerThatIsAlsoItsDependencyFrom11287() {
        String fields = "'dependencies':{'is-positive':'2.0.0'},'peerDependencies':{'is-positive':'^2.0.0'}";
        String recordingThePeer = localDirSnapshot("'dependencies':{'is-positive':'2.0.0'}," +
                                                   "'peerDependencies':{'is-positive':'^2.0.0'}") +
                                  ",'is-positive@2.0.0':{'resolution':{'integrity':'sha512-AAAA'}}";
        assertThat(localDirUpToDate("11.28.7", fields, recordingThePeer)).isTrue();
        assertThat(localDirUpToDate("11.28.7", fields, LOCAL_DIR_PACKAGES)).isTrue();
        assertThat(localDirUpToDate("11.28.7", fields, recordingThePeer.replace("'^2.0.0'", "'^3.0.0'"))).isFalse();
        assertThat(localDirUpToDate("11.28.6", fields, recordingThePeer)).isFalse();
    }

    @Test
    void localFileDependencyAcceptsAnAliasedFileChildFrom11287() {
        String fields = "'dependencies':{'renamed':'file:../other-dir'}";
        String other = ",'other@file:other-dir':{'resolution':{'directory':'other-dir','type':'directory'}}";
        String aliased = localDirSnapshot("'dependencies':{'renamed':'other@file:other-dir'}") + other;
        assertThat(localDirUpToDate("11.28.7", fields, aliased)).isTrue();
        assertThat(localDirUpToDate("11.28.7", fields,
          localDirSnapshot("'dependencies':{'renamed':'other@file:local-dir'}") + other)).isFalse();
        assertThat(localDirUpToDate("11.28.6", fields, aliased)).isFalse();
    }

    @Test
    void theDirectoryThatPnpmDeployWroteIsNotCheckedFrom11287() {
        Map<String, String> files = Collections.singletonMap("local-dir/package.json",
          "{\"name\":\"local\",\"version\":\"1.0.0\",\"dependencies\":{\"is-positive\":\"catalog:\"}}");
        for (String ref : new String[]{"local@file:///deploy/local-dir", "local@file:local-dir"}) {
            for (String release : new String[]{"11.28.6", "11.28.7"}) {
                assertThat(Verification.allProjectsAreUpToDate(barAndFoo("{'dependencies':{'local':'" + ref + "'}}"),
                  Collections.emptyMap(), false, false, true,
                  lockfile("{'importers':{'bar':{'dependencies':{'local':'" + ref + "'},'specifiers':{'local':'" + ref +
                           "'}},'foo':{'specifiers':{}}},'packages':{'" + ref + "':{'resolution':{'directory':" +
                           "'local-dir','type':'directory'},'dependencies':{'is-positive':'2.0.0'}}," +
                           "'is-positive@2.0.0':{'resolution':{'integrity':'sha512-AAAA'}}},'lockfileVersion':'9.0'}"),
                  WORKSPACE_PACKAGES, files, "", null, null, RegistryKeys.defaults(PnpmRelease.of(release))))
                  .as(ref + " " + release)
                  .isEqualTo("11.28.7".equals(release) && ref.contains("///"));
            }
        }
    }

    private static final String CATALOG_PEER = "'peerDependencies':{'is-positive':'catalog:'}";

    private static boolean catalogPeerUpToDate(String release, String localDirFields, String catalogEntry,
                                               String lockedPeer, boolean parentDeclaresPeer, boolean autoInstallPeers,
                                               boolean recordsPeer) {
        String parentDeps = parentDeclaresPeer ? ",'is-positive':'2.0.0'" : "";
        Map<String, String> files = Collections.singletonMap("local-dir/package.json",
          ("{'name':'local-dir','version':'1.0.0'," + localDirFields + "}").replace('\'', '"'));
        Map<String, @Nullable Map<String, @Nullable Object>> catalogs = new LinkedHashMap<>();
        catalogs.put("default", obj("{'is-positive':'" + catalogEntry + "'}"));
        return Verification.allProjectsAreUpToDate(
          barAndFoo("{'dependencies':{'local':'file:./local-dir'" + parentDeps + "}}"), catalogs, autoInstallPeers,
          false, true,
          lockfile("{'importers':{'bar':{'dependencies':{'local':'file:./local-dir'" + parentDeps + "}," +
                   "'specifiers':{'local':'file:./local-dir'" + parentDeps + "}},'foo':{'specifiers':{}}}," +
                   "'packages':{" +
                   localDirSnapshot("'dependencies':{'is-positive':'" + lockedPeer + "'}" +
                                    (recordsPeer ? "," + CATALOG_PEER : "")) +
                   ",'is-positive@2.0.0':{'resolution':{'integrity':'sha512-AAAA'}}},'lockfileVersion':'9.0'}"),
          WORKSPACE_PACKAGES, files, "", null, null, RegistryKeys.defaults(PnpmRelease.of(release)));
    }

    private static boolean catalogPeerUpToDate(String catalogEntry, String lockedPeer) {
        return catalogPeerUpToDate("11.28.13", CATALOG_PEER, catalogEntry, lockedPeer, false, false, true);
    }

    @Test
    void localFileDependencyDetectsWhenACatalogRangeRejectsTheLockedPeerFrom112813() {
        assertThat(catalogPeerUpToDate("^2.0.0", "2.0.0")).isTrue();
        assertThat(catalogPeerUpToDate("^3.0.0", "2.0.0")).isFalse();
        assertThat(catalogPeerUpToDate("npm:is-positive@^3.0.0", "2.0.0")).isFalse();
        assertThat(catalogPeerUpToDate("11.28.12", CATALOG_PEER, "^3.0.0", "2.0.0", false, false, true)).isTrue();
    }

    @Test
    void localFileDependencyDetectsWhenACatalogEntryTargetsAnotherPackageFrom112813() {
        assertThat(catalogPeerUpToDate("npm:is-negative@^2.0.0", "is-negative@2.0.0")).isTrue();
        assertThat(catalogPeerUpToDate("npm:is-negative@^2.0.0", "2.0.0")).isFalse();
    }

    @Test
    void localFileDependencyAcceptsAPrereleasePeerThatTheCatalogRangeIncludes() {
        assertThat(catalogPeerUpToDate(">=2", "2.1.0-rc.0")).isTrue();
    }

    @Test
    void localFileDependencyAcceptsACatalogPeerThatAParentProvidesOutsideTheRange() {
        assertThat(catalogPeerUpToDate("11.28.13", CATALOG_PEER, "^3.0.0", "2.0.0", true, false, true)).isTrue();
    }

    @Test
    void localFileDependencyChecksACatalogPeerThatIsAlsoADependencyOnlyWhereItShadowsItFrom112813() {
        String fields = "'dependencies':{'is-positive':'2.0.0'}," + CATALOG_PEER;
        assertThat(catalogPeerUpToDate("11.28.13", fields, "^3.0.0", "2.0.0", false, false, true)).isTrue();
        assertThat(catalogPeerUpToDate("11.28.13", fields, "^2.0.0", "2.0.0", false, true, true)).isTrue();
        assertThat(catalogPeerUpToDate("11.28.13", fields, "^3.0.0", "2.0.0", false, true, true)).isFalse();
        assertThat(catalogPeerUpToDate("11.28.13", fields, "^2.0.0", "2.0.0", false, true, false)).isTrue();
        assertThat(catalogPeerUpToDate("11.28.13", fields, "^3.0.0", "2.0.0", false, true, false)).isFalse();
    }

    @Test
    void localFileDependencyAcceptsALinkToABareDirectoryPathButNotToABareTarballPathFrom112813() {
        String directory = "'dependencies':{'other':'../other-dir'}";
        String link = localDirSnapshot("'dependencies':{'other':'link:other-dir'}");
        assertThat(localDirUpToDate("11.28.13", directory, link)).isTrue();
        assertThat(localDirUpToDate("11.28.12", directory, link)).isFalse();
        assertThat(localDirUpToDate("11.28.13", "'dependencies':{'other':'../other.tgz'}",
          localDirSnapshot("'dependencies':{'other':'link:other.tgz'}"))).isFalse();
    }

    @Test
    void localFileDependencyAcceptsATarballChildThatIsNotInjected() {
        assertThat(localDirUpToDate("11.29.0", "'dependencies':{'other':'../other.tgz'}",
          localDirSnapshot("'dependencies':{'other':'file:other.tgz'}") +
          ",'other@file:other.tgz':{'resolution':{'tarball':'file:other.tgz'},'version':'1.0.0'}")).isTrue();
    }

    @Test
    void returnsTrueIfWorkspaceDependencysVersionTypeIsTag() {
        assertThat(allProjectsAreUpToDate(barAndFoo("{'dependencies':{'foo':'unpublished-tag'}}"),
          "{'importers':{'bar':{'dependencies':{'foo':'link:../foo'},'specifiers':{'foo':'unpublished-tag'}}," +
          "'foo':{'specifiers':{}}},'lockfileVersion':'9.0'}")).isTrue();
    }

    private static final String IMPORTER_MISSING_LOCKFILE =
      "{'importers':{'bar':{'dependencies':{'is-even':'1.0.0'},'specifiers':{'is-even':'1.0.0'}}}," +
      "'lockfileVersion':'9.0'}";

    @Test
    void returnsFalseIfOneOfTheImportersIsNotPresentInTheLockfile() {
        Verification.Project foo = project("foo", "{'name':'foo','version':'1.0.0'," +
                                                  "'dependencies':{'is-odd':'1.0.0'}}");
        Verification.Project bar = project("bar", "{'name':'bar','version':'1.0.0'," +
                                                  "'dependencies':{'is-even':'1.0.0'}}");
        List<Verification.Project> projects = new ArrayList<>();
        projects.add(bar);
        projects.add(foo);
        assertThat(allProjectsAreUpToDate(projects, true, IMPORTER_MISSING_LOCKFILE, workspacePackages(foo, bar),
          Collections.emptyMap())).isFalse();
    }

    @Test
    void returnsTrueIfOneOfTheImportersIsNotPresentInTheLockfileButTheImporterHasNoDependencies() {
        Verification.Project foo = project("foo", "{'name':'foo','version':'1.0.0'}");
        Verification.Project bar = project("bar", "{'name':'bar','version':'1.0.0'," +
                                                  "'dependencies':{'is-even':'1.0.0'}}");
        List<Verification.Project> projects = new ArrayList<>();
        projects.add(bar);
        projects.add(foo);
        assertThat(allProjectsAreUpToDate(projects, true, IMPORTER_MISSING_LOCKFILE, workspacePackages(foo, bar),
          Collections.emptyMap())).isTrue();
    }

    @Test
    void returnsTrueForInjectedSelfReferencingFileDependencyResolvedAsLink() {
        List<Verification.Project> projects = Collections.singletonList(project("can-link",
          "{'name':'can-link','version':'2.0.0','dependenciesMeta':{'can-link':{'injected':true}}," +
          "'devDependencies':{'can-link':'file:'}}"));
        assertThat(allProjectsAreUpToDate(projects, false,
          "{'importers':{'can-link':{'dependenciesMeta':{'can-link':{'injected':true}}," +
          "'devDependencies':{'can-link':'link:'},'specifiers':{'can-link':'file:'}}},'lockfileVersion':'9.0'}",
          new LinkedHashMap<>(), Collections.emptyMap())).isTrue();
    }

    @Test
    void returnsFalseIfTheLockfileIsBrokenTheResolvedVersionsDoNotSatisfyTheRanges() {
        List<Verification.Project> projects = Collections.singletonList(project(".",
          "{'dependencies':{'@apollo/client':'3.3.7'}}"));
        assertThat(allProjectsAreUpToDate(projects,
          "{'importers':{'.':{'dependencies':{'@apollo/client':'3.13.8(@types/react@18.3.23)(graphql@15.8.0)" +
          "(react-dom@17.0.2(react@17.0.2))(react@17.0.2)(subscriptions-transport-ws@0.11.0(graphql@15.8.0))'}," +
          "'specifiers':{'@apollo/client':'3.3.7'}}},'lockfileVersion':'9.0'}")).isFalse();
    }
}
