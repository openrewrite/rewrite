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
package org.openrewrite.config;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.*;
import org.openrewrite.marketplace.*;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.text.ChangeText;
import org.openrewrite.text.PlainTextVisitor;
import org.openrewrite.text.PlainText;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.test.SourceSpecs.text;

/**
 * A recipe JAR's declarative recipe can name, with options, a recipe that is not a class on the JAR's class
 * loader, such as one of a Python or JavaScript recipe package that a recipe marketplace lists.
 */
class DeclarativeRecipeOptionsTest implements RewriteTest {

    private static final String REMOTE = "com.example.remote.ChangeText";

    @Test
    void recipeOutsideTheClassLoaderTakesItsOptions() {
        Environment env = jarWithMarketplace(
          //language=yml
          """
            type: specs.openrewrite.org/v1beta/recipe
            name: test.CallsRemote
            displayName: Calls a remote recipe
            description: Test.
            recipeList:
              - %s:
                  toText: Hello!
            """.formatted(REMOTE));

        Recipe recipe = env.activateRecipes("test.CallsRemote");

        assertThat(recipe.validateAll()).flatMap(Validated::failures).isEmpty();
        assertThat(recipe.getRecipeList()).singleElement()
          .isEqualTo(new RemoteChangeText("Hello!"));
        rewriteRun(
          spec -> spec.recipe(recipe),
          text("World", "Hello!")
        );
    }

    @Test
    void optionsReachEachMentionOfTheSameRecipe() {
        Environment env = jarWithMarketplace(
          //language=yml
          """
            type: specs.openrewrite.org/v1beta/recipe
            name: test.CallsRemoteTwice
            displayName: Calls a remote recipe twice
            description: Test.
            recipeList:
              - %1$s:
                  toText: Hello!
              - %1$s:
                  toText: Bye!
            ---
            type: specs.openrewrite.org/v1beta/recipe
            name: test.GuardedByRemote
            displayName: Guarded by a remote recipe
            description: Test.
            preconditions:
              - %1$s:
                  toText: Precondition
            recipeList:
              - org.openrewrite.text.ChangeText:
                  toText: Hello!
            """.formatted(REMOTE));

        // Both the activation path and the listing path resolve options
        List<Recipe> listed = env.listRecipes();
        for (Recipe recipe : List.of(env.activateRecipes("test.CallsRemoteTwice"), listed.get(0))) {
            assertThat(recipe.validateAll()).flatMap(Validated::failures).isEmpty();
            assertThat(recipe.getRecipeList())
              .containsExactly(new RemoteChangeText("Hello!"), new RemoteChangeText("Bye!"));
        }
        for (Recipe recipe : List.of(env.activateRecipes("test.GuardedByRemote"), listed.get(1))) {
            assertThat(recipe.validateAll()).flatMap(Validated::failures).isEmpty();
            assertThat(((DeclarativeRecipe) recipe).getPreconditions())
              .containsExactly(new RemoteChangeText("Precondition"));
        }
    }

    @Test
    void misspelledOptionOfARecipeOutsideTheClassLoaderIsNamedAsSuch() {
        Environment env = jarWithMarketplace(
          //language=yml
          """
            type: specs.openrewrite.org/v1beta/recipe
            name: test.CallsRemote
            displayName: Calls a remote recipe
            description: Test.
            recipeList:
              - %s:
                  toTxt: Hello!
            """.formatted(REMOTE));

        assertThat(env.activateRecipes("test.CallsRemote").validateAll())
          .flatMap(Validated::failures)
          .singleElement()
          .satisfies(failure -> {
              assertThat(failure.getProperty()).isEqualTo(REMOTE + ".toTxt");
              assertThat(failure.getMessage()).isEqualTo("is not an option of this recipe; valid options are: toText");
          });
    }

    @Test
    void recipeWithOptionsThatNoLoaderHoldsIsReportedAsMissing() {
        Environment env = jarWithMarketplace(
          //language=yml
          """
            type: specs.openrewrite.org/v1beta/recipe
            name: test.CallsMissing
            displayName: Calls a missing recipe
            description: Test.
            recipeList:
              - com.example.Missing:
                  toText: Hello!
            """);

        assertThat(env.activateRecipes("test.CallsMissing").validateAll())
          .flatMap(Validated::failures)
          .singleElement()
          .satisfies(failure -> {
              assertThat(failure.getProperty()).isEqualTo("test.CallsMissing.recipeList[0] (in jar.yml)");
              assertThat(failure.getInvalidValue()).isEqualTo("com.example.Missing");
              assertThat(failure.getMessage()).isEqualTo("refers to a recipe that doesn't exist.");
          });
    }

    @Test
    void declarativeRecipeGivenOptionsSaysItTakesNone() {
        Environment env = Environment.builder()
          .load(jarYaml(
            //language=yml
            """
              type: specs.openrewrite.org/v1beta/recipe
              name: test.Outer
              displayName: Outer
              description: Test.
              recipeList:
                - test.Inner:
                    toText: Hello!
              ---
              type: specs.openrewrite.org/v1beta/recipe
              name: test.Inner
              displayName: Inner
              description: Test.
              recipeList:
                - org.openrewrite.text.ChangeText:
                    toText: Inner
              """))
          .build();

        assertThat(env.activateRecipes("test.Outer").validateAll())
          .flatMap(Validated::failures)
          .singleElement()
          .satisfies(failure -> {
              assertThat(failure.getProperty()).isEqualTo("test.Inner.toText");
              assertThat(failure.getMessage()).isEqualTo("is not an option of this recipe, which takes no options");
          });
    }

    @Test
    void resourceLoaderOfClassRecipesAppliesOptionsByDefault() {
        ResourceLoader listsOnly = new ListingResourceLoader(new ChangeText("unconfigured"));

        assertThat(listsOnly.loadRecipe("org.openrewrite.text.ChangeText", Map.of("toText", "Hello!")))
          .isEqualTo(new ChangeText("Hello!"));
        assertThat(listsOnly.loadRecipe("org.openrewrite.text.ChangeText", emptyMap()))
          .isEqualTo(new ChangeText("unconfigured"));
        assertThat(listsOnly.loadRecipe("com.example.Missing", Map.of("toText", "Hello!"))).isNull();
    }

    private static Environment jarWithMarketplace(@Language("yml") String yaml) {
        RecipeBundle bundle = new RecipeBundle("remote", "remote-recipes", null, "1.0.0", null);
        RecipeMarketplace marketplace = new RecipeMarketplace();
        marketplace.install(new RecipeListing(null, REMOTE, "Change text remotely", "Test.", null,
          List.of(new OptionDescriptor("toText", "String", "To text", "Text.", null, null, false, null, false)),
          emptyList(), 1, bundle), emptyList());
        return Environment.builder()
          .load(jarYaml(yaml))
          .load(new MarketplaceLoader(marketplace, List.of(new RemoteResolver())))
          .build();
    }

    /**
     * A YAML resource of a recipe JAR, whose own recipes are classes on the JAR's class loader.
     */
    private static YamlResourceLoader jarYaml(@Language("yml") String yaml) {
        return new YamlResourceLoader(new ByteArrayInputStream(yaml.getBytes()), URI.create("jar.yml"),
          new Properties(), DeclarativeRecipeOptionsTest.class.getClassLoader(), emptyList());
    }

    /**
     * Like a CLI's loader of the recipes of every installed bundle: it prepares a recipe from its listing.
     */
    private record MarketplaceLoader(RecipeMarketplace marketplace,
                                     Collection<RecipeBundleResolver> resolvers) implements ResourceLoader {
        @Override
        public @Nullable Recipe loadRecipe(String recipeName, RecipeDetail... details) {
            return loadRecipe(recipeName, emptyMap());
        }

        @Override
        public @Nullable Recipe loadRecipe(String recipeName, Map<String, Object> options) {
            RecipeListing listing = marketplace.findRecipe(recipeName);
            return listing == null ? null : listing.prepare(resolvers, options);
        }

        @Override
        public Collection<Recipe> listRecipes() {
            return emptyList();
        }

        @Override
        public Collection<RecipeDescriptor> listRecipeDescriptors() {
            return emptyList();
        }

        @Override
        public Collection<NamedStyles> listStyles() {
            return emptyList();
        }

        @Override
        public Collection<CategoryDescriptor> listCategoryDescriptors() {
            return emptyList();
        }

        @Override
        @SuppressWarnings("deprecation")
        public Map<String, List<RecipeExample>> listRecipeExamples() {
            return emptyMap();
        }
    }

    private record ListingResourceLoader(Recipe recipe) implements ResourceLoader {
        @Override
        public Collection<Recipe> listRecipes() {
            return List.of(recipe);
        }

        @Override
        public Collection<RecipeDescriptor> listRecipeDescriptors() {
            return emptyList();
        }

        @Override
        public Collection<NamedStyles> listStyles() {
            return emptyList();
        }

        @Override
        public Collection<CategoryDescriptor> listCategoryDescriptors() {
            return emptyList();
        }

        @Override
        @SuppressWarnings("deprecation")
        public Map<String, List<RecipeExample>> listRecipeExamples() {
            return emptyMap();
        }
    }

    /**
     * Prepares {@link RemoteChangeText}, standing in for a recipe of another ecosystem that has no class
     * of its name, as a Python or JavaScript recipe has none.
     */
    private static class RemoteResolver implements RecipeBundleResolver {
        @Override
        public String getEcosystem() {
            return "remote";
        }

        @Override
        public RecipeBundleReader resolve(RecipeBundle bundle) {
            return new RecipeBundleReader() {
                @Override
                public RecipeBundle getBundle() {
                    return bundle;
                }

                @Override
                public RecipeMarketplace read() {
                    throw new UnsupportedOperationException();
                }

                @Override
                public RecipeDescriptor describe(RecipeListing listing) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Recipe prepare(RecipeListing listing, Map<String, Object> options) {
                    return new RemoteChangeText((String) options.get("toText"));
                }
            };
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false)
    public static class RemoteChangeText extends Recipe {
        @Option(displayName = "To text", description = "Text.")
        @Nullable
        String toText;

        @Override
        public String getName() {
            return REMOTE;
        }

        @Override
        public String getDisplayName() {
            return "Change text remotely";
        }

        @Override
        public String getDescription() {
            return "Test.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new PlainTextVisitor<>() {
                @Override
                public PlainText visitText(PlainText text, ExecutionContext ctx) {
                    return toText == null || toText.equals(text.getText()) ? text : text.withText(toText);
                }
            };
        }
    }
}
