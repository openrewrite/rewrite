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

import lombok.Value;
import org.apache.maven.model.Profile;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;

import java.util.List;
import java.util.Map;

/**
 * The settings/context inputs a {@code ModelBuildingRequest} needs, translated out of rewrite's world by
 * {@link ResolverSettings}. {@link EffectiveModelBuilder} threads these onto the request ({@code setProfiles},
 * {@code setActiveProfileIds}, {@code setUserProperties}); Maven then owns profile activation (property/jdk/os/file)
 * and interpolation.
 */
@Value
public class EffectiveSettings {

    /** Settings-declared profiles as Maven model profiles (id, activation, repositories); Maven activates them. */
    List<Profile> externalProfiles;

    /** Explicitly-active profile ids: settings {@code <activeProfiles>} plus parser/host-supplied ids. */
    List<String> activeProfiles;

    /** {@code -D}-equivalent user properties (parser {@code .property()} + ctx), Maven's interpolation inputs. */
    Map<String, String> userProperties;

    /** The version of Maven that builds the project, which chooses the super POM, or null when unknown. */
    @Nullable
    String mavenVersion;

    /**
     * The ids in {@link #getActiveProfiles()} without a {@code !} or {@code -} prefix.
     */
    public List<String> activeProfileIds() {
        List<String> ids = new ArrayList<>();
        for (String profile : activeProfiles) {
            String id = profile.trim();
            if (!id.isEmpty() && !isDeactivation(id)) {
                ids.add(id);
            }
        }
        return ids;
    }

    /**
     * The ids that {@code -P !id} or {@code -P -id} deactivates, which Maven applies over any activation.
     */
    public List<String> inactiveProfileIds() {
        List<String> ids = new ArrayList<>();
        for (String profile : activeProfiles) {
            String id = profile.trim();
            if (isDeactivation(id)) {
                ids.add(id.substring(1).trim());
            }
        }
        return ids;
    }

    private static boolean isDeactivation(String id) {
        return !id.isEmpty() && (id.charAt(0) == '!' || id.charAt(0) == '-');
    }
}
