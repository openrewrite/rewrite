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
import {J, Statement} from '../../java';
import {findMarker} from '../../markers';
import {Cursor, isTree} from '../../tree';
import {JS} from '../tree';
import {enclosingTree, isLeftmostChild, leftmostExpression} from './precedence';

export type StatementContext = 'statements' | 'classBody';

export function endsUnterminated(statement: J.RightPadded<Statement>): boolean {
    return !findMarker(statement, J.Markers.Semicolon) && endsInContinuableToken(statement.element as J);
}

function endsInContinuableToken(node: J): boolean {
    if (findMarker(node, J.Markers.Semicolon)) {
        return false;
    }
    switch (node.kind) {
        case J.Kind.Empty:
        case J.Kind.Block:
        case J.Kind.ClassDeclaration:
        case J.Kind.DoWhileLoop:
        case J.Kind.Switch:
        case J.Kind.Try:
        case J.Kind.Break:
        case J.Kind.Continue:
        case JS.Kind.Import:
        case JS.Kind.ExportDeclaration:
        case JS.Kind.NamespaceDeclaration:
        case JS.Kind.Shebang:
            return false;
        case J.Kind.MethodDeclaration:
        case JS.Kind.ComputedPropertyMethodDeclaration:
            return !(node as J.MethodDeclaration | JS.ComputedPropertyMethodDeclaration).body;
        case JS.Kind.ExpressionStatement: {
            const expression = (node as JS.ExpressionStatement).expression;
            return !(expression.kind === J.Kind.Identifier && (expression as J.Identifier).simpleName === 'debugger') &&
                endsInContinuableToken(expression);
        }
        case JS.Kind.StatementExpression: {
            const statement = (node as JS.StatementExpression).statement as J;
            return statement.kind === J.Kind.MethodDeclaration || statement.kind === J.Kind.ClassDeclaration ||
                endsInContinuableToken(statement);
        }
        case J.Kind.VariableDeclarations: {
            const declarations = node as J.VariableDeclarations;
            const last = declarations.variables[declarations.variables.length - 1];
            if (!last || findMarker(last, J.Markers.Semicolon)) {
                return false;
            }
            const initializer = last.element.initializer;
            return initializer ? endsInContinuableToken(initializer.element) : !!declarations.typeExpression;
        }
        case JS.Kind.ScopedVariableDeclarations: {
            const variables = (node as JS.ScopedVariableDeclarations).variables;
            const last = variables[variables.length - 1];
            return !!last && endsUnterminated(last);
        }
        case J.Kind.If: {
            const statement = node as J.If;
            return endsUnterminated(statement.elsePart?.body ?? statement.thenPart);
        }
        case J.Kind.IfElse:
            return endsUnterminated((node as J.If.Else).body);
        case J.Kind.WhileLoop:
        case J.Kind.ForLoop:
        case J.Kind.ForEachLoop:
        case JS.Kind.ForInLoop:
        case JS.Kind.WithStatement:
            return endsUnterminated((node as J.WhileLoop | JS.WithStatement).body);
        case JS.Kind.ForOfLoop:
            return endsUnterminated((node as JS.ForOfLoop).loop.body);
        case J.Kind.Label:
            return endsInContinuableToken((node as J.Label).statement as J);
        case J.Kind.Return: {
            const expression = (node as J.Return).expression;
            return !!expression && endsInContinuableToken(expression);
        }
        case J.Kind.Throw:
            return endsInContinuableToken((node as J.Throw).exception);
        case J.Kind.Yield: {
            const value = (node as J.Yield).value;
            return !!value && endsInContinuableToken(value);
        }
        case JS.Kind.ArrowFunction:
            return endsInContinuableToken((node as JS.ArrowFunction).lambda.body as J);
        case J.Kind.Lambda:
            return endsInContinuableToken((node as J.Lambda).body as J);
        case J.Kind.Assignment:
            return endsInContinuableToken((node as J.Assignment).assignment.element);
        case J.Kind.AssignmentOperation:
        case JS.Kind.AssignmentOperation:
            return endsInContinuableToken((node as J.AssignmentOperation).assignment);
        case J.Kind.Binary:
        case JS.Kind.Binary:
            return endsInContinuableToken((node as J.Binary | JS.Binary).right);
        case J.Kind.Ternary:
            return endsInContinuableToken((node as J.Ternary).falsePart.element);
        case JS.Kind.ExportAssignment:
            return endsInContinuableToken((node as JS.ExportAssignment).expression.element);
        case JS.Kind.PropertyAssignment: {
            const initializer = (node as JS.PropertyAssignment).initializer;
            return !!initializer && endsInContinuableToken(initializer);
        }
        default:
            return true;
    }
}

export function startsWithContinuationToken(statement: J, context: StatementContext): boolean {
    const first = leftmostExpression(statement);
    switch (first.kind) {
        case J.Kind.Parentheses:
        case J.Kind.ControlParentheses:
        case J.Kind.NewArray:
        case J.Kind.TypeCast:
        case JS.Kind.ComputedPropertyName:
        case JS.Kind.TemplateExpression:
        case JS.Kind.JsxTag:
            return true;
        case J.Kind.Literal: {
            const source = (first as J.Literal).valueSource;
            return !!source && (source.startsWith('/') || source.startsWith('`'));
        }
        case J.Kind.Unary: {
            const operator = (first as J.Unary).operator.element;
            return operator === J.Unary.Type.Positive || operator === J.Unary.Type.Negative;
        }
        case JS.Kind.TypeTreeExpression:
            return startsWithContinuationToken((first as JS.TypeTreeExpression).expression, context);
        case JS.Kind.ArrowFunction: {
            const arrow = first as JS.ArrowFunction;
            return arrow.leadingAnnotations.length === 0 && arrow.modifiers.length === 0 &&
                (!!arrow.typeParameters || arrow.lambda.parameters.parenthesized);
        }
        case J.Kind.Lambda:
            return (first as J.Lambda).parameters.parenthesized;
        case J.Kind.Identifier: {
            const identifier = first as J.Identifier;
            return identifier.annotations.length === 0 &&
                (!!findMarker(identifier, JS.Markers.Computed) ||
                    (context === 'classBody' && (identifier.simpleName === 'in' || identifier.simpleName === 'instanceof')));
        }
        case J.Kind.MethodDeclaration:
        case JS.Kind.ComputedPropertyMethodDeclaration: {
            const method = first as J.MethodDeclaration | JS.ComputedPropertyMethodDeclaration;
            if (method.leadingAnnotations.length > 0 || method.modifiers.length > 0 ||
                findMarker(method, JS.Markers.FunctionDeclaration)) {
                return false;
            }
            return findMarker(method, JS.Markers.Generator) ? context === 'classBody' :
                startsWithContinuationToken(method.name, context);
        }
        case J.Kind.VariableDeclarations: {
            const declarations = first as J.VariableDeclarations;
            return context === 'classBody' && declarations.leadingAnnotations.length === 0 &&
                declarations.modifiers.length === 0 && !!declarations.variables[0] &&
                startsWithContinuationToken(declarations.variables[0].element.name, context);
        }
        case JS.Kind.PropertyAssignment: {
            const property = first as JS.PropertyAssignment;
            return context === 'classBody' && property.modifiers.length === 0 &&
                startsWithContinuationToken(property.name.element, context);
        }
        default:
            return false;
    }
}

export function needsSeparatingSemicolon(cursor: Cursor, statement: J, side: 'before' | 'after' = 'before'): boolean {
    const slot = statementSlot(cursor, side);
    if (!slot) {
        return false;
    }
    const {statements, index, context} = slot;
    if (side === 'before') {
        return index > 0 && endsUnterminated(statements[index - 1]) && startsWithContinuationToken(statement, context);
    }
    return index + 1 < statements.length &&
        endsUnterminated({...statements[index], element: statement as Statement}) &&
        startsWithContinuationToken(statements[index + 1].element as J, context);
}

interface StatementSlot {
    statements: J.RightPadded<Statement>[];
    index: number;
    context: StatementContext;
}

function statementSlot(cursor: Cursor, side: 'before' | 'after'): StatementSlot | undefined {
    const value = cursor.value;
    let child: J = value.kind === J.Kind.RightPadded ? value.element : value;
    for (let current = cursor.parent; current; current = current.parent) {
        if (!isTree(current.value)) {
            continue;
        }
        const parent = current.value as J;
        let statements: J.RightPadded<Statement>[] | undefined;
        let context: StatementContext = 'statements';
        switch (parent.kind) {
            case JS.Kind.CompilationUnit:
                statements = (parent as JS.CompilationUnit).statements;
                break;
            case J.Kind.Block: {
                const owner = enclosingTree(current.parent);
                if (owner?.kind === J.Kind.NewClass || owner?.kind === JS.Kind.TypeLiteral) {
                    return undefined;
                }
                statements = (parent as J.Block).statements;
                context = owner?.kind === J.Kind.ClassDeclaration ? 'classBody' : 'statements';
                break;
            }
            case J.Kind.Case:
                statements = (parent as J.Case).statements.elements;
                break;
        }
        if (statements) {
            const index = statements.findIndex(s => s.element.id === child.id);
            return index < 0 ? undefined : {statements, index, context};
        }
        if (side === 'before' ? !isLeftmostChild(parent, child) :
            parent.kind !== JS.Kind.ExpressionStatement || (parent as JS.ExpressionStatement).expression.id !== child.id) {
            return undefined;
        }
        child = parent;
    }
    return undefined;
}
