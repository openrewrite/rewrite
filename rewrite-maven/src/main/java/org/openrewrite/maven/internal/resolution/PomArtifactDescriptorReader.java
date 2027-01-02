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
import org.openrewrite.maven.MavenDownloadingException;
import org.apache.maven.model.DistributionManagement;
import org.apache.maven.model.Model;
import org.apache.maven.model.Relocation;
import org.apache.maven.model.building.ModelSource;
import org.apache.maven.model.resolution.UnresolvableModelException;
import org.apache.maven.repository.internal.ArtifactDescriptorUtils;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.ArtifactTypeRegistry;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.impl.ArtifactDescriptorReader;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactDescriptorException;
import org.eclipse.aether.resolution.ArtifactDescriptorPolicy;
import org.eclipse.aether.resolution.ArtifactDescriptorPolicyRequest;
import org.eclipse.aether.resolution.ArtifactDescriptorRequest;
import org.eclipse.aether.resolution.ArtifactDescriptorResult;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.*;

/**
 * Reads a dependency's pom for Maven Resolver, building its effective model with {@link EffectiveModelBuilder}. As in
 * Maven, a missing or invalid pom gives a dependency with no children. A parent or BOM that cannot be downloaded
 * always fails the read. Each run's inputs come from the {@link CollectContext} on the session.
 */
class PomArtifactDescriptorReader implements ArtifactDescriptorReader {

    @Override
    public ArtifactDescriptorResult readArtifactDescriptor(RepositorySystemSession session,
                                                           ArtifactDescriptorRequest request)
            throws ArtifactDescriptorException {
        CollectContext cc = CollectContext.from(session);
        cc.getDescriptorReads().incrementAndGet();
        ArtifactDescriptorResult result = new ArtifactDescriptorResult(request);
        List<MavenRepository> repositories = toMavenRepositories(request.getRepositories(), cc);
        RepositoryPomReader pomReader = new RepositoryPomReader(cc.getSystem(), session, cc.getPomCache());
        // Share the session's model cache, so a common parent or BOM is built only once. Location tracking is off,
        // because only dependencies, dependency management and repositories are read.
        EffectiveModelBuilder effectivePom =
                new EffectiveModelBuilder(cc.getSystem(), session, repositories, session.getCache(), false);

        Set<String> visited = new LinkedHashSet<>();
        Artifact artifact = request.getArtifact();
        while (true) {
            // Put the concrete version in the graph, because the jar is downloaded using the version in the graph.
            if (RepositoryPomReader.isMetaVersion(artifact.getVersion())) {
                artifact = concreteVersion(pomReader, artifact, repositories);
                result.setArtifact(artifact);
            }
            String g = artifact.getGroupId(), a = artifact.getArtifactId(), v = artifact.getVersion();
            if (!visited.add(g + ':' + a + ':' + artifact.getBaseVersion())) {
                return failInvalid(cc, session, request, result, artifact,
                        "Artifact relocations form a cycle: " + visited);
            }

            byte[] xml = pomXml(cc, pomReader, repositories, g, a, v);
            if (xml == null) {
                // IGNORE_MISSING allows a missing pom and returns an empty descriptor. Otherwise the read fails.
                cc.getDescriptorFailures().put(new GroupArtifactVersion(g, a, v),
                        new CollectContext.DescriptorFailure(true,
                                pomReader.isNotFoundEverywhere(new GroupArtifactVersion(g, a, v)), "not found",
                                responses(pomReader, g, a, v)));
                if ((policy(session, request, artifact) & ArtifactDescriptorPolicy.IGNORE_MISSING) != 0) {
                    return result;
                }
                result.addException(new UnresolvableModelException("Could not find " + g + ':' + a + ':' + v, g, a, v));
                throw new ArtifactDescriptorException(result);
            }

            ModelBuildingOutcome outcome = effectivePom.build(
                    xml, syntheticRequested(g, a, v), cc.getSettings(), cc.getReactor(), cc.getCtx());
            cc.getServedBy().putAll(pomReader.getServedBy());
            cc.getServedBy().putAll(outcome.getServedBy());
            cc.getReactorPoms().putAll(pomReader.getReactorPoms());
            cc.getReactorPoms().putAll(outcome.getReactorPoms());
            if (!outcome.isSuccess()) {
                Throwable failure = requireNonNull(outcome.getFailure());
                // Maven always fails on a parent or BOM it cannot download. An invalid model, like one with a cycle,
                // is allowed under IGNORE_INVALID.
                if (failure instanceof MavenDownloadingException) {
                    result.addException((Exception) failure);
                    throw new ArtifactDescriptorException(result, failure.getMessage(), failure);
                }
                return failInvalid(cc, session, request, result, artifact,
                        failure.getMessage() == null ? failure.toString() : failure.getMessage());
            }

            Model model = requireNonNull(outcome.getResult()).getEffectiveModel();
            Relocation relocation = relocation(model);
            if (relocation == null) {
                populateResult(session, result, model);
                recordDeclaredDependencies(cc, artifact, model);
                return result;
            }
            result.addRelocation(artifact);
            artifact = relocate(artifact, relocation);
            result.setArtifact(artifact);
        }
    }

    /** The artifact at the version {@code RELEASE} or {@code LATEST} stands for, or as it is when none is found. */
    private static Artifact concreteVersion(RepositoryPomReader pomReader, Artifact artifact,
                                            List<MavenRepository> repositories) {
        try {
            return artifact.setVersion(pomReader.resolveHighestMatchingVersion(
                    artifact.getGroupId(), artifact.getArtifactId(), artifact.getVersion(), repositories));
        } catch (UnresolvableModelException e) {
            return artifact; // the pom read reports the failure
        }
    }

    /** A reactor member's printed XML, or else the pom fetched through {@link RepositoryPomReader}, or null. */
    private byte @Nullable [] pomXml(CollectContext cc, RepositoryPomReader pomReader,
                                     List<MavenRepository> repositories, String g, String a, String v) {
        byte[] reactorXml = cc.getReactor().reactorPomXml(g, a, v);
        if (reactorXml != null) {
            byte[] ensured = DefaultMavenResolution.ensureModelVersion(reactorXml);
            // Record the reactor pom as if a repository served it. The mapper then finds its licenses and declared
            // dependencies.
            pomReader.recordReactorServed(g, a, v, ensured);
            return ensured;
        }
        try {
            return DefaultMavenResolution.ensureModelVersion(readAll(pomReader.resolvePom(g, a, v, repositories)));
        } catch (UnresolvableModelException e) {
            return null;
        }
    }

    private ArtifactDescriptorResult failInvalid(CollectContext cc, RepositorySystemSession session,
                                                 ArtifactDescriptorRequest request, ArtifactDescriptorResult result,
                                                 Artifact artifact, String reason) throws ArtifactDescriptorException {
        cc.getDescriptorFailures().put(gav(artifact),
                new CollectContext.DescriptorFailure(false, false, reason, Collections.emptyMap()));
        if ((policy(session, request, artifact) & ArtifactDescriptorPolicy.IGNORE_INVALID) != 0) {
            return result;
        }
        result.addException(new IllegalStateException(reason));
        throw new ArtifactDescriptorException(result, reason);
    }

    // --- Model -> ArtifactDescriptorResult, as Maven's ArtifactDescriptorReaderDelegate.populateResult does --------

    private void populateResult(RepositorySystemSession session, ArtifactDescriptorResult result, Model model) {
        ArtifactTypeRegistry stereotypes = session.getArtifactTypeRegistry();
        ResolverSettings settings = ResolverSettings.from(session);
        for (org.apache.maven.model.Repository r : model.getRepositories()) {
            // Maven Resolver applies mirrors later. A repository that can never be requested is left out.
            if (settings == null || settings.declaredRepository(new MavenRepository(r.getId(), r.getUrl(),
                    null, null, false, null, null, null, null)) != null) {
                result.addRepository(ArtifactDescriptorUtils.toRemoteRepository(r));
            }
        }
        for (org.apache.maven.model.Dependency d : model.getDependencies()) {
            result.addDependency(DependencyConversions.toAether(d, stereotypes));
        }
        if (model.getDependencyManagement() != null) {
            for (org.apache.maven.model.Dependency d :
                    model.getDependencyManagement().getDependencies()) {
                result.addManagedDependency(DependencyConversions.toAether(d, stereotypes));
            }
        }
    }

    // Records the effective model's dependencies, including inherited ones, for the exclusion report. The key uses the
    // base version to match the mapper's node GAV.
    private static void recordDeclaredDependencies(CollectContext cc, Artifact artifact, Model model) {
        GroupArtifactVersion gav =
                new GroupArtifactVersion(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion());
        List<GroupArtifact> declared = new ArrayList<>(model.getDependencies().size());
        for (org.apache.maven.model.Dependency d : model.getDependencies()) {
            declared.add(new GroupArtifact(d.getGroupId() == null ? "" : d.getGroupId(), d.getArtifactId()));
        }
        cc.getDeclaredDependencies().put(gav, declared);
    }

    // --- helpers ---------------------------------------------------------------------------------------------------

    private static @Nullable Relocation relocation(Model model) {
        DistributionManagement distMgmt = model.getDistributionManagement();
        return distMgmt == null ? null : distMgmt.getRelocation();
    }

    // As in Maven, a relocation keeps any original coordinate it does not set. The classifier and extension never
    // change.
    private static Artifact relocate(Artifact artifact, Relocation relocation) {
        String g = relocation.getGroupId() != null ? relocation.getGroupId() : artifact.getGroupId();
        String a = relocation.getArtifactId() != null ? relocation.getArtifactId() : artifact.getArtifactId();
        String v = relocation.getVersion() != null ? relocation.getVersion() : artifact.getVersion();
        return new DefaultArtifact(g, a, artifact.getClassifier(), artifact.getExtension(), v);
    }

    private static int policy(RepositorySystemSession session, ArtifactDescriptorRequest request, Artifact artifact) {
        ArtifactDescriptorPolicy policy = session.getArtifactDescriptorPolicy();
        return policy == null ? ArtifactDescriptorPolicy.STRICT :
                policy.getPolicy(session, new ArtifactDescriptorPolicyRequest(artifact, request.getRequestContext()));
    }

    private static Map<MavenRepository, String> responses(RepositoryPomReader pomReader, String g, String a, String v) {
        Map<MavenRepository, String> r = pomReader.responsesFor(new GroupArtifactVersion(g, a, v));
        return r == null ? Collections.emptyMap() : r;
    }

    private static GroupArtifactVersion gav(Artifact artifact) {
        return new GroupArtifactVersion(artifact.getGroupId(), artifact.getArtifactId(), artifact.getVersion());
    }

    private static Pom syntheticRequested(String g, String a, String v) {
        return Pom.builder().gav(new ResolvedGroupArtifactVersion(null, g, a, v, null)).build();
    }

    private static byte[] readAll(ModelSource source) {
        try (InputStream in = source.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int read; (read = in.read(buffer)) != -1; ) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private List<MavenRepository> toMavenRepositories(List<RemoteRepository> remotes, CollectContext cc) {
        Map<String, MavenRepository> byUri = new HashMap<>();
        for (MavenRepository repo : cc.getRequestRepositories()) {
            byUri.put(repo.getUri(), repo);
        }
        List<MavenRepository> out = new ArrayList<>(remotes.size());
        for (RemoteRepository remote : remotes) {
            // Reuse the caller's repository when the URL matches, since it carries credentials. A repository found in a
            // pom has none.
            MavenRepository known = byUri.get(remote.getUrl());
            out.add(known != null ? known : new MavenRepository(remote.getId(), remote.getUrl(),
                    enabled(remote, false), enabled(remote, true), false, null, null, null, null));
        }
        return out;
    }

    private static String enabled(RemoteRepository remote, boolean snapshot) {
        return String.valueOf(remote.getPolicy(snapshot).isEnabled());
    }

    private static <T> T requireNonNull(@Nullable T value) {
        if (value == null) {
            throw new IllegalStateException("Expected a non-null value");
        }
        return value;
    }
}
