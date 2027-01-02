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
import {emptySpace, json, Json, JsonParser} from "../../src/json";
import {TreePrinters} from "../../src/print";
import {ParseErrorKind} from "../../src/parse-error";

describe('JSON parsing', () => {
    const spec = new RecipeSpec();

    test('parses JSON', () => spec.rewriteRun(
        //language=json
        json(
            `
              {
                "type": "object",
                "properties": {
                  "name": {
                    "type": "string"
                  }
                }
              }
            `
        )
    ));

    test('parses JSON with escaped quotes, Unicode, and emojis', () => spec.rewriteRun(
        //language=json
        json(
            `
              {
                "emoji": "Hello 👋 World 🌍",
                "japanese": "こんにちは",
                "mixed": "Test 🎉 with \\"quotes\\" and ü"
              }
            `
        )
    ));

    test('parses JSON with booleans and null', () => spec.rewriteRun(
        //language=json
        json(
            `
              {
                "enabled": true,
                "disabled": false,
                "nothing": null,
                "nested": {
                  "flag": true,
                  "empty": null
                }
              }
            `
        )
    ));

    test('parses JSON with empty arrays', () => spec.rewriteRun(
        //language=json
        json(
            `
              {
                "deny": [],
                "ask": []
              }
            `
        )
    ));

    test('parses JSON with empty arrays containing whitespace', () => spec.rewriteRun(
        //language=json
        json(
            `{
  "parameterConfig": [

  ]
}`
        )
    ));

    test('parses JSON with empty objects containing whitespace', () => spec.rewriteRun(
        //language=json
        json(
            `{
  "healthChecker": {
  }
}`
        )
    ));

    test('parses JSON with decimal numbers', () => spec.rewriteRun(
        //language=json
        json(
            `{
  "pi": 3.14159,
  "negative": -2.5,
  "scientific": 1.23e10,
  "scientificNeg": 6.022e-23
}`
        )
    ));

    test('parses package.json with author containing angle brackets', () => spec.rewriteRun(
        //language=json
        json(
            `{
  "name": "react-native-app-clip",
  "version": "0.6.1",
  "description": "Config plugin to add an App Clip to a React Native iOS app",
  "main": "build/index.js",
  "types": "build/index.d.ts",
  "files": [
    "ios",
    "plugin/build",
    "build",
    "README.md",
    "expo-module.config.json",
    "app.plugin.js"
  ],
  "scripts": {
    "build": "expo-module build",
    "build:plugin": "expo-module build plugin",
    "clean": "expo-module clean",
    "lint": "expo-module lint",
    "test": "expo-module test",
    "prepare": "expo-module prepare",
    "prepublishOnly": "expo-module prepublishOnly",
    "expo-module": "expo-module",
    "open:ios": "xed example/ios",
    "open:android": "open -a \\"Android Studio\\" example/android"
  },
  "keywords": [
    "react-native",
    "expo",
    "react-native-app-clip",
    "ReactNativeAppClip"
  ],
  "repository": "https://github.com/bndkt/react-native-app-clip",
  "bugs": {
    "url": "https://github.com/bndkt/react-native-app-clip/issues"
  },
  "author": "Benedikt Müller <91166910+bndkt@users.noreply.github.com> (https://github.com/bndkt)",
  "license": "MIT",
  "homepage": "https://github.com/bndkt/react-native-app-clip#readme",
  "dependencies": {
    "@expo/config-plugins": "~10.0.0",
    "@expo/plist": "~0.3.0"
  },
  "devDependencies": {
    "expo-module-scripts": "^4.0.0",
    "expo-modules-core": "~2.3.0"
  },
  "peerDependencies": {
    "expo": "*",
    "react": "*",
    "react-native": "*"
  }
}
`
        )
    ));

    test('parses JSONC with line comments', () => spec.rewriteRun(
        json(
            `{
            // This is a comment
            "name": "test"
        }`
        )
    ));

    test('parses JSONC with block comments', () => spec.rewriteRun(
        json(
            `{
            /* This is a block comment */
            "name": "test",
            "value": /* inline comment */ 42
        }`
        )
    ));

    test('parses JSONC with trailing commas in objects', () => spec.rewriteRun(
        json(
            `{
            "name": "test",
            "value": 42,
        }`
        )
    ));

    test('parses JSONC with trailing commas in arrays', () => spec.rewriteRun(
        json(
            `{
            "items": [1, 2, 3,]
        }`
        )
    ));

    // Note: JSON5-specific features (unquoted keys, single quotes, hex numbers,
    // leading/trailing decimals, Infinity, NaN) are NOT supported.
    // We use jsonc-parser which only supports JSONC (JSON with Comments + trailing commas).

    test('parses boolean literal', () => spec.rewriteRun(
        json(`true`)
    ));

    test('parses null literal', () => spec.rewriteRun(
        json(`null`)
    ));

    // Note: Empty document parsing works but can't be tested with the current test framework
    // due to how it handles empty strings (falsy in JS). The Java test uses the same pattern.

    test('parses double literal with signed exponent', () => spec.rewriteRun(
        json(`-1e3`)
    ));

    test('parses double literal with uppercase exponent', () => spec.rewriteRun(
        json(`1E-3`)
    ));

    test('parses big integer', () => spec.rewriteRun(
        json(`-10000000000000000999`)
    ));

    test('parses array with trailing comma and spaces', () => spec.rewriteRun(
        json(`[ 1 , 2 , 3 , ]`)
    ));

    test('parses multi-byte Unicode', () => spec.rewriteRun(
        json(
            `{
  "🤖"    : "robot",
  "robot" : "🤖",
  "நடித்த" : 3 /* 🇩🇪 */
}`
        )
    ));

    test('parses unicode escapes', () => spec.rewriteRun(
        json(
            `{
  "nul": "\\u0000",
  "reverse-solidus": "\\u005c",
}`
        )
    ));

    test.each([
        ['lone high mid-string', 'a\\ud800b', 'a\\ud800b'],
        ['lone high at end', 'a\\ud800', 'a\\ud800'],
        ['lone low', '\\udfaa', '\\udfaa'],
        ['two highs in a row', '\\ud83d\\ud83d\\ude00', '\\ud83d😀'],
        ['reversed pair', '\\ude00\\ud83d', '\\ude00\\ud83d'],
        ['upper case hex', '\\uD800', '\\ud800'],
        ['valid pair', '\\ud83d\\ude00', '😀'],
    ])('keeps an unpaired surrogate as its escape and joins a pair: %s', (_, escapes, decoded) => spec.rewriteRun({
        ...json(`{"${escapes}": "${escapes}"}`),
        afterRecipe: doc => {
            const member = (doc.value as Json.Object).members[0].element as Json.Member;
            expect((member.key.element as Json.Literal).value).toBe(decoded);
            expect((member.value as Json.Literal).value).toBe(decoded);
        }
    }));

    test('parses multiline comment with URL', () => spec.rewriteRun(
        json(
            `{
  /* https://foo.bar */
}`
        )
    ));

    test('parses long number value', () => spec.rewriteRun(
        json(
            `{
    "timestamp": 1577000812973
}`
        )
    ));

    test('a byte order mark is recorded on the document and printed back', async () => {
        const doc = await new JsonParser().parseOne({text: `\uFEFF{"a": 1}`, sourcePath: "tsconfig.json"}) as Json.Document;

        expect(doc.kind).toBe(Json.Kind.Document);
        expect(doc.charsetBomMarked).toBe(true);
        expect(doc.prefix).toBe(emptySpace);
        expect(await TreePrinters.print(doc)).toBe(`\uFEFF{"a": 1}`);
    });
});

describe('JSON Lines parsing', () => {
    const parse = (sourcePath: string, text: string) => new JsonParser().parseOne({text, sourcePath});

    test.each([
        ["events.jsonl", `{"a": 1}\n`],
        ["events.jsonl", `{"a": 1}\r\n\n// c\n{"a": 2} /* d */\n`],
        ["events.jsonl", `{"a": 1}\n{"a": 2}`],
        ["events.jsonl", `{"a": 1} /* a line break\n */ {"a": 2}\n`],
        ["events.json", `{"a": 1}\n{"a": 2}\n`]
    ])('parses %j %j as records and prints it back', async (sourcePath, text) => {
        const doc = await parse(sourcePath, text) as Json.Document;

        expect(doc.value.kind).toBe(Json.Kind.Lines);
        expect(await TreePrinters.print(doc)).toBe(text);
    });

    test("a record's after ends with its line break", async () => {
        const doc = await parse("events.jsonl", `{"a": 1} // c\r\n\n[2]`) as Json.Document;
        const records = (doc.value as Json.Lines).records;

        expect(records[0].after.comments[0].suffix).toBe("\r\n");
        expect(records[1].element.prefix.whitespace).toBe("\n");
        expect(records[1].after).toBe(emptySpace);
    });

    test('a record has to start on a new line', async () => {
        const result = await parse("events.json", `{"a": 1}\n{"a": 2} /* c */ {"a": 3}\n`);

        expect(result.kind).toBe(ParseErrorKind);
    });
});
