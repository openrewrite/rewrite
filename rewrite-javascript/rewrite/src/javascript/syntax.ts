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
import {emptySpace, Expression, isIdentifier, isStringLiteral, J, singleSpace, Type} from "../java";
import {emptyMarkers} from "../markers";
import {Cursor, Tree} from "../tree";
import {randomId} from "../uuid";
import {JS} from "./tree";
import {present} from "./amd";
import {moduleNameOf, QuoteChar, quoted, withStringValue} from "./add-import";
import {functionExpressionOf} from "./templating/precedence";
import ts from "typescript";

/**
 * The string a string literal holds, or `undefined` for any other node. A regular expression
 * literal, whose `value` holds its source, is no string literal.
 */
export function stringValue(node: J | undefined): string | undefined {
    return isStringLiteral(node) && !node.valueSource?.startsWith('/') ? node.value : undefined;
}

/** The arguments of a call, with the `J.Empty` standing in for an empty list dropped. */
export function argumentsOf(call: { arguments: J.Container<Expression> }): Expression[] {
    return present(call.arguments.elements).map(e => e.element);
}

/** The module an import's specifier names, or `undefined` where the specifier is no string literal. */
export function importModule(jsImport: JS.Import): string | undefined {
    const specifier = jsImport.moduleSpecifier?.element;
    return stringValue(specifier) !== undefined ? moduleNameOf(specifier as J.Literal) : undefined;
}

/**
 * The number a numeric literal holds, signed by any `-` or `+` in front of it, so `-1` is `-1` and
 * `+1` is `1`. Any other node, a parenthesized one or a `bigint` literal included, holds none.
 */
export function numberValue(node: J | undefined): number | undefined {
    if (node?.kind === J.Kind.Unary) {
        const unary = node as J.Unary;
        const operator = unary.operator.element;
        const operand = operator === J.Unary.Type.Negative || operator === J.Unary.Type.Positive
            ? numberValue(unary.expression)
            : undefined;
        return operand !== undefined && operator === J.Unary.Type.Negative ? -operand : operand;
    }
    return node?.kind === J.Kind.Literal && typeof (node as J.Literal).value === 'number'
        ? (node as J.Literal).value as number
        : undefined;
}

/**
 * The key an object literal member is read with, as JavaScript spells it: `'a'` for `a: 1`, `'a': 1`,
 * `['a']: 1`, the shorthand `{a}` (a `JS.PropertyAssignment` without a colon) and the method `a() {}`, and `'16'` for `0x10: 1`, since a numeric key
 * names the property its number prints as. A computed key that is not a literal, `[k]: 1`, has no key
 * that can be known here, and neither has a spread, a private name or anything that is no member.
 */
export function propertyName(member: J | undefined): string | undefined {
    switch (member?.kind) {
        case JS.Kind.PropertyAssignment: {
            const name = (member as JS.PropertyAssignment).name.element;
            if (isIdentifier(name)) {
                return name.simpleName;
            }
            return literalKey(name.kind === JS.Kind.ComputedPropertyName
                ? (name as JS.ComputedPropertyName).expression.element
                : name);
        }
        case J.Kind.MethodDeclaration:
            return writtenKey((member as J.MethodDeclaration).name.simpleName);
        case JS.Kind.ComputedPropertyMethodDeclaration:
            return literalKey((member as JS.ComputedPropertyMethodDeclaration).name.expression.element);
        default:
            return undefined;
    }
}

function literalKey(node: J): string | undefined {
    const string = stringValue(node);
    if (string !== undefined) {
        return string;
    }
    const value = node.kind === J.Kind.Literal ? (node as J.Literal).value : undefined;
    return typeof value === 'number' || typeof value === 'bigint' ? String(value) : undefined;
}

/** Whether `text` can be written as a bare property key, a reserved word such as `default` included. */
function isIdentifierName(text: string): boolean {
    const codePoints = [...text].map(c => c.codePointAt(0)!);
    return codePoints.length > 0 && ts.isIdentifierStart(codePoints[0], ts.ScriptTarget.Latest) &&
        codePoints.slice(1).every(c => ts.isIdentifierPart(c, ts.ScriptTarget.Latest));
}

/** A method's name holds its key as written, `'a-b'` with its quotes or `0x10` unconverted. */
function writtenKey(text: string): string | undefined {
    if (isIdentifierName(text)) {
        return text;
    }
    const scanner = ts.createScanner(ts.ScriptTarget.Latest, false, ts.LanguageVariant.Standard, text);
    const token = scanner.scan();
    if (scanner.getTokenEnd() !== text.length) {
        return undefined;
    }
    switch (token) {
        case ts.SyntaxKind.StringLiteral:
            return scanner.getTokenValue();
        case ts.SyntaxKind.NumericLiteral:
            return String(Number(scanner.getTokenValue()));
        case ts.SyntaxKind.BigIntLiteral:
            return String(BigInt(scanner.getTokenValue().slice(0, -1)));
        default:
            return undefined;
    }
}

/**
 * The property of `objectLiteral` read with `key`, see {@link propertyName}. Where the key is given
 * more than once, the last one wins, as it does when the literal is evaluated, so a method declared
 * after the property hides it. What a spread contributes is not looked into. A shorthand's
 * `initializer`, as in `({a = 1} = o)`, is a default rather than the value.
 */
export function propertyOf(objectLiteral: J.NewClass | undefined, key: string): JS.PropertyAssignment | undefined {
    const statements = objectLiteral?.body?.statements ?? [];
    for (let i = statements.length - 1; i >= 0; i--) {
        const member = statements[i].element;
        if (propertyName(member) === key) {
            return member.kind === JS.Kind.PropertyAssignment ? member as JS.PropertyAssignment : undefined;
        }
    }
    return undefined;
}

/**
 * `member` read with `key` instead, keeping how its key is written where `key` allows: an
 * identifier stays one where `key` is a valid identifier and becomes a string literal in `quote`
 * otherwise, a string literal keeps its quotes, and a computed literal key stays computed. A
 * shorthand `{a}` becomes `{key: a}`, so that it still holds the value of `a`. A computed key that
 * is not a literal, `[k]`, is left as it is, since what it names cannot be known, and so is a
 * member that is no `JS.PropertyAssignment`, such as a method or a spread.
 */
export function withPropertyName<T extends J>(member: T, key: string, quote: QuoteChar = "'"): T {
    if (member.kind !== JS.Kind.PropertyAssignment || propertyName(member) === key) {
        return member;
    }
    return renamedProperty(member as unknown as JS.PropertyAssignment, key, quote) as unknown as T;
}

function renamedProperty(property: JS.PropertyAssignment, key: string, quote: QuoteChar): JS.PropertyAssignment {
    const name = property.name.element;
    if (name.kind === JS.Kind.ComputedPropertyName) {
        const computed = name as JS.ComputedPropertyName;
        const inner = computed.expression.element;
        if (literalKey(inner) === undefined) {
            return property;
        }
        const renamed: JS.ComputedPropertyName = {
            ...computed,
            expression: {...computed.expression, element: stringKey(inner, key, quote)}
        };
        return {...property, name: {...property.name, element: renamed}};
    }
    if (isIdentifier(name) && property.assigmentToken === JS.PropertyAssignment.Token.Equals) {
        return expandedShorthand(property, name, key, quote);
    }
    if (isIdentifier(name) || name.kind === J.Kind.Literal) {
        return {...property, name: {...property.name, element: keyNode(name, key, quote)}};
    }
    return property;
}

function keyNode(written: J, key: string, quote: QuoteChar): Expression {
    if (isIdentifierName(key) && !isStringLiteral(written)) {
        return isIdentifier(written)
            ? {...written, simpleName: key} as J.Identifier
            : identifier(written.prefix, key);
    }
    return stringKey(written, key, quote);
}

function stringKey(written: J, key: string, quote: QuoteChar): J.Literal {
    const source = written.kind === J.Kind.Literal ? (written as J.Literal).valueSource : undefined;
    if (source?.startsWith("'") || source?.startsWith('"')) {
        return withStringValue(written as J.Literal, key);
    }
    return {
        kind: J.Kind.Literal,
        id: randomId(),
        prefix: written.prefix,
        markers: written.markers,
        value: key,
        valueSource: quoted(key, quote),
        type: Type.Primitive.String
    };
}

function identifier(prefix: J.Space, simpleName: string): J.Identifier {
    return {
        kind: J.Kind.Identifier,
        id: randomId(),
        prefix,
        markers: emptyMarkers,
        annotations: [],
        simpleName
    };
}

/** `{a}` as `{key: a}`, and `{a = 1}` as `{key: a = 1}`, with `a` still the reference it was. */
function expandedShorthand(property: JS.PropertyAssignment, reference: J.Identifier, key: string, quote: QuoteChar): JS.PropertyAssignment {
    const fallback = property.initializer;
    const value: Expression = fallback === undefined ? {...reference, prefix: singleSpace} : {
        kind: J.Kind.Assignment,
        id: randomId(),
        prefix: singleSpace,
        markers: emptyMarkers,
        variable: {...reference, prefix: emptySpace},
        assignment: {kind: J.Kind.LeftPadded, before: property.name.after, element: fallback, markers: emptyMarkers},
        type: reference.type
    } as J.Assignment;
    const keyed = keyNode(identifier(reference.prefix, reference.simpleName), key, quote);
    return {
        ...property,
        name: {...property.name, element: keyed, after: emptySpace},
        assigmentToken: JS.PropertyAssignment.Token.Colon,
        initializer: value
    };
}

/** Whether `node` is `module.exports`, in any number of parentheses. */
export function isModuleExports(node: J | undefined): boolean {
    const unwrapped = Expression.unwrap(node as Expression | undefined);
    if (unwrapped?.kind !== J.Kind.FieldAccess) {
        return false;
    }
    const access = unwrapped as J.FieldAccess;
    return access.name.element.simpleName === 'exports' && isIdentifier(access.target) &&
        access.target.simpleName === 'module';
}

/**
 * Whether `node` is a function written where a value goes: an arrow function, or a function
 * expression `function () {}` in the `JS.StatementExpression` the parser wraps it in. A function
 * declaration, a method and a class expression are not.
 */
export function isFunctionExpression(node: Tree | undefined): node is JS.ArrowFunction | JS.StatementExpression {
    return node?.kind === JS.Kind.ArrowFunction || (isJ(node) && functionExpressionOf(node) !== undefined);
}

/**
 * Whether `node` is a function: one {@link isFunctionExpression} accepts, or the `J.MethodDeclaration`
 * of a function declaration, a function expression, or a method or accessor of a class or object
 * literal, a computed one included. A class expression is not one, and neither is the `J.Lambda`
 * inside an arrow function, so that the nearest function enclosing a cursor is the arrow function
 * carrying its modifiers. {@link functionOf} reads the function out of whichever it is.
 */
export function isFunctionLike(node: Tree | undefined): node is JS.ArrowFunction | J.MethodDeclaration |
    JS.ComputedPropertyMethodDeclaration | JS.StatementExpression {
    return functionOf(node) !== undefined;
}

/** The function `node` is, unwrapped from the `JS.StatementExpression` around a function expression. */
export function functionOf(node: Tree | undefined): JS.ArrowFunction | J.MethodDeclaration |
    JS.ComputedPropertyMethodDeclaration | undefined {
    switch (node?.kind) {
        case JS.Kind.ArrowFunction:
            return node as JS.ArrowFunction;
        case J.Kind.MethodDeclaration:
            return node as J.MethodDeclaration;
        case JS.Kind.ComputedPropertyMethodDeclaration:
            return node as JS.ComputedPropertyMethodDeclaration;
        default:
            return isJ(node) ? functionExpressionOf(node) : undefined;
    }
}

/**
 * The function `cursor` is in, as {@link functionOf} reads it, or `undefined` outside any. A cursor
 * on a function answers that function itself, as {@link Cursor.firstEnclosing} does.
 */
export function enclosingFunction(cursor: Cursor): JS.ArrowFunction | J.MethodDeclaration |
    JS.ComputedPropertyMethodDeclaration | undefined {
    return functionOf(cursor.firstEnclosing(isFunctionLike));
}

function isJ(node: unknown): node is J {
    return typeof node === 'object' && node !== null && 'prefix' in node;
}

/**
 * The body of a function as {@link isFunctionLike} counts them: a block, or the expression an
 * arrow function returns. `undefined` for anything else, and for a declaration without a body.
 */
export function functionBodyOf(fn: Tree | undefined): J | undefined {
    const callable = functionOf(fn);
    return callable?.kind === JS.Kind.ArrowFunction
        ? (callable as JS.ArrowFunction).lambda.body
        : (callable as J.MethodDeclaration | JS.ComputedPropertyMethodDeclaration | undefined)?.body;
}

/** A parameter of a function, as {@link functionParameters} reads it. */
export interface FunctionParameter {
    readonly parameter: J;
    /** The name the parameter binds, `undefined` for a destructuring pattern. */
    readonly name: string | undefined;
    /** Whether it is a rest parameter, `...rest`, which binds an array of the remaining arguments. */
    readonly rest: boolean;
}

/**
 * The parameters of a function as {@link isFunctionLike} counts them, in order and without the
 * `J.Empty` of an empty list or trailing comma. `undefined` for a node that is no function.
 */
export function functionParameters(fn: Tree | undefined): FunctionParameter[] | undefined {
    const callable = functionOf(fn);
    if (callable === undefined) {
        return undefined;
    }
    const parameters: readonly J.RightPadded<J>[] = callable.kind === JS.Kind.ArrowFunction
        ? (callable as JS.ArrowFunction).lambda.parameters.parameters
        : (callable as J.MethodDeclaration | JS.ComputedPropertyMethodDeclaration).parameters.elements;
    return parameters
        .map(p => p.element)
        .filter(p => p.kind !== J.Kind.Empty)
        .map(functionParameter);
}

function functionParameter(parameter: J): FunctionParameter {
    const declared = parameter.kind === J.Kind.VariableDeclarations
        ? (parameter as J.VariableDeclarations).variables[0]?.element.name
        : parameter;
    const rest = declared?.kind === JS.Kind.Spread;
    const name = rest ? (declared as JS.Spread).expression : declared;
    return {parameter, name: name && isIdentifier(name) ? name.simpleName : undefined, rest};
}

/**
 * The names the parameters of a function bind, see {@link functionParameters}: `rest` for `...rest`,
 * `a` for `a = 1`, `undefined` for a destructuring pattern.
 */
export function functionParameterNames(fn: Tree | undefined): (string | undefined)[] | undefined {
    return functionParameters(fn)?.map(p => p.name);
}
