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
package org.openrewrite.maven;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.test.RewriteTest;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.test.RewriteTest.toRecipe;

class VersionSelectorTest implements RewriteTest {
    private static final MavenRepository REPOSITORY = MavenRepository.builder()
      .id("fake").uri("https://repo.invalid/maven2").knownToExist(true).build();

    private static final GroupArtifact LIB = new GroupArtifact("com.example", "lib");

    private final List<String> requests = new ArrayList<>();

    /**
     * Status codes by version and file extension, such as {@code 2.0.0.pom}. Any other listed version is served.
     */
    private final Map<String, Integer> status = new HashMap<>();

    private List<String> listed = List.of("1.0.0", "1.0.1", "1.1.0", "2.0.0", "2.1.0-RC1");
    private String packaging = "jar";
    private ExecutionContext ctx;

    @BeforeEach
    void fakeRepository() {
        ctx = new InMemoryExecutionContext(t -> {
        });
        HttpSender sender = request -> {
            String path = request.getUrl().getPath();
            requests.add(request.getMethod() + " " + path.substring(path.lastIndexOf('/') + 1));
            if (path.endsWith("/maven-metadata.xml")) {
                return response(200, "<metadata><versioning><release>" + listed.getLast() + "</release><versions><version>" +
                                     String.join("</version><version>", listed) + "</version></versions></versioning></metadata>");
            }
            Matcher file = Pattern.compile("/([^/]+)/([^/]+)/[^/]+\\.(pom|jar)$").matcher(path);
            if (!file.find()) {
                return response(404, "");
            }
            int code = status.getOrDefault(file.group(2) + "." + file.group(3), listed.contains(file.group(2)) ? 200 : 404);
            return response(code, code != 200 ? "" : """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                  <packaging>%s</packaging>
              </project>
              """.formatted(file.group(1), file.group(2), packaging));
        };
        HttpSenderExecutionContextView.view(ctx).setHttpSender(sender);
        MavenExecutionContextView.view(ctx)
          .setMavenSettings(null)
          .setAddCentralRepository(false)
          .setAddLocalRepository(false)
          .setRepositories(singletonList(REPOSITORY));
    }

    private static HttpSender.Response response(int code, String body) {
        return new HttpSender.Response(code, new ByteArrayInputStream(body.getBytes()), () -> {
        });
    }

    private String upgrade(String requested, String current) throws MavenDownloadingException {
        return VersionSelector.of(requested, null, null)
          .upgrade(new GroupArtifactVersion("com.example", "lib", current), new MavenPomDownloader(ctx), List.of(REPOSITORY), ctx);
    }

    private String select(String requested, String current) throws MavenDownloadingException {
        return VersionSelector.of(requested, null, null).select(LIB, current, new MavenPomDownloader(ctx), List.of(REPOSITORY), ctx);
    }

    @ParameterizedTest
    @CsvSource({
      "latest.release,1.0.0,2.0.0", "latest.minor,1.0.0,1.1.0", "latest.patch,1.0.0,1.0.1", "latest.integration,1.0.0,2.1.0-RC1",
      "1.x,1.0.0,1.1.0", "1.x,2.0.0,", "3.x,1.0.0,", "2.0.0,1.0.0,2.0.0", "1.0.0,2.0.0,", "9.9.9,1.0.0,",
      "latest.release,Camden.SR5,2.0.0", "latest.minor,Camden.SR5,", "latest.patch,,",
      "latest.release,latest.release,", "2.0.0,latest.release,"
    })
    void upgrades(String requested, String current, String expected) throws Exception {
        assertThat(upgrade(requested, current)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({
      "latest.release,,2.0.0", "latest.minor,,2.0.0", "latest.patch,,2.0.0", "latest.minor,1.0.0,1.1.0",
      "latest.patch,Camden.SR5,2.0.0", "1.x,2.0.0,1.1.0", "3.x,1.0.0,", "9.9.9,1.0.0,9.9.9"
    })
    void selects(String requested, String current, String expected) throws Exception {
        assertThat(select(requested, current)).isEqualTo(expected);
    }

    @Test
    void releasesOnly() throws Exception {
        VersionSelector versions = VersionSelector.of("latest.integration", null, null).withReleasesOnly(true);
        assertThat(versions.select(LIB, null, new MavenPomDownloader(ctx), List.of(REPOSITORY), ctx)).isEqualTo("2.0.0");
    }

    @Test
    void versionMissingFromTheMetadata() throws Exception {
        status.put("1.5.0.pom", 200);
        assertThat(upgrade("1.5.0", "1.0.0")).isEqualTo("1.5.0");
    }

    @ParameterizedTest
    @CsvSource({"2.0.0.pom,403", "2.0.0.pom,404", "2.0.0.jar,403"})
    void skipsAVersionTheRepositoryRefuses(String file, int code) throws Exception {
        status.put(file, code);
        if (file.endsWith(".pom")) {
            status.put("2.0.0.jar", code);
        }
        assertThat(upgrade("latest.release", "1.0.0")).isEqualTo("1.1.0");
        assertThat(select("latest.release", null)).isEqualTo("1.1.0");
        assertThat(upgrade("2.0.0", "1.0.0")).isNull();
        assertThat(VersionSelector.isPublished(new GroupArtifactVersion("com.example", "lib", "2.0.0"),
          new MavenPomDownloader(ctx), List.of(REPOSITORY))).isFalse();
    }

    @Test
    void neverDowngradesPastRefusedVersions() throws Exception {
        for (String version : listed) {
            status.put(version + ".pom", 403);
            status.put(version + ".jar", 403);
        }
        assertThat(upgrade("latest.release", "1.1.0")).isNull();
        assertThat(select("latest.release", null)).isNull();
    }

    @Test
    void aMissingJarIsNotARefusal() throws Exception {
        status.put("2.0.0.jar", 404);
        assertThat(upgrade("latest.release", "1.0.0")).isEqualTo("2.0.0");
    }

    @Test
    void aPomHasNoJarToCheck() throws Exception {
        packaging = "pom";
        status.put("2.0.0.jar", 403);
        assertThat(upgrade("latest.release", "1.0.0")).isEqualTo("2.0.0");
        assertThat(requests).noneMatch(request -> request.endsWith(".jar"));
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 500, 503})
    void anOutageOrBadCredentialsDoNotSelectAnOlderVersion(int code) {
        status.put("2.0.0.pom", code);
        status.put("2.0.0.jar", code);
        assertThatThrownBy(() -> upgrade("latest.release", "1.0.0")).isInstanceOf(MavenDownloadingException.class);
        // The second time, the answer comes from the cache
        assertThatThrownBy(() -> upgrade("latest.release", "1.0.0")).isInstanceOf(MavenDownloadingException.class);
    }

    @Test
    void asksOnceForEachVersion() throws Exception {
        status.put("2.0.0.jar", 403);
        upgrade("latest.release", "1.0.0");
        List<String> first = new ArrayList<>(requests);
        upgrade("latest.release", "1.0.1");
        assertThat(requests).isEqualTo(first);
        assertThat(first).containsOnlyOnce("HEAD lib-2.0.0.jar", "HEAD lib-1.1.0.jar", "GET lib-1.1.0.pom");
    }

    @ParameterizedTest
    @CsvSource({"2.0.0.pom,403,1.1.0", "2.0.0.jar,403,1.1.0", "2.0.0.pom,401,"})
    void asksOnceForAllRepositoriesOfARun(String file, int code, String expected) throws Exception {
        status.put(file, code);
        // Without a pom, a version is still used if its jar is served
        status.put("2.0.0.jar", code);
        MavenPomCache shared = new InMemoryMavenPomCache();
        List<String> first = null;
        for (int i = 0; i < 2; i++) {
            // Each repository has its own context
            fakeRepository();
            MavenExecutionContextView.view(ctx).setPomCache(shared);
            if (expected == null) {
                assertThatThrownBy(() -> upgrade("latest.release", "1.0.0")).isInstanceOf(MavenDownloadingException.class);
            } else {
                assertThat(upgrade("latest.release", "1.0.0")).isEqualTo(expected);
            }
            if (first == null) {
                first = new ArrayList<>(requests);
            }
        }
        assertThat(requests).isEqualTo(first);
    }

    @Test
    void unknownRepositories() throws Exception {
        VersionSelector exact = VersionSelector.of("9.9.9", null, null).withExactAsGiven(true);
        VersionSelector latest = VersionSelector.of("latest.release", null, null);
        GroupArtifactVersion current = new GroupArtifactVersion("com.example", "lib", "1.0.0");
        assertThat(exact.upgrade(current, new MavenPomDownloader(ctx), null, ctx)).isEqualTo("9.9.9");
        assertThat(exact.withExactAsGiven(false).upgrade(current, new MavenPomDownloader(ctx), null, ctx)).isNull();
        assertThat(latest.upgrade(current, new MavenPomDownloader(ctx), null, ctx)).isNull();
        assertThat(latest.select(LIB, null, new MavenPomDownloader(ctx), null, ctx)).isNull();
    }

    @Test
    void stopsAfterTwentyVersions() throws Exception {
        listed = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            listed.add("1." + i + ".0");
            status.put("1." + i + ".0.pom", 403);
            status.put("1." + i + ".0.jar", 403);
        }
        assertThat(upgrade("latest.release", "1.0.0")).isNull();
        assertThat(requests.stream().filter(request -> request.endsWith(".pom"))).hasSize(20);
    }

    private static String pom(String body) {
        return """
          <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>org.sample</groupId>
              <artifactId>app</artifactId>
              <version>1</version>
              %s
          </project>
          """.formatted(body);
    }

    private static final String DEPENDENCY = """
      <dependencies>
                  <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>%s</artifactId>
                      <version>%s</version>
                  </dependency>
              </dependencies>""";

    @Test
    void recipesSkipARefusedVersion() {
        status.put("2.0.0.pom", 403);
        status.put("2.0.0.jar", 403);
        rewriteRun(
          spec -> spec.executionContext(ctx).recipe(new UpgradeDependencyVersion("com.example", "lib", "latest.release", null, null, null)),
          pomXml(pom(DEPENDENCY.formatted("lib", "1.0.0")), pom(DEPENDENCY.formatted("lib", "1.1.0")))
        );
        rewriteRun(
          spec -> spec.executionContext(ctx).recipe(new ChangeDependencyGroupIdAndArtifactId("com.example", "lib", "com.example", "renamed", "latest.release", null)),
          pomXml(pom(DEPENDENCY.formatted("lib", "1.0.0")), pom(DEPENDENCY.formatted("renamed", "1.1.0")))
        );
    }

    @Test
    void doesNotRenameWithoutAMatchingVersion() {
        rewriteRun(
          spec -> spec.executionContext(ctx).recipe(new ChangeDependencyGroupIdAndArtifactId("com.example", "lib", "com.example", "renamed", "3.x", null)),
          pomXml(pom(DEPENDENCY.formatted("lib", "1.0.0")), spec -> spec.after(after ->
            assertThat(after).contains("~~(", "<artifactId>lib</artifactId>", "<version>1.0.0</version>").doesNotContain("3.x</version>", "<artifactId>renamed").actual()))
        );
    }

    @Test
    void addDependencyDoesNotTrustTheReleaseTag() {
        Recipe add = toRecipe(() -> new AddDependencyVisitor("com.example", "lib", "latest.release", null, null, null, null, null, null, null));
        rewriteRun(
          spec -> spec.executionContext(ctx).recipe(add),
          pomXml(pom("<name>app</name>"), spec -> spec.after(after ->
            assertThat(after).contains("<version>2.0.0</version>").doesNotContain("RC1").actual()))
        );
    }

    @Test
    void addDependencyUsesTheVersionPattern() {
        listed = List.of("1.0-jre", "1.1-jre", "1.2-android");
        rewriteRun(
          spec -> spec.executionContext(ctx).recipe(toRecipe(() ->
            new AddDependencyVisitor("com.example", "lib", "latest.release", "-jre", null, null, null, null, null, null))),
          pomXml(pom("<name>app</name>"), spec -> spec.after(after ->
            assertThat(after).contains("<version>1.1-jre</version>").actual()))
        );
    }

    @Test
    void addManagedDependencyWithoutACurrentVersion() {
        rewriteRun(
          spec -> spec.executionContext(ctx).recipe(
            new AddManagedDependency("com.example", "lib", "latest.patch", null, null, null, null, null, null, null, null)),
          pomXml(pom("<name>app</name>"), spec -> spec.after(after ->
            assertThat(after).contains("<version>2.0.0</version>").actual()))
        );
    }

    @Test
    void releasesOnlyKeepsTheVersionPattern() throws Exception {
        listed = List.of("1.0-jre", "1.1-jre", "1.2-android");
        VersionSelector versions = VersionSelector.of("latest.release", "-jre", null).withReleasesOnly(true);
        assertThat(versions.select(LIB, null, new MavenPomDownloader(ctx), List.of(REPOSITORY), ctx)).isEqualTo("1.1-jre");
    }

    @Test
    void renamesWithoutAMatchingVersionWhenNoneIsNeeded() {
        String managed = """
          <dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>com.example</groupId>
                          <artifactId>renamed</artifactId>
                          <version>1.0.0</version>
                      </dependency>
                  </dependencies>
              </dependencyManagement>
              """;
        rewriteRun(
          spec -> spec.executionContext(ctx).recipe(new ChangeDependencyGroupIdAndArtifactId("com.example", "lib", "com.example", "renamed", "3.x", null)),
          pomXml(pom(managed + DEPENDENCY.formatted("lib", "1.0.0")), spec -> spec.after(after ->
            assertThat(after).contains("<artifactId>renamed</artifactId>").doesNotContain("~~(", "3.x</version>", "<artifactId>lib<").actual()))
        );
    }

    @Test
    void doesNotAddADependencyWithoutAMatchingVersion() {
        rewriteRun(
          spec -> spec.executionContext(ctx).recipe(toRecipe(() ->
            new AddDependencyVisitor("com.example", "lib", "3.x", null, null, null, null, null, null, null))),
          pomXml(pom("<name>app</name>"), spec -> spec.after(after ->
            assertThat(after).contains("~~(").doesNotContain("<version>3.x", "<artifactId>lib<").actual()))
        );
    }
}
