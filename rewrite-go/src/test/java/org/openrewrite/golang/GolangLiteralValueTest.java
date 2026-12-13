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
package org.openrewrite.golang;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.golang.rpc.GoRewriteRpc;
import org.openrewrite.java.tree.J;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GolangLiteralValueTest {

    @BeforeAll
    static void startEngine() throws Exception {
        BundledEngine.use();
    }

    @AfterAll
    static void stopEngine() {
        GoRewriteRpc.shutdownCurrent();
    }

    @Test
    void literalValueHasTheBoxClassOfItsType() {
        SourceFile cu = GolangParser.builder().build()
          .parse(new InMemoryExecutionContext(), """
            package main

            import "time"

            func main() {
            	var r rune = '['
            	var b byte = 0xBF
            	var u uint64 = 0xFFFFFFFFFFFFFFFF
            	time.Sleep(1e9)
            	_, _, _ = r, b, u
            }
            """)
          .findFirst().orElseThrow();

        Map<String, Object> valueBySource = new HashMap<>();
        new GolangVisitor<Integer>() {
            @Override
            public J visitLiteral(J.Literal literal, Integer p) {
                valueBySource.put(literal.getValueSource(), literal.getValue());
                return literal;
            }
        }.visit(cu, 0);

        assertThat(valueBySource)
          .containsEntry("'['", '[')
          .containsEntry("0xBF", (short) 191)
          .containsEntry("0xFFFFFFFFFFFFFFFF", -1L)
          .containsEntry("1e9", 1_000_000_000L);
    }
}
