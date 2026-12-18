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
package org.openrewrite.java.isolated.lombok;

import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The {@code lombok.config} settings that apply to one source file. Like Lombok, it reads the {@code lombok.config} of
 * the file's directory and of each directory above it, until one sets {@code config.stopBubbling = true}. A setting in
 * a nearer file wins over one further away, and a list setting applies each file's changes from the furthest to the
 * nearest. Keys are compared ignoring case.
 */
final class LombokConfig {
    private static final LombokConfig EMPTY = new LombokConfig(Collections.emptyList());
    private static final Map<Location, ConfigFile> FILES = new ConcurrentHashMap<>();
    private static final Pattern VARIABLE = Pattern.compile("<(.+?)>");

    /**
     * Nearest first.
     */
    private final List<ConfigFile> files;

    private LombokConfig(List<ConfigFile> files) {
        this.files = files;
    }

    public static LombokConfig empty() {
        return EMPTY;
    }

    public static LombokConfig forSource(@Nullable URI source) {
        if (source == null || !"file".equals(source.getScheme())) {
            return EMPTY;
        }
        Path dir;
        try {
            Path file = Paths.get(source).toAbsolutePath();
            // as Lombok's FileSystemSourceCache, which reads no lombok.config for a source that isn't on disk, such as
            // one parsed from memory
            if (!Files.exists(file)) {
                return EMPTY;
            }
            dir = file.getParent();
        } catch (RuntimeException e) {
            return EMPTY;
        }
        List<ConfigFile> files = new ArrayList<>();
        Set<Location> visited = new HashSet<>();
        Deque<Location> pending = new ArrayDeque<>();
        for (; dir != null; dir = dir.getParent()) {
            pending.push(new Location(dir.resolve("lombok.config"), null));
            boolean stopBubbling = false;
            while (!pending.isEmpty()) {
                Location location = pending.pop();
                if (!visited.add(location)) {
                    continue;
                }
                ConfigFile file = read(location);
                if (file == null) {
                    continue;
                }
                files.add(file);
                stopBubbling |= file.stopBubbling;
                // Local settings win, then later imports take precedence over earlier ones.
                for (String imported : file.imports) {
                    Location resolved = location.resolve(imported);
                    if (resolved != null) {
                        pending.push(resolved);
                    }
                }
            }
            if (stopBubbling) {
                break;
            }
        }
        return files.isEmpty() ? EMPTY : new LombokConfig(files);
    }

    /**
     * @return the value the nearest file sets, or {@code null} when none sets it or the nearest one to mention it
     * clears it.
     */
    public @Nullable String get(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        for (ConfigFile file : files) {
            for (int i = file.entries.size() - 1; i >= 0; i--) {
                Entry e = file.entries.get(i);
                if (e.key.equals(k)) {
                    if (e.op == Op.SET) {
                        return e.value;
                    } else if (e.op == Op.CLEAR) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    public @Nullable Boolean getBoolean(String key) {
        String value = get(key);
        return value == null ? null : Boolean.valueOf(value.trim());
    }

    public boolean getBoolean(String key, boolean defaultValue) {
        Boolean value = getBoolean(key);
        return value == null ? defaultValue : value;
    }

    public List<String> getList(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        List<String> values = new ArrayList<>();
        for (int f = files.size() - 1; f >= 0; f--) {
            for (Entry e : files.get(f).entries) {
                if (!e.key.equals(k)) {
                    continue;
                }
                switch (e.op) {
                    case CLEAR:
                        values.clear();
                        break;
                    case SET:
                        values.clear();
                        values.add(e.value);
                        break;
                    case ADD:
                        // as Lombok's resolver, which moves a value added again to the end rather than repeating it
                        values.remove(e.value);
                        values.add(e.value);
                        break;
                    case REMOVE:
                        values.remove(e.value);
                        break;
                }
            }
        }
        return values;
    }

    private static @Nullable ConfigFile read(Location location) {
        FileTime modified;
        try {
            if (!Files.isRegularFile(location.file)) {
                FILES.remove(location);
                return null;
            }
            modified = Files.getLastModifiedTime(location.file);
        } catch (IOException | SecurityException e) {
            return null;
        }
        ConfigFile cached = FILES.get(location);
        if (cached != null && modified.equals(cached.modified)) {
            return cached;
        }
        try {
            String text = location.read();
            if (text == null) {
                FILES.remove(location);
                return null;
            }
            ConfigFile file = parse(text, modified);
            FILES.put(location, file);
            return file;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static ConfigFile parse(String text, @Nullable FileTime modified) {
        List<Entry> entries = new ArrayList<>();
        List<String> imports = new ArrayList<>();
        boolean stopBubbling = false;
        for (String raw : text.split("\\r?\\n|\\r")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("import ")) {
                if (entries.isEmpty()) {
                    imports.add(line.substring("import ".length()).trim());
                }
                continue;
            }
            if (line.startsWith("clear ")) {
                entries.add(new Entry(Op.CLEAR, line.substring("clear ".length()).trim(), ""));
                continue;
            }
            Op op;
            int at = line.indexOf("+=");
            int width = 2;
            if (at > 0) {
                op = Op.ADD;
            } else if ((at = line.indexOf("-=")) > 0) {
                op = Op.REMOVE;
            } else if ((at = line.indexOf('=')) > 0) {
                op = Op.SET;
                width = 1;
            } else {
                continue;
            }
            String key = line.substring(0, at).trim();
            String value = line.substring(at + width).trim();
            int comment = value.indexOf(" #");
            if (comment >= 0) {
                value = value.substring(0, comment).trim();
            }
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            }
            entries.add(new Entry(op, key, value));
        }
        // the file's last word on it, as Lombok resolves config.stopBubbling as any other key
        for (Entry e : entries) {
            if ("config.stopbubbling".equals(e.key) && (e.op == Op.SET || e.op == Op.CLEAR)) {
                stopBubbling = e.op == Op.SET && Boolean.parseBoolean(e.value);
            }
        }
        return new ConfigFile(entries, imports, stopBubbling, modified);
    }

    /**
     * A {@code lombok.config} on disk, or one in a zip or jar archive that a {@code lombok.config} imports.
     */
    private static final class Location {
        private static final URI ROOT1 = URI.create("http://x.y/a/");
        private static final URI ROOT2 = URI.create("ftp://y.x/b/");

        final Path file;
        /**
         * The path in the archive {@link #file}, or {@code null} for a file on disk.
         */
        final @Nullable String entry;

        Location(Path file, @Nullable String entry) {
            this.file = file;
            this.entry = entry;
        }

        /**
         * Lombok's {@code ConfigurationFile.resolve}: an import is relative to the file that imports it, may start
         * with {@code ~} or name environment variables as {@code <NAME>}, and may name a {@code lombok.config} in a
         * zip or jar, as {@code archive.zip} or {@code archive.zip!path/lombok.config}. In an archive, it is relative
         * to the importing file's path there.
         *
         * @return {@code null} for an import Lombok ignores
         */
        @Nullable
        Location resolve(String path) {
            try {
                if (entry != null) {
                    URI resolved = URI.create(entry).resolve(path);
                    return isRelative(resolved) ? new Location(file, resolved.getPath()) : null;
                }
                if (path.endsWith("!")) {
                    return null;
                }
                String[] parts = path.split("!");
                if (parts.length > 2) {
                    return null;
                }
                Path resolved = resolveFile(replaceEnvironmentVariables(parts[0]));
                if (parts[0].endsWith(".zip") || parts[0].endsWith(".jar")) {
                    URI inArchive = URI.create(parts.length == 1 ? "lombok.config" : parts[1]);
                    return resolved != null && isRelative(inArchive) ? new Location(resolved, inArchive.getPath()) : null;
                }
                return parts.length > 1 || resolved == null ? null : new Location(resolved, null);
            } catch (RuntimeException e) {
                return null;
            }
        }

        private @Nullable Path resolveFile(String path) {
            boolean absolute = false;
            int colon = path.indexOf(':');
            if (colon != -1) {
                if (colon != 1 || path.indexOf(':', colon + 1) != -1) {
                    return null;
                }
                char drive = Character.toLowerCase(path.charAt(0));
                if (drive < 'a' || drive > 'z') {
                    return null;
                }
                absolute = true;
            }
            if (path.startsWith("/")) {
                absolute = true;
            }
            return absolute ? Paths.get(path) : Paths.get(file.toUri().resolve(path));
        }

        private static String replaceEnvironmentVariables(String path) {
            StringBuffer result = new StringBuffer();
            int start = 0;
            if (path.startsWith("~")) {
                start = 1;
                result.append(System.getProperty("user.home", "~"));
            }
            Matcher matcher = VARIABLE.matcher(path.substring(start));
            while (matcher.find()) {
                String value = System.getenv(matcher.group(1));
                matcher.appendReplacement(result, Matcher.quoteReplacement(value == null ? "<" + matcher.group(1) + ">" : value));
            }
            matcher.appendTail(result);
            return result.toString();
        }

        private static boolean isRelative(URI path) {
            return ROOT1.resolve(path).toString().startsWith(ROOT1.toString()) &&
                   ROOT2.resolve(path).toString().startsWith(ROOT2.toString());
        }

        @Nullable
        String read() throws IOException {
            if (entry == null) {
                return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            }
            try (ZipFile zip = new ZipFile(file.toFile())) {
                ZipEntry found = zip.getEntry(entry);
                if (found == null) {
                    return null;
                }
                try (InputStream in = zip.getInputStream(found)) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] buffer = new byte[4096];
                    for (int n; (n = in.read(buffer)) != -1; ) {
                        bytes.write(buffer, 0, n);
                    }
                    return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
                }
            }
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Location && file.equals(((Location) o).file) && Objects.equals(entry, ((Location) o).entry);
        }

        @Override
        public int hashCode() {
            return file.hashCode() * 31 + Objects.hashCode(entry);
        }
    }

    private enum Op {SET, ADD, REMOVE, CLEAR}

    private static final class Entry {
        final Op op;
        final String key;
        final String value;

        Entry(Op op, String key, String value) {
            this.op = op;
            this.key = key.toLowerCase(Locale.ROOT);
            this.value = value;
        }
    }

    static final class ConfigFile {
        final List<Entry> entries;
        final List<String> imports;
        final boolean stopBubbling;
        final @Nullable FileTime modified;

        ConfigFile(List<Entry> entries, List<String> imports, boolean stopBubbling, @Nullable FileTime modified) {
            this.entries = entries;
            this.imports = imports;
            this.stopBubbling = stopBubbling;
            this.modified = modified;
        }
    }
}
