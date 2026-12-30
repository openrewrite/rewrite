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
package org.openrewrite.gradle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.gradle.LibraryClasspath.Artifact;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.test.MockHttpSender;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;

class LibraryClasspathTest {

    private static final MavenRepository REPOSITORY = MavenRepository.builder()
      .id("example").uri("https://repo.example.com/maven").knownToExist(true).build();

    /**
     * What the repository holds, by path.
     */
    private final Map<String, String> repository = new HashMap<>();

    /**
     * Gradle downloads files on several threads.
     */
    private final List<String> downloads = new CopyOnWriteArrayList<>();

    @TempDir
    Path gradleUserHome;

    @Test
    void libraryAndWhatItBringsIn() throws Exception {
        pom("app", "1.0", dependency("lib", "1.0") + dependency("util", "1.0"));
        jar("app", "1.0", "app-1.0.jar");
        pom("lib", "1.0", dependency("util", "2.0"));
        jar("lib", "1.0", "lib-1.0.jar");
        pom("util", "1.0", "");
        jar("util", "1.0", "util-1.0.jar");
        pom("util", "2.0", "");
        jar("util", "2.0", "util-2.0.jar");

        LibraryClasspath classpath = resolve("app", "1.0");

        assertThat(classpath.getFailures()).isEmpty();
        assertThat(files(classpath)).containsExactlyInAnyOrder("app:1.0 app-1.0.jar", "lib:1.0 lib-1.0.jar", "util:2.0 util-2.0.jar");
        for (Artifact artifact : classpath.getArtifacts()) {
            assertThat(artifact.getFile()).startsWith(gradleUserHome).hasContent(artifact.getFile().getFileName().toString());
        }
    }

    @Test
    void fileNamedByModuleMetadata() {
        // As Guava publishes its -android version, whose metadata names the -jre jar for a standard JVM
        repository.put("com/example/guava/1.0-android/guava-1.0-android.pom", """
          <project>
              <!-- do_not_remove: published-with-gradle-metadata -->
              <modelVersion>4.0.0</modelVersion>
              <groupId>com.example</groupId>
              <artifactId>guava</artifactId>
              <version>1.0-android</version>
          </project>
          """);
        repository.put("com/example/guava/1.0-android/guava-1.0-android.module", """
          {
            "formatVersion": "1.1",
            "component": {"group": "com.example", "module": "guava", "version": "1.0-android", "attributes": {"org.gradle.status": "release"}},
            "variants": [
              {
                "name": "androidRuntimeElements",
                "attributes": {"org.gradle.category": "library", "org.gradle.usage": "java-runtime", "org.gradle.libraryelements": "jar",
                  "org.gradle.dependency.bundling": "external", "org.gradle.jvm.environment": "android"},
                "files": [{"name": "guava-1.0-android.jar", "url": "guava-1.0-android.jar"}]
              },
              {
                "name": "jreRuntimeElements",
                "attributes": {"org.gradle.category": "library", "org.gradle.usage": "java-runtime", "org.gradle.libraryelements": "jar",
                  "org.gradle.dependency.bundling": "external", "org.gradle.jvm.environment": "standard-jvm"},
                "files": [{"name": "guava-1.0-jre.jar", "url": "../1.0-jre/guava-1.0-jre.jar"}]
              }
            ]
          }
          """);
        jar("guava", "1.0-android", "guava-1.0-android.jar");
        jar("guava", "1.0-jre", "guava-1.0-jre.jar");

        assertThat(files(resolve("guava", "1.0-android"))).containsExactly("guava:1.0-android guava-1.0-jre.jar");
    }

    @Test
    void classifiersThatDependentsAskFor() {
        pom("app", "1.0", dependency("epoll", "1.0", "<classifier>linux-x86_64</classifier>") +
          dependency("epoll", "1.0", "<classifier>linux-aarch_64</classifier>"));
        jar("app", "1.0", "app-1.0.jar");
        pom("epoll", "1.0", "");
        jar("epoll", "1.0", "epoll-1.0.jar");
        jar("epoll", "1.0", "epoll-1.0-linux-x86_64.jar");
        jar("epoll", "1.0", "epoll-1.0-linux-aarch_64.jar");

        assertThat(files(resolve("app", "1.0"))).containsExactlyInAnyOrder("app:1.0 app-1.0.jar",
          "epoll:1.0 epoll-1.0-linux-x86_64.jar", "epoll:1.0 epoll-1.0-linux-aarch_64.jar");
    }

    @Test
    void missingModulesAndFilesDontKeepOthersFromResolving() {
        pom("app", "1.0", dependency("gone", "1.0") + dependency("bundle", "1.0"));
        jar("app", "1.0", "app-1.0.jar");
        // Its POM says it is a jar, but only what it depends on was published
        pom("bundle", "1.0", dependency("lib", "1.0"));
        pom("lib", "1.0", "");
        jar("lib", "1.0", "lib-1.0.jar");

        LibraryClasspath classpath = resolve("app", "1.0");

        assertThat(files(classpath)).containsExactlyInAnyOrder("app:1.0 app-1.0.jar", "lib:1.0 lib-1.0.jar");
        assertThat(classpath.getFailures())
          .anySatisfy(failure -> assertThat(failure).contains("com.example:gone:1.0"))
          .anySatisfy(failure -> assertThat(failure).contains("bundle-1.0.jar"))
          .hasSize(2);
    }

    @Test
    void laterResolutionReusesDownloads() {
        pom("app", "1.0", dependency("lib", "1.0"));
        jar("app", "1.0", "app-1.0.jar");
        pom("lib", "1.0", "");
        jar("lib", "1.0", "lib-1.0.jar");
        List<String> first = files(resolve("app", "1.0"));
        assertThat(downloads).contains("com/example/lib/1.0/lib-1.0.jar");
        downloads.clear();

        assertThat(files(resolve("app", "1.0"))).isEqualTo(first);
        assertThat(downloads).filteredOn(path -> path.endsWith(".jar")).isEmpty();
    }

    private LibraryClasspath resolve(String artifactId, String version) {
        ExecutionContext ctx = new InMemoryExecutionContext();
        MavenExecutionContextView.view(ctx).setPomCache(new InMemoryMavenPomCache());
        HttpSenderExecutionContextView.view(ctx).setHttpSender(this::respond);
        return LibraryClasspath.resolve(new GroupArtifactVersion("com.example", artifactId, version),
          singletonList(REPOSITORY), gradleUserHome, ctx);
    }

    private static List<String> files(LibraryClasspath classpath) {
        return classpath.getArtifacts().stream()
          .map(a -> a.getModule().getArtifactId() + ':' + a.getModule().getVersion() + ' ' + a.getFile().getFileName())
          .toList();
    }

    private void pom(String artifactId, String version, String dependencies) {
        repository.put("com/example/%1$s/%2$s/%1$s-%2$s.pom".formatted(artifactId, version), """
          <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>com.example</groupId>
              <artifactId>%s</artifactId>
              <version>%s</version>
              <dependencies>%s</dependencies>
          </project>
          """.formatted(artifactId, version, dependencies));
    }

    private static String dependency(String artifactId, String version, String... elements) {
        return "<dependency><groupId>com.example</groupId><artifactId>%s</artifactId><version>%s</version>%s</dependency>"
          .formatted(artifactId, version, String.join("", elements));
    }

    /**
     * A file whose content is its name.
     */
    private void jar(String artifactId, String version, String name) {
        repository.put("com/example/%s/%s/%s".formatted(artifactId, version, name), name);
    }

    private HttpSender.Response respond(HttpSender.Request request) {
        String path = request.getUrl().toString().substring(REPOSITORY.getUri().length() + 1);
        String content = repository.get(path);
        if (content == null) {
            return new MockHttpSender(404).send(request);
        }
        if (request.getMethod() == HttpSender.Method.GET) {
            downloads.add(path);
        }
        return new MockHttpSender(() -> new ByteArrayInputStream(content.getBytes(UTF_8))).send(request);
    }
}
