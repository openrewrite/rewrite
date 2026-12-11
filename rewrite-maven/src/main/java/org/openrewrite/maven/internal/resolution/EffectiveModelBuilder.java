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
import org.apache.maven.model.InputSource;
import org.apache.maven.model.Model;
import org.apache.maven.model.building.DefaultModelBuilderFactory;
import org.apache.maven.model.building.ModelProblem;
import org.apache.maven.model.building.ModelProblemCollector;
import org.apache.maven.model.building.ModelProblemCollectorRequest;
import org.apache.maven.model.building.ModelProcessor;
import org.apache.maven.model.management.PluginManagementInjector;
import org.apache.maven.model.superpom.SuperPomProvider;
import org.apache.maven.model.validation.ModelValidator;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.util.HashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

    /**
     * Maven's {@link DefaultModelBuilderFactory} with a few changes. Its {@link PluginManagementInjector} does nothing,
     * so {@code <pluginManagement>} stays apart from {@code <plugins>}. A project built with Maven before 3.10, or with
     * an unknown version, uses Maven 3.9's super POM. The lenient builders report some errors as warnings.
     */
    static class ModelBuilderFactory extends DefaultModelBuilderFactory {

        private static final String MAVEN_3_9_SUPER_POM = "META-INF/rewrite/maven-3.9/pom-4.0.0.xml";

        private static final Pattern MAJOR_MINOR = Pattern.compile("^(\\d+)\\.(\\d+)");

        // Each builder is shared by the whole process, as in Maven. Its parts keep no state and every input is on the
        // request, so it is thread-safe. Sharing it also means the super POM is read from the jar only once.
        private static final DefaultModelBuilder SHARED = new ModelBuilderFactory(false, false).newInstance();

        private static final DefaultModelBuilder LENIENT = new ModelBuilderFactory(true, false).newInstance();

        private static final DefaultModelBuilder MAVEN_3_9 = new ModelBuilderFactory(false, true).newInstance();

        private static final DefaultModelBuilder MAVEN_3_9_LENIENT = new ModelBuilderFactory(true, true).newInstance();

        private final boolean lenient;

        private final boolean maven39SuperPom;

        private ModelBuilderFactory(boolean lenient, boolean maven39SuperPom) {
            this.lenient = lenient;
            this.maven39SuperPom = maven39SuperPom;
        }

        /**
         * The shared model builder for a project built with {@code mavenVersion}. The first build runs on one thread
         * and caches the super POM before other threads use it.
         */
        public static DefaultModelBuilder shared(@Nullable String mavenVersion) {
            return isMaven310OrLater(mavenVersion) ? SHARED : MAVEN_3_9;
        }

        /**
         * The model builder to use while recipes run. It reports these errors as warnings: a missing dependency
         * version, a missing or relative system path, and modules in a project whose packaging is not pom. A pom can
         * pass through such states between two recipe edits.
         */
        public static DefaultModelBuilder lenient(@Nullable String mavenVersion) {
            return isMaven310OrLater(mavenVersion) ? LENIENT : MAVEN_3_9_LENIENT;
        }

        private static boolean isMaven310OrLater(@Nullable String mavenVersion) {
            Matcher majorMinor = mavenVersion == null ? null : MAJOR_MINOR.matcher(mavenVersion.trim());
            if (majorMinor == null || !majorMinor.find()) {
                return false;
            }
            int major = Integer.parseInt(majorMinor.group(1));
            return major > 3 || major == 3 && Integer.parseInt(majorMinor.group(2)) >= 10;
        }

        @Override
        protected SuperPomProvider newSuperPomProvider() {
            if (!maven39SuperPom) {
                return super.newSuperPomProvider();
            }
            ModelProcessor modelProcessor = newModelProcessor();
            return new SuperPomProvider() {
                private volatile @Nullable Model superModel;

                @Override
                public Model getSuperModel(String version) {
                    Model model = superModel;
                    if (model == null) {
                        model = readMaven39SuperPom(modelProcessor);
                        superModel = model;
                    }
                    return model;
                }
            };
        }

        private static Model readMaven39SuperPom(ModelProcessor modelProcessor) {
            URL resource = ModelBuilderFactory.class.getClassLoader().getResource(MAVEN_3_9_SUPER_POM);
            if (resource == null) {
                throw new IllegalStateException("Maven 3.9's super POM " + MAVEN_3_9_SUPER_POM + " is not bundled");
            }
            InputSource inputSource = new InputSource();
            inputSource.setModelId("org.apache.maven:maven-model-builder:3.9:super-pom");
            inputSource.setLocation(resource.toExternalForm());
            Map<String, Object> options = new HashMap<>();
            options.put("xml:4.0.0", "xml:4.0.0");
            options.put(ModelProcessor.INPUT_SOURCE, inputSource);
            try (InputStream is = resource.openStream()) {
                return modelProcessor.read(is, options);
            } catch (IOException e) {
                throw new UncheckedIOException("Maven 3.9's super POM " + MAVEN_3_9_SUPER_POM + " is damaged", e);
            }
        }

        @Override
        protected PluginManagementInjector newPluginManagementInjector() {
            // Keep plugins and plugin management apart. EffectivePomMapper reads each one on its own.
            return (model, request, problems) -> {
            };
        }

        @Override
        protected ModelValidator newModelValidator() {
            ModelValidator validator = super.newModelValidator();
            if (!lenient) {
                return validator;
            }
            return new ModelValidator() {
                @Override
                public void validateRawModel(Model model, ModelBuildingRequest request,
                                             ModelProblemCollector problems) {
                    validator.validateRawModel(model, request, asWarnings(problems));
                }

                @Override
                public void validateEffectiveModel(Model model, ModelBuildingRequest request,
                                                   ModelProblemCollector problems) {
                    validator.validateEffectiveModel(model, request, asWarnings(problems));
                }
            };
        }

        private static ModelProblemCollector asWarnings(ModelProblemCollector problems) {
            return problem -> {
                if (problem.getSeverity() == ModelProblem.Severity.ERROR && isTransient(problem.getMessage())) {
                    problems.add(new ModelProblemCollectorRequest(ModelProblem.Severity.WARNING, problem.getVersion())
                            .setMessage(problem.getMessage())
                            .setException(problem.getException())
                            .setLocation(problem.getLocation()));
                } else {
                    problems.add(problem);
                }
            };
        }

        private static boolean isTransient(String message) {
            boolean dependency = message.startsWith("'dependencies.dependency.") ||
                                 message.startsWith("'dependencyManagement.dependencies.dependency.");
            return dependency && (message.contains(".version' for ") || message.contains(".systemPath' for ")) ||
                   message.contains("Aggregator projects require 'pom' as packaging");
        }
    }
}
