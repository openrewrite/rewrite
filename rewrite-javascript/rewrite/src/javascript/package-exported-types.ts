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
import ts from "typescript";
import * as path from "path";
import {Type} from "../java";
import {JavaScriptTypeMapping, moduleClass} from "./type-mapping";
import {packageNameOf} from "./package-name";
import {isTypeScript} from "./tree";

// Free functions are not exported-type entries; only nominal types (and value modules, which are
// descended into for nested types) qualify.
const TYPE_SYMBOL_FLAGS =
    ts.SymbolFlags.Class |
    ts.SymbolFlags.Interface |
    ts.SymbolFlags.Enum |
    ts.SymbolFlags.TypeAlias |
    ts.SymbolFlags.ValueModule;

/**
 * Enumerate the OWN public exported types of one or more npm packages into the engine's
 * {@link Type} model. The JS analog of the C# {@code AssemblyTypeEnumerator.Enumerate}:
 * a {@code ts.Program} is rooted at each package's declaration entry, the {@code references}
 * closure supplies node_modules resolution, and the types each own package exports are
 * mapped with full members and methods. A class another package declares comes back as a
 * {@link Type.ShallowClass}, named but without a body, since that package's own types define it.
 * A package also defines its module, any `export as namespace` name, and its own id, as empty
 * classes: a call on the module is declared by the first, and a symbol names its declaring package
 * by the last. An untyped package defines nothing else.
 *
 * @param ownArtifacts package directories whose public types should be defined (full bodies)
 * @param references node_modules roots / sibling packages used only for symbol resolution
 */
export function exportedTypes(ownArtifacts: string[], references: string[]): Type.FullyQualified[] {
    const compilerOptions: ts.CompilerOptions = {
        target: ts.ScriptTarget.Latest,
        // Mirrors JavaScriptParser's module resolution, so a dependency's own imports resolve here
        // as they do when its consumers are parsed; the rationale for each option lives there.
        module: ts.ModuleKind.Preserve,
        moduleResolution: ts.ModuleResolutionKind.Bundler,
        customConditions: ["node"],
        noEmit: true,
        allowJs: true,
        checkJs: false,
        esModuleInterop: true,
        allowSyntheticDefaultImports: true,
        skipLibCheck: true,
        forceConsistentCasingInFileNames: false,
        // A declaration file has no calls for `strictNullChecks` to leave unresolved, and may have the recursive types
        // that need it. The type mapping leaves `null` and `undefined` out, as at a member's use sites.
        strict: false,
        strictNullChecks: true,
    };

    const host = withCachedSourceFiles(ts.createCompilerHost(compilerOptions), compilerOptions);
    // The files of a package import one another's dependencies, so a directory's resolutions and a
    // package.json are looked up once for the program.
    const resolutionCache = ts.createModuleResolutionCache(host.getCurrentDirectory(), host.getCanonicalFileName, compilerOptions);
    host.getModuleResolutionCache = () => resolutionCache;
    // Default node resolution from each file's on-disk location, falling back to the
    // explicit reference roots when a dependency isn't co-located with the own package.
    host.resolveModuleNameLiterals = (moduleLiterals, containingFile) =>
        moduleLiterals.map(literal => {
            let resolved = ts.resolveModuleName(literal.text, containingFile, compilerOptions, host, resolutionCache);
            if (!resolved.resolvedModule) {
                for (const ref of references) {
                    const probe = ts.resolveModuleName(literal.text, path.join(ref, "__probe__.ts"), compilerOptions, host, resolutionCache);
                    if (probe.resolvedModule) {
                        resolved = probe;
                        break;
                    }
                }
            }
            return resolved;
        });

    const entries: string[] = [];
    for (const artifact of ownArtifacts) {
        const entry = declarationFileEntry(artifact) ?? resolvePackageEntry(artifact, compilerOptions, host);
        if (entry) {
            entries.push(path.normalize(entry));
        }
    }
    const moduleNames = new Set(ownArtifacts.filter(ts.sys.directoryExists).flatMap(packageNames));
    if (entries.length === 0) {
        return [...moduleNames].map(moduleClass);
    }

    const program = ts.createProgram(entries, compilerOptions, host);
    const checker = program.getTypeChecker();
    const ownFiles = ownFilesOf(ownArtifacts);
    // A class another package declares is a name here, which that package's own table defines.
    const typeMapping = new JavaScriptTypeMapping(checker, undefined, false, ownFiles);
    const declaredHere = (symbol: ts.Symbol): boolean => {
        const files = (symbol.declarations ?? []).map(declaration => declaration.getSourceFile());
        // A runtime declaration file adds to globals the other runtime files declare too.
        return files.some(ownFiles) && (moduleNames.size === 0 || !files.some(program.isSourceFileDefaultLibrary));
    };

    // Lowest arity wins for a given FQN, mirroring the C# byFqn dedup.
    const byFqn = new Map<string, Type.Class>();
    const collect = (cls: Type.Class): void => {
        const fqn = cls.fullyQualifiedName;
        if (!fqn || fqn === "unknown" || fqn === "<unknown>" || fqn === Type.FUNCTION_TYPE_NAME || fqn === Type.OBJECT_TYPE_NAME) {
            return;
        }
        // A class the package defines, though the type mapping saw only another file's declaration of
        // it, is the package's to define in full: a global a runtime declaration file adds to, or
        // another package's class that an alias of the package's own names. Completed before its
        // arity is compared, since a class left as a name has no type parameters yet.
        typeMapping.completeClass(cls);
        const existing = byFqn.get(fqn);
        if (!existing || arity(cls) < arity(existing)) {
            byFqn.set(fqn, cls);
        }
    };

    const mapSymbols = (symbols: ts.Symbol[]): void => {
        for (const symbol of symbols) {
            // Isolate per-symbol mapping: one throwing export must not abort the coordinate.
            try {
                if (!declaredHere(aliasTarget(checker, symbol))) {
                    continue;
                }
                const declNodes = classLikeDeclarations(symbol);
                if (declNodes.length > 0) {
                    const cls = typeMapping.declarationType(declNodes[0]);
                    if (isClassType(cls)) {
                        // Walk every declaration so merged interfaces / class+namespace merges keep
                        // all their methods; populateMethods dedups by signature across the calls.
                        for (const declNode of declNodes) {
                            populateMethods(typeMapping, declNode, cls);
                        }
                        collect(cls);
                    }
                } else {
                    // Type aliases / namespaces: keep only those that resolve to a nominal class.
                    const mapped = typeMapping.exportedType(symbol);
                    if (isClassType(mapped)) {
                        collect(mapped);
                    }
                }
            } catch (e) {
                console.warn(`exportedTypes: skipping export '${symbol.getName()}': ${e}`);
            }
        }
    };

    for (const entry of entries) {
        const sourceFile = program.getSourceFile(entry);
        if (!sourceFile) {
            continue;
        }
        if (ts.isExternalModule(sourceFile)) {
            const moduleSymbol = checker.getSymbolAtLocation(sourceFile) ?? (sourceFile as { symbol?: ts.Symbol }).symbol;
            if (moduleSymbol) {
                mapSymbols(enumerateTypeSymbols(checker, moduleSymbol));
            }
            continue;
        }
        // A global script (lib.*.d.ts / ambient .d.ts): globals live in global scope, not on a
        // module symbol. Enumerate top-level ambient declarations + `declare module` ambients.
        mapSymbols(globalTypeSymbols(checker, sourceFile));
        for (const ambient of checker.getAmbientModules()) {
            if (ambient.declarations?.some(d => d.getSourceFile() === sourceFile)) {
                mapSymbols(enumerateTypeSymbols(checker, ambient));
            }
        }
    }

    if (moduleNames.size > 0) {
        for (const name of [...moduleNames, ...namespaceExports(program, ownFiles)]) {
            if (!byFqn.has(name)) {
                byFqn.set(name, moduleClass(name));
            }
        }
    }
    return [...byFqn.values()];
}

/**
 * What a package's own names are: the module consumers import it as, and its id. The module is the
 * directory it is installed in, since an npm alias installs a package under a name of the alias's
 * choosing, and a DefinitelyTyped package's module is the package it types, where its id is its own.
 * The id is written `npm:<package>`, so that it is never a module's name: a stale `@types/uuid` defines
 * the module `uuid`, and `uuid`, which ships its own types, is still the only package whose id that is.
 */
export function packageNames(dir: string): string[] {
    const installed = path.resolve(dir).split(path.sep).join("/");
    const nodeModules = "/node_modules/";
    const at = installed.lastIndexOf(nodeModules);
    const manifestName = packageManifest(dir)?.name;
    const directory = at >= 0 ? installed.substring(at + nodeModules.length) : path.basename(installed);
    const id = typeof manifestName === "string" ? manifestName : directory;
    return [packageNameOf(at >= 0 ? directory : id), `npm:${id}`];
}

/** Whether a file is one of the artifacts, or inside one and not in a package installed beneath it. */
function ownFilesOf(artifacts: string[]): (file: ts.SourceFile) => boolean {
    const roots = artifacts.flatMap(artifact => [path.resolve(artifact), ts.sys.realpath?.(artifact) ?? artifact]);
    return file => {
        const fileName = path.resolve(file.fileName);
        return roots.some(root => fileName === root ||
            containedIn(root, fileName) && !fileName.substring(root.length).includes(`${path.sep}node_modules${path.sep}`));
    };
}

/** What a type alias stands for: its own name where the alias names a structure, else the type it renames. */
function aliasTarget(checker: ts.TypeChecker, symbol: ts.Symbol): ts.Symbol {
    if (!(symbol.flags & ts.SymbolFlags.TypeAlias)) {
        return symbol;
    }
    const declared = checker.getDeclaredTypeOfSymbol(symbol);
    return declared.aliasSymbol ?? declared.symbol ?? symbol;
}

function namespaceExports(program: ts.Program, ownFiles: (file: ts.SourceFile) => boolean): string[] {
    return program.getSourceFiles().filter(ownFiles).flatMap(file =>
        file.statements.filter(ts.isNamespaceExportDeclaration).map(statement => statement.name.text));
}

/**
 * Every package's program loads TypeScript's default lib: 93 files, 3 MB of declarations, against a
 * typical package's few KB. Parsed and bound once and shared by every program after, as a language
 * service shares them across projects, a package costs only its own files.
 */
const LIB_SOURCE_FILES = new Map<string, ts.SourceFile>();

/**
 * The declaration files of packages, which many packages' programs load again: 1,270 packages of one
 * project parse 4,840 files 32,726 times, `csstype` and `@types/react` in 160 of them. Shared as the
 * default lib is, but kept only while the file reads the same, since an install can replace a package
 * in place and npm gives every file it unpacks the same modification time. Least recently used first
 * out once their text passes {@link SOURCE_FILE_CACHE_CHARACTERS}.
 */
const SOURCE_FILES = new Map<string, ts.SourceFile>();
const SOURCE_FILE_CACHE_CHARACTERS = 8 * 1024 * 1024;
let sourceFileCacheCharacters = 0;

function withCachedSourceFiles(host: ts.CompilerHost, options: ts.CompilerOptions): ts.CompilerHost {
    const libDir = path.dirname(ts.getDefaultLibFilePath(options)) + path.sep;
    const getSourceFile = host.getSourceFile;
    host.getSourceFile = (fileName, languageVersionOrOptions, onError, shouldCreateNewSourceFile) => {
        if (fileName.startsWith(libDir)) {
            let sourceFile = LIB_SOURCE_FILES.get(fileName);
            if (sourceFile === undefined) {
                sourceFile = getSourceFile.call(host, fileName, languageVersionOrOptions, onError, shouldCreateNewSourceFile);
                if (sourceFile) {
                    LIB_SOURCE_FILES.set(fileName, sourceFile);
                }
            }
            return sourceFile;
        }
        // A file parses differently as an ES module or CommonJS, which its package.json decides.
        const key = typeof languageVersionOrOptions === "object" ?
            `${languageVersionOrOptions.languageVersion}:${languageVersionOrOptions.impliedNodeFormat}:${languageVersionOrOptions.jsDocParsingMode}:${fileName}` :
            `${languageVersionOrOptions}:${fileName}`;
        const cached = SOURCE_FILES.get(key);
        if (cached !== undefined) {
            SOURCE_FILES.delete(key);
            sourceFileCacheCharacters -= cached.text.length;
            if (!shouldCreateNewSourceFile && host.readFile(fileName) === cached.text) {
                SOURCE_FILES.set(key, cached);
                sourceFileCacheCharacters += cached.text.length;
                return cached;
            }
        }
        const sourceFile = getSourceFile.call(host, fileName, languageVersionOrOptions, onError, shouldCreateNewSourceFile);
        if (sourceFile) {
            SOURCE_FILES.set(key, sourceFile);
            sourceFileCacheCharacters += sourceFile.text.length;
            for (const [oldest, file] of SOURCE_FILES) {
                if (sourceFileCacheCharacters <= SOURCE_FILE_CACHE_CHARACTERS) {
                    break;
                }
                SOURCE_FILES.delete(oldest);
                sourceFileCacheCharacters -= file.text.length;
            }
        }
        return sourceFile;
    };
    return host;
}

/** A class with or without its body, which the type mapping leaves off a class another file declares. */
function isClassType(type: Type | undefined): type is Type.Class {
    return Type.isClass(type) || type?.kind === Type.Kind.ShallowClass;
}

function arity(cls: Type.Class): number {
    return cls.typeParameters?.length ?? 0;
}

/** A TypeScript declaration/source FILE (e.g. a `lib.*.d.ts` of ambient globals), used directly as a program entry. */
function declarationFileEntry(artifact: string): string | undefined {
    return ts.sys.fileExists(artifact) && isTypeScript(artifact) ? artifact : undefined;
}

/** Top-level ambient type declarations of a script (non-module) file — a `lib.*.d.ts`'s globals; namespaces descended for nested types. */
function globalTypeSymbols(checker: ts.TypeChecker, sourceFile: ts.SourceFile): ts.Symbol[] {
    const out: ts.Symbol[] = [];
    const seen = new Set<ts.Symbol>();
    const push = (name: ts.Node | undefined): void => {
        const symbol = name ? checker.getSymbolAtLocation(name) : undefined;
        if (symbol && !seen.has(symbol)) {
            seen.add(symbol);
            out.push(symbol);
        }
    };
    const visit = (node: ts.Node): void => {
        if (ts.isInterfaceDeclaration(node) || ts.isClassDeclaration(node) ||
            ts.isEnumDeclaration(node) || ts.isTypeAliasDeclaration(node)) {
            push(node.name);
        } else if (ts.isModuleDeclaration(node)) {
            push(node.name);
            if (node.body && ts.isModuleBlock(node.body)) {
                node.body.statements.forEach(visit);
            }
        }
    };
    sourceFile.statements.forEach(visit);
    return out;
}

/**
 * A package directory's declaration entry, found by resolving the package's own name from inside
 * it so `types`, `exports` conditions and `typesVersions` all apply; else the declared `types`
 * file; else a top-level `index.d.ts` (then `index.ts`). Reaching none of them means the package
 * ships no types, which leaves the caller to fall back to its DefinitelyTyped package.
 */
function resolvePackageEntry(dir: string, options: ts.CompilerOptions, host: ts.ModuleResolutionHost): string | undefined {
    const manifest = packageManifest(dir);
    if (typeof manifest?.name === "string") {
        const conditions = options.customConditions ?? [];
        // A package's declarations count under whichever condition carries them, since no
        // consumer's import mode is choosing between `import` and `require` here.
        for (const attempt of [conditions, [...conditions, "require"]]) {
            const resolved = ts.resolveModuleName(manifest.name, path.join(dir, "__entry__.ts"),
                {...options, customConditions: attempt}, host).resolvedModule?.resolvedFileName;
            if (resolved && isTypeScript(resolved) && containedIn(dir, resolved)) {
                return resolved;
            }
        }
    }
    // An `exports` map without a `types` condition takes resolution to the runtime entry and stops
    // it there, while `types` still names the declarations.
    const declared = manifest?.types ?? manifest?.typings;
    if (typeof declared === "string") {
        const resolved = path.resolve(dir, declared);
        for (const candidate of [resolved, resolved + ".d.ts"]) {
            if (ts.sys.fileExists(candidate)) {
                return candidate;
            }
        }
    }
    for (const candidate of ["index.d.ts", "index.ts", "index.tsx"]) {
        const resolved = path.join(dir, candidate);
        if (ts.sys.fileExists(resolved)) {
            return resolved;
        }
    }
    return undefined;
}

/**
 * Whether `file` belongs to the package installed at `dir`. Resolution by name walks up the tree,
 * so a same-named package elsewhere can answer — which an npm alias (`"a": "npm:b@1"`) installs by
 * construction.
 */
function containedIn(dir: string, file: string): boolean {
    return path.resolve(file).startsWith(path.resolve(dir) + path.sep);
}

function packageManifest(dir: string): {name?: unknown, types?: unknown, typings?: unknown} | undefined {
    const packageJson = path.join(dir, "package.json");
    if (!ts.sys.fileExists(packageJson)) {
        return undefined;
    }
    try {
        return JSON.parse(ts.sys.readFile(packageJson) || "{}");
    } catch {
        // Malformed package.json; fall through to conventional entry points.
        return undefined;
    }
}

/**
 * The exported symbols of a module that name a type, resolving aliases and descending one
 * level into re-exported namespaces (e.g. `export = SomeNamespace`) to reach nested types.
 */
function enumerateTypeSymbols(checker: ts.TypeChecker, moduleSymbol: ts.Symbol): ts.Symbol[] {
    const out: ts.Symbol[] = [];
    const seen = new Set<ts.Symbol>();
    const queue: ts.Symbol[] = [...moduleExports(checker, moduleSymbol)];
    while (queue.length > 0) {
        let symbol = queue.shift()!;
        if (symbol.flags & ts.SymbolFlags.Alias) {
            symbol = checker.getAliasedSymbol(symbol);
        }
        if (seen.has(symbol)) {
            continue;
        }
        seen.add(symbol);
        if (symbol.flags & TYPE_SYMBOL_FLAGS) {
            out.push(symbol);
        }
        if (symbol.flags & (ts.SymbolFlags.ValueModule | ts.SymbolFlags.NamespaceModule)) {
            for (const nested of moduleExports(checker, symbol)) {
                queue.push(nested);
            }
        }
    }
    return out;
}

function moduleExports(checker: ts.TypeChecker, symbol: ts.Symbol): ts.Symbol[] {
    try {
        return checker.getExportsOfModule(symbol);
    } catch {
        const members: ts.Symbol[] = [];
        symbol.exports?.forEach(s => members.push(s));
        return members;
    }
}

// All class/interface/enum declarations of a symbol. Returns more than one for declaration
// merging (e.g. two `interface Req {...}` blocks, or a class merged with a namespace).
function classLikeDeclarations(
    symbol: ts.Symbol
): Array<ts.ClassDeclaration | ts.InterfaceDeclaration | ts.EnumDeclaration> {
    const out: Array<ts.ClassDeclaration | ts.InterfaceDeclaration | ts.EnumDeclaration> = [];
    for (const declaration of symbol.declarations ?? []) {
        if (ts.isClassDeclaration(declaration) || ts.isInterfaceDeclaration(declaration) || ts.isEnumDeclaration(declaration)) {
            out.push(declaration);
        }
    }
    return out;
}

/**
 * Populate `classType.methods`, which the normal mapping path leaves empty. Scoped to the
 * enumerator so parser output is unchanged: walk the declaration's method/constructor nodes,
 * map each via the public {@link JavaScriptTypeMapping.methodType}, and dedup by signature.
 */
function populateMethods(
    typeMapping: JavaScriptTypeMapping,
    node: ts.ClassDeclaration | ts.InterfaceDeclaration | ts.EnumDeclaration,
    classType: Type.Class
): void {
    if (!ts.isClassDeclaration(node) && !ts.isInterfaceDeclaration(node)) {
        return;
    }
    const seen = new Set<string>(classType.methods.map(m => Type.signature(m)));
    for (const member of node.members) {
        if (ts.isMethodDeclaration(member) || ts.isMethodSignature(member) || ts.isConstructorDeclaration(member)) {
            const method = typeMapping.methodType(member);
            if (!method) {
                continue;
            }
            method.declaringType = classType;
            const sig = Type.signature(method);
            if (seen.has(sig)) {
                continue;
            }
            seen.add(sig);
            classType.methods.push(method);
        }
    }
}
