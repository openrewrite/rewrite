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
 * Builds a pom's effective model with Maven's {@link DefaultModelBuilder}. Parents and BOMs come through
 * {@link PomCacheModelResolver}, and other poms in the build come from {@link ReactorWorkspace}. One instance serves a
 * whole resolution run, and {@link #build} is called once for each pom.
 */
public class EffectiveModelBuilder {

    private final RepositorySystem system;
    private final RepositorySystemSession session;
    private final List<MavenRepository> requestRepositories;
    private final @Nullable RepositoryCache modelCacheStore;
    private final boolean locationTracking;

    /**
     * @param modelCacheStore backs the model cache. With {@code null}, each build gets a fresh store and reads every
     *                        parent and BOM again, so its {@code servedBy} map is complete. A shared store lets builds
     *                        reuse cached parents and BOMs. That is safe only when the caller collects
     *                        {@code servedBy} itself, as {@link DependencyGraphCollector} does.
     */
    public EffectiveModelBuilder(RepositorySystem system, RepositorySystemSession session,
                              List<MavenRepository> requestRepositories, @Nullable RepositoryCache modelCacheStore) {
        this(system, session, requestRepositories, modelCacheStore, true);
    }

    /**
     * @param locationTracking whether the model builder records {@code InputLocation}s. {@link EffectivePomMapper}
     *                         needs them to find where each managed entry was declared. Reading the poms of
     *                         transitive dependencies never uses them, so that path turns them off, as Maven does.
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

        try {
            ModelBuildingResult result = builder.build(request);
            return ModelBuildingOutcome.success(result, pomReader.servedBy());
        } catch (ModelBuildingException e) {
            return ModelBuildingOutcome.failure(ModelBuildingErrors.map(e, pomReader), pomReader.servedBy());
        }
    }

    /**
     * Whether a recipe run is in progress. Between edits, a pom may be in a state that Maven would reject.
     */
    static boolean isRecipeRunning(ExecutionContext ctx) {
        return ctx.getMessage(ExecutionContext.CURRENT_CYCLE) != null;
    }

    private static String sourceLabel(Pom requested) {
        return requested.getSourcePath() != null ? requested.getSourcePath().toString() : requested.getGav().toString();
    }

    // Maven uses the pom's location for ${project.basedir} and for profiles that a file activates. The path is
    // absolute because Maven rejects a relative system-scope path. Maven never reads this file, since the model
    // source is set.
    private static File pomFile(Pom requested, ExecutionContext ctx) {
        Path sourcePath = requested.getSourcePath() != null ? requested.getSourcePath() : Paths.get("pom.xml");
        Path projectRoot = PomXmlRegistry.projectRoot(ctx);
        return (projectRoot == null ? sourcePath : projectRoot.resolve(sourcePath)).toAbsolutePath().toFile();
    }

    // System properties drive <os> and <jdk> profile activation, and pom properties still win over them. By default
    // this copies System.getProperties(), as Maven does. A map pinned with
    // MavenExecutionContextView.setActivationSystemProperties gives the same activation on every machine.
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
