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
import {ExecutionContext, foundSearchResult, isSourceFile, markupWarn, SourceFile, Tree, TreeVisitor} from "../../src";
import {fromVisitor, RecipeSpec, SourceSpec, unchangedWithWarning} from "../../src/test";
import {npm, packageJson, packageLockJson, typescript} from "../../src/javascript";
import {Json, json} from "../../src/json";
import {PlainText, text} from "../../src/text";
import {withDir} from "tmp-promise";

const REJECTED = "edits were not made: npm rejects this edit (ERESOLVE): could not resolve";
const OUTDATED = "the lock file is outdated";

const PACKAGE_JSON = `{
  "name": "app",
  "version": "1.0.0"
}
`;
const LOCK = `{
  "name": "app",
  "version": "1.0.0",
  "lockfileVersion": 3,
  "packages": {}
}
`;

function run(edit: (sourceFile: any) => SourceFile, ...specs: Parameters<RecipeSpec["rewriteRun"]>): Promise<void> {
    const spec = new RecipeSpec();
    spec.recipe = fromVisitor(new class extends TreeVisitor<Tree, ExecutionContext> {
        async visit<R extends Tree>(tree: Tree): Promise<R | undefined> {
            return (isSourceFile(tree) ? edit(tree) : tree) as R;
        }
    });
    return spec.rewriteRun(...specs);
}

async function failure(run: Promise<void>): Promise<string> {
    return run.then(() => "", (e: Error) => e.message);
}

describe("unchangedWithWarning", () => {
    const warn = <T extends SourceFile>(sourceFile: T) => markupWarn(sourceFile, REJECTED);

    test.each<[string, SourceSpec<any>]>([
        ["JSON", packageJson(PACKAGE_JSON)],
        ["TypeScript", typescript(`const a = 1;`)],
        ["plain text", text("hello")],
        ["indented", json(`
            {
              "a": 1
            }
            `)]
    ])("passes for an unchanged %s source with the expected warning", (_, source) =>
        run(warn, unchangedWithWarning(source, "npm rejects this edit (ERESOLVE)")));

    test("passes inside npm()", () => withDir(async repo => {
        await run(warn, npm(repo.path,
            unchangedWithWarning(packageJson(PACKAGE_JSON), "npm rejects this edit (ERESOLVE)"),
            unchangedWithWarning(packageLockJson(LOCK), "npm rejects this edit (ERESOLVE)")
        ));
    }, {unsafeCleanup: true}));

    test("fails inside npm()", () => withDir(async repo => {
        expect(await failure(run(
            sourceFile => sourceFile.sourcePath === "package.json" ? warn(sourceFile) : sourceFile,
            npm(repo.path,
                unchangedWithWarning(packageJson(PACKAGE_JSON), "ERESOLVE"),
                unchangedWithWarning(packageLockJson(LOCK), "ERESOLVE")
            )
        ))).toMatch(/^Expected package-lock\.json to keep its text .*\n {2}ERESOLVE\nThe recipe put no warning in front of it\.$/);
    }, {unsafeCleanup: true}));

    test("fails without a warning", async () => {
        expect(await failure(run(sourceFile => sourceFile, unchangedWithWarning(packageJson(PACKAGE_JSON), "ERESOLVE")))).toBe(
            `Expected package.json to keep its text and get 1 warning in front of it, containing:
  ERESOLVE
The recipe put no warning in front of it.`);
    });

    test("fails for a warning without the expected message", async () => {
        expect(await failure(run(warn, unchangedWithWarning(packageJson(PACKAGE_JSON), "EBADENGINE")))).toBe(
            `Expected package.json to keep its text and get 1 warning in front of it, containing:
  EBADENGINE
The recipe put 1 warning in front of it:
  ${REJECTED}`);
    });

    test("fails with a diff for changed text", async () => {
        expect(await failure(run(
            (sourceFile: PlainText) => warn({...sourceFile, text: "one\n2\nthree\n"}),
            unchangedWithWarning({...text("one\ntwo\nthree\n"), path: "a.txt"}, "ERESOLVE")
        ))).toBe(
            `Expected a.txt to keep its text and get 1 warning in front of it, containing:
  ERESOLVE
The recipe changed the text:
--- a/a.txt
+++ b/a.txt
@@ -1,3 +1,3 @@
 one
-two
+2
 three
`);
    });

    test("reports a missing warning and changed text together", async () => {
        const message = await failure(run(
            (sourceFile: PlainText) => ({...sourceFile, text: "bye"}),
            unchangedWithWarning(text("hello"), "ERESOLVE")
        ));
        expect(message).toContain("The recipe put no warning in front of it.");
        expect(message).toContain("-hello");
        expect(message).toContain("+bye");
    });

    test("fails for a warning or another marker elsewhere in the file", async () => {
        const inside = await failure(run(
            (document: Json.Document) => ({...document, value: warn(document.value as any)}) as SourceFile,
            unchangedWithWarning(packageJson(PACKAGE_JSON), "ERESOLVE")
        ));
        expect(inside).toContain("The recipe put no warning in front of it.");
        expect(inside).toContain(`+/*~~(${REJECTED})~~>*/{`);

        expect(await failure(run(
            sourceFile => foundSearchResult(warn(sourceFile), "found"),
            unchangedWithWarning(packageJson(PACKAGE_JSON), "ERESOLVE")
        ))).toContain("+/*~~(found)~~>*/{");
    });

    describe("with more than one warning", () => {
        const warnTwice = (sourceFile: SourceFile) => markupWarn(warn(sourceFile), OUTDATED);

        test("passes when each is expected, in order", () =>
            run(warnTwice, unchangedWithWarning(packageJson(PACKAGE_JSON), "ERESOLVE", "outdated")));

        test.each([
            ["one is not expected", ["ERESOLVE"]],
            ["they are in another order", ["outdated", "ERESOLVE"]],
            ["another is expected", ["ERESOLVE", "outdated", "EBADENGINE"]]
        ])("fails when %s", async (_, [first, ...others]) => {
            expect(await failure(run(warnTwice, unchangedWithWarning(packageJson(PACKAGE_JSON), first, ...others))))
                .toContain(`The recipe put 2 warnings in front of it:\n  ${REJECTED}\n  ${OUTDATED}`);
        });
    });

    test("runs the afterRecipe of the spec it wraps", async () => {
        const seen: string[] = [];
        await run(warn, unchangedWithWarning({
            ...packageJson(PACKAGE_JSON),
            afterRecipe: document => {
                seen.push(document.sourcePath);
            }
        }, "ERESOLVE"));
        expect(seen).toEqual(["package.json"]);
    });

    test.each<[string, SourceSpec<any>]>([
        ["an after", json("{}", "[]")],
        ["a null after", json("{}", null)],
        ["no before", json(null)]
    ])("rejects a spec with %s", (_, source) => {
        expect(() => unchangedWithWarning(source, "ERESOLVE")).toThrow(/needs a spec with a before and no after/);
    });
});
