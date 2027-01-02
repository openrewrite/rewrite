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
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.ipc.http.HttpUrlConnectionSender;
import org.openrewrite.maven.ChangePropertyValue;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenParser;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Scope;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Resolution runs while parsing and inside recipes, neither of which may write files.
 */
class NoFilesWrittenTest {

    @Test
    void parsingAndResolvingAgainWriteNoFiles(@TempDir Path dir) throws Exception {
        // The JDK reads java.io.tmpdir once, so this needs its own JVM
        Path temp = Files.createDirectory(dir.resolve("tmp"));
        Path work = Files.createDirectory(dir.resolve("work"));
        Path log = dir.resolve("log.txt");
        Process process = new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.io.tmpdir=" + temp, "-Duser.home=" + dir.resolve("home"),
                "-cp", System.getProperty("java.class.path"), Resolve.class.getName())
                .directory(work.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            assertThat(process.waitFor(2, TimeUnit.MINUTES)).as("finished in time").isTrue();
        } finally {
            process.destroyForcibly();
        }

        assertThat(process.exitValue()).as(() -> read(log)).isZero();
        assertThat(filesIn(temp)).isEmpty();
        assertThat(filesIn(work)).isEmpty();
    }

    private static List<Path> filesIn(Path dir) throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(f -> !f.equals(dir)).collect(toList());
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            return e.toString();
        }
    }

    static class Resolve {
        public static void main(String[] args) throws Exception {
            try (MockMavenServer server = new MockMavenServer()) {
                server.pom("g", "external-parent", "1", pom("external-parent", "1", "<packaging>pom</packaging>"))
                        .pom("g", "bom", "1", pom("bom", "1", "<packaging>pom</packaging>"))
                        .pom("g", "plain", "1", pom("plain", "1", dependency("transitive", "[1,2)")))
                        .pom("g", "plain", "2", pom("plain", "2", dependency("transitive", "[1,2)")))
                        .pom("g", "transitive", "1.5", pom("transitive", "1.5", ""))
                        .metadata("g", "transitive", versions("1.5"))
                        .pom("g", "released", "3", pom("released", "3", ""))
                        .metadata("g", "released", versions("3"))
                        .snapshotPom("g", "snap", "1-SNAPSHOT", "1-20260101.000000-1", pom("snap", "1-SNAPSHOT", ""))
                        .metadata("g", "snap/1-SNAPSHOT", "<metadata><versioning><snapshot><timestamp>20260101.000000</timestamp>" +
                                "<buildNumber>1</buildNumber></snapshot></versioning></metadata>");

                InMemoryExecutionContext ctx = new InMemoryExecutionContext(t -> {
                    throw new IllegalStateException(t);
                });
                HttpSenderExecutionContextView.view(ctx).setHttpSender(new HttpUrlConnectionSender());
                MavenExecutionContextView.view(ctx)
                        .setAddLocalRepository(false)
                        .setAddCentralRepository(false)
                        .setRepositories(List.of(MavenRepository.builder().id("mock").uri(server.baseUrl()).build()));

                List<SourceFile> poms = MavenParser.builder().build().parseInputs(List.of(
                        Parser.Input.fromString(Paths.get("pom.xml"), project("root", "g", "external-parent", "1",
                                "<version>1</version><packaging>pom</packaging><modules><module>module</module></modules>" +
                                "<properties><plain>1</plain></properties><dependencyManagement><dependencies><dependency><groupId>g</groupId>" +
                                "<artifactId>bom</artifactId><version>1</version><type>pom</type><scope>import</scope>" +
                                "</dependency></dependencies></dependencyManagement>")),
                        Parser.Input.fromString(Paths.get("module/pom.xml"), project("module", "g", "root", "1",
                                "<dependencies>" + dependencyTag("plain", "${plain}") + dependencyTag("released", "RELEASE") +
                                dependencyTag("snap", "1-SNAPSHOT") + "</dependencies>"))
                ), null, ctx).collect(toList());
                check(poms.get(1), "plain:1", "transitive:1.5", "released:3", "snap:1-SNAPSHOT");

                List<SourceFile> changed = new ChangePropertyValue("plain", "2", false, false)
                        .run(new InMemoryLargeSourceSet(poms), ctx).getChangeset().getAllResults().stream()
                        .map(r -> r.getAfter()).collect(toList());
                if (changed.isEmpty()) {
                    throw new IllegalStateException("The recipe changed nothing");
                }
            }
            System.exit(0);
        }

        private static void check(SourceFile pom, String... expected) {
            MavenResolutionResult result = pom.getMarkers().findFirst(MavenResolutionResult.class)
                    .orElseThrow(() -> new IllegalStateException(pom.printAll()));
            List<String> resolved = result.getDependencies().get(Scope.Compile).stream()
                    .map(d -> d.getArtifactId() + ":" + d.getVersion()).collect(toList());
            if (!resolved.containsAll(List.of(expected))) {
                throw new IllegalStateException("Resolved " + resolved);
            }
        }

        private static String project(String artifactId, String parentGroup, String parent, String parentVersion, String body) {
            return "<project><modelVersion>4.0.0</modelVersion><parent><groupId>" + parentGroup + "</groupId><artifactId>" + parent +
                    "</artifactId><version>" + parentVersion + "</version></parent><artifactId>" + artifactId + "</artifactId>" + body + "</project>";
        }

        private static String pom(String artifactId, String version, String body) {
            return "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>" + artifactId +
                    "</artifactId><version>" + version + "</version>" + body + "</project>";
        }

        private static String dependency(String artifactId, String version) {
            return "<dependencies>" + dependencyTag(artifactId, version) + "</dependencies>";
        }

        private static String dependencyTag(String artifactId, String version) {
            return "<dependency><groupId>g</groupId><artifactId>" + artifactId + "</artifactId><version>" + version + "</version></dependency>";
        }

        private static String versions(String version) {
            return "<metadata><versioning><latest>" + version + "</latest><release>" + version + "</release><versions><version>" +
                    version + "</version></versions></versioning></metadata>";
        }
    }
}
