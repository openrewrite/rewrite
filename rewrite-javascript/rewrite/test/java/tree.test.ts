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

import {randomId} from "../../src";
import {emptyMarkers, markers} from "../../src/markers";
import {JavaScriptParser, JS} from "../../src/javascript";
import {JavaScriptPrinter} from "../../src/javascript/print";
import {PrintOutputCapture} from "../../src/print";
import {emptySpace, Expression, J, rightPadded, space, TextComment} from "../../src/java";

const a: J.Identifier = {
    kind: J.Kind.Identifier,
    id: randomId(),
    prefix: emptySpace,
    markers: emptyMarkers,
    annotations: [],
    simpleName: "a"
};
const parenthesize = (tree: Expression, prefix = emptySpace, after = emptySpace): J.Parentheses<Expression> => ({
    kind: J.Kind.Parentheses,
    id: randomId(),
    prefix,
    markers: emptyMarkers,
    tree: rightPadded(tree, after)
});

describe('Expression.unwrap', () => {
    test('removes every layer of parentheses', () => {
        expect(Expression.unwrap(parenthesize(parenthesize(a)))).toBe(a);
        expect(Expression.unwrap(a)).toBe(a);
        expect(Expression.unwrap(undefined)).toBeUndefined();
    });
});

describe('Expression.unwrapWithSpace', () => {
    const comment = (text: string, suffix: string): TextComment => ({
        kind: J.Kind.TextComment,
        multiline: true,
        text,
        suffix,
        markers: markers({kind: "test.CommentMarker", id: randomId()})
    });
    const withComment = (whitespace: string, text: string, suffix: string): J.Space => ({
        kind: J.Kind.Space,
        whitespace,
        comments: [comment(text, suffix)]
    });

    test('returns an unparenthesized expression with its prefix and no trailing space', () => {
        const expr = {...a, prefix: withComment(" ", "before", "\n")};
        const result = Expression.unwrapWithSpace(expr);
        expect(result.expr).toBe(expr);
        expect(result.prefix).toEqual(expr.prefix);
        expect(result.after).toBe(emptySpace);
    });

    test('accepts optional inputs with the same overload behavior as unwrap', () => {
        expect(Expression.unwrapWithSpace(undefined)).toBeUndefined();
        expectTypeOf(Expression.unwrapWithSpace(a)).toEqualTypeOf<Expression.UnwrappedWithSpace>();
        expectTypeOf(Expression.unwrapWithSpace(a as Expression | undefined))
            .toEqualTypeOf<Expression.UnwrappedWithSpace | undefined>();
    });

    test('returns empty spaces when parentheses carry no trivia', () => {
        const result = Expression.unwrapWithSpace(parenthesize(parenthesize(a)));
        expect(result.expr).toBe(a);
        expect(result.prefix).toBe(emptySpace);
        expect(result.after).toBe(emptySpace);
    });

    test('combines whitespace from every layer in source order', () => {
        const expr = {...a, prefix: space("\t")};
        const outer = parenthesize(parenthesize(expr, space("  "), space("\r\n")), space("\n"), space(" "));
        const result = Expression.unwrapWithSpace(outer);
        expect(result.expr).toBe(expr);
        expect(result.prefix).toEqual(space("\n  \t"));
        expect(result.after).toEqual(space("\r\n "));
    });

    test('preserves comment ownership, suffixes and markers without modifying the input', () => {
        const innerPrefix = withComment("\t", "inner", " ");
        const middlePrefix = withComment(" ", "middle", "\n");
        const outerPrefix = withComment("\n", "outer", "  ");
        const innerAfter = withComment(" ", "innerEnd", "\t");
        const outerAfter = withComment("\r\n", "outerEnd", " ");
        const expr = {...a, prefix: innerPrefix};
        const outer = parenthesize(parenthesize(expr, middlePrefix, innerAfter), outerPrefix, outerAfter);
        const original = JSON.stringify(outer);
        const result = Expression.unwrapWithSpace(outer);
        expect(result.expr).toBe(expr);
        expect(result.prefix).toEqual({
            kind: J.Kind.Space,
            whitespace: "\n",
            comments: [
                {...outerPrefix.comments[0], suffix: "   "},
                {...middlePrefix.comments[0], suffix: "\n\t"},
                innerPrefix.comments[0]
            ]
        });
        expect(result.after).toEqual({
            kind: J.Kind.Space,
            whitespace: " ",
            comments: [
                {...innerAfter.comments[0], suffix: "\t\r\n"},
                outerAfter.comments[0]
            ]
        });
        expect(JSON.stringify(outer)).toBe(original);
    });

    test('appends whitespace-only layers to the last comment suffix', () => {
        const prefix = withComment(" ", "outer", "\n");
        const after = withComment("\t", "innerEnd", " ");
        const outer = parenthesize(parenthesize({...a, prefix: space("  ")}, space("\t"), after), prefix, space("\n"));
        const result = Expression.unwrapWithSpace(outer);
        expect(result.prefix).toEqual({...prefix, comments: [{...prefix.comments[0], suffix: "\n\t  "}]});
        expect(result.after).toEqual({...after, comments: [{...after.comments[0], suffix: " \n"}]});
    });

    test('leaves markers on their original nodes and padding', () => {
        const expr = {...a, markers: markers({kind: "test.InnerMarker", id: randomId()})};
        const assertion = {kind: JS.Markers.NonNullAssertion, id: randomId(), prefix: withComment(" ", "marker", " ")};
        const outer = {
            ...parenthesize(expr),
            markers: markers(assertion),
            tree: rightPadded(expr, emptySpace, markers({kind: "test.PaddingMarker", id: randomId()}))
        };
        const result = Expression.unwrapWithSpace(outer);
        expect(result.expr).toBe(expr);
        expect(result.expr.markers).toBe(expr.markers);
        expect(result.prefix).toBe(emptySpace);
        expect(result.after).toBe(emptySpace);
        expect(outer.markers.markers).toHaveLength(1);
        expect(outer.tree.markers.markers).toHaveLength(1);
    });

    test.for([
        " ( value )",
        " (  (\tvalue \r\n) )",
        " /*outer*/ ( /*middle*/ ( /*inner*/ value /*innerEnd*/ ) /*outerEnd*/ )",
        " ( //middle\n ( //inner\n value //innerEnd\n ) //outerEnd\n )",
        " (/** one */ /* two */ (value /* three */ /** four */))"
    ])('prints nested trivia in source order: %s', async input => {
        const cu = await new JavaScriptParser().parseOne({text: `const result =${input};`, sourcePath: 'unwrap.ts'}) as JS.CompilationUnit;
        const declaration = cu.statements[0].element as J.VariableDeclarations;
        const original = declaration.variables[0].element.initializer!.element;
        const result = Expression.unwrapWithSpace(original);
        const printer = new JavaScriptPrinter();
        const out = new PrintOutputCapture();
        const replacement = {...result.expr, prefix: result.prefix};
        await printer.visit(replacement, out);
        await printer.visitSpace(result.after, out);
        expect(out.out).toBe(input.replace(/[()]/g, ""));
    });
});
