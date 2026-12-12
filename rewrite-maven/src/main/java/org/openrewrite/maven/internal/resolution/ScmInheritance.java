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

import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.maven.tree.Scm;

import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Builds the effective {@code <scm>} of a pom from what it and its parent poms declare, as
 * {@link ResolvedPom#getScm()} describes it. This is not Maven's own inheritance, which appends the child's
 * artifactId to an inherited value, so it reads the parsed {@link Pom}s rather than Maven's effective model.
 */
final class ScmInheritance {

    private ScmInheritance() {
    }

    /**
     * @param lineage     The pom and its parent poms, nearest first.
     * @param interpolate Fills in the placeholders of a value, as seen from the first pom of the lineage. It is
     *                    never given null.
     * @return The effective {@code <scm>}, or null when no pom of the lineage declares one.
     */
    static @Nullable Scm effectiveScm(List<Pom> lineage, UnaryOperator<@Nullable String> interpolate) {
        Scm scm = null;
        for (int i = 0; i < lineage.size(); i++) {
            Pom pom = lineage.get(i);
            Scm incoming = pom.getScm();
            if (incoming == null) {
                continue;
            }
            // The nearest pom to declare a value wins, so a value already set by a descendant is kept. The first
            // ancestor to say where the repository is, rather than only its tag, is the one it is inherited from.
            Scm nearer = scm == null ? new Scm(null, null, null, null) : scm;
            GroupArtifactVersion inheritedFrom = nearer.getInheritedFrom();
            if (inheritedFrom == null && i > 0 && (
                    nearer.getConnection() == null && incoming.getConnection() != null ||
                    nearer.getDeveloperConnection() == null && incoming.getDeveloperConnection() != null ||
                    nearer.getUrl() == null && incoming.getUrl() != null)) {
                inheritedFrom = new GroupArtifactVersion(pom.getGroupId(), pom.getArtifactId(), pom.getVersion());
            }
            scm = new Scm(
                    nearer.getConnection() == null ? incoming.getConnection() : nearer.getConnection(),
                    nearer.getDeveloperConnection() == null ? incoming.getDeveloperConnection() : nearer.getDeveloperConnection(),
                    nearer.getUrl() == null ? incoming.getUrl() : nearer.getUrl(),
                    nearer.getTag() == null ? incoming.getTag() : nearer.getTag(),
                    inheritedFrom);
        }
        if (scm == null) {
            return null;
        }
        // Only against the whole lineage's properties can the placeholders be filled in
        GroupArtifactVersion inheritedFrom = scm.getInheritedFrom();
        if (inheritedFrom != null) {
            inheritedFrom = new GroupArtifactVersion(value(inheritedFrom.getGroupId(), interpolate),
                    inheritedFrom.getArtifactId(), value(inheritedFrom.getVersion(), interpolate));
        }
        return new Scm(value(scm.getConnection(), interpolate), value(scm.getDeveloperConnection(), interpolate),
                value(scm.getUrl(), interpolate), value(scm.getTag(), interpolate), inheritedFrom);
    }

    private static @Nullable String value(@Nullable String value, UnaryOperator<@Nullable String> interpolate) {
        return value == null ? null : interpolate.apply(value);
    }
}
