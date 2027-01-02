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
package org.openrewrite;

import org.junit.jupiter.api.Test;
import org.openrewrite.marker.Markup;
import org.openrewrite.table.SourceFileMarkup;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.test.SourceSpecs.text;

class FindMarkupTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new FindMarkup(null, null));
    }

    @DocumentExample
    @Test
    void listsMarkupOnTheSourceFile() {
        rewriteRun(
          spec -> spec.dataTable(SourceFileMarkup.Row.class, rows ->
            assertThat(rows).containsExactly(new SourceFileMarkup.Row("requirements.txt", "warn",
              "The dependencies of this requirements.txt are not resolved.", "uv exited with code 1"))),
          text(
            "requests==2.31.0",
            spec -> spec.path("requirements.txt").mapBeforeRecipe(pt -> Markup.markup(pt, new Markup.Warn(randomId(),
              "The dependencies of this requirements.txt are not resolved.", "uv exited with code 1")))
          ),
          text("hello", spec -> spec.path("README.md"))
        );
    }

    @Test
    void filtersByLevelAndMessage() {
        rewriteRun(
          spec -> spec.recipe(new FindMarkup("warn", "not resolved"))
            .dataTable(SourceFileMarkup.Row.class, rows ->
              assertThat(rows).extracting(SourceFileMarkup.Row::getSourcePath).containsExactly("go.mod")),
          text(
            "module example.com/a",
            spec -> spec.path("go.mod").mapBeforeRecipe(pt -> Markup.markup(pt,
              new Markup.Warn(randomId(), "Dependencies are not resolved.", null)))
          ),
          text(
            "module example.com/b",
            spec -> spec.path("b/go.mod").mapBeforeRecipe(pt -> Markup.markup(pt,
              new Markup.Warn(randomId(), "Unused requires were kept.", null)))
          ),
          text(
            "module example.com/c",
            spec -> spec.path("c/go.mod").mapBeforeRecipe(pt -> Markup.info(pt, "Dependencies are not resolved."))
          )
        );
    }
}
