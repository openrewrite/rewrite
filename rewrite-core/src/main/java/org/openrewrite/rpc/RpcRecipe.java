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
package org.openrewrite.rpc;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.config.OptionDescriptor;
import org.openrewrite.config.RecipeDescriptor;
import org.openrewrite.config.RecipeExample;
import org.openrewrite.rpc.internal.FindTreesOfType;
import org.openrewrite.rpc.request.PrepareRecipeResponse;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;


@RequiredArgsConstructor
public class RpcRecipe extends ScanningRecipe<Integer> {
    @Getter
    private final transient RewriteRpc rpc;

    private transient @Nullable List<Recipe> recipeList;

    /**
     * The ID that the remote is using to refer to this recipe.
     */
    private final String remoteId;

    private final RecipeDescriptor descriptor;

    @Getter
    private final String editVisitor;

    /**
     * Composite of all editPreconditions resolved during PrepareRecipe.
     */
    @Getter
    private final @Nullable TreeVisitor<?, ExecutionContext> editPreconditionVisitor;

    @Getter
    private final @Nullable String scanVisitor;

    @Getter
    private final @Nullable TreeVisitor<?, ExecutionContext> scanPreconditionVisitor;

    /**
     * The prepared child recipe responses returned by the server as part of the whole-tree
     * prepare response. {@link #getRecipeList()} builds the children locally from these. Every
     * RPC server populates this (an empty list for a leaf), so it is effectively required.
     */
    private final @Nullable List<PrepareRecipeResponse> childResponses;

    private final boolean causesAnotherCycle;

    private final @Nullable List<PrepareRecipeResponse.OptionValidation> validations;

    @Override
    public String getName() {
        return descriptor.getName();
    }

    /**
     * The failures the remote reported for this node's options. The inherited reflective check sees
     * only this class's own RPC plumbing, so it would answer "valid" for options it never saw.
     */
    @Override
    public Validated<Object> validate() {
        return toValidated(descriptor, validations);
    }

    static Validated<Object> toValidated(RecipeDescriptor descriptor,
                                         @Nullable List<PrepareRecipeResponse.OptionValidation> validations) {
        Validated<Object> validated = Validated.none();
        if (validations == null) {
            return validated;
        }
        for (PrepareRecipeResponse.OptionValidation validation : validations) {
            OptionDescriptor option = null;
            for (OptionDescriptor candidate : descriptor.getOptions()) {
                if (candidate.getName().equals(validation.getOption())) {
                    option = candidate;
                    break;
                }
            }
            // Qualified the way Recipe#validate() qualifies its own reflective findings, so one
            // failure in a tree of recipes still says which recipe is misconfigured.
            String property = descriptor.getName() + '.' + validation.getOption();
            if (option != null && option.isRequired() && option.getValue() == null) {
                validated = validated.and(Validated.missing(property, null, validation.getMessage()));
            } else {
                // The display value, so a rejected secret is not rendered into the failure message
                // and from there into whatever a host logs.
                validated = validated.and(Validated.invalid(property,
                        option == null ? null : option.getDisplayValue(), validation.getMessage()));
            }
        }
        return validated;
    }

    @Override
    public String getDisplayName() {
        return descriptor.getDisplayName();
    }

    @Override
    public String getInstanceName() {
        // Not every peer sends an instance name (Python doesn't)
        //noinspection ConstantValue
        return descriptor.getInstanceName() != null ? descriptor.getInstanceName() : super.getInstanceName();
    }

    @Override
    public String getDescription() {
        return descriptor.getDescription();
    }

    @Override
    public Set<String> getTags() {
        return descriptor.getTags();
    }

    @Override
    public @Nullable Duration getEstimatedEffortPerOccurrence() {
        return descriptor.getEstimatedEffortPerOccurrence();
    }

    @Override
    public List<RecipeExample> getExamples() {
        return descriptor.getExamples();
    }

    @Override
    public List<Contributor> getContributors() {
        // This is deprecated in RecipeDescriptor
        return emptyList();
    }

    @Override
    public List<Maintainer> getMaintainers() {
        return descriptor.getMaintainers();
    }

    @Override
    public boolean causesAnotherCycle() {
        return causesAnotherCycle;
    }

    @Override
    public Integer getInitialValue(ExecutionContext ctx) {
        return 0;
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Integer acc) {
        return scanVisitor == null ? TreeVisitor.noop() : scanner(new RpcVisitor(rpc, scanVisitor));
    }

    @Override
    public Collection<? extends SourceFile> generate(Integer acc, ExecutionContext ctx) {
        return rpc.generate(remoteId, ctx);
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Integer acc) {
        return editor(new RpcVisitor(rpc, editVisitor));
    }

    private TreeVisitor<?, ExecutionContext> scanner(RpcVisitor remote) {
        return Preconditions.check(scanPreconditionVisitor, remote);
    }

    private TreeVisitor<?, ExecutionContext> editor(RpcVisitor remote) {
        return Preconditions.check(editPreconditionVisitor, remote);
    }

    /**
     * Whether {@link #getScanner} would send {@code source} to {@link #getScanVisitor()}. A batch
     * request names the remote visitor directly, so a batch asks this to send exactly the files the
     * scanner would.
     */
    public boolean reachesScanVisitor(SourceFile source, ExecutionContext ctx, Cursor cursor) {
        return scanVisitor != null && reachesRemote(this::scanner, scanVisitor, source, ctx, cursor);
    }

    /**
     * Whether {@link #getVisitor()} would send {@code source} to {@link #getEditVisitor()}.
     */
    public boolean reachesEditVisitor(SourceFile source, ExecutionContext ctx, Cursor cursor) {
        return reachesRemote(this::editor, editVisitor, source, ctx, cursor);
    }

    /**
     * Whether an earlier recipe's edit can change what the edit precondition decides.
     * A lone language gate only checks the file's class, which edits keep.
     */
    public boolean editPreconditionReadsContent() {
        return editPreconditionVisitor != null && !isLanguageGate(editPreconditionVisitor);
    }

    /**
     * A peer's {@link FindTreesOfType}, or an "or" of them from a peer whose visitor handles several tree types.
     */
    private static boolean isLanguageGate(TreeVisitor<?, ExecutionContext> precondition) {
        return precondition instanceof FindTreesOfType ||
               precondition instanceof Preconditions.Or &&
               Arrays.stream(((Preconditions.Or) precondition).getVisitors()).allMatch(RpcRecipe::isLanguageGate);
    }

    /**
     * Runs {@code gate}, the method {@link #getScanner} or {@link #getVisitor} builds its visitor with,
     * around a visitor that records being reached in place of the remote call.
     */
    private boolean reachesRemote(Function<RpcVisitor, TreeVisitor<?, ExecutionContext>> gate, String visitorName,
                                  SourceFile source, ExecutionContext ctx, Cursor cursor) {
        boolean[] reached = {false};
        TreeVisitor<?, ExecutionContext> gated = gate.apply(new RpcVisitor(rpc, visitorName) {
            @Override
            public Tree preVisit(Tree tree, ExecutionContext p) {
                stopAfterPreVisit();
                reached[0] = true;
                return tree;
            }
        });
        if (gated.isAcceptable(source, ctx)) {
            gated.visit(source, ctx, cursor);
        }
        return reached[0];
    }

    @Override
    public synchronized List<Recipe> getRecipeList() {
        if (recipeList == null) {
            // Every RPC server returns the whole prepared tree, so build the children locally from
            // the child responses — no individual PrepareRecipe RPC per child.
            recipeList = requireNonNull(childResponses,
                    "RPC server returned a recipe without a prepared child tree (recipeList)")
                    .stream()
                    .map(rpc::recipeFromPrepareResponse)
                    .collect(toList());
        }
        return recipeList;
    }

    @Override
    public void onComplete(ExecutionContext ctx) {
        // This will merge data tables from the remote into the local context.
        //
        // When multiple recipes ran on the same RPC peer, they will all have been
        // adding to the same ExecutionContext instance on that peer, and so really
        // a CHANGE will only be returned for the first of any recipes on that peer.
        //
        // It doesn't matter which one added data table entries, because they all share
        // the same view of the data tables.
        String id = ctx.getMessage("org.openrewrite.rpc.id");
        if (id != null) {
            rpc.getObject(id, null);
        }
    }

    @Override
    protected RecipeDescriptor createRecipeDescriptor() {
        return this.descriptor != null ? this.descriptor : super.createRecipeDescriptor();
    }

    /**
     * The options of a recipe of a remote peer live on that peer, so the peer prepares the recipe
     * again with them.
     * <p>
     * Unlike {@link Recipe#withOptions(Map)}, which sets the given options over the recipe's current ones,
     * this replaces them: an option this recipe was prepared with but that {@code options} leaves out takes
     * its default, and an empty map prepares the recipe with defaults only. {@code null} returns a copy of
     * this recipe, prepared as it is, without asking the peer.
     */
    @Override
    public Recipe withOptions(@Nullable Map<String, Object> options) {
        return options == null ? super.withOptions(null) : rpc.prepareRecipe(getName(), options);
    }
}
