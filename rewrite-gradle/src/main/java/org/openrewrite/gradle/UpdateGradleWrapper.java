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
package org.openrewrite.gradle;

import lombok.*;
import lombok.experimental.FieldDefaults;
import lombok.experimental.NonFinal;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.internal.ChangeStringLiteral;
import org.openrewrite.gradle.internal.DependencyPlan;
import org.openrewrite.gradle.internal.Lockfiles;
import org.openrewrite.gradle.internal.PluginClasspath;
import org.openrewrite.gradle.internal.plugins.AppliedPlugins;
import org.openrewrite.gradle.internal.plugins.GradleClasspath;
import org.openrewrite.gradle.search.FindGradleProject;
import org.openrewrite.gradle.util.DistributionInfos;
import org.openrewrite.gradle.util.GradleWrapper;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.marker.BuildTool;
import org.openrewrite.marker.Markers;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.properties.PropertiesParser;
import org.openrewrite.properties.PropertiesVisitor;
import org.openrewrite.properties.search.FindProperties;
import org.openrewrite.properties.tree.Properties;
import org.openrewrite.quark.Quark;
import org.openrewrite.remote.Remote;
import org.openrewrite.semver.ExactVersion;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.text.PlainText;

import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZonedDateTime;
import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptySet;
import static java.util.Objects.requireNonNull;
import static org.openrewrite.PathUtils.equalIgnoringSeparators;
import static org.openrewrite.gradle.util.GradleWrapper.*;
import static org.openrewrite.internal.StringUtils.isBlank;

@Getter
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
@EqualsAndHashCode(callSuper = false)
public class UpdateGradleWrapper extends ScanningRecipe<UpdateGradleWrapper.GradleWrapperState> {

    String displayName = "Update Gradle wrapper";

    String description = "Update the version of Gradle used in an existing Gradle wrapper. " +
        "Queries `services.gradle.org` to determine the available releases, but prefers the artifact repository URL " +
        "which already exists within the wrapper properties file. " +
        "If your artifact repository does not contain the same Gradle distributions as `services.gradle.org`, " +
        "then the recipe may suggest a version which is not available in your artifact repository.";

    @Option(displayName = "New version",
            description = "An exact version number or node-style semver selector used to select the version number. " +
                          "Defaults to the latest release available from `services.gradle.org` if not specified.",
            example = "7.x",
            required = false)
    @Nullable
    String version;

    @Option(displayName = "Distribution type",
            description = "The distribution of Gradle to use. \"bin\" includes Gradle binaries. " +
                          "\"all\" includes Gradle binaries, source code, and documentation. " +
                          "Defaults to the distribution type of the existing wrapper properties file, " +
                          "or \"bin\" if no wrapper properties file exists.",
            valid = {"bin", "all"},
            required = false
    )
    @Nullable
    String distribution;

    @Option(displayName = "Add if missing",
            description = "Add a Gradle wrapper, if it's missing. Defaults to `true`.",
            required = false)
    @Nullable
    Boolean addIfMissing;

    @Option(example = "https://services.gradle.org/distributions/gradle-8.5-bin.zip",
            displayName = "Wrapper URI",
            description = "The URI of the Gradle wrapper distribution.\n" +
                    "Specifies a custom location from which to download the Gradle wrapper scripts (gradlew, gradlew.bat, etc.). This is useful for setting up the Gradle wrapper without relying on Gradle's official distribution services.\n\n" +
                    "When this option is set, the version field must not be specified, and the distribution field, if specified, must match the distribution type in the URI. The URI should point to a valid and reachable Gradle wrapper distribution (typically a .zip archive containing the wrapper files).\n" +
                    "This is particularly helpful in environments where access to Gradle's central services is restricted or where custom Gradle wrapper setups are required.\n" +
                    "If the URI is inaccessible, the recipe will leave the existing wrapper files in the repository unchanged, as they are generally compatible with various Gradle versions.",
            required = false)
    @Nullable
    String wrapperUri;

    @Option(example = "29e49b10984e585d8118b7d0bc452f944e386458df27371b49b4ac1dec4b7fda",
            displayName = "SHA-256 checksum",
            description = "The SHA-256 checksum of the Gradle distribution. " +
                    "If specified, the recipe will add the checksum along with the custom distribution URL.",
            required = false)
    @Nullable
    String distributionChecksum;

    @Override
    public String getInstanceNameSuffix() {
        return version == null ? "" : version + '-' + (distribution == null ? "bin" : distribution);
    }

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        if (wrapperUri != null && (version != null || (distribution != null && !wrapperUri.contains("-" + distribution.toLowerCase(Locale.ROOT) + ".zip")))) {
            return Validated.invalid("wrapperUri", wrapperUri, "WrapperUri cannot be used with version parameter, or with a distribution parameter that does not match it");
        }
        if (wrapperUri == null && distributionChecksum != null) {
            return Validated.invalid("distributionChecksum", distributionChecksum, "DistributionChecksum can only be used with wrapperUri");
        }
        if (version != null) {
            validated = validated.and(Semver.validate(version, null));
        }
        return validated;
    }

    @NonFinal
    @Nullable
    transient GradleWrapper gradleWrapper;

    @NonFinal
    @Nullable
    transient String checksumUrl;

    /**
     * Fetches the checksum, so only call this for a wrapper that is going to be written.
     */
    private @Nullable String distributionChecksum(ExecutionContext ctx) {
        if (wrapperUri != null) {
            return distributionChecksum;
        }
        String url = checksumUrl;
        return url == null ? null : DependencyPlan.askOnce(url, () -> Checksum.fromUri(
                HttpSenderExecutionContextView.view(ctx).getHttpSender(), URI.create(url)).getHexValue(), ctx);
    }

    private GradleWrapper getGradleWrapper(@Nullable String distributionUrl, ExecutionContext ctx) {
        if (gradleWrapper == null) {
            if (wrapperUri != null) {
                return gradleWrapper = GradleWrapper.create(URI.create(wrapperUri), ctx);
            }

            GradleWrapper.GradleVersion selected = GradleWrapper.select(distributionUrl, distribution, version, ctx);
            checksumUrl = selected.getChecksumUrl();
            gradleWrapper = new GradleWrapper(selected.getVersion(), new DistributionInfos(selected.getDownloadUrl(), null, null));
        }
        return gradleWrapper;
    }

    @Data
    public static class GradleWrapperState {
        /**
         * Whether the root of the repository is a Gradle build, and so the place a missing wrapper belongs.
         */
        boolean gradleProject = false;
        boolean needsWrapperUpdate = false;

        /**
         * The directories that hold a `gradle/wrapper/gradle-wrapper.properties`, which are the only ones
         * whose `gradlew`, `gradlew.bat` and wrapper jar are part of a wrapper.
         */
        Set<Path> wrapperDirectories = new HashSet<>();

        @Nullable
        BuildTool currentMarker;

        @Nullable
        String currentDistributionUrl;

        @Nullable
        BuildTool updatedMarker;

        /**
         * The version of Gradle that each wrapper has.
         */
        Set<String> currentVersions = new LinkedHashSet<>();

        /**
         * Whether the wrapper is left to a later recipe. Null until the first edit.
         */
        @Nullable
        Boolean superseded;

        /**
         * Whether the checksum couldn't be fetched, in which case no part of the wrapper is updated.
         */
        boolean checksumUnavailable;

        boolean addGradleWrapperProperties = true;
        boolean addGradleWrapperJar = true;
        boolean addGradleShellScript = true;
        boolean addGradleBatchScript = true;
    }

    @Override
    public GradleWrapperState getInitialValue(ExecutionContext ctx) {
        return new GradleWrapperState();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(GradleWrapperState acc) {
        return Lockfiles.scanner(Preconditions.or(
                new PropertiesVisitor<ExecutionContext>() {
                    @Nullable
                    String fileDistributionUrl;

                    @Nullable
                    String fileDistributionChecksum;

                    @Override
                    public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                        if (!super.isAcceptable(sourceFile, ctx)) {
                            return false;
                        }

                        if (equalIgnoringSeparators(sourceFile.getSourcePath(), WRAPPER_PROPERTIES_LOCATION)) {
                            acc.addGradleWrapperProperties = false;
                        } else if (!PathUtils.matchesGlob(sourceFile.getSourcePath(), "**/" + WRAPPER_PROPERTIES_LOCATION_RELATIVE_PATH)) {
                            return false;
                        }
                        acc.wrapperDirectories.add(wrapperDirectory(sourceFile.getSourcePath(), 3));

                        acc.currentMarker = sourceFile.getMarkers().findFirst(BuildTool.class)
                                .filter(buildTool -> buildTool.getType() == BuildTool.Type.Gradle)
                                .orElse(null);
                        return true;
                    }

                    @Override
                    public Properties visitFile(Properties.File file, ExecutionContext ctx) {
                        fileDistributionUrl = null;
                        fileDistributionChecksum = null;
                        Properties p = super.visitFile(file, ctx);
                        // a wrapper already on wrapperUri still needs updating when its checksum differs
                        if (wrapperUri != null && distributionChecksum != null && !acc.needsWrapperUpdate &&
                            fileDistributionUrl != null &&
                            getGradleWrapper(fileDistributionUrl, ctx).getPropertiesFormattedUrl().equals(fileDistributionUrl) &&
                            !distributionChecksum.equals(fileDistributionChecksum)) {
                            acc.needsWrapperUpdate = true;
                        }
                        return p;
                    }

                    @Override
                    public Properties visitEntry(Properties.Entry entry, ExecutionContext ctx) {
                        if ("distributionSha256Sum".equals(entry.getKey())) {
                            fileDistributionChecksum = entry.getValue().getText();
                            return entry;
                        }
                        if (!"distributionUrl".equals(entry.getKey())) {
                            return entry;
                        }

                        // Typical example: https://services.gradle.org/distributions/gradle-7.4-all.zip or https://company.com/repo/gradle-8.2-bin.zip
                        String currentDistributionUrl = entry.getValue().getText();
                        acc.currentDistributionUrl = currentDistributionUrl;
                        fileDistributionUrl = currentDistributionUrl;

                        String currentVersion = acc.currentMarker == null ?
                                GradleWrapper.versionFromDistributionUrl(currentDistributionUrl) :
                                acc.currentMarker.getVersion();
                        if (currentVersion == null) {
                            return entry;
                        }
                        acc.currentVersions.add(currentVersion);
                        plan(getCursor().firstEnclosingOrThrow(SourceFile.class), acc, ctx);

                        String newVersion = isBlank(version) ? "latest.release" : version;
                        VersionComparator versionComparator = requireNonNull(Semver.validate(newVersion, null).getValue());
                        if (versionComparator.compare(null, currentVersion, newVersion) > 0) {
                            return entry;
                        }

                        GradleWrapper gradleWrapper = getGradleWrapper(currentDistributionUrl, ctx);
                        String gradleWrapperVersion = gradleWrapper.getVersion();

                        int compare = versionComparator.compare(null, currentVersion, gradleWrapperVersion);
                        // maybe we want to update the distribution type or url
                        if (compare < 0) {
                            acc.needsWrapperUpdate = true;
                            if (acc.currentMarker != null) {
                                acc.updatedMarker = acc.currentMarker.withVersion(gradleWrapperVersion);
                            }
                            return entry;
                        } else if (compare == 0 && !gradleWrapper.getPropertiesFormattedUrl().equals(currentDistributionUrl)) {
                            acc.needsWrapperUpdate = true;
                        }

                        return entry;
                    }
                },
                new TreeVisitor<Tree, ExecutionContext>() {
                    @Override
                    public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                        // a Gradle build in a subdirectory, such as a test fixture or an included build with
                        // its own wrapper, does not make the root a place a wrapper belongs
                        if (sourceFile.getSourcePath().getParent() == null &&
                            new FindGradleProject(FindGradleProject.SearchCriteria.Marker).getVisitor().visitNonNull(sourceFile, ctx) != sourceFile) {
                            acc.gradleProject = true;
                        }

                        if ((sourceFile instanceof Quark || sourceFile instanceof Remote) &&
                                equalIgnoringSeparators(sourceFile.getSourcePath(), WRAPPER_JAR_LOCATION)) {
                            acc.addGradleWrapperJar = false;
                            return true;
                        }

                        if (sourceFile instanceof PlainText) {
                            if (equalIgnoringSeparators(sourceFile.getSourcePath(), WRAPPER_BATCH_LOCATION)) {
                                acc.addGradleBatchScript = false;
                                return true;
                            } else if (equalIgnoringSeparators(sourceFile.getSourcePath(), WRAPPER_SCRIPT_LOCATION)) {
                                acc.addGradleShellScript = false;
                                return true;
                            }
                        }

                        return false;
                    }

                    @Override
                    public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                        // "work" already performed by `isAcceptable()`; no need to visit anymore
                        return tree;
                    }
                }
        ), () -> edit(acc));
    }

    private void plan(SourceFile wrapperProperties, GradleWrapperState acc, ExecutionContext ctx) {
        DependencyPlan plan = DependencyPlan.current(ctx);
        if (plan == null || wrapperUri != null) {
            return;
        }
        plan.declares(wrapperProperties, DependencyPlan.WRAPPER, planned(null), null);
        plan.upgrades(wrapperProperties, DependencyPlan.WRAPPER, "org.gradle", "gradle", requested(), (gav, repositories, c) -> newerAndPublished(gav.getVersion(), acc, c));
        if (distribution != null) {
            plan.declares(wrapperProperties, DependencyPlan.WRAPPER, planned(distribution), null);
            plan.upgrades(wrapperProperties, DependencyPlan.WRAPPER, "org.gradle", planned(distribution).getArtifactId(), requested(),
                    (gav, repositories, c) -> newerAndPublished(gav.getVersion(), acc, c));
        }
    }

    /**
     * A recipe that sets the distribution type can only leave the wrapper to one that sets the same type.
     */
    private static GroupArtifact planned(@Nullable String distribution) {
        return new GroupArtifact("org.gradle", distribution == null ? "gradle" : "gradle-" + distribution);
    }

    private String requested() {
        return isBlank(version) ? "latest.release" : version;
    }

    private @Nullable String newerThan(@Nullable String currentVersion, GradleWrapperState acc, ExecutionContext ctx) {
        if (currentVersion == null || !acc.needsWrapperUpdate) {
            return null;
        }
        String selected = getGradleWrapper(acc.currentDistributionUrl, ctx).getVersion();
        VersionComparator versionComparator = requireNonNull(Semver.validate(requested(), null).getValue());
        return versionComparator.compare(null, currentVersion, selected) < 0 ? selected : null;
    }

    /**
     * A version selected from a list is known to exist, but an exact one may not.
     */
    private @Nullable String newerAndPublished(@Nullable String currentVersion, GradleWrapperState acc, ExecutionContext ctx) {
        String selected = newerThan(currentVersion, acc, ctx);
        if (selected != null && Semver.validate(requested(), null).getValue() instanceof ExactVersion) {
            try {
                distributionChecksum(ctx);
            } catch (RuntimeException e) {
                return null;
            }
        }
        return selected;
    }

    private boolean isSuperseded(GradleWrapperState acc, ExecutionContext ctx) {
        if (acc.superseded == null) {
            DependencyPlan plan = DependencyPlan.current(ctx);
            acc.superseded = plan != null && wrapperUri == null && plan.isSuperseded(DependencyPlan.WRAPPER, planned(distribution),
                    acc.currentVersions, emptySet(), null, requested(), (gav, repositories, c) -> newerThan(gav.getVersion(), acc, c), ctx);
        }
        return acc.superseded;
    }

    @Override
    public Collection<SourceFile> generate(GradleWrapperState acc, ExecutionContext ctx) {
        Lockfiles.update(ctx);
        if (Boolean.FALSE.equals(addIfMissing)) {
            return emptyList();
        }

        if (!acc.gradleProject) {
            return emptyList();
        }

        if (!(acc.addGradleWrapperJar || acc.addGradleWrapperProperties || acc.addGradleBatchScript || acc.addGradleShellScript)) {
            return emptyList();
        }

        List<SourceFile> gradleWrapperFiles = new ArrayList<>();
        ZonedDateTime now = ZonedDateTime.now();

        GradleWrapper gradleWrapper = getGradleWrapper(acc.currentDistributionUrl, ctx);

        if (acc.addGradleWrapperProperties) {
            String checksum = distributionChecksum(ctx);

            //noinspection UnusedProperty
            Properties.File gradleWrapperProperties = new PropertiesParser().parse(
                            "distributionBase=GRADLE_USER_HOME\n" +
                                    "distributionPath=wrapper/dists\n" +
                                    "distributionUrl=" + gradleWrapper.getPropertiesFormattedUrl() + "\n" +
                                    (checksum == null ? "" : "distributionSha256Sum=" + checksum + "\n") +
                                    "zipStoreBase=GRADLE_USER_HOME\n" +
                                    "zipStorePath=wrapper/dists")
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Could not parse as properties"))
                    .withSourcePath(WRAPPER_PROPERTIES_LOCATION);
            gradleWrapperFiles.add(gradleWrapperProperties);
            acc.wrapperDirectories.add(wrapperDirectory(WRAPPER_PROPERTIES_LOCATION, 3));
        }

        FileAttributes wrapperScriptAttributes = new FileAttributes(now, now, now, true, true, true, 1L);
        if (acc.addGradleShellScript) {
            String gradlewText = unixScript(gradleWrapper, ctx);
            PlainText gradlew = PlainText.builder()
                    .text(gradlewText)
                    .sourcePath(WRAPPER_SCRIPT_LOCATION)
                    .fileAttributes(wrapperScriptAttributes)
                    .build();
            gradleWrapperFiles.add(gradlew);
        }

        if (acc.addGradleBatchScript) {
            String gradlewBatText = batchScript(gradleWrapper, ctx);
            PlainText gradlewBat = PlainText.builder()
                    .text(gradlewBatText)
                    .sourcePath(WRAPPER_BATCH_LOCATION)
                    .fileAttributes(wrapperScriptAttributes)
                    .build();
            gradleWrapperFiles.add(gradlewBat);
        }

        if (acc.addGradleWrapperJar) {
            gradleWrapperFiles.add(gradleWrapper.wrapperJar());
        }

        return gradleWrapperFiles;
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(GradleWrapperState acc) {
        return acc.needsWrapperUpdate ? Lockfiles.editor(edit(acc)) : TreeVisitor.noop();
    }

    private TreeVisitor<?, ExecutionContext> edit(GradleWrapperState acc) {
        if (!acc.needsWrapperUpdate) {
            return TreeVisitor.noop();
        }

        return new TreeVisitor<Tree, ExecutionContext>() {

            @Override
            public Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof SourceFile)) {
                    //noinspection DataFlowIssue
                    return tree;
                }

                if (acc.checksumUnavailable || isSuperseded(acc, ctx)) {
                    return tree;
                }
                GradleWrapper gradleWrapper = getGradleWrapper(acc.currentDistributionUrl, ctx);
                String checksum;
                try {
                    checksum = distributionChecksum(ctx);
                } catch (RuntimeException e) {
                    acc.checksumUnavailable = true;
                    throw e;
                }
                SourceFile sourceFile = (SourceFile) tree;
                String currentVersion = acc.currentVersions.size() == 1 ? acc.currentVersions.iterator().next() : null;
                if (acc.updatedMarker != null) {
                    // a file stamped with another build tool, such as a wrapper beside a nested Gradle build, is
                    // still updated, but keeps its own marker
                    Optional<BuildTool> maybeCurrentMarker = sourceFile.getMarkers().findFirst(BuildTool.class)
                            .filter(buildTool -> buildTool.getType() == BuildTool.Type.Gradle);
                    if (maybeCurrentMarker.isPresent()) {
                        BuildTool currentMarker = maybeCurrentMarker.get();
                        currentVersion = currentMarker.getVersion();
                        VersionComparator versionComparator = requireNonNull(Semver.validate(isBlank(version) ? "latest.release" : version, null).getValue());
                        int compare = versionComparator.compare(null, currentMarker.getVersion(), acc.updatedMarker.getVersion());
                        if (compare < 0) {
                            sourceFile = sourceFile.withMarkers(sourceFile.getMarkers().setByType(acc.updatedMarker));
                        } else {
                            return sourceFile;
                        }
                    }
                }

                if (sourceFile instanceof PlainText && PathUtils.matchesGlob(sourceFile.getSourcePath(), "**/" + WRAPPER_SCRIPT_LOCATION_RELATIVE_PATH) &&
                    acc.wrapperDirectories.contains(wrapperDirectory(sourceFile.getSourcePath(), 1))) {
                    String gradlewText = unixScript(gradleWrapper, ctx);
                    PlainText gradlew = (PlainText) setExecutable(sourceFile);
                    if (!gradlewText.equals(gradlew.getText())) {
                        gradlew = gradlew.withText(gradlewText);
                    }
                    return gradlew;
                }
                if (sourceFile instanceof PlainText && PathUtils.matchesGlob(sourceFile.getSourcePath(), "**/" + WRAPPER_BATCH_LOCATION_RELATIVE_PATH) &&
                    acc.wrapperDirectories.contains(wrapperDirectory(sourceFile.getSourcePath(), 1))) {
                    String gradlewBatText = batchScript(gradleWrapper, ctx);
                    PlainText gradlewBat = (PlainText) setExecutable(sourceFile);
                    if (!gradlewBatText.equals(gradlewBat.getText())) {
                        gradlewBat = gradlewBat.withText(gradlewBatText);
                    }
                    return gradlewBat;
                }
                if (sourceFile instanceof Properties.File && PathUtils.matchesGlob(sourceFile.getSourcePath(), "**/" + WRAPPER_PROPERTIES_LOCATION_RELATIVE_PATH)) {
                    return new WrapperPropertiesVisitor(gradleWrapper, checksum).visitNonNull(sourceFile, ctx);
                }
                if ((sourceFile instanceof Quark || sourceFile instanceof Remote) && PathUtils.matchesGlob(sourceFile.getSourcePath(), "**/" + WRAPPER_JAR_LOCATION_RELATIVE_PATH) &&
                    acc.wrapperDirectories.contains(wrapperDirectory(sourceFile.getSourcePath(), 3))) {
                    return gradleWrapper.wrapperJar(sourceFile);
                }
                if (sourceFile instanceof JavaSourceFile && currentVersion != null && Lockfiles.isClasspathLocked(sourceFile, ctx)) {
                    String from = currentVersion;
                    sourceFile = PluginClasspath.update(sourceFile, classpath ->
                            GradleClasspath.upgradeGradle(classpath, from, gradleWrapper.getVersion(), ctx));
                }
                if (sourceFile instanceof JavaSourceFile && IsBuildGradle.matches(sourceFile.getSourcePath())) {
                    sourceFile = (SourceFile) new WrapperDslVisitor(gradleWrapper).visitNonNull(sourceFile, ctx);
                    if (currentVersion != null) {
                        return AppliedPlugins.upgradeGradle(sourceFile, currentVersion, gradleWrapper.getVersion(), ctx);
                    }
                }
                return sourceFile;
            }
        };
    }

    /**
     * The directory a wrapper file belongs to, the one that holds `gradlew` and `gradle/wrapper`.
     *
     * @param depth how many path elements the wrapper file is below that directory
     */
    private static Path wrapperDirectory(Path sourcePath, int depth) {
        Path directory = sourcePath;
        for (int i = 0; i < depth && directory != null; i++) {
            directory = directory.getParent();
        }
        return directory == null ? Paths.get("") : directory;
    }

    private static <T extends SourceFile> T setExecutable(T sourceFile) {
        FileAttributes attributes = sourceFile.getFileAttributes();
        if (attributes == null) {
            ZonedDateTime now = ZonedDateTime.now();
            return sourceFile.withFileAttributes(new FileAttributes(now, now, now, true, true, true, 1));
        } else if (!attributes.isExecutable()) {
            return sourceFile.withFileAttributes(attributes.withExecutable(true));
        }
        return sourceFile;
    }

    private String unixScript(GradleWrapper gradleWrapper, ExecutionContext ctx) {
        return StringUtils.readFully(gradleWrapper.gradlew().getInputStream(ctx)).replaceAll("\r\n|\r|\n", "\n");
    }

    private String batchScript(GradleWrapper gradleWrapper, ExecutionContext ctx) {
        return StringUtils.readFully(gradleWrapper.gradlewBat().getInputStream(ctx)).replaceAll("\r\n|\r|\n", "\r\n");
    }

    private static class WrapperDslVisitor extends JavaIsoVisitor<ExecutionContext> {

        private final GradleWrapper gradleWrapper;

        public WrapperDslVisitor(GradleWrapper gradleWrapper) {
            this.gradleWrapper = gradleWrapper;
        }

        @Override
        public J.Assignment visitAssignment(J.Assignment assignment, ExecutionContext ctx) {
            J.Assignment a = super.visitAssignment(assignment, ctx);
            if (!isInsideWrapperTaskConfiguration()) {
                return a;
            }

            String variableName = getAssignmentVariableName(a);
            if (variableName == null) {
                return a;
            }

            switch (variableName) {
                case "gradleVersion":
                    return updateStringAssignment(a, gradleWrapper.getVersion());
                case "distributionUrl":
                    return updateStringAssignment(a, gradleWrapper.getDistributionUrl());
                case "distributionType":
                    return updateDistributionTypeAssignment(a);
                default:
                    return a;
            }
        }

        private boolean isInsideWrapperTaskConfiguration() {
            Cursor cursor = getCursor();
            while (cursor.getParent() != null) {
                Object value = cursor.getValue();
                if (value instanceof J.MethodInvocation && isWrapperTaskConfiguration((J.MethodInvocation) value)) {
                    return true;
                }
                cursor = cursor.getParent();
            }
            return false;
        }

        private static boolean isWrapperTaskConfiguration(J.MethodInvocation m) {
            // Pattern: tasks.named('wrapper') { ... } or tasks.named("wrapper") { ... }
            if ("named".equals(m.getSimpleName()) && m.getSelect() instanceof J.Identifier &&
                    "tasks".equals(((J.Identifier) m.getSelect()).getSimpleName())) {
                List<Expression> args = m.getArguments();
                if (!args.isEmpty() && args.get(0) instanceof J.Literal) {
                    return "wrapper".equals(((J.Literal) args.get(0)).getValue());
                }
            }
            // Pattern: wrapper { ... } (direct method invocation)
            if ("wrapper".equals(m.getSimpleName()) && m.getSelect() == null &&
                    m.getArguments().size() == 1 && m.getArguments().get(0) instanceof J.Lambda) {
                return true;
            }
            // Pattern: tasks.wrapper { ... } (property-style access on TaskContainer)
            if ("wrapper".equals(m.getSimpleName()) && m.getSelect() instanceof J.Identifier &&
                    "tasks".equals(((J.Identifier) m.getSelect()).getSimpleName())) {
                return true;
            }
            // Pattern: tasks.withType(Wrapper) { ... } or tasks.withType<Wrapper> { ... }
            if ("withType".equals(m.getSimpleName()) && m.getSelect() instanceof J.Identifier &&
                    "tasks".equals(((J.Identifier) m.getSelect()).getSimpleName())) {
                List<Expression> args = m.getArguments();
                // Groovy: tasks.withType(Wrapper) { ... }
                if (!args.isEmpty() && args.get(0) instanceof J.Identifier &&
                        "Wrapper".equals(((J.Identifier) args.get(0)).getSimpleName())) {
                    return true;
                }
                // Kotlin: tasks.withType<Wrapper> { ... } (type param, single lambda arg)
                if (m.getTypeParameters() != null && !m.getTypeParameters().isEmpty()) {
                    return m.getTypeParameters().stream()
                            .anyMatch(tp -> tp instanceof J.Identifier && "Wrapper".equals(((J.Identifier) tp).getSimpleName()));
                }
            }
            return false;
        }

        private static @Nullable String getAssignmentVariableName(J.Assignment a) {
            if (a.getVariable() instanceof J.Identifier) {
                return ((J.Identifier) a.getVariable()).getSimpleName();
            }
            if (a.getVariable() instanceof J.FieldAccess) {
                return ((J.FieldAccess) a.getVariable()).getSimpleName();
            }
            return null;
        }

        private J.Assignment updateStringAssignment(J.Assignment a, String newValue) {
            Expression rhs = a.getAssignment();
            if (rhs instanceof J.Literal) {
                J.Literal literal = (J.Literal) rhs;
                if (literal.getType() == JavaType.Primitive.String) {
                    String currentValue = (String) literal.getValue();
                    if (!newValue.equals(currentValue)) {
                        return a.withAssignment(ChangeStringLiteral.withStringValue(literal, newValue));
                    }
                }
            }
            return a;
        }

        private J.Assignment updateDistributionTypeAssignment(J.Assignment a) {
            Expression rhs = a.getAssignment();
            if (rhs instanceof J.FieldAccess) {
                J.FieldAccess fieldAccess = (J.FieldAccess) rhs;
                String currentType = fieldAccess.getSimpleName();
                String newType = gradleWrapper.getDistributionUrl().contains("-all.zip") ? "ALL" : "BIN";
                if (!newType.equals(currentType)) {
                    return a.withAssignment(fieldAccess.withName(fieldAccess.getName().withSimpleName(newType)));
                }
            }
            return a;
        }
    }

    private static class WrapperPropertiesVisitor extends PropertiesVisitor<ExecutionContext> {

        private static final String DISTRIBUTION_SHA_256_SUM_KEY = "distributionSha256Sum";
        private final GradleWrapper gradleWrapper;

        @Nullable
        private final String checksum;

        public WrapperPropertiesVisitor(GradleWrapper gradleWrapper, @Nullable String checksum) {
            this.gradleWrapper = gradleWrapper;
            this.checksum = checksum;
        }

        @Override
        public Properties visitFile(Properties.File file, ExecutionContext ctx) {
            Properties p = super.visitFile(file, ctx);
            Set<Properties.Entry> checksumKey = FindProperties.find(p, DISTRIBUTION_SHA_256_SUM_KEY, false);
            if (checksumKey.isEmpty() && checksum != null) {
                Properties.Value propertyValue = new Properties.Value(Tree.randomId(), "", Markers.EMPTY, checksum);
                Properties.Entry entry = new Properties.Entry(Tree.randomId(), "\n", Markers.EMPTY, DISTRIBUTION_SHA_256_SUM_KEY, "", Properties.Entry.Delimiter.EQUALS, propertyValue);
                List<Properties.Content> contentList = ListUtils.concat(((Properties.File) p).getContent(), entry);
                p = ((Properties.File) p).withContent(contentList);
            } else if (!checksumKey.isEmpty() && checksum == null) {
                List<Properties.Content> contentList = ListUtils.filter(((Properties.File) p).getContent(), c ->
                  !(c instanceof Properties.Entry && DISTRIBUTION_SHA_256_SUM_KEY.equals(((Properties.Entry) c).getKey())));
                p = ((Properties.File) p).withContent(contentList);
            }
            return p;
        }

        @Override
        public Properties visitEntry(Properties.Entry entry, ExecutionContext ctx) {
            if ("distributionUrl".equals(entry.getKey())) {
                return withText(entry, gradleWrapper.getPropertiesFormattedUrl());
            }
            if (DISTRIBUTION_SHA_256_SUM_KEY.equals(entry.getKey()) && checksum != null) {
                return withText(entry, checksum);
            }
            return entry;
        }

        private static Properties.Entry withText(Properties.Entry entry, String text) {
            return text.equals(entry.getValue().getSource()) ? entry : entry.withValue(entry.getValue().withText(text));
        }
    }
}
