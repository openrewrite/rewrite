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
package org.openrewrite.semver;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Validated;
import org.openrewrite.internal.StringUtils;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Value
public class LatestPatch implements VersionComparator {
    /**
     * A release train names its versions after places or people, like {@code Hoxton.RELEASE} and then {@code Hoxton.SR12}.
     */
    private static final Pattern RELEASE_TRAIN = Pattern.compile("([A-Za-z]+)[.-](?:RELEASE|SR-?(\\d{1,9}))");

    @Nullable
    String metadataPattern;

    @Override
    public boolean isValid(@Nullable String currentVersion, String version) {
        Matcher train = releaseTrain(currentVersion);
        if (train != null) {
            Matcher candidate = releaseTrain(version);
            return candidate != null && train.group(1).equals(candidate.group(1));
        }
        Validated<? extends VersionComparator> validated = currentVersion == null ?
                LatestRelease.buildLatestRelease("latest.release", metadataPattern) :
                TildeRange.build(buildTildeRange(currentVersion), metadataPattern, true);

        if (validated.isValid()) {
            VersionComparator comparator = validated.getValue();
            if (comparator != null) {
                return comparator.isValid(currentVersion, version);
            }
        }
        return false;
    }

    @Override
    public int compare(@Nullable String currentVersion, String v1, String v2) {
        if(currentVersion == null) {
            return new LatestRelease(null)
                    .compare(null, v1, v2);
        }

        Matcher train1 = releaseTrain(v1);
        Matcher train2 = releaseTrain(v2);
        if (train1 != null && train2 != null && train1.group(1).equals(train2.group(1))) {
            return Integer.compare(serviceRelease(train1), serviceRelease(train2));
        }

        //noinspection ConstantConditions
        return TildeRange.build(buildTildeRange(currentVersion), metadataPattern)
                .getValue()
                .compare(currentVersion, v1, v2);
    }

    private @Nullable Matcher releaseTrain(@Nullable String version) {
        Matcher train = version == null || metadataPattern != null ? null : RELEASE_TRAIN.matcher(version);
        return train != null && train.matches() ? train : null;
    }

    private static int serviceRelease(Matcher train) {
        return train.group(2) == null ? 0 : Integer.parseInt(train.group(2));
    }

    private static String buildTildeRange(String currentVersion) {
        String major = Semver.majorVersion(currentVersion);
        String minor = Semver.versionSegment(currentVersion, 1);
        if (StringUtils.isNumeric(minor)) {
            return "~" + major + "." + minor;
        }
        if (minor != null && XRange.isWildcard(minor)) {
            // A wildcard minor (e.g. "2.x", "2.+") allows any minor within the major.
            return "~" + major;
        }
        // An absent or non-numeric minor (e.g. "1", "1.Final") stays within the patch range.
        return "~" + major + ".0";
    }

    public static Validated<LatestPatch> build(String toVersion, @Nullable String metadataPattern) {
        return "latest.patch".equalsIgnoreCase(toVersion) ?
                Validated.valid("latestPatch", new LatestPatch(metadataPattern)) :
                Validated.invalid("latestPatch", toVersion, "not latest patch");
    }
}
