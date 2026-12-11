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
package org.openrewrite.maven.internal;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static java.util.Collections.emptyMap;

/**
 * Holds the printed XML of each project pom for Maven resolution, on the {@link ExecutionContext}. {@code MavenParser}
 * fills it, and {@code UpdateMavenModel} refreshes it after a recipe changes a pom. An entry is served only while the
 * requested {@link Pom} still equals the pom it was printed from. Otherwise resolution prints the pom again with
 * {@code PomToModelConverter}.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class PomXmlRegistry {

    private static final String BYTES_KEY = "org.openrewrite.maven.internal.resolution.pomXmlBytes";
    private static final String EPOCH_KEY = "org.openrewrite.maven.internal.resolution.reactorEpoch";
    private static final String INJECTED_PROPERTIES_KEY = "org.openrewrite.maven.internal.resolution.injectedProperties";
    private static final String PROJECT_ROOT_KEY = "org.openrewrite.maven.internal.resolution.projectRoot";

    @RequiredArgsConstructor(access = AccessLevel.PACKAGE)
    private static final class Entry {
        final byte[] xml;
        final Pom source;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Entry> entries(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(BYTES_KEY, k -> new ConcurrentHashMap<String, Entry>());
    }

    private static String pathKey(Path sourcePath) {
        return "path:" + sourcePath;
    }

    private static String gavKey(ResolvedGroupArtifactVersion gav) {
        return "gav:" + gav.getGroupId() + ":" + gav.getArtifactId() + ":" + gav.getVersion();
    }

    /** Stores a project pom's printed XML under both its source path and its GAV. */
    public static void put(ExecutionContext ctx, Pom source, byte[] xml) {
        Map<String, Entry> entries = entries(ctx);
        Entry entry = new Entry(xml, source);
        if (source.getSourcePath() != null) {
            entries.put(pathKey(source.getSourcePath()), entry);
        }
        if (source.getGav() != null) {
            entries.put(gavKey(source.getGav()), entry);
        }
    }

    /**
     * The printed XML for {@code requested}, or {@code null} if none matches. An entry matches only while its pom still
     * equals {@code requested}, so a changed pom never gets old XML.
     */
    public static byte @Nullable [] get(ExecutionContext ctx, Pom requested) {
        Map<String, Entry> entries = entries(ctx);
        Entry entry = requested.getSourcePath() == null ? null : entries.get(pathKey(requested.getSourcePath()));
        if ((entry == null || !entry.source.equals(requested)) && requested.getGav() != null) {
            entry = entries.get(gavKey(requested.getGav()));
        }
        return entry != null && entry.source.equals(requested) ? entry.xml : null;
    }

    /** Looks up printed XML by source path, for {@code ReactorWorkspace}. */
    public static Function<Path, byte @Nullable []> pathSource(ExecutionContext ctx) {
        Map<String, Entry> entries = entries(ctx);
        return path -> {
            if (path == null) {
                return null;
            }
            Entry entry = entries.get(pathKey(path));
            return entry == null ? null : entry.xml;
        };
    }

    private static AtomicInteger epochCounter(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(EPOCH_KEY, k -> new AtomicInteger());
    }

    public static int epoch(ExecutionContext ctx) {
        return epochCounter(ctx).get();
    }

    /** Called on each re-resolution, so models cached before it are no longer used. */
    public static int bumpEpoch(ExecutionContext ctx) {
        return epochCounter(ctx).incrementAndGet();
    }

    /** Sets the {@code -D} properties that are added on top of each effective model. */
    public static void setInjectedProperties(ExecutionContext ctx, Map<String, String> injectedProperties) {
        ctx.putMessage(INJECTED_PROPERTIES_KEY, injectedProperties);
    }

    public static Map<String, String> injectedProperties(ExecutionContext ctx) {
        Map<String, String> injected = ctx.getMessage(INJECTED_PROPERTIES_KEY);
        return injected == null ? emptyMap() : injected;
    }

    /** Sets the directory that pom source paths are relative to, which decides each {@code ${project.basedir}}. */
    public static void setProjectRoot(ExecutionContext ctx, @Nullable Path projectRoot) {
        if (projectRoot == null) {
            ctx.pollMessage(PROJECT_ROOT_KEY);
        } else {
            ctx.putMessage(PROJECT_ROOT_KEY, projectRoot.toAbsolutePath());
        }
    }

    public static @Nullable Path projectRoot(ExecutionContext ctx) {
        return ctx.getMessage(PROJECT_ROOT_KEY);
    }
}
