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
package org.openrewrite.maven.internal.engine;

import org.openrewrite.maven.engine.shaded.org.apache.maven.model.Model;
import org.openrewrite.maven.engine.shaded.org.apache.maven.model.building.DefaultModelBuilder;
import org.openrewrite.maven.engine.shaded.org.apache.maven.model.building.DefaultModelBuilderFactory;
import org.openrewrite.maven.engine.shaded.org.apache.maven.model.building.ModelBuildingRequest;
import org.openrewrite.maven.engine.shaded.org.apache.maven.model.building.ModelProblem;
import org.openrewrite.maven.engine.shaded.org.apache.maven.model.building.ModelProblemCollector;
import org.openrewrite.maven.engine.shaded.org.apache.maven.model.building.ModelProblemCollectorRequest;
import org.openrewrite.maven.engine.shaded.org.apache.maven.model.management.PluginManagementInjector;
import org.openrewrite.maven.engine.shaded.org.apache.maven.model.validation.ModelValidator;

/**
 * Stock Maven 3.9 {@link DefaultModelBuilderFactory} except for a no-op {@link PluginManagementInjector}: rewrite's
 * output contract keeps {@code <pluginManagement>} separate from the effective {@code <plugins>} list (DESIGN §4.1), so
 * management must not be folded into plugins. Every other pipeline component is wired by the stock factory via plain
 * {@code new} (no DI container).
 */
public class EngineModelBuilderFactory extends DefaultModelBuilderFactory {

    // One shared builder for the whole process, as Maven treats its DefaultModelBuilder: every per-build input lives on
    // the ModelBuildingRequest, and the wired components (super-pom provider, readers, injectors) are stateless and
    // thread-safe. Building a fresh instance per model build re-read the super-POM resource from the jar every time
    // (the DefaultSuperPomProvider cache is per-instance) — a jar-URL open and full super-POM re-parse on each of the
    // ~9 builds/module, the dominant model-phase allocation and the file-handle churn a BOM-heavy reactor exhausts on.
    private static final DefaultModelBuilder SHARED = new EngineModelBuilderFactory(false).newInstance();

    private static final DefaultModelBuilder LENIENT = new EngineModelBuilderFactory(true).newInstance();

    private final boolean lenient;

    private EngineModelBuilderFactory(boolean lenient) {
        this.lenient = lenient;
    }

    /** The shared, reusable model builder. The first (single-threaded) root build warms the super-POM cache before any concurrent collect reads it. */
    public static DefaultModelBuilder shared() {
        return SHARED;
    }

    /**
     * A builder for re-resolution while recipes run, which reports a pom's missing dependency versions, missing or
     * relative system paths and non-pom aggregator packaging as warnings. A recipe run passes through such states
     * between edits, such as a BOM upgrade that drops a managed version before the recipe that sets an explicit one.
     */
    public static DefaultModelBuilder lenient() {
        return LENIENT;
    }

    @Override
    protected PluginManagementInjector newPluginManagementInjector() {
        // Leave build/pluginManagement and build/plugins as authored; DependencyGraphMapper (B2) reads them separately.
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
