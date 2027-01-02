// noinspection JSUnusedLocalSymbols,TypeScriptMissingConfigOption,TypeScriptCheckImport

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
import {RecipeSpec} from "../../src/test";
import {javascript, JavaScriptParser, JavaScriptVisitor, JS, npm, packageJson, tsx, typescript} from "../../src/javascript";
import {J, Type} from "../../src/java";
import {ExecutionContext, foundSearchResult, Recipe} from "../../src";
import {withDir} from "tmp-promise";
import * as fs from "node:fs";
import * as path from "node:path";
import {renderType} from "../../src/javascript/type-report";
import FullyQualified = Type.FullyQualified;

describe('JavaScript type mapping', () => {
    describe('primitive types', () => {
        test('should map number literals', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Literal && typeof (node as J.Literal).value === 'number') {
                    return formatPrimitiveType(type);
                }
                return null;
            });

            //language=javascript
            await spec.rewriteRun(
                javascript(
                    "let x = 1;",
                    "let x = /*~~(double)~~>*/1;"
                ),
                javascript(
                    "let y = 1.5;",
                    "let y = /*~~(double)~~>*/1.5;"
                )
            );
        });

        test('should map string literals', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Literal && typeof (node as J.Literal).value === 'string') {
                    return formatPrimitiveType(type);
                }
                return null;
            });

            //language=javascript
            await spec.rewriteRun(
                javascript(
                    'const x = "hello";',
                    'const x = /*~~(String)~~>*/"hello";'
                ),
                javascript(
                    "const y = `template`;",
                    "const y = /*~~(String)~~>*/`template`;"
                )
            );
        });

        test('should map boolean literals', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Literal && typeof (node as J.Literal).value === 'boolean') {
                    return formatPrimitiveType(type);
                }
                return null;
            });

            //language=javascript
            await spec.rewriteRun(
                javascript(
                    "let x = true;",
                    "let x = /*~~(boolean)~~>*/true;"
                ),
                javascript(
                    "let y = false;",
                    "let y = /*~~(boolean)~~>*/false;"
                )
            );
        });

        test('should map null literal', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Literal && (node as J.Literal).value === null) {
                    return formatPrimitiveType(type);
                }
                return null;
            });

            await spec.rewriteRun(
                //language=javascript
                javascript(
                    "let x = null;",
                    "let x = /*~~(null)~~>*/null;"
                )
            );
        });

        test('should map undefined identifier', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'undefined') {
                    return formatPrimitiveType(type);
                }
                return null;
            });

            await spec.rewriteRun(
                //language=javascript
                javascript(
                    "let x = undefined;",
                    "let x = /*~~(None)~~>*/undefined;"
                )
            );
        });

        test('should map bigint literal', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Literal && typeof (node as J.Literal).value === 'bigint') {
                    return formatPrimitiveType(type);
                }
                return null;
            });

            await spec.rewriteRun(
                //language=javascript
                javascript(
                    "let x = 123n;",
                    "let x = /*~~(long)~~>*/123n;"
                )
            );
        });

        test('should map regex literal', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                // Check if it's a regex literal by looking at the valueSource
                if (node?.kind === J.Kind.Literal && (node as J.Literal).valueSource?.startsWith('/')) {
                    return formatPrimitiveType(type);
                }
                return null;
            });

            await spec.rewriteRun(
                //language=javascript
                javascript(
                    "let x = /pattern/gi;",
                    "let x = /*~~(String)~~>*//pattern/gi;"
                )
            );
        });

        test('should map multiple literals with correct types', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Literal) {
                    return formatPrimitiveType(type);
                }
                return null;
            });

            await spec.rewriteRun(
                //language=javascript
                javascript(
                    `
                        const num = 42;
                        const str = "test";
                        const bool = true;
                        const nil = null;
                    `,
                    `
                        const num = /*~~(double)~~>*/42;
                        const str = /*~~(String)~~>*/"test";
                        const bool = /*~~(boolean)~~>*/true;
                        const nil = /*~~(null)~~>*/null;
                    `
                )
            );
        });
        test('should map symbol and unique symbol to the Symbol class', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.MethodInvocation && (node as J.MethodInvocation).name.simpleName === 'for') {
                    return formatKindAndName((type as Type.Method).returnType);
                }
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'u') {
                    return formatKindAndName(type);
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        const s = Symbol.for("x");
                        declare const u: unique symbol;
                    `,
                    `
                        const s = /*~~(Class Symbol)~~>*/Symbol.for("x");
                        declare const /*~~(Class Symbol)~~>*/u: unique symbol;
                    `
                )
            );
        });
    });

    describe('type annotations', () => {
        // TODO: These will be implemented in Phase 2/3
        test.skip('should map type annotations', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((_node, _type) => {
                // Will mark type reference nodes when implemented
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    "let x: number;",
                    "let x: /*~~(double)~~>*/number;"
                )
            );
        });
    });

    describe('cache behavior', () => {
        test('should use same type instance for same primitive types', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Literal && typeof (node as J.Literal).value === 'number') {
                    // If types are cached properly, all should be "double"
                    return formatPrimitiveType(type);
                }
                return null;
            });

            await spec.rewriteRun(
                //language=javascript
                javascript(
                    `
                        let x = 1;
                        let y = 2;
                        let z = 3;
                    `,
                    `
                        let x = /*~~(double)~~>*/1;
                        let y = /*~~(double)~~>*/2;
                        let z = /*~~(double)~~>*/3;
                    `
                )
            );
        });
    });

    describe('union types', () => {
        test('should handle union type with concrete initializer', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Literal && (node as J.Literal).value === "hello") {
                    return formatPrimitiveType(type);
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    'let x: string | number = "hello";',
                    'let x: string | number = /*~~(String)~~>*/"hello";'
                )
            );
        });
    });

    describe('class types', () => {
        test('should map built-in DOM types with correct fully qualified names', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                // Mark HTMLElement type references
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'HTMLElement') {
                    if (Type.isClass(type)) {
                        // Verify we're getting members - HTMLElement has many properties
                        const memberNames = type.members.map(m => m.name);
                        // Check for some known HTMLElement properties
                        const hasExpectedProperties =
                            memberNames.includes('innerHTML') &&
                            memberNames.includes('style') &&
                            memberNames.includes('classList');

                        if (hasExpectedProperties) {
                            return `${type.fullyQualifiedName} (has expected members)`;
                        }
                        return type.fullyQualifiedName;
                    }
                    return null;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        let element: HTMLElement;
                        const div = document.createElement('div');
                        element = div;
                    `,
                    `
                        let element: /*~~(HTMLElement (has expected members))~~>*/HTMLElement;
                        const div = document.createElement('div');
                        element = div;
                    `
                )
            );
        });

        test('should map types from libraries accessible from node_modules', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((_, type) => {
                // Mark any node that has a lodash-related type
                return Type.isClass(type) && type.fullyQualifiedName.includes('LoDash') ?
                    type.fullyQualifiedName : null;
            });

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=typescript
                        typescript(
                            `
                                import _ from 'lodash';

                                const numbers = [1, 2, 3, 4, 5];
                                const doubled = _.map(numbers, n => n * 2);
                                const sum = _.reduce(doubled, (a, b) => a + b, 0);
                            `,
                            `
                                import /*~~(_.LoDashStatic)~~>*/_ from 'lodash';

                                const numbers = [1, 2, 3, 4, 5];
                                const doubled = /*~~(_.LoDashStatic)~~>*/_.map(numbers, n => n * 2);
                                const sum = /*~~(_.LoDashStatic)~~>*/_.reduce(doubled, (a, b) => a + b, 0);
                            `
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "devDependencies": {
                                  "@types/lodash": "^4.14.195"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('deprecated node methods with CommonJS', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((_, type) => {
                return Type.isMethod(type) && type.name === 'isArray' ? FullyQualified.getFullyQualifiedName(type.declaringType) : null;
            });

            //language=typescript
            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        typescript(
                            `
                                const util = require('util');
                                util.isArray([])
                            `,
                            //@formatter:off
                            `
                                const util = require('util');
                                /*~~(util)~~>*/util.isArray([])
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "devDependencies": {
                                  "@types/node": "^20"
                                }
                              }
                            `
                        )
                    )
                )
            }, {unsafeCleanup: true});
        });

        test('Promise not PromiseConstructor', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((_, type) => {
                return Type.isClass(type) ? type.fullyQualifiedName : null;
            });
            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `Promise.resolve("data")`,
                    //@formatter:off
                    `/*~~(Promise)~~>*/Promise.resolve("data")`
                    //@formatter:on
                )
            )
        })

        test('aliased destructured ES6 import has correct method name', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (Type.isMethod(type)) {
                    const method = type as Type.Method;
                    if (FullyQualified.getFullyQualifiedName(method.declaringType) === 'fs') {
                        return method.name;
                    }
                }
                return null;
            });

            //language=typescript
            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        typescript(
                            `
                                import {readFile as rf} from 'fs';

                                rf('test.txt', (err, data) => {
                                    console.log(data);
                                });
                            `,
                            //@formatter:off
                            `
                                import {readFile as rf} from 'fs';

                                /*~~(readFile)~~>*/rf('test.txt', (err, data) => {
                                    console.log(data);
                                });
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "devDependencies": {
                                  "@types/node": "^20"
                                }
                              }
                            `
                        )
                    )
                )
            }, {unsafeCleanup: true});
        })

        test('deprecated node methods with ES6 imports', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((_, type) => {
                return Type.isMethod(type) && type.name === 'isArray' ? FullyQualified.getFullyQualifiedName(type.declaringType) : null;
            });

            //language=typescript
            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        typescript(
                            `
                                import * as util from 'util';

                                util.isArray([])
                            `,
                            //@formatter:off
                            `
                                import * as util from 'util';

                                /*~~(util)~~>*/util.isArray([])
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "devDependencies": {
                                  "@types/node": "^20"
                                }
                              }
                            `
                        )
                    )
                )
            }, {unsafeCleanup: true});
        });

        test('should map tsx types', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((_, type) => {
                // Mark any node that has a react-spinners type
                if (Type.isClass(type) && type.fullyQualifiedName.includes('react-spinners')) {
                    // TODO: Supertype resolution for library types needs investigation
                    // The supertype should be React.Component but is currently undefined
                    // This appears to be a separate issue from parameterized type handling
                    return type.fullyQualifiedName;
                } else {
                    return null;
                }
            });

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=tsx
                        tsx(
                            `
                                import {ClipLoader} from 'react-spinners';

                                const App = () => {
                                    return <ClipLoader color="#36d7b7"/>;
                                };
                            `,
                            `
                                import {/*~~(react-spinners.ClipLoader)~~>*/ClipLoader} from 'react-spinners';

                                const App = () => {
                                    return </*~~(react-spinners.ClipLoader)~~>*/ClipLoader color="#36d7b7"/>;
                                };
                            `
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "react-spinners": "^0.5.0"
                                },
                                "devDependencies": {
                                  "@types/react": "^16.8.0"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('should map user-defined class types', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                // Mark class identifiers
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'Person') {
                    return Type.isClass(type) ? type.fullyQualifiedName : null;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        class Person {
                            name: string;
                            age: number;
                        }
                    `,
                    //@formatter:off
                    `
                        class /*~~(Person)~~>*/Person {
                            name: string;
                            age: number;
                        }
                    `
                    //@formatter:on
                )
            );
        });

        test('should map interface types', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                // Mark interface identifiers
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'User') {
                    return Type.isClass(type) ? type.fullyQualifiedName : null;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        interface User {
                            id: number;
                            email: string;
                        }
                    `,
                    //@formatter:off
                    `
                        interface /*~~(User)~~>*/User {
                            id: number;
                            email: string;
                        }
                    `
                    //@formatter:on
                )
            );
        });

        test('records the interfaces a type implements or extends, unparameterized, beside its supertype', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && ['Base', 'Mid', 'Saver2'].includes((node as J.Identifier).simpleName) &&
                    Type.isClass(type) && type.fullyQualifiedName === (node as J.Identifier).simpleName) {
                    const ifaces = type.interfaces.map(i => i.fullyQualifiedName).join(',');
                    return `${type.supertype?.fullyQualifiedName ?? ''}[${ifaces}]`;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        interface Saver { save(): void }
                        interface Box<T> { get(): T }
                        interface Saver2 extends Saver, Box<string> {}
                        class Base implements Saver2 { save(): void {} get(): string { return ''; } }
                        class Mid extends Base implements Box<number>, Saver { }
                    `,
                    //@formatter:off
                    `
                        interface Saver { save(): void }
                        interface Box<T> { get(): T }
                        interface /*~~([Saver,Box])~~>*/Saver2 extends Saver, Box<string> {}
                        class /*~~([Saver2])~~>*/Base implements /*~~([Saver,Box])~~>*/Saver2 { save(): void {} get(): string { return ''; } }
                        class /*~~(Base[Box,Saver])~~>*/Mid extends /*~~([Saver2])~~>*/Base implements Box<number>, Saver { }
                    `
                    //@formatter:on
                )
            );
        });

        test('reads a class\'s heritage from its class declaration, among merged ones or as an expression', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.NewClass && Type.isClass(type)) {
                    const ifaces = type.interfaces.map(i => i.fullyQualifiedName).join(',');
                    return `${type.supertype?.fullyQualifiedName ?? ''}[${ifaces}]`;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        interface Saver { save(): void }
                        interface Box<T> { get(): T }
                        interface Merged extends Saver {}
                        class Merged implements Box<number>, Saver { save(): void {} get(): number { return 0; } }
                        const Expr = class implements Saver { save(): void {} };
                        new Merged();
                        new Expr();
                    `,
                    //@formatter:off
                    `
                        interface Saver { save(): void }
                        interface Box<T> { get(): T }
                        interface Merged extends Saver {}
                        class Merged implements Box<number>, Saver { save(): void {} get(): number { return 0; } }
                        const Expr = class implements Saver { save(): void {} };
                        /*~~([Saver,Box])~~>*/new Merged();
                        /*~~([Saver])~~>*/new Expr();
                    `
                    //@formatter:on
                )
            );
        });

        test('should map array types as class types', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.NewArray) {
                    // Arrays can be either Class or Parameterized (if they have type arguments)
                    if (Type.isParameterized(type)) {
                        // For parameterized arrays, get the base type name
                        if (Type.isClass(type.type) && type.type.fullyQualifiedName === 'Array') {
                            return 'Array';
                        }
                    } else if (Type.isClass(type)) {
                        if (type.fullyQualifiedName === 'Array') {
                            return 'Array';
                        }
                    }
                    return null;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        let numbers: number[] = [1, 2, 3];
                        let strings: Array<string> = ["a", "b"];
                    `,
                    `
                        let numbers: number[] = /*~~(Array)~~>*/[1, 2, 3];
                        let strings: Array<string> = /*~~(Array)~~>*/["a", "b"];
                    `
                )
            );
        });

        test.skip('should map tuple types', async () => {
            // TODO: Tuples are not recognized as arrays by isArrayType()
            // They need special handling as they are a different TypeScript type
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                // Mark tuple literals
                if (node?.kind === J.Kind.NewArray) {
                    if (Type.isArray(type)) {
                        const elemTypeName = Type.isPrimitive(type.elemType)
                            ? type.elemType.keyword || 'unknown'
                            : Type.isClass(type.elemType)
                                ? 'union'  // Tuples often have union element types
                                : 'unknown';
                        return `Array<${elemTypeName}>`;
                    }
                    // Debug what we get for tuples
                    if (type) {
                        return `NotArray:${type.kind}`;
                    }
                    return 'NO_TYPE';
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        const tuple: [string, number] = ["hello", 42];
                        const triple: [boolean, string, number] = [true, "test", 123];
                    `,
                    `
                        const tuple: [string, number] = /*~~(Array<union>)~~>*/["hello", 42];
                        const triple: [boolean, string, number] = /*~~(Array<union>)~~>*/[true, "test", 123];
                    `
                )
            );
        });

        test('should map readonly array types as class types', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                // Mark array literals assigned to readonly arrays - arrays are now class types
                if (node?.kind === J.Kind.NewArray) {
                    // Arrays can be either Class or Parameterized (if they have type arguments)
                    if (Type.isParameterized(type)) {
                        // For parameterized arrays (including ReadonlyArray<T>), get the base type name
                        if (Type.isClass(type.type) && (type.type.fullyQualifiedName === 'Array' || type.type.fullyQualifiedName === 'ReadonlyArray')) {
                            return 'Array';
                        }
                    } else if (Type.isClass(type)) {
                        // Both readonly and regular arrays should be mapped as Array
                        if (type.fullyQualifiedName === 'Array' || type.fullyQualifiedName === 'ReadonlyArray') {
                            return 'Array';
                        }
                    }
                    return null;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        const readonlyNumbers: readonly number[] = [1, 2, 3];
                        const readonlyStrings: ReadonlyArray<string> = ["a", "b"];
                        const frozenArray = Object.freeze([1, 2, 3]);
                    `,
                    `
                        const readonlyNumbers: readonly number[] = /*~~(Array)~~>*/[1, 2, 3];
                        const readonlyStrings: ReadonlyArray<string> = /*~~(Array)~~>*/["a", "b"];
                        const frozenArray = Object.freeze(/*~~(Array)~~>*/[1, 2, 3]);
                    `
                )
            );
        });

        test.skip('should map function types', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                // Mark function declarations with their method type
                if (node?.kind === J.Kind.MethodDeclaration) {
                    const methodDecl = node as J.MethodDeclaration;
                    if (methodDecl.name.simpleName === 'add') {
                        // Pass the methodType as the type parameter instead
                        // since the predicate function expects it as the second parameter
                        return null; // We'll use the passed-in type parameter
                    }
                }
                // The type parameter contains methodType for MethodDeclaration nodes
                if (type && type.kind === Type.Kind.Method) {
                    const methodType = type as Type.Method;
                    if (methodType.name === 'add') {
                        const params = methodType.parameterNames.join(', ');
                        const returnTypeName = Type.isPrimitive(methodType.returnType)
                            ? methodType.returnType.keyword || 'unknown'
                            : 'unknown';
                        return `(${params}) => ${returnTypeName}`;
                    }
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        function add(a: number, b: number): number {
                            return a + b;
                        }
                    `,
                    `
                        /*~~((a, b) => double)~~>*/
                        function add(a: number, b: number): number {
                            return a + b;
                        }
                    `
                )
            );
        });

        test.skip('should map arrow function types', async () => {
            // TODO: Arrow functions need special handling - methodType might not be attached to Lambda
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, _type) => {
                // Mark arrow functions with their method type
                if (node?.kind === J.Kind.Lambda) {
                    const lambda = node as J.Lambda;
                    // Arrow functions might have methodType attached
                    const methodType = (lambda as any).methodType;
                    if (methodType && methodType.kind === Type.Kind.Method) {
                        const params = methodType.parameterNames.join(', ');
                        const returnTypeName = Type.isPrimitive(methodType.returnType)
                            ? methodType.returnType.keyword || 'unknown'
                            : 'unknown';
                        return `(${params}) => ${returnTypeName}`;
                    }
                    return null;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        const multiply = (x: number, y: number): number => x * y;
                    `,
                    `
                        const multiply = /*~~((x, y) => double)~~>*/(x: number, y: number): number => x * y;
                    `
                )
            );
        });

        test('should map method invocation types', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, _type) => {
                // Mark method invocations with their method type
                if (node?.kind === J.Kind.MethodInvocation) {
                    const invocation = node as J.MethodInvocation;
                    const methodType = invocation.methodType;
                    if (methodType && methodType.kind === Type.Kind.Method) {
                        return `${methodType.name}() returns ${
                            Type.isPrimitive(methodType.returnType)
                                ? methodType.returnType.keyword || 'unknown'
                                : 'unknown'
                        }`;
                    }
                    return null;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        const result = Math.sqrt(16);
                    `,
                    `
                        const result = /*~~(sqrt() returns double)~~>*/Math.sqrt(16);
                    `
                )
            );
        });

        test('should map a callback parameter of an instantiated generic method as a function type', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.MethodInvocation && (node as J.MethodInvocation).name.simpleName === 'map') {
                    const callback = (type as Type.Method).parameterTypes[0];
                    const apply = Type.isClass(callback) ? callback.methods.find(m => m.name === 'apply') : undefined;
                    return `${formatKindAndName(callback)} (${apply?.parameterTypes.map(formatKindAndName).join(', ')})`;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `[1].map(x => x + 1);`,
                    `/*~~(Class ${Type.FUNCTION_TYPE_NAME} (Primitive double, Primitive double, Parameterized Array))~~>*/[1].map(x => x + 1);`
                )
            );
        });

        test('should map a function type that instantiates itself without unbounded recursion', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) =>
                node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'r' ? formatKindAndName(type) : null);

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        type Rec<T> = (x: T) => Rec<T[]>;
                        declare const r: Rec<number>;
                    `,
                    `
                        type Rec<T> = (x: T) => Rec<T[]>;
                        declare const /*~~(Class ${Type.FUNCTION_TYPE_NAME})~~>*/r: Rec<number>;
                    `
                )
            );
        });

        test('should auto-box primitives when methods are called on them', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, _type) => {
                // Mark toString() invocations and verify the declaring type is boxed
                if (node?.kind === J.Kind.MethodInvocation) {
                    const invocation = node as J.MethodInvocation;
                    const methodType = invocation.methodType;
                    if (methodType && methodType.name === 'toString') {
                        // Verify that declaringType is NOT a primitive
                        const isPrimitive = Type.isPrimitive(methodType.declaringType);
                        const declaringTypeName = Type.isClass(methodType.declaringType) ?
                            methodType.declaringType.fullyQualifiedName :
                            'PRIMITIVE';

                        return `toString on ${declaringTypeName} (isPrimitive: ${isPrimitive})`;
                    }
                    return null;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        const a = "test";
                        const hex = a.charCodeAt(0).toString(16);
                    `,
                    `
                        const a = "test";
                        const hex = /*~~(toString on Number (isPrimitive: false))~~>*/a.charCodeAt(0).toString(16);
                    `
                )
            );
        });

        test('a method of an object literal that is typed as a union has no union for a declaring type', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, _type) => {
                if (node?.kind === J.Kind.MethodDeclaration && (node as J.MethodDeclaration).name.simpleName === 'method') {
                    const declaringType = (node as J.MethodDeclaration).methodType?.declaringType;
                    return `declared by ${declaringType?.kind.replace(/.*\$/, '')}`;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        declare function either(): { a: number } | { b: string };
                        const spread = {
                            ...either(),
                            method(value: string) { return value; }
                        };
                    `,
                    `
                        declare function either(): { a: number } | { b: string };
                        const spread = {
                            ...either(),
                            /*~~(declared by Class)~~>*/method(value: string) { return value; }
                        };
                    `
                )
            );
        });

        test('a call is declared on the class that declares the method, not on the receiver\'s class', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) =>
                node?.kind === J.Kind.MethodInvocation && Type.isMethod(type) ?
                    FullyQualified.getFullyQualifiedName(type.declaringType) : null);

            const src = typescript(
                `
                    class Numbers extends Array<number> {}
                    new Numbers().indexOf(1);
                    function first<T extends string[]>(t: T) { return t.indexOf('a'); }
                `,
                //@formatter:off
                `
                    class Numbers extends Array<number> {}
                    /*~~(Array)~~>*/new Numbers().indexOf(1);
                    function first<T extends string[]>(t: T) { return /*~~(Array)~~>*/t.indexOf('a'); }
                `
                //@formatter:on
            );
            src.path = 'main.ts';
            await spec.rewriteRun(src);
        });

        test('a member of a type literal that is a type alias\'s body is declared on the alias, as its calls are', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if ((node?.kind === J.Kind.MethodDeclaration || node?.kind === J.Kind.MethodInvocation) && Type.isMethod(type)) {
                    return FullyQualified.getFullyQualifiedName(type.declaringType);
                }
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'prop' && node.fieldType) {
                    return `owner ${FullyQualified.getFullyQualifiedName((node.fieldType as Type.Variable).owner as FullyQualified)}`;
                }
                return null;
            });

            const src = typescript(
                `
                    export type Inst = { create(input: string): Inst; prop: (n: number) => string; get size(): number };
                    export type Api<T> = { get(): T };
                    declare const i: Inst;
                    declare const a: Api<string>;
                    i.create('b');
                    i.prop(1);
                    a.get();
                `,
                //@formatter:off
                `
                    export type Inst = { /*~~(src/main.Inst)~~>*/create(input: string): Inst; /*~~(owner src/main.Inst)~~>*/prop: (n: number) => string; /*~~(src/main.Inst)~~>*/get size(): number };
                    export type Api<T> = { /*~~(src/main.Api)~~>*/get(): T };
                    declare const i: Inst;
                    declare const a: Api<string>;
                    /*~~(src/main.Inst)~~>*/i.create('b');
                    /*~~(src/main.Inst)~~>*/i./*~~(owner src/main.Inst)~~>*/prop(1);
                    /*~~(src/main.Api)~~>*/a.get();
                `
                //@formatter:on
            );
            src.path = 'src/main.ts';
            await spec.rewriteRun(src);
        });

        test('a type literal typing a property of a named type is named after the property, and one elsewhere declares no type for its members', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) =>
                node?.kind === J.Kind.MethodDeclaration && Type.isMethod(type) ?
                    FullyQualified.getFullyQualifiedName(type.declaringType) : null);

            const src = typescript(
                `
                    export type Wrapped = { nested: { deep(): void } };
                    export type Both = { a(): void } & { b(): void };
                    function f(o: { inline(): void }) {}
                `,
                //@formatter:off
                `
                    export type Wrapped = { nested: { /*~~(src/main.Wrapped.nested)~~>*/deep(): void } };
                    export type Both = { /*~~(<unknown>)~~>*/a(): void } & { /*~~(<unknown>)~~>*/b(): void };
                    /*~~(src/main)~~>*/function f(o: { /*~~(<unknown>)~~>*/inline(): void }) {}
                `
                //@formatter:on
            );
            src.path = 'src/main.ts';
            await spec.rewriteRun(src);
        });

        test('a call or construct signature has no method type, as a call to the value it types is declared on its module', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.MethodDeclaration) {
                    return type ? FullyQualified.getFullyQualifiedName((type as Type.Method).declaringType) : 'no method type';
                }
                if ((node?.kind === J.Kind.MethodInvocation || node?.kind === JS.Kind.FunctionCall) && Type.isMethod(type)) {
                    return `${FullyQualified.getFullyQualifiedName(type.declaringType)}{${type.name}}`;
                }
                return null;
            });

            const src = typescript(
                `
                    export type Inst = { (input: string): number; new (input: string): Inst };
                    export interface Callable { (input: string): number }
                    declare const i: Inst;
                    declare const c: Callable;
                    i('a');
                    c('a');
                `,
                //@formatter:off
                `
                    export type Inst = { /*~~(no method type)~~>*/(input: string): number; /*~~(no method type)~~>*/new (input: string): Inst };
                    export interface Callable { /*~~(no method type)~~>*/(input: string): number }
                    declare const i: Inst;
                    declare const c: Callable;
                    /*~~(src/main{i})~~>*/i('a');
                    /*~~(src/main{c})~~>*/c('a');
                `
                //@formatter:on
            );
            src.path = 'src/main.ts';
            await spec.rewriteRun(src);
        });

        test('a call on a union is declared on the class every member inherits the method from, if there is one', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) =>
                node?.kind === J.Kind.MethodInvocation && Type.isMethod(type) ?
                    FullyQualified.getFullyQualifiedName(type.declaringType) : null);

            const src = typescript(
                `
                    class Shape { area() { return 0; } }
                    class Square extends Shape {}
                    class Circle extends Shape {}
                    declare const shape: Square | Circle;
                    declare const text: string | string[];
                    shape.area();
                    text.indexOf('a');
                `,
                //@formatter:off
                `
                    class Shape { area() { return 0; } }
                    class Square extends Shape {}
                    class Circle extends Shape {}
                    declare const shape: Square | Circle;
                    declare const text: string | string[];
                    /*~~(Shape)~~>*/shape.area();
                    /*~~(<unknown>)~~>*/text.indexOf('a');
                `
                //@formatter:on
            );
            src.path = 'main.ts';
            await spec.rewriteRun(src);
        });

        test('a class declared in a module is named after the module, whether or not it is exported', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.ClassDeclaration) {
                    return Type.isClass(type) ? type.fullyQualifiedName : null;
                }
                if (node?.kind === J.Kind.MethodInvocation && Type.isMethod(type)) {
                    return FullyQualified.getFullyQualifiedName(type.declaringType);
                }
                return null;
            });

            const src = typescript(
                `
                    export class Exported {}
                    class Array { indexOf(n: number) { return n; } }
                    namespace NS { export class Inner {} }
                    function scoped() { class Exported {} }
                    new Array().indexOf(1);
                    [1].indexOf(1);
                `,
                //@formatter:off
                `
                    /*~~(src/main.Exported)~~>*/export class Exported {}
                    /*~~(src/main.Array)~~>*/class Array { indexOf(n: number) { return n; } }
                    namespace NS { /*~~(src/main.NS.Inner)~~>*/export class Inner {} }
                    function scoped() { /*~~(Exported)~~>*/class Exported {} }
                    /*~~(src/main.Array)~~>*/new Array().indexOf(1);
                    /*~~(Array)~~>*/[1].indexOf(1);
                `
                //@formatter:on
            );
            src.path = 'src/main.ts';
            await spec.rewriteRun(src);
        });

        test('a class in a script or a declare global block is a global, but one in a module named global is not', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.ClassDeclaration) {
                    return Type.isClass(type) ? type.fullyQualifiedName : null;
                }
                if (node?.kind === J.Kind.MethodInvocation && Type.isMethod(type)) {
                    return FullyQualified.getFullyQualifiedName(type.declaringType);
                }
                return null;
            });

            const script = typescript(
                `
                    class MyList {}
                `,
                //@formatter:off
                `
                    /*~~(MyList)~~>*/class MyList {}
                `
                //@formatter:on
            );
            script.path = 'src/script.ts';
            const augmentation = typescript(
                `
                    declare global { interface Shared { m(): void } }
                    declare const shared: Shared;
                    shared.m();
                    export {};
                `,
                //@formatter:off
                `
                    declare global { /*~~(Shared)~~>*/interface Shared { m(): void } }
                    declare const shared: Shared;
                    /*~~(Shared)~~>*/shared.m();
                    export {};
                `
                //@formatter:on
            );
            augmentation.path = 'src/augmentation.ts';
            const moduleNamedGlobal = typescript(
                `
                    class Local {}
                    export {};
                `,
                //@formatter:off
                `
                    /*~~(global.Local)~~>*/class Local {}
                    export {};
                `
                //@formatter:on
            );
            moduleNamedGlobal.path = 'global.ts';
            await spec.rewriteRun(script, augmentation, moduleNamedGlobal);
        });

        test('a local class in a dependency\'s source is named after its package', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) =>
                node?.kind === J.Kind.ClassDeclaration && Type.isClass(type) ? type.fullyQualifiedName : null);

            const src = typescript(
                `
                    class Local {}
                    export { Local };
                `,
                //@formatter:off
                `
                    /*~~(pkg.Local)~~>*/class Local {}
                    export { Local };
                `
                //@formatter:on
            );
            src.path = 'node_modules/pkg/index.ts';
            await spec.rewriteRun(src);
        });

        test.skip('should map generic types', async () => {
            // TODO: Implement in Phase 5
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                // Mark generic function with parameterized type
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'identity') {
                    return Type.isParameterized(type) ? `<T>(T) => T` : null;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        function identity<T>(value: T): T {
                            return value;
                        }
                    `,
                    `
                        function /*~~(<T>(T) => T)~~>*/identity<T>(value: T): T {
                            return value;
                        }
                    `
                )
            );
        });
    });

    describe('generic types', () => {
        test('should create Parameterized type for Array<string>', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'arr') {
                    // Verify we get a Parameterized type, not just a Class
                    if (Type.isParameterized(type)) {
                        const parameterized = type as Type.Parameterized;
                        // Check that the base type is Array
                        const baseTypeName = Type.isClass(parameterized.type) ?
                            parameterized.type.fullyQualifiedName : 'NOT_CLASS';
                        // Check that we have one type parameter that is String
                        const typeArgCount = parameterized.typeParameters.length;
                        const firstArgType = Type.isPrimitive(parameterized.typeParameters[0]) ?
                            parameterized.typeParameters[0].keyword : 'NOT_PRIMITIVE';
                        return `Parameterized<${baseTypeName}, args=${typeArgCount}, first=${firstArgType}>`;
                    } else if (Type.isClass(type)) {
                        return `Class<${type.fullyQualifiedName}>`;
                    }
                    return 'OTHER_TYPE';
                }
                return null;
            });

            //language=typescript
            await spec.rewriteRun(
                typescript(
                    `
                        const arr: Array<string> = [];
                    `,
                    `
                        const /*~~(Parameterized<Array, args=1, first=String>)~~>*/arr: Array<string> = [];
                    `
                )
            );
        });

        test('should map plain generic type (Array)', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'arr') {
                    if (Type.isFullyQualified(type)) {
                        return FullyQualified.getFullyQualifiedName(type);
                    }
                    return formatPrimitiveType(type) || 'OTHER_TYPE';
                }
                return null;
            });

            //language=typescript
            await spec.rewriteRun(
                typescript(
                    `
                        const arr: Array<string> = [];
                    `,
                    `
                        const /*~~(Array)~~>*/arr: Array<string> = [];
                    `
                )
            );
        });

        test('should handle circular references through parameterized types', async () => {
            const spec = new RecipeSpec();
            let foundCircularRef = false;

            spec.recipe = markTypes((node, type) => {
                // Check Array<Node> usage in the children field
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'children') {
                    if (Type.isParameterized(type)) {
                        const paramType = type as Type.Parameterized;
                        // Verify it's Array with a type argument
                        if (Type.isClass(paramType.type) && paramType.type.fullyQualifiedName === 'Array') {
                            const typeArg = paramType.typeParameters[0];
                            if (Type.isClass(typeArg) && typeArg.fullyQualifiedName === 'Node') {
                                foundCircularRef = true;
                                // Don't mark - just track that we found it
                            }
                        }
                    }
                }
                return null;
            });

            // This should not cause an infinite loop despite the circular reference
            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        class Node {
                            value: string;
                            children: Array<Node>;
                        }
                    `
                )
            );

            // Verify we found the circular Array<Node> reference
            expect(foundCircularRef).toBe(true);
        });

        test('should share base class between different parameterizations', async () => {
            const spec = new RecipeSpec();
            let baseClassFromStringArray: Type.Class | undefined;
            let baseClassFromNumberArray: Type.Class | undefined;

            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier) {
                    const id = node as J.Identifier;
                    if (id.simpleName === 'arr1' && Type.isParameterized(type)) {
                        baseClassFromStringArray = type.type as Type.Class;
                        return `Parameterized<${(type.type as Type.Class).fullyQualifiedName}, ${type.typeParameters.length}>`;
                    }
                    if (id.simpleName === 'arr2' && Type.isParameterized(type)) {
                        baseClassFromNumberArray = type.type as Type.Class;
                        return `Parameterized<${(type.type as Type.Class).fullyQualifiedName}, ${type.typeParameters.length}>`;
                    }
                }
                return null;
            });

            await spec.rewriteRun(
                typescript(
                    `
                        const arr1: Array<string> = [];
                        const arr2: Array<number> = [];
                    `,
                    `
                        const /*~~(Parameterized<Array, 1>)~~>*/arr1: Array<string> = [];
                        const /*~~(Parameterized<Array, 1>)~~>*/arr2: Array<number> = [];
                    `
                )
            );

            // Verify that Array<string> and Array<number> share the same base class instance
            expect(baseClassFromStringArray).toBeDefined();
            expect(baseClassFromNumberArray).toBeDefined();
            expect(baseClassFromStringArray).toBe(baseClassFromNumberArray);
        });

        test('should map generic interface from library', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'promise') {
                    if (Type.isFullyQualified(type)) {
                        return FullyQualified.getFullyQualifiedName(type);
                    }
                    return formatPrimitiveType(type) || 'OTHER_TYPE';
                }
                return null;
            });

            //language=typescript
            await spec.rewriteRun(
                typescript(
                    `
                        const promise: Promise<number> = Promise.resolve(42);
                    `,
                    `
                        const /*~~(Promise)~~>*/promise: Promise<number> = Promise.resolve(42);
                    `
                )
            );
        });
    });

    describe('generic type variables', () => {
        test('should map simple type parameter', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'T') {
                    if (Type.isGenericTypeVariable(type)) {
                        return `GenericTypeVariable<${type.name}, variance=${type.variance}, bounds=${type.bounds?.length || 0}>`;
                    }
                    return 'NOT_GENERIC';
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        function identity<T>(value: T): T {
                            return value;
                        }
                    `,
                    `
                        function identity</*~~(GenericTypeVariable<T, variance=Invariant, bounds=0>)~~>*/T>(value: /*~~(GenericTypeVariable<T, variance=Invariant, bounds=0>)~~>*/T): /*~~(GenericTypeVariable<T, variance=Invariant, bounds=0>)~~>*/T {
                            return value;
                        }
                    `
                )
            );
        });

        test('should map type parameter with constraint', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'T') {
                    if (Type.isGenericTypeVariable(type)) {
                        const boundsInfo = type.bounds && type.bounds.length > 0 ?
                            `bounds=${type.bounds.length}, first=${Type.isPrimitive(type.bounds[0]) ? type.bounds[0].keyword : Type.isClass(type.bounds[0]) ? (type.bounds[0] as Type.Class).fullyQualifiedName : 'OTHER'}` :
                            'bounds=0';
                        return `GenericTypeVariable<${type.name}, variance=${type.variance}, ${boundsInfo}>`;
                    }
                    return 'NOT_GENERIC';
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        function getValue<T extends string>(value: T): T {
                            return value;
                        }
                    `,
                    `
                        function getValue</*~~(GenericTypeVariable<T, variance=Covariant, bounds=1, first=String>)~~>*/T extends string>(value: /*~~(GenericTypeVariable<T, variance=Covariant, bounds=1, first=String>)~~>*/T): /*~~(GenericTypeVariable<T, variance=Covariant, bounds=1, first=String>)~~>*/T {
                            return value;
                        }
                    `
                )
            );
        });

        test('should map multiple type parameters', async () => {
            const spec = new RecipeSpec();
            const foundTypes: string[] = [];

            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier) {
                    const id = node as J.Identifier;
                    if ((id.simpleName === 'K' || id.simpleName === 'V') && Type.isGenericTypeVariable(type)) {
                        foundTypes.push(`${type.name}:variance=${type.variance}`);
                        // Don't mark - just track what we find
                    }
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        function createMap<K, V>(key: K, value: V): Map<K, V> {
                            return new Map([[key, value]]);
                        }
                    `
                )
            );

            // Verify we found both K and V (variance=Invariant means Invariant)
            expect(foundTypes).toContain('K:variance=Invariant');
            expect(foundTypes).toContain('V:variance=Invariant');
        });
    });

    describe('union and intersection types', () => {
        test('should map union type', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'value') {
                    if (Type.isUnion(type)) {
                        // Check bounds - should be string and number primitives
                        const boundTypes = type.bounds.map(b =>
                            Type.isPrimitive(b) ? b.keyword : Type.isClass(b) ? (b as Type.Class).fullyQualifiedName : 'OTHER'
                        );
                        return `Union[${boundTypes.join(', ')}]`;
                    }
                    return 'NOT_UNION';
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        let value: string | number = "hello";
                    `,
                    `
                        let /*~~(Union[String, double])~~>*/value: string | number = "hello";
                    `
                )
            );
        });

        test('should order union constituents by signature, not by TypeScript type id', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'value') {
                    return Type.isUnion(type) ? `Union[${type.bounds.map(b => Type.signature(b)).join(', ')}]` : 'NOT_UNION';
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        let value: string | Error = "hello";
                    `,
                    `
                        let /*~~(Union[Error, String])~~>*/value: string | Error = "hello";
                    `
                )
            );
        });

        test('should map intersection type', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'obj') {
                    if (Type.isIntersection(type)) {
                        // Check bounds count
                        return `Intersection[${type.bounds.length} types]`;
                    }
                    return 'NOT_INTERSECTION';
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        interface A { a: string; }
                        interface B { b: number; }
                        let obj: A & B = { a: "test", b: 42 };
                    `,
                    `
                        interface A { a: string; }
                        interface B { b: number; }
                        let /*~~(Intersection[2 types])~~>*/obj: A & B = { a: "test", b: 42 };
                    `
                )
            );
        });

        test('should map complex union with multiple types', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'mixed') {
                    if (Type.isUnion(type)) {
                        return `Union[${type.bounds.length} types]`;
                    }
                    return 'NOT_UNION';
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        let mixed: string | number | boolean | null = "test";
                    `,
                    `
                        let /*~~(Union[4 types])~~>*/mixed: string | number | boolean | null = "test";
                    `
                )
            );
        });

        test('should handle union of primitives and class types', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'mixed') {
                    if (Type.isUnion(type)) {
                        // Check if we have both primitives and classes
                        const hasPrimitive = type.bounds.some(b => Type.isPrimitive(b));
                        const hasClass = type.bounds.some(b => Type.isClass(b));
                        if (hasPrimitive && hasClass) {
                            return 'Union[primitive+class]';
                        }
                    }
                    return 'OTHER';
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        class MyClass {}
                        let mixed: string | MyClass = "test";
                    `,
                    `
                        class MyClass {}
                        let /*~~(Union[primitive+class])~~>*/mixed: string | MyClass = "test";
                    `
                )
            );
        });

        test('should handle self-referential union types without infinite recursion', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'json') {
                    if (Type.isUnion(type)) {
                        // This should not cause infinite recursion when computing signature
                        try {
                            const sig = Type.signature(type);
                            // If we got here without stack overflow, the test passes
                            // The signature should contain "<cyclic union>" for the self-referential part
                            return sig.includes('<cyclic union>') ? 'SUCCESS: handled cyclic union' : `Signature: ${sig.substring(0, 50)}...`;
                        } catch (e) {
                            return `ERROR: ${e instanceof Error ? e.message : 'Unknown error'}`;
                        }
                    }
                    return 'NOT_UNION';
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        type Json = string | number | boolean | null | Json[] | { [key: string]: Json };
                        let json: Json = "test";
                    `,
                    `
                        type Json = string | number | boolean | null | Json[] | { [key: string]: Json };
                        let /*~~(SUCCESS: handled cyclic union)~~>*/json: Json = "test";
                    `
                )
            );
        });

        test('should handle self-referential intersection types without infinite recursion', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'obj') {
                    if (type) {
                        // This should not cause infinite recursion when computing signature
                        try {
                            const sig = Type.signature(type);
                            // If we got here without stack overflow, the test passes
                            return `SUCCESS: computed signature (${sig.length} chars)`;
                        } catch (e) {
                            return `ERROR: ${e instanceof Error ? e.message : 'Unknown error'}`;
                        }
                    }
                    return 'NO_TYPE';
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        interface A { prop: B & C }
                        interface B { prop: A }
                        interface C { other: string }
                        let obj: A = { prop: { prop: null as any, other: "test" } };
                    `,
                    // Signature computation should succeed without infinite recursion
                    `
                        interface A { prop: B & C }
                        interface B { prop: A }
                        interface C { other: string }
                        let /*~~(SUCCESS: computed signature (1 chars))~~>*/obj: A = { prop: { prop: null as any, other: "test" } };
                    `
                )
            );
        });
    });

    describe('type aliases', () => {
        test('should map plain type alias to underlying type', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'value') {
                    // When type has aliasSymbol, we should map it to the underlying type
                    if (Type.isFullyQualified(type)) {
                        return FullyQualified.getFullyQualifiedName(type);
                    }
                    return formatPrimitiveType(type);
                }
                return null;
            });

            //language=typescript
            await spec.rewriteRun(
                typescript(
                    `
                        type StringAlias = string;
                        const value: StringAlias = "hello";
                    `,
                    `
                        type StringAlias = string;
                        const /*~~(String)~~>*/value: StringAlias = "hello";
                    `
                )
            );
        });

        test('should map namespace-qualified parameterized type (React.Ref)', async () => {
            const spec = new RecipeSpec();
            let reactRefType: Type | undefined;

            spec.recipe = new class extends Recipe {
                name = 'Type checker';
                displayName = 'Check React.Ref type';
                description = 'Verify React.Ref type attribution';

                async editor(): Promise<JavaScriptVisitor<ExecutionContext>> {
                    return new class extends JavaScriptVisitor<ExecutionContext> {
                        async visitParameterizedType(paramType: J.ParameterizedType, p: ExecutionContext): Promise<J.ParameterizedType> {
                            const visited = await super.visitParameterizedType(paramType, p) as J.ParameterizedType;

                            // Check if this is React.Ref
                            if (paramType.class.kind === J.Kind.FieldAccess) {
                                const fa = paramType.class as J.FieldAccess;
                                const targetName = fa.target.kind === J.Kind.Identifier ?
                                    (fa.target as J.Identifier).simpleName : '';
                                const fieldName = fa.name.element.simpleName;

                                if (targetName === 'React' && fieldName === 'Ref') {
                                    reactRefType = paramType.type;
                                }
                            }

                            return visited;
                        }
                    }
                }
            };

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=tsx
                        tsx(
                            `
                                import React from "react";

                                interface ButtonProps {
                                    ref?: React.Ref<HTMLButtonElement>
                                }

                                const Button = (props: ButtonProps) => <button ref={props.ref} />;
                            `
                        ),
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "devDependencies": {
                                  "@types/react": "^19.0.0"
                                }
                              }
                            `
                        )
                    )
                );
            }, { unsafeCleanup: true });

            // Verify React.Ref<HTMLButtonElement> has correct type attribution
            expect(reactRefType).toBeDefined();

            // React.Ref<T> is a type alias that resolves to a Union type
            expect(Type.isUnion(reactRefType!)).toBe(true);

            const unionType = reactRefType as Type.Union;

            // Find the RefObject bound (the second constituent after the callback function)
            const refObjectBound = unionType.bounds.find(b =>
                Type.isParameterized(b) &&
                Type.isClass(b.type) &&
                b.type.fullyQualifiedName.includes('RefObject')
            );

            expect(refObjectBound).toBeDefined();

            // Verify the type parameter HTMLButtonElement is preserved
            const parameterizedBound = refObjectBound as Type.Parameterized;
            expect(parameterizedBound.typeParameters).toHaveLength(1);

            expect(Type.isClass(parameterizedBound.typeParameters[0])).toBe(true);
            expect((parameterizedBound.typeParameters[0] as Type.Class).fullyQualifiedName).toBe('HTMLButtonElement');
        });
    });

    describe('complex file parsing without stack overflow', () => {
        test('should handle recursive mapped types like DeepReadonly without stack overflow', async () => {
            // This test verifies that TypeScript's infinite type instantiation
            // is properly handled with recursion depth limits
            const spec = new RecipeSpec();

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        // Recursive mapped type - TypeScript creates new type objects at each instantiation level
                        type DeepReadonly<T> = { readonly [P in keyof T]: DeepReadonly<T[P]> };

                        interface NestedObject {
                            a: {
                                b: {
                                    c: {
                                        d: {
                                            e: string;
                                        }
                                    }
                                }
                            }
                        }

                        // This will trigger infinite type instantiation as TypeScript tries to resolve
                        // DeepReadonly<NestedObject> → DeepReadonly<{ a: ... }> → DeepReadonly<{ b: ... }> → ...
                        const obj: DeepReadonly<NestedObject> = {
                            a: {
                                b: {
                                    c: {
                                        d: {
                                            e: "test"
                                        }
                                    }
                                }
                            }
                        };
                    `
                )
            );

            // If we got here without stack overflow, the test passes
            expect(true).toBe(true);
        });

        test('minimal reproducer - just imports', async () => {
            // Start with just the imports that might cause the issue
            const spec = new RecipeSpec();

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        tsx(
                            `
                                import { render, act, fireEvent } from '@testing-library/react';
                                import React, { type JSX } from 'react';

                                // Empty file - just imports
                            `
                        ),
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "devDependencies": {
                                  "@types/react": "^19.0.0",
                                  "@testing-library/react": "^16.1.0",
                                  "react": "^19.0.0"
                                }
                              }
                            `
                        )
                    )
                );
            }, { unsafeCleanup: true });

            expect(true).toBe(true);
        });

        test('minimal reproducer - with render call', async () => {
            // Add a simple render call
            const spec = new RecipeSpec();

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        tsx(
                            `
                                import { render, act } from '@testing-library/react';
                                import React from 'react';

                                const App = () => <div>Test</div>;
                                render(<App />);
                            `
                        ),
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "devDependencies": {
                                  "@types/react": "^19.0.0",
                                  "@testing-library/react": "^16.1.0",
                                  "react": "^19.0.0"
                                }
                              }
                            `
                        )
                    )
                );
            }, { unsafeCleanup: true });

            expect(true).toBe(true);
        });

        test('minimal reproducer - with act', async () => {
            // Add act() which might trigger complex types
            const spec = new RecipeSpec();

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        tsx(
                            `
                                import { act } from '@testing-library/react';

                                act(() => {
                                    console.log("test");
                                });
                            `
                        ),
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "devDependencies": {
                                  "@types/react": "^19.0.0",
                                  "@testing-library/react": "^16.1.0",
                                  "react": "^19.0.0"
                                }
                              }
                            `
                        )
                    )
                );
            }, { unsafeCleanup: true });

            expect(true).toBe(true);
        });
    });

    describe('variable types (fieldType)', () => {
        test('every mention of a variable has the same type instance, unless it is narrowed', async () => {
            const source = `
                import {EOL} from 'os';
                function f(p: string | number) {
                    p; p; EOL; EOL;
                    if (typeof p === 'string') { p; }
                }`;
            const types: Record<string, Type.Variable[]> = {p: [], EOL: []};
            const collector = new class extends JavaScriptVisitor<void> {
                protected override async visitIdentifier(identifier: J.Identifier, _: void): Promise<J | undefined> {
                    types[identifier.simpleName]?.push(identifier.fieldType!);
                    return identifier;
                }
            };
            for await (const cu of new JavaScriptParser().parse({text: source, sourcePath: 'a.ts'})) {
                await collector.visit(cu as JS.CompilationUnit, undefined);
            }

            const [declared, first, second, , narrowed] = types.p;
            expect(first).toBe(declared);
            expect(second).toBe(declared);
            expect(narrowed).not.toBe(declared);
            expect(narrowed.type).toBe(Type.Primitive.String);
            expect(types.EOL.at(-1)).toBe(types.EOL.at(-2));
        });

        test('a call on what may be null is resolved in a project that does not check for null', async () => {
            const source = `
                class User { name(): string { return ''; } }
                declare const cond: boolean, found: User;
                const and = cond && found;
                const called = and.name();`;
            expect((await typesIn(source, {strict: false})).called).toBe('String');
            expect((await typesIn(source, {strict: true, strictNullChecks: false})).called).toBe('String');
        });

        test('a recursive type that ends on an undefined condition is resolved', async () => {
            const source = `
                type Intersect<U> = (U extends any ? (k: U) => void : never) extends (k: infer I) => void ? I : never;
                type Pop<U> = Intersect<U extends any ? () => U : never> extends () => infer R ? [Exclude<U, R>, R] : undefined;
                type Items<U, R extends any[] = []> = Pop<U> extends [infer Rest, infer Next] ? Items<Rest, [Next, ...R]> : R;
                declare const popped: Items<'a' | 'b'>[0];`;
            expect((await typesIn(source, {strict: true})).popped).toBe('String');
            // TypeScript is strict where a config does not say
            expect((await typesIn(source, {})).popped).toBe('String');
        });

        test('null and undefined are left out of a type', async () => {
            const types = await typesIn(`
                enum Status { On, Off }
                interface Named { name?: string; nick: string | null; tags: Array<string | undefined>; both: string | number | null; flag?: boolean; status?: Status; run(): void }
                function f<T>(n: Named | undefined, generic: T | undefined) {
                    const name = n.name, nick = n.nick, tags = n.tags, both = n.both, flag = n.flag, status = n.status;
                    const upper = n.name.toUpperCase(), same = generic, nothing = n?.run();
                }`);
            expect(types.n).toBe('Named');
            expect(types.name).toBe('String');
            expect(types.nick).toBe('String');
            expect(types.tags).toBe('Array<String>');
            expect(types.both).toBe('String | double');
            expect(types.flag).toBe('boolean');
            expect(types.status).toBe('Status');
            expect(types.nothing).toBe('void');
            expect(types.upper).toBe('String');
            expect(types.same).toBe(types.generic);
        });

        test('a variable is not typed by the null, undefined or falsy value it may hold', async () => {
            const types = await typesIn(`
                class User { name: string }
                declare const cond: boolean, untyped: any, found: User, nullable: User | null;
                const and = cond && found, wrapped = (cond && found), fromAny = untyped && found;
                let later = null;
                if (nullable === null) { const whenNull = nullable; nullable; }
                if (!found) { found; }
                function f<T>(value: T) { if (value) { const narrowed = value; } }`);
            expect(types.and).toBe('User');
            expect(types.wrapped).toBe('User');
            expect(types.fromAny).toBe('User');
            expect(types.later).toBe('<unknown>');
            expect(types.nullable).toBe('User');
            expect(types.found).toBe('User');
            expect(types.narrowed).toBe('T');
        });

        test('a property or function whose value is a logical and has the type of its right side', async () => {
            const source = `
                class User { name: string }
                declare const cond: boolean, untyped: any, found: User;
                class Holder { prop = cond && found; }
                const literal = {member: cond && found};
                const arrow = () => cond && found;
                const block = function () { if (!cond) { return null; } return untyped && found; };
                const either = () => cond ? found : false;
                arrow(); block(); either();`;
            const types = await typesIn(source);
            const returned: string[] = [];
            const collector = new class extends JavaScriptVisitor<void> {
                protected override async visitMethodInvocation(call: J.MethodInvocation, _: void): Promise<J | undefined> {
                    returned.push(renderType(call.methodType!.returnType));
                    return call;
                }
            };
            for await (const cu of new JavaScriptParser().parse({text: source, sourcePath: 'a.ts'})) {
                await collector.visit(cu as JS.CompilationUnit, undefined);
            }
            expect(types.prop).toBe('User');
            expect(types.member).toBe('User');
            expect(returned).toEqual(['User', 'User', 'User | boolean']);
        });

        test('a logical and has the type of its right side', async () => {
            const recorded: string[] = [];
            const collector = new class extends JavaScriptVisitor<void> {
                protected override async visitBinary(binary: J.Binary, _: void): Promise<J | undefined> {
                    recorded.push(renderType(binary.type));
                    return binary;
                }
            };
            const source = `declare const x: any, s: string, b: boolean; x && b; s && b; x && s && b;`;
            await visitIn(source, {strict: true}, collector);
            expect(recorded).toEqual(['boolean', 'boolean', 'boolean']);
        });

        test('should map imported variable reference with owner type', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'vi') {
                    // Check fieldType for variable attribution
                    const identifier = node as J.Identifier;
                    const fieldType = identifier.fieldType;
                    if (fieldType?.kind === Type.Kind.Variable) {
                        const varType = fieldType as Type.Variable;
                        const ownerName = varType.owner ?
                            Type.FullyQualified.getFullyQualifiedName(varType.owner) : 'no-owner';
                        return `Variable<name=${varType.name}, owner=${ownerName}>`;
                    }
                    return 'NOT_VARIABLE';
                }
                return null;
            });

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        typescript(
                            `
                                import {vi} from 'vitest';

                                function example() {
                                    const mock = vi.fn();
                                }
                            `,
                            `
                                import {/*~~(Variable<name=vi, owner=vitest>)~~>*/vi} from 'vitest';

                                function example() {
                                    const mock = /*~~(Variable<name=vi, owner=vitest>)~~>*/vi.fn();
                                }
                            `
                        ),
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "vitest": "^2.0.0"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('should map function imports as Variable with owner', async () => {
            // Functions imported from modules are also represented as Variables.
            // The Variable's `owner` property contains the module they come from.
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, _type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'describe') {
                    const identifier = node as J.Identifier;
                    const fieldType = identifier.fieldType;
                    if (fieldType?.kind === Type.Kind.Variable) {
                        const varType = fieldType as Type.Variable;
                        const ownerName = varType.owner ?
                            Type.FullyQualified.getFullyQualifiedName(varType.owner) : 'no-owner';
                        return `Variable<name=${varType.name}, owner=${ownerName}>`;
                    }
                    return 'NOT_VARIABLE';
                }
                return null;
            });

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        typescript(
                            `
                                import {describe} from 'vitest';

                                describe('test', () => {});
                            `,
                            // describe is a Variable with vitest as owner
                            `
                                import {/*~~(Variable<name=describe, owner=vitest>)~~>*/describe} from 'vitest';

                                /*~~(Variable<name=describe, owner=vitest>)~~>*/describe('test', () => {});
                            `
                        ),
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "vitest": "^2.0.0"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('should map a variable read through a namespace import with the module as owner', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, _type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'ajax') {
                    const owner = (node as J.Identifier).fieldType?.owner;
                    return `Variable<owner=${Type.isFullyQualified(owner) ? Type.FullyQualified.getFullyQualifiedName(owner) : 'no-owner'}>`;
                }
                return null;
            });

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        typescript(
                            `
                                import {ajax} from 'rxjs/ajax';
                                import * as requests from 'rxjs/ajax';

                                const named = ajax;
                                const qualified = requests.ajax;
                            `,
                            `
                                import {/*~~(Variable<owner=rxjs/ajax>)~~>*/ajax} from 'rxjs/ajax';
                                import * as requests from 'rxjs/ajax';

                                const named = /*~~(Variable<owner=rxjs/ajax>)~~>*/ajax;
                                const qualified = requests./*~~(Variable<owner=rxjs/ajax>)~~>*/ajax;
                            `
                        ),
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "rxjs": "^7.0.0"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('should map variable used as standalone assignment', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'vi') {
                    const identifier = node as J.Identifier;
                    const fieldType = identifier.fieldType;
                    if (fieldType?.kind === Type.Kind.Variable) {
                        const varType = fieldType as Type.Variable;
                        const ownerName = varType.owner ?
                            Type.FullyQualified.getFullyQualifiedName(varType.owner) : 'no-owner';
                        return `Variable<owner=${ownerName}>`;
                    }
                    return 'NOT_VARIABLE';
                }
                return null;
            });

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        typescript(
                            `
                                import {vi} from 'vitest';

                                const mockUtils = vi;
                            `,
                            `
                                import {/*~~(Variable<owner=vitest>)~~>*/vi} from 'vitest';

                                const mockUtils = /*~~(Variable<owner=vitest>)~~>*/vi;
                            `
                        ),
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "vitest": "^2.0.0"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });
    });

    test('class declaration has JavaType.Class', async () => {
        const spec = new RecipeSpec();
        spec.recipe = markTypes((node, type) => {
            if (node?.kind === J.Kind.ClassDeclaration) {
                return Type.isClass(type) ? type.fullyQualifiedName : null;
            }
            return null;
        });

        await spec.rewriteRun(
            //language=typescript
            typescript(
                `
                    class Calculator {
                        add(a: number, b: number): number { return a + b; }
                    }
                `,
                //@formatter:off
                `
                    /*~~(Calculator)~~>*/class Calculator {
                        add(a: number, b: number): number { return a + b; }
                    }
                `
                //@formatter:on
            )
        );
    });

    test('enum declaration has JavaType.Class', async () => {
        const spec = new RecipeSpec();
        spec.recipe = markTypes((node, type) => {
            if (node?.kind === J.Kind.ClassDeclaration) {
                return Type.isClass(type) ? `${type.fullyQualifiedName}:${type.classKind}` : null;
            }
            return null;
        });

        await spec.rewriteRun(
            //language=typescript
            typescript(
                `
                    enum Direction {
                        Up,
                        Down
                    }
                `,
                //@formatter:off
                `
                    /*~~(Direction:Enum)~~>*/enum Direction {
                        Up,
                        Down
                    }
                `
                //@formatter:on
            )
        );
    });

    test('method declaringType is referentially equal to class type', async () => {
        const spec = new RecipeSpec();
        spec.recipe = new class extends Recipe {
            name = 'Referential equality check';
            displayName = 'Check referential equality';
            description = 'Checks that method declaringType is the same object as class type';

            async editor(): Promise<JavaScriptVisitor<ExecutionContext>> {
                return new class extends JavaScriptVisitor<ExecutionContext> {
                    async visitClassDeclaration(classDecl: J.ClassDeclaration, p: ExecutionContext): Promise<J.ClassDeclaration> {
                        const visited = await super.visitClassDeclaration(classDecl, p) as J.ClassDeclaration;
                        const classType = visited.type;
                        if (!Type.isClass(classType)) return visited;

                        // Find method declarations and check referential equality
                        for (const stmt of visited.body.statements) {
                            const method = stmt.element;
                            if (method.kind === J.Kind.MethodDeclaration) {
                                const methodDecl = method as J.MethodDeclaration;
                                if (methodDecl.methodType?.declaringType) {
                                    const same = methodDecl.methodType.declaringType === classType;
                                    return foundSearchResult(visited, `declaringType===classType: ${same}`);
                                }
                            }
                        }
                        return visited;
                    }
                };
            }
        };

        await spec.rewriteRun(
            //language=typescript
            typescript(
                `
                    class Calculator {
                        add(a: number, b: number): number { return a + b; }
                    }
                `,
                //@formatter:off
                `
                    /*~~(declaringType===classType: true)~~>*/class Calculator {
                        add(a: number, b: number): number { return a + b; }
                    }
                `
                //@formatter:on
            )
        );
    });

    test('standalone function declaration has module-derived declaringType', async () => {
        const spec = new RecipeSpec();
        spec.recipe = new class extends Recipe {
            name = 'Check function declaringType';
            displayName = 'Check function declaringType';
            description = 'Checks that standalone function declarations get a module-derived declaringType';

            async editor(): Promise<JavaScriptVisitor<ExecutionContext>> {
                return new class extends JavaScriptVisitor<ExecutionContext> {
                    async visitMethodDeclaration(methodDecl: J.MethodDeclaration, p: ExecutionContext): Promise<J.MethodDeclaration> {
                        const visited = await super.visitMethodDeclaration(methodDecl, p) as J.MethodDeclaration;
                        if (visited.methodType?.declaringType) {
                            const dt = visited.methodType.declaringType as Type.FullyQualified;
                            if (Type.isClass(dt)) {
                                const fqn = dt.fullyQualifiedName;
                                return foundSearchResult(visited, fqn);
                            }
                        }
                        return visited;
                    }
                };
            }
        };

        const src = typescript(
            `
                    function helper(): void {}
                `,
            //@formatter:off
            `
                    /*~~(main)~~>*/function helper(): void {}
                `
            //@formatter:on
        );
        src.path = 'main.ts';
        await spec.rewriteRun(src);
    });

    test('a call to a function declared in a parsed source has the declaration\'s declaringType', async () => {
        const spec = new RecipeSpec();
        spec.recipe = markTypes((node, type) =>
            (node?.kind === J.Kind.MethodDeclaration || node?.kind === J.Kind.MethodInvocation) && Type.isMethod(type) ?
                `${FullyQualified.getFullyQualifiedName(type.declaringType)}#${type.name}` : null);

        const util = typescript(
            `
                export function shared(): void {}
                export default function fallback(): void {}
            `,
            //@formatter:off
            `
                /*~~(util#shared)~~>*/export function shared(): void {}
                /*~~(util#fallback)~~>*/export default function fallback(): void {}
            `
            //@formatter:on
        );
        util.path = 'util.ts';
        const main = typescript(
            `
                import fb, {shared as s} from './util';
                function helper(): void {}
                helper();
                s();
                fb();
                parseInt('1');
            `,
            //@formatter:off
            `
                import fb, {shared as s} from './util';
                /*~~(main#helper)~~>*/function helper(): void {}
                /*~~(main#helper)~~>*/helper();
                /*~~(util#shared)~~>*/s();
                /*~~(util#fallback)~~>*/fb();
                /*~~(𝑓#parseInt)~~>*/parseInt('1');
            `
            //@formatter:on
        );
        main.path = 'main.ts';
        await withDir(async repo => spec.rewriteRun(npm(repo.path, util, main)), {unsafeCleanup: true});
    });

    test('a function that reads `arguments` is typed where its parameters come from context', () => new RecipeSpec().rewriteRun(
        //language=javascript
        javascript(`window.onerror = function () { old.apply(this, arguments); };`)
    ));

    test('a function assigned to a computed `exports` member of `module` is parsed', () => new RecipeSpec().rewriteRun(
        //language=javascript
        javascript(`module['exports'] = function () {};`)
    ));

    describe('a member call on an object of no class, built in a parsed source', () => {
        const markMembers = () => markTypes((node, type) =>
            (node?.kind === J.Kind.MethodDeclaration || node?.kind === J.Kind.MethodInvocation || node?.kind === JS.Kind.ArrowFunction) &&
            Type.isMethod(type) && type.name !== 'require' ?
                `${FullyQualified.getFullyQualifiedName(type.declaringType)}#${type.name}` : null);

        test('is declared on the file of the object literal that holds the function', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markMembers();
            const plain = javascript(
                `
                    module.exports = createApplication;
                    function createApplication() {
                        return {
                            use: function (fn) { return this; },
                            short(x) { return this; },
                            arrow: (y) => y
                        };
                    }
                `,
                //@formatter:off
                `
                    module.exports = createApplication;
                    /*~~(lib/plain#createApplication)~~>*/function createApplication() {
                        return {
                            use: /*~~(lib/plain#use)~~>*/function (fn) { return this; },
                            /*~~(lib/plain#short)~~>*/short(x) { return this; },
                            arrow: /*~~(lib/plain#arrow)~~>*/(y) => y
                        };
                    }
                `
                //@formatter:on
            );
            plain.path = 'lib/plain.js';
            const test = javascript(
                `
                    var plain = require('../lib/plain');
                    plain().use(1).use(2);
                    plain().short(3);
                    plain().arrow(4);
                `,
                //@formatter:off
                `
                    var plain = require('../lib/plain');
                    /*~~(lib/plain#use)~~>*//*~~(lib/plain#use)~~>*//*~~(lib/plain#createApplication)~~>*/plain().use(1).use(2);
                    /*~~(lib/plain#short)~~>*//*~~(lib/plain#createApplication)~~>*/plain().short(3);
                    /*~~(lib/plain#arrow)~~>*//*~~(lib/plain#createApplication)~~>*/plain().arrow(4);
                `
                //@formatter:on
            );
            test.path = 'test/app.js';
            await withDir(async repo => spec.rewriteRun(npm(repo.path, plain, test)), {unsafeCleanup: true});
        });

        test('is declared on the file that assigns the function to a property of the object', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markMembers();
            const application = javascript(
                `
                    var app = exports = module.exports = {};
                    app.use = function use(fn) { return this; };
                    app.listen = function () {};
                `,
                //@formatter:off
                `
                    var app = exports = module.exports = {};
                    app.use = /*~~(lib/application#use)~~>*/function use(fn) { return this; };
                    app.listen = /*~~(lib/application#listen)~~>*/function () {};
                `
                //@formatter:on
            );
            application.path = 'lib/application.js';
            const express = javascript(
                `
                    var proto = require('./application');
                    module.exports = createApplication;
                    function createApplication() {
                        var app = function (req, res, next) {};
                        return Object.assign(app, proto);
                    }
                `,
                //@formatter:off
                `
                    var proto = require('./application');
                    module.exports = createApplication;
                    /*~~(lib/express#createApplication)~~>*/function createApplication() {
                        var app = /*~~(lib/express#app)~~>*/function (req, res, next) {};
                        return /*~~(Object#assign)~~>*/Object.assign(app, proto);
                    }
                `
                //@formatter:on
            );
            express.path = 'lib/express.js';
            const test = javascript(
                `
                    var express = require('../lib/express');
                    var app = express();
                    app.use(1).listen();
                `,
                //@formatter:off
                `
                    var express = require('../lib/express');
                    var app = /*~~(lib/express#createApplication)~~>*/express();
                    /*~~(lib/application#listen)~~>*//*~~(lib/application#use)~~>*/app.use(1).listen();
                `
                //@formatter:on
            );
            test.path = 'test/app.js';
            await withDir(async repo => spec.rewriteRun(npm(repo.path, application, express, test)), {unsafeCleanup: true});
        });

        test('is declared on the function a shorthand or a cast property holds', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markMembers();
            const plain = javascript(
                `
                    module.exports = createApplication;
                    function createApplication() {
                        function use(fn) { return this; }
                        return {
                            use,
                            cast: (function (x) { return x; }),
                            arrow: ((y) => y)
                        };
                    }
                `,
                //@formatter:off
                `
                    module.exports = createApplication;
                    /*~~(lib/plain#createApplication)~~>*/function createApplication() {
                        /*~~(lib/plain#use)~~>*/function use(fn) { return this; }
                        return {
                            use,
                            cast: (/*~~(lib/plain#cast)~~>*/function (x) { return x; }),
                            arrow: (/*~~(lib/plain#arrow)~~>*/(y) => y)
                        };
                    }
                `
                //@formatter:on
            );
            plain.path = 'lib/plain.js';
            const test = javascript(
                `
                    var plain = require('../lib/plain');
                    plain().use(1);
                    plain().cast(2);
                    plain().arrow(3);
                `,
                //@formatter:off
                `
                    var plain = require('../lib/plain');
                    /*~~(lib/plain#use)~~>*//*~~(lib/plain#createApplication)~~>*/plain().use(1);
                    /*~~(lib/plain#cast)~~>*//*~~(lib/plain#createApplication)~~>*/plain().cast(2);
                    /*~~(lib/plain#arrow)~~>*//*~~(lib/plain#createApplication)~~>*/plain().arrow(3);
                `
                //@formatter:on
            );
            test.path = 'test/app.js';
            await withDir(async repo => spec.rewriteRun(npm(repo.path, plain, test)), {unsafeCleanup: true});
        });

        test('is not taken for a function assigned to a member of a class instance or prototype', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markMembers();
            const source = javascript(
                `
                    function Foo() {}
                    Foo.prototype.bar = function () {};
                    class C {
                        constructor() {
                            this.h = () => 1;
                            this.g = function () {};
                        }
                    }
                `,
                //@formatter:off
                `
                    /*~~(lib/a#Foo)~~>*/function Foo() {}
                    Foo.prototype.bar = /*~~(lib/a#<anonymous>)~~>*/function () {};
                    class C {
                        /*~~(C#<constructor>)~~>*/constructor() {
                            this.h = () => 1;
                            this.g = /*~~(lib/a#<anonymous>)~~>*/function () {};
                        }
                    }
                `
                //@formatter:on
            );
            source.path = 'lib/a.js';
            await withDir(async repo => spec.rewriteRun(npm(repo.path, source)), {unsafeCleanup: true});
        });
    });

    test('FindMissingTypes produces no results on a complex class', async () => {
        const findings: string[] = [];

        const spec = new RecipeSpec();
        spec.recipe = new class extends Recipe {
            name = 'FindMissingTypes';
            displayName = 'Find missing types';
            description = 'Finds missing types';

            async editor(): Promise<JavaScriptVisitor<ExecutionContext>> {
                return new class extends JavaScriptVisitor<ExecutionContext> {

                    private isWellFormed(type: Type | undefined): boolean {
                        return type != null && type.kind !== Type.Kind.Unknown;
                    }

                    private parentValue(): any {
                        return this.cursor.parent?.value?.element ?? this.cursor.parent?.value;
                    }

                    async visitClassDeclaration(classDecl: J.ClassDeclaration, p: ExecutionContext): Promise<J.ClassDeclaration> {
                        const cd = await super.visitClassDeclaration(classDecl, p) as J.ClassDeclaration;
                        if (!this.isWellFormed(cd.type)) {
                            findings.push(`ClassDeclaration '${cd.name.simpleName}' type is missing`);
                        }
                        return cd;
                    }

                    async visitMethodDeclaration(method: J.MethodDeclaration, p: ExecutionContext): Promise<J.MethodDeclaration> {
                        const md = await super.visitMethodDeclaration(method, p) as J.MethodDeclaration;
                        if (!this.isWellFormed(md.methodType)) {
                            findings.push(`MethodDeclaration '${md.name.simpleName}' type is missing`);
                        } else {
                            if (md.name.simpleName !== md.methodType!.name && !md.methodType!.name.startsWith('<')) {
                                findings.push(`MethodDeclaration '${md.name.simpleName}' name doesn't match type name '${md.methodType!.name}'`);
                            }
                            if (md.name.type && md.methodType && md.name.type !== md.methodType) {
                                findings.push(`MethodDeclaration '${md.name.simpleName}' name.type is not referentially equal to methodType`);
                            }
                        }
                        return md;
                    }

                    async visitMethodInvocation(method: J.MethodInvocation, p: ExecutionContext): Promise<J.MethodInvocation> {
                        const mi = await super.visitMethodInvocation(method, p) as J.MethodInvocation;
                        if (mi === method && !this.isWellFormed(mi.methodType)) {
                            findings.push(`MethodInvocation '${mi.name.simpleName}' type is missing`);
                        }
                        return mi;
                    }

                    async visitVariable(variable: J.VariableDeclarations.NamedVariable, p: ExecutionContext): Promise<J.VariableDeclarations.NamedVariable> {
                        const v = await super.visitVariable(variable, p) as J.VariableDeclarations.NamedVariable;
                        if (!this.isWellFormed(v.variableType)) {
                            const name = v.name.kind === J.Kind.Identifier ? (v.name as J.Identifier).simpleName : '?';
                            findings.push(`Variable '${name}' type is missing`);
                        }
                        return v;
                    }

                    async visitNewClass(newClass: J.NewClass, p: ExecutionContext): Promise<J.NewClass> {
                        const nc = await super.visitNewClass(newClass, p) as J.NewClass;
                        // In the TS model, NewClass uses constructorType (not a separate type field).
                        // Java's NewClass.getType() derives from constructorType.returnType.
                        if (!this.isWellFormed(nc.constructorType)) {
                            findings.push(`NewClass constructorType is missing`);
                        }
                        return nc;
                    }

                    async visitIdentifier(ident: J.Identifier, p: ExecutionContext): Promise<J.Identifier> {
                        const id = await super.visitIdentifier(ident, p) as J.Identifier;
                        if (!this.isWellFormed(id.type) && !this.identifierAllowedNullType(id)) {
                            findings.push(`Identifier '${id.simpleName}' type is missing`);
                        }
                        return id;
                    }

                    private identifierAllowedNullType(ident: J.Identifier): boolean {
                        const parent = this.parentValue();
                        if (!parent || !parent.kind) return true;
                        return parent.kind === J.Kind.ClassDeclaration ||
                            parent.kind === J.Kind.MethodDeclaration ||
                            parent.kind === J.Kind.MethodInvocation ||
                            parent.kind === J.Kind.NamedVariable ||
                            parent.kind === J.Kind.NewClass ||
                            parent.kind === J.Kind.Import ||
                            parent.kind === J.Kind.FieldAccess ||
                            parent.kind === J.Kind.ParameterizedType ||
                            parent.kind === J.Kind.TypeParameter ||
                            parent.kind === J.Kind.Case ||
                            parent.kind === J.Kind.Label;
                    }
                };
            }
        };

        await spec.rewriteRun(
            //language=typescript
            typescript(
                `
                    interface Printable {
                        print(): string;
                    }

                    class Animal {
                        name: string;
                        constructor(name: string) {
                            this.name = name;
                        }
                        speak(): string {
                            return this.name + " makes a sound";
                        }
                    }

                    class Dog extends Animal implements Printable {
                        private breed: string;
                        readonly age: number;
                        static count: number = 0;

                        constructor(name: string, breed: string, age: number) {
                            super(name);
                            this.breed = breed;
                            this.age = age;
                            Dog.count++;
                        }

                        speak(): string {
                            return this.name + " barks";
                        }

                        print(): string {
                            return this.name + " (" + this.breed + ")";
                        }

                        getBreed(): string {
                            return this.breed;
                        }

                        isOlderThan(other: Dog): boolean {
                            return this.age > other.age;
                        }

                        static createPuppy(breed: string): Dog {
                            return new Dog("Puppy", breed, 0);
                        }
                    }

                    enum Color {
                        Red,
                        Green,
                        Blue
                    }

                    function processAnimals(animals: Animal[]): string[] {
                        const results: string[] = [];
                        for (const animal of animals) {
                            results.push(animal.speak());
                        }
                        return results;
                    }

                    const dog: Dog = new Dog("Rex", "Shepherd", 5);
                    const puppy = Dog.createPuppy("Poodle");
                    const greeting: string = dog.speak();
                    const animals: Animal[] = [dog, puppy];
                    const speeches = processAnimals(animals);
                    const isOlder: boolean = dog.isOlderThan(puppy);
                `
            )
        );

        if (findings.length > 0) {
            throw new Error(`FindMissingTypes found ${findings.length} issue(s):\n${findings.map(f => `  - ${f}`).join('\n')}`);
        }
    });

    test('CommonJS require imports distinguish methods with identical signatures', async () => {
        const spec = new RecipeSpec();
        spec.recipe = markTypes((_, type) => {
            return Type.isMethod(type) && type.name === 'isArray' ? FullyQualified.getFullyQualifiedName(type.declaringType) : null;
        });

        //language=typescript
        await withDir(async (repo) => {
            await spec.rewriteRun(
                npm(
                    repo.path,
                    typescript(
                        `
                                const util = require('util');

                                util.isArray([]);
                                util.isString("not an array");
                            `,
                        //@formatter:off
                        `
                                const util = require('util');

                                /*~~(util)~~>*/util.isArray([]);
                                util.isString("not an array");
                            `
                        //@formatter:on
                    ),
                    //language=json
                    packageJson(
                        `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "devDependencies": {
                                  "@types/node": "^20"
                                }
                              }
                            `
                    )
                )
            )
        }, {unsafeCleanup: true});
    });

    describe('module attribution across import styles', () => {
        // Every style of binding a module reaches the same package, so a `MethodMatcher` or a
        // type-based precondition written against the package matches all of them. Previously the
        // declaring type for a default or namespace import was built from the local name plus the
        // declaration file's path, split at the first dot of the path — which lands inside a
        // directory name like `.pnpm` or a hidden parent directory — making it both wrong and
        // unstable across machines.
        test('default, namespace, named and require bindings all attribute to the package', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) =>
                node?.kind === J.Kind.MethodInvocation && Type.isMethod(type) ?
                    FullyQualified.getFullyQualifiedName(type.declaringType) : null);

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=typescript
                        typescript(
                            `
                                import fse from 'fs-extra';
                                import {remove} from 'fs-extra';
                                import * as ns from 'fs-extra';
                                const required = require('fs-extra');

                                fse.ensureDir('a');
                                remove('b');
                                ns.pathExists('c');
                                required.ensureDirSync('d');
                            `,
                            //@formatter:off
                            `
                                import fse from 'fs-extra';
                                import {remove} from 'fs-extra';
                                import * as ns from 'fs-extra';
                                const required = /*~~(NodeJS)~~>*/require('fs-extra');

                                /*~~(fs-extra)~~>*/fse.ensureDir('a');
                                /*~~(fs-extra)~~>*/remove('b');
                                /*~~(fs-extra)~~>*/ns.pathExists('c');
                                /*~~(fs-extra)~~>*/required.ensureDirSync('d');
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "fs-extra": "^11"
                                },
                                "devDependencies": {
                                  "@types/fs-extra": "^11"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('a call directly on a require() result attributes to the required package', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) =>
                node?.kind === J.Kind.MethodInvocation && Type.isMethod(type) && type.name === 'install' ?
                    FullyQualified.getFullyQualifiedName(type.declaringType) : null);

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=typescript
                        typescript(
                            `require('source-map-support').install();`,
                            //@formatter:off
                            `/*~~(source-map-support)~~>*/require('source-map-support').install();`
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "source-map-support": "^0.5"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        const declaringTypeAndName = (node: any, type: Type | undefined) =>
            (node?.kind === J.Kind.MethodInvocation || node?.kind === JS.Kind.FunctionCall) && Type.isMethod(type) &&
            !(node.kind === J.Kind.MethodInvocation && node.name.simpleName === 'require') ?
                `${FullyQualified.getFullyQualifiedName(type.declaringType)}#${type.name}` : null;

        test('an import from a node: specifier attributes like one from the bare specifier', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'sep') {
                    const owner = (node as J.Identifier).fieldType?.owner;
                    return owner ? Type.FullyQualified.getFullyQualifiedName(owner) : null;
                }
                return declaringTypeAndName(node, type);
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        import {parse, format as fmt} from 'node:url';
                        import * as nodeUrl from 'node:url';
                        import * as url from 'url';
                        import {sep} from 'node:path';
                        import {run} from 'node:test';
                        const required = require('node:url');

                        parse('x');
                        fmt('x');
                        nodeUrl.parse('x');
                        url.parse('x');
                        required.parse('x');
                        sep.length;
                        run();
                    `,
                    //@formatter:off
                    `
                        import {parse, format as fmt} from 'node:url';
                        import * as nodeUrl from 'node:url';
                        import * as url from 'url';
                        import {/*~~(path)~~>*/sep} from 'node:path';
                        import {run} from 'node:test';
                        const required = require('node:url');

                        /*~~(url#parse)~~>*/parse('x');
                        /*~~(url#format)~~>*/fmt('x');
                        /*~~(url#parse)~~>*/nodeUrl.parse('x');
                        /*~~(url#parse)~~>*/url.parse('x');
                        /*~~(url#parse)~~>*/required.parse('x');
                        /*~~(path)~~>*/sep.length;
                        /*~~(node:test#run)~~>*/run();
                    `
                    //@formatter:on
                )
            );
        });

        test.each([
            ['javascript', javascript],
            ['typescript', typescript]
        ])('a member bound from a require() attributes like a named import in %s', async (_, source) => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && ['delimiter', 'separator'].includes((node as J.Identifier).simpleName)) {
                    const fieldType = (node as J.Identifier).fieldType;
                    return fieldType?.owner ?
                        `${Type.FullyQualified.getFullyQualifiedName(fieldType.owner)}#${fieldType.name}` : null;
                }
                return declaringTypeAndName(node, type);
            });

            await spec.rewriteRun(
                source(
                    `
                        const a = require('node:fs');
                        const {truncateSync} = require('node:fs');
                        const {truncateSync: renamed} = require('node:fs');
                        const viaProp = require('node:fs').truncateSync;
                        const {delimiter} = require('node:path');
                        const {sep: separator} = require('path');
                        const {default: ok} = require('node:assert');
                        a.truncateSync(1);
                        truncateSync(1);
                        renamed(1);
                        viaProp(1);
                        delimiter.length;
                        separator.length;
                        ok(true);
                    `,
                    //@formatter:off
                    `
                        const a = require('node:fs');
                        const {truncateSync} = require('node:fs');
                        const {truncateSync: renamed} = require('node:fs');
                        const viaProp = require('node:fs').truncateSync;
                        const {/*~~(path#delimiter)~~>*/delimiter} = require('node:path');
                        const {sep: /*~~(path#sep)~~>*/separator} = require('path');
                        const {default: ok} = require('node:assert');
                        /*~~(fs#truncateSync)~~>*/a.truncateSync(1);
                        /*~~(fs#truncateSync)~~>*/truncateSync(1);
                        /*~~(fs#truncateSync)~~>*/renamed(1);
                        /*~~(fs#truncateSync)~~>*/viaProp(1);
                        /*~~(path#delimiter)~~>*/delimiter.length;
                        /*~~(path#sep)~~>*/separator.length;
                        /*~~(assert#<default>)~~>*/ok(true);
                    `
                    //@formatter:on
                )
            );
        });

        test.each([
            ['javascript', javascript],
            ['typescript', typescript]
        ])('a rest element or a nested pattern bound from a require() binds no export in %s', async (_, source) => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node) => {
                if (node?.kind === J.Kind.Identifier && ['rest', 'sep'].includes((node as J.Identifier).simpleName)) {
                    const fieldType = (node as J.Identifier).fieldType;
                    return fieldType?.owner ?
                        `${Type.FullyQualified.getFullyQualifiedName(fieldType.owner)}#${fieldType.name}` : null;
                }
                return null;
            });

            await spec.rewriteRun(
                source(
                    `
                        const {...rest} = require('node:path');
                        const {posix: {sep}} = require('node:path');
                        rest.delimiter;
                        sep.length;
                    `
                )
            );
        });

        test.each(
            ([['javascript', javascript], ['typescript', typescript]] as const).flatMap(([language, source]) =>
                ['const', 'let', 'var'].map(keyword => [keyword, language, source] as const))
        )('a whole module and a member bound by a %s require() attribute alike in %s', async (keyword, _, source) => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'delimiter') {
                    const fieldType = (node as J.Identifier).fieldType;
                    return fieldType?.owner ?
                        `${Type.FullyQualified.getFullyQualifiedName(fieldType.owner)}#${fieldType.name}` : null;
                }
                return declaringTypeAndName(node, type);
            });
            const declarations = `
                        ${keyword} fs = require('node:fs');
                        ${keyword} {truncateSync} = require('node:fs');
                        ${keyword} {truncateSync: renamed} = require('node:fs');
                        ${keyword} viaProp = require('node:fs').truncateSync;
                        ${keyword} viaElement = require('node:fs')['truncateSync'];
                        ${keyword} {delimiter} = require('node:path');`;

            await spec.rewriteRun(
                source(
                    `${declarations}
                        fs.truncateSync(1);
                        truncateSync(1);
                        renamed(1);
                        viaProp(1);
                        viaElement(1);
                        delimiter.length;
                    `,
                    //@formatter:off
                    `${declarations.replace('{delimiter}', '{/*~~(path#delimiter)~~>*/delimiter}')}
                        /*~~(fs#truncateSync)~~>*/fs.truncateSync(1);
                        /*~~(fs#truncateSync)~~>*/truncateSync(1);
                        /*~~(fs#truncateSync)~~>*/renamed(1);
                        /*~~(fs#truncateSync)~~>*/viaProp(1);
                        /*~~(fs#truncateSync)~~>*/viaElement(1);
                        /*~~(path#delimiter)~~>*/delimiter.length;
                    `
                    //@formatter:on
                )
            );
        });

        test('a default member of a require() names the default export and a computed member names none', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node) => {
                if (node?.kind === J.Kind.Identifier && ['dflt', 'computed'].includes((node as J.Identifier).simpleName)) {
                    const fieldType = (node as J.Identifier).fieldType;
                    return fieldType?.owner ?
                        `${Type.FullyQualified.getFullyQualifiedName(fieldType.owner)}#${fieldType.name}` : null;
                }
                return null;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        const key = 'delimiter';
                        const {default: dflt} = require('node:path');
                        const computed = require('node:path')[key];
                        dflt.sep;
                        computed.length;
                    `,
                    //@formatter:off
                    `
                        const key = 'delimiter';
                        const {default: /*~~(path#default)~~>*/dflt} = require('node:path');
                        const computed = require('node:path')[key];
                        /*~~(path#default)~~>*/dflt.sep;
                        computed.length;
                    `
                    //@formatter:on
                )
            );
        });

        test('an import-equals require() binds the whole module', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        import assert = require('node:assert');
                        import fs = require('node:fs');
                        assert(true);
                        fs.truncateSync('p');
                    `,
                    //@formatter:off
                    `
                        import assert = require('node:assert');
                        import fs = require('node:fs');
                        /*~~(assert#<default>)~~>*/assert(true);
                        /*~~(fs#truncateSync)~~>*/fs.truncateSync('p');
                    `
                    //@formatter:on
                )
            );
        });

        test.each([
            ['javascript', javascript],
            ['typescript', typescript]
        ])('a whole module and a member bound from an awaited import() attribute like a require() in %s', async (_, source) => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await spec.rewriteRun(
                source(
                    `
                        async function f() {
                            const fs = await import('node:fs');
                            const {truncateSync} = await import('node:fs');
                            const exists = (await import('node:fs')).existsSync;
                            fs.truncateSync('p');
                            truncateSync('p');
                            exists('p');
                        }
                    `,
                    //@formatter:off
                    `
                        async function f() {
                            const fs = await import('node:fs');
                            const {truncateSync} = await import('node:fs');
                            const exists = (await import('node:fs')).existsSync;
                            /*~~(fs#truncateSync)~~>*/fs.truncateSync('p');
                            /*~~(fs#truncateSync)~~>*/truncateSync('p');
                            /*~~(fs#existsSync)~~>*/exists('p');
                        }
                    `
                    //@formatter:on
                )
            );
        });

        test('a whole module bound from an awaited import.defer() attributes like an awaited import()', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await spec.rewriteRun(
                typescript(
                    `
                        async function f() {
                            const fs = await import.defer('node:fs');
                            fs.truncateSync('p');
                        }
                    `,
                    //@formatter:off
                    `
                        async function f() {
                            const fs = await import.defer('node:fs');
                            /*~~(fs#truncateSync)~~>*/fs.truncateSync('p');
                        }
                    `
                    //@formatter:on
                )
            );
        });

        test('every spelling of a callable module\'s member attributes to its namespace, as a static', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                const call = declaringTypeAndName(node, type);
                return call && (type as Type.Method).flags & Type.Flag.Static ? `${call} static` : call;
            });

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=typescript
                        typescript(
                            `
                                import moment from 'moment';
                                import m from 'moment';
                                import {utc} from 'moment';
                                const local = moment.utc;

                                moment.utc('a');
                                m.utc('b');
                                utc('c');
                                local('d');
                                moment('e');
                            `,
                            //@formatter:off
                            `
                                import moment from 'moment';
                                import m from 'moment';
                                import {utc} from 'moment';
                                const local = moment.utc;

                                /*~~(moment#utc static)~~>*/moment.utc('a');
                                /*~~(moment#utc static)~~>*/m.utc('b');
                                /*~~(moment#utc static)~~>*/utc('c');
                                /*~~(moment#utc static)~~>*/local('d');
                                /*~~(moment#<default> static)~~>*/moment('e');
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(`{"name": "test-project", "version": "1.0.0", "dependencies": {"moment": "^2.30.0"}}`)
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('a parsed namespace\'s function and a class\'s static method are static, an instance method is not', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                const call = declaringTypeAndName(node, type);
                return call && (type as Type.Method).flags & Type.Flag.Static ? `${call} static` : call;
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        namespace tz { export function utc() {} utc(); }
                        tz.utc();
                        class Calc { static of() { return new Calc(); } add() {} }
                        Calc.of().add();
                    `,
                    //@formatter:off
                    `
                        namespace tz { export function utc() {} /*~~(tz#utc static)~~>*/utc(); }
                        /*~~(tz#utc static)~~>*/tz.utc();
                        class Calc { static of() { return new Calc(); } add() {} }
                        /*~~(Calc#add)~~>*//*~~(Calc#of static)~~>*/Calc.of().add();
                    `
                    //@formatter:on
                )
            );
        });

        test('a static method on an imported class attributes to the class', async () => {
            // Previously the import's local name replaced the class's package, giving \`URL.URL\`.
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=typescript
                        typescript(
                            `
                                import {URL} from 'node:url';

                                URL.canParse('https://example.com');
                            `,
                            //@formatter:off
                            `
                                import {URL} from 'node:url';

                                /*~~(url.URL#canParse)~~>*/URL.canParse('https://example.com');
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "devDependencies": {
                                  "@types/node": "^22"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('calling a namespace import\'s default export attributes like a default import call', async () => {
            // The namespace object's type used to map to \`{}\`.
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=typescript
                        typescript(
                            `
                                import requestId from 'express-request-id';
                                import * as ns from 'express-request-id';

                                requestId();
                                ns.default();
                            `,
                            //@formatter:off
                            `
                                import requestId from 'express-request-id';
                                import * as ns from 'express-request-id';

                                /*~~(express-request-id#<default>)~~>*/requestId();
                                /*~~(express-request-id#<default>)~~>*/ns.default();
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "express-request-id": "1.4.1"
                                },
                                "devDependencies": {
                                  "@types/express-request-id": "1.4.3"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('a call through a namespace import of a subpath attributes to the subpath, like a named import', async () => {
            // The namespace object's type is named after its declaration file, which was cut to the
            // package, so \`client.createRoot\` was declared on \`react-dom\` and missed a matcher on the subpath.
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=typescript
                        typescript(
                            `
                                import {createRoot} from 'react-dom/client';
                                import * as client from 'react-dom/client';
                                import required = require('react-dom/client');
                                declare const container: Element;

                                createRoot(container);
                                client.createRoot(container);
                                required.createRoot(container);
                            `,
                            //@formatter:off
                            `
                                import {createRoot} from 'react-dom/client';
                                import * as client from 'react-dom/client';
                                import required = require('react-dom/client');
                                declare const container: Element;

                                /*~~(react-dom/client#createRoot)~~>*/createRoot(container);
                                /*~~(react-dom/client#createRoot)~~>*/client.createRoot(container);
                                /*~~(react-dom/client#createRoot)~~>*/required.createRoot(container);
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "react-dom": "^18.2.0"
                                },
                                "devDependencies": {
                                  "@types/react-dom": "^18.2.0"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('a namespace call keeps the module the checker types its receiver as, where the binding names another', async () => {
            // Only an import's specifier is taken, since an import holds the module it names. A reassigned
            // variable and a local function named \`require\` both read \`beta\` here; the \`brand\` constants
            // keep the two module types apart, so the union is not reduced to one.
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await withDir(async (repo) => {
                const install = (pkg: string, files: Record<string, string>) => {
                    for (const [file, text] of Object.entries(files)) {
                        const target = path.join(repo.path, 'node_modules', pkg, file);
                        fs.mkdirSync(path.dirname(target), {recursive: true});
                        fs.writeFileSync(target, text);
                    }
                };
                install('alpha', {
                    'package.json': '{"name": "alpha", "version": "1.0.0", "types": "index.d.ts"}',
                    'index.d.ts': 'export {};',
                    'sub.d.ts': "export declare const brand: 'alpha'; export declare function f(): void;"
                });
                install('beta', {
                    'package.json': '{"name": "beta", "version": "1.0.0", "types": "index.d.ts"}',
                    'index.d.ts': "export declare const brand: 'beta'; export declare function f(): void;"
                });
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=typescript
                        typescript(
                            `
                                import * as beta from 'beta';

                                function local(require: (name: string) => typeof beta) {
                                    require('alpha/sub').f();
                                }

                                async function reassigned() {
                                    let m: typeof import('alpha/sub') | typeof import('beta') = await import('alpha/sub');
                                    m = await import('beta');
                                    m.f();
                                }
                            `,
                            //@formatter:off
                            `
                                import * as beta from 'beta';

                                function local(require: (name: string) => typeof beta) {
                                    /*~~(beta#f)~~>*/require('alpha/sub').f();
                                }

                                async function reassigned() {
                                    let m: typeof import('alpha/sub') | typeof import('beta') = await import('alpha/sub');
                                    m = await import('beta');
                                    /*~~(beta#f)~~>*/m.f();
                                }
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(`{"name": "test-project", "version": "1.0.0"}`)
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('the same module imported under different spellings gets one declaring type', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await withDir(async (repo) => {
                const install = (pkg: string, files: Record<string, string>) => {
                    for (const [file, text] of Object.entries(files)) {
                        const target = path.join(repo.path, 'node_modules', pkg, file);
                        fs.mkdirSync(path.dirname(target), {recursive: true});
                        fs.writeFileSync(target, text);
                    }
                };
                install('pkg', {
                    'package.json': '{"name": "pkg", "version": "1.0.0", "types": "index.d.ts"}',
                    'index.d.ts': 'export declare function root(): void;\nexport default function main(): void;',
                    'headers.d.ts': 'export declare function cookies(): void;'
                });
                install('@scope/pkg', {
                    'package.json': '{"name": "@scope/pkg", "version": "1.0.0", "types": "index.d.ts"}',
                    'index.d.ts': 'export declare function root(): void;',
                    'headers.d.ts': 'export declare function cookies(): void;'
                });
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=typescript
                        typescript(
                            `
                                import {cookies as c1} from 'pkg/headers';
                                import {cookies as c2} from 'pkg/headers.js';
                                import * as h from 'pkg/headers.js';
                                import reqHeaders = require('pkg/headers.js');
                                import {root as r1} from 'pkg';
                                import {root as r2} from 'pkg/index';
                                import {root as r3} from 'pkg/index.js';
                                import * as rNs from 'pkg/index';
                                import d1 from 'pkg';
                                import d2 from 'pkg/index';
                                import d3 from 'pkg/index.js';
                                import {cookies as sc1} from '@scope/pkg/headers.js';
                                import {root as sr1} from '@scope/pkg/index';
                                const {cookies: c3} = require('pkg/headers.js');
                                const reqRoot = require('pkg/index');

                                c1();
                                c2();
                                h.cookies();
                                reqHeaders.cookies();
                                c3();
                                r1();
                                r2();
                                r3();
                                rNs.root();
                                reqRoot.root();
                                d1();
                                d2();
                                d3();
                                sc1();
                                sr1();
                            `,
                            //@formatter:off
                            `
                                import {cookies as c1} from 'pkg/headers';
                                import {cookies as c2} from 'pkg/headers.js';
                                import * as h from 'pkg/headers.js';
                                import reqHeaders = require('pkg/headers.js');
                                import {root as r1} from 'pkg';
                                import {root as r2} from 'pkg/index';
                                import {root as r3} from 'pkg/index.js';
                                import * as rNs from 'pkg/index';
                                import d1 from 'pkg';
                                import d2 from 'pkg/index';
                                import d3 from 'pkg/index.js';
                                import {cookies as sc1} from '@scope/pkg/headers.js';
                                import {root as sr1} from '@scope/pkg/index';
                                const {cookies: c3} = require('pkg/headers.js');
                                const reqRoot = require('pkg/index');

                                /*~~(pkg/headers#cookies)~~>*/c1();
                                /*~~(pkg/headers#cookies)~~>*/c2();
                                /*~~(pkg/headers#cookies)~~>*/h.cookies();
                                /*~~(pkg/headers#cookies)~~>*/reqHeaders.cookies();
                                /*~~(pkg/headers#cookies)~~>*/c3();
                                /*~~(pkg#root)~~>*/r1();
                                /*~~(pkg#root)~~>*/r2();
                                /*~~(pkg#root)~~>*/r3();
                                /*~~(pkg#root)~~>*/rNs.root();
                                /*~~(pkg#root)~~>*/reqRoot.root();
                                /*~~(pkg#<default>)~~>*/d1();
                                /*~~(pkg#<default>)~~>*/d2();
                                /*~~(pkg#<default>)~~>*/d3();
                                /*~~(@scope/pkg/headers#cookies)~~>*/sc1();
                                /*~~(@scope/pkg#root)~~>*/sr1();
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(`{"name": "test-project", "version": "1.0.0"}`)
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('a module spelling is kept when the shorter spelling resolves to another file or does not resolve', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await withDir(async (repo) => {
                const install = (pkg: string, files: Record<string, string>) => {
                    for (const [file, text] of Object.entries(files)) {
                        const target = path.join(repo.path, 'node_modules', pkg, file);
                        fs.mkdirSync(path.dirname(target), {recursive: true});
                        fs.writeFileSync(target, text);
                    }
                };
                install('exported-pkg', {
                    'package.json': JSON.stringify({
                        name: 'exported-pkg',
                        version: '1.0.0',
                        exports: {
                            '.': {types: './main.d.ts'},
                            './index': {types: './other.d.ts'},
                            './headers': {types: './headers-a.d.ts'},
                            './headers.js': {types: './headers-b.d.ts'},
                            './only-ext.js': {types: './only-ext.d.ts'}
                        }
                    }),
                    'main.d.ts': 'export declare function root(): void;',
                    'other.d.ts': 'export declare function root(): void;',
                    'headers-a.d.ts': 'export declare function cookies(): void;',
                    'headers-b.d.ts': 'export declare function cookies(): void;',
                    'only-ext.d.ts': 'export declare function only(): void;'
                });
                install('highlight.js', {
                    'package.json': '{"name": "highlight.js", "version": "1.0.0", "types": "index.d.ts"}',
                    'index.d.ts': 'export declare function highlight(): void;'
                });
                install('@scope/index', {
                    'package.json': '{"name": "@scope/index", "version": "1.0.0", "types": "index.d.ts"}',
                    'index.d.ts': 'export declare function lookup(): void;'
                });
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=typescript
                        typescript(
                            `
                                import {root as r1} from 'exported-pkg';
                                import {root as r2} from 'exported-pkg/index';
                                import {cookies as c1} from 'exported-pkg/headers';
                                import {cookies as c2} from 'exported-pkg/headers.js';
                                import {only} from 'exported-pkg/only-ext.js';
                                import {highlight} from 'highlight.js';
                                import {lookup} from '@scope/index';

                                r1();
                                r2();
                                c1();
                                c2();
                                only();
                                highlight();
                                lookup();
                            `,
                            //@formatter:off
                            `
                                import {root as r1} from 'exported-pkg';
                                import {root as r2} from 'exported-pkg/index';
                                import {cookies as c1} from 'exported-pkg/headers';
                                import {cookies as c2} from 'exported-pkg/headers.js';
                                import {only} from 'exported-pkg/only-ext.js';
                                import {highlight} from 'highlight.js';
                                import {lookup} from '@scope/index';

                                /*~~(exported-pkg#root)~~>*/r1();
                                /*~~(exported-pkg/index#root)~~>*/r2();
                                /*~~(exported-pkg/headers#cookies)~~>*/c1();
                                /*~~(exported-pkg/headers.js#cookies)~~>*/c2();
                                /*~~(exported-pkg/only-ext.js#only)~~>*/only();
                                /*~~(highlight.js#highlight)~~>*/highlight();
                                /*~~(@scope/index#lookup)~~>*/lookup();
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(`{"name": "test-project", "version": "1.0.0"}`)
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('imports of a package without type declarations attribute to the package', async () => {
            // An untyped package's bindings are \`any\`, so only the import specifier identifies the module.
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=javascript
                        javascript(
                            `
                                import fse from 'fs-extra';
                                import {remove} from 'fs-extra';
                                import * as ns from 'fs-extra';

                                fse.readFile('a');
                                remove('b');
                                ns.copy('a', 'b');
                            `,
                            //@formatter:off
                            `
                                import fse from 'fs-extra';
                                import {remove} from 'fs-extra';
                                import * as ns from 'fs-extra';

                                /*~~(fs-extra#readFile)~~>*/fse.readFile('a');
                                /*~~(fs-extra#remove)~~>*/remove('b');
                                /*~~(fs-extra#copy)~~>*/ns.copy('a', 'b');
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "fs-extra": "^11"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('a member bound from a require() is attributed to the required module only in its own file', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind === J.Kind.Identifier && (node as J.Identifier).simpleName === 'bar') {
                    const fieldType = (node as J.Identifier).fieldType;
                    return fieldType?.owner ?
                        `${Type.FullyQualified.getFullyQualifiedName(fieldType.owner)}#${fieldType.name}` : null;
                }
                return null;
            });

            const local = typescript(
                `
                    export const bar = require('node:path').sep;
                    bar.length;
                `,
                //@formatter:off
                `
                    export const /*~~(path#sep)~~>*/bar = require('node:path').sep;
                    /*~~(path#sep)~~>*/bar.length;
                `
                //@formatter:on
            );
            local.path = 'local.ts';
            const main = typescript(
                `
                    import * as ns from './local';
                    ns.bar.length;
                `,
                //@formatter:off
                `
                    import * as ns from './local';
                    ns./*~~(./local#bar)~~>*/bar.length;
                `
                //@formatter:on
            );
            main.path = 'main.ts';
            await withDir(async repo => spec.rewriteRun(npm(repo.path, local, main)), {unsafeCleanup: true});
        });

        test('members bound from a require() of a package without type declarations attribute to the package', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=javascript
                        javascript(
                            `
                                const {remove} = require('fs-extra');
                                const {copy: cp} = require('fs-extra');
                                const ensureDir = require('fs-extra').ensureDir;

                                remove('a');
                                cp('a', 'b');
                                ensureDir('c');
                            `,
                            //@formatter:off
                            `
                                const {remove} = require('fs-extra');
                                const {copy: cp} = require('fs-extra');
                                const ensureDir = require('fs-extra').ensureDir;

                                /*~~(fs-extra#remove)~~>*/remove('a');
                                /*~~(fs-extra#copy)~~>*/cp('a', 'b');
                                /*~~(fs-extra#ensureDir)~~>*/ensureDir('c');
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "fs-extra": "^11"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });

        test('calling an untyped module itself attributes to its default export', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes(declaringTypeAndName);

            await withDir(async (repo) => {
                await spec.rewriteRun(
                    npm(
                        repo.path,
                        //language=javascript
                        javascript(
                            `
                                const requestId = require('express-request-id');

                                requestId();
                                require('express-request-id')();
                            `,
                            //@formatter:off
                            `
                                const requestId = require('express-request-id');

                                /*~~(express-request-id#<default>)~~>*/requestId();
                                /*~~(express-request-id#<default>)~~>*/require('express-request-id')();
                            `
                            //@formatter:on
                        ),
                        //language=json
                        packageJson(
                            `
                              {
                                "name": "test-project",
                                "version": "1.0.0",
                                "dependencies": {
                                  "express-request-id": "1.4.1"
                                }
                              }
                            `
                        )
                    )
                );
            }, {unsafeCleanup: true});
        });
    });

    describe('a constructor call', () => {
        const markConstructors = () => markTypes((node, type) => {
            const method = node?.kind === J.Kind.NewClass ? (node as J.NewClass).constructorType :
                node?.kind === JS.Kind.FunctionCall ? type : undefined;
            return Type.isMethod(method) ?
                `${FullyQualified.getFullyQualifiedName(method.declaringType)}#${method.name}(${method.parameterTypes.map(Type.signature).join(', ')})` :
                null;
        });

        test('invokes the constructor of the class it constructs, however the class is spelled', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markConstructors();
            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        class Foo { constructor(a: string) {} }
                        class Bar {}
                        class Box<T> { constructor(public value: T) {} }
                        const K = class { constructor(n: number) {} };
                        namespace ns { export class Inner { constructor(b: boolean) {} } }
                        new Foo("x");
                        new Bar();
                        new Bar;
                        new Box<string>("s");
                        new K(1);
                        new ns.Inner(true);
                        new Date();
                    `,
                    //@formatter:off
                    `
                        class Foo { constructor(a: string) {} }
                        class Bar {}
                        class Box<T> { constructor(public value: T) {} }
                        const K = class { constructor(n: number) {} };
                        namespace ns { export class Inner { constructor(b: boolean) {} } }
                        /*~~(Foo#<constructor>(String))~~>*/new Foo("x");
                        /*~~(Bar#<constructor>())~~>*/new Bar();
                        /*~~(Bar#<constructor>())~~>*/new Bar;
                        /*~~(Box#<constructor>(String))~~>*/new Box<string>("s");
                        /*~~(K#<constructor>(double))~~>*/new K(1);
                        /*~~(ns.Inner#<constructor>(boolean))~~>*/new ns.Inner(true);
                        /*~~(Date#<constructor>())~~>*/new Date();
                    `
                    //@formatter:on
                )
            );
        });

        test('through super invokes the constructor of the superclass', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markConstructors();
            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                        class Foo { constructor(a: string) {} }
                        class Base<T> { constructor(t: T) {} }
                        class Sub extends Foo { constructor() { super("x"); } }
                        class Narrowed extends Base<number> { constructor() { super(1); } }
                    `,
                    //@formatter:off
                    `
                        class Foo { constructor(a: string) {} }
                        class Base<T> { constructor(t: T) {} }
                        class Sub extends Foo { constructor() { /*~~(Foo#<constructor>(String))~~>*/super("x"); } }
                        class Narrowed extends Base<number> { constructor() { /*~~(Base#<constructor>(double))~~>*/super(1); } }
                    `
                    //@formatter:on
                )
            );
        });

        test('of an imported class invokes the constructor that class declares, whatever the import style', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markConstructors();
            const declaring = typescript(
                `
                    export class Widget { constructor(n: number) {} }
                    export default class Dflt { constructor(s: string) {} }
                `
            );
            declaring.path = 'src/a.ts';
            const using = typescript(
                `
                    import Dflt, {Widget} from './a';
                    import * as A from './a';
                    new Widget(1);
                    new A.Widget(2);
                    new Dflt("d");
                    class W2 extends Widget { constructor() { super(3); } }
                `,
                //@formatter:off
                `
                    import Dflt, {Widget} from './a';
                    import * as A from './a';
                    /*~~(src/a.Widget#<constructor>(double))~~>*/new Widget(1);
                    /*~~(src/a.Widget#<constructor>(double))~~>*/new A.Widget(2);
                    /*~~(src/a.Dflt#<constructor>(String))~~>*/new Dflt("d");
                    class W2 extends Widget { constructor() { /*~~(src/a.Widget#<constructor>(double))~~>*/super(3); } }
                `
                //@formatter:on
            );
            using.path = 'src/b.ts';
            await withDir(async repo => spec.rewriteRun(npm(repo.path, declaring, using)), {unsafeCleanup: true});
        });
    });

    describe('object types', () => {
        test('an object literal is attributed as an object type whose members carry each field name and type', async () => {
            const literals: J.NewClass[] = [];
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind !== J.Kind.NewClass) {
                    return null;
                }
                literals.push(node as J.NewClass);
                return formatObjectType(type);
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    'const c = {a: 1, b: "x", nested: {deep: true}};',
                    'const c = /*~~({} a, b, nested)~~>*/{a: 1, b: "x", nested: /*~~({} deep)~~>*/{deep: true}};'
                )
            );

            const outer = objectTypeOf(literals, 'a');
            expect(outer.classKind).toBe(Type.Class.Kind.Interface);
            expect(outer.members.map(m => [m.name, Type.signature(m.type)])).toEqual([
                ['a', 'double'],
                ['b', 'String'],
                ['nested', '{}']
            ]);
            expect(outer.members.every(m => m.owner === outer)).toBe(true);

            const nested = outer.members[2].type as Type.Class;
            expect(nested.members.map(m => [m.name, Type.signature(m.type)])).toEqual([['deep', 'boolean']]);
        });

        test('a member keyed by a lone surrogate is named by its escape', async () => {
            const spec = new RecipeSpec();
            await spec.rewriteRun({
                //language=typescript
                ...typescript(`class K {'f\\uD800' = 1}\nconst c = {'o\\uD800': 1, 'm\\uDC00'() {}};`),
                afterRecipe: (cu: JS.CompilationUnit) => {
                    expect(loneSurrogateStrings(cu)).toEqual([]);
                    const c = (cu.statements[1].element as J.VariableDeclarations).variables[0].element;
                    expect((c.variableType!.type as Type.Class).members.map(m => m.name)).toEqual(['o\\uD800']);
                }
            });
        });

        test('a call on a `this` typed as a member keyed by a lone surrogate is named by its escape', async () => {
            const spec = new RecipeSpec();
            await spec.rewriteRun({
                //language=typescript
                ...typescript(`const p = {'\\uDC00'() {}};\nconst g: (this: typeof p['\\uDC00']) => void = function () { this(); };`),
                afterRecipe: (cu: JS.CompilationUnit) => {
                    expect(loneSurrogateStrings(cu)).toEqual([]);
                    const g = (cu.statements[1].element as J.VariableDeclarations).variables[0].element;
                    const f = (g.initializer!.element as JS.StatementExpression).statement as J.MethodDeclaration;
                    const call = (f.body!.statements[0].element as JS.ExpressionStatement).expression as JS.FunctionCall;
                    expect(call.methodType?.name).toBe('\\uDC00');
                }
            });
        });

        test('a reference to a variable bound to an object literal keeps the object type and its owning variable', async () => {
            const references: J.Identifier[] = [];
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => {
                if (node?.kind !== J.Kind.Identifier || !Type.isObjectType(type)) {
                    return null;
                }
                references.push(node as J.Identifier);
                return formatObjectType(type);
            });

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    `
                    const c = {a: 1};
                    console.log(c);`,
                    `
                    const /*~~({} a)~~>*/c = {a: 1};
                    console.log(/*~~({} a)~~>*/c);`
                )
            );

            const use = references[references.length - 1];
            expect(use.fieldType!.name).toBe('c');
            expect(use.fieldType!.type).toBe(use.type);
            expect((use.type as Type.Class).members.map(m => [m.name, Type.signature(m.type)])).toEqual([['a', 'double']]);
        });

        test('the object keyword is attributed as an object type with no members', async () => {
            const spec = new RecipeSpec();
            spec.recipe = markTypes((node, type) => node?.kind === J.Kind.Identifier ? formatObjectType(type) : null);

            await spec.rewriteRun(
                //language=typescript
                typescript(
                    'declare function f(o: object): void;',
                    'declare function f(/*~~({})~~>*/o: /*~~({})~~>*/object): void;'
                )
            );
        });
    });
});

/**
 * Helper to create a recipe that marks types
 */
function markTypes(predicate: (node: any, type: Type | undefined) => string | null): Recipe {
    class TypeMarkerRecipe extends Recipe {
        name = 'Type marker';
        displayName = 'Mark types';
        description = 'Marks nodes with their types';

        async editor(): Promise<JavaScriptVisitor<ExecutionContext>> {
            return new class extends JavaScriptVisitor<ExecutionContext> {
                async visitLiteral(literal: J.Literal, p: ExecutionContext): Promise<J.Literal> {
                    const visited = await super.visitLiteral(literal, p) as J.Literal;
                    const description = predicate(literal, literal.type);
                    if (description) {
                        return foundSearchResult(visited, description);
                    }
                    return visited;
                }

                async visitIdentifier(ident: J.Identifier, p: ExecutionContext): Promise<J.Identifier> {
                    const visited = await super.visitIdentifier(ident, p) as J.Identifier;
                    const description = predicate(ident, ident.type);
                    if (description) {
                        return foundSearchResult(visited, description);
                    }
                    return visited;
                }

                async visitMethodDeclaration(method: J.MethodDeclaration, p: ExecutionContext): Promise<J.MethodDeclaration> {
                    const visited = await super.visitMethodDeclaration(method, p) as J.MethodDeclaration;
                    const description = predicate(visited, visited.methodType);
                    if (description) {
                        return foundSearchResult(visited, description);
                    }
                    return visited;
                }

                async visitNewArray(newArray: J.NewArray, p: ExecutionContext): Promise<J.NewArray> {
                    const visited = await super.visitNewArray(newArray, p) as J.NewArray;
                    const description = predicate(visited, visited.type);
                    if (description) {
                        return foundSearchResult(visited, description);
                    }
                    return visited;
                }

                async visitLambda(lambda: J.Lambda, p: ExecutionContext): Promise<J.Lambda> {
                    const visited = await super.visitLambda(lambda, p) as J.Lambda;
                    const description = predicate(visited, (visited as any).methodType);
                    if (description) {
                        return foundSearchResult(visited, description);
                    }
                    return visited;
                }

                async visitArrowFunction(arrowFunction: JS.ArrowFunction, p: ExecutionContext): Promise<JS.ArrowFunction> {
                    const visited = await super.visitArrowFunction(arrowFunction, p) as JS.ArrowFunction;
                    const description = predicate(visited, visited.methodType);
                    if (description) {
                        return foundSearchResult(visited, description);
                    }
                    return visited;
                }

                async visitNewClass(newClass: J.NewClass, p: ExecutionContext): Promise<J.NewClass> {
                    const visited = await super.visitNewClass(newClass, p) as J.NewClass;
                    const description = predicate(visited, visited.constructorType?.returnType);
                    if (description) {
                        return foundSearchResult(visited, description);
                    }
                    return visited;
                }

                async visitMethodInvocation(method: J.MethodInvocation, p: ExecutionContext): Promise<J.MethodInvocation> {
                    const visited = await super.visitMethodInvocation(method, p) as J.MethodInvocation;
                    const description = predicate(visited, visited.methodType);
                    if (description) {
                        return foundSearchResult(visited, description);
                    }
                    return visited;
                }

                async visitFunctionCall(functionCall: JS.FunctionCall, p: ExecutionContext): Promise<JS.FunctionCall> {
                    const visited = await super.visitFunctionCall(functionCall, p) as JS.FunctionCall;
                    const description = predicate(visited, visited.methodType);
                    if (description) {
                        return foundSearchResult(visited, description);
                    }
                    return visited;
                }

                async visitClassDeclaration(classDecl: J.ClassDeclaration, p: ExecutionContext): Promise<J.ClassDeclaration> {
                    const visited = await super.visitClassDeclaration(classDecl, p) as J.ClassDeclaration;
                    const description = predicate(visited, visited.type);
                    if (description) {
                        return foundSearchResult(visited, description);
                    }
                    return visited;
                }
            }
        }
    }

    return new TypeMarkerRecipe();
}

/**
 * Helper to format primitive types for display
 */
function formatPrimitiveType(type: Type | undefined): string | null {
    return Type.isPrimitive(type) ? type.keyword || 'None' : null;
}

function formatKindAndName(type: Type | undefined): string {
    if (Type.isPrimitive(type)) {
        return `Primitive ${type.keyword}`;
    }
    const kind = type?.kind.substring(type.kind.lastIndexOf('$') + 1);
    return Type.isFullyQualified(type) ? `${kind} ${FullyQualified.getFullyQualifiedName(type)}` : `${kind}`;
}

function formatObjectType(type: Type | undefined): string | null {
    if (!Type.isObjectType(type)) {
        return null;
    }
    return type.members.length === 0 ? '{}' : `{} ${type.members.map(m => m.name).join(', ')}`;
}

function objectTypeOf(literals: J.NewClass[], memberName: string): Type.Class {
    const match = literals.find(l => {
        const type = l.constructorType?.returnType;
        return Type.isObjectType(type) && type.members.some(m => m.name === memberName);
    });
    expect(match, `no object literal with a '${memberName}' member`).toBeDefined();
    return match!.constructorType!.returnType as Type.Class;
}

function loneSurrogateStrings(root: unknown): string[] {
    const found: string[] = [];
    const seen = new Set<object>();
    const visit = (value: unknown) => {
        if (typeof value === 'string') {
            if (/[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/.test(value)) {
                found.push(value);
            }
        } else if (value && typeof value === 'object' && !seen.has(value)) {
            seen.add(value);
            Object.values(value).forEach(visit);
        }
    };
    visit(root);
    return found;
}

/** The type of each variable the source declares, by its name, in a project with the compiler options. */
async function typesIn(source: string, compilerOptions: object = {strict: true}): Promise<Record<string, string>> {
    const types: Record<string, string> = {};
    const collector = new class extends JavaScriptVisitor<void> {
        protected override async visitIdentifier(identifier: J.Identifier, _: void): Promise<J | undefined> {
            if (identifier.fieldType) {
                types[identifier.simpleName] = renderType(identifier.fieldType.type);
            }
            return identifier;
        }
    };
    await visitIn(source, compilerOptions, collector);
    return types;
}

async function visitIn(source: string, compilerOptions: object, visitor: JavaScriptVisitor<void>): Promise<void> {
    await withDir(async repo => {
        fs.writeFileSync(path.join(repo.path, 'tsconfig.json'), JSON.stringify({compilerOptions}));
        for await (const cu of new JavaScriptParser({relativeTo: repo.path}).parse({text: source, sourcePath: path.join(repo.path, 'a.ts')})) {
            await visitor.visit(cu as JS.CompilationUnit, undefined);
        }
    }, {unsafeCleanup: true});
}
