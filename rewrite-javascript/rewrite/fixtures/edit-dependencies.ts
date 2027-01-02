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
import {JavaScript, Recipe, RecipeMarketplace} from "@openrewrite/rewrite";
import {
    editDependenciesTogether,
    removeDependency,
    upgradeDependencyVersions
} from "@openrewrite/rewrite/javascript";

export async function activate(marketplace: RecipeMarketplace) {
    await marketplace.install(EditDependencies, JavaScript);
}

/**
 * A JS composite that hands the host several Java dependency recipes as the options of one.
 */
class EditDependencies extends Recipe {
    name = "org.openrewrite.example.npm.edit-dependencies";
    displayName = "Edit dependencies together";
    description = "Upgrades a dependency and removes another in one edit.";

    async recipeList(): Promise<Recipe[]> {
        return [
            await editDependenciesTogether([
                await upgradeDependencyVersions({versions: {"@angular/core": "8.x"}}),
                await removeDependency({packageName: "@angular/http"}),
            ], {onlyIfDeclaring: ["@angular/core"]})
        ];
    }
}
