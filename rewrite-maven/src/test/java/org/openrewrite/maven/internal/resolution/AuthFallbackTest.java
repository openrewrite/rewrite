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

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.openrewrite.Parser;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.*;

import java.nio.file.Paths;
import java.util.Base64;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomPath;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomXml;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.dependencies;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.repositories;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.rootPom;

/**
 * Credential resolution by settings server id, basic auth, and Maven's anonymous-then-authenticated
 * retry on 4xx. The authenticated repository is declared in the pom because context-injected
 * repositories are dropped once a settings object is present.
 */
class AuthFallbackTest {
    private static final String G = "org.example";
    private static final String X_POM = pomPath(G, "x", "1.0", "1.0");
    private static final String BASIC = "Basic " + Base64.getEncoder().encodeToString("admin:secret".getBytes());

    /** 200 only when the request carries exactly the expected basic-auth header, 401 otherwise. */
    private static MockMavenRepo authenticatedRepo() {
        return new MockMavenRepo().serve(X_POM, request ->
          BASIC.equals(request.getHeader("Authorization")) ?
            new MockResponse().setResponseCode(200).setBody(pomXml(G, "x", "1.0")) :
            new MockResponse().setResponseCode(401));
    }

    /** Inverted server: rejects credentialed requests, accepts anonymous ones. */
    private static MockMavenRepo anonymousOnlyRepo() {
        return new MockMavenRepo().serve(X_POM, request -> request.getHeader("Authorization") != null ?
          new MockResponse().setResponseCode(401) :
          new MockResponse().setResponseCode(200).setBody(pomXml(G, "x", "1.0")));
    }

    private static String pomWithRepo(MockMavenRepo repo) {
        return rootPom(repositories("auth-repo=" + repo.url()) + dependencies(G + ":x:1.0"));
    }

    private static Consumer<MavenExecutionContextView> settingsWithServer(String serverId, String username, String password) {
        return ctx -> {
            MavenSettings settings = MavenSettings.parse(Parser.Input.fromString(Paths.get("settings.xml"),
              //language=xml
              """
                <settings>
                    <servers>
                        <server>
                            <id>%s</id>
                            <username>%s</username>
                            <password>%s</password>
                        </server>
                    </servers>
                </settings>
                """.formatted(serverId, username, password)), ctx);
            ctx.setMavenSettings(settings);
        };
    }

    @Test
    void anonymousRequestRejectedWithoutCredentials() {
        try (MockMavenRepo repo = authenticatedRepo()) {
            SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
              rootPom(dependencies(G + ":x:1.0")),
              ctx -> ctx.setRepositories(List.of(repo.repo("auth-repo"))));

            assertThat(resolution.failed()).isFalse();
            assertThat(resolution.errored()).isTrue();
            assertThat(resolution.errors()).isNotEmpty();
            // 401 is a deterministic client error: one pom GET, then negatively cached (the descriptor
            // is read once and there is no pom-less-jar HEAD probe)
            assertThat(repo.requests()).containsExactly("GET " + X_POM);
        }
    }

    @Test
    void credentialsResolvedByServerId() {
        try (MockMavenRepo repo = authenticatedRepo()) {
            SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
              pomWithRepo(repo), settingsWithServer("auth-repo", "admin", "secret"));

            assertThat(resolution.failed()).isFalse();
            // Anonymous first, then with credentials once challenged
            assertThat(repo.artifactRequests()).containsExactly("GET " + X_POM, "GET " + X_POM);
            assertThat(repo.recordedArtifacts().get(0).getHeader("Authorization")).isNull();
            assertThat(repo.recordedArtifacts().get(1).getHeader("Authorization")).isEqualTo(BASIC);
            assertThat(resolution.canonical().getJson().at("/scopes/Compile/0/gav").asText())
              .isEqualTo(G + ":x:1.0");
        }
    }

    @Test
    void mismatchedServerIdSendsNoCredentials() {
        try (MockMavenRepo repo = authenticatedRepo()) {
            SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
              pomWithRepo(repo), settingsWithServer("some-other-repo", "admin", "secret"));

            assertThat(resolution.failed()).isFalse();
            assertThat(resolution.errored()).isTrue();
            assertThat(repo.recordedArtifacts()).isNotEmpty()
              .allMatch(r -> r.getHeader("Authorization") == null);
        }
    }

    @Test
    void credentialsNotSentUnlessAsked() {
        try (MockMavenRepo repo = anonymousOnlyRepo()) {
            SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
              pomWithRepo(repo), settingsWithServer("auth-repo", "admin", "secret"));

            assertThat(resolution.failed()).isFalse();
            assertThat(repo.artifactRequests()).containsExactly("GET " + X_POM);
            assertThat(repo.recordedArtifacts().get(0).getHeader("Authorization")).isNull();
        }
    }

    /**
     * As in Maven, credentials with an unresolvable {@code ${...}} placeholder are never sent.
     */
    @Test
    void unresolvedPlaceholderCredentialsAreNeverSent() {
        try (MockMavenRepo repo = authenticatedRepo()) {
            SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
              pomWithRepo(repo),
              settingsWithServer("auth-repo", "${env.NO_SUCH_USER}", "${env.NO_SUCH_PASSWORD}"));

            assertThat(resolution.failed()).isFalse();
            assertThat(resolution.errored()).isTrue();
            assertThat(repo.artifactRequests()).containsExactly("GET " + X_POM);
            assertThat(repo.recordedArtifacts().get(0).getHeader("Authorization")).isNull();
        }
    }

    /**
     * A pom built in code can declare a repository with credentials, which pom XML cannot hold. The Gradle marker
     * builds such a pom from the repositories of the Gradle project. The repository keeps its credentials for the
     * BOM the pom imports and for transitive dependencies.
     */
    @Test
    void repositoryDeclaredByAPomBuiltInCodeKeepsItsCredentials() throws Exception {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            repo.serve(pomPath(G, "bom", "1", "1"), basicAuthOnly(pomXml(G, "bom", "1",
              "<packaging>pom</packaging><dependencyManagement>" + dependencies(G + ":x:1") + "</dependencyManagement>")));
            repo.serve(pomPath(G, "x", "1", "1"), basicAuthOnly(pomXml(G, "x", "1", dependencies(G + ":y:1"))));
            repo.serve(pomPath(G, "y", "1", "1"), basicAuthOnly(pomXml(G, "y", "1")));

            SyntheticHarness.Session session = new SyntheticHarness.Session(ctx -> {
            });
            MavenPomDownloader downloader = new MavenPomDownloader(session.ctx);
            Pom pom = Pom.builder()
              .sourcePath(Paths.get("pom.xml"))
              .gav(new ResolvedGroupArtifactVersion(null, G, "app", "1", null))
              .repositories(List.of(repo.repo("private").withUsername("admin").withPassword("secret")))
              .dependencyManagement(List.of(new ManagedDependency.Imported(new GroupArtifactVersion(G, "bom", "1"))))
              .dependencies(List.of(Dependency.builder().gav(new GroupArtifactVersion(G, "x", null)).scope("compile").build()))
              .build();

            ResolvedPom resolved = pom.resolve(List.of(), downloader, session.ctx);

            assertThat(session.errors).isEmpty();
            assertThat(resolved.resolveDependencies(Scope.Compile, downloader, session.ctx))
              .extracting(ResolvedDependency::getArtifactId)
              .containsExactly("x", "y");
        }
    }

    private static Function<RecordedRequest, MockResponse> basicAuthOnly(String body) {
        return request -> BASIC.equals(request.getHeader("Authorization")) ?
          new MockResponse().setResponseCode(200).setBody(body) :
          new MockResponse().setResponseCode(401);
    }
}
