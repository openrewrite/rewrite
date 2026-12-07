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

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.javascript.internal.NodeDependencyEdits;
import org.openrewrite.javascript.internal.PackageJsonHelper;
import org.openrewrite.javascript.marker.NodeResolutionResult;
import org.openrewrite.javascript.table.NodeDependencyEditsDeclined;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;
import org.openrewrite.json.tree.Json;

import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

@EqualsAndHashCode(callSuper = false)
@Value
public class RegenerateLockFiles extends ScanningRecipe<RegenerateLockFiles.Accumulator> {

    transient NodeLockRegenerationFailures lockRegenerationFailures = new NodeLockRegenerationFailures(this);
    transient NodeDependencyEditsDeclined editsDeclined = new NodeDependencyEditsDeclined(this);

    @Option(displayName = "Prefer the Yarn Classic workspace root",
            description = "Regenerate the root lock for workspace members explicitly listed with a leading ./, " +
                          "even when Yarn run inside the member would use its own lock.",
            required = false)
    @Nullable Boolean preferYarnClassicWorkspaceRoot;

    public RegenerateLockFiles() {
        this(null);
    }

    @JsonCreator
    public RegenerateLockFiles(@JsonProperty("preferYarnClassicWorkspaceRoot") @Nullable Boolean preferYarnClassicWorkspaceRoot) {
        this.preferYarnClassicWorkspaceRoot = preferYarnClassicWorkspaceRoot;
    }

    @Override
    public String getDisplayName() {
        return "Regenerate npm lock files";
    }

    @Override
    public String getDescription() {
        return "Regenerate the lock file of each `package.json` whose dependencies or `engines` an earlier recipe " +
                "changed without regenerating it, natively and without executing the package manager. A " +
                "`package.json` counts as changed when its dependency maps or `engines` differ from those its " +
                "`NodeResolutionResult` marker records. Run it after recipes that edit `package.json` directly. A " +
                "lock that cannot be regenerated is left as it is, with a warning and a row in the lock regeneration " +
                "failures table. Not safe to use as a precondition: consults the package registry over the network " +
                "and publishes per-project state shared with other dependency recipes.";
    }

    // a manifest changed after its lock was visited is regenerated in the next cycle, whose scan reads it as changed
    @Override
    public boolean causesAnotherCycle() {
        return NodeDependencyEdits.deferredThisCycle() || NodeDependencyEdits.staleThisCycle();
    }

    @Override
    public void onComplete(ExecutionContext ctx) {
        NodeDependencyEdits.reportUnresolvedDeferrals(ctx);
    }

    public static final class Accumulator {
        final NodeDependencyEdits edits;

        final Map<Path, Map<String, Map<String, String>>> locked = new HashMap<>();

        Accumulator(NodeDependencyEdits edits) {
            this.edits = edits;
        }
    }

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator(new NodeDependencyEdits(
                NodeDependencyEdits.rows(lockRegenerationFailures, editsDeclined, null))
                .preferYarnClassicWorkspaceRoot(Boolean.TRUE.equals(preferYarnClassicWorkspaceRoot))
                .warningOnFailedRegeneration(
                        "lock regeneration failed; the lock still holds the previous dependencies"));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public Tree preVisit(Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                NodeDependencyEdits.keepMarkersOfStaleLocks(getCursor());
                if (tree instanceof SourceFile) {
                    SourceFile sf = (SourceFile) tree;
                    acc.edits.scan(sf);
                    NodeResolutionResult marker = sf.getMarkers().findFirst(NodeResolutionResult.class).orElse(null);
                    if (sf instanceof Json.Document && marker != null) {
                        acc.locked.put(sf.getSourcePath(), PackageJsonHelper.lockedFields(marker));
                    }
                }
                return tree;
            }
        };
    }

    @Override
    public Collection<? extends SourceFile> generate(Accumulator acc, ExecutionContext ctx) {
        return acc.edits.decideAll(ctx, (decision, c) -> decide(acc, decision));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return acc.edits.visitor((decision, c) -> decide(acc, decision));
    }

    // the manifest is left as it is; refreshing its marker is the edit the engine regenerates the lock for
    private static void decide(Accumulator acc, NodeDependencyEdits.Decision decision) {
        Map<String, Map<String, String>> locked = acc.locked.get(decision.getPath());
        if (locked != null && !locked.equals(PackageJsonHelper.lockedFields(decision.getManifest()))) {
            decision.editManifest(doc -> (Json.Document) PackageJsonHelper.refreshMarker(doc));
        }
    }
}
