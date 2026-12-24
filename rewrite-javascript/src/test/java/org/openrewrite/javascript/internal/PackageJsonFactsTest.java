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
package org.openrewrite.javascript.internal;

import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.javascript.internal.lock.EcmaScript;
import org.openrewrite.json.JsonParser;
import org.openrewrite.json.tree.Json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PackageJsonFactsTest {

    @Test
    void keepsTheValuesOfWhatPortsRead() {
        PackageJsonFacts facts = facts("""
                {
                    "description": "dropped",
                    "name": "app",
                    "scripts": {
                        "build": "tsc",
                        "postinstall": "patch-package"
                    },
                    "dependencies": {
                        "b": "^1.0",
                        "a": 2
                    },
                    "jest": {
                        "preset": "ts-jest"
                    }
                }
                """);
        assertThat(facts.toJson()).isEqualTo("""
                {
                    "name": "app",
                    "scripts": {
                        "postinstall": "patch-package"
                    },
                    "dependencies": {
                        "b": "^1.0",
                        "a": 2
                    }
                }
                """);
    }

    @Test
    void writesTheLayoutNpmDetects() {
        assertThat(facts("{\r\n\r\n\t\"scripts\": {\"test\": \"jest\"},\r\n\t\"workspaces\": [\"a\"]\r\n}\r\n").toJson())
                .isEqualTo("{\r\n\r\n\t\"workspaces\": [\r\n\t\t\"a\"\r\n\t]\r\n}\r\n");
        assertThat(facts("{\"name\":\"app\",\"version\":\"1.0.0\"}").toJson())
                .isEqualTo("{\"name\":\"app\",\"version\":\"1.0.0\"}");
    }

    @Test
    void anEditOfAnObjectOfNothingReadIsAFact() {
        PackageJsonFacts facts = facts("{\n    \"type\": \"module\"\n}\n");
        Json.Document edited = PackageJsonHelper.addDependency((Json.Document) parse(facts.toJson()), "a", "^1.0.0", "dependencies");
        assertThat(facts.with(edited).toJson())
                .isEqualTo("{\n    \"dependencies\": {\n        \"a\": \"^1.0.0\"\n    }\n}\n");
    }

    @Test
    void anObjectOfNothingReadStaysAnObject() {
        assertThat(facts("{\n  \"description\": \"x\"\n}\n").toJson()).isEqualTo("{\n  }\n");
    }

    @Test
    void filesDifferingOnlyInWhatNoPortReadsAreTheSame() {
        assertThat(facts("{\n  \"name\": \"app\",\n  \"jest\": {}\n}\n"))
                .isEqualTo(facts("{\n  \"main\": \"index.js\",\n  \"name\": \"app\"\n}\n"));
    }

    @Test
    void anEditKeepsTheFilesLayout() {
        PackageJsonFacts facts = facts("{\n\t\"name\": \"app\"\n}");
        SourceFile edited = parse("{\"name\":\"app\",\"version\":\"2.0.0\"}");
        assertThat(facts.with(edited).toJson()).isEqualTo("{\n\t\"name\": \"app\",\n\t\"version\": \"2.0.0\"\n}");
    }

    @Test
    void aFileJsonParseRejectsIsWrittenAsOneItRejects() {
        PackageJsonFacts facts = facts("{\n  // a comment\n  \"name\": \"app\"\n}\n");
        assertThatThrownBy(() -> EcmaScript.jsonParse(facts.toJson())).isInstanceOf(EcmaScript.JsonSyntaxError.class);
    }

    private static PackageJsonFacts facts(String text) {
        return PackageJsonFacts.of(parse(text));
    }

    private static SourceFile parse(String text) {
        return JsonParser.builder().build().parse(new InMemoryExecutionContext(), text).findFirst().orElseThrow();
    }
}
