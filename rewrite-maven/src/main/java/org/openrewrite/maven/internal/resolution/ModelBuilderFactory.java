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

import org.apache.maven.model.InputSource;
import org.apache.maven.model.Model;
import org.apache.maven.model.building.DefaultModelBuilder;
import org.apache.maven.model.building.DefaultModelBuilderFactory;
import org.apache.maven.model.building.ModelBuildingRequest;
import org.apache.maven.model.building.ModelProblem;
import org.apache.maven.model.building.ModelProblemCollector;
import org.apache.maven.model.building.ModelProblemCollectorRequest;
import org.apache.maven.model.building.ModelProcessor;
import org.apache.maven.model.management.PluginManagementInjector;
import org.apache.maven.model.superpom.SuperPomProvider;
import org.apache.maven.model.validation.ModelValidator;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stock Maven {@link DefaultModelBuilderFactory} except for a no-op {@link PluginManagementInjector}: rewrite's
 * output contract keeps {@code <pluginManagement>} separate from the effective {@code <plugins>} list, so
 * management must not be folded into plugins. A project built with Maven before 3.10, or with an unknown Maven, starts
 * from Maven 3.9's super POM, which has none of the default encoding and output timestamp properties of 3.10's. Every
 * other pipeline component is wired by the stock factory via plain {@code new} (no DI container).
 */
public class ModelBuilderFactory extends DefaultModelBuilderFactory {

    private static final String MAVEN_3_9_SUPER_POM = "META-INF/rewrite/maven-3.9/pom-4.0.0.xml";

    private static final Pattern MAJOR_MINOR = Pattern.compile("^(\\d+)\\.(\\d+)");

    // One shared builder for the whole process, as Maven treats its DefaultModelBuilder: every per-build input lives on
    // the ModelBuildingRequest, and the wired components (super-pom provider, readers, injectors) are stateless and
    // thread-safe. Building a fresh instance per model build re-read the super-POM resource from the jar every time
    // (the DefaultSuperPomProvider cache is per-instance) — a jar-URL open and full super-POM re-parse on each of the
    // ~9 builds/module, the dominant model-phase allocation and the file-handle churn a BOM-heavy reactor exhausts on.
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
     * The shared, reusable model builder for a project built with {@code mavenVersion}. The first (single-threaded)
     * root build warms the super-POM cache before any concurrent collect reads it.
     */
    public static DefaultModelBuilder shared(@Nullable String mavenVersion) {
        return isMaven310OrLater(mavenVersion) ? SHARED : MAVEN_3_9;
    }

    /**
     * A builder for re-resolution while recipes run, which reports a pom's missing dependency versions, missing or
     * relative system paths and non-pom aggregator packaging as warnings. A recipe run passes through such states
     * between edits, such as a BOM upgrade that drops a managed version before the recipe that sets an explicit one.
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
        // Leave build/pluginManagement and build/plugins as authored; EffectivePomMapper reads them separately.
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
            public void validateRawModel(Model model, ModelBuildingRequest request, ModelProblemCollector problems) {
                validator.validateRawModel(model, request, asWarnings(problems));
            }

            @Override
            public void validateEffectiveModel(Model model, ModelBuildingRequest request, ModelProblemCollector problems) {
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
