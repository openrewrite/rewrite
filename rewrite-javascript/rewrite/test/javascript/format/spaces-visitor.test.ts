/*
 * Copyright 2025 the original author or authors.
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

/**
 * Tests for SpacesVisitor - handles spacing around operators, braces, parentheses, etc.
 *
 * GUIDELINES FOR TEST AUTHORS:
 *
 * 1. COMPACT TESTS: Prefer fewer, more comprehensive tests over many small focused tests.
 *    Since test output shows the full source diff, it's more efficient to combine related
 *    spacing scenarios into a single test with multiple variations in the source text.
 *
 * 2. SCOPE: This file should contain tests specific to SpacesVisitor behavior and
 *    SpacesStyle settings. For full formatter integration tests, use format.test.ts.
 */

import {fromVisitor, RecipeSpec} from "../../../src/test";
import {BlankLinesStyle, IntelliJ, JavaScriptParser, JavaScriptVisitor, JS, SpacesStyle, typescript} from "../../../src/javascript";
import {AutoformatVisitor, SpacesVisitor} from "../../../src/javascript/format";
import {create as produce, Draft} from "mutative";
import {MarkersKind, NamedStyles, randomId, Style} from "../../../src";
import {J} from "../../../src/java";
import {ExecutionContext} from "../../../src/execution";

type StyleCustomizer<T extends Style> = (draft: Draft<T>) => void;

function spaces(customizer?: StyleCustomizer<SpacesStyle>): SpacesStyle {
    return customizer
        ? produce(IntelliJ.TypeScript.spaces(), draft => customizer(draft))
        : IntelliJ.TypeScript.spaces();
}

describe('SpacesVisitor', () => {
    const spec = new RecipeSpec()

    test('space before function declaration parentheses', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces(draft => {
            draft.beforeParentheses.functionDeclarationParentheses = true;
        })));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`
                    interface K {
                        m(): number;
                    }
                `,
                `
                    interface K {
                        m (): number;
                    }
                `)
            // @formatter:on
        )
    });

    test('space before comma does not apply to mapped types', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces(draft => {
            draft.other.beforeComma = true;
        })));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`
                type M = { [K in "a"]: number };
                `)
            // @formatter:on
        )
    });

    test('spaces after export or import', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`
                export{MyPreciousClass} from'./my-precious-class';
                export type{MyOtherClass} from'./my-other-class';
                import{delta,gamma,zeta}from'delta.js';
                import{b}from'qux.js';
                import*as foo from'foo.js';
                import defer   *as deferred from'deferred.js';
                import a from'baz.js';
                import'module-without-export.js';
                import type{Models} from'../models';
                import c,{d} from 'cd.js';
                import e, {f} from 'ef.js';
                import g,
                    {h} from 'gh.js';
                `,
                `
                export {MyPreciousClass} from './my-precious-class';
                export type {MyOtherClass} from './my-other-class';
                import {delta, gamma, zeta} from 'delta.js';
                import {b} from 'qux.js';
                import * as foo from 'foo.js';
                import defer * as deferred from 'deferred.js';
                import a from 'baz.js';
                import 'module-without-export.js';
                import type {Models} from '../models';
                import c, {d} from 'cd.js';
                import e, {f} from 'ef.js';
                import g,
                    {h} from 'gh.js';
                `
                // @formatter:on
            ));
    });

    test('an inline type specifier in an export keeps one space before the name it qualifies', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`
                export {type  A, type	B as C, d} from 'm';
                `,
                `
                export {type A, type B as C, d} from 'm';
                `
                // @formatter:on
            ));
    });

    test('a cleared inline type marker leaves no space behind', () => {
        spec.recipe = fromVisitor(new ClearInlineTypeThenSpaces());
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`
                export {type A, type B as C, d} from 'm';
                `,
                `
                export {A, B as C, d} from 'm';
                `
                // @formatter:on
            ));
    });

    test('an inline type specifier in an import keeps one space before the name it qualifies', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`
                import {type  A, type	B as C, d} from 'm';
                `,
                `
                import {type A, type B as C, d} from 'm';
                `
                // @formatter:on
            ));
    });

    test('ES6 Import Export braces', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces(draft => {
            draft.within.es6ImportExportBraces = true;
        })));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`
                export{MyPreciousClass} from'./my-precious-class';
                import{delta,gamma,zeta}from'delta.js';
                import no from 'change.js';
                `,
                `
                export { MyPreciousClass } from './my-precious-class';
                import { delta, gamma, zeta } from 'delta.js';
                import no from 'change.js';
                `
                // @formatter:on
            ));
    });

    test('await', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`
                async function fetchData(): Promise<string> {
                    const response = await fetch('https://api.example.com/data');
                    return response.json().name;
                }
                `
                // @formatter:on
            ));
    });

    test('types', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`
            type Values={
                [key:string]:string;
            }
            `,
                `
            type Values = {
                [key: string]: string;
            }
            `)
            // @formatter:on
        )});

    test('objectLiteralTypeBraces: true (TypeScript default)', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces(draft => {
            draft.within.objectLiteralBraces = true;
            draft.within.objectLiteralTypeBraces = true;
        })));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`
            type Values = {[key: string]: string}
            function foo(x:{name:string}): void {}
            const bar: {html:string} = {html: ""};
            `,
                `
            type Values = { [key: string]: string }
            function foo(x: { name: string }): void {}
            const bar: { html: string } = { html: "" };
            `)
            // @formatter:on
        )});

    test('objectLiteralTypeBraces: false (JavaScript default)', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces(draft => {
            draft.within.objectLiteralTypeBraces = false;
        })));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`
            type Values = { [key: string]: string }
            function foo(x: { name: string }): void {}
            `,
                `
            type Values = {[key: string]: string}
            function foo(x: {name: string}): void {}
            `)
            // @formatter:on
        )});

    test('space around assignment operator: true', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces(draft => {
            draft.aroundOperators.assignment = true;
        })));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`const x=3; class A {m() { this.x=4; }}`,
                `const x = 3; class A {m() { this.x = 4; }}`)
            // @formatter:on
        )});

    test('space around assignment operator: false', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces(draft => {
            draft.aroundOperators.assignment = false;
        })));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(`const x = 3; class A {m() { this.x = 4; }}`,
                `const x=3; class A {m() { this.x=4; }}`)
            // @formatter:on
        )});

    test('space around the operators TypeScript adds to the Java model', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `const a = x  ===  y;
const b = x  !==  y;
const c = x  ??  y;
const d = "k"  in  o;
const e = x  instanceof  Y;
const f = x  as  any;
const g = obj  satisfies  Shape;`,
                `const a = x === y;
const b = x !== y;
const c = x ?? y;
const d = "k" in o;
const e = x instanceof Y;
const f = x as any;
const g = obj satisfies Shape;`)
            // @formatter:on
        )});

    test('the aroundOperators settings reach those operators too', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces(draft => {
            draft.aroundOperators.equality = false;
            draft.aroundOperators.logical = false;
        })));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `const a = x == y;
const b = x === y;
const c = x !== y;
const d = x && y;
const e = x ?? y;`,
                `const a = x==y;
const b = x===y;
const c = x!==y;
const d = x&&y;
const e = x??y;`)
            // @formatter:on
        )});

    test('a word operator keeps its space whatever the settings say', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces(draft => {
            draft.aroundOperators.equality = false;
            draft.aroundOperators.relational = false;
            draft.aroundOperators.logical = false;
        })));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `const a = "k" in o;
const b = x instanceof Y;
const c = x as any;
const d = obj satisfies Shape;`)
            // @formatter:on
        )});

    test('a line break around one of those operators is the author\'s', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `const a = someLongCondition
    ?? someOtherValue;`)
            // @formatter:on
        )});

    test('assignment with newline after = should not collapse to single line', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `if (result.tailwindConfig) {
    logInfo.firstFewLines =
        JSON.stringify(result.tailwindConfig).slice(0, 100) + "..."
}`
            )
            // @formatter:on
        )
    });

    test('type declaration with newline after = should not collapse to single line', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `export type PurchaseComponentError =
    | { type: "INSUFFICIENT_TOKENS"; message: string }
    | { type: "COMPONENT_NOT_FOUND"; message: string }`
            )
            // @formatter:on
        )
    });

    test('spread operator should not have space after dots', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `const arr = [
    ...Object.keys(dependencies),
    ...Object.keys(other),
]`
            )
            // @formatter:on
        )
    });

    test('array access with newline should not collapse to single line', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `delete flatDependencyTree[
    (resolvedComponents as ResolvedComponent).fullSlug
]`
            )
            // @formatter:on
        )
    });

    test('trailing comma in nested type array should not have trailing space', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `type X = {
    foreignKeys: [
        {
            isOneToOne: false
            referencedRelation: "users"
            referencedColumns: ["id"]
        },
    ]
}`
            )
            // @formatter:on
        )
    });

    test('import type alias should preserve space around equals', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `import Space = J.Space;`
            )
            // @formatter:on
        )
    });

    test('objectLiteralBraces: true - adds spaces inside braces', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces(draft => {
            draft.within.objectLiteralBraces = true;
        })));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `const a = {foo: 1};
const b = {foo: 1, bar: 2};
const c = {shorthand};
const d = {x, y, z};`,
                `const a = { foo: 1 };
const b = { foo: 1, bar: 2 };
const c = { shorthand };
const d = { x, y, z };`
            )
            // @formatter:on
        )
    });

    test('objectLiteralBraces: false - removes spaces inside braces', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces(draft => {
            draft.within.objectLiteralBraces = false;
        })));
        return spec.rewriteRun(
            // @formatter:off
            //language=typescript
            typescript(
                `const a = { foo: 1 };
const b = { foo: 1, bar: 2 };
const c = { shorthand };
const d = { x, y, z };`,
                `const a = {foo: 1};
const b = {foo: 1, bar: 2};
const c = {shorthand};
const d = {x, y, z};`
            )
            // @formatter:on
        )
    });

    test('type parameter default should have space before equals', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            typescript(
                `type Test<TFieldValues extends FieldValues= FieldValues> = TFieldValues;`,
                `type Test<TFieldValues extends FieldValues = FieldValues> = TFieldValues;`
            )
        )
    });

    test('type parameter default without extends should have space before equals', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            typescript(
                `function createArray<T= string>(value: T): T[] { return [value]; }`,
                `function createArray<T = string>(value: T): T[] { return [value]; }`
            )
        )
    });

    test('type parameter bounds space around equals and before the closing bracket or comma', () => {
        spec.recipe = fromVisitor(new SpacesVisitor(spaces()));
        return spec.rewriteRun(
            typescript(`type A<T extends X > = T;`, `type A<T extends X> = T;`),
            typescript(`type B<T  =  X> = T;`, `type B<T = X> = T;`),
            typescript(`type C<T extends X=  Y> = T;`, `type C<T extends X = Y> = T;`),
            typescript(`function f<T extends X , U>() {}`, `function f<T extends X, U>() {}`)
        )
    });
});

class ClearInlineTypeThenSpaces extends JavaScriptVisitor<ExecutionContext> {
    protected override async visitJsCompilationUnit(cu: JS.CompilationUnit, ctx: ExecutionContext): Promise<J | undefined> {
        const edited = await super.visitJsCompilationUnit(cu, ctx) as JS.CompilationUnit;
        return new SpacesVisitor<ExecutionContext>(spaces()).visit(edited, ctx);
    }

    protected override async visitExportSpecifier(exportSpecifier: JS.ExportSpecifier, ctx: ExecutionContext): Promise<J | undefined> {
        return produce(exportSpecifier, draft => {
            draft.typeOnly.element = false;
        });
    }
}
