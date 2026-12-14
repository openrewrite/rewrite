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

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The {@code lombok.config} settings that apply to one source file. Like Lombok, it reads the {@code lombok.config} of
 * the file's directory and of each directory above it, until one sets {@code config.stopBubbling = true}. A setting in
 * a nearer file wins over one further away, and a list setting applies each file's changes from the furthest to the
 * nearest. Keys are compared ignoring case.
 */
public final class LombokConfig {
    private static final LombokConfig EMPTY = new LombokConfig(Collections.emptyList());
    private static final Map<Path, ConfigFile> FILES = new ConcurrentHashMap<>();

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
        for (; dir != null; dir = dir.getParent()) {
            ConfigFile file = read(dir.resolve("lombok.config"));
            if (file != null) {
                files.add(file);
                if (file.stopBubbling) {
                    break;
                }
            }
        }
        return files.isEmpty() ? EMPTY : new LombokConfig(files);
    }

    /**
     * Parses configuration text, for tests.
     */
    public static LombokConfig of(String... nearestFirst) {
        List<ConfigFile> files = new ArrayList<>();
        for (String text : nearestFirst) {
            ConfigFile file = parse(text, null);
            files.add(file);
            if (file.stopBubbling) {
                break;
            }
        }
        return new LombokConfig(files);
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

    private static @Nullable ConfigFile read(Path path) {
        FileTime modified;
        try {
            if (!Files.isRegularFile(path)) {
                FILES.remove(path);
                return null;
            }
            modified = Files.getLastModifiedTime(path);
        } catch (IOException e) {
            return null;
        }
        ConfigFile cached = FILES.get(path);
        if (cached != null && modified.equals(cached.modified)) {
            return cached;
        }
        try {
            ConfigFile file = parse(new String(Files.readAllBytes(path), StandardCharsets.UTF_8), modified);
            FILES.put(path, file);
            return file;
        } catch (IOException e) {
            return null;
        }
    }

    static ConfigFile parse(String text, @Nullable FileTime modified) {
        List<Entry> entries = new ArrayList<>();
        boolean stopBubbling = false;
        for (String raw : text.split("\\r?\\n|\\r")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("import ")) {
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
            Entry entry = new Entry(op, key, value);
            if ("config.stopbubbling".equals(entry.key) && op == Op.SET && Boolean.parseBoolean(value)) {
                stopBubbling = true;
            }
            entries.add(entry);
        }
        return new ConfigFile(entries, stopBubbling, modified);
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
        final boolean stopBubbling;
        final @Nullable FileTime modified;

        ConfigFile(List<Entry> entries, boolean stopBubbling, @Nullable FileTime modified) {
            this.entries = entries;
            this.stopBubbling = stopBubbling;
            this.modified = modified;
        }
    }
}
