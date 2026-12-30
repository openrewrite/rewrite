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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.config.RecipeIntrospectionException;
import org.openrewrite.internal.RecipeLoader;
import org.openrewrite.javascript.internal.NodeDependencyEdit;
import org.openrewrite.javascript.internal.NodeDependencyEdits;
import org.openrewrite.javascript.table.NodeDependencyEditsDeclined;
import org.openrewrite.javascript.table.NodeDependencyProtocolsSkipped;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.util.Collections.emptyMap;

@EqualsAndHashCode(callSuper = false)
@Value
public class EditDependenciesTogether extends ScanningRecipe<EditDependenciesTogether.Accumulator> {

    // the only classes an entry of `edits` can name
    private static final Map<String, Class<? extends Recipe>> SUPPORTED = new LinkedHashMap<>();

    static {
        SUPPORTED.put(AddDependency.class.getName(), AddDependency.class);
        SUPPORTED.put(ChangeDependency.class.getName(), ChangeDependency.class);
        SUPPORTED.put(RemoveDependency.class.getName(), RemoveDependency.class);
        SUPPORTED.put(UpgradeDependencyVersion.class.getName(), UpgradeDependencyVersion.class);
        SUPPORTED.put(UpgradeDependencyVersions.class.getName(), UpgradeDependencyVersions.class);
    }

    transient NodeLockRegenerationFailures lockRegenerationFailures = new NodeLockRegenerationFailures(this);
    transient NodeDependencyEditsDeclined editsDeclined = new NodeDependencyEditsDeclined(this);
    transient NodeDependencyProtocolsSkipped protocolsSkipped = new NodeDependencyProtocolsSkipped(this);

    @Option(displayName = "Edits",
            description = "The dependency recipes to apply as one edit, each as the `recipe`'s fully qualified name " +
                    "and its `options`. Supports `AddDependency`, `ChangeDependency`, `RemoveDependency`, " +
                    "`UpgradeDependencyVersion` and `UpgradeDependencyVersions` of `org.openrewrite.javascript`. " +
                    "Conditions among a recipe's own options apply to that recipe only, except `unlessImporting` " +
                    "of `RemoveDependency`, which is not supported. No two may edit the same package, and a glob " +
                    "pattern counts as every package it matches.",
            example = "[{\"recipe\": \"org.openrewrite.javascript.RemoveDependency\", " +
                    "\"options\": {\"packageName\": \"@angular/http\"}}]")
    List<Map<String, Object>> edits;

    @Option(displayName = "Reconcile npm peer dependencies",
            description = "Recover from stale npm lock peer conflicts only when the complete edited manifest " +
                    "resolves without a lock. The rebuilt lock must pass a subsequent plain install validation. " +
                    "Applies to the whole edit, so an entry of `edits` may repeat this value but not contradict it. " +
                    "Defaults to false; genuine peer conflicts leave the dependency edits unapplied.",
            required = false)
    @Nullable Boolean reconcileNpmPeerDependencies;

    @Option(displayName = "Only if declaring",
            description = "Edit only a `package.json` that itself declares, in any scope, a package matching one of " +
                    "these glob patterns. Declarations are read as they stand before the recipes in a cycle edit " +
                    "them. Applies to every entry of `edits`, besides the entry's own conditions. Leave unset to " +
                    "edit every `package.json`.",
            example = "@angular/core",
            required = false)
    @Nullable List<String> onlyIfDeclaring;

    @Override
    public String getDisplayName() {
        return "Edit npm dependencies together";
    }

    @Override
    public String getDescription() {
        return "Applies several npm dependency recipes as one edit of each `package.json` and regenerates the lock " +
                "file once, natively, without executing the package manager. When the package manager rejects the " +
                "result, or one of the recipes cannot make its edit, none of the edits are made. A catalog entry " +
                "shared by several `package.json` files can still change for one whose own edits were not made, " +
                "when the edits of another are. A recipe with nothing to edit in a `package.json` does not keep " +
                "the others from editing it. Not safe to use as a precondition: consults the package registry over " +
                "the network and publishes per-project state shared with other dependency recipes.";
    }

    public static final class Accumulator {
        final NodeDependencyEdits edits;
        final List<NodeDependencyEdit> recipes;

        Accumulator(NodeDependencyEdits edits, List<NodeDependencyEdit> recipes) {
            this.edits = edits;
            this.recipes = recipes;
        }
    }

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        // null when instantiated without options, as when a host describes the recipe
        //noinspection ConstantValue
        return edits == null ? validated : validated.and(load(new ArrayList<>()));
    }

    /**
     * Instantiates the recipes {@link #edits} describes into {@code loaded}; invalid when they cannot be one edit.
     */
    private Validated<Object> load(List<NodeDependencyEdit> loaded) {
        Validated<Object> validated = Validated.test("edits", "Must contain at least one dependency recipe.",
                edits, e -> !edits.isEmpty());
        // options arrive unconverted from JSON or YAML, so an element may be anything
        List<?> entries = edits;
        for (Object entry : entries) {
            Object name = entry instanceof Map ? ((Map<?, ?>) entry).get("recipe") : null;
            Object options = entry instanceof Map ? ((Map<?, ?>) entry).get("options") : null;
            if (!(name instanceof String) || options != null && !(options instanceof Map)) {
                validated = validated.and(Validated.invalid("edits", entry,
                        "Each entry must have a `recipe` name and a map of `options`."));
                continue;
            }
            Class<? extends Recipe> type = SUPPORTED.get(name);
            if (type == null) {
                validated = validated.and(Validated.invalid("edits", entry, "`" + name + "` cannot be edited " +
                        "together with other dependencies. Supported are " + String.join(", ", SUPPORTED.keySet()) +
                        "."));
                continue;
            }
            try {
                //noinspection unchecked
                Recipe recipe = new RecipeLoader(type.getClassLoader()).load(type,
                        options == null ? emptyMap() : (Map<String, Object>) options);
                validated = validated.and(recipe.validate());
                NodeDependencyEdit edit = (NodeDependencyEdit) recipe;
                loaded.add(edit);
                String unsupported = edit.unsupportedTogether();
                if (unsupported != null) {
                    validated = validated.and(Validated.invalid("edits", entry, "`" + name + "` cannot be edited " +
                            "together with other dependencies: " + unsupported + "."));
                }
            } catch (IllegalArgumentException | RecipeIntrospectionException e) {
                validated = validated.and(Validated.invalid("edits", entry,
                        "The options of `" + name + "` cannot be read: " + e.getMessage(), e));
            }
        }
        if (validated.isInvalid()) {
            return validated;
        }
        for (int i = 0; i < loaded.size(); i++) {
            Boolean reconciles = loaded.get(i).reconcilesNpmPeerDependencies();
            if (reconciles != null && reconciles != Boolean.TRUE.equals(reconcileNpmPeerDependencies)) {
                validated = validated.and(Validated.invalid("edits", reconciles, "`reconcileNpmPeerDependencies` " +
                        "applies to the whole edit, so set it on `" + getName() + "` rather than on `" +
                        loaded.get(i).getClass().getName() + "`."));
            }
            for (int j = i + 1; j < loaded.size(); j++) {
                validated = validated.and(disjoint(loaded.get(i), loaded.get(j)));
            }
        }
        return validated;
    }

    private static Validated<Object> disjoint(NodeDependencyEdit left, NodeDependencyEdit right) {
        Validated<Object> validated = Validated.none();
        for (String one : left.editedPackages()) {
            for (String other : right.editedPackages()) {
                if (UpgradeDependencyVersions.patternsOverlap(one, other)) {
                    validated = validated.and(Validated.invalid("edits", other, "`" + one + "` of `" +
                            left.getClass().getName() + "` and `" + other + "` of `" + right.getClass().getName() +
                            "` can be the same package, which only one of the edits may touch."));
                }
            }
        }
        return validated;
    }

    @Override
    public boolean causesAnotherCycle() {
        return NodeDependencyEdits.deferredThisCycle();
    }

    @Override
    public void onComplete(ExecutionContext ctx) {
        NodeDependencyEdits.reportUnresolvedDeferrals(ctx);
    }

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        List<NodeDependencyEdit> loaded = new ArrayList<>();
        Validated<Object> validated = super.validate();
        if (validated.isValid()) {
            validated = load(loaded);
        }
        if (validated.isInvalid()) {
            throw new ValidationException(validated);
        }
        return new Accumulator(new NodeDependencyEdits(
                NodeDependencyEdits.rowsOfEachPackage(lockRegenerationFailures, editsDeclined),
                Boolean.TRUE.equals(reconcileNpmPeerDependencies)), loaded);
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public Tree preVisit(Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                if (tree instanceof SourceFile) {
                    acc.edits.scan((SourceFile) tree);
                }
                return tree;
            }
        };
    }

    @Override
    public Collection<? extends SourceFile> generate(Accumulator acc, ExecutionContext ctx) {
        return acc.edits.decideAll(ctx, (decision, c) -> decide(acc, decision, c));
    }

    private void decide(Accumulator acc, NodeDependencyEdits.Decision decision, ExecutionContext ctx) {
        if (!decision.declaresAMatch(onlyIfDeclaring)) {
            return;
        }
        for (NodeDependencyEdit recipe : acc.recipes) {
            recipe.decide(decision, ctx);
        }
        decision.editAllOrNothing();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return acc.edits.visitor((decision, ctx) -> decide(acc, decision, ctx));
    }
}
