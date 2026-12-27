/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.javascript;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.Recipe;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static java.util.Collections.singletonList;

/**
 * The entries of packages the lock no longer holds leave pnpm-workspace.yaml's {@code minimumReleaseAgeExclude},
 * {@code trustPolicyExclude} and undecided {@code allowBuilds} with the edit, as pnpm wrote the file beside the lock in
 * {@code lock/workspace-manifest/pnpm}.
 */
class PrunedWorkspaceManifestTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        // the npm recipes cache parsed catalogs behind soft references, and parse them again once collected; and they
        // keep a lock's verdict for the next cycle when the edits it installs are visited first
        spec.recipeQualityValidation(RecipeQualityValidation.builder().lightweightAccumulators(false)
          .executionContextUnchanged(false).build());
    }

    @Test
    void prunedByTheUpdateThatResolves() {
        CatalogRecording recording = new CatalogRecording("workspace-manifest", "pnpm", "pruned-lists-update-pnpm11");
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("ms", null, "2.1.3")).executionContext(recording.ctx()),
          recording.sources()
        );
        recording.assertEveryVisitOrder(new UpgradeDependencyVersion("ms", null, "2.1.3"));
    }

    @Test
    void prunedByEachOfTwoUpdates() {
        CatalogRecording recording = new CatalogRecording("workspace-manifest", "pnpm",
          "pruned-lists-two-updates-pnpm11");
        Recipe ms = new UpgradeDependencyVersion("ms", null, "2.1.3");
        Recipe wrappy = new UpgradeDependencyVersion("wrappy", null, "1.0.2");
        rewriteRun(
          spec -> spec.recipes(ms, wrappy).executionContext(recording.ctx()),
          recording.sources()
        );
        recording.assertEveryVisitOrder(ms, wrappy);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pruned-lists-catalog-add-pnpm11", "pruned-lists-catalog-add-blank-lines-pnpm11"})
    void prunedBesideTheCatalogEntryTheEditAdds(String scenario) {
        CatalogRecording recording = new CatalogRecording("workspace-manifest", "pnpm", scenario);
        Recipe add = new AddDependency("is-number", "7.0.0", null, singletonList("wrappy"));
        rewriteRun(
          spec -> spec.recipe(add).executionContext(recording.ctx()),
          recording.sources()
        );
        recording.assertEveryVisitOrder(add);
    }

    @Test
    void theEntryTheFirstEditDropsIsGoneForTheSecond() {
        CatalogRecording recording = new CatalogRecording("workspace-manifest", "pnpm",
          "pruned-lists-failing-add-pnpm11");
        recording.assertEveryVisitOrderFails("is-number@7.0.0 was published at",
          new UpgradeDependencyVersion("ms", null, "2.1.3"),
          new AddDependency("is-number", "7.0.0", null, singletonList("wrappy")));
    }

    @Test
    void keptByTheRemovalThatDoesNotResolve() {
        CatalogRecording recording = new CatalogRecording("workspace-manifest", "pnpm", "pruned-lists-remove-pnpm11");
        rewriteRun(
          spec -> spec.recipe(new RemoveDependency("wrappy", null)).executionContext(recording.ctx()),
          recording.sources()
        );
        recording.assertEveryVisitOrder(new RemoveDependency("wrappy", null));
    }
}
