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

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.LockFileRegeneration.Kind;
import org.openrewrite.javascript.internal.LockFileRegeneration.Result;
import org.openrewrite.javascript.internal.lock.Host;
import org.openrewrite.javascript.internal.lock.RootRelativePath;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A project real pnpm installed with {@code install --lockfile-only} against a stub registry, in
 * {@code src/test/resources/pnpm/pnpm<major>/<name>/}: the files it ran over, the packuments the registry served in
 * full ({@code packuments-full.json}) and abbreviated ({@code packuments-abbreviated.json}), and in {@code outcomes/}
 * what each release wrote ({@code <release>.yaml}, beside it the pnpm-workspace.yaml it changed in {@code
 * <release>.workspace.yaml}) or failed with ({@code <release>.err}). Each {@code package.json}
 * is stored as {@code package.json.fixture}, so that tools building the repository don't install the recordings.
 * The stub registry the project's {@code .npmrc} names is the user's too, as the recorder's HOME {@code .npmrc} names
 * it, and {@code .recording-env} holds the environment variables the recorder set, if any. Where the outcome depends
 * on the recorder's machine, {@code .recording-host} holds its {@code nodeVersion}, {@code os} and {@code cpu}. Where
 * pnpm ran in a workspace member that installs into its own lock, {@code .recording-dir} names that member's
 * directory, which holds the lock.
 */
final class PnpmRecording {
    private static final String MANIFEST = "package.json.fixture";
    private static final String RECORDING_ENV = ".recording-env";
    private static final String RECORDING_HOST = ".recording-host";
    private static final String RECORDING_DIR = ".recording-dir";
    private static final Pattern PNPM_ERROR = Pattern.compile("ERR_PNPM_[A-Z0-9_]+");
    private static final Pattern PNPM_MESSAGE = Pattern.compile("ERROR\\W+(.+)");
    private static final Pattern USER_REGISTRY = Pattern.compile("(?m)^registry=http://localhost:\\d+/$");

    private final Path dir;

    private PnpmRecording(Path dir) {
        this.dir = dir;
    }

    /**
     * The recording at {@code path} under {@code src/test/resources/pnpm/}, such as {@code pnpm10/libc-manifest}.
     */
    static PnpmRecording of(String path) {
        URL url = PnpmRecording.class.getResource("/pnpm/" + path);
        if (url == null) {
            throw new IllegalArgumentException(path);
        }
        try {
            return new PnpmRecording(Paths.get(url.toURI()));
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(path, e);
        }
    }

    /**
     * The recording at {@code path} regenerated as {@code version}: the files it wrote, or a failure of pnpm's own
     * where it failed, its error code or message where it printed one.
     */
    static void assertRecorded(String path, String version) {
        PnpmRecording recording = of(path);
        Result result = recording.regenerate(version);
        String lock = recording.lock(version);
        if (lock != null) {
            assertThat(result.isSuccess()).as(result.getErrorMessage()).isTrue();
            assertThat(result.getLockFileContent()).isEqualTo(lock);
            assertThat(result.getFiles()).isEqualTo(recording.files(version));
            return;
        }
        assertThat(result.getFailure()).as(result.getLockFileContent()).isNotNull();
        String error = recording.error(version);
        if (error == null) {
            assertThat(result.getFailure().getKind()).as(result.getFailure().getDetail()).isEqualTo(Kind.PM_FAILS);
        } else {
            assertThat(result.getFailure().getKind()).isNotEqualTo(Kind.CANNOT_KNOW);
            assertThat(result.getFailure().getDetail()).contains(error);
        }
    }

    /**
     * The regeneration of the recorded project as {@code version} installs it.
     */
    Result regenerate(String version) {
        Map<String, String> manifests = new LinkedHashMap<>();
        Map<String, String> files = new LinkedHashMap<>();
        String lockDir = lockDir();
        String lockFile = lockDir.isEmpty() ? "pnpm-lock.yaml" : lockDir + "/pnpm-lock.yaml";
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : walk.filter(Files::isRegularFile).sorted().collect(Collectors.toList())) {
                String relative = dir.relativize(path).toString().replace('\\', '/');
                if (relative.startsWith("outcomes/") || relative.startsWith("packuments-") ||
                    lockFile.equals(relative) || RECORDING_ENV.equals(relative) || RECORDING_HOST.equals(relative) ||
                    RECORDING_DIR.equals(relative)) {
                    continue;
                }
                if (relative.equals(MANIFEST) || relative.endsWith("/" + MANIFEST)) {
                    manifests.put(relative.equals(MANIFEST) ? "" :
                            relative.substring(0, relative.length() - MANIFEST.length() - 1), read(path));
                } else {
                    files.put(relative, read(path));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Map<String, String> full = packuments("packuments-full.json");
        Map<String, String> abbreviated = packuments("packuments-abbreviated.json");
        PnpmLockRegenerator.Inputs inputs = PnpmLockRegenerator.Inputs.builder()
          .lock(Files.isRegularFile(dir.resolve(lockFile)) ? read(dir.resolve(lockFile)) : null)
          .lockDir(lockDir)
          .manifests(manifests)
          .files(files)
          .paths(PnpmScenarios.paths(files, manifests, lockDir))
          .env(properties(RECORDING_ENV))
          .host(recordingHost())
          .userNpmrc(userNpmrc(files.get(".npmrc")))
          .now(Instant.parse("2026-11-25T00:00:00Z"))
          .release(PnpmRelease.of(version))
          .build();
        return new PnpmLockRegenerator(inputs, new RegistryMetadata() {
            @Override
            public @Nullable String packument(String registry, String name, boolean fullMetadata) {
                String packument = (fullMetadata ? full : abbreviated).get(name);
                return packument != null ? packument : (fullMetadata ? abbreviated : full).get(name);
            }

            @Override
            public @Nullable String attestations(String registry, String name, String version) {
                return null;
            }

            @Override
            public @Nullable String document(String url) {
                return null;
            }
        }).regenerate();
    }

    /**
     * The lock {@code version} wrote, null where it failed.
     */
    @Nullable
    String lock(String version) {
        Path lock = dir.resolve("outcomes/" + version + ".yaml");
        return Files.isRegularFile(lock) ? read(lock) : null;
    }

    /**
     * The files {@code version} wrote beside the lock, by path from the lock's directory.
     */
    Map<String, String> files(String version) {
        Path workspace = dir.resolve("outcomes/" + version + ".workspace.yaml");
        return Files.isRegularFile(workspace) ? Collections.singletonMap(RootRelativePath.relative(lockDir(),
          "pnpm-workspace.yaml"), read(workspace)) : Collections.emptyMap();
    }

    private String lockDir() {
        return Files.isRegularFile(dir.resolve(RECORDING_DIR)) ? read(dir.resolve(RECORDING_DIR)).trim() : "";
    }

    /**
     * The pnpm error code {@code version} failed with, or its message where it gave no code, null where it printed
     * no error.
     */
    @Nullable
    String error(String version) {
        String err = read(dir.resolve("outcomes/" + version + ".err"));
        Matcher m = PNPM_ERROR.matcher(err);
        if (m.find()) {
            return m.group();
        }
        Matcher message = PNPM_MESSAGE.matcher(err);
        // the port names a file from the project's root, where pnpm names it in full
        return message.find() ? message.group(1).trim().replace("/project/", "") : null;
    }

    private Host recordingHost() {
        Map<String, String> host = properties(RECORDING_HOST);
        return host.isEmpty() ? Host.UNKNOWN : Host.builder().nodeVersion(host.get("nodeVersion")).os(host.get("os"))
          .cpu(host.get("cpu")).build();
    }

    // one NAME=value a line, none without the file
    private Map<String, String> properties(String name) {
        Path file = dir.resolve(name);
        Map<String, String> env = new LinkedHashMap<>();
        if (Files.isRegularFile(file)) {
            for (String line : read(file).split("\n")) {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    env.put(line.substring(0, eq), line.substring(eq + 1));
                }
            }
        }
        return env;
    }

        // the recorder's HOME .npmrc, which names the stub registry the project's .npmrc does
    private static @Nullable String userNpmrc(@Nullable String npmrc) {
        if (npmrc == null) {
            return null;
        }
        Matcher registry = USER_REGISTRY.matcher(npmrc);
        return registry.find() ? registry.group() + "\n" : null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> packuments(String file) {
        Path path = dir.resolve(file);
        if (!Files.isRegularFile(path)) {
            return Collections.emptyMap();
        }
        Map<String, String> packuments = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> entry :
                ((Map<String, @Nullable Object>) Js.jsonParse(read(path))).entrySet()) {
            packuments.put(entry.getKey(), Js.jsonStringify(entry.getValue()));
        }
        return packuments;
    }

    private static String read(Path path) {
        try {
            return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
