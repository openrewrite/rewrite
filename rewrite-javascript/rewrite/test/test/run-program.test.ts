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
import {
    expectDifferentBehavior,
    expectSameBehavior,
    fromVisitor,
    RecipeSpec,
    runProgram,
    unsupportedRuntime
} from "../../src/test";
import {ExecutionContext, Recipe} from "../../src";
import {J} from "../../src/java";
import {javascript, JavaScriptVisitor, typescript} from "../../src/javascript";

function replaceLiteral(from: string, to: string): Recipe {
    return fromVisitor(new class extends JavaScriptVisitor<ExecutionContext> {
        protected override async visitLiteral(literal: J.Literal, _p: ExecutionContext): Promise<J | undefined> {
            return literal.valueSource === from ? {...literal, valueSource: to, value: Number(to)} as J.Literal : literal;
        }
    });
}

const supported = unsupportedRuntime() === undefined;

describe.runIf(!supported)("on a Node that cannot run programs", () => {
    test("running a program fails, naming the Node it needs", async () => {
        // when
        const run = runProgram(`console.log(1)`);

        // then
        await expect(run).rejects.toThrow(/^Running programs needs Node 24 or later/);
    });

    test("a source that opts into preservesBehavior fails", async () => {
        const spec = new RecipeSpec();
        spec.recipe = replaceLiteral("0x10", "16");
        await expect(spec.rewriteRun({
            //language=typescript
            ...typescript(
                `console.log(0x10 + 1)`,
                `console.log(16 + 1)`
            ),
            preservesBehavior: true
        })).rejects.toThrow(/^Running programs needs Node 24 or later/);
    });
});

describe.runIf(supported)("runProgram", () => {
    test("logs what the program prints, inspected", async () => {
        // when
        const run = await runProgram(`
            console.log('a', -0, NaN, undefined, {x: [1]});
            console.error(new Map([[1, 2]]));
        `);

        // then
        expect(run).toEqual({log: ["'a' -0 NaN undefined { x: [ 1 ] }", "error: Map(1) { 1 => 2 }"]});
    });

    test("an uncaught error ends the program", async () => {
        // when
        const run = await runProgram(`
            console.log(1);
            null.x;
            console.log(2);
        `);

        // then
        expect(run).toEqual({log: ["1"], thrown: "TypeError: Cannot read properties of null (reading 'x')"});
    });

    test("an infinite loop times out", async () => {
        // when
        const run = await runProgram(`while (true) {}`, {timeout: 100});

        // then
        expect(run.thrown).toEqual("Error: Script execution timed out after 100ms");
    });

    test("an infinite chain of microtasks times out", async () => {
        // when
        const run = await runProgram(`(function f() { Promise.resolve().then(f); })();`, {timeout: 100});

        // then
        expect(run.thrown).toEqual("Error: Script execution timed out after 100ms");
    });

    test("awaits top-level await, microtasks and timers in the order of a virtual clock", async () => {
        // when
        const run = await runProgram(`
            setTimeout(() => console.log('timeout 20'), 20);
            setTimeout(() => console.log('timeout 10'), 10);
            setImmediate(() => console.log('immediate'));
            queueMicrotask(() => console.log('microtask'));
            await new Promise(resolve => setTimeout(resolve, 15));
            console.log('awaited');
            let ticks = 0;
            const interval = setInterval(() => {
                console.log('tick', ++ticks);
                if (ticks === 2) clearInterval(interval);
            }, 100);
        `);

        // then
        expect(run.log).toEqual(["'microtask'", "'immediate'", "'timeout 10'", "'awaited'", "'timeout 20'",
            "'tick' 1", "'tick' 2"]);
        expect(run.thrown).toBeUndefined();
    });

    test("a timer that never stops ends the program", async () => {
        // when
        const run = await runProgram(`setInterval(() => {}, 1);`, {maxTimerCallbacks: 50});

        // then
        expect(run.thrown).toEqual("Error: Timers still pending after 50 callbacks");
    });

    test("an unhandled rejection is the program's uncaught error, not the test's", async () => {
        // when
        const run = await runProgram(`
            console.log('before');
            Promise.reject(new RangeError('dangling'));
            setTimeout(() => console.log('never'), 1);
        `);

        // then
        expect(run).toEqual({log: ["'before'"], thrown: "RangeError: dangling"});
    });

    test("a rejection of the entry module is its uncaught error", async () => {
        // when
        const run = await runProgram(`
            await null;
            throw 'not an error';
        `);

        // then
        expect(run.thrown).toEqual("'not an error'");
    });

    test("a script keeps sloppy mode, which TypeScript would make strict", async () => {
        // when
        const sloppy = await runProgram(`undeclared = 1; console.log(undeclared);`, {entry: "index.js"});
        const strict = await runProgram(`'use strict'; undeclared = 1;`, {entry: "index.js"});

        // then
        expect(sloppy).toEqual({log: ["1"]});
        expect(strict.thrown).toEqual("ReferenceError: undeclared is not defined");
    });

    test("a script's top-level declarations are properties of the global object, a module's are not", async () => {
        // given
        const program = `var x = 1; console.log(globalThis.x, typeof require);`;

        // when
        const script = await runProgram(program);
        const module = await runProgram(`${program} export {};`);
        const awaiting = await runProgram(`${program} await null;`);

        // then
        expect(script).toEqual({log: ["1 'function'"]});
        expect(module).toEqual({log: ["undefined 'function'"]});
        expect(awaiting).toEqual({log: ["undefined 'function'"]});
    });

    test("an ES module is strict", async () => {
        // when
        const run = await runProgram(`export {}; undeclared = 1;`);

        // then
        expect(run.thrown).toEqual("ReferenceError: undeclared is not defined");
    });

    test("syntax that TypeScript would mend is a SyntaxError", async () => {
        // when
        const missingInitializer = await runProgram(`const x;`, {entry: "index.js"});
        const typeInJavaScript = await runProgram(`const x: number = 1;`, {entry: "index.js"});
        const unparsable = await runProgram(`let = ;`);

        // then
        expect(missingInitializer.thrown).toEqual("SyntaxError: Missing initializer in const declaration");
        expect(typeInJavaScript.thrown).toEqual("SyntaxError: Type annotations can only be used in TypeScript files. (index.js)");
        expect(unparsable.thrown).toEqual("SyntaxError: Expression expected. (index.ts)");
    });

    test("injected modules, by default, namespace and named import and by require", async () => {
        // given
        const lodash = {chunk: (a: unknown[], n: number) => [a.slice(0, n), a.slice(n)]};
        const moment = Object.assign(() => "now", {version: "2.30.1"});

        // when
        const run = await runProgram(`
            import _ from 'lodash';
            import * as lo from 'lodash';
            import {chunk} from 'lodash';
            import moment from 'moment';
            const required = require('lodash');
            console.log(_.chunk([1, 2, 3], 2), lo.chunk([1], 1), chunk === required.chunk, moment(), moment.version);
        `, {modules: {lodash, moment}});

        // then
        expect(run).toEqual({log: ["[ [ 1, 2 ], [ 3 ] ] [ [ 1 ], [] ] true 'now' '2.30.1'"]});
    });

    test("the program's other modules, by relative path, with JSON and a cycle", async () => {
        // when
        const run = await runProgram({
            "src/main.ts": `
                import {greet} from './greet.js';
                import config from '../config.json';
                console.log(greet(config.name));
            `,
            "src/greet.ts": `
                import {suffix} from './util';
                export const greet = (name: string) => \`hello \${name}\${suffix()}\`;
            `,
            "src/util/index.ts": `
                import * as greet from '../greet';
                export const suffix = () => typeof greet.greet === 'function' ? '!' : '?';
            `,
            "config.json": `{"name": "world"}`
        });

        // then
        expect(run).toEqual({log: ["'hello world!'"]});
    });

    test("a module that is neither injected nor in the program cannot be found", async () => {
        // when
        const run = await runProgram(`import * as fs from 'fs'; console.log(fs);`);

        // then
        expect(run.thrown).toEqual("Error: Cannot find module 'fs' from 'index.ts'");
    });

    test("extra globals and a custom format", async () => {
        // when
        const run = await runProgram(`console.log(answer, 'text')`, {
            globals: {answer: 42},
            format: value => typeof value === 'string' ? value : JSON.stringify(value)
        });

        // then
        expect(run).toEqual({log: ["42 text"]});
    });
});

describe.runIf(supported)("expectSameBehavior and expectDifferentBehavior", () => {
    test("a variant that behaves the same", async () => {
        // when
        const result = expectSameBehavior(
            `console.log([1, 2, 3].map(x => x * 2))`,
            `console.log([1, 2, 3].map(function (x) { return x + x; }))`
        );

        // then
        await expect(result).resolves.toBeUndefined();
    });

    test("a variant that logs otherwise", async () => {
        // when
        const same = expectSameBehavior(`console.log(0 === -0)`, `console.log(Object.is(0, -0))`);
        const different = expectDifferentBehavior(`console.log(0 === -0)`, `console.log(Object.is(0, -0))`);

        // then
        await expect(same).rejects.toThrow(/Expected the programs to behave the same\.\nBefore logged:\n {2}true\n\nAfter logged:\n {2}false/);
        await expect(different).resolves.toBeUndefined();
    });

    test("a variant that logs the same is not different", async () => {
        // when
        const result = expectDifferentBehavior(`console.log(1 + 1)`, `console.log(2)`);

        // then
        await expect(result).rejects.toThrow(/Expected the programs to behave differently, but both logged:\n {2}2/);
    });

    test("an uncaught error fails either side", async () => {
        // when
        const before = expectSameBehavior(`console.log(1); undefined.x`, `console.log(1)`);
        const after = expectDifferentBehavior(`console.log(1)`, `console.log(1); undefined.x`);

        // then
        await expect(before).rejects.toThrow(/^Uncaught TypeError: Cannot read properties of undefined \(reading 'x'\), after logging:\n {2}1/);
        await expect(after).rejects.toThrow(/^Uncaught TypeError/);
    });

    test("a program that logs nothing has nothing to compare", async () => {
        // when
        const result = expectSameBehavior(`const x = 1`, `const x = 2`);

        // then
        await expect(result).rejects.toThrow(/^The program logged nothing to compare/);
    });

    test("an infinite loop fails", async () => {
        // when
        const result = expectSameBehavior(`console.log(1)`, `console.log(1); for (;;) {}`, {timeout: 100});

        // then
        await expect(result).rejects.toThrow(/^Uncaught Error: Script execution timed out after 100ms/);
    });
});

describe.runIf(supported)("preservesBehavior", () => {
    test("a recipe that keeps the behavior", () => {
        const spec = new RecipeSpec();
        spec.recipe = replaceLiteral("0x10", "16");
        return spec.rewriteRun({
            //language=typescript
            ...typescript(
                `console.log(0x10 + 1)`,
                `console.log(16 + 1)`
            ),
            preservesBehavior: true
        });
    });

    test("a recipe that changes the behavior", async () => {
        const spec = new RecipeSpec();
        spec.recipe = replaceLiteral("16", "17");
        await expect(spec.rewriteRun({
            //language=typescript
            ...typescript(
                `console.log(16 + 1)`,
                `console.log(17 + 1)`
            ),
            preservesBehavior: true
        })).rejects.toThrow(/Before logged:\n {2}17\n\nAfter logged:\n {2}18/);
    });

    test("a source that does not opt in is not run", () => {
        const spec = new RecipeSpec();
        spec.recipe = replaceLiteral("16", "17");
        return spec.rewriteRun(
            //language=typescript
            typescript(
                `console.log(16 + 1)`,
                `console.log(17 + 1)`
            )
        );
    });

    test("the entry runs with the run's other sources, changed and unchanged", () => {
        const spec = new RecipeSpec();
        spec.recipe = replaceLiteral("0x10", "16");
        return spec.rewriteRun(
            {
                //language=javascript
                ...javascript(
                    `
                    import {base} from './base.js';
                    console.log(base + 1);
                    `
                ),
                path: "main.js",
                preservesBehavior: true
            },
            {
                //language=javascript
                ...javascript(
                    `export const base = 0x10;`,
                    `export const base = 16;`
                ),
                path: "base.js"
            }
        );
    });

    test("a change in another source that the entry imports changes its behavior", async () => {
        const spec = new RecipeSpec();
        spec.recipe = replaceLiteral("16", "17");
        await expect(spec.rewriteRun(
            {
                //language=javascript
                ...javascript(
                    `
                    import {base} from './base.js';
                    console.log(base + 1);
                    `
                ),
                path: "main.js",
                preservesBehavior: true
            },
            {
                //language=javascript
                ...javascript(
                    `export const base = 16;`,
                    `export const base = 17;`
                ),
                path: "base.js"
            }
        )).rejects.toThrow(/Before logged:\n {2}17\n\nAfter logged:\n {2}18/);
    });

    test("the spec's modules, extended by the source's", () => {
        const spec = new RecipeSpec();
        spec.recipe = replaceLiteral("0x10", "16");
        spec.runProgramOptions = {modules: {math: {double: (x: number) => 2 * x}}};
        return spec.rewriteRun({
            //language=typescript
            ...typescript(
                `
                import {double} from 'math';
                import {inc} from 'inc';
                console.log(inc(double(0x10)));
                `,
                `
                import {double} from 'math';
                import {inc} from 'inc';
                console.log(inc(double(16)));
                `
            ),
            preservesBehavior: {modules: {inc: {inc: (x: number) => x + 1}}}
        });
    });

    test("an entry that logs nothing fails", async () => {
        const spec = new RecipeSpec();
        spec.recipe = replaceLiteral("0x10", "16");
        await expect(spec.rewriteRun({
            //language=typescript
            ...typescript(
                `const x = 0x10;`,
                `const x = 16;`
            ),
            preservesBehavior: true
        })).rejects.toThrow(/^The program logged nothing to compare/);
    });
});
