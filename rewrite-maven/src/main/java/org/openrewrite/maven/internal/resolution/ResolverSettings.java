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

import lombok.Getter;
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
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.internal.RawRepositories;
import org.openrewrite.maven.tree.*;

import java.util.*;

/**
 * Turns the execution context and its {@link MavenSettings} into the inputs that Maven Resolver and the model builder
 * need. It does no I/O. Proxies are left to the HTTP sender.
 */
public class ResolverSettings {

    /** The session config property that holds the session's {@link ResolverSettings}. */
    static final String SESSION_KEY = "openrewrite.resolverSettings";

    private final MavenExecutionContextView ctx;
    private final @Nullable MavenSettings settings;
    private final @Nullable List<String> activeProfiles;
    private final Collection<MavenRepositoryMirror> mirrors;
    private final Collection<MavenRepositoryCredentials> credentials;
    /** The requests the session sends, with each server's timeout, HTTP headers and credentials. */
    @Getter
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

    MavenPomCache pomCache() {
        return ctx.getPomCache();
    }

    /** The repositories from the settings and the context, with their mirrors and credentials. */
    List<MavenRepository> configuredRepositories() {
        return requestRepositories(Collections.emptyList(), addLocalRepository(ctx), addCentralRepository(ctx),
                Collections.emptyMap());
    }

    /** The listener to tell about downloads and repositories that can't be reached. It gets one event at a time. */
    public ResolutionEventListener listener() {
        return repositoryRequests.listener();
    }

    /** Whether to add the local repository, which is true unless the context turns it off. */
    public static boolean addLocalRepository(MavenExecutionContextView ctx) {
        return !Boolean.FALSE.equals(ctx.getAddLocalRepository());
    }

    /** Whether to add Maven Central, which is true unless the context turns it off. */
    public static boolean addCentralRepository(MavenExecutionContextView ctx) {
        return !Boolean.FALSE.equals(ctx.getAddCentralRepository());
    }

    /**
     * The repositories to request, in order: local, settings or context, the pom's own, then Maven Central. A later
     * repository replaces an earlier one with the same id. Each gets its mirror and credentials, and a repository that
     * can never be requested is left out.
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

        // A mirror can stand for several repositories. As in Maven, it then allows releases or snapshots if any of them
        // does.
        Map<@Nullable String, MavenRepository> result = new LinkedHashMap<>();
        for (MavenRepository repo : byId.values()) {
            MavenRepository normalized = normalize(repo, properties);
            if (isRequestable(normalized)) {
                result.merge(normalized.getId(), normalized, ResolverSettings::mergePolicies);
            }
        }
        return new ArrayList<>(result.values());
    }

    /**
     * A repository read from pom XML has no credentials, which only a repository object carries. Such an object comes
     * from a caller that declares repositories in code, such as those of a Gradle project. When the two have the same
     * id and URL, the repository from the XML takes the credentials of the object.
     */
    static MavenRepository keepCredentials(MavenRepository fromXml, MavenRepository known) {
        if (fromXml.getUsername() == null && fromXml.getPassword() == null &&
            (known.getUsername() != null || known.getPassword() != null) &&
            Objects.equals(fromXml.getId(), known.getId()) && fromXml.getUri().equals(known.getUri())) {
            return fromXml.withUsername(known.getUsername()).withPassword(known.getPassword());
        }
        return fromXml;
    }

    static MavenRepository mergePolicies(MavenRepository kept, MavenRepository other) {
        MavenRepository merged = kept;
        if ("false".equalsIgnoreCase(kept.getReleases()) && !"false".equalsIgnoreCase(other.getReleases())) {
            merged = merged.withReleases(other.getReleases());
        }
        if ("false".equalsIgnoreCase(kept.getSnapshots()) && !"false".equalsIgnoreCase(other.getSnapshots())) {
            merged = merged.withSnapshots(other.getSnapshots());
        }
        return merged;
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
     * Applies mirrors and credentials to a repository that a pom declares. Returns null when the repository can never
     * be requested, and reports it to the resolution listener.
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
     * Mirrors the repositories that dependency poms declare, with the same rules as {@link #requestRepositories}. It
     * returns {@code null} when no mirror matches.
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
     * Finds credentials by repository id, from the settings servers and the context. Settings passwords are already
     * decrypted.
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
     * The settings for the model builder. Settings profiles become Maven model profiles, so Maven decides when they
     * are active.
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
