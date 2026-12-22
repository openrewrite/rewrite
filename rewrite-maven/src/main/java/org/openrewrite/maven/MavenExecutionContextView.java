/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.maven;

import org.jspecify.annotations.Nullable;
import org.openrewrite.DelegatingExecutionContext;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.cache.LocalMavenArtifactCache;
import org.openrewrite.maven.cache.MavenArtifactCache;
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.tree.*;
import org.openrewrite.scheduling.WatchableExecutionContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static java.util.Collections.emptyList;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static org.openrewrite.maven.tree.MavenRepository.MAVEN_LOCAL_DEFAULT;

@SuppressWarnings({"unused", "UnusedReturnValue"})
public class MavenExecutionContextView extends DelegatingExecutionContext {
    private static final String MAVEN_SETTINGS = "org.openrewrite.maven.settings";
    private static final String MAVEN_ACTIVE_PROFILES = "org.openrewrite.maven.activeProfiles";
    private static final String MAVEN_ACTIVATION_SYSTEM_PROPERTIES = "org.openrewrite.maven.activationSystemProperties";
    private static final String MAVEN_MIRRORS = "org.openrewrite.maven.mirrors";
    private static final String MAVEN_CREDENTIALS = "org.openrewrite.maven.auth";
    private static final String MAVEN_LOCAL_REPOSITORY = "org.openrewrite.maven.localRepo";
    private static final String MAVEN_ADD_LOCAL_REPOSITORY = "org.openrewrite.maven.useLocalRepo";
    private static final String MAVEN_ADD_CENTRAL_REPOSITORY = "org.openrewrite.maven.useCentralRepo";
    private static final String MAVEN_REPOSITORIES = "org.openrewrite.maven.repos";
    private static final String MAVEN_PINNED_SNAPSHOT_VERSIONS = "org.openrewrite.maven.pinnedSnapshotVersions";
    private static final String MAVEN_POM_CACHE = "org.openrewrite.maven.pomCache";
    private static final String MAVEN_ARTIFACT_CACHE = "org.openrewrite.maven.artifactCache";
    private static final String MAVEN_RESOLUTION_LISTENER = "org.openrewrite.maven.resolutionListener";
    private static final String MAVEN_RESOLUTION_TIME = "org.openrewrite.maven.resolutionTime";
    private static final String MAVEN_UNREACHABLE_ENDPOINTS = "org.openrewrite.maven.unreachableEndpoints";
    private static final String MAVEN_AUTHENTICATION_REQUIRED_ENDPOINTS = "org.openrewrite.maven.authenticationRequiredEndpoints";
    private static final String MAVEN_THROTTLED_ENDPOINTS = "org.openrewrite.maven.throttledEndpoints";
    private static final String MAVEN_UPDATED_RESOLUTION_RESULTS = "org.openrewrite.maven.updatedResolutionResults";

    public MavenExecutionContextView(ExecutionContext delegate) {
        super(delegate);
    }

    public static MavenExecutionContextView view(ExecutionContext ctx) {
        if (ctx instanceof MavenExecutionContextView) {
            return (MavenExecutionContextView) ctx;
        }
        return new MavenExecutionContextView(ctx);
    }

    public MavenExecutionContextView recordResolutionTime(Duration time) {
        //noinspection DataFlowIssue
        this.computeMessage(MAVEN_RESOLUTION_TIME, time.toMillis(), () -> 0L, Long::sum);
        return this;
    }

    /**
     * Returns the latest {@link MavenResolutionResult} for {@code sourceFile} in the current recipe run,
     * reflecting any edits made earlier in this run to this pom or its parent/ancestor poms.
     */
    public Optional<MavenResolutionResult> getResolutionResult(SourceFile sourceFile) {
        return sourceFile.getMarkers().findFirst(MavenResolutionResult.class).map(this::getResolutionResult);
    }

    /**
     * Returns the latest {@link MavenResolutionResult} that superseded {@code resolutionResult} in the
     * current recipe run, or {@code resolutionResult} itself if it has not been superseded.
     */
    public MavenResolutionResult getResolutionResult(MavenResolutionResult resolutionResult) {
        Map<UUID, ResolutionEntry> updated = updatedResolutionResults(false);
        if (updated == null) {
            return resolutionResult;
        }
        ResolutionEntry entry = updated.get(resolutionResult.getId());
        if (entry != null && (entry.latest == resolutionResult || entry.replaced(resolutionResult))) {
            return entry.latest;
        }
        return resolutionResult;
    }

    /**
     * Records that {@code after} supersedes {@code before} (and recursively any re-resolved modules)
     * for the remainder of this recipe run. The map is tagged with the enclosing {@link WatchableExecutionContext}
     * so edits never leak into subsequent runs or test reruns that copy execution context messages.
     */
    public void updateResolutionResult(MavenResolutionResult before, MavenResolutionResult after) {
        Map<UUID, ResolutionEntry> updated = updatedResolutionResults(true);
        if (updated == null) {
            return;
        }
        recordUpdate(updated, before, after, new HashSet<>());
    }

    private static void recordUpdate(Map<UUID, ResolutionEntry> updated,
                                     MavenResolutionResult before,
                                     MavenResolutionResult after,
                                     Set<UUID> visited) {
        if (!visited.add(after.getId())) {
            return;
        }
        updated.compute(after.getId(), (id, previous) -> {
            List<MavenResolutionResult> earlier = new ArrayList<>();
            if (previous != null &&
                (previous.latest == before ||
                 ResolutionEntry.sameResolutionState(previous.latest, before) ||
                 previous.replaced(before))) {
                earlier.addAll(previous.replaced);
                if (previous.latest != before && !ResolutionEntry.sameResolutionState(previous.latest, before)) {
                    earlier.add(previous.latest);
                }
            }
            earlier.add(before);
            return new ResolutionEntry(after, earlier);
        });
        Map<UUID, MavenResolutionResult> beforeModules = new HashMap<>();
        for (MavenResolutionResult module : before.getModules()) {
            beforeModules.put(module.getId(), module);
        }
        for (MavenResolutionResult afterModule : after.getModules()) {
            MavenResolutionResult beforeModule = beforeModules.get(afterModule.getId());
            if (beforeModule != null && beforeModule != afterModule) {
                recordUpdate(updated, beforeModule, afterModule, visited);
            }
        }
    }

    private @Nullable Map<UUID, ResolutionEntry> updatedResolutionResults(boolean create) {
        ExecutionContext run = findRun(this);
        RunResolutionResults current = getMessage(MAVEN_UPDATED_RESOLUTION_RESULTS);
        if (current != null && current.run.get() == run) {
            return current.entries;
        }
        if (!create) {
            return null;
        }
        synchronized (run) {
            current = getMessage(MAVEN_UPDATED_RESOLUTION_RESULTS);
            if (current != null && current.run.get() == run) {
                return current.entries;
            }
            RunResolutionResults fresh = new RunResolutionResults(run);
            putMessage(MAVEN_UPDATED_RESOLUTION_RESULTS, fresh);
            return fresh.entries;
        }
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

    private static final class RunResolutionResults {
        final WeakReference<ExecutionContext> run;
        final Map<UUID, ResolutionEntry> entries = new ConcurrentHashMap<>();

        RunResolutionResults(ExecutionContext run) {
            this.run = new WeakReference<>(run);
        }
    }

    private static final class ResolutionEntry {
        final MavenResolutionResult latest;
        final List<MavenResolutionResult> replaced;

        ResolutionEntry(MavenResolutionResult latest, List<MavenResolutionResult> replaced) {
            this.latest = latest;
            this.replaced = replaced;
        }

        boolean replaced(MavenResolutionResult candidate) {
            for (MavenResolutionResult earlier : replaced) {
                if (earlier == candidate || sameResolutionState(earlier, candidate)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean sameResolutionState(MavenResolutionResult a, MavenResolutionResult b) {
            Set<UUID> visited = new HashSet<>();
            MavenResolutionResult curA = a;
            MavenResolutionResult curB = b;
            while (curA != null || curB != null) {
                if (curA == curB) {
                    return true;
                }
                if (curA == null || curB == null) {
                    return false;
                }
                if (!Objects.equals(curA.getId(), curB.getId()) ||
                    !Objects.equals(curA.getPom().getRequested(), curB.getPom().getRequested()) ||
                    !Objects.equals(curA.getActiveProfiles(), curB.getActiveProfiles()) ||
                    !Objects.equals(curA.getUserProperties(), curB.getUserProperties())) {
                    return false;
                }
                if (!visited.add(curA.getId())) {
                    return true;
                }
                curA = curA.getParent();
                curB = curB.getParent();
            }
            return true;
        }
    }

    public Duration getResolutionTime() {
        return Duration.ofMillis(getMessage(MAVEN_RESOLUTION_TIME, 0L));
    }

    /**
     * Connection endpoints, each a {@code host:port}, that have proven unreachable during this execution:
     * either a connection-level failure, as opposed to an HTTP error response, or a proxy's 502 or 504
     * whose {@code Proxy-Status} reports it could not connect to that endpoint. Repositories on these
     * endpoints are skipped for the remainder of the run rather than re-probed for every declaration,
     * so a single dead repository costs one connection timeout instead of one per artifact. The key is
     * {@code host:port} rather than the full repository URI because a connection failure occurs before
     * any path is sent and so is independent of the path; the same dead host declared under different
     * paths or ids is therefore deduped. The set is concurrent because resolution runs across multiple
     * threads sharing one execution context.
     */
    public Set<String> getUnreachableEndpoints() {
        return computeMessageIfAbsent(MAVEN_UNREACHABLE_ENDPOINTS, k -> ConcurrentHashMap.newKeySet());
    }

    /**
     * The authentication-side counterpart to {@link #getUnreachableEndpoints()}: connection endpoints, each a
     * {@code host:port}, that challenged an anonymous request and required credentials during this execution.
     * Once an endpoint is known to require authentication, subsequent requests send credentials preemptively
     * instead of paying another anonymous round-trip, mirroring the per-session {@code BasicAuthCache} that
     * Apache Maven Resolver keeps on its HTTP client. As with unreachable endpoints, the key is {@code host:port}
     * rather than the full URI because the challenge is a property of the endpoint, not the requested path, so the
     * same host contacted under different paths or ids is deduped. The set is concurrent because resolution runs
     * across multiple threads sharing one execution context.
     */
    public Set<String> getAuthenticationRequiredEndpoints() {
        return computeMessageIfAbsent(MAVEN_AUTHENTICATION_REQUIRED_ENDPOINTS, k -> ConcurrentHashMap.newKeySet());
    }

    /**
     * The rate-limiting counterpart to {@link #getUnreachableEndpoints()}: connection endpoints, each a
     * {@code host:port}, that answered HTTP 429 during this execution, mapped to the instant until which
     * requests to them are skipped rather than sent. A 429 is transient, so it is never negative-cached; this
     * map is what keeps every subsequent lookup from re-asking a host that has already said it is throttling.
     * As with unreachable endpoints, the key is {@code host:port} rather than the full URI because rate limits
     * are imposed per host, not per path. The map is concurrent because resolution runs across multiple
     * threads sharing one execution context.
     */
    public Map<String, Instant> getThrottledEndpoints() {
        return computeMessageIfAbsent(MAVEN_THROTTLED_ENDPOINTS, k -> new ConcurrentHashMap<>());
    }

    public MavenExecutionContextView setResolutionListener(ResolutionEventListener listener) {
        putMessage(MAVEN_RESOLUTION_LISTENER, listener);
        return this;
    }

    public ResolutionEventListener getResolutionListener() {
        return getMessage(MAVEN_RESOLUTION_LISTENER, ResolutionEventListener.NOOP);
    }

    public MavenExecutionContextView setMirrors(@Nullable Collection<MavenRepositoryMirror> mirrors) {
        putMessage(MAVEN_MIRRORS, mirrors);
        return this;
    }

    public Collection<MavenRepositoryMirror> getMirrors() {
        return getMessage(MAVEN_MIRRORS, emptyList());
    }

    /**
     * Get mirrors set on this execution context, unless overridden by a supplied maven settings file.
     *
     * @param mavenSettings The maven settings defining mirrors to use, if any.
     * @return The mirrors to use for dependency resolution.
     */
    public Collection<MavenRepositoryMirror> getMirrors(@Nullable MavenSettings mavenSettings) {
        if (mavenSettings != null) {
            return mapMirrors(mavenSettings);
        }
        return getMirrors();
    }

    public MavenExecutionContextView setCredentials(Collection<MavenRepositoryCredentials> credentials) {
        putMessage(MAVEN_CREDENTIALS, credentials);
        return this;
    }

    public Collection<MavenRepositoryCredentials> getCredentials() {
        return getMessage(MAVEN_CREDENTIALS, emptyList());
    }

    /**
     * Get credentials set on this execution context, unless overridden by a supplied maven settings file.
     *
     * @param mavenSettings The maven settings defining credentials (in its server configuration) to use, if any.
     * @return The credentials to use for dependency resolution.
     */
    public Collection<MavenRepositoryCredentials> getCredentials(@Nullable MavenSettings mavenSettings) {

        //Prefer any credentials defined in the mavenSettings passed to this method, but also consider any credentials
        //defined in the context as well.
        List<MavenRepositoryCredentials> credentials = new ArrayList<>();
        if (mavenSettings != null) {
            credentials.addAll(mapCredentials(mavenSettings));
        }
        credentials.addAll(getMessage(MAVEN_CREDENTIALS, emptyList()));
        return credentials;
    }

    public MavenExecutionContextView setPomCache(MavenPomCache pomCache) {
        putMessage(MAVEN_POM_CACHE, pomCache);
        return this;
    }

    public MavenPomCache getPomCache() {
        return (MavenPomCache) getMessages().computeIfAbsent(MAVEN_POM_CACHE, k -> new InMemoryMavenPomCache());
    }

    public MavenExecutionContextView setArtifactCache(MavenArtifactCache artifactCache) {
        putMessage(MAVEN_ARTIFACT_CACHE, artifactCache);
        return this;
    }

    /**
     * Get a shared {@link MavenArtifactCache} for this execution context, lazily initializing one
     * on first access. Defaults to a {@link LocalMavenArtifactCache} at
     * {@code ~/.rewrite/cache/artifacts}, falling back to a single JVM-lifetime temp directory
     * if the user home directory is not writable.
     * <p>
     * Callers that want to override this (for example, to point at a shared on-disk cache backed
     * by a persistent volume) can do so via {@link #setArtifactCache(MavenArtifactCache)} before
     * any recipe visitor resolves artifacts.
     */
    public MavenArtifactCache getArtifactCache() {
        return (MavenArtifactCache) getMessages().computeIfAbsent(MAVEN_ARTIFACT_CACHE, k -> defaultArtifactCache());
    }

    private static MavenArtifactCache defaultArtifactCache() {
        try {
            Path cacheDir = Paths.get(System.getProperty("user.home"), ".rewrite", "cache", "artifacts");
            Files.createDirectories(cacheDir);
            return new LocalMavenArtifactCache(cacheDir);
        } catch (Exception e) {
            return TempArtifactCacheHolder.INSTANCE;
        }
    }

    /**
     * Holds a single JVM-lifetime temp-directory artifact cache, used as a fallback when
     * {@code ~/.rewrite/cache/artifacts} cannot be created.
     */
    private static final class TempArtifactCacheHolder {
        static final MavenArtifactCache INSTANCE;

        static {
            try {
                Path tempDir = Files.createTempDirectory("rewrite-artifact-cache");
                tempDir.toFile().deleteOnExit();
                INSTANCE = new LocalMavenArtifactCache(tempDir);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    public MavenExecutionContextView setLocalRepository(MavenRepository localRepository) {
        putMessage(MAVEN_LOCAL_REPOSITORY, localRepository);
        return this;
    }

    public MavenRepository getLocalRepository() {
        MavenRepository configuredProperty = getMessage(MAVEN_LOCAL_REPOSITORY);
        if (configuredProperty != null) {
            return configuredProperty;
        }
        MavenSettings settings = getSettings();
        if (settings != null) {
            return settings.getMavenLocal();
        }
        return MAVEN_LOCAL_DEFAULT;
    }

    public MavenExecutionContextView setAddLocalRepository(boolean useLocalRepository) {
        putMessage(MAVEN_ADD_LOCAL_REPOSITORY, useLocalRepository);
        return this;
    }

    public @Nullable Boolean getAddLocalRepository() {
        return getMessage(MAVEN_ADD_LOCAL_REPOSITORY, null);
    }

    public MavenExecutionContextView setAddCentralRepository(boolean useCentralRepository) {
        putMessage(MAVEN_ADD_CENTRAL_REPOSITORY, useCentralRepository);
        return this;
    }

    public @Nullable Boolean getAddCentralRepository() {
        return getMessage(MAVEN_ADD_CENTRAL_REPOSITORY);
    }

    public MavenExecutionContextView setRepositories(List<MavenRepository> repositories) {
        putMessage(MAVEN_REPOSITORIES, repositories);
        return this;
    }

    public List<MavenRepository> getRepositories() {
        return getMessage(MAVEN_REPOSITORIES, emptyList());
    }

    /**
     * Get repositories set on this execution context, unless overridden by a supplied maven settings file.
     *
     * @param mavenSettings  The maven settings defining repositories to use, if any.
     * @param activeProfiles The active profiles to use, if any, with the accompanying maven settings.
     * @return The repositories to use for dependency resolution.
     */
    public List<MavenRepository> getRepositories(@Nullable MavenSettings mavenSettings,
                                                 @Nullable List<String> activeProfiles) {
        if (mavenSettings != null) {
            return mapRepositories(mavenSettings, activeProfiles == null ? emptyList() : activeProfiles);
        }
        return getMessage(MAVEN_REPOSITORIES, emptyList());
    }

    /**
     * Require dependency resolution that encounters a matching group:artifact:version coordinate to resolve to a
     * particular dated snapshot version, effectively making snapshot resolution deterministic.
     *
     * @param pinnedSnapshotVersions A set of group:artifact:version and the dated snapshot version to pin them to.
     */
    public MavenExecutionContextView setPinnedSnapshotVersions(Collection<ResolvedGroupArtifactVersion> pinnedSnapshotVersions) {
        putMessage(MAVEN_PINNED_SNAPSHOT_VERSIONS, pinnedSnapshotVersions);
        return this;
    }

    public Collection<ResolvedGroupArtifactVersion> getPinnedSnapshotVersions() {
        return getMessage(MAVEN_PINNED_SNAPSHOT_VERSIONS, emptyList());
    }

    public MavenExecutionContextView setActiveProfiles(List<String> activeProfiles) {
        putMessage(MAVEN_ACTIVE_PROFILES, activeProfiles);
        return this;
    }

    public List<String> getActiveProfiles() {
        return getMessage(MAVEN_ACTIVE_PROFILES, emptyList());
    }

    /**
     * Sets the system properties that decide whether a profile's {@code <os>}, {@code <jdk>} or {@code <property>}
     * activation applies. When unset, the host's {@link System#getProperties()} are used, as Maven does. A fixed map
     * makes profile activation the same on every machine.
     */
    public MavenExecutionContextView setActivationSystemProperties(@Nullable Map<String, String> activationSystemProperties) {
        putMessage(MAVEN_ACTIVATION_SYSTEM_PROPERTIES, activationSystemProperties);
        return this;
    }

    public @Nullable Map<String, String> getActivationSystemProperties() {
        return getMessage(MAVEN_ACTIVATION_SYSTEM_PROPERTIES, null);
    }

    /**
     * Replaces the current Maven execution settings with the provided {@link MavenSettings}.
     * <p>
     * This method does <strong>not</strong> merge with or preserve any existing configuration.
     * All previously configured repositories, mirrors, credentials, active profiles,
     * and local repository settings will be discarded and replaced entirely with those
     * derived from the given {@code settings}.
     * </p>
     *
     * <p>If {@code settings} is {@code null}, this call is a no-op and the current
     * configuration remains unchanged.</p>
     *
     * @param settings        the Maven settings to apply; if {@code null}, no changes are made
     * @param activeProfiles  additional active profiles to consider; these are resolved
     *                        against the provided settings to determine the effective profiles
     * @return this execution context view with the updated Maven settings applied
     */
    public MavenExecutionContextView setMavenSettings(@Nullable MavenSettings settings, String... activeProfiles) {
        if (settings == null) {
            return this;
        }

        putMessage(MAVEN_SETTINGS, settings);
        List<String> effectiveActiveProfiles = mapActiveProfiles(settings, activeProfiles);
        setActiveProfiles(effectiveActiveProfiles);
        setCredentials(mapCredentials(settings));
        setMirrors(mapMirrors(settings));
        setLocalRepository(settings.getMavenLocal());
        setRepositories(mapRepositories(settings, effectiveActiveProfiles));

        return this;
    }

    public @Nullable MavenSettings getSettings() {
        return getMessage(MAVEN_SETTINGS, null);
    }

    /**
     * The maven settings in effect are a combination of the settings defined in the context and the settings that
     * were in effect when a given pom was parsed.
     *
     */
    public @Nullable MavenSettings effectiveSettings(MavenResolutionResult mrr) {
        MavenSettings effectiveSettings = getMessage(MAVEN_SETTINGS);
        if (effectiveSettings == null) {
            effectiveSettings = mrr.getMavenSettings();
        } else {
            effectiveSettings = effectiveSettings.merge(mrr.getMavenSettings());
        }
        return effectiveSettings;
    }

    private static List<String> mapActiveProfiles(MavenSettings settings, String... activeProfiles) {
        if (settings.getActiveProfiles() == null) {
            return Arrays.asList(activeProfiles);
        }
        return Stream.concat(
                        settings.getActiveProfiles().getActiveProfiles().stream(),
                        Arrays.stream(activeProfiles))
                .distinct()
                .collect(toList());
    }

    private static List<MavenRepositoryCredentials> mapCredentials(MavenSettings settings) {
        if (settings.getServers() != null) {
            return settings.getServers().getServers().stream()
                    .map(server -> new MavenRepositoryCredentials(server.getId(), server.getUsername(), server.getPassword()))
                    .collect(toList());
        }
        return emptyList();
    }

    private static List<MavenRepositoryMirror> mapMirrors(MavenSettings settings) {
        if (settings.getMirrors() != null) {
            return settings.getMirrors().getMirrors().stream()
                    .map(mirror -> new MavenRepositoryMirror(mirror.getId(), mirror.getUrl(), mirror.getMirrorOf(), mirror.getReleases(), mirror.getSnapshots(), settings.getServers()))
                    .collect(toList());
        }
        return emptyList();
    }

    private List<MavenRepository> mapRepositories(MavenSettings settings, List<String> activeProfiles) {
        Map<String, MavenRepository> repositories = this.getRepositories().stream()
                .collect(toMap(MavenRepository::getId, r -> r, (a, b) -> a));
        return settings.getActiveRepositories(activeProfiles).stream()
                .map(repo -> {
                    try {
                        MavenRepository knownRepo = repositories.get(repo.getId());
                        if (knownRepo != null) {
                            return new MavenRepository(
                                    repo.getId(),
                                    repo.getUrl(),
                                    repo.getReleases() != null ? repo.getReleases().getEnabled() : knownRepo.getReleases(),
                                    repo.getSnapshots() != null ? repo.getSnapshots().getEnabled() : knownRepo.getSnapshots(),
                                    knownRepo.isKnownToExist() && knownRepo.getUri().equals(repo.getUrl()),
                                    knownRepo.getUsername(),
                                    knownRepo.getPassword(),
                                    knownRepo.getTimeout(),
                                    knownRepo.getDeriveMetadataIfMissing()
                            );
                        } else {
                            return new MavenRepository(
                                    repo.getId(),
                                    repo.getUrl(),
                                    repo.getReleases() == null ? null : repo.getReleases().getEnabled(),
                                    repo.getSnapshots() == null ? null : repo.getSnapshots().getEnabled(),
                                    null,
                                    null,
                                    null
                            );
                        }
                    } catch (Exception exception) {
                        //noinspection DataFlowIssue
                        this.getOnError().accept(new MavenParsingException(
                                "Unable to parse URL %s for Maven settings repository id %s",
                                exception,
                                repo.getUrl(), repo.getId()));
                        return null;
                    }
                })
                .filter(Objects::nonNull)
                .collect(toList());
    }
}
