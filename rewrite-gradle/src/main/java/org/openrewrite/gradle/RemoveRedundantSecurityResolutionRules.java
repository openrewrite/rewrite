/*
 * Copyright 2025 the original author or authors.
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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Option;
import org.openrewrite.Preconditions;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.gradle.internal.RemoveResolutionRules;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.semver.LatestIntegration;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static java.util.Collections.singleton;

@Value
@EqualsAndHashCode(callSuper = false)
public class RemoveRedundantSecurityResolutionRules extends Recipe {

    private static final String DEFAULT_SECURITY_PATTERN = "(CVE-\\d|GHSA-[a-z0-9])";

    @Option(displayName = "Security pattern",
            description = "A regular expression pattern to identify security-related resolution rules by matching " +
                          "against the `because` clause. Rules matching this pattern will be considered for removal. " +
                          "The pattern is searched within the clause, so a `because` containing multiple identifiers " +
                          "(e.g., `CVE-2024-1234, GHSA-abcd-1234-efgh`) will match if any identifier matches. " +
                          "Default pattern matches CVE identifiers (e.g., `CVE-2024-1234`) and GitHub Security " +
                          "Advisory identifiers (e.g., `GHSA-xxxx-xxxx-xxxx`).",
            example = "(CVE-\\d|GHSA-[a-z0-9])",
            required = false)
    @Nullable
    String securityPattern;

    String displayName = "Remove redundant security resolution rules";

    String description = "Remove `resolutionStrategy.eachDependency` rules that pin dependencies to versions that are already " +
               "being managed by a platform/BOM to equal or newer versions. Only removes rules that have a security " +
               "advisory identifier (CVE or GHSA) in the `because` clause, unless a custom pattern is specified.";

    Set<String> tags = singleton("security");

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        Pattern compiledPattern = Pattern.compile(
                securityPattern != null ? securityPattern : DEFAULT_SECURITY_PATTERN,
                Pattern.CASE_INSENSITIVE
        );

        LatestIntegration comparator = new LatestIntegration(null);
        return Preconditions.check(new IsBuildGradle<>(), new RemoveResolutionRules() {
            @Override
            protected boolean isCandidate(GroupArtifactVersion pin, @Nullable String because, boolean inBuildscript, ExecutionContext ctx) {
                return because != null && compiledPattern.matcher(because).find();
            }

            @Override
            protected boolean isRedundant(GroupArtifactVersion pin, List<String> versionsWithoutPin) {
                return !versionsWithoutPin.isEmpty() &&
                       versionsWithoutPin.stream().allMatch(v -> !v.isEmpty() && comparator.compare(null, v, pin.getVersion()) >= 0);
            }
        });
    }
}
