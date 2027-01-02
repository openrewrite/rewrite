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
import ts from "typescript";
import * as path from "path";

/**
 * What a project gets to decide, besides `strictNullChecks`: where a module specifier resolves to,
 * and which ambient declarations are in scope. The rest stays with the parser — `target` and `lib`
 * bound the global scope — which pins the widest view it can rather than the one a project
 * compiles against.
 */
const RESOLUTION_OPTIONS: string[] = [
    "baseUrl",
    "paths",
    // Internal companion to `paths`: the directory its entries resolve against.
    "pathsBasePath",
    "rootDirs",
    "types",
    "typeRoots",
    "moduleResolution",
    "moduleSuffixes",
    "customConditions",
    "resolvePackageJsonExports",
    "resolvePackageJsonImports",
    "resolveJsonModule",
];

/**
 * Config file names in precedence order. TypeScript reads jsconfig.json for JavaScript
 * projects, which is where a JS-only codebase states its `paths`.
 */
const CONFIG_FILE_NAMES = ["tsconfig.json", "jsconfig.json"];

export interface ResolvedTsConfig {
    /**
     * Absolute path of the config file the options came from. Undefined when no project
     * config applied, in which case {@link options} are the parser's defaults.
     */
    readonly configFilePath?: string;
    readonly options: ts.CompilerOptions;
}

/**
 * Finds the config file governing each file and merges its resolution options over a set of
 * parser defaults, so that type-aware recipes see the same modules `tsc` would.
 */
export class TsConfigResolver {
    private readonly configByDir = new Map<string, string | undefined>();
    private readonly optionsByConfig = new Map<string, ts.CompilerOptions | undefined>();
    private readonly root?: string;

    /**
     * @param defaults Options to fall back on, and to merge a project config over.
     * @param relativeTo Root of the project being parsed, bounding the search. Without one,
     *   walking up from the process working directory picks up whatever config sits above it.
     */
    constructor(private readonly defaults: ts.CompilerOptions, relativeTo?: string) {
        this.root = relativeTo ? path.resolve(relativeTo) : undefined;
    }

    forFile(filePath: string): ResolvedTsConfig {
        const configFilePath = this.findConfig(path.dirname(path.resolve(filePath)));
        const options = configFilePath === undefined ? undefined : this.optionsFor(configFilePath);
        return options === undefined ? {options: this.defaults} : {configFilePath, options};
    }

    /** The nearest config file at or below the project root, searching upwards. */
    private findConfig(from: string): string | undefined {
        if (!this.root || !isAtOrUnder(from, this.root)) {
            return undefined;
        }

        const searched: string[] = [];
        const memoize = (found: string | undefined) => {
            for (const dir of searched) {
                this.configByDir.set(dir, found);
            }
            return found;
        };

        for (let dir = from; ; dir = path.dirname(dir)) {
            if (this.configByDir.has(dir)) {
                return memoize(this.configByDir.get(dir));
            }
            searched.push(dir);

            for (const configFileName of CONFIG_FILE_NAMES) {
                const candidate = path.join(dir, configFileName);
                if (ts.sys.fileExists(candidate)) {
                    return memoize(candidate);
                }
            }
            if (dir === this.root || path.dirname(dir) === dir) {
                return memoize(undefined);
            }
        }
    }

    private optionsFor(configFilePath: string): ts.CompilerOptions | undefined {
        if (!this.optionsByConfig.has(configFilePath)) {
            this.optionsByConfig.set(configFilePath, this.merge(configFilePath));
        }
        return this.optionsByConfig.get(configFilePath);
    }

    /** Undefined where the config cannot be read, leaving the caller on its defaults. */
    private merge(configFilePath: string): ts.CompilerOptions | undefined {
        let projectOptions: ts.CompilerOptions;
        try {
            const {config, error} = ts.readConfigFile(configFilePath, ts.sys.readFile);
            if (error || !config) {
                return undefined;
            }
            // `readDirectory` answers empty because only `options` is read here; left to `ts.sys` it
            // walks the whole tree under the config to build a file list, once per config found.
            const parseConfigHost: ts.ParseConfigHost = {...ts.sys, readDirectory: () => []};
            projectOptions = ts.parseJsonConfigFileContent(
                config, parseConfigHost, path.dirname(configFilePath), undefined, configFilePath).options;
        } catch {
            return undefined;
        }

        // A project's `baseUrl` stands alone, including where it states none: `baseUrl` takes
        // precedence over `pathsBasePath`, so a default rooted at the repository would resolve a
        // nested project's `paths` against the wrong directory.
        const {baseUrl: _, ...defaults} = this.defaults;

        const resolution: ts.CompilerOptions = {};
        for (const option of RESOLUTION_OPTIONS) {
            if (projectOptions[option] !== undefined) {
                resolution[option] = projectOptions[option];
            }
        }
        if (isNodeModuleResolution(resolution.moduleResolution)) {
            delete resolution.moduleResolution;
        }
        // Without it, a recursive type that ends on `undefined` never ends, and becomes `any` after hundreds of thousands
        // of instantiations. With it, a call on a value that may be null is unresolved, and a project that checks for null
        // does not compile with one. The type mapping leaves `null` and `undefined` out of the types themselves.
        const strictNullChecks = projectOptions.strictNullChecks ?? projectOptions.strict ?? true;
        return {...defaults, ...resolution, strictNullChecks};
    }
}

/**
 * Under the pinned `preserve` module kind every import resolves in ESM mode, where the `node16`
 * family demands extensions on relative paths (TypeScript rejects the pairing, TS5110). The default
 * `bundler` picks the same `import` branch of a dual package without that demand.
 */
function isNodeModuleResolution(kind: ts.ModuleResolutionKind | undefined): boolean {
    return kind === ts.ModuleResolutionKind.Node16 || kind === ts.ModuleResolutionKind.NodeNext;
}

function isAtOrUnder(dir: string, root: string): boolean {
    const relative = path.relative(root, dir);
    return relative === "" ||
        (relative !== ".." && !relative.startsWith(".." + path.sep) && !path.isAbsolute(relative));
}
