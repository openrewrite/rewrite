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
package org.openrewrite.maven;

import lombok.Value;
import lombok.With;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenMetadata;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.semver.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;

/**
 * Picks a published version that matches a recipe's version options.
 * <p>
 * A repository can list a version it won't serve. JFrog Curation does this while a release waits out its cooldown.
 * Such a version is skipped for the next best one.
 */
@Value
public class VersionSelector {

    /**
     * Limits the requests made when a repository refuses every version.
     */
    private static final int MAX_VERSIONS_TRIED = 20;

    VersionComparator versionComparator;

    @Nullable
    String versionPattern;

    /**
     * Skip prereleases even if the requested version allows them.
     */
    @With
    boolean releasesOnly;

    /**
     * Take an exact version as given, without checking that a repository serves it. Gradle builds need this, as the
     * repositories of a plugin or a published catalog aren't always known.
     */
    @With
    boolean exactAsGiven;

    @Nullable
    MavenMetadataFailures metadataFailures;

    /**
     * @param version The version selector to match. Blank means {@code latest.release}.
     */
    public static VersionSelector of(@Nullable String version, @Nullable String versionPattern, @Nullable MavenMetadataFailures metadataFailures) {
        VersionComparator comparator = StringUtils.isBlank(version) ? new LatestRelease(versionPattern) :
                requireNonNull(Semver.validate(version, versionPattern).getValue());
        return new VersionSelector(comparator, versionPattern, false, false, metadataFailures);
    }

    /**
     * The best match newer than the current version, or null.
     *
     * @param repositories Null when they aren't known, in which case only {@link #exactAsGiven} can select a version.
     */
    public @Nullable String upgrade(GroupArtifactVersion current, MavenPomDownloader downloader,
                                    @Nullable List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        boolean known = isKnown(current.getVersion());
        if (!known && (dependsOnCurrentVersion() ||
                       // Gradle's latest.release already follows the newest version
                       current.getVersion() != null && current.getVersion().startsWith("latest."))) {
            return null;
        }
        String currentVersion = known ? requireNonNull(current.getVersion()) : "0.0.0";
        GroupArtifact dependency = new GroupArtifact(current.getGroupId(), current.getArtifactId());
        if (versionComparator instanceof ExactVersion) {
            // Metadata doesn't always list every version, so ask for the pom instead
            String exact = ((ExactVersion) versionComparator).getVersion();
            return isNewer(currentVersion, exact) &&
                   (exactAsGiven || repositories != null && isServed(dependency, exact, downloader, repositories, ctx)) ? exact : null;
        }
        return best(dependency, currentVersion, true, downloader, repositories, ctx);
    }

    /**
     * The best match newer than the current version that every one of these dependencies has, or the current version
     * when they have nothing newer in common. Null unless that is on the same minor line as the newest match of each,
     * as holding some back further would surprise.
     *
     * @param dependencies The dependencies sharing a version, and the repositories of each.
     */
    public @Nullable String upgradeTogether(Map<GroupArtifact, List<MavenRepository>> dependencies, String currentVersion,
                                            MavenPomDownloader downloader, ExecutionContext ctx) throws MavenDownloadingException {
        if (versionComparator instanceof ExactVersion || !isKnown(currentVersion)) {
            return null;
        }
        List<String> common = null;
        Set<String> lines = new HashSet<>();
        for (Map.Entry<GroupArtifact, List<MavenRepository>> dependency : dependencies.entrySet()) {
            List<String> matches = matches(dependency.getKey(), currentVersion, true, downloader, dependency.getValue(), ctx);
            lines.add(minorLine(matches.isEmpty() ? currentVersion : matches.get(0)));
            if (common == null) {
                common = new ArrayList<>(matches);
            } else {
                common.retainAll(matches);
            }
        }
        if (common == null || lines.size() != 1) {
            return null;
        }
        for (String version : common.subList(0, Math.min(MAX_VERSIONS_TRIED, common.size()))) {
            if (!lines.contains(minorLine(version))) {
                return null;
            }
            boolean served = true;
            for (Map.Entry<GroupArtifact, List<MavenRepository>> dependency : dependencies.entrySet()) {
                if (!isServed(dependency.getKey(), version, downloader, dependency.getValue(), ctx)) {
                    served = false;
                    break;
                }
            }
            if (served) {
                return version;
            }
        }
        return lines.contains(minorLine(currentVersion)) ? currentVersion : null;
    }

    private static String minorLine(String version) {
        return Semver.isVersion(version) ? Semver.majorVersion(version) + "." + Semver.minorVersion(version) :
                version.substring(0, Math.max(0, version.lastIndexOf('.')));
    }

    /**
     * The best match, even if it is older than the current version, or null. An exact version is returned as given.
     *
     * @param currentVersion Only matters to {@code latest.minor} and {@code latest.patch}, which mean the latest
     *                       release when it isn't known.
     */
    public @Nullable String select(GroupArtifact dependency, @Nullable String currentVersion, MavenPomDownloader downloader,
                                   @Nullable List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        if (versionComparator instanceof ExactVersion) {
            return ((ExactVersion) versionComparator).getVersion();
        }
        return best(dependency, Semver.isVersion(currentVersion) ? currentVersion : null, false, downloader, repositories, ctx);
    }

    /**
     * Whether a repository serves this version, even if its metadata doesn't list it.
     */
    public static boolean isPublished(GroupArtifactVersion gav, MavenPomDownloader downloader, List<MavenRepository> repositories) {
        try {
            downloader.requireServed(gav, repositories);
            return true;
        } catch (MavenDownloadingException e) {
            return false;
        }
    }

    /**
     * Like {@link #select}, for a recipe that can't go on without a version.
     */
    String require(GroupArtifact dependency, @Nullable String currentVersion, MavenPomDownloader downloader,
                   @Nullable List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        String selected = select(dependency, currentVersion, downloader, repositories, ctx);
        if (selected == null) {
            throw noMatch(dependency);
        }
        return selected;
    }

    static MavenDownloadingException noMatch(GroupArtifact dependency) {
        return new MavenDownloadingException("No version that a repository serves matches the requested version.", null,
                new GroupArtifactVersion(dependency.getGroupId(), dependency.getArtifactId(), null));
    }

    private @Nullable String best(GroupArtifact dependency, @Nullable String currentVersion, boolean newer, MavenPomDownloader downloader,
                                  @Nullable List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        if (repositories == null) {
            return null;
        }
        List<String> matches = matches(dependency, currentVersion, newer, downloader, repositories, ctx);
        for (String version : matches.subList(0, Math.min(MAX_VERSIONS_TRIED, matches.size()))) {
            if (isServed(dependency, version, downloader, repositories, ctx)) {
                return version;
            }
        }
        return null;
    }

    /**
     * The published versions that match, best first.
     */
    private List<String> matches(GroupArtifact dependency, @Nullable String currentVersion, boolean newer, MavenPomDownloader downloader,
                                 List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        List<String> matches = new ArrayList<>();
        LatestRelease releases = new LatestRelease(versionPattern);
        try {
            MavenMetadata metadata = metadataFailures == null ?
                    downloader.downloadMetadata(dependency, null, repositories) :
                    metadataFailures.insertRows(ctx, () -> downloader.downloadMetadata(dependency, null, repositories));
            for (String version : metadata.getVersioning().getVersions()) {
                if (versionComparator.isValid(currentVersion, version) &&
                    (!releasesOnly || releases.isValid(null, version)) &&
                    (!newer || isNewer(requireNonNull(currentVersion), version))) {
                    matches.add(version);
                }
            }
            matches.sort((v1, v2) -> versionComparator.compare(currentVersion, v2, v1));
        } catch (IllegalStateException | NumberFormatException e) {
            // Some versions can't be compared
            return emptyList();
        }
        return matches;
    }

    private boolean isNewer(String currentVersion, String version) {
        return !version.equals(currentVersion) && versionComparator.compare(currentVersion, currentVersion, version) <= 0;
    }

    /**
     * Only {@code latest.patch} can compare the versions of a release train, like {@code Hoxton.SR9}.
     */
    private boolean isKnown(@Nullable String version) {
        return Semver.isVersion(version) ||
               versionComparator instanceof LatestPatch && version != null && versionComparator.isValid(version, version);
    }

    private boolean dependsOnCurrentVersion() {
        return versionComparator instanceof LatestMinor || versionComparator instanceof LatestPatch;
    }

    private boolean isServed(GroupArtifact dependency, String version, MavenPomDownloader downloader,
                             List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        try {
            downloader.requireServed(new GroupArtifactVersion(dependency.getGroupId(), dependency.getArtifactId(), version), repositories);
            return true;
        } catch (MavenDownloadingException e) {
            if (metadataFailures != null) {
                metadataFailures.insertRows(ctx, e);
            }
            if (e.isRefused()) {
                return false;
            }
            // An outage must not select an older version
            throw e;
        }
    }
}
