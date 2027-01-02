/*
 * Copyright 2022 the original author or authors.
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
package org.openrewrite.gradle.plugins;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.IsSettingsGradle;
import org.openrewrite.gradle.internal.Lockfiles;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.semver.Semver;

@Value
@EqualsAndHashCode(callSuper = false)
public class AddSettingsPlugin extends ScanningRecipe<Object> {
    @Option(displayName = "Plugin id",
            description = "The plugin id to apply.",
            example = "com.jfrog.bintray")
    String pluginId;

    @Option(displayName = "Plugin version",
            description = "An exact version number or node-style semver selector used to select the version number. " +
                          "You can also use `latest.release` for the latest available version and `latest.patch` if " +
                          "the current version is a valid semantic version. For more details, you can look at the documentation " +
                          "page of [version selectors](https://docs.openrewrite.org/reference/dependency-version-selectors). " +
                          "Defaults to `latest.release`.",
            example = "3.x",
            required = false)
    @Nullable
    String version;

    @Option(displayName = "Version pattern",
            description = "Allows version selection to be extended beyond the original Node Semver semantics. So for example," +
                    "Setting 'version' to \"25-29\" can be paired with a metadata pattern of \"-jre\" to select Guava 29.0-jre",
            example = "-jre",
            required = false)
    @Nullable
    String versionPattern;

    @Option(displayName = "Apply plugin",
            description = "Immediate apply the plugin. Defaults to `true`.",
            valid = {"true", "false"},
            required = false)
    @Nullable
    Boolean apply;

    @Option(displayName = "Accept transitive",
            description = "Some plugins apply other plugins. When this is set to true no plugin declaration will be added if the plugin is already applied transitively. " +
                          "When this is set to false the plugin will be added explicitly even if it is already applied transitively. " +
                          "Defaults to `true`.",
            valid = {"true", "false"},
            required = false)
    @Nullable
    Boolean acceptTransitive;

    String displayName = "Add Gradle settings plugin";

    String description = "Add plugin to Gradle settings file `plugins` block by id.";

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        if (version != null) {
            validated = validated.and(Semver.validate(version, versionPattern));
        }
        return validated;
    }

    @Override
    public Object getInitialValue(ExecutionContext ctx) {
        return new Object();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Object acc) {
        return Lockfiles.scanner(TreeVisitor.noop(), () -> getVisitor(acc));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Object acc) {
        return Lockfiles.editor(Preconditions.check(
                new IsSettingsGradle<>(),
                new AddPluginVisitor(pluginId, StringUtils.isBlank(version) ? "latest.release" : version, versionPattern, apply, acceptTransitive)
        ));
    }
}
