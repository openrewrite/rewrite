/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.scheduling;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import lombok.experimental.NonFinal;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.config.DeclarativeRecipe;
import org.openrewrite.config.ScannedPreconditions;
import org.openrewrite.internal.ExceptionUtils;
import org.openrewrite.internal.FindRecipeRunException;
import org.openrewrite.marker.Markup;
import org.openrewrite.internal.RecipeRunException;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.marker.*;
import org.openrewrite.quark.Quark;
import org.openrewrite.table.RecipeRunStats;
import org.openrewrite.table.SearchResults;
import org.openrewrite.table.SourcesFileErrors;
import org.openrewrite.table.SourcesFileResults;

import org.openrewrite.marker.SearchResult;
import org.openrewrite.rpc.RewriteRpc;
import org.openrewrite.rpc.DynamicDispatchRpcCodec;
import org.openrewrite.rpc.RpcRecipe;
import org.openrewrite.rpc.request.BatchVisit;
import org.openrewrite.rpc.request.BatchVisitResponse;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static java.util.Collections.*;
import static org.openrewrite.ExecutionContext.SCANNING_MUTATION_VALIDATION;
import static org.openrewrite.Recipe.PANIC;

@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
public class RecipeRunCycle<LSS extends LargeSourceSet> {

    /**
     * The root recipe that is running, which may contain a recipe list which will
     * also be iterated as part of this cycle.
     */
    Recipe recipe;

    /**
     * The current cycle in the range [1, maxCycles].
     */
    @Getter
    int cycle;

    Cursor rootCursor;
    WatchableExecutionContext ctx;
    RecipeRunStats recipeRunStats;
    SearchResults searchResults;
    SourcesFileResults sourcesFileResults;
    SourcesFileErrors errorsTable;
    BiFunction<LSS, UnaryOperator<@Nullable SourceFile>, LSS> sourceSetEditor;

    RecipeStack allRecipeStack = new RecipeStack();
    long cycleStartTime = System.nanoTime();
    AtomicBoolean thrownErrorOnTimeout = new AtomicBoolean();

    /**
     * The run timeout in nanoseconds, resolved lazily and cached. A negative value
     * means "not yet resolved". Stored as a primitive so that {@link #isTimedOut(Recipe)}
     * can compare elapsed nanos directly, avoiding a {@link Duration} allocation per call.
     */
    @NonFinal
    long runTimeoutNanos = -1;

    /**
     * Resolved lazily like {@link #runTimeoutNanos}. {@link Long#MAX_VALUE} when no
     * {@link ExecutionContext#SOURCE_FILE_TIMEOUT} is set.
     */
    @NonFinal
    long sourceFileTimeoutNanos = -1;

    Set<Recipe> madeChangesInThisCycle = newSetFromMap(new IdentityHashMap<>());

    @Getter
    @NonFinal
    boolean causesAnotherCycle;

    /// @deprecated Adding a recipe here doesn't cause another cycle, and fails in tests. A recipe that needs another
    /// cycle returns true from [Recipe#causesAnotherCycle()].
    @Deprecated
    public Set<Recipe> getMadeChangesInThisCycle() {
        return new AbstractSet<Recipe>() {
            @Override
            public Iterator<Recipe> iterator() {
                return madeChangesInThisCycle.iterator();
            }

            @Override
            public int size() {
                return madeChangesInThisCycle.size();
            }

            @Override
            public boolean add(Recipe recipe) {
                assert false : "Adding " + recipe.getName() + " to the recipes that made changes in this cycle " +
                               "doesn't cause another cycle. A recipe that needs another cycle returns true from " +
                               "Recipe#causesAnotherCycle().";
                return madeChangesInThisCycle.add(recipe);
            }
        };
    }

    /**
     * Scanning recipes whose accumulator is incomplete because a scan was abandoned at the source file timeout.
     */
    Set<Recipe> incompleteScans = newSetFromMap(new IdentityHashMap<>());

    public int getRecipePosition() {
        return allRecipeStack.getRecipePosition();
    }

    /**
     * The recipe currently scanning, generating, or editing in this cycle, or {@code null} when no single recipe is responsible.
     */
    @Incubating(since = "8.94.0")
    public @Nullable Recipe getCurrentRecipe() {
        return allRecipeStack.getCurrentRecipe();
    }

    /**
     * Do some of a recipe's work before its turn, such as working out an edit. Meanwhile {@link #getCurrentRecipe()} and
     * {@link #getRecipePosition()} answer for that recipe.
     */
    @Incubating(since = "8.151.0")
    public <T> T attributedTo(Recipe recipe, int position, Supplier<T> work) {
        return allRecipeStack.attributedTo(recipe, position, work);
    }

    /**
     * Which files the YAML preconditions above a recipe apply to. Recipes are those that {@link #getCurrentRecipe()}
     * returned in this cycle.
     */
    @Incubating(since = "8.146.0")
    public ScannedPreconditions getPreconditions() {
        if (preconditions == null) {
            preconditions = new ScannedPreconditions(rootCursor, ctx);
        }
        return preconditions;
    }

    @NonFinal
    @Nullable
    ScannedPreconditions preconditions;

    /**
     * The source files as they were when this cycle began.
     */
    @NonFinal
    @Nullable
    LSS sourceSet;

    /**
     * Reads another source file, as it was when this cycle began, whichever files have been visited since. Reading can
     * be slow, so only ask for a file that is needed.
     *
     * @param sourcePath The path the source file had when this cycle began.
     * @return The source file, or null if there was none at that path, or this isn't part of a recipe run.
     */
    @Incubating(since = "8.151.0")
    public @Nullable SourceFile getSourceFile(Path sourcePath) {
        return sourceSet == null ? null : sourceSet.getSourceFile(sourcePath);
    }

    /**
     * Whether the elapsed time for this cycle has exceeded the run timeout, firing the
     * timeout callbacks (at most once) if so. The run timeout is fixed for the duration of a
     * cycle, so it is resolved from the {@link ExecutionContext} lazily on first access and
     * cached to avoid a message lookup for every recipe and source file. Resolved lazily
     * (rather than in a field initializer) because {@code ctx} is not yet assigned when field
     * initializers run.
     */
    private boolean isTimedOut(Recipe recipe) {
        if (runTimeoutNanos < 0) {
            runTimeoutNanos = ctx.getMessage(ExecutionContext.RUN_TIMEOUT, Duration.ofMinutes(4)).toNanos();
        }
        if (System.nanoTime() - cycleStartTime > runTimeoutNanos) {
            if (thrownErrorOnTimeout.compareAndSet(false, true)) {
                RecipeTimeoutException t = new RecipeTimeoutException(recipe);
                try {
                    ctx.getOnError().accept(t);
                } finally {
                    ctx.getOnTimeout().accept(t, ctx);
                }
            }
            return true;
        }
        return false;
    }

    private void runScan(Recipe recipe, SourceFile source, Callable<SourceFile> scan) throws Exception {
        SourceFileDeadline deadline = startSourceFileDeadline(recipe, source);
        if (deadline == null) {
            recipeRunStats.recordScan(recipe, scan);
            return;
        }
        try (SourceFileDeadline ignored = deadline) {
            recipeRunStats.recordScan(recipe, scan);
            deadline.throwIfAbandoned();
        } finally {
            if (deadline.isAbandoned()) {
                incompleteScans.add(recipe);
            }
        }
    }

    private @Nullable SourceFile runEdit(Recipe recipe, SourceFile source, Callable<SourceFile> edit) throws Exception {
        SourceFileDeadline deadline = startSourceFileDeadline(recipe, source);
        if (deadline == null) {
            return recipeRunStats.recordEdit(recipe, edit);
        }
        try (SourceFileDeadline ignored = deadline) {
            SourceFile after = recipeRunStats.recordEdit(recipe, edit);
            // A recipe that swallowed the timeout may have returned a half-finished edit
            deadline.throwIfAbandoned();
            return after;
        }
    }

    private @Nullable SourceFileDeadline startSourceFileDeadline(Recipe recipe, SourceFile sourceFile) {
        if (sourceFileTimeoutNanos < 0) {
            Duration timeout = ctx.getMessage(ExecutionContext.SOURCE_FILE_TIMEOUT);
            sourceFileTimeoutNanos = timeout == null ? Long.MAX_VALUE : Math.max(0, timeout.toNanos());
        }
        return sourceFileTimeoutNanos == Long.MAX_VALUE ? null :
                SourceFileDeadline.start(recipe, sourceFile, sourceFileTimeoutNanos);
    }

    public LSS scanSources(LSS sourceSet) {
        this.sourceSet = sourceSet;
        if (isScanningRequired()) {
            return sourceSetEditor.apply(sourceSet, sourceFile -> {
                BatchState scanBatch = new BatchState();
                Set<RewriteRpc> touched = newSetFromMap(new IdentityHashMap<>());
                Map<RewriteRpc, int[]> refCheckpoints = new IdentityHashMap<>();

                SourceFile result = allRecipeStack.reduce(sourceSet, recipe, ctx, (source, recipeStack) -> {
                    Recipe recipe = leaf(recipeStack);
                    if (source == null) {
                        return null;
                    }

                    SourceFile after = source;

                    if (recipe instanceof ScanningRecipe) {
                        try {
                            if (isTimedOut(recipe)) {
                                return source;
                            }

                            // Check if this is a batchable RPC scanning recipe
                            RewriteRpc currentRpc = recipe instanceof RpcRecipe ? ((RpcRecipe) recipe).getRpc() : null;
                            String scanVisitorName = recipe instanceof RpcRecipe ? ((RpcRecipe) recipe).getScanVisitor() : null;

                            if (scanVisitorName != null) {
                                captureRpc(currentRpc, touched, refCheckpoints);
                            }

                            if (currentRpc != null && scanVisitorName != null) {
                                // Flush if switching to a different RPC instance
                                if (scanBatch.rpc != null && scanBatch.rpc != currentRpc) {
                                    flushScanBatch(scanBatch, source);
                                }

                                Recipe nextRecipe = allRecipeStack.getNextRecipe();
                                RewriteRpc nextRpc = nextRecipe instanceof RpcRecipe ? ((RpcRecipe) nextRecipe).getRpc() : null;
                                @Nullable String nextScanVisitor = nextRecipe instanceof RpcRecipe ? ((RpcRecipe) nextRecipe).getScanVisitor() : null;
                                boolean isInBatch = nextRpc == currentRpc && nextScanVisitor != null || scanBatch.rpc == currentRpc;

                                if (isInBatch) {
                                    if (((RpcRecipe) recipe).reachesScanVisitor(source, ctx, rootCursor)) {
                                        scanBatch.items.add(new BatchVisit.BatchVisitItem(scanVisitorName, null));
                                        scanBatch.recipeStacks.add(recipeStack);
                                        scanBatch.rpc = currentRpc;
                                    }

                                    // If this is the last recipe in the batch, flush now
                                    if (nextRpc != currentRpc || nextScanVisitor == null) {
                                        flushScanBatch(scanBatch, source);
                                    }
                                    return source;
                                }
                            }

                            // Non-RPC or single-recipe path
                            //noinspection unchecked
                            ScanningRecipe<Object> scanningRecipe = (ScanningRecipe<Object>) recipe;
                            Object acc = scanningRecipe.getAccumulator(rootCursor, ctx);
                            runScan(recipe, source, () -> {
                                TreeVisitor<?, ExecutionContext> scanner = scanningRecipe.getScanner(acc);
                                if (scanner.isAcceptable(source, ctx)) {
                                    Tree maybeMutated = scanner.visit(source, ctx, rootCursor);
                                    if (maybeMutated != source) {
                                        recordScannerEdit(scanningRecipe, source);
                                    }
                                    assert maybeMutated == source || !ctx.getMessage(SCANNING_MUTATION_VALIDATION, false) :
                                            scanningRecipe.getName() + "'s scanner changed " + source.getSourcePath() +
                                            ", and the scanning phase discards edits. Record what the scanner finds " +
                                            "in the accumulator, and make the edits in getVisitor(acc). A scanner " +
                                            "that reuses an editing visitor opts out with " +
                                            "RecipeQualityValidation.builder().noEditsInScanningPhase(false).";
                                }
                                return source;
                            });
                        } catch (Throwable t) {
                            after = handleError(recipe, source, after, t);
                            // We don't normally consider anything the scanning phase does to be a change
                            // But this simplifies error reporting so that exceptions can all be handled the same
                            assert after != null;
                            after = addRecipesThatMadeChanges(recipeStack, after);
                        }
                    }
                    return after;
                }, sourceFile);

                // Flush any remaining scan batch
                if (scanBatch.rpc != null && result != null) {
                    flushScanBatch(scanBatch, result);
                }

                evictSourceFile(sourceFile, touched, refCheckpoints);
                return result;
            });
        }
        return sourceSet;
    }

    private void flushScanBatch(BatchState batch, SourceFile source) {
        if (batch.rpc == null || batch.items.isEmpty()) {
            batch.clear();
            return;
        }

        try {
            // Send BatchVisit — no getObject needed for scan phase
            batch.rpc.batchVisit(source, ctx, rootCursor, batch.items);
        } catch (Throwable t) {
            if (!batch.recipeStacks.isEmpty()) {
                allRecipeStack.attributedTo(soleRecipe(batch), () ->
                        handleError(leaf(batch.recipeStacks.get(0)), source, source, t));
            }
        }

        batch.clear();
    }

    /**
     * Record a peer this file touched, snapshotting its ref high-water on first sight so
     * {@link #evictSourceFile} can roll back exactly the refs this file introduced.
     */
    private static void captureRpc(@Nullable RewriteRpc rpc, Set<RewriteRpc> touched,
                                   Map<RewriteRpc, int[]> refCheckpoints) {
        if (rpc != null && touched.add(rpc)) {
            refCheckpoints.put(rpc, rpc.refCheckpoint());
        }
    }

    /**
     * Drop this source file's tree from every RPC peer that visited it, rolling each peer's
     * ref maps back to the pre-file checkpoint. Bounds RPC-server memory to ~one file at a time.
     */
    private static void evictSourceFile(@Nullable SourceFile sourceFile, Set<RewriteRpc> touched,
                                        Map<RewriteRpc, int[]> refCheckpoints) {
        if (sourceFile == null || touched.isEmpty()) {
            return;
        }
        String id = sourceFile.getId().toString();
        for (RewriteRpc rpc : touched) {
            int[] cp = refCheckpoints.get(rpc);
            rpc.evict(id, cp[0], cp[1]);
        }
    }

    public LSS generateSources(LSS sourceSet) {
        if (isScanningRequired()) {
            List<SourceFile> generatedInThisCycle = allRecipeStack.reduce(sourceSet, recipe, ctx, (acc, recipeStack) -> {
                Recipe recipe = leaf(recipeStack);
                if (recipe instanceof ScanningRecipe) {
                    assert acc != null;
                    try {
                        if (isTimedOut(recipe)) {
                            return acc;
                        }
                        //noinspection unchecked
                        ScanningRecipe<Object> scanningRecipe = (ScanningRecipe<Object>) recipe;
                        // If some sources have already been generated by prior recipes, scan them now
                        // This helps to avoid recipes having inconsistent knowledge of which files exist
                        if (!acc.isEmpty()) {
                            for (SourceFile source : acc) {
                                try {
                                    runScan(recipe, source, () -> {
                                        TreeVisitor<?, ExecutionContext> scanner = scanningRecipe.getScanner(scanningRecipe.getAccumulator(rootCursor, ctx));
                                        if (scanner.isAcceptable(source, ctx)) {
                                            scanner.visit(source, ctx, rootCursor);
                                        }
                                        return source;
                                    });
                                } catch (Throwable t) {
                                    handleError(recipe, source, source, t);
                                }
                            }
                        }
                        if (incompleteScans.contains(recipe)) {
                            return acc;
                        }
                        List<SourceFile> generated = new ArrayList<>(scanningRecipe.generate(scanningRecipe.getAccumulator(rootCursor, ctx), unmodifiableList(acc), ctx));
                        generated.replaceAll(source -> addRecipesThatMadeChanges(recipeStack, source));
                        Set<Path> seenInThisBatch = new HashSet<>();
                        generated.removeIf(source -> {
                            Path sourcePath = source.getSourcePath();
                            if (!PathUtils.isValidSourcePath(sourcePath)) {
                                sourceSet.onGenerateInvalidPath(sourcePath);
                                handleError(recipe, source, null, new IllegalStateException(
                                        "Recipe " + recipe.getName() + " generated a source file with an invalid path: " + sourcePath));
                                return true;
                            }
                            if (sourceSet.getBefore(sourcePath) != null) {
                                sourceSet.onGenerateCollision(sourcePath, true);
                                return true;
                            }
                            for (SourceFile existing : acc) {
                                if (existing.getSourcePath().equals(sourcePath)) {
                                    sourceSet.onGenerateCollision(sourcePath, false);
                                    return true;
                                }
                            }
                            if (!seenInThisBatch.add(sourcePath)) {
                                sourceSet.onGenerateCollision(sourcePath, false);
                                return true;
                            }
                            return false;
                        });
                        if (!generated.isEmpty()) {
                            acc.addAll(generated);
                            generated.forEach(source -> recordSourceFileResultAndSearchResults(null, source, recipeStack, ctx));
                            recordChange(recipeStack);
                        }
                    } catch (Throwable t) {
                        handleError(recipe, new Quark(Tree.randomId(), Paths.get("error during generation"), Markers.EMPTY, null, null), null, t);
                    }
                }
                return acc;
            }, new ArrayList<>());

            // noinspection unchecked
            return (LSS) sourceSet.generate(generatedInThisCycle);
        }
        return sourceSet;
    }

    public LSS editSources(LSS sourceSet) {
        //noinspection DataFlowIssue
        return sourceSetEditor.apply(sourceSet, sourceFile -> editSource(sourceSet, sourceFile)
        );
    }

    /**
     * Mutable state for tracking a batch of consecutive same-RPC recipes
     * that will be sent as a single BatchVisit RPC call.
     */
    private static class BatchState {
        @Nullable RewriteRpc rpc;

        final List<BatchVisit.BatchVisitItem> items = new ArrayList<>();
        final List<List<Recipe>> recipeStacks = new ArrayList<>();

        @Nullable SourceFile originalBeforeBatch;

        void clear() {
            rpc = null;
            items.clear();
            recipeStacks.clear();
            originalBeforeBatch = null;
        }
    }

    protected @Nullable SourceFile editSource(LSS sourceSet, SourceFile sourceFile) {
        recipeRunStats.recordSourceVisited(sourceFile);
        BatchState batch = new BatchState();
        Set<RewriteRpc> touched = newSetFromMap(new IdentityHashMap<>());
        Map<RewriteRpc, int[]> refCheckpoints = new IdentityHashMap<>();

        SourceFile result = allRecipeStack.reduce(sourceSet, recipe, ctx, (source, recipeStack) -> {
            Recipe recipe = leaf(recipeStack);
            if (source == null) {
                return null;
            }

            RewriteRpc currentRpc = recipe instanceof RpcRecipe ? ((RpcRecipe) recipe).getRpc() : null;
            captureRpc(currentRpc, touched, refCheckpoints);

            // Flush before a different RPC, a non-RPC recipe, or a precondition that reads the batch's edits
            if (batch.rpc != null && (batch.rpc != currentRpc || ((RpcRecipe) recipe).editPreconditionReadsContent())) {
                source = flushBatch(batch, source);
                if (source == null) {
                    return null;
                }
            }

            // Should we batch this recipe?
            // We're "in a batch" if this is an RPC recipe and either:
            //   (a) the next recipe uses the same RPC (batch continues), or
            //   (b) we're already in a batch with this RPC (batch ends here)
            Recipe nextRecipe = allRecipeStack.getNextRecipe();
            RewriteRpc nextRpc = nextRecipe instanceof RpcRecipe ? ((RpcRecipe) nextRecipe).getRpc() : null;
            boolean isInBatch = currentRpc != null && (nextRpc == currentRpc || batch.rpc == currentRpc);

            // Effectively-final copy for inner lambdas (source may have been reassigned by flush above)
            final SourceFile src = source;
            SourceFile after = src;

            try {
                if (isTimedOut(recipe)) {
                    return src;
                }

                if (ctx.getMessage(PANIC) != null) {
                    return src;
                }

                if (incompleteScans.contains(recipe)) {
                    return src;
                }

                if (isInBatch) {
                    // Batch path: accumulate visitor names instead of executing.
                    RpcRecipe rpcRecipe = (RpcRecipe) recipe;
                    if (rpcRecipe.reachesEditVisitor(src, ctx, rootCursor)) {
                        batch.items.add(new BatchVisit.BatchVisitItem(rpcRecipe.getEditVisitor(), null));
                        batch.recipeStacks.add(recipeStack);
                        if (batch.originalBeforeBatch == null) {
                            batch.originalBeforeBatch = src;
                        }
                        batch.rpc = currentRpc;
                    }

                    // If this is the last recipe in the batch, flush now
                    if (nextRpc != currentRpc) {
                        return flushBatch(batch, src);
                    }

                    return src; // Continue accumulating
                }

                // Normal (non-batched) path
                TreeVisitor<?, ExecutionContext> visitor = recipe.getVisitor();
                // set root cursor as it is required by the `ScanningRecipe#isAcceptable()`
                visitor.setCursor(rootCursor);

                after = runEdit(recipe, src, () -> {
                    if (visitor.isAcceptable(src, ctx)) {
                        // propagate shared root cursor
                        //noinspection DataFlowIssue
                        return (SourceFile) visitor.visit(src, ctx, rootCursor);
                    }
                    return src;
                });

                if (after != src) {
                    recordChange(recipeStack);
                    recordSourceFileResultAndSearchResults(src, after, recipeStack, ctx);
                    if (src.getMarkers().findFirst(Generated.class).isPresent()) {
                        // skip edits made to generated source files so that they don't show up in a diff
                        // that later fails to apply on a freshly cloned repository
                        return src;
                    }
                } else if (ctx.hasNewMessages()) {
                    // new messages count as a change, but only the writing recipe's causesAnotherCycle() applies
                    recordChange(singletonList(recipe));
                    ctx.resetHasNewMessages();
                }
            } catch (Throwable t) {
                if (isInBatch) {
                    // The recipes queued before this one run first, as they would unbatched
                    SourceFile flushed = flushBatch(batch, src);
                    if (flushed == null) {
                        return null;
                    }
                    SourceFile marked = handleError(recipe, flushed, flushed, t);
                    return marked != null && marked != flushed ?
                            addRecipesThatMadeChanges(recipeStack, marked) :
                            marked;
                }
                after = handleError(recipe, src, after, t);
            }
            if (after != null && after != src) {
                after = addRecipesThatMadeChanges(recipeStack, after);
            }
            return after;
        }, sourceFile);

        // Flush any remaining batch at end of recipe list
        if (batch.rpc != null && result != null) {
            result = flushBatch(batch, result);
        }

        // Recipe errors are handled inside the reduce, so this runs on every normal return.
        evictSourceFile(sourceFile, touched, refCheckpoints);
        return result;
    }

    private @Nullable SourceFile flushBatch(BatchState batch, SourceFile source) {
        try {
            return sendBatch(batch, source);
        } finally {
            // Emptied even when recording the results throws, so editSource's catch doesn't send the batch twice
            batch.clear();
        }
    }

    private @Nullable SourceFile sendBatch(BatchState batch, SourceFile source) {
        if (batch.rpc == null || batch.items.isEmpty()) {
            return source;
        }

        RewriteRpc rpc = batch.rpc;
        SourceFile originalBefore = batch.originalBeforeBatch != null ? batch.originalBeforeBatch : source;

        // Send BatchVisit RPC
        BatchVisitResponse response;
        try {
            response = rpc.batchVisit(originalBefore, ctx, rootCursor, batch.items);
        } catch (Throwable t) {
            return batchFailed(batch, originalBefore, source, t);
        }

        // Build attribution map: SearchResult UUID → recipe name
        Map<UUID, String> attributionMap = new HashMap<>();
        boolean anyModified = false;
        boolean deleted = false;
        @Nullable Recipe soleModifier = null;
        int modifiedCount = 0;

        for (int i = 0; i < response.getResults().size(); i++) {
            BatchVisitResponse.BatchVisitResult r = response.getResults().get(i);
            List<Recipe> recipeStack = batch.recipeStacks.get(i);
            Recipe recipe = leaf(recipeStack);

            if (r.isModified() || r.isDeleted()) {
                recordChange(recipeStack);
            } else if (r.isHasNewMessages()) {
                recordChange(singletonList(recipe));
            }

            if (r.isModified()) {
                anyModified = true;
                soleModifier = recipe;
                modifiedCount++;
            }

            if (r.isDeleted()) {
                deleted = true;
                break;
            }

            for (String searchResultId : r.getSearchResultIds()) {
                attributionMap.put(UUID.fromString(searchResultId), recipe.getName());
            }
        }

        if (deleted) {
            for (int i = 0; i < response.getResults().size(); i++) {
                BatchVisitResponse.BatchVisitResult r = response.getResults().get(i);
                if (r.isModified() || r.isDeleted()) {
                    recordSourceFileResultAndSearchResults(originalBefore, null, batch.recipeStacks.get(i), emptyList(), ctx);
                }
            }
            return null;
        }

        SourceFile fetched = source;
        if (anyModified) {
            try {
                // Markup received here is attributed in Markup.rpcReceive, which only knows the modifier when it's unique
                fetched = allRecipeStack.attributedTo(modifiedCount == 1 ? soleModifier : null, () ->
                        rpc.getObject(originalBefore.getId().toString(), DynamicDispatchRpcCodec.canonicalSourceFileType(originalBefore.getClass())));
                if (fetched == null) {
                    // A batch reports its deletions in its results, so a missing tree here is one the remote lost.
                    throw new IllegalStateException("Remote reported " + originalBefore.getSourcePath() + " as modified but no longer holds it");
                }
            } catch (Throwable t) {
                return batchFailed(batch, originalBefore, source, t);
            }
        }

        if (anyModified) {
            // Collect ALL search results from the after tree ONCE, grouped by recipe.
            // This is O(treeSize) instead of O(recipes × treeSize).
            Map<String, List<SearchResults.Row>> searchResultsByRecipe =
                    collectAllBatchSearchResults(originalBefore, fetched, attributionMap);

            for (int i = 0; i < batch.recipeStacks.size(); i++) {
                if (response.getResults().get(i).isModified()) {
                    recordBatchSourceFileResultFast(originalBefore, fetched, batch.recipeStacks.get(i),
                            searchResultsByRecipe, ctx);
                }
            }
            for (int i = 0; i < batch.recipeStacks.size(); i++) {
                if (response.getResults().get(i).isModified()) {
                    fetched = addRecipesThatMadeChanges(batch.recipeStacks.get(i), fetched);
                }
            }
        }

        return fetched;
    }

    private @Nullable SourceFile batchFailed(BatchState batch, SourceFile originalBefore, SourceFile source, Throwable t) {
        return allRecipeStack.attributedTo(soleRecipe(batch), () -> recordBatchFailure(batch, originalBefore, source, t));
    }

    /**
     * A failed batch can't tell which of its recipes failed, so only a single-recipe batch is attributed.
     */
    private static @Nullable Recipe soleRecipe(BatchState batch) {
        return batch.recipeStacks.size() == 1 ? leaf(batch.recipeStacks.get(0)) : null;
    }

    private @Nullable SourceFile recordBatchFailure(BatchState batch, SourceFile originalBefore, SourceFile source, Throwable t) {
        if (!batch.recipeStacks.isEmpty()) {
            SourceFile beforeError = source;
            if (!(t instanceof RecipeRunException)) {
                source = Markup.error(source, t);
            }
            source = handleError(leaf(batch.recipeStacks.get(0)), originalBefore, source, t);
            if (source != null && source != beforeError) {
                source = addRecipesThatMadeChanges(batch.recipeStacks.get(0), source);
            }
        }
        return source;
    }

    /**
     * Collect all new SearchResult markers from the after tree, grouped by recipe name.
     * <p>
     * Uses a single fenced print of the entire file to extract code snippets for all
     * search results at once, instead of printing each matched subtree individually.
     * For files with many search results (common in batch mode), this reduces the cost
     * from O(searchResults × subtreeSize) prints to O(1) file print.
     * <p>
     * For files with 2 or fewer new search results, falls back to per-result printing
     * to avoid the overhead of parsing the fenced output.
     */
    private Map<String, List<SearchResults.Row>> collectAllBatchSearchResults(
            @Nullable SourceFile before, @Nullable SourceFile after,
            Map<UUID, String> attributionMap) {
        if (after == null) {
            return emptyMap();
        }

        // Collect markers already present in the before tree
        Set<UUID> alreadyPresentIds;
        if (before != null) {
            alreadyPresentIds = new TreeVisitor<Tree, Set<UUID>>() {
                @Override
                public <M extends Marker> M visitMarker(Marker marker, Set<UUID> ctx) {
                    if (marker instanceof SearchResult) {
                        ctx.add(marker.getId());
                    }
                    return super.visitMarker(marker, ctx);
                }
            }.reduce(before, new HashSet<>());
        } else {
            alreadyPresentIds = emptySet();
        }

        // Collect new SearchResult UUIDs and descriptions (single traversal, no printing)
        Map<UUID, String> newSearchResultDescriptions = new LinkedHashMap<>();
        new TreeVisitor<Tree, Integer>() {
            @Override
            public <M extends Marker> M visitMarker(Marker marker, Integer p) {
                if (marker instanceof SearchResult && !alreadyPresentIds.contains(marker.getId())) {
                    SearchResult sr = (SearchResult) marker;
                    if (attributionMap.containsKey(sr.getId())) {
                        newSearchResultDescriptions.put(sr.getId(), sr.getDescription());
                    }
                }
                return super.visitMarker(marker, p);
            }
        }.visit(after, 0);

        if (newSearchResultDescriptions.isEmpty()) {
            return emptyMap();
        }

        String beforePath = (before == null) ? "" : PathUtils.separatorsToUnix(before.getSourcePath().toString());
        String afterPath = PathUtils.separatorsToUnix(after.getSourcePath().toString());
        Map<String, List<SearchResults.Row>> resultsByRecipe = new HashMap<>();

        if (newSearchResultDescriptions.size() <= 2) {
            // Few results: per-result printing is cheaper than parsing fenced output
            for (Map.Entry<UUID, String> entry : newSearchResultDescriptions.entrySet()) {
                String creator = attributionMap.get(entry.getKey());
                if (creator != null) {
                    resultsByRecipe.computeIfAbsent(creator, k -> new ArrayList<>())
                            .add(new SearchResults.Row(beforePath, afterPath, "", entry.getValue(), creator));
                }
            }
        } else {
            // Many results: single fenced print, then extract snippets by UUID
            String fenced = after.printAll(new PrintOutputCapture<>(0, PrintOutputCapture.MarkerPrinter.FENCED));
            for (Map.Entry<UUID, String> entry : newSearchResultDescriptions.entrySet()) {
                UUID id = entry.getKey();
                String creator = attributionMap.get(id);
                if (creator == null) {
                    continue;
                }

                String fence = "{{" + id + "}}";
                int start = fenced.indexOf(fence);
                if (start >= 0) {
                    int contentStart = start + fence.length();
                    int end = fenced.indexOf(fence, contentStart);
                    String snippet = (end > contentStart)
                            ? StringUtils.trimIndent(fenced.substring(contentStart, end))
                            : "";
                    resultsByRecipe.computeIfAbsent(creator, k -> new ArrayList<>())
                            .add(new SearchResults.Row(beforePath, afterPath, snippet, entry.getValue(), creator));
                } else {
                    resultsByRecipe.computeIfAbsent(creator, k -> new ArrayList<>())
                            .add(new SearchResults.Row(beforePath, afterPath, "", entry.getValue(), creator));
                }
            }
        }

        return resultsByRecipe;
    }

    /**
     * Records source file results for a batched recipe using pre-collected search results.
     * Avoids the O(recipes × treeSize) cost of traversing the tree per recipe.
     */
    private void recordBatchSourceFileResultFast(@Nullable SourceFile before, @Nullable SourceFile after,
                                                  List<Recipe> recipeStack,
                                                  Map<String, List<SearchResults.Row>> searchResultsByRecipe,
                                                  ExecutionContext ctx) {
        // Use pre-collected search results — O(1) lookup instead of O(treeSize) traversal
        recordSourceFileResultAndSearchResults(before, after, recipeStack,
                searchResultsByRecipe.getOrDefault(leaf(recipeStack).getName(), emptyList()), ctx);
    }

    /**
     * Called when a recipe's scanner returns a tree other than the source file it visited. The scanning phase
     * discards that tree.
     */
    @Incubating(since = "8.106.0")
    protected void recordScannerEdit(Recipe recipe, SourceFile source) {
    }

    protected void recordSourceFileResultAndSearchResults(@Nullable SourceFile before, @Nullable SourceFile after, List<Recipe> recipeStack, ExecutionContext ctx) {
        recordSourceFileResultAndSearchResults(before, after, recipeStack,
                collectSearchResults(before, after, leaf(recipeStack).getInstanceName()), ctx);
    }

    private void recordSourceFileResultAndSearchResults(@Nullable SourceFile before, @Nullable SourceFile after,
                                                        List<Recipe> recipeStack, List<SearchResults.Row> searchMarkers,
                                                        ExecutionContext ctx) {
        for (SearchResults.Row searchResult : searchMarkers) {
            searchResults.insertRow(ctx, searchResult);
        }

        boolean noChanges = Result.isLocalAndHasNoChanges(before, after);
        if (noChanges && searchMarkers.isEmpty()) {
            // The edit changed the tree but not the file, such as by updating a marker that doesn't
            // print, and found nothing in it, so the file has no result for this recipe.
            return;
        }

        if (before == null || !before.getMarkers().findFirst(Generated.class).isPresent()) {
            recipeRunStats.recordSourceFileChanged(before, after);
        }

        String beforePath = (before == null) ? "" : before.getSourcePath().toString();
        String afterPath = (after == null) ? "" : after.getSourcePath().toString();
        Recipe recipe = leaf(recipeStack);
        Long effortSeconds = (recipe.getEstimatedEffortPerOccurrence() == null || noChanges) ?
                0L : recipe.getEstimatedEffortPerOccurrence().getSeconds();

        String parentName = "";
        boolean hierarchical = recipeStack.size() > 1;
        if (hierarchical) {
            parentName = recipeStack.get(recipeStack.size() - 2).getName();
        }
        sourcesFileResults.insertRow(ctx, new SourcesFileResults.Row(
                beforePath,
                afterPath,
                parentName,
                recipe.getName(),
                effortSeconds,
                cycle));

        if (hierarchical) {
            recordSourceFileResult(beforePath, afterPath, recipeStack.subList(0, recipeStack.size() - 1), ctx);
        }
    }

    private void recordSourceFileResult(@Nullable String beforePath, @Nullable String afterPath, List<Recipe> recipeStack, ExecutionContext ctx) {
        if (recipeStack.size() <= 1) {
            // No reason to record the synthetic root recipe which contains the recipe run
            return;
        }
        String parentName;
        if (recipeStack.size() == 2) {
            // Record the parent name as blank rather than CompositeRecipe when the parent is the synthetic root recipe
            parentName = "";
        } else {
            parentName = recipeStack.get(recipeStack.size() - 2).getName();
        }
        Recipe recipe = recipeStack.get(recipeStack.size() - 1);
        sourcesFileResults.insertRow(ctx, new SourcesFileResults.Row(
                beforePath,
                afterPath,
                parentName,
                recipe.getName(),
                0L, // Zero here, as we later sum only the recipes that themselves made changes
                cycle));
        recordSourceFileResult(beforePath, afterPath, recipeStack.subList(0, recipeStack.size() - 1), ctx);
    }

    private @Nullable SourceFile handleError(Recipe recipe, SourceFile sourceFile, @Nullable SourceFile after,
                                             Throwable t) {
        ctx.getOnError().accept(t);

        if (t instanceof RecipeRunException && after != null) {
            try {
                RecipeRunException vt = (RecipeRunException) t;
                after = FindRecipeRunException.markNearest(after, vt);
            } catch (Throwable ignored) {
                // Tree is too broken for node-level marker — fall back to marking the whole file
                after = Markup.error(after, t);
            }
        }

        // Use the original source file to record the error, not the one that may have been modified by the visitor.
        // This is so the error is associated with the original source file, and its original source path.
        errorsTable.insertRow(ctx, new SourcesFileErrors.Row(
                sourceFile.getSourcePath().toString(),
                recipe.getName(),
                ExceptionUtils.sanitizeStackTrace(t, RecipeScheduler.class)
        ));

        return after;
    }

    /**
     * @return The recipe at the tip of the path (the recipe currently doing work).
     */
    private static Recipe leaf(List<Recipe> recipeStack) {
        return recipeStack.get(recipeStack.size() - 1);
    }

    private void recordChange(List<Recipe> recipeStack) {
        madeChangesInThisCycle.add(leaf(recipeStack));
        for (Recipe recipe : recipeStack) {
            if (recipe.causesAnotherCycle()) {
                causesAnotherCycle = true;
                break;
            }
        }
    }

    private static <S extends SourceFile> S addRecipesThatMadeChanges(List<Recipe> recipeStack, S afterFile) {
        return afterFile.withMarkers(afterFile.getMarkers().computeByType(
                RecipesThatMadeChanges.create(recipeStack),
                (r1, r2) -> {
                    List<List<Recipe>> merged = new ArrayList<>(r1.getRecipes());
                    merged.addAll(r2.getRecipes());
                    return r1.withRecipes(merged);
                })
        );
    }

    @NonFinal
    @Nullable
    transient Boolean isScanningRecipe;

    private boolean isScanningRequired() {
        if (isScanningRecipe == null) {
            isScanningRecipe = isScanningRequired(recipe);
        }
        return isScanningRecipe;
    }

    private static boolean isScanningRequired(Recipe recipe) {
        if (recipe instanceof ScanningRecipe) {
            // DeclarativeRecipe is technically a ScanningRecipe, but it only needs the
            // scanning phase if it or one of its sub-recipes or preconditions is a ScanningRecipe
            if (recipe instanceof DeclarativeRecipe) {
                for (Recipe precondition : ((DeclarativeRecipe) recipe).getPreconditions()) {
                    if (isScanningRequired(precondition)) {
                        return true;
                    }
                }
            } else {
                return true;
            }
        }
        for (Recipe r : recipe.getRecipeList()) {
            if (isScanningRequired(r)) {
                return true;
            }
        }
        return false;
    }

    private List<SearchResults.Row> collectSearchResults(@Nullable SourceFile before, @Nullable SourceFile after, String recipeName) {
        return collectSearchResults(before, after, recipeName, null);
    }

    /**
     * Collects new SearchResult markers from the after tree.
     *
     * @param attributionMap When non-null, only includes search results whose UUID maps
     *                       to the given recipeName in the attribution map. This prevents
     *                       double-counting in batches where multiple recipes'
     *                       search results coexist in the same tree.
     */
    private List<SearchResults.Row> collectSearchResults(@Nullable SourceFile before, @Nullable SourceFile after,
                                                         String recipeName, @Nullable Map<UUID, String> attributionMap) {
        if (after == null) {
            return emptyList();
        }
        Set<SearchResult> alreadyPresentMarkers;
        if (before != null) {
            alreadyPresentMarkers = new TreeVisitor<Tree, Set<SearchResult>>() {
                @Override
                public <M extends Marker> M visitMarker(Marker marker, Set<SearchResult> ctx) {
                    if (marker instanceof SearchResult) {
                        ctx.add((SearchResult) marker);
                    }
                    return super.visitMarker(marker, ctx);
                }
            }.reduce(before, newSetFromMap(new IdentityHashMap<>()));
        } else {
            alreadyPresentMarkers = emptySet();
        }

        return new TreeVisitor<Tree, List<SearchResults.Row>>() {
            @Override
            public <M extends Marker> M visitMarker(Marker marker, List<SearchResults.Row> ctx) {
                if (marker instanceof SearchResult && !alreadyPresentMarkers.contains(marker)) {
                    SearchResult sr = (SearchResult) marker;
                    // If an attribution map is provided, only include search results
                    // that were created by this specific recipe
                    if (attributionMap != null) {
                        String creator = attributionMap.get(sr.getId());
                        if (creator == null || !creator.equals(recipeName)) {
                            return super.visitMarker(marker, ctx);
                        }
                    }
                    Cursor cursor = getCursor();
                    if (!(cursor.getValue() instanceof Tree)) {
                        cursor = cursor.getParentTreeCursor();
                    }
                    if (cursor.getValue() instanceof Tree) {
                        ctx.add(new SearchResults.Row(
                                (before == null) ? "" : PathUtils.separatorsToUnix(before.getSourcePath().toString()),
                                PathUtils.separatorsToUnix(after.getSourcePath().toString()),
                                StringUtils.trimIndent(((Tree) cursor.getValue()).print(cursor.getParentOrThrow(), new PrintOutputCapture<>(0, PrintOutputCapture.MarkerPrinter.SANITIZED))),
                                sr.getDescription(),
                                recipeName));
                    }
                }
                return super.visitMarker(marker, ctx);
            }
        }.reduce(after, new ArrayList<>());
    }
}
