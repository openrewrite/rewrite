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
import org.openrewrite.java.AddCommentToMethodInvocations;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

class AddCommentToMethodInvocationsTest implements RewriteTest {

  @Override
  public void defaults(RecipeSpec spec) {
    spec.recipe(new AddCommentToMethodInvocations("TODO: review for migration", "Foo bar(..)"));
  }

    @Test
    void addCommentToKotlinMethodInvocation() {
        rewriteRun(
          kotlin(
            """
              class Foo {
                  fun bar(arg: String) {
                  }
              }

              fun test(foo: Foo) {
                  foo.bar("a")
              }
              """,
            """
              class Foo {
                  fun bar(arg: String) {
                  }
              }

              fun test(foo: Foo) {
                  /* TODO: review for migration */
                  foo.bar("a")
              }
              """
          )
        );
    }

    @Test
    void doesNotAddCommentIfKotlinSourceAlreadyHasIt() {
        rewriteRun(
          kotlin(
            """
              class Foo {
                  fun bar(arg: String) {
                  }
              }

              fun test(foo: Foo) {
                  // TODO: review for migration
                  foo.bar("a")
                  /* TODO: review for migration */
                  foo.bar("b")
              }
              """
          )
        );
    }

    @Test
    void openingTagInComment() {
        rewriteRun(
          spec -> spec.recipe(new AddCommentToMethodInvocations("all of a/*", "java.lang.Integer parseInt(..)")),
          kotlin(
            """
              val i = Integer.parseInt("1")
              """,
            """
              val i = /* all of a/ */ Integer.parseInt("1")
              """
          )
        );
    }

}
