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

import org.jspecify.annotations.Nullable;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.apache.maven.model.Activation;
import org.apache.maven.model.ActivationProperty;
import org.apache.maven.model.Profile;
import org.apache.maven.model.Repository;
import org.apache.maven.model.RepositoryPolicy;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.repository.AuthenticationSelector;
import org.eclipse.aether.repository.MirrorSelector;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.util.repository.AuthenticationBuilder;
import org.eclipse.aether.util.repository.DefaultAuthenticationSelector;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.internal.RawRepositories;
import org.openrewrite.maven.tree.*;

import java.util.*;

/**
 * Pure translation (no I/O) of {@link MavenExecutionContextView} + its {@link MavenSettings} into the inputs Maven
 * Resolver and the model builder need: the ordered request-repository list, the session-level
 * {@link MirrorSelector}/{@link AuthenticationSelector} for descriptor-discovered repositories, the
 * {@link MavenRepositoryRequests} the transport sends, and {@link EffectiveSettings}.
 * <p>
 * Ordering and the settings-presence seam trap mirror {@code MavenPomDownloader.distinctNormalizedRepositories} /
 * {@code MavenExecutionContextView.getRepositories} exactly. Mirrors are applied on both the request list (a) and the
 * session {@link #mirrorSelector()} (b) through the same {@link MavenRepositoryMirror} semantics, so both paths agree.
 * There is deliberately no {@code ProxySelector}: settings {@code <proxies>} stay the sender's concern.
 */
public class ResolverSettings {

    /** Session config-property key under which a session's {@link ResolverSettings} is stored. */
    static final String SESSION_KEY = "openrewrite.resolverSettings";

    private final MavenExecutionContextView ctx;
    private final @Nullable MavenSettings settings;
    private final @Nullable List<String> activeProfiles;
    private final Collection<MavenRepositoryMirror> mirrors;
    private final Collection<MavenRepositoryCredentials> credentials;
    private final MavenRepositoryRequests repositoryRequests;

    public ResolverSettings(MavenExecutionContextView ctx, @Nullable MavenSettings settings,
                          @Nullable List<String> activeProfiles) {
        this.ctx = ctx;
        this.settings = settings;
        this.activeProfiles = activeProfiles;
        this.mirrors = ctx.getMirrors(settings);
        this.credentials = ctx.getCredentials(settings);
        this.repositoryRequests = new MavenRepositoryRequests(
                HttpSenderExecutionContextView.view(ctx).getHttpSender(), ctx, settings);
    }

    static @Nullable ResolverSettings from(RepositorySystemSession session) {
        Object settings = session.getConfigProperties().get(SESSION_KEY);
        return settings instanceof ResolverSettings ? (ResolverSettings) settings : null;
    }

    /** Default for the Maven-parsing path (project-poms constructor): absent knob means include. */
    public static boolean addLocalRepository(MavenExecutionContextView ctx) {
        return !Boolean.FALSE.equals(ctx.getAddLocalRepository());
    }

    /** Default for the Maven-parsing path (project-poms constructor): absent knob means include. */
    public static boolean addCentralRepository(MavenExecutionContextView ctx) {
        return !Boolean.FALSE.equals(ctx.getAddCentralRepository());
    }

    /**
     * (a) The ordered request-repository list: local &rarr; settings/ctx &rarr; passed pom repos &rarr; central,
     * id-keyed with later same-id entries overwriting earlier, then each interpolated, mirror-applied, and
     * credential-attached, then de-duplicated by resulting id (first wins), leaving out any that can never be
     * requested (see {@link #declaredRepository}). When {@code settings != null} the
     * settings-presence seam trap applies: {@code ctx.getRepositories} returns only the settings' active repositories
     * (enriched by same-id ctx repos), so ctx-injected repos without a matching settings id are dropped.
     */
    public List<MavenRepository> requestRepositories(List<MavenRepository> pomRepositories,
                                                     boolean addLocalRepository,
                                                     boolean addCentralRepository,
                                                     Map<String, String> properties) {
        Map<@Nullable String, MavenRepository> byId = new LinkedHashMap<>();
        if (addLocalRepository) {
            byId.put("local", ctx.getLocalRepository());
        }
        for (MavenRepository repo : ctx.getRepositories(settings, activeProfiles)) {
            byId.put(repo.getId(), repo);
        }
        for (MavenRepository repo : pomRepositories) {
            byId.put(repo.getId(), repo);
        }
        if (addCentralRepository && !byId.containsKey("central")) {
            byId.put("central", MavenRepository.MAVEN_CENTRAL);
        }

        List<MavenRepository> result = new ArrayList<>();
        Set<@Nullable String> seen = new HashSet<>();
        for (MavenRepository repo : byId.values()) {
            MavenRepository normalized = normalize(repo, properties);
            if (isRequestable(normalized) && seen.add(normalized.getId())) {
                result.add(normalized);
            }
        }
        return result;
    }

    private MavenRepository normalize(MavenRepository repo, Map<String, String> properties) {
        MavenRepository normalized = repo;
        if (normalized.getUri().contains("${")) {
            normalized = normalized.withUri(
                    ResolvedPom.placeholderHelper.replacePlaceholders(normalized.getUri(), properties::get));
        }
        normalized = MavenRepositoryMirror.apply(mirrors, normalized);
        normalized = MavenRepositoryCredentials.apply(credentials, normalized);
        return normalized;
    }

    /**
     * A repository a POM declares, mirrored and with credentials as the request repositories are, or null when it can
     * never be requested. Like {@code MavenPomDownloader.normalizeRepository}, that is a repository with an unresolved
     * placeholder, the 0.0.0.0 address Maven's http blocker mirrors to, or a scheme other than http(s) or file, and it
     * is reported to the resolution listener.
     */
    public @Nullable MavenRepository declaredRepository(MavenRepository repository) {
        MavenRepository normalized = MavenRepositoryCredentials.apply(credentials,
                MavenRepositoryMirror.apply(mirrors, repository));
        return isRequestable(normalized) ? normalized : null;
    }

    private boolean isRequestable(MavenRepository repository) {
        if (repository.isKnownToExist()) {
            return true;
        }
        String uri = repository.getUri();
        String reason = uri.contains("${") ? "contains an unresolved property placeholder." :
                uri.contains("0.0.0.0") ? "has invalid IP address." :
                        !uri.regionMatches(true, 0, "file:", 0, 5) && !uri.regionMatches(true, 0, "http", 0, 4) ?
                                "is not HTTP(S)." : null;
        if (reason == null) {
            return true;
        }
        ctx.getResolutionListener().repositoryAccessFailed(uri,
                new IllegalArgumentException("Repository " + uri + " " + reason));
        return false;
    }

    /**
     * (b) The session mirror selector for descriptor-discovered repositories. It delegates to the same
     * {@link MavenRepositoryMirror} semantics as {@link #requestRepositories}, so a repository the request list would
     * mirror is mirrored identically here — the two paths agree by construction. Returns {@code null} (aether's
     * "no mirror" contract) when no mirror matches.
     */
    public MirrorSelector mirrorSelector() {
        return this::applyMirror;
    }

    private @Nullable RemoteRepository applyMirror(RemoteRepository repository) {
        MavenRepository as = new MavenRepository(repository.getId(), repository.getUrl(),
                null, null, false, null, null, null, null);
        MavenRepository mirrored = MavenRepositoryMirror.apply(mirrors, as);
        if (mirrored == as) {
            return null;
        }
        return new RemoteRepository.Builder(repository)
                .setId(mirrored.getId())
                .setUrl(mirrored.getUri())
                .build();
    }

    /**
     * (b) The session authentication selector, populated from settings servers (whose passwords are already decrypted
     * by {@code MavenSettings.parse} via {@code MavenSecuritySettings}) plus any ctx-injected credentials, keyed by
     * server/repository id.
     */
    public AuthenticationSelector authenticationSelector() {
        DefaultAuthenticationSelector selector = new DefaultAuthenticationSelector();
        for (MavenRepositoryCredentials credential : credentials) {
            selector.add(credential.getId(), new AuthenticationBuilder()
                    .addUsername(credential.getUsername())
                    .addPassword(credential.getPassword())
                    .build());
        }
        return selector;
    }

    /**
     * (c) The requests the session's transport sends, with each server's timeout, HTTP headers and credentials.
     */
    public MavenRepositoryRequests repositoryRequests() {
        return repositoryRequests;
    }

    /**
     * (d) The {@link EffectiveSettings} for the model builder's {@code ModelBuildingRequest}: settings profiles as
     * Maven model profiles (Maven owns their activation), explicitly-active profile ids, and the given user properties
     * and Maven version.
     */
    public EffectiveSettings effectiveSettings(Map<String, String> userProperties, @Nullable String mavenVersion) {
        List<Profile> externalProfiles = new ArrayList<>();
        List<String> activeProfileIds = new ArrayList<>();
        if (settings != null) {
            if (settings.getProfiles() != null) {
                for (MavenSettings.Profile profile : settings.getProfiles().getProfiles()) {
                    externalProfiles.add(toModelProfile(profile));
                }
            }
            if (settings.getActiveProfiles() != null) {
                activeProfileIds.addAll(settings.getActiveProfiles().getActiveProfiles());
            }
        }
        if (activeProfiles != null) {
            for (String id : activeProfiles) {
                if (!activeProfileIds.contains(id)) {
                    activeProfileIds.add(id);
                }
            }
        }
        return new EffectiveSettings(externalProfiles, activeProfileIds, new LinkedHashMap<>(userProperties),
                mavenVersion);
    }

    private static Profile toModelProfile(MavenSettings.Profile profile) {
        Profile model = new Profile();
        model.setId(profile.getId());
        model.setSource("settings.xml");
        ProfileActivation activation = profile.getActivation();
        if (activation != null) {
            Activation modelActivation = new Activation();
            if (activation.getActiveByDefault() != null) {
                modelActivation.setActiveByDefault(activation.getActiveByDefault());
            }
            modelActivation.setJdk(activation.getJdk());
            ProfileActivation.Property property = activation.getProperty();
            if (property != null) {
                ActivationProperty modelProperty = new ActivationProperty();
                modelProperty.setName(property.getName());
                modelProperty.setValue(property.getValue());
                modelActivation.setProperty(modelProperty);
            }
            model.setActivation(modelActivation);
        }
        if (profile.getRepositories() != null) {
            for (RawRepositories.Repository repository : profile.getRepositories().getRepositories()) {
                model.addRepository(toModelRepository(repository));
            }
        }
        return model;
    }

    private static Repository toModelRepository(RawRepositories.Repository repository) {
        Repository model = new Repository();
        model.setId(repository.getId());
        model.setUrl(repository.getUrl());
        model.setReleases(toModelPolicy(repository.getReleases()));
        model.setSnapshots(toModelPolicy(repository.getSnapshots()));
        return model;
    }

    private static @Nullable RepositoryPolicy toModelPolicy(RawRepositories.@Nullable ArtifactPolicy policy) {
        if (policy == null) {
            return null;
        }
        RepositoryPolicy model = new RepositoryPolicy();
        if (policy.getEnabled() != null) {
            model.setEnabled(policy.getEnabled());
        }
        return model;
    }
}
