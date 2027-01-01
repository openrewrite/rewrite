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

import java.lang.ref.WeakReference;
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
 * fills it, and {@code UpdateMavenModel} records per-run edits tagged with the enclosing
 * {@link WatchableExecutionContext} so recipe edits never overwrite parse-time XML or leak into other runs. An entry is
 * served only while the {@link Pom} asked about still equals the pom it was printed from. Otherwise resolution prints
 * the pom again with {@code PomToModelConverter}.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class PomXmlRegistry {

    private static final String BYTES_KEY = "org.openrewrite.maven.internal.resolution.pomXmlBytes";
    private static final String EDITS_KEY = "org.openrewrite.maven.internal.resolution.pomEdits";
    private static final String EPOCH_KEY = "org.openrewrite.maven.internal.resolution.reactorEpoch";
    private static final String INJECTED_PROPERTIES_KEY = "org.openrewrite.maven.internal.resolution.injectedProperties";
    private static final String RUN_INJECTED_PROPERTIES_KEY = "org.openrewrite.maven.internal.resolution.runInjectedProperties";
    private static final String PROJECT_ROOT_KEY = "org.openrewrite.maven.internal.resolution.projectRoot";

    @RequiredArgsConstructor(access = AccessLevel.PACKAGE)
    private static final class Entry {
        final byte @Nullable [] xml;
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

    private static final class RunEdits {
        final WeakReference<ExecutionContext> run;
        final Map<Path, Entry> byPath = new ConcurrentHashMap<>();
        final Map<ResolvedGroupArtifactVersion, Entry> byGav = new ConcurrentHashMap<>();

        RunEdits(ExecutionContext run) {
            this.run = new WeakReference<>(run);
        }
    }

    private static final class RunInjectedProperties {
        final WeakReference<ExecutionContext> run;
        volatile Map<String, String> properties;

        RunInjectedProperties(ExecutionContext run, Map<String, String> properties) {
            this.run = new WeakReference<>(run);
            this.properties = properties;
        }
    }

    private static @Nullable ExecutionContext findWatchable(ExecutionContext ctx) {
        if (ctx.getMessage("org.openrewrite.rpc.request.Visit.cycle") != null) {
            return null;
        }
        for (ExecutionContext c = ctx; c != null;
             c = c instanceof DelegatingExecutionContext ? ((DelegatingExecutionContext) c).getDelegate() : null) {
            if (c instanceof WatchableExecutionContext) {
                return c;
            }
        }
        return null;
    }

    private static ExecutionContext findRun(ExecutionContext ctx) {
        boolean rpcMode = ctx.getMessage("org.openrewrite.rpc.request.Visit.cycle") != null;
        ExecutionContext root = ctx;
        for (ExecutionContext c = ctx; c != null;
             c = c instanceof DelegatingExecutionContext ? ((DelegatingExecutionContext) c).getDelegate() : null) {
            if (!rpcMode && c instanceof WatchableExecutionContext) {
                return c;
            }
            root = c;
        }
        return root;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Map<String, Entry> entries(ExecutionContext ctx, boolean create) {
        return create ?
                ctx.computeMessageIfAbsent(BYTES_KEY, k -> new ConcurrentHashMap<String, Entry>()) :
                ctx.getMessage(BYTES_KEY);
    }

    private static @Nullable RunEdits runEdits(ExecutionContext ctx, boolean create) {
        ExecutionContext run = findRun(ctx);
        RunEdits current = ctx.getMessage(EDITS_KEY);
        if (current != null && current.run.get() == run) {
            return current;
        }
        if (!create) {
            return null;
        }
        synchronized (run) {
            current = ctx.getMessage(EDITS_KEY);
            if (current != null && current.run.get() == run) {
                return current;
            }
            RunEdits fresh = new RunEdits(run);
            ctx.putMessage(EDITS_KEY, fresh);
            return fresh;
        }
    }

    private static String pathKey(Path sourcePath) {
        return "path:" + sourcePath;
    }

    private static String gavKey(ResolvedGroupArtifactVersion gav) {
        return "gav:" + gav.getGroupId() + ":" + gav.getArtifactId() + ":" + gav.getVersion();
    }

    /** Stores a project pom's printed XML under both its source path and its GAV. */
    public static void put(ExecutionContext ctx, Pom source, byte[] xml) {
        Map<String, Entry> entries = entries(ctx, true);
        Entry entry = new Entry(xml, source, emptyList());
        if (source.getSourcePath() != null) {
            entries.put(pathKey(source.getSourcePath()), entry);
        }
        if (source.getGav() != null) {
            entries.put(gavKey(source.getGav()), entry);
        }
    }

    /**
     * Stores the printed XML of {@code source}, a recipe's edit of the project pom {@code replaced}, scoped to the
     * current recipe run. {@link #current} then swaps in {@code source} wherever project poms still hold
     * {@code replaced} or an earlier state of it.
     *
     * @return a rollback callback that restores the previous run entry if resolution fails.
     */
    public static Runnable replace(ExecutionContext ctx, Pom replaced, Pom source, byte @Nullable [] xml) {
        RunEdits edits = runEdits(ctx, true);
        if (source.getSourcePath() != null) {
            Path path = source.getSourcePath();
            Entry[] prior = new Entry[1];
            edits.byPath.compute(path, (k, previous) -> {
                prior[0] = previous;
                return buildReplacementEntry(previous, replaced, source, xml);
            });
            return () -> {
                if (prior[0] == null) {
                    edits.byPath.remove(path);
                } else {
                    edits.byPath.put(path, prior[0]);
                }
            };
        }
        if (source.getGav() != null) {
            ResolvedGroupArtifactVersion gav = source.getGav();
            Entry[] prior = new Entry[1];
            edits.byGav.compute(gav, (k, previous) -> {
                prior[0] = previous;
                return buildReplacementEntry(previous, replaced, source, xml);
            });
            return () -> {
                if (prior[0] == null) {
                    edits.byGav.remove(gav);
                } else {
                    edits.byGav.put(gav, prior[0]);
                }
            };
        }
        return () -> {
        };
    }

    private static Entry buildReplacementEntry(@Nullable Entry previous, Pom replaced, Pom source, byte @Nullable [] xml) {
        List<Pom> earlier = new ArrayList<>();
        if (previous != null &&
            (previous.source == replaced || previous.source.equals(replaced) || previous.replaced(replaced))) {
            earlier.addAll(previous.replaced);
            if (previous.source != replaced && !previous.source.equals(replaced)) {
                earlier.add(previous.source);
            }
        }
        earlier.add(replaced);
        return new Entry(xml, source, earlier);
    }

    /**
     * The printed XML for {@code requested}, or {@code null} if none matches. An entry matches only while its pom still
     * equals {@code requested}, so a changed pom never gets old XML.
     */
    public static byte @Nullable [] get(ExecutionContext ctx, Pom requested) {
        RunEdits edits = runEdits(ctx, false);
        if (edits != null) {
            Entry edit = requested.getSourcePath() == null ? null : edits.byPath.get(requested.getSourcePath());
            if (edit != null && (edit.source == requested || edit.source.equals(requested))) {
                return edit.xml;
            }
            if (requested.getSourcePath() == null) {
                if (requested.getGav() != null) {
                    Entry byGav = edits.byGav.get(requested.getGav());
                    if (byGav != null && (byGav.source == requested || byGav.source.equals(requested))) {
                        return byGav.xml;
                    }
                }
                for (Entry candidate : edits.byPath.values()) {
                    if (candidate.source == requested || candidate.source.equals(requested)) {
                        return candidate.xml;
                    }
                }
            }
        }
        Map<String, Entry> entries = entries(ctx, false);
        if (entries == null) {
            return null;
        }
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
        RunEdits edits = runEdits(ctx, false);
        if (edits == null || edits.byPath.isEmpty()) {
            return projectPoms;
        }
        Map<Path, Pom> current = projectPoms;
        for (Map.Entry<Path, Entry> edit : edits.byPath.entrySet()) {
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

    /**
     * The number of re-resolutions so far. Reading it creates the counter, so a copy of {@code ctx} that shares the
     * caches keyed on the epoch also shares the counter.
     */
    public static int epoch(ExecutionContext ctx) {
        return epochCounter(ctx).get();
    }

    /** Called on each re-resolution, so models cached before it are no longer used. */
    public static int bumpEpoch(ExecutionContext ctx) {
        return epochCounter(ctx).incrementAndGet();
    }

    private static AtomicInteger epochCounter(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(EPOCH_KEY, k -> new AtomicInteger());
    }

    /** Sets the {@code -D} properties that are added on top of each effective model. */
    public static void setInjectedProperties(ExecutionContext ctx, Map<String, String> injectedProperties) {
        ExecutionContext run = findWatchable(ctx);
        if (run != null) {
            synchronized (run) {
                RunInjectedProperties current = ctx.getMessage(RUN_INJECTED_PROPERTIES_KEY);
                if (current != null && current.run.get() == run) {
                    current.properties = injectedProperties;
                } else if (!injectedProperties(ctx).equals(injectedProperties)) {
                    ctx.putMessage(RUN_INJECTED_PROPERTIES_KEY, new RunInjectedProperties(run, injectedProperties));
                }
            }
        } else {
            ctx.putMessage(INJECTED_PROPERTIES_KEY, injectedProperties);
        }
    }

    public static Map<String, String> injectedProperties(ExecutionContext ctx) {
        ExecutionContext run = findWatchable(ctx);
        if (run != null) {
            RunInjectedProperties current = ctx.getMessage(RUN_INJECTED_PROPERTIES_KEY);
            if (current != null && current.run.get() == run) {
                return current.properties;
            }
        }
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
