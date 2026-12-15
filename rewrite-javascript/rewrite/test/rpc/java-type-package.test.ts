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
import {ReferenceMap, RpcReceiveQueue, RpcSendQueue} from "../../src/rpc";
import {JavaScriptParser, JS, sourceFileCache} from "../../src/javascript";
import {J, Type} from "../../src/java";
import {create as produce} from "mutative";

function wireCopy(batch: any[]): any[] {
    return JSON.parse(JSON.stringify(batch));
}

function name(cu: JS.CompilationUnit): J.Identifier {
    const decl = cu.statements[0].element as J.VariableDeclarations;
    return decl.variables[0].element.name as J.Identifier;
}

function classIn(fullyQualifiedName: string, classKind: Type.Class.Kind, pkg?: Type.Package): Type.Class {
    return {
        kind: Type.Kind.Class, flags: 1, classKind, fullyQualifiedName, typeParameters: [],
        annotations: [], interfaces: [], members: [], methods: [], package: pkg
    } as Type.Class;
}

test("a class's package and its annotations survive the wire", async () => {
    // given NullMarked, whose own package is marked with it, so the graph is cyclic
    const jspecify = {kind: Type.Kind.Package, fullyQualifiedName: "org.jspecify.annotations", annotations: []} as Type.Package;
    const nullMarked = classIn("org.jspecify.annotations.NullMarked", Type.Class.Kind.Annotation, jspecify);
    const marked = () => ({kind: Type.Kind.Annotation, type: nullMarked, values: []} as Type.Annotation);
    jspecify.annotations = [marked()];
    const foo = classIn("com.example.Foo", Type.Class.Kind.Class,
        {kind: Type.Kind.Package, fullyQualifiedName: "com.example", annotations: [marked()]} as Type.Package);

    const parsed = (await new JavaScriptParser({sourceFileCache}).parse({text: "const a = 1;", sourcePath: "t.ts"}).next()).value as JS.CompilationUnit;
    const typed = produce(parsed, draft => {
        (name(draft as JS.CompilationUnit) as { type?: Type }).type = foo;
    });

    // when
    const batch = await new RpcSendQueue(new ReferenceMap(), JS.Kind.CompilationUnit, false).generate(typed, undefined);
    const received = await new RpcReceiveQueue(new Map(), JS.Kind.CompilationUnit, [wireCopy(batch)], undefined, false)
        .receive<JS.CompilationUnit>(undefined);

    // then
    const pkg = (name(received).type as Type.Class).package!;
    expect(pkg.fullyQualifiedName).toBe("com.example");
    const receivedNullMarked = (pkg.annotations[0] as Type.Annotation).type as Type.Class;
    expect(receivedNullMarked.fullyQualifiedName).toBe("org.jspecify.annotations.NullMarked");
    expect((receivedNullMarked.package!.annotations[0] as Type.Annotation).type).toBe(receivedNullMarked);
});
