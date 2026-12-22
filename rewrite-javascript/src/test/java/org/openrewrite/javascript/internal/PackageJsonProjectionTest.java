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
import org.openrewrite.json.JsonParser;

import static org.assertj.core.api.Assertions.assertThat;

class PackageJsonProjectionTest {

    @Test
    void keepsWhatPortsReadAsWritten() {
        assertThat(projection("""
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
                """)).isEqualTo("""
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
    void dropsAMemberWhoseKeptPartIsEmpty() {
        assertThat(projection("{\r\n\t\"scripts\": {\"test\": \"jest\"},\r\n\t\"version\": \"1.0.0\"\r\n}\r\n"))
                .isEqualTo("{\r\n\t\"version\": \"1.0.0\"\r\n}\r\n");
    }

    @Test
    void leavesWhatItReadsWhole() {
        String manifest = "{\n  \"name\": \"app\",\n  \"workspaces\": [\"packages/*\"]\n}\n";
        assertThat(projection(manifest)).isEqualTo(manifest);
    }

    @Test
    void anObjectOfNothingReadStaysAnObject() {
        assertThat(projection("{\n  \"description\": \"x\"\n}\n")).isEqualTo("{\n}\n");
    }

    private static String projection(String text) {
        SourceFile sf = JsonParser.builder().build().parse(new InMemoryExecutionContext(), text).findFirst()
                .orElseThrow();
        return PackageJsonHelper.projection(sf);
    }
}
