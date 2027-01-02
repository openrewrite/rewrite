/*
 * Copyright 2022 the original author or authors.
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.Issue;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.yaml.Assertions.yaml;

class DeletePropertyKeyTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new DeleteProperty("management.metrics.binders.files.enabled", null, null, null));
    }

    @DocumentExample
    @Test
    void singleEntry() {
        rewriteRun(
          yaml("management.metrics.binders.files.enabled: true",
            ""
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1841")
    @Test
    void firstItem() {
        rewriteRun(
          yaml(
            """
              management.metrics.binders.files.enabled: true
              server.port: 8080
              """,
            """
              server.port: 8080
              """
          )
        );
    }

    @Test
    void deleteSequenceItem() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("foo.bar.sequence.propertyA",
            null, null, null)),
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
                      - propertyB: fieldB
                    scalar: value
              """
          )
        );
    }

    @Test
    void deleteEntireSequence() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("foo.bar.sequence.propertyA",
            null, null, null)),
          yaml(
            """
              foo:
                bar:
                  sequence:
                    - propertyA: fieldA
                  # comments
                  scalar: value
              """,
            """
              foo:
                bar:
                  # comments
                  scalar: value
              """
          )
        );
    }


    @Test
    void deleteFirstItemWithComments() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("foo.bar.sequence",
            null, null, null)),
          yaml(
            """
              foo:
                bar:
                  sequence:
                    - name: name
                    - propertyA: fieldA
                    - propertyB: fieldB
                  # Some comments
                  scalar: value
              """,
            """
              foo:
                bar:
                  # Some comments
                  scalar: value
              """
          )
        );
    }

    @Test
    void lastItem() {
        rewriteRun(
          yaml(
            """
              server.port: 8080
              management.metrics.binders.files.enabled: true
              """,
            """
              server.port: 8080
              """
          )
        );
    }

    @Test
    void middleItem() {
        rewriteRun(
          yaml(
            """
              app.name: foo
              management.metrics.binders.files.enabled: true
              server.port: 8080
              """,
            """
              app.name: foo
              server.port: 8080
              """
          )
        );
    }

    @Test
    void downDeeper() {
        rewriteRun(
          yaml(
            """
              management.metrics:
                enabled: true
                binders.files.enabled: true
              server.port: 8080
              """,
            """
              management.metrics:
                enabled: true
              server.port: 8080
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2273")
    @SuppressWarnings("YAMLUnusedAnchor")
    @Test
    void aliasAnchorPairs() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("bar.yo", null, null, null)),
          yaml(
            """
              bar:
                &abc yo: friend
              baz:
                *abc: friendly
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9511")
    @Test
    void aliasOfBlockMappingAnchor() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("job.b", null, null, null)),
          yaml(
            """
              base: &base
                a: 1
              job:
                <<: *base
                b: 2
              """
          )
        );
    }

    @SuppressWarnings("YAMLUnusedAnchor")
    @Test
    void anchorWithoutAlias() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("job.b", null, null, null)),
          yaml(
            """
              base: &base
                a: 1
              job:
                b: 2
                c: 3
              """,
            """
              base: &base
                a: 1
              job:
                c: 3
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1168")
    @ParameterizedTest
    @ValueSource(strings = {
      "acme.my-project.person.first-name",
      "acme.myProject.person.firstName",
      "acme.my_project.person.first_name"
    })
    void relaxedBinding(String propertyKey) {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty(propertyKey, false, true, null)),
          yaml("acme.my-project.person.first-name: example",
            ""
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1168")
    @Test
    void exactMatch() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("acme.my-project.person.first-name", false, false, null)),
          yaml(
            """
              acme.myProject.person.firstName: example
              acme.my_project.person.first_name: example
              acme.my-project.person.first-name: example
              """,
            """
              acme.myProject.person.firstName: example
              acme.my_project.person.first_name: example
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1769")
    @Test
    void preservesOriginalIndentStructureOfExistingHierarchy() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("my.old.key", false, null, null)),
          yaml(
            """
                my:
                  old:
                    key:
                      color: blue
                      style: retro
                  other:
                    key: qwe
              """,
            """
                my:
                  other:
                    key: qwe
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4204")
    @Test
    void preserveEmptySequencesWithOtherKeys() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("my.key", false, null, null)),
          yaml(
            """
              my.key: qwe
              seq: []
              """,
            """
              seq: []
              """
          )
        );
    }

    @Test
    void globPatternSingleWildcard() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("management.metrics.binders.*.enabled", null, null, null)),
          yaml(
            """
              management.metrics.binders.files.enabled: true
              management.metrics.binders.jvm.enabled: true
              management.metrics.export.enabled: true
              """,
            """
              management.metrics.export.enabled: true
              """
          )
        );
    }

    @Test
    void globPatternSingleWildcardAtEnd() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("management.metrics.binders.files.*", null, null, null)),
          yaml(
            """
              management:
                metrics:
                  binders:
                    files:
                      enabled: true
                      disabled: false
              xyz.export.enabled: true
              """,
            """
              xyz.export.enabled: true
              """
          )
        );
    }

    @Test
    void globPatternDoubleWildcard() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("management.**.enabled", null, null, null)),
          yaml(
            """
              management.metrics.binders.files.enabled: true
              management.metrics.enabled: true
              management.health.enabled: false
              server.port: 8080
              """,
            """
              server.port: 8080
              """
          )
        );
    }

    @Test
    void globPatternNestedYaml() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("spring.datasource.*.password", null, null, null)),
          yaml(
            """
              spring:
                datasource:
                  primary:
                    url: jdbc:mysql://localhost/db1
                    password: secret1
                  secondary:
                    url: jdbc:mysql://localhost/db2
                    password: secret2
              """,
            """
              spring:
                datasource:
                  primary:
                    url: jdbc:mysql://localhost/db1
                  secondary:
                    url: jdbc:mysql://localhost/db2
              """
          )
        );
    }

    @Test
    void globPatternWithRelaxedBinding() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("acme.my-project.*.first-name", null, true, null)),
          yaml(
            """
              acme:
                my-project:
                  person:
                    first-name: John
                    last-name: Doe
                  employee:
                    firstName: Jane
                    lastName: Smith
              """,
            """
              acme:
                my-project:
                  person:
                    last-name: Doe
                  employee:
                    lastName: Smith
              """
          )
        );
    }

    @Test
    void globPatternWithExactMatch() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("acme.*.first-name", null, false, null)),
          yaml(
            """
              acme:
                person:
                  first-name: John
                  firstName: Jane
              """,
            """
              acme:
                person:
                  firstName: Jane
              """
          )
        );
    }

    @Test
    void globPatternWithFoldedBlockScalarDeleteLeading() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("acme.my-project.*.first-name", null, null, null)),
          yaml(
            """
              acme:
                my-project:
                  person:
                    first-name: John
                    last-name: >-
                      Doe
                  employee:
                    firstName: Jane
                    lastName: Smith
              """,
            """
              acme:
                my-project:
                  person:
                    last-name: >-
                      Doe
                  employee:
                    lastName: Smith
              """
          )
        );
    }

    @Test
    void globPatternWithFoldedBlockScalarDeleteLeadingScalar() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("acme.my-project.*.first-name", null, null, null)),
          yaml(
            """
              acme:
                my-project:
                  person:
                    first-name: >-
                      John
                    last-name: Doe
                  employee:
                    firstName: Jane
                    lastName: Smith
              """,
            """
              acme:
                my-project:
                  person:
                    last-name: Doe
                  employee:
                    lastName: Smith
              """
          )
        );
    }

    @Test
    void globPatternWithFoldedBlockScalarDeleteTrailing() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("acme.my-project.*.last-name", null, null, null)),
          yaml(
            """
              acme:
                my-project:
                  person:
                    first-name: John
                    last-name: >-
                      Doe
                  employee:
                    firstName: Jane
                    lastName: Smith
              """,
            """
              acme:
                my-project:
                  person:
                    first-name: John
                  employee:
                    firstName: Jane
              """
          )
        );
    }

    @Test
    void globPatternWithFoldedBlockScalarInSequence() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("acme.items.last-name", null, null, null)),
          yaml(
            """
              acme:
                items:
                  - first-name: John
                    last-name: >-
                      Doe
                  - first-name: Jane
                    last-name: Smith
              """,
            """
              acme:
                items:
                  - first-name: John
                  - first-name: Jane
              """
          )
        );
    }

    @Test
    void globPatternWithFoldedBlockScalarHigherParent() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("acme.my-project.*.last-name", null, null, null)),
          yaml(
            """
              acme:
                my-project:
                  person:
                    first-name: John
                    last-name: >-
                      Doe
                other:
                  key: value
              """,
            """
              acme:
                my-project:
                  person:
                    first-name: John
                other:
                  key: value
              """
          )
        );
    }

    @Test
    void doesNotDeletePreExistingEmptyMappings() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("spring.some.property", null, null, null)),
          yaml(
            """
              name: CI workflow
              on:
                push:
                  branches:
                    - main
                workflow_dispatch: {}

              jobs:
                build:
                  runs-on: ubuntu-latest
              """
          )
        );
    }

    @Test
    void deleteSiblingOfEmptyMappingPreservesEmptyMapping() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("on.push", null, null, null)),
          yaml(
            """
              name: CI workflow
              on:
                push:
                  branches:
                    - main
                  paths:
                    - 'src/**'
                workflow_dispatch: {}
              """,
            """
              name: CI workflow
              on:
                workflow_dispatch: {}
              """
          )
        );
    }

    @Test
    void deletesEmptyMappingThatBecameEmptyFromDeletion() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("parent.child", null, null, null)),
          yaml(
            """
              parent:
                child: value
              other: keep
              """,
            """
              other: keep
              """
          )
        );
    }

    @Test
    void cascadingDeleteOfDeeplyNestedProperty() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("a.b.c.d", null, null, null)),
          yaml(
            """
              a:
                b:
                  c:
                    d: value
              other: keep
              """,
            """
              other: keep
              """
          )
        );
    }

    @Test
    void cascadingDeletePreservesEmptyMappingSiblingDeeplyNested() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("a.b.c.d", null, null, null)),
          yaml(
            """
              a:
                b:
                  c:
                    d: value
                  empty: {}
              other: keep
              """,
            """
              a:
                b:
                  empty: {}
              other: keep
              """
          )
        );
    }

    @Test
    void deleteLastEntryPreservesInlineCommentOnPreviousEntry() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("root.delete-me", null, null, null)),
          yaml(
            """
              root:
                keep: yes # inline comment
                delete-me: val
              """,
            """
              root:
                keep: yes # inline comment
              """
          )
        );
    }

    @Test
    void deleteEntryAfterFoldedBlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("doomed", null, null, null)),
          yaml(
            """
              keep: >-
                line one
                line two
              doomed: value
              after: tail
              """,
            """
              keep: >-
                line one
                line two
              after: tail
              """
          )
        );
    }

    @Test
    void deleteEntryAfterLiteralKeepBlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("doomed", null, null, null)),
          yaml(
            """
              keep: |+
                line one
                line two

              doomed: value
              after: tail
              """,
            """
              keep: |+
                line one
                line two

              after: tail
              """
          )
        );
    }

    @Test
    void deleteEntryBeforeBlockScalarIsUnchanged() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("doomed", null, null, null)),
          yaml(
            """
              doomed: value
              keep: >-
                line one
                line two
              after: tail
              """,
            """
              keep: >-
                line one
                line two
              after: tail
              """
          )
        );
    }

    @Test
    void deleteEntryAfterCrlfBlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("doomed", null, null, null)),
          yaml(
            "keep: >-\r\n" +
            "  line one\r\n" +
            "  line two\r\n" +
            "doomed: value\r\n" +
            "after: tail\r\n",
            "keep: >-\r\n" +
            "  line one\r\n" +
            "  line two\r\n" +
            "after: tail\r\n"
          )
        );
    }

    @Test
    void deletesTheCommentOfTheLastEntry() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("c", null, null, null)),
          yaml(
            """
              a: 1 # one
              b: 2 # two
              c: 3 # three
              """,
            """
              a: 1 # one
              b: 2 # two
              """
          )
        );
    }

    @Test
    void deletesTheFirstEntryWithItsComment() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("a", null, null, null)),
          yaml(
            """
              a: 1 # one
              b: 2 # two
              """,
            """
              b: 2 # two
              """
          )
        );
    }

    @Test
    void deletesTheCommentOfANestedLastEntry() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("a.y", null, null, null)),
          yaml(
            """
              a:
                x: 1 # keep
                y: 2 # drop
              b: 3
              """,
            """
              a:
                x: 1 # keep
              b: 3
              """
          )
        );
    }

    @Test
    void deletesTheCommentOfADeeplyNestedLastEntry() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("jobs.test.strategy.matrix.os", null, null, null)),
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
                lint:
                  runs-on: ubuntu-latest
              """
          )
        );
    }

    @Test
    void keepsTheCommentOfTheItemBeforeADeletedLastItem() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("a.c", null, null, null)),
          yaml(
            """
              a:
                - b: 1 # one
                - c: 2 # two
              d: 3
              """,
            """
              a:
                - b: 1 # one
              d: 3
              """
          )
        );
    }

    @Test
    void deletesABlockScalarThatEndsTheMapping() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("a.x", null, null, null)),
          yaml(
            """
              a:
                w: 1 # w
                x: |
                  t
              b: 1
              """,
            """
              a:
                w: 1 # w
              b: 1
              """
          )
        );
    }

    @Test
    void emptiesANestedMappingThatEndsWithABlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("a.y.*", null, null, null)),
          yaml(
            """
              a:
                x: 1 # x
                y:
                  p: 1
                  q: |
                    t
              b: 1
              """,
            """
              a:
                x: 1 # x
              b: 1
              """
          )
        );
    }

    @Test
    void deletesTheOnlyPropertyOfAConditionalBlockWithTheBlock() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("spec.backend.serviceName", null, null, null)),
          yaml(
            """
              spec:
                rules: []
                {{- if .Values.defaultBackend }}
                backend:
                  serviceName: {{ .Values.svc }}
                {{- end }}
              status: ok
              """,
            """
              spec:
                rules: []
              status: ok
              """
          )
        );
    }

    @Test
    void keepsTheEndOfAConditionalBlockBeforeADeletedProperty() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("spec.extra", null, null, null)),
          yaml(
            """
              spec:
                rules: []
                {{- if .Values.defaultBackend }}
                backend:
                  serviceName: {{ .Values.svc }}
                {{- end }}
                extra: 1
              status: ok
              """,
            """
              spec:
                rules: []
                {{- if .Values.defaultBackend }}
                backend:
                  serviceName: {{ .Values.svc }}
                {{- end }}
              status: ok
              """
          )
        );
    }

    @Test
    void deletesAConditionalFirstProperty() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("spec.a", null, null, null)),
          yaml(
            """
              spec:
                {{- if .Values.x }}
                a: 1
                {{- end }}
                {{- if .Values.y }}
                b: 2
                {{- end }}
              """,
            """
              spec:
                {{- if .Values.y }}
                b: 2
                {{- end }}
              """
          )
        );
    }

    @Test
    void keepsTheEnclosingBlockOfADeletedLastProperty() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("spec.backend", null, null, null)),
          yaml(
            """
              {{- if .Values.enabled }}
              spec:
                items:
                  {{- range .Values.items }}
                  - {{ . }}
                  {{- end }}
                backend:
                  serviceName: x
              {{- end }}
              """,
            """
              {{- if .Values.enabled }}
              spec:
                items:
                  {{- range .Values.items }}
                  - {{ . }}
                  {{- end }}
              {{- end }}
              """
          )
        );
    }

    @Test
    void keepsTheEndOfABlockAfterADeletedBlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("data.mid", null, null, null)),
          yaml(
            """
              data:
                {{- if .Values.s }}
                first: 0
                mid: |
                  echo mid
                {{- end }}
                other: 1
              """,
            """
              data:
                {{- if .Values.s }}
                first: 0
                {{- end }}
                other: 1
              """
          )
        );
    }

    @Test
    void keepsCrlfWhenMovingABlockAfterADeletedBlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("data.mid", null, null, null)),
          yaml(
            "data:\r\n" +
            "  first: 0\r\n" +
            "  {{- if .Values.s }}\r\n" +
            "  mid: |\r\n" +
            "    echo mid\r\n" +
            "  {{- if .Values.t }}\r\n" +
            "  other: 1\r\n" +
            "  {{- end }}\r\n" +
            "  {{- end }}\r\n",
            "data:\r\n" +
            "  first: 0\r\n" +
            "  {{- if .Values.s }}\r\n" +
            "  {{- if .Values.t }}\r\n" +
            "  other: 1\r\n" +
            "  {{- end }}\r\n" +
            "  {{- end }}\r\n"
          )
        );
    }

    @Test
    void deletesTheFirstEntryOfAFlowMapping() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("a.x", null, null, null)),
          yaml(
            """
              a: { x: 1, y: 2 }
              """,
            """
              a: { y: 2 }
              """
          )
        );
    }

    @Test
    void deletesAMiddleEntryOfAFlowMapping() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("a.y", null, null, null)),
          yaml(
            """
              a: { x: 1, y: 2, z: 3 }
              """,
            """
              a: { x: 1, z: 3 }
              """
          )
        );
    }

    @Test
    void deletesTheCommentsAboveADeletedFirstNestedEntry() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("p.x", null, null, null)),
          yaml(
            """
              p:
                # about x
                x: 1
                y: 2
              """,
            """
              p:
                y: 2
              """
          )
        );
    }

    @Test
    void keepsTheCommentOfTheKeyLineWhenTheFirstNestedEntryGoes() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("p.x", null, null, null)),
          yaml(
            """
              p: # about p
                # about x
                x: 1
                y: 2
              """,
            """
              p: # about p
                y: 2
              """
          )
        );
    }

    @Test
    void keepsTheCommentsThatStartTheFile() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("a", null, null, null)),
          yaml(
            """
              # header

              a: 1
              b: 2
              """,
            """
              # header

              b: 2
              """
          )
        );
    }

    @Test
    void deletesAConditionalSequenceLeftEmptyWithItsBlock() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("list.name", null, null, null)),
          yaml(
            """
              keep: 1
              list:
                {{- if .Values.x }}
                - name: a
                {{- end }}
              other: 1
              """,
            """
              keep: 1
              other: 1
              """
          )
        );
    }

    @Test
    void keepsTheKeyLineCommentWhenTheFirstPropertyOfABlockIsDeleted() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("parent.a", null, null, null)),
          yaml(
            """
              parent: # key comment
                {{- if .Values.x }}
                a: 1
                b: 2
                {{- end }}
              """,
            """
              parent: # key comment
                {{- if .Values.x }}
                b: 2
                {{- end }}
              """
          )
        );
    }

    @Test
    void deletesAConditionalKeyWhoseValueEndsTheBlock() {
        rewriteRun(
          spec -> spec.recipe(new DeleteProperty("b", null, null, null)),
          yaml(
            """
              a: 1
              {{- if .Values.b }}
              b: {{ .Values.b }}{{- end }}
              c: 3
              """,
            """
              a: 1
              c: 3
              """
          )
        );
    }
}
