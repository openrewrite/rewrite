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
import org.apache.maven.model.Activation;
import org.apache.maven.model.ActivationFile;
import org.apache.maven.model.ActivationOS;
import org.apache.maven.model.ActivationProperty;
import org.apache.maven.model.Profile;
import org.apache.maven.model.Repository;
import org.apache.maven.model.RepositoryPolicy;
import org.jspecify.annotations.Nullable;
import org.openrewrite.semver.Semver;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The settings that {@link EffectiveModelBuilder} puts on a model building request. {@link ResolverSettings} makes
 * them. Maven then decides which profiles are active and fills in placeholders.
 */
@Value
public class EffectiveSettings {

    private static final String FIRST_MAVEN_3_10 = "3.10.0-rc-1";

    private static final String FIRST_WITH_TRANSITIVE_MANAGEMENT = "4.0.0-beta-5";

    private static final String DEPENDENCY_MANAGER_TRANSITIVITY = "maven.resolver.dependencyManagerTransitivity";

    private static final String MAVEN_3_PERSONALITY = "maven.maven3Personality";

    /** The profiles declared in settings.xml. Maven decides which of them are active. */
    List<Profile> externalProfiles;

    /**
     * Profile ids named in settings {@code <activeProfiles>} or by the parser. A {@code !} or {@code -} prefix turns
     * a profile off.
     */
    List<String> activeProfiles;

    /** User properties, like {@code -D} on the command line, that Maven uses to fill in placeholders. */
    Map<String, String> userProperties;

    /**
     * The version of Maven that builds the project, or null when unknown. It picks the super POM and whether
     * {@link #isDependencyManagementTransitive() dependency management is transitive}.
     */
    @Nullable
    String mavenVersion;

    /**
     * Whether the {@code <dependencyManagement>} of a dependency's pom applies to that dependency's own transitive
     * dependencies. Maven 4 does this by default since 4.0.0-beta-5, and Maven 3.10 only when asked to. Earlier versions
     * apply only the project's own.
     */
    public boolean isDependencyManagementTransitive() {
        if (!isMaven310OrLater(mavenVersion)) {
            return false;
        }
        String transitivity = userProperties.get(DEPENDENCY_MANAGER_TRANSITIVITY);
        if (transitivity != null) {
            return Boolean.parseBoolean(transitivity);
        }
        return isMavenAtLeast(mavenVersion, FIRST_WITH_TRANSITIVE_MANAGEMENT) &&
               !Boolean.parseBoolean(userProperties.get(MAVEN_3_PERSONALITY));
    }

    static boolean isMaven310OrLater(@Nullable String mavenVersion) {
        return isMavenAtLeast(mavenVersion, FIRST_MAVEN_3_10);
    }

    private static boolean isMavenAtLeast(@Nullable String mavenVersion, String minimum) {
        return mavenVersion != null && Semver.compare(mavenVersion.trim(), minimum, Semver.Ecosystem.MAVEN) >= 0;
    }

    /** The ids in {@code activeProfiles} without a {@code !} or {@code -} prefix. */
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

    /**
     * Structural value key for caching model-building and dependency-collection results that depend on these
     * settings and activation system properties. Apache Maven's {@link Profile} does not implement structural
     * {@code equals}/{@code hashCode}, so external profiles are snapshotted by field.
     */
    public CacheKey cacheKey(@Nullable Map<String, String> activationSystemProperties) {
        List<ProfileKey> profileKeys = new ArrayList<>(externalProfiles.size());
        for (Profile p : externalProfiles) {
            profileKeys.add(ProfileKey.from(p));
        }
        return new CacheKey(
                profileKeys,
                new ArrayList<>(activeProfiles),
                new LinkedHashMap<>(userProperties),
                mavenVersion,
                activationSystemProperties == null ? Collections.emptyMap() : new LinkedHashMap<>(activationSystemProperties)
        );
    }

    @Value
    public static class CacheKey {
        List<ProfileKey> externalProfiles;
        List<String> activeProfiles;
        Map<String, String> userProperties;
        @Nullable
        String mavenVersion;
        Map<String, String> activationSystemProperties;
    }

    @Value
    private static class ProfileKey {
        @Nullable
        String id;
        @Nullable
        ActivationKey activation;
        Map<Object, Object> properties;
        List<RepositoryKey> repositories;
        List<RepositoryKey> pluginRepositories;

        static ProfileKey from(Profile p) {
            List<RepositoryKey> repos = new ArrayList<>(p.getRepositories().size());
            for (Repository r : p.getRepositories()) {
                repos.add(RepositoryKey.from(r));
            }
            List<RepositoryKey> pluginRepos = new ArrayList<>(p.getPluginRepositories().size());
            for (Repository r : p.getPluginRepositories()) {
                pluginRepos.add(RepositoryKey.from(r));
            }
            return new ProfileKey(
                    p.getId(),
                    p.getActivation() == null ? null : ActivationKey.from(p.getActivation()),
                    new LinkedHashMap<>(p.getProperties()),
                    repos,
                    pluginRepos
            );
        }
    }

    @Value
    private static class ActivationKey {
        boolean activeByDefault;
        @Nullable
        String jdk;
        @Nullable
        String osName;
        @Nullable
        String osFamily;
        @Nullable
        String osArch;
        @Nullable
        String osVersion;
        @Nullable
        String propertyName;
        @Nullable
        String propertyValue;
        @Nullable
        String fileExists;
        @Nullable
        String fileMissing;

        static ActivationKey from(Activation a) {
            ActivationOS os = a.getOs();
            ActivationProperty prop = a.getProperty();
            ActivationFile file = a.getFile();
            return new ActivationKey(
                    a.isActiveByDefault(),
                    a.getJdk(),
                    os == null ? null : os.getName(),
                    os == null ? null : os.getFamily(),
                    os == null ? null : os.getArch(),
                    os == null ? null : os.getVersion(),
                    prop == null ? null : prop.getName(),
                    prop == null ? null : prop.getValue(),
                    file == null ? null : file.getExists(),
                    file == null ? null : file.getMissing()
            );
        }
    }

    @Value
    private static class RepositoryKey {
        @Nullable
        String id;
        @Nullable
        String url;
        @Nullable
        String layout;
        @Nullable
        Boolean releasesEnabled;
        @Nullable
        Boolean snapshotsEnabled;

        static RepositoryKey from(Repository r) {
            RepositoryPolicy rel = r.getReleases();
            RepositoryPolicy snap = r.getSnapshots();
            return new RepositoryKey(
                    r.getId(),
                    r.getUrl(),
                    r.getLayout(),
                    rel == null ? null : rel.isEnabled(),
                    snap == null ? null : snap.isEnabled()
            );
        }
    }
}
