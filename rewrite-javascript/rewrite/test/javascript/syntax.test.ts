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
    argumentsOf,
    enclosingFunction,
    functionBodyOf,
    functionOf,
    functionParameterNames,
    functionParameters,
    importModule,
    isFunctionExpression,
    isFunctionLike,
    isModuleExports,
    javascript,
    JavaScriptParser,
    JavaScriptVisitor,
    JS,
    numberValue,
    preferredQuote,
    prettierStyle,
    propertyName,
    propertyOf,
    quoted,
    QuoteChar,
    requiredModule,
    stringValue,
    walk,
    withPropertyName
} from "../../src/javascript";
import {J} from "../../src/java";
import {randomId, Tree} from "../../src";
import {fromVisitor, RecipeSpec} from "../../src/test";

const parser = new JavaScriptParser();

async function parse(source: string, sourcePath = 'test.js'): Promise<JS.CompilationUnit> {
    return (await parser.parse({text: source, sourcePath}).next()).value as JS.CompilationUnit;
}

async function initializerOf(source: string, sourcePath?: string): Promise<J> {
    const cu = await parse(source, sourcePath);
    const declaration = cu.statements[0].element as J.VariableDeclarations;
    return declaration.variables[0].element.initializer!.element;
}

async function importOf(source: string, sourcePath?: string): Promise<JS.Import> {
    return (await parse(source, sourcePath)).statements[0].element as JS.Import;
}

describe('stringValue', () => {
    test.each([
        [`const a = 'single';`, 'single'],
        [`const a = "double";`, 'double'],
        ["const a = `template`;", 'template'],
        [`const a = 'it\\'s';`, "it's"]
    ])('%s holds a string', async (source, expected) => {
        // given
        const node = await initializerOf(source);

        // when
        const value = stringValue(node);

        // then
        expect(value).toBe(expected);
    });

    test.each([
        [`const a = /single/g;`],
        [`const a = 42;`],
        [`const a = true;`],
        [`const a = b;`],
        ["const a = `x${b}`;"]
    ])('%s holds none', async source => {
        // given
        const node = await initializerOf(source);

        // when
        const value = stringValue(node);

        // then
        expect(value).toBeUndefined();
    });

    test('no node holds none', () => {
        // when
        const value = stringValue(undefined);

        // then
        expect(value).toBeUndefined();
    });
});

describe('argumentsOf', () => {
    test('an empty argument list has no arguments', async () => {
        // given
        const call = await initializerOf(`const a = f();`) as J.MethodInvocation;

        // when
        const args = argumentsOf(call);

        // then
        expect(args).toEqual([]);
    });

    test('every argument is returned without its padding', async () => {
        // given
        const call = await initializerOf(`const a = f(b, 'c');`) as J.MethodInvocation;

        // when
        const args = argumentsOf(call);

        // then
        expect(args.map(a => a.kind)).toEqual([J.Kind.Identifier, J.Kind.Literal]);
        expect(stringValue(args[1])).toBe('c');
    });

    test('a constructor call has its arguments too', async () => {
        // given
        const call = await initializerOf(`const a = new Foo(1, 2);`) as J.NewClass;

        // when
        const args = argumentsOf(call);

        // then
        expect(args).toHaveLength(2);
    });
});

describe('requiredModule', () => {
    test.each([
        [`const a = require('fs');`, 'fs'],
        [`const a = require("node:path");`, 'node:path'],
        [`const a = require('\\u0066s');`, 'fs']
    ])('%s requires a module', async (source, expected) => {
        // given
        const node = await initializerOf(source);

        // when
        const module = requiredModule(node);

        // then
        expect(module).toBe(expected);
    });

    test.each([
        [`const a = obj.require('fs');`],
        [`const a = require(name);`],
        [`const a = load('fs');`],
        [`const a = 'fs';`]
    ])('%s requires none', async source => {
        // given
        const node = await initializerOf(source);

        // when
        const module = requiredModule(node);

        // then
        expect(module).toBeUndefined();
    });

    test('no node requires none', () => {
        // when
        const module = requiredModule(undefined);

        // then
        expect(module).toBeUndefined();
    });
});

describe('importModule', () => {
    test.each([
        [`import a from 'a';`, 'a'],
        [`import {b} from "b";`, 'b'],
        [`import * as c from '@scope/c';`, '@scope/c'],
        [`import 'side-effect';`, 'side-effect'],
        [`import d from '\\u0064';`, 'd']
    ])('%s imports a module', async (source, expected) => {
        // given
        const jsImport = await importOf(source);

        // when
        const module = importModule(jsImport);

        // then
        expect(module).toBe(expected);
    });

    test('an import alias names no module', async () => {
        // given
        const jsImport = await importOf(`import A = B.C;`, 'test.ts');

        // when
        const module = importModule(jsImport);

        // then
        expect(module).toBeUndefined();
    });
});

describe('preferredQuote', () => {
    test.each([
        [`const a = "x"; const b = "y"; const c = 'z';`, '"'],
        [`const a = 'x'; const b = 'y'; const c = "z";`, "'"],
        [`const a = 'x'; const b = "y";`, "'"],
        [`const a = 1;`, "'"],
        [`const a = /"x"/; const b = \`"y"\`; const c = 'z';`, "'"]
    ])('%s is written in %s', async (source, expected) => {
        // given
        const cu = await parse(source);

        // when
        const quote = preferredQuote(cu);

        // then
        expect(quote).toBe(expected);
    });

    test('JSX attribute strings are not counted', async () => {
        // given
        const cu = await parse(`const a = 'x'; const e = <div a="1" b="2" c={"3"}>"text"</div>;`, 'test.jsx');

        // when
        const quote = preferredQuote(cu);

        // then
        expect(quote).toBe("'");
    });

    test('no compilation unit is written in single quotes', () => {
        // when
        const quote = preferredQuote(undefined);

        // then
        expect(quote).toBe("'");
    });

    test('a Prettier configuration outranks the file', async () => {
        // given
        const cu = await parse(`const a = 'x'; const b = 'y';`);
        const configured = {
            ...cu,
            markers: {...cu.markers, markers: [...cu.markers.markers, prettierStyle(randomId(), {singleQuote: false})]}
        };

        // when
        const quote = preferredQuote(configured);

        // then
        expect(quote).toBe('"');
    });
});

describe('quoted', () => {
    test.each([
        ["it's", "'", "'it\\'s'"],
        ["it's", '"', `"it's"`],
        ['say "hi"', '"', '"say \\"hi\\""'],
        ['C:\\temp', "'", "'C:\\\\temp'"],
        ['a\nb', "'", "'a\\nb'"]
    ] as const)('%j in %s is %s', (text, quote, expected) => {
        // when
        const source = quoted(text, quote);

        // then
        expect(source).toBe(expected);
    });
});

describe('numberValue', () => {
    test.each([
        [`const a = 1;`, 1],
        [`const a = 0x10;`, 16],
        [`const a = 1.5e3;`, 1500],
        [`const a = -1;`, -1],
        [`const a = +1;`, 1],
        [`const a = - -2;`, 2],
        [`const a = -+2;`, -2]
    ])('%s holds %d', async (source, expected) => {
        // given
        const node = await initializerOf(source);

        // when
        const value = numberValue(node);

        // then
        expect(value).toBe(expected);
    });

    test.each([
        [`const a = ~1;`],
        [`const a = !1;`],
        [`const a = -x;`],
        [`const a = (1);`],
        [`const a = 1n;`],
        [`const a = -1n;`],
        [`const a = '1';`],
        [`const a = -Infinity;`]
    ])('%s holds none', async source => {
        // given
        const node = await initializerOf(source);

        // when
        const value = numberValue(node);

        // then
        expect(value).toBeUndefined();
    });

    test('no node holds none', () => {
        // when
        const value = numberValue(undefined);

        // then
        expect(value).toBeUndefined();
    });
});

describe('propertyName and propertyOf', () => {
    async function membersOf(source: string): Promise<J[]> {
        const literal = await initializerOf(source) as J.NewClass;
        return literal.body!.statements.map(s => s.element);
    }

    test('every key JavaScript can read statically has a name', async () => {
        // given
        const members = await membersOf(
            "const o = {a: 1, 'b': 2, \"\\u0063\": 3, 1: 4, 0x10: 5, 2n: 6, 1.50: 7, ['d']: 8, [`e`]: 9, [3]: 10, f};");

        // when
        const names = members.map(m => propertyName(m as JS.PropertyAssignment));

        // then
        expect(names).toEqual(['a', 'b', 'c', '1', '16', '2', '1.5', 'd', 'e', '3', 'f']);
    });

    test('a computed key that is not a literal has none', async () => {
        // given
        const members = await membersOf("const o = {[k]: 1, [`x${k}`]: 2, [a + 'b']: 3};");

        // when
        const names = members.map(m => propertyName(m as JS.PropertyAssignment));

        // then
        expect(names).toEqual([undefined, undefined, undefined]);
    });

    test('a property is found whichever way its key is written', async () => {
        // given
        const literal = await initializerOf("const o = {'a': 1, 2: 'two', ['c']: 3};") as J.NewClass;

        // when
        const found = ['a', '2', 'c'].map(key => propertyOf(literal, key)?.initializer);

        // then
        expect(found.map(numberValue)).toEqual([1, undefined, 3]);
        expect(stringValue(found[1])).toBe('two');
    });

    test('the last of a repeated key wins, as it does at run time', async () => {
        // given
        const literal = await initializerOf(`const o = {a: 1, b: 2, a: 3};`) as J.NewClass;

        // when
        const property = propertyOf(literal, 'a');

        // then
        expect(numberValue(property?.initializer)).toBe(3);
    });

    test('a shorthand property is found, with no initializer', async () => {
        // given
        const literal = await initializerOf(`const o = {a};`) as J.NewClass;

        // when
        const property = propertyOf(literal, 'a');

        // then
        expect(property?.kind).toBe(JS.Kind.PropertyAssignment);
        expect(property?.initializer).toBeUndefined();
    });

    test('a method declared after a property hides it, and is not itself found', async () => {
        // given
        const literal = await initializerOf(`const o = {a: 1, a() {}, b: 2, get g() { return 1; }, ...s};`) as J.NewClass;

        // when
        const found = ['a', 'b', 'g', 's', 'x'].map(key => propertyOf(literal, key));

        // then
        expect(found.map(p => numberValue(p?.initializer))).toEqual([undefined, 2, undefined, undefined, undefined]);
        expect(found[0]).toBeUndefined();
    });

    test('no object literal has no property', () => {
        // when
        const property = propertyOf(undefined, 'a');

        // then
        expect(property).toBeUndefined();
    });

    test('a method has the key its name is written as', async () => {
        // given
        const members = await membersOf(
            "const o = {m() {}, 'x-y'() {}, \"\\u0063\"() {}, 0x10() {}, 1_000() {}, 2n() {}, ['d']() {}, [k]() {}, get g() { return 1; }, async *gen() {}};");

        // when
        const names = members.map(propertyName);

        // then
        expect(names).toEqual(['m', 'x-y', 'c', '16', '1000', '2', 'd', undefined, 'g', 'gen']);
    });

    test('what is no member has no key', async () => {
        // given
        const members = await membersOf(`const o = {...s};`);
        const cu = await parse(`class C { #p() {} }`);
        const privateMethod = (cu.statements[0].element as J.ClassDeclaration).body.statements[0].element;

        // when
        const names = [propertyName(members[0]), propertyName(privateMethod), propertyName(undefined)];

        // then
        expect(names).toEqual([undefined, undefined, undefined]);
    });
});

describe('withPropertyName', () => {
    function renaming(from: string, to: string, quote?: QuoteChar) {
        const spec = new RecipeSpec();
        spec.recipe = fromVisitor(new class extends JavaScriptVisitor<any> {
            override async visitPropertyAssignment(property: JS.PropertyAssignment, p: any): Promise<J | undefined> {
                const visited = await super.visitPropertyAssignment(property, p) as JS.PropertyAssignment;
                return propertyName(visited) === from ? withPropertyName(visited, to, quote) : visited;
            }
        });
        return spec;
    }

    test('an identifier key stays one', () =>
        renaming('a', 'b').rewriteRun(
            javascript(`const o = {a: 1, c: 2};`, `const o = {b: 1, c: 2};`)
        ));

    test('a reserved word is a valid identifier key', () =>
        renaming('a', 'default').rewriteRun(
            javascript(`const o = {a: 1};`, `const o = {default: 1};`)
        ));

    test('a string key keeps its quotes, even where an identifier would do', () =>
        renaming('a', 'b').rewriteRun(
            javascript(`const o = {'a': 1, "c": 2};`, `const o = {'b': 1, "c": 2};`),
            javascript(`const p = {"a": 1};`, `const p = {"b": 1};`)
        ));

    test('a computed literal key stays computed', () =>
        renaming('a', 'b').rewriteRun(
            javascript(`const o = {['a']: 1};`, `const o = {['b']: 1};`),
            javascript("const p = {[`a`]: 1};", `const p = {['b']: 1};`)
        ));

    test('a computed numeric key becomes a computed string key', () =>
        renaming('1', 'b').rewriteRun(
            javascript(`const o = {[1]: 1};`, `const o = {['b']: 1};`)
        ));

    test('an identifier key that cannot hold the new key becomes a string in the given quote', () =>
        renaming('a', 'x-y', '"').rewriteRun(
            javascript(`const o = {a: 1};`, `const o = {"x-y": 1};`)
        ));

    test('a numeric key becomes an identifier or a string', () =>
        renaming('1', 'b').rewriteRun(
            javascript(`const o = {1: x};`, `const o = {b: x};`),
            javascript(`const p = {0x1: x};`, `const p = {b: x};`)
        ));

    test('a shorthand property keeps the value it reads', () =>
        renaming('a', 'b').rewriteRun(
            javascript(`const o = {a, c};`, `const o = {b: a, c};`)
        ));

    test('a shorthand property keeps its default', () =>
        renaming('a', 'b').rewriteRun(
            javascript(`({a = 1} = o);`, `({b: a = 1} = o);`)
        ));

    test('a shorthand property renamed to a key that is no identifier', () =>
        renaming('a', 'x-y').rewriteRun(
            javascript(`const o = {a};`, `const o = {'x-y': a};`)
        ));

    test('a computed key that is not a literal is left as it is', async () => {
        // given
        const literal = await initializerOf(`const o = {[k]: 1};`) as J.NewClass;
        const property = literal.body!.statements[0].element as JS.PropertyAssignment;

        // when
        const renamed = withPropertyName(property, 'b');

        // then
        expect(renamed).toBe(property);
    });

    test('a member that is no property assignment is left as it is', async () => {
        // given
        const literal = await initializerOf(`const o = {a() {}, ...s};`) as J.NewClass;
        const [method, spread] = literal.body!.statements.map(s => s.element);

        // when
        const renamed = [withPropertyName(method, 'b'), withPropertyName(spread, 'b')];

        // then
        expect(renamed[0]).toBe(method);
        expect(renamed[1]).toBe(spread);
    });

    test('a property already read with the key is left as it is', async () => {
        // given
        const literal = await initializerOf(`const o = {'a': 1};`) as J.NewClass;
        const property = literal.body!.statements[0].element as JS.PropertyAssignment;

        // when
        const renamed = withPropertyName(property, 'a');

        // then
        expect(renamed).toBe(property);
    });
});

describe('isModuleExports', () => {
    test.each([
        [`const a = module.exports;`, true],
        [`const a = (module.exports);`, true],
        [`const a = ((module.exports));`, true],
        [`const a = exports;`, false],
        [`const a = module.exports.x;`, false],
        [`const a = other.exports;`, false],
        [`const a = module.other;`, false],
        [`const a = module['exports'];`, false]
    ])('%s: %s', async (source, expected) => {
        // given
        const node = await initializerOf(source);

        // when
        const answer = isModuleExports(node);

        // then
        expect(answer).toBe(expected);
    });

    test('no node is not module.exports', () => {
        // when
        const answer = isModuleExports(undefined);

        // then
        expect(answer).toBe(false);
    });
});

describe('function shapes', () => {
    test.each([
        [`const f = () => 1;`],
        [`const f = async (a) => { return a; };`],
        [`const f = function () {};`],
        [`const f = async function named() {};`],
        [`const f = function* () {};`]
    ])('%s is a function', async source => {
        // given
        const node = await initializerOf(source);

        // when
        const answer = isFunctionLike(node);

        // then
        expect(answer).toBe(true);
    });

    test.each([
        [`const f = class {};`],
        [`const f = g;`],
        [`const f = g();`],
        [`const f = (() => 1);`]
    ])('%s is no function', async source => {
        // given
        const node = await initializerOf(source);

        // when
        const answer = [isFunctionLike(node), functionBodyOf(node), functionParameterNames(node)];

        // then
        expect(answer).toEqual([false, undefined, undefined]);
    });

    test.each([
        [`const f = () => 1;`, true],
        [`const f = async function () {};`, true],
        [`const f = class {};`, false],
        [`const f = (() => 1);`, false],
        [`const f = g;`, false]
    ])('%s is a function expression: %s', async (source, expected) => {
        // given
        const node = await initializerOf(source);

        // when
        const answer = isFunctionExpression(node);

        // then
        expect(answer).toBe(expected);
    });

    test('a declaration or a method is no function expression, but is a function', async () => {
        // given
        const cu = await parse(`function decl() {}\nconst o = {m() {}, [k]() {}};`);
        const declaration = cu.statements[0].element;
        const literal = (cu.statements[1].element as J.VariableDeclarations).variables[0].element.initializer!.element as J.NewClass;
        const [method, computed] = literal.body!.statements.map(s => s.element);

        // when
        const answers = [declaration, method, computed].map(n => [isFunctionExpression(n), isFunctionLike(n)]);

        // then
        expect(answers).toEqual([[false, true], [false, true], [false, true]]);
        expect(computed.kind).toBe(JS.Kind.ComputedPropertyMethodDeclaration);
    });

    test('the lambda inside an arrow function is not counted again', async () => {
        // given
        const arrow = await initializerOf(`const f = (a) => a;`) as JS.ArrowFunction;

        // when
        const answers = [isFunctionLike(arrow), isFunctionLike(arrow.lambda)];

        // then
        expect(answers).toEqual([true, false]);
    });

    test('the nearest enclosing function is the arrow function, with its modifiers', async () => {
        // given
        const cu = await parse(`const f = async () => { return 1; };\nconst g = function* () { return 2; };`);
        const enclosing: string[][] = [];

        // when
        await new class extends JavaScriptVisitor<void> {
            override async visitReturn(ret: J.Return, p: void): Promise<J | undefined> {
                const fn = enclosingFunction(this.cursor);
                enclosing.push([fn!.kind, ...fn!.modifiers.map(m => m.keyword ?? '')]);
                return super.visitReturn(ret, p);
            }
        }().visit(cu, undefined);

        // then
        expect(enclosing).toEqual([[JS.Kind.ArrowFunction, 'async'], [J.Kind.MethodDeclaration]]);
    });

    test('with no function enclosing it, the search reaches the cursor root and finds none', async () => {
        // given
        const cu = await parse(`const a = 1;`);
        const found: unknown[] = [];

        // when
        await new class extends JavaScriptVisitor<void> {
            override async visitLiteral(literal: J.Literal, p: void): Promise<J | undefined> {
                found.push(this.cursor.firstEnclosing(isFunctionLike), this.cursor.firstEnclosing(isFunctionExpression),
                    enclosingFunction(this.cursor));
                return super.visitLiteral(literal, p);
            }
        }().visit(cu, undefined);

        // then
        expect(found).toEqual([undefined, undefined, undefined]);
    });

    test('a walk prunes at functions without casting', async () => {
        // given
        const cu = await parse(`const a = 'x'; const f = () => 'y'; function g() { return 'z'; }`);
        const outside: string[] = [];

        // when
        walk(cu, (n: Tree) => {
            const value = stringValue(n as J);
            if (value !== undefined) {
                outside.push(value);
            }
            return !isFunctionLike(n);
        });

        // then
        expect(outside).toEqual(['x']);
    });

    test('a function expression is unwrapped to the function it declares', async () => {
        // given
        const node = await initializerOf(`const f = function named() {};`);

        // when
        const fn = functionOf(node);

        // then
        expect(node.kind).toBe(JS.Kind.StatementExpression);
        expect((fn as J.MethodDeclaration).name.simpleName).toBe('named');
    });

    test('declarations and methods are functions', async () => {
        // given
        const cu = await parse(`function decl(a) { return a; }\nconst o = {m(b) {}, get g() { return 1; }};`);
        const declaration = cu.statements[0].element;
        const literal = (cu.statements[1].element as J.VariableDeclarations).variables[0].element.initializer!.element as J.NewClass;
        const [method, getter] = literal.body!.statements.map(s => s.element);

        // when
        const names = [declaration, method, getter].map(functionParameterNames);

        // then
        expect([declaration, method, getter].every(isFunctionLike)).toBe(true);
        expect(names).toEqual([['a'], ['b'], []]);
    });

    test('a function body is a block, or the expression an arrow function returns', async () => {
        // given
        const nodes = await Promise.all([
            initializerOf(`const f = () => 1;`),
            initializerOf(`const f = () => { return 1; };`),
            initializerOf(`const f = function () { return 1; };`)
        ]);

        // when
        const bodies = nodes.map(functionBodyOf);

        // then
        expect(bodies.map(b => b?.kind)).toEqual([J.Kind.Literal, J.Kind.Block, J.Kind.Block]);
    });

    test('an overload signature is a function without a body', async () => {
        // given
        const cu = await parse(`function f(a: string): void;\nfunction f(a: any) {}`, 'test.ts');
        const declaration = cu.statements[0].element;

        // when
        const body = functionBodyOf(declaration);

        // then
        expect(isFunctionLike(declaration)).toBe(true);
        expect(body).toBeUndefined();
        expect(functionParameterNames(declaration)).toEqual(['a']);
    });

    test('a rest parameter is marked', async () => {
        // given
        const node = await initializerOf(`const f = function ($, {a}, ...rest) {};`);

        // when
        const parameters = functionParameters(node);

        // then
        expect(parameters?.map(p => [p.name, p.rest])).toEqual([['$', false], [undefined, false], ['rest', true]]);
    });

    test('a computed method has parameters and a body', async () => {
        // given
        const literal = await initializerOf(`const o = {[k](a, b) { return a; }};`) as J.NewClass;
        const method = literal.body!.statements[0].element;

        // when
        const answers = [functionParameterNames(method), functionBodyOf(method)?.kind];

        // then
        expect(answers).toEqual([['a', 'b'], J.Kind.Block]);
    });

    test.each([
        [`const f = () => 1;`, []],
        [`const f = function () {};`, []],
        [`const f = x => x;`, ['x']],
        [`const f = (a, b,) => a;`, ['a', 'b']],
        [`const f = function (a, b,) {};`, ['a', 'b']],
        [`const f = (a = 1, {b}, [c], ...rest) => a;`, ['a', undefined, undefined, 'rest']],
        [`const f = function (req, res, next) {};`, ['req', 'res', 'next']],
        [`const f = (a: string, b?: number) => a;`, ['a', 'b']]
    ])('%s binds %j', async (source, expected) => {
        // given
        const node = await initializerOf(source, 'test.ts');

        // when
        const names = functionParameterNames(node);

        // then
        expect(names).toEqual(expected);
    });
});
