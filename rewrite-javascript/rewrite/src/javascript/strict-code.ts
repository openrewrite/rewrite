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
import {Cursor, isTree} from "../tree";
import {J} from "../java/tree";
import {hasEsmSyntax, prologueLength} from "./add-import";
import {JS} from "./tree";

/**
 * Whether `cu` is an ES module: it has a `.mjs` or `.mts` path, or ES module syntax per {@link hasEsmSyntax}.
 */
export function isEsModule(cu: JS.CompilationUnit): boolean {
    return cu.sourcePath.endsWith(".mjs") || cu.sourcePath.endsWith(".mts") || hasEsmSyntax(cu);
}

/**
 * Whether `statement` is spelled exactly `'use strict'` or `"use strict"`, with no escapes or line
 * continuations. Only its position decides whether it is a directive; see {@link prologueLength}.
 */
export function isUseStrict(statement: J | undefined): boolean {
    const expression = statement?.kind === JS.Kind.ExpressionStatement
        ? (statement as JS.ExpressionStatement).expression : statement;
    if (expression?.kind !== J.Kind.Literal) {
        return false;
    }
    const literal = expression as J.Literal;
    return (literal.valueSource === '"use strict"' || literal.valueSource === "'use strict'") &&
        !literal.unicodeEscapes?.length;
}

/**
 * Whether the code at `cursor` is strict mode code: the file is an ES module, the file or an enclosing
 * function has a `'use strict'` directive, or the cursor is inside a class, including its heritage and
 * computed keys. The check is syntactic, so tsconfig's `alwaysStrict` and similar settings are not read.
 */
export function isStrictCode(cursor: Cursor): boolean {
    let child: J | undefined;
    for (let c: Cursor | undefined = cursor; c; c = c.parent) {
        const node = c.value as J | undefined;
        switch (node?.kind) {
            case JS.Kind.CompilationUnit: {
                const cu = node as JS.CompilationUnit;
                return isEsModule(cu) || hasUseStrict(cu);
            }
            case J.Kind.ClassDeclaration:
                if ((node as J.ClassDeclaration).classKind.type === J.ClassDeclaration.Kind.Type.Class) {
                    return true;
                }
                break;
            case J.Kind.MethodDeclaration:
                if (hasUseStrict((node as J.MethodDeclaration).body)) {
                    return true;
                }
                break;
            case JS.Kind.ComputedPropertyMethodDeclaration: {
                const method = node as JS.ComputedPropertyMethodDeclaration;
                if (child?.id !== method.name.id && hasUseStrict(method.body)) {
                    return true;
                }
                break;
            }
            case JS.Kind.ArrowFunction:
                if (hasUseStrictBody((node as JS.ArrowFunction).lambda.body)) {
                    return true;
                }
                break;
            case J.Kind.Lambda:
                if (hasUseStrictBody((node as J.Lambda).body)) {
                    return true;
                }
                break;
        }
        if (isTree(node)) {
            child = node;
        }
    }
    return false;
}

function hasUseStrictBody(body: J): boolean {
    return body.kind === J.Kind.Block && hasUseStrict(body as J.Block);
}

function hasUseStrict(container: JS.CompilationUnit | J.Block | undefined): boolean {
    if (container) {
        const length = prologueLength(container);
        for (let i = 0; i < length; i++) {
            if (isUseStrict(container.statements[i].element)) {
                return true;
            }
        }
    }
    return false;
}
