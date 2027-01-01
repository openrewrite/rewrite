/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.yaml;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.yaml.Assertions.yaml;

class CommentOutPropertyTest implements RewriteTest {

    @DocumentExample("comment out a map entry")
    @Test
    void regular() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("foo.bar.sequence.propertyA", "Some comments", null)),
          yaml(
            """
                foo:
                  bar:
                    sequence:
                      - name: name
                      - propertyA: fieldA
                      - propertyB: fieldB
                    scalar: value
              """,
            """
                foo:
                  bar:
                    sequence:
                      - name: name
                      # Some comments
                      # propertyA: fieldA
                      - propertyB: fieldB
                    scalar: value
              """
          )
        );
    }

    @Test
    void commentSequence() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("foo.bar.sequence", "Some comments", null)),
          yaml(
            """
              foo:
                bar:
                  sequence:
                    - name: name
                    - propertyA: fieldA
                    - propertyB: fieldB
                  scalar: value
              """,
            """
              foo:
                bar:
                  # Some comments
                  # sequence:
                  #   - name: name
                  #   - propertyA: fieldA
                  #   - propertyB: fieldB
                  scalar: value
              """
          )
        );
    }

    @Test
    void sequenceKeepProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("foo.bar.sequence.propertyA",
            "Some comments", false)),
          yaml(
            """
                foo:
                  bar:
                    sequence:
                      - name: name
                      - propertyA: fieldA
                      - propertyB: fieldB
                    scalar: value
              """,
            """
                foo:
                  bar:
                    sequence:
                      - name: name
                      # Some comments
                      - propertyA: fieldA
                      - propertyB: fieldB
                    scalar: value
              """
          )
        );
    }

    @Test
    void sequenceFirstKeepProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("foo.bar.sequence.name", "Some comments", false)),
          yaml(
            """
                foo:
                  bar:
                    sequence:
                      - name: name
                      - propertyA: fieldA
                      - propertyB: fieldB
                    scalar: value
              """,
            """
                foo:
                  bar:
                    sequence:
                      # Some comments
                      - name: name
                      - propertyA: fieldA
                      - propertyB: fieldB
                    scalar: value
              """
          )
        );
    }

    @Test
    void commentSequenceKeepProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("foo.bar.sequence", "Some comments", false)),
          yaml(
            """
              foo:
                bar:
                  sequence:
                    - name: name
                    - propertyA: fieldA
                    - propertyB: fieldB
                  scalar: value
              """,
            """
              foo:
                bar:
                  # Some comments
                  sequence:
                    - name: name
                    - propertyA: fieldA
                    - propertyB: fieldB
                  scalar: value
              """
          )
        );
    }

    @Test
    void commentSingleProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("with.java-version", "Some comments", null)),
          yaml(
            """
              with:
                java-cache: 'maven'
                java-version: 11
                test: 'bar'
              """,
            """
              with:
                java-cache: 'maven'
                # Some comments
                # java-version: 11
                test: 'bar'
              """
          )
        );
    }

    @Test
    void commentLastPropertyWithIndent() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("with.java-version", "Some comments", null)),
          yaml(
            """
              with:
                java-cache: 'maven'
                java-version: 11
              """,
            """
              with:
                java-cache: 'maven'
                # Some comments
                # java-version: 11
              """
          )
        );
    }

    @Test
    void commentLastPropertyOfFirstDocument() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("with.java-version", "Some comments", null)),
          yaml(
            """
              with:
                java-cache: 'maven'
                java-version: 11
              ---
              """,
            """
              with:
                java-cache: 'maven'
                # Some comments
                # java-version: 11
              ---
              """
          )
        );
    }

    @Test
    void commentLastProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("test", "Some comments", null)),
          yaml(
            """
              test: foo
              """,
            """
              # Some comments
              # test: foo
              """
          )
        );
    }

    @Test
    void commentSinglePropertyKeepProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("with.java-version", "Some comments", false)),
          yaml(
            """
              with:
                java-cache: 'maven'
                java-version: 11
                test: 'bar'
              """,
            """
              with:
                java-cache: 'maven'
                # Some comments
                java-version: 11
                test: 'bar'
              """
          )
        );
    }

    @Test
    void commentLastPropertyWithIndentKeepProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("with.java-version", "Some comments", false)),
          yaml(
            """
              with:
                java-cache: 'maven'
                java-version: 11
              """,
            """
              with:
                java-cache: 'maven'
                # Some comments
                java-version: 11
              """
          )
        );
    }

    @Test
    void commentLastPropertyOfFirstDocumentKeepProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("with.java-version", "Some comments", false)),
          yaml(
            """
              with:
                java-cache: 'maven'
                java-version: 11
              ---
              """,
            """
              with:
                java-cache: 'maven'
                # Some comments
                java-version: 11
              ---
              """
          )
        );
    }

    @Test
    void commentLastPropertyKeepProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("test", "Some comments", false)),
          yaml(
            """
              test: foo
              """,
            """
              # Some comments
              test: foo
              """
          )
        );
    }

    @Test
    void commentOutParentsLeftEmpty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.store.type", "Some comments", null)),
          yaml(
            """
              app:
                cache:
                  store:
                    type: redis
                server:
                  port: 8080
              """,
            """
              app:
                # Some comments
                # cache:
                #   store:
                #     type: redis
                server:
                  port: 8080
              """
          )
        );
    }

    @Test
    void commentOutRootLeftEmpty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.store.type", "Some comments", null)),
          yaml(
            """
              server:
                port: 8080

              app:
                cache:
                  store:
                    type: redis

              management:
                enabled: true
              """,
            """
              server:
                port: 8080

              # Some comments
              # app:
              #   cache:
              #     store:
              #       type: redis

              management:
                enabled: true
              """
          )
        );
    }

    @Test
    void keepParentsWithOtherEntries() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.store.type", "Some comments", null)),
          yaml(
            """
              app:
                cache:
                  ttl: 10
                  store:
                    type: redis
                  size: 100
              """,
            """
              app:
                cache:
                  ttl: 10
                  # Some comments
                  # store:
                  #   type: redis
                  size: 100
              """
          )
        );
    }

    @Test
    void keepPropertyKeepsParents() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.type", "Some comments", false)),
          yaml(
            """
              app:
                cache:
                  type: redis
              """,
            """
              app:
                cache:
                  # Some comments
                  type: redis
              """
          )
        );
    }

    @Test
    void commentOutFirstRootLeftEmpty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.type", "Some comments", null)),
          yaml(
            """
              app:
                cache:
                  type: redis
              server:
                port: 8080
              """,
            """
              # Some comments
              # app:
              #   cache:
              #     type: redis
              server:
                port: 8080
              """
          )
        );
    }

    @Test
    void indentCommentLikeLastPropertyOfMapping() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.type", "Some comments", null)),
          yaml(
            """
              app:
                cache:
                  ttl: 10
                  type: redis
              server:
                port: 8080
              """,
            """
              app:
                cache:
                  ttl: 10
                  # Some comments
                  # type: redis
              server:
                port: 8080
              """
          )
        );
    }

    @Test
    void keepCommentsAboveProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.type", "Some comments", null)),
          yaml(
            """
              app:
                cache:
                  ttl: 10

                  # Redis because the cache is shared
                  # between instances
                  type: redis
                  size: 100
              """,
            """
              app:
                cache:
                  ttl: 10

                  # Redis because the cache is shared
                  # between instances
                  # Some comments
                  # type: redis
                  size: 100
              """
          )
        );
    }

    @Test
    void keepCommentsAboveEmptiedRoot() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.type", "Some comments", null)),
          yaml(
            """
              server:
                port: 8080

              # Redis because the cache is shared
              app:
                cache:
                  type: redis
              """,
            """
              server:
                port: 8080

              # Redis because the cache is shared
              # Some comments
              # app:
              #   cache:
              #     type: redis
              """
          )
        );
    }

    @Test
    void keepCommentsAboveFirstRoot() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.type", "Some comments", null)),
          yaml(
            """
              # Redis because the cache is shared
              app:
                cache:
                  type: redis
              server:
                port: 8080
              """,
            """
              # Redis because the cache is shared
              # Some comments
              # app:
              #   cache:
              #     type: redis
              server:
                port: 8080
              """
          )
        );
    }

    @Test
    void keepCommentsAboveNextProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.type", "Some comments", null)),
          yaml(
            """
              app:
                cache:
                  type: redis
                  # Entries live for ten minutes
                  ttl: 10
              """,
            """
              app:
                cache:
                  # Some comments
                  # type: redis
                  # Entries live for ten minutes
                  ttl: 10
              """
          )
        );
    }

    @Test
    void keepInlineCommentOfLineBefore() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.type", "Some comments", null)),
          yaml(
            """
              app:
                cache:
                  ttl: 10 # minutes
                  type: redis
                  size: 100
              """,
            """
              app:
                cache:
                  ttl: 10 # minutes
                  # Some comments
                  # type: redis
                  size: 100
              """
          )
        );
    }

    @Test
    void commentOutFirstRootOfSecondDocument() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("app.cache.type", "Some comments", null)),
          yaml(
            """
              server:
                port: 8080
              ---
              # Redis because the cache is shared
              app:
                cache:
                  type: redis
              server:
                port: 9090
              """,
            """
              server:
                port: 8080
              ---
              # Redis because the cache is shared
              # Some comments
              # app:
              #   cache:
              #     type: redis
              server:
                port: 9090
              """
          )
        );
    }

    @Test
    void keepCommentsAfterLastProperty() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("server.shutdown", "Some comments", null)),
          yaml(
            """
              server:
                port: 8080
                shutdown: graceful
              # management:
              #   enabled: true
              """,
            """
              server:
                port: 8080
                # Some comments
                # shutdown: graceful
              # management:
              #   enabled: true
              """
          )
        );
    }

    @Test
    void keepCommentsAfterLastPropertyOfFirstDocument() {
        rewriteRun(
          spec -> spec.recipe(new CommentOutProperty("server.shutdown", "Some comments", null)),
          yaml(
            """
              server:
                port: 8080
                shutdown: graceful
              # management:
              #   enabled: true
              ---
              server:
                port: 9090
              """,
            """
              server:
                port: 8080
                # Some comments
                # shutdown: graceful
              # management:
              #   enabled: true
              ---
              server:
                port: 9090
              """
          )
        );
    }
}
