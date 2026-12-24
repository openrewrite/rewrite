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

const CONTEXT_LINES = 3;

/** Beyond this many line pairs, a diff deletes every old line and inserts every new one instead of aligning them. */
const MAX_LCS_CELLS = 4_000_000;

/** For a diff that travels to the JVM in a `ParseError`, where a file printed wrong throughout would be a huge message. */
export const MAX_DIAGNOSTIC_LINES = 200;

export interface DiffSide {
    /** Absent when the file does not exist on this side. */
    path?: string;
    text: string;
}

interface Edit {
    sign: " " | "-" | "+";
    line: string;
}

/**
 * A git-style unified diff, or the empty string for identical texts. Past `maxLines` lines below the file headers, the
 * rest is replaced by a note.
 */
export function unifiedDiff(before: DiffSide, after: DiffSide, maxLines: number = Infinity): string {
    if (before.text === after.text) {
        return "";
    }
    const edits = computeEdits(splitLines(before.text), splitLines(after.text));
    const body: string[] = [];
    let next = 0;
    let beforeLine = 0;
    let afterLine = 0;
    for (const {start, end} of hunks(edits)) {
        // Only context lies between hunks
        beforeLine += start - next;
        afterLine += start - next;
        const hunk = edits.slice(start, end);
        const beforeCount = hunk.filter(e => e.sign !== "+").length;
        const afterCount = hunk.filter(e => e.sign !== "-").length;
        body.push(`@@ -${range(beforeLine, beforeCount)} +${range(afterLine, afterCount)} @@`);
        for (const {sign, line} of hunk) {
            body.push(sign + line);
        }
        beforeLine += beforeCount;
        afterLine += afterCount;
        next = end;
    }
    if (body.length > maxLines) {
        body.length = maxLines;
        body.push(`... diff truncated after ${maxLines} lines`);
    }
    return [
        `--- ${before.path === undefined ? "/dev/null" : `a/${before.path}`}`,
        `+++ ${after.path === undefined ? "/dev/null" : `b/${after.path}`}`,
        ...body
    ].join("\n") + "\n";
}

/** Git numbers a side that has no lines in the hunk by the line before it. */
function range(linesBefore: number, count: number): string {
    return `${count === 0 ? linesBefore : linesBefore + 1},${count}`;
}

/** A last line without a newline carries git's marker, so that it differs from the same line with one. */
function splitLines(text: string): string[] {
    const lines = text.split("\n");
    const last = lines.pop()!;
    if (last !== "") {
        lines.push(`${last}\n\\ No newline at end of file`);
    }
    return lines;
}

function computeEdits(a: string[], b: string[]): Edit[] {
    let start = 0;
    while (start < a.length && start < b.length && a[start] === b[start]) {
        start++;
    }
    let aEnd = a.length;
    let bEnd = b.length;
    while (aEnd > start && bEnd > start && a[aEnd - 1] === b[bEnd - 1]) {
        aEnd--;
        bEnd--;
    }

    const edits: Edit[] = [];
    const add = (sign: Edit["sign"], lines: string[], from: number, to: number) => {
        for (let i = from; i < to; i++) {
            edits.push({sign, line: lines[i]});
        }
    };
    add(" ", a, 0, start);
    let i = start;
    let j = start;
    const stride = bEnd - start + 1;
    if ((aEnd - start) * (bEnd - start) <= MAX_LCS_CELLS) {
        // lcs[cell(i, j)] is the length of the longest common subsequence of a[i..aEnd) and b[j..bEnd)
        const lcs = new Uint32Array((aEnd - start + 1) * stride);
        const cell = (i: number, j: number) => (i - start) * stride + j - start;
        for (let i = aEnd - 1; i >= start; i--) {
            for (let j = bEnd - 1; j >= start; j--) {
                lcs[cell(i, j)] = a[i] === b[j] ?
                    lcs[cell(i + 1, j + 1)] + 1 :
                    Math.max(lcs[cell(i + 1, j)], lcs[cell(i, j + 1)]);
            }
        }
        while (i < aEnd && j < bEnd) {
            if (a[i] === b[j]) {
                edits.push({sign: " ", line: a[i++]});
                j++;
            } else if (lcs[cell(i + 1, j)] >= lcs[cell(i, j + 1)]) {
                edits.push({sign: "-", line: a[i++]});
            } else {
                edits.push({sign: "+", line: b[j++]});
            }
        }
    }
    add("-", a, i, aEnd);
    add("+", b, j, bEnd);
    add(" ", a, aEnd, a.length);
    return edits;
}

/** The stretches of `edits` to show: each change with its context, joined where those meet. */
function hunks(edits: Edit[]): { start: number, end: number }[] {
    const found: { start: number, end: number }[] = [];
    edits.forEach((edit, i) => {
        if (edit.sign === " ") {
            return;
        }
        const start = Math.max(0, i - CONTEXT_LINES);
        const end = Math.min(edits.length, i + CONTEXT_LINES + 1);
        const last = found[found.length - 1];
        if (last && start <= last.end) {
            last.end = end;
        } else {
            found.push({start, end});
        }
    });
    return found;
}
