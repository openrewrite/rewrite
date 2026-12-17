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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.MavenRepositoryCredentials;
import org.openrewrite.maven.tree.MavenRepositoryMirror;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class RepositoryPasswordInErrorsTest {
    private static final String PASSWORD = "s3cr3t-value";

    @Test
    void unresolvableParentDoesNotRevealTheRepositoryPassword() {
        // given
        try (MockMavenRepo repo = new MockMavenRepo()) {
            MavenRepository withCredentials = repo.repo("mock").withUsername("user").withPassword(PASSWORD);

            // when
            SyntheticHarness.Resolution resolution = new SyntheticHarness.Session(
                    ctx -> ctx.setRepositories(List.of(withCredentials)))
                    .resolve("""
                            <project>
                                <modelVersion>4.0.0</modelVersion>
                                <parent>
                                    <groupId>org.example</groupId>
                                    <artifactId>missing-parent</artifactId>
                                    <version>1.0</version>
                                    <relativePath/>
                                </parent>
                                <artifactId>root</artifactId>
                            </project>
                            """);

            // then
            assertThat(resolution.errors())
                    .isNotEmpty()
                    .allSatisfy(t -> assertThat(t).hasStackTraceContaining("missing-parent:1.0"))
                    .allSatisfy(t -> assertThat(t).hasStackTraceContaining(repo.url()))
                    .allSatisfy(t -> assertThat(stackTrace(t)).doesNotContain(PASSWORD));
        }
    }

    @Test
    void unresolvableParentDoesNotRevealAPasswordInTheRepositoryUrl() {
        // given
        try (MockMavenRepo repo = new MockMavenRepo()) {
            String url = repo.url().replace("://", "://user:" + PASSWORD + "@");
            MavenRepository withCredentialsInUrl = MavenRepository.builder().id("mock").uri(url).knownToExist(true).build();

            // when
            SyntheticHarness.Resolution resolution = new SyntheticHarness.Session(
                    ctx -> ctx.setRepositories(List.of(withCredentialsInUrl)))
                    .resolve("""
                            <project>
                                <modelVersion>4.0.0</modelVersion>
                                <parent>
                                    <groupId>org.example</groupId>
                                    <artifactId>missing-parent</artifactId>
                                    <version>1.0</version>
                                    <relativePath/>
                                </parent>
                                <artifactId>root</artifactId>
                            </project>
                            """);

            // then
            assertThat(resolution.errors())
                    .isNotEmpty()
                    .allSatisfy(t -> assertThat(t).hasStackTraceContaining("missing-parent:1.0"))
                    .allSatisfy(t -> assertThat(t).hasStackTraceContaining("user@localhost"))
                    .allSatisfy(t -> assertThat(stackTrace(t)).doesNotContain(PASSWORD));
        }
    }

    @Test
    void listsTheRepositoriesOnceForEachUnresolvableBom() {
        // given
        try (MockMavenRepo repo = new MockMavenRepo()) {
            MavenRepository withCredentials = repo.repo("mock").withUsername("user").withPassword(PASSWORD);

            // when
            SyntheticHarness.Resolution resolution = new SyntheticHarness.Session(
                    ctx -> ctx.setRepositories(List.of(withCredentials)))
                    .resolve("""
                            <project>
                                <modelVersion>4.0.0</modelVersion>
                                <groupId>org.example</groupId>
                                <artifactId>root</artifactId>
                                <version>1.0</version>
                                <dependencyManagement>
                                    <dependencies>
                                        <dependency>
                                            <groupId>org.example</groupId>
                                            <artifactId>first-bom</artifactId>
                                            <version>1.0</version>
                                            <type>pom</type>
                                            <scope>import</scope>
                                        </dependency>
                                        <dependency>
                                            <groupId>org.example</groupId>
                                            <artifactId>second-bom</artifactId>
                                            <version>1.0</version>
                                            <type>pom</type>
                                            <scope>import</scope>
                                        </dependency>
                                    </dependencies>
                                </dependencyManagement>
                            </project>
                            """);

            // then
            assertThat(resolution.errors()).singleElement().satisfies(t -> {
                assertThat(t.getMessage())
                        .contains("first-bom:1.0", "second-bom:1.0")
                        .containsOnlyOnce("Tried repositories:");
                assertThat(t.getMessage().split(Pattern.quote(repo.url() + ": "), -1)).hasSize(3);
                assertThat(stackTrace(t)).doesNotContain(PASSWORD);
            });
        }
    }

    @MethodSource
    @ParameterizedTest
    void toStringDoesNotRevealSecrets(Object holder) {
        // when
        String printed = holder.toString();

        // then
        assertThat(printed).contains("visible").doesNotContain(PASSWORD);
    }

    static Stream<Object> toStringDoesNotRevealSecrets() {
        MavenRepository.Builder builder = MavenRepository.builder().id("visible").uri("https://repo.example.org/maven")
                .username("user").password(PASSWORD);
        String urlWithPassword = "https://user:" + PASSWORD + "@visible.example.org/maven";
        return Stream.of(
                builder,
                builder.build(),
                MavenRepository.builder().uri(urlWithPassword),
                MavenRepository.builder().uri(urlWithPassword).build(),
                new MavenRepositoryMirror("mirror", urlWithPassword, "*", null, null, null),
                new MavenSettings.Mirror("mirror", urlWithPassword, "*", null, null),
                new MavenRepositoryCredentials("visible", "user", PASSWORD),
                new MavenSettings.Server("visible", "user", PASSWORD, null),
                new MavenSettings.Proxy("visible", true, "https", "proxy.example.org", 8080, "user", PASSWORD, null),
                new MavenSettings.ServerConfiguration(
                        List.of(new MavenSettings.HttpHeader("visible", PASSWORD)), null));
    }

    private static String stackTrace(Throwable t) {
        StringWriter out = new StringWriter();
        t.printStackTrace(new PrintWriter(out, true));
        return out.toString();
    }
}
