/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.gradle.toolingapi;

import org.jspecify.annotations.Nullable;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.RecipeRun;
import org.openrewrite.Result;
import org.openrewrite.SourceFile;
import org.openrewrite.gradle.marker.GradleBuildscript;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.GradleSettings;
import org.openrewrite.gradle.util.GradleWrapper;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.marker.OperatingSystemProvenance;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.properties.tree.Properties;
import org.openrewrite.test.UncheckedConsumer;
import org.openrewrite.text.PlainText;
import org.openrewrite.toml.tree.Toml;
import org.opentest4j.TestAbortedException;

import javax.annotation.CheckReturnValue;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Objects.requireNonNull;
import static org.openrewrite.Tree.randomId;

@CheckReturnValue
public class Assertions {

    public static UncheckedConsumer<List<SourceFile>> withToolingApi(URI distributionUrl) {
        return withToolingApi(GradleWrapper.create(distributionUrl, new InMemoryExecutionContext()));
    }

    @SuppressWarnings("unused")
    public static UncheckedConsumer<List<SourceFile>> withToolingApi(URI distributionUrl, String initScriptContents) {
        return withToolingApi(GradleWrapper.create(distributionUrl, new InMemoryExecutionContext()), initScriptContents);
    }

    public static UncheckedConsumer<List<SourceFile>> withToolingApi(@Nullable GradleWrapper gradleWrapper) {
        return withToolingApi(gradleWrapper, null);
    }

    public static UncheckedConsumer<List<SourceFile>> withToolingApi(@Nullable GradleWrapper gradleWrapper, @Nullable String initScriptContents) {
        return sourceFiles -> {
            try {
                String directoryName = buildMarkers(sourceFiles, gradleWrapper, initScriptContents, null);
                BUILT.set(new Build(new ArrayList<>(sourceFiles), gradleWrapper, initScriptContents, directoryName));
            } catch (IOException e) {
                throw new TestAbortedException("Failed to load Gradle tooling API", e);
            }
        };
    }

    /**
     * After a recipe edits a build that {@link #withToolingApi} built, builds the edited sources with the same Gradle and
     * checks that each build file's {@link GradleProject} marker resolves as Gradle does. That includes build files the
     * recipe left alone, as their versions can come from an edited catalog, {@code gradle.properties} or script. A run of
     * sources that {@link #withToolingApi} didn't build is left alone, so a test class can register it in {@code defaults}.
     */
    public static UncheckedConsumer<RecipeRun> matchesRealGradle() {
        return run -> {
            Build build = BUILT.get();
            BUILT.remove();
            if (build == null) {
                return;
            }
            Set<UUID> built = new HashSet<>();
            for (SourceFile sourceFile : build.sourceFiles) {
                built.add(sourceFile.getId());
            }
            Map<Path, SourceFile> edited = new LinkedHashMap<>();
            List<SourceFile> added = new ArrayList<>();
            Set<Path> deleted = new HashSet<>();
            boolean buildInputEdited = false;
            for (Result result : run.getChangeset().getAllResults()) {
                SourceFile before = result.getBefore();
                SourceFile after = result.getAfter();
                if (before != null && !built.contains(before.getId())) {
                    return;
                }
                if (before == null) {
                    added.add(requireNonNull(after));
                } else if (after == null) {
                    deleted.add(before.getSourcePath());
                } else {
                    edited.put(before.getSourcePath(), after);
                }
                buildInputEdited |= isBuildInput((after == null ? before : after).getSourcePath());
            }
            if (!buildInputEdited) {
                return;
            }
            List<SourceFile> afterSources = new ArrayList<>();
            for (SourceFile sourceFile : build.sourceFiles) {
                if (!deleted.contains(sourceFile.getSourcePath())) {
                    afterSources.add(edited.getOrDefault(sourceFile.getSourcePath(), sourceFile));
                }
            }
            afterSources.addAll(added);
            List<SourceFile> gradleSources = new ArrayList<>(afterSources);
            buildMarkers(gradleSources, build.gradleWrapper, build.initScriptContents, build.directoryName);
            StringBuilder diff = new StringBuilder();
            for (int i = 0; i < afterSources.size(); i++) {
                SourceFile ours = afterSources.get(i);
                Optional<GradleSettings> ourSettings = ours.getMarkers().findFirst(GradleSettings.class);
                Optional<GradleSettings> gradleSettings = gradleSources.get(i).getMarkers().findFirst(GradleSettings.class);
                if (ourSettings.isPresent() && gradleSettings.isPresent()) {
                    compare(ours.getSourcePath() + " ", ourSettings.get().getBuildscript().getNameToConfiguration(),
                            gradleSettings.get().getBuildscript().getNameToConfiguration(), diff);
                }
                Optional<GradleProject> ourProject = ours.getMarkers().findFirst(GradleProject.class);
                Optional<GradleProject> gradleProject = gradleSources.get(i).getMarkers().findFirst(GradleProject.class);
                if (!isBuildFile(ours.getSourcePath()) || !ourProject.isPresent() || !gradleProject.isPresent()) {
                    continue;
                }
                compare(ours.getSourcePath() + " ", ourProject.get().getNameToConfiguration(),
                        gradleProject.get().getNameToConfiguration(), diff);
                compare(ours.getSourcePath() + " buildscript ", ourProject.get().getBuildscript().getNameToConfiguration(),
                        gradleProject.get().getBuildscript().getNameToConfiguration(), diff);
            }
            if (diff.length() > 0) {
                throw new AssertionError("The edited build's markers resolve differently from Gradle's (ours, then Gradle's):\n" + diff);
            }
        };
    }

    /**
     * Leaves {@link #matchesRealGradle()} out of a test. One reason is an edited build that real Gradle can't build by
     * design, such as one that writes a version that doesn't exist. Another is a marker known not to follow the edit yet.
     * Register it with {@code beforeRecipe}, after {@link #withToolingApi}.
     *
     * @param reason why the test can't be compared.
     */
    @SuppressWarnings("unused")
    public static UncheckedConsumer<List<SourceFile>> notComparedWithRealGradle(String reason) {
        return sourceFiles -> BUILT.remove();
    }

    private static void compare(String where, Map<String, GradleDependencyConfiguration> ours,
                                Map<String, GradleDependencyConfiguration> gradle, StringBuilder diff) {
        for (GradleDependencyConfiguration configuration : gradle.values()) {
            if (!configuration.isCanBeResolved()) {
                continue;
            }
            GradleDependencyConfiguration ourConfiguration = ours.get(configuration.getName());
            Map<String, String> ourVersions = ourConfiguration == null ? emptyMap() : versions(ourConfiguration);
            Map<String, String> gradleVersions = versions(configuration);
            Set<String> modules = new TreeSet<>(ourVersions.keySet());
            modules.addAll(gradleVersions.keySet());
            for (String module : modules) {
                String ourVersion = ourVersions.get(module);
                String gradleVersion = gradleVersions.get(module);
                if (!Objects.equals(ourVersion, gradleVersion)) {
                    diff.append("  ").append(where).append(configuration.getName()).append(' ').append(module).append(": ")
                            .append(ourVersion).append(", ").append(gradleVersion).append('\n');
                }
            }
        }
    }

    /**
     * The versions of each module in a configuration's graph.
     */
    private static Map<String, String> versions(GradleDependencyConfiguration configuration) {
        Map<String, Set<String>> versions = new TreeMap<>();
        for (ResolvedDependency dependency : configuration.getResolved()) {
            versions.computeIfAbsent(dependency.getGroupId() + ":" + dependency.getArtifactId(), m -> new TreeSet<>())
                    .add(dependency.getVersion());
        }
        Map<String, String> joined = new TreeMap<>();
        versions.forEach((module, v) -> joined.put(module, String.join("|", v)));
        return joined;
    }

    /**
     * The file as a recipe run writes it, without the markers that only show in a test's text.
     */
    private static byte[] written(SourceFile sourceFile) {
        return sourceFile.printAll(new PrintOutputCapture<>(0, PrintOutputCapture.MarkerPrinter.SANITIZED))
                .getBytes(sourceFile.getCharset() == null ? StandardCharsets.UTF_8 : sourceFile.getCharset());
    }

    private static boolean isBuildFile(Path path) {
        return path.endsWith("build.gradle") || path.endsWith("build.gradle.kts");
    }

    private static boolean isBuildInput(Path path) {
        String p = path.toString();
        return p.endsWith(".gradle") || p.endsWith(".gradle.kts") || path.endsWith("gradle.properties") ||
               p.endsWith(".toml") || isLockfile(path);
    }

    private static boolean isLockfile(Path path) {
        return path.endsWith("gradle.lockfile") || path.endsWith("buildscript-gradle.lockfile") || path.endsWith("settings-gradle.lockfile");
    }

    /**
     * What {@link #withToolingApi} last built on this thread, for {@link #matchesRealGradle()}.
     */
    private static final ThreadLocal<@Nullable Build> BUILT = new ThreadLocal<>();

    private static final class Build {
        final List<SourceFile> sourceFiles;
        final @Nullable GradleWrapper gradleWrapper;
        final @Nullable String initScriptContents;
        final String directoryName;

        Build(List<SourceFile> sourceFiles, @Nullable GradleWrapper gradleWrapper, @Nullable String initScriptContents,
              String directoryName) {
            this.sourceFiles = sourceFiles;
            this.gradleWrapper = gradleWrapper;
            this.initScriptContents = initScriptContents;
            this.directoryName = directoryName;
        }
    }

    /**
     * Sets on the sources the markers that Gradle builds from them.
     */
    private static String buildMarkers(List<SourceFile> sourceFiles, @Nullable GradleWrapper gradleWrapper,
                                       @Nullable String initScriptContents, @Nullable String directoryName) throws IOException {
        // Gradle names a root project without a name after its directory
        Path tempDirectory = directoryName == null ? Files.createTempDirectory("project") :
                Files.createDirectory(Files.createTempDirectory("build").resolve(directoryName));
        File gradleUserHome = testGradleUserHome();
        // Usage of Assertions.mavenProject() might result in gradle files inside a subdirectory.
        // Determine the build root from the shallowest build/settings file so that, in a
        // multi-module build, the wrapper lands at the root rather than the last-iterated subproject.
        Path projectDir = tempDirectory;
        int shallowest = Integer.MAX_VALUE;
        for (SourceFile sourceFile : sourceFiles) {
            String path = sourceFile.getSourcePath().toString();
            if (path.endsWith("settings.gradle") || path.endsWith("settings.gradle.kts") ||
                    path.endsWith("build.gradle") || path.endsWith("build.gradle.kts")) {
                int depth = sourceFile.getSourcePath().getNameCount();
                if (depth < shallowest) {
                    shallowest = depth;
                    projectDir = tempDirectory.resolve(sourceFile.getSourcePath()).getParent();
                }
            }
        }
        try {
            for (SourceFile sourceFile : sourceFiles) {
                if (sourceFile instanceof K.CompilationUnit) {
                    K.CompilationUnit k = (K.CompilationUnit) sourceFile;
                    if (k.getSourcePath().toString().endsWith(".gradle.kts")) {
                        Path kotlinGradle = tempDirectory.resolve(k.getSourcePath());
                        Files.createDirectories(kotlinGradle.getParent());
                        Files.write(kotlinGradle, written(k));
                    }
                } else if (sourceFile instanceof G.CompilationUnit) {
                    G.CompilationUnit g = (G.CompilationUnit) sourceFile;
                    if (g.getSourcePath().toString().endsWith(".gradle")) {
                        Path groovyGradle = tempDirectory.resolve(g.getSourcePath());
                        Files.createDirectories(groovyGradle.getParent());
                        Files.write(groovyGradle, written(g));
                    }
                } else if (sourceFile instanceof Properties.File) {
                    Properties.File f = (Properties.File) sourceFile;
                    if (f.getSourcePath().endsWith("gradle.properties")) {
                        Path gradleProperties = tempDirectory.resolve(f.getSourcePath());
                        Files.createDirectories(gradleProperties.getParent());
                        Files.write(gradleProperties, written(f));
                    }
                } else if (sourceFile instanceof Toml.Document) {
                    Toml.Document d = (Toml.Document) sourceFile;
                    if (d.getSourcePath().startsWith("gradle/") && d.getSourcePath().toString().endsWith(".toml")) {
                        Path versionCatalog = tempDirectory.resolve(d.getSourcePath());
                        Files.createDirectories(versionCatalog.getParent());
                        Files.write(versionCatalog, written(d));
                    }
                } else if (sourceFile instanceof PlainText) {
                    PlainText plainText = (PlainText) sourceFile;
                    if (isLockfile(plainText.getSourcePath())) {
                        Path lockfile = tempDirectory.resolve(plainText.getSourcePath());
                        Files.createDirectories(lockfile.getParent());
                        Files.write(lockfile, written(plainText));
                    }
                }
            }

            if (gradleWrapper != null) {
                Files.createDirectories(projectDir.resolve("gradle/wrapper/"));
                Files.write(projectDir.resolve(GradleWrapper.WRAPPER_PROPERTIES_LOCATION),
                        ("distributionBase=GRADLE_USER_HOME\n" +
                         "distributionPath=wrapper/dists\n" +
                         "distributionUrl=" + gradleWrapper.getPropertiesFormattedUrl() + "\n" +
                         ((gradleWrapper.getDistributionChecksum() == null) ? "" : "distributionSha256Sum=" + gradleWrapper.getDistributionChecksum().getHexValue() + "\n") +
                         "zipStoreBase=GRADLE_USER_HOME\n" +
                         "zipStorePath=wrapper/dists").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
                // No gradle-wrapper.jar: the tooling API reads only the properties, and the jar would have to be
                // extracted from a download of most of the distribution
                Path gradleSh = projectDir.resolve(GradleWrapper.WRAPPER_SCRIPT_LOCATION);
                Files.copy(gradleWrapper.gradlew().getInputStream(), gradleSh);
                OperatingSystemProvenance current = OperatingSystemProvenance.current();
                if (current.isLinux() || current.isMacOsX()) {
                    Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(gradleSh);
                    permissions.add(PosixFilePermission.OWNER_EXECUTE);
                    Files.setPosixFilePermissions(gradleSh, permissions);
                }
                Files.copy(gradleWrapper.gradlewBat().getInputStream(), projectDir.resolve(GradleWrapper.WRAPPER_BATCH_LOCATION));
            }

            Set<org.openrewrite.maven.tree.MavenRepository> allRepositories = new LinkedHashSet<>();
            Set<org.openrewrite.maven.tree.MavenRepository> allBuildscriptRepositories = new LinkedHashSet<>();
            boolean freestandingScriptFound = false;
            Map<String, GradleProject> gradleProjects = new HashMap<>();
            OpenRewriteModel rootModel = null;
            for (int i = 0; i < sourceFiles.size(); i++) {
                SourceFile sourceFile = sourceFiles.get(i);
                if (sourceFile.getSourcePath().endsWith("settings.gradle") || sourceFile.getSourcePath().endsWith("settings.gradle.kts")) {
                    Path settingsDir = tempDirectory.resolve(sourceFile.getSourcePath()).getParent();
                    OpenRewriteModel model;
                    if (settingsDir.equals(projectDir)) {
                        if (rootModel == null) {
                            rootModel = OpenRewriteModelBuilder.forProjectDirectory(projectDir.toFile(), null, initScriptContents, gradleUserHome);
                        }
                        model = rootModel;
                    } else {
                        model = OpenRewriteModelBuilder.forProjectDirectory(settingsDir.toFile(), null, initScriptContents, gradleUserHome);
                    }
                    GradleSettings gradleSettings = model.getGradleSettings();
                    if(gradleSettings != null) {
                        sourceFiles.set(i, sourceFile.withMarkers(sourceFile.getMarkers().setByType(gradleSettings)));
                    }
                } else if (sourceFile.getSourcePath().endsWith("build.gradle") || sourceFile.getSourcePath().endsWith("build.gradle.kts")) {
                    // Every tooling API build reports all projects in the build, so one build of the root
                    // serves each build file it includes; only files outside that build need their own.
                    if (rootModel == null) {
                        rootModel = OpenRewriteModelBuilder.forProjectDirectory(projectDir.toFile(), null, initScriptContents, gradleUserHome);
                    }
                    GradleProject gradleProject = rootModel.getGradleProjectsByPath().get(gradlePathFor(tempDirectory, projectDir, sourceFile));
                    if (gradleProject == null) {
                        OpenRewriteModel model = OpenRewriteModelBuilder.forProjectDirectory(projectDir.toFile(), tempDirectory.resolve(sourceFile.getSourcePath()).toFile(), initScriptContents, gradleUserHome);
                        gradleProject = model.getGradleProject();
                        GradleProject projectForPath = model.getGradleProjectsByPath().get(gradlePathFor(tempDirectory, projectDir, sourceFile));
                        if (projectForPath != null) {
                            gradleProject = projectForPath;
                        }
                    }
                    allRepositories.addAll(gradleProject.getMavenRepositories());
                    allBuildscriptRepositories.addAll(gradleProject.getBuildscript().getMavenRepositories());
                    sourceFiles.set(i, sourceFile.withMarkers(sourceFile.getMarkers().setByType(gradleProject)));
                    gradleProjects.put(getDirectory(sourceFile), gradleProject);
                } else if (sourceFile.getSourcePath().toString().endsWith(".gradle") || sourceFile.getSourcePath().toString().endsWith(".gradle.kts")) {
                    freestandingScriptFound = true;
                }
            }
            for (int i = 0; i < sourceFiles.size(); i++) {
                SourceFile sourceFile = sourceFiles.get(i);
                if (sourceFile.getSourcePath().endsWith("gradle.lockfile") || sourceFile.getSourcePath().endsWith("buildscript-gradle.lockfile")) {
                    GradleProject project = gradleProjects.get(getDirectory(sourceFile));
                    if (project != null) {
                        sourceFiles.set(i, sourceFile.withMarkers(sourceFile.getMarkers().setByType(project)));
                    }
                }
            }
            if (freestandingScriptFound) {
                // Mimic the behavior of the gradle plugin
                // Construct a synthetic marker to apply to freestanding Gradle scripts to aid recipes in resolving dependencies
                GradleProject freestandingScriptMarker = new GradleProject(
                        randomId(), "", "", "", "", emptyList(), new ArrayList<>(allRepositories),
                        emptyList(), emptyMap(), new GradleBuildscript(randomId(), new ArrayList<>(allBuildscriptRepositories), emptyMap()), null, null, null, null);
                for (int i = 0; i < sourceFiles.size(); i++) {
                    SourceFile sourceFile = sourceFiles.get(i);
                    if ((sourceFile.getSourcePath().toString().endsWith(".gradle") || sourceFile.getSourcePath().toString().endsWith(".gradle.kts")) &&
                            !sourceFile.getMarkers().findFirst(GradleProject.class).isPresent() && !sourceFile.getMarkers().findFirst(GradleSettings.class).isPresent()) {
                        sourceFiles.set(i, sourceFile.withMarkers(sourceFile.getMarkers().add(freestandingScriptMarker)));
                    }
                }
            }
        } finally {
            deleteDirectory(directoryName == null ? tempDirectory.toFile() : tempDirectory.getParent().toFile());
        }
        return tempDirectory.getFileName().toString();
    }

    public static UncheckedConsumer<List<SourceFile>> withToolingApi(@Nullable String version, @Nullable String distribution) {
        GradleWrapper gradleWrapper = null;
        if (version != null) {
            gradleWrapper = GradleWrapper.create(distribution, version, new InMemoryExecutionContext());
        }
        return withToolingApi(gradleWrapper);
    }

    @SuppressWarnings("unused")
    public static UncheckedConsumer<List<SourceFile>> withToolingApi(String version) {
        return withToolingApi(version, "bin");
    }

    public static UncheckedConsumer<List<SourceFile>> withToolingApi() {
        return withToolingApi((GradleWrapper) null, null);
    }

    /**
     * A Gradle user home of this test JVM's own under the directory named by the
     * {@code org.openrewrite.gradle.local.gradle-user-homes} system property, or null if unset. Left for the build to
     * delete when the test task next starts, as the home's daemons are still writing to it after this JVM exits.
     */
    private static @Nullable File testGradleUserHome() {
        String homes = System.getProperty("org.openrewrite.gradle.local.gradle-user-homes");
        if (homes == null) {
            return null;
        }
        File home = new File(homes, System.getProperty("org.gradle.test.worker", "0"));
        Path properties = home.toPath().resolve("gradle.properties");
        if (!Files.exists(properties)) {
            try {
                // One daemon serves hundreds of tests, which the default of 512 MB isn't always enough for
                Files.createDirectories(home.toPath());
                Files.write(properties, "org.gradle.jvmargs=-Xmx1g -XX:MaxMetaspaceSize=512m\n".getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return home;
    }

    private static void deleteDirectory(File directoryToBeDeleted) {
        File[] allContents = directoryToBeDeleted.listFiles();
        if (allContents != null) {
            for (File file : allContents) {
                deleteDirectory(file);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        directoryToBeDeleted.delete();
    }

    private static String getDirectory(SourceFile file) {
        Path sourcePath = file.getSourcePath();
        Path parent = sourcePath.getParent();
        if (parent != null) {
            return parent.toString();
        }
        return "";
    }

    private static String gradlePathFor(Path tempDirectory, Path projectDir, SourceFile sourceFile) {
        Path buildFileDir = tempDirectory.resolve(sourceFile.getSourcePath()).getParent();
        if (buildFileDir == null) {
            return ":";
        }
        String relative = projectDir.relativize(buildFileDir).toString();
        if (relative.isEmpty()) {
            return ":";
        }
        return ":" + relative.replace(File.separatorChar, ':').replace('/', ':');
    }
}
