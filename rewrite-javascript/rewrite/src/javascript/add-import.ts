import {JavaScriptVisitor} from "./visitor";
import {Comment, ElementRemovalFormatter, emptySpace, isIdentifier, J, rightPadded, singleSpace, space, spaceContainsNewline, splitAtLineEnd, Statement, TextComment, TrailingComma, Type} from "../java";
import {isObjectBindingPattern, JS, JSX, moduleExportName} from "./tree";
import {randomId, UUID} from "../uuid";
import {Cursor} from "../tree";
import {TypeVisitor} from "../java/type-visitor";
import {mapAsync, updateIfChanged} from "../util";
import {moduleName, packageNameOf, sameModule, spelledLike} from "./package-name";
import {emptyMarkers, findMarker, markers, MarkersKind} from "../markers";
import {NamedStyles} from "../style";
import {getStyle, SpacesStyle, StyleKind} from "./style";
import {bindingNames, compilationUnitOf, cursorOf, declarationsOf, deconflict, isFree, namesDeclaredIn, resolve, scopeOf, walk} from "./scope";
import {create as produce, Draft} from "mutative";
import {autoFormat} from "./format";
import {getPrettierStyle} from "./format/prettier-format";
import ts from "typescript";

export type QuoteChar = "'" | '"';

export enum ImportStyle {
    ES6Named,      // import { x } from 'module'
    ES6Namespace,  // import * as x from 'module'
    ES6Default,    // import x from 'module'
    CommonJS       // const x = require('module')
}

export interface AddImportOptions {
    /** The module name (e.g., 'fs', 'react') to import from.
     * Pass a `J.Literal` to reuse its source form, which carries the escapes and unicode form of a
     * specifier being moved from elsewhere in the source. A Prettier configuration settles the
     * quoting; see `quoteStyle`. */
    module: string | J.Literal;

    /** Optionally, the specific member to import from the module.
     * If not specified, adds a default import or namespace import.
     * Special values:
     * - 'default': Adds a default import from the module.
     *   When using 'default', the `alias` parameter is required.
     * - '*': Adds a namespace import (import * as alias from 'module').
     *   When using '*', the `alias` parameter is required.
     * Cannot be combined with `sideEffectOnly`. */
    member?: string;

    /** Optional alias for the imported member.
     * Required when member is 'default' or '*'.
     * Taken verbatim, never deconflicted: a caller that names an alias may already have
     * emitted code using it.
     * Cannot be combined with `sideEffectOnly`. */
    alias?: string;

    /** Preferred local name, deconflicted if the file already binds it. Stands in for `alias` where
     * `member` is 'default' or '*' and the caller wants a name it does not insist on.
     * Cannot be combined with `sideEffectOnly`. */
    preferredName?: string;

    /** If true, only add the import if the member is actually used in the file. Default: true
     * Cannot be combined with `sideEffectOnly`. */
    onlyIfReferenced?: boolean;

    /** If true, adds a side-effect import without bindings (e.g., `import 'module'` or `require('module')`).
     * Cannot be combined with `member`, `alias`, or `onlyIfReferenced`. */
    sideEffectOnly?: boolean;

    /** If true, adds a type-only import (e.g., `import type { Foo } from 'module'`).
     * Type-only imports are erased at compile time and do not generate runtime code.
     * Cannot be combined with `sideEffectOnly`. */
    typeOnly?: boolean;

    /**
     * Whether a new binding is a `require` (`CommonJS`) or an import (any other value). Unset, the
     * file decides, binding with `require` where it is CommonJS. The binding's shape follows `member`.
     */
    style?: ImportStyle;

    /** Quote character for the module specifier. If not specified, detected from the file.
     * A `J.Literal` module carries its own quoting and takes precedence over this. A Prettier
     * configuration outranks both, since running Prettier would arrive at its quote anyway. */
    quoteStyle?: QuoteChar;
}

/**
 * Ensures an import for `options.module` exists, queuing an `AddImport` edit where none already
 * serves the request. `maybeBind`'s ESM/CommonJS lane is this function; its own JSDoc carries the
 * return-value contract. `refuseCreate` answers `undefined` instead of queuing a new import,
 * without affecting whether an existing binding answers the request first.
 */
export function bindImport(
    visitor: JavaScriptVisitor<any>,
    options: AddImportOptions,
    refuseCreate?: boolean
): string | undefined {
    validate(options);
    const module = moduleNameOf(options.module);
    const sideEffectOnly = options.sideEffectOnly ?? false;
    const typeOnly = options.typeOnly ?? false;

    // A queued import binds the module as much as one already in the file, so it answers a later
    // request the same way; a name a merged request never emits would be referenced but not bound.
    for (const v of visitor.afterVisit || []) {
        if (v instanceof RebindImport && !sideEffectOnly && sameModule(v.to.module, module) &&
            memberName(v.to.member) === memberName(options.member) &&
            (options.alias === undefined || options.alias === v.boundName)) {
            return v.boundName;
        }
        if (!(v instanceof AddImport) || !sameModule(v.module, module) ||
            v.sideEffectOnly !== sideEffectOnly || !answersTypeOnly(v.typeOnly, typeOnly)) {
            continue;
        }
        // How a specifier prints, or what name would be nice, does not say which binding is wanted.
        // A pinned alias does: it asks for a binding of its own, which only the same request answers.
        const answers = options.alias
            ? v.alias === options.alias && v.member === options.member
            : memberName(v.member) === memberName(options.member);
        if (answers) {
            return v.bindingName;
        }
    }

    if (sideEffectOnly) {
        if (refuseCreate) {
            return undefined;
        }
        visitor.afterVisit.push(new AddImport(options));
        return undefined;
    }

    // A pinned alias is the whole answer, so the file has no say and nothing below needs to read it.
    if (options.alias) {
        if (refuseCreate) {
            return undefined;
        }
        visitor.afterVisit.push(new AddImport(options, options.alias));
        return options.alias;
    }

    const derived = derivedName(options);
    const cursor = cursorOf(visitor);
    const cu = cursor && compilationUnitOf(cursor);
    if (!cu) {
        if (refuseCreate) {
            return undefined;
        }
        visitor.afterVisit.push(new AddImport(options, derived));
        return derived;
    }

    // An import already serving this request answers it, under whatever name the file gave it —
    // only a pinned alias, returned above, asks for a binding of its own. Queuing a second import
    // would, on the next cycle, derive a suffixed name from the binding this call just added.
    const scope = scopeOf(cursor);
    for (const binding of moduleScopeBindings(cu)) {
        if (binding.module !== undefined && sameModule(binding.module, module) && binding.member === memberName(options.member) &&
            scope.declaringScope(binding.name) === cu) {
            if (!answersTypeOnly(binding.typeOnly ?? false, typeOnly)) {
                // The queued request finds this binding and drops its `type`, so the name stays
                visitor.afterVisit.push(new AddImport(options, binding.name));
            }
            return binding.name;
        }
    }

    if (refuseCreate) {
        return undefined;
    }

    // Only the module scope answers for a name, but any scope in the file occupies one. The queue
    // gives every later request for this module the name chosen here, so it has to clear the scopes
    // those references will sit in, which are not known yet.
    const taken = takenNames(namesDeclaredIn(cu), visitor);
    const name = deconflict(derived, candidate => taken.has(candidate));
    visitor.afterVisit.push(new AddImport(options, name));
    return name;
}

/** Rejects a request on its own terms, whatever the queue already holds. */
function validate(options: AddImportOptions): void {
    // Validate that a name is provided when member is 'default'
    if (options.member === 'default' && !options.alias && !options.preferredName) {
        throw new Error("When member is 'default', the alias parameter is required");
    }

    // Validate that a name is provided when member is '*' (namespace import)
    if (options.member === '*' && !options.alias && !options.preferredName) {
        throw new Error("When member is '*', the alias parameter is required");
    }

    // Validate that sideEffectOnly is not combined with incompatible options
    if (options.sideEffectOnly) {
        if (options.member !== undefined) {
            throw new Error("Cannot combine sideEffectOnly with member");
        }
        if (options.alias !== undefined) {
            throw new Error("Cannot combine sideEffectOnly with alias");
        }
        if (options.preferredName !== undefined) {
            throw new Error("Cannot combine sideEffectOnly with preferredName");
        }
        if (options.onlyIfReferenced !== undefined) {
            throw new Error("Cannot combine sideEffectOnly with onlyIfReferenced");
        }
        if (options.typeOnly) {
            throw new Error("Cannot combine sideEffectOnly with typeOnly");
        }
    }
}

/**
 * A request that named no local name and asks for no member of the module. Having expressed no
 * preference it has none to disappoint, so whatever the file already calls that module answers it.
 */
function anyNameAnswers(options: AddImportOptions): boolean {
    return !options.sideEffectOnly && memberName(options.member) === undefined &&
        options.alias === undefined && options.preferredName === undefined;
}

/** The local name a request asks for, before the file has a say in it. */
function derivedName(options: AddImportOptions): string {
    return options.alias ?? options.preferredName ?? memberName(options.member) ?? moduleNameOf(options.module);
}

/** `'default'` and an absent member both name a default import, which binds no member name of its own. */
export function memberName(member: string | undefined): string | undefined {
    return member === 'default' ? undefined : member;
}

/** A name introduced into the file's module scope, and where it came from when that is an import. */
export interface ModuleScopeBinding {
    name: string;
    module?: string;
    /** Carries the {@link AddImportOptions.member} spelling, so `undefined` means a default import. */
    member?: string;
    typeOnly?: boolean;
}

/** What the file's imports and `require`s bind at module scope, and the module each name comes from. */
export function moduleScopeBindings(cu: JS.CompilationUnit): ModuleScopeBinding[] {
    const bindings: ModuleScopeBinding[] = [];

    const declaredByVariables = (varDecl: J.VariableDeclarations): void => {
        for (const variable of varDecl.variables) {
            const required = requiredModule(variable.element?.initializer?.element);
            if (required !== undefined) {
                bindings.push(...requireBindings(variable.element?.name, required));
            }
        }
    };

    for (const stmt of cu.statements) {
        const statement = stmt.element;
        if (statement?.kind === JS.Kind.Import) {
            bindings.push(...importBindings(statement as JS.Import));
            continue;
        }
        for (const declaration of declarationsOf(statement)) {
            declaredByVariables(declaration);
        }
    }

    return bindings;
}

/**
 * Whether the file's syntax makes it an ES module: an import or any export form among its top-level
 * statements, or an `await` belonging to the module's top level, which may sit in a nested block or
 * expression but not in a function or type declaration. The file extension is not consulted, so a
 * `.mjs` or `.mts` file without such syntax answers false; {@link isCommonJs} reads the extension.
 */
export function hasEsmSyntax(cu: JS.CompilationUnit): boolean {
    return moduleSyntax(cu) === "esm";
}

/**
 * Whether the file is a CommonJS module, which binds a module it gains with `require`. A `.cjs` or
 * `.cts` file always is and a `.mjs` or `.mts` one never is. Any other file is when it has no
 * {@link hasEsmSyntax ES module syntax} and calls `require` or reads `exports` or `module.exports`
 * anywhere, inside a function too, except a function binding `require`, `exports` or `module` as
 * a parameter, as an AMD factory does.
 */
export function isCommonJs(cu: JS.CompilationUnit): boolean {
    if (cu.sourcePath.endsWith(".cjs") || cu.sourcePath.endsWith(".cts")) {
        return true;
    }
    // Node treats these as ES modules regardless of what they contain. `.js`/`.ts`/`.tsx` stay
    // ambiguous and fall through to the syntax.
    if (cu.sourcePath.endsWith(".mjs") || cu.sourcePath.endsWith(".mts")) {
        return false;
    }
    return moduleSyntax(cu) === "commonjs";
}

/** A tree is immutable, so an edited file is a new compilation unit and is read afresh. */
const moduleSyntaxes = new WeakMap<JS.CompilationUnit, "esm" | "commonjs" | "none">();

/**
 * What the file's syntax makes it, in one pass. ES module syntax wins over CommonJS. The top-level
 * statements are read first, and only a file without an import or export is walked, for a top-level
 * `await`. A file with no top-level `require` or `exports` assignment is also searched inside its
 * functions, except one binding `require`, `exports` or `module` itself, as an AMD factory does.
 */
function moduleSyntax(cu: JS.CompilationUnit): "esm" | "commonjs" | "none" {
    let syntax = moduleSyntaxes.get(cu);
    if (syntax === undefined) {
        moduleSyntaxes.set(cu, syntax = readModuleSyntax(cu));
    }
    return syntax;
}

function readModuleSyntax(cu: JS.CompilationUnit): "esm" | "commonjs" | "none" {
    let commonJs = false;
    for (const stmt of cu.statements) {
        if (isEsmStatement(stmt.element)) {
            return "esm";
        }
        commonJs ||= isRequireStatement(stmt.element) || assignsExports(stmt.element);
    }
    let esm = false;
    walk(cu.statements, node => {
        if (esm || isAwait(node)) {
            esm = true;
            return false;
        }
        if (!awaitlessKinds.has(node.kind)) {
            commonJs ||= marksCommonJs(node);
            return true;
        }
        // An `await` in here says nothing about the file, but a `require` still does.
        if (!commonJs && !bindsCommonJsName(node)) {
            walk(node, inner => {
                commonJs ||= marksCommonJs(inner);
                return !commonJs && (inner === node || !bindsCommonJsName(inner));
            });
        }
        return false;
    });
    return esm ? "esm" : commonJs ? "commonjs" : "none";
}

/**
 * `cu` without an empty `export {};`, which only marks a file without imports as a module, as
 * `RemoveImport` leaves one. An import makes it redundant. One carrying a comment is kept.
 */
function withoutModuleMarker(cu: JS.CompilationUnit): JS.CompilationUnit {
    const statements = cu.statements.filter(({element}) => !isModuleMarker(element));
    return statements.length === cu.statements.length ? cu : {...cu, statements};
}

function isModuleMarker(element: J | undefined): boolean {
    if (element?.kind !== JS.Kind.ExportDeclaration) {
        return false;
    }
    const declaration = element as JS.ExportDeclaration;
    return declaration.prefix.comments.length === 0 && declaration.modifiers.length === 0 &&
        !declaration.typeOnly.element && declaration.moduleSpecifier === undefined &&
        declaration.exportClause?.kind === JS.Kind.NamedExports &&
        (declaration.exportClause as JS.NamedExports).elements.elements.every(e => e.element.kind === J.Kind.Empty);
}

/** An import or any export form. */
function isEsmStatement(element: J | undefined): boolean {
    // `export {a, b}`, `export * from` and `export default` are statements of their own.
    // `export class`, `function` and `const` carry `export` as a modifier, as TypeScript's AST does.
    const modifiers = (element as {modifiers?: J.Modifier[]} | undefined)?.modifiers;
    return element?.kind === JS.Kind.Import ||
        element?.kind === JS.Kind.ExportDeclaration ||
        element?.kind === JS.Kind.ExportAssignment ||
        (modifiers?.some(m => m.keyword === "export") ?? false);
}

/** An `await` expression, a `for await` loop or an `await using` declaration. */
function isAwait(node: {kind: string}): boolean {
    return node.kind === JS.Kind.Await ||
        node.kind === JS.Kind.ForOfLoop && (node as JS.ForOfLoop).await !== undefined ||
        ((node as {modifiers?: J.Modifier[]}).modifiers?.some(m => m.keyword === "await") ?? false);
}

/** Function bodies and type declarations, where no `await` belongs to the module's top level. */
const awaitlessKinds = new Set<string>([
    J.Kind.MethodDeclaration, JS.Kind.ComputedPropertyMethodDeclaration, J.Kind.Lambda, JS.Kind.TypeDeclaration
]);

function marksCommonJs(node: {kind: string}): boolean {
    return node.kind === J.Kind.MethodInvocation && isRequireCall(node as J.MethodInvocation) ||
        node.kind === J.Kind.FieldAccess && isExportsAccess(node as J.FieldAccess);
}

const commonJsNames = new Set(['require', 'exports', 'module']);

/** Whether `node` is a function whose parameters bind `require`, `exports` or `module`. */
function bindsCommonJsName(node: {kind: string}): boolean {
    const parameters: J.RightPadded<J>[] = node.kind === J.Kind.MethodDeclaration
        ? (node as J.MethodDeclaration).parameters.elements
        : node.kind === J.Kind.Lambda ? (node as J.Lambda).parameters.parameters : [];
    return parameters.some(({element}) => (isIdentifier(element)
        ? [element.simpleName]
        : declarationsOf(element).flatMap(d =>
            d.variables.flatMap(v => bindingNames(v.element.name).map(b => b.name))))
        .some(name => commonJsNames.has(name)));
}

/** An assignment to `exports.x` or `module.exports`, or a property below either. */
function assignsExports(statement: J | undefined): boolean {
    let target = statement?.kind === J.Kind.Assignment ? (statement as J.Assignment).variable : undefined;
    while (target?.kind === J.Kind.FieldAccess) {
        if (isExportsAccess(target as J.FieldAccess)) {
            return true;
        }
        target = (target as J.FieldAccess).target;
    }
    return false;
}

/** `exports.x` or `module.exports`, where a CommonJS module publishes what it exports. */
function isExportsAccess(access: J.FieldAccess): boolean {
    const target = access.target;
    return isIdentifier(target) && (target.simpleName === 'exports' ||
        target.simpleName === 'module' && access.name.element.simpleName === 'exports');
}

/** The module a `const X = require('m')` declaration names, for the one variable it declares. */
export function requiredModuleOfDeclaration(declaration: J.VariableDeclarations): string | undefined {
    return declaration.variables.length === 1
        ? requiredModule(declaration.variables[0].element?.initializer?.element)
        : undefined;
}

/** The module a `require('...')` call names, `undefined` for a node that is anything else. */
export function requiredModule(initializer: J | undefined): string | undefined {
    return initializer?.kind === J.Kind.MethodInvocation
        ? requiredModuleOf(initializer as J.MethodInvocation)
        : undefined;
}

/** A `require(...)` call, whatever it is passed. `obj.require('x')` selects a method rather than loading a module. */
function isRequireCall(methodInv: J.MethodInvocation): boolean {
    return !methodInv.select && methodInv.name?.kind === J.Kind.Identifier &&
        (methodInv.name as J.Identifier).simpleName === 'require';
}

/**
 * The module a `require(...)` call loads. `obj.require('x')` selects a method rather than loading a
 * module, and a specifier that is not a string literal names none that can be read here.
 */
export function requiredModuleOf(methodInv: J.MethodInvocation): string | undefined {
    if (!isRequireCall(methodInv)) {
        return undefined;
    }
    const argument = methodInv.arguments?.elements[0]?.element;
    return argument?.kind === J.Kind.Literal && typeof (argument as J.Literal).value === 'string'
        ? moduleNameOf(argument as J.Literal)
        : undefined;
}

/** A `require` binds a module the way an import does, so the pool records it the same way. */
function requireBindings(pattern: J | undefined, module: string): ModuleScopeBinding[] {
    // A whole-module require binds no member, exactly as a default import does.
    if (pattern?.kind === J.Kind.Identifier) {
        return [{name: (pattern as J.Identifier).simpleName, module, member: undefined, typeOnly: false}];
    }
    return bindingNames(pattern).map(bound => bound.member === undefined
        ? {name: bound.name}
        : {name: bound.name, module, member: bound.member, typeOnly: false});
}

/** Whether a binding answers a request, given which of the two is type-only. A value import binds the type too. */
function answersTypeOnly(bindingTypeOnly: boolean, requestTypeOnly: boolean): boolean {
    return requestTypeOnly || !bindingTypeOnly;
}

/**
 * `jsImport` binding `member` as a value. A `type` on the member's specifier goes, and one on the
 * clause moves onto the clause's other specifiers.
 */
function asValueImport(jsImport: JS.Import, member: string | undefined): JS.Import {
    const clause = jsImport.importClause!;
    const named = clause.namedBindings?.kind === JS.Kind.NamedImports ? clause.namedBindings as JS.NamedImports : undefined;
    const imports = (specifier: J): boolean =>
        specifier.kind === JS.Kind.ImportSpecifier && specifierBinding(specifier as JS.ImportSpecifier)?.member === member;

    if (!clause.typeOnly) {
        return !named ? jsImport : produce(jsImport, draft => {
            for (const elem of (draft.importClause!.namedBindings as Draft<JS.NamedImports>).elements.elements) {
                const specifier = elem.element as Draft<JS.ImportSpecifier>;
                if (member !== undefined && imports(elem.element as J) && specifier.importType.element) {
                    specifier.specifier.prefix = specifier.importType.before;
                    specifier.importType = {...specifier.importType, before: emptySpace, element: false};
                }
            }
        });
    }
    return produce(jsImport, draft => {
        const draftClause = draft.importClause!;
        draftClause.typeOnly = false;
        // The space after `type` separates nothing once it is gone
        if (draftClause.name) {
            draftClause.name.element.prefix = emptySpace;
        } else if (draftClause.namedBindings) {
            draftClause.namedBindings.prefix = emptySpace;
            if (named) {
                (draftClause.namedBindings as Draft<JS.NamedImports>).elements.before = emptySpace;
            }
        }
        if (named) {
            for (const elem of (draftClause.namedBindings as Draft<JS.NamedImports>).elements.elements) {
                const specifier = elem.element as Draft<JS.ImportSpecifier>;
                if (!imports(elem.element as J) && specifier.kind === JS.Kind.ImportSpecifier) {
                    specifier.importType = {...specifier.importType, before: emptySpace, element: true};
                    specifier.specifier.prefix = singleSpace;
                }
            }
        }
    });
}

/** Whether `element` is the placeholder an empty `{}` of an import or destructuring parses to. */
function isEmptyPlaceholder(element: J | undefined): boolean {
    return element?.kind === J.Kind.Empty ||
        (element?.kind === JS.Kind.ImportSpecifier && (element as JS.ImportSpecifier).specifier.kind === J.Kind.Empty);
}

/** The member a specifier imports and the name it binds it under, which are the same absent an alias. */
function specifierBinding(specifier: JS.ImportSpecifier): { name: string; member: string } | undefined {
    if (specifier.specifier?.kind === J.Kind.Identifier) {
        const name = (specifier.specifier as J.Identifier).simpleName;
        return {name, member: name};
    }
    if (specifier.specifier?.kind !== JS.Kind.Alias) {
        return undefined;
    }
    const alias = specifier.specifier as JS.Alias;
    return alias.propertyName?.element && alias.alias?.kind === J.Kind.Identifier
        ? {name: (alias.alias as J.Identifier).simpleName, member: moduleExportName(alias.propertyName.element)}
        : undefined;
}

function importBindings(jsImport: JS.Import): ModuleScopeBinding[] {
    const moduleSpecifier = jsImport.moduleSpecifier?.element;
    const module = moduleSpecifier?.kind === J.Kind.Literal
        ? moduleNameOf(moduleSpecifier as J.Literal)
        : undefined;
    const importClause = jsImport.importClause;
    if (!importClause) {
        return [];
    }

    const typeOnly = importClause.typeOnly;
    const bindings: ModuleScopeBinding[] = [];

    if (importClause.name?.element?.kind === J.Kind.Identifier) {
        bindings.push({name: (importClause.name.element as J.Identifier).simpleName, module, member: undefined, typeOnly});
    }

    const namedBindings = importClause.namedBindings;
    if (namedBindings?.kind === J.Kind.Identifier) {
        bindings.push({name: (namedBindings as J.Identifier).simpleName, module, member: '*', typeOnly});
    } else if (namedBindings?.kind === JS.Kind.Alias) {
        const alias = (namedBindings as JS.Alias).alias;
        if (alias?.kind === J.Kind.Identifier) {
            bindings.push({name: (alias as J.Identifier).simpleName, module, member: '*', typeOnly});
        }
    } else if (namedBindings?.kind === JS.Kind.NamedImports) {
        for (const elem of (namedBindings as JS.NamedImports).elements.elements) {
            const bound = elem.element?.kind === JS.Kind.ImportSpecifier
                ? specifierBinding(elem.element as JS.ImportSpecifier)
                : undefined;
            if (bound) {
                const specifier = elem.element as JS.ImportSpecifier;
                bindings.push({...bound, module, typeOnly: typeOnly || specifier.importType.element});
            }
        }
    }

    return bindings;
}

/**
 * `names`, plus those pending `AddImport`s and `RebindImport`s on the `afterVisit` queue have
 * claimed. A queued `RemoveImport` does not free one: it removes only what the file leaves unused,
 * and binding a name it keeps is an error, where an unnecessary suffix merely reads oddly.
 */
export function takenNames(names: ReadonlySet<string>, visitor: JavaScriptVisitor<any>): Set<string> {
    const taken = new Set<string>(names);

    for (const v of visitor.afterVisit || []) {
        const claimed = claimedName(v);
        if (claimed) {
            taken.add(claimed);
        }
    }

    return taken;
}

/** As {@link takenNames}, for a caller asking about one name rather than probing repeatedly. */
export function nameTaken(name: string, names: ReadonlySet<string>, visitor: JavaScriptVisitor<any>): boolean {
    return names.has(name) || (visitor.afterVisit || []).some(v => claimedName(v) === name);
}

function claimedName(v: unknown): string | undefined {
    return v instanceof AddImport ? v.bindingName : v instanceof RebindImport ? v.boundName : undefined;
}

/**
 * The parser lifts surrogate pairs out of `valueSource` into `unicodeEscapes` and, when it does,
 * sets `value` to the quoted source (`parser.ts` `mapLiteral`), so neither field alone is the
 * module name. Reuniting them and reading the quoted text as the language does yields it for
 * either shape of literal.
 */
export function moduleNameOf(module: string | J.Literal): string {
    if (typeof module === 'string') {
        return module;
    }
    const source = module.valueSource;
    if (source === undefined) {
        return String(module.value);
    }
    let restored = '';
    let cut = 0;
    for (const escape of module.unicodeEscapes ?? []) {
        restored += source.slice(cut, escape.valueSourceIndex) + String.fromCharCode(parseInt(escape.codePoint, 16));
        cut = escape.valueSourceIndex;
    }
    restored += source.slice(cut);
    // an escape such as `\u00dc` names the character it spells
    const scanner = ts.createScanner(ts.ScriptTarget.Latest, false, ts.LanguageVariant.Standard, restored);
    const token = scanner.scan();
    if ((token === ts.SyntaxKind.StringLiteral || token === ts.SyntaxKind.NoSubstitutionTemplateLiteral) &&
        scanner.getTokenEnd() === restored.length) {
        return scanner.getTokenValue();
    }
    const quote = restored.charAt(0);
    return (quote === "'" || quote === '"' || quote === '`') && restored.endsWith(quote) && restored.length > 1
        ? restored.slice(1, -1)
        : restored;
}

function quoteOf(expression: J | undefined): QuoteChar | undefined {
    if (expression?.kind !== J.Kind.Literal) {
        return undefined;
    }
    const source = (expression as J.Literal).valueSource;
    const quote = source?.charAt(0);
    // JsxText carries raw text as its `valueSource`, so a leading quote alone does not make a
    // literal quote-delimited; requiring a matching pair keeps prose out of the tally.
    return (quote === "'" || quote === '"') && source!.length > 1 && source!.endsWith(quote)
        ? quote
        : undefined;
}

/**
 * The value a Prettier configuration on `cu` gives `option`, or Prettier's own `fallback` where the
 * configuration does not name it; `undefined` without a configuration in force. A configuration
 * outranks the file's own evidence, since running Prettier would arrive at its answer anyway.
 */
function prettierOption<T>(cu: JS.CompilationUnit, option: string, fallback: T): T | undefined {
    const prettier = getPrettierStyle(cu);
    if (!prettier || prettier.ignored) {
        return undefined;
    }
    const value = prettier.config[option];
    return typeof value === typeof fallback ? value as T : fallback;
}

/**
 * Pick the quote character for a module specifier being added to `cu`, so that it agrees
 * with the file it lands in. A Prettier configuration settles it; short of one, the caller's
 * `requested` quote, then an existing specifier as the most direct precedent.
 */
async function detectQuote(cu: JS.CompilationUnit, requested?: QuoteChar): Promise<QuoteChar> {
    const singleQuote = prettierOption(cu, 'singleQuote', false);
    if (singleQuote !== undefined) {
        return singleQuote ? "'" : '"';
    }
    if (requested) {
        return requested;
    }

    // Static imports are top-level, so the highest-ranked signal needs no traversal to find.
    for (const statement of cu.statements) {
        const element = statement.element;
        const topLevelQuote = element?.kind === JS.Kind.Import
            ? quoteOf((element as JS.Import).moduleSpecifier?.element)
            : element?.kind === JS.Kind.ExportDeclaration
                ? quoteOf((element as JS.ExportDeclaration).moduleSpecifier?.element)
                : undefined;
        if (topLevelQuote) {
            return topLevelQuote;
        }
    }

    let importQuote: QuoteChar | undefined;
    let requireQuote: QuoteChar | undefined;

    await new class extends JavaScriptVisitor<void> {
        override async visitImportDeclaration(jsImport: JS.Import, p: void): Promise<J | undefined> {
            importQuote ??= quoteOf(jsImport.moduleSpecifier?.element);
            return super.visitImportDeclaration(jsImport, p);
        }

        override async visitExportDeclaration(exportDeclaration: JS.ExportDeclaration, p: void): Promise<J | undefined> {
            importQuote ??= quoteOf(exportDeclaration.moduleSpecifier?.element);
            return super.visitExportDeclaration(exportDeclaration, p);
        }

        override async visitMethodInvocation(method: J.MethodInvocation, p: void): Promise<J | undefined> {
            if (!method.select && method.name?.kind === J.Kind.Identifier &&
                (method.name as J.Identifier).simpleName === 'require') {
                requireQuote ??= quoteOf(method.arguments?.elements[0]?.element);
            }
            return super.visitMethodInvocation(method, p);
        }

        override async visitJsxAttribute(attribute: JSX.Attribute, p: void): Promise<J | undefined> {
            // JSX attribute quoting answers to Prettier's `jsxSingleQuote`, so it is no evidence
            // about the quote style of ordinary strings.
            return attribute;
        }
    }().visit(cu, undefined);

    // Imports outrank requires; that ordering is what makes the import-only scan above sound.
    const specifierQuote = importQuote ?? requireQuote;
    if (specifierQuote) {
        return specifierQuote;
    }

    return dominantQuote(cu);
}

/**
 * The quote a string added to `cu` should be written in, `'` without a compilation unit. A Prettier
 * configuration settles it; short of one, the more common of `'` and `"` among the file's string
 * literals, and `'` on a tie.
 */
export function preferredQuote(cu: JS.CompilationUnit | undefined): QuoteChar {
    if (!cu) {
        return "'";
    }
    const singleQuote = prettierOption(cu, 'singleQuote', false);
    if (singleQuote !== undefined) {
        return singleQuote ? "'" : '"';
    }
    return dominantQuote(cu);
}

const dominantQuotes = new WeakMap<JS.CompilationUnit, QuoteChar>();

/**
 * The more common of `'` and `"` among the string literals of `cu`, `'` on a tie. JSX attributes
 * answer to Prettier's `jsxSingleQuote` instead, so their strings are not counted.
 */
function dominantQuote(cu: JS.CompilationUnit): QuoteChar {
    let quote = dominantQuotes.get(cu);
    if (quote === undefined) {
        let single = 0;
        let double = 0;
        walk(cu, node => {
            if (node.kind === JS.Kind.JsxAttribute) {
                return false;
            }
            const literalQuote = quoteOf(node as J);
            if (literalQuote === "'") {
                single++;
            } else if (literalQuote === '"') {
                double++;
            }
            return true;
        });
        quote = double > single ? '"' : "'";
        dominantQuotes.set(cu, quote);
    }
    return quote;
}

/** Top-level statements that end in `;` in a file that uses semicolons at all. */
const semicolonTerminated = new Set<string>([
    JS.Kind.Import, JS.Kind.ExportDeclaration, JS.Kind.ExportAssignment, JS.Kind.TypeDeclaration,
    JS.Kind.ExpressionStatement, J.Kind.VariableDeclarations, J.Kind.MethodInvocation, J.Kind.Assignment
]);

/**
 * Whether an import statement added to `cu` should end in `;`. A Prettier configuration settles
 * it; short of one, the file's imports, then its other statements that would take one.
 */
function detectSemi(cu: JS.CompilationUnit): boolean {
    const semi = prettierOption(cu, 'semi', true);
    if (semi !== undefined) {
        return semi;
    }
    const tally = (kinds: (kind: string) => boolean): number => {
        let score = 0;
        for (const statement of cu.statements) {
            if (statement.element && kinds(statement.element.kind)) {
                score += findMarker(statement, J.Markers.Semicolon) ? 1 : -1;
            }
        }
        return score;
    };
    const score = cu.statements.some(s => s.element?.kind === JS.Kind.Import)
        ? tally(kind => kind === JS.Kind.Import)
        : tally(kind => semicolonTerminated.has(kind));
    return score >= 0;
}

/**
 * Whether a brace list added to `cu` is written `{ x }` rather than `{x}`. A Prettier configuration
 * settles it. Short of one, the file's own single-line import, export and `require` lists decide,
 * then the style in force.
 */
function detectBraceSpacing(cu: JS.CompilationUnit): boolean {
    const bracketSpacing = prettierOption(cu, 'bracketSpacing', true);
    if (bracketSpacing !== undefined) {
        return bracketSpacing;
    }
    let score = 0;
    for (const statement of cu.statements) {
        const element = statement.element;
        const namedBindings = element?.kind === JS.Kind.Import
            ? (element as JS.Import).importClause?.namedBindings
            : element?.kind === JS.Kind.ExportDeclaration ? (element as JS.ExportDeclaration).exportClause : undefined;
        const declaration = requireDeclarationOf(element);
        const pattern = declaration && requirePattern(declaration);
        const first = namedBindings?.kind === JS.Kind.NamedImports || namedBindings?.kind === JS.Kind.NamedExports
            ? (namedBindings as JS.NamedImports | JS.NamedExports).elements.elements[0]?.element
            : isObjectBindingPattern(pattern) ? pattern.bindings.elements[0]?.element : undefined;
        // A list laid out one per line says nothing about how a one-line list is spaced.
        if (first && !isEmptyPlaceholder(first) && !first.prefix.whitespace.includes('\n')) {
            score += first.prefix.whitespace.length > 0 ? 1 : -1;
        }
    }
    if (score !== 0) {
        return score > 0;
    }
    return (getStyle(StyleKind.SpacesStyle, cu) as SpacesStyle).within.es6ImportExportBraces;
}

/**
 * Lays out the import statement `AddImport` wrote, so that a Prettier configuration's print width,
 * say, reaches it. Its quote, brace spacing and semicolon were already chosen to match the file.
 */
async function formatImport<P>(cu: JS.CompilationUnit, id: UUID, p: P, braceSpacing?: boolean): Promise<JS.CompilationUnit> {
    // The formatter would otherwise re-space the braces by the style in force, over the file's own evidence.
    const spaces = getStyle(StyleKind.SpacesStyle, cu) as SpacesStyle;
    const styles: NamedStyles<string>[] | undefined =
        braceSpacing === undefined || braceSpacing === spaces.within.es6ImportExportBraces ? undefined : [{
            kind: MarkersKind.NamedStyles,
            id: randomId(),
            name: "org.openrewrite.javascript.AddImport",
            displayName: "Brace spacing detected by AddImport",
            tags: [],
            styles: [{...spaces, within: {...spaces.within, es6ImportExportBraces: braceSpacing}} as SpacesStyle]
        }];
    return await new class extends JavaScriptVisitor<P> {
        override async visitImportDeclaration(jsImport: JS.Import, p: P): Promise<J | undefined> {
            return jsImport.id === id ? await autoFormat(jsImport, p, undefined, this.cursor.parent, styles) : jsImport;
        }
    }().visit(cu, p) as JS.CompilationUnit;
}

/**
 * As {@link formatImport}, for an import that gained specifiers. Short of a Prettier configuration
 * deciding the whole line, the statement's own text says more about its spacing than a
 * repository-wide style does, and the merge reads it directly.
 */
async function formatMergedImport<P>(cu: JS.CompilationUnit, id: UUID, p: P): Promise<JS.CompilationUnit> {
    return getPrettierStyle(cu)?.ignored === false ? formatImport(cu, id, p) : cu;
}

/**
 * Adds the import {@link AddImportOptions} describes, under the name derived there. An import
 * already in the file answers where it binds that same name, or where the request expressed no
 * preference at all. Reuse under some other name belongs to {@link bindImport}, whose caller
 * learns which name came back; a recipe driving this visitor is stuck with the one it derived.
 */
export class AddImport<P> extends JavaScriptVisitor<P> {
    readonly module: string;
    /** Set when the caller supplied the module specifier as a literal; printed verbatim. */
    readonly moduleValueSource?: string;
    readonly moduleUnicodeEscapes?: J.LiteralUnicodeEscape[];
    readonly member?: string;
    readonly alias?: string;
    readonly onlyIfReferenced: boolean;
    readonly sideEffectOnly: boolean;
    readonly typeOnly: boolean;
    readonly style?: ImportStyle;
    readonly quoteStyle?: QuoteChar;
    /** The local name this import binds; `undefined` for a side-effect import. */
    readonly bindingName?: string;
    /**
     * A default import the request named no local name for, so whatever the file already calls
     * that module answers it.
     */
    readonly anyNameAnswers: boolean;

    /**
     * @param group The rebind moves this import takes in. It goes where their statement was,
     * laid out and ordered as it was.
     * @param attributes the `with {…}` clause the import carries, which a binding moved from another
     * import keeps. An import of the module takes the member in only where its attributes are the same.
     */
    constructor(
        options: AddImportOptions,
        bindingName?: string,
        private readonly group?: RebindGroup,
        readonly attributes?: JS.ImportAttributes
    ) {
        super();

        validate(options);

        this.module = moduleNameOf(options.module);
        this.moduleValueSource = typeof options.module === 'string' ? undefined : options.module.valueSource;
        this.moduleUnicodeEscapes = typeof options.module === 'string' ? undefined : options.module.unicodeEscapes;
        this.member = options.member;
        this.alias = options.alias;
        this.onlyIfReferenced = options.onlyIfReferenced ?? true;
        this.sideEffectOnly = options.sideEffectOnly ?? false;
        this.typeOnly = options.typeOnly ?? false;
        this.style = options.style;
        this.quoteStyle = options.quoteStyle;
        this.bindingName = this.sideEffectOnly ? undefined : bindingName ?? derivedName(options);
        this.anyNameAnswers = anyNameAnswers(options);
    }

    /**
     * Extract module name from a module specifier literal
     */
    private getModuleName(moduleSpecifier: J): string | undefined {
        if (moduleSpecifier.kind !== J.Kind.Literal) {
            return undefined;
        }
        return moduleNameOf(moduleSpecifier as J.Literal);
    }


    override async visitJsCompilationUnit(compilationUnit: JS.CompilationUnit, p: P): Promise<J | undefined> {
        // First, check if the import already exists
        const hasImport = await this.checkImportExists(compilationUnit);
        if (hasImport) {
            return compilationUnit;
        }

        // A type-only binding of the member would leave a value use unbound, and a second binding
        // of the same name would not compile, so the binding the file has loses its `type`
        if (!this.typeOnly && !this.sideEffectOnly) {
            const statements = compilationUnit.statements.map(stmt => {
                const element = stmt.element;
                return element?.kind === JS.Kind.Import &&
                    importBindings(element as JS.Import).some(b => b.typeOnly && this.bindsSameName(b))
                    ? {...stmt, element: asValueImport(element as JS.Import, memberName(this.member))}
                    : stmt;
            });
            if (statements.some((stmt, i) => stmt !== compilationUnit.statements[i])) {
                return {...compilationUnit, statements} as JS.CompilationUnit;
            }
        }

        // If onlyIfReferenced is true, check if the identifier is actually used
        // Skip this check for side-effect imports
        if (!this.sideEffectOnly && this.onlyIfReferenced) {
            const isReferenced = await this.checkIdentifierReferenced(compilationUnit);
            if (!isReferenced) {
                return compilationUnit;
            }
        }

        // An `import` would make a file that binds its modules with `require` an ES module and change
        // how everything in it loads. An explicit `style` overrides, which is how a caller converting
        // the file to ESM asks for an import.
        if (this.style === undefined ? isCommonJs(compilationUnit) : this.style === ImportStyle.CommonJS) {
            // A `require` binds values only.
            return this.typeOnly ? compilationUnit : this.addRequire(compilationUnit);
        }

        // For named imports, check if we can merge into an existing import from the same module
        // This handles both:
        // - Case 1: Existing import has named bindings - merge into them
        // - Case 2: Default import without named bindings - add named bindings
        // Don't try to merge default imports (member === 'default'), side-effect imports, or namespace imports (member === '*')
        if (!this.sideEffectOnly && this.member !== undefined && this.member !== 'default' && this.member !== '*') {
            const mergedCu = await this.tryMergeIntoExistingImport(compilationUnit, p);
            if (mergedCu !== compilationUnit) {
                return mergedCu;
            }
        }

        // Add ES6 import (handles ES6Named, ES6Namespace, ES6Default)
        // Find the position to insert the import
        const placement = this.placementInGroup(compilationUnit);
        const insertionIndex = placement?.index ?? this.findImportInsertionIndex(compilationUnit);
        // An import in a dropped statement's place takes that statement's prefix, and what followed keeps its own.
        const {cu, line} = placement?.replacing
            ? {cu: compilationUnit, line: undefined}
            : withLineEndTaken(compilationUnit, insertionIndex);
        const created = await this.createImportStatement(cu, insertionIndex, p);
        const newImport = {...created, prefix: placement?.replacing?.prefix ?? afterLine(line, created.prefix)};
        this.group?.created.push(newImport.id);

        const withImport = await this.produceJavaScript(cu, p, async draft => {
            // Insert the import at the appropriate position
            const semicolonMarkers = detectSemi(cu)
                ? markers({kind: J.Markers.Semicolon, id: randomId()})
                : emptyMarkers;

            if (placement?.replacing) {
                // The import goes before the statement `replacing.next` names, or at the end of the file.
                const following = placement.replacing.next;
                const next = cu.statements[insertionIndex];
                draft.statements = [
                    ...cu.statements.slice(0, insertionIndex),
                    rightPadded(newImport, emptySpace, semicolonMarkers),
                    ...(following ? [{...next, element: {...next.element!, prefix: following.prefix}}] : []),
                    ...cu.statements.slice(insertionIndex + 1)
                ];
            } else if (insertionIndex === prologueLength(cu)) {
                // The `after` space should be empty since any semicolon is printed after it
                const next = cu.statements[insertionIndex];
                draft.statements = [
                    ...cu.statements.slice(0, insertionIndex),
                    rightPadded(newImport, emptySpace, semicolonMarkers),
                    ...(next ? [{
                        ...next,
                        element: next.element
                            ? {...next.element, prefix: splitAtBodyStart(next.element.prefix).behind}
                            : undefined
                    } as J.RightPadded<Statement>] : []),
                    ...cu.statements.slice(insertionIndex + 1)
                ];
            } else {
                // Insert after existing imports
                const before = cu.statements.slice(0, insertionIndex);
                const after = cu.statements.slice(insertionIndex);

                //The `after` space is empty, spacing comes from next statement's prefix
                // A next statement on the import's line moves to its own, with the comments ahead of it
                if (after.length > 0 && after[0].element) {
                    const currentPrefix = after[0].element.prefix;
                    const needsNewline = !currentPrefix.whitespace.includes('\n');

                    const updatedNextStatement = needsNewline ? {
                        ...after[0],
                        element: {...after[0].element, prefix: {...currentPrefix, whitespace: "\n"}}
                    } : after[0];

                    draft.statements = [
                        ...before,
                        rightPadded(newImport, emptySpace, semicolonMarkers),
                        updatedNextStatement,
                        ...after.slice(1)
                    ];
                } else {
                    draft.statements = [
                        ...before,
                        rightPadded(newImport, emptySpace, semicolonMarkers),
                        ...after
                    ];
                }
            }
        });

        const formatted = await formatImport(withoutModuleMarker(withImport), newImport.id, p,
            detectBraceSpacing(compilationUnit));
        return this.group ? withRunSorted(formatted, new Set(this.group.created)) : formatted;
    }

    /**
     * Try to merge the new member into an existing import from the same module
     */
    private async tryMergeIntoExistingImport(compilationUnit: JS.CompilationUnit, p: P): Promise<JS.CompilationUnit> {
        for (let i = 0; i < compilationUnit.statements.length; i++) {
            const stmt = compilationUnit.statements[i];
            const statement = stmt.element;

            if (statement?.kind === JS.Kind.Import) {
                const jsImport = statement as JS.Import;
                if (!acceptsNamedMember(compilationUnit, jsImport, this.module, this.typeOnly, this.attributes)) {
                    continue;
                }
                const importClause = jsImport.importClause!;

                // Case 1: Existing import has named bindings - merge into them
                if (importClause.namedBindings) {
                    // We found a matching import with named bindings - merge into it
                    return formatMergedImport(await this.produceJavaScript(compilationUnit, p, async draft => {
                        const namedImports = importClause.namedBindings as JS.NamedImports;
                        const existingElements = namedImports.elements.elements;

                        // A list the rebind group's statement wrote keeps that order. Any other list is
                        // taken as alphabetical, case-insensitive.
                        const names = existingElements.map(elem => elem.element?.kind === JS.Kind.ImportSpecifier
                            ? specifierBinding(elem.element as JS.ImportSpecifier)?.name ?? ''
                            : '');
                        const newName = this.bindingName!.toLowerCase();
                        let insertIndex = this.group?.insertionIndex(names, this.bindingName!) ??
                            names.findIndex((name, j) =>
                                existingElements[j].element?.kind === JS.Kind.ImportSpecifier &&
                                newName.localeCompare(name.toLowerCase()) < 0);
                        if (insertIndex === -1) insertIndex = existingElements.length;

                        // Detect spacing style from existing elements:
                        // - firstElementPrefix: space after { (from first element's prefix)
                        // - trailingSpace: space before } (from last element's after)
                        const firstElementPrefix = existingElements[0]?.element?.prefix ?? emptySpace;
                        const lastIndex = existingElements.length - 1;
                        // What separates one element from the next after its comma: the space in front of
                        // the second element, or for a lone element on its own line, that line break.
                        const separator = existingElements[1]?.element?.prefix ??
                            (firstElementPrefix.whitespace.includes('\n') ? firstElementPrefix : singleSpace);
                        // A trailing comma is a marker on the last element rather than padding, so with
                        // one present the space before `}` lives in the marker's suffix, not in `after`.
                        const trailingComma = findMarker<TrailingComma>(existingElements[lastIndex], J.Markers.TrailingComma);
                        const trailingSpace = trailingComma ? trailingComma.suffix : existingElements[lastIndex].after;

                        // Build the new elements array with proper spacing
                        const updatedNamedImports: JS.NamedImports = await this.produceJavaScript(
                            namedImports, p, async namedDraft => {
                                const newSpecifier = this.createImportSpecifier();

                                if (existingElements.every(elem => isEmptyPlaceholder(elem.element))) {
                                    const braceSpace = detectBraceSpacing(compilationUnit) ? singleSpace : emptySpace;
                                    namedDraft.elements = {
                                        ...namedImports.elements,
                                        elements: [rightPadded({...newSpecifier, prefix: braceSpace}, braceSpace)]
                                    };
                                    return;
                                }

                                const newElements = existingElements.flatMap((elem, j) => {
                                    const results: J.RightPadded<JS.ImportSpecifier>[] = [];
                                    if (j === insertIndex) {
                                        // Insert new element here
                                        // First element gets the same prefix as the original first element
                                        // Other positions get a single space (separator after comma)
                                        const prefix = j === 0 ? firstElementPrefix : separator;
                                        results.push(rightPadded({...newSpecifier, prefix}, emptySpace));
                                    }
                                    // Adjust existing element: if inserting before first, give it space prefix
                                    let adjusted = elem;
                                    if (j === 0 && insertIndex === 0 && elem.element) {
                                        adjusted = {...elem, element: {...elem.element, prefix: separator}};
                                    }
                                    // Last element before a new trailing element loses its trailing space,
                                    // and hands off its trailing comma to the element that becomes last.
                                    if (j === lastIndex && insertIndex > lastIndex) {
                                        adjusted = trailingComma ?
                                            {
                                                ...adjusted,
                                                markers: {
                                                    ...adjusted.markers,
                                                    markers: adjusted.markers.markers.filter(m => m !== trailingComma)
                                                }
                                            } :
                                            {...adjusted, after: emptySpace};
                                    }
                                    results.push(adjusted);
                                    return results;
                                });

                                // Append at end if inserting after all existing elements
                                if (insertIndex > lastIndex) {
                                    const appended = rightPadded(
                                        {...newSpecifier, prefix: separator},
                                        trailingComma ? emptySpace : trailingSpace);
                                    newElements.push(trailingComma ?
                                        {...appended, markers: markers(trailingComma)} :
                                        appended);
                                }

                                namedDraft.elements = {...namedImports.elements, elements: newElements};
                            }
                        );

                        // Update the import with the new named imports
                        const updatedImport: JS.Import = await this.produceJavaScript(
                            jsImport, p, async importDraft => {
                                importDraft.importClause = await this.produceJavaScript(
                                    importClause, p, async clauseDraft => {
                                        clauseDraft.namedBindings = updatedNamedImports;
                                    }
                                );
                            }
                        );

                        // Replace the statement in the compilation unit
                        draft.statements = compilationUnit.statements.map((s, idx) =>
                            idx === i ? {...s, element: updatedImport} : s
                        );
                    }), jsImport.id, p);
                }

                // Case 2: Default import without named bindings - add named bindings
                // Transform: import React from 'react' -> import React, { useState } from 'react'
                if (importClause.name) {
                    return formatMergedImport(await this.produceJavaScript(compilationUnit, p, async draft => {
                        const newSpecifier = this.createImportSpecifier();

                        // Get the spaces style for brace spacing
                        const spacesStyle = getStyle(StyleKind.SpacesStyle, compilationUnit) as SpacesStyle;
                        const braceSpace = spacesStyle.within.es6ImportExportBraces ? singleSpace : emptySpace;

                        // Create new NamedImports with a single element
                        // Apply brace spacing: space after { is in specifier's prefix, space before } is in after
                        const namedImports: JS.NamedImports = {
                            id: randomId(),
                            kind: JS.Kind.NamedImports,
                            prefix: singleSpace,
                            markers: emptyMarkers,
                            elements: {
                                kind: J.Kind.Container,
                                before: emptySpace,
                                elements: [rightPadded({...newSpecifier, prefix: braceSpace}, braceSpace)],
                                markers: emptyMarkers
                            }
                        };

                        // Update the import clause to include named bindings
                        // Also update name.after to emptySpace since the comma goes right after the name
                        const updatedImport: JS.Import = await this.produceJavaScript(
                            jsImport, p, async importDraft => {
                                importDraft.importClause = await this.produceJavaScript(
                                    importClause, p, async clauseDraft => {
                                        // Remove space after default name (comma goes right after)
                                        if (clauseDraft.name) {
                                            clauseDraft.name = {...clauseDraft.name, after: emptySpace};
                                        }
                                        clauseDraft.namedBindings = namedImports;
                                    }
                                );
                                // Ensure moduleSpecifier has proper space before 'from'
                                if (importDraft.moduleSpecifier) {
                                    importDraft.moduleSpecifier = {
                                        ...importDraft.moduleSpecifier,
                                        before: singleSpace
                                    };
                                }
                            }
                        );

                        // Replace the statement in the compilation unit
                        draft.statements = compilationUnit.statements.map((s, idx) =>
                            idx === i ? {...s, element: updatedImport} : s
                        );
                    }), jsImport.id, p);
                }
            }
        }

        return compilationUnit;
    }

    /**
     * Check if the import already exists in the compilation unit
     */
    private async checkImportExists(compilationUnit: JS.CompilationUnit): Promise<boolean> {
        for (const stmt of compilationUnit.statements) {
            const statement = stmt.element;

            // Any top-level require of the module loads it, which is all a side-effect request asks.
            if (this.sideEffectOnly && requiredModulesOf(statement).some(m => sameModule(m, this.module))) {
                return true;
            }

            // Check ES6 imports
            if (statement?.kind === JS.Kind.Import) {
                const jsImport = statement as JS.Import;
                if (this.isMatchingImport(jsImport)) {
                    return true;
                }
            }

            // Check CommonJS require statements
            if (statement?.kind === J.Kind.VariableDeclarations) {
                const varDecl = statement as J.VariableDeclarations;
                if (this.isMatchingRequire(varDecl)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Check if the import matches what we're trying to add
     */
    private isMatchingImport(jsImport: JS.Import): boolean {
        const moduleSpecifier = jsImport.moduleSpecifier?.element;
        const module = moduleSpecifier && this.getModuleName(moduleSpecifier);
        if (module === undefined || !sameModule(module, this.module)) {
            return false;
        }

        // A side-effect import is the clause-less one, and no import carrying bindings stands in
        // for it — nor it for them.
        const importClause = jsImport.importClause;
        if (!importClause || this.sideEffectOnly) {
            return !importClause && this.sideEffectOnly;
        }

        return importBindings(jsImport).some(binding => this.answeredBy(binding));
    }

    /** Whether a binding the file already has serves this request. */
    private answeredBy(binding: ModuleScopeBinding): boolean {
        return this.bindsSameName(binding) && answersTypeOnly(binding.typeOnly ?? false, this.typeOnly);
    }

    /** Whether `binding` binds this request's member under its name, whether or not it is type-only. */
    private bindsSameName(binding: ModuleScopeBinding): boolean {
        return binding.module !== undefined && sameModule(binding.module, this.module) &&
            binding.member === memberName(this.member) &&
            (this.anyNameAnswers || binding.name === this.bindingName);
    }

    /**
     * Check if this is a matching CommonJS require statement
     */
    private isMatchingRequire(varDecl: J.VariableDeclarations): boolean {
        if (varDecl.variables.length !== 1) {
            return false;
        }
        const namedVar = varDecl.variables[0].element;
        const module = requiredModule(namedVar?.initializer?.element);
        if (module === undefined || !sameModule(module, this.module)) {
            return false;
        }
        return requireBindings(namedVar!.name, module).some(binding => this.answeredBy(binding));
    }

    /**
     * Extract the module name from a class type by traversing the owningClass chain
     * or extracting it from the FQN.
     */
    private getModuleFromClassType(classType: Type.Class): string | undefined {
        if (Type.isFunctionType(classType)) {
            return undefined;
        }
        // Traverse owningClass chain to find the root
        let current: Type.Class = classType;
        while (current.owningClass && Type.isClass(current.owningClass)) {
            current = current.owningClass as Type.Class;
        }
        // If there's still an owningClass (non-Class type), use it
        if (current.owningClass) {
            return Type.FullyQualified.getFullyQualifiedName(current.owningClass);
        }
        // For top-level classes, extract module from FQN (e.g., "zod.ZodError" -> "zod")
        const fqn = current.fullyQualifiedName;
        const dotIndex = fqn.lastIndexOf('.');
        if (dotIndex > 0) {
            return fqn.substring(0, dotIndex);
        }
        // The FQN itself might be the module (e.g., "zod" for z from zod)
        return fqn;
    }

    /**
     * Extract the module name from a type (method, class, or variable).
     */
    private getModuleFromType(type: Type | undefined, fieldType: Type | undefined): string | undefined {
        if (type && Type.isMethod(type)) {
            return Type.FullyQualified.getFullyQualifiedName((type as Type.Method).declaringType);
        }
        if (type && Type.isClass(type)) {
            return this.getModuleFromClassType(type as Type.Class);
        }
        if (fieldType?.kind === Type.Kind.Variable) {
            const variableType = fieldType as Type.Variable;
            if (variableType.owner) {
                return Type.FullyQualified.getFullyQualifiedName(variableType.owner);
            }
        }
        return undefined;
    }

    /**
     * Check if a class type matches the expected module.
     * Handles direct FQN match, owningClass chain match, and FQN prefix match.
     */
    private classTypeMatchesModule(classType: Type.Class, expectedModule: string): boolean {
        const fqn = classType.fullyQualifiedName;
        // Direct match: class FQN equals the expected module (e.g., z from zod where z's type FQN is "zod")
        if (sameModule(fqn, expectedModule)) {
            return true;
        }
        // Check via owningClass chain or FQN prefix
        const moduleFromType = this.getModuleFromClassType(classType);
        return moduleFromType !== undefined && sameModule(moduleFromType, expectedModule);
    }

    /**
     * Check if the identifier is actually referenced in the file
     */
    private async checkIdentifierReferenced(compilationUnit: JS.CompilationUnit): Promise<boolean> {
        // For namespace imports, we cannot use type attribution to detect usage
        // because the namespace itself is used as an identifier, not individual members.
        // For simplicity, we skip the onlyIfReferenced check for namespace imports.
        if (this.member === '*') {
            // TODO: Implement proper namespace usage detection by checking if alias identifier is used
            return true;
        }

        // Step 1: Find the expected declaring type by examining existing imports from the same module
        let expectedDeclaringType: string | undefined;

        for (const stmt of compilationUnit.statements) {
            const statement = stmt.element;

            if (statement?.kind === JS.Kind.Import) {
                const jsImport = statement as JS.Import;
                const moduleSpecifier = jsImport.moduleSpecifier?.element;

                if (!moduleSpecifier) {
                    continue;
                }

                const moduleName = this.getModuleName(moduleSpecifier);
                if (moduleName === undefined || !sameModule(moduleName, this.module)) {
                    continue;  // Not the module we're interested in
                }

                // Found an existing import from our target module
                // Extract the declaring type from any imported member with type attribution
                const importClause = jsImport.importClause;
                if (importClause?.namedBindings?.kind === JS.Kind.NamedImports) {
                    const namedImports = importClause.namedBindings as JS.NamedImports;
                    for (const elem of namedImports.elements.elements) {
                        const specifier = elem.element;
                        if (specifier?.kind === JS.Kind.ImportSpecifier) {
                            const importSpec = specifier as JS.ImportSpecifier;
                            let identifier: J.Identifier | undefined;
                            if (importSpec.specifier?.kind === J.Kind.Identifier) {
                                identifier = importSpec.specifier as J.Identifier;
                            } else if (importSpec.specifier?.kind === JS.Kind.Alias) {
                                const aliasSpec = importSpec.specifier as JS.Alias;
                                if (aliasSpec.alias?.kind === J.Kind.Identifier) {
                                    identifier = aliasSpec.alias as J.Identifier;
                                }
                            }

                            expectedDeclaringType = this.getModuleFromType(identifier?.type, identifier?.fieldType);
                            if (expectedDeclaringType) {
                                break;  // Found it!
                            }
                        }
                    }
                }

                if (expectedDeclaringType) {
                    break;  // No need to scan more imports
                }
            }
        }

        // Step 2: Look for references that match
        const targetName = this.bindingName;
        const targetModule = this.module;
        let found = false;
        const self = this;
        const matchesModule = (name: string | undefined) =>
            name !== undefined && (name === expectedDeclaringType || name === targetModule);

        // If no existing imports from this module, look for unresolved references
        // If there ARE existing imports, look for references with the expected declaring type

        const collector = new class extends JavaScriptVisitor<void> {
            override async visitIdentifier(identifier: J.Identifier, p: void): Promise<J | undefined> {
                if (!found && identifier.simpleName === targetName && isFree(this.cursor, identifier)) {
                    const type = identifier.type;
                    const fieldType = identifier.fieldType;
                    if (expectedDeclaringType) {
                        // We have an expected declaring type - check for exact match
                        if (type && Type.isMethod(type)) {
                            const declaringTypeName = Type.FullyQualified.getFullyQualifiedName((type as Type.Method).declaringType);
                            if (matchesModule(declaringTypeName)) {
                                found = true;
                            }
                        }
                        else if (type && Type.isClass(type)) {
                            if (self.classTypeMatchesModule(type as Type.Class, expectedDeclaringType) ||
                                self.classTypeMatchesModule(type as Type.Class, targetModule)) {
                                found = true;
                            }
                        }
                        else if (fieldType?.kind === Type.Kind.Variable) {
                            const ownerTypeName = (fieldType as Type.Variable).owner
                                ? Type.FullyQualified.getFullyQualifiedName((fieldType as Type.Variable).owner!)
                                : undefined;
                            if (matchesModule(ownerTypeName)) {
                                found = true;
                            }
                        }
                        // Also check for unresolved references (member isn't imported yet)
                        else if (!type && !fieldType) {
                            found = true;
                        }
                    } else {
                        // No existing imports from this module - look for references that match
                        // 1. Unresolved references (no type/unknown type and no fieldType)
                        const isUnknownType = !type || type.kind === Type.Kind.Unknown;
                        if (isUnknownType && !fieldType) {
                            found = true;
                        }
                        // 2. References with fieldType matching the target module
                        else if (fieldType?.kind === Type.Kind.Variable) {
                            const variableType = fieldType as Type.Variable;
                            if (variableType.owner && Type.isClass(variableType.owner)) {
                                // Traverse owningClass chain to find the root module (handles nested namespaces)
                                // For example: React.forwardRef -> owner is "React" namespace -> owningClass is "react" module
                                let current: Type.Class = variableType.owner as Type.Class;

                                // Walk up the owningClass chain until we reach the root
                                while (current.owningClass && Type.isClass(current.owningClass)) {
                                    current = current.owningClass as Type.Class;
                                }

                                const moduleName = Type.FullyQualified.getFullyQualifiedName(current);
                                if (sameModule(moduleName, targetModule)) {
                                    found = true;
                                }
                            }
                        }
                        // 3. References with method type matching the target module
                        else if (type && Type.isMethod(type)) {
                            const methodType = type as Type.Method;
                            const declaringTypeName = Type.FullyQualified.getFullyQualifiedName(methodType.declaringType);
                            if (sameModule(declaringTypeName, targetModule)) {
                                found = true;
                            }
                        }
                        // 4. References typed as the module's namespace object (e.g. `z` from zod)
                        else if (type && Type.isClass(type) &&
                            sameModule((type as Type.Class).fullyQualifiedName, targetModule)) {
                            found = true;
                        }
                    }
                }
                return super.visitIdentifier(identifier, p);
            }
        };

        await collector.visit(compilationUnit, undefined);

        return found;
    }

    /**
     * Create a new import statement
     */
    private async createImportStatement(compilationUnit: JS.CompilationUnit, insertionIndex: number, p: P): Promise<JS.Import> {
        // Determine the appropriate prefix (spacing before the import)
        const prefix = this.determineImportPrefix(compilationUnit, insertionIndex);

        // Whitespace throughout follows the parser's placement, so that formatting the result is a
        // no-op where the file's style already agrees with it.
        // Note: value is the unquoted module name; valueSource and unicodeEscapes are its printed form
        const moduleSpecifier = {...await this.moduleSpecifier(compilationUnit), prefix: singleSpace};

        let importClause: JS.ImportClause | undefined;

        if (this.sideEffectOnly) {
            // Side-effect import: import 'module'
            importClause = undefined;
        } else if (this.member === '*') {
            // Namespace import: import * as alias from 'module'
            const propertyName: J.Identifier = {
                id: randomId(),
                kind: J.Kind.Identifier,
                prefix: emptySpace,
                markers: emptyMarkers,
                annotations: [],
                simpleName: '*',
                type: undefined,
                fieldType: undefined
            };

            const aliasIdentifier: J.Identifier = {
                id: randomId(),
                kind: J.Kind.Identifier,
                prefix: singleSpace,
                markers: emptyMarkers,
                annotations: [],
                simpleName: this.bindingName!,
                type: undefined,
                fieldType: undefined
            };

            const namespaceBinding: JS.Alias = {
                id: randomId(),
                kind: JS.Kind.Alias,
                prefix: this.typeOnly ? singleSpace : emptySpace,
                markers: emptyMarkers,
                propertyName: rightPadded(propertyName, singleSpace),
                alias: aliasIdentifier
            };

            importClause = {
                id: randomId(),
                kind: JS.Kind.ImportClause,
                prefix: singleSpace,
                markers: emptyMarkers,
                typeOnly: this.typeOnly,
                deferred: false,
                name: undefined,
                namedBindings: namespaceBinding
            };
        } else if (this.member === undefined || this.member === 'default') {
            // Default import: import target from 'module'
            // or: import alias from 'module' (when member === 'default')
            const defaultName: J.Identifier = {
                id: randomId(),
                kind: J.Kind.Identifier,
                prefix: this.typeOnly ? singleSpace : emptySpace,
                markers: emptyMarkers,
                annotations: [],
                simpleName: this.bindingName!,
                type: undefined,
                fieldType: undefined
            };

            importClause = {
                id: randomId(),
                kind: JS.Kind.ImportClause,
                prefix: singleSpace,
                markers: emptyMarkers,
                typeOnly: this.typeOnly,
                deferred: false,
                name: rightPadded(defaultName, singleSpace),
                namedBindings: undefined
            };
        } else {
            // Named import: import { member } from 'module'

            const importSpec = this.createImportSpecifier();
            const layout = this.group?.layoutFor(this.module, this.typeOnly);
            const braceSpace = layout ? undefined : detectBraceSpacing(compilationUnit) ? singleSpace : emptySpace;
            // The space after { is in the specifier's prefix, and the space before } is in the rightPadded's
            // after, or in the suffix of a trailing comma.
            const element = layout
                ? layout.trailingComma
                    ? rightPadded({...importSpec, prefix: layout.first}, emptySpace,
                        markers({...layout.trailingComma, id: randomId()}))
                    : rightPadded({...importSpec, prefix: layout.first}, layout.closing)
                : rightPadded({...importSpec, prefix: braceSpace!}, braceSpace!);

            const namedImports: JS.NamedImports = {
                id: randomId(),
                kind: JS.Kind.NamedImports,
                prefix: emptySpace,
                markers: emptyMarkers,
                elements: {
                    kind: J.Kind.Container,
                    before: this.typeOnly ? singleSpace : emptySpace,
                    elements: [element],
                    markers: emptyMarkers
                }
            };

            importClause = {
                id: randomId(),
                kind: JS.Kind.ImportClause,
                prefix: singleSpace,
                markers: emptyMarkers,
                typeOnly: this.typeOnly,
                deferred: false,
                name: undefined,
                namedBindings: namedImports
            };
        }

        const jsImport: JS.Import = {
            id: randomId(),
            kind: JS.Kind.Import,
            prefix,
            markers: emptyMarkers,
            modifiers: [],
            importClause,
            moduleSpecifier: {
                kind: J.Kind.LeftPadded,
                // Bindings end at `}`, so the space before `from` sits here; a default import's name
                // and a side-effect import's literal carry their own
                before: importClause?.namedBindings ? singleSpace : emptySpace,
                element: moduleSpecifier,
                markers: emptyMarkers
            },
            attributes: this.attributes && {...this.attributes, id: randomId(), prefix: singleSpace},
            initializer: undefined
        };

        return jsImport;
    }

    /** The module specifier, printed as the caller supplied it or quoted to match the file. */
    private async moduleSpecifier(compilationUnit: JS.CompilationUnit): Promise<J.Literal> {
        let valueSource = this.moduleValueSource;
        if (valueSource === undefined) {
            const quote = await detectQuote(compilationUnit, this.quoteStyle);
            valueSource = `${quote}${this.module}${quote}`;
        }
        return {
            id: randomId(),
            kind: J.Kind.Literal,
            prefix: emptySpace,
            markers: emptyMarkers,
            value: this.module,
            valueSource,
            unicodeEscapes: this.moduleUnicodeEscapes,
            type: Type.Primitive.String
        };
    }

    /**
     * Binds the request with `require`. A member joins a top-level `const` destructuring `require` of
     * the module where one can take it, and otherwise gets a statement of its own.
     */
    private async addRequire(compilationUnit: JS.CompilationUnit): Promise<JS.CompilationUnit> {
        const call: J.MethodInvocation = {
            kind: J.Kind.MethodInvocation,
            id: randomId(),
            prefix: emptySpace,
            markers: emptyMarkers,
            name: newIdentifier('require'),
            arguments: {
                kind: J.Kind.Container,
                before: emptySpace,
                elements: [rightPadded(await this.moduleSpecifier(compilationUnit), emptySpace)],
                markers: emptyMarkers
            },
            methodType: undefined
        };
        if (this.sideEffectOnly) {
            return withRequireStatement(compilationUnit, call);
        }

        const key = memberName(this.member);
        let pattern: J.VariableDeclarations.NamedVariable["name"] = newIdentifier(this.bindingName!);
        if (key !== undefined && key !== '*') {
            const element = movedBinding(pattern, -1, key, this.bindingName!) as JS.BindingElement;
            const target = requireJoinTarget(compilationUnit, this.module);
            if (target !== undefined) {
                return joinedRequire(compilationUnit, target, element);
            }
            pattern = holding(pattern, element, detectBraceSpacing(compilationUnit)) as JS.ObjectBindingPattern;
        }
        return withRequireStatement(compilationUnit, {
            kind: J.Kind.VariableDeclarations,
            id: randomId(),
            prefix: emptySpace,
            markers: emptyMarkers,
            leadingAnnotations: [],
            modifiers: [{
                kind: J.Kind.Modifier,
                id: randomId(),
                prefix: emptySpace,
                markers: emptyMarkers,
                annotations: [],
                keyword: 'const',
                type: J.ModifierType.Final
            }],
            variables: [rightPadded({
                kind: J.Kind.NamedVariable,
                id: randomId(),
                prefix: singleSpace,
                markers: emptyMarkers,
                name: pattern,
                dimensionsAfterName: [],
                initializer: {kind: J.Kind.LeftPadded, before: singleSpace, element: {...call, prefix: singleSpace}, markers: emptyMarkers}
            }, emptySpace)]
        } as J.VariableDeclarations);
    }

    /**
     * Create an import specifier for a named import
     */
    private createImportSpecifier(): JS.ImportSpecifier {
        let specifier: J.Identifier | JS.Alias;

        // An alias equal to the member says nothing `{member}` alone does not.
        if (this.bindingName !== this.member) {
            // Aliased import: import { member as alias } from 'module'
            const propertyName: J.Identifier = {
                id: randomId(),
                kind: J.Kind.Identifier,
                prefix: emptySpace,
                markers: emptyMarkers,
                annotations: [],
                simpleName: this.member!,
                type: undefined,
                fieldType: undefined
            };

            const aliasName: J.Identifier = {
                id: randomId(),
                kind: J.Kind.Identifier,
                prefix: singleSpace,
                markers: emptyMarkers,
                annotations: [],
                simpleName: this.bindingName!,
                type: undefined,
                fieldType: undefined
            };

            specifier = {
                id: randomId(),
                kind: JS.Kind.Alias,
                prefix: emptySpace,
                markers: emptyMarkers,
                propertyName: rightPadded(propertyName, singleSpace),
                alias: aliasName
            };
        } else {
            // Regular import: import { member } from 'module'
            specifier = {
                id: randomId(),
                kind: J.Kind.Identifier,
                prefix: emptySpace,
                markers: emptyMarkers,
                annotations: [],
                simpleName: this.member!,
                type: undefined,
                fieldType: undefined
            };
        }

        return {
            id: randomId(),
            kind: JS.Kind.ImportSpecifier,
            prefix: emptySpace,
            markers: emptyMarkers,
            importType: {
                kind: J.Kind.LeftPadded,
                before: emptySpace,
                element: false,
                markers: emptyMarkers
            },
            specifier
        };
    }

    /**
     * Determine the appropriate spacing before the import statement
     */
    private determineImportPrefix(compilationUnit: JS.CompilationUnit, insertionIndex: number): J.Space {
        if (insertionIndex === prologueLength(compilationUnit) && insertionIndex < compilationUnit.statements.length) {
            const nextPrefix = compilationUnit.statements[insertionIndex].element?.prefix;
            return nextPrefix ? splitAtBodyStart(nextPrefix).ahead : emptySpace;
        }

        // If inserting after other statements, ensure we have at least one newline
        // to separate from the previous statement
        return space("\n");
    }

    /** Where an import a rebind group creates goes, which is where the statement its members left stands or stood. */
    private placementInGroup(cu: JS.CompilationUnit): {
        index: number;
        replacing?: NonNullable<RebindGroup["dropped"]>;
    } | undefined {
        const group = this.group;
        if (group === undefined) {
            return undefined;
        }
        const indexOf = (id: UUID) => cu.statements.findIndex(s => s.element?.id === id);
        // The import joins the end of the run, which is then sorted with each slot keeping its prefix,
        // so a comment or blank line before the run stays before it.
        const created = Math.max(-1, ...group.created.map(indexOf));
        if (created >= 0) {
            return {index: created + 1};
        }
        const source = indexOf(group.sourceId);
        if (source >= 0) {
            return {index: source + 1};
        }
        const dropped = group.dropped;
        if (dropped === undefined) {
            return undefined;
        }
        const next = dropped.next === undefined ? cu.statements.length : indexOf(dropped.next.id);
        return next >= 0 ? {index: next, replacing: dropped} : undefined;
    }

    /**
     * Find the index where the new import should be inserted
     */
    private findImportInsertionIndex(compilationUnit: JS.CompilationUnit): number {
        let lastImportIndex = -1;

        for (let i = 0; i < compilationUnit.statements.length; i++) {
            const statement = compilationUnit.statements[i].element;
            if (statement?.kind === JS.Kind.Import) {
                lastImportIndex = i;
            } else if (lastImportIndex >= 0) {
                // We've found a non-import after imports, insert after the last import
                return lastImportIndex + 1;
            }
        }

        // If we found imports, insert after them
        if (lastImportIndex >= 0) {
            return lastImportIndex + 1;
        }

        return prologueLength(compilationUnit);
    }



}

/**
 * A top-level `const … = require('m')` statement, which binds its module the way an import does.
 * A typed one is none, since its annotation describes the pattern an edit would change.
 */
export function requireDeclarationOf(statement: J | undefined): J.VariableDeclarations | undefined {
    return statement?.kind === J.Kind.VariableDeclarations &&
        (statement as J.VariableDeclarations).typeExpression === undefined &&
        requiredModuleOfDeclaration(statement as J.VariableDeclarations) !== undefined
        ? statement as J.VariableDeclarations
        : undefined;
}

/** The modules a top-level statement loads with `require`, binding them or not. */
function requiredModulesOf(statement: J | undefined): string[] {
    return statement?.kind === J.Kind.MethodInvocation
        ? [requiredModuleOf(statement as J.MethodInvocation) ?? []].flat()
        : declarationsOf(statement).flatMap(d =>
            d.variables.flatMap(v => requiredModule(v.element.initializer?.element) ?? []));
}

/** A top-level statement that loads a module with `require`, binding it or not. */
function isRequireStatement(statement: J | undefined): boolean {
    return statement?.kind === J.Kind.MethodInvocation
        ? isRequireCall(statement as J.MethodInvocation)
        : declarationsOf(statement).some(d => d.variables.some(v => requiredModule(v.element.initializer?.element) !== undefined));
}

export function newIdentifier(name: string): J.Identifier {
    return {
        kind: J.Kind.Identifier,
        id: randomId(),
        prefix: emptySpace,
        markers: emptyMarkers,
        annotations: [],
        simpleName: name,
        type: undefined,
        fieldType: undefined
    };
}

/**
 * Whether `statement` has the shape of a directive such as `'use strict'`: a string literal in
 * single or double quotes standing as a statement of its own. A parenthesized or template literal
 * does not count. Only the run of these opening a file or function body is a directive prologue,
 * which {@link prologueLength} measures.
 */
export function isDirective(statement: J | undefined): boolean {
    const expression = statement?.kind === JS.Kind.ExpressionStatement ? (statement as JS.ExpressionStatement).expression : statement;
    return quoteOf(expression) !== undefined;
}

/**
 * How many statements open `container` ahead of its code: the directive prologue, see
 * {@link isDirective}, and in a file a shebang before it. A function's prologue is measured on its body.
 */
export function prologueLength(container: JS.CompilationUnit | J.Block): number {
    const statements = container.statements;
    let length = 0;
    while (length < statements.length &&
        (statements[length].element?.kind === JS.Kind.Shebang || isDirective(statements[length].element))) {
        length++;
    }
    return length;
}

// Keep comments through the last triple-slash directive ahead of the import.
function splitAtBodyStart(prefix: J.Space): {ahead: J.Space; behind: J.Space} {
    let ahead = prefix.comments.length;
    while (ahead > 0 && !isTripleSlashDirective(prefix.comments[ahead - 1])) {
        ahead--;
    }
    return {
        ahead: {kind: J.Kind.Space, whitespace: prefix.whitespace, comments: prefix.comments.slice(0, ahead)},
        behind: {...prefix, whitespace: "\n\n", comments: prefix.comments.slice(ahead)}
    };
}

const TRIPLE_SLASH_DIRECTIVES = ['<reference', '<amd-module', '<amd-dependency'];

function isTripleSlashDirective(comment: Comment): boolean {
    if (comment.kind !== J.Kind.TextComment || (comment as TextComment).multiline) {
        return false;
    }
    // TextComment.text excludes the leading //.
    const text = (comment as TextComment).text;
    if (!text.startsWith('/')) {
        return false;
    }
    const rest = text.slice(1).trimStart();
    return TRIPLE_SLASH_DIRECTIVES.some(directive => rest.startsWith(directive));
}

/**
 * `cu` with `statement` after its last top-level `require`. A file with none takes it first,
 * after a shebang and any directives, which have to open the file to apply.
 */
function withRequireStatement(original: JS.CompilationUnit, statement: Statement): JS.CompilationUnit {
    const {start: at, end} = leadingRequires(original);
    const {cu, line} = withLineEndTaken(original, end);
    const statements = cu.statements;
    const padded = rightPadded(statement, emptySpace,
        detectSemi(cu) ? markers({kind: J.Markers.Semicolon, id: randomId()}) : emptyMarkers);
    const placed = (prefix: J.Space) => ({...padded, element: {...statement, prefix: afterLine(line, prefix)}});
    if (end > at) {
        return {
            ...cu,
            statements: [
                ...statements.slice(0, end),
                placed(space("\n")),
                ...statements.slice(end)
            ]
        };
    }
    const next = statements[at]?.element;
    if (next === undefined) {
        return {...cu, statements: [...statements, placed(space(at === 0 ? "" : "\n\n"))]};
    }
    const {ahead, behind} = splitAtBodyStart(next.prefix);
    return {
        ...cu,
        statements: [
            ...statements.slice(0, at),
            placed(ahead),
            {...statements[at], element: {...next, prefix: behind}},
            ...statements.slice(at + 1)
        ]
    };
}

/**
 * `cu` without the comments that end the line of the statement before `at`, and those comments as
 * `line`: `a(); // note\nb();` → `line` ` // note`, `b()` prefixed by `\n`. A file header at 0 stays,
 * as does a comment after a shebang, whose own padding ends its line.
 */
function withLineEndTaken(cu: JS.CompilationUnit, at: number): {cu: JS.CompilationUnit; line?: J.Space} {
    const previous = cu.statements[at - 1];
    const next = cu.statements[at];
    const split = previous === undefined || spaceContainsNewline(previous.after) ? undefined :
        splitAtLineEnd(next?.element.prefix ?? cu.eof, next === undefined);
    if (split === undefined) {
        return {cu};
    }
    return {
        cu: next === undefined ? {...cu, eof: split.rest} : {
            ...cu,
            statements: cu.statements.map((s, i) => i === at ? {...s, element: {...s.element, prefix: split.rest}} : s)
        },
        line: split.line
    };
}

/** `prefix` behind the comments `line` ends the previous line with: ` // note` and `\n` → ` // note\n`. */
function afterLine(line: J.Space | undefined, prefix: J.Space): J.Space {
    if (line === undefined) {
        return prefix;
    }
    const last = line.comments.length - 1;
    return {
        ...line,
        comments: [...line.comments.slice(0, last), {...line.comments[last], suffix: prefix.whitespace}, ...prefix.comments]
    };
}

function requiredLiteral(declaration: J.VariableDeclarations): J | undefined {
    return (declaration.variables[0].element.initializer?.element as J.MethodInvocation).arguments.elements[0].element;
}

function requirePattern(declaration: J.VariableDeclarations): J {
    return declaration.variables[0].element.name;
}

/**
 * The local name `declaration` binds `member` of `module` to, as {@link importBinds} reads an
 * import. A whole-module require answers both a default and a namespace member, since CommonJS
 * has no such split.
 */
export function requireBinds(
    declaration: J.VariableDeclarations,
    module: string,
    member: string | undefined
): string | undefined {
    const required = requiredModuleOfDeclaration(declaration);
    if (required === undefined || !sameModule(required, module)) {
        return undefined;
    }
    const pattern = requirePattern(declaration);
    const key = memberName(member);
    if (key === undefined || key === '*') {
        return isIdentifier(pattern) ? pattern.simpleName : undefined;
    }
    // Taking a member out from beside a rest element would add it to the rest object.
    if (hasRest(pattern)) {
        return undefined;
    }
    return requireBindings(pattern, required).find(b => b.member === key)?.name;
}

/**
 * Where the file's leading requires start, after a shebang and any directives, and end. Every
 * top-level statement after them runs once they are initialised, so a binding placed there is read after it.
 */
function leadingRequires(cu: JS.CompilationUnit): {start: number; end: number} {
    const statements = cu.statements;
    const start = prologueLength(cu);
    let end = start;
    while (end < statements.length && isRequireStatement(statements[end].element)) {
        end++;
    }
    return {start, end};
}

/** The require a new member of `module` joins. It is a destructuring one among the file's leading requires. */
export function requireJoinTarget(cu: JS.CompilationUnit, module: string): J.VariableDeclarations | undefined {
    const {start, end} = leadingRequires(cu);
    return cu.statements.slice(start, end)
        .map(s => requireDeclarationOf(s.element))
        .find(declaration => declaration !== undefined && joins(declaration, module));
}

function keywordsOf(declaration: J.VariableDeclarations): string {
    return declaration.modifiers.map(m => m.keyword).join(' ');
}

/**
 * Whether a new element can join `declaration`, a destructuring require of `module`. It is a `const`,
 * so the element binds as a new require would, and has no rest element, which must stay last.
 */
function joins(declaration: J.VariableDeclarations, module: string): boolean {
    const pattern = requirePattern(declaration);
    return isObjectBindingPattern(pattern) && !hasRest(pattern) && keywordsOf(declaration) === 'const' &&
        sameModule(requiredModuleOfDeclaration(declaration)!, module);
}

function hasRest(pattern: J): boolean {
    return isObjectBindingPattern(pattern) && pattern.bindings.elements.some(e =>
        e.element.kind === JS.Kind.BindingElement && (e.element as JS.BindingElement).name.kind === JS.Kind.Spread);
}

function isOnlyRequired(declaration: J.VariableDeclarations): boolean {
    const pattern = requirePattern(declaration);
    return isIdentifier(pattern) || (isObjectBindingPattern(pattern) && pattern.bindings.elements.length === 1);
}

/**
 * The local name `jsImport` binds `member` of `module` to, or `undefined` where it binds
 * something else. `'default'` and an absent `member` both mean the default import, matching
 * {@link memberName}.
 */
function importBinds(jsImport: JS.Import, module: string, member: string | undefined): string | undefined {
    const specifier = jsImport.moduleSpecifier?.element;
    if (specifier?.kind !== J.Kind.Literal || !sameModule(moduleNameOf(specifier as J.Literal), module)) {
        return undefined;
    }
    const importClause = jsImport.importClause;
    if (!importClause) {
        return undefined;
    }
    const key = memberName(member);
    if (key === undefined) {
        const nameElem = importClause.name?.element;
        return nameElem && isIdentifier(nameElem) ? nameElem.simpleName : undefined;
    }
    if (key === '*') {
        const namedBindings = importClause.namedBindings;
        return namedBindings?.kind === JS.Kind.Alias && isIdentifier((namedBindings as JS.Alias).alias)
            ? ((namedBindings as JS.Alias).alias as J.Identifier).simpleName
            : undefined;
    }
    const namedBindings = importClause.namedBindings;
    if (namedBindings?.kind !== JS.Kind.NamedImports) {
        return undefined;
    }
    for (const elem of (namedBindings as JS.NamedImports).elements.elements) {
        const specifierNode = elem.element.specifier;
        if (!namedSpecifierImports(specifierNode, key)) {
            continue;
        }
        if (isIdentifier(specifierNode)) {
            return specifierNode.simpleName;
        }
        const alias = (specifierNode as JS.Alias).alias;
        if (isIdentifier(alias)) {
            return alias.simpleName;
        }
    }
    return undefined;
}

/** Whether `specifier` imports the member `key`, under whatever local name it binds it to. */
function namedSpecifierImports(specifier: JS.ImportSpecifier["specifier"], key: string): boolean {
    if (isIdentifier(specifier)) {
        return specifier.simpleName === key;
    }
    if (specifier.kind === JS.Kind.Alias) {
        return moduleExportName((specifier as JS.Alias).propertyName.element) === key;
    }
    return false;
}

/** Whether `imp` binds `member` type-only, by its clause's `type` or the specifier's own. */
function bindsTypeOnly(imp: JS.Import, member: string | undefined): boolean {
    const key = memberName(member);
    return (imp.importClause?.typeOnly ?? false) ||
        (key !== undefined && key !== '*' && namedSpecifierIsTypeOnly(imp, key));
}

/** Whether the named specifier binding `key` carries its own inline `type`, as in `{type a, b}`. */
function namedSpecifierIsTypeOnly(imp: JS.Import, key: string): boolean {
    const namedBindings = imp.importClause?.namedBindings;
    if (namedBindings?.kind !== JS.Kind.NamedImports) {
        return false;
    }
    for (const elem of (namedBindings as JS.NamedImports).elements.elements) {
        if (namedSpecifierImports(elem.element.specifier, key)) {
            return elem.element.importType.element;
        }
    }
    return false;
}

/** How many named specifiers `jsImport` carries, `0` for a default, namespace or side-effect import. */
function namedImportCount(jsImport: JS.Import): number {
    const namedBindings = jsImport.importClause?.namedBindings;
    return namedBindings?.kind === JS.Kind.NamedImports ? (namedBindings as JS.NamedImports).elements.elements.length : 0;
}

/**
 * Whether `jsImport`'s clause binds exactly one thing — a default, a namespace, or one named
 * specifier. That is the only shape a module-only move can rewrite in place: whichever binding
 * `importBinds` already matched is this one, so nothing else the clause carries goes along with it.
 */
function isOnlyMember(jsImport: JS.Import): boolean {
    const importClause = jsImport.importClause;
    if (!importClause) {
        return false;
    }
    const hasDefault = importClause.name !== undefined;
    const hasNamespace = importClause.namedBindings?.kind === JS.Kind.Alias;
    return (hasDefault ? 1 : 0) + (hasNamespace ? 1 : 0) + namedImportCount(jsImport) === 1;
}

function importedModule(jsImport: JS.Import): string | undefined {
    const specifier = jsImport.moduleSpecifier?.element;
    return jsImport.importClause !== undefined && specifier?.kind === J.Kind.Literal
        ? moduleNameOf(specifier as J.Literal)
        : undefined;
}

/**
 * Whether `AddImport` merges a named member of `module`, loaded with `attributes`, into `jsImport`
 * rather than adding a statement.
 */
function acceptsNamedMember(
    cu: JS.CompilationUnit,
    jsImport: JS.Import,
    module: string,
    typeOnly: boolean,
    attributes: JS.ImportAttributes | undefined
): boolean {
    const clause = jsImport.importClause;
    const specifier = jsImport.moduleSpecifier?.element;
    if (!clause || clause.typeOnly !== typeOnly || specifier?.kind !== J.Kind.Literal ||
        !sameModule(moduleNameOf(specifier as J.Literal), module) || !sameAttributes(jsImport.attributes, attributes) ||
        errorsSuppressed(cu, jsImport)) {
        return false;
    }
    if (clause.typeOnly && clause.name !== undefined) {
        return false;
    }
    return clause.namedBindings ? clause.namedBindings.kind === JS.Kind.NamedImports : clause.name !== undefined;
}

/**
 * Whether a `// @ts-ignore` or `// @ts-expect-error` comment sits above `jsImport`. The directive
 * hides the errors of the statement below it, so a member joined into that statement would have its
 * errors hidden too, such as the module not exporting it. The comments above the first statement
 * belong to the prefix of `cu`.
 */
function errorsSuppressed(cu: JS.CompilationUnit, jsImport: JS.Import): boolean {
    const comments = cu.statements[0]?.element === jsImport ?
        [...cu.prefix.comments, ...jsImport.prefix.comments] : jsImport.prefix.comments;
    return comments.some(comment => comment.kind === J.Kind.TextComment &&
        /^\s*\*?\s*@ts-(ignore|expect-error)\b/.test((comment as TextComment).text));
}

/**
 * Whether two import attribute clauses ask for the same thing, so that one statement can carry the
 * bindings of both. A module is loaded per specifier and attributes together, so a binding joined into
 * an import with other attributes would be loaded differently: a `type: "json"` dropped or gained, or a
 * type resolved in another `resolution-mode`. Keys and values compare by the strings they spell, in any
 * order or quoting, and an empty clause is the same as none. `with` and the legacy `assert` differ.
 */
export function sameAttributes(a: JS.ImportAttributes | undefined, b: JS.ImportAttributes | undefined): boolean {
    const left = attributeEntries(a);
    const right = attributeEntries(b);
    if (left === undefined || right === undefined) {
        return a === b;
    }
    return left.size === right.size && (left.size === 0 || a!.token === b!.token) &&
        [...left].every(([key, value]) => right.get(key) === value);
}

/** The keys and values `attributes` spells, or `undefined` where one is not a string. */
function attributeEntries(attributes: JS.ImportAttributes | undefined): Map<string, string> | undefined {
    const entries = new Map<string, string>();
    for (const {element} of attributes?.elements.elements ?? []) {
        if (element.kind === J.Kind.Empty) {
            continue;
        }
        if (element.kind !== JS.Kind.ImportAttribute) {
            return undefined;
        }
        const {name, value} = element as JS.ImportAttribute;
        const literal = value.element;
        if ((name.kind !== J.Kind.Identifier && name.kind !== J.Kind.Literal) || literal.kind !== J.Kind.Literal ||
            typeof (literal as J.Literal).value !== "string") {
            return undefined;
        }
        entries.set(moduleExportName(name as J.Identifier | J.Literal), (literal as J.Literal).value as string);
    }
    return entries;
}

/** Which of an import clause's three slots `member` binds — `import`, `import *`, or `import {}`. */
export function bindingShape(member: string | undefined): "default" | "namespace" | "named" {
    const key = memberName(member);
    return key === undefined ? "default" : key === "*" ? "namespace" : "named";
}

export interface ExistingImportBinding {
    localName: string;
    onlyMemberOfStatement: boolean;

    /** Whether the source states this local name — `import {a as b}` — or takes it from the member. */
    aliased: boolean;

    /** Whether the clause or the specifier itself is marked `type`. */
    typeOnly: boolean;

    /** Whether a top-level `require` declaration binds it rather than an import. */
    viaRequire: boolean;

    /** Whether a `let` or `var` declares it, which the file may reassign. */
    reassignable: boolean;

    /** The import or `require` declaration that binds it. */
    statement: JS.Import | J.VariableDeclarations;
}

/**
 * The existing binding for `member` of `module`, read from `cu`'s own import statements and
 * top-level `require` declarations — what `maybeRebind` reads before committing to a `RebindImport` edit.
 */
export function existingImportBinding(
    cu: JS.CompilationUnit,
    module: string,
    member: string | undefined
): ExistingImportBinding | undefined {
    for (const stmt of cu.statements) {
        const element = stmt.element;
        const declaration = requireDeclarationOf(element);
        const required = declaration && requireBinds(declaration, module, member);
        if (required !== undefined) {
            return {
                localName: required,
                onlyMemberOfStatement: isOnlyRequired(declaration!),
                aliased: required !== memberName(member),
                typeOnly: false,
                viaRequire: true,
                reassignable: keywordsOf(declaration!) !== 'const',
                statement: declaration!
            };
        }
        if (element?.kind !== JS.Kind.Import) {
            continue;
        }
        const localName = importBinds(element as JS.Import, module, member);
        if (localName !== undefined) {
            return {
                localName,
                onlyMemberOfStatement: isOnlyMember(element as JS.Import),
                aliased: localName !== memberName(member),
                typeOnly: bindsTypeOnly(element as JS.Import, member),
                viaRequire: false,
                reassignable: false,
                statement: element as JS.Import
            };
        }
    }
    return undefined;
}

/**
 * The `member as local` specifier, for an import binding `member` under `local` or an export
 * publishing `local`'s binding under that name. `local` itself becomes the alias, keeping the type
 * attribution it holds, and the alias takes its prefix: that whitespace separates the specifier
 * from a `type` keyword before it. An export may publish a string literal: `New as "Old"`.
 */
export function aliasing(local: J.Identifier | J.Literal, member: string): JS.Alias {
    const propertyName: J.Identifier = {
        id: randomId(),
        kind: J.Kind.Identifier,
        prefix: emptySpace,
        markers: emptyMarkers,
        annotations: [],
        simpleName: member,
        type: undefined,
        fieldType: undefined
    };
    return {
        id: randomId(),
        kind: JS.Kind.Alias,
        prefix: local.prefix,
        markers: emptyMarkers,
        propertyName: rightPadded(propertyName, singleSpace),
        alias: {...local, prefix: singleSpace}
    };
}

/**
 * Drops the binding for `member` from `jsImport`'s clause — the default, the namespace alias, or
 * one entry of the named list, whichever `member` names — keeping everything else the clause
 * binds. `ElementRemovalFormatter` carries the dropped binding's prefix onto whatever prints
 * next, and a dropped last entry's trailing space onto the new last, as `RemoveImport` does.
 * From `import {a, a as b}`, a `localName` of `b` drops only `a as b`.
 */
function removeBinding(jsImport: JS.Import, member: string | undefined, localName: string): JS.Import {
    const importClause = jsImport.importClause;
    if (!importClause) {
        return jsImport;
    }
    const key = memberName(member);

    if (key === undefined) {
        if (!importClause.name) {
            return jsImport;
        }
        const namedBindings = importClause.namedBindings;
        if (namedBindings?.kind === JS.Kind.NamedImports) {
            // `NamedImports` keeps the space before its own `{` on the container's `before`,
            // not on its own prefix, so the removed default's prefix has to land there instead.
            const namedImports = namedBindings as JS.NamedImports;
            const updated: JS.NamedImports = {
                ...namedImports,
                elements: {...namedImports.elements, before: importClause.name.element.prefix}
            };
            return {...jsImport, importClause: {...importClause, name: undefined, namedBindings: updated}};
        }
        if (namedBindings) {
            const formatter = new ElementRemovalFormatter<J>();
            formatter.markRemoved(importClause.name.element);
            return {...jsImport, importClause: {...importClause, name: undefined, namedBindings: formatter.processKept(namedBindings)}};
        }
        return {...jsImport, importClause: {...importClause, name: undefined}};
    }

    if (key === '*') {
        return {...jsImport, importClause: {...importClause, namedBindings: undefined}};
    }

    if (importClause.namedBindings?.kind !== JS.Kind.NamedImports) {
        return jsImport;
    }
    const namedImports = importClause.namedBindings as JS.NamedImports;
    const isMovedBinding = (specifier: JS.ImportSpecifier) => {
        const binding = specifierBinding(specifier);
        return binding?.member === key && binding.name === localName;
    };
    const formatter = new ElementRemovalFormatter<JS.ImportSpecifier>();
    const kept: J.RightPadded<JS.ImportSpecifier>[] = [];
    for (const entry of namedImports.elements.elements) {
        if (isMovedBinding(entry.element)) {
            formatter.markRemoved(entry.element);
        } else {
            kept.push({...entry, element: formatter.processKept(entry.element)});
        }
    }
    if (kept.length === 0) {
        // An emptied brace list still prints, as `import D, {} from "m"`, so it goes with its
        // last member; the caller drops the whole statement when no default remains either.
        return {...jsImport, importClause: {...importClause, namedBindings: undefined}};
    }
    // The space before `}` and any trailing comma belong to the last entry, so they move onto the
    // new last entry when the old one is dropped.
    const originalLast = namedImports.elements.elements[namedImports.elements.elements.length - 1];
    if (isMovedBinding(originalLast.element)) {
        kept[kept.length - 1] = {...kept[kept.length - 1], after: originalLast.after, markers: originalLast.markers};
    }
    const updatedNamedImports: JS.NamedImports = {...namedImports, elements: {...namedImports.elements, elements: kept}};
    return {...jsImport, importClause: {...importClause, namedBindings: updatedNamedImports}};
}

/** `jsImport` with a named list of one member that spans lines put on one line, without a trailing comma. */
function onOneLine(jsImport: JS.Import, braceSpacing: boolean): JS.Import {
    const namedBindings = jsImport.importClause?.namedBindings;
    if (namedBindings?.kind !== JS.Kind.NamedImports) {
        return jsImport;
    }
    const namedImports = namedBindings as JS.NamedImports;
    const [only, ...rest] = namedImports.elements.elements;
    if (only === undefined || rest.length > 0 || !only.element.prefix.whitespace.includes('\n')) {
        return jsImport;
    }
    const braceSpace = braceSpacing ? singleSpace : emptySpace;
    const element: J.RightPadded<JS.ImportSpecifier> = {
        ...only,
        element: {...only.element, prefix: braceSpace},
        after: braceSpace,
        markers: {...only.markers, markers: only.markers.markers.filter(m => m.kind !== J.Markers.TrailingComma)}
    };
    return {
        ...jsImport,
        importClause: {
            ...jsImport.importClause!,
            namedBindings: {
                ...namedImports,
                elements: {...namedImports.elements, elements: [element]}
            } as JS.NamedImports
        }
    };
}

/** `cu` without the statement `id`, its prefix carried onto the next one so a file header survives. */
export function withoutStatement(cu: JS.CompilationUnit, id: UUID): JS.CompilationUnit {
    const formatter = new ElementRemovalFormatter<J>(true);
    const statements: J.RightPadded<Statement>[] = [];
    for (const stmt of cu.statements) {
        if (stmt.element?.id === id) {
            formatter.markRemoved(stmt.element);
        } else {
            const kept = stmt.element && formatter.processKept(stmt.element) as Statement;
            statements.push(kept === stmt.element ? stmt : {...stmt, element: kept!});
        }
    }
    return {...cu, statements};
}

/**
 * Whether moving the only binding of `jsImport` to `to` replaces the statement rather than rewriting
 * it in place. A different shape needs a different clause, and another import of `to` with the same
 * attributes takes it in.
 */
function replacesStatement(
    cu: JS.CompilationUnit,
    jsImport: JS.Import,
    from: {member?: string},
    to: {module: string; member?: string},
    typeOnly: boolean
): boolean {
    const shape = bindingShape(to.member);
    return shape !== bindingShape(from.member) || (shape === "named" && cu.statements.some(s =>
        s.element !== jsImport && s.element?.kind === JS.Kind.Import &&
        acceptsNamedMember(cu, s.element as JS.Import, to.module, typeOnly, jsImport.attributes)));
}

const esmStyle = {default: ImportStyle.ES6Default, namespace: ImportStyle.ES6Namespace, named: ImportStyle.ES6Named};

/**
 * The moves out of one import statement queued in one visit, shared by the `RebindImport`s that carry them out
 * so that the imports they leave behind keep the statement's place, member order and layout.
 */
export class RebindGroup {
    /** Each specifier's local name in the order written. */
    private readonly written: string[];
    /** The same, a moved one under the name it moves to. */
    private readonly bound: string[];
    private readonly targets: {module: string; typeOnly: boolean}[] = [];
    /** The imports the moves created, which sit together where the statement was, sorted by module. */
    readonly created: UUID[] = [];
    /**
     * The dropped statement's prefix, for an import created in its place, and the statement that followed it
     * with the prefix it had then.
     */
    dropped?: {prefix: J.Space; next?: {id: UUID; prefix: J.Space}};
    /** How the statement's named list spans lines, where it does. */
    readonly multiLine?: {first: J.Space; closing: J.Space; trailingComma?: TrailingComma};

    constructor(readonly sourceId: UUID, jsImport: JS.Import) {
        const namedBindings = jsImport.importClause?.namedBindings;
        const elements = namedBindings?.kind === JS.Kind.NamedImports
            ? (namedBindings as JS.NamedImports).elements.elements.filter(e => !isEmptyPlaceholder(e.element))
            : [];
        this.written = elements.map(e => specifierBinding(e.element)?.name ?? '');
        this.bound = [...this.written];
        const first = elements[0]?.element.prefix;
        if (first?.whitespace.includes('\n')) {
            const last = elements[elements.length - 1];
            const trailingComma = findMarker<TrailingComma>(last, J.Markers.TrailingComma);
            this.multiLine = {first, closing: trailingComma ? trailingComma.suffix : last.after, trailingComma};
        }
    }

    add(localName: string, boundName: string, to: {module: string; member?: string}, typeOnly: boolean): void {
        const index = this.written.indexOf(localName);
        if (index >= 0) {
            this.bound[index] = boundName;
        }
        // A default or namespace binding gets an import of its own, so it never shares a named list.
        if (bindingShape(to.member) === "named") {
            this.targets.push({module: to.module, typeOnly});
        }
    }

    /** Whether the statement listed several named members, so that one left alone in it stands on a line of its own. */
    get listedSeveral(): boolean {
        return this.written.length > 1;
    }

    /**
     * The multi-line layout an import of `module` takes, which only several members moved together keep.
     * A type-only import and a value import of one module are two lists.
     */
    layoutFor(module: string, typeOnly: boolean): RebindGroup["multiLine"] {
        return this.targets.filter(t => sameModule(t.module, module) && t.typeOnly === typeOnly).length > 1
            ? this.multiLine
            : undefined;
    }

    /** A name's place in the statement, whether its move has run yet or not. */
    private positionOf(name: string): number {
        const bound = this.bound.indexOf(name);
        return bound >= 0 ? bound : this.written.indexOf(name);
    }

    /**
     * Where `name` goes among a list's `names` to keep the order the statement wrote them in,
     * or undefined where the list holds a name the statement did not.
     */
    insertionIndex(names: readonly string[], name: string): number | undefined {
        const position = this.positionOf(name);
        const positions = names.map(n => this.positionOf(n));
        if (position < 0 || positions.some(p => p < 0)) {
            return undefined;
        }
        const after = positions.findIndex(p => p > position);
        return after < 0 ? names.length : after;
    }
}

/** Orders the imports a rebind group leaves by module and ignoring case, as `OrderImports` does. */
function compareModules(a: string | undefined, b: string | undefined): number {
    return (a ?? '').toLowerCase().localeCompare((b ?? '').toLowerCase());
}

/**
 * `cu` with the run of statements `ids` names sorted by module, each slot keeping its prefix so that a
 * header or blank line before the run stays where it is. A run that is not contiguous is left alone.
 */
function withRunSorted(cu: JS.CompilationUnit, ids: ReadonlySet<UUID>): JS.CompilationUnit {
    const indices = cu.statements.flatMap((s, i) => s.element && ids.has(s.element.id) ? [i] : []);
    if (indices.length < 2 || indices[indices.length - 1] - indices[0] !== indices.length - 1) {
        return cu;
    }
    const slots = indices.map(i => cu.statements[i]);
    const moduleOf = (s: J.RightPadded<Statement>) => s.element?.kind === JS.Kind.Import
        ? importedModule(s.element as JS.Import)
        : undefined;
    const sorted = [...slots].sort((a, b) => compareModules(moduleOf(a), moduleOf(b)));
    if (sorted.every((s, k) => s === slots[k])) {
        return cu;
    }
    const statements = [...cu.statements];
    indices.forEach((i, k) => {
        statements[i] = {...sorted[k], element: {...sorted[k].element!, prefix: slots[k].element!.prefix}};
    });
    return {...cu, statements};
}

/** For `(NS)` the cursor steps inside, since `resolve` wants the cursor of the node holding `NS`. */
export function readsModuleObject(qualifier: J | undefined, holder: Cursor, moduleObjects: ReadonlySet<string>): boolean {
    let object = qualifier, cursor = holder;
    while (object?.kind === J.Kind.Parentheses) {
        cursor = new Cursor(object, cursor);
        object = (object as J.Parentheses<J>).tree.element;
    }
    return object !== undefined && isIdentifier(object) && moduleObjects.has(object.simpleName) &&
        resolve(cursor, object)?.kind === JS.Kind.CompilationUnit;
}

export function isModuleObjectRead(cursor: Cursor, moduleObjects: ReadonlySet<string>): boolean {
    if (moduleObjects.size === 0) {
        return false;
    }
    const node = cursor.value as J;
    switch (node.kind) {
        case J.Kind.MethodInvocation:
            return readsModuleObject((node as J.MethodInvocation).select?.element, cursor, moduleObjects);
        case J.Kind.FieldAccess:
            return readsModuleObject((node as J.FieldAccess).target, cursor, moduleObjects);
        case J.Kind.NewClass: {
            const clazz = (node as J.NewClass).class;
            return clazz?.kind === J.Kind.FieldAccess && isModuleObjectRead(new Cursor(clazz, cursor), moduleObjects);
        }
        case J.Kind.Identifier: {
            const holder = cursor.parentTree();
            const read = holder?.value as J | undefined;
            return holder !== undefined &&
                (read?.kind === J.Kind.MethodInvocation && (read as J.MethodInvocation).name === node ||
                    read?.kind === J.Kind.FieldAccess && (read as J.FieldAccess).name.element === node) &&
                isModuleObjectRead(holder, moduleObjects);
        }
        default:
            return false;
    }
}

/**
 * Moves the binding `from` names to `to`, binding it under `boundName`, and the file's references
 * follow a `boundName` of its own. Whether the statement is rewritten in place or replaced is decided
 * when this visitor runs, because a sibling rebind may empty the statement first.
 *
 * Not built on `RemoveImport`/`maybeUnbind`: those only drop a binding once nothing references
 * it, but a rebind moves one that is still in use — removal here has to be unconditional.
 */
export class RebindImport<P> extends JavaScriptVisitor<P> {
    constructor(
        readonly from: {module: string; member?: string},
        readonly to: {module: string; member?: string},
        readonly localName: string,
        readonly boundName: string,
        readonly group?: RebindGroup,
        readonly keptModuleObjects: ReadonlySet<string> = new Set()
    ) {
        super();
    }

    private transformedInPlace = false;
    private typeOnly = false;
    private cu?: JS.CompilationUnit;
    private dropped?: UUID;
    private droppedQuote?: QuoteChar;
    private fromModule?: string;
    /** The attributes the moved binding was loaded with, which the import binding it again keeps. */
    private attributes?: JS.ImportAttributes;
    private movedTypes!: MovedTypes;

    private viaRequire = false;

    private get renaming(): boolean {
        return this.boundName !== this.localName;
    }

    override async visitJsCompilationUnit(cu: JS.CompilationUnit, p: P): Promise<J | undefined> {
        this.cu = cu;
        this.movedTypes = movedTypesIn(cu, this.from, this.to, true);
        let visited = await super.visitJsCompilationUnit(cu, p) as JS.CompilationUnit;
        const dropped = this.dropped;
        const droppedAt = dropped === undefined ? -1 : visited.statements.findIndex(s => s.element?.id === dropped);
        if (droppedAt >= 0) {
            const next = visited.statements[droppedAt + 1]?.element;
            const prefix = visited.statements[droppedAt].element!.prefix;
            if (this.group !== undefined) {
                this.group.dropped = {prefix, next: next && {id: next.id, prefix: next.prefix}};
            }
            visited = withoutStatement(visited, dropped!);
            // An import split from the statement takes its place whole, comments included, which
            // `withoutStatement` keeps only for a file header.
            if (next !== undefined && this.group?.created.includes(next.id)) {
                visited = {
                    ...visited,
                    statements: visited.statements.map(s => s.element?.id === next.id
                        ? {...s, element: {...s.element, prefix}}
                        : s)
                };
            }
        }
        if (this.transformedInPlace && this.group !== undefined) {
            visited = withRunSorted(visited, new Set([this.group.sourceId, ...this.group.created]));
        }
        if (!this.transformedInPlace) {
            // A pinned alias is the whole answer `bindImport` would give, so the import is queued directly,
            // where it can carry the group.
            this.afterVisit.push(new AddImport({
                module: this.fromModule === undefined ? this.to.module : spelledLike(this.to.module, this.fromModule),
                member: this.to.member,
                alias: this.boundName,
                typeOnly: this.typeOnly,
                onlyIfReferenced: false,
                quoteStyle: this.droppedQuote,
                // The binding keeps its lane, though the file may read otherwise without the statement it left.
                style: this.viaRequire ? ImportStyle.CommonJS : esmStyle[bindingShape(this.to.member)]
            }, this.boundName, this.group, this.attributes));
        }
        return visited;
    }

    override async visitImportDeclaration(jsImport: JS.Import, p: P): Promise<J | undefined> {
        const imp = await super.visitImportDeclaration(jsImport, p) as JS.Import;

        const key = memberName(this.from.member);
        // One call moves one module-scope binding, and no two of those share a local name, so the
        // name read from the matched statement is what picks it back out of the file.
        const cu = this.cu;
        if (!cu?.statements.some(s => s.element === jsImport) ||
            importBinds(imp, this.from.module, this.from.member) !== this.localName) {
            return imp;
        }
        // The replacement takes the moved binding's `type` marking to stay type-safe.
        this.typeOnly = bindsTypeOnly(imp, this.from.member);
        this.fromModule = importedModule(imp);
        this.attributes = imp.attributes;

        if (!isOnlyMember(imp)) {
            return removeBinding(imp, this.from.member, this.localName);
        }
        if (replacesStatement(cu, jsImport, this.from, this.to, this.typeOnly)) {
            this.dropped = imp.id;
            this.droppedQuote = quoteOf(imp.moduleSpecifier?.element);
            return imp;
        }

        this.transformedInPlace = true;
        const rewritten = produce(imp, draft => {
            const literal = draft.moduleSpecifier!.element as Draft<J.Literal>;
            respecify(literal, spelledLike(this.to.module, String(literal.value)));

            // A default or namespace import carries its local name on the clause itself; a named
            // one states the member alongside it, in the specifier.
            if (key === undefined || key === '*') {
                if (this.boundName !== this.localName) {
                    renameClauseBinding(draft.importClause, key, this.boundName);
                }
                return;
            }
            rewriteNamedSpecifier(draft.importClause, key, memberName(this.to.member) ?? key, this.boundName);
        });
        return this.group?.listedSeveral && this.group.multiLine
            ? onOneLine(rewritten, detectBraceSpacing(cu))
            : rewritten;
    }

    override async visitVariableDeclarations(declaration: J.VariableDeclarations, p: P): Promise<J | undefined> {
        const visited = await super.visitVariableDeclarations(declaration, p);
        if (requireDeclarationOf(declaration) === undefined ||
            requireBinds(declaration, this.from.module, this.from.member) !== this.localName ||
            !this.cu?.statements.some(s => s.element === declaration) ||
            visited?.kind !== J.Kind.VariableDeclarations) {
            return visited;
        }
        const rebound = visited as J.VariableDeclarations;
        const pattern = requirePattern(rebound);
        const original = requirePattern(declaration);
        // `localName` was read from the original, so the binding is found there and taken by position.
        const index = isObjectBindingPattern(original)
            ? original.bindings.elements.findIndex(e => bindingNames(e.element).some(b => b.name === this.localName))
            : -1;
        const binding = movedBinding(pattern, index, declaredMember(this.to), this.boundName);
        const sourceModule = requiredModuleOfDeclaration(declaration)!;
        this.viaRequire = true;
        this.fromModule = sourceModule;
        this.droppedQuote = quoteOf(requiredLiteral(declaration));
        if (isObjectBindingPattern(pattern) && !isIdentifier(binding) && sameModule(sourceModule, this.to.module)) {
            this.transformedInPlace = true;
            return withPattern(rebound, withElementAt(pattern, index, binding));
        }
        if (!isOnlyRequired(declaration)) {
            return withPattern(rebound, withoutElement(pattern as JS.ObjectBindingPattern, index));
        }
        // `AddImport` merges the binding into the target's require where `requireJoinTarget` finds one.
        if (!isIdentifier(binding) && keywordsOf(declaration) === 'const' &&
            requireJoinTarget(this.cu!, this.to.module) !== undefined) {
            this.dropped = rebound.id;
            return rebound;
        }
        this.transformedInPlace = true;
        return withRequire(rebound, spelledLike(this.to.module, sourceModule),
            holding(pattern, binding, detectBraceSpacing(this.cu!)));
    }

    override async visitIdentifier(identifier: J.Identifier, p: P): Promise<J | undefined> {
        const renamed = this.renaming && this.referencesBinding(identifier);
        const visited = await super.visitIdentifier(identifier, p) as J.Identifier;
        return renamed ? {...visited, simpleName: this.boundName} as J.Identifier : visited;
    }

    /** Any type in the file can name what moved, whether or not it references the binding. */
    protected override async visitType(javaType: Type | undefined, p: P): Promise<Type | undefined> {
        return isModuleObjectRead(this.cursor, this.keptModuleObjects) ? javaType :
            this.movedTypes.visit(javaType, undefined);
    }

    /**
     * An export specifier's own name is the module's public surface, which its consumers read and
     * the rename leaves alone. See CLAUDE.md: Which name a rebind binds.
     */
    override async visitExportSpecifier(exportSpecifier: JS.ExportSpecifier, p: P): Promise<J | undefined> {
        if (!this.renaming) {
            return super.visitExportSpecifier(exportSpecifier, p);
        }
        // `export {a} from "m"` names `m`'s member rather than anything this file binds.
        const from = this.cursor.firstEnclosing(
            (v): v is JS.ExportDeclaration => (v as J | undefined)?.kind === JS.Kind.ExportDeclaration);
        if (from?.moduleSpecifier !== undefined) {
            return exportSpecifier;
        }
        const specifier = exportSpecifier.specifier;
        if (specifier.kind === J.Kind.Identifier && (specifier as J.Identifier).simpleName === this.localName) {
            const retyped = await this.retyped(specifier as J.Identifier);
            const alias = aliasing(retyped, this.boundName);
            // The property name is the reference here, so it carries the binding's attribution.
            const reference = {...alias.propertyName.element, type: retyped.type, fieldType: retyped.fieldType};
            return {
                ...exportSpecifier,
                specifier: {...alias, propertyName: {...alias.propertyName, element: reference}}
            } as JS.ExportSpecifier;
        }
        if (specifier.kind === JS.Kind.Alias) {
            const alias = specifier as JS.Alias;
            const propertyName = alias.propertyName.element;
            return propertyName.kind === J.Kind.Identifier && (propertyName as J.Identifier).simpleName === this.localName
                ? {
                    ...exportSpecifier,
                    specifier: {
                        ...alias,
                        propertyName: {
                            ...alias.propertyName,
                            element: {...await this.retyped(propertyName as J.Identifier), simpleName: this.boundName}
                        }
                    }
                } as JS.ExportSpecifier
                : exportSpecifier;
        }
        return super.visitExportSpecifier(exportSpecifier, p);
    }

    /** `identifier` attributed to what moved, for a rewrite that does not visit it again. */
    private async retyped(identifier: J.Identifier): Promise<J.Identifier> {
        return {
            ...identifier,
            type: await this.movedTypes.visit(identifier.type, undefined),
            fieldType: await this.movedTypes.visit(identifier.fieldType, undefined)
        };
    }

    /**
     * Whether the identifier at the cursor stands for the moved binding: the right name, in a
     * position a rename may rewrite, resolving to the module scope that binds it.
     */
    private referencesBinding(identifier: J.Identifier): boolean {
        return identifier.simpleName === this.localName && this.readsModuleBinding(identifier);
    }

    private readsModuleBinding(identifier: J.Identifier): boolean {
        return resolve(this.cursor, identifier)?.kind === JS.Kind.CompilationUnit;
    }

    /**
     * A shorthand property's name slot is also the reference to the binding: `{x}` becomes
     * `{x: y}`, and `{x = 1}` becomes `{x: y = 1}`.
     */
    override async visitPropertyAssignment(propertyAssignment: JS.PropertyAssignment, p: P): Promise<J | undefined> {
        const name = propertyAssignment.name.element;
        if (this.renaming && propertyAssignment.assigmentToken === JS.PropertyAssignment.Token.Equals &&
            name.kind === J.Kind.Identifier && (name as J.Identifier).simpleName === this.localName &&
            this.readsModuleBinding(name as J.Identifier)) {
            const reference: J.Identifier = {...await this.retyped(name as J.Identifier), simpleName: this.boundName};
            const fallback = propertyAssignment.initializer;
            // The key names a property rather than the binding, so it is a new node carrying no
            // attribution, the same way `aliasing` builds a property name that stands for nothing.
            return {
                ...propertyAssignment,
                name: {
                    ...propertyAssignment.name,
                    element: {...name, id: randomId(), type: undefined, fieldType: undefined},
                    after: emptySpace
                },
                assigmentToken: JS.PropertyAssignment.Token.Colon,
                initializer: fallback === undefined ? {...reference, prefix: singleSpace} : {
                    id: randomId(),
                    kind: J.Kind.Assignment,
                    prefix: singleSpace,
                    markers: emptyMarkers,
                    variable: {...reference, prefix: emptySpace},
                    assignment: {
                        kind: J.Kind.LeftPadded,
                        before: propertyAssignment.name.after,
                        element: fallback,
                        markers: emptyMarkers
                    },
                    type: reference.type
                } as J.Assignment
            } as JS.PropertyAssignment;
        }
        return super.visitPropertyAssignment(propertyAssignment, p);
    }
}

/** Points `literal` at `name`, keeping its quotes. */
export function respecify(literal: Draft<J.Literal>, name: string): void {
    literal.value = name;
    literal.valueSource = quoted(name, quoteCharOf(literal.valueSource));
    literal.unicodeEscapes = undefined;
}

/**
 * `literal` holding the string `value`, written in the single quotes it was written in, or else
 * in double quotes. Backslashes, the quote and line terminators are escaped, and the `unicodeEscapes`
 * describing the old source are dropped.
 */
export function withStringValue(literal: J.Literal, value: string): J.Literal {
    return {...literal, value, valueSource: quoted(value, quoteCharOf(literal.valueSource)), unicodeEscapes: undefined};
}

function quoteCharOf(valueSource: string | undefined): QuoteChar {
    return valueSource?.startsWith("'") ? "'" : '"';
}

/** `value` as a string literal's source in `quoteChar`, with backslashes, the quote and line terminators escaped. */
export function quoted(value: string, quoteChar: QuoteChar): string {
    const escaped = value
        .replace(/\\/g, '\\\\')
        .split(quoteChar).join(`\\${quoteChar}`)
        .replace(/[\n\r\u2028\u2029]/g, c => lineTerminatorEscapes[c]);
    return `${quoteChar}${escaped}${quoteChar}`;
}

const lineTerminatorEscapes: Record<string, string> = {"\n": "\\n", "\r": "\\r", "\u2028": "\\u2028", "\u2029": "\\u2029"};

function withPattern(declaration: J.VariableDeclarations, pattern: J): J.VariableDeclarations {
    return produce(declaration, draft => {
        draft.variables[0].element.name = pattern as Draft<J.VariableDeclarations.NamedVariable["name"]>;
    });
}

/** `declaration` requiring `module` into `pattern`. */
function withRequire(declaration: J.VariableDeclarations, module: string, pattern: J): J.VariableDeclarations {
    return produce(withPattern(declaration, pattern), draft => {
        const call = draft.variables[0].element.initializer!.element as Draft<J.MethodInvocation>;
        respecify(call.arguments.elements[0].element as Draft<J.Literal>, module);
    });
}

/**
 * The binding a require's `pattern` gives up, shaped for `member` of its target under `boundName`.
 * A whole module binds as a name and a member as a destructured element.
 * An element keeps a default it has.
 */
export function movedBinding(
    pattern: J,
    index: number,
    member: string | undefined,
    boundName: string
): J.Identifier | JS.BindingElement {
    const element = isObjectBindingPattern(pattern)
        ? pattern.bindings.elements[index].element as JS.BindingElement
        : undefined;
    const name = {...(element?.name ?? pattern) as J.Identifier, simpleName: boundName};
    if (member === undefined) {
        return name;
    }
    const base: JS.BindingElement = element ?? {
        kind: JS.Kind.BindingElement,
        id: randomId(),
        prefix: emptySpace,
        markers: emptyMarkers,
        name
    };
    if (member === boundName) {
        return {...base, propertyName: undefined, name: {...name, prefix: emptySpace}};
    }
    // A property name stands for no binding, so a new one carries no attribution.
    const propertyName = base.propertyName?.element ??
        {...name, id: randomId(), prefix: emptySpace, type: undefined, fieldType: undefined};
    return {
        ...base,
        propertyName: rightPadded({...propertyName, simpleName: member} as J.Identifier,
            base.propertyName?.after ?? emptySpace),
        name: {...name, prefix: base.propertyName ? name.prefix : singleSpace}
    };
}

/**
 * `pattern`, the binding a require declares, reduced to `binding` alone in its place.
 * A new destructuring pads its braces where `braceSpacing` says the file does.
 */
function holding(pattern: J, binding: J.Identifier | JS.BindingElement, braceSpacing: boolean): J {
    if (isIdentifier(binding)) {
        return {...binding, prefix: pattern.prefix};
    }
    if (isObjectBindingPattern(pattern)) {
        const elements = pattern.bindings.elements;
        const last = elements[elements.length - 1];
        return {
            ...pattern,
            bindings: {
                ...pattern.bindings,
                elements: [{...last, element: {...binding, prefix: elements[0].element.prefix}}]
            }
        } as JS.ObjectBindingPattern;
    }
    return {
        kind: JS.Kind.ObjectBindingPattern,
        id: randomId(),
        prefix: pattern.prefix,
        markers: emptyMarkers,
        leadingAnnotations: [],
        modifiers: [],
        bindings: {
            kind: J.Kind.Container,
            before: emptySpace,
            elements: [rightPadded({...binding, prefix: braceSpacing ? singleSpace : emptySpace},
                braceSpacing ? singleSpace : emptySpace)],
            markers: emptyMarkers
        }
    } as JS.ObjectBindingPattern;
}

/** `pattern` without its element at `index`, the space before `}` and a trailing comma carried onto the new last. */
function withoutElement(pattern: JS.ObjectBindingPattern, index: number): JS.ObjectBindingPattern {
    const elements = pattern.bindings.elements;
    const formatter = new ElementRemovalFormatter<J>();
    const kept: J.RightPadded<J>[] = [];
    elements.forEach((entry, i) => {
        if (i === index) {
            formatter.markRemoved(entry.element);
        } else {
            kept.push({...entry, element: formatter.processKept(entry.element)});
        }
    });
    if (index === elements.length - 1) {
        const removed = elements[index];
        kept[kept.length - 1] = {...kept[kept.length - 1], after: removed.after, markers: removed.markers};
    }
    return {...pattern, bindings: {...pattern.bindings, elements: kept}};
}

function withElementAt(
    pattern: JS.ObjectBindingPattern,
    index: number,
    binding: JS.BindingElement
): JS.ObjectBindingPattern {
    const elements = pattern.bindings.elements.map((e, i) =>
        i === index ? {...e, element: {...binding, prefix: e.element.prefix}} : e);
    return {...pattern, bindings: {...pattern.bindings, elements}};
}

function withElement(
    pattern: JS.ObjectBindingPattern,
    binding: JS.BindingElement,
    braceSpacing: boolean
): JS.ObjectBindingPattern {
    const elements = pattern.bindings.elements;
    if (elements.every(elem => isEmptyPlaceholder(elem.element))) {
        const braceSpace = braceSpacing ? singleSpace : emptySpace;
        return {
            ...pattern,
            bindings: {...pattern.bindings, elements: [rightPadded({...binding, prefix: braceSpace}, braceSpace)]}
        };
    }
    const last = elements[elements.length - 1];
    const first = elements[0].element.prefix;
    const prefix = elements.length > 1 ? elements[1].element.prefix
        : first.whitespace.includes('\n') ? first : singleSpace;
    return {
        ...pattern,
        bindings: {
            ...pattern.bindings,
            elements: [
                ...elements.slice(0, -1),
                {...last, after: emptySpace, markers: emptyMarkers},
                {...last, element: {...binding, prefix}}
            ]
        }
    };
}

/** `cu` with `binding` joining the destructuring require `target`. */
function joinedRequire(
    cu: JS.CompilationUnit,
    target: J.VariableDeclarations,
    binding: JS.BindingElement
): JS.CompilationUnit {
    const pattern = requirePattern(target) as JS.ObjectBindingPattern;
    const joined = withPattern(target, withElement(pattern, binding, detectBraceSpacing(cu)));
    return {...cu, statements: cu.statements.map(s => s.element === target ? {...s, element: joined} : s)};
}

/**
 * The type rename for a move of `from` to `to` in `cu`. A name another binding still uses stays:
 * the module on a whole-module move, with `import {X} from "m"` beside the moved `import * as NS from "m"`,
 * or a class's package name, with `Button` imported from both `@acme/ui` and `@acme/ui/button`.
 * `bindingMoves`: one of the bindings counted is the moving one, so it doesn't count as another.
 */
function movedTypesIn(
    cu: JS.CompilationUnit,
    from: {module: string; member?: string},
    to: {module: string; member?: string},
    bindingMoves: boolean
): MovedTypes {
    const imports = cu.statements
        .filter(s => s.element?.kind === JS.Kind.Import)
        .map(s => s.element as JS.Import);
    const requires = cu.statements.flatMap(s => requireDeclarationOf(s.element) ?? []);
    const ofModule = imports.filter(imp => {
        const module = importedModule(imp);
        return module !== undefined && sameModule(module, from.module);
    });
    const requiresOfModule = requires.filter(d => sameModule(requiredModuleOfDeclaration(d)!, from.module));
    const fromPackage = packageOf(from.module);
    const member = declaredMember(from);
    const boundModules = [
        ...imports.flatMap(imp => importedModule(imp) ?? []),
        ...requires.map(d => requiredModuleOfDeclaration(d)!)
    ];
    const className = member === undefined ?
        boundModules.some(module => !sameModule(module, from.module) &&
            (packageOf(module) === fromPackage || module.startsWith(`${fromPackage}.`))) :
        imports.filter(imp => {
            const module = importedModule(imp);
            return module !== undefined && packageOf(module) === fromPackage &&
                importBinds(imp, module, member) !== undefined;
        }).length + requires.filter(d => {
            const module = requiredModuleOfDeclaration(d)!;
            return packageOf(module) === fromPackage && requireBinds(d, module, member) !== undefined;
        }).length > (bindingMoves ? 1 : 0);
    return new MovedTypes(from, to, {
        module: ofModule.length + requiresOfModule.length > 1 || ofModule.some(imp => !isOnlyMember(imp)) ||
            requiresOfModule.some(d => !isOnlyRequired(d)),
        className
    });
}

/** `cu` with its types renamed from `from` to `to`, for a move only spellings made (`NS.Old` → `NS.New`). */
export async function withMovedTypes(
    cu: JS.CompilationUnit,
    from: {module: string; member?: string},
    to: {module: string; member?: string},
    keptModuleObjects: ReadonlySet<string> = new Set()
): Promise<JS.CompilationUnit> {
    const movedTypes = movedTypesIn(cu, from, to, false);
    return await new class extends JavaScriptVisitor<undefined> {
        protected override async visitType(javaType: Type | undefined): Promise<Type | undefined> {
            return isModuleObjectRead(this.cursor, keptModuleObjects) ? javaType : movedTypes.visit(javaType, undefined);
        }
    }().visit(cu, undefined) as JS.CompilationUnit;
}

/** Rewrites a file's attribution onto the module and member a binding moved to. */
class MovedTypes extends TypeVisitor<undefined> {
    private readonly onPath = new Set<Type>();
    private readonly answered = new Map<Type, Type | undefined>();
    private readonly modules = new Map<Type, Type.FullyQualified>();
    private readonly classes: ReadonlyMap<string, string>;
    private readonly movedPackage?: {from: string; to: string};
    private readonly fromMember?: string;
    private readonly toMember?: string;
    private readonly from: {module: string; member?: string};
    private readonly to: {module: string; member?: string};

    /**
     * `shared` says what another binding in the file shares with the moved one. A shared module
     * object or package-qualified class name stands for that binding too, so it keeps its name.
     */
    constructor(
        from: {module: string; member?: string},
        to: {module: string; member?: string},
        shared: {module: boolean; className: boolean}
    ) {
        super();
        // The move reads and writes module names as attribution spells them.
        from = this.from = {...from, module: moduleName(from.module)};
        to = this.to = {...to, module: moduleName(to.module)};
        this.fromMember = declaredMember(from);
        this.toMember = declaredMember(to);
        if (this.fromMember === undefined) {
            this.classes = new Map(shared.module ? [] : [[from.module, qualifiedName(to)]]);
            const fromPackage = packageOf(from.module);
            const toPackage = packageOf(to.module);
            if (!shared.module && !shared.className && fromPackage !== toPackage) {
                this.movedPackage = {from: fromPackage, to: toPackage};
            }
        } else {
            // A default export declares no member name, so the class keeps its own.
            const toClass = `${packageOf(to.module)}.${this.toMember ?? this.fromMember}`;
            const packaged = `${packageOf(from.module)}.${this.fromMember}`;
            // The type mapper names an imported alias symbol after the specifier.
            this.classes = new Map([packaged, qualifiedName(from)]
                .filter(name => !shared.className || name !== packaged)
                .map(name => [name, toClass]));
        }
    }

    /**
     * A type reached while it is still being visited answers with itself, which ends a cycle
     * through a type variable's bounds. An answer settled inside such a cycle can miss a rename.
     */
    override async visit<T extends Type>(type: T | undefined, p: undefined): Promise<T | undefined> {
        if (type === undefined || this.onPath.has(type)) {
            return type;
        }
        if (this.answered.has(type)) {
            return this.answered.get(type) as T | undefined;
        }
        this.onPath.add(type);
        try {
            const answer = await super.visit(type, p);
            this.answered.set(type, answer);
            return answer;
        } finally {
            this.onPath.delete(type);
        }
    }

    /** A class's members are left out, which keeps the walk to a type's signature, as in Java's `ChangeType`. */
    protected override async visitClass(aClass: Type.Class, p: undefined): Promise<Type | undefined> {
        const visited = updateIfChanged(aClass, {
            supertype: await this.visit(aClass.supertype, p),
            owningClass: await this.visit(aClass.owningClass, p),
            interfaces: aClass.interfaces && await mapAsync(aClass.interfaces, i => this.visit(i, p)),
            typeParameters: aClass.typeParameters && await mapAsync(aClass.typeParameters, t => this.visit(t, p))
        });
        const moved = this.classes.get(visited.fullyQualifiedName) ?? this.inMovedPackage(visited.fullyQualifiedName);
        return moved === undefined ? visited : {...visited, fullyQualifiedName: moved} as Type.Class;
    }

    private inMovedPackage(fullyQualifiedName: string): string | undefined {
        const moved = this.movedPackage;
        return moved && fullyQualifiedName.startsWith(`${moved.from}.`) ?
            moved.to + fullyQualifiedName.substring(moved.from.length) :
            undefined;
    }

    protected override async visitMethod(method: Type.Method, p: undefined): Promise<Type | undefined> {
        const visited = await super.visitMethod(method, p) as Type.Method;
        if (!this.isMovedMember(method.name, method.declaringType)) {
            return visited;
        }
        const declaringType = this.movedModule(method.declaringType);
        return {...visited, declaringType, name: this.toMember ?? visited.name} as Type.Method;
    }

    protected override async visitVariable(variable: Type.Variable, p: undefined): Promise<Type | undefined> {
        const visited = await super.visitVariable(variable, p) as Type.Variable;
        if (!this.isMovedMember(variable.name, variable.owner)) {
            return visited;
        }
        return {...visited, owner: this.movedModule(variable.owner!), name: this.toMember ?? visited.name} as Type.Variable;
    }

    /**
     * Whether `name` is the moved member as the module object `owner` declares it. That covers a
     * function and a constant. A sibling declared beside it is not one.
     */
    private isMovedMember(name: string, owner: Type | undefined): boolean {
        return this.fromMember !== undefined && name === this.fromMember && owner !== undefined &&
            Type.isFullyQualified(owner) && Type.FullyQualified.getFullyQualifiedName(owner) === this.from.module;
    }

    private movedModule(owner: Type): Type.FullyQualified {
        let moved = this.modules.get(owner);
        if (moved === undefined) {
            moved = {...owner, fullyQualifiedName: this.to.module} as Type.FullyQualified;
            this.modules.set(owner, moved);
        }
        return moved;
    }
}

/** The package a class `module` exports is named after. A relative specifier names none, so it stands for itself. */
function packageOf(module: string): string {
    return module.startsWith('.') || module.startsWith('/') ? module : packageNameOf(module);
}

/** A member's qualified name, or the module's own where no member is named. */
function qualifiedName(binding: {module: string; member?: string}): string {
    const key = memberName(binding.member);
    return key === undefined || key === '*' ? binding.module : `${binding.module}.${key}`;
}

/** The member the module declares, where the binding names one: a whole module declares none. */
function declaredMember(binding: {module: string; member?: string}): string | undefined {
    const key = memberName(binding.member);
    return key === undefined || key === '*' ? undefined : key;
}

/** Renames the identifier a default (`key` undefined) or namespace clause binds its module under. */
function renameClauseBinding(
    importClause: Draft<JS.ImportClause> | undefined,
    key: string | undefined,
    boundName: string
): void {
    const bound = key === undefined
        ? importClause?.name?.element
        : (importClause?.namedBindings as Draft<JS.Alias> | undefined)?.alias;
    if (bound?.kind === J.Kind.Identifier) {
        (bound as Draft<J.Identifier>).simpleName = boundName;
    }
}

/**
 * Rewrites the specifier importing `key` to import `member` under `boundName` — a bare `{member}`
 * where the two agree, since an alias saying the same thing is noise the source never had.
 */
function rewriteNamedSpecifier(
    importClause: Draft<JS.ImportClause> | undefined,
    key: string,
    member: string,
    boundName: string
): void {
    if (importClause?.namedBindings?.kind !== JS.Kind.NamedImports) {
        return;
    }
    for (const elem of (importClause.namedBindings as Draft<JS.NamedImports>).elements.elements) {
        const specifier = elem.element;
        const node = specifier.specifier;
        if (!namedSpecifierImports(node as JS.ImportSpecifier["specifier"], key)) {
            continue;
        }
        const alias = node.kind === JS.Kind.Alias ? node as Draft<JS.Alias> : undefined;
        const local = (alias?.alias ?? node) as Draft<J.Identifier>;
        if (local.kind !== J.Kind.Identifier) {
            continue;
        }
        if (boundName === member) {
            // An alias node holds the specifier's leading whitespace, so the bare identifier
            // standing in for it takes that prefix.
            specifier.specifier = {...local, prefix: (alias ?? local).prefix, simpleName: member};
        } else if (alias) {
            const propertyName = alias.propertyName.element;
            if (propertyName.kind === J.Kind.Literal) {
                respecify(propertyName, member);
            } else {
                propertyName.simpleName = member;
            }
            local.simpleName = boundName;
        } else {
            specifier.specifier = aliasing({...local, simpleName: boundName}, member) as Draft<JS.Alias>;
        }
    }
}
