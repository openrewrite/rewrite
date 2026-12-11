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
 * The settings that {@link EffectiveModelBuilder} puts on a model building request. {@link ResolverSettings} makes
 * them. Maven then decides which profiles are active and fills in placeholders.
 */
@Value
public class EffectiveSettings {

    /** The profiles declared in settings.xml. Maven decides which of them are active. */
    List<Profile> externalProfiles;

    /**
     * Profile ids named in settings {@code <activeProfiles>} or by the parser. A {@code !} or {@code -} prefix turns
     * a profile off.
     */
    List<String> activeProfiles;

    /** User properties, like {@code -D} on the command line, that Maven uses to fill in placeholders. */
    Map<String, String> userProperties;

    /** The version of Maven that builds the project, or null when unknown. It picks the super POM. */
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
     * The ids turned off with {@code -P !id} or {@code -P -id}. These win over any activation.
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
