import {describe, expect, test} from "vitest";
import * as ts from "typescript";
import * as fs from "node:fs";
import * as path from "node:path";

/**
 * Records every answer the TypeScript checker gives about each source in the relation conformance
 * corpus, so the goldens the Java side reads are the compiler's answers rather than anyone's
 * expectation of them.
 *
 * Each source declares top-level `let` bindings, which are the declarations the relation is asked
 * over. A source states no question of its own: every pair is compared, in both directions for
 * assignability, so a model that cannot see a distinction the source contains has no way to agree
 * by coincidence on the one pair someone thought to check.
 *
 * Set UPDATE_GOLDENS=1 to write the goldens; without it a golden that no longer matches what the
 * compiler says fails here, so neither side can drift from the other.
 */

const ABSENT_MEMBER = "absentMember";

interface RelationFacts {
    feature: string;
    declarations: string[];
    members: string[];
    identical: Record<string, boolean>;
    nullAssignable: Record<string, boolean>;
    assignable: Record<string, boolean>;
    resolves: Record<string, string>;

    /**
     * Each declaration's kind and arity in TypeScript's own vocabulary, so that a type the model
     * recorded as something else is separable from a rule the model applied wrongly to a type it
     * recorded correctly. Stated in TypeScript's terms rather than pre-mapped to the model's, since
     * a kind the model has no node for must register as a difference.
     */
    shapes: Record<string, string>;

    /**
     * The fully qualified name the checker gives each declaration's type, which is what a recipe
     * author writes into a TypeMatcher after reading the source rather than the model. A type with
     * no symbol — a union, a literal, a primitive — is omitted, since there is nothing to spell.
     */
    names: Record<string, string>;

    /**
     * What each declaration's type holds — a type argument, an array's element, a tuple's members —
     * named by a declaration identical to it rather than written out, so the comparison stays off
     * the notation each side writes types in. A shape says a kind and an arity and nothing about
     * contents, so without this a string[] stored as a number[] agrees.
     */
    components: Record<string, string[]>;
}

function nameOf(type: ts.Type, checker: ts.TypeChecker): string {
    const symbol = type.aliasSymbol ?? type.getSymbol();
    if (!symbol || symbol.name === "__type" || symbol.name === "__object") {
        return "";
    }
    return checker.getFullyQualifiedName(symbol);
}

/** A type's kind and arity, without its name: naming conventions differ even where both sides are right. */
function shapeOf(type: ts.Type, checker: ts.TypeChecker): string {
    const flags = type.flags;
    if (flags & ts.TypeFlags.Union) {
        return `union/${(type as ts.UnionType).types.length}`;
    }
    if (flags & ts.TypeFlags.Intersection) {
        return `intersection/${(type as ts.IntersectionType).types.length}`;
    }
    if (flags & ts.TypeFlags.TypeParameter) {
        return "type-parameter";
    }
    if (flags & (ts.TypeFlags.StringLiteral | ts.TypeFlags.NumberLiteral |
                 ts.TypeFlags.BooleanLiteral | ts.TypeFlags.BigIntLiteral)) {
        return "literal";
    }
    if (flags & ts.TypeFlags.Any) return "any";
    if (flags & ts.TypeFlags.Unknown) return "unknown";
    if (flags & ts.TypeFlags.Never) return "never";
    if (flags & ts.TypeFlags.Void) return "void";
    if (flags & ts.TypeFlags.Null) return "null";
    if (flags & ts.TypeFlags.Undefined) return "undefined";
    if (flags & (ts.TypeFlags.String | ts.TypeFlags.Number | ts.TypeFlags.Boolean |
                 ts.TypeFlags.BigInt | ts.TypeFlags.ESSymbol)) {
        return "primitive";
    }
    if (flags & ts.TypeFlags.Object) {
        if (checker.isArrayType(type)) return "array";
        if (checker.isTupleType(type)) {
            return `tuple/${checker.getTypeArguments(type as ts.TypeReference).length}`;
        }
        const args = checker.getTypeArguments(type as ts.TypeReference);
        if (args.length > 0) return `parameterized/${args.length}`;
        const signatures = type.getCallSignatures();
        if (signatures.length > 0) return "function";
        return "class";
    }
    return "other";
}

/** The corpus the Java side also reads, found by walking up rather than assuming a working directory. */
function corpusDirectory(): string {
    let directory = process.cwd();
    for (let depth = 0; depth < 8; depth++) {
        const candidate = path.join(directory, "src", "test", "resources", "testdata", "relation-conformance");
        if (fs.existsSync(candidate)) {
            return candidate;
        }
        directory = path.dirname(directory);
    }
    throw new Error("no src/test/resources/testdata/relation-conformance above " + process.cwd());
}

interface InternalChecker {
    isTypeAssignableTo(source: ts.Type, target: ts.Type): boolean;
    getNullType(): ts.Type;
}

function factsOf(source: string, fileName: string, feature: string): RelationFacts {
    // The options the parser pins for a source with no project of its own, so this compares the
    // model against the compiler under the configuration the model actually parsed with. Asking
    // the compiler under `strict` while the model parses without it would report a configuration
    // mismatch as a difference in the model: without `strictNullChecks` TypeScript itself admits
    // null into a `string`, so the model answering that would be right rather than wrong.
    //
    // Whether a parse can be told the project's strictness is a separate question, and one the
    // parser answers for a real project through its tsconfig.
    const options: ts.CompilerOptions = {
        target: ts.ScriptTarget.Latest,
        module: ts.ModuleKind.Preserve,
        moduleResolution: ts.ModuleResolutionKind.Bundler,
        noEmit: true,
        allowJs: true,
        checkJs: true,
        esModuleInterop: true,
        allowSyntheticDefaultImports: true,
        strict: false,
    };
    const host = ts.createCompilerHost(options);
    const original = host.getSourceFile.bind(host);
    host.getSourceFile = (name, languageVersion, onError, shouldCreate) =>
        name === fileName
            ? ts.createSourceFile(name, source, languageVersion, true)
            : original(name, languageVersion, onError, shouldCreate);
    const program = ts.createProgram([fileName], options, host);
    const checker = program.getTypeChecker();
    const internal = checker as unknown as InternalChecker;
    const file = program.getSourceFile(fileName);
    if (!file) {
        throw new Error("no source file for " + fileName);
    }

    // A source that does not compile produces answers about errors rather than about types. An
    // unresolvable name is reported by a compiler as an error type that still has a kind and an
    // arity, and by the model as Unknown, and that divergence says nothing about either. A missing
    // import in the C# corpus was read as the model failing to represent a nested generic before
    // its generator asserted this.
    const errors = ts.getPreEmitDiagnostics(program, file)
        .filter(d => d.category === ts.DiagnosticCategory.Error)
        .map(d => ts.flattenDiagnosticMessageText(d.messageText, " "));
    if (errors.length > 0) {
        throw new Error(`${feature} must compile, so the questions asked of it are about types `
            + `and not about errors: ${errors.join("; ")}`);
    }

    const declared = new Map<string, ts.Type>();
    const members = new Set<string>([ABSENT_MEMBER]);
    file.forEachChild(node => {
        if (ts.isVariableStatement(node)) {
            for (const declaration of node.declarationList.declarations) {
                if (ts.isIdentifier(declaration.name)) {
                    declared.set(declaration.name.text, checker.getTypeAtLocation(declaration.name));
                }
            }
        }
    });

    // Every name the source declares as a member of anything, so a selector on any declaration is
    // asked about every one of them, plus one the source never declares.
    const collectMembers = (node: ts.Node) => {
        if ((ts.isPropertySignature(node) || ts.isPropertyDeclaration(node) ||
             ts.isMethodSignature(node) || ts.isMethodDeclaration(node) ||
             ts.isGetAccessor(node)) && node.name && ts.isIdentifier(node.name)) {
            members.add(node.name.text);
        }
        ts.forEachChild(node, collectMembers);
    };
    collectMembers(file);

    const names = [...declared.keys()].sort();
    const memberNames = [...members].sort();
    const facts: RelationFacts = {
        feature,
        declarations: names,
        shapes: Object.fromEntries(names.map(name => [name, shapeOf(declared.get(name)!, checker)])),
        components: Object.fromEntries(names
            .map(name => [name, (checker.getTypeArguments(declared.get(name)! as ts.TypeReference)
                ?? []).map(part => names.find(candidate => {
                    const other = declared.get(candidate)!;
                    return internal.isTypeAssignableTo(part, other) &&
                        internal.isTypeAssignableTo(other, part);
                }) ?? "")])
            .filter(([, parts]) => (parts as string[]).length > 0),
        ),
        names: Object.fromEntries(names
            .map(name => [name, nameOf(declared.get(name)!, checker)])
            .filter(([, qualified]) => qualified !== "")),
        members: memberNames,
        identical: {},
        nullAssignable: {},
        assignable: {},
        resolves: {},
    };

    const nullType = internal.getNullType();
    for (const name of names) {
        const type = declared.get(name)!;
        facts.nullAssignable[name] = internal.isTypeAssignableTo(nullType, type);
        for (const member of memberNames) {
            facts.resolves[name + "." + member] = ownerOfMemberNamed(checker, type, member);
        }
    }

    for (const left of names) {
        for (const right of names) {
            if (left < right) {
                // TypeScript is structural and has no nominal identity, so two types are the same
                // type exactly when each is assignable to the other.
                facts.identical[left + "|" + right] =
                    internal.isTypeAssignableTo(declared.get(left)!, declared.get(right)!) &&
                    internal.isTypeAssignableTo(declared.get(right)!, declared.get(left)!);
            }
            if (left !== right) {
                facts.assignable[left + "->" + right] =
                    internal.isTypeAssignableTo(declared.get(left)!, declared.get(right)!);
            }
        }
    }

    return facts;
}

/**
 * The named type declaring the member of this name on `type`, or the empty string when none does.
 * A structural type has no name to give, so a member reached through one records the empty string
 * too — which is what a model naming every owner has no counterpart for.
 */
function ownerOfMemberNamed(checker: ts.TypeChecker, type: ts.Type, member: string): string {
    const property = checker.getPropertyOfType(type, member);
    if (!property) {
        return "";
    }
    const declaration = property.declarations?.[0];
    if (!declaration) {
        return "";
    }
    const parent = declaration.parent;
    if ((ts.isInterfaceDeclaration(parent) || ts.isClassDeclaration(parent)) && parent.name) {
        return parent.name.text;
    }
    return "";
}

describe("the compiler's answers are recorded", () => {
    const directory = corpusDirectory();
    const cases = fs.readdirSync(directory).filter(name => name.endsWith(".ts")).sort();
    expect(cases.length).toBeGreaterThan(0);

    for (const caseFile of cases) {
        const caseName = caseFile.replace(/\.ts$/, "");
        test(caseName, () => {
            const sourcePath = path.join(directory, caseFile);
            const goldenPath = path.join(directory, caseName + ".json");
            const source = fs.readFileSync(sourcePath, "utf8");

            let feature = caseName;
            if (fs.existsSync(goldenPath)) {
                const prior = JSON.parse(fs.readFileSync(goldenPath, "utf8")) as Partial<RelationFacts>;
                if (prior.feature) {
                    feature = prior.feature;
                }
            }

            const actual = factsOf(source, caseFile, feature);

            if (process.env.UPDATE_GOLDENS) {
                fs.writeFileSync(goldenPath, JSON.stringify(actual, null, 2) + "\n");
                return;
            }

            expect(fs.existsSync(goldenPath),
                `${caseName}.json is missing; run with UPDATE_GOLDENS=1 to write it`).toBe(true);
            expect(actual).toEqual(JSON.parse(fs.readFileSync(goldenPath, "utf8")));
        });
    }
});
