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
package org.openrewrite.gradle;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.gradle.internal.SpringBomProperty;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.SpringDependencyManagementPlugin;
import org.openrewrite.gradle.trait.ExtraProperty;
import org.openrewrite.gradle.trait.GradleMultiDependency;
import org.openrewrite.gradle.trait.SpringDependencyManagementPluginEntry;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.DependencyManagementDiagnostics;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.DependencyMatcher;
import org.openrewrite.semver.Semver;

import java.util.*;

import static java.util.Collections.emptyList;
import static org.openrewrite.maven.table.DependencyManagementDiagnostics.Reason.*;

final class SpringBomDiagnostics {
    private final DependencyManagementDiagnostics table;
    private final DependencyMatcher target;
    private final UpgradeDependencyVersion.UpgradeScope scope;

    SpringBomDiagnostics(DependencyManagementDiagnostics table, DependencyMatcher target, UpgradeDependencyVersion.UpgradeScope scope) {
        this.table = table;
        this.target = target;
        this.scope = scope;
    }

    void report(JavaSourceFile before, JavaSourceFile after, GradleProject project, ExecutionContext ctx) {
        SpringDependencyManagementPlugin plugin = project.getSpringDependencyManagementPlugin();
        if (plugin == null && !SpringBomProperty.isPluginApplied(project)) {
            return;
        }

        List<GroupArtifactVersion> scriptBefore = SpringBomProperty.importedBoms(before);
        List<GroupArtifactVersion> scriptAfter = before == after ? scriptBefore : SpringBomProperty.importedBoms(after);
        Map<GroupArtifact, GroupArtifactVersion> original = imports(plugin, scriptBefore);
        Map<GroupArtifact, GroupArtifactVersion> projected = new LinkedHashMap<>(original);
        Map<GroupArtifact, GroupArtifactVersion> previousScript = indexedImports(scriptBefore);
        indexedImports(scriptAfter).forEach((ga, bom) -> {
            GroupArtifactVersion was = previousScript.get(ga);
            if (matches(ga) && was != null && !was.equals(bom)) {
                projected.put(ga, bom);
            }
        });
        boolean changed = !original.equals(projected);
        boolean targetedImport = projected.keySet().stream().anyMatch(this::matches);
        Set<DirectRequest> requests = directRequests(after, targetedImport, project);
        if (!targetedImport && requests.isEmpty()) {
            return;
        }

        String path = before.getSourcePath().toString();
        Map<String, String> overrides = extraProperties(after);
        MavenPomDownloader downloader = new MavenPomDownloader(ctx);
        List<MavenRepository> repositories = project.getMavenRepositories();
        Set<GroupArtifactVersion> reportedFailures = new HashSet<>();
        if (plugin == null || original.isEmpty() || plugin.getManagedVersions().isEmpty()) {
            // In older persisted LSTs a typed import may be the only evidence available.
            // It is enough to diagnose a download failure, but not to determine effective management.
            List<GroupArtifactVersion> targeted = new ArrayList<>();
            projected.forEach((ga, bom) -> {
                if (matches(ga)) {
                    targeted.add(bom);
                }
            });
            Map<GroupArtifactVersion, ResolvedPom> resolved = resolve(targeted, overrides, path, downloader, repositories, reportedFailures, ctx);
            if (resolved.size() == targeted.size()) {
                unknown(ctx, path, targeted.size() == 1 ? targeted.get(0) : null, requests);
            }
            return;
        }

        Set<GroupArtifact> explicitManagement = explicitManagement(after);
        requests.removeIf(request -> {
            String managed = plugin.getManagedVersions().get(coordinate(request.ga));
            return explicitManagement.contains(request.ga) || managed == null || !changed && !isBelow(request.version, managed);
        });
        if (requests.isEmpty()) {
            if (targetedImport) {
                List<GroupArtifactVersion> targeted = new ArrayList<>();
                projected.forEach((ga, bom) -> {
                    if (matches(ga)) {
                        targeted.add(bom);
                    }
                });
                resolve(targeted, overrides, path, downloader, repositories, reportedFailures, ctx);
            }
            return;
        }

        Map<String, String> oldOverrides = extraProperties(before);
        Map<GroupArtifactVersion, ResolvedPom> oldModels = resolve(original.values(), oldOverrides,
                path, downloader, repositories, reportedFailures, ctx);
        // Imported properties can expose overrides defined outside this script. Only use them
        // to reconstruct the original state, never as defaults for a newly selected BOM.
        Map<String, String> captured = new HashMap<>(plugin.getImportedProperties());
        captured.putAll(oldOverrides);

        Map<GroupArtifactVersion, ResolvedPom> newModels = changed ?
                resolve(projected.values(), overrides, path, downloader, repositories, reportedFailures, ctx) : oldModels;
        if (oldModels.size() != original.size() || newModels.size() != projected.size()) {
            if (!targetedImport) {
                unknown(ctx, path, null, requests);
            }
            return;
        }
        Set<DirectRequest> beforeRequests = changed ? directRequests(before, targetedImport, project) : Collections.emptySet();
        boolean attributionUnknown = false;
        for (DirectRequest request : requests) {
            String managed = plugin.getManagedVersions().get(coordinate(request.ga));
            GroupArtifactVersion owner = ownerOf(oldModels, request.ga);
            if (owner == null) {
                attributionUnknown = true;
                continue;
            }
            if (!(matches(request.ga) || matches(owner.asGroupArtifact()))) {
                continue;
            }
            String reproduced = managedVersion(oldModels.get(owner), request.ga);
            boolean modeledBefore = managed.equals(reproduced);
            if (!modeledBefore && oldModels.size() == 1 && !captured.equals(oldOverrides)) {
                ResolvedPom withCaptured = resolve(Collections.singleton(owner), captured, path, downloader, repositories, reportedFailures, ctx).get(owner);
                reproduced = withCaptured == null ? null : managedVersion(withCaptured, request.ga);
            }
            if (!managed.equals(reproduced)) {
                attributionUnknown = true;
                continue;
            }

            GroupArtifactVersion projectedOwner = changed ? ownerOf(newModels, request.ga) : owner;
            if (request.version == null) {
                if (changed && projectedOwner == null && beforeRequests.contains(request) &&
                    !owner.equals(projected.get(owner.asGroupArtifact())) && modeledBefore &&
                    !hasNativeManagement(project.getConfiguration(request.configuration), request.ga)) {
                    table.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, request.configuration,
                            VERSIONLESS_DEPENDENCY_NO_LONGER_MANAGED, coordinate(request.ga), null, owner.toString(), managed,
                            "The upgraded Spring BOM no longer supplies a version. Declare a compatible version or import a BOM that manages it."));
                }
            } else if (projectedOwner != null && (!changed || modeledBefore)) {
                String managedAfter = changed ? managedVersion(newModels.get(projectedOwner), request.ga) : managed;
                if (isBelow(request.version, managedAfter)) {
                    table.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, request.configuration,
                            PIN_BELOW_BOM, coordinate(request.ga), request.version, projectedOwner.toString(), managedAfter,
                            "Review the direct version and remove the pin if this dependency should follow Spring dependency management."));
                }
            }
        }
        if (attributionUnknown) {
            unknown(ctx, path, null, requests);
        }
    }

    boolean preservesManagement(JavaSourceFile source, GradleProject project,
                                Map<GroupArtifact, GroupArtifactVersion> replacements,
                                Map<String, String> propertyChanges, ExecutionContext ctx) {
        SpringDependencyManagementPlugin plugin = project.getSpringDependencyManagementPlugin();
        Map<GroupArtifact, GroupArtifactVersion> original = imports(plugin, SpringBomProperty.importedBoms(source));
        String path = source.getSourcePath().toString();
        if (original.isEmpty() || !original.keySet().containsAll(replacements.keySet())) {
            unknown(ctx, path, null, Collections.emptySet());
            return false;
        }
        Map<GroupArtifact, GroupArtifactVersion> projected = new LinkedHashMap<>(original);
        projected.putAll(replacements);
        Map<String, String> properties = extraProperties(source);
        Map<String, String> newProperties = new HashMap<>(properties);
        newProperties.putAll(propertyChanges);
        MavenPomDownloader downloader = new MavenPomDownloader(ctx);
        List<MavenRepository> repositories = project.getMavenRepositories();
        Set<GroupArtifactVersion> reportedFailures = new HashSet<>();
        Map<GroupArtifactVersion, ResolvedPom> after = resolve(projected.values(), newProperties, path, downloader,
                repositories, reportedFailures, ctx);
        if (after.size() != projected.size()) {
            if (reportedFailures.isEmpty()) {
                unknown(ctx, path, null, Collections.emptySet());
            }
            return false;
        }

        Set<DirectRequest> versionless = directRequests(source, true, project, UpgradeDependencyVersion.UpgradeScope.ALL);
        for (GradleDependencyConfiguration configuration : project.getConfigurations()) {
            if (!configuration.isCanBeDeclared()) {
                continue;
            }
            for (Dependency dependency : configuration.getRequested()) {
                if (dependency.getGroupId() != null && dependency.getVersion() == null &&
                    !dependency.findAttribute(Category.class).filter(Category::isBom).isPresent() &&
                    configuration.getExtendsFrom().stream().noneMatch(parent -> parent.getRequested().contains(dependency))) {
                    versionless.add(new DirectRequest(configuration.getName(), dependency.getGav().asGroupArtifact(), null));
                }
            }
        }
        Set<GroupArtifact> explicitManagement = explicitManagement(source);
        versionless.removeIf(request -> request.version != null || explicitManagement.contains(request.ga) ||
                ownerOf(after, request.ga) != null);
        if (versionless.isEmpty()) {
            return true;
        }
        if (plugin == null || plugin.getManagedVersions().isEmpty()) {
            unknown(ctx, path, null, versionless);
            return false;
        }
        Map<GroupArtifactVersion, ResolvedPom> before = resolve(original.values(), properties, path, downloader,
                repositories, reportedFailures, ctx);
        if (before.size() != original.size()) {
            unknown(ctx, path, null, versionless);
            return false;
        }
        boolean safe = true;
        for (DirectRequest request : versionless) {
            String managed = plugin.getManagedVersions().get(coordinate(request.ga));
            if (managed == null) {
                continue;
            }
            GradleDependencyConfiguration configuration = project.getConfiguration(request.configuration);
            if (configuration != null && hasNativeManagement(configuration, request.ga)) {
                try {
                    if (GradleDependencyManagement.resolve(configuration, repositories, ctx)
                            .getManagedVersion(request.ga.getGroupId(), request.ga.getArtifactId(), null, null) != null) {
                        continue;
                    }
                } catch (MavenDownloadingException e) {
                    unknown(ctx, path, null, Collections.singleton(request));
                    safe = false;
                    continue;
                }
            }
            GroupArtifactVersion owner = ownerOf(before, request.ga);
            if (owner == null || !managed.equals(managedVersion(before.get(owner), request.ga))) {
                unknown(ctx, path, owner, Collections.singleton(request));
            } else {
                table.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, request.configuration,
                        VERSIONLESS_DEPENDENCY_NO_LONGER_MANAGED, coordinate(request.ga), null, owner.toString(), managed,
                        "Spring BOM upgrade skipped because this versionless dependency would lose management."));
            }
            safe = false;
        }
        return safe;
    }

    boolean preservesExternalProperty(SpringBomProperty.Project project, String path, String property,
                                      String current, String selected, ExecutionContext ctx) {
        List<GroupArtifactVersion> imports = project.getImportedBoms();
        if (imports.isEmpty()) {
            return false;
        }
        MavenPomDownloader downloader = new MavenPomDownloader(ctx);
        List<MavenRepository> repositories = project.getRepositories().getRepositories();
        Set<GroupArtifactVersion> reportedFailures = new HashSet<>();
        Map<GroupArtifactVersion, ResolvedPom> before = resolve(imports, Collections.singletonMap(property, current),
                path, downloader, repositories, reportedFailures, ctx);
        Map<GroupArtifactVersion, ResolvedPom> after = resolve(imports, Collections.singletonMap(property, selected),
                path, downloader, repositories, reportedFailures, ctx);
        // Without the property file's consumer declarations, require each imported BOM to retain its management.
        if (before.size() != imports.size() || after.size() != imports.size() ||
            after.values().stream().noneMatch(bom -> selected.equals(bom.getValue("${" + property + "}")))) {
            return false;
        }
        return before.entrySet().stream().allMatch(bom ->
                managedCoordinates(after.get(bom.getKey())).containsAll(managedCoordinates(bom.getValue())));
    }

    private static Set<List<@Nullable String>> managedCoordinates(ResolvedPom model) {
        Set<List<@Nullable String>> coordinates = new HashSet<>();
        for (ResolvedManagedDependency dependency : model.getDependencyManagement()) {
            if (dependency.getVersion() != null) {
                coordinates.add(Arrays.asList(dependency.getGroupId(), dependency.getArtifactId(),
                        dependency.getType(), dependency.getClassifier()));
            }
        }
        return coordinates;
    }

    private Map<GroupArtifactVersion, ResolvedPom> resolve(Collection<GroupArtifactVersion> boms, Map<String, String> overrides,
                                                           String path, MavenPomDownloader downloader,
                                                           List<MavenRepository> repositories, Set<GroupArtifactVersion> reportedFailures,
                                                           ExecutionContext ctx) {
        Map<GroupArtifactVersion, ResolvedPom> resolved = new LinkedHashMap<>();
        for (GroupArtifactVersion bom : boms) {
            String version = bom.getVersion();
            if (version == null || version.isEmpty() || version.contains("$") || version.startsWith("latest.") ||
                version.startsWith("[") || version.startsWith("(") || version.endsWith("+")) {
                continue;
            }
            try {
                Pom pom = downloader.download(bom, null, null, repositories);
                Map<String, String> properties = new HashMap<>(pom.getProperties());
                overrides.forEach((key, value) -> {
                    if (properties.containsKey(key)) {
                        properties.put(key, value);
                    }
                });
                resolved.put(bom, pom.withProperties(properties).resolve(emptyList(), downloader, repositories, ctx));
            } catch (MavenDownloadingException e) {
                if (matches(bom.asGroupArtifact()) && reportedFailures.add(bom)) {
                    table.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, null, BOM_UNRESOLVABLE, null, null,
                            bom.toString(), null, "Could not resolve Spring BOM POM dependency " + e.getFailedOn() +
                            ". Verify the import version and configured repositories."));
                }
            }
        }
        return resolved;
    }

    private Set<DirectRequest> directRequests(JavaSourceFile source, boolean targetedImport, GradleProject project) {
        return directRequests(source, targetedImport, project, scope);
    }

    private Set<DirectRequest> directRequests(JavaSourceFile source, boolean targetedImport, GradleProject project,
                                              UpgradeDependencyVersion.UpgradeScope requestScope) {
        Set<DirectRequest> requests = new LinkedHashSet<>();
        GradleMultiDependency.matcher().<Integer>asVisitor((multi, unused) -> multi.map(dep -> {
            String group = dep.getDeclaredGroupId();
            String artifact = dep.getDeclaredArtifactId();
            String configuration = dep.getConfigurationName();
            if (group != null && artifact != null && !dep.isPlatform() && requestScope.includes(dep) &&
                project.getConfiguration(configuration) != null) {
                GroupArtifact ga = new GroupArtifact(group, artifact);
                if (targetedImport || matches(ga)) {
                    String version = dep.getDeclaredVersion();
                    if (dep.getVersionVariable() == null && (version == null || Semver.isVersion(version))) {
                        requests.add(new DirectRequest(configuration, ga, version));
                    }
                }
            }
            return dep.getTree();
        })).visit(source, 0);
        return requests;
    }

    private static Set<GroupArtifact> explicitManagement(JavaSourceFile source) {
        Set<GroupArtifact> managed = new HashSet<>();
        new SpringDependencyManagementPluginEntry.Matcher().<Integer>asVisitor((entry, unused) -> {
            if (!"mavenBom".equals(entry.getTree().getSimpleName())) {
                for (String artifact : entry.getArtifacts()) {
                    managed.add(new GroupArtifact(entry.getGroup(), artifact));
                }
            }
            return entry.getTree();
        }).visit(source, 0);
        return managed;
    }

    private static Map<String, String> extraProperties(JavaSourceFile source) {
        Map<String, String> properties = new HashMap<>();
        new ExtraProperty.Matcher().<Integer>asVisitor((property, unused) -> {
            properties.put(property.getName(), property.getValue());
            return property.getTree();
        }).visit(source, 0);
        return properties;
    }

    private static Map<GroupArtifact, GroupArtifactVersion> imports(@Nullable SpringDependencyManagementPlugin plugin,
                                                                   List<GroupArtifactVersion> script) {
        Map<GroupArtifact, GroupArtifactVersion> result = indexedImports(plugin == null ? emptyList() : plugin.getImportedBoms());
        indexedImports(script).forEach(result::putIfAbsent);
        return result;
    }

    private static Map<GroupArtifact, GroupArtifactVersion> indexedImports(List<GroupArtifactVersion> imports) {
        Map<GroupArtifact, GroupArtifactVersion> indexed = new LinkedHashMap<>();
        for (GroupArtifactVersion bom : imports) {
            GroupArtifact ga = bom.asGroupArtifact();
            indexed.remove(ga);
            indexed.put(ga, bom);
        }
        return indexed;
    }

    private static @Nullable GroupArtifactVersion ownerOf(Map<GroupArtifactVersion, ResolvedPom> boms, GroupArtifact ga) {
        GroupArtifactVersion owner = null;
        for (Map.Entry<GroupArtifactVersion, ResolvedPom> bom : boms.entrySet()) {
            if (managedVersion(bom.getValue(), ga) != null) {
                owner = bom.getKey();
            }
        }
        return owner;
    }

    private static @Nullable String managedVersion(ResolvedPom pom, GroupArtifact ga) {
        return pom.getManagedVersion(ga.getGroupId(), ga.getArtifactId(), null, null);
    }

    private static boolean hasNativeManagement(@Nullable GradleDependencyConfiguration configuration, GroupArtifact ga) {
        return configuration != null && (configuration.getRequested().stream()
                .anyMatch(dep -> dep.findAttribute(Category.class).filter(Category::isBom).isPresent()) ||
                configuration.getConstraints() != null && configuration.getConstraints().stream()
                        .anyMatch(constraint -> ga.getGroupId().equals(constraint.getGroupId()) &&
                                                ga.getArtifactId().equals(constraint.getArtifactId())) ||
                configuration.getExtendsFrom().stream().anyMatch(parent -> hasNativeManagement(parent, ga)));
    }

    private boolean matches(GroupArtifact ga) {
        return target.matches(ga.getGroupId(), ga.getArtifactId());
    }

    private static String coordinate(GroupArtifact ga) {
        return ga.getGroupId() + ":" + ga.getArtifactId();
    }

    private static boolean isBelow(@Nullable String requested, @Nullable String managed) {
        return Semver.isVersion(requested) && Semver.isVersion(managed) &&
               new Version(requested).compareTo(new Version(managed)) < 0;
    }

    private void unknown(ExecutionContext ctx, String path, @Nullable GroupArtifactVersion bom, Set<DirectRequest> requests) {
        DirectRequest request = requests.size() == 1 ? requests.iterator().next() : null;
        table.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, request == null ? null : request.configuration,
                SPRING_BOM_MANAGEMENT_UNKNOWN, request == null ? null : coordinate(request.ga), request == null ? null : request.version,
                bom == null ? null : bom.toString(), null,
                "Could not confirm the effective Spring BOM management. Rebuild the Gradle model with the dependency-management plugin applied and check its overrides."));
    }

    @Value
    private static class DirectRequest {
        String configuration;
        GroupArtifact ga;
        @Nullable
        String version;
    }
}
