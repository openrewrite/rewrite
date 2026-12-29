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
package org.openrewrite.maven.graph;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.openrewrite.semver.DependencyMatcher;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.Arrays.asList;
import static org.assertj.core.api.Assertions.assertThat;

class DependencyTreeWalkerTest {

    private static ResolvedDependency dep(String artifactId, ResolvedDependency... children) {
        return ResolvedDependency.builder()
          .gav(new ResolvedGroupArtifactVersion(null, "org.example", artifactId, "1.0", null))
          .dependencies(asList(children))
          .build();
    }

    /**
     * A chain of {@code depth} diamonds: reaching the deepest node takes {@code 2^depth} distinct
     * paths, but there are only {@code 3 * depth + 1} distinct nodes. Enumerating every path is what
     * OOMs {@code DependencyInsight} on ubiquitous transitive dependencies like jackson.
     */
    @Test
    void dedupsSharedSubtreesInsteadOfEnumeratingEveryPath() {
        int depth = 20; // 2^20 == 1,048,576 root->leaf paths

        ResolvedDependency junction = dep("junction-" + depth);
        for (int i = depth - 1; i >= 0; i--) {
            ResolvedDependency left = dep("left-" + i, junction);
            ResolvedDependency right = dep("right-" + i, junction);
            junction = dep("junction-" + i, left, right);
        }

        int expectedNodes = 3 * depth + 1;
        AtomicInteger visits = new AtomicInteger();
        DependencyTreeWalker.walk(junction, null, (matched, path) -> {
            if (visits.incrementAndGet() > 10_000) {
                throw new AssertionError("walker enumerated paths instead of deduping shared subtrees");
            }
        });

        assertThat(visits.get()).isEqualTo(expectedNodes);
    }

    @Test
    void terminatesOnCycles() {
        List<ResolvedDependency> aChildren = new ArrayList<>();
        ResolvedDependency a = ResolvedDependency.builder()
          .gav(new ResolvedGroupArtifactVersion(null, "org.example", "a", "1.0", null))
          .dependencies(aChildren)
          .build();
        aChildren.add(dep("b", a)); // a -> b -> a cycle

        List<String> visited = new ArrayList<>();
        DependencyTreeWalker.walk(a, null, (matched, path) -> visited.add(matched.getArtifactId()));

        assertThat(visited).containsExactlyInAnyOrder("a", "b");
    }

    @Test
    void reportsDirectDependencyAsLastPathElement() {
        ResolvedDependency leaf = dep("leaf");
        ResolvedDependency root = dep("root", dep("middle", leaf));

        DependencyTreeWalker.walk(root, null, (matched, path) -> {
            if ("leaf".equals(matched.getArtifactId())) {
                assertThat(path.getFirst().getArtifactId()).isEqualTo("leaf");
                assertThat(path.getLast().getArtifactId()).isEqualTo("root");
            }
        });
    }

    @Nested
    class Describe {
        private final DependencyTreeWalker.Matches<String> matches = new DependencyTreeWalker.Matches<>();

        private String describe(String artifactPattern, ResolvedDependency... roots) {
            for (ResolvedDependency root : roots) {
                matches.collect("compile", root, new DependencyMatcher("org.example", artifactPattern, null), null);
            }
            return matches.describe(matches.byDirectDependency().keySet());
        }

        @Test
        void eachMatchIsOnItsShortestPathOnce() {
            ResolvedDependency match = dep("match-b");
            ResolvedDependency other = dep("match-a", match);
            // Depth-first, "far" reaches match-b before "near" does
            ResolvedDependency root = dep("root", dep("far", dep("farther", match)), dep("near", match, other), dep("unrelated"));

            assertThat(describe("match-*", root)).isEqualTo(
              """
                - `org.example:root:1.0`
                  - `org.example:near:1.0`
                    - **`org.example:match-a:1.0`**
                    - **`org.example:match-b:1.0`**""");
        }

        @Test
        void matchOnTheWayToAnotherMatch() {
            assertThat(describe("match-*", dep("match-root", dep("middle", dep("match-leaf"))))).isEqualTo(
              """
                - **`org.example:match-root:1.0`**
                  - `org.example:middle:1.0`
                    - **`org.example:match-leaf:1.0`**""");
        }

        @Test
        void onlyTheDirectDependencyMatches() {
            assertThat(describe("root", dep("root", dep("leaf")))).isEqualTo("`org.example:root:1.0`");
        }

        @Test
        void severalDirectDependencies() {
            assertThat(describe("match", dep("b", dep("match")), dep("match"), dep("a", dep("match")), dep("c"))).isEqualTo(
              """
                - `org.example:a:1.0`
                  - **`org.example:match:1.0`**
                - `org.example:b:1.0`
                  - **`org.example:match:1.0`**
                - **`org.example:match:1.0`**""");
        }

        @Test
        void directDependencyThatBringsInMoreInOneScopeThanAnother() {
            matches.collect("compile", dep("root", dep("match-a")), new DependencyMatcher("org.example", "match-*", null), null);
            matches.collect("runtime", dep("root", dep("match-a"), dep("match-b")), new DependencyMatcher("org.example", "match-*", null), null);

            assertThat(matches.describe(matches.byDirectDependency().keySet())).isEqualTo(
              """
                - `org.example:root:1.0`
                  - **`org.example:match-a:1.0`**
                  - **`org.example:match-b:1.0`**""");
        }

        @Test
        void cycleBackToTheDirectDependency() {
            List<ResolvedDependency> children = new ArrayList<>();
            ResolvedDependency root = ResolvedDependency.builder()
              .gav(new ResolvedGroupArtifactVersion(null, "org.example", "root", "1.0", null))
              .dependencies(children)
              .build();
            children.add(dep("match", root));

            assertThat(describe("*", root)).isEqualTo(
              """
                - **`org.example:root:1.0`**
                  - **`org.example:match:1.0`**""");
        }
    }
}
