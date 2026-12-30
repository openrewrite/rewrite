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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.json;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.lockfile;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.objectForm;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.sortedJson;

/**
 * lockfile/merger/test/index.ts of pnpm 11.2.2.
 */
class LockfileMergerTest {

    private static final String INTEGRITY = "sha512-aBVzCAzfyApU0gg36QgCpJixGtYwuQ4djrn11J+DTB5vE4OmBPuZiul" +
                                            "gTCA9ByULgVAyNV2CTpjjvZmxzukSLw==";

    private static String simple(String dependencies, String packages) {
        return "{'importers':{'.':{'dependencies':" + dependencies + ",'specifiers':{'foo':'1.0.0'}}}," +
               "'lockfileVersion':'5.2','packages':" + packages + "}";
    }

    private static final String SIMPLE_PACKAGES = "{'/foo@1.0.0':{'resolution':{'integrity':'" + INTEGRITY + "'}}}";

    @Test
    void picksTheNewerVersionWhenDependenciesDifferInsideImporter() {
        LockfileObject merged = LockfileMerger.mergeLockfileChanges(
          lockfile(simple("{'foo':'1.2.0','bar':'3.0.0(qar@1.0.0)','zoo':'4.0.0(qar@1.0.0)'}", SIMPLE_PACKAGES)),
          lockfile(simple("{'foo':'1.1.0','bar':'4.0.0(qar@1.0.0)','zoo':'3.0.0(qar@1.0.0)'}", SIMPLE_PACKAGES)));
        assertThat(merged.getImporters().get(".").getDependencies())
          .containsEntry("foo", "1.2.0")
          .containsEntry("bar", "4.0.0(qar@1.0.0)")
          .containsEntry("zoo", "4.0.0(qar@1.0.0)");
    }

    @Test
    void picksTheNewerVersionWhenDependenciesDifferInsidePackage() {
        String ours = "{'importers':{'.':{'dependencies':{'a':'1.0.0'},'specifiers':{}}},'lockfileVersion':'5.2'," +
                      "'packages':{'/a@1.0.0':{'dependencies':{'linked':'link:../1','foo':'1.2.0'," +
                      "'bar':'3.0.0(qar@1.0.0)','zoo':'4.0.0(qar@1.0.0)','qar':'1.0.0'}," +
                      "'resolution':{'integrity':''}}," +
                      "'/foo@1.0.0':{'resolution':{'integrity':''}}," +
                      "'/bar@3.0.0(qar@1.0.0)':{'dependencies':{'qar':'1.0.0'},'resolution':{'integrity':''}}," +
                      "'/zoo@4.0.0(qar@1.0.0)':{'dependencies':{'qar':'1.0.0'},'resolution':{'integrity':''}}," +
                      "'/foo@1.2.0':{'resolution':{'integrity':''}},'/qar@1.0.0':{'resolution':{'integrity':''}}}}";
        String theirs = "{'importers':{'.':{'dependencies':{'a':'1.0.0'},'specifiers':{}}},'lockfileVersion':'5.2'," +
                        "'packages':{'/a@1.0.0':{'dependencies':{'linked':'link:../1','foo':'1.1.0'," +
                        "'bar':'4.0.0(qar@1.0.0)','zoo':'3.0.0(qar@1.0.0)','qar':'1.0.0'}," +
                        "'resolution':{'integrity':''}}," +
                        "'/foo@1.0.0':{'resolution':{'integrity':''}}," +
                        "'/bar@4.0.0(qar@1.0.0)':{'dependencies':{'qar':'1.0.0'},'resolution':{'integrity':''}}," +
                        "'/zoo@3.0.0(qar@1.0.0)':{'dependencies':{'qar':'1.0.0'},'resolution':{'integrity':''}}," +
                        "'/foo@1.1.0':{'resolution':{'integrity':''}},'/qar@1.0.0':{'resolution':{'integrity':''}}}}";
        LockfileObject merged = LockfileMerger.mergeLockfileChanges(lockfile(ours), lockfile(theirs));
        assertThat(merged.getPackages().get("/a@1.0.0").getDependencies())
          .containsEntry("linked", "link:../1")
          .containsEntry("foo", "1.2.0")
          .containsEntry("bar", "4.0.0(qar@1.0.0)")
          .containsEntry("zoo", "4.0.0(qar@1.0.0)");
        List<String> keys = new ArrayList<>(merged.getPackages().keySet());
        Collections.sort(keys);
        assertThat(keys).containsExactly("/a@1.0.0", "/bar@3.0.0(qar@1.0.0)", "/bar@4.0.0(qar@1.0.0)", "/foo@1.0.0",
          "/foo@1.1.0", "/foo@1.2.0", "/qar@1.0.0", "/zoo@3.0.0(qar@1.0.0)", "/zoo@4.0.0(qar@1.0.0)");
    }

    @Test
    void prefersOurLockfileResolutionsWhenItHasNewerPackages() {
        String ours = "{'/foo@1.0.0':{'dependencies':{'bar':'1.0.0'}," +
                      "'resolution':{'integrity':'" + INTEGRITY + "'}}," +
                      "'/bar@1.0.0':{'resolution':{'integrity':'" + INTEGRITY + "'}}}";
        String theirs = "{'/foo@1.0.0':{'dependencies':{'bar':'1.1.0'}," +
                        "'resolution':{'integrity':'" + INTEGRITY + "'}}," +
                        "'/bar@1.1.0':{'dependencies':{'qar':'1.0.0'}," +
                        "'resolution':{'integrity':'" + INTEGRITY + "'}}," +
                        "'/qar@1.0.0':{'resolution':{'integrity':'" + INTEGRITY + "'}}}";
        LockfileObject merged = LockfileMerger.mergeLockfileChanges(lockfile(simple("{'foo':'1.0.0'}", ours)),
          lockfile(simple("{'foo':'1.0.0'}", theirs)));
        assertThat(objectForm(merged)).isEqualTo(sortedJson(simple("{'foo':'1.0.0'}",
          "{'/foo@1.0.0':{'dependencies':{'bar':'1.1.0'},'resolution':{'integrity':'" + INTEGRITY + "'}}," +
          "'/bar@1.0.0':{'resolution':{'integrity':'" + INTEGRITY + "'}}," +
          "'/bar@1.1.0':{'dependencies':{'qar':'1.0.0'},'resolution':{'integrity':'" + INTEGRITY + "'}}," +
          "'/qar@1.0.0':{'resolution':{'integrity':'" + INTEGRITY + "'}}}")));
    }

    @Test
    void doesNotCrashWhenMergingNonSemverVersions() {
        String base = "{'importers':{'.':{'dependencies':{'a':'1.0.0'},'specifiers':{}}},'lockfileVersion':'5.2'," +
                      "'packages':{'/a@1.0.0':{'dependencies':{'linked':'link:../pkg1'}," +
                      "'resolution':{'integrity':''}}}}";
        LockfileObject merged = LockfileMerger.mergeLockfileChanges(lockfile(base),
          lockfile(base.replace("link:../pkg1", "link:../pkg2")));
        assertThat(merged.getPackages().get("/a@1.0.0").getDependencies()).containsEntry("linked", "link:../pkg2");
    }

    // the simple lock with the given top-level fields beside its own
    private static LockfileObject simpleWith(String fields) {
        String simple = simple("{'foo':'1.0.0'}", SIMPLE_PACKAGES);
        return lockfile(simple.substring(0, simple.length() - 1) + "," + fields + "}");
    }

    /**
     * lockfile/merger/test/index.ts of 11.28.0 (pnpm/pnpm#15488).
     */
    @Test
    void preservesAndMergesTheConfigFieldsFrom11280() {
        LockfileObject merged = LockfileMerger.mergeLockfileChanges(
          simpleWith("'overrides':{'foo':'1.0.0','bar':'2.0.0'},'neverBuiltDependencies':['fsevents']," +
                     "'onlyBuiltDependencies':['esbuild'],'patchedDependencies':{'foo@1.0.0':'hash-ours'," +
                     "'baz@3.0.0':'hash-baz'},'packageExtensionsChecksum':'checksum-ours','settings':{" +
                     "'autoInstallPeers':true,'excludeLinksFromLockfile':false,'dedupePeers':true},'catalogs':{" +
                     "'default':{'react':{'specifier':'^18.0.0','version':'18.2.0'},'lodash':{" +
                     "'specifier':'^4.17.20','version':'4.17.21'}}},'time':{'foo':'2024-01-01T00:00:00.000Z'}"),
          simpleWith("'overrides':{'foo':'1.1.0','qar':'3.0.0'},'neverBuiltDependencies':['node-gyp']," +
                     "'onlyBuiltDependencies':['sqlite3'],'patchedDependencies':{'foo@1.0.0':'hash-theirs'," +
                     "'qar@2.0.0':'hash-qar'},'packageExtensionsChecksum':'checksum-theirs','settings':{" +
                     "'autoInstallPeers':false,'excludeLinksFromLockfile':true,'peersSuffixMaxLength':500}," +
                     "'catalogs':{'default':{'react':{'specifier':'^18.3.0','version':'18.3.1'},'axios':{" +
                     "'specifier':'^1.0.0','version':'1.6.0'}},'other':{'vue':{'specifier':'^3.0.0'," +
                     "'version':'3.4.0'}}},'time':{'bar':'2024-02-01T00:00:00.000Z'}"),
          PnpmRelease.of("11.28.0"));
        assertThat(json(merged.getOverrides())).isEqualTo("{'foo':'1.1.0','bar':'2.0.0','qar':'3.0.0'}");
        assertThat(json(merged.get("neverBuiltDependencies"))).isEqualTo("['fsevents','node-gyp']");
        assertThat(json(merged.get("onlyBuiltDependencies"))).isEqualTo("['esbuild','sqlite3']");
        assertThat(json(merged.getPatchedDependencies()))
          .isEqualTo("{'foo@1.0.0':'hash-theirs','baz@3.0.0':'hash-baz','qar@2.0.0':'hash-qar'}");
        assertThat(merged.getPackageExtensionsChecksum()).isEqualTo("checksum-ours");
        assertThat(json(merged.getSettings())).isEqualTo("{'autoInstallPeers':true,'excludeLinksFromLockfile':true," +
                                                         "'dedupePeers':true,'peersSuffixMaxLength':500}");
        assertThat(json(merged.getCatalogs())).isEqualTo("{'default':{'react':{'specifier':'^18.3.0'," +
                                                         "'version':'18.3.1'},'lodash':{'specifier':'^4.17.20'," +
                                                         "'version':'4.17.21'},'axios':{'specifier':'^1.0.0'," +
                                                         "'version':'1.6.0'}},'other':{'vue':{" +
                                                         "'specifier':'^3.0.0','version':'3.4.0'}}}");
        assertThat(json(merged.getTime()))
          .isEqualTo("{'foo':'2024-01-01T00:00:00.000Z','bar':'2024-02-01T00:00:00.000Z'}");
        assertThat(LockfileMerger.mergeLockfileChanges(simpleWith("'overrides':{'foo':'1.0.0'}"),
          simpleWith("'overrides':{'foo':'1.1.0'}"), PnpmRelease.of("11.27.1")).getOverrides()).isNull();
    }

    /**
     * lockfile/merger/test/index.ts of 11.28.0 (pnpm/pnpm#15488).
     */
    @Test
    void preservesForeignTopLevelKeysFrom11280() {
        LockfileObject merged = LockfileMerger.mergeLockfileChanges(
          simpleWith("'bit':{'depsRequiringBuild':['ours']}"),
          simpleWith("'bit':{'depsRequiringBuild':['theirs']},'otherTool':true"), PnpmRelease.of("11.28.0"));
        assertThat(json(merged.get("bit"))).isEqualTo("{'depsRequiringBuild':['ours']}");
        assertThat(merged.get("otherTool")).isEqualTo(true);
    }
}
