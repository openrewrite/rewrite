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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.ValidationException;
import org.openrewrite.config.Environment;
import org.openrewrite.config.OptionDescriptor;
import org.openrewrite.internal.RecipeLoader;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.javascript.table.NodeDependencyEditsDeclined;
import org.openrewrite.javascript.table.NodeDependencyProtocolsSkipped;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.javascript.Assertions.nodeResolutionResult;
import static org.openrewrite.javascript.Assertions.packageJson;
import static org.openrewrite.javascript.Assertions.packageLock;
import static org.openrewrite.javascript.Assertions.pnpmLock;
import static org.openrewrite.yaml.Assertions.yaml;

class EditDependenciesTogetherTest implements RewriteTest {

    private static final String REGISTRY = "https://registry.npmjs.org/";

    // the peer dependencies of each published version
    private static final Map<String, Map<String, Map<String, String>>> PUBLISHED = Map.of(
      "@angular/core", Map.of("7.2.16", Map.of(), "8.2.14", Map.of()),
      "@angular/http", Map.of("7.2.16", Map.of("@angular/core", "7.2.16")),
      "@angular/localize", Map.of("8.2.14", Map.of("@angular/core", "8.2.14")),
      "@ngrx/store", Map.of("7.4.0", Map.of("@angular/core", "^7.0.0")),
      "@fastify/cors", Map.of("7.0.0", Map.of("fastify", "^4.0.0")),
      "fastify", Map.of("3.29.5", Map.of(), "4.29.1", Map.of()),
      "fastify-cors", Map.of("6.1.0", Map.of("fastify", "^3.0.0")));

    private static final Recipe UPGRADE_CORE =
      new UpgradeDependencyVersions(Map.of("@angular/core", "8.2.14"), null);
    private static final Recipe REMOVE_HTTP = new RemoveDependency("@angular/http", null);
    private static final Recipe ADD_LOCALIZE = new AddDependency("@angular/localize", "8.2.14", null);
    private static final Recipe ADD_UNPUBLISHED =
      new AddDependency("unpublished", "1.0.0", null, List.of("@ngrx/store"));
    private static final Recipe UPGRADE_FASTIFY = new UpgradeDependencyVersion("fastify", null, "4.29.1");
    private static final Recipe RENAME_CORS = new ChangeDependency("fastify-cors", "@fastify/cors", "7.0.0", null);

    @Override
    public void defaults(RecipeSpec spec) {
        spec.executionContext(registry())
          // the npm recipes cache parsed catalogs behind soft references, and parse them again once collected
          .recipeQualityValidation(RecipeQualityValidation.builder().lightweightAccumulators(false).build());
    }

    @DocumentExample
    @Test
    void removesThePackageThatWouldBlockTheUpgrade() {
        rewriteRun(
          spec -> spec.recipe(together(UPGRADE_CORE, REMOVE_HTTP))
            .afterRecipe(run -> assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).isEmpty()),
          packageJson(manifest("@angular/core", "7.2.16", "@angular/http", "7.2.16"),
            manifest("@angular/core", "8.2.14"), nodeResolutionResult(PackageManager.Npm)),
          packageLock(lock("@angular/core", "7.2.16", "@angular/http", "7.2.16"),
            lock("@angular/core", "8.2.14"), s -> s.noTrim())
        );
    }

    @Test
    void removesTheBlockingPackageListedFirst() {
        accepts(together(REMOVE_HTTP, UPGRADE_CORE),
          new String[]{"@angular/core", "7.2.16", "@angular/http", "7.2.16"},
          new String[]{"@angular/core", "8.2.14"});
    }

    @Test
    void addsAPackageThatNeedsTheUpgrade() {
        String[] before = {"@angular/core", "7.2.16"};
        rejects(ADD_LOCALIZE, before);
        accepts(together(UPGRADE_CORE, ADD_LOCALIZE), before,
          new String[]{"@angular/core", "8.2.14", "@angular/localize", "8.2.14"});
    }

    @Test
    void renamesAPackageThatNeedsTheUpgrade() {
        String[] before = {"fastify", "3.29.5", "fastify-cors", "6.1.0"};
        rejects(UPGRADE_FASTIFY, before);
        rejects(RENAME_CORS, before);
        accepts(together(UPGRADE_FASTIFY, RENAME_CORS), before,
          new String[]{"fastify", "4.29.1", "@fastify/cors", "7.0.0"});
    }

    @Test
    void theUpgradeAloneIsRejected() {
        rejects(UPGRADE_CORE, "@angular/core", "7.2.16", "@angular/http", "7.2.16");
    }

    @Test
    void editsNothingWhenAnotherPackageBlocksTheUpgrade() {
        rejects(together(UPGRADE_CORE, REMOVE_HTTP),
          "@angular/core", "7.2.16", "@angular/http", "7.2.16", "@ngrx/store", "7.4.0");
    }

    @Test
    void separateRecipesLeaveTheRemovalBehindWhenTheUpgradeIsRejected() {
        String[] before = {"@angular/core", "7.2.16", "@angular/http", "7.2.16", "@ngrx/store", "7.4.0"};
        String[] removed = {"@angular/core", "7.2.16", "@ngrx/store", "7.4.0"};
        rewriteRun(
          spec -> spec.recipes(REMOVE_HTTP, UPGRADE_CORE),
          packageJson(manifest(before), null, nodeResolutionResult(PackageManager.Npm),
            s -> s.after(actual -> {
                assertThat(actual).contains("dependency edits were not made")
                  .endsWith(manifest(removed).trim());
                return actual;
            })),
          packageLock(lock(before), null, s -> s.noTrim()
            .after(actual -> {
                assertThat(actual).endsWith(lock(removed));
                return actual;
            }))
        );
    }

    @Test
    void appliesOnlyIfDeclaringToEveryEdit() {
        rewriteRun(
          spec -> spec.recipe(new EditDependenciesTogether(edits(REMOVE_HTTP, ADD_LOCALIZE), null,
            List.of("@angular/core"))),
          packageJson(manifest("@angular/http", "7.2.16"), null, nodeResolutionResult(PackageManager.Npm),
            s -> s.path("lib/package.json")),
          packageJson(manifest("@angular/core", "8.2.14", "@angular/http", "7.2.16"),
            manifest("@angular/core", "8.2.14", "@angular/localize", "8.2.14"),
            nodeResolutionResult(PackageManager.Npm), s -> s.path("app/package.json"))
        );
    }

    @Test
    void appliesTheConditionOfAnEditToThatEditOnly() {
        rewriteRun(
          spec -> spec.recipe(together(UPGRADE_CORE,
            new AddDependency("@angular/localize", "8.2.14", null, List.of("@angular/http")))),
          packageJson(manifest("@angular/core", "7.2.16"), manifest("@angular/core", "8.2.14"),
            nodeResolutionResult(PackageManager.Npm))
        );
    }

    @Test
    void anEditWithNothingToDoDoesNotStopTheOthers() {
        rewriteRun(
          spec -> spec.recipe(together(UPGRADE_CORE, REMOVE_HTTP)),
          packageJson(manifest("@angular/core", "7.2.16"), manifest("@angular/core", "8.2.14"),
            nodeResolutionResult(PackageManager.Npm), s -> s.path("app/package.json")),
          packageJson(manifest("@angular/http", "7.2.16", "fastify", "4.29.1"), manifest("fastify", "4.29.1"),
            nodeResolutionResult(PackageManager.Npm), s -> s.path("lib/package.json"))
        );
    }

    @Test
    void editsNothingWhenOneOfTheEditsIsDeclined() {
        String manifest = """
          {
            "name": "app",
            "dependencies": {
              "@angular/core": "7.2.16"
            },
            "devDependencies": []
          }
          """;
        rewriteRun(
          spec -> spec
            .recipe(together(UPGRADE_CORE, new AddDependency("@angular/localize", "8.2.14", "devDependencies")))
            .afterRecipe(run -> assertThat(run.getDataTableRows(NodeDependencyEditsDeclined.class)).singleElement()
              .satisfies(row -> assertThat(row.getPackageName()).isEqualTo("@angular/localize"))),
          packageJson(manifest, null, nodeResolutionResult(PackageManager.Npm),
            s -> s.after(actual -> {
                assertThat(actual)
                  .contains("dependency edits were not made, as one of them cannot be: `devDependencies` is not an object")
                  .endsWith(manifest.trim());
                return actual;
            }))
        );
    }

    @Test
    void editsNothingWhenAPackageCannotBeRenamed() {
        String manifest = manifest("fastify", "3.29.5", "fastify-cors", "github:fastify/fastify-cors");
        rewriteRun(
          spec -> spec
            .recipe(together(UPGRADE_FASTIFY, new ChangeDependency("fastify-cors", "@fastify/cors", null, null)))
            .afterRecipe(run -> assertThat(run.getDataTableRows(NodeDependencyProtocolsSkipped.class)).singleElement()
              .satisfies(row -> assertThat(row.getPackageName()).isEqualTo("fastify-cors"))),
          packageJson(manifest, null, nodeResolutionResult(PackageManager.Npm),
            s -> s.after(actual -> {
                assertThat(actual)
                  .contains("dependency edits were not made, as one of them cannot be: fastify-cors is declared as")
                  .endsWith(manifest.trim());
                return actual;
            }))
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"github:angular/core#7.2.16", "file:../core", "npm:@fork/core@7.2.16", "catalog:"})
    void editsNothingWhenAPackageCannotBeUpgraded(String declared) {
        String manifest = manifest("@angular/core", declared, "@angular/http", "7.2.16");
        rewriteRun(
          spec -> spec.recipe(together(UPGRADE_CORE, REMOVE_HTTP))
            .afterRecipe(run -> assertThat(run.getDataTableRows(NodeDependencyProtocolsSkipped.class)).singleElement()
              .satisfies(row -> assertThat(row.getPackageName()).isEqualTo("@angular/core"))),
          packageJson(manifest, null, nodeResolutionResult(PackageManager.Npm),
            s -> s.after(actual -> {
                assertThat(actual)
                  .contains("dependency edits were not made, as one of them cannot be: " +
                            "@angular/core is declared as `" + declared + "`, which cannot be upgraded")
                  .endsWith(manifest.trim());
                return actual;
            }))
        );
    }

    @Test
    void editsNothingWhenAPackageMatchingAPatternCannotBeUpgraded() {
        String manifest = manifest("@angular/core", "workspace:*", "@angular/localize", "7.2.16", "fastify", "3.29.5");
        rewriteRun(
          spec -> spec.recipe(together(new UpgradeDependencyVersions(Map.of("@angular/*", "8.2.14"), null),
            new RemoveDependency("fastify", null))),
          packageJson(manifest, null, nodeResolutionResult(PackageManager.Pnpm),
            s -> s.after(actual -> {
                assertThat(actual)
                  .contains("dependency edits were not made, as one of them cannot be: " +
                            "@angular/core is declared as `workspace:*`")
                  .endsWith(manifest.trim());
                return actual;
            }))
        );
    }

    @Test
    void aCatalogEntryAtTheNewVersionDoesNotStopTheOtherEdits() {
        rewriteRun(
          spec -> spec.recipe(together(UPGRADE_CORE, REMOVE_HTTP)),
          packageJson(manifest("@angular/core", "catalog:", "@angular/http", "7.2.16"),
            manifest("@angular/core", "catalog:"), nodeResolutionResult(PackageManager.Pnpm)),
          yaml(
            """
              packages:
                - "."
              catalog:
                "@angular/core": 8.2.14
              """,
            s -> s.path("pnpm-workspace.yaml"))
        );
    }

    @Test
    void editsNoCatalogWhenOneOfTheEditsIsDeclined() {
        String manifest = """
          {
            "name": "app",
            "dependencies": {
              "@angular/core": "catalog:"
            },
            "devDependencies": []
          }
          """;
        rewriteRun(
          spec -> spec
            .recipe(together(UPGRADE_CORE, new AddDependency("@angular/localize", "8.2.14", "devDependencies"))),
          packageJson(manifest, null, nodeResolutionResult(PackageManager.Pnpm),
            s -> s.after(actual -> {
                assertThat(actual).contains("dependency edits were not made").endsWith(manifest.trim());
                return actual;
            })),
          yaml(
            """
              packages:
                - "."
              catalog:
                "@angular/core": 7.2.16
              """,
            s -> s.path("pnpm-workspace.yaml"))
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "b"})
    void editsNoProjectRelyingOnACatalogEditThatIsUndone(String rejected) {
        rewriteRun(
          spec -> spec.recipe(together(UPGRADE_CORE, REMOVE_HTTP, ADD_UNPUBLISHED))
            .afterRecipe(run -> assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class))
              .extracting(NodeLockRegenerationFailures.Row::getSourcePath)
              .containsExactlyInAnyOrder("packages/a/package.json", "packages/b/package.json")),
          Stream.concat(
            Stream.of("a", "b").flatMap(name -> {
                String[] dependencies = catalogProject(name.equals(rejected));
                return Stream.of(
                  rejectedManifest(name, dependencies),
                  name.equals(rejected) ? rejectedLock(name, "7.2.16", dependencies) :
                    pnpmLock(unsharedLock("7.2.16", dependencies), null,
                      s -> s.noTrim().path("packages/" + name + "/pnpm-lock.yaml")));
            }),
            Stream.of(
              packageJson(manifest("@angular/core", "7.2.16", "@angular/http", "7.2.16"),
                manifest("@angular/core", "8.2.14"), nodeResolutionResult(PackageManager.Pnpm),
                s -> s.path("packages/c/package.json")),
              pnpmLock(unsharedLock("7.2.16", "@angular/core", "7.2.16", "@angular/http", "7.2.16"),
                unsharedLock("8.2.14", "@angular/core", "8.2.14"),
                s -> s.noTrim().path("packages/c/pnpm-lock.yaml")),
              unsharedWorkspace("7.2.16"))).toArray(SourceSpecs[]::new)
        );
    }

    @Test
    void aRecipeOfItsOwnEditsAProjectWhoseCatalogEditIsUndone() {
        String[] rejected = {"@angular/core", "catalog:", "@ngrx/store", "7.4.0"};
        String[] before = {"@angular/core", "catalog:", "fastify", "3.29.5"};
        String[] after = {"@angular/core", "catalog:", "fastify", "4.29.1"};
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersions(
            Map.of("@angular/core", "8.2.14", "@ngrx/store", "99.0.0", "fastify", "4.29.1"), null)),
          rejectedManifest("a", rejected),
          rejectedLock("a", "7.2.16", rejected),
          packageJson(manifest(before), manifest(after), nodeResolutionResult(PackageManager.Pnpm),
            s -> s.path("packages/b/package.json")),
          pnpmLock(unsharedLock("7.2.16", before), unsharedLock("7.2.16", after),
            s -> s.noTrim().path("packages/b/pnpm-lock.yaml")),
          unsharedWorkspace("7.2.16")
        );
    }

    @Test
    void editsAProjectWhoseCatalogEntryWasAtTheNewVersionWhenAnotherIsRejected() {
        rewriteRun(
          spec -> spec.recipe(together(UPGRADE_CORE, REMOVE_HTTP, ADD_UNPUBLISHED)),
          rejectedManifest("a", catalogProject(true)),
          rejectedLock("a", "8.2.14", catalogProject(true)),
          packageJson(manifest(catalogProject(false)), manifest("@angular/core", "catalog:"),
            nodeResolutionResult(PackageManager.Pnpm), s -> s.path("packages/b/package.json")),
          pnpmLock(unsharedLock("8.2.14", catalogProject(false)), unsharedLock("8.2.14", "@angular/core", "catalog:"),
            s -> s.noTrim().path("packages/b/pnpm-lock.yaml")),
          unsharedWorkspace("8.2.14")
        );
    }

    @CsvSource(delimiter = '|', textBlock = """
      pnpm       | catalog-compose-plain-member-and-root       | is-number | ^7.0.0 | wrappy    | 1.0.2
      yarn-berry | catalog-compose-entry-then-member           | ms        | 2.1.3  | is-number | ^7.0.0
      bun        | catalog-workspaces-catalog-two-entries-edit | is-number | ^7.0.0 | ms        | 2.1.3
      """)
    @ParameterizedTest(name = "{0}/{1}")
    void editsCatalogsAndMembersInEveryVisitOrder(String family, String scenario, String first, String firstVersion,
                                                  String second, String secondVersion) {
        CatalogRecording recording = new CatalogRecording(family, scenario);
        Recipe recipe = together(new UpgradeDependencyVersion(first, null, firstVersion),
          new UpgradeDependencyVersion(second, null, secondVersion));
        rewriteRun(spec -> spec.recipe(recipe).executionContext(recording.ctx()), recording.sources());
        recording.assertEveryVisitOrder(recipe);
    }

    @Test
    void loadsFromYaml() {
        rewriteRun(
          spec -> spec.recipeFromYaml(
            """
              type: specs.openrewrite.org/v1beta/recipe
              name: test.UpgradeCore
              displayName: Upgrade `@angular/core`
              description: Upgrades a package and removes one that the upgrade leaves behind.
              recipeList:
                - org.openrewrite.javascript.EditDependenciesTogether:
                    edits:
                      - recipe: org.openrewrite.javascript.UpgradeDependencyVersions
                        options:
                          versions:
                            "@angular/core": 8.2.14
                      - recipe: org.openrewrite.javascript.RemoveDependency
                        options:
                          packageName: "@angular/http"
              """,
            "test.UpgradeCore"),
          packageJson(manifest("@angular/core", "7.2.16", "@angular/http", "7.2.16"),
            manifest("@angular/core", "8.2.14"), nodeResolutionResult(PackageManager.Npm))
        );
    }

    static Stream<List<Map<String, Object>>> refused() {
        return Stream.of(
          List.of(),
          singletonList(null),
          List.of(Map.of("options", Map.of("packageName", "@angular/http"))),
          List.of(Map.of("recipe", RemoveDependency.class.getName(), "options", "packageName=@angular/http")),
          // a required option of an edit is missing
          List.of(Map.of("recipe", RemoveDependency.class.getName())),
          List.of(Map.of("recipe", UpgradeDependencyVersions.class.getName(), "options", Map.of("versions", "8.x"))),
          edits(new RemoveDependency("@angular/http", null, List.of("@angular/http"))),
          // the same package
          edits(UPGRADE_CORE, new RemoveDependency("@angular/core", null)),
          edits(new UpgradeDependencyVersion(null, "@angular/*", "8.x"), REMOVE_HTTP),
          edits(RENAME_CORS, new AddDependency("@fastify/cors", "7.0.0", null)),
          edits(RENAME_CORS, new RemoveDependency("fastify-cors", null)),
          edits(new RemoveDependency("fastify", "dependencies"),
            new AddDependency("fastify", "4.29.1", "devDependencies"))
        );
    }

    @MethodSource
    @ParameterizedTest
    void refused(List<Map<String, Object>> edits) {
        EditDependenciesTogether recipe = new EditDependenciesTogether(edits, null, null);
        assertThat(recipe.validate().isInvalid()).isTrue();
        assertThatThrownBy(() -> recipe.getInitialValue(new InMemoryExecutionContext()))
          .isInstanceOf(ValidationException.class);
    }

    @Test
    void refusesARecipeThatDoesNotEditDependenciesWithoutInstantiatingIt() {
        for (String name : List.of(UpgradeTransitiveDependencyVersion.class.getName(), Unsupported.class.getName(),
          EditDependenciesTogether.class.getName(), "no.such.Recipe")) {
            assertThat(new EditDependenciesTogether(List.of(Map.of("recipe", name, "options", Map.of())), null, null)
              .validate().failures()).singleElement()
              .satisfies(failure -> assertThat(failure.getMessage()).contains(name)
                .contains("cannot be edited together").contains(RemoveDependency.class.getName()));
        }
        assertThat(Unsupported.instantiated).isFalse();
    }

    @Test
    void namesTheEditsOfTheSamePackage() {
        assertThat(together(new UpgradeDependencyVersion(null, "@angular/*", "8.x"), REMOVE_HTTP).validate().failures())
          .singleElement().satisfies(failure -> assertThat(failure.getMessage())
            .contains("@angular/*", UpgradeDependencyVersion.class.getName(), "@angular/http",
              RemoveDependency.class.getName()));
    }

    @Test
    void namesUnlessImportingAsNotSupported() {
        assertThat(together(new RemoveDependency("@angular/http", null, List.of("@angular/http"))).validate().failures())
          .singleElement().satisfies(failure -> assertThat(failure.getMessage()).contains("unlessImporting"));
        assertThat(together(new RemoveDependency("@angular/http", null, List.of())).validate().isValid()).isTrue();
    }

    @Test
    void refusesAnEditThatContradictsReconcileNpmPeerDependencies() {
        List<Map<String, Object>> reconciling =
          edits(new UpgradeDependencyVersions(Map.of("fastify", "4.x"), true), REMOVE_HTTP);
        List<Map<String, Object>> notReconciling =
          edits(new UpgradeDependencyVersions(Map.of("fastify", "4.x"), false), REMOVE_HTTP);
        assertThat(new EditDependenciesTogether(reconciling, true, null).validate().isValid()).isTrue();
        assertThat(new EditDependenciesTogether(notReconciling, null, null).validate().isValid()).isTrue();
        assertThat(new EditDependenciesTogether(reconciling, null, null).validate().isInvalid()).isTrue();
        assertThat(new EditDependenciesTogether(notReconciling, true, null).validate().isInvalid()).isTrue();
    }

    @Test
    void loadsAsHostsLoadRecipes() {
        Map<String, Object> options = Map.of("edits", edits(UPGRADE_CORE, REMOVE_HTTP),
          "reconcileNpmPeerDependencies", true, "onlyIfDeclaring", List.of("@angular/core"));
        EditDependenciesTogether expected = new EditDependenciesTogether(edits(UPGRADE_CORE, REMOVE_HTTP), true,
          List.of("@angular/core"));
        String name = EditDependenciesTogether.class.getName();
        for (Recipe loaded : List.of(
          new RecipeLoader(null).load(name, options),
          new RecipeLoader(null).load(name, null).withOptions(options),
          Environment.builder().scanRuntimeClasspath("org.openrewrite.javascript").build().activateRecipes(name)
            .withOptions(options))) {
            assertThat(loaded).isEqualTo(expected);
            assertThat(loaded.validate().isValid()).isTrue();
            assertThat(loaded.getDescriptor().getOptions()).filteredOn(o -> "edits".equals(o.getName()))
              .extracting(OptionDescriptor::getValue).containsExactly(expected.getEdits());
        }
    }

    public static class Unsupported extends Recipe {
        static boolean instantiated;

        public Unsupported() {
            instantiated = true;
        }

        @Override
        public String getDisplayName() {
            return "Unsupported";
        }

        @Override
        public String getDescription() {
            return "Does not edit dependencies.";
        }
    }

    private void accepts(Recipe recipe, String[] before, String[] after) {
        rewriteRun(
          spec -> spec.recipe(recipe)
            .afterRecipe(run -> assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).isEmpty()),
          packageJson(manifest(before), manifest(after), nodeResolutionResult(PackageManager.Npm)),
          packageLock(lock(before), lock(after), s -> s.noTrim())
        );
    }

    private void rejects(Recipe recipe, String... before) {
        rewriteRun(
          spec -> spec.recipe(recipe)
            .afterRecipe(run -> assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).singleElement()
              .satisfies(row -> assertThat(row.getReason()).isEqualTo("PEER_CONFLICT"))),
          packageJson(manifest(before), null, nodeResolutionResult(PackageManager.Npm),
            s -> s.after(actual -> {
                assertThat(actual).contains("dependency edits were not made")
                  .endsWith(manifest(before).trim());
                return actual;
            })),
          packageLock(lock(before), null, s -> s.noTrim()
            .after(actual -> {
                assertThat(actual).contains("dependency edits were not made")
                  .endsWith(lock(before));
                return actual;
            }))
        );
    }

    // @ngrx/store has ADD_UNPUBLISHED add a package the registry does not hold
    private static String[] catalogProject(boolean rejected) {
        return rejected ?
          new String[]{"@angular/core", "catalog:", "@angular/http", "7.2.16", "@ngrx/store", "7.4.0"} :
          new String[]{"@angular/core", "catalog:", "@angular/http", "7.2.16"};
    }

    private static SourceSpecs rejectedManifest(String name, String... dependencies) {
        return packageJson(manifest(dependencies), null, nodeResolutionResult(PackageManager.Pnpm),
          s -> s.path("packages/" + name + "/package.json").after(actual -> {
              assertThat(actual).contains("dependency edits were not made")
                .endsWith(manifest(dependencies).trim());
              return actual;
          }));
    }

    // a YAML document carries the warning in its markers only
    private static SourceSpecs rejectedLock(String name, String coreVersion, String... dependencies) {
        String lock = unsharedLock(coreVersion, dependencies);
        return pnpmLock(lock, null, s -> s.noTrim().path("packages/" + name + "/pnpm-lock.yaml").after(actual -> {
            assertThat(actual).isEqualTo(lock);
            return actual;
        }));
    }

    private static SourceSpecs unsharedWorkspace(String coreVersion) {
        return yaml(
          """
            packages:
              - packages/*
            sharedWorkspaceLockfile: false
            catalog:
              "@angular/core": %s
            """.formatted(coreVersion),
          s -> s.path("pnpm-workspace.yaml"));
    }

    // the lock of one project, whose catalog holds @angular/core when it declares that from it
    private static String unsharedLock(String coreVersion, String... nameAndSpecifiers) {
        StringBuilder dependencies = new StringBuilder();
        StringBuilder packages = new StringBuilder();
        StringBuilder snapshots = new StringBuilder();
        for (int i = 0; i < nameAndSpecifiers.length; i += 2) {
            String name = nameAndSpecifiers[i];
            String specifier = nameAndSpecifiers[i + 1];
            String version = "catalog:".equals(specifier) ? coreVersion : specifier;
            String peer = PUBLISHED.get(name).get(version).get("@angular/core");
            String resolved = version + (peer == null ? "" : "(@angular/core@" + coreVersion + ")");
            dependencies.append("\n      ").append(quoted(name)).append(":\n        specifier: ").append(quoted(specifier))
              .append("\n        version: ").append(resolved);
            packages.append("\n  ").append(quoted(name + "@" + version))
              .append(":\n    resolution: {integrity: ").append(integrity(name, version)).append("}\n")
              .append(peer == null ? "" : "    peerDependencies:\n      '@angular/core': " + peer + "\n");
            snapshots.append("\n  ").append(quoted(name + "@" + resolved))
              .append(peer == null ? ": {}\n" : ":\n    dependencies:\n      '@angular/core': " + coreVersion + "\n");
        }
        String catalogs = !List.of(nameAndSpecifiers).contains("catalog:") ? "" : """

          catalogs:
            default:
              '@angular/core':
                specifier: %s
                version: %s
          """.formatted(coreVersion, coreVersion);
        return """
          lockfileVersion: '9.0'

          settings:
            autoInstallPeers: true
            excludeLinksFromLockfile: false
          %s
          importers:

            .:
              dependencies:%s

          packages:
          %s
          snapshots:
          %s""".formatted(catalogs, dependencies, packages, snapshots);
    }

    // pnpm quotes only what YAML would read otherwise
    private static String quoted(String scalar) {
        return scalar.startsWith("@") || scalar.endsWith(":") ? "'" + scalar + "'" : scalar;
    }

    private static EditDependenciesTogether together(Recipe... recipes) {
        return new EditDependenciesTogether(edits(recipes), null, null);
    }

    private static List<Map<String, Object>> edits(Recipe... recipes) {
        List<Map<String, Object>> edits = new ArrayList<>();
        for (Recipe recipe : recipes) {
            Map<String, Object> options = new LinkedHashMap<>();
            for (OptionDescriptor option : recipe.getDescriptor().getOptions()) {
                if (option.getValue() != null) {
                    options.put(option.getName(), option.getValue());
                }
            }
            edits.add(Map.of("recipe", recipe.getName(), "options", options));
        }
        return edits;
    }

    private static String manifest(String... nameAndVersions) {
        return """
          {
            "name": "app",
            "version": "1.0.0",
            "dependencies": {
          %s
            }
          }
          """.formatted(members("    ", nameAndVersions));
    }

    // npm sorts what it locks by name
    private static String lock(String... nameAndVersions) {
        Map<String, String> locked = new TreeMap<>();
        for (int i = 0; i < nameAndVersions.length; i += 2) {
            locked.put(nameAndVersions[i], nameAndVersions[i + 1]);
        }
        StringBuilder packages = new StringBuilder();
        for (Map.Entry<String, String> entry : locked.entrySet()) {
            String name = entry.getKey();
            String version = entry.getValue();
            String[] peers = pairs(PUBLISHED.get(name).get(version));
            packages.append("""
              ,
                  "node_modules/%s": {
                    "version": "%s",
                    "resolved": "%s",
                    "integrity": "%s"%s
                  }""".formatted(name, version, tarball(name, version), integrity(name, version),
              peers.length == 0 ? "" : """
                ,
                      "peerDependencies": {
                %s
                      }""".formatted(members("        ", peers))));
        }
        return """
          {
            "name": "app",
            "version": "1.0.0",
            "lockfileVersion": 3,
            "requires": true,
            "packages": {
              "": {
                "name": "app",
                "version": "1.0.0",
                "dependencies": {
          %s
                }
              }%s
            }
          }
          """.formatted(members("        ", pairs(locked)), packages);
    }

    private static String[] pairs(Map<String, String> map) {
        return map.entrySet().stream().flatMap(e -> Stream.of(e.getKey(), e.getValue())).toArray(String[]::new);
    }

    private static String members(String indent, String... nameAndValues) {
        StringBuilder members = new StringBuilder();
        for (int i = 0; i < nameAndValues.length; i += 2) {
            members.append(i == 0 ? "" : ",\n").append(indent)
              .append('"').append(nameAndValues[i]).append("\": \"").append(nameAndValues[i + 1]).append('"');
        }
        return members.toString();
    }

    private static String tarball(String name, String version) {
        return REGISTRY + name + "/-/" + name.substring(name.lastIndexOf('/') + 1) + "-" + version + ".tgz";
    }

    private static String integrity(String name, String version) {
        return "sha512-" + name.substring(name.lastIndexOf('/') + 1).replace("-", "") + version.replace(".", "") + "==";
    }

    private static ExecutionContext registry() {
        HttpSender http = request -> {
            String body = packument(request.getUrl().toString());
            return new HttpSender.Response(body == null ? 404 : 200,
              new ByteArrayInputStream((body == null ? "" : body).getBytes(StandardCharsets.UTF_8)), () -> {
            });
        };
        ExecutionContext ctx = new InMemoryExecutionContext(t -> {
            throw new RuntimeException(t);
        });
        HttpSenderExecutionContextView.view(ctx).setHttpSender(http);
        NodeExecutionContextView.view(ctx).setRegistries(singletonList(
          new NodeRegistry(null, REGISTRY, null, null, null, null, false, null, true, false)));
        return ctx;
    }

    private static @Nullable String packument(String url) {
        String route = url.substring(REGISTRY.length()).replace("%2f", "/").replace("%2F", "/");
        for (Map.Entry<String, Map<String, Map<String, String>>> published : PUBLISHED.entrySet()) {
            String name = published.getKey();
            Map<String, Object> versions = new LinkedHashMap<>();
            Map<String, Object> time = new LinkedHashMap<>();
            published.getValue().forEach((version, peers) -> {
                versions.put(version, Map.of("name", name, "version", version, "peerDependencies", peers,
                  "dist", Map.of("tarball", tarball(name, version), "integrity", integrity(name, version))));
                time.put(version, "2019-01-01T00:00:00.000Z");
            });
            Object body = route.equals(name) ? Map.of("name", name, "versions", versions, "time", time,
              "dist-tags", Map.of("latest", Collections.max(versions.keySet()))) :
              route.startsWith(name + "/") ? versions.get(route.substring(name.length() + 1)) : null;
            if (body != null) {
                try {
                    return new ObjectMapper().writeValueAsString(body);
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        return null;
    }
}
