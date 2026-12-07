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
import {Cursor} from "../../src/tree";
import {J} from "../../src/java";
import {
    isEsModule,
    isStrictCode,
    isUseStrict,
    JavaScriptParser,
    JavaScriptVisitor,
    JS,
    sourceFileCache
} from "../../src/javascript";

const parser = new JavaScriptParser({sourceFileCache});

async function parse(source: string, sourcePath = 'test.js'): Promise<JS.CompilationUnit> {
    const cu = (await parser.parse({text: source, sourcePath}).next()).value;
    expect(cu?.kind).toBe(JS.Kind.CompilationUnit);
    return cu as JS.CompilationUnit;
}

async function strictAtAnchor(source: string, sourcePath?: string): Promise<boolean> {
    const results: boolean[] = [];
    await new class extends JavaScriptVisitor<undefined> {
        override async visitMethodInvocation(method: J.MethodInvocation, p: undefined): Promise<J | undefined> {
            if (method.name.simpleName === 'anchor') {
                results.push(isStrictCode(this.cursor));
            }
            return super.visitMethodInvocation(method, p);
        }
    }().visit(await parse(source, sourcePath), undefined);
    expect(results).toHaveLength(1);
    return results[0];
}

describe('isEsModule', () => {
    test.each([
        ['test.mjs', 'anchor();', true],
        ['test.mts', 'anchor();', true],
        ['test.js', 'anchor();', false],
        ['test.ts', 'anchor();', false],
        ['test.tsx', 'anchor();', false],
        ['test.cjs', 'module.exports = {}; anchor();', false],
        ['test.cts', 'const fs = require("fs"); anchor();', false],
        ['test.js', 'import "fs"; anchor();', true],
        ['test.js', 'export {}; anchor();', true],
        ['test.js', 'export const value = 1; anchor();', true],
        ['test.ts', 'import type {Stats} from "fs"; anchor();', true],
        ['test.ts', 'export type Value = string; anchor();', true],
        ['test.js', 'await Promise.resolve(); anchor();', true],
        ['test.js', 'import("fs"); anchor();', false],
        ['test.js', 'async function f() { await Promise.resolve(); } anchor();', false],
        ['test.js', '"use strict"; anchor();', false],
    ])('%s: %s → %s', async (sourcePath, source, expected) => {
        expect(isEsModule(await parse(source, sourcePath))).toBe(expected);
    });
});

describe('isUseStrict', () => {
    test.each([
        ['"use strict";', true],
        ["'use strict';", true],
        ['"use client";', false],
        ['"Use Strict";', false],
        ['"use strict ";', false],
        [String.raw`"use \x73trict";`, false],
        [String.raw`"use \u0073trict";`, false],
        [String.raw`"use \u{73}trict";`, false],
        [String.raw`"use stri\
ct";`, false],
        ['(`use strict`);', false],
        ['`use strict`;', false],
        ['("use strict");', false],
        ['"use strict" + "";', false],
        ['const value = "use strict";', false],
        [';', false],
    ])('%s → %s', async (source, expected) => {
        const cu = await parse(source);
        expect(isUseStrict(cu.statements[0].element)).toBe(expected);
    });

    test('accepts a literal inside an expression statement', async () => {
        const cu = await parse('"use strict";');
        const statement = cu.statements[0].element;
        const expression = statement.kind === JS.Kind.ExpressionStatement
            ? (statement as JS.ExpressionStatement).expression : statement;
        expect(isUseStrict(expression)).toBe(true);
        expect(isUseStrict({...expression, kind: JS.Kind.ExpressionStatement, expression} as JS.ExpressionStatement)).toBe(true);
        expect(isUseStrict(undefined)).toBe(false);
    });
});

describe('isStrictCode', () => {
    test.each([
        ['ES import', 'import "fs"; anchor();', true],
        ['ES export', 'export {}; function f() { anchor(); }', true],
        ['single quoted directive', "'use strict'; anchor();", true],
        ['double quoted directive', '"use strict"; anchor();', true],
        ['directive after another directive', '"use client"; "use strict"; anchor();', true],
        ['directive after escaped directive', String.raw`"use \x73trict"; "use strict"; anchor();`, true],
        ['shebang and comments', `#!/usr/bin/env node
            /* first */ "use client";
            // second
            "use strict";
            anchor();`, true],
        ['function declaration', 'function f() { "use strict"; anchor(); }', true],
        ['function expression', 'const f = function() { "use strict"; anchor(); };', true],
        ['arrow body', 'const f = () => { "use strict"; anchor(); };', true],
        ['generator', 'function* f() { "use strict"; anchor(); }', true],
        ['async function', 'async function f() { "use strict"; anchor(); }', true],
        ['async generator', 'async function* f() { "use strict"; anchor(); }', true],
        ['object method', 'const o = {f() { "use strict"; anchor(); }};', true],
        ['computed object method', 'const o = {["f"]() { "use strict"; anchor(); }};', true],
        ['getter', 'const o = {get f() { "use strict"; anchor(); }};', true],
        ['setter', 'const o = {set f(v) { "use strict"; anchor(); }};', true],
        ['computed getter', 'const o = {get ["f"]() { "use strict"; anchor(); }};', true],
        ['computed setter', 'const o = {set ["f"](v) { "use strict"; anchor(); }};', true],
        ['strict file enclosing a function', '"use strict"; function f() { anchor(); }', true],
        ['nested function in strict function', 'function outer() { "use strict"; function inner() { anchor(); }}', true],
        ['nested arrow in strict function', 'function outer() { "use strict"; const inner = () => anchor(); }', true],
        ['strict outer function and computed method key', 'function f() { "use strict"; return {[anchor()]() {}}; }', true],
        ['class constructor', 'class C { constructor() { anchor(); }}', true],
        ['class method', 'class C { f() { anchor(); }}', true],
        ['class getter', 'class C { get f() { anchor(); }}', true],
        ['class field', 'class C { field = anchor(); }', true],
        ['class static field', 'class C { static field = anchor(); }', true],
        ['class static block', 'class C { static { anchor(); }}', true],
        ['class heritage', 'class C extends anchor() {}', true],
        ['class computed method key', 'class C { [anchor()]() {} }', true],
        ['class computed field key', 'class C { [anchor()] = 1; }', true],
        ['class expression heritage', 'const C = class extends anchor() {};', true],
        ['class expression method', 'const C = class { f() { anchor(); }};', true],
        ['nested function in class', 'class C { f() { return function() { anchor(); }; }}', true],
        ['sloppy script', 'anchor();', false],
        ['late file directive', '0; "use strict"; anchor();', false],
        ['empty statement before directive', '; "use strict"; anchor();', false],
        ['late function directive', 'function f() { 0; "use strict"; anchor(); }', false],
        ['escaped directive', String.raw`"use \x73trict"; anchor();`, false],
        ['escaped unicode directive', String.raw`"use \u0073trict"; anchor();`, false],
        ['escaped function directive', String.raw`function f() { "use \u0073trict"; anchor(); }`, false],
        ['parenthesized directive', '("use strict"); anchor();', false],
        ['template directive', '`use strict`; anchor();', false],
        ['ordinary block', '{ "use strict"; anchor(); }', false],
        ['block inside function', 'function f() { { "use strict"; anchor(); }}', false],
        ['concise arrow', 'const f = () => "use strict"; anchor();', false],
        ['sloppy object method', 'const o = {f() { anchor(); }};', false],
        ['sloppy computed object method', 'const o = {["f"]() { anchor(); }};', false],
        ['object computed key outside strict method', 'const o = {[anchor()]() { "use strict"; }};', false],
        ['object computed getter key outside strict getter', 'const o = {get [anchor()]() { "use strict"; }};', false],
        ['object computed setter key outside strict setter', 'const o = {set [anchor()](v) { "use strict"; }};', false],
        ['sibling of strict function', 'function strict() { "use strict"; } function sloppy() { anchor(); }', false],
        ['parent of strict function', 'function outer() { function inner() { "use strict"; } anchor(); }', false],
        ['outside class', 'class C {} anchor();', false],
        ['require', 'const fs = require("fs"); anchor();', false],
        ['CommonJS exports', 'module.exports = {}; anchor();', false],
    ])('%s', async (_name, source, expected) => {
        expect(await strictAtAnchor(source)).toBe(expected);
    });

    test.each([
        ['test.mjs', true],
        ['test.mts', true],
        ['test.js', false],
        ['test.ts', false],
        ['test.tsx', false],
        ['test.cjs', false],
        ['test.cts', false],
    ])('extension %s → %s', async (sourcePath, expected) => {
        expect(await strictAtAnchor('function f() { anchor(); }', sourcePath)).toBe(expected);
    });

    test.each(['test.cjs', 'test.cts'])('explicit strict directive in %s', async sourcePath => {
        expect(await strictAtAnchor('"use strict"; module.exports = {}; anchor();', sourcePath)).toBe(true);
    });

    test.each([
        ['interface C { [anchor()](): void; }', false],
        ['enum E { Value = anchor() }', false],
        ['namespace N { "use strict"; anchor(); }', false],
    ])('TypeScript does not imply strictness: %s', async (source, expected) => {
        expect(await strictAtAnchor(source, 'test.ts')).toBe(expected);
    });

    test.each([
        ['function f(a) { "use strict"; }', J.Kind.MethodDeclaration, true],
        ['const f = () => { "use strict"; };', JS.Kind.ArrowFunction, true],
        ['const f = () => { "use strict"; };', J.Kind.Lambda, true],
        ['const f = () => 1;', JS.Kind.ArrowFunction, false],
        ['const o = {[1]() { "use strict"; }};', JS.Kind.ComputedPropertyMethodDeclaration, true],
        ['class C {}', J.Kind.ClassDeclaration, true],
    ])('at the function or class node: %s (%s)', async (source, kind, expected) => {
        const results: boolean[] = [];
        await new class extends JavaScriptVisitor<undefined> {
            override async preVisit(tree: J, _p: undefined): Promise<J | undefined> {
                if (tree.kind === kind) {
                    results.push(isStrictCode(this.cursor));
                }
                return tree;
            }
        }().visit(await parse(source), undefined);
        expect(results).toEqual([expected]);
    });

    test('a function directive applies to its name and parameters', async () => {
        const results: boolean[] = [];
        await new class extends JavaScriptVisitor<undefined> {
            override async visitIdentifier(identifier: J.Identifier, p: undefined): Promise<J | undefined> {
                if (identifier.simpleName === 'f' || identifier.simpleName === 'a') {
                    results.push(isStrictCode(this.cursor));
                }
                return super.visitIdentifier(identifier, p);
            }
        }().visit(await parse('function f(a) { "use strict"; }'), undefined);
        expect(results).toEqual([true, true]);
    });

    test('works at the compilation unit and without a compilation unit', async () => {
        expect(isStrictCode(new Cursor(await parse('"use strict";')))).toBe(true);
        expect(isStrictCode(new Cursor(await parse('0; "use strict";')))).toBe(false);
        expect(isStrictCode(new Cursor('root'))).toBe(false);
        expect(isStrictCode(new Cursor(undefined))).toBe(false);
    });
});
