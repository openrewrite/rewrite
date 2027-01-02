/*
 * Copyright 2027 the original author or authors.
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
package org.openrewrite.gradle.internal.plugins;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginJarTest {
    private static final GroupArtifactVersion PLUGIN = new GroupArtifactVersion("com.example", "example-plugin", "1.0");
    private static final String POM = """
      <project>
        <modelVersion>4.0.0</modelVersion>
        <groupId>com.example</groupId>
        <artifactId>example-plugin</artifactId>
        <version>1.0</version>
      </project>
      """;

    private final List<Integer> sent = new ArrayList<>();

    @ParameterizedTest
    @ValueSource(ints = {0, 5_000})
    void readsOnlyPartsOfTheJar(int otherFiles) throws Exception {
        byte[] content = jar(otherFiles);
        PluginJar jar = jar(content, true);
        assertThat(jar.properties("versions.properties")).containsEntry("tool", "4.9.5");
        assertThat(jar.properties("missing.properties")).isNull();
        assertThat(jar.pluginIds()).containsExactly("com.example.plugin");
        assertThat(jar.constant(Constants.class.getName(), "VERSION")).isEqualTo("1.22.1");
        assertThat(jar.constant(Constants.class.getName(), "MISSING")).isNull();
        assertThat(jar.onlyVersionIn(Constants.class.getName())).isEqualTo("1.18.48");
        assertThat(sent.stream().mapToInt(Integer::intValue).sum()).isLessThan(content.length / 2);
    }

    @Test
    void readsAllOfTheJarOnceWithoutRangeRequests() throws Exception {
        byte[] content = jar(0);
        PluginJar jar = jar(content, false);
        assertThat(jar.properties("versions.properties")).containsEntry("tool", "4.9.5");
        assertThat(jar.pluginIds()).containsExactly("com.example.plugin");
        assertThat(sent).containsExactly(content.length);
    }

    @Test
    void notAJar() {
        PluginJar jar = jar("<html>Sign in</html>".getBytes(UTF_8), false);
        assertThatThrownBy(() -> jar.properties("versions.properties")).isInstanceOf(MavenDownloadingException.class);
    }

    private PluginJar jar(byte[] content, boolean ranges) {
        HttpSender sender = request -> {
            String path = request.getUrl().getPath();
            if (path.endsWith(".pom")) {
                return response(200, POM.getBytes(UTF_8), emptyMap());
            } else if (!path.endsWith("/com/example/example-plugin/1.0/example-plugin-1.0.jar")) {
                return response(404, new byte[0], emptyMap());
            } else if (!ranges) {
                sent.add(content.length);
                return response(200, content, emptyMap());
            }
            String[] range = request.getRequestHeaders().get("Range").substring("bytes=".length()).split("-");
            int start = range[0].isEmpty() ? Math.max(0, content.length - Integer.parseInt(range[1])) : Integer.parseInt(range[0]);
            int end = range[0].isEmpty() ? content.length : Integer.parseInt(range[1]) + 1;
            sent.add(end - start);
            return response(206, Arrays.copyOfRange(content, start, end), Map.of("Content-Range",
              singletonList("bytes " + start + "-" + (end - 1) + "/" + content.length)));
        };
        ExecutionContext ctx = HttpSenderExecutionContextView.view(new InMemoryExecutionContext()).setHttpSender(sender);
        return PluginJar.of(PLUGIN, singletonList(MavenRepository.builder().id("test").uri("https://repo.example.com/m2")
          .releases(true).snapshots(false).knownToExist(true).build()), ctx);
    }

    private static HttpSender.Response response(int code, byte[] body, Map<String, List<String>> headers) {
        return new HttpSender.Response(code, new ByteArrayInputStream(body), headers, () -> {
        });
    }

    private static byte[] jar(int otherFiles) throws IOException {
        ByteArrayOutputStream jar = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(jar)) {
            add(zip, "versions.properties", "tool=4.9.5".getBytes(UTF_8));
            String constants = Constants.class.getName().replace('.', '/') + ".class";
            add(zip, constants, Constants.class.getClassLoader().getResourceAsStream(constants).readAllBytes());
            byte[] filler = new byte[200_000];
            new Random(0).nextBytes(filler);
            for (int i = 0; i < 5; i++) {
                add(zip, "filler" + i, filler);
            }
            for (int i = 0; i < otherFiles; i++) {
                add(zip, "other/file" + i, new byte[0]);
            }
            add(zip, "META-INF/gradle-plugins/com.example.plugin.properties", "implementation-class=Example".getBytes(UTF_8));
        }
        return jar.toByteArray();
    }

    private static void add(ZipOutputStream zip, String name, byte[] content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content);
        zip.closeEntry();
    }

    @SuppressWarnings("unused")
    static class Constants {
        static final String VERSION = "1.22.1";

        static String lombok() {
            return "1.18.48";
        }
    }
}
