/*
 * Copyright 2020 the original author or authors.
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

import org.jspecify.annotations.Nullable;
import org.openrewrite.Recipe;
import org.openrewrite.style.NamedStyles;

import java.util.*;

public interface ResourceLoader {

    enum RecipeDetail {
        @Deprecated(/* No longer populated */)
        CONTRIBUTORS,
        @Deprecated(/* No longer populated */)
        MAINTAINERS,
        @Deprecated(/* No longer populated */)
        EXAMPLES;

        boolean includedIn(RecipeDetail... include) {
            for (RecipeDetail detail : include) {
                if (detail == this) {
                    return true;
                }
            }
            return false;
        }
    }

    default @Nullable Recipe loadRecipe(String recipeName, RecipeDetail... details) {
        return listRecipes().stream()
                .filter(r -> r.getName().equals(recipeName))
                .findFirst()
                .orElse(null);
    }

    /**
     * Load a recipe by name, configured with the options that a declarative recipe's {@code recipeList}
     * or {@code preconditions} gives it.
     * <p>
     * The default finds the recipe with {@link #loadRecipe(String, RecipeDetail...)} and constructs its class
     * again with the options. A resource loader whose recipes are not classes, such as one that prepares them
     * through a recipe marketplace, should override this to pass the options along.
     *
     * @param recipeName the recipe's name
     * @param options    the options to configure it with, empty for none
     * @return the configured recipe, or {@code null} when this loader does not hold a recipe of that name
     * @throws IllegalArgumentException when the recipe is held here but cannot take the options
     */
    default @Nullable Recipe loadRecipe(String recipeName, Map<String, Object> options) {
        return RecipeOptions.configure(loadRecipe(recipeName), options);
    }

    Collection<Recipe> listRecipes();

    Collection<RecipeDescriptor> listRecipeDescriptors();

    Collection<NamedStyles> listStyles();

    Collection<CategoryDescriptor> listCategoryDescriptors();

    @Deprecated(/* No longer populated */)
    Map<String, List<RecipeExample>> listRecipeExamples();
}
