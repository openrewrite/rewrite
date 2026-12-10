/*
 * Copyright 2025 the original author or authors.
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
import * as rpc from "vscode-jsonrpc/node";
import * as path from "path";
import * as fs from "fs";
import * as os from "os";
import * as nodeModule from "module";
import {createRequire} from "module";
import {pathToFileURL} from "url";
import {spawn} from "child_process";
import * as semver from "semver";
import {withMetrics} from "./metrics";
import {RecipeMarketplace} from "../../marketplace";
import {getPlatformCommand} from "../../shell-utils";

export interface InstallRecipesResponse {
    recipesInstalled: number
    version?: string
}

/**
 * Helper function to spawn npm/npx commands with logging and promise handling
 */
async function spawnNpmCommand(
    command: string,
    args: string[],
    cwd: string,
    logger?: rpc.Logger,
    logPrefix?: string
): Promise<void> {
    const child = spawn(getPlatformCommand(command), args, {cwd, ...(os.platform() === 'win32' ? { shell: true } : {})});

    if (logger) {
        const prefix = logPrefix ? `${logPrefix}: ` : '';
        child.stdout.on("data", (data: any) => {
            logger.info(`${prefix}${data.toString().trim()}`);
        });
        child.stderr.on("data", (data: any) => {
            logger.error(`${prefix}${data.toString().trim()}`);
        });
    }

    return new Promise<void>((resolve, reject) => {
        child.on("error", reject);
        child.on("close", (exitCode: number) => {
            if (exitCode === 0) {
                resolve();
            } else {
                const commandStr = `${command} ${args.join(' ')}`;
                reject(new Error(`${commandStr} exited with code ${exitCode}`));
            }
        });
    });
}

export class InstallRecipes {
    /**
     * Install a recipe from a local path or an NPM package.
     * @param recipes The path to a file on disk that provides an activate function or the
     * name of an NPM package.
     */
    constructor(private readonly recipes: string | { packageName: string, version?: string }) {
    }

    static handle(connection: rpc.MessageConnection, installDir: string, marketplace: RecipeMarketplace,
                  recipeOrigin: Map<string, string>, logger?: rpc.Logger, metricsCsv?: string): void {
        connection.onRequest(
            new rpc.RequestType<InstallRecipes, InstallRecipesResponse, Error>("InstallRecipes"),
            withMetrics<InstallRecipes, InstallRecipesResponse>(
                "InstallRecipes",
                metricsCsv,
                (context) => async (request) => {
                    context.target = typeof request.recipes === "object" ? request.recipes.packageName : request.recipes;
                    const beforeNames = new Set(marketplace.allRecipes().map(r => r.name));
                    let resolvedPath;
                    let recipesName = request.recipes;

                    let installedVersion: string | undefined;
                    if (typeof request.recipes === "object") {
                        const recipePackage = request.recipes;
                        const absoluteInstallDir = path.isAbsolute(installDir) ? installDir : path.join(process.cwd(), installDir);

                        // Ensure directory exists
                        if (!fs.existsSync(absoluteInstallDir)) {
                            fs.mkdirSync(absoluteInstallDir, {recursive: true});
                        }

                        // Check if package.json exists, if not create one
                        const packageJsonPath = path.join(absoluteInstallDir, "package.json");
                        if (!fs.existsSync(packageJsonPath)) {
                            // Create a minimal package.json with a custom name
                            const packageJson = {
                                name: "openrewrite-recipes",
                                version: "1.0.0",
                                description: "OpenRewrite recipe marketplace",
                                private: true
                            };
                            fs.writeFileSync(packageJsonPath, JSON.stringify(packageJson, null, 2));
                            if (logger) {
                                logger.info("Created package.json for recipe dependencies");
                            }
                        }

                        // Rather than using npm on PATH, use `node_cli.js`.
                        // https://stackoverflow.com/questions/15957529/can-i-install-a-npm-package-from-javascript-running-in-node-js
                        const packageSpec = recipePackage.packageName + (recipePackage.version ? `@${recipePackage.version}` : "@latest");
                        await spawnNpmCommand("npm", ["install", packageSpec, "--no-fund"], absoluteInstallDir, logger);
                        resolvedPath = require.resolve(path.join(absoluteInstallDir, "node_modules", recipePackage.packageName));
                        recipesName = request.recipes.packageName;

                        // Read the installed package's version from its package.json
                        const installedPackageJsonPath = path.join(absoluteInstallDir, "node_modules", recipePackage.packageName, "package.json");
                        if (fs.existsSync(installedPackageJsonPath)) {
                            const installedPackageJson = JSON.parse(fs.readFileSync(installedPackageJsonPath, "utf8"));
                            installedVersion = installedPackageJson.version;
                        }
                    } else {
                        resolvedPath = request.recipes;
                    }

                    const manifest = packageManifest(resolvedPath);
                    if (manifest) {
                        checkHostVersion(manifest, hostVersion(), logger);
                    }

                    let recipeModule;
                    try {
                        if (!resolveSharedDependenciesFromHost()) {
                            // Pre-load core modules that are used by recipes but loaded lazily
                            // This ensures they're in require.cache before setupSharedDependencies runs
                            preloadCoreModules(logger);
                            setupSharedDependencies(resolvedPath, logger);
                        }
                        recipeModule = require(resolvedPath);
                    } catch (e: any) {
                        throw new Error(`Failed to load recipe module from ${resolvedPath}: ${e.stack}`);
                    }

                    if (typeof recipeModule.activate !== "function") {
                        throw new Error(`${recipesName} does not export an 'activate' function`);
                    }
                    const staged = new RecipeMarketplace();
                    // noinspection JSVoidFunctionReturnValueUsed
                    const activatePromise = recipeModule.activate(staged);
                    // noinspection SuspiciousTypeOfGuard
                    if (activatePromise instanceof Promise) {
                        await activatePromise;
                    }

                    marketplace.merge(staged);
                    const origin = typeof request.recipes === "object"
                        ? request.recipes.packageName
                        : request.recipes;
                    const installedNames = new Set(staged.allRecipes().map(r => r.name));
                    for (const name of installedNames) {
                        recipeOrigin.set(name, origin);
                    }

                    return {
                        recipesInstalled: [...installedNames].filter(name => !beforeNames.has(name)).length,
                        version: installedVersion
                    };
                }
            )
        );
    }
}

const INCOMPATIBLE_RECIPE_BUNDLE = 1001;

/**
 * Throws when this host's version is outside the package's peer range for @openrewrite/rewrite.
 * A development build of the host (0.0.0, or a prerelease snapshot) only warns.
 * A plain dependency's range only records the version the package was built against, so it is not checked.
 */
export function checkHostVersion(manifest: { name?: string, version?: string, peerDependencies?: Record<string, string> },
                                 hostVersion: string, logger?: rpc.Logger): void {
    const range = manifest.peerDependencies?.['@openrewrite/rewrite'];
    if (!range || !semver.validRange(range) || semver.satisfies(hostVersion, range, {includePrerelease: true})) {
        return;
    }
    const message = `${manifest.name}@${manifest.version} requires @openrewrite/rewrite ${range}, but this host runs ${hostVersion}`;
    if (hostVersion === '0.0.0' || semver.prerelease(hostVersion)) {
        logger?.warn(message);
    } else {
        // RewriteRpc on the Java side turns this code and data into an IncompatibleRecipeBundleException.
        // data is a string because that side's JSON-RPC library cannot decode an object there.
        throw new rpc.ResponseError(INCOMPATIBLE_RECIPE_BUNDLE, message, JSON.stringify(
            {packageName: manifest.name, packageVersion: manifest.version, requiredRange: range, hostVersion}));
    }
}

function hostVersion(): string {
    const root = findPackageRoot(__filename, '@openrewrite/rewrite');
    return root ? JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8')).version : '0.0.0';
}

/**
 * The package.json of the package a module belongs to, the nearest one above its entry file.
 */
function packageManifest(modulePath: string): any {
    let dir: string;
    try {
        dir = path.dirname(require.resolve(modulePath));
    } catch {
        return undefined; // Loading the module reports why it does not resolve
    }
    for (; dir !== path.dirname(dir); dir = path.dirname(dir)) {
        const file = path.join(dir, 'package.json');
        if (fs.existsSync(file)) {
            return JSON.parse(fs.readFileSync(file, 'utf8'));
        }
    }
    return undefined;
}

const SHARED_DEPENDENCIES = ['@openrewrite/rewrite', 'vscode-jsonrpc', 'mutative'];
let sharedDependencyHook: boolean | undefined;

/**
 * Resolves the shared dependencies, and their subpaths, from this file for every require and import
 * in the process. A recipe package then gets the host's instances whatever copies it has on disk.
 * Returns false on a Node without module.registerHooks.
 */
function resolveSharedDependenciesFromHost(): boolean {
    if (sharedDependencyHook !== undefined) {
        return sharedDependencyHook;
    }
    if (typeof nodeModule.registerHooks !== 'function') {
        return sharedDependencyHook = false;
    }
    let resolvingFromHost = false; // require.resolve re-enters the hook on some Node versions
    nodeModule.registerHooks({
        resolve(specifier, context, nextResolve) {
            if (resolvingFromHost || !SHARED_DEPENDENCIES.some(d => specifier === d || specifier.startsWith(d + '/'))) {
                return nextResolve(specifier, context);
            }
            resolvingFromHost = true;
            try {
                return {url: pathToFileURL(require.resolve(specifier)).href, shortCircuit: true};
            } finally {
                resolvingFromHost = false;
            }
        }
    });
    return sharedDependencyHook = true;
}

/**
 * Pre-loads core modules that are typically loaded lazily by recipes.
 * This ensures they're in require.cache before setupSharedDependencies runs,
 * so they can be properly mapped to avoid instanceof failures.
 */
function preloadCoreModules(logger?: rpc.Logger) {
    const modulesToPreload = [
        '../..',
        '../../java',
        '../../javascript',
        '../../json',
        '../../rpc',
        '../../search',
        '../../text',
    ];

    modulesToPreload.forEach(modulePath => {
        try {
            require(modulePath);
            if (logger) {
                logger.info(`[preloadCoreModules] Loaded ${modulePath}`);
            }
        } catch (e) {
            if (logger) {
                logger.warn(`[preloadCoreModules] Failed to load ${modulePath}: ${e}`);
            }
        }
    });
}

/**
 * Ensures dynamically loaded modules share the same class instances as the host
 * by mapping require.cache entries. This prevents instanceof failures when the
 * same package is installed in multiple node_modules directories.
 *
 * The target's copy is located by a require rooted at the target's entry file, so
 * the mapped keys are the paths Node looks up when the target loads it.
 */
function setupSharedDependencies(targetModulePath: string, logger?: rpc.Logger) {
    const sharedDeps = ['@openrewrite/rewrite', 'vscode-jsonrpc', 'mutative'];
    let targetRequire: NodeJS.Require;
    try {
        targetRequire = createRequire(require.resolve(targetModulePath));
    } catch {
        return; // Loading the target reports why it does not resolve
    }

    sharedDeps.forEach(depName => {
        try {
            const hostPackageRoot = findPackageRoot(require.resolve(depName), depName);
            if (!hostPackageRoot) {
                if (logger) {
                    logger.warn(`[setupSharedDependencies] Could not find the host's package root for ${depName}`);
                }
                return;
            }

            if (logger) {
                logger.info(`[setupSharedDependencies] Host package root for ${depName}: ${hostPackageRoot}`);
            }

            let targetPackageRoot: string | undefined;
            try {
                targetPackageRoot = findPackageRoot(targetRequire.resolve(depName), depName);
            } catch {
                // Logged below
            }

            if (!targetPackageRoot) {
                if (logger) {
                    logger.warn(`[setupSharedDependencies] Could not resolve ${depName} from ${targetModulePath}`);
                }
                return; // Can't map this package
            }

            if (logger) {
                logger.info(`[setupSharedDependencies] Target package root for ${depName}: ${targetPackageRoot}`);
            }

            // If they're the same, no mapping needed
            if (hostPackageRoot === targetPackageRoot) {
                if (logger) {
                    logger.info(`[setupSharedDependencies] Same package root, no mapping needed for ${depName}`);
                }
                return;
            }

            // Map all cached modules from host package to target package
            const hostPrefix = hostPackageRoot + path.sep;

            let mappedCount = 0;
            for (const cachedPath of Object.keys(require.cache)) {
                if (cachedPath.startsWith(hostPrefix)) {
                    // This module belongs to the host package
                    const relativePath = cachedPath.substring(hostPrefix.length);
                    const targetPath = path.join(targetPackageRoot, relativePath);

                    // Map the target path to use the host's cached module
                    require.cache[targetPath] = require.cache[cachedPath];
                    mappedCount++;
                }
            }

            if (logger) {
                logger.info(`[setupSharedDependencies] Mapped ${mappedCount} modules for ${depName}`);
            }
        } catch (e) {
            if (logger) {
                logger.error(`[setupSharedDependencies] Failed to setup ${depName}: ${e}`);
            }
        }
    });
}

/**
 * The closest directory above a resolved module file whose package.json is named packageName.
 */
function findPackageRoot(moduleFile: string, packageName: string): string | undefined {
    for (let dir = path.dirname(moduleFile); dir !== path.dirname(dir); dir = path.dirname(dir)) {
        try {
            if (JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8')).name === packageName) {
                return dir;
            }
        } catch {
            // No readable package.json here
        }
    }
    return undefined;
}
