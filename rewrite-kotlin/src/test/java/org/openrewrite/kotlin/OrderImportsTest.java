/*
 * Copyright 2025 the original author or authors.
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
import org.openrewrite.DocumentExample;
import org.openrewrite.kotlin.style.ImportLayoutStyle;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static java.util.Collections.emptySet;
import static java.util.Collections.singletonList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.kotlin.Assertions.kotlin;

class OrderImportsTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new OrderImports());
    }

    @Test
    void orderImportsThatAreUsed() {
        rewriteRun(
          kotlin(
            """
              import java.util.Locale
              import java.util.ArrayList

              fun order(list: ArrayList<Locale>?): ArrayList<Locale>? = list
              """,
            """
              import java.util.ArrayList
              import java.util.Locale

              fun order(list: ArrayList<Locale>?): ArrayList<Locale>? = list
              """
          )
        );
    }

    @DocumentExample
    @Test
    void orderImports() {
        rewriteRun(
          kotlin(
            """
              import r.core.Flux
              import s.core.Flux
              import com.fasterxml.jackson.databind.ObjectMapper
              import org.apache.commons.logging.Log
              import reactor.core.publisher.Mono
              """,
            """
              import com.fasterxml.jackson.databind.ObjectMapper
              import org.apache.commons.logging.Log
              import r.core.Flux
              import reactor.core.publisher.Mono
              import s.core.Flux
              """
          )
        );
    }

    @Test
    void idempotent() {
        rewriteRun(
          kotlin(
            """
              import java.util.*
              import java.util.regex.Pattern
              """
          )
        );
    }

    @Test
    void keepImportsThatTheLayoutHasNoPlaceFor() {
        rewriteRun(
          spec -> spec.parser(KotlinParser.builder().styles(singletonList(new NamedStyles(randomId(), "test", "test", "test", emptySet(),
            singletonList(ImportLayoutStyle.builder().importPackage("java.util.*").build()))))),
          kotlin(
            """
              import java.util.Date
              import java.io.File

              val a = Date()
              val b = File("b")
              """
          )
        );
    }
}
