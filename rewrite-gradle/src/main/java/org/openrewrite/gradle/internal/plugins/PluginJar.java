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

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.gradle.internal.DependencyPlan;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

import static java.util.Objects.requireNonNull;

/**
 * The jar of one version of a Gradle plugin. Reads single files with range requests, so that a repository doesn't have to
 * send the whole jar. Nothing is written to disk.
 */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public class PluginJar {
    private static final Pattern VERSION = Pattern.compile("\\d+(\\.\\d+)+([.-][0-9A-Za-z.-]+)?");

    private static final String DESCRIPTORS = "META-INF/gradle-plugins/";

    // Holds the list of files of most plugins
    private static final int TAIL = 16 * 1024;
    private static final int END_OF_DIRECTORY = 22;
    private static final int LOCAL_HEADER = 30;
    private static final int DIRECTORY_HEADER = 46;
    private static final int DEFLATED = 8;

    @Getter
    private final GroupArtifactVersion module;
    private final List<MavenRepository> repositories;
    private final ExecutionContext ctx;

    private @Nullable MavenRepository repository;
    private @Nullable String url;

    // The last bytes of the jar, or all of it if the repository doesn't support range requests
    private byte @Nullable [] tail;
    private int tailStart;
    private @Nullable Map<String, int[]> files;

    public static PluginJar of(GroupArtifactVersion module, List<MavenRepository> repositories, ExecutionContext ctx) {
        return DependencyPlan.askOnce("jar of " + module, () -> new PluginJar(module, repositories, ctx), ctx);
    }

    /**
     * @return The module that a plugin's marker artifact stands for.
     */
    static GroupArtifactVersion module(GroupArtifactVersion marker, List<MavenRepository> repositories,
                                       ExecutionContext ctx) throws MavenDownloadingException {
        List<Dependency> dependencies = new MavenPomDownloader(ctx).download(marker, null, null, repositories).getDependencies();
        if (dependencies.isEmpty()) {
            throw new MavenDownloadingException("The plugin marker has no dependency", null, marker);
        }
        return dependencies.get(0).getGav();
    }

    /**
     * @return The properties in a file of the jar, or null if it doesn't have that file.
     */
    public @Nullable Properties properties(String path) throws MavenDownloadingException {
        byte[] file = read(path);
        if (file == null) {
            return null;
        }
        Properties properties = new Properties();
        try {
            properties.load(new ByteArrayInputStream(file));
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
        return properties;
    }

    /**
     * @return The value of a class's {@code static final String} field, or null if there is no such class or field.
     */
    public @Nullable String constant(String className, String fieldName) throws MavenDownloadingException {
        byte[] file = read(className.replace('.', '/') + ".class");
        if (file == null) {
            return null;
        }
        String[] constant = new String[1];
        new ClassReader(file).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public @Nullable FieldVisitor visitField(int access, String name, String descriptor, @Nullable String signature, @Nullable Object value) {
                if (name.equals(fieldName) && value instanceof String) {
                    constant[0] = (String) value;
                }
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return constant[0];
    }

    /**
     * @return The only version that the code of a class has in it, or null if it has none or several.
     */
    public @Nullable String onlyVersionIn(String className) throws MavenDownloadingException {
        byte[] file = read(className.replace('.', '/') + ".class");
        if (file == null) {
            return null;
        }
        Set<String> versions = new HashSet<>();
        new ClassReader(file).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, @Nullable String signature, String @Nullable [] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitLdcInsn(Object value) {
                        if (value instanceof String && VERSION.matcher((String) value).matches()) {
                            versions.add((String) value);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return versions.size() == 1 ? versions.iterator().next() : null;
    }

    /**
     * @return The ids of the plugins in the jar.
     */
    Set<String> pluginIds() throws MavenDownloadingException {
        Set<String> pluginIds = new HashSet<>();
        try {
            for (String path : files().keySet()) {
                if (path.startsWith(DESCRIPTORS) && path.endsWith(".properties")) {
                    pluginIds.add(path.substring(DESCRIPTORS.length(), path.length() - ".properties".length()));
                }
            }
        } catch (IOException | RuntimeException e) {
            throw new MavenDownloadingException("Unable to read the plugin's jar: " + e.getMessage(), e, module);
        }
        return pluginIds;
    }

    private byte @Nullable [] read(String path) throws MavenDownloadingException {
        try {
            int[] file = files().get(path);
            if (file == null) {
                return null;
            }
            int method = file[0];
            int compressedSize = file[1];
            int start = file[2];
            // The header here can have another extra field than the one in the directory
            byte[] header = bytes(start, Math.min(start + LOCAL_HEADER + path.length() + compressedSize + 256, file[3]));
            int data = LOCAL_HEADER + int16(header, 26) + int16(header, 28);
            byte[] compressed = data + compressedSize <= header.length ?
                    Arrays.copyOfRange(header, data, data + compressedSize) :
                    bytes(start + data, start + data + compressedSize);
            return method == DEFLATED ? inflate(compressed) : compressed;
        } catch (IOException | RuntimeException e) {
            throw new MavenDownloadingException("Unable to read " + path + " from the plugin's jar: " + e.getMessage(), e, module);
        }
    }

    /**
     * The compression method, compressed size and start of each file, and where the directory starts.
     */
    private Map<String, int[]> files() throws IOException, MavenDownloadingException {
        if (files == null) {
            if (tail == null) {
                tail = request("-" + TAIL);
            }
            int end = tail.length - END_OF_DIRECTORY;
            while (end >= 0 && int32(tail, end) != 0x06054b50) {
                end--;
            }
            if (end < 0) {
                throw new ZipException("not a jar");
            }
            int size = int32(tail, end + 12);
            int start = int32(tail, end + 16);
            byte[] directory = bytes(start, start + size);
            Map<String, int[]> found = new HashMap<>();
            for (int i = 0; i + DIRECTORY_HEADER <= directory.length; ) {
                int nameLength = int16(directory, i + 28);
                found.put(new String(directory, i + DIRECTORY_HEADER, nameLength, StandardCharsets.UTF_8),
                        new int[]{int16(directory, i + 10), int32(directory, i + 20), int32(directory, i + 42), start});
                i += DIRECTORY_HEADER + nameLength + int16(directory, i + 30) + int16(directory, i + 32);
            }
            files = found;
        }
        return files;
    }

    private byte[] bytes(int start, int end) throws IOException, MavenDownloadingException {
        if (start >= tailStart) {
            return Arrays.copyOfRange(requireNonNull(tail), start - tailStart, end - tailStart);
        }
        return request(start + "-" + (end - 1));
    }

    private byte[] request(String range) throws IOException, MavenDownloadingException {
        if (url == null) {
            Pom pom = new MavenPomDownloader(ctx).download(module, null, null, repositories);
            repository = pom.getRepository();
            if (repository == null) {
                throw new IOException("the repository it came from is not known");
            }
            url = repository.getUri() + (repository.getUri().endsWith("/") ? "" : "/") +
                  requireNonNull(module.getGroupId()).replace('.', '/') + '/' + module.getArtifactId() + '/' + module.getVersion() + '/' +
                  module.getArtifactId() + '-' + module.getVersion() + ".jar";
        }
        if (url.startsWith("file:")) {
            tailStart = 0;
            return Files.readAllBytes(Paths.get(URI.create(url)));
        }
        HttpSender sender = HttpSenderExecutionContextView.view(ctx).getHttpSender();
        int[] total = {-1};
        MavenExecutionContextView mctx = MavenExecutionContextView.view(ctx);
        MavenRepositoryRequests requests = new MavenRepositoryRequests(request -> {
            Map<String, String> headers = new LinkedHashMap<>(request.getRequestHeaders());
            headers.put("Range", "bytes=" + range);
            HttpSender.Response response = sender.send(new HttpSender.Request(request.getUrl(), request.getEntity(), request.getMethod(),
                    headers, request.getConnectTimeout(), request.getReadTimeout()));
            List<String> contentRange = response.getHeaders().get("Content-Range");
            total[0] = response.getCode() != 206 || contentRange == null ? -1 :
                    Integer.parseInt(contentRange.get(0).substring(contentRange.get(0).lastIndexOf('/') + 1).trim());
            return response;
        }, mctx, mctx.getSettings());
        byte[] body;
        try {
            body = requests.send(requireNonNull(repository), HttpSender.Method.GET, url);
        } catch (HttpSenderResponseException e) {
            throw new IOException(e.getMessage(), e);
        }
        if (total[0] < 0) {
            tail = body;
            tailStart = 0;
            int dash = range.indexOf('-');
            return dash == 0 ? body : Arrays.copyOfRange(body, Integer.parseInt(range.substring(0, dash)),
                    Integer.parseInt(range.substring(dash + 1)) + 1);
        } else if (range.startsWith("-")) {
            tailStart = total[0] - body.length;
        }
        return body;
    }

    private static byte[] inflate(byte[] compressed) throws IOException {
        try (InputStream is = new InflaterInputStream(new ByteArrayInputStream(compressed), new Inflater(true))) {
            ByteArrayOutputStream file = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n = is.read(buffer); n >= 0; n = is.read(buffer)) {
                file.write(buffer, 0, n);
            }
            return file.toByteArray();
        }
    }

    private static int int16(byte[] bytes, int at) {
        return bytes[at] & 0xff | (bytes[at + 1] & 0xff) << 8;
    }

    private static int int32(byte[] bytes, int at) {
        return int16(bytes, at) | int16(bytes, at + 2) << 16;
    }
}
