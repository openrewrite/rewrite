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
import {Recipe} from "../../recipe";
import {type DelegatingRecipe, prepareJavaRecipe} from "../../rpc/java-recipe";

/**
 * Scope of an npm dependency entry. Maps to the keys in `package.json` that
 * the dependency-management recipes accept; `null` / undefined means the
 * recipe's default (typically `"dependencies"`).
 */
export type NpmDependencyScope =
    | "dependencies"
    | "devDependencies"
    | "peerDependencies"
    | "optionalDependencies";

export interface AddDependencyOptions {
    packageName: string;
    version: string;
    scope?: NpmDependencyScope;
    /** Add only to a `package.json` that declared a package matching one of these globs before the cycle's edits. */
    onlyIfDeclaring?: string[];
    /**
     * Add only to a `package.json` that resolves every `name@range` entry, e.g. `react@>=16.9.0 <18`: by the version
     * its lock resolves, else when the declared constraint admits nothing outside the range. An undeclared package is
     * taken from the nearest enclosing `package.json` that declares it.
     */
    onlyIfResolving?: string[];
}

/**
 * Add an npm dependency to `package.json`, regenerate the lock file, and
 * refresh the `NodeResolutionResult` marker. Delegates to the Java recipe
 * `org.openrewrite.javascript.AddDependency` via RPC.
 */
export function addDependency(options: AddDependencyOptions): Promise<Recipe> {
    return prepareJavaRecipe("org.openrewrite.javascript.AddDependency", options);
}

export interface RemoveDependencyOptions {
    packageName: string;
    scope?: NpmDependencyScope;
    /**
     * Keep the dependency in a `package.json` while a source still imports a package matching one of these globs, by
     * `import`, `export ... from`, `require()` or `import()`: the nearest `package.json` above that source declaring
     * the dependency. Imports are read before the cycle's edits, so the recipe runs another cycle, in which it removes
     * the dependency where an earlier recipe removed the last import.
     */
    unlessImporting?: string[];
}

/**
 * Remove an npm dependency from `package.json`, regenerate the lock file, and
 * refresh the `NodeResolutionResult` marker. Delegates to the Java recipe
 * `org.openrewrite.javascript.RemoveDependency` via RPC.
 */
export function removeDependency(options: RemoveDependencyOptions): Promise<Recipe> {
    return prepareJavaRecipe("org.openrewrite.javascript.RemoveDependency", options);
}

export interface UpgradeDependencyVersionOptions {
    packageName?: string;
    packagePattern?: string;
    newVersion: string;
}

/**
 * Upgrade an npm dependency to a new version (exactly one of `packageName` or
 * `packagePattern` must be provided). Delegates to the Java recipe
 * `org.openrewrite.javascript.UpgradeDependencyVersion` via RPC.
 */
export function upgradeDependencyVersion(options: UpgradeDependencyVersionOptions): Promise<Recipe> {
    return prepareJavaRecipe("org.openrewrite.javascript.UpgradeDependencyVersion", options);
}

export interface UpgradeDependencyVersionsOptions {
    /** Nonempty package-name glob map. Overlapping patterns must specify the same target constraint. */
    versions: Record<string, string>;
    /** Verify the upgraded manifest before recovering from stale npm lock peer conflicts. Defaults to false. */
    reconcileNpmPeerDependencies?: boolean;
    /** Upgrade only in a `package.json` that declared a package matching one of these globs before the cycle's edits. */
    onlyIfDeclaring?: string[];
}

/**
 * Upgrade matching npm dependencies together and regenerate the lock file once.
 * Delegates to `org.openrewrite.javascript.UpgradeDependencyVersions` via RPC.
 */
export function upgradeDependencyVersions(options: UpgradeDependencyVersionsOptions): Promise<Recipe> {
    return prepareJavaRecipe("org.openrewrite.javascript.UpgradeDependencyVersions", options);
}

export interface EditDependenciesTogetherOptions {
    /**
     * Verify the edited manifest before recovering from stale npm lock peer conflicts. Defaults to false. Applies to the
     * whole edit, so one of the edits may repeat this value but not contradict it.
     */
    reconcileNpmPeerDependencies?: boolean;
    /**
     * Edit only a `package.json` that declared a package matching one of these globs before the cycle's edits. Applies to
     * every edit, besides the edit's own conditions.
     */
    onlyIfDeclaring?: string[];
}

/**
 * Apply several dependency recipes as one edit of each `package.json`: when the package manager rejects the result, or
 * one of them cannot make its edit, none of the edits are made. A catalog entry shared by several `package.json` files
 * can still change for one whose own edits were not made, when the edits of another are. Takes what `addDependency`,
 * `changeDependency`, `removeDependency` (without `unlessImporting`), `upgradeDependencyVersion` and
 * `upgradeDependencyVersions` return, no two for the same package:
 *
 * ```ts
 * await editDependenciesTogether([
 *     await upgradeDependencyVersions({versions: {"@angular/core": "8.x"}}),
 *     await removeDependency({packageName: "@angular/http"}),
 * ], {reconcileNpmPeerDependencies: true, onlyIfDeclaring: ["@angular/core"]})
 * ```
 *
 * Delegates to `org.openrewrite.javascript.EditDependenciesTogether` via RPC.
 */
export async function editDependenciesTogether(
    edits: Recipe[],
    options: EditDependenciesTogetherOptions = {},
): Promise<Recipe> {
    return prepareJavaRecipe("org.openrewrite.javascript.EditDependenciesTogether", {
        edits: edits.map(edit => {
            // Duck-typed, since a recipe package may have loaded its own copy of DelegatingRecipe.
            const {javaRecipeName, delegatesToOptions} = edit as Partial<DelegatingRecipe>;
            if (typeof javaRecipeName !== "string") {
                throw new Error(`Recipe "${edit.name}" does not delegate to a Java dependency recipe, so it cannot be ` +
                    "edited together with other dependencies.");
            }
            return {recipe: javaRecipeName, options: delegatesToOptions ?? {}};
        }),
        ...options,
    });
}

export interface ChangeDependencyOptions {
    oldPackageName: string;
    newPackageName: string;
    newVersion?: string;
    scope?: NpmDependencyScope;
}

/**
 * Rename a dependency (and optionally pin a new version) in `package.json`.
 * Delegates to the Java recipe `org.openrewrite.javascript.ChangeDependency`
 * via RPC.
 */
export function changeDependency(options: ChangeDependencyOptions): Promise<Recipe> {
    return prepareJavaRecipe("org.openrewrite.javascript.ChangeDependency", options);
}

export interface UpgradeTransitiveDependencyVersionOptions {
    packageName: string;
    newVersion: string;
    dependencyPath?: string;
}

/**
 * Upgrade a transitive npm dependency via an `overrides`/`resolutions` block.
 * Delegates to the Java recipe
 * `org.openrewrite.javascript.UpgradeTransitiveDependencyVersion` via RPC.
 */
export function upgradeTransitiveDependencyVersion(
    options: UpgradeTransitiveDependencyVersionOptions,
): Promise<Recipe> {
    return prepareJavaRecipe(
        "org.openrewrite.javascript.UpgradeTransitiveDependencyVersion",
        options,
    );
}

/**
 * Regenerate the lock file of each `package.json` whose dependencies or `engines` an earlier recipe changed without
 * regenerating it, as a recipe editing `package.json` directly does. Place it after such recipes in a composite.
 * Delegates to the Java recipe `org.openrewrite.javascript.RegenerateLockFiles` via RPC.
 */
export function regenerateLockFiles(): Promise<Recipe> {
    return prepareJavaRecipe("org.openrewrite.javascript.RegenerateLockFiles");
}
