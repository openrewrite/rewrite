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
package org.openrewrite.scheduling;

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.text.PlainText;
import org.openrewrite.text.PlainTextVisitor;

import java.util.ArrayList;
import java.util.List;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.test.RewriteTest.toRecipe;
import static org.openrewrite.test.SourceSpecs.text;

class CurrentRecipeStackTest implements RewriteTest {

    @Test
    void namesEveryRecipeThatHoldsTheCurrentOne() {
        List<List<Recipe>> stacks = new ArrayList<>();
        Recipe first = recordingTo(stacks);
        Recipe second = recordingTo(stacks);
        Recipe inner = new CompositeRecipe(singletonList(first));
        Recipe root = new CompositeRecipe(asList(inner, second));

        rewriteRun(
          spec -> spec.recipe(root).cycles(1).expectedCyclesThatMakeChanges(0).validateRecipeSerialization(false),
          text("hello")
        );

        assertThat(stacks).containsExactly(asList(root, inner, first), asList(root, second));
    }

    private static Recipe recordingTo(List<List<Recipe>> stacks) {
        return toRecipe(() -> new PlainTextVisitor<>() {
            @Override
            public PlainText visitText(PlainText text, ExecutionContext ctx) {
                List<Recipe> stack = ctx.getCycleDetails().getCurrentRecipeStack();
                assertThat(stack.get(stack.size() - 1)).isSameAs(ctx.getCycleDetails().getCurrentRecipe());
                stacks.add(stack);
                return text;
            }
        });
    }
}
