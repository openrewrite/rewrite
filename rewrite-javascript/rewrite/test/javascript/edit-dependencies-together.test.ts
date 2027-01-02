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
import {editDependenciesTogether, removeDependency, upgradeDependencyVersions} from "../../src/javascript";
import {Recipe} from "../../src/recipe";

class RunsHere extends Recipe {
    name = "org.example.RunsHere";
    displayName = "Runs here";
    description = "Does not delegate to Java.";
}

describe("editDependenciesTogether", () => {
    const GLOBAL_KEY = Symbol.for("org.openrewrite.rpc.RewriteRpc.global");
    let saved: unknown;
    beforeEach(() => {
        saved = (globalThis as any)[GLOBAL_KEY];
        delete (globalThis as any)[GLOBAL_KEY];
    });
    afterEach(() => {
        (globalThis as any)[GLOBAL_KEY] = saved;
    });

    test("passes each recipe to the Java recipe by name and options", async () => {
        const recipe = await editDependenciesTogether([
            await upgradeDependencyVersions({versions: {"@angular/core": "8.x"}}),
            await removeDependency({packageName: "@angular/http"}),
        ], {reconcileNpmPeerDependencies: true, onlyIfDeclaring: ["@angular/core"]});
        expect(recipe.name).toBe("org.openrewrite.javascript.EditDependenciesTogether");
        const descriptor = await recipe.descriptor();
        expect(Object.fromEntries(descriptor.options.map(o => [o.name, o.value]))).toEqual({
            edits: [
                {
                    recipe: "org.openrewrite.javascript.UpgradeDependencyVersions",
                    options: {versions: {"@angular/core": "8.x"}},
                },
                {
                    recipe: "org.openrewrite.javascript.RemoveDependency",
                    options: {packageName: "@angular/http"},
                },
            ],
            reconcileNpmPeerDependencies: true,
            onlyIfDeclaring: ["@angular/core"],
        });
        expect(descriptor.recipeList).toEqual([]);
    });

    test("refuses a recipe that does not delegate to Java", async () => {
        await expect(editDependenciesTogether([new RunsHere()])).rejects.toThrow("org.example.RunsHere");
    });
});
