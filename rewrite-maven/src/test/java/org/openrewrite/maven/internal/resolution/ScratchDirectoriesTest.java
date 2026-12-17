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
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomXml;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.dependencies;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.rootPom;

/**
 * Each {@code ExecutionContext} that resolves dependencies gets scratch directories for Maven Resolver. They must be
 * deleted once the context is gone, or a long-running process fills {@code java.io.tmpdir} with them.
 */
@Isolated("counts scratch directories in java.io.tmpdir, which other tests create too")
class ScratchDirectoriesTest {
    private static final String G = "org.example";

    @TempDir
    Path tmp;

    @Test
    void scratchDirectoriesDoNotGrowWithExecutionContexts() throws Exception {
        // A parent pom, so Maven Resolver writes it to the local repository in the session scratch directory
        Path parent = Files.createDirectories(tmp.resolve("repo/org/example/parent/1.0"));
        Files.writeString(parent.resolve("parent-1.0.pom"),
          pomXml(G, "parent", "1.0", "<packaging>pom</packaging>"));
        Path dep = Files.createDirectories(tmp.resolve("repo/org/example/dep/1.0"));
        Files.writeString(dep.resolve("dep-1.0.pom"), """
          <project>
              <modelVersion>4.0.0</modelVersion>
              <parent>
                  <groupId>org.example</groupId>
                  <artifactId>parent</artifactId>
                  <version>1.0</version>
              </parent>
              <artifactId>dep</artifactId>
          </project>
          """);
        Files.write(dep.resolve("dep-1.0.jar"), new byte[]{1});
        MavenRepository repo = MavenRepository.builder().id("repo")
          .uri(tmp.resolve("repo").toUri().toString()).knownToExist(true).build();

        // Other test JVMs may resolve at the same time, so follow the directories that appear rather than a count
        Set<Path> before = scratchDirectories();
        int contexts = 8;
        for (int i = 0; i < contexts; i++) {
            resolve(repo);
        }
        Set<Path> created = new HashSet<>(scratchDirectories());
        created.removeAll(before);
        assertThat(created)
          .as("each context made its own scratch directories")
          .hasSizeGreaterThanOrEqualTo(contexts);

        // Once the contexts are garbage collected, the next context to resolve deletes their scratch directories.
        // Resolution runs in its own class loader, so a new context is what reaches its copy of ScratchDirectories.
        for (int i = 0; i < 20 && remaining(created) >= contexts; i++) {
            System.gc();
            Thread.sleep(100);
            resolve(repo);
        }
        assertThat(remaining(created))
          .as("scratch directories left behind by %d execution contexts", contexts)
          .isLessThan(contexts);
    }

    private static long remaining(Set<Path> dirs) {
        return dirs.stream().filter(Files::exists).count();
    }

    private void resolve(MavenRepository repo) {
        SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
          rootPom(dependencies(G + ":dep:1.0")), ctx -> ctx.setRepositories(List.of(repo)), tmp);
        assertThat(resolution.failed()).isFalse();
    }

    /**
     * The scratch directories in {@code java.io.tmpdir}, whether directly in it or under the one root a JVM makes.
     */
    private static Set<Path> scratchDirectories() throws IOException {
        Set<Path> found = new HashSet<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(Paths.get(System.getProperty("java.io.tmpdir")))) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (isScratch(name)) {
                    found.add(entry);
                } else if (name.startsWith("rewrite-maven-scratch-") && Files.isDirectory(entry)) {
                    try (DirectoryStream<Path> scratch = Files.newDirectoryStream(entry)) {
                        for (Path dir : scratch) {
                            if (isScratch(dir.getFileName().toString())) {
                                found.add(dir);
                            }
                        }
                    } catch (NoSuchFileException ignored) {
                        // Another JVM's root, deleted as that JVM exited
                    }
                }
            }
        }
        return found;
    }

    private static boolean isScratch(String name) {
        return name.startsWith("rewrite-maven-collect-") || name.startsWith("rewrite-maven-session-");
    }
}
