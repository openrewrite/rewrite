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
import org.openrewrite.DelegatingExecutionContext;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.openrewrite.scheduling.WatchableExecutionContext;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;

/**
 * Holds the printed XML of each project pom for Maven resolution, on the {@link ExecutionContext}. {@code MavenParser}
 * fills it, and {@code UpdateMavenModel} refreshes it after a recipe changes a pom. An entry is served only while the
 * {@link Pom} asked about still equals the pom it was printed from. Otherwise resolution prints the pom again with
 * {@code PomToModelConverter}.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class PomXmlRegistry {

    private static final String BYTES_KEY = "org.openrewrite.maven.internal.resolution.pomXmlBytes";
    private static final String EDITS_KEY = "org.openrewrite.maven.internal.resolution.pomEdits";
    private static final String EPOCH_KEY = "org.openrewrite.maven.internal.resolution.reactorEpoch";
    private static final String INJECTED_PROPERTIES_KEY = "org.openrewrite.maven.internal.resolution.injectedProperties";
    private static final String PROJECT_ROOT_KEY = "org.openrewrite.maven.internal.resolution.projectRoot";

    @RequiredArgsConstructor(access = AccessLevel.PACKAGE)
    private static final class Entry {
        final byte[] xml;
        final Pom source;

        /** The earlier states of this pom that edits replaced. */
        final List<Pom> replaced;

        boolean replaced(Pom pom) {
            for (Pom earlier : replaced) {
                if (earlier == pom || earlier.equals(pom)) {
                    return true;
                }
            }
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Entry> entries(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(BYTES_KEY, k -> new ConcurrentHashMap<String, Entry>());
    }

    /**
     * The latest edit of each project pom a recipe changed in one recipe run, by its source path. The run is the
     * context {@link #run} finds, which is {@code null} outside a run.
     */
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    private static final class Edits {
        final @Nullable ExecutionContext run;
        final Map<Path, Entry> byPath = new ConcurrentHashMap<>();
    }

    // Another run over the same context, such as a second run over the sources as parsed, starts with no edits.
    // Reading puts no message, since a new message counts as a change of the source a recipe is visiting.
    private static @Nullable Map<Path, Entry> runEdits(ExecutionContext ctx) {
        Edits edits = ctx.getMessage(EDITS_KEY);
        return edits != null && edits.run == run(ctx) ? edits.byPath : null;
    }

    // The scheduler hands every visitor of a run the same WatchableExecutionContext, on whatever thread it runs, and
    // views such as MavenExecutionContextView wrap it.
    private static @Nullable ExecutionContext run(ExecutionContext ctx) {
        for (ExecutionContext c = ctx; c instanceof DelegatingExecutionContext;
             c = ((DelegatingExecutionContext) c).getDelegate()) {
            if (c instanceof WatchableExecutionContext) {
                return c;
            }
        }
        return null;
    }

    private static String pathKey(Path sourcePath) {
        return "path:" + sourcePath;
    }

    private static String gavKey(ResolvedGroupArtifactVersion gav) {
        return "gav:" + gav.getGroupId() + ":" + gav.getArtifactId() + ":" + gav.getVersion();
    }

    /** Stores a project pom's printed XML under both its source path and its GAV. */
    public static void put(ExecutionContext ctx, Pom source, byte[] xml) {
        store(ctx, new Entry(xml, source, emptyList()));
    }

    /**
     * Stores the printed XML of {@code source}, a recipe's edit of the project pom {@code replaced}. {@link #current}
     * then swaps in {@code source} wherever project poms still hold {@code replaced} or an earlier state of it.
     */
    public static void replace(ExecutionContext ctx, Pom replaced, Pom source, byte[] xml) {
        Map<Path, Entry> edits = runEdits(ctx);
        if (edits == null) {
            Edits started = new Edits(run(ctx));
            ctx.putMessage(EDITS_KEY, started);
            edits = started.byPath;
        }
        List<Pom> earlier = new ArrayList<>();
        Entry previous = source.getSourcePath() == null ? null : edits.get(source.getSourcePath());
        if (previous != null &&
            (previous.source == replaced || previous.source.equals(replaced) || previous.replaced(replaced))) {
            earlier.addAll(previous.replaced);
            earlier.add(previous.source);
        }
        earlier.add(replaced);
        Entry entry = new Entry(xml, source, earlier);
        store(ctx, entry);
        if (source.getSourcePath() != null) {
            edits.put(source.getSourcePath(), entry);
        }
    }

    private static void store(ExecutionContext ctx, Entry entry) {
        Pom source = entry.source;
        Map<String, Entry> entries = entries(ctx);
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

    /**
     * {@code projectPoms} with each pom that {@link #replace} recorded as replaced swapped for its latest edit. Poms
     * match by equality, since separately deserialized markers hold equal but distinct poms. A pom of another project
     * at the same path is kept unless it equals one an edit of this run replaced.
     */
    public static Map<Path, Pom> current(ExecutionContext ctx, Map<Path, Pom> projectPoms) {
        Map<Path, Entry> edits = runEdits(ctx);
        if (edits == null) {
            return projectPoms;
        }
        Map<Path, Pom> current = projectPoms;
        for (Map.Entry<Path, Entry> edit : edits.entrySet()) {
            Pom pom = projectPoms.get(edit.getKey());
            Entry latest = edit.getValue();
            if (pom != null && pom != latest.source && latest.replaced(pom)) {
                if (current == projectPoms) {
                    current = new LinkedHashMap<>(projectPoms);
                }
                current.put(edit.getKey(), latest.source);
            }
        }
        return current;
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
