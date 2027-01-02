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
package org.openrewrite.gradle.internal;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.SpringDependencyManagementPlugin;
import org.openrewrite.gradle.trait.ExtraProperty;
import org.openrewrite.gradle.trait.GradlePlugin;
import org.openrewrite.gradle.trait.SpringDependencyManagementPluginEntry;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.*;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;

/**
 * Keeps what the {@code io.spring.dependency-management} plugin manages in step with a recipe's edit of a build
 * script. It works the way the plugin does: a later BOM import overrides an earlier one, a project property
 * overrides a BOM's property, and a {@code dependency} entry overrides both.
 */
public final class SpringManagedVersions {
    private static final String BOOT_BOM = "org.springframework.boot:spring-boot-dependencies";
    private static final String BOOT_PLUGIN_ARTIFACT = "org.springframework.boot:spring-boot-gradle-plugin";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)}");

    private SpringManagedVersions() {
    }

    /**
     * @return the project of an edited build script, resolved again with what the plugin manages after the edit, or
     * the same project when the edit changed nothing the plugin reads.
     */
    public static GradleProject update(GradleProject project, @Nullable Tree before, Tree after, ExecutionContext ctx) {
        return before == after ? project : update(project, before, emptyMap(), after, emptyMap(), ctx);
    }

    /**
     * @param variablesBefore the variables the script reads from other files, such as {@code gradle.properties}.
     * @param variablesAfter  the same variables after the edit.
     */
    public static GradleProject update(GradleProject project, @Nullable Tree before, Map<String, String> variablesBefore,
                                       Tree after, Map<String, String> variablesAfter, ExecutionContext ctx) {
        SpringDependencyManagementPlugin plugin = project.getSpringDependencyManagementPlugin();
        if (plugin == null || !(before instanceof JavaSourceFile) || !(after instanceof JavaSourceFile)) {
            return project;
        }
        return update(project, plugin, Script.read((JavaSourceFile) before, variablesBefore),
                Script.read((JavaSourceFile) after, variablesAfter), ctx);
    }

    /**
     * @return the project resolved again after its Spring Boot plugin changed version in a file other than its script.
     */
    public static GradleProject updateBootVersion(GradleProject project, String versionBefore, String versionAfter, ExecutionContext ctx) {
        SpringDependencyManagementPlugin plugin = project.getSpringDependencyManagementPlugin();
        return plugin == null ? project : update(project, plugin,
                new Script(emptyMap(), emptyMap(), emptyMap(), versionBefore),
                new Script(emptyMap(), emptyMap(), emptyMap(), versionAfter), ctx);
    }

    /**
     * The version of Spring Boot whose BOM the project imports, which its plugin does even when another file says the
     * version of the plugin.
     */
    public static @Nullable String bootVersion(GradleProject project) {
        SpringDependencyManagementPlugin plugin = project.getSpringDependencyManagementPlugin();
        if (plugin != null) {
            for (GroupArtifactVersion bom : plugin.getImportedBoms()) {
                if (matches(bom, BOOT_BOM, bom.getVersion())) {
                    return bom.getVersion();
                }
            }
        }
        return null;
    }

    /**
     * The versions of the BOMs a build file names, by {@code "group:artifact"}: what it imports or uses as a platform,
     * and the BOM of the Spring Boot plugin. One it names at several versions is left out.
     */
    public static Map<String, String> namedBoms(JavaSourceFile buildFile) {
        Map<String, Set<String>> versions = new HashMap<>();
        String boot = Script.bootVersion(buildFile);
        if (boot != null) {
            versions.computeIfAbsent(BOOT_BOM, k -> new HashSet<>()).add(boot);
        }
        for (GroupArtifactVersion bom : SpringBomProperty.importedBoms(buildFile, emptyMap())) {
            if (bom.getVersion() != null) {
                versions.computeIfAbsent(bom.getGroupId() + ":" + bom.getArtifactId(), k -> new HashSet<>()).add(bom.getVersion());
            }
        }
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                if (("platform".equals(method.getSimpleName()) || "enforcedPlatform".equals(method.getSimpleName())) &&
                    method.getArguments().get(0) instanceof J.Literal &&
                    ((J.Literal) method.getArguments().get(0)).getValue() instanceof String) {
                    String[] gav = ((String) ((J.Literal) method.getArguments().get(0)).getValue()).split(":");
                    if (gav.length == 3) {
                        versions.computeIfAbsent(gav[0] + ":" + gav[1], k -> new HashSet<>()).add(gav[2]);
                    }
                }
                return super.visitMethodInvocation(method, p);
            }
        }.visit(buildFile, 0);
        Map<String, String> named = new HashMap<>();
        versions.forEach((ga, found) -> {
            if (found.size() == 1) {
                named.put(ga, found.iterator().next());
            }
        });
        return named;
    }

    /**
     * Whether a build file is in a directory above another's, so that the plugins it puts on the classpath are on the
     * other's too.
     */
    public static boolean isParent(Path buildFile, Path child) {
        Path directory = buildFile.getParent();
        return !buildFile.equals(child) && !Objects.equals(directory, child.getParent()) &&
               (directory == null || child.startsWith(directory));
    }

    private static GradleProject update(GradleProject project, SpringDependencyManagementPlugin plugin, Script was, Script is,
                                        ExecutionContext ctx) {
        if (was.equals(is)) {
            return project;
        }

        List<GroupArtifactVersion> boms = importedBoms(plugin.getImportedBoms(), was, is);
        boolean bomsChanged = !boms.equals(plugin.getImportedBoms());
        // Only a property a BOM defines changes what the BOM manages
        Map<String, String> oldOverrides = new HashMap<>();
        Map<String, String> newOverrides = new HashMap<>();
        for (String name : union(was.getProperties().keySet(), is.getProperties().keySet())) {
            String old = was.getProperties().get(name);
            String now = is.getProperties().get(name);
            if (!Objects.equals(old, now) && plugin.getImportedProperties().containsKey(name)) {
                if (old != null) {
                    oldOverrides.put(name, old);
                }
                if (now != null) {
                    newOverrides.put(name, now);
                }
            }
        }
        boolean propertiesChanged = !oldOverrides.equals(newOverrides);
        Map<String, @Nullable String> changedEntries = new HashMap<>();
        Set<String> removedEntries = new HashSet<>();
        for (String ga : union(was.getEntries().keySet(), is.getEntries().keySet())) {
            if (!is.getEntries().containsKey(ga)) {
                removedEntries.add(ga);
            } else if (!was.getEntries().containsKey(ga) || !Objects.equals(was.getEntries().get(ga), is.getEntries().get(ga))) {
                changedEntries.put(ga, is.getEntries().get(ga));
            }
        }
        if (!bomsChanged && !propertiesChanged && changedEntries.isEmpty() && removedEntries.isEmpty()) {
            return project;
        }

        Map<String, String> managed = new HashMap<>(plugin.getManagedVersions());
        Map<String, String> importedProperties = plugin.getImportedProperties();
        if (bomsChanged || propertiesChanged || !removedEntries.isEmpty() && !boms.isEmpty()) {
            try {
                List<MavenRepository> repositories = project.getMavenRepositories();
                Bom previous = Bom.of(plugin.getImportedBoms(), oldOverrides, repositories, ctx);
                Bom current = bomsChanged || propertiesChanged ? Bom.of(boms, newOverrides, repositories, ctx) : previous;
                Map<String, String> recomputed = new HashMap<>(current.getVersions());
                for (Map.Entry<String, String> version : plugin.getManagedVersions().entrySet()) {
                    String ga = version.getKey();
                    // A version the BOMs did not give was set by an entry, or by a property this does not read
                    if (!removedEntries.contains(ga) &&
                        (is.getEntries().containsKey(ga) || !Objects.equals(version.getValue(), previous.getVersions().get(ga)))) {
                        recomputed.put(ga, version.getValue());
                    }
                }
                managed = recomputed;
                if (bomsChanged) {
                    importedProperties = current.getProperties();
                }
            } catch (MavenDownloadingException e) {
                // What BOMs that can't be read manage stays as it was
                boms = plugin.getImportedBoms();
                Lockfiles.unknown(e, ctx);
            }
        } else {
            // Without a BOM, nothing else manages a dependency whose entry is gone
            for (String ga : removedEntries) {
                managed.remove(ga);
            }
        }
        for (Map.Entry<String, @Nullable String> entry : changedEntries.entrySet()) {
            // An entry whose version the script doesn't say keeps the version it had
            if (entry.getValue() != null) {
                managed.put(entry.getKey(), entry.getValue());
            }
        }
        return project.withSpringDependencyManagementPlugin(plugin
                .withImportedBoms(boms)
                .withImportedProperties(importedProperties)
                .withManagedVersions(managed), ctx);
    }

    /**
     * The BOMs the plugin imports after the edit. The Spring Boot plugin imports its own at its own version.
     */
    private static List<GroupArtifactVersion> importedBoms(List<GroupArtifactVersion> imported, Script was, Script is) {
        List<GroupArtifactVersion> boms = new ArrayList<>(imported);
        if (was.getBootVersion() != null && is.getBootVersion() != null && !was.getBootVersion().equals(is.getBootVersion())) {
            replace(boms, BOOT_BOM, was.getBootVersion(), is.getBootVersion());
        }
        for (String ga : union(was.getBoms().keySet(), is.getBoms().keySet())) {
            String old = was.getBoms().get(ga);
            String now = is.getBoms().get(ga);
            if (Objects.equals(old, now)) {
                continue;
            }
            if (now == null) {
                boms.removeIf(bom -> matches(bom, ga, old));
            } else if (old == null || !replace(boms, ga, old, now)) {
                boms.add(gav(ga, now));
            }
        }
        return boms;
    }

    private static boolean replace(List<GroupArtifactVersion> boms, String ga, String old, String now) {
        boolean replaced = false;
        for (int i = 0; i < boms.size(); i++) {
            if (matches(boms.get(i), ga, old)) {
                boms.set(i, boms.get(i).withVersion(now));
                replaced = true;
            }
        }
        return replaced;
    }

    private static boolean matches(GroupArtifactVersion bom, String ga, @Nullable String version) {
        return ga.equals(bom.getGroupId() + ":" + bom.getArtifactId()) && Objects.equals(version, bom.getVersion());
    }

    private static GroupArtifactVersion gav(String ga, String version) {
        int colon = ga.indexOf(':');
        return new GroupArtifactVersion(ga.substring(0, colon), ga.substring(colon + 1), version);
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> union = new LinkedHashSet<>(a);
        union.addAll(b);
        return union;
    }

    /**
     * What a build script says that the plugin reads.
     */
    @Value
    private static class Script {
        /**
         * The version of each {@code dependency} entry, by {@code "group:artifact"}, or null where the script doesn't
         * say it.
         */
        Map<String, @Nullable String> entries;

        /**
         * The version of each {@code mavenBom} import, by {@code "group:artifact"}.
         */
        Map<String, String> boms;

        /**
         * The project properties the script sets.
         */
        Map<String, String> properties;

        @Nullable
        String bootVersion;

        static Script read(JavaSourceFile cu, Map<String, String> variablesElsewhere) {
            Map<String, String> variables = new HashMap<>(variablesElsewhere);
            Map<String, String> properties = new HashMap<>(variablesElsewhere);
            new ExtraProperty.Matcher().qualifiedNames(true).<Integer>asVisitor((property, p) -> {
                variables.put(property.getName(), property.getValue());
                if (property.getSyntax() != ExtraProperty.PropertySyntax.VARIABLE_DECLARATION &&
                    property.getSyntax() != ExtraProperty.PropertySyntax.MAP_ENTRY) {
                    properties.put(property.getName(), property.getValue());
                }
                return property.getTree();
            }).visit(cu, 0);

            Map<String, @Nullable String> entries = new HashMap<>();
            new SpringDependencyManagementPluginEntry.Matcher().<Integer>asVisitor((entry, p) -> {
                if (!"mavenBom".equals(entry.getTree().getSimpleName())) {
                    String version = valueOf(entry.getVersion(), variables);
                    for (String artifact : entry.getArtifacts()) {
                        entries.put(entry.getGroup() + ":" + artifact, version);
                    }
                }
                return entry.getTree();
            }).visit(cu, 0);

            Map<String, String> boms = new HashMap<>();
            for (GroupArtifactVersion bom : SpringBomProperty.importedBoms(cu, variablesElsewhere)) {
                if (bom.getVersion() != null) {
                    boms.put(bom.getGroupId() + ":" + bom.getArtifactId(), bom.getVersion());
                }
            }
            return new Script(entries, boms, properties, bootVersion(cu));
        }

        private static @Nullable String valueOf(@Nullable String version, Map<String, String> variables) {
            if (version == null) {
                return null;
            }
            Matcher placeholder = PLACEHOLDER.matcher(version);
            if (placeholder.matches()) {
                String name = ExtraProperty.Matcher.referenceName(placeholder.group(1));
                return name == null ? null : variables.get(name);
            }
            return version.contains("$") ? null : version;
        }

        /**
         * The version of the Spring Boot plugin, from the {@code plugins} block or the build script's classpath.
         */
        private static @Nullable String bootVersion(JavaSourceFile cu) {
            AtomicReference<@Nullable String> version = new AtomicReference<>();
            new GradlePlugin.Matcher().pluginIdPattern("org.springframework.boot").<Integer>asVisitor((plugin, p) -> {
                if (plugin.getVersion() != null) {
                    version.set(plugin.getVersion());
                }
                return plugin.getTree();
            }).visit(cu, 0);
            if (version.get() == null) {
                // Read the notation alone, as matching a GradleDependency would resolve the configurations of the marker
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                        if ("classpath".equals(method.getSimpleName()) && !method.getArguments().isEmpty() &&
                            method.getArguments().get(0) instanceof J.Literal) {
                            Object notation = ((J.Literal) method.getArguments().get(0)).getValue();
                            if (notation instanceof String && ((String) notation).startsWith(BOOT_PLUGIN_ARTIFACT + ":")) {
                                version.set(((String) notation).substring(BOOT_PLUGIN_ARTIFACT.length() + 1));
                            }
                        }
                        return super.visitMethodInvocation(method, p);
                    }
                }.visit(cu, 0);
            }
            return version.get();
        }
    }

    /**
     * What a list of BOM imports manages, and the properties those BOMs define.
     */
    @Value
    private static class Bom {
        Map<String, String> versions;
        Map<String, String> properties;

        /**
         * Resolves each BOM with the project properties that override its own. Of two imports of one BOM, the plugin
         * keeps the later.
         */
        static Bom of(List<GroupArtifactVersion> imports, Map<String, String> overrides, List<MavenRepository> repositories,
                      ExecutionContext ctx) throws MavenDownloadingException {
            Map<String, GroupArtifactVersion> lastOfEach = new LinkedHashMap<>();
            for (GroupArtifactVersion bom : imports) {
                String ga = bom.getGroupId() + ":" + bom.getArtifactId();
                lastOfEach.remove(ga);
                lastOfEach.put(ga, bom);
            }
            if (lastOfEach.isEmpty()) {
                return new Bom(emptyMap(), emptyMap());
            }
            MavenPomDownloader downloader = new MavenPomDownloader(ctx);
            Map<String, String> versions = new HashMap<>();
            Map<String, String> properties = new LinkedHashMap<>();
            for (GroupArtifactVersion gav : lastOfEach.values()) {
                Pom bom = downloader.download(gav, null, null, repositories);
                Map<String, String> own = bom.getProperties();
                if (!overrides.isEmpty()) {
                    Map<String, String> overridden = new LinkedHashMap<>(own);
                    overridden.putAll(overrides);
                    bom = bom.withProperties(overridden);
                }
                ResolvedPom resolved = bom.resolve(emptyList(), downloader, repositories, ctx);
                for (ResolvedManagedDependency managed : resolved.getDependencyManagement()) {
                    if (StringUtils.isBlank(managed.getClassifier()) && !StringUtils.isBlank(managed.getVersion())) {
                        versions.put(managed.getGroupId() + ":" + managed.getArtifactId(), managed.getVersion());
                    }
                }
                for (Map.Entry<String, String> property : resolved.getProperties().entrySet()) {
                    // The plugin records what the BOM says, not what overrode it
                    String value = overrides.containsKey(property.getKey()) && own.containsKey(property.getKey()) ?
                            own.get(property.getKey()) : property.getValue();
                    if (value != null) {
                        properties.put(property.getKey(), value);
                    }
                }
            }
            return new Bom(versions, properties);
        }
    }
}
