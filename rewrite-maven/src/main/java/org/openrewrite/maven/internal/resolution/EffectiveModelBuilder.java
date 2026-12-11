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
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.internal.PomXmlRegistry;
import org.openrewrite.maven.cache.MavenPomCache;
import org.apache.maven.model.building.DefaultModelBuilder;
import org.apache.maven.model.building.DefaultModelBuildingRequest;
import org.apache.maven.model.building.ModelBuildingException;
import org.apache.maven.model.building.ModelBuildingRequest;
import org.apache.maven.model.building.ModelBuildingResult;
import org.apache.maven.model.building.StringModelSource;
import org.eclipse.aether.DefaultRepositoryCache;
import org.eclipse.aether.RepositoryCache;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Real Maven's {@link DefaultModelBuilder} wired to rewrite's seams, producing an effective {@link ModelBuildingResult}
 * from real pom XML. The request is configured with {@code validationLevel=MINIMAL}, {@code processPlugins=false},
 * {@code locationTracking} per grade (on for the provenance-grade root/BOM builds, off for the transitive descriptor
 * path, mirroring Maven's own reader), the {@link ModelBuilderFactory} whose no-op {@code PluginManagementInjector}
 * keeps management out of the effective plugin list, external profiles + user properties from
 * {@link EffectiveSettings}, {@link ReactorWorkspace} as the {@code WorkspaceModelResolver},
 * {@link PomCacheModelResolver} over {@link RepositoryPomReader} as the {@code ModelResolver}, and an epoch-keyed
 * {@link RepositoryCacheModelCache}.
 * <p>
 * Constructed once per resolution run (stable repository system + session + base request repositories); {@code build}
 * is called per project pom. The pom-bytes cache comes from the {@link ExecutionContext} so it outlives the session
 * (the warm path).
 */
public class EffectiveModelBuilder {

    private final RepositorySystem system;
    private final RepositorySystemSession session;
    private final List<MavenRepository> requestRepositories;
    private final @Nullable RepositoryCache modelCacheStore;
    private final boolean locationTracking;

    /**
     * @param modelCacheStore backs the per-build model cache. {@code null} gives a fresh store per build — the
     *                        model-building walk (resolvePom for parents/BOMs) then runs each build so the
     *                        {@code servedBy} gav→repo attribution the mappers read is complete on its own (the root
     *                        project build, whose servedBy is not accumulated elsewhere). A shared store lets warm
     *                        parents/BOMs serve their model from cache across builds — safe where servedBy is
     *                        accumulated at a higher level (the collector's descriptor reads, see
     *                        {@link DependencyGraphCollector}).
     */
    public EffectiveModelBuilder(RepositorySystem system, RepositorySystemSession session,
                              List<MavenRepository> requestRepositories, @Nullable RepositoryCache modelCacheStore) {
        this(system, session, requestRepositories, modelCacheStore, true);
    }

    /**
     * @param locationTracking whether the model builder records {@code InputLocation}s. The provenance-grade root and
     *                         imported-BOM builds need them ({@link EffectivePomMapper} joins managed entries to their
     *                         declaring pom by line/column). The transitive descriptor path never reads a location — it
     *                         projects only {@code <dependencies>}/{@code <dependencyManagement>}/{@code <repositories>}
     *                         into an {@code ArtifactDescriptorResult} — so it builds descriptor-grade (tracking off),
     *                         mirroring Maven's own {@code DefaultArtifactDescriptorReader.loadPom}.
     */
    public EffectiveModelBuilder(RepositorySystem system, RepositorySystemSession session,
                              List<MavenRepository> requestRepositories, @Nullable RepositoryCache modelCacheStore,
                              boolean locationTracking) {
        this.system = system;
        this.session = session;
        this.requestRepositories = requestRepositories;
        this.modelCacheStore = modelCacheStore;
        this.locationTracking = locationTracking;
    }

    public ModelBuildingOutcome build(byte[] requestedPomXml, Pom requested, EffectiveSettings settings,
                                            ReactorWorkspace reactor, ExecutionContext ctx) {
        MavenPomCache pomCache = MavenExecutionContextView.view(ctx).getPomCache();
        RepositoryPomReader pomReader = new RepositoryPomReader(system, session, pomCache);

        DefaultModelBuilder builder = isRecipeRunning(ctx) ?
                ModelBuilderFactory.lenient(settings.getMavenVersion()) :
                ModelBuilderFactory.shared(settings.getMavenVersion());
        DefaultModelBuildingRequest request = new DefaultModelBuildingRequest();
        request.setModelSource(new StringModelSource(new String(requestedPomXml, StandardCharsets.UTF_8), sourceLabel(requested)));
        request.setPomFile(pomFile(requested, ctx));
        request.setModelResolver(new PomCacheModelResolver(pomReader, reactor, requestRepositories));
        request.setWorkspaceModelResolver(reactor);
        request.setModelCache(new RepositoryCacheModelCache(
                modelCacheStore != null ? modelCacheStore : new DefaultRepositoryCache(), session, reactor));
        request.setValidationLevel(ModelBuildingRequest.VALIDATION_LEVEL_MINIMAL);
        request.setProcessPlugins(false);
        request.setTwoPhaseBuilding(false);
        request.setLocationTracking(locationTracking);
        request.setProfiles(settings.getExternalProfiles());
        request.setActiveProfileIds(settings.activeProfileIds());
        request.setInactiveProfileIds(settings.inactiveProfileIds());
        request.setSystemProperties(systemProperties(MavenExecutionContextView.view(ctx).getActivationSystemProperties()));
        request.setUserProperties(userProperties(settings.getUserProperties()));

        long t0 = ResolutionProfiler.ENABLED ? System.nanoTime() : 0;
        try {
            ModelBuildingResult result = builder.build(request);
            return ModelBuildingOutcome.success(result, pomReader.servedBy());
        } catch (ModelBuildingException e) {
            return ModelBuildingOutcome.failure(ModelBuildingErrors.map(e, pomReader), pomReader.servedBy());
        } finally {
            if (ResolutionProfiler.ENABLED) {
                ResolutionProfiler.modelBuildNanos.addAndGet(System.nanoTime() - t0);
                ResolutionProfiler.modelBuilds.incrementAndGet();
            }
        }
    }

    /**
     * Whether a recipe run is in progress, during which a pom may pass through states Maven would reject between edits.
     */
    static boolean isRecipeRunning(ExecutionContext ctx) {
        return ctx.getMessage(ExecutionContext.CURRENT_CYCLE) != null;
    }

    private static String sourceLabel(Pom requested) {
        return requested.getSourcePath() != null ? requested.getSourcePath().toString() : requested.getGav().toString();
    }

    // Maven derives ${project.basedir} and file-based profile activation from the pom's location, under the
    // parser's root, and rejects a system-scope path that is not absolute. The model source is set, so Maven never
    // reads this file.
    private static File pomFile(Pom requested, ExecutionContext ctx) {
        Path sourcePath = requested.getSourcePath() != null ? requested.getSourcePath() : Paths.get("pom.xml");
        Path projectRoot = PomXmlRegistry.projectRoot(ctx);
        return (projectRoot == null ? sourcePath : projectRoot.resolve(sourcePath)).toAbsolutePath().toFile();
    }

    // Maven's own precedence has POM properties beat system properties, so os/jdk profile activation reads these
    // without them overriding the model. Defaults to a copy of the live System.getProperties(), as Maven does; a
    // caller-pinned map (MavenExecutionContextView.setActivationSystemProperties) makes <os>/<jdk> profile
    // activation reproducible across machines.
    private static Properties systemProperties(@Nullable Map<String, String> pinned) {
        Properties properties = new Properties();
        if (pinned == null) {
            properties.putAll(System.getProperties());
        } else {
            properties.putAll(pinned);
        }
        return properties;
    }

    private static Properties userProperties(Map<String, String> userProperties) {
        Properties properties = new Properties();
        properties.putAll(userProperties);
        return properties;
    }
}
