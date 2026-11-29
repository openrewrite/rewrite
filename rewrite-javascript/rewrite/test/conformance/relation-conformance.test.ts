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
