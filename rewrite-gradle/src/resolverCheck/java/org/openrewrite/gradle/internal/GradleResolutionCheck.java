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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.RecipeSerializer;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.maven.MavenCentralMirrorExtension;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.ResolvedDependency;

import java.io.File;
import java.util.*;

import static java.util.Collections.emptyList;

/**
 * Replays edits on markers that real Gradle built, resolves them with the bundled resolver, and compares the graphs
 * with the ones real Gradle resolved after the same edits. A plain program rather than a test, so that it runs on Java
 * 8, which the test framework no longer supports.
 * <p>
 * Each directory under the fixtures directory holds {@code before.json} (the markers by project path),
 * {@code edit.json} (a dependency's new version and the project declaring it) and {@code expected.json} (the
 * versions of each configuration's graph after the edit). {@code known-gaps.txt} names fixtures expected to differ.
 */
public class GradleResolutionCheck {

    private static final String[] CONFIGURATIONS = {"compileClasspath", "runtimeClasspath"};

    public static void main(String[] args) throws Exception {
        File fixtures = new File(args[0]);
        GradleResolution resolution = GradleResolution.bundled();
        if (resolution == null) {
            throw new IllegalStateException("The bundled Gradle resolver is not on the classpath");
        }
        ObjectMapper mapper = jsonMapper();
        Set<String> knownGaps = new HashSet<>();
        File gapsFile = new File(fixtures, "known-gaps.txt");
        if (gapsFile.isFile()) {
            for (String line : java.nio.file.Files.readAllLines(gapsFile.toPath())) {
                if (!line.trim().isEmpty() && !line.startsWith("#")) {
                    knownGaps.add(line.split("\\s+")[0]);
                }
            }
        }
        File[] scenarios = fixtures.listFiles(File::isDirectory);
        Arrays.sort(Objects.requireNonNull(scenarios));
        int unexpected = 0;
        System.out.println("Java " + System.getProperty("java.version"));
        for (File scenario : scenarios) {
            Map<String, GradleProject> build = new LinkedHashMap<>();
            com.fasterxml.jackson.databind.JsonNode projects = mapper.readTree(new File(scenario, "before.json"));
            for (Iterator<Map.Entry<String, com.fasterxml.jackson.databind.JsonNode>> it = projects.fields(); it.hasNext(); ) {
                Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> project = it.next();
                // Markers are polymorphic, and a map's values are written without their type
                ((com.fasterxml.jackson.databind.node.ObjectNode) project.getValue()).put("@c", GradleProject.class.getName());
                build.put(project.getKey(), mapper.treeToValue(project.getValue(), GradleProject.class));
            }
            Map<String, String> edit = mapper.readValue(new File(scenario, "edit.json"), new TypeReference<Map<String, String>>() {
            });
            Map<String, Map<String, String>> expected = mapper.readValue(new File(scenario, "expected.json"),
                    new TypeReference<Map<String, Map<String, String>>>() {
                    });
            GradleProject target = edited(build.get(edit.get("project")), edit);
            long start = System.nanoTime();
            Map<String, GradleDependencyConfiguration> resolved = resolution.resolve(target, build, executionContext());
            long millis = (System.nanoTime() - start) / 1_000_000;
            StringBuilder diff = new StringBuilder();
            for (String conf : CONFIGURATIONS) {
                Map<String, String> actual = flat(resolved.get(conf));
                Map<String, String> want = expected.get(conf);
                Set<String> modules = new TreeSet<>(want.keySet());
                modules.addAll(actual.keySet());
                for (String module : modules) {
                    if (!Objects.equals(want.get(module), actual.get(module))) {
                        diff.append(String.format("    %s %s: gradle=%s ours=%s%n", conf, module, want.get(module), actual.get(module)));
                    }
                }
                GradleDependencyConfiguration c = resolved.get(conf);
                if (c != null && c.getExceptionType() != null) {
                    diff.append("    ").append(conf).append(" failed: ").append(c.getExceptionMessage()).append('\n');
                }
            }
            if (diff.length() > 0 && Boolean.getBoolean("rewrite.gradle.resolution.debug")) {
                GradleDependencyConfiguration c = resolved.get("compileClasspath");
                diff.append("    resolved configurations: ").append(resolved.keySet()).append('\n');
                if (c != null) {
                    diff.append("    compileClasspath requested ").append(c.getRequested().size()).append(", direct ")
                            .append(c.getDirectResolved()).append('\n');
                }
            }
            boolean gap = knownGaps.contains(scenario.getName());
            String status = diff.length() == 0 ? (gap ? "MATCH (was a known gap)" : "MATCH") : gap ? "KNOWN GAP" : "DIFF";
            System.out.printf("%-60s %-10s %5d ms%n%s", scenario.getName(), status, millis, diff);
            if (diff.length() > 0 && !gap) {
                unexpected++;
            }
        }
        System.out.println(unexpected == 0 ? "All fixtures resolve as Gradle does" : unexpected + " fixtures differ from Gradle");
        System.exit(unexpected == 0 ? 0 : 1);
    }

    /**
     * Sets the edited dependency's new version wherever the project declares it, and drops constraints on it, as a
     * recipe's model update would.
     */
    private static GradleProject edited(GradleProject project, Map<String, String> edit) {
        Map<String, GradleDependencyConfiguration> configurations = new LinkedHashMap<>();
        for (GradleDependencyConfiguration c : project.getConfigurations()) {
            List<Dependency> requested = new ArrayList<>();
            for (Dependency d : c.getRequested()) {
                requested.add(matches(d.getGroupId(), d.getArtifactId(), edit) && d.getVersion() != null ?
                        d.withGav(d.getGav().withVersion(edit.get("version"))) : d);
            }
            List<GradleDependencyConstraint> constraints = new ArrayList<>();
            for (GradleDependencyConstraint k : c.getAllConstraints()) {
                if (!matches(k.getGroupId(), k.getArtifactId(), edit)) {
                    constraints.add(k);
                }
            }
            configurations.put(c.getName(), c.withRequested(requested).withConstraints(constraints).withExclusions(c.getAllExclusions())
                    .withExtendsFrom(emptyList()));
        }
        return project.withNameToConfiguration(configurations);
    }

    private static boolean matches(String groupId, String artifactId, Map<String, String> edit) {
        return Objects.equals(groupId, edit.get("groupId")) && Objects.equals(artifactId, edit.get("artifactId"));
    }

    private static Map<String, String> flat(GradleDependencyConfiguration configuration) {
        Map<String, String> versions = new TreeMap<>();
        if (configuration != null) {
            for (ResolvedDependency d : configuration.getResolved()) {
                versions.put(d.getGroupId() + ":" + d.getArtifactId(), d.getVersion());
            }
        }
        return versions;
    }

    /**
     * Reads and writes markers as {@link RecipeSerializer} does, but as JSON rather than Smile.
     */
    static ObjectMapper jsonMapper() {
        ObjectMapper m = com.fasterxml.jackson.databind.json.JsonMapper.builder()
                .constructorDetector(com.fasterxml.jackson.databind.cfg.ConstructorDetector.USE_PROPERTIES_BASED)
                .configure(com.fasterxml.jackson.databind.MapperFeature.PROPAGATE_TRANSIENT_MARKER, true)
                .build()
                .registerModules(new com.fasterxml.jackson.module.paramnames.ParameterNamesModule(),
                        new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule(), new org.openrewrite.internal.BackwardCompatibleObjectIdModule())
                .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL);
        return m.setVisibility(m.getSerializationConfig().getDefaultVisibilityChecker()
                .withCreatorVisibility(com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.PUBLIC_ONLY)
                .withGetterVisibility(com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.NONE)
                .withIsGetterVisibility(com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.NONE)
                .withFieldVisibility(com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY));
    }

    /**
     * Requests go through the Maven settings and the mirror of Maven Central that the tests use, rather than to Maven
     * Central itself.
     */
    private static ExecutionContext executionContext() {
        MavenExecutionContextView ctx = MavenExecutionContextView.view(new InMemoryExecutionContext(Throwable::printStackTrace));
        MavenSettings settings = MavenSettings.readMavenSettingsFromDisk(ctx);
        if (settings != null) {
            ctx.setMavenSettings(settings);
        }
        return MavenCentralMirrorExtension.withMavenCentralMirror(ctx);
    }
}
