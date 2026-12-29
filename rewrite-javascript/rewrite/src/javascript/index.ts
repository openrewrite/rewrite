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
export * from "./tree";
export * from "./visitor";
export * from "./assertions";
export * from "./parser";
export * from "./style";
export * from "./markers";
export * from "./node-resolution-result";
export * from "./node-runtime";
export * from "./package-json-parser";
export * from "./package-manifest";
export * from "./syntax";
export * from "./package-manager";
export * from "./dependency-manager";
export * from "./preconditions";
export * from "./templating/index";
export * from "./method-matcher";
export * from "./format";
export * from "./autodetect";
export * from "./tree-debug";
// The comparator visitors stay internal so what they compare is free to change.
export {isEqual} from "./comparator";
export * from "./type-report";
export * from "./project-parser";
export {isEsModule, isUseStrict, isStrictCode} from "./strict-code";

export type {Scope, Meaning, Reference} from "./scope";
// `cursorOf` is deliberately absent: a visitor of one's own reaches `this.cursor` directly, and
// the free functions that have no visitor to reach it through are already in this list.
export {
    scopeOf, namesDeclaredIn, namesDeclaredWithin, namesUsedIn, namesUsedWithin, namesReferencedWithin, bindingNames,
    deconflict, isReference, isValueReference, isWrite, isAssignmentTarget, resolve, referencesOf, declarationsOf,
    compilationUnitOf, walk
} from "./scope";
export type {QuoteChar, AddImportOptions} from "./add-import";
export {
    ImportStyle, moduleNameOf, AddImport, hasEsmSyntax, isCommonJs, isDirective, prologueLength, withStringValue,
    requiredModule, preferredQuote, quoted
} from "./add-import";
export {
    isObjectLiteral, isFunctionOrClassExpression, functionExpressionOf, leftmostExpression, leftmostChild,
    isLeftmostChild
} from "./templating/precedence";
export type {StatementContext} from "./templating/asi";
export {endsUnterminated, startsWithContinuationToken, needsSeparatingSemicolon} from "./templating/asi";
// AMD mechanics `recipes-ui5` builds on directly, beyond the `maybeBind` surface below.
export type {AmdBlock, AmdCalleeOptions} from "./amd";
export {
    DEFAULT_AMD_CALLEES, amdBlockOf, enclosingAmdBlock, present, elementsOf, parametersOf, identifierOf,
    dependencyNames, parameterNames, bodyOf, references, namesUsed, lastSegment, derivedBindingName,
    withDependency, withUnboundDependency, withoutDependencyAt, withFactoryBody,
    RemoveAmdDependency, removeNewlyUnusedAmdBindings
} from "./amd";
export type {MaybeBindOptions, MaybeUnbindOptions, MaybeRebindOptions, ModuleBindings} from "./binding";
export {maybeBind, maybeUnbind, maybeRebind, moduleBindings, isAmdBlock, maybeRemoveImport, maybeAddImport} from "./binding";
export * from "./remove-import";
export * from "./cleanup/index";
export * from "./recipes/index";
export * from "./search/index";
export * from "./migrate/index";
export * from "./migrate/es6/index";
export * from "./migrate/typescript/index";

import "./print";
import "./rpc";
