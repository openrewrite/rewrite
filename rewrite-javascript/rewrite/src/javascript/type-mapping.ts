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
import {Type} from "../java";
import {moduleName, moduleOfFile, packageNameOf} from "./package-name";
import {escapeLoneSurrogates} from "./parser-utils";
import FUNCTION_TYPE_NAME = Type.FUNCTION_TYPE_NAME;
import OBJECT_TYPE_NAME = Type.OBJECT_TYPE_NAME;

/**
 * TypeScript orders union constituents by internal type id, which varies with what the checker resolved
 * earlier in the run; ordering by signature keeps a union's signature the same across parses. Intersections
 * keep the order they were written in and are left alone. Call once `bounds` is attached to its owner, so
 * a constituent that reaches back into it reads the whole constituent list rather than an empty one.
 */
function sortBySignature(bounds: Type[]): void {
    const keys = new Map<Type, string>(bounds.map(b => [b, Type.signature(b)]));
    bounds.sort((a, b) => {
        const ka = keys.get(a)!, kb = keys.get(b)!;
        return ka < kb ? -1 : ka > kb ? 1 : 0;
    });
}

function typeSignatureToJSON(this: Type): string {
    return Type.signature(this);
}

/**
 * How a name is bound to a module: to the whole module, to its default export, or to one named export.
 */
interface ModuleBinding {
    module: string;
    kind: 'namespace' | 'default' | 'named';
    exportName?: string;
}

/** What a heritage clause gives a class. */
interface Heritage {
    supertype?: Type.Class;
    interfaces: Type.Class[];
}

function asClass(type: Type): Type.Class | undefined {
    const unwrapped = Type.isParameterized(type) ? type.type : type;
    return Type.isClass(unwrapped) || unwrapped.kind === Type.Kind.ShallowClass ? unwrapped as Type.Class : undefined;
}

function isGlobalAugmentation(declaration: ts.Declaration): boolean {
    return ts.isModuleDeclaration(declaration) && (declaration.flags & ts.NodeFlags.GlobalAugmentation) !== 0;
}

const MODULE_FILE_EXTENSION = /\.[cm]?[jt]sx?$/;

/** Whether a non-relative package specifier includes a subpath beyond the package name itself. */
function hasPackageSubpath(specifier: string): boolean {
    if (specifier.startsWith('.') || specifier.startsWith('/')) {
        return false;
    }
    const firstSlash = specifier.indexOf('/');
    if (firstSlash < 0) {
        return false;
    }
    return !specifier.startsWith('@') || specifier.indexOf('/', firstSlash + 1) >= 0;
}

/** Shorter candidate spellings of a package subpath specifier, shortest first. */
function shorterModuleSpecifiers(specifier: string): string[] {
    const candidates: string[] = [];
    const withoutExt = MODULE_FILE_EXTENSION.test(specifier) ? specifier.replace(MODULE_FILE_EXTENSION, '') : undefined;
    const base = withoutExt ?? specifier;
    if (base.endsWith('/index')) {
        const withoutIndex = base.slice(0, -'/index'.length);
        if (withoutIndex && (!withoutIndex.startsWith('@') || withoutIndex.includes('/'))) {
            candidates.push(withoutIndex);
        }
    }
    if (withoutExt) {
        candidates.push(withoutExt);
    }
    return candidates;
}

/**
 * A module as a class with no body, which is what a call on it is declared by: `lodash` in `lodash.map`.
 */
export function moduleClass(fullyQualifiedName: string): Type.Class {
    return {
        kind: Type.Kind.Class,
        flags: 0,
        classKind: Type.Class.Kind.Class,
        fullyQualifiedName,
        typeParameters: [],
        annotations: [],
        interfaces: [],
        members: [],
        methods: [],
        toJSON: typeSignatureToJSON
    } as Type.Class;
}

interface ImplementedMember {
    owner: Type.FullyQualified;
    name: string;
}

/**
 * The type without `null` and `undefined`, which Java's types do not state either.
 */
function withoutNullish(type: ts.Type, checker: ts.TypeChecker): ts.Type {
    // A check for truthiness, or `!`, turns a type variable `T` into `NonNullable<T>`, which is `T & {}`
    if (type?.isIntersection() && type.types.length === 2 && type.aliasSymbol?.name === 'NonNullable') {
        return type.types.find(t => t.flags & ts.TypeFlags.TypeVariable) ?? type;
    }
    if (!type?.isUnion()) {
        return type;
    }
    const nullish = ts.TypeFlags.Null | ts.TypeFlags.Undefined;
    const rest = type.types.filter(t => !(t.flags & nullish));
    if (rest.length === 0 || rest.length === type.types.length) {
        return type;
    }
    // `getNonNullableType` keeps an enum whole, which a union of its members is not. It also drops `void`, and turns a
    // type variable `T` into `T & {}`.
    return rest.some(t => t.flags & (ts.TypeFlags.Instantiable | ts.TypeFlags.Void)) ?
        (checker as any).getUnionType(rest) :
        checker.getNonNullableType(type);
}

/** What `a && b` evaluates to where `a` is truthy, through parentheses and further `&&`; any other node itself. */
function rightOfAnd(node: ts.Node): ts.Node {
    let right = node;
    while (ts.isParenthesizedExpression(right)) {
        right = right.expression;
    }
    return ts.isBinaryExpression(right) && right.operatorToken.kind === ts.SyntaxKind.AmpersandAmpersandToken ?
        rightOfAnd(right.right) : node;
}

/**
 * A checker that leaves `null` and `undefined` out of the types it gives for a node or a symbol, and gives `a && b` the
 * type of `b`, though it may also be the falsy `a`. A variable narrowed to nothing else has its declared type. Without
 * `strictNullChecks` the checker does so itself.
 */
export function ignoringNullish(checker: ts.TypeChecker): ts.TypeChecker {
    const undefinedType = checker.getUndefinedType();
    if (checker.getNonNullableType(undefinedType) === undefinedType) {
        return checker;
    }
    const view: ts.TypeChecker = Object.create(checker);
    const isEmptied = (type: ts.Type) => (type.isUnion() ? type.types : [type])
        .every(t => t.flags & (ts.TypeFlags.Null | ts.TypeFlags.Undefined | ts.TypeFlags.Never));
    const ofVariable = (type: ts.Type, symbol: ts.Symbol): ts.Type => {
        const declaration = symbol.valueDeclaration;
        if (!declaration) {
            return withoutNullish(type, checker);
        }
        const declared = checker.getTypeOfSymbol(symbol);
        const inferred = !(declaration as { type?: ts.TypeNode }).type;
        if (type === declared && inferred &&
            (ts.isVariableDeclaration(declaration) || ts.isPropertyDeclaration(declaration) || ts.isPropertyAssignment(declaration)) &&
            declaration.initializer) {
            const right = rightOfAnd(declaration.initializer);
            if (right !== declaration.initializer) {
                return checker.getBaseTypeOfLiteralType(view.getTypeAtLocation(right));
            }
        }
        if (!isEmptied(type)) {
            return withoutNullish(type, checker);
        }
        // `let x = null` says nothing of what `x` will hold
        return inferred && ts.isVariableDeclaration(declaration) && isEmptied(declared) ?
            checker.getAnyType() : withoutNullish(declared, checker);
    };
    view.getTypeAtLocation = node => {
        node = rightOfAnd(node);
        const type = checker.getTypeAtLocation(node);
        const symbol = type && isEmptied(type) && (ts.isIdentifier(node) || ts.isPropertyAccessExpression(node)) ?
            checker.getSymbolAtLocation(node) : undefined;
        return symbol ? ofVariable(type, symbol) : withoutNullish(type, checker);
    };
    view.getTypeOfSymbolAtLocation = (symbol, node) => ofVariable(checker.getTypeOfSymbolAtLocation(symbol, node), symbol);
    return view;
}

/** The expressions a function returns, leaving out those of the functions inside it. */
function returnedExpressions(body: ts.ConciseBody): ts.Expression[] {
    if (!ts.isBlock(body)) {
        return [body];
    }
    const returned: ts.Expression[] = [];
    const visit = (node: ts.Node): void => {
        if (ts.isReturnStatement(node)) {
            if (node.expression) {
                returned.push(node.expression);
            }
        } else if (!ts.isFunctionLike(node) && !ts.isClassLike(node)) {
            ts.forEachChild(node, visit);
        }
    };
    visit(body);
    return returned;
}

export class JavaScriptTypeMapping {
    // Primary cache: Use type signatures (preferring type.id) as cache keys
    // TypeScript assigns stable IDs to all types, so we don't need secondary caches
    private readonly typeCache: Map<string | number, Type> = new Map();
    private readonly methodCache: Map<string, Type.Method> = new Map();
    // By owner, type and name: what a variable is narrowed to is part of its type
    private readonly variableCache = new Map<Type | undefined, Map<Type, Map<string, Type.Variable>>>();
    private readonly importOwners = new Map<string, Type.Class>();

    private readonly regExpSymbol: ts.Symbol | undefined;
    private readonly stringWrapperType: ts.Type | undefined;
    private readonly numberWrapperType: ts.Type | undefined;
    private readonly booleanWrapperType: ts.Type | undefined;
    private readonly symbolWrapperType: ts.Type | undefined;

    // The declarations of function types being populated. An instantiation of one of these is
    // unknown, since `type Rec<T> = (x: T) => Rec<T[]>` instantiates without end and each
    // instantiation has a type id of its own that the type cache cannot match.
    private readonly functionTypesInProgress = new Set<ts.Symbol>();

    // Classes whose bases are being mapped, each with what waits to read them. A namesake base
    // gives its own bases in its place, and has none to give until it is done.
    private readonly heritageInProgress = new Map<Type.Class, (() => void)[]>();

    private readonly referencedImplementations = new WeakMap<ts.SourceFile, Map<ts.VariableDeclaration, ImplementedMember | null>>();

    // Classes left as names because no file that gets bodies declares them, each with the type
    // that would populate it, for {@link completeClass}.
    private readonly shallowClasses = new Map<Type.Class, ts.Type>();

    // Canonical module name cached per specifier literal so repeated lookups don't re-run module resolution.
    private readonly canonicalSpecifiers = new WeakMap<ts.StringLiteralLike, string>();

    private readonly checker: ts.TypeChecker;

    /**
     * @param sourceRoot What a parsed file's module is named relative to.
     * @param sourceIsPackage Whether the source root is itself a package, whose files are named as
     * if it had been parsed on its own, and not after the package that installed them.
     * @param bodiesFor The files whose classes are mapped with their bodies. A class declared in none
     * of them is a {@link Type.ShallowClass}, a name only, as a dependency's types are where another
     * table defines them. Every class gets its body where this is not given.
     * @param resolveModuleSpecifier Resolves a module specifier as written at {@code usage} to its
     * file path, used to canonicalize alternate spellings (such as {@code pkg/headers.js} or
     * {@code pkg/index}) that resolve to the same file as a shorter spelling.
     */
    constructor(
        checker: ts.TypeChecker,
        private readonly sourceRoot?: string,
        private readonly sourceIsPackage: boolean = false,
        private readonly bodiesFor?: (file: ts.SourceFile) => boolean,
        private readonly resolveModuleSpecifier?: (specifier: string, usage: ts.StringLiteralLike) => string | undefined
    ) {
        this.checker = ignoringNullish(checker);
        this.regExpSymbol = checker.resolveName(
            "RegExp",
            undefined,
            ts.SymbolFlags.Type,
            false
        );

        // Resolve global wrapper types for primitives from TypeScript's lib
        const stringSymbol = checker.resolveName("String", undefined, ts.SymbolFlags.Type, false);
        const numberSymbol = checker.resolveName("Number", undefined, ts.SymbolFlags.Type, false);
        const booleanSymbol = checker.resolveName("Boolean", undefined, ts.SymbolFlags.Type, false);
        const symbolSymbol = checker.resolveName("Symbol", undefined, ts.SymbolFlags.Type, false);

        // Store the TypeScript types; conversion to Type happens on-demand
        if (stringSymbol) {
            this.stringWrapperType = checker.getDeclaredTypeOfSymbol(stringSymbol);
        }

        if (numberSymbol) {
            this.numberWrapperType = checker.getDeclaredTypeOfSymbol(numberSymbol);
        }

        if (booleanSymbol) {
            this.booleanWrapperType = checker.getDeclaredTypeOfSymbol(booleanSymbol);
        }

        if (symbolSymbol) {
            this.symbolWrapperType = checker.getDeclaredTypeOfSymbol(symbolSymbol);
        }
    }

    type(node: ts.Node): Type | undefined {
        // For identifiers, check if this references a variable
        // This enables fieldType attribution for variable references
        if (ts.isIdentifier(node)) {
            const variableType = this.variableType(node);
            if (variableType) {
                return variableType;
            }
            // Fall through to regular type checking if not a variable
        }

        // The checker asserts when asked for the type of the `import.defer` in `import.defer(...)`
        if (this.isImportDefer(node)) {
            return undefined;
        }

        // TypeNode needs getTypeFromTypeNode (resolves the annotation itself).
        // Everything else — expressions, declarations, specifiers, bindings, etc. —
        // uses getTypeAtLocation which works for virtually all node kinds.
        let type: ts.Type | undefined;
        if (ts.isTypeNode(node)) {
            type = this.checker.getTypeFromTypeNode(node);
        } else {
            type = this.checker.getTypeAtLocation(node);
        }
        return type && this.getType(type);
    }

    /**
     * Resolve the type of a decorator from the symbol it references, naming it by the decorator's
     * fully qualified name (e.g. `typeorm.Entity`) rather than the generic function type of the
     * decorator factory. Decorators are the JavaScript/TypeScript analogue of Java annotations, so
     * — like {@code J.Annotation} in the Java LST — they are typed as a {@link Type.FullyQualified}
     * with {@code classKind = Annotation}, which lets recipes match them by fully qualified name.
     *
     * @param node the identifier or qualified name naming the decorator (e.g. `Entity` in `@Entity()`)
     */
    annotationType(node: ts.Node): Type.FullyQualified | undefined {
        const symbol = this.checker.getSymbolAtLocation(node);
        if (!symbol) {
            return undefined;
        }
        const fullyQualifiedName = this.getFullyQualifiedNameFromSymbol(symbol);
        if (!fullyQualifiedName || fullyQualifiedName === 'unknown') {
            return undefined;
        }
        return {
            kind: Type.Kind.Class,
            flags: 0,
            classKind: Type.Class.Kind.Annotation,
            fullyQualifiedName,
            typeParameters: [],
            annotations: [],
            interfaces: [],
            members: [],
            methods: [],
            toJSON: typeSignatureToJSON
        } as Type.Class;
    }

    /**
     * Resolve the declared type of a class / interface / enum / class-expression.
     *
     * Using {@code getTypeAtLocation} on these declaration nodes is unsafe: TypeScript returns
     * the type of the declared *value*, not the type itself. For string or numeric enums that
     * ends up being the union of enum literals, which on the JS side resolves to
     * {@link Type.Primitive} (e.g. String for string enums). The Java-side RPC receiver then
     * rejects it with "A class can only be type attributed with a fully qualified type name",
     * because {@code J.ClassDeclaration.type} must be {@link Type.FullyQualified}.
     *
     * Instead, we resolve through the declaration's own symbol. For classes and interfaces we
     * reuse the full type mapping pipeline (so members, methods, supertypes and type parameters
     * are populated). For enums — which have no class-shaped representation in TypeScript — and
     * any residual non-FQ result, we build a minimal class shell whose FQN and {@code classKind}
     * are derived from the declaration itself.
     */
    declarationType(node: ts.ClassDeclaration | ts.ClassExpression | ts.InterfaceDeclaration | ts.EnumDeclaration): Type.FullyQualified | undefined {
        const symbol = (node as { symbol?: ts.Symbol }).symbol
            ?? (node.name ? this.checker.getSymbolAtLocation(node.name) : undefined);
        if (!symbol) {
            return undefined;
        }

        // For classes and interfaces `getDeclaredTypeOfSymbol` yields a class-shaped ts.Type whose
        // symbol we can feed through the normal pipeline. For enums, however, TypeScript returns the
        // union of enum literals — which on the JS side resolves to `Type.Primitive` (e.g. String for
        // string enums) and therefore is NOT `FullyQualified`. The Java side then rejects it with
        // "A class can only be type attributed with a fully qualified type name".
        //
        // Since JavaScript/TypeScript has no separate enum runtime representation, we build the
        // class-shaped type directly from the declaration's own symbol. The `classKind` is derived
        // from the declaration node kind, not the (lossy) resolved type.
        let classKind: Type.Class.Kind;
        if (ts.isEnumDeclaration(node)) {
            classKind = Type.Class.Kind.Enum;
        } else if (ts.isInterfaceDeclaration(node)) {
            classKind = Type.Class.Kind.Interface;
        } else {
            classKind = Type.Class.Kind.Class;
        }

        const fullyQualifiedName = this.getFullyQualifiedNameFromSymbol(symbol);
        const cacheKey = `decl:${classKind}:${fullyQualifiedName}`;
        const cached = this.typeCache.get(cacheKey);
        if (cached && Type.isFullyQualified(cached)) {
            return cached as Type.FullyQualified;
        }

        // For classes and interfaces reuse the existing type-based path so that members, methods,
        // supertypes and type parameters are populated. Enums (and any fallback that produced a
        // non-FQ result) get a minimal class shell with the correct FQN + kind.
        if (!ts.isEnumDeclaration(node)) {
            const declaredType = this.checker.getDeclaredTypeOfSymbol(symbol);
            if (declaredType) {
                const mapped = this.getType(declaredType);
                if (Type.isFullyQualified(mapped)) {
                    this.typeCache.set(cacheKey, mapped);
                    return mapped;
                }
            }
        }

        const classType: Type.Class = {
            kind: Type.Kind.Class,
            flags: 0,
            classKind,
            fullyQualifiedName,
            typeParameters: [],
            annotations: [],
            interfaces: [],
            members: [],
            methods: [],
            toJSON: typeSignatureToJSON
        } as Type.Class;
        this.typeCache.set(cacheKey, classType);
        return classType;
    }

    /**
     * Map an exported symbol (type alias, namespace, function, ...) to its {@link Type} via the
     * symbol's declared or value type. Enumerator-only entry point ({@code exportedTypes}) for
     * exports that are not class/interface/enum declarations; those go through {@link declarationType}.
     */
    exportedType(symbol: ts.Symbol): Type | undefined {
        const target = symbol.flags & ts.SymbolFlags.Alias ? this.checker.getAliasedSymbol(symbol) : symbol;
        let type: ts.Type | undefined;
        if (target.flags & (ts.SymbolFlags.Class | ts.SymbolFlags.Interface | ts.SymbolFlags.Enum | ts.SymbolFlags.TypeAlias | ts.SymbolFlags.ValueModule)) {
            type = this.checker.getDeclaredTypeOfSymbol(target);
        } else if (target.valueDeclaration) {
            type = this.checker.getTypeOfSymbolAtLocation(target, target.valueDeclaration);
        }
        return type ? this.getType(type) : undefined;
    }

    private getType(type: ts.Type): Type {
        type = withoutNullish(type, this.checker);

        // Check for error types first - these indicate type-checking failures
        // and should not be processed further
        if (type.flags & ts.TypeFlags.Any) {
            const intrinsicName = (type as any).intrinsicName;
            if (intrinsicName === 'error') {
                return Type.unknownType;
            }
        }

        // A type alias to an intersection or a plain anonymous object (e.g. kafkajs's
        // `export type Producer = Sender & {...}`, or `export type Consumer = {...}`) loses its name
        // when TypeScript resolves the structure, leaving an unnamed intersection / `<unknown>`.
        // TypeScript still records the originating alias via `aliasSymbol`; use it to attribute the
        // nominal name (e.g. `kafkajs.Producer`) so the type is matchable. Unions keep their
        // structural Union mapping (recipes rely on it), and mapped / instantiated utility types
        // (`Partial<T>`, `Record<K, V>`, ...) are intentionally left untouched.
        if (type.aliasSymbol) {
            let nameableAlias = !!(type.flags & ts.TypeFlags.Intersection);
            if (!nameableAlias && (type.flags & ts.TypeFlags.Object)) {
                const objectFlags = (type as ts.ObjectType).objectFlags;
                nameableAlias = !!(objectFlags & ts.ObjectFlags.Anonymous) &&
                    !(objectFlags & ts.ObjectFlags.Mapped) &&
                    !(objectFlags & ts.ObjectFlags.Instantiated);
            }
            if (nameableAlias) {
                const fullyQualifiedName = this.getFullyQualifiedNameFromSymbol(type.aliasSymbol);
                if (fullyQualifiedName && fullyQualifiedName !== 'unknown') {
                    const aliasSignature = this.getSignature(type);
                    const cached = this.typeCache.get(aliasSignature);
                    if (cached) {
                        return cached;
                    }
                    const aliasType: Type.Class = {
                        kind: Type.Kind.Class,
                        flags: 0,
                        classKind: Type.Class.Kind.Interface,
                        fullyQualifiedName,
                        typeParameters: [],
                        annotations: [],
                        interfaces: [],
                        members: [],
                        methods: [],
                        toJSON: typeSignatureToJSON
                    } as Type.Class;
                    this.typeCache.set(aliasSignature, aliasType);
                    return aliasType;
                }
            }
        }

        // Skip problematic type constructs EARLY - before any caching or recursion
        // These can cause deep recursion and are often computed/structural types
        if (type.flags & ts.TypeFlags.Object) {
            const objectFlags = (type as ts.ObjectType).objectFlags;
            // Always skip mapped types (e.g., { [K in keyof T]: ... })
            // These are structural/computed types that can cause infinite recursion
            if (objectFlags & ts.ObjectFlags.Mapped) {
                return Type.unknownType;
            }
            // Skip instantiated types ONLY if they're not type references
            // Type references like Array<string>, Promise<T> are instantiated but should be mapped
            // Function types, such as a generic method's callback parameter, are mapped too
            // Other instantiated types (like object literals) should return unknown
            if (objectFlags & ts.ObjectFlags.Instantiated) {
                const isTypeReference = objectFlags & ts.ObjectFlags.Reference;
                const isFunctionType = type.getCallSignatures().length > 0 &&
                    !this.functionTypesInProgress.has(type.symbol);
                if (!isTypeReference && !isFunctionType) {
                    return Type.unknownType;
                }
            }
        }
        // Always skip conditional types (T extends U ? X : Y)
        if (type.flags & ts.TypeFlags.Conditional) {
            return Type.unknownType;
        }

        // Check cache using signature (type.id when available)
        const signature = this.getSignature(type);
        const existing = this.typeCache.get(signature);
        if (existing) {
            return existing;
        }

        // TypeScript represents `boolean` as a union of `false | true`, but the union
        // type still has the Boolean flag set. Check this early to return Primitive.Boolean
        // before we process it as a generic union type.
        if (type.flags & ts.TypeFlags.Boolean) {
            this.typeCache.set(signature, Type.Primitive.Boolean);
            return Type.Primitive.Boolean;
        }

        // Get symbol for later use in type detection
        const symbol = type.getSymbol?.();

        // IMPORTANT: Check if this is a type reference to a parameterized type FIRST
        if (type.flags & ts.TypeFlags.Object) {
            const objectType = type as ts.ObjectType;
            const isTypeReference = objectType.objectFlags & ts.ObjectFlags.Reference;

            if (isTypeReference) {
                const typeRef = type as ts.TypeReference;
                const hasTypeArgs = typeRef.typeArguments && typeRef.typeArguments.length > 0;

                if (hasTypeArgs) {
                    // This is a parameterized type reference (e.g., RefObject<HTMLButtonElement>)
                    // Extract the base class type and type arguments to create a Parameterized type

                    // IMPORTANT: Check if the type arguments are actually type parameters (unsubstituted)
                    // This happens when TypeScript expands type aliases but doesn't substitute the type parameters
                    // For example, React.Ref<HTMLButtonElement> expands to RefObject<T> | RefCallback<T> | null
                    // instead of RefObject<HTMLButtonElement> | RefCallback<HTMLButtonElement> | null
                    const hasUnsubstitutedTypeParams = typeRef.typeArguments!.some((arg: any) =>
                        (arg as ts.Type).flags & ts.TypeFlags.TypeParameter
                    );

                    if (!hasUnsubstitutedTypeParams) {
                        // Only create parameterized type if type arguments are actual types, not type parameters

                        if (symbol && (symbol.flags & (ts.SymbolFlags.Class | ts.SymbolFlags.Interface | ts.SymbolFlags.TypeAlias))) {
                            const declaredType = this.checker.getDeclaredTypeOfSymbol(symbol);

                            // Get or create the base class type (this gets cached)
                            const declaredSig = this.getSignature(declaredType);
                            let classType = this.typeCache.get(declaredSig) as Type.Class | undefined;
                            if (!classType) {
                                classType = this.createEmptyClassType(declaredType);
                                this.typeCache.set(declaredSig, classType);
                                this.populateClassType(classType, declaredType);
                            }

                            // Shell-cache: Create parameterized type wrapper with empty typeParameters
                            // BEFORE resolving type arguments, to prevent infinite recursion
                            // when type argument resolution cycles back to this parameterized type
                            const parameterized = {
                                kind: Type.Kind.Parameterized,
                                type: classType,
                                typeParameters: [],
                                fullyQualifiedName: classType.fullyQualifiedName,
                                toJSON: typeSignatureToJSON
                            } as Type.Parameterized;
                            this.typeCache.set(signature, parameterized);

                            // Resolve type arguments (may recursively reference this parameterized type)
                            const typeParameters: Type[] = [];
                            for (const typeArg of typeRef.typeArguments!) {
                                const resolvedArg = this.getType(typeArg as ts.Type);
                                typeParameters.push(resolvedArg);
                            }

                            // Update the shell with resolved type parameters
                            (parameterized as any).typeParameters = typeParameters;

                            return parameterized;
                        }
                    }
                }
            }
        }

        // Check for class/interface/enum types (including arrays)
        // Arrays in JavaScript are objects with methods, so we treat them as class types
        if (symbol) {
            // Check for function symbols
            if (symbol.flags & ts.SymbolFlags.Function) {
                const callSignatures = type.getCallSignatures();
                if (callSignatures.length > 0) {
                    return this.createFunctionType(type, callSignatures[0], signature);
                }
            }

            // Check for function-scoped or block-scoped variables that might be functions
            if (symbol.flags & (ts.SymbolFlags.FunctionScopedVariable | ts.SymbolFlags.BlockScopedVariable)) {
                const callSignatures = type.getCallSignatures();
                if (callSignatures.length > 0) {
                    return this.createFunctionType(type, callSignatures[0], signature);
                }
            }

            if (symbol.flags & ts.SymbolFlags.ValueModule) {
                const classType = this.createEmptyClassType(type);
                this.typeCache.set(signature, classType);
                this.populateClassType(classType, type);
                return classType;
            }
            if (symbol.flags & (ts.SymbolFlags.Class | ts.SymbolFlags.Interface | ts.SymbolFlags.Enum | ts.SymbolFlags.TypeAlias | ts.SymbolFlags.ValueModule)) {
                // Get the declared type from the symbol (analogous to symType = sym.type in Java)
                // This is the base class type without specific type arguments
                const declaredType = this.checker.getDeclaredTypeOfSymbol(symbol);
                const declaredSig = this.getSignature(declaredType);

                let classType = this.typeCache.get(declaredSig) as Type.Class | undefined;

                if (!classType) {
                    // Shell-cache: Create stub, cache it, then populate (prevents cycles)
                    classType = this.createEmptyClassType(declaredType);
                    this.typeCache.set(declaredSig, classType);
                    this.populateClassType(classType, declaredType);
                }

                // Return the base class type (parameterized types are handled at the beginning of getType)
                return classType;
            }

            if (symbol.flags & ts.SymbolFlags.TypeParameter) {
                return this.createGenericTypeVariable(type as ts.TypeParameter, signature);
            }
        }

        // Note on type aliases with type arguments (e.g., React.Ref<HTMLButtonElement>):
        // TypeScript automatically substitutes type parameters when resolving type aliases.
        // For example, React.Ref<T> = RefCallback<T> | RefObject<T> | null
        // When we encounter Ref<HTMLButtonElement>, TypeScript gives us:
        //   RefCallback<HTMLButtonElement> | RefObject<HTMLButtonElement> | null
        // The type parameters are already correctly substituted in the constituent types,
        // so we can just process the resolved type normally (falling through to union handling below).

        // Check for union types (e.g., string | number)
        if (type.flags & ts.TypeFlags.Union) {
            return this.createUnionType(type as ts.UnionType, signature);
        }

        // Check for intersection types (e.g., A & B)
        if (type.flags & ts.TypeFlags.Intersection) {
            const intersectionType = type as ts.IntersectionType;
            return this.createIntersectionType(intersectionType, signature);
        }

        // Check for function types without symbols (anonymous functions, function types)
        const callSignatures = type.getCallSignatures();
        if (callSignatures && callSignatures.length > 0) {
            return this.createFunctionType(type, callSignatures[0], signature);
        }

        // A structural type has no nominal name, so every object literal `{a: 1}` and type
        // literal `{a: number}` shares the synthetic FQN `{}`, with `members` carrying the shape.
        if (type.flags & ts.TypeFlags.Object) {
            const objectFlags = (type as ts.ObjectType).objectFlags;
            if (objectFlags & ts.ObjectFlags.Anonymous) {
                const objectType = this.createEmptyObjectType();
                this.typeCache.set(signature, objectType);
                this.populateClassType(objectType, type);
                return objectType;
            }
        }

        // The `object` keyword: an object of unknown shape.
        if (type.flags & ts.TypeFlags.NonPrimitive) {
            const objectType = this.createEmptyObjectType();
            this.typeCache.set(signature, objectType);
            return objectType;
        }

        // Pre-cache as unknownType before resolving type aliases to prevent infinite
        // recursion when alias resolution cycles back through getType with different type.ids
        this.typeCache.set(signature, Type.unknownType);
        const result = this.createPrimitiveOrUnknownType(type);
        this.typeCache.set(signature, result);
        return result;
    }

    private getSignature(type: ts.Type): string | number {
        // Try to use TypeScript's internal id if available
        // TypeScript assigns stable IDs to all types, including parameterized, union, and intersection types
        if ("id" in type && type.id !== undefined) {
            return type.id as number;
        }

        // Fallback: Generate a string signature based on type characteristics
        const typeString = this.checker.typeToString(type);
        const symbol = type.getSymbol?.();

        if (symbol) {
            const declaration = symbol.valueDeclaration || symbol.declarations?.[0];
            if (declaration) {
                const sourceFile = declaration.getSourceFile();
                const fileName = sourceFile.fileName;
                const pos = declaration.pos;
                // Create unique signature from file + position + type string
                // This ensures types from different modules are distinguished
                return `${fileName}:${pos}:${typeString}`;
            }
        }

        // Last resort: use type string with a prefix to distinguish from numeric IDs
        // This might happen for synthetic types or types without declarations
        return `synthetic:${typeString}`;
    }

    primitiveType(node: ts.Node): Type.Primitive {
        const type = this.type(node);
        if (Type.isClass(type) && type.fullyQualifiedName === 'RegExp') {
            return Type.Primitive.String;
        }
        return Type.isPrimitive(type) ? type : Type.Primitive.None;
    }

    variableType(node: ts.Node): Type.Variable | undefined {
        let symbol: ts.Symbol | undefined;
        let location: ts.Node = node;

        // Get the symbol depending on node type
        if (ts.isVariableDeclaration(node)) {
            symbol = this.checker.getSymbolAtLocation(node.name);
        } else if (ts.isParameter(node)) {
            symbol = this.checker.getSymbolAtLocation(node.name);
        } else if (ts.isIdentifier(node)) {
            // For identifier references (like 'vi' in 'vi.fn()')
            symbol = this.checker.getSymbolAtLocation(node);
        } else if (ts.isPropertyDeclaration(node) || ts.isPropertySignature(node)) {
            symbol = this.checker.getSymbolAtLocation(node.name);
        } else {
            // Not a variable/parameter/property we can handle
            return undefined;
        }

        if (!symbol) {
            return undefined;
        }

        // Get the variable declaration (resolve aliases if needed)
        let actualSymbol = symbol;
        if (symbol.flags & ts.SymbolFlags.Alias) {
            actualSymbol = this.checker.getAliasedSymbol(symbol);
        }

        // Check if this symbol represents a variable, parameter, or property
        // Exclude functions, classes, interfaces, namespaces, type aliases
        const isExcluded = actualSymbol.flags & (
            ts.SymbolFlags.Function |
            ts.SymbolFlags.Class |
            ts.SymbolFlags.Interface |
            ts.SymbolFlags.Enum |
            ts.SymbolFlags.ValueModule |
            ts.SymbolFlags.NamespaceModule |
            ts.SymbolFlags.TypeAlias |
            ts.SymbolFlags.TypeParameter
        );

        if (isExcluded) {
            // Not a variable - it's a type, function, class, namespace, etc.
            return undefined;
        }

        const isVariable = actualSymbol.flags & (
            ts.SymbolFlags.Variable |
            ts.SymbolFlags.Property |
            ts.SymbolFlags.FunctionScopedVariable |
            ts.SymbolFlags.BlockScopedVariable
        );

        if (!isVariable) {
            // Not a variable we recognize
            return undefined;
        }

        // Get the type of the variable
        const variableType = this.checker.getTypeOfSymbolAtLocation(actualSymbol, location);
        const mappedType = this.getType(variableType);

        // Get the owner (declaring type) for the variable
        let ownerType: Type | undefined;

        // Check if the variable is imported
        const binding = this.moduleBinding(symbol.declarations?.[0], node);
        if (symbol.flags & ts.SymbolFlags.Alias || (binding && binding.kind !== 'namespace')) {
            if (binding) {
                ownerType = this.importOwner(binding.module);
            }
        } else {
            // For non-imported variables, check if they belong to a class/interface/namespace
            const parentSymbol = (actualSymbol as any).parent as ts.Symbol | undefined;
            const typeLiteral = this.aliasedTypeLiteral(actualSymbol.valueDeclaration?.parent);
            if (typeLiteral) {
                ownerType = this.getType(typeLiteral);
            } else if (parentSymbol) {
                const parentType = this.checker.getDeclaredTypeOfSymbol(parentSymbol);
                if (parentType) {
                    ownerType = this.getType(parentType);

                    // If the parent is a namespace, try to find the module it came from
                    // This handles cases like React.forwardRef where the namespace is React
                    // but the module is "react"
                    if (parentSymbol.flags & ts.SymbolFlags.ValueModule ||
                        parentSymbol.flags & ts.SymbolFlags.NamespaceModule) {
                        // Check if this namespace was imported
                        const parentDeclarations = parentSymbol.declarations;
                        if (parentDeclarations && parentDeclarations.length > 0) {
                            const firstDecl = parentDeclarations[0];
                            const sourceFile = firstDecl.getSourceFile();
                            // If it's from node_modules or a .d.ts file, try to extract the module name
                            if (sourceFile.isDeclarationFile) {
                                const fileName = sourceFile.fileName;
                                const moduleName = this.extractModuleNameFromPath(fileName);
                                if (moduleName) {
                                    // Store the module as the owningClass for now
                                    // (This is a bit of a hack, but works with the current type system)
                                    if (Type.isClass(ownerType)) {
                                        (ownerType as any).owningClass = {
                                            kind: Type.Kind.Class,
                                            flags: 0,
                                            classKind: Type.Class.Kind.Interface,
                                            fullyQualifiedName: moduleName,
                                            typeParameters: [],
                                            annotations: [],
                                            interfaces: [],
                                            members: [],
                                            methods: [],
                                            toJSON: typeSignatureToJSON
                                        } as Type.Class;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // An export read as `os.EOL` has the owner `import {EOL} from 'os'` gives it, unless a class or namespace declares it
        if (!Type.isFullyQualified(ownerType)) {
            const module = this.moduleReadThrough(node);
            ownerType = module ? this.importOwner(module) : ownerType;
        }

        const name = (symbol.flags & ts.SymbolFlags.Alias && actualSymbol.declarations?.length ? undefined : binding?.exportName) ??
            escapeLoneSurrogates(actualSymbol.getName());
        let byType = this.variableCache.get(ownerType);
        if (!byType) {
            this.variableCache.set(ownerType, byType = new Map());
        }
        let byName = byType.get(mappedType);
        if (!byName) {
            byType.set(mappedType, byName = new Map());
        }
        let variable = byName.get(name);
        if (!variable) {
            byName.set(name, variable = {
                kind: Type.Kind.Variable,
                flags: 0,
                name,
                owner: ownerType,
                type: mappedType,
                annotations: [],
                toJSON: typeSignatureToJSON
            } as Type.Variable);
        }
        return variable;
    }

    /**
     * The module a `require('m')` call or an `await import('m')` loads, or undefined for anything else.
     *
     * `require` is declared to return `any`, so the checker carries no module type through it and
     * the specifier in the call is the only thing identifying the module.
     */
    private loadedModule(node: ts.Expression): string | undefined {
        node = this.unparenthesized(node);
        if (ts.isAwaitExpression(node)) {
            const call = this.unparenthesized(node.expression);
            return ts.isCallExpression(call) &&
                (call.expression.kind === ts.SyntaxKind.ImportKeyword || this.isImportDefer(call.expression)) ?
                this.moduleSpecifierArgument(call) : undefined;
        }
        return ts.isCallExpression(node) && ts.isIdentifier(node.expression) && node.expression.text === 'require' ?
            this.moduleSpecifierArgument(node) : undefined;
    }

    /**
     * TypeScript tells an intrinsic element (`<div>`, `<my-el>`, `<svg:rect>`) from a component by the tag's spelling,
     * and a tag holding a string, as `const Tag = 'h1'; <Tag/>`, renders an intrinsic element too.
     */
    private isJsxComponent(node: ts.Node): node is ts.JsxOpeningLikeElement {
        if (!ts.isJsxOpeningLikeElement(node) || ts.isJsxNamespacedName(node.tagName)) {
            return false;
        }
        const tagName = node.tagName;
        if (ts.isIdentifier(tagName) && (/^[a-z]/.test(tagName.text) || tagName.text.includes('-'))) {
            return false;
        }
        const tagType = this.checker.getTypeAtLocation(tagName);
        return !(tagType.isUnion() ? tagType.types : [tagType]).some(t => t.flags & ts.TypeFlags.StringLike);
    }

    private isImportDefer(node: ts.Node): boolean {
        return ts.isMetaProperty(node) && node.keywordToken === ts.SyntaxKind.ImportKeyword && node.name.text === 'defer';
    }

    private unparenthesized(node: ts.Expression): ts.Expression {
        while (ts.isParenthesizedExpression(node)) {
            node = node.expression;
        }
        return node;
    }

    private moduleSpecifierArgument(call: ts.CallExpression): string | undefined {
        const argument = call.arguments[0];
        return argument && ts.isStringLiteralLike(argument) ? this.canonicalModuleName(argument) : undefined;
    }

    /**
     * The canonical name for the module imported by {@code specifier}. Drops a redundant JS/TS
     * extension or trailing {@code /index} on a package subpath when the shorter spelling resolves
     * to the same file, so imports under different spellings share one declaring type.
     */
    private canonicalModuleName(specifier: ts.StringLiteralLike): string {
        const cached = this.canonicalSpecifiers.get(specifier);
        if (cached !== undefined) {
            return cached;
        }
        const normalized = moduleName(specifier.text);
        let canonical = normalized;
        if (this.resolveModuleSpecifier && hasPackageSubpath(normalized)) {
            const candidates = shorterModuleSpecifiers(normalized);
            if (candidates.length > 0) {
                const resolved = this.resolveModuleSpecifier(specifier.text, specifier);
                if (resolved) {
                    const normalizedResolved = path.normalize(resolved);
                    for (const candidate of candidates) {
                        const candidateResolved = this.resolveModuleSpecifier(candidate, specifier);
                        if (candidateResolved && path.normalize(candidateResolved) === normalizedResolved) {
                            canonical = candidate;
                            break;
                        }
                    }
                }
            }
        }
        this.canonicalSpecifiers.set(specifier, canonical);
        return canonical;
    }

    /**
     * How an expression is bound to a module: a `require()` or `await import()` result itself, or an
     * identifier bound as {@link moduleBinding} describes.
     */
    private bindingOf(node: ts.Expression): ModuleBinding | undefined {
        const loaded = this.loadedModule(node);
        if (loaded) {
            return {module: loaded, kind: 'namespace'};
        }
        return ts.isIdentifier(node) ?
            this.moduleBinding(this.checker.getSymbolAtLocation(node)?.declarations?.[0], node) : undefined;
    }

    /** The module an expression evaluates to where it binds a whole module rather than one of its exports. */
    private moduleOfExpression(node: ts.Expression): string | undefined {
        const binding = this.bindingOf(node);
        return binding && binding.kind !== 'named' ? binding.module : undefined;
    }

    /**
     * How a declaration binds a module: an `import` declaration, `import x = require('m')`, or a
     * variable initialised with a `require('m')` or `await import('m')` result, whole or one member of
     * it, as in `const {x} = require('m')`, `const {x: y} = require('m')` or `const y = require('m').x`.
     *
     * Read from the syntax, since `require` returns `any` in a TypeScript file and an import of a
     * package without type declarations resolves to nothing the checker can describe. A variable binds
     * the module whether it is declared `const`, `let` or `var`, as TypeScript's own binder treats a
     * `require` in a JavaScript file, so attribution follows the initializer. It does so only where
     * `location` is in the variable's own file, since another file reading an exported variable reads a
     * member of the module that declares it. A nested destructuring pattern or a rest element binds
     * no export.
     */
    private moduleBinding(declaration: ts.Node | undefined, location: ts.Node): ModuleBinding | undefined {
        if (!declaration) {
            return undefined;
        }
        if (ts.isImportSpecifier(declaration) || ts.isImportClause(declaration) || ts.isNamespaceImport(declaration)) {
            const clause = ts.isImportClause(declaration) ? declaration :
                ts.isNamespaceImport(declaration) ? declaration.parent : declaration.parent.parent;
            const specifier = clause.parent.moduleSpecifier;
            if (!ts.isStringLiteral(specifier)) {
                return undefined;
            }
            const module = this.canonicalModuleName(specifier);
            if (ts.isNamespaceImport(declaration)) {
                return {module, kind: 'namespace'};
            }
            return ts.isImportClause(declaration) ? {module, kind: 'default'} :
                this.memberBinding(module, declaration.propertyName ?? declaration.name);
        }
        if (ts.isImportEqualsDeclaration(declaration)) {
            const reference = declaration.moduleReference;
            return ts.isExternalModuleReference(reference) && ts.isStringLiteral(reference.expression) ?
                {module: this.canonicalModuleName(reference.expression), kind: 'namespace'} : undefined;
        }
        if (declaration.getSourceFile() !== location.getSourceFile()) {
            return undefined;
        }
        if (ts.isVariableDeclaration(declaration) && declaration.initializer) {
            const initializer = this.unparenthesized(declaration.initializer);
            const whole = this.loadedModule(initializer);
            if (whole) {
                return {module: whole, kind: 'namespace'};
            }
            if (!ts.isPropertyAccessExpression(initializer) && !ts.isElementAccessExpression(initializer)) {
                return undefined;
            }
            const member = ts.isPropertyAccessExpression(initializer) ? initializer.name :
                ts.isStringLiteralLike(initializer.argumentExpression) ? initializer.argumentExpression : undefined;
            const module = member && this.loadedModule(initializer.expression);
            return member && module ? this.memberBinding(module, member) : undefined;
        }
        if (ts.isBindingElement(declaration) && !declaration.dotDotDotToken &&
            ts.isObjectBindingPattern(declaration.parent) && ts.isVariableDeclaration(declaration.parent.parent) &&
            declaration.parent.parent.initializer) {
            const module = this.loadedModule(declaration.parent.parent.initializer);
            return module ? this.memberBinding(module, declaration.propertyName ?? declaration.name) : undefined;
        }
        return undefined;
    }

    /** The module `os` binds in `os.EOL`, given the node of `EOL`, where `os` binds a whole module. */
    private moduleReadThrough(node: ts.Node): string | undefined {
        if (!ts.isIdentifier(node) || !ts.isPropertyAccessExpression(node.parent) || node.parent.name !== node) {
            return undefined;
        }
        const receiver = this.bindingOf(node.parent.expression);
        return receiver?.kind === 'namespace' ? receiver.module : undefined;
    }

    private importOwner(module: string): Type.Class {
        let owner = this.importOwners.get(module);
        if (!owner) {
            this.importOwners.set(module, owner = {
                kind: Type.Kind.Class,
                flags: 0,
                classKind: Type.Class.Kind.Interface,
                fullyQualifiedName: module,
                typeParameters: [],
                annotations: [],
                interfaces: [],
                members: [],
                methods: [],
                toJSON: typeSignatureToJSON
            } as Type.Class);
        }
        return owner;
    }

    /** A binding of the export `name` names, where that is a static name. `default` names the default export. */
    private memberBinding(module: string, name: ts.Node): ModuleBinding | undefined {
        if (!ts.isIdentifier(name) && !ts.isStringLiteralLike(name)) {
            return undefined;
        }
        return {module, kind: name.text === 'default' ? 'default' : 'named', exportName: name.text};
    }

    /**
     * A parsed file's module, named after its path relative to the source root without its extension,
     * as TypeScript names the module of an export. A function declared in the file is declared on it.
     */
    private sourceModuleType(sourceFile: ts.SourceFile): Type.FullyQualified {
        return moduleClass(this.sourceModuleName(sourceFile));
    }

    private sourceModuleName(sourceFile: ts.SourceFile): string {
        const fileName = sourceFile.fileName;
        return moduleOfFile(this.sourceRoot && path.isAbsolute(fileName) ? path.relative(this.sourceRoot, fileName) : fileName);
    }

    /** Whether a declaration is in a parsed source file, which a `.d.ts` file or an installed package is not. */
    private isParsedSource(declaration: ts.Node): boolean {
        const sourceFile = declaration.getSourceFile() as ts.SourceFile | undefined;
        return !!sourceFile && !sourceFile.isDeclarationFile && !this.isInstalled(sourceFile.fileName);
    }

    /**
     * What a call into a parsed source file calls, as that file's declaration names it: the function
     * the callee is declared as, or the top-level variable holding it, as `const f = () => …` or
     * `const ky = createInstance()` does, where the signature it calls is declared in parsed source too.
     * A local variable holding a function names it on its file, as a nested function declaration is.
     * One destructured from an object, as in `const {setState} = createStore()`, calls the member it is
     * destructured from, as `store.setState()` does, where a named type in parsed source declares it.
     * A callee bound to a module, by an import or a `require`, calls the declaration its signature
     * resolves to, which may be one a re-export such as `module.exports = require('./lib/express')` leads to.
     */
    private parsedCallee(symbol: ts.Symbol | undefined, signature: ts.Signature, boundToModule: boolean):
        {declaringType: Type.FullyQualified, name: string, isStatic?: boolean} | undefined {
        const target = signature.getDeclaration();
        if (!target || !this.isParsedSource(target)) {
            return undefined;
        }
        const declaration = symbol?.valueDeclaration;
        if (declaration && this.isParsedSource(declaration)) {
            if (ts.isFunctionDeclaration(declaration)) {
                return {declaringType: this.functionOwner(declaration), name: this.functionDeclarationName(declaration)};
            }
            if (this.isTopLevelVariable(declaration) && !this.moduleBinding(declaration, declaration)) {
                return {declaringType: this.sourceModuleType(declaration.getSourceFile()), name: declaration.name.text, isStatic: true};
            }
            const destructured = ts.isBindingElement(declaration) ? this.destructuredMember(declaration) : undefined;
            if (destructured) {
                return {declaringType: destructured.owner, name: destructured.name};
            }
            const fn = ts.isVariableDeclaration(declaration) && declaration.initializer ?
                this.heldFunction(declaration.initializer) : undefined;
            if (fn && ts.isVariableDeclaration(declaration) && ts.isIdentifier(declaration.name)) {
                const local = this.implementedMember(fn);
                return local ?
                    {declaringType: local.owner, name: local.name} :
                    {declaringType: this.sourceModuleType(declaration.getSourceFile()), name: declaration.name.text};
            }
        }
        if (!boundToModule) {
            return undefined;
        }
        if (ts.isFunctionDeclaration(target)) {
            return {declaringType: this.functionOwner(target), name: this.functionDeclarationName(target)};
        }
        const identity = (ts.isArrowFunction(target) || ts.isFunctionExpression(target)) ? this.functionIdentity(target) : undefined;
        return identity && {declaringType: identity.owner, name: identity.name};
    }

    private castTarget(fn: ts.ArrowFunction | ts.FunctionExpression): ts.Node {
        let node: ts.Node = fn;
        while (this.isCast(node.parent)) {
            node = node.parent;
        }
        return node;
    }

    private isCast(node: ts.Node): node is ts.ParenthesizedExpression | ts.AsExpression | ts.SatisfiesExpression | ts.TypeAssertion {
        return ts.isParenthesizedExpression(node) || ts.isAsExpression(node) ||
            ts.isSatisfiesExpression(node) || ts.isTypeAssertionExpression(node);
    }

    private isTopLevelVariable(declaration: ts.Node): declaration is ts.VariableDeclaration & {name: ts.Identifier} {
        return ts.isVariableDeclaration(declaration) && ts.isIdentifier(declaration.name) &&
            ts.isVariableStatement(declaration.parent.parent) && ts.isSourceFile(declaration.parent.parent.parent);
    }

    /**
     * What declares a function expression or arrow function: the member of a named type it implements,
     * where no module binding names it, or else its file, under its own name, or else the one a top-level
     * `const f = …`, an `exports.f = …` assignment, the property it is assigned to or the local
     * variable it initializes gives it.
     */
    private functionIdentity(fn: ts.ArrowFunction | ts.FunctionExpression): ImplementedMember | undefined {
        const bound = this.moduleBindingName(fn);
        const implemented = bound === undefined ? this.implementedMember(fn) : undefined;
        if (implemented) {
            return implemented;
        }
        const name = fn.name?.text ?? bound ?? this.memberFunctionName(fn) ?? this.localBindingName(fn);
        return name === undefined ? undefined : {owner: this.sourceModuleType(fn.getSourceFile()), name};
    }

    private localBindingName(fn: ts.ArrowFunction | ts.FunctionExpression): string | undefined {
        const node = this.castTarget(fn);
        const parent = node.parent;
        return ts.isVariableDeclaration(parent) && parent.initializer === node && ts.isIdentifier(parent.name) ?
            parent.name.text : undefined;
    }

    /**
     * The member of a named type declared in parsed source that a function implements, which is
     * where a call through that type is declared, as in Java a call is declared on the interface it is
     * made through. That is the member of an object literal's contextual type, as in
     * `const api: Store = {setState() {}}`, or of the receiver a function is assigned to a property of,
     * as in `inst.create = () => …`. A local variable holding a function implements the member its
     * annotation indexes, as in `const setState: Store['setState'] = …`, or the one an object literal
     * holding it as a property implements, as `{setState}` does.
     */
    private implementedMember(fn: ts.ArrowFunction | ts.FunctionExpression | ts.MethodDeclaration): ImplementedMember | undefined {
        if (!this.isParsedSource(fn)) {
            return undefined;
        }
        if (ts.isMethodDeclaration(fn)) {
            return ts.isObjectLiteralExpression(fn.parent) ? this.memberOfContextualType(fn.parent, fn.name) : undefined;
        }
        const node = this.castTarget(fn);
        const parent = node.parent;
        if (ts.isPropertyAssignment(parent) && parent.initializer === node) {
            return this.memberOfContextualType(parent.parent, parent.name);
        }
        if (ts.isBinaryExpression(parent) && parent.right === node) {
            return this.assignedMember(parent);
        }
        if (ts.isVariableDeclaration(parent) && parent.initializer === node && ts.isIdentifier(parent.name) &&
            !this.isTopLevelVariable(parent)) {
            return this.indexedMember(parent.type) ?? this.referencedImplementation(parent);
        }
        return undefined;
    }

    private assignedMember(assignment: ts.BinaryExpression): ImplementedMember | undefined {
        const target = assignment.left;
        if (assignment.operatorToken.kind !== ts.SyntaxKind.EqualsToken ||
            !(ts.isPropertyAccessExpression(target) || ts.isElementAccessExpression(target)) ||
            this.isPrototype(target.expression)) {
            return undefined;
        }
        const name = ts.isPropertyAccessExpression(target) ? target.name :
            ts.isStringLiteralLike(target.argumentExpression) ? target.argumentExpression : undefined;
        return name && this.receiverTypes(target.expression)
            .map(type => this.memberOf(type, name.text))
            .find(member => member !== undefined);
    }

    private destructuredMember(element: ts.BindingElement): ImplementedMember | undefined {
        const name = element.propertyName ?? element.name;
        if (!ts.isObjectBindingPattern(element.parent) || element.dotDotDotToken ||
            !(ts.isIdentifier(name) || ts.isStringLiteralLike(name))) {
            return undefined;
        }
        return this.memberOf(this.checker.getTypeAtLocation(element.parent), name.text);
    }

    private memberOfContextualType(literal: ts.ObjectLiteralExpression, name: ts.PropertyName): ImplementedMember | undefined {
        if (!ts.isIdentifier(name) && !ts.isStringLiteralLike(name) && !ts.isNumericLiteral(name)) {
            return undefined;
        }
        const type = this.checker.getContextualType(literal);
        return type && this.memberOf(type, name.text);
    }

    /**
     * The types a receiver may be written through: its own, or where that is `any`, as with
     * `const ky: Partial<KyInstance> & any`, each part of the intersection its declaration is annotated with.
     */
    private receiverTypes(receiver: ts.Expression): ts.Type[] {
        const type = this.checker.getTypeAtLocation(receiver);
        if (!(type.flags & ts.TypeFlags.Any)) {
            return [type];
        }
        const declaration = ts.isIdentifier(receiver) ? this.checker.getSymbolAtLocation(receiver)?.valueDeclaration : undefined;
        const annotation = declaration && (ts.isVariableDeclaration(declaration) || ts.isParameter(declaration)) ? declaration.type : undefined;
        const parts = annotation && ts.isIntersectionTypeNode(annotation) ? annotation.types : [];
        return parts.map(part => this.checker.getTypeFromTypeNode(part));
    }

    /** The member an indexed access type with a literal index names, as `Store['setState']` names `setState` of `Store`. */
    private indexedMember(annotation: ts.TypeNode | undefined): ImplementedMember | undefined {
        if (!annotation || !ts.isIndexedAccessTypeNode(annotation) || !ts.isLiteralTypeNode(annotation.indexType) ||
            !ts.isStringLiteral(annotation.indexType.literal)) {
            return undefined;
        }
        return this.memberOf(this.checker.getTypeFromTypeNode(annotation.objectType), annotation.indexType.literal.text);
    }

    private memberOf(type: ts.Type, name: string): ImplementedMember | undefined {
        if (type.flags & (ts.TypeFlags.Any | ts.TypeFlags.Unknown)) {
            return undefined;
        }
        const member = this.checker.getPropertyOfType(this.checker.getApparentType(this.checker.getNonNullableType(type)), name);
        if (!member?.declarations?.length || !member.declarations.every(declaration => this.isParsedSource(declaration))) {
            return undefined;
        }
        const owner = this.declaringClassOf(member);
        return owner && {owner, name: escapeLoneSurrogates(name)};
    }

    /**
     * The member a local variable holding a function implements, where an object literal in its file
     * holds it as a property, as `{setState}` or `{setState: set}` does, and that literal's contextual
     * type has that member, or where it is assigned to such a member, as in `inst.setState = set`.
     * A variable held as members of different types implements none.
     */
    private referencedImplementation(variable: ts.VariableDeclaration): ImplementedMember | undefined {
        const sourceFile = variable.getSourceFile();
        let implementations = this.referencedImplementations.get(sourceFile);
        if (!implementations) {
            implementations = new Map();
            this.referencedImplementations.set(sourceFile, implementations);
            const found = implementations;
            const hold = (symbol: ts.Symbol | undefined, member: () => ImplementedMember | undefined): void => {
                const declaration = symbol?.valueDeclaration;
                if (!declaration || !ts.isVariableDeclaration(declaration) || declaration.getSourceFile() !== sourceFile ||
                    !declaration.initializer || !this.heldFunction(declaration.initializer) || found.get(declaration) === null) {
                    return;
                }
                const implemented = member();
                if (implemented) {
                    const previous = found.get(declaration);
                    found.set(declaration, !previous || this.sameMember(previous, implemented) ? implemented : null);
                }
            };
            const visit = (node: ts.Node): void => {
                if (ts.isShorthandPropertyAssignment(node)) {
                    hold(this.checker.getShorthandAssignmentValueSymbol(node), () => this.memberOfContextualType(node.parent, node.name));
                } else if (ts.isPropertyAssignment(node) && ts.isIdentifier(node.initializer)) {
                    hold(this.checker.getSymbolAtLocation(node.initializer), () => this.memberOfContextualType(node.parent, node.name));
                } else if (ts.isBinaryExpression(node) && node.operatorToken.kind === ts.SyntaxKind.EqualsToken &&
                    ts.isIdentifier(node.right) && !ts.isIdentifier(node.left)) {
                    hold(this.checker.getSymbolAtLocation(node.right), () => this.assignedMember(node));
                }
                ts.forEachChild(node, visit);
            };
            visit(sourceFile);
        }
        return implementations.get(variable) ?? undefined;
    }

    /** The function an initializer is, also through a cast, as in `(() => …) as F`. */
    private heldFunction(initializer: ts.Expression): ts.ArrowFunction | ts.FunctionExpression | undefined {
        let node = initializer;
        while (this.isCast(node)) {
            node = node.expression;
        }
        return ts.isArrowFunction(node) || ts.isFunctionExpression(node) ? node : undefined;
    }

    private sameMember(a: ImplementedMember, b: ImplementedMember): boolean {
        return a.name === b.name && this.sameType(a.owner, b.owner);
    }

    /** Only a default export, as in `export default function () {}`, declares a function without a name. */
    private functionDeclarationName(declaration: ts.FunctionDeclaration): string {
        return declaration.name?.text ?? '<default>';
    }

    /**
     * The name a top-level `const f = …` or an `exports.f = …` assignment gives the function it holds,
     * also through a cast, as in `const f = (() => …) as F`. One a module exports as its default, by
     * `export default`, `export =` or `module.exports =`, is named `<default>`, as a call of the module is.
     */
    private moduleBindingName(fn: ts.ArrowFunction | ts.FunctionExpression): string | undefined {
        const node = this.castTarget(fn);
        const parent = node.parent;
        if (this.isTopLevelVariable(parent) && parent.initializer === node) {
            return parent.name.text;
        }
        if (ts.isExportAssignment(parent)) {
            return '<default>';
        }
        if (!ts.isBinaryExpression(parent) || parent.right !== node ||
            parent.operatorToken.kind !== ts.SyntaxKind.EqualsToken || !ts.isPropertyAccessExpression(parent.left)) {
            return undefined;
        }
        if (this.isModuleExports(parent.left)) {
            return '<default>';
        }
        return this.isExportsObject(parent.left.expression) ? parent.left.name.text : undefined;
    }

    private isExportsObject(node: ts.Expression): boolean {
        return ts.isIdentifier(node) ? node.text === 'exports' : this.isModuleExports(node);
    }

    private isModuleExports(node: ts.Expression): boolean {
        return ts.isPropertyAccessExpression(node) && ts.isIdentifier(node.expression) &&
            node.expression.text === 'module' && node.name.text === 'exports';
    }

    /**
     * A function that an object of no class holds as a member, in a parsed source file: a function
     * expression or arrow assigned to a property, as in `app.use = function () {}` or
     * `{use: function () {}}`, or a method of an object literal. It is declared on its file, as a
     * function declaration is, under the member's name, unless it implements a member of a named type.
     */
    private parsedMemberFunction(declaration: ts.Declaration | undefined): ImplementedMember | undefined {
        if (!declaration || !this.isParsedSource(declaration)) {
            return undefined;
        }
        if (ts.isFunctionDeclaration(declaration)) {
            return {owner: this.functionOwner(declaration), name: escapeLoneSurrogates(this.functionDeclarationName(declaration))};
        }
        if (ts.isFunctionExpression(declaration) || ts.isArrowFunction(declaration)) {
            const identity = this.functionIdentity(declaration);
            return identity && {owner: identity.owner, name: escapeLoneSurrogates(identity.name)};
        }
        if (!ts.isMethodDeclaration(declaration) || !ts.isObjectLiteralExpression(declaration.parent)) {
            return undefined;
        }
        const implemented = this.implementedMember(declaration);
        if (implemented) {
            return implemented;
        }
        const name = this.checker.getSymbolAtLocation(declaration.name)?.getName();
        return name === undefined ? undefined : {
            owner: this.sourceModuleType(declaration.getSourceFile()),
            name: escapeLoneSurrogates(name)
        };
    }

    private memberFunctionName(fn: ts.FunctionExpression | ts.ArrowFunction): string | undefined {
        const node = this.castTarget(fn);
        const parent = node.parent;
        if (ts.isPropertyAssignment(parent) && parent.initializer === node) {
            return ts.isIdentifier(parent.name) || ts.isStringLiteralLike(parent.name) || ts.isNumericLiteral(parent.name) ?
                parent.name.text : undefined;
        }
        if (ts.isBinaryExpression(parent) && parent.right === node && parent.operatorToken.kind === ts.SyntaxKind.EqualsToken &&
            (ts.isPropertyAccessExpression(parent.left) || ts.isElementAccessExpression(parent.left)) &&
            !this.isPrototype(parent.left.expression) &&
            this.isAnonymousReceiver(this.checker.getTypeAtLocation(parent.left.expression))) {
            const target = parent.left;
            if (ts.isPropertyAccessExpression(target)) {
                return target.name.text;
            }
            if (ts.isElementAccessExpression(target) && ts.isStringLiteralLike(target.argumentExpression)) {
                return target.argumentExpression.text;
            }
        }
        return undefined;
    }

    private isPrototype(node: ts.Expression): boolean {
        return ts.isPropertyAccessExpression(node) && node.name.text === 'prototype';
    }

    private isAnonymousReceiver(type: ts.Type): boolean {
        return !((type.getSymbol()?.flags ?? 0) & (ts.SymbolFlags.Class | ts.SymbolFlags.Interface | ts.SymbolFlags.Enum));
    }

    /** The namespace whose body holds a declaration, as `namespace moment` holds `function utc`. */
    private enclosingNamespace(declaration: ts.Node | undefined): ts.Symbol | undefined {
        const body = declaration?.parent;
        return body && ts.isModuleBlock(body) && ts.isIdentifier(body.parent.name) ?
            this.checker.getSymbolAtLocation(body.parent.name) : undefined;
    }

    /**
     * A namespace is named as written, without the `declare module` that holds it. One in a parsed
     * module is qualified by that module, as its other top-level declarations are.
     */
    private namespaceName(namespace: ts.Symbol): string {
        const name = this.checker.getFullyQualifiedName(namespace).replace(/^".*"\./, '');
        const file = namespace.declarations?.[0]?.getSourceFile();
        return file && !file.isDeclarationFile && ts.isExternalModule(file) ?
            `${this.sourceModuleName(file)}.${name}` : name;
    }

    private functionOwner(declaration: ts.FunctionDeclaration): Type.FullyQualified {
        const namespace = this.enclosingNamespace(declaration);
        return namespace ?
            moduleClass(this.namespaceName(namespace)) :
            this.sourceModuleType(declaration.getSourceFile());
    }

    /** A function declared at the top level of a module or namespace is static, as is a class's static method. */
    private isStatic(signature: ts.Signature): boolean {
        const declaration = signature.getDeclaration();
        if (!declaration) {
            return false;
        }
        if (ts.isFunctionDeclaration(declaration)) {
            return ts.isSourceFile(declaration.parent) || ts.isModuleBlock(declaration.parent);
        }
        if (ts.isArrowFunction(declaration) || ts.isFunctionExpression(declaration)) {
            return this.moduleBindingName(declaration) !== undefined;
        }
        return (ts.isMethodDeclaration(declaration) || ts.isAccessor(declaration)) &&
            !!(ts.getCombinedModifierFlags(declaration) & ts.ModifierFlags.Static);
    }

    /**
     * Extract the npm module name from a file path.
     * Handles various package manager layouts:
     * - Standard: /path/node_modules/react/index.d.ts -> react
     * - Scoped: /path/node_modules/@types/react/index.d.ts -> react
     * - Scoped with __ encoding: /path/node_modules/@types/testing-library__react/index.d.ts -> @testing-library/react
     * - Nested node_modules: /path/node_modules/pkg/node_modules/dep/index.d.ts -> dep
     * - pnpm: /path/node_modules/.pnpm/react@18.2.0/node_modules/react/index.d.ts -> react
     *
     * @returns The module name, or undefined if not from node_modules
     */
    private extractModuleNameFromPath(fileName: string): string | undefined {
        if (!this.isInstalled(fileName)) {
            return undefined;
        }

        // Find the last occurrence of node_modules/ to handle nested dependencies
        // This also correctly handles pnpm's .pnpm structure
        const lastNodeModulesIndex = fileName.lastIndexOf('node_modules/');
        const afterNodeModules = fileName.substring(lastNodeModulesIndex + 'node_modules/'.length);

        // Skip pnpm's .pnpm directory - it contains versioned package paths
        // In pnpm, the actual package is in: .pnpm/pkg@version/node_modules/pkg
        // So we already handled this by using lastIndexOf above
        if (afterNodeModules.split('/')[0] === '.pnpm') {
            return undefined;
        }

        return packageNameOf(afterNodeModules);
    }


    /**
     * Helper to create a Type.Method object from common parameters
     */
    private createMethodType(
        signature: ts.Signature,
        node: ts.MethodSignature | ts.FunctionDeclaration | ts.MethodDeclaration | ts.AccessorDeclaration | ts.ConstructorDeclaration | ts.FunctionExpression | ts.ArrowFunction | ts.CallExpression | ts.NewExpression | ts.JsxOpeningLikeElement,
        declaringType: Type.FullyQualified,
        name: string,
        declaredFormalTypeNames: string[] = [],
        isStatic: boolean = this.isStatic(signature)
    ): Type.Method {
        // A JavaScript function that reads `arguments` has a rest parameter the checker makes up. Reading its type
        // before the checker has assigned the contextual one makes that assignment fail an assertion.
        const declaration = signature.getDeclaration();
        if (declaration && ts.isFunctionExpression(declaration) && signature.getParameters().some(p => !p.valueDeclaration)) {
            this.checker.getTypeAtLocation(declaration);
        }

        // Create composite cache key: declaring type + method name + signature
        // This prevents cache collisions when methods with identical signatures have different names
        // (e.g., util.isString(): any vs util.isArray(): any)
        const declaringTypeSig = Type.signature(declaringType);
        const signatureStr = this.checker.signatureToString(signature);
        const cacheKey = `${isStatic ? 'static ' : ''}${declaringTypeSig}#${name}${signatureStr}`;
        const cached = this.methodCache.get(cacheKey);
        if (cached) {
            return cached;
        }

        const returnType = this.returnType(signature);
        const parameters = signature.getParameters();
        const parameterTypes: Type[] = [];
        const parameterNames: string[] = [];

        for (const param of parameters) {
            parameterNames.push(param.getName());
            const paramType = this.checker.getTypeOfSymbolAtLocation(param, node);
            parameterTypes.push(this.getType(paramType));
        }

        // Create the Type.Method object
        const method = {
            kind: Type.Kind.Method,
            flags: isStatic ? Type.Flag.Static : 0,
            declaringType: declaringType,
            name: name,
            returnType: this.getType(returnType),
            parameterNames: parameterNames,
            parameterTypes: parameterTypes,
            thrownExceptions: [], // JavaScript doesn't have checked exceptions
            annotations: [],
            defaultValue: undefined,
            declaredFormalTypeNames: declaredFormalTypeNames,
            toJSON: typeSignatureToJSON
        } as Type.Method;

        this.methodCache.set(cacheKey, method);
        return method;
    }

    /**
     * What a signature returns. A function that states no return type and returns `a && b` returns the type of `b`,
     * as the expression has. An instantiation of a generic one, and one that is async or a generator, keep the type the checker infers.
     */
    private returnType(signature: ts.Signature): ts.Type {
        const inferred = signature.getReturnType();
        const declaration = signature.getDeclaration() as ts.SignatureDeclaration | undefined;
        if (!declaration || !ts.isFunctionLike(declaration) || !('body' in declaration) || !declaration.body ||
            declaration.type || ts.getJSDocReturnType(declaration) || (declaration as ts.FunctionLikeDeclaration).asteriskToken ||
            ts.getCombinedModifierFlags(declaration) & ts.ModifierFlags.Async ||
            this.checker.getSignatureFromDeclaration(declaration)?.getReturnType() !== inferred) {
            return inferred;
        }
        const returned = returnedExpressions(declaration.body as ts.ConciseBody);
        if (!returned.some(expression => rightOfAnd(expression) !== expression)) {
            return inferred;
        }
        const types = returned.map(expression => this.checker.getBaseTypeOfLiteralType(this.checker.getTypeAtLocation(expression)));
        return (this.checker as any).getUnionType(types);
    }

    // A method is declared by one class, which an object literal that spreads a union, for one, is not.
    private declaringType(type: ts.Type): Type.FullyQualified {
        const mapped = this.getType(type);
        switch (mapped.kind) {
            case Type.Kind.Class:
            case Type.Kind.Annotation:
            case Type.Kind.ShallowClass:
            case Type.Kind.Parameterized:
                return mapped as Type.FullyQualified;
            case Type.Kind.Primitive:
                return this.wrapperType(mapped as Type.Primitive);
            default:
                return Type.unknownType as Type.FullyQualified;
        }
    }

    /**
     * The class or interface that declares a member, which is a call's declaring type, as in Java.
     * A union's member has one only when every member type inherits it from the same class.
     */
    private declaringClassOf(member: ts.Symbol): Type.FullyQualified | undefined {
        let owner: Type.FullyQualified | undefined;
        let ownerSymbol: ts.Symbol | undefined;
        for (const declaration of member.declarations ?? []) {
            const parent: ts.Node | undefined = declaration.parent;
            if (!parent) {
                return undefined; // a module's own symbol is declared by its source file
            }
            const type = ts.isClassLike(parent) || ts.isInterfaceDeclaration(parent) ?
                this.checker.getTypeAtLocation(parent) :
                undefined;
            const declaringType = type ? this.declaringType(type) : this.typeLiteralOwner(parent);
            if (!declaringType || declaringType === Type.unknownType) {
                return undefined;
            }
            if (owner && (type ? ownerSymbol !== type.symbol : !this.sameType(owner, declaringType))) {
                return undefined;
            }
            owner ??= declaringType;
            ownerSymbol ??= type?.symbol;
        }
        return owner;
    }

    private sameType(a: Type.FullyQualified, b: Type.FullyQualified): boolean {
        return Type.FullyQualified.getFullyQualifiedName(a) === Type.FullyQualified.getFullyQualifiedName(b);
    }

    private memberOwner(parent: ts.Node): Type.FullyQualified {
        const type = ts.isClassLike(parent) || ts.isInterfaceDeclaration(parent) || ts.isObjectLiteralExpression(parent) ?
            this.checker.getTypeAtLocation(parent) :
            undefined;
        return type ? this.declaringType(type) : this.typeLiteralOwner(parent) ?? Type.unknownType as Type.FullyQualified;
    }

    /**
     * The type that declares the members of a type literal, as an interface declares its own: the type
     * alias whose body it is. In parsed source that is also the alias whose conditional body has it as
     * a branch, as `type StorePersist<S> = S extends … ? {…} : never` does, and a literal that types a
     * property of a type that declares its members is named after that type and the property, as
     * `persist` in `interface Store { persist: { rehydrate(): void } }` names `Store.persist`.
     */
    private typeLiteralOwner(node: ts.Node): Type.FullyQualified | undefined {
        const aliased = this.aliasedTypeLiteral(node);
        if (aliased) {
            return this.declaringType(aliased);
        }
        if (!ts.isTypeLiteralNode(node) || !this.isParsedSource(node)) {
            return undefined;
        }
        const alias = this.conditionalAlias(node);
        if (alias) {
            const name = this.getFullyQualifiedNameFromSymbol(alias);
            return name === 'unknown' ? undefined : {...moduleClass(name), classKind: Type.Class.Kind.Interface} as Type.Class;
        }
        const property = node.parent;
        if (!ts.isPropertySignature(property) || property.type !== node ||
            !(ts.isIdentifier(property.name) || ts.isStringLiteral(property.name))) {
            return undefined;
        }
        const enclosing = property.parent;
        const owner = ts.isInterfaceDeclaration(enclosing) ?
            this.declaringType(this.checker.getTypeAtLocation(enclosing)) :
            this.typeLiteralOwner(enclosing);
        return owner && owner !== Type.unknownType ?
            moduleClass(`${Type.FullyQualified.getFullyQualifiedName(owner)}.${property.name.text}`) :
            undefined;
    }

    private conditionalAlias(literal: ts.TypeLiteralNode): ts.Symbol | undefined {
        let node: ts.Node = literal;
        let branch = false;
        while (ts.isParenthesizedTypeNode(node.parent) ||
            (ts.isConditionalTypeNode(node.parent) && (node.parent.trueType === node || node.parent.falseType === node))) {
            branch ||= ts.isConditionalTypeNode(node.parent);
            node = node.parent;
        }
        return branch && ts.isTypeAliasDeclaration(node.parent) && node.parent.type === node ?
            this.checker.getSymbolAtLocation(node.parent.name) : undefined;
    }

    /** The type of a type literal that is the body of a type alias, which declares its members as an interface does. */
    private aliasedTypeLiteral(node: ts.Node | undefined): ts.Type | undefined {
        if (!node || !ts.isTypeLiteralNode(node)) {
            return undefined;
        }
        const type = this.checker.getTypeAtLocation(node);
        return type.aliasSymbol ? type : undefined;
    }

    private wrapperType(declaringType: (Type.FullyQualified & Type.Primitive) | Type.FullyQualified) {
        if (declaringType === Type.Primitive.String && this.stringWrapperType) {
            return this.getType(this.stringWrapperType) as Type.FullyQualified;
        } else if ((declaringType === Type.Primitive.Double || declaringType === Type.Primitive.BigInt) && this.numberWrapperType) {
            return this.getType(this.numberWrapperType) as Type.FullyQualified;
        } else if (declaringType === Type.Primitive.Boolean && this.booleanWrapperType) {
            return this.getType(this.booleanWrapperType) as Type.FullyQualified;
        } else {
            // This should not really happen, but we'll fallback to unknown if needed
            return Type.unknownType as Type.FullyQualified;
        }
    }

    /**
     * A `new` expression or a `super(…)` call invokes the constructor of the class it constructs,
     * however the callee is spelled, as a constructor declaration declares it. A construction the
     * checker cannot resolve to a class, as of an untyped module, is left to the callee.
     */
    private constructorCallType(node: ts.Node): Type.Method | undefined {
        if (!ts.isNewExpression(node) && !(ts.isCallExpression(node) && node.expression.kind === ts.SyntaxKind.SuperKeyword)) {
            return undefined;
        }
        const signature = this.checker.getResolvedSignature(node);
        if (!signature) {
            return undefined;
        }
        const constructed = this.declaringType(signature.getReturnType());
        if (constructed === Type.unknownType) {
            return undefined;
        }
        const declaringType = Type.isParameterized(constructed) ? constructed.type : constructed;
        return this.createMethodType(signature, node, declaringType, '<constructor>', [], false);
    }

    methodType(node: ts.Node): Type.Method | undefined {
        // An object literal is a `J.NewClass`, and `J.NewClass.getType()` reads
        // `constructorType.returnType`, as it does for a Java anonymous class.
        if (ts.isObjectLiteralExpression(node)) {
            const objectType = this.type(node);
            if (!Type.isFullyQualified(objectType)) {
                return undefined;
            }
            return {
                kind: Type.Kind.Method,
                flags: 0,
                declaringType: objectType,
                name: '<constructor>',
                returnType: objectType,
                parameterNames: [],
                parameterTypes: [],
                thrownExceptions: [],
                annotations: [],
                declaredFormalTypeNames: [],
                toJSON: typeSignatureToJSON
            } as Type.Method;
        }

        let signature: ts.Signature | undefined;
        let methodName: string;
        let declaringType: Type.FullyQualified;
        let declaredFormalTypeNames: string[] = [];
        let isStatic: boolean | undefined;

        if (ts.isCallExpression(node) && this.isImportDefer(node.expression)) {
            return undefined;
        }

        const constructorCall = this.constructorCallType(node);
        if (constructorCall) {
            return constructorCall;
        }

        // Handle different kinds of nodes that represent methods or method invocations
        if (ts.isCallOrNewExpression(node) || this.isJsxComponent(node)) {
            // For method invocations (e.g., _.map(...))
            signature = this.checker.getResolvedSignature(node);
            if (!signature) {
                return undefined;
            }
            const calleeExpression = ts.isCallOrNewExpression(node) ? node.expression : node.tagName;

            if (ts.isJsxOpeningLikeElement(node) && this.checker.getTypeAtLocation(calleeExpression).getConstructSignatures().length) {
                const component = this.declaringType(signature.getReturnType());
                return component === Type.unknownType ? undefined : this.createMethodType(signature, node, component, '<constructor>');
            }

            // Calling a module itself, as in `require('m')()`, calls its default export.
            const calledModule = ts.isCallExpression(node) ? this.loadedModule(node.expression) : undefined;
            if (calledModule) {
                const callee = this.parsedCallee(undefined, signature, true);
                return callee ?
                    this.createMethodType(signature, node, callee.declaringType, callee.name, [], callee.isStatic) :
                    this.createMethodType(signature, node, moduleClass(calledModule), '<default>');
            }

            let symbol = this.checker.getSymbolAtLocation(calleeExpression);
            const declaringNamespace = this.enclosingNamespace(signature.getDeclaration());


            if (!symbol && ts.isPropertyAccessExpression(calleeExpression)) {
                // For property access expressions where we couldn't get a symbol,
                // try to get the symbol from the signature's declaration
                const declaration = signature?.getDeclaration();
                if (declaration) {
                    symbol = this.checker.getSymbolAtLocation(declaration);
                }

                // If still no symbol but we have a signature, we can proceed with limited info
                if (!symbol && signature) {
                    // For cases like util.isArray where the module is 'any' type
                    // We'll construct a basic method type from the signature
                    methodName = calleeExpression.name.getText();

                    // When there's no symbol but we have a signature, we need to work harder
                    // to find the declaring type. This happens with CommonJS require() calls
                    // where the module is typed as 'any' but methods still have signatures

                    // Trace back through the AST to the require() call or import binding the receiver comes from
                    const moduleName = this.moduleOfExpression(calleeExpression.expression);

                    // Use the inferred type or fall back to unknown
                    declaringType = moduleName ? moduleClass(moduleName) : Type.unknownType as Type.FullyQualified;

                    // Create the method type using the helper
                    return this.createMethodType(signature, node, declaringType, methodName);
                }
            }

            if (!symbol) {
                return undefined;
            }

            // Get the method name
            if (ts.isPropertyAccessExpression(calleeExpression)) {
                methodName = calleeExpression.name.getText();

                // Check if the object is an imported symbol
                const objSymbol = this.checker.getSymbolAtLocation(calleeExpression.expression);
                let isImport = false;
                if (objSymbol) {
                    // Only call getAliasedSymbol if the symbol is actually an alias
                    if (objSymbol.flags & ts.SymbolFlags.Alias) {
                        const aliasedSymbol = this.checker.getAliasedSymbol(objSymbol);
                        isImport = aliasedSymbol && aliasedSymbol !== objSymbol;
                    }
                }

                const exprType = this.checker.getTypeAtLocation(calleeExpression.expression);
                const mappedType = this.getType(exprType);

                // A namespace import of an ES module is typed as its anonymous namespace object, so the
                // module is what declares its members, and its `default` is the default export. One
                // declared as a TypeScript namespace (`export = React`) keeps that namespace's name.
                // An installed module's object is named after its package, so where the receiver is an
                // import's alias, which resolves to the module its specifier names, the specifier wins.
                const receiverBinding = this.bindingOf(calleeExpression.expression);
                const anonymous = !mappedType || mappedType.kind !== Type.Kind.Class ||
                    (mappedType as Type.Class).fullyQualifiedName.startsWith('{') ||
                    (isImport && this.isInstalledModuleObject(exprType));

                const declaringClass = this.declaringClassOf(symbol);
                const memberFunction = !declaringClass && !declaringNamespace &&
                    (!receiverBinding || receiverBinding.kind === 'named') && this.isAnonymousReceiver(exprType) ?
                    this.parsedMemberFunction(signature.getDeclaration()) : undefined;
                if (declaringClass) {
                    declaringType = declaringClass;
                } else if (memberFunction) {
                    declaringType = memberFunction.owner;
                    methodName = memberFunction.name;
                } else if (declaringNamespace) {
                    // A callable module's receiver is typed as its function, which names no declaration
                    declaringType = moduleClass(this.namespaceName(declaringNamespace));
                } else if (receiverBinding?.kind === 'namespace' && anonymous) {
                    declaringType = moduleClass(receiverBinding.module);
                    if (methodName === 'default') {
                        methodName = '<default>';
                    }
                } else if (mappedType && mappedType.kind === Type.Kind.Class) {
                    // An imported class keeps its own fully qualified name, as it does wherever else it's referenced.
                    declaringType = mappedType as Type.FullyQualified;
                } else if (mappedType && mappedType.kind === Type.Kind.Parameterized) {
                    // For parameterized types (e.g., Array<string>, number[]), use the base class type
                    declaringType = (mappedType as Type.Parameterized).type;
                } else if (mappedType && mappedType.kind === Type.Kind.Primitive) {
                    // Box the primitive to its wrapper type
                    declaringType = this.wrapperType(mappedType as Type.Primitive);
                } else {
                    // Default to unknown if we can't determine the type
                    declaringType = Type.unknownType as Type.FullyQualified;
                }

                // A `require()` result, and an import of a package without type declarations, is typed
                // `any`, so nothing above identifies the module; the specifier in the call or import does.
                if (declaringType === Type.unknownType && receiverBinding && receiverBinding.kind !== 'named') {
                    declaringType = moduleClass(receiverBinding.module);
                }

                // For string methods like 'hello'.split(), ensure we have a proper declaring type for primitives
                if (!isImport && declaringType === Type.unknownType) {
                    // If the expression type is a primitive string, use String as declaring type
                    const typeString = this.checker.typeToString(exprType);
                    if (typeString === 'string' || exprType.flags & ts.TypeFlags.String || exprType.flags & ts.TypeFlags.StringLiteral) {
                        declaringType = this.wrapperType(Type.Primitive.String);
                    } else if (typeString === 'number' || exprType.flags & ts.TypeFlags.Number || exprType.flags & ts.TypeFlags.NumberLiteral) {
                        declaringType = this.wrapperType(Type.Primitive.Double);
                    } else if (typeString === 'boolean' || exprType.flags & ts.TypeFlags.Boolean || exprType.flags & ts.TypeFlags.BooleanLiteral) {
                        declaringType = this.wrapperType(Type.Primitive.Boolean);
                    } else {
                        // Fallback for other primitive types or unknown
                        declaringType = Type.unknownType as Type.FullyQualified;
                    }
                }

            } else if (ts.isIdentifier(calleeExpression)) {
                methodName = calleeExpression.getText();

                // Check if this is an import first
                const exprSymbol = this.checker.getSymbolAtLocation(calleeExpression);
                const binding = this.moduleBinding(exprSymbol?.declarations?.[0], calleeExpression);
                let moduleSpecifier: string | undefined;
                let aliasedSymbol: ts.Symbol | undefined;

                if (exprSymbol) {
                    // Check if this is an aliased symbol (i.e., an import)
                    if (exprSymbol.flags & ts.SymbolFlags.Alias) {
                        aliasedSymbol = this.checker.getAliasedSymbol(exprSymbol);
                    }

                    // If getAliasedSymbol returns something different, it's an import
                    if (aliasedSymbol && aliasedSymbol !== exprSymbol) {
                        // This is definitely an imported symbol
                        const aliasedParentSymbol = (aliasedSymbol as any).parent as ts.Symbol | undefined;

                        if (aliasedParentSymbol && aliasedParentSymbol.declarations?.[0] &&
                            ts.isModuleDeclaration(aliasedParentSymbol.declarations[0]) &&
                            ts.isIdentifier(aliasedParentSymbol.declarations[0].name)) {
                            // For namespace imports, use the namespace as the module specifier (e.g. `React` instead of `react`)
                            moduleSpecifier = this.namespaceName(aliasedParentSymbol);
                        }
                    }
                }
                moduleSpecifier ??= binding?.module;

                const callee = this.parsedCallee(aliasedSymbol ?? symbol, signature, !!moduleSpecifier);
                if (callee) {
                    declaringType = callee.declaringType;
                    methodName = callee.name;
                    isStatic = callee.isStatic;
                } else if (moduleSpecifier) {
                    // This is an imported function - use the module specifier as declaring type
                    declaringType = moduleClass(moduleSpecifier);
                    // Calling a default export or a whole module calls the default export, whose aliased symbol
                    // carries its internal name (e.g. `e` for express), so represent it as `<default>`. Named
                    // bindings keep the exported name.
                    if (binding && binding.kind !== 'named') {
                        methodName = '<default>';
                    } else if (aliasedSymbol?.declarations?.length && !(aliasedSymbol.flags & ts.SymbolFlags.ValueModule)) {
                        methodName = aliasedSymbol.name;
                    } else {
                        // A package without type declarations resolves the import to the checker's
                        // `unknown` symbol, and in a JavaScript file `require('m')['x']` resolves to the
                        // module itself, so the exported name comes from the binding.
                        methodName = binding?.exportName ?? aliasedSymbol?.name ?? methodName;
                    }
                } else if (declaringNamespace) {
                    // A local holding a namespace's function, as `const utc = moment.utc`, calls that function
                    declaringType = moduleClass(this.namespaceName(declaringNamespace));
                    methodName = ts.getNameOfDeclaration(signature.getDeclaration())?.getText() ?? methodName;
                } else {
                    // Fall back to the original logic for non-imported functions
                    const exprType = this.checker.getTypeAtLocation(calleeExpression);
                    const funcType = this.getType(exprType);

                    if (funcType && funcType.kind === Type.Kind.Class) {
                        const fqn = (funcType as Type.Class).fullyQualifiedName;
                        const lastDot = fqn.lastIndexOf('.');

                        if (lastDot > 0) {
                            // For functions from modules, use the module part as declaring type
                            declaringType = moduleClass(fqn.substring(0, lastDot));
                        } else {
                            // No dots in the name - the type IS the module itself
                            declaringType = funcType as Type.FullyQualified;
                        }
                    } else {
                        // Try to use the symbol's parent or module
                        const parent = (symbol as any).parent;
                        if (parent) {
                            const parentType = this.checker.getDeclaredTypeOfSymbol(parent);
                            declaringType = this.declaringType(parentType);
                        } else {
                            declaringType = Type.unknownType as Type.FullyQualified;
                        }
                    }
                }
            } else {
                methodName = escapeLoneSurrogates(symbol.getName());
                declaringType = Type.unknownType as Type.FullyQualified;
            }

            // Get type parameters from signature
            const typeParameters = signature.getTypeParameters();
            if (typeParameters) {
                for (const tp of typeParameters) {
                    declaredFormalTypeNames.push(tp.symbol.getName());
                }
            }
        } else if (ts.isMethodDeclaration(node) || ts.isMethodSignature(node)) {
            // For method declarations
            const symbol = this.checker.getSymbolAtLocation(node.name!);
            if (!symbol) {
                return undefined;
            }

            signature = this.checker.getSignatureFromDeclaration(node);
            if (!signature) {
                return undefined;
            }

            methodName = escapeLoneSurrogates(symbol.getName());

            // The declaring type: the class, whether declared or an expression, the interface, the object literal or the aliased type literal around it
            const memberFunction = this.parsedMemberFunction(node);
            declaringType = memberFunction ? memberFunction.owner : this.memberOwner(node.parent);

            // Get type parameters from node
            if (node.typeParameters) {
                for (const tp of node.typeParameters) {
                    declaredFormalTypeNames.push(tp.name.getText());
                }
            }
        } else if (ts.isAccessor(node)) {
            const symbol = this.checker.getSymbolAtLocation(node.name);
            signature = this.checker.getSignatureFromDeclaration(node);
            if (!symbol || !signature) {
                return undefined;
            }

            methodName = escapeLoneSurrogates(symbol.getName());

            declaringType = this.memberOwner(node.parent);
        } else if (ts.isConstructorDeclaration(node)) {
            // For constructor declarations
            signature = this.checker.getSignatureFromDeclaration(node);
            if (!signature) {
                return undefined;
            }

            methodName = "<constructor>";

            const parent = node.parent;
            if (ts.isClassDeclaration(parent) || ts.isClassExpression(parent)) {
                const parentType = this.checker.getTypeAtLocation(parent);
                declaringType = this.declaringType(parentType);
            } else {
                declaringType = Type.unknownType as Type.FullyQualified;
            }
        } else if (ts.isFunctionDeclaration(node) || ts.isFunctionExpression(node)) {
            // For function declarations/expressions
            signature = this.checker.getSignatureFromDeclaration(node);
            if (!signature) {
                return undefined;
            }

            const identity = ts.isFunctionExpression(node) ? this.functionIdentity(node) : undefined;
            methodName = ts.isFunctionDeclaration(node) ? this.functionDeclarationName(node) : identity?.name ?? "<anonymous>";

            declaringType = ts.isFunctionDeclaration(node) ?
                this.functionOwner(node) :
                identity?.owner ?? this.sourceModuleType(node.getSourceFile());

            // Get type parameters from node
            if (node.typeParameters) {
                for (const tp of node.typeParameters) {
                    declaredFormalTypeNames.push(tp.name.getText());
                }
            }
        } else if (ts.isArrowFunction(node)) {
            const identity = this.functionIdentity(node);
            signature = identity ? this.checker.getSignatureFromDeclaration(node) : undefined;
            if (!identity || !signature) {
                return undefined;
            }
            methodName = identity.name;
            declaringType = identity.owner;
            for (const tp of node.typeParameters ?? []) {
                declaredFormalTypeNames.push(tp.name.getText());
            }
        } else {
            // For other node types, return undefined
            return undefined;
        }

        // Create the method type using the helper
        return this.createMethodType(signature, node, declaringType, methodName, declaredFormalTypeNames, isStatic);
    }


    /**
     * Get the fully qualified name for a TypeScript type.
     * Uses TypeScript's built-in resolution which properly handles things like:
     * - React.Component (not @types/react.Component)
     * - _.LoDashStatic (not @types/lodash.LoDashStatic)
     */
    private getFullyQualifiedName(type: ts.Type): string {
        const symbol = type.getSymbol?.();
        if (!symbol) {
            return "unknown";
        }
        return this.getFullyQualifiedNameFromSymbol(symbol);
    }

    private getFullyQualifiedNameFromSymbol(symbol: ts.Symbol): string {
        // First, check if this symbol is an import/alias
        // For imported types, we want to use the module specifier instead of the file path
        if (symbol.flags & ts.SymbolFlags.Alias) {
            const aliasedSymbol = this.checker.getAliasedSymbol(symbol);
            if (aliasedSymbol && aliasedSymbol !== symbol && symbol.declarations && symbol.declarations.length > 0) {
                const binding = this.moduleBinding(symbol.declarations[0], symbol.declarations[0]);
                if (binding) {
                    return `${binding.module}.${binding.kind === 'named' ? binding.exportName : symbol.getName()}`;
                }
            }
        }

        // Fall back to TypeScript's built-in getFullyQualifiedName
        // This returns names with quotes that we need to clean up
        // e.g., '"React"."Component"' -> 'React.Component'
        const tsQualifiedName = this.checker.getFullyQualifiedName(symbol);
        let cleanedName = moduleName(tsQualifiedName.replace(/"/g, ''));
        const outermost = this.outermostDeclaration(symbol);
        const sourceModule = outermost && this.sourceModuleOf(outermost);

        if (sourceModule) {
            cleanedName = `${sourceModule}.${cleanedName}`;
        } else if (this.isInstalled(cleanedName)) {
            // Check if this is a file path from node_modules (happens with some packages)
            // TypeScript sometimes returns full paths instead of module names
            // Extract the module name from the path
            // Example: /private/var/.../node_modules/react-spinners/src/index.ClipLoader
            // Should become: react-spinners.ClipLoader
            const nodeModulesIndex = cleanedName.indexOf('node_modules/');
            const afterNodeModules = cleanedName.substring(nodeModulesIndex + 'node_modules/'.length);

            const packageName = packageNameOf(afterNodeModules);

            // The symbol name is appended to the declaration file's path, so it is whatever
            // follows the last dot of the final path segment. Directory names carry dots of
            // their own — `.pnpm`, `.yarn`, a hidden parent such as `.claude`, a versioned
            // pnpm directory — so a search over the whole path would split there instead and
            // fold most of the path into the name.
            const lastSegmentIndex = cleanedName.lastIndexOf('/') + 1;
            const lastDotIndex = cleanedName.lastIndexOf('.');
            if (lastDotIndex > lastSegmentIndex) {
                const symbolName = cleanedName.substring(lastDotIndex + 1);
                cleanedName = `${packageName}.${symbolName}`;
            } else {
                cleanedName = packageName;
            }
        } else if (path.isAbsolute(cleanedName)) {
            // TypeScript returns absolute file paths as module names for project source files
            // that are ES modules (have imports/exports). Relativize using sourceRoot.
            // Example: /var/moderne/.../BookStack/resources/js/foo.MyClass
            // Should become: resources/js/foo.MyClass
            if (this.sourceRoot) {
                cleanedName = path.relative(this.sourceRoot, cleanedName);
            }
        } else if (!cleanedName.includes('.') &&
            (symbol.flags & (ts.SymbolFlags.Class | ts.SymbolFlags.Interface | ts.SymbolFlags.Enum))) {
            // Bare class/interface/enum name whose declaring package was dropped (e.g. `Logger`
            // from a package that does `export = Logger`). TypeScript's getFullyQualifiedName drops
            // the package here because the symbol has no `parent`, so the package would otherwise be
            // lost. Recover it from the symbol's declaration file — but only for genuine module
            // exports from node_modules. Excluded by construction:
            //  - namespace/module objects (e.g. the `React` namespace), whose bare name is intentional
            //    and which are not Class/Interface/Enum symbols;
            //  - local declarations (extractModuleNameFromPath returns undefined);
            //  - ambient globals (which are `global.`-qualified, hence not bare).
            const declarationFile = symbol.declarations?.[0]?.getSourceFile();
            if (declarationFile && ts.isExternalModule(declarationFile)) {
                const packageName = this.extractModuleNameFromPath(declarationFile.fileName);
                if (packageName) {
                    cleanedName = `${packageName}.${cleanedName}`;
                }
            }
        } else if (cleanedName.includes('.')) {
            // Namespace-qualified name such as `Bull.Queue` or `request.SuperAgentStatic`, where
            // the leading segment is the package's internal `export =` namespace rather than the
            // importable package name. Replace it with the declaring package so the FQN identifies
            // the package the type actually comes from.
            //
            // Preserved as-is:
            //  - UMD globals (`export as namespace X`, e.g. React, lodash `_`, jQuery `$`): the
            //    namespace name is the conventional public identifier;
            //  - `global.*`, a `declare global` augmentation, whose prefix is dropped below;
            //  - namespaces that already match the package name, and any non-node_modules type.
            const namespaceName = cleanedName.substring(0, cleanedName.indexOf('.'));
            if (namespaceName !== 'global') {
                const declarationFile = symbol.declarations?.[0]?.getSourceFile();
                if (declarationFile && ts.isExternalModule(declarationFile)) {
                    const packageName = this.extractModuleNameFromPath(declarationFile.fileName);
                    if (packageName && packageName !== namespaceName &&
                        !this.isUmdGlobalNamespace(declarationFile, namespaceName)) {
                        cleanedName = packageName + cleanedName.substring(cleanedName.indexOf('.'));
                    }
                }
            }
        }

        // A `declare global` augmentation is in the same global scope as the built-ins, which have no prefix.
        if (outermost && isGlobalAugmentation(outermost) && cleanedName.startsWith('global.')) {
            cleanedName = cleanedName.substring('global.'.length);
        }

        return cleanedName.endsWith('Constructor') ?
            cleanedName.substring(0, cleanedName.length - 'Constructor'.length) :
            cleanedName;
    }

    /**
     * The project module whose top level holds a declaration local to it, such as a class it does not
     * export. TypeScript names that as bare as a global, so a module's own `class Array` needs the module.
     * A declaration file's are named the same way, since a bundler writes `declare class X` and `export {X}`
     * beside code that declares `X` in the module. What `export =` gives is named as its consumers name it.
     */
    private sourceModuleOf(declaration: ts.Declaration): string | undefined {
        if (!declaration.parent || !ts.isSourceFile(declaration.parent) || isGlobalAugmentation(declaration) ||
            ts.isModuleDeclaration(declaration) && ts.isStringLiteral(declaration.name)) {
            return undefined;
        }
        const sourceFile = declaration.parent;
        const isModule = ts.isExternalModule(sourceFile) || (sourceFile as any).commonJsModuleIndicator !== undefined;
        if (!isModule || this.isInstalled(sourceFile.fileName) ||
            sourceFile.isDeclarationFile && this.isExportAssigned(declaration)) {
            return undefined;
        }
        return this.sourceModuleName(sourceFile);
    }

    /** Whether `export =` gives what a declaration declares, as `export = React` gives the namespace `React`. */
    private isExportAssigned(declaration: ts.Declaration): boolean {
        return declaration.getSourceFile().statements.some(statement =>
            ts.isExportAssignment(statement) && statement.isExportEquals &&
            this.checker.getSymbolAtLocation(statement.expression)?.declarations?.includes(declaration) === true);
    }

    private isInstalledModuleObject(type: ts.Type): boolean {
        return !!type.getSymbol()?.declarations?.some(d => ts.isSourceFile(d) && this.isInstalled(d.fileName));
    }

    /** Whether a path is in a package installed under the source, where a package's own files are not. */
    private isInstalled(fileName: string): boolean {
        return (this.sourceIsPackage ? fileName.substring(this.sourceRoot!.length) : fileName).includes('node_modules/');
    }

    /** What the parser names a symbol's type, or names it after: `lodash.Foo`, `node:fs.Dirent`, `Array`. */
    fullyQualifiedName(symbol: ts.Symbol): string {
        return this.getFullyQualifiedNameFromSymbol(symbol);
    }

    /** What the parser names the owner of a function: the namespace around it, or else its file's module. */
    functionOwnerName(declaration: ts.FunctionDeclaration): string {
        return Type.FullyQualified.getFullyQualifiedName(this.functionOwner(declaration));
    }

    /** The declaration of the symbol a qualified name starts from, such as a class's namespace. */
    private outermostDeclaration(symbol: ts.Symbol): ts.Declaration | undefined {
        let outermost = symbol;
        while ((outermost as any).parent) {
            outermost = (outermost as any).parent;
        }
        return outermost.declarations?.[0];
    }

    /**
     * Whether {@code namespaceName} is exposed as a UMD global from the given declaration file
     * (e.g. `export as namespace React`). The namespace name of a UMD global is the conventional
     * public identifier (React, lodash `_`, jQuery `$`) and must be preserved rather than replaced
     * with the package name.
     */
    private isUmdGlobalNamespace(sourceFile: ts.SourceFile, namespaceName: string): boolean {
        for (const statement of sourceFile.statements) {
            if (ts.isNamespaceExportDeclaration(statement) && statement.name.text === namespaceName) {
                return true;
            }
        }
        return false;
    }


    /**
     * Create an empty JavaType.Class shell from a TypeScript type.
     * The shell will be populated later to handle circular references.
     */
    private createEmptyClassType(type: ts.Type): Type.Class {
        // Use our getFullyQualifiedName method which uses TypeScript's built-in resolution
        const fullyQualifiedName = this.getFullyQualifiedName(type);

        // Determine the class kind based on symbol flags
        let classKind = Type.Class.Kind.Interface; // Default to interface
        const symbol = type.getSymbol?.();
        if (symbol) {
            if (symbol.flags & ts.SymbolFlags.Class) {
                classKind = Type.Class.Kind.Class;
            } else if (symbol.flags & ts.SymbolFlags.Enum) {
                classKind = Type.Class.Kind.Enum;
            } else if (symbol.flags & ts.SymbolFlags.Interface) {
                classKind = Type.Class.Kind.Interface;
            }
        }

        // Create empty class type shell (no members yet to avoid recursion)
        return {
            kind: Type.Kind.Class,
            flags: 0, // TODO - determine flags
            classKind: classKind,
            fullyQualifiedName: fullyQualifiedName,
            typeParameters: [],
            annotations: [],
            interfaces: [],
            members: [],
            methods: [],
            toJSON: typeSignatureToJSON
        } as Type.Class;
    }

    private bases(classType: Type.Class, baseType: ts.Type, apply: (heritage: Heritage) => void): void {
        const base = asClass(this.getType(baseType));
        if (!base) {
            return;
        }
        const inherit = () => apply(this.heritageFrom(classType, base, new Set()));
        const waiting = base.fullyQualifiedName === classType.fullyQualifiedName ?
            this.heritageInProgress.get(base) : undefined;
        if (waiting) {
            waiting.push(inherit);
        } else {
            inherit();
        }
    }

    private heritageFrom(classType: Type.Class, base: Type.Class, seen: Set<Type.Class>): Heritage {
        // TypeScript accepts heritage cycles (`class A implements A`). Whichever edge closes one,
        // in mapping order, is dropped.
        if (this.inheritsFrom(base, classType, new Set())) {
            return {interfaces: []};
        }
        if (base.fullyQualifiedName !== classType.fullyQualifiedName) {
            return {supertype: base, interfaces: []};
        }
        // Another type of the class's own name, such as the class that `export =` gives in
        // @types/supertest's lib/test.d.ts, which its index.d.ts interface `Test` extends. A store
        // that keys types by name keeps one of the two, and reads this edge as the class extending
        // itself. Its own bases stand in for it.
        if (seen.has(base)) {
            return {interfaces: []};
        }
        seen.add(base);
        const superclass = base.supertype && asClass(base.supertype);
        const inherited: Heritage = superclass ? this.heritageFrom(classType, superclass, seen) : {interfaces: []};
        const interfaces = [...inherited.interfaces];
        for (const iface of base.interfaces) {
            const baseInterface = asClass(iface);
            const h: Heritage = baseInterface ? this.heritageFrom(classType, baseInterface, seen) : {interfaces: []};
            interfaces.push(...(h.supertype ? [h.supertype] : []), ...h.interfaces);
        }
        return {supertype: inherited.supertype, interfaces};
    }

    private inheritsFrom(type: Type.Class, ancestor: Type.Class, seen: Set<Type.Class>): boolean {
        if (type === ancestor) {
            return true;
        }
        if (seen.has(type)) {
            return false;
        }
        seen.add(type);
        return (type.supertype !== undefined && this.inheritsFrom(type.supertype, ancestor, seen)) ||
            type.interfaces.some(i => this.inheritsFrom(i, ancestor, seen));
    }

    private addInterface(classType: Type.Class, baseType: ts.Type): void {
        this.bases(classType, baseType, ({supertype, interfaces}) =>
            this.addInterfaces(classType, supertype ? [supertype, ...interfaces] : interfaces));
    }

    private addInterfaces(classType: Type.Class, interfaces: Type.Class[]): void {
        for (const iface of interfaces) {
            if (!classType.interfaces.includes(iface)) {
                classType.interfaces.push(iface);
            }
        }
    }

    /**
     * Populates the class type with members, methods, heritage, and type parameters
     * Since the shell is already in the cache, any recursive references will find it.
     * Where only some files' classes get bodies, a class declared in none of them stays a name,
     * which {@link completeClass} can fill in later.
     */
    private populateClassType(classType: Type.Class, type: ts.Type): void {
        // The `{}` an object type maps to is not a class any other table defines, so its members,
        // which carry its shape, are mapped wherever it is declared.
        if (classType.fullyQualifiedName !== Type.OBJECT_TYPE_NAME && this.declaredElsewhere(type)) {
            (classType as { kind: string }).kind = Type.Kind.ShallowClass;
            this.shallowClasses.set(classType, type);
            return;
        }
        this.populateBody(classType, type);
    }

    /**
     * Give a class that {@link populateClassType} left as a name its body after all, where it turns
     * out to be one a package defines, as a type alias of the package's own can make another
     * package's class. Every reference to the class sees the body, since the class is filled in place.
     */
    completeClass(classType: Type.Class): void {
        const type = this.shallowClasses.get(classType);
        if (type === undefined) {
            return;
        }
        this.shallowClasses.delete(classType);
        (classType as { kind: string }).kind = Type.Kind.Class;
        this.populateBody(classType, type);
    }

    private declaredElsewhere(type: ts.Type): boolean {
        if (!this.bodiesFor) {
            return false;
        }
        let symbol = type.getSymbol?.();
        if (symbol && symbol.flags & ts.SymbolFlags.Alias) {
            symbol = this.checker.getAliasedSymbol(symbol);
        }
        const declarations = symbol?.declarations ?? [];
        return declarations.length > 0 &&
            !declarations.some(declaration => this.bodiesFor!(declaration.getSourceFile()));
    }

    private populateBody(classType: Type.Class, type: ts.Type): void {
        this.heritageInProgress.set(classType, []);
        try {
            this.populateHeritage(classType, type);
        } finally {
            const waiting = this.heritageInProgress.get(classType) ?? [];
            this.heritageInProgress.delete(classType);
            waiting.forEach(inherit => inherit());
        }
        this.populateMembers(classType, type);
    }

    private populateHeritage(classType: Type.Class, type: ts.Type): void {
        const symbol = type.getSymbol?.();
        const classSymbol = symbol && symbol.flags & ts.SymbolFlags.Alias ?
            this.checker.getAliasedSymbol(symbol) : symbol;
        const classDeclaration = classSymbol?.declarations?.find(ts.isClassLike);

        // Try to get base types using TypeScript's getBaseTypes API
        // This works for both local and external types (from node_modules)
        if (type.flags & ts.TypeFlags.Object) {
            let baseTypes: ts.Type[] | undefined;

            // Check if this is a class or interface type that supports getBaseTypes
            const objectType = type as ts.ObjectType;
            if (objectType.objectFlags & (ts.ObjectFlags.Class | ts.ObjectFlags.Interface)) {
                try {
                    baseTypes = (this.checker as any).getBaseTypes?.(type as ts.InterfaceType);
                } catch (e) {
                    // getBaseTypes might fail for some types, fall back to declaration-based extraction
                }
            } else if (symbol) {
                // For constructor functions or type references, we need to get the actual class type
                // Try to get the type of the class itself (not the constructor or instance)
                if (classSymbol && classSymbol.flags & (ts.SymbolFlags.Class | ts.SymbolFlags.Interface)) {
                    // Get the type of the class declaration itself
                    const declaredType = this.checker.getDeclaredTypeOfSymbol(classSymbol);
                    if (declaredType && declaredType !== type) {
                        try {
                            baseTypes = (this.checker as any).getBaseTypes?.(declaredType as ts.InterfaceType);
                        } catch (e) {
                            // getBaseTypes might fail, fall back to declaration-based extraction
                        }
                    }
                } else if (classSymbol && classSymbol.valueDeclaration && ts.isClassDeclaration(classSymbol.valueDeclaration)) {
                    // Handle the case where the symbol is for a class value (constructor function)
                    // Get the instance type of the class
                    const instanceType = this.checker.getDeclaredTypeOfSymbol(classSymbol);
                    if (instanceType && instanceType !== type) {
                        try {
                            baseTypes = (this.checker as any).getBaseTypes?.(instanceType as ts.InterfaceType);
                        } catch (e) {
                            // getBaseTypes might fail, fall back to declaration-based extraction
                        }
                    }
                }
            }

            if (baseTypes && baseTypes.length > 0) {
                // A merged interface's bases follow the class's, so the first is a superclass only beside `extends`
                let interfaces = baseTypes;
                if (classType.classKind === Type.Class.Kind.Class && (!classDeclaration ||
                    classDeclaration.heritageClauses?.some(c => c.token === ts.SyntaxKind.ExtendsKeyword))) {
                    this.bases(classType, baseTypes[0], ({supertype, interfaces}) => {
                        if (supertype) {
                            classType.supertype = supertype;
                        }
                        this.addInterfaces(classType, interfaces);
                    });
                    interfaces = baseTypes.slice(1);
                }
                for (const baseType of interfaces) {
                    this.addInterface(classType, baseType);
                }
            }
        }

        // `getBaseTypes` omits a class's `implements` clause
        for (const clause of classDeclaration?.heritageClauses ?? []) {
            if (clause.token === ts.SyntaxKind.ImplementsKeyword) {
                for (const implemented of clause.types) {
                    this.addInterface(classType, this.checker.getTypeAtLocation(implemented));
                }
            }
        }
    }

    private populateMembers(classType: Type.Class, type: ts.Type): void {
        const symbol = type.getSymbol?.();
        // Extract type parameters from declarations (not provided by getBaseTypes)
        if (symbol?.declarations) {
            for (const declaration of symbol.declarations) {
                if (ts.isClassDeclaration(declaration) || ts.isInterfaceDeclaration(declaration)) {
                    // Extract type parameters
                    if (declaration.typeParameters) {
                        for (const tp of declaration.typeParameters) {
                            const tpType = this.checker.getTypeAtLocation(tp);
                            classType.typeParameters.push(this.getType(tpType));
                        }
                    }
                    break; // Only process the first declaration
                }
            }
        }

        // Get properties and methods
        const properties = this.checker.getPropertiesOfType(type);
        for (const prop of properties) {
            const declaration = prop.valueDeclaration || prop.declarations?.[0];
            if (!declaration) {
                // Skip properties without declarations (synthetic/built-in properties)
                continue;
            }

            if (prop.flags & ts.SymbolFlags.Method) {
                // TODO: Create Type.Method when method support is added
                // For now, skip methods
                continue;
            } else {
                // Create Type.Variable for fields/properties
                const propType = this.checker.getTypeOfSymbolAtLocation(prop, declaration);
                const variable: Type.Variable = {
                    kind: Type.Kind.Variable,
                    flags: 0,
                    name: escapeLoneSurrogates(prop.getName()),
                    owner: classType,  // Cyclic reference to the containing class (already in cache)
                    type: this.getType(propType), // This will find classType in cache if it's recursive
                    annotations: [],
                    toJSON: typeSignatureToJSON
                } as Type.Variable;
                classType.members.push(variable);
            }
        }
    }


    /**
     * Note: Object/Class/Interface types are handled in getType() to properly manage circular references
     * This method should only be called for primitive and unknown types
     */
    private createPrimitiveOrUnknownType(type: ts.Type): Type {
        // Check for literals first
        if (type.isLiteral()) {
            if (type.isNumberLiteral()) {
                return Type.Primitive.Double;
            } else if (type.isStringLiteral()) {
                return Type.Primitive.String;
            }
        }

        // Check for primitive types
        // Note: Using bitwise & instead of === for robustness, as TypeScript may assign
        // multiple flags to a single type (e.g., Boolean + Union)
        if (type.flags & ts.TypeFlags.Null) {
            return Type.Primitive.Null;
        } else if (type.flags & ts.TypeFlags.Undefined) {
            return Type.Primitive.None;
        } else if (type.flags & (ts.TypeFlags.Number | ts.TypeFlags.NumberLiteral | ts.TypeFlags.NumberLike)) {
            return Type.Primitive.Double;
        } else if (type.flags & (ts.TypeFlags.String | ts.TypeFlags.StringLiteral | ts.TypeFlags.StringLike)) {
            return Type.Primitive.String;
        } else if (type.flags & ts.TypeFlags.Void) {
            return Type.Primitive.Void;
        } else if (type.flags & (ts.TypeFlags.BigInt | ts.TypeFlags.BigIntLiteral | ts.TypeFlags.BigIntLike)) {
            return Type.Primitive.BigInt;
        } else if (type.symbol !== undefined && type.symbol === this.regExpSymbol) {
            return Type.Primitive.String;
        } else if (type.flags & (ts.TypeFlags.Boolean | ts.TypeFlags.BooleanLiteral | ts.TypeFlags.BooleanLike)) {
            return Type.Primitive.Boolean;
        } else if (type.flags & ts.TypeFlags.ESSymbolLike && this.symbolWrapperType) {
            // Java has no primitive for a symbol, so it is typed as the class it boxes to.
            return this.getType(this.symbolWrapperType);
        }

        // Check for type aliases that may resolve to primitives
        const symbol = type.getSymbol?.();
        if (symbol && symbol.flags & ts.SymbolFlags.TypeAlias) {
            // Type aliases may resolve to primitive types
            const aliasedType = this.checker.getDeclaredTypeOfSymbol(symbol);
            if (aliasedType !== type) {
                return this.getType(aliasedType);
            }
        }

        return Type.unknownType;
    }

    /**
     * Create a union type from TypeScript union type (e.g., string | number)
     * Note: Cache check is done in getType() before calling this method
     */
    private createUnionType(unionType: ts.UnionType, cacheKey: string | number): Type.Union {
        // Shell-cache FIRST to prevent infinite recursion (before resolving constituent types)
        const union = {
            kind: Type.Kind.Union,
            bounds: []
        } as Type.Union;

        this.typeCache.set(cacheKey, union);

        // Now map all constituent types (may recursively reference this union)
        const bounds: Type[] = [];
        for (const constituentType of unionType.types) {
            bounds.push(this.getType(constituentType));
        }

        // Update the bounds in the union we created
        (union as any).bounds = bounds;
        sortBySignature(bounds);

        return union;
    }

    /**
     * Create an intersection type from TypeScript intersection type (e.g., A & B)
     * Note: Cache check is done in getType() before calling this method
     */
    private createIntersectionType(intersectionType: ts.IntersectionType, cacheKey: string | number): Type.Intersection {
        // Shell-cache FIRST to prevent infinite recursion (before resolving constituent types)
        const intersection = {
            kind: Type.Kind.Intersection,
            bounds: []
        } as Type.Intersection;

        this.typeCache.set(cacheKey, intersection);

        // Now map all constituent types (may recursively reference this intersection)
        const bounds: Type[] = [];
        for (const constituentType of intersectionType.types) {
            bounds.push(this.getType(constituentType));
        }

        // Update the bounds in the intersection we created
        (intersection as any).bounds = bounds;

        return intersection;
    }

    /**
     * Create a generic type variable from a TypeScript type parameter.
     * Examples: T, K extends string, V extends keyof T
     * Note: Cache check is done in getType() before calling this method
     */
    private createGenericTypeVariable(typeParam: ts.TypeParameter, cacheKey: string | number): Type.GenericTypeVariable {
        const symbol = typeParam.getSymbol();
        const name = symbol ? symbol.getName() : '?';

        // Shell-cache: Create stub, cache it, then populate (prevents cycles)
        const gtv = {
            kind: Type.Kind.GenericTypeVariable,
            name: name,
            variance: Type.GenericTypeVariable.Variance.Invariant,
            bounds: []
        } as Type.GenericTypeVariable;

        this.typeCache.set(cacheKey, gtv);

        // Get the constraint (upper bound) if it exists
        const constraint = typeParam.getConstraint();
        let bounds: Type[] = [];
        let variance = Type.GenericTypeVariable.Variance.Invariant;

        if (constraint) {
            const boundType = this.getType(constraint);
            // Only add bounds if it's not just "object" (the default constraint)
            if (!(Type.isClass(boundType) && boundType.fullyQualifiedName === 'object')) {
                bounds = [boundType];
                variance = Type.GenericTypeVariable.Variance.Covariant;
            }
        }

        // Update the variance and bounds
        (gtv as any).variance = variance;
        (gtv as any).bounds = bounds;

        return gtv;
    }

    private createEmptyObjectType(): Type.Class {
        return {
            kind: Type.Kind.Class,
            flags: 0,
            classKind: Type.Class.Kind.Interface,
            fullyQualifiedName: OBJECT_TYPE_NAME,
            typeParameters: [],
            annotations: [],
            interfaces: [],
            members: [],
            methods: [],
            toJSON: typeSignatureToJSON
        } as Type.Class;
    }

    private createFunctionType(type: ts.Type, signature: ts.Signature, cacheKey: string | number): Type.Class {
        // Shell-cache: Create stub, cache it, then populate (prevents cycles)
        const functionType = this.createEmptyFunctionType();
        this.typeCache.set(cacheKey, functionType);
        this.functionTypesInProgress.add(type.symbol);
        try {
            this.populateFunctionType(functionType, signature);
        } finally {
            this.functionTypesInProgress.delete(type.symbol);
        }
        return functionType;
    }

    /**
     * Create an empty function type shell with FQN 𝑓.
     * The shell will be populated later to handle circular references.
     */
    private createEmptyFunctionType(): Type.Class {
        return {
            kind: Type.Kind.Class,
            flags: 0,
            classKind: Type.Class.Kind.Interface,
            fullyQualifiedName: FUNCTION_TYPE_NAME,
            typeParameters: [],
            annotations: [],
            interfaces: [],
            members: [],
            methods: [],
            toJSON: typeSignatureToJSON
        } as Type.Class;
    }

    /**
     * Populate a function type with signature information.
     * The function type has generic type parameters for return type (first) and parameter types (subsequent),
     * and contains an apply() method with the matching signature.
     * Since the shell is already in the cache, any recursive references will find it.
     */
    private populateFunctionType(functionClass: Type.Class, signature: ts.Signature): void {
        const returnType = this.getType(this.returnType(signature));
        const parameters = signature.getParameters();
        const parameterTypes: Type[] = [];
        const parameterNames: string[] = [];

        // Get parameter types
        for (const param of parameters) {
            const declaration = param.valueDeclaration || param.declarations?.[0];
            if (declaration) {
                const paramType = this.checker.getTypeOfSymbolAtLocation(param, declaration);
                parameterTypes.push(this.getType(paramType));
                parameterNames.push(param.getName());
            }
        }

        // Build the type parameters list with proper variance:
        // - Return type is covariant (R)
        // - Parameter types are contravariant (P1, P2, ...)
        const typeParameters: Type[] = [];

        // Return type parameter (covariant)
        typeParameters.push({
            kind: Type.Kind.GenericTypeVariable,
            name: 'R',
            variance: Type.GenericTypeVariable.Variance.Covariant,
            bounds: [returnType]
        } as Type.GenericTypeVariable);

        // Parameter type variables (contravariant)
        parameterTypes.forEach((paramType, index) => {
            typeParameters.push({
                kind: Type.Kind.GenericTypeVariable,
                name: `P${index + 1}`,
                variance: Type.GenericTypeVariable.Variance.Contravariant,
                bounds: [paramType]
            } as Type.GenericTypeVariable);
        });

        functionClass.typeParameters = typeParameters;

        // Create the apply() method
        const applyMethod = {
            kind: Type.Kind.Method,
            flags: 0,
            declaringType: functionClass,
            name: 'apply',
            returnType: returnType,
            parameterNames: parameterNames,
            parameterTypes: parameterTypes,
            thrownExceptions: [],
            annotations: [],
            defaultValue: undefined,
            declaredFormalTypeNames: [],
            toJSON: typeSignatureToJSON
        } as Type.Method;

        // Add the apply method to the function class
        functionClass.methods.push(applyMethod);
    }
}
