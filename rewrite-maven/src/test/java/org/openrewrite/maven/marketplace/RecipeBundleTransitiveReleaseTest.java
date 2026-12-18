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
package org.openrewrite.maven.marketplace;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.marketplace.RecipeBundle;
import org.openrewrite.marketplace.RecipeClassLoader;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.cache.LocalMavenArtifactCache;
import org.openrewrite.maven.http.OkHttpSender;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.MavenRepositoryMirror;
import org.openrewrite.maven.utilities.MavenArtifactDownloader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A recipe jar whose published pom asks for {@code org.jetbrains:annotations:RELEASE}, the way Gradle publishes a
 * {@code latest.release} dependency without version mapping. Everything is served by a local stand-in for an
 * Artifactory that mirrors every repository, and the local repository is empty, so nothing reaches Maven Central or
 * ~/.m2.
 */
class RecipeBundleTransitiveReleaseTest {

    @TempDir
    Path artifactCache;

    @TempDir
    Path emptyLocalRepository;

    @Test
    void recipeClasspathResolvesTransitiveReleaseVersion() throws Exception {
        Map<String, byte[]> repo = new HashMap<>();
        // The recipe jar and its pom
        repo.put("/com/example/fake-recipe/1.0/fake-recipe-1.0.pom", utf8(
          "<project>\n" +
          "  <modelVersion>4.0.0</modelVersion>\n" +
          "  <groupId>com.example</groupId>\n" +
          "  <artifactId>fake-recipe</artifactId>\n" +
          "  <version>1.0</version>\n" +
          "  <dependencies>\n" +
          "    <dependency>\n" +
          "      <groupId>org.jetbrains</groupId>\n" +
          "      <artifactId>annotations</artifactId>\n" +
          "      <version>RELEASE</version>\n" +
          "      <scope>runtime</scope>\n" +
          "    </dependency>\n" +
          "  </dependencies>\n" +
          "</project>\n"));
        repo.put("/com/example/fake-recipe/1.0/fake-recipe-1.0.jar", emptyJar());
        // org.jetbrains:annotations, whose metadata names 26.1.0 as its release
        repo.put("/org/jetbrains/annotations/maven-metadata.xml", utf8(
          "<metadata>\n" +
          "  <groupId>org.jetbrains</groupId>\n" +
          "  <artifactId>annotations</artifactId>\n" +
          "  <versioning>\n" +
          "    <latest>26.1.0</latest>\n" +
          "    <release>26.1.0</release>\n" +
          "    <versions>\n" +
          "      <version>26.0.2</version>\n" +
          "      <version>26.1.0</version>\n" +
          "    </versions>\n" +
          "    <lastUpdated>20261201000000</lastUpdated>\n" +
          "  </versioning>\n" +
          "</metadata>\n"));
        repo.put("/org/jetbrains/annotations/26.1.0/annotations-26.1.0.pom", utf8(
          "<project>\n" +
          "  <modelVersion>4.0.0</modelVersion>\n" +
          "  <groupId>org.jetbrains</groupId>\n" +
          "  <artifactId>annotations</artifactId>\n" +
          "  <version>26.1.0</version>\n" +
          "</project>\n"));
        repo.put("/org/jetbrains/annotations/26.1.0/annotations-26.1.0.jar", emptyJar());

        List<String> requests = new CopyOnWriteArrayList<>();
        List<Throwable> downloadErrors = new CopyOnWriteArrayList<>();

        HeldCertificate certificate = new HeldCertificate.Builder()
          .addSubjectAlternativeName(InetAddress.getByName("localhost").getCanonicalHostName())
          .build();
        try (MockWebServer artifactory = new MockWebServer()) {
            artifactory.useHttps(new HandshakeCertificates.Builder().heldCertificate(certificate).build()
              .sslSocketFactory(), false);
            artifactory.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String path = Objects.requireNonNull(request.getPath());
                    requests.add(request.getMethod() + " " + path);
                    byte[] body = repo.get(path);
                    if (body == null) {
                        return new MockResponse().setResponseCode(404);
                    }
                    MockResponse response = new MockResponse().setResponseCode(200);
                    return "HEAD".equals(request.getMethod()) ?
                      response.setHeader("Content-Length", String.valueOf(body.length)) :
                      response.setBody(new Buffer().write(body));
                }
            });
            artifactory.start();

            HandshakeCertificates trust = new HandshakeCertificates.Builder()
              .addTrustedCertificate(certificate.certificate())
              .build();
            OkHttpSender httpSender = new OkHttpSender(new OkHttpClient.Builder()
              .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager())
              .build());

            InMemoryExecutionContext ctx = new InMemoryExecutionContext(Throwable::printStackTrace);
            HttpSenderExecutionContextView.view(ctx).setHttpSender(httpSender);
            MavenExecutionContextView.view(ctx)
              .setPomCache(new InMemoryMavenPomCache())
              // Keep ~/.m2 out of it, so every artifact comes from the local Artifactory
              .setLocalRepository(MavenRepository.builder().id("local")
                .uri(emptyLocalRepository.toUri().toString()).knownToExist(true).build())
              .setMirrors(Collections.singletonList(new MavenRepositoryMirror(
                "artifactory", artifactory.url("/").toString(), "*", null, null, null)));

            MavenArtifactDownloader downloader = new MavenArtifactDownloader(
              new LocalMavenArtifactCache(artifactCache), null, httpSender, downloadErrors::add, ctx);

            try (MavenRecipeBundleResolver resolver =
                   new MavenRecipeBundleResolver(ctx, downloader, RecipeClassLoader::new)) {
                MavenRecipeBundleReader reader = (MavenRecipeBundleReader) resolver.resolve(
                  new RecipeBundle("maven", "com.example:fake-recipe", "1.0", null, null));

                List<Path> classpath;
                try {
                    classpath = reader.classpath();
                } finally {
                    System.out.println("Requests:\n  " + String.join("\n  ", requests));
                    downloadErrors.forEach(e -> System.out.println("Download error: " + e.getMessage()));
                }

                assertThat(classpath)
                  .extracting(p -> p.getFileName().toString())
                  .contains("fake-recipe-1.0.jar", "annotations-26.1.0.jar");
            }
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] emptyJar() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        try (JarOutputStream jar = new JarOutputStream(bytes, manifest)) {
            jar.putNextEntry(new JarEntry("META-INF/rewrite/"));
            jar.closeEntry();
        }
        return bytes.toByteArray();
    }
}
