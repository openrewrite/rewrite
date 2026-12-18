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
import org.openrewrite.ExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.yaml.tree.Yaml;

import java.util.List;

import static org.openrewrite.test.RewriteTest.toRecipe;
import static org.openrewrite.yaml.Assertions.yaml;

class AppendToSequenceTest implements RewriteTest {

    @DocumentExample
    @Test
    void appendToSequenceHasDashTrue() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.fruit",
              "strawberry",
              null,
              null
            )),
          yaml(
            """
              things:
                fruit:
                  - apple
                  - blueberry
              """,
            """
              things:
                fruit:
                  - apple
                  - blueberry
                  - strawberry
              """
          )
        );
    }

    @Test
    void appendToSequenceOfSingleQuotedValuesHasDashTrue() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.fruit",
              "strawberry",
              List.of("apple", "blueberry"),
              true
            )),
          yaml(
            """
              things:
                fruit:
                  - 'apple'
                  - 'blueberry'
              """,
            """
              things:
                fruit:
                  - 'apple'
                  - 'blueberry'
                  - 'strawberry'
              """
          )
        );
    }

    @Test
    void appendToSequenceWhenExistingSequenceValuesMatchInExactOrder() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.fruit",
              "strawberry",
              List.of("apple", "blueberry"),
              false
            )),
          yaml(
            """
              things:
                fruit:
                  - apple
                  - blueberry
              """,
            """
              things:
                fruit:
                  - apple
                  - blueberry
                  - strawberry
              """
          )
        );
    }

    @Test
    void appendToSequenceWhenExistingSequenceValuesMatchInAnyOrder() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.fruit",
              "strawberry",
              List.of("blueberry", "apple"),
              true
            )),
          yaml(
            """
              things:
                fruit:
                  - apple
                  - blueberry
              """,
            """
              things:
                fruit:
                  - apple
                  - blueberry
                  - strawberry
              """
          )
        );
    }

    @Test
    void doNotAppendToSequenceWhenExistingSequenceValuesDoNotMatch() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.fruit",
              "strawberry",
              List.of("zzz"),
              false
            )),
          yaml(
            """
              things:
                fruit:
                  - apple
                  - blueberry
              """
          )
        );
    }

    @Test
    void appendToSequenceOfNameValuePair() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.fruit",
              "name: strawberry",
              null,
              null
            )),
          yaml(
            """
              things:
                fruit:
                  - name: apple
                  - name: blueberry
                animals:
                  - cat
                  - dog
              """,
            """
              things:
                fruit:
                  - name: apple
                  - name: blueberry
                  - name: strawberry
                animals:
                  - cat
                  - dog
              """
          )
        );
    }

    @Test
    void appendMultiLineYamlMapping() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.items",
              "name: new-item\nversion: 1.0",
              null,
              null
            )),
          yaml(
            """
              things:
                items:
                  - name: existing
                    version: 0.1
              """,
            """
              things:
                items:
                  - name: existing
                    version: 0.1
                  - name: new-item
                    version: 1.0
              """
          )
        );
    }

    @Test
    void appendMultiLineYamlMappingWithIndentation() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.items",
              "item:\n  name: new-item",
              null,
              null
            )),
          yaml(
            """
              things:
                items:
                  - item:
                      name: existing
              """,
            """
              things:
                items:
                  - item:
                      name: existing
                  - item:
                      name: new-item
              """
          )
        );
    }

    @Test
    void appendToSequenceOfNameValuePairMatchExistingValuesInAnyOrder() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.fruit",
              "name: strawberry",
              List.of("name: blueberry", "name: apple"),
              true
            )),
          yaml(
            """
              things:
                fruit:
                  - name: apple
                  - name: blueberry
                animals:
                  - cat
                  - dog
              """,
            """
              things:
                fruit:
                  - name: apple
                  - name: blueberry
                  - name: strawberry
                animals:
                  - cat
                  - dog
              """
          )
        );
    }

    @Test
    void appendToSequenceOfLiteralsHasDashFalse() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.fruit",
              "strawberry",
              null,
              null
            )),
          yaml(
            """
              things:
                fruit: [apple, blueberry]
                animals:
                  - cat
                  - dog
              """,
            """
              things:
                fruit: [apple, blueberry, strawberry]
                animals:
                  - cat
                  - dog
              """
          )
        );
    }

    @Test
    void appendToSequenceOfSingleQuotedValuesHasDashFalse() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.fruit",
              "strawberry",
              null,
              null
            )),
          yaml(
            """
              things:
                fruit: ['apple', 'blueberry']
                animals:
                  - cat
                  - dog
              """,
            """
              things:
                fruit: ['apple', 'blueberry', 'strawberry']
                animals:
                  - cat
                  - dog
              """
          )
        );
    }

    @Test
    void appendToSequenceOfDoubleQuotedValuesHasDashFalse() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.fruit",
              "strawberry",
              null,
              null
            )),
          yaml(
            """
              things:
                fruit: ["apple", "blueberry"]
                animals:
                  - cat
                  - dog
              """,
            """
              things:
                fruit: ["apple", "blueberry", "strawberry"]
                animals:
                  - cat
                  - dog
              """
          )
        );
    }

    @Test
    void appendToEmptySequence() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.things.fruit",
              "strawberry",
              null,
              null
            )),
          yaml(
            """
              things:
                fruit: []
              """,
            """
              things:
                fruit: [strawberry]
              """
          )
        );
    }

    @Test
    void modifyRegionList() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.prod.regions",
              "name: us-foo-2",
              List.of("name: us-foo-1", "name: us-bar-1"),
              true
            )),
          yaml(
            """
              prod:
                regions:
                  - name: us-bar-1
                  - name: us-foo-1
                other:
                  - name: outerspace-1
              """,
            """
              prod:
                regions:
                  - name: us-bar-1
                  - name: us-foo-1
                  - name: us-foo-2
                other:
                  - name: outerspace-1
              """
          )
        );
    }

    @Test
    void doesNotModifyRegionListBecauseValueIsAlreadyPresent() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              "$.prod.regions",
              "name: us-foo-2",
              List.of("name: us-foo-1", "name: us-bar-1"),
              true
            )),
          yaml(
            """
              prod:
                regions:
                  - name: us-bar-1
                  - name: us-foo-1
                  - name: us-foo-2
                other:
                  - name: outerspace-1
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3215")
    @Test
    void appendTwice() {
        rewriteRun(
          spec -> spec.recipeFromYaml("""
            type: specs.openrewrite.org/v1beta/recipe
            name: "com.demo.migration-not-working"
            displayName: "this recipe only add first entry"
            description: "blabla."
            recipeList:
              - org.openrewrite.yaml.AppendToSequence:
                  sequencePath: $.envs
                  value: "name: \\"env-var-2\\"\\n    value: \\"value-2\\""
              - org.openrewrite.yaml.AppendToSequence:
                  sequencePath: $.envs
                  value: "name: \\"env-var-3\\"\\n    value: \\"value-3\\""
            """, "com.demo.migration-not-working"),
          yaml(
            """
              name_squad: "squad1"
              azure_keyvault: "yupiyouh2"
              replicas_plan:
                min_replicas: 1
                max_replicas: 2
              envs:
                - name: "env-var-1"
                  value: "value-1"
              other_attribute: "yesyupiyou"
              """,
            """
              name_squad: "squad1"
              azure_keyvault: "yupiyouh2"
              replicas_plan:
                min_replicas: 1
                max_replicas: 2
              envs:
                - name: "env-var-1"
                  value: "value-1"
                - name: "env-var-2"
                  value: "value-2"
                - name: "env-var-3"
                  value: "value-3"
              other_attribute: "yesyupiyou"
              """,
            sourceSpec -> sourceSpec.path("devops/deploy/dev-vars.yaml")));
    }

    @Test
    void appendWithJsonPathThatFiltersSequenceByAttributeValue() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              //language=jsonpath
              "$..[?(@.name == 'quick')].build",
              "name: command 3",
              null,
              null
            )),
          yaml(
            """
              build_types:
              - build_type:
                  name: quick
                  build:
                    - name: command 1
                    - name: command 2
              - build_type:
                  name: release
                  build:
                    - name: command 4
                    - name: command 5
              """,
            """
              build_types:
              - build_type:
                  name: quick
                  build:
                    - name: command 1
                    - name: command 2
                    - name: command 3
              - build_type:
                  name: release
                  build:
                    - name: command 4
                    - name: command 5
              """
          )
        );
    }

    @Test
    void appendWithIndexedJsonPathThatFiltersSequenceByAttributeValue() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              //language=jsonpath
              "$.build_types.build_type[?(@.name == 'quick')][1].build",
              "name: command 6",
              null,
              null
            )),
          yaml(
            """
              build_types:
              - build_type:
                  name: quick
                  build:
                    - name: command 1
                    - name: command 2
              - build_type:
                  name: release
                  build:
                    - name: command 3
                    - name: command 4
              - build_type:
                  name: quick
                  build:
                    - name: command 5
              """,
            """
              build_types:
              - build_type:
                  name: quick
                  build:
                    - name: command 1
                    - name: command 2
              - build_type:
                  name: release
                  build:
                    - name: command 3
                    - name: command 4
              - build_type:
                  name: quick
                  build:
                    - name: command 5
                    - name: command 6
              """
          )
        );
    }

    @Test
    void appendWithWildcardedJsonPathThatFiltersSequenceByAttributeValue() {
        rewriteRun(
          spec -> spec
            .recipe(new AppendToSequence(
              //language=jsonpath
              "$.build_types.build_type[?(@.name == 'quick')].build[*]",
              "name: all commands",
              null,
              null
            )),
          yaml(
            """
              build_types:
              - build_type:
                  name: quick
                  build:
                    - name: command 1
                    - name: command 2
              - build_type:
                  name: release
                  build:
                    - name: command 3
                    - name: command 4
              - build_type:
                  name: quick
                  build:
                    - name: command 5
                    - name: command 6
              """,
            """
              build_types:
              - build_type:
                  name: quick
                  build:
                    - name: command 1
                    - name: command 2
                    - name: all commands
              - build_type:
                  name: release
                  build:
                    - name: command 3
                    - name: command 4
              - build_type:
                  name: quick
                  build:
                    - name: command 5
                    - name: command 6
                    - name: all commands
              """
          )
        );
    }

    @Test
    void appendToFlowSequenceEndingInPair() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.key", "c", null, null)),
          yaml(
            "key: [a: 1, b: 2]",
            "key: [a: 1, b: 2, c]"
          )
        );
    }

    @Test
    void keepsTheCommentOfTheLastItemOnItsLine() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.jobs.test.strategy.matrix.os", "windows-latest", null, null)),
          yaml(
            """
              jobs:
                test:
                  strategy:
                    matrix:
                      node-version: [16, 18]
                      os:
                        - ubuntu-latest # LTS runner
                lint:
                  runs-on: ubuntu-latest
              """,
            """
              jobs:
                test:
                  strategy:
                    matrix:
                      node-version: [16, 18]
                      os:
                        - ubuntu-latest # LTS runner
                        - windows-latest
                lint:
                  runs-on: ubuntu-latest
              """
          )
        );
    }

    @Test
    void doesNotCopyTheCommentOfTheItemBeforeTheLast() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.a", "z", null, null)),
          yaml(
            """
              a:
                - x # one
                - y # two
              b: 1
              """,
            """
              a:
                - x # one
                - y # two
                - z
              b: 1
              """
          )
        );
    }

    @Test
    void keepsTheCommentOfTheLastItemAtTheEndOfTheFile() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.a", "y", null, null)),
          yaml(
            """
              a:
                - x # one
              """,
            """
              a:
                - x # one
                - y
              """
          )
        );
    }

    @Test
    void appendsAfterABlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.a", "y", null, null)),
          yaml(
            """
              a:
                - |
                  t
              b: 1
              """,
            """
              a:
                - |
                  t
                - y
              b: 1
              """
          )
        );
    }

    @Test
    void appendsOnANewLineWhenTheItemBeforeTheLastEndsWithABlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.a", "z", null, null)),
          yaml(
            """
              a:
                - |
                  t
                - y
              b: 1
              """,
            """
              a:
                - |
                  t
                - y
                - z
              b: 1
              """
          )
        );
    }

    @Test
    void appendsOnANewLineAfterCommentLinesBelowABlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.a", "z", null, null)),
          yaml(
            """
              a:
                - |
                  t
                # about y
                - y
              b: 1
              """,
            """
              a:
                - |
                  t
                # about y
                - y
                - z
              b: 1
              """
          )
        );
    }

    @Test
    void appendsAMappingOnANewLineWhenAnEarlierItemEndsWithABlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.runs.steps", "name: notice\nshell: bash\nrun: echo hi", null, null)),
          yaml(
            """
              runs:
                steps:
                  - name: a
                    run: |
                      echo a
                  - name: b
                    env:
                      TOKEN: ${{ github.token }}
              """,
            """
              runs:
                steps:
                  - name: a
                    run: |
                      echo a
                  - name: b
                    env:
                      TOKEN: ${{ github.token }}
                  - name: notice
                    shell: bash
                    run: echo hi
              """
          )
        );
    }

    @Test
    void appendsAMappingWithCrlfLineEndings() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.steps", "name: b\nrun: echo b", null, null)),
          yaml(
            "steps:\r\n  - name: a\r\n    run: echo a\r\n",
            "steps:\r\n  - name: a\r\n    run: echo a\r\n  - name: b\r\n    run: echo b\r\n"
          )
        );
    }

    @Test
    void appendsAMappingWithCrlfLineEndingsAfterABlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.steps", "name: b\nrun: echo b", null, null)),
          yaml(
            "steps:\r\n  - name: a\r\n    run: |\r\n      echo a\r\nb: 1\r\n",
            "steps:\r\n  - name: a\r\n    run: |\r\n      echo a\r\n  - name: b\r\n    run: echo b\r\nb: 1\r\n"
          )
        );
    }

    @Test
    void doesNotCopyTheCommentLinesAboveTheLastItem() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.a", "z", null, null)),
          yaml(
            """
              a:
                - x
                # about y
                - y # y
              b: 1
              """,
            """
              a:
                - x
                # about y
                - y # y
                - z
              b: 1
              """
          )
        );
    }

    @Test
    void doesNotDuplicateTheCommentOfTheLastItemWhenVisitingPartOfTheTree() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new YamlIsoVisitor<>() {
              @Override
              public Yaml.Mapping.Entry visitMappingEntry(Yaml.Mapping.Entry entry, ExecutionContext ctx) {
                  if ("a".equals(entry.getKey().getValue())) {
                      return (Yaml.Mapping.Entry) new AppendToSequenceVisitor(new JsonPathMatcher("$.a"), "z", List.of("x", "y"), false)
                        .visitNonNull(entry, ctx, getCursor().getParentOrThrow());
                  }
                  return super.visitMappingEntry(entry, ctx);
              }
          })),
          yaml(
            """
              a:
                - x # one
                - y # two
              b: 1
              """,
            """
              a:
                - x # one
                - y
                - z # two
              b: 1
              """
          )
        );
    }

    @Test
    void doesNotRepeatTheConditionOfTheLastItem() {
        rewriteRun(
          spec -> spec.recipe(new AppendToSequence("$.spec.args", "--d", null, null)),
          yaml(
            """
              spec:
                args:
                  - --a
                  {{- if .Values.b }}
                  - --b
                  {{- end }}
              """,
            """
              spec:
                args:
                  - --a
                  {{- if .Values.b }}
                  - --b
                  - --d
                  {{- end }}
              """
          )
        );
    }
}
