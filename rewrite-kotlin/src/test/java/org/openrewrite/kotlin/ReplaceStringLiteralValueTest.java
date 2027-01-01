/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.kotlin;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.ReplaceStringLiteralValue;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

class ReplaceStringLiteralValueTest implements RewriteTest {

    @Test
    void stringTemplates() {
        rewriteRun(
          spec -> spec.recipes(
            new ReplaceStringLiteralValue("apple", "costs $x"),
            new ReplaceStringLiteralValue("pear", "escaped \\$x")),
          kotlin(
            """
              val x = 1
              val literal = "apple"
              val other = "pear"
              val template = "apple$x"
              """,
            """
              val x = 1
              val literal = "costs \\$x"
              val other = "escaped \\$x"
              val template = "apple$x"
              """
          )
        );
    }
}
