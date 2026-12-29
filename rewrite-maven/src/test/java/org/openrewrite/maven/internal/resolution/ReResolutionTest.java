/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.maven.internal.resolution;

import com.github.benmanes.caffeine.cache.stats.CacheStats;
import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenParser;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.MavenResolution;
import org.openrewrite.maven.internal.PomXmlRegistry;
import org.openrewrite.maven.internal.RawPom;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedManagedDependency;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.scheduling.WatchableExecutionContext;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code UpdateMavenModel}-style re-resolution: mutating a reactor parent's
 * managed version and refreshing the {@link PomXmlRegistry} + bumping the reactor epoch (exactly what
 * {@code UpdateMavenModel} does) makes a child's re-resolved effective pom pick up the mutation — the XML-first
 * bytes-refresh + epoch path, proven at the {@code ResolvedPom.resolve} facade.
 */
class ReResolutionTest {

    private static final Path PARENT_PATH = Paths.get("parent/pom.xml");
    private static final Path CHILD_PATH = Paths.get("child/pom.xml");

    private static String parentPom(String managedVersion) {
        return "<project>\n" +
               "  <modelVersion>4.0.0</modelVersion>\n" +
               "  <groupId>org.example</groupId>\n" +
               "  <artifactId>reactor-parent</artifactId>\n" +
               "  <version>1</version>\n" +
               "  <packaging>pom</packaging>\n" +
               "  <dependencyManagement>\n" +
               "    <dependencies>\n" +
               "      <dependency>\n" +
               "        <groupId>org.example</groupId>\n" +
               "        <artifactId>lib</artifactId>\n" +
               "        <version>" + managedVersion + "</version>\n" +
               "      </dependency>\n" +
               "    </dependencies>\n" +
               "  </dependencyManagement>\n" +
               "</project>\n";
    }

    private static final String CHILD_POM = "<project>\n" +
            "  <modelVersion>4.0.0</modelVersion>\n" +
            "  <parent>\n" +
            "    <groupId>org.example</groupId>\n" +
            "    <artifactId>reactor-parent</artifactId>\n" +
            "    <version>1</version>\n" +
            "  </parent>\n" +
            "  <artifactId>reactor-child</artifactId>\n" +
            "</project>\n";

    @Test
    void mutateParentThenReResolveChildPicksUpTheMutation() throws MavenDownloadingException {
        ExecutionContext base = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView ctx = MavenExecutionContextView.view(base);
        ctx.setPomCache(new InMemoryMavenPomCache());
        ctx.setAddCentralRepository(false);
        ctx.setAddLocalRepository(false);

        // Initial parse of the reactor (parent + child).
        MavenResolutionResult childResult = null;
        for (SourceFile parsed : MavenParser.builder().build().parseInputs(asList(
                Parser.Input.fromString(PARENT_PATH, parentPom("1.0")),
                Parser.Input.fromString(CHILD_PATH, CHILD_POM)), null, ctx).toArray(SourceFile[]::new)) {
            MavenResolutionResult mrr = parsed.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow(AssertionError::new);
            if ("reactor-child".equals(mrr.getPom().getArtifactId())) {
                childResult = mrr;
            }
        }
        assertThat(childResult).isNotNull();
        assertThat(managedVersion(childResult.getPom())).as("initial managed version inherited from the parent").isEqualTo("1.0");

        // Simulate UpdateMavenModel: the parent document is edited, its printed bytes refresh the registry, the reactor
        // epoch bumps, and projectPoms carries the mutated parent. Then the child re-resolves through the facade.
        byte[] mutatedParentXml = parentPom("2.0").getBytes(StandardCharsets.UTF_8);
        Pom mutatedParent = RawPom.parse(new ByteArrayInputStream(mutatedParentXml), null).toPom(PARENT_PATH, null);
        PomXmlRegistry.put(ctx, mutatedParent, mutatedParentXml);
        PomXmlRegistry.bumpEpoch(ctx);

        Map<Path, Pom> projectPoms = new HashMap<>(childResult.getProjectPoms());
        projectPoms.put(PARENT_PATH, mutatedParent);
        MavenPomDownloader downloader = new MavenPomDownloader(projectPoms, ctx);

        ResolvedPom reResolved = childResult.getPom().resolve(ctx, downloader);
        assertThat(managedVersion(reResolved)).as("re-resolved managed version after the parent mutation").isEqualTo("2.0");
    }

    /**
     * The effective-model memo: a mutated parent's fresh value stays visible (the epoch
     * bump invalidates the memo), while an unmutated sibling re-resolved at a stable epoch is served from the memo instead
     * of rebuilt. Proven at the {@code ResolvedPom.resolve} facade with the memo's own hit/miss stats.
     */
    @Test
    void memoServesUnmutatedSiblingsAndInvalidatesTheMutatedParent() throws Exception {
        ExecutionContext base = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView ctx = MavenExecutionContextView.view(base);
        ctx.setPomCache(new InMemoryMavenPomCache());
        ctx.setAddCentralRepository(false);
        ctx.setAddLocalRepository(false);

        Path childBPath = Paths.get("child-b/pom.xml");
        String childBPom = CHILD_POM.replace("reactor-child", "reactor-child-b");
        MavenResolutionResult childA = null;
        MavenResolutionResult childB = null;
        for (SourceFile parsed : MavenParser.builder().build().parseInputs(asList(
                Parser.Input.fromString(PARENT_PATH, parentPom("1.0")),
                Parser.Input.fromString(CHILD_PATH, CHILD_POM),
                Parser.Input.fromString(childBPath, childBPom)), null, ctx).toArray(SourceFile[]::new)) {
            MavenResolutionResult mrr = parsed.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow(AssertionError::new);
            if ("reactor-child".equals(mrr.getPom().getArtifactId())) {
                childA = mrr;
            } else if ("reactor-child-b".equals(mrr.getPom().getArtifactId())) {
                childB = mrr;
            }
        }
        assertThat(childA).isNotNull();
        assertThat(childB).isNotNull();

        // Re-resolving an unmutated sibling at a stable epoch is served from the memo, not rebuilt.
        MavenPomDownloader downloader = new MavenPomDownloader(childB.getProjectPoms(), ctx);
        long hitsBefore = memoStats(ctx).hitCount();
        childB.getPom().resolve(ctx, downloader);
        assertThat(memoStats(ctx).hitCount())
                .as("unmutated sibling served from the effective-model memo").isGreaterThan(hitsBefore);

        // Mutating the parent + bumping the epoch invalidates the memo: the dependent picks up the fresh value.
        byte[] mutatedParentXml = parentPom("2.0").getBytes(StandardCharsets.UTF_8);
        Pom mutatedParent = RawPom.parse(new ByteArrayInputStream(mutatedParentXml), null).toPom(PARENT_PATH, null);
        PomXmlRegistry.put(ctx, mutatedParent, mutatedParentXml);
        PomXmlRegistry.bumpEpoch(ctx);
        Map<Path, Pom> projectPoms = new HashMap<>(childA.getProjectPoms());
        projectPoms.put(PARENT_PATH, mutatedParent);
        MavenPomDownloader mutatedDownloader = new MavenPomDownloader(projectPoms, ctx);
        ResolvedPom reResolvedA = childA.getPom().resolve(ctx, mutatedDownloader);
        assertThat(managedVersion(reResolvedA)).as("mutated value visible after epoch bump").isEqualTo("2.0");
    }

    private static String managedVersion(ResolvedPom pom) {
        for (ResolvedManagedDependency dm : pom.getDependencyManagement()) {
            if ("lib".equals(dm.getArtifactId())) {
                return dm.getVersion();
            }
        }
        throw new AssertionError("no managed 'lib' entry in " + pom.getGav());
    }

    private static String bomParentPom(String bomGroupId, String bomArtifactId, String bomVersion) {
        return "<project>\n" +
               "  <modelVersion>4.0.0</modelVersion>\n" +
               "  <groupId>org.example</groupId>\n" +
               "  <artifactId>reactor-parent</artifactId>\n" +
               "  <version>1</version>\n" +
               "  <packaging>pom</packaging>\n" +
               "  <dependencyManagement>\n" +
               "    <dependencies>\n" +
               "      <dependency>\n" +
               "        <groupId>" + bomGroupId + "</groupId>\n" +
               "        <artifactId>" + bomArtifactId + "</artifactId>\n" +
               "        <version>" + bomVersion + "</version>\n" +
               "        <type>pom</type>\n" +
               "        <scope>import</scope>\n" +
               "      </dependency>\n" +
               "    </dependencies>\n" +
               "  </dependencyManagement>\n" +
               "</project>\n";
    }

    private static final String DROPWIZARD_PARENT_POM = bomParentPom("io.dropwizard", "dropwizard-dependencies", "4.0.10");
    private static final String SPRING_BOOT_PARENT_POM = bomParentPom("org.springframework.boot", "spring-boot-dependencies", "3.5.16");

    private static MavenResolutionResult parseChild(ExecutionContext ctx, String parentPom) {
        for (SourceFile parsed : MavenParser.builder().build().parseInputs(asList(
                Parser.Input.fromString(PARENT_PATH, parentPom),
                Parser.Input.fromString(CHILD_PATH, CHILD_POM)), null, ctx).toArray(SourceFile[]::new)) {
            MavenResolutionResult mrr = parsed.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow(AssertionError::new);
            if ("reactor-child".equals(mrr.getPom().getArtifactId())) {
                return mrr;
            }
        }
        throw new AssertionError("no child parsed");
    }

    private static Pom parsePom(Path path, String xml) {
        return RawPom.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), null).toPom(path, null);
    }

    private static String jacksonCore(ResolvedPom pom) {
        for (ResolvedManagedDependency dm : pom.getDependencyManagement()) {
            if ("jackson-core".equals(dm.getArtifactId())) {
                return dm.getVersion() + " from " + (dm.getBomGav() == null ? null : dm.getBomGav().getArtifactId());
            }
        }
        throw new AssertionError("no managed jackson-core entry in " + pom.getGav());
    }

    @Test
    void reResolvedChildFollowsAParentChangedOnlyInProjectPoms() throws Exception {
        ExecutionContext ctx = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenResolutionResult child = parseChild(ctx, DROPWIZARD_PARENT_POM);

        Pom changedParent = parsePom(PARENT_PATH, SPRING_BOOT_PARENT_POM);
        Map<Path, Pom> projectPoms = new HashMap<>(child.getProjectPoms());
        projectPoms.put(PARENT_PATH, changedParent);
        MavenPomDownloader downloader = new MavenPomDownloader(projectPoms, ctx);

        String fromParent = jacksonCore(changedParent.resolve(child.getActiveProfiles(), downloader, ctx));
        assertThat(fromParent).endsWith(" from spring-boot-dependencies");
        assertThat(jacksonCore(child.getPom().getRequested().resolve(child.getActiveProfiles(), downloader, ctx)))
                .isEqualTo(fromParent);
    }

    @Test
    void projectPomsHoldingTheParentBeforeItsEditResolveAgainstTheEdit() throws Exception {
        ExecutionContext ctx = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenResolutionResult child = parseChild(ctx, DROPWIZARD_PARENT_POM);
        assertThat(jacksonCore(child.getPom())).endsWith(" from dropwizard-dependencies");

        Pom changedParent = parsePom(PARENT_PATH, SPRING_BOOT_PARENT_POM);
        PomXmlRegistry.replace(ctx, child.getProjectPoms().get(PARENT_PATH), changedParent,
                SPRING_BOOT_PARENT_POM.getBytes(StandardCharsets.UTF_8));
        PomXmlRegistry.bumpEpoch(ctx);

        MavenPomDownloader downloader = new MavenPomDownloader(child.getProjectPoms(), ctx);
        String fromChild = jacksonCore(child.getPom().getRequested().resolve(child.getActiveProfiles(), downloader, ctx));
        assertThat(fromChild).endsWith(" from spring-boot-dependencies");
        assertThat(fromChild).isEqualTo(jacksonCore(changedParent.resolve(child.getActiveProfiles(), downloader, ctx)));
    }

    @Test
    void downloaderDownloadReturnsEditedReactorParent() throws Exception {
        ExecutionContext base = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView ctx = MavenExecutionContextView.view(base);
        ctx.setAddCentralRepository(false);
        ctx.setAddLocalRepository(false);
        MavenResolutionResult child = parseChild(ctx, parentPom("1.0"));

        ExecutionContext run = new WatchableExecutionContext(ctx);
        Pom editedParent = parsePom(PARENT_PATH, parentPom("2.0"));
        PomXmlRegistry.replace(run, child.getProjectPoms().get(PARENT_PATH), editedParent,
                parentPom("2.0").getBytes(StandardCharsets.UTF_8));
        PomXmlRegistry.bumpEpoch(run);

        MavenPomDownloader downloader = new MavenPomDownloader(child.getProjectPoms(), run);
        Pom downloaded = downloader.download(
                new GroupArtifactVersion("org.example", "reactor-parent", "1"), null, child.getPom(),
                child.getPom().getRepositories());
        assertThat(managedVersion(downloaded.resolve(child.getActiveProfiles(), downloader, run)))
                .isEqualTo("2.0");
    }

    @Test
    void editOfAnotherProjectsPomAtTheSamePathIsNotTaken() throws Exception {
        ExecutionContext base = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView ctx = MavenExecutionContextView.view(base);
        ctx.setAddCentralRepository(false);
        ctx.setAddLocalRepository(false);
        MavenResolutionResult child = parseChild(ctx, parentPom("1.0"));

        byte[] otherEditXml = parentPom("2.0").getBytes(StandardCharsets.UTF_8);
        PomXmlRegistry.replace(ctx, parsePom(PARENT_PATH, parentPom("1.5")), parsePom(PARENT_PATH, parentPom("2.0")),
                otherEditXml);
        PomXmlRegistry.bumpEpoch(ctx);

        MavenPomDownloader downloader = new MavenPomDownloader(child.getProjectPoms(), ctx);
        assertThat(managedVersion(child.getPom().getRequested().resolve(child.getActiveProfiles(), downloader, ctx)))
                .isEqualTo("1.0");
    }

    @Test
    void editMadeInAnotherRecipeRunIsNotTaken() throws Exception {
        ExecutionContext base = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView ctx = MavenExecutionContextView.view(base);
        ctx.setAddCentralRepository(false);
        ctx.setAddLocalRepository(false);
        MavenResolutionResult child = parseChild(ctx, parentPom("1.0"));

        ExecutionContext firstRun = new WatchableExecutionContext(ctx);
        PomXmlRegistry.replace(firstRun, child.getProjectPoms().get(PARENT_PATH), parsePom(PARENT_PATH, parentPom("2.0")),
                parentPom("2.0").getBytes(StandardCharsets.UTF_8));
        PomXmlRegistry.bumpEpoch(firstRun);

        ExecutionContext secondRun = new WatchableExecutionContext(ctx);
        MavenPomDownloader downloader = new MavenPomDownloader(child.getProjectPoms(), secondRun);
        assertThat(managedVersion(child.getPom().getRequested().resolve(child.getActiveProfiles(), downloader, secondRun)))
                .isEqualTo("1.0");
    }

    @Test
    void reactorPomIsNotWrittenToSharedPomCache() throws Exception {
        ExecutionContext base = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView ctx = MavenExecutionContextView.view(base);
        InMemoryMavenPomCache pomCache = new InMemoryMavenPomCache();
        ctx.setPomCache(pomCache);
        ctx.setAddCentralRepository(false);
        ctx.setAddLocalRepository(false);

        Path bomPath = Paths.get("bom/pom.xml");
        String bomXml = "<project>\n" +
                        "  <modelVersion>4.0.0</modelVersion>\n" +
                        "  <groupId>org.example</groupId>\n" +
                        "  <artifactId>reactor-bom</artifactId>\n" +
                        "  <version>1</version>\n" +
                        "  <packaging>pom</packaging>\n" +
                        "  <dependencyManagement>\n" +
                        "    <dependencies>\n" +
                        "      <dependency>\n" +
                        "        <groupId>org.example</groupId>\n" +
                        "        <artifactId>lib</artifactId>\n" +
                        "        <version>1.0</version>\n" +
                        "      </dependency>\n" +
                        "    </dependencies>\n" +
                        "  </dependencyManagement>\n" +
                        "</project>\n";
        String consumerXml = "<project>\n" +
                             "  <modelVersion>4.0.0</modelVersion>\n" +
                             "  <groupId>org.example</groupId>\n" +
                             "  <artifactId>consumer</artifactId>\n" +
                             "  <version>1</version>\n" +
                             "  <dependencyManagement>\n" +
                             "    <dependencies>\n" +
                             "      <dependency>\n" +
                             "        <groupId>org.example</groupId>\n" +
                             "        <artifactId>reactor-bom</artifactId>\n" +
                             "        <version>1</version>\n" +
                             "        <type>pom</type>\n" +
                             "        <scope>import</scope>\n" +
                             "      </dependency>\n" +
                             "    </dependencies>\n" +
                             "  </dependencyManagement>\n" +
                             "</project>\n";

        MavenResolutionResult consumer = null;
        for (SourceFile parsed : MavenParser.builder().build().parseInputs(asList(
                Parser.Input.fromString(bomPath, bomXml),
                Parser.Input.fromString(Paths.get("consumer/pom.xml"), consumerXml)), null, ctx).toArray(SourceFile[]::new)) {
            MavenResolutionResult mrr = parsed.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow(AssertionError::new);
            if ("consumer".equals(mrr.getPom().getArtifactId())) {
                consumer = mrr;
            }
        }
        assertThat(consumer).isNotNull();
        assertThat(managedVersion(consumer.getPom())).isEqualTo("1.0");
        assertThat(consumer.getPom().getDependencyManagement().get(0).getBomGav()).isNotNull();
        assertThat(consumer.getPom().getDependencyManagement().get(0).getBomGav().getArtifactId()).isEqualTo("reactor-bom");
        // Verify reactor BOM was NOT written to the shared MavenPomCache under reactor:workspace
        assertThat(pomCache.getPom(new org.openrewrite.maven.tree.ResolvedGroupArtifactVersion(
                "reactor:workspace", "org.example", "reactor-bom", "1", null))).isNull();
        assertThat(pomCache.getPomBytes(new org.openrewrite.maven.tree.ResolvedGroupArtifactVersion(
                "reactor:workspace", "org.example", "reactor-bom", "1", null))).isNull();
    }

    @Test
    void effectiveMemoDistinguishesDifferentMavenSettingsOnSameContext() throws Exception {
        ExecutionContext ctx = new InMemoryExecutionContext();
        String pomXml = "<project>\n" +
                        "  <modelVersion>4.0.0</modelVersion>\n" +
                        "  <groupId>org.example</groupId>\n" +
                        "  <artifactId>app</artifactId>\n" +
                        "  <version>1.0</version>\n" +
                        "  <profiles>\n" +
                        "    <profile>\n" +
                        "      <id>alpha</id>\n" +
                        "      <properties><resolved.prop>alpha</resolved.prop></properties>\n" +
                        "    </profile>\n" +
                        "    <profile>\n" +
                        "      <id>beta</id>\n" +
                        "      <properties><resolved.prop>beta</resolved.prop></properties>\n" +
                        "    </profile>\n" +
                        "  </profiles>\n" +
                        "</project>\n";
        Pom requested = RawPom.parse(new ByteArrayInputStream(pomXml.getBytes(StandardCharsets.UTF_8)), null)
                .toPom(Paths.get("pom.xml"), null);
        PomXmlRegistry.put(ctx, requested, pomXml.getBytes(StandardCharsets.UTF_8));

        MavenSettings settingsA = MavenSettings.parse(Parser.Input.fromString(Paths.get("settings-a.xml"),
                "<settings>\n" +
                "  <activeProfiles><activeProfile>alpha</activeProfile></activeProfiles>\n" +
                "</settings>\n"), ctx);
        MavenSettings settingsB = MavenSettings.parse(Parser.Input.fromString(Paths.get("settings-b.xml"),
                "<settings>\n" +
                "  <activeProfiles><activeProfile>beta</activeProfile></activeProfiles>\n" +
                "</settings>\n"), ctx);

        MavenExecutionContextView.view(ctx).setMavenSettings(settingsA);
        ResolvedPom first = MavenResolution.get().effectivePom(
                requested, emptyList(), null, new MavenPomDownloader(emptyMap(), ctx, settingsA, null), ctx);
        assertThat(first.getValue("${resolved.prop}")).isEqualTo("alpha");

        MavenExecutionContextView.view(ctx).setMavenSettings(settingsB);
        ResolvedPom second = MavenResolution.get().effectivePom(
                requested, emptyList(), null, new MavenPomDownloader(emptyMap(), ctx, settingsB, null), ctx);
        assertThat(second.getValue("${resolved.prop}")).isEqualTo("beta");
    }

    @Test
    void dependencyGraphUsesCallersProjectPomsAfterEmptyEffectiveMemo() throws Exception {
        ExecutionContext ctx = new InMemoryExecutionContext();
        String libXml = "<project>\n" +
                        "  <modelVersion>4.0.0</modelVersion>\n" +
                        "  <groupId>org.example</groupId>\n" +
                        "  <artifactId>reactor-lib</artifactId>\n" +
                        "  <version>1.0</version>\n" +
                        "</project>\n";
        String appXml = "<project>\n" +
                        "  <modelVersion>4.0.0</modelVersion>\n" +
                        "  <groupId>org.example</groupId>\n" +
                        "  <artifactId>reactor-app</artifactId>\n" +
                        "  <version>1.0</version>\n" +
                        "  <dependencies>\n" +
                        "    <dependency>\n" +
                        "      <groupId>org.example</groupId>\n" +
                        "      <artifactId>reactor-lib</artifactId>\n" +
                        "      <version>1.0</version>\n" +
                        "    </dependency>\n" +
                        "  </dependencies>\n" +
                        "</project>\n";
        Path libPath = Paths.get("lib/pom.xml");
        Path appPath = Paths.get("app/pom.xml");
        Pom libPom = RawPom.parse(new ByteArrayInputStream(libXml.getBytes(StandardCharsets.UTF_8)), null)
                .toPom(libPath, null);
        Pom appPom = RawPom.parse(new ByteArrayInputStream(appXml.getBytes(StandardCharsets.UTF_8)), null)
                .toPom(appPath, null);
        PomXmlRegistry.put(ctx, libPom, libXml.getBytes(StandardCharsets.UTF_8));
        PomXmlRegistry.put(ctx, appPom, appXml.getBytes(StandardCharsets.UTF_8));

        // Populate effectiveMemo with an empty projectPoms downloader (no reactor parent/BOM touched).
        ResolvedPom effective = MavenResolution.get().effectivePom(
                appPom, emptyList(), null, new MavenPomDownloader(emptyMap(), ctx), ctx);

        // Now resolve the dependency graph at the SAME epoch with reactor-lib present in projectPoms.
        Map<Path, Pom> projectPoms = new HashMap<>();
        projectPoms.put(libPath, libPom);
        projectPoms.put(appPath, appPom);
        Map<Scope, List<ResolvedDependency>> deps = MavenResolution.get().dependencyGraph(
                effective, emptyList(), new MavenPomDownloader(projectPoms, ctx), ctx);
        assertThat(deps.get(Scope.Compile))
                .extracting(ResolvedDependency::getArtifactId)
                .containsExactly("reactor-lib");
    }

    @Test
    void rpcModePreservesEditsAcrossPerVisitWatchableWrappers() throws Exception {
        ExecutionContext rootCtx = new InMemoryExecutionContext();
        rootCtx.putMessage("org.openrewrite.rpc.request.Visit.cycle", new Object());

        String beforeXml = "<project><modelVersion>4.0.0</modelVersion><groupId>org.example</groupId>" +
                           "<artifactId>parent</artifactId><version>1.0</version><packaging>pom</packaging></project>";
        String afterXml = "<project><modelVersion>4.0.0</modelVersion><groupId>org.example</groupId>" +
                          "<artifactId>parent</artifactId><version>1.0</version><packaging>pom</packaging>" +
                          "<properties><k>v</k></properties></project>";
        Path path = Paths.get("pom.xml");
        Pom before = RawPom.parse(new ByteArrayInputStream(beforeXml.getBytes(StandardCharsets.UTF_8)), null)
                .toPom(path, null);
        Pom after = RawPom.parse(new ByteArrayInputStream(afterXml.getBytes(StandardCharsets.UTF_8)), null)
                .toPom(path, null);
        PomXmlRegistry.put(rootCtx, before, beforeXml.getBytes(StandardCharsets.UTF_8));

        // Simulate RPC Visit 1 wrapping rootCtx in a fresh WatchableExecutionContext
        WatchableExecutionContext visit1 = new WatchableExecutionContext(rootCtx);
        PomXmlRegistry.replace(visit1, before, after, afterXml.getBytes(StandardCharsets.UTF_8));
        MavenResolutionResult mrrBefore = new MavenResolutionResult(
                UUID.randomUUID(), null, ResolvedPom.builder().requested(before).build(),
                emptyList(), null, emptyMap(), null, emptyList(), emptyMap());
        MavenResolutionResult mrrAfter = mrrBefore.withPom(ResolvedPom.builder().requested(after).build());
        MavenExecutionContextView.view(visit1).updateResolutionResult(mrrBefore, mrrAfter);

        // Simulate RPC Visit 2 wrapping rootCtx in a DIFFERENT WatchableExecutionContext
        WatchableExecutionContext visit2 = new WatchableExecutionContext(rootCtx);
        assertThat(PomXmlRegistry.current(visit2, singletonMap(path, before))).containsEntry(path, after);
        assertThat(PomXmlRegistry.get(visit2, after)).isEqualTo(afterXml.getBytes(StandardCharsets.UTF_8));
        assertThat(MavenExecutionContextView.view(visit2).getResolutionResult(mrrBefore)).isSameAs(mrrAfter);
    }

    @Test
    void memoDropsModelsBuiltBeforeAnEdit() throws Exception {
        MavenExecutionContextView ctx = MavenExecutionContextView.view(
                new InMemoryExecutionContext(Throwable::printStackTrace));
        ctx.setAddCentralRepository(false);
        ctx.setAddLocalRepository(false);
        MavenResolutionResult child = parseChild(ctx, parentPom("1.0"));

        editParentRepeatedly(ctx, child, 50);

        assertThat(memoizedModels(ctx)).as("models kept after 49 edits").isLessThanOrEqualTo(2);
    }

    @Test
    void memoDropsModelsInEachCopyOfAContext() throws Exception {
        InMemoryExecutionContext base = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView ctx = MavenExecutionContextView.view(base);
        ctx.setAddCentralRepository(false);
        ctx.setAddLocalRepository(false);
        MavenResolutionResult child = parseChild(ctx, parentPom("1.0"));
        ExecutionContext first = base.clone();
        ExecutionContext second = base.clone();

        editParentRepeatedly(first, child, 50);
        editParentRepeatedly(second, child, 20);

        assertThat(memoizedModels(second)).as("models kept after edits in both copies").isLessThanOrEqualTo(2);
    }

    private static void editParentRepeatedly(ExecutionContext ctx, MavenResolutionResult child, int lastEdit)
            throws Exception {
        Map<Path, Pom> projectPoms = new HashMap<>(child.getProjectPoms());
        for (int edit = 2; edit <= lastEdit; edit++) {
            String xml = parentPom(edit + ".0");
            Pom parent = parsePom(PARENT_PATH, xml);
            PomXmlRegistry.put(ctx, parent, xml.getBytes(StandardCharsets.UTF_8));
            PomXmlRegistry.bumpEpoch(ctx);
            projectPoms.put(PARENT_PATH, parent);
            assertThat(managedVersion(child.getPom().resolve(ctx, new MavenPomDownloader(projectPoms, ctx))))
                    .isEqualTo(edit + ".0");
        }
    }

    // MavenParser resolves through the MavenResolverClassLoader, whose copy of the class keeps its own memo
    private static CacheStats memoStats(ExecutionContext ctx) throws ReflectiveOperationException {
        Method stats = MavenResolution.get().getClass().getDeclaredMethod("effectiveMemoStats", ExecutionContext.class);
        stats.setAccessible(true);
        return (CacheStats) stats.invoke(null, ctx);
    }

    private static long memoizedModels(ExecutionContext ctx) throws ReflectiveOperationException {
        Method size = MavenResolution.get().getClass().getDeclaredMethod("effectiveMemoSize", ExecutionContext.class);
        size.setAccessible(true);
        return (long) size.invoke(null, ctx);
    }

}
