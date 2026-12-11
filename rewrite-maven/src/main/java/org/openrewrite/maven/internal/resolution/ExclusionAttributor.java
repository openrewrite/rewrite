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
import org.openrewrite.maven.internal.resolution.DependencyGraphMapper.Node;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/**
 * Fills in {@code effectiveExclusions}, the dependencies that exclusions removed. It walks each scope's tree and
 * gathers the exclusions along the path from the root. A removed dependency is reported on the highest ancestor that
 * declares the matching exclusion. As in Maven, an exclusion matches a name exactly or with {@code *}.
 */
final class ExclusionAttributor {

    private final Function<GroupArtifactVersion, List<GroupArtifact>> declaredDepsForGav;

    ExclusionAttributor(Function<GroupArtifactVersion, List<GroupArtifact>> declaredDepsForGav) {
        this.declaredDepsForGav = declaredDepsForGav;
    }

    void attribute(List<Node> roots) {
        for (Node root : roots) {
            visit(root, Collections.emptyList());
        }
    }

    // ancestors runs from the root down to the node's parent.
    private void visit(Node node, List<Node> ancestors) {
        // This node's exclusions plus every ancestor's, nearest first. They decide which of its dependencies were
        // removed.
        List<GroupArtifact> accumulated = new ArrayList<>(node.ownExclusions);
        for (int i = ancestors.size() - 1; i >= 0; i--) {
            accumulated.addAll(ancestors.get(i).ownExclusions);
        }

        if (!accumulated.isEmpty()) {
            for (GroupArtifact declared : declaredDepsForGav.apply(node.gav)) {
                GroupArtifact matched = firstMatch(accumulated, declared.getGroupId(), declared.getArtifactId());
                if (matched != null) {
                    attributionTarget(node, ancestors, matched).effectiveExclusions.add(declared);
                }
            }
        }

        List<Node> childAncestors = new ArrayList<>(ancestors);
        childAncestors.add(node);
        for (Node child : node.children) {
            visit(child, childAncestors);
        }
    }

    // Walks up from the node while each ancestor declares the exclusion itself. Returns the highest one reached, or the
    // node.
    private static Node attributionTarget(Node node, List<Node> ancestors, GroupArtifact exclusion) {
        Node declaredOn = node;
        for (int i = ancestors.size() - 1; i >= 0; i--) {
            Node ancestor = ancestors.get(i);
            if (ancestor.requestedExclusions.contains(exclusion)) {
                declaredOn = ancestor;
            } else {
                break;
            }
        }
        return declaredOn;
    }

    private static @Nullable GroupArtifact firstMatch(List<GroupArtifact> exclusions, String groupId, String artifactId) {
        for (GroupArtifact exclusion : exclusions) {
            if (matches(exclusion.getGroupId(), groupId) && matches(exclusion.getArtifactId(), artifactId)) {
                return exclusion;
            }
        }
        return null;
    }

    private static boolean matches(String pattern, String value) {
        return "*".equals(pattern) || pattern.equals(value);
    }
}
