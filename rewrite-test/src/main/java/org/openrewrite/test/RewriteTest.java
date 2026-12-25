/*
 * Copyright 2022 the original author or authors.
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
package org.openrewrite.test;

import org.assertj.core.api.SoftAssertions;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.config.DeclarativeRecipe;
import org.openrewrite.config.Environment;
import org.openrewrite.config.OptionDescriptor;
import org.openrewrite.internal.*;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.Markers;
import org.openrewrite.quark.Quark;
import org.openrewrite.remote.Remote;
import org.openrewrite.tree.ParseError;
import org.openrewrite.tree.ParsingExecutionContextView;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.StreamSupport;

import static java.util.Collections.emptySet;
import static java.util.Collections.newSetFromMap;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.*;
import static org.assertj.core.api.Assertions.*;
import static org.openrewrite.ExecutionContext.SCANNING_MUTATION_VALIDATION;
import static org.openrewrite.internal.StringUtils.trimIndentPreserveCRLF;

@SuppressWarnings("unused")
public interface RewriteTest extends SourceSpecs {
    /**
     * Registry of customizers applied to the {@link ExecutionContext} produced by
     * {@link #defaultExecutionContext(SourceSpec[])}. Test framework integrations
     * (e.g. a JUnit Jupiter {@code BeforeAllCallback}) can register a customizer
     * once at startup without {@code rewrite-test} taking a dependency on the
     * framework.
     * <p>
     * The map is keyed by the integration's class so {@code putIfAbsent(MyExt.class, MyExt::load)}
     * is naturally idempotent — callers do not need their own one-shot guard.
     */
    Map<Class<?>, Consumer<ExecutionContext>> defaultExecutionContextCustomizers = new ConcurrentHashMap<>();

    static AdHocRecipe toRecipe(Supplier<TreeVisitor<?, ExecutionContext>> visitor) {
        return new AdHocRecipe(null, null, null, visitor, null, null);
    }

    static AdHocRecipe toRecipe() {
        return new AdHocRecipe(null, null, null,
                TreeVisitor::noop, null, null);
    }

    static AdHocRecipe toRecipe(Function<Recipe, TreeVisitor<?, ExecutionContext>> visitor) {
        AdHocRecipe r = toRecipe();
        return r.withGetVisitor(() -> visitor.apply(r));
    }

    static Recipe fromRuntimeClasspath(String recipe) {
        return Environment.builder()
                .scanRuntimeClasspath()
                .build()
                .activateRecipes(recipe);
    }

    /**
     * Check that all recipes loadable from the runtime classpath containing the provided package name
     * are configurable and run with an empty source file set. Imperative recipes with required options
     * are skipped, since they can't be configured without arguments; declarative recipes that use them
     * with arguments are still checked.
     *
     * @param packageName The package name to scan for recipes in.
     */
    default void assertRecipesConfigure(String packageName) {
        // soft assertions allow the entire stack trace to be displayed for each
        // recipe that fails to configure
        List<Recipe> recipes = Environment.builder()
                .scanRuntimeClasspath(packageName)
                .build()
                .listRecipes();
        assertThat(recipes).as("No recipes found in %s", packageName).isNotEmpty();
        SoftAssertions softly = new SoftAssertions();
        for (Recipe recipe : recipes) {
            // scanRuntimeClasspath picks up all recipes in META-INF/rewrite regardless of whether their
            // names start with the package we intend to filter on here
            if (!recipe.getName().startsWith(packageName)) {
                continue;
            }
            if (!(recipe instanceof DeclarativeRecipe) &&
                recipe.getDescriptor().getOptions().stream().anyMatch(OptionDescriptor::isRequired)) {
                continue;
            }
            softly.assertThatCode(() -> {
                try {
                    rewriteRun(
                            spec -> spec.recipe(recipe),
                            new SourceSpecs[0]
                    );
                } catch (Throwable t) {
                    fail("Recipe " + recipe.getName() + " failed to configure", t);
                }
            }).doesNotThrowAnyException();
        }
        softly.assertAll();
    }

    /**
     * Check that all recipes loadable from the runtime classpath containing the test's package
     * are configurable and run with an empty source file set.
     */
    default void assertRecipesConfigure() {
        assertRecipesConfigure(getClass().getPackage().getName());
    }

    /**
     * @return always null, a method that better documents in code that a source file does not exist either
     * before or after a recipe run.
     */
    default @Nullable String doesNotExist() {
        return null;
    }

    default void defaults(RecipeSpec spec) {
        spec.recipe(Recipe.noop());
    }

    /**
     * Class-level default {@link RewriteRunner}. Override (or via {@code @ExtendWith})
     * to run every {@code rewriteRun} call in this class through a non-default backend
     * — typically a moderne-cli runner that stages the test's sources to a temp dir,
     * invokes the CLI, and translates the result back into a {@link RecipeRun}.
     * Per-call overrides via {@link RecipeSpec#runner(RewriteRunner)} take precedence.
     */
    default RewriteRunner runner() {
        return RewriteRunner.IN_PROCESS;
    }

    default void rewriteRun(SourceSpecs... sourceSpecs) {
        rewriteRun(spec -> {
        }, sourceSpecs);
    }

    default void rewriteRun(Consumer<RecipeSpec> spec, SourceSpecs... sourceSpecs) {
        rewriteRun(spec, Arrays.stream(sourceSpecs)
                .flatMap(specGroup -> StreamSupport.stream(specGroup.spliterator(), false))
                .toArray(SourceSpec[]::new)
        );
    }

    default void rewriteRun(Consumer<RecipeSpec> spec, SourceSpec<?>... sourceSpecs) {
        RecipeSpec testClassSpec = RecipeSpec.defaults();
        defaults(testClassSpec);

        RecipeSpec testMethodSpec = RecipeSpec.defaults();
        spec.accept(testMethodSpec);
        UnneededOptOuts unneededOptOuts = UnneededOptOuts.of(testMethodSpec, testClassSpec);

        ExecutionContext ctx;
        if (testMethodSpec.getExecutionContext() != null) {
            ctx = testMethodSpec.getExecutionContext();
        } else if (testClassSpec.getExecutionContext() != null) {
            ctx = testClassSpec.getExecutionContext();
        } else {
            ctx = defaultExecutionContext(sourceSpecs);
        }

        PrintOutputCapture.MarkerPrinter markerPrinter;
        if (testMethodSpec.getMarkerPrinter() != null) {
            markerPrinter = testMethodSpec.getMarkerPrinter();
        } else if (testClassSpec.getMarkerPrinter() != null) {
            markerPrinter = testClassSpec.getMarkerPrinter();
        } else {
            markerPrinter = PrintOutputCapture.MarkerPrinter.DEFAULT;
        }

        PrintOutputCapture<ExecutionContext> out = new PrintOutputCapture<>(ctx, markerPrinter);

        Recipe recipe = testMethodSpec.recipe == null ?
                testClassSpec.recipe == null ? Recipe.noop() : testClassSpec.recipe :
                testMethodSpec.recipe;

        boolean serializable = !(recipe instanceof AdHocRecipe) && !(recipe instanceof AdHocScanningRecipe) &&
                               !(recipe instanceof CompositeRecipe) && !(recipe.equals(Recipe.noop()));
        unneededOptOuts.check("validateRecipeSerialization",
                testClassSpec.serializationValidation && testMethodSpec.serializationValidation, () -> {
            if (!serializable) {
                return;
            }
            RecipeSerializer recipeSerializer = new RecipeSerializer();
            assertThat(recipeSerializer.read(recipeSerializer.write(recipe)))
                    .as("Recipe must be serializable/deserializable")
                    .isEqualTo(recipe);
            // Skip RecipeLoader null-instantiation test for Kotlin recipes with required options,
            // as Jackson's Kotlin module enforces non-nullability and will fail when trying to
            // instantiate with null arguments. The serialization round-trip test above still
            // validates that actual recipe instances work correctly.
            if (!RewriteTestUtils.isKotlinRecipeWithRequiredOptions(recipe.getClass())) {
                assertThatCode(() -> {
                    Recipe r = new RecipeLoader(recipe.getClass().getClassLoader())
                            .load(recipe.getClass(), null);
                    // getRecipeList should not fail with default parameters from RecipeLoader.
                    r.getRecipeList();
                    // We add recipes to HashSet in some places, we need to validate that hashCode and equals does not fail.
                    //noinspection ResultOfMethodCallIgnored
                    r.hashCode();
                    //noinspection EqualsWithItself,ResultOfMethodCallIgnored
                    r.equals(r);
                })
                        .as("Recipe must be able to instantiate via RecipeLoader")
                        .doesNotThrowAnyException();
            }
            validateRecipeNameAndDescription(recipe);
            validateRecipeOptions(recipe);
        });

        if (testMethodSpec.getRecipePrinter() != null) {
            testMethodSpec.getRecipePrinter().printTree(recipe);
        } else if (testClassSpec.getRecipePrinter() != null) {
            testClassSpec.getRecipePrinter().printTree(recipe);
        }

        Integer declaredExpectedCycles = testMethodSpec.expectedCyclesThatMakeChanges == null ?
                testClassSpec.expectedCyclesThatMakeChanges : testMethodSpec.expectedCyclesThatMakeChanges;
        // The cycle after the expected ones verifies that the recipe settled
        int cycles = testMethodSpec.cycles != null ? testMethodSpec.cycles :
                testClassSpec.cycles != null ? testClassSpec.cycles :
                        declaredExpectedCycles != null ? Math.max(2, declaredExpectedCycles + 1) : 2;

        // There may not be any tests that have "after" assertions, but that change file attributes or file names.
        // If so, the test can declare an expected set of cycles that make changes.
        int expectedCyclesThatMakeChanges = declaredExpectedCycles == null ? 0 : declaredExpectedCycles;

        // If there are any tests that have assertions (an "after"), then set the expected cycles.
        for (SourceSpec<?> s : sourceSpecs) {
            if (s.after != null) {
                expectedCyclesThatMakeChanges = testMethodSpec.expectedCyclesThatMakeChanges == null ?
                        testClassSpec.getExpectedCyclesThatMakeChanges(cycles) :
                        testMethodSpec.getExpectedCyclesThatMakeChanges(cycles);
                break;
            }
        }

        for (SourceSpec<?> s : sourceSpecs) {
            s.customizeExecutionContext.accept(ctx);
        }

        // Imperative recipes are loaded with no user-provided arguments, so all optional parameters are null.
        // Skip recipe validation for these since custom validate() methods (e.g. requiring at least one of several
        // optional parameters) would fail on an unconfigured instance.
        if (recipe instanceof DeclarativeRecipe
                || recipe.getDescriptor().getOptions().stream().allMatch(OptionDescriptor::isRequired)) {
            List<Validated<Object>> validations = new ArrayList<>();
            recipe.validateAll(ctx, validations);
            assertThat(validations.stream().filter(Validated::isInvalid))
                    .as("Recipe validation must have no failures")
                    .isEmpty();
        }

        RecipeQualityValidation quality = RecipeQualityValidation.of(testMethodSpec, testClassSpec);

        Map<Parser.Builder, List<SourceSpec<?>>> sourceSpecsByParser = new HashMap<>();
        List<Parser.Builder> methodSpecParsers = testMethodSpec.parsers;
        // Clone class-level parsers to ensure that no state leaks between tests
        List<Parser.Builder> testClassSpecParsers = testClassSpec.parsers.stream()
                .map(Parser.Builder::clone)
                .collect(toList());
        for (SourceSpec<?> sourceSpec : sourceSpecs) {
            // ----- method specific parser -------------------------
            if (RewriteTestUtils.groupSourceSpecsByParser(methodSpecParsers, sourceSpecsByParser, sourceSpec)) {
                continue;
            }

            // ----- test default parser -------------------------
            if (RewriteTestUtils.groupSourceSpecsByParser(testClassSpecParsers, sourceSpecsByParser, sourceSpec)) {
                continue;
            }

            // ----- default parsers for each SourceFile type -------------------------
            sourceSpecsByParser.computeIfAbsent(sourceSpec.getParser().clone(), p -> new ArrayList<>()).add(sourceSpec);
        }
        Map<SourceSpec<?>, Parser.Builder> parserBySourceSpec = new HashMap<>();
        sourceSpecsByParser.forEach((parser, specs) -> specs.forEach(s -> parserBySourceSpec.put(s, parser)));

        Map<SourceFile, SourceSpec<?>> specBySourceFile = new LinkedHashMap<>(sourceSpecs.length);
        for (Map.Entry<Parser.Builder, List<SourceSpec<?>>> sourceSpecsForParser : sourceSpecsByParser.entrySet()) {
            Map<SourceSpec<?>, Parser.Input> inputs = new LinkedHashMap<>(sourceSpecsForParser.getValue().size());
            Parser parser = sourceSpecsForParser.getKey().build();
            for (SourceSpec<?> sourceSpec : sourceSpecsForParser.getValue()) {
                if (sourceSpec.before == null) {
                    continue;
                }
                String beforeTrimmed = sourceSpec.noTrim ?
                        sourceSpec.before :
                        trimIndentPreserveCRLF(sourceSpec.before);
                Path sourcePath;
                if (sourceSpec.sourcePath != null) {
                    sourcePath = sourceSpec.dir.resolve(sourceSpec.sourcePath);
                } else {
                    sourcePath = parser.sourcePathFromSourceText(sourceSpec.dir, beforeTrimmed);
                }
                for (UncheckedConsumer<SourceSpec<?>> consumer : testMethodSpec.allSources) {
                    consumer.accept(sourceSpec);
                }
                for (UncheckedConsumer<SourceSpec<?>> consumer : testClassSpec.allSources) {
                    consumer.accept(sourceSpec);
                }
                inputs.put(sourceSpec, Parser.Input.fromString(sourcePath, beforeTrimmed, parser.getCharset(ctx)));
            }

            Path relativeTo = testMethodSpec.relativeTo == null ? testClassSpec.relativeTo : testMethodSpec.relativeTo;

            Iterator<SourceSpec<?>> sourceSpecIter = inputs.keySet().iterator();

            boolean requirePrintEqualsInput = ctx.getMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, true);
            if (requirePrintEqualsInput) {
                // this gets checked by the test framework itself a few statements further down
                ctx.putMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, false);
            }

            List<SourceFile> sourceFiles = parser.parseInputs(inputs.values(), relativeTo, ctx)
                    .collect(toList());
            assertThat(sourceFiles.size())
                    .as("Every input should be parsed into a SourceFile.")
                    .isEqualTo(inputs.size());

            if (requirePrintEqualsInput) {
                ctx.putMessage(ExecutionContext.REQUIRE_PRINT_EQUALS_INPUT, true);
            }

            for (int i = 0; i < sourceFiles.size(); i++) {
                SourceFile sourceFile = sourceFiles.get(i);
                Markers markers = sourceFile.getMarkers();

                SourceSpec<?> nextSpec = sourceSpecIter.next();
                for (Marker marker : nextSpec.getMarkers()) {
                    markers = markers.add(marker);
                }
                sourceFile = sourceFile.withMarkers(markers);

                // Call user hook to inspect source file before validation and recipe execution
                //noinspection unchecked
                SourceFile mapped = ((UnaryOperator<SourceFile>) nextSpec.beforeRecipe).apply(sourceFile);

                // Validate before source
                SourceFile parsed = sourceFile;
                Parser.Input input = inputs.get(nextSpec);
                SourceSpec.ValidateSource validateSource = nextSpec.validateSource;
                Consumer<TypeValidation> validateParsed = validation -> {
                    validateSource.accept(parsed, validation);
                    if (!(parsed instanceof Quark)) {
                        RewriteTestUtils.validatePrinting(parsed, input, parser, out, validation, ctx);
                    }
                };
                validateParsed.accept(TypeValidation.before(testMethodSpec, testClassSpec));
                unneededOptOuts.validatesBefore(validateParsed);
                ctx.putMessage(SCANNING_MUTATION_VALIDATION, quality.noEditsInScanningPhase());

                specBySourceFile.put(mapped, nextSpec);
            }
        }

        List<SourceFile> beforeSourceFiles = new ArrayList<>(specBySourceFile.keySet());

        for (Consumer<List<SourceFile>> beforeRecipe : testClassSpec.beforeRecipes) {
            beforeRecipe.accept(beforeSourceFiles);
        }
        for (Consumer<List<SourceFile>> beforeRecipe : testMethodSpec.beforeRecipes) {
            beforeRecipe.accept(beforeSourceFiles);
        }
        for (SourceFile beforeSourceFile : beforeSourceFiles) {
            specBySourceFile.put(beforeSourceFile, specBySourceFile.remove(beforeSourceFile));
        }

        List<SourceFile> runnableSourceFiles = new ArrayList<>(beforeSourceFiles.size());
        for (Map.Entry<SourceFile, SourceSpec<?>> sourceFileSpec : specBySourceFile.entrySet()) {
            if (!sourceFileSpec.getValue().isSkip()) {
                runnableSourceFiles.add(sourceFileSpec.getKey());
            }
        }

        ExecutionContext recipeCtx = ctx;
        if (testMethodSpec.getRecipeExecutionContext() != null) {
            recipeCtx = testMethodSpec.getRecipeExecutionContext();
        } else if (testClassSpec.getRecipeExecutionContext() != null) {
            recipeCtx = testClassSpec.getRecipeExecutionContext();
        }

        // Apply customizations (like Maven settings) to recipe execution context when different from parsing context
        if (recipeCtx != ctx) {
            for (SourceSpec<?> s : sourceSpecs) {
                s.customizeExecutionContext.accept(recipeCtx);
            }
        }

        List<Parser.Builder> specParsers = new ArrayList<>(methodSpecParsers);
        specParsers.addAll(testClassSpecParsers);
        Function<SourceFile, List<Parser.Builder>> parsersFor = after ->
                RewriteTestUtils.parsersFor(after, specBySourceFile, parserBySourceSpec, sourceSpecs, specParsers);
        List<Parser.Builder> specAfterParsers = new ArrayList<>(testMethodSpec.afterParsers);
        for (Parser.Builder afterParser : testClassSpec.afterParsers) {
            specAfterParsers.add(afterParser.clone());
        }
        Function<SourceFile, List<Parser.Builder>> afterParsersFor = after ->
                RewriteTestUtils.afterParsersFor(after, specAfterParsers, parsersFor);
        Path relativeTo = testMethodSpec.relativeTo == null ? testClassSpec.relativeTo : testMethodSpec.relativeTo;
        AddedMarkers addedMarkers = quality.reportingMarkersOnly() ||
                                    unneededOptOuts.runsOnTheSide("reportingMarkersOnly") ?
                new AddedMarkers(beforeSourceFiles, afterParsersFor, relativeTo, ctx) : null;
        UnchangedTreeIdentity unchangedTreeIdentity = new UnchangedTreeIdentity();
        AccumulatorContents accumulatorContents = quality.lightweightAccumulators() ||
                                                  unneededOptOuts.runsOnTheSide("lightweightAccumulators") ?
                new AccumulatorContents() : null;
        RecipeFields recipeFields = new RecipeFields();
        Collection<String> scannerEdits = unneededOptOuts.runsOnTheSide("noEditsInScanningPhase") ?
                new CopyOnWriteArrayList<>() : null;

        LargeSourceSet lss;
        if (testMethodSpec.getSourceSet() != null) {
            lss = testMethodSpec.getSourceSet().apply(runnableSourceFiles);
        } else if (testClassSpec.getSourceSet() != null) {
            lss = testClassSpec.getSourceSet().apply(runnableSourceFiles);
        } else {
            lss = new LargeSourceSetCheckingExpectedCycles(expectedCyclesThatMakeChanges, runnableSourceFiles,
                    quality.reportingMarkersOnly() ? addedMarkers : null, unchangedTreeIdentity, accumulatorContents,
                    recipeFields, scannerEdits);
        }

        // put before the view, which would report the cache as a change the recipe made to the context
        recipeCtx.putMessage(CheckingScheduler.RUN_TEMPLATE_CACHE, new ConcurrentHashMap<>());
        recipeCtx = unneededOptOuts.executionContextView(recipeCtx)
                .setValidateImmutableExecutionContext(quality.executionContextUnchanged());
        RewriteRunner runner = testMethodSpec.getRunner() != null ? testMethodSpec.getRunner() :
                testClassSpec.getRunner() != null ? testClassSpec.getRunner() :
                        runner();
        RewriteRunner.Context runnerContext = new RewriteRunner.Context(
                lss, runnableSourceFiles, recipeCtx, cycles, expectedCyclesThatMakeChanges,
                Arrays.asList(sourceSpecs), testClassSpec, testMethodSpec);
        NameMatching nameMatching = NameMatching.of(recipe, runner, runnerContext, beforeSourceFiles,
                parsersFor, relativeTo, ctx);
        NameMatching nameMatchingOnTheSide = nameMatching == null &&
                                             unneededOptOuts.runsOnTheSide("matchByTypeNotName") ?
                NameMatching.ignoringOptOuts(recipe, runner, runnerContext, beforeSourceFiles, parsersFor, relativeTo,
                        ctx) : null;
        ShiftedIndentation shiftedIndentation = ShiftedIndentation.of(recipe, quality.keepEditedLineIndentation(),
                runner, runnerContext, beforeSourceFiles, parsersFor, relativeTo, ctx);
        FormattingScope formattingScope = new FormattingScope(recipe,
                quality.minimalFormatting() || unneededOptOuts.runsOnTheSide("minimalFormatting"));
        ImportedNames importedNames = ImportedNames.of(
                quality.importReferencedTypes() || unneededOptOuts.runsOnTheSide("importReferencedTypes"),
                quality.removeUnusedImports() || unneededOptOuts.runsOnTheSide("removeUnusedImports"),
                recipe, runnableSourceFiles);
        long runStart = System.nanoTime();
        RecipeRun recipeRun = formattingScope.record(() ->
                importedNames.record(() -> runner.run(recipe, runnerContext)));
        Duration runTime = Duration.ofNanos(System.nanoTime() - runStart);
        unneededOptOuts.check("reportingMarkersOnly", quality.reportingMarkersOnly(), () ->
                requireNonNull(addedMarkers).assertNoneAdded(recipeRun.getChangeset().getAllResults()));
        unchangedTreeIdentity.assertNoneFound();
        unneededOptOuts.check("lightweightAccumulators", quality.lightweightAccumulators(), () ->
                requireNonNull(accumulatorContents).assertNoneFound());
        unneededOptOuts.check("lightweightRecipeFields", quality.lightweightRecipeFields(), () ->
                recipeFields.assertLightweight(recipe));
        boolean probed = runner == RewriteRunner.IN_PROCESS && lss instanceof LargeSourceSetCheckingExpectedCycles;
        unneededOptOuts.checkOnTheSideLater("noEditsInScanningPhase", () -> {
            // only an in-process run of this source set reports the edits of its scanners
            assertThat(probed).isTrue();
            assertThat(scannerEdits).isEmpty();
        });
        EmptySources emptySources = probed ?
                new EmptySources(recipe, recipeRun.getChangeset().getAllResults()) : null;
        UnparsedSources unparsedSources = probed ?
                new UnparsedSources(recipe, recipeRun.getChangeset().getAllResults()) : null;

        for (Consumer<RecipeRun> afterRecipe : testClassSpec.afterRecipes) {
            afterRecipe.accept(recipeRun);
        }
        for (Consumer<RecipeRun> afterRecipe : testMethodSpec.afterRecipes) {
            afterRecipe.accept(recipeRun);
        }

        BiConsumer<SourceSpec<?>, SourceFile> validateAfter = (afterSpec, afterSource) -> {
            Consumer<TypeValidation> validation = v -> afterSpec.validateSource.accept(afterSource, v);
            validation.accept(TypeValidation.after(testMethodSpec, testClassSpec));
            unneededOptOuts.validatesAfter(validation);
        };

        Collection<SourceSpec<?>> expectedNewSources = newSetFromMap(new IdentityHashMap<>());
        Collection<Result> expectedNewResults = newSetFromMap(new IdentityHashMap<>());

        for (SourceSpec<?> sourceSpec : sourceSpecs) {
            if (sourceSpec.before == null) {
                expectedNewSources.add(sourceSpec);
            }
        }

        // to prevent a CME inside the next loop
        expectedNewSources = new CopyOnWriteArrayList<>(expectedNewSources);

        List<Result> allResults = recipeRun.getChangeset().getAllResults();

        nextSourceSpec:
        for (SourceSpec<?> sourceSpec : expectedNewSources) {
            assertThat(sourceSpec.after).as("Either before or after must be specified in a SourceSpec").isNotNull();
            // If the source spec defines a source path, look for a result where there is a new file at that path.
            if (sourceSpec.getSourcePath() != null) {
                // If sourceSpec defines a source path, enforce there is a result that has the same source path and
                // the contents match the expected value.
                for (Result result : allResults) {

                    if (result.getAfter() != null && sourceSpec.getSourcePath().equals(result.getAfter().getSourcePath())) {
                        expectedNewSources.remove(sourceSpec);
                        expectedNewResults.add(result);
                        assertThat(result.getBefore())
                                .as("Expected a new file for the source path but there was an existing file already present: " +
                                    sourceSpec.getSourcePath())
                                .isNull();
                        String actual = result.getAfter().printAll(out.clone());
                        actual = sourceSpec.noTrim ? actual : actual.trim();
                        String expected = sourceSpec.noTrim ?
                                sourceSpec.after.apply(actual) :
                                trimIndentPreserveCRLF(sourceSpec.after.apply(actual));
                        assertThat(actual).as("Unexpected result in \"" + result.getAfter().getSourcePath() + "\"").isEqualTo(expected);
                        validateAfter.accept(sourceSpec, result.getAfter());
                        continue nextSourceSpec;
                    }
                }
                String paths = allResults.stream()
                        .map(it -> {
                            String beforePath = (it.getBefore() == null) ? "null" : it.getBefore().getSourcePath().toString();
                            String afterPath = (it.getAfter() == null) ? "null" : it.getAfter().getSourcePath().toString();
                            return "    " + beforePath + " -> " + afterPath;
                        })
                        .collect(joining("\n"));
                fail("Expected a new source file with the source path: " + sourceSpec.getSourcePath() +
                     "\nAll source file paths, before and after recipe run:\n" + paths);
            }

            // If the source spec has not defined a source path, look for a result with the exact contents. This logic
            // first looks for non-remote results.
            for (Result result : allResults) {
                if (result.getAfter() != null && !(result.getAfter() instanceof Remote)) {
                    assertThat(sourceSpec.after).as("Either before or after must be specified in a SourceSpec").isNotNull();
                    String actual = result.getAfter().printAll(out.clone()).trim();
                    String expected = trimIndentPreserveCRLF(sourceSpec.after.apply(actual));
                    if (actual.equals(expected)) {
                        expectedNewSources.remove(sourceSpec);
                        expectedNewResults.add(result);
                        //noinspection unchecked
                        ((Consumer<SourceFile>) sourceSpec.afterRecipe).accept(result.getAfter());
                        validateAfter.accept(sourceSpec, result.getAfter());
                        if (sourceSpec.sourcePath != null) {
                            assertThat(result.getAfter().getSourcePath())
                                    .isEqualTo(sourceSpec.dir.resolve(sourceSpec.sourcePath));
                        }
                        break;
                    }
                }
            }

            // we tried to avoid it, and now we'll try to match against remotes...
            for (Result result : allResults) {
                if (result.getAfter() instanceof Remote) {
                    assertThat(sourceSpec.after).as("Either before or after must be specified in a SourceSpec").isNotNull();
                    String actual = result.getAfter().printAll(out.clone());
                    String expected = trimIndentPreserveCRLF(sourceSpec.after.apply(actual));
                    if (actual.equals(expected)) {
                        expectedNewSources.remove(sourceSpec);
                        //noinspection unchecked
                        ((Consumer<SourceFile>) sourceSpec.afterRecipe).accept(result.getAfter());
                        if (sourceSpec.sourcePath != null) {
                            assertThat(result.getAfter().getSourcePath())
                                    .isEqualTo(sourceSpec.dir.resolve(sourceSpec.sourcePath));
                        }
                        break;
                    }
                }
            }
        }

        nextSourceFile:
        for (Map.Entry<SourceFile, SourceSpec<?>> specForSourceFile : specBySourceFile.entrySet()) {
            SourceSpec<?> sourceSpec = specForSourceFile.getValue();
            SourceFile source = specForSourceFile.getKey();
            if (source instanceof ParseError) {
                ParseError parseError = (ParseError) source;
                if (parseError.getErroneous() == null) {
                    throw parseError.toException();
                }
                assertContentEquals(
                        parseError,
                        parseError.getText(),
                        parseError.getErroneous().printAll(),
                        "Bug in source parser or printer resulted in the following difference for"
                );
            }

            for (Result result : allResults) {
                if ((result.getBefore() == null && source == null) ||
                    (result.getBefore() != null && result.getBefore().getId().equals(source.getId()))) {
                    if (result.getAfter() != null) {
                        String before = result.getBefore() == null ? null : result.getBefore().printAll(out.clone());
                        String actualAfter = result.getAfter().printAll(out.clone());
                        String expectedAfter = sourceSpec.after == null ? null :
                                sourceSpec.after.apply(actualAfter);
                        if (expectedAfter != null) {
                            String expected = sourceSpec.noTrim ?
                                    expectedAfter :
                                    trimIndentPreserveCRLF(expectedAfter);
                            assertContentEquals(result.getAfter(), expected, actualAfter, "Unexpected result in");
                            validateAfter.accept(sourceSpec, result.getAfter());
                        } else {
                            boolean isRemote = result.getAfter() instanceof Remote;
                            if (!isRemote && Objects.equals(result.getBefore().getSourcePath(), result.getAfter().getSourcePath()) &&
                                Objects.equals(before, actualAfter)) {
                                // Marker-only change (e.g. updated JavaVersion) — no visible diff.
                                // Still call afterRecipe so marker assertions work, then skip.
                                allResults.remove(result);
                                try {
                                    //noinspection unchecked
                                    ((Consumer<SourceFile>) sourceSpec.afterRecipe).accept(result.getAfter());
                                } catch (ClassCastException ignored) {
                                }
                                continue nextSourceFile;
                            }

                            assert result.getBefore() != null;
                            if (isRemote) {
                                // TODO: Verify that the remote URI is correct
                            } else {
                                assertThat(actualAfter)
                                        .as("The recipe must not make changes to \"" + result.getBefore().getSourcePath() + "\"")
                                        .isEqualTo(before);
                            }
                        }
                    } else {
                        if (sourceSpec.after == null) {
                            // If the source spec was not expecting a change (spec.after == null) but the file has been
                            // deleted, assert failure.
                            assert result.getBefore() != null;
                            fail("The recipe deleted a source file \"" + result.getBefore().getSourcePath() + "\" that was not expected to change");
                        } else {
                            String expected = sourceSpec.after.apply(null);
                            if (expected != null) {
                                // The spec expected the file to be changed, not deleted.
                                assert result.getBefore() != null;
                                assertThat((String) null)
                                        .as("The recipe deleted a source file \"" + result.getBefore().getSourcePath() + "\" but should have changed it instead")
                                        .isEqualTo(expected);
                            }
                        }
                    }

                    try {
                        //noinspection unchecked
                        ((Consumer<SourceFile>) sourceSpec.afterRecipe).accept(result.getAfter());
                    } catch (ClassCastException ignored) {
                        // the source file instance type changed, e.g. in FindAndReplace.
                    }

                    continue nextSourceFile;
                }
            }

            // if we get here, there was no result.
            if (sourceSpec.after != null) {
                String actual = sourceSpec.noTrim ?
                        source.printAll(out.clone()) :
                        trimIndentPreserveCRLF(source.printAll(out.clone()));
                String before = sourceSpec.noTrim ?
                        sourceSpec.before :
                        trimIndentPreserveCRLF(sourceSpec.before);
                String expected = sourceSpec.noTrim ?
                        sourceSpec.after.apply(null) :
                        trimIndentPreserveCRLF(sourceSpec.after.apply(null));
                assertThat(expected)
                        .as("To assert that a Recipe makes no change, supply only \"before\" source.")
                        .isNotEqualTo(before);
                assertThat(actual)
                        .as("The recipe should have made the following change to \"" + source.getSourcePath() + "\"")
                        .isEqualTo(expected);
            }
            //noinspection unchecked
            ((Consumer<SourceFile>) sourceSpec.afterRecipe).accept(lss instanceof LargeSourceSetCheckingExpectedCycles ?
                    ((LargeSourceSetCheckingExpectedCycles) lss).withUpdatedSourceSet(source) : source);
        }

        SoftAssertions newFilesGenerated = new SoftAssertions();
        for (SourceSpec<?> expectedNewSource : expectedNewSources) {
            newFilesGenerated.assertThat(expectedNewSource.after == null ? null : expectedNewSource.after.apply(null))
                    .as("No new source file was generated that matched.")
                    .isEmpty();
        }
        newFilesGenerated.assertAll();

        Map<Result, Boolean> resultToUnexpected = allResults.stream()
                .collect(toMap(result -> result, result -> result.getBefore() == null &&
                                                           !(result.getAfter() instanceof Remote) &&
                                                           !expectedNewResults.contains(result) &&
                                                           testMethodSpec.afterRecipes.isEmpty()));
        if (resultToUnexpected.values().stream().anyMatch(unexpected -> unexpected)) {
            String paths = resultToUnexpected.entrySet().stream()
                    .map(it -> {
                        Result result = it.getKey();
                        String beforePath = (result.getBefore() == null) ? "null" : result.getBefore().getSourcePath().toString();
                        String afterPath = (result.getAfter() == null) ? "null" : result.getAfter().getSourcePath().toString();
                        String status = it.getValue() ? "❌️" : "✔";
                        return "    " + beforePath + " | " + afterPath + " | " + status;
                    })
                    .collect(joining("\n"));
            fail("The recipe generated source files the test did not expect.\n" +
                 "Source file paths before recipe, after recipe, and whether the test expected that result:\n" +
                 "    before | after | expected\n" + paths);
        }
        unneededOptOuts.check("minimalFormatting", quality.minimalFormatting(), () ->
                formattingScope.assertFormattedOnlyWhatChanged(recipeRun.getChangeset().getAllResults()));
        unneededOptOuts.check("keepEditedLineIndentation", quality.keepEditedLineIndentation(), () ->
                EditedLineIndentation.assertKept(recipe, recipeRun.getChangeset().getAllResults()));
        if (shiftedIndentation != null) {
            shiftedIndentation.assertKept(recipeRun.getChangeset().getAllResults());
        }
        importedNames.assertImports(recipeRun.getChangeset().getAllResults(), quality.importReferencedTypes(),
                quality.removeUnusedImports());
        unneededOptOuts.checkOnTheSideLater("importReferencedTypes", () ->
                importedNames.assertImports(recipeRun.getChangeset().getAllResults(), true, false));
        unneededOptOuts.checkOnTheSideLater("removeUnusedImports", () ->
                importedNames.assertImports(recipeRun.getChangeset().getAllResults(), false, true));
        RewriteTestUtils.assertAfterParsersParse(testMethodSpec.afterParsers, afterParsersFor,
                recipeRun.getChangeset().getAllResults(), runnableSourceFiles);
        boolean validatesTypes = TypeValidation.validatesTypes(testMethodSpec, testClassSpec);
        new TreeShapes(quality.parserShapedTrees(),
                validatesTypes ? quality.parserTypedTrees() : RecipeQualityValidation.ParserTypes.Off,
                quality.compilableOutput() && validatesTypes, afterParsersFor, specAfterParsers, relativeTo, ctx)
                .assertParserShaped(recipeRun.getChangeset().getAllResults(), runnableSourceFiles);
        unneededOptOuts.checkOnTheSideLater("parserShapedTrees", () ->
                new TreeShapes(true, RecipeQualityValidation.ParserTypes.Off, false, afterParsersFor,
                        specAfterParsers, relativeTo, ctx)
                        .assertParserShaped(recipeRun.getChangeset().getAllResults(), runnableSourceFiles));
        for (RecipeQualityValidation.ParserTypes level : RecipeQualityValidation.ParserTypes.values()) {
            unneededOptOuts.checkOnTheSideLater("parserTypedTrees", level, () ->
                    new TreeShapes(false, level, false, afterParsersFor, specAfterParsers, relativeTo, ctx)
                            .assertParserShaped(recipeRun.getChangeset().getAllResults(), runnableSourceFiles));
        }
        unneededOptOuts.checkOnTheSideLater("compilableOutput", () ->
                new TreeShapes(false, RecipeQualityValidation.ParserTypes.Off, true, afterParsersFor,
                        specAfterParsers, relativeTo, ctx)
                        .assertParserShaped(recipeRun.getChangeset().getAllResults(), runnableSourceFiles));
        unneededOptOuts.check("orderStepsForEarlierChanges", quality.orderStepsForEarlierChanges(), () ->
                CompositeOrder.assertOrdered(recipe));
        unneededOptOuts.check("noStaticVisitors", quality.noStaticVisitors(), () ->
                RecipeFields.assertNoStaticVisitors(recipe));

        if (nameMatching != null) {
            nameMatching.assertMatchedByType(recipeRun.getChangeset().getAllResults(), runTime);
        }
        unneededOptOuts.checkOnTheSideLater("matchByTypeNotName", () -> {
            if (nameMatchingOnTheSide != null) {
                nameMatchingOnTheSide.assertMatchedByType(recipeRun.getChangeset().getAllResults(), runTime);
            }
        });

        if (emptySources != null) {
            emptySources.assertNoneThrow(specBySourceFile, parserBySourceSpec::get, relativeTo, ctx, recipeCtx, cycles);
        }
        if (unparsedSources != null) {
            unparsedSources.assertNoneThrow(runnableSourceFiles, recipeCtx, cycles);
        }
        unneededOptOuts.assertNoneUnneeded();
    }

    static void assertContentEquals(SourceFile sourceFile, String expected, String actual, String errorMessagePrefix) {
        try {
            try (InMemoryDiffEntry diffEntry = new InMemoryDiffEntry(
                    sourceFile.getSourcePath(),
                    sourceFile.getSourcePath(),
                    null,
                    expected,
                    actual,
                    emptySet()
            )) {
                assertThat(actual)
                        .as(errorMessagePrefix + " \"%s\":\n%s", sourceFile.getSourcePath(), diffEntry.getDiff())
                        .isEqualTo(expected);
            }
        } catch (LinkageError e) {
            // in case JGit fails to load properly
            assertThat(actual)
                    .as(errorMessagePrefix + " \"%s\"", sourceFile.getSourcePath())
                    .isEqualTo(expected);
        }
    }

    default void rewriteRun(SourceSpec<?>... sources) {
        rewriteRun(spec -> {
        }, sources);
    }

    default ExecutionContext defaultExecutionContext(SourceSpec<?>[] sourceSpecs) {
        InMemoryExecutionContext ctx = new InMemoryExecutionContext(t -> {
            if (t instanceof RecipeRunException) {
                Cursor cursor = ((RecipeRunException) t).getCursor();
                String location;
                try {
                    location = String.valueOf(cursor);
                } catch (RuntimeException e) {
                    t.addSuppressed(e);
                    location = cursor.getPathAsStream()
                            .map(v -> v.getClass().getSimpleName())
                            .collect(joining("->", "Cursor{", "}"));
                }
                fail("Failed to run recipe at " + location, t);
            }
            fail("Failed to parse sources or run recipe", t);
        });
        for (Consumer<ExecutionContext> customizer : defaultExecutionContextCustomizers.values()) {
            customizer.accept(ctx);
        }
        return ParsingExecutionContextView.view(ctx).setCharset(StandardCharsets.UTF_8);
    }

    @Override
    default Iterator<SourceSpec<?>> iterator() {
        return new Iterator<SourceSpec<?>>() {
            @Override
            public boolean hasNext() {
                return false;
            }

            @Override
            public SourceSpec<?> next() {
                throw new UnsupportedOperationException("RewriteTest is not intended to be iterated.");
            }
        };
    }

    default void validateRecipeNameAndDescription(Recipe recipe) {
        if (recipe instanceof CompositeRecipe) {
            for (Recipe childRecipe : recipe.getRecipeList()) {
                validateRecipeNameAndDescription(childRecipe);
            }
        } else {
            assertThat(recipe.getDisplayName()).as("%s display name should not end with a period.", recipe.getName()).doesNotEndWith(".");
            String description = recipe.getDescription();
            assertThat(description).as("%s description should not be null or empty", recipe.getName()).isNotEmpty();
            if (description.endsWith(")")) {
                String lastLine = description.substring(description.lastIndexOf('\n') + 1).trim();
                assertThat(lastLine).as("%s description not ending with a period should be because the description ends with a markdown list of pure links", recipe.getName()).startsWith("- [");
            } else {
                assertThat(description).as("%s description should end with a period.", recipe.getName()).endsWith(".");
            }
        }
    }

    default void validateRecipeOptions(Recipe recipe) {
        for (OptionDescriptor option : recipe.getDescriptor().getOptions()) {
            assertThat(option.getName())
                    .as("%s option `name` conflicts with the recipe's name. Please use a different field name for this option.", recipe.getName())
                    .isNotEqualTo("name");
        }
    }
}

class RewriteTestUtils {

    /**
     * Checks if a Kotlin recipe class has required options that will fail when
     * instantiated with null arguments via Jackson. This is because Jackson's
     * Kotlin module enforces non-nullability for Kotlin classes.
     * <p>
     * This check only applies to Kotlin classes since Java classes can have
     * null values for any parameter type.
     */
    static boolean isKotlinRecipeWithRequiredOptions(Class<?> recipeClass) {
        for (Annotation a : recipeClass.getDeclaredAnnotations()) {
            if ("kotlin.Metadata".equals(a.annotationType().getName())) {
                // Check for @Option fields with required=true (which is the default)
                for (Field field : recipeClass.getDeclaredFields()) {
                    Option option = field.getAnnotation(Option.class);
                    if (option != null && option.required()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * The parsers that might parse a source the recipe returned, the one that parsed it or that its source spec
     * names first, unless the recipe turned the source into a kind that parser doesn't make. A parser can make more
     * kinds than its builder declares, as Gradle's makes Kotlin sources of .gradle.kts files, so the kind of source
     * it made before the recipe ran counts too.
     */
    static List<Parser.Builder> parsersFor(SourceFile after,
                                           Map<SourceFile, SourceSpec<?>> specBySourceFile,
                                           Map<SourceSpec<?>, Parser.Builder> parserBySourceSpec,
                                           SourceSpec<?>[] sourceSpecs,
                                           List<Parser.Builder> specParsers) {
        Set<Parser.Builder> parsers = new LinkedHashSet<>();
        for (Map.Entry<SourceFile, SourceSpec<?>> entry : specBySourceFile.entrySet()) {
            Parser.Builder parser = parserBySourceSpec.get(entry.getValue());
            if (entry.getKey().getId().equals(after.getId()) && parser != null &&
                (entry.getKey().getClass() == after.getClass() || parser.getSourceFileType().isInstance(after))) {
                parsers.add(parser);
            }
        }
        for (SourceSpec<?> sourceSpec : sourceSpecs) {
            Parser.Builder parser = parserBySourceSpec.get(sourceSpec);
            if (sourceSpec.before == null && after.getSourcePath().equals(sourceSpec.getSourcePath()) &&
                parser != null &&
                (sourceSpec.sourceFileType.isInstance(after) || parser.getSourceFileType().isInstance(after))) {
                parsers.add(parser);
            }
        }
        // The recipe may have turned the source into another language, as when converting Java to Kotlin
        List<Parser.Builder> candidates = new ArrayList<>(parserBySourceSpec.values());
        candidates.addAll(specParsers);
        for (Parser.Builder candidate : candidates) {
            if (candidate.getSourceFileType().isInstance(after)) {
                parsers.add(candidate);
            }
        }
        parsers.remove(null);
        return new ArrayList<>(parsers);
    }

    /**
     * The parsers to parse a source the recipe returned with: the test's after parsers of the DSL of the parser
     * that {@link #parsersFor} chooses first, then the parsers it chooses, which are all of them in a test without
     * an after parser. Parsers of two DSLs can make the same kind of source, as Gradle's and Groovy's do, so the
     * kind alone doesn't tell which one an after parser is for. It has to where {@link #parsersFor} chooses none,
     * as for a source the recipe turned into a language that no parser of the test's input makes.
     */
    static List<Parser.Builder> afterParsersFor(SourceFile after, List<Parser.Builder> specAfterParsers,
                                                Function<SourceFile, List<Parser.Builder>> parsersFor) {
        List<Parser.Builder> inputParsers = parsersFor.apply(after);
        List<Parser.Builder> parsers = new ArrayList<>();
        for (Parser.Builder afterParser : specAfterParsers) {
            if (inputParsers.isEmpty() ? afterParser.getSourceFileType().isInstance(after) :
                    afterParser.getDslName().equals(inputParsers.get(0).getDslName())) {
                parsers.add(afterParser);
            }
        }
        parsers.addAll(inputParsers);
        return parsers;
    }

    /**
     * Fails for an after parser that parses nothing, which is one that {@code afterParsersFor} gives first for none
     * of the recipe's output and none of the sources it left unchanged. The test's author expects the output to be
     * checked with it, while the checks go on using the input's parser.
     *
     * @param afterParsers The after parsers of the test method. Those of the test class serve many tests, of which
     *                     some can have nothing for them to parse.
     * @param sources      The sources the recipe ran on.
     */
    static void assertAfterParsersParse(List<Parser.Builder> afterParsers,
                                        Function<SourceFile, List<Parser.Builder>> afterParsersFor,
                                        List<Result> results, List<SourceFile> sources) {
        if (afterParsers.isEmpty()) {
            return;
        }
        Set<Parser.Builder> parsing = new HashSet<>();
        for (SourceFile source : TreeShapes.current(results, sources)) {
            List<Parser.Builder> parsers = afterParsersFor.apply(source);
            if (!parsers.isEmpty()) {
                parsing.add(parsers.get(0));
            }
        }
        for (Parser.Builder afterParser : afterParsers) {
            if (parsing.contains(afterParser)) {
                continue;
            }
            fail("The test's after parser of " + afterParser.getDslName() + " sources parses nothing, which leaves " +
                 "the recipe's output to the parser of its input. None of the test's sources and none of the " +
                 "recipe's output is in its language, or an after parser before it is for the same language.");
        }
    }

    /**
     * Validates that printing a source the test parsed yields its text, and that its whitespace holds only whitespace.
     */
    static void validatePrinting(SourceFile sourceFile, Parser.Input input, Parser parser,
                                 PrintOutputCapture<ExecutionContext> out, TypeValidation validation,
                                 ExecutionContext ctx) {
        if (validation.parseAndPrintEquality()) {
            // EncodingDetectingInputStream strips BOM from expected
            String expected = StringUtils.readFully(input.getSource(ctx), parser.getCharset(ctx));
            String actual = sourceFile.printAll(out.clone());

            // Strip BOM from actual for comparison, but verify it matches charsetBomMarked flag
            boolean actualHasBom = actual.startsWith("\uFEFF");
            if (actualHasBom) {
                actual = actual.substring(1);
            }
            if (sourceFile.isCharsetBomMarked() && !actualHasBom) {
                fail("Source file was parsed with a BOM (charsetBomMarked=true) but printing did not restore it.");
            } else if (!sourceFile.isCharsetBomMarked() && actualHasBom) {
                fail("Source file was parsed without a BOM (charsetBomMarked=false) but printing added one.");
            }
            RewriteTest.assertContentEquals(
                    sourceFile,
                    expected,
                    actual,
                    "When parsing and printing the source code back to text without modifications, " +
                    "the printed source didn't match the original source code. This means there is a bug in the " +
                    "parser implementation itself. Please open an issue to report this, providing a sample of the " +
                    "code that generated this error."
            );
        }
        if (!validation.allowNonWhitespaceInWhitespace()) {
            try {
                WhitespaceValidationService service = sourceFile.service(WhitespaceValidationService.class);
                SourceFile whitespaceValidated = (SourceFile) service.getVisitor().visit(sourceFile, ctx);
                if (whitespaceValidated != null && whitespaceValidated != sourceFile) {
                    fail("Source file was parsed into an LST that contains non-whitespace characters in its " +
                         "whitespace. This is indicative of a bug in the parser. \n" + whitespaceValidated.printAll());
                }
            } catch (UnsupportedOperationException e) {
                // Language/parser does not provide whitespace validation and that's OK for now
            }
        }
    }

    static boolean groupSourceSpecsByParser(List<Parser.Builder> parserBuilders, Map<Parser.Builder, List<SourceSpec<?>>> sourceSpecsByParser, SourceSpec<?> sourceSpec) {
        for (Map.Entry<Parser.Builder, List<SourceSpec<?>>> entry : sourceSpecsByParser.entrySet()) {
            if (entry.getKey().getSourceFileType().equals(sourceSpec.sourceFileType) && sourceSpec.getParser().getClass().isAssignableFrom(entry.getKey().getClass())) {
                entry.getValue().add(sourceSpec);
                return true;
            }
        }
        for (Parser.Builder parser : parserBuilders) {
            if (parser.getSourceFileType().equals(sourceSpec.sourceFileType)) {
                sourceSpecsByParser.computeIfAbsent(parser, p -> new ArrayList<>()).add(sourceSpec);
                return true;
            }
        }
        return false;
    }
}
