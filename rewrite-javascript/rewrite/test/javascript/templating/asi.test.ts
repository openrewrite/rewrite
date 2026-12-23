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
import {Cursor, emptyMarkers, markers, randomId} from '../../../src';
import {runInNewContext} from 'node:vm';
import {J, Statement} from '../../../src/java';
import {TreePrinters} from '../../../src/print';
import {
    endsUnterminated,
    JavaScriptParser,
    JavaScriptVisitor,
    JS,
    needsSeparatingSemicolon,
    startsWithContinuationToken
} from '../../../src/javascript';

const parser = new JavaScriptParser();

async function parse(source: string, sourcePath = 'test.ts'): Promise<JS.CompilationUnit> {
    const cu = (await parser.parse({text: source, sourcePath}).next()).value;
    expect(cu?.kind).toBe(JS.Kind.CompilationUnit);
    return cu as JS.CompilationUnit;
}

async function statement(source: string): Promise<J.RightPadded<Statement>> {
    return (await parse(source)).statements[0];
}

function classBody(cu: JS.CompilationUnit): J.Block {
    return (cu.statements[0].element as J.ClassDeclaration).body;
}

describe('endsUnterminated', () => {
    test.each([
        ['x', true],
        ['x;', false],
        ['x /* trailing comment */', true],
        ['x; /* trailing comment */', false],
        ['x++', true],
        ['x--', true],
        ['++x', true],
        ['x = y', true],
        ['x += y', true],
        ['x ||= y', true],
        ['var x = 1', true],
        ['let x = 1, y = 2', true],
        ['let x = 1, y', false],
        ['let x, y = 2', true],
        ['const [x] = a', true],
        ['const {x} = a', true],
        ['let x', false],
        ['return', false],
        ['return x', true],
        ['return x;', false],
        ['throw x', true],
        ['break', false],
        ['continue', false],
        ['debugger', false],
        [';', false],
        ['{}', false],
        ['function f() {}', false],
        ['declare function f(): T', true],
        ['declare function f(): T;', false],
        ['class C {}', false],
        ['interface C {}', false],
        ['namespace N {}', false],
        ['import x from "x"', false],
        ['import "x"', false],
        ['export {x}', false],
        ['export default x', true],
        ['export const x = 1', true],
        ['export default function f() {}', false],
        ['export default class C {}', false],
        ['do {} while (x)', false],
        ['switch (x) {}', false],
        ['try {} finally {}', false],
        ['if (x) y', true],
        ['if (x) y;', false],
        ['if (x) y; else z', true],
        ['if (x) y; else z;', false],
        ['if (x) y; else {}', false],
        ['while (x) y', true],
        ['while (x) y;', false],
        ['for (;;) y', true],
        ['for (;;) {}', false],
        ['for (const x of xs) y', true],
        ['for (const x of xs) y;', false],
        ['for (const x in xs) y', true],
        ['for (const x in xs) {}', false],
        ['with (x) y', true],
        ['with (x) y;', false],
        ['label: y', true],
        ['label: y;', false],
        ['label: {}', false],
        ['const f = () => {}', false],
        ['const f = () => x', true],
        ['f = () => {}', false],
        ['f = () => x', true],
        ['const f = function() {}', true],
        ['const C = class {}', true],
        ['const x = {}', true],
        ['const x = (() => {})', true],
        ['const f = x ? y : () => {}', false],
        ['const f = x ? () => {} : y', true],
    ])('%s → %s', async (source, expected) => {
        // given
        const padded = await statement(source as string);

        // when
        const result = endsUnterminated(padded);

        // then
        expect(result).toBe(expected);
    });

    test.each([
        ['yield', false],
        ['yield x', true],
        ['yield* xs', true],
        ['yield x;', false],
        ['return', false],
        ['return x', true],
    ])('generator body: %s → %s', async (source, expected) => {
        // given
        const cu = await parse(`function* f() { ${source} }`);
        const body = (cu.statements[0].element as J.MethodDeclaration).body!;

        // when
        const result = endsUnterminated(body.statements[0]);

        // then
        expect(result).toBe(expected);
    });

    test('honors a semicolon on the node as well as its padding', async () => {
        // given
        const padded = await statement('x');
        const terminated = {...padded, element: {...padded.element,
            markers: markers({kind: J.Markers.Semicolon, id: randomId()})}};

        // when
        const result = endsUnterminated(terminated);

        // then
        expect(result).toBe(false);
    });

    test('a method signature can continue into an indexed return type', async () => {
        // given
        const body = classBody(await parse('abstract class C { abstract f(): T }'));

        // when
        const result = endsUnterminated(body.statements[0]);

        // then
        expect(result).toBe(true);
    });
});

describe('startsWithContinuationToken', () => {
    test.each([
        ['(x)', true],
        ['[x]', true],
        ['`text`', true],
        ['`text${x}`', true],
        ['+x', true],
        ['-x', true],
        ['/re/.test(x)', true],
        ['<T>x', true],
        ['/* comment */ (x).f()', true],
        ['// comment\n[x].f()', true],
        ['[x][0] === 5', true],
        ['(x).y = z', true],
        ['(x) += y', true],
        ['(x) ||= y', true],
        ['(x) ? y : z', true],
        ['(x) as T', true],
        ['(x) satisfies T', true],
        ['(x)!', true],
        ['(x)?.f()', true],
        ['(x) instanceof T', true],
        ['(x)++', true],
        ['(x)`text`', true],
        ['(x)<T>()', true],
        ['(x) => x', true],
        ['<T>(x: T) => x', true],
        ['x => x', false],
        ['async (x) => x', false],
        ['++x', false],
        ['--x', false],
        ['!x', false],
        ['~x', false],
        ['void x', false],
        ['typeof x', false],
        ['delete x.y', false],
        ['await x', false],
        ['x', false],
        ['x + (y)', false],
        ['f([x])', false],
        ['tag`text`', false],
        ['"("', false],
        ['"/re/"', false],
        ['123', false],
        ['new X()', false],
        ['const x = [1]', false],
        ['return (x)', false],
        ['if (x) [y]', false],
        ['@dec class C {}', false],
    ])('%s → %s', async (source, expected) => {
        // given
        const node = (await statement(source as string)).element as J;

        // when
        const result = startsWithContinuationToken(node, 'statements');

        // then
        expect(result).toBe(expected);
        expect(startsWithContinuationToken(node, 'classBody')).toBe(expected);
    });

    test.each(['<Widget />', '<><Widget /></>', '<Widget>{x}</Widget>', '<T,>(x: T) => x'])('TSX: %s', async source => {
        // given
        const cu = await parse(source, 'test.tsx');

        // when
        const result = startsWithContinuationToken(cu.statements[0].element as J, 'statements');

        // then
        expect(result).toBe(true);
    });

    test.each([
        ['[key]() {}', true],
        ['[key] = value', true],
        ['*gen() {}', true],
        ['*[key]() {}', true],
        ['in() {}', true],
        ['instanceof() {}', true],
        ['in = value', true],
        ['instanceof = value', true],
        ['inside() {}', false],
        ['instanceofSomething() {}', false],
        ['"in"() {}', false],
        ['static [key]() {}', false],
        ['static *gen() {}', false],
        ['async *gen() {}', false],
        ['get [key]() {}', false],
        ['@dec [key]() {}', false],
        ['@dec *gen() {}', false],
        ['@dec in() {}', false],
    ])('class member: %s → %s', async (source, expected) => {
        // given
        const cu = await parse(`class C { ${source} }`);
        const node = classBody(cu).statements[0].element as J;

        // when
        const result = startsWithContinuationToken(node, 'classBody');

        // then
        expect(result).toBe(expected);
    });
});

describe('needsSeparatingSemicolon', () => {
    test.each([
        ['x\ny', true],
        ['x;\ny', false],
        ['{}\ny', false],
        ['if (x) f()\ny', true],
        ['if (x) f();\ny', false],
        ['do {} while (x)\ny', false],
        ['y', false],
    ])('before a replacement in %s → %s', async (source, expected) => {
        // given
        const cu = await parse(source as string);
        const target = cu.statements[cu.statements.length - 1];
        const replacement = (await statement('[a][0] === 5')).element as J;
        const cursor = new Cursor(target.element, new Cursor(target, new Cursor(cu)));

        // when
        const result = needsSeparatingSemicolon(cursor, replacement);

        // then
        expect(result).toBe(expected);
    });

    test.each([
        ['[1].map(g)', true],
        ['(g)()', true],
        ['+1', true],
        ['-1', true],
        ['/re/.test(s)', true],
        ['`text`', true],
        ['<T>x', true],
        ['g()', false],
        ['++x', false],
    ])('after a replacement before %s → %s', async (next, expected) => {
        // given
        const cu = await parse(`const f = () => {}\n${next}`);
        expect(cu.statements).toHaveLength(2);
        const replacement = (await statement('const f = () => x')).element as J;
        const cursor = new Cursor(cu.statements[0].element, new Cursor(cu));

        // when
        const result = needsSeparatingSemicolon(cursor, replacement, 'after');

        // then
        expect(result).toBe(expected);
    });

    test.each(['*gen() {}', 'in() {}', 'instanceof() {}', '[key]() {}'])('after a class field before %s', async next => {
        // given
        const cu = await parse(`class C { f = () => {}\n${next} }`);
        const body = classBody(cu);
        expect(body.statements).toHaveLength(2);
        const replacement = classBody(await parse('class C { f = () => x }')).statements[0].element as J;
        const cursor = new Cursor(body.statements[0].element, new Cursor(body, new Cursor(cu.statements[0].element)));

        // when
        const result = needsSeparatingSemicolon(cursor, replacement, 'after');

        // then
        expect(result).toBe(true);
    });

    test('keeps the semicolon of the replaced statement slot', async () => {
        // given
        const cu = await parse('const f = () => {};\n[1].map(g)');
        const replacement = (await statement('const f = () => x')).element as J;

        // when
        const result = needsSeparatingSemicolon(new Cursor(cu.statements[0], new Cursor(cu)), replacement, 'after');

        // then
        expect(result).toBe(false);
    });

    test('checks the following TSX statement', async () => {
        // given
        const cu = await parse('const f = () => {}\n<Widget />', 'test.tsx');
        expect(cu.statements).toHaveLength(2);
        const replacement = (await statement('const f = () => x')).element as J;

        // when
        const result = needsSeparatingSemicolon(new Cursor(cu.statements[0].element, new Cursor(cu)), replacement, 'after');

        // then
        expect(result).toBe(true);
    });

    test.each(['static *gen() {}', 'get [key]() {}', '@dec [key]() {}', 'g() {}'])('a class member starting with %s shields its name', async next => {
        // given
        const cu = await parse(`class C { f = () => {}\n${next} }`);
        const body = classBody(cu);
        const replacement = classBody(await parse('class C { f = () => x }')).statements[0].element as J;
        const cursor = new Cursor(body.statements[0].element, new Cursor(body, new Cursor(cu.statements[0].element)));

        // when
        const result = needsSeparatingSemicolon(cursor, replacement, 'after');

        // then
        expect(result).toBe(false);
    });

    test('class-body context also applies to the preceding member', async () => {
        // given
        const cu = await parse('class C { f = x;\nin() {} }');
        const body = classBody(cu);
        const first = body.statements[0];
        const unterminatedBody = {...body, statements: [{...first, markers: emptyMarkers}, body.statements[1]]};
        const cursor = new Cursor(body.statements[1].element,
            new Cursor(unterminatedBody, new Cursor(cu.statements[0].element)));

        // when
        const result = needsSeparatingSemicolon(cursor, body.statements[1].element as J);

        // then
        expect(result).toBe(true);
    });

    test.each([
        ['if (x) y', 'y'],
        ['while (x) y', 'y'],
        ['for (;;) y', 'y'],
        ['label: y', 'y'],
        ['f(y)', 'y'],
        ['const y = x', 'x'],
        ['x + y', 'y'],
    ])('does not cross the delimiter before a nested target in %s', async (source, name) => {
        // given
        const cu = await parse(`previous\n${source}`);
        const replacement = (await statement('[a]')).element as J;
        const answers: boolean[] = [];

        // when
        await new class extends JavaScriptVisitor<undefined> {
            override async visitIdentifier(identifier: J.Identifier, p: undefined): Promise<J | undefined> {
                if (identifier.simpleName === name) {
                    answers.push(needsSeparatingSemicolon(this.cursor, replacement));
                }
                return super.visitIdentifier(identifier, p);
            }
        }().visit(cu, undefined);

        // then
        expect(answers.length).toBeGreaterThan(0);
        expect(answers.every(answer => !answer)).toBe(true);
    });

    test('a separating semicolon preserves execution when an arrow body becomes an expression', async () => {
        // given
        const source = `
let calls = 0
const f = () => { return [1] }
[0].forEach(() => calls++)
calls`;
        const cu = await parse(source, 'test.js');
        const original = cu.statements[1];
        const replacement = {...(await statement('const f = () => [1]')).element as J,
            prefix: (original.element as J).prefix};
        const cursor = new Cursor(original.element, new Cursor(cu));

        // when
        const needsSemicolon = needsSeparatingSemicolon(cursor, replacement, 'after');
        const unsafe = {...cu, statements: cu.statements.map((s, i) => i === 1 ? {...s, element: replacement} : s)};
        const safe = {...unsafe, statements: unsafe.statements.map((s, i) => i === 1 && needsSemicolon ?
            {...s, markers: markers(...s.markers.markers, {kind: J.Markers.Semicolon, id: randomId()})} : s)};
        const printer = TreePrinters.printer(new Cursor(cu));
        const unsafeSource = await printer.print(unsafe);
        const safeSource = await printer.print(safe);

        // then
        expect(needsSemicolon).toBe(true);
        expect(runInNewContext(source, {}, {timeout: 1000})).toBe(1);
        expect(runInNewContext(unsafeSource, {}, {timeout: 1000})).toBe(0);
        expect(runInNewContext(safeSource, {}, {timeout: 1000})).toBe(1);
        expect((await parse(safeSource, 'test.js')).statements).toHaveLength(cu.statements.length);
    });

    test.each(['case 1:', 'default:'])('uses statement containers in %s clauses', async label => {
        // given
        const cu = await parse(`switch (x) { ${label} a\nb }`);
        const clause = ((cu.statements[0].element as J.Switch).cases.statements[0].element as J.Case);
        const target = clause.statements.elements[1];
        const cursor = new Cursor(target.element,
            new Cursor(target, new Cursor(clause.statements, new Cursor(clause))));
        const replacement = (await statement('[x]')).element as J;

        // when
        const result = needsSeparatingSemicolon(cursor, replacement);

        // then
        expect(result).toBe(true);
    });

    test('checks both ends of a replacement in a switch clause', async () => {
        // given
        const cu = await parse('switch (x) { case 1: a\nb;\n[c] }');
        const clause = ((cu.statements[0].element as J.Switch).cases.statements[0].element as J.Case);
        const target = clause.statements.elements[1];
        const unterminated = {...target, markers: emptyMarkers};
        const updatedClause = {...clause, statements: {...clause.statements,
            elements: [clause.statements.elements[0], unterminated, clause.statements.elements[2]]}};
        const cursor = new Cursor(target.element, new Cursor(updatedClause));
        const replacement = (await statement('[x]')).element as J;

        // when
        const result = [needsSeparatingSemicolon(cursor, replacement), needsSeparatingSemicolon(cursor, replacement, 'after')];

        // then
        expect(result).toEqual([true, true]);
    });

    test('the end of a statement list needs no trailing separator', async () => {
        // given
        const cu = await parse('const f = () => {}');
        const replacement = (await statement('const f = () => x')).element as J;

        // when
        const result = needsSeparatingSemicolon(new Cursor(cu.statements[0].element, new Cursor(cu)), replacement, 'after');

        // then
        expect(result).toBe(false);
    });

    test('does not separate comma-delimited object members', async () => {
        // given
        const cu = await parse('const o = { a: 1, [key]: 2 }');
        const declaration = cu.statements[0].element as J.VariableDeclarations;
        const object = declaration.variables[0].element.initializer!.element as J.NewClass;
        const body = object.body!;
        const target = body.statements[1];
        const cursor = new Cursor(target.element, new Cursor(body, new Cursor(object)));

        // when
        const result = needsSeparatingSemicolon(cursor, target.element as J);

        // then
        expect(result).toBe(false);
    });

    test('works with a visitor cursor and leaves the input trees untouched', async () => {
        // given
        const cu = await parse('x\ny');
        const replacement = (await statement('[a]')).element as J;
        const answers: boolean[] = [];

        // when
        const visited = await new class extends JavaScriptVisitor<undefined> {
            override async visitIdentifier(identifier: J.Identifier, p: undefined): Promise<J | undefined> {
                answers.push(needsSeparatingSemicolon(this.cursor, replacement));
                return super.visitIdentifier(identifier, p);
            }
        }().visit(cu, undefined);

        // then
        expect(answers).toEqual([false, true]);
        expect(visited).toBe(cu);
        expect(replacement.markers).toEqual(emptyMarkers);
    });
});
