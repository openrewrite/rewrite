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
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Parent;
import org.apache.maven.model.Repository;
import org.apache.maven.model.RepositoryPolicy;
import org.apache.maven.model.building.ModelSource;
import org.apache.maven.model.building.StringModelSource;
import org.apache.maven.model.resolution.ModelResolver;
import org.apache.maven.model.resolution.UnresolvableModelException;
import org.openrewrite.maven.tree.MavenRepository;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Finds the pom XML for a parent or BOM when Maven's model builder asks. A pom in the reactor comes from
 * {@link ReactorWorkspace}, and any other from {@link RepositoryPomReader}. Repositories that poms declare are added
 * as Maven adds them, so a parent's repositories also serve its children. A version range picks the highest match.
 */
public class PomCacheModelResolver implements ModelResolver {

    private final RepositoryPomReader pomReader;
    private final ReactorWorkspace reactor;
    private final List<MavenRepository> repositories;

    public PomCacheModelResolver(RepositoryPomReader pomReader, ReactorWorkspace reactor, List<MavenRepository> repositories) {
        this.pomReader = pomReader;
        this.reactor = reactor;
        this.repositories = new ArrayList<>(repositories);
    }

    @Override
    public ModelSource resolveModel(String groupId, String artifactId, String version)
            throws UnresolvableModelException {
        // A BOM in the reactor is read from its current XML. Maven asks the workspace for imports only through
        // resolveEffectiveModel, which returns null, so check the reactor here first.
        byte[] reactorXml = reactor.reactorPomXml(groupId, artifactId, version);
        if (reactorXml != null) {
            byte[] xml = DefaultMavenResolution.ensureModelVersion(reactorXml);
            // Record the BOM as served, so the mappers can find it and its managed dependencies.
            pomReader.recordReactorServed(groupId, artifactId, version, xml);
            return new StringModelSource(new String(xml, StandardCharsets.UTF_8), groupId + ":" + artifactId + ":" + version);
        }
        return pomReader.resolvePom(groupId, artifactId, version, repositories);
    }

    @Override
    public ModelSource resolveModel(Parent parent) throws UnresolvableModelException {
        String version = pomReader.resolveHighestMatchingVersion(
                parent.getGroupId(), parent.getArtifactId(), parent.getVersion(), repositories);
        parent.setVersion(version);
        return resolveModel(parent.getGroupId(), parent.getArtifactId(), version);
    }

    @Override
    public ModelSource resolveModel(Dependency dependency) throws UnresolvableModelException {
        String version = pomReader.resolveHighestMatchingVersion(
                dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion(), repositories);
        dependency.setVersion(version);
        return resolveModel(dependency.getGroupId(), dependency.getArtifactId(), version);
    }

    @Override
    public void addRepository(Repository repository) {
        addRepository(repository, false);
    }

    @Override
    public void addRepository(Repository repository, boolean replace) {
        // Apply mirrors and credentials as Maven does, and skip a repository that can never be used.
        MavenRepository added = toMavenRepository(repository);
        ResolverSettings settings = ResolverSettings.from(pomReader.getSession());
        if (settings != null) {
            added = settings.declaredRepository(added);
            if (added == null) {
                return;
            }
        }
        boolean mirrored = !Objects.equals(added.getId(), repository.getId());
        for (int i = 0; i < repositories.size(); i++) {
            if (repositories.get(i).getId() != null && repositories.get(i).getId().equals(added.getId())) {
                if (mirrored) {
                    // As in Maven, a mirror that stands for several repositories allows what any of them allows
                    repositories.set(i, ResolverSettings.mergePolicies(repositories.get(i), added));
                } else if (replace) {
                    repositories.set(i, ResolverSettings.keepCredentials(added, repositories.get(i)));
                }
                return; // an id already known is never added twice
            }
        }
        repositories.add(added);
    }

    @Override
    public ModelResolver newCopy() {
        return new PomCacheModelResolver(pomReader, reactor, repositories);
    }

    private static MavenRepository toMavenRepository(Repository repository) {
        return new MavenRepository(repository.getId(), repository.getUrl(),
                enabled(repository.getReleases()), enabled(repository.getSnapshots()),
                false, null, null, null, null);
    }

    private static @Nullable String enabled(@Nullable RepositoryPolicy policy) {
        return policy == null ? null : policy.getEnabled();
    }
}
