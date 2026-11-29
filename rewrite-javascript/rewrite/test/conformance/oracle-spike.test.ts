import {describe, expect, test} from "vitest";
import * as ts from "typescript";

/**
 * Whether the TypeScript checker can be asked the questions a conformance corpus needs, before a
 * corpus is built on it. Assignability is `isTypeAssignableTo`, which is internal API reached
 * through a cast; nothing public answers it, and a corpus comparing a type model against the
 * language has no other arbiter.
 */
describe("the checker answers assignability and identity", () => {
    const source = `
        let text: string = "";
        let nullableText: string | null = null;
        let aNumber: number = 1;
        let literal: "a" = "a";
        let widened: string = "a";
        let anything: any = 1;
        let unknownValue: unknown = 1;
        let nothing: never = undefined as never;
        let readOnlyNumbers: readonly number[] = [];
        let numbers: number[] = [];
    `;

    function checkerFor(code: string) {
        const fileName = "probe.ts";
        const compilerOptions: ts.CompilerOptions = {
            strict: true,
            strictNullChecks: true,
            target: ts.ScriptTarget.ES2022,
            lib: ["lib.es2022.d.ts"],
        };
        const host = ts.createCompilerHost(compilerOptions);
        const original = host.getSourceFile.bind(host);
        host.getSourceFile = (name, languageVersion, onError, shouldCreate) =>
            name === fileName
                ? ts.createSourceFile(name, code, languageVersion, true)
                : original(name, languageVersion, onError, shouldCreate);
        const program = ts.createProgram([fileName], compilerOptions, host);
        return {
            checker: program.getTypeChecker(),
            file: program.getSourceFile(fileName)!,
        };
    }

    test("isTypeAssignableTo is reachable and answers as the language does", () => {
        const {checker, file} = checkerFor(source);
        const internal = checker as unknown as {
            isTypeAssignableTo(a: ts.Type, b: ts.Type): boolean;
        };
        expect(typeof internal.isTypeAssignableTo).toBe("function");

        const types = new Map<string, ts.Type>();
        file.forEachChild(node => {
            if (ts.isVariableStatement(node)) {
                for (const declaration of node.declarationList.declarations) {
                    if (ts.isIdentifier(declaration.name)) {
                        types.set(declaration.name.text, checker.getTypeAtLocation(declaration.name));
                    }
                }
            }
        });
        expect([...types.keys()]).toContain("text");
        expect([...types.keys()]).toContain("nullableText");

        const assignable = (from: string, to: string) =>
            internal.isTypeAssignableTo(types.get(from)!, types.get(to)!);

        // A union including null accepts a string; the reverse does not hold under strictNullChecks.
        expect(assignable("text", "nullableText")).toBe(true);
        expect(assignable("nullableText", "text")).toBe(false);

        // A literal type is narrower than the primitive it widens to.
        expect(assignable("literal", "widened")).toBe(true);
        expect(assignable("widened", "literal")).toBe(false);

        // any assigns in both directions; unknown accepts everything and is accepted by nothing.
        expect(assignable("text", "anything")).toBe(true);
        expect(assignable("anything", "text")).toBe(true);
        expect(assignable("text", "unknownValue")).toBe(true);
        expect(assignable("unknownValue", "text")).toBe(false);

        // never is uninhabited and below every type — a genuine bottom, which Java has none of.
        expect(assignable("nothing", "text")).toBe(true);
        expect(assignable("nothing", "aNumber")).toBe(true);

        // readonly arrays accept a mutable array and not the reverse.
        expect(assignable("numbers", "readOnlyNumbers")).toBe(true);
        expect(assignable("readOnlyNumbers", "numbers")).toBe(false);
    });
});
