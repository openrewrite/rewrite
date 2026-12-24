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

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.MavenDownloadingException;
import org.apache.maven.model.building.ModelBuildingException;
import org.apache.maven.model.building.ModelProblem;
import org.apache.maven.model.resolution.UnresolvableModelException;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.internal.UriPasswords;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;

import java.util.Map;
import java.util.StringJoiner;

/**
 * Turns a {@link ModelBuildingException} into the exception callers expect. A parent or BOM that could not be
 * downloaded becomes a {@link MavenDownloadingException}. Any other problem, such as a parent cycle, becomes a
 * {@link MavenParsingException}. Both keep Maven's problem messages.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class ModelBuildingErrors {

    public static Throwable map(ModelBuildingException exception, RepositoryPomReader pomReader) {
        UnresolvableModelException unresolvable = findUnresolvable(exception);
        if (unresolvable != null) {
            GroupArtifactVersion failedOn = gav(unresolvable);
            MavenDownloadingException downloading =
                    new MavenDownloadingException(summarize(exception, failedOn, pomReader), unresolvable, failedOn);
            Map<MavenRepository, String> responses = pomReader.responsesFor(failedOn);
            if (responses != null && !responses.isEmpty()) {
                downloading.setRepositoryResponses(responses);
            }
            return downloading;
        }
        return new MavenParsingException(summarize(exception, null, pomReader));
    }

    private static @Nullable UnresolvableModelException findUnresolvable(ModelBuildingException exception) {
        for (ModelProblem problem : exception.getProblems()) {
            UnresolvableModelException unresolvable = findUnresolvable(problem);
            if (unresolvable != null) {
                return unresolvable;
            }
        }
        return null;
    }

    private static @Nullable UnresolvableModelException findUnresolvable(ModelProblem problem) {
        for (Throwable t = problem.getException(); t != null; t = t.getCause()) {
            if (t instanceof UnresolvableModelException) {
                return (UnresolvableModelException) t;
            }
        }
        return null;
    }

    /**
     * Joins Maven's error messages, or uses the exception message when there are none. Adds what each repository
     * answered, except for {@code failedOn}, whose answers {@link MavenDownloadingException#getMessage()} lists.
     */
    private static String summarize(ModelBuildingException exception, @Nullable GroupArtifactVersion failedOn,
                                    RepositoryPomReader pomReader) {
        StringJoiner joiner = new StringJoiner("; ");
        for (ModelProblem problem : exception.getProblems()) {
            if (problem.getSeverity() == ModelProblem.Severity.FATAL ||
                problem.getSeverity() == ModelProblem.Severity.ERROR) {
                joiner.add(problem.getMessage() + otherResponses(problem, failedOn, pomReader));
            }
        }
        String summary = joiner.toString();
        return summary.isEmpty() ? exception.getMessage() : summary;
    }

    private static String otherResponses(ModelProblem problem, @Nullable GroupArtifactVersion failedOn,
                                         RepositoryPomReader pomReader) {
        UnresolvableModelException unresolvable = findUnresolvable(problem);
        if (unresolvable == null) {
            return "";
        }
        GroupArtifactVersion gav = gav(unresolvable);
        if (gav.equals(failedOn)) {
            return "";
        }
        Map<MavenRepository, String> responses = pomReader.responsesFor(gav);
        if (responses == null || responses.isEmpty()) {
            return "";
        }
        StringJoiner joiner = new StringJoiner(", ", " (", ")");
        responses.forEach((repository, response) -> joiner.add(UriPasswords.redact(repository.getUri()) + ": " + response));
        return joiner.toString();
    }

    private static GroupArtifactVersion gav(UnresolvableModelException unresolvable) {
        return new GroupArtifactVersion(
                unresolvable.getGroupId(), unresolvable.getArtifactId(), unresolvable.getVersion());
    }
}
