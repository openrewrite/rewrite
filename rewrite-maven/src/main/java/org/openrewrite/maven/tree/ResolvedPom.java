/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.maven.tree;

import com.fasterxml.jackson.annotation.*;
import lombok.*;
import lombok.experimental.NonFinal;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Heavyweight;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.PropertyPlaceholderHelper;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.MavenResolution;
import org.openrewrite.maven.tree.ManagedDependency.Defined;

import java.util.*;

import static java.util.Collections.*;

@JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator.class, property = "@ref")
// make sure `dependencyManagement` is serialized before `dependencyManagementSorted`
@JsonPropertyOrder({"requested", "activeProfiles", "mavenVersion", "properties", "dependencyManagement",
        "dependencyManagementSorted", "initialRepositories", "repositories",
        "pluginRepositories", "requestedDependencies", "plugins", "pluginManagement", "subprojects", "scm"})
@Getter
@Builder
public class ResolvedPom implements Heavyweight {

    public static final PropertyPlaceholderHelper placeholderHelper = new PropertyPlaceholderHelper("${", "}", null);

    // Defined by every JVM, so unlike a `-D` user property they are no reason to override the pom's own properties
    private static final Set<String> JVM_PROPERTIES = new HashSet<>(Arrays.asList(
            "java.version", "java.version.date", "java.vendor", "java.vendor.url", "java.vendor.version", "java.home",
            "java.vm.specification.version", "java.vm.specification.vendor", "java.vm.specification.name",
            "java.vm.version", "java.vm.vendor", "java.vm.name",
            "java.specification.version", "java.specification.vendor", "java.specification.name",
            "java.class.version", "java.class.path", "java.library.path", "java.io.tmpdir",
            "os.name", "os.arch", "os.version", "file.separator", "path.separator", "line.separator",
            "user.name", "user.home", "user.dir", "file.encoding", "native.encoding", "stdout.encoding", "stderr.encoding"));

    private static final Comparator<ResolvedManagedDependency> MANAGED_DEPENDENCY_COMPARATOR = Comparator.comparing(ResolvedManagedDependency::getGroupId)
            .thenComparing(ResolvedManagedDependency::getArtifactId)
            .thenComparing(ResolvedManagedDependency::getClassifier, Comparator.nullsFirst(String::compareTo))
            .thenComparing(ResolvedManagedDependency::getType);

    @With
    Pom requested;

    @With
    @Builder.Default
    Iterable<String> activeProfiles = emptyList();

    /**
     * The Maven version that builds the project. It picks the super POM and whether the dependency management of
     * dependencies applies. When null, the pom resolves as it does in Maven 3.9.
     */
    @With
    @Nullable
    String mavenVersion;

    public ResolvedPom(Pom requested, Iterable<String> activeProfiles) {
        this(requested, activeProfiles, null, emptyMap(), emptyList(), true, null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null);
    }

    @JsonCreator
    ResolvedPom(Pom requested, Iterable<String> activeProfiles, @Nullable String mavenVersion, Map<String, String> properties, List<ResolvedManagedDependency> dependencyManagement, boolean dependencyManagementSorted, @Nullable List<MavenRepository> initialRepositories, List<MavenRepository> repositories, List<MavenRepository> pluginRepositories, List<Dependency> requestedDependencies, List<Plugin> plugins, List<Plugin> pluginManagement, List<String> subprojects, @Nullable Scm scm) {
        this.requested = requested;
        this.activeProfiles = activeProfiles;
        this.mavenVersion = mavenVersion;
        this.properties = properties;
        this.dependencyManagement = dependencyManagement;
        this.dependencyManagementSorted = dependencyManagementSorted;
        if (initialRepositories != null) {
            this.initialRepositories = initialRepositories;
        }
        this.repositories = repositories;
        this.pluginRepositories = pluginRepositories;
        this.requestedDependencies = requestedDependencies;
        this.plugins = plugins;
        this.pluginManagement = pluginManagement;
        this.subprojects = subprojects;
        this.scm = scm;
    }

    @NonFinal
    @Builder.Default
    Map<String, String> properties = emptyMap();

    @NonFinal
    @Builder.Default
    List<ResolvedManagedDependency> dependencyManagement = emptyList();

    // TO-BE-REMOVED(2025-11-30): See comment on `getDependencyManagement()`
    @NonFinal
    @Builder.Default
    @Getter(AccessLevel.NONE)
    boolean dependencyManagementSorted = false;

    @NonFinal
    @Builder.Default
    List<MavenRepository> initialRepositories = emptyList();

    @NonFinal
    @Builder.Default
    List<MavenRepository> repositories = emptyList();

    @NonFinal
    @Builder.Default
    List<MavenRepository> pluginRepositories = emptyList();

    @NonFinal
    @Builder.Default
    List<Dependency> requestedDependencies = emptyList();

    @NonFinal
    @Builder.Default
    List<Plugin> plugins = emptyList();

    @NonFinal
    @Builder.Default
    List<Plugin> pluginManagement = emptyList();

    @NonFinal
    @Builder.Default
    @Nullable // on older LSTs, this field is not yet present
    List<String> subprojects = emptyList();

    /**
     * The effective {@code <scm>}. Each of its four values comes from the nearest POM that declares it, starting at
     * this one and going up the parent chain, with property placeholders resolved against this POM, so that
     * {@code ${project.artifactId}} in a parent's value is the child's.
     * <p>
     * Unlike Maven's own inheritance, the child's artifactId is <em>not</em> appended to a value inherited from a
     * parent. What is wanted here is the repository an artifact was built from, and a path appended by inheritance
     * cannot be told apart from one that is part of the repository's address, as on hosts with nested groups.
     * <p>
     * {@link Scm#getInheritedFrom()} says whether the address of the repository is this POM's own or an ancestor's,
     * and which ancestor's. An inherited one can be the repository of the parent rather than of this artifact.
     * <p>
     * {@code null} when no POM in the chain declares an {@code <scm>}, and on models serialized before this
     * field existed.
     */
    @With
    @NonFinal
    @Nullable
    Scm scm;

    // Annotation present to ensure that serialized data is always sorted
    // TO-BE-REMOVED(2025-11-30): Remove this method and instead do simpler eager sorting in `resolveParentDependenciesRecursively()`.
    //   This cannot be changed right now, because in older serialized models the data is unsorted.
    @JsonGetter
    public List<ResolvedManagedDependency> getDependencyManagement() {
        if (!dependencyManagementSorted) {
            // Some use cases require concurrent calls to this method
            synchronized (this) {
                dependencyManagement.sort(MANAGED_DEPENDENCY_COMPARATOR);
                dependencyManagementSorted = true;
            }
        }
        return dependencyManagement;
    }

    /**
     * Deduplicate dependencies.
     *
     * @return This POM after deduplication.
     */
    public ResolvedPom deduplicate() {
        Set<UniqueDependencyKey> uniqueDependencies = new LinkedHashSet<>(dependencyManagement.size());
        //noinspection DataFlowIssue
        requestedDependencies = ListUtils.filter(requestedDependencies,
                d -> uniqueDependencies.add(
                        new UniqueDependencyKey(d.getGav(), d.getType(), d.getClassifier(), d.getScope())));
        return this;
    }

    @Value
    private static class UniqueDependencyKey {
        GroupArtifactVersion gav;

        @Nullable
        String type;

        @Nullable
        String classifier;

        Object scope;
    }

    /**
     * Whenever a change is made that may affect the effective properties, dependency management,
     * dependencies, etc. of a POM, this can be called to re-resolve the POM.
     *
     * @param ctx        An execution context containing any maven-specific requirements.
     * @param downloader A POM downloader to download dependencies and parents.
     * @return A new instance with dependencies re-resolved or the same instance if no resolved dependencies have changed.
     * @throws MavenDownloadingException When problems are encountered downloading dependencies or parents.
     */
    @SuppressWarnings("DuplicatedCode")
    public ResolvedPom resolve(ExecutionContext ctx, MavenPomDownloader downloader) throws MavenDownloadingException {
        // If this resolved pom represents an obsolete pom format, refuse to resolve in same as Maven itself would
        if (requested.getObsoletePomVersion() != null) {
            return this;
        }

        ResolvedPom resolved = MavenResolution.get()
                .effectivePom(requested, activeProfiles, mavenVersion, downloader, ctx);

        if (!getVersion().equals(resolved.getVersion())) {
            return resolved;
        }

        // A POM that declares an <scm> and nothing else that is compared below is otherwise taken for unchanged
        if (!Objects.equals(scm, resolved.getScm())) {
            return resolved;
        }

        // A removed property changes the model too, so compare the names before the values
        if (properties == null || !properties.keySet().equals(resolved.getProperties().keySet())) {
            return resolved;
        }
        for (Map.Entry<String, String> property : resolved.getProperties().entrySet()) {
            if (property.getValue() != null && !property.getValue().equals(properties.get(property.getKey()))) {
                return resolved;
            }
        }

        List<Dependency> resolvedRequestedDependencies = resolved.getRequestedDependencies();
        if (requestedDependencies == null || requestedDependencies.size() != resolvedRequestedDependencies.size()) {
            return resolved;
        }
        for (int i = 0; i < resolvedRequestedDependencies.size(); i++) {
            if (!requestedDependencies.get(i).equals(resolvedRequestedDependencies.get(i))) {
                return resolved;
            }
        }

        List<ResolvedManagedDependency> resolvedDependencyManagement = resolved.getDependencyManagement();
        List<ResolvedManagedDependency> currentDependencyManagement = getDependencyManagement();
        if (currentDependencyManagement.size() != resolvedDependencyManagement.size()) {
            return resolved;
        }
        for (int i = 0; i < resolvedDependencyManagement.size(); i++) {
            // TODO does ResolvedPom's equals work well enough to match on BOM imports?
            if (!currentDependencyManagement.get(i).equals(resolvedDependencyManagement.get(i))) {
                return resolved;
            }
        }

        List<MavenRepository> resolvedRepositories = resolved.getRepositories();
        if (repositories == null || repositories.size() != resolvedRepositories.size()) {
            return resolved;
        }
        for (int i = 0; i < resolvedRepositories.size(); i++) {
            if (!repositories.get(i).equals(resolvedRepositories.get(i))) {
                return resolved;
            }
        }

        List<Plugin> resolvedPlugins = resolved.getPlugins();
        if (plugins == null || plugins.size() != resolvedPlugins.size()) {
            return resolved;
        }
        for (int i = 0; i < resolvedPlugins.size(); i++) {
            if (!plugins.get(i).equals(resolvedPlugins.get(i))) {
                return resolved;
            }
        }

        List<Plugin> resolvedPluginManagement = resolved.getPluginManagement();
        if (pluginManagement == null || pluginManagement.size() != resolvedPluginManagement.size()) {
            return resolved;
        }
        for (int i = 0; i < resolvedPluginManagement.size(); i++) {
            if (!pluginManagement.get(i).equals(resolvedPluginManagement.get(i))) {
                return resolved;
            }
        }

        return this;
    }

    public ResolvedGroupArtifactVersion getGav() {
        return requested.getGav();
    }

    public String getGroupId() {
        return requested.getGroupId();
    }

    public String getArtifactId() {
        return requested.getArtifactId();
    }

    public String getVersion() {
        return requested.getVersion();
    }

    @SuppressWarnings("unused")
    public @Nullable String getDatedSnapshotVersion() {
        return requested.getDatedSnapshotVersion();
    }

    public String getPackaging() {
        return requested.getPackaging() == null ? "jar" : requested.getPackaging();
    }

    public @Nullable String getValue(@Nullable String value) {
        if (value == null) {
            return null;
        }
        return placeholderHelper.replacePlaceholders(value, this::getProperty);
    }

    private @Nullable String getProperty(@Nullable String property) {
        if (property == null) {
            return null;
        }
        // Maven allows system properties to override project properties
        // This facilitates the usage of "-D" arguments on the command line to customize builds
        String propVal = JVM_PROPERTIES.contains(property) ?
                properties.get(property) :
                System.getProperty(property, properties.get(property));
        if (propVal != null) {
            // Check if this would create a circular reference
            // e.g., <project.version>${project.version}</project.version>
            if (!propVal.equals("${" + property + "}")) {
                return propVal;
            }
            // Skip the user-defined property and fall through to built-in resolution
        } else if (properties.containsKey(property)) {
            // An existing property key with a `null` value should be regarded as an empty string.
            return "";
        }
        switch (property) {
            case "groupId":
            case "project.groupId":
            case "pom.groupId":
                return requested.getGroupId();
            case "project.parent.groupId":
            case "parent.groupId":
                return requested.getParent() != null ? requested.getParent().getGroupId() : null;
            case "artifactId":
            case "project.artifactId":
            case "pom.artifactId":
                return requested.getArtifactId(); // cannot be inherited from parent
            case "project.parent.artifactId":
            case "parent.artifactId":
                return requested.getParent() == null ? null : requested.getParent().getArtifactId();
            case "version":
            case "project.version":
            case "pom.version":
                String version = requested.getVersion();
                if (version.contains(property)) {
                    if (requested.getParent() != null) {
                        version = requested.getParent().getVersion();
                    }
                    if (version.contains(property)) {
                        return "error.circular.project.version";
                    }
                }
                return version;
            case "project.parent.version":
            case "parent.version":
                return requested.getParent() != null ? requested.getParent().getVersion() : null;
            case "prerequisites.maven":
            case "pom.prerequisites.maven":
            case "project.prerequisites.maven":
                return requested.getPrerequisites() == null ? null : requested.getPrerequisites().getMaven();
        }

        return System.getProperty(property);
    }

    public @Nullable String getManagedVersion(@Nullable String groupId, String artifactId, @Nullable String type, @Nullable String classifier) {
        ResolvedManagedDependency dependency = getManagedDependency(groupId, artifactId, type, classifier);
        return dependency != null ? getValue(dependency.getVersion()) : null;
    }

    public List<GroupArtifact> getManagedExclusions(String groupId, String artifactId, @Nullable String type, @Nullable String classifier) {
        ResolvedManagedDependency dependency = getManagedDependency(groupId, artifactId, type, classifier);
        return dependency != null ? dependency.getExclusions() == null ? emptyList() : dependency.getExclusions() : emptyList();
    }

    public @Nullable Scope getManagedScope(String groupId, String artifactId, @Nullable String type, @Nullable String classifier) {
        ResolvedManagedDependency dependency = getManagedDependency(groupId, artifactId, type, classifier);
        return dependency != null ? dependency.getScope() : null;
    }

    public @Nullable ResolvedManagedDependency getManagedDependency(@Nullable String groupId, String artifactId, @Nullable String type, @Nullable String classifier) {
        List<ResolvedManagedDependency> deps = getDependencyManagement();
        if (deps.isEmpty()) {
            return null;
        }

        ResolvedManagedDependency searchKey = createSearchKey(groupId, artifactId, type, classifier);
        int index = binarySearch(deps, searchKey, MANAGED_DEPENDENCY_COMPARATOR);
        return index >= 0 ? deps.get(index) : null;
    }

    private static ResolvedManagedDependency createSearchKey(@Nullable String groupId, String artifactId, @Nullable String type, @Nullable String classifier) {
        return new ResolvedManagedDependency(
                new GroupArtifactVersion(groupId, artifactId, null),
                null, type, classifier, null, null, null, null
        );
    }

    public GroupArtifactVersion getValues(GroupArtifactVersion gav) {
        return gav.withGroupId(getValue(gav.getGroupId()))
                .withArtifactId(getValue(gav.getArtifactId()))
                .withVersion(getValue(gav.getVersion()));
    }

    public GroupArtifact getValues(GroupArtifact ga) {
        return ga.withGroupId(getValue(ga.getGroupId()))
                .withArtifactId(getValue(ga.getArtifactId()));
    }

    public List<ResolvedDependency> resolveDependencies(Scope scope, MavenPomDownloader downloader, ExecutionContext ctx) throws MavenDownloadingExceptions {
        return MavenResolution.get().dependencyGraphScope(this, scope, downloader, ctx);
    }

    /**
     * Resolves the requested dependencies in the given scope without downloading their transitive closure.
     * Each returned {@link ResolvedDependency} has an empty {@code dependencies} list. This allows callers who only
     * need the direct coordinates (for example to re-resolve after a version mutation) to avoid the cost of
     * transitive POM downloads.
     */
    public List<ResolvedDependency> resolveDirectDependencies(Scope scope, MavenPomDownloader downloader, ExecutionContext ctx) throws MavenDownloadingExceptions {
        return MavenResolution.get().directDependencies(this, scope, downloader, ctx);
    }
}
