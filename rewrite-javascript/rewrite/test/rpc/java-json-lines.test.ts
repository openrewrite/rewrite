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
import {describeJavaRpc, testJavaRpc} from "../../src/test/java-rpc.mjs";
import {ExecutionContext} from "../../src/execution";
import {TreePrinters} from "../../src/print";
import {prepareJavaRecipe} from "../../src/rpc";
import {emptyMarkers, randomId} from "../../src";
import {emptySpace, Json, JsonParser, rightPadded, space} from "../../src/json";

describeJavaRpc("JSON Lines across the Java RPC boundary", () => {

    testJavaRpc("a Java recipe edits every record of a JSON Lines document held in TypeScript", async ({javaRpc: _javaRpc}) => {
        // given
        const record = async (text: string) =>
            ((await new JsonParser().parseOne({text, sourcePath: "record.json"})) as Json.Document).value as Json.Value;
        const doc: Json.Document = {
            kind: Json.Kind.Document, id: randomId(), prefix: emptySpace, markers: emptyMarkers,
            sourcePath: "events.jsonl", eof: emptySpace,
            value: {
                kind: Json.Kind.Lines, id: randomId(), prefix: emptySpace, markers: emptyMarkers,
                records: [
                    rightPadded(await record(`{"status": "open"}`), space("\r\n")),
                    rightPadded({...await record(`["open"]`), prefix: space("\n")}, space("\n")),
                    rightPadded(await record(`{"status": "done"}`), emptySpace)
                ]
            }
        };
        const changeValue = await prepareJavaRecipe("org.openrewrite.json.ChangeValue",
            {oldKeyPath: "$.status", value: `"closed"`});

        // when
        const after = await (await changeValue.editor()).visit<Json.Document>(doc, new ExecutionContext());

        // then
        expect(await TreePrinters.print(after!)).toEqual(`{"status": "closed"}\r\n\n["open"]\n{"status": "closed"}`);
    });
});
