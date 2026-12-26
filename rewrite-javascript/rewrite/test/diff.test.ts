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
import {execFileSync} from "child_process";
import {existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync} from "fs";
import {tmpdir} from "os";
import {join} from "path";
import {DiffSide, MAX_DIAGNOSTIC_LINES, unifiedDiff} from "../src/diff";

const lines = (count: number, prefix = "l") =>
    Array.from({length: count}, (_, i) => `${prefix}${i + 1}\n`).join("");

const file = (text: string): DiffSide => ({path: "a.ts", text});
const missing: DiffSide = {text: ""};

const cases: Record<string, { before: DiffSide, after: DiffSide, expected: string }> = {
    "a changed line": {
        before: file(lines(10)),
        after: file(lines(10).replace("l5\n", "L5\n")),
        expected: "--- a/a.ts\n+++ b/a.ts\n@@ -2,7 +2,7 @@\n l2\n l3\n l4\n-l5\n+L5\n l6\n l7\n l8\n"
    },
    "distant changes, in separate hunks": {
        before: file(lines(12)),
        after: file(lines(12).replace("l1\n", "").replace("l12\n", "L12\n")),
        expected: "--- a/a.ts\n+++ b/a.ts\n" +
            "@@ -1,4 +1,3 @@\n-l1\n l2\n l3\n l4\n" +
            "@@ -9,4 +8,4 @@\n l9\n l10\n l11\n-l12\n+L12\n"
    },
    "nearby changes, in one hunk": {
        before: file(lines(8)),
        after: file(lines(8).replace("l1\n", "L1\n").replace("l8\n", "L8\n")),
        expected: "--- a/a.ts\n+++ b/a.ts\n" +
            "@@ -1,8 +1,8 @@\n-l1\n+L1\n l2\n l3\n l4\n l5\n l6\n l7\n-l8\n+L8\n"
    },
    "an insertion": {
        before: file("l1\nl2\n"),
        after: file("l1\nnew\nl2\n"),
        expected: "--- a/a.ts\n+++ b/a.ts\n@@ -1,2 +1,3 @@\n l1\n+new\n l2\n"
    },
    "a created file": {
        before: missing,
        after: file("l1\nl2\n"),
        expected: "--- /dev/null\n+++ b/a.ts\n@@ -0,0 +1,2 @@\n+l1\n+l2\n"
    },
    "a deleted file": {
        before: file("l1\nl2\n"),
        after: missing,
        expected: "--- a/a.ts\n+++ /dev/null\n@@ -1,2 +0,0 @@\n-l1\n-l2\n"
    },
    "a lost final newline": {
        before: file("l1\nl2\n"),
        after: file("l1\nl2"),
        expected: "--- a/a.ts\n+++ b/a.ts\n@@ -1,2 +1,2 @@\n l1\n-l2\n+l2\n\\ No newline at end of file\n"
    },
    "a change where neither side ends in a newline": {
        before: file("l1\nl2"),
        after: file("L1\nl2"),
        expected: "--- a/a.ts\n+++ b/a.ts\n@@ -1,2 +1,2 @@\n-l1\n+L1\n l2\n\\ No newline at end of file\n"
    },
    "a changed line ending": {
        before: file("l1\r\nl2\r\n"),
        after: file("l1\nl2\r\n"),
        expected: "--- a/a.ts\n+++ b/a.ts\n@@ -1,2 +1,2 @@\n-l1\r\n+l1\n l2\r\n"
    },
    "a change deep in a long file": {
        before: file(lines(5000)),
        after: file(lines(5000).replace("l4000\n", "L4000\n")),
        expected: "--- a/a.ts\n+++ b/a.ts\n" +
            "@@ -3997,7 +3997,7 @@\n l3997\n l3998\n l3999\n-l4000\n+L4000\n l4001\n l4002\n l4003\n"
    }
};

describe("unified diff", () => {
    test.each(Object.entries(cases))("shows %s", (_, {before, after, expected}) => {
        expect(unifiedDiff(before, after)).toEqual(expected);
    });

    test.each(Object.entries(cases))("git applies %s", (_, {before, after}) => {
        const dir = mkdtempSync(join(tmpdir(), "unified-diff-"));
        try {
            const target = join(dir, "a.ts");
            if (before.path) {
                writeFileSync(target, before.text);
            }
            execFileSync("git", ["-c", "core.autocrlf=false", "apply", "-"],
                {cwd: dir, input: unifiedDiff(before, after), env: {...process.env, GIT_CEILING_DIRECTORIES: tmpdir()}});
            expect(existsSync(target) ? readFileSync(target, "utf8") : undefined)
                .toEqual(after.path ? after.text : undefined);
        } finally {
            rmSync(dir, {recursive: true});
        }
    });

    test("is empty for identical texts", () => {
        expect(unifiedDiff(file(lines(3)), file(lines(3)))).toEqual("");
    });

    test("stops at the line limit and says so", () => {
        const diff = unifiedDiff(file(lines(500, "a")), file(lines(500, "b")), MAX_DIAGNOSTIC_LINES).split("\n");
        expect(diff.slice(0, 4)).toEqual(["--- a/a.ts", "+++ b/a.ts", "@@ -1,500 +1,500 @@", "-a1"]);
        expect(diff.slice(-3)).toEqual(["-a199", "... diff truncated after 200 lines", ""]);
    });

    test("shows everything without a limit, however little the texts share", () => {
        const diff = unifiedDiff(file(lines(40_000, "a")), file(lines(40_000, "b")));
        expect(diff).toContain("\n@@ -1,40000 +1,40000 @@\n-a1\n");
        expect(diff.endsWith("\n+b40000\n")).toBe(true);
    });
});
