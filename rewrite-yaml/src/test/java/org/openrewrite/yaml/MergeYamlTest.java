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

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.Validated;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.style.GeneralFormatStyle;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.yaml.tree.Yaml;

import java.util.List;
import java.util.stream.Stream;

import static java.util.Collections.emptySet;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.test.RewriteTest.toRecipe;
import static org.openrewrite.yaml.Assertions.yaml;
import static org.openrewrite.yaml.MergeYaml.InsertMode.After;
import static org.openrewrite.yaml.MergeYaml.InsertMode.Before;
import static org.openrewrite.yaml.MergeYaml.InsertMode.Last;

@SuppressWarnings({"KubernetesUnknownResourcesInspection", "KubernetesNonEditableResources"})
class MergeYamlTest implements RewriteTest {

    @Test
    void identicalMappingDoesNotChangeTree() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml("$", "spring:\n  http:\n    client:\n      factory: jdk", false, null, null, null, null, null)),
          yaml(
            """
              spring:
                http:
                  client:
                    factory: jdk # Keep the configured factory
              """
          )
        );
    }

    @Test
    void preserveNestedTrailingCommentBeforeMultipleRootSiblings() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml("$.a.tracing", "export:\n  endpoint: url", false, null, null, null, null, null)),
          yaml(
            """
              a:
                tracing:
                  sampling:
                    probability: 1 # sample all
              z: x # unrelated comment
              last: y
              """,
            """
              a:
                tracing:
                  sampling:
                    probability: 1 # sample all
                  export:
                    endpoint: url
              z: x # unrelated comment
              last: y
              """
          )
        );
    }

    @DocumentExample
    @Test
    void nonExistentBlock() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.spec",
            //language=yaml
            """
              lifecycleRule:
                  - action:
                        type: Delete
                    condition:
                        age: 7
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              apiVersion: storage.cnrm.cloud.google.com/v1beta1
              kind: StorageBucket
              spec:
                  bucketPolicyOnly: true
              """,
            """
              apiVersion: storage.cnrm.cloud.google.com/v1beta1
              kind: StorageBucket
              spec:
                  bucketPolicyOnly: true
                  lifecycleRule:
                      - action:
                            type: Delete
                        condition:
                            age: 7
              """
          )
        );
    }

    @Issue("https://github.com/moderneinc/support-public/issues/5")
    @Test
    void scalarList() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.on",
            //language=yaml
            """
              schedule:
                  - cron: "0 18 * * *"
              """,
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              name: GitHub Actions workflow
              on: [workflow_dispatch]
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1469")
    @Test
    void emptyDocument() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              spring:
                application:
                  name: update
                  description: a description
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            "",
            """
              spring:
                application:
                  name: update
                  description: a description
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/905")
    @Test
    void existingMultipleEntryBlock() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              spring:
                application:
                  name: update
                  description: a description
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              spring:
                application:
                  name: main
              """,
            """
              spring:
                application:
                  name: update
                  description: a description
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1598")
    @Test
    void mergeList() {
        rewriteRun(spec ->
            spec.recipe(new MergeYaml(
              "$",
              //language=yaml
              """
                widget:
                  list:
                    - item 2
                """,
              false,
              null,
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              widget:
                list:
                  - item 1
              """,
            """
              widget:
                list:
                  - item 1
                  - item 2
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1598")
    @Test
    void mergeListAcceptTheirs() {
        rewriteRun(
          spec -> spec.recipe(new
              MergeYaml(
              "$",
              //language=yaml
              """
                widget:
                  list:
                    - item 2
                """,
              true,
              null,
              null,
              null,
              null,
            null
            )
          ),
          yaml(
            """
              widget:
                list:
                  - item 1
              """
          )
        );
    }

    @Test
    void scalar() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.spec",
            //language=yaml
            """
              bucketPolicyOnly: true
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              apiVersion: storage.cnrm.cloud.google.com/v1beta1
              kind: StorageBucket
              spec:
                  bucketPolicyOnly: false
              """,
            """
              apiVersion: storage.cnrm.cloud.google.com/v1beta1
              kind: StorageBucket
              spec:
                  bucketPolicyOnly: true
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/418")
    @Test
    void insertYaml() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.spec",
              //language=yaml
              """
                lifecycleRule:
                    - action:
                          type: Delete
                      condition:
                          age: 7
                """,
              false,
              null,
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              apiVersion: storage.cnrm.cloud.google.com/v1beta1
              kind: StorageBucket
              spec:
                  bucketPolicyOnly: true
              """,
            """
              apiVersion: storage.cnrm.cloud.google.com/v1beta1
              kind: StorageBucket
              spec:
                  bucketPolicyOnly: true
                  lifecycleRule:
                      - action:
                            type: Delete
                        condition:
                            age: 7
              """
          )
        );
    }

    @Test
    void insertAtRoot() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            "spec: 0",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              apiVersion: policy/v1beta1
              kind: PodSecurityPolicy
              """,
            """
              apiVersion: policy/v1beta1
              kind: PodSecurityPolicy
              spec: 0
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5972")
    @Test
    void insertAtRootMultiDocumentYaml() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            "spec: 0",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              apiVersion: policy/v1beta1
              kind: PodSecurityPolicy
              ---
              configuration: prod
              """,
            """
              apiVersion: policy/v1beta1
              kind: PodSecurityPolicy
              spec: 0
              ---
              configuration: prod
              spec: 0
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5972")
    @Test
    void insertAtRootMultiDocumentYamlWithExplicitEnd() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            "spec: 0",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              apiVersion: policy/v1beta1
              kind: PodSecurityPolicy
              configuration: prod
              ...
              """,
            """
              apiVersion: policy/v1beta1
              kind: PodSecurityPolicy
              configuration: prod
              spec: 0
              ...
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5972")
    @Test
    void insertAtRootMultiDocumentYamlWithExplicitStartAndEnd() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            "spec: 0",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              ---
              apiVersion: policy/v1beta1
              kind: PodSecurityPolicy
              configuration: prod
              ...
              """,
            """
              ---
              apiVersion: policy/v1beta1
              kind: PodSecurityPolicy
              configuration: prod
              spec: 0
              ...
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5972")
    @Test
    void insertAtRootMultipleDocumentsYaml() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            "newKey: newValue",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              ---
              doc1: first
              ...
              ---
              doc2: second
              ...

              ---
              doc3: third
              ...
              """,
            """
              ---
              doc1: first
              newKey: newValue
              ...
              ---
              doc2: second
              newKey: newValue
              ...

              ---
              doc3: third
              newKey: newValue
              ...
              """
          )
        );
    }

    @Test
    void insertInSequenceEntries() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.spec.containers",
            "imagePullPolicy: Always",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              kind: Pod
              spec:
                containers:
                  - name: <container name>
              """,
            """
              kind: Pod
              spec:
                containers:
                  - name: <container name>
                    imagePullPolicy: Always
              """
          )
        );
    }

    @Test
    void insertInSequenceEntriesWithWildcard() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.*.containers",
            "imagePullPolicy: Always",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              kind: Pod
              spec:
                containers:
                  - name: <container name>
              """,
            """
              kind: Pod
              spec:
                containers:
                  - name: <container name>
                    imagePullPolicy: Always
              """
          )
        );
    }

    @Test
    void noInsertInSequenceEntriesWithWildcard() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.*.unknown",
            "imagePullPolicy: Always",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              kind: Pod
              spec:
                containers:
                  - name: <container name>
              """
          )
        );
    }

    @Test
    void insertInSequenceEntriesWithDeepSearch() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$..containers",
            "imagePullPolicy: Always",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              kind: Pod
              spec:
                containers:
                  - name: <container name>
              """,
            """
              kind: Pod
              spec:
                containers:
                  - name: <container name>
                    imagePullPolicy: Always
              """
          )
        );
    }

    @Test
    void noInsertInSequenceEntriesWithDeepSearch() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$..unknown",
            "imagePullPolicy: Always",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              kind: Pod
              spec:
                containers:
                  - name: <container name>
              """
          )
        );
    }

    @Test
    void insertInSequenceEntriesMatchingPredicate() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.spec.containers[?(@.name == 'pod-0')]",
            //language=yaml
            "imagePullPolicy: Always",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              kind: Pod
              spec:
                containers:
                  - name: pod-0
                  - name: pod-1
              """,
            """
              kind: Pod
              spec:
                containers:
                  - name: pod-0
                    imagePullPolicy: Always
                  - name: pod-1
              """
          )
        );
    }

    @Test
    void noChangeInSequenceEntriesNotMatchingPredicate() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.spec.containers[?(@.name == 'pod-x')]",
            //language=yaml
            "imagePullPolicy: Always",
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              kind: Pod
              spec:
                containers:
                  - name: pod-0
                  - name: pod-1
              """
          )
        );
    }

    @Test
    void insertBlockInSequenceEntriesWithExistingBlock() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.spec.containers",
            //language=yaml
            """
              securityContext:
                privileged: false
              """,
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              kind: Pod
              spec:
                containers:
                  - name: pod-0
                    securityContext:
                      foo: bar
              """,
            """
              kind: Pod
              spec:
                containers:
                  - name: pod-0
                    securityContext:
                      foo: bar
                      privileged: false
              """
          )
        );
    }

    @Test
    void insertNestedBlockInSequenceEntries() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.spec.containers",
            //language=yaml
            """
              securityContext:
                privileged: false
              """,
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              kind: Pod
              spec:
                containers:
                  - name: pod-0
              """,
            """
              kind: Pod
              spec:
                containers:
                  - name: pod-0
                    securityContext:
                      privileged: false
              """
          )
        );
    }

    @Test
    void mergeMappingEntry() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.steps[?(@.uses == 'actions/setup-java')]",
            //language=yaml
            """
              with:
                cache: 'gradle'
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              steps:
                - uses: actions/checkout
                - uses: actions/setup-java
              """,
            """
              steps:
                - uses: actions/checkout
                - uses: actions/setup-java
                  with:
                    cache: 'gradle'
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1275")
    @Test
    void maintainCorrectSequenceIndent() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              darwin:
                logging:
                  - 1
                  - 2
                finches:
                  species:
                    Geospiza:
                      - Sharp-beaked
                      - Common cactus
                    Camarhynchus:
                      - Woodpecker
                      - Mangrove
              """,
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              com:
                key1: value1
              """,
            """
              com:
                key1: value1
              darwin:
                logging:
                  - 1
                  - 2
                finches:
                  species:
                    Geospiza:
                      - Sharp-beaked
                      - Common cactus
                    Camarhynchus:
                      - Woodpecker
                      - Mangrove
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1292")
    @Test
    void mergeSequenceWithinMap() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              core:
                - map2:
                    value:
                      - 1
                      - 2
              """,
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              noncore:
                key1: value01
              """,
            """
              noncore:
                key1: value01
              core:
                - map2:
                    value:
                      - 1
                      - 2
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1302")
    @Test
    void mergeSequenceMapWithInMap() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              testing:
                mmap4:
                  - mmmap1: v111
                    mmmap2: v222
                  - nnmap1: v111
                    nnmap2: v222
              """,
            true,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              com:
                key1: value1
                key3: value3
              testing:
                core:
                  key1: value01
              """,
            """
              com:
                key1: value1
                key3: value3
              testing:
                core:
                  key1: value01
                mmap4:
                  - mmmap1: v111
                    mmmap2: v222
                  - nnmap1: v111
                    nnmap2: v222
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2157")
    @Test
    void mergeSequenceMapAddAdditionalObject() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.testing",
              //language=yaml
              """
                table:
                  - name: jdk_version
                    value: 18
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              testing:
                table:
                  - name: build_tool
                    row2key2: maven
              """,
            """
              testing:
                table:
                  - name: build_tool
                    row2key2: maven
                  - name: jdk_version
                    value: 18
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2157")
    @Test
    void mergeSequenceMapAddAdditionalDifferentObject() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.testing",
              //language=yaml
              """
                table:
                  - name2: jdk_version
                    value: 18
                """,
              false,
              "name2",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              testing:
                table:
                  - name: build_tool
                    row2key2: maven
              """,
            """
              testing:
                table:
                  - name: build_tool
                    row2key2: maven
                  - name2: jdk_version
                    value: 18
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2157")
    @Test
    void mergeSequenceMapAddObject() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.testing",
              //language=yaml
              """
                table:
                  - name: jdk_version
                    value: 18
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              testing:
                another: value
              """,
            """
              testing:
                another: value
                table:
                  - name: jdk_version
                    value: 18
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2157")
    @Test
    void mergeSequenceMapAddObjectFromRoot() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              testing:
                table:
                  - name: jdk_version
                    value: 18
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              """,
            """
              testing:
                table:
                  - name: jdk_version
                    value: 18
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2157")
    @Test
    void mergeSequenceMapWhenOneIdenticalObjectExistsTheSecondIsAdded() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.testing",
              //language=yaml
              """
                table:
                  - name: jdk_version
                    value: 18
                  - name: build_tool
                    row2key2: maven
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              testing:
                table:
                  - name: jdk_version
                    value: 18
              """,
            """
              testing:
                table:
                  - name: jdk_version
                    value: 18
                  - name: build_tool
                    row2key2: maven
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2157")
    @Test
    void mergeSequenceMapWhenOneDifferentObjectExistsValuesAreChanged() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.testing",
              //language=yaml
              """
                table:
                  - name: jdk_version
                    value: 17
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              testing:
                table:
                  - name: jdk_version
                    value: 18
              """,
            """
              testing:
                table:
                  - name: jdk_version
                    value: 17
              """
          )
        );
    }

    @Test
    void mergeMappingIntoNewMapping() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.testing",
              //language=yaml
              """
                table:
                  - name: jdk_version
                    value: 17
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              foo: bar
              """,
            """
              foo: bar
              testing:
                table:
                  - name: jdk_version
                    value: 17
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2157")
    @Test
    void mergeSequenceMapAddComplexMapping() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.spec",
              //language=yaml
              """
                serviceClaims:
                  - name: db02
                    ref:
                      apiVersion: sql.tanzu.vmware.com/v1
                      kind: Postgres
                      name: customer-profile-database-02
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              spec:
                serviceClaims:
                  - name: db
                    ref:
                      apiVersion: sql.tanzu.vmware.com/v1
                      kind: Postgres
                      name: customer-profile-database
              """,
            """
              spec:
                serviceClaims:
                  - name: db
                    ref:
                      apiVersion: sql.tanzu.vmware.com/v1
                      kind: Postgres
                      name: customer-profile-database
                  - name: db02
                    ref:
                      apiVersion: sql.tanzu.vmware.com/v1
                      kind: Postgres
                      name: customer-profile-database-02
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2157")
    @Test
    void mergeSequenceMapChangeComplexMapping() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.spec",
              //language=yaml
              """
                serviceClaims:
                  - name: db
                    ref:
                      apiVersion: sql.tanzu.vmware.com/v2
                      kind: MySQL
                      name: relation-profile-database
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              spec:
                serviceClaims:
                  - name: db
                    ref:
                      apiVersion: sql.tanzu.vmware.com/v1
                      kind: Postgres
                      name: customer-profile-database
              """,
            """
              spec:
                serviceClaims:
                  - name: db
                    ref:
                      apiVersion: sql.tanzu.vmware.com/v2
                      kind: MySQL
                      name: relation-profile-database
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2218")
    @Test
    void existingEntryBlockWithCommentAtFirstLine() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A:
                B:
                  C:
                    D:
                      4: new desc
                    D2:
                      2: new description
                    D3:
                      2: new text
                      3: more new text
                  E: description
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              A: # Comment untouched
                B:
                  C:
                    D:
                      1: something else
                      2: something else
                      3: old desc
                    D2:
                      1: old description
                    D3:
                      1: old text
              """,
            """
              A: # Comment untouched
                B:
                  C:
                    D:
                      1: something else
                      2: something else
                      3: old desc
                      4: new desc
                    D2:
                      1: old description
                      2: new description
                    D3:
                      1: old text
                      2: new text
                      3: more new text
                  E: description
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2218")
    @Test
    void existingEntryBlockWithCommentAtLastLine() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              spring:
                application:
                  description: a description
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              spring:
                application:
                  name: main # Comment moved from root to previous element
              """,
            """
              spring:
                application:
                  name: main # Comment moved from root to previous element
                  description: a description
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2218")
    @Test
    void existingEntryBlockWithCommentsAllOverThePlace() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A:
                B:
                  C:
                    D:
                      3: new desc
                    D2:
                      4: d
                    D3:
                      2: new description
                    D4:
                      2: new text
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              A: # Comment untouched 1
                B: # Comment untouched 2
                  C: # Comment untouched 3
                    D: # Comment untouched 4
                      1: something else
                      2: old desc # Comment moved from prefix D2 to prefix D->3
                                  # This is also part of prefix D2, but should NOT be moved to D->3
                    D2:
                      1: a
                      # Comment above tag untouched 1
                      2: b                             # Comment with a lot of spaces untouched 5
                      3: c
                    # Comment above tag untouched 2
              # with multilines
                    D3: # Comment untouched 6
                      1: old description                           # Comment with a lot of spaces moved from prefix D4 to prefix D3->2
                    D4: # Comment untouched 7
                      1: old text # Comment moved from end document to prefix D4->2
              """,
            """
              A: # Comment untouched 1
                B: # Comment untouched 2
                  C: # Comment untouched 3
                    D: # Comment untouched 4
                      1: something else
                      2: old desc # Comment moved from prefix D2 to prefix D->3
                      3: new desc
                                  # This is also part of prefix D2, but should NOT be moved to D->3
                    D2:
                      1: a
                      # Comment above tag untouched 1
                      2: b                             # Comment with a lot of spaces untouched 5
                      3: c
                      4: d
                    # Comment above tag untouched 2
              # with multilines
                    D3: # Comment untouched 6
                      1: old description                           # Comment with a lot of spaces moved from prefix D4 to prefix D3->2
                      2: new description
                    D4: # Comment untouched 7
                      1: old text # Comment moved from end document to prefix D4->2
                      2: new text
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2218")
    @Test
    void existingEntryBlockWithCommentNotAtLastLine() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              spring:
                application:
                  description: a description
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              spring:
                application:
                  name: main # Some comment
                  name2: main
              """,
            """
              spring:
                application:
                  name: main # Some comment
                  name2: main
                  description: a description
              """
          )
        );
    }

    @Test
    void existingEntryBlockWithCommentOnNextBlock() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              first:
                new: value
              """,
            null,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              first:
                existing: value
              # Some comment
              second: value
              """,
            """
              first:
                existing: value
                new: value
              # Some comment
              second: value
              """
          )
        );
    }

    @Test
    void mergeScalar() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.name",
              //language=yaml
              """
                sam
                """,
              false,
              null,
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              name: jon
              """,
            """
              name: sam
              """
          )
        );
    }

    @Test
    void insertScalar() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.name",
              //language=yaml
              """
                sam
                """,
              false,
              null,
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              name:
              """,
            """
              name: sam
              """
          )
        );
    }

    @Test
    void addNewEntryToSequence() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml("$.groups",
              // language=yaml
              """
                - name: newName
                  jobs:
                    - newJob
                """,
              false, "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              groups:
                - name: analysis
                  jobs:
                    - analysis
                - name: update
                  jobs:
                    - update
              """,
            """
              groups:
                - name: analysis
                  jobs:
                    - analysis
                - name: update
                  jobs:
                    - update
                - name: newName
                  jobs:
                    - newJob
              """
          )
        );
    }

    @Test
    void addSequenceUnderMissingKey() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml("$.groups",
              // language=yaml
              """
                - name: newName
                  jobs:
                    - newJob
                """,
              false, "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              other: 1
              """,
            """
              other: 1
              groups:
                - name: newName
                  jobs:
                    - newJob
              """
          ),
          yaml(
            "",
            """
              groups:
                - name: newName
                  jobs:
                    - newJob
              """
          )
        );
    }

    @Test
    void addFlowSequenceUnderMissingKey() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml("$.groups", "[a, b]", false, null, null, null, null, null)),
          yaml(
            """
              other: 1
              """,
            """
              other: 1
              groups: [a, b]
              """
          )
        );
    }

    @Test
    // Mimics `org.openrewrite.java.micronaut.UpdateSecurityYamlIfNeeded`
    void mergeEmptyStructureFollowedByCopyValue() {
        rewriteRun(
          spec -> spec.recipes(
              new MergeYaml(
                "$.spec",
                //language=yaml
                """
                  empty:
                    initially:
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              ),
              new CopyValue("$.spec.level1.level2", null, "$.spec.empty.initially", null, null))
            .expectedCyclesThatMakeChanges(2).cycles(2), // MergeYaml blanks `initially` again each cycle and CopyValue refills it
          yaml(
            """
              apiVersion: storage.cnrm.cloud.google.com/v1beta1
              kind: StorageBucket
              spec:
                level1:
                  level2: true
              """,
            """
              apiVersion: storage.cnrm.cloud.google.com/v1beta1
              kind: StorageBucket
              spec:
                level1:
                  level2: true
                empty:
                  initially: true
              """
          )
        );
    }

    @Test
    void comment() {
        rewriteRun(
          spec -> spec.recipe(
            new MergeYaml(
              "$",
              //language=yaml
              """

                  # new stuff
                new-property: value
                """,
              false,
              null,
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              # config
              activate-auto: true
              activate-mep: true
              """,
            """
              # config
              activate-auto: true
              activate-mep: true
              # new stuff
              new-property: value
              """
          )
        );
    }

    @ParameterizedTest
    @MethodSource("insertPropertyOptions")
    void doesNotCopyTrailingCommentOfPrecedingEntryToInsertedEntry(MergeYaml.@Nullable InsertMode insertMode,
                                                                   @Nullable String insertProperty,
                                                                   String after) {
        rewriteRun(
          spec -> spec.recipe(
            new MergeYaml(
              "$.config",
              //language=yaml
              """
                new-property: value
                """,
              false,
              null,
              null,
              insertMode,
              insertProperty,
              null
            )),
          yaml(
            """
              config:
                activate-auto: true
                activate-mep: true # Some comment
              other: x
              """,
            after
          )
        );
    }

    static Stream<Arguments> insertPropertyOptions() {
        return Stream.of(
          arguments(null, null,
            """
              config:
                activate-auto: true
                activate-mep: true # Some comment
                new-property: value
              other: x
              """),
          arguments(Last, null,
            """
              config:
                activate-auto: true
                activate-mep: true # Some comment
                new-property: value
              other: x
              """),
          // Inserted after the commented last entry — also becomes the last entry
          arguments(After, "activate-mep",
            """
              config:
                activate-auto: true
                activate-mep: true # Some comment
                new-property: value
              other: x
              """),
          // Inserted before the commented last entry — comment must remain on `activate-mep`
          arguments(Before, "activate-mep",
            """
              config:
                activate-auto: true
                new-property: value
                activate-mep: true # Some comment
              other: x
              """)
        );
    }

    @Test
    void commentInList() {
        rewriteRun(
          spec -> spec.recipe(
            new MergeYaml(
              "$.groups",
              //language=yaml
              """

                # comment
                - id: 3

                  # foo bar
                  foo: bar
                """,
              false,
              "id",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              groups:
                - id: 1
                - id: 2
              """,
            """
              groups:
                - id: 1
                - id: 2
                # comment
                - id: 3

                  # foo bar
                  foo: bar
              """
          )
        );
    }

    @Test
    // Mimics `org.openrewrite.quarkus.AddQuarkusProperty`
    void addPropertyWitCommentAboveLastLine() {
        rewriteRun(
          spec -> spec.recipe(
            new MergeYaml(
              "$",
              //language=yaml
              """
                quarkus:
                  http:
                    # This property was added
                    root-path: /api
                """,
              true,
              null,
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              quarkus:
                http:
                  port: 9090
              """,
            """
              quarkus:
                http:
                  port: 9090
                  # This property was added
                  root-path: /api
              """
          )
        );
    }

    @Test
    void addLiteralStyleBlockAtRoot() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$",
              // language=yaml
              """
                script: |
                  #!/bin/bash
                  echo "hello"
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              some:
                object:
                  with: An existing value
              """,
            """
              some:
                object:
                  with: An existing value
              script: |
                #!/bin/bash
                echo "hello"
              """
          )
        );
    }

    @Test
    void addLiteralStyleBlockWhichDoesAlreadyExist() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.some.object",
              // language=yaml
              """
                script: |
                  #!/bin/bash
                  echo "hellow"
                something: else
                """,
              false,
              null,
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              some:
                object:
                  with: An existing value
                  script: |
                    #!/bin/bash
                    echo "hello"
              """,
            """
              some:
                object:
                  with: An existing value
                  script: |
                    #!/bin/bash
                    echo "hellow"
                  something: else
              """
          )
        );
    }

    @Test
    void addLiteralStyleBlock() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.some.very",
              // language=yaml
              """
                deep:
                  object:

                    script: | # yaml comment
                       #!/bin/bash
                        echo "hello"
                           echo "hello"
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              some:
                very:
                  deep:
                    object:
                      with: An existing value
              """,
            """
              some:
                very:
                  deep:
                    object:
                      with: An existing value

                      script: | # yaml comment
                         #!/bin/bash
                          echo "hello"
                             echo "hello"
              """
          )
        );
    }

    @Test
    // Mimics `org.openrewrite.github.UpgradeSlackNotificationVersion2Test`
    void upgradeSlackNotificationVersion2() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$..steps[?(@.uses =~ 'slackapi/slack-github-action@v1.*')]",
              // language=yaml
              """
                with:
                  method: chat.postMessage
                  token: ${{ secrets.SLACK_MORTY_BOT_TOKEN }}
                  payload: |
                    channel: "##foo-alerts"
                    text: ":boom: Unable run dependency check on: <${{ steps.get_failed_check_link.outputs.failed-check-link }}|${{ inputs.organization }}/${{ inputs.repository }}>"
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              jobs:
                build:
                  steps:
                    - name: Send notification on error
                      if: failure() && inputs.send-notification
                      uses: slackapi/slack-github-action@v1.27.0
                      with:
                        channel-id: "##foo-alerts"
                        slack-message: ":boom: Unable run dependency check on: <${{ steps.get_failed_check_link.outputs.failed-check-link }}|${{ inputs.organization }}/${{ inputs.repository }}>"
                      env:
                        SLACK_BOT_TOKEN: ${{ secrets.SLACK_MORTY_BOT_TOKEN }}
              """,
            """
              jobs:
                build:
                  steps:
                    - name: Send notification on error
                      if: failure() && inputs.send-notification
                      uses: slackapi/slack-github-action@v1.27.0
                      with:
                        channel-id: "##foo-alerts"
                        slack-message: ":boom: Unable run dependency check on: <${{ steps.get_failed_check_link.outputs.failed-check-link }}|${{ inputs.organization }}/${{ inputs.repository }}>"
                        method: chat.postMessage
                        token: ${{ secrets.SLACK_MORTY_BOT_TOKEN }}
                        payload: |
                          channel: "##foo-alerts"
                          text: ":boom: Unable run dependency check on: <${{ steps.get_failed_check_link.outputs.failed-check-link }}|${{ inputs.organization }}/${{ inputs.repository }}>"
                      env:
                        SLACK_BOT_TOKEN: ${{ secrets.SLACK_MORTY_BOT_TOKEN }}
              """
          )
        );
    }

    @Test
    void addLiteralStyleMinusBlock() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.some.object",
              // language=yaml
              """
                script: |-
                  #!/bin/bash
                  echo "hello"
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              some:
                object:
                  with: An existing value
              """,
            """
              some:
                object:
                  with: An existing value
                  script: |-
                    #!/bin/bash
                    echo "hello"
              """
          )
        );
    }

    @Test
    void addFoldedStyleBlock() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml("$.some.object",
              // language=yaml
              """
                script: >
                  #!/bin/bash
                  echo "hello"
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              some:
                object:
                  with: An existing value
              """,
            """
              some:
                object:
                  with: An existing value
                  script: >
                    #!/bin/bash
                    echo "hello"
              """
          )
        );
    }

    @Test
    void addFoldedStyleMinusBlock() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml("$.some.object",
              // language=yaml
              """
                script: >-
                  #!/bin/bash
                  echo "hello"
                """,
              false,
              "name",
              null,
              null,
              null,
              null
            )),
          yaml(
            """
              some:
                object:
                  with: An existing value
              """,
            """
              some:
                object:
                  with: An existing value
                  script: >-
                    #!/bin/bash
                    echo "hello"
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4958")
    @Test
    void preserveSpacingWhenMergingFlowStyle() {
        rewriteRun(spec -> spec
            .recipe(new MergeYaml(//language=jsonpath
              "$.jobs[?(@.name=='test')].plan[?(@.task=='sonar')]",
              // language=yaml
              "vars: { version: 10.3 }",
              false,
              null,
              null,
              null,
              null,
              null
            )),

          yaml(// language=yaml
            """
              jobs:
              - name: test
                plan:
                - task: sonar
              """,
            // language=yaml
            """
              jobs:
              - name: test
                plan:
                - task: sonar
                  vars: { version: 10.3 }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4958")
    @Test
    void preserveSpacingWhenMergingFlowStyleNested() {
        rewriteRun(spec -> spec
            .recipe(new MergeYaml(//language=jsonpath
              "$.jobs[?(@.name=='test')].plan[?(@.task=='sonar')]",
              // language=yaml
              "vars: { mapping: { version: 10.3 } }",
              false,
              null,
              null,
              null,
              null,
              null
            )),

          yaml(// language=yaml
            """
              jobs:
              - name: test
                plan:
                - task: sonar
              """,
            // language=yaml
            """
              jobs:
              - name: test
                plan:
                - task: sonar
                  vars: { mapping: { version: 10.3 } }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4958")
    @Test
    void preserveSpacingWhenMergingFlowStyleWithNewline() {
        rewriteRun(spec -> spec
            .recipe(new MergeYaml(//language=jsonpath
              "$.jobs[?(@.name=='test')].plan[?(@.task=='sonar')]",
              // language=yaml
              """
                vars: {
                  version: 10.3 }
                """,
              false,
              null,
              null,
              null,
              null,
              null
            )),

          yaml(// language=yaml
            """
              jobs:
              - name: test
                plan:
                - task: sonar
              """,
            // language=yaml
            """
              jobs:
              - name: test
                plan:
                - task: sonar
                  vars: {
                    version: 10.3 }
              """
          )
        );
    }

    @Test
    void insertBefore() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              B:
                A: b
              """,
            null,
            null,
            null,
            Before,
            "second",
            null
          )),
          yaml(
            """
              first:
              second: 2
              third: 3
              """,
            """
              first:
              A: a
              B:
                A: b
              second: 2
              third: 3
              """
          )
        );
    }

    @Test
    void insertBeforeMultiple() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              first:
                key: one
              second:
                key: two
              """,
            null,
            null,
            null,
            Before,
            "level",
            null
          )),
          yaml(
            """
              first:
                level: one
              second:
                level: two
              """,
            """
              first:
                key: one
                level: one
              second:
                key: two
                level: two
              """
          )
        );
    }

    @Test
    void insertBeforeWithNoMatch() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              """,
            null,
            null,
            null,
            Before,
            "no-key",
            null
          )),
          yaml(
            """
              first:
              """,
            """
              first:
              A: a
              """
          )
        );
    }

    @Test
    void insertBeforeElementFirstLine() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              """,
            null,
            null,
            null,
            Before,
            "first",
            null
          )),
          yaml(
            """
              first: value
              """,
            """
              A: a
              first: value
              """
          )
        );
    }

    @Test
    void insertBeforeElementWithCommentOnFirstLine() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              B: b
              """,
            null,
            null,
            null,
            Before,
            "first",
            null
          )),
          yaml(
            """
              # Comment moved from root prefix to first
              first: value
              second: value
              """,
            """
              A: a
              B: b
              # Comment moved from root prefix to first
              first: value
              second: value
              """
          )
        );
    }

    @Test
    void insertBeforeFirstElementKeepsFileHeaderOnTop() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              """,
            null,
            null,
            null,
            Before,
            "first",
            null
          )),
          yaml(
            """
              # yaml-language-server: $schema=https://example.com/schema.json

              # Comment about first
              first: value
              """,
            """
              # yaml-language-server: $schema=https://example.com/schema.json

              A: a
              # Comment about first
              first: value
              """
          )
        );
    }

    @Test
    void insertBeforeFirstElementOfExplicitDocument() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              """,
            null,
            null,
            null,
            Before,
            "first",
            null
          )),
          yaml(
            """
              ---
              first: value
              """,
            """
              ---
              A: a
              first: value
              """
          )
        );
    }

    @Test
    void mergeMappingIntoSequenceWithScalarEntries() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              include:
                - component: a@1
              """,
            null,
            "component",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              include:
                - local.yml
                - local: other.yml
              """,
            """
              include:
                - local.yml
                - local: other.yml
                - component: a@1
              """
          )
        );
    }

    @Test
    void mergeSequenceWithScalarAndMappingEntriesDoesNotDuplicateScalars() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              include:
                - local.yml
                - extra.yml
                - component: a@1
              """,
            null,
            "component",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              include:
                - local.yml
                - local: other.yml
              """,
            """
              include:
                - local.yml
                - local: other.yml
                - extra.yml
                - component: a@1
              """
          )
        );
    }

    @Test
    void insertBeforeFirstElementKeepsCommentWithEntryInCrlfFile() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              """,
            null,
            null,
            null,
            Before,
            "first",
            null
          )),
          yaml(
            "# Comment about first\r\nfirst: value\r\n",
            "A: a\r\n# Comment about first\r\nfirst: value\r\n",
            spec -> spec.mapBeforeRecipe(docs -> docs.withMarkers(docs.getMarkers().add(
              new NamedStyles(randomId(), "crlf", "CRLF", null, emptySet(), singletonList(new GeneralFormatStyle(true))))))
          )
        );
    }

    @Test
    void insertBeforeElementWithCommentsWithNesting() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.level",
            //language=yaml
            """
              A: a
              B: b
              """,
            null,
            null,
            null,
            Before,
            "first",
            null
          )),
          yaml(
            """
              # Comment 1
              level:
                  before: value # Comment 2
                  # Comment 3
                  first: value
                  second: value
              """,
            """
              # Comment 1
              level:
                  before: value # Comment 2
                  A: a
                  B: b
                  # Comment 3
                  first: value
                  second: value
              """
          )
        );
    }

    @Test
    void insertBeforeElementWithCommentOnFirstLineWithNesting2() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.level",
            //language=yaml
            """
              A: a
              B: b
              """,
            null,
            null,
            null,
            Before,
            "first",
            null
          )),
          yaml(
            """
              # Comment 1
              level: # Comment 2
                # Comment 3
                first: value
              """,
            """
              # Comment 1
              level: # Comment 2
                A: a
                B: b
                # Comment 3
                first: value
              """
          )
        );
    }

    @Test
    void insertBeforeElementWithComments() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              """,
            null,
            null,
            null,
            Before,
            "second",
            null
          )),
          yaml(
            """
              # Some comment
              first: value
              # Some comment
              # with multilines
              second: value # Comment should not be moved from root to previous element
              """,
            """
              # Some comment
              first: value
              A: a
              # Some comment
              # with multilines
              second: value # Comment should not be moved from root to previous element
              """
          )
        );
    }

    @Test
    void insertBeforeWithKey() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.some.very.deep.object",
            //language=yaml
            """
              and: B
              """,
            null,
            null,
            null,
            Before,
            "some",
            null
          )),
          yaml(
            """
              some:
                very:
                  deep:
                    object:
                      with: A
                      some: C
              yet: another
              """,
            """
             some:
               very:
                 deep:
                   object:
                     with: A
                     and: B
                     some: C
             yet: another
             """
          )
        );
    }

    @Test
    void insertBeforeMergeList() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              widget:
                list:
                  - item 2
                another:
                  prop: value
              """,
            null,
            null,
            null,
            Before,
            "item 3",
            null
          )),
          yaml(
            """
              widget:
                list:
                  - item 1
                  # Comment untouched
                  - item 3
              """,
            """
              widget:
                list:
                  - item 1
                  - item 2
                  # Comment untouched
                  - item 3
                another:
                  prop: value
              """
          )
        );
    }

    @Test
    void insertBeforeMergeSequenceMapAddAdditionalObject() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.testing",
              //language=yaml
              """
                - name: y
                  value: 1
                """,
              false,
              "name",
              null,
              Before,
              "name: x",
              null
            )),
          yaml(
            """
              testing:
                # Comment untouched
                - name: x
                  value: 1
              """,
            """
              testing:
                - name: y
                  value: 1
                # Comment untouched
                - name: x
                  value: 1
              """
          )
        );
    }

    @Test
    void insertAfter() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              B:
                A: b
              """,
            null,
            null,
            null,
            After,
            "first",
            null
          )),
          yaml(
            """
              first:
              second: 2
              third: 3
              fourth: 4
              """,
            """
              first:
              A: a
              B:
                A: b
              second: 2
              third: 3
              fourth: 4
              """
          )
        );
    }

    @Test
    void insertAfterMultiple() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              first:
                key: one
              second:
                key: two
              """,
            null,
            null,
            null,
            After,
            "level-x",
            null
          )),
          yaml(
            """
              first:
                level-x: one
                level-y: one
              second:
                level-x: two
                level-y: two
              """,
            """
              first:
                level-x: one
                key: one
                level-y: one
              second:
                level-x: two
                key: two
                level-y: two
              """
          )
        );
    }

    @Test
    void insertAfterWithNoMatch() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              """,
            null,
            null,
            null,
            After,
            "no-key",
            null
          )),
          yaml(
            """
              first:
              """,
            """
              first:
              A: a
              """
          )
        );
    }

    @Test
    void insertAfterElementLastLine() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              """,
            null,
            null,
            null,
            After,
            "first",
            null
          )),
          yaml(
            """
              first: value
              """,
            """
              first: value
              A: a
              """
          )
        );
    }

    @Test
    void insertAfterElementWithCommentOnFirstLine() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              """,
            null,
            null,
            null,
            After,
            "first",
            null
          )),
          yaml(
            """
              # Comment untouched
              first: value
              second: value
              """,
            """
              # Comment untouched
              first: value
              A: a
              second: value
              """
          )
        );
    }

    @Test
    void insertAfterElementWithCommentsWithNesting() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.level",
            //language=yaml
            """
              A: a
              B: a
              """,
            null,
            null,
            null,
            After,
            "second",
            null
          )),
          yaml(
            """
              # Comment 1
              level:
                # Comment 2
                first: value
                # Comment 3
                second: value # Comment 4
                third: value # Comment 5
                fourth: value # Comment 6
              # Comment 7
              another: value
              """,
            """
              # Comment 1
              level:
                # Comment 2
                first: value
                # Comment 3
                second: value # Comment 4
                A: a
                B: a
                third: value # Comment 5
                fourth: value # Comment 6
              # Comment 7
              another: value
              """
          )
        );
    }

    @Test
    void insertAfterElementWithComments() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              A: a
              """,
            null,
            null,
            null,
            After,
            "second",
            null
          )),
          yaml(
            """
              # Some comment
              first: value
              # Some comment
              # with multilines
              second: value # Comment should be moved from root to previous element
              """,
            """
              # Some comment
              first: value
              # Some comment
              # with multilines
              second: value # Comment should be moved from root to previous element
              A: a
              """
          )
        );
    }

    @Test
    void insertAfterWithKey() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.some.very.deep.object",
            //language=yaml
            """
              and: B
              """,
            null,
            null,
            null,
            After,
            "with",
            null
          )),
          yaml(
            """
              some:
                very:
                  deep:
                    object:
                      with: A
                      some: C
              yet: another
              """,
            """
             some:
               very:
                 deep:
                   object:
                     with: A
                     and: B
                     some: C
             yet: another
             """
          )
        );
    }

    @Test
    void insertAfterMergeList() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              widget:
                list:
                  - item 2
                another:
                  prop: value
              """,
            null,
            null,
            null,
            After,
            "item 1",
            null
          )),
          yaml(
            """
              widget:
                list:
                  - item 1
                  # Comment 2
                  - item 3
              """,
            """
              widget:
                list:
                  - item 1
                  - item 2
                  # Comment 2
                  - item 3
                another:
                  prop: value
              """
          )
        );
    }

    @Test
    void insertAfterMergeSequenceMapAddAdditionalObject() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.testing",
              //language=yaml
              """
                - name: y
                  value: 1
                """,
              false,
              "name",
              null,
              After,
              "name: x",
              null
            )),
          yaml(
            """
              testing:
                # Comment untouched
                - name: x
                  value: 1
                # Comment untouched
                - name: z
                  value: 1
              """,
            """
              testing:
                # Comment untouched
                - name: x
                  value: 1
                - name: y
                  value: 1
                # Comment untouched
                - name: z
                  value: 1
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5031")
    @Test
    void preventKeysToBeAppendedToPreviousComment() {
        rewriteRun(spec -> spec
            .recipe(new MergeYaml(//language=jsonpath
              "$",
              // language=yaml
              """
                foo:
                  new-key: new-value
                """,
              false,
              null,
              null,
              null,
              null,
              null
            )),

          yaml(// language=yaml
            """
              #
              foo:
                existing-key: existing-value
              # A simple comment
              bar: bar-value
              """,
            // language=yaml
            """
              #
              foo:
                existing-key: existing-value
                new-key: new-value
              # A simple comment
              bar: bar-value
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5031")
    @Test
    void preventKeysToBeAppendedToPreviousCommentIfManyLineBreaks() {
        rewriteRun(spec -> spec
            .recipe(new MergeYaml(//language=jsonpath
              "$",
              // language=yaml
              """
                foo:
                  new-key: new-value
                """,
              false,
              null,
              null,
              null,
              null,
              null
            )),

          yaml(// language=yaml
            """
              #
              foo:
                existing-key: existing-value
              # A simple comment with trailing line breaks



              bar: bar-value
              """,
            // language=yaml
            """
              #
              foo:
                existing-key: existing-value
                new-key: new-value
              # A simple comment with trailing line breaks



              bar: bar-value
              """
          )
        );
    }

    @ParameterizedTest
    @MethodSource("insertNextToLastSiblingFollowedByBlankLinesOptions")
    void insertNewKeyDirectlyNextToLastSiblingWhenFollowedByBlankLines(MergeYaml.@Nullable InsertMode insertMode,
                                                                       @Nullable String insertProperty,
                                                                       String after) {
        rewriteRun(spec -> spec
            .recipe(new MergeYaml(//language=jsonpath
              "$.service_config",
              // language=yaml
              """
                enabled: true
                """,
              false,
              null,
              null,
              insertMode,
              insertProperty,
              null
            )),

          yaml(// language=yaml
            """
              service_config:
                name: 'hello'



              """,
            after
          )
        );
    }

    static Stream<Arguments> insertNextToLastSiblingFollowedByBlankLinesOptions() {
        return Stream.of(
          arguments(null, null,
            """
              service_config:
                name: 'hello'
                enabled: true



              """),
          arguments(Last, null,
            """
              service_config:
                name: 'hello'
                enabled: true



              """),
          arguments(After, "name",
            """
              service_config:
                name: 'hello'
                enabled: true



              """),
          arguments(Before, "name",
            """
              service_config:
                enabled: true
                name: 'hello'



              """)
        );
    }

    @ParameterizedTest
    @MethodSource("insertNextToLastSiblingPrecededByBlankLinesOptions")
    void insertNewKeyDirectlyNextToLastSiblingWhenPrecededByBlankLines(MergeYaml.@Nullable InsertMode insertMode,
                                                                       @Nullable String insertProperty,
                                                                       String after) {
        rewriteRun(spec -> spec
            .recipe(new MergeYaml(//language=jsonpath
              "$.service_config",
              // language=yaml
              """
                enabled: true
                """,
              false,
              null,
              null,
              insertMode,
              insertProperty,
              null
            )),

          yaml(// language=yaml
            """
              service_config:



                name: 'hello'
              """,
            after
          )
        );
    }

    static Stream<Arguments> insertNextToLastSiblingPrecededByBlankLinesOptions() {
        return Stream.of(
          arguments(null, null,
            """
              service_config:



                name: 'hello'
                enabled: true
              """),
          arguments(Last, null,
            """
              service_config:



                name: 'hello'
                enabled: true
              """),
          arguments(After, "name",
            """
              service_config:



                name: 'hello'
                enabled: true
              """),
          arguments(Before, "name",
            """
              service_config:



                enabled: true
                name: 'hello'
              """)
        );
    }

    @Test
    void invalidYaml() {
        var recipe = new MergeYaml(
          "$.some.object",
          //language=text
          """
            script: |-ParseError
            """,
          false,
          "name",
          null,
          null,
          null,
          null
        );
        assertThat(recipe.validate().failures()).extracting(Validated.Invalid::getMessage)
            .anyMatch(msg -> msg.startsWith("Could not parse as YAML"));
    }

    @Test
    void createNewKeysTrue() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.testing",
              //language=yaml
              """
                qux: quux
                s:
                         y: s
                         x: s
                """,
              false,
              null,
              null,
              null,
              null,
              true
            )),
          yaml(
            """
              foo: baz
              """,
            """
              foo: baz
              testing:
                qux: quux
                s:
                  y: s
                  x: s
              """
          )
        );
    }

    @Test
    void createNewKeysFalse() {
        rewriteRun(
          spec -> spec
            .recipe(new MergeYaml(
              "$.testing",
              //language=yaml
              """
                qux: quux
                s:
                         y: s
                         x: s
                """,
              false,
              null,
              null,
              null,
              null,
              false
            )),
          yaml(
            """
              foo: baz
              """
          )
        );
    }

    @SuppressWarnings("DataFlowIssue")
    @Test
    void sourceNull() {
        var recipe = new MergeYaml(
          "$.some.object",
          null,
          false,
          "name",
          null,
          null,
          null,
          null
        );
        assertThat(recipe.validate().failures()).extracting(Validated.Invalid::getMessage)
            .contains("Must be valid YAML");
    }

    @Test
    void lastEntryShouldKeepItsComment() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            "imagePullPolicy: Always",
            true,
            null,
            null,
            null,
            null,
            true
          )),
          yaml(
            """
            containers: ALEF # comment
            """,
            """
            containers: ALEF # comment
            imagePullPolicy: Always
            """
          )
        );
    }

    @Test
    void mergeListRespectIndentation() {
        rewriteRun(spec ->
            spec.recipe(new MergeYaml(
              "$",
              //language=yaml
              """
                widget:
                  list:
                  - item 2
                """,
              false,
              null,
              null,
              null,
              null,
              true
            )),
          yaml(
            """
              widget:
                list:
                - item 1
              """,
            """
              widget:
                list:
                - item 1
                - item 2
              """
          )
        );
    }

    @Test
    void bracketNotationAfterRoot() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$[\"a.b.c\"].d1",
            //language=yaml
            "new-key: 123",
            null,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              a.b.c:
               d1:
                e1: text
               d2:
                e2: text
              """,
            """
              a.b.c:
               d1:
                e1: text
                new-key: 123
               d2:
                e2: text
              """
          )
        );
    }

    @Test
    void bracketNotation() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.a[\"b.c.d1\"]",
            //language=yaml
            "new-key: 123",
            null,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              a:
               b.c.d1:
                e1: text
               d2:
                e2: text
              """,
            """
              a:
               b.c.d1:
                e1: text
                new-key: 123
               d2:
                e2: text
              """
          )
        );
    }

    @Test
    void mergeRecipePreconditionsInsertBefore() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              preconditions:
                - org.openrewrite.Singleton
              """,
            false,
            null,
            null,
            Before,
            "recipeList",
            true
          )),
          yaml(
            """
              ---
              type: specs.openrewrite.org/v1beta/recipe
              name: com.example.MyRecipe
              displayName: My Recipe
              description: Does something useful
              preconditions:
                - org.openrewrite.java.search.FindTypes:
                    fullyQualifiedTypeName: org.openrewrite.Recipe
              recipeList:
                - org.openrewrite.java.OrderImports
              """,
            """
              ---
              type: specs.openrewrite.org/v1beta/recipe
              name: com.example.MyRecipe
              displayName: My Recipe
              description: Does something useful
              preconditions:
                - org.openrewrite.java.search.FindTypes:
                    fullyQualifiedTypeName: org.openrewrite.Recipe
                - org.openrewrite.Singleton
              recipeList:
                - org.openrewrite.java.OrderImports
              """
          )
        );
    }

    @Test
    void mergeRecipePreconditionsInsertBeforeWithFoldedString() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              preconditions:
                - org.openrewrite.Singleton
              """,
            false,
            null,
            null,
            Before,
            "recipeList",
            true
          )),
          yaml(
            """
              type: specs.openrewrite.org/v1beta/recipe
              name: com.example.FoldedStrip
              displayName: Folded Strip
              description: >-
                Folded with strip.
              recipeList:
                - org.openrewrite.java.OrderImports
              """,
            """
              type: specs.openrewrite.org/v1beta/recipe
              name: com.example.FoldedStrip
              displayName: Folded Strip
              description: >-
                Folded with strip.
              preconditions:
                - org.openrewrite.Singleton
              recipeList:
                - org.openrewrite.java.OrderImports
              """
          )
        );
    }

    @Test
    void insertBeforeAfterLiteralString() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              newKey: newValue
              """,
            false,
            null,
            null,
            Before,
            "nextKey",
            true
          )),
          yaml(
            """
              description: |-
                Literal with strip.
              nextKey: value
              """,
            """
              description: |-
                Literal with strip.
              newKey: newValue
              nextKey: value
              """
          )
        );
    }

    @Test
    void insertBeforeAfterNestedMapping() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              newKey: newValue
              """,
            false,
            null,
            null,
            Before,
            "nextKey",
            true
          )),
          yaml(
            """
              config:
                nested:
                  deep: value
              nextKey: value
              """,
            """
              config:
                nested:
                  deep: value
              newKey: newValue
              nextKey: value
              """
          )
        );
    }

    @Test
    void insertBeforeAfterSequence() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              newKey: newValue
              """,
            false,
            null,
            null,
            Before,
            "nextKey",
            true
          )),
          yaml(
            """
              items:
                - item1
                - item2
              nextKey: value
              """,
            """
              items:
                - item1
                - item2
              newKey: newValue
              nextKey: value
              """
          )
        );
    }

    @Test
    void insertBeforeAfterPlainScalar() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              newKey: newValue
              """,
            false,
            null,
            null,
            Before,
            "nextKey",
            true
          )),
          yaml(
            """
              description: Plain scalar value
              nextKey: value
              """,
            """
              description: Plain scalar value
              newKey: newValue
              nextKey: value
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3950")
    @Test
    void deleteKeyFollowedByMergeYamlCompletesInTwoCycles() {
        rewriteRun(
          spec -> spec
            .expectedCyclesThatMakeChanges(2).cycles(2) // DeleteKey removes what MergeYaml added in the previous cycle
            .recipe(
              new CompositeRecipe(
                List.of(
                  new DeleteKey("$.*", null),
                  new MergeYaml("$", "foo: bar", null, null, "test.yml", null, null, null)
                )
              )
            ),
          yaml(
            """
              x: y
              """,
            """
              foo: bar
              """,
            spec -> spec.path("test.yml")
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3539")
    @Test
    void mergeExistingKeyInMultiDocumentYaml() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              app:
                core:
                  key2: value02
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              app:
                app.key: app
              ---
              com:
                key1: value1
              app:
                core:
                  key1: value01
              """,
            """
              app:
                app.key: app
                core:
                  key2: value02
              ---
              com:
                key1: value1
              app:
                core:
                  key1: value01
                  key2: value02
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3310")
    @Test
    void wildcardMatchesEachChildMapping() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.list.services.*",
            //language=yaml
            "beta: fixedValue",
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              list:
                services:
                  foo:
                    alpha: randomValue1
                  bar:
                    alpha: randomValue2
              """,
            """
              list:
                services:
                  foo:
                    alpha: randomValue1
                    beta: fixedValue
                  bar:
                    alpha: randomValue2
                    beta: fixedValue
              """
          )
        );
    }

    @Test
    void wildcardMatchesEachSequenceItem() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.list.services.*",
            //language=yaml
            "beta: fixedValue",
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              list:
                services:
                  - alpha: randomValue1
                  - alpha: randomValue2
              """,
            """
              list:
                services:
                  - alpha: randomValue1
                    beta: fixedValue
                  - alpha: randomValue2
                    beta: fixedValue
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2834")
    @Test
    void mergeFlowStyleSequence() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.value",
            //language=yaml
            "[18]",
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              value: [17]
              """,
            """
              value: [17, 18]
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2834")
    @Test
    void mergeFlowStyleSequenceMultipleIncoming() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.value",
            //language=yaml
            "[17, 18]",
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              value: [17]
              """,
            """
              value: [17, 18]
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2834")
    @Test
    void mergeFlowStyleSequenceNewBeforeExisting() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.value",
            //language=yaml
            "[16, 17]",
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              value: [17]
              """,
            """
              value: [17, 16]
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2834")
    @Test
    void mergeFlowStyleSequenceNoDuplicate() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.value",
            //language=yaml
            "[17]",
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              value: [17]
              """
          )
        );
    }

    @Nested
    class InsertScalarsIntoFlowSequence {
        @Test
        void insertAfterProperty() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                After,
                "build",
                null
              )),
              yaml(
                """
                  stages: [build, test, deploy]
                  """,
                """
                  stages: [build, lint, scan, test, deploy]
                  """
              )
            );
        }

        @Test
        void insertBeforeProperty() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                Before,
                "test",
                null
              )),
              yaml(
                """
                  stages: [build, test, deploy]
                  """,
                """
                  stages: [build, lint, scan, test, deploy]
                  """
              )
            );
        }

        @Test
        void insertBeforeFirstEntry() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                Before,
                "build",
                null
              )),
              yaml(
                """
                  stages: [build, test]
                  """,
                """
                  stages: [lint, scan, build, test]
                  """
              )
            );
        }

        @Test
        void insertBeforeOnlyEntry() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                Before,
                "build",
                null
              )),
              yaml(
                """
                  stages: [build]
                  """,
                """
                  stages: [lint, scan, build]
                  """
              )
            );
        }

        @Test
        void insertIntoMultilineSequence() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                  """,
                false,
                null,
                null,
                After,
                "build",
                null
              )),
              yaml(
                """
                  stages: [
                    build,
                    test,
                  ]
                  """,
                """
                  stages: [
                    build,
                    lint,
                    test,
                  ]
                  """
              )
            );
        }

        @Test
        void insertKeepsInlineCommentOnItsLine() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                After,
                "build",
                null
              )),
              yaml(
                """
                  stages: [
                    build, # compiles
                    # needs a database
                    test # slow
                  ]
                  """,
                """
                  stages: [
                    build, # compiles
                    lint,
                    scan,
                    # needs a database
                    test # slow
                  ]
                  """
              )
            );
        }

        @Test
        void insertKeepsInlineCommentOnItsLineWithCarriageReturns() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                After,
                "build",
                null
              )),
              yaml(
                """
                  stages: [
                    build, # compiles
                    test
                  ]
                  """.replace("\n", "\r\n"),
                """
                  stages: [
                    build, # compiles
                    lint,
                    scan,
                    test
                  ]
                  """.replace("\n", "\r\n")
              )
            );
        }

        @Test
        void insertAfterInlineCommentWhenLaterEntriesShareALine() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                After,
                "build",
                null
              )),
              yaml(
                """
                  stages: [
                    build, # compiles
                    test, deploy
                  ]
                  """,
                """
                  stages: [
                    build, # compiles
                    lint, scan,
                    test, deploy
                  ]
                  """
              )
            );
        }

        @Test
        void appendKeepsInlineCommentOnItsLine() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  stages: [
                    build, # compiles
                    test # slow
                    # - deploy
                  ]
                  """,
                """
                  stages: [
                    build, # compiles
                    test, # slow
                    lint,
                    scan
                    # - deploy
                  ]
                  """
              )
            );
        }

        @Test
        void appendAfterTrailingCommaKeepsInlineCommentOnItsLine() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  stages: [
                    build,
                    test, # slow
                  ]
                  """,
                """
                  stages: [
                    build,
                    test, # slow
                    lint,
                    scan
                  ]
                  """
              )
            );
        }

        @Test
        void insertBeforeFirstEntryKeepsCommentsInPlace() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                Before,
                "build",
                null
              )),
              yaml(
                """
                  stages: [ # in order
                    # compiles
                    build,
                    test
                  ]
                  """,
                """
                  stages: [ # in order
                    lint,
                    scan,
                    # compiles
                    build,
                    test
                  ]
                  """
              )
            );
        }

        @Test
        void insertBeforeMapping() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                Before,
                "name",
                null
              )),
              yaml(
                """
                  stages: [{ name: build, stage: 1 }, test]
                  """,
                """
                  stages: [lint, scan, { name: build, stage: 1 }, test]
                  """
              )
            );
        }

        @Test
        void appendAfterMapping() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  stages: [
                    { name: build, stage: 1 }, # compiles
                    { name: test, stage: 2 } # slow
                  ]
                  """,
                """
                  stages: [
                    { name: build, stage: 1 }, # compiles
                    { name: test, stage: 2 }, # slow
                    lint,
                    scan
                  ]
                  """
              )
            );
        }

        @Test
        void appendToSequence() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  stages: [build, test]
                  """,
                """
                  stages: [build, test, lint, scan]
                  """
              )
            );
        }

        @Test
        void appendToEmptySequence() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                    - scan
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  stages: []
                  """,
                """
                  stages: [lint, scan]
                  """
              )
            );
        }

        @Test
        void insertQuotesPlainScalarsWithFlowIndicators() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  branches:
                    - release/[0-9]+
                    - it's {a,b}
                    - lint
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  branches: [main, develop]
                  """,
                """
                  branches: [main, develop, 'release/[0-9]+', "it's {a,b}", lint]
                  """
              )
            );
        }

        @Test
        void insertBeforeFirstEntryKeepsHelmDirective() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - lint
                  """,
                false,
                null,
                null,
                Before,
                "build",
                null
              )),
              yaml(
                """
                  stages: [
                    {{- if .Values.build }}
                    build,
                    {{- end }}
                    test
                  ]
                  """,
                """
                  stages: [
                    lint,
                    {{- if .Values.build }}
                    build,
                    {{- end }}
                    test
                  ]
                  """
              )
            );
        }

        @Test
        void insertKeepsEmptyEntryAsNull() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    -
                    - lint
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  stages: [build]
                  """,
                """
                  stages: [build, null, lint]
                  """
              )
            );
        }

        @Test
        void insertQuotesPlainScalarsWithLeadingFlowIndicators() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  stages:
                    - :lint
                    - ?scan
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  stages: [build]
                  """,
                """
                  stages: [build, ':lint', '?scan']
                  """
              )
            );
        }

        @Test
        void insertAgainAfterInsertedEntryWasChanged() {
            Yaml incoming = MergeYaml.parse("[lint]");
            rewriteRun(
              yaml(
                "stages: [build]",
                spec -> spec.afterRecipe(docs -> {
                    Yaml.Documents merged = mergeStages(docs, incoming);
                    Yaml.Documents changed = (Yaml.Documents) new YamlIsoVisitor<Integer>() {
                        @Override
                        public Yaml.Scalar visitScalar(Yaml.Scalar scalar, Integer p) {
                            return "lint".equals(scalar.getValue()) ? scalar.withValue("check") : scalar;
                        }
                    }.visitNonNull(merged, 0);
                    assertThat(mergeStages(changed, incoming).printAll()).isEqualTo("stages: [build, check, lint]");
                })
              )
            );
        }

        private Yaml.Documents mergeStages(Yaml.Documents docs, Yaml incoming) {
            Yaml.Mapping mapping = (Yaml.Mapping) docs.getDocuments().get(0).getBlock();
            return (Yaml.Documents) new MergeYamlVisitor<Integer>(mapping.getEntries().get(0).getValue(), incoming,
              false, null, null, null).visitNonNull(docs, 0);
        }
    }

    @Nested
    class InsertMappingsIntoFlowSequence {
        @Test
        void appendMapping() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include:
                    - template: B.yml
                  """,
                false,
                "template",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  include: [{ template: A.yml }]
                  """,
                """
                  include: [{ template: A.yml }, { template: B.yml }]
                  """
              )
            );
        }

        @Test
        void appendMappingToEmptySequence() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include:
                    - template: B.yml
                  """,
                false,
                "template",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  include: []
                  """,
                """
                  include: [{ template: B.yml }]
                  """
              )
            );
        }

        @Test
        void appendMappingToScalars() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include:
                    - template: B.yml
                  """,
                false,
                "template",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  include: [/a.yml, /b.yml]
                  """,
                """
                  include: [/a.yml, /b.yml, { template: B.yml }]
                  """
              )
            );
        }

        @Test
        void appendNestedMapping() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include:
                    - component: group/build@1.0
                      # runtime
                      inputs:
                        java: 21
                        globs:
                          - '*.java'
                          - src/{main,test}
                        modules: a,b
                        empty:
                  """,
                false,
                "component",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  include: [{ local: a.yml }]
                  """,
                """
                  include: [{ local: a.yml }, { component: group/build@1.0, inputs: { java: 21, globs: ['*.java', 'src/{main,test}'], modules: 'a,b', empty: null } }]
                  """
              )
            );
        }

        @Test
        void appendMixedEntries() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include:
                    - /a.yml
                    - /b.yml
                    - template: B.yml
                  """,
                false,
                "template",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  include: [/a.yml]
                  """,
                """
                  include: [/a.yml, /b.yml, { template: B.yml }]
                  """
              )
            );
        }

        @Test
        void insertBeforeMapping() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include:
                    - template: B.yml
                  """,
                false,
                "template",
                null,
                Before,
                "remote: c.yml",
                null
              )),
              yaml(
                """
                  include: [{ template: A.yml }, { remote: c.yml }]
                  """,
                """
                  include: [{ template: A.yml }, { template: B.yml }, { remote: c.yml }]
                  """
              )
            );
        }

        @Test
        void insertBeforeFirstScalar() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include:
                    - template: B.yml
                  """,
                false,
                "template",
                null,
                Before,
                "/a.yml",
                null
              )),
              yaml(
                """
                  include: [/a.yml, /b.yml]
                  """,
                """
                  include: [{ template: B.yml }, /a.yml, /b.yml]
                  """
              )
            );
        }

        @Test
        void appendKeepsInlineCommentsOnTheirLine() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include:
                    - template: B.yml
                  """,
                false,
                "template",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  include: [
                    { template: A.yml }, # first
                    { local: a.yml } # second
                  ]
                  """,
                """
                  include: [
                    { template: A.yml }, # first
                    { local: a.yml }, # second
                    { template: B.yml }
                  ]
                  """
              )
            );
        }

        @Test
        void updateMatchingMappingInPlace() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include:
                    - template: A.yml
                      ref: 2
                    - template: B.yml
                  """,
                false,
                "template",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  include: [{ template: A.yml, ref: 1 }, { local: a.yml }]
                  """,
                """
                  include: [{ template: A.yml, ref: 2 }, { local: a.yml }, { template: B.yml }]
                  """
              )
            );
        }

        @Test
        void noChangeWhenMappingIsPresent() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include:
                    - template: B.yml
                  """,
                false,
                "template",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  include: [{ template: B.yml }, { local: a.yml }]
                  """
              )
            );
        }
    }

    @Nested
    class InsertKeysIntoFlowMapping {
        @Test
        void appendKeys() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  cfg:
                    c: 3
                    d: 4
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  cfg: { a: 1, b: 2 }
                  """,
                """
                  cfg: { a: 1, b: 2, c: 3, d: 4 }
                  """
              )
            );
        }

        @Test
        void appendKeysToEmptyMapping() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  cfg:
                    c: 3
                    d: 4
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  cfg: {}
                  """,
                """
                  cfg: { c: 3, d: 4 }
                  """
              )
            );
        }

        @Test
        void appendKeyToMatchingSequenceEntry() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  s:
                    - name: a
                      v: 2
                      w: 3
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  s: [{ name: a, v: 1 }, { name: b }]
                  """,
                """
                  s: [{ name: a, v: 2, w: 3 }, { name: b }]
                  """
              )
            );
        }

        @Test
        void appendKeyToFlowMappingInBlockSequence() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  s:
                    - name: a
                      w: 2
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  s:
                    - name: b
                    - { name: a, v: 1 }
                  """,
                """
                  s:
                    - name: b
                    - { name: a, v: 1, w: 2 }
                  """
              )
            );
        }

        @Test
        void appendNestedKeys() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  cfg:
                    a:
                      y: 2
                    l:
                      - q
                    m:
                      n: r,s
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  cfg: { a: { x: 1 }, l: [p] }
                  """,
                """
                  cfg: { a: { x: 1, y: 2 }, l: [p, q], m: { n: 'r,s' } }
                  """
              )
            );
        }

        @Test
        void changedValueIsQuoted() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  cfg:
                    a: x,y
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  cfg: { a: 1 }
                  """,
                """
                  cfg: { a: 'x,y' }
                  """
              )
            );
        }

        @Test
        void insertAfterKey() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  cfg:
                    c: 3
                    d: 4
                  """,
                false,
                null,
                null,
                After,
                "a",
                null
              )),
              yaml(
                """
                  cfg: { a: 1, b: 2 }
                  """,
                """
                  cfg: { a: 1, c: 3, d: 4, b: 2 }
                  """
              )
            );
        }

        @Test
        void insertBeforeFirstKey() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  cfg:
                    c: 3
                    d: 4
                  """,
                false,
                null,
                null,
                Before,
                "a",
                null
              )),
              yaml(
                """
                  cfg: { a: 1, b: 2 }
                  """,
                """
                  cfg: { c: 3, d: 4, a: 1, b: 2 }
                  """
              )
            );
        }

        @Test
        void appendKeepsCommentsOnTheirLine() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  cfg:
                    c: 3
                    d: 4
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  cfg: {
                    a: 1, # one
                    b: 2 # two
                  }
                  """,
                """
                  cfg: {
                    a: 1, # one
                    b: 2, # two
                    c: 3,
                    d: 4
                  }
                  """
              )
            );
        }

        @Test
        void appendAfterTrailingComma() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  cfg:
                    c: 3
                    d: 4
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  cfg: {
                    a: 1,
                    b: 2, # two
                  }
                  """,
                """
                  cfg: {
                    a: 1,
                    b: 2, # two
                    c: 3,
                    d: 4
                  }
                  """
              )
            );
        }

        @Test
        void insertKeepsCommentsOnTheirLine() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  cfg:
                    c: 3
                    d: 4
                  """,
                false,
                null,
                null,
                After,
                "a",
                null
              )),
              yaml(
                """
                  cfg: {
                    a: 1, # one
                    # about b
                    b: 2
                  }
                  """,
                """
                  cfg: {
                    a: 1, # one
                    c: 3,
                    d: 4,
                    # about b
                    b: 2
                  }
                  """
              )
            );
        }

        @Test
        void commentAfterMappingStaysInPlace() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  cfg:
                    b: 2
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  cfg: { a: 1 } # note
                  next: x
                  """,
                """
                  cfg: { a: 1, b: 2 } # note
                  next: x
                  """
              )
            );
        }

        @Test
        void noChangeWhenKeysArePresent() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  cfg:
                    c: 3
                    d: 4
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  cfg: { c: 3, d: 4 }
                  """
              )
            );
        }
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5135")
    @Test
    void mergeYamlPreservesInlineCommentOnDocumentEnd() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$..containers",
            //language=yaml
            "imagePullPolicy: Always",
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              kind: Pod
              spec:
                containers:
                  - name: <container name>  # comment
              """,
            """
              kind: Pod
              spec:
                containers:
                  - name: <container name>  # comment
                    imagePullPolicy: Always
              """
          )
        );
    }

    @Test
    void newEntryMatchesSiblingIndentWhenGreaterThanDetected() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.settings",
            //language=yaml
            "retry_on_error: true",
            false,
            null,
            null,
            null,
            null,
            true
          )),
          yaml(
            """
              common:
                foo: 1
                bar: 2
              settings:
                  # Tool will only check for accesses, only within the last N days
                  access_days_threshold: 30
                  ignore_dependencies: false
                  vms_options:
                    keep: 'none'
              """,
            """
              common:
                foo: 1
                bar: 2
              settings:
                  # Tool will only check for accesses, only within the last N days
                  access_days_threshold: 30
                  ignore_dependencies: false
                  vms_options:
                    keep: 'none'
                  retry_on_error: true
              """
          )
        );
    }

    @Test
    void newEntryMatchesSiblingIndentWhenDeeplyNested() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.parent.child",
            //language=yaml
            "retry_on_error: true",
            false,
            null,
            null,
            null,
            null,
            true
          )),
          yaml(
            """
              common:
                foo: 1
                bar: 2
              parent:
                child:
                        access_days_threshold: 30
                        ignore_dependencies: false
              """,
            """
              common:
                foo: 1
                bar: 2
              parent:
                child:
                        access_days_threshold: 30
                        ignore_dependencies: false
                        retry_on_error: true
              """
          )
        );
    }

    @Test
    void newNestedEntryMatchesSiblingIndentAndKeepsRelativeChildIndent() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.settings",
            //language=yaml
            """
              vms_options:
                cleanup: true
              """,
            false,
            null,
            null,
            null,
            null,
            true
          )),
          yaml(
            """
              common:
                foo: 1
                bar: 2
              settings:
                  access_days_threshold: 30
                  ignore_dependencies: false
              """,
            """
              common:
                foo: 1
                bar: 2
              settings:
                  access_days_threshold: 30
                  ignore_dependencies: false
                  vms_options:
                    cleanup: true
              """
          )
        );
    }

    @Test
    void newEntryMatchesSiblingIndentWhenLessThanDetected() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.settings",
            //language=yaml
            "retry_on_error: true",
            false,
            null,
            null,
            null,
            null,
            true
          )),
          yaml(
            """
              common:
                  foo: 1
                  bar: 2
                  nested:
                      baz: 3
              settings:
                access_days_threshold: 30
                ignore_dependencies: false
              """,
            """
              common:
                  foo: 1
                  bar: 2
                  nested:
                      baz: 3
              settings:
                access_days_threshold: 30
                ignore_dependencies: false
                retry_on_error: true
              """
          )
        );
    }

    @Test
    void overwritePlainOverBlockFoldedAdoptsPlainFormat() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml("$", "key: replaced", false, null, null, null, null, null)),
          yaml(
            """
              key: >-
                line one
                line two
              after: tail
              """,
            """
              key: replaced
              after: tail
              """
          )
        );
    }

    @Test
    void overwritePlainOverBlockLiteralAdoptsPlainFormat() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml("$", "key: replaced", false, null, null, null, null, null)),
          yaml(
            """
              key: |+
                line one
                line two

              after: tail
              """,
            """
              key: replaced
              after: tail
              """
          )
        );
    }

    @Test
    void overwriteBlockOverPlainAdoptsIncomingBlockFormat() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml("$", "key: |\n  line one\n  line two\n", false, null, null, null, null, null)),
          yaml(
            """
              key: value
              after: tail
              """,
            """
              key: |
                line one
                line two
              after: tail
              """
          )
        );
    }

    @Test
    void overwriteBlockStripOverPlainNoTrailingNewline() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml("$", "key: |-\n  line one\n  line two", false, null, null, null, null, null)),
          yaml(
            """
              key: value
              after: tail
              """,
            """
              key: |-
                line one
                line two
              after: tail
              """
          )
        );
    }

    @Test
    void overwriteBlockClipOverPlainNoTrailingNewline() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml("$", "key: |\n  line one\n  line two", false, null, null, null, null, null)),
          yaml(
            """
              key: value
              after: tail
              """,
            """
              key: |
                line one
                line two
              after: tail
              """
          )
        );
    }

    @Test
    void overwriteBlockOverPlainAsLastEntryNoTrailingNewline() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml("$", "last: |-\n  line one\n  line two", false, null, null, null, null, null)),
          yaml(
            """
              before: head
              last: value
              """,
            """
              before: head
              last: |-
                line one
                line two
              """
          )
        );
    }

    @Test
    void overwriteBlockOverBlockSameStyleKeepsExistingEnvelope() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml("$", "key: >-\n  replaced\n", false, null, null, null, null, null)),
          yaml(
            """
              key: >-
                line one
                line two
              after: tail
              """,
            """
              key: >-
                replaced
              after: tail
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/8416")
    @Test
    void doesNotCopyInlineCommentOfLastLineToInsertedEntry() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.config",
            //language=yaml
            """
              newblock:
                child:
                  enabled: false
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              config:
                existing:
                  nested:
                    value: true # inline comment here
              """,
            """
              config:
                existing:
                  nested:
                    value: true # inline comment here
                newblock:
                  child:
                    enabled: false
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/8416")
    @Test
    void keepsCommentOnItsOwnLineAtTheEndOfTheDocument() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.config",
            //language=yaml
            """
              newblock: value
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              config:
                existing: true # inline comment here
              # standalone comment
              """,
            """
              config:
                existing: true # inline comment here
                newblock: value
              # standalone comment
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/8416")
    @Test
    void doesNotCopyInlineCommentOfLastLineWhenCreatingANewKey() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.newkey",
            //language=yaml
            """
              sub: value
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              config:
                existing: true # inline comment here
              """,
            """
              config:
                existing: true # inline comment here
              newkey:
                sub: value
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/8416")
    @Test
    void mergeYamlVisitorAppliedToWholeDocument() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new YamlVisitor<>() {
              @Override
              public Yaml visitDocuments(Yaml.Documents documents, ExecutionContext ctx) {
                  Yaml.Mapping root = (Yaml.Mapping) documents.getDocuments().get(0).getBlock();
                  Yaml.Block config = root.getEntries().get(0).getValue();
                  //language=yaml
                  Yaml incoming = MergeYaml.parse("""
                    newblock:
                      child:
                        enabled: false
                    """);
                  return new MergeYamlVisitor<ExecutionContext>(config, incoming, false, null, null, null)
                    .visitNonNull(documents, ctx);
              }
          })),
          yaml(
            """
              config:
                existing:
                  nested:
                    value: true # inline comment here
              """,
            """
              config:
                existing:
                  nested:
                    value: true # inline comment here
                newblock:
                  child:
                    enabled: false
              """
          )
        );
    }

    @Test
    void keepTrailingCommentWhenAppendingToSequenceOfMappings() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              include:
                - component: awesome-component@1.0
                  inputs:
                    input1: 2
              """,
            false,
            "component",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              include:
                - remote: 'https://example.com/ci.yml' # An awesome comment about this!
              """,
            """
              include:
                - remote: 'https://example.com/ci.yml' # An awesome comment about this!
                - component: awesome-component@1.0
                  inputs:
                    input1: 2
              """
          )
        );
    }

    @Test
    void keepTrailingCommentWhenAppendingToSequenceOfMappingsFollowedByKey() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              include:
                - component: awesome-component@1.0
              """,
            false,
            "component",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              include:
                - remote: 'https://example.com/ci.yml' # An awesome comment about this!
              stages:
                - build
              """,
            """
              include:
                - remote: 'https://example.com/ci.yml' # An awesome comment about this!
                - component: awesome-component@1.0
              stages:
                - build
              """
          )
        );
    }

    @Test
    void keepTrailingCommentWhenAppendingToSequenceOfScalars() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              stages:
                - test
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              stages:
                - build # An awesome comment about this!
              """,
            """
              stages:
                - build # An awesome comment about this!
                - test
              """
          )
        );
    }

    @ParameterizedTest
    @MethodSource("insertIntoCommentedSequenceOptions")
    void keepInlineCommentWhenInsertingIntoSequence(MergeYaml.InsertMode insertMode, String insertProperty) {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              stages:
                - test
              """,
            false,
            null,
            null,
            insertMode,
            insertProperty,
            null
          )),
          yaml(
            """
              stages:
                - build # An awesome comment about this!
                - deploy
              """,
            """
              stages:
                - build # An awesome comment about this!
                - test
                - deploy
              """
          )
        );
    }

    static Stream<Arguments> insertIntoCommentedSequenceOptions() {
        return Stream.of(
          arguments(After, "build"),
          arguments(Before, "deploy")
        );
    }

    @Test
    void keepTrailingCommentWhenAppendingSeveralEntries() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              a:
                y: 2
                z: 3
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              a:
                x: 1 # An awesome comment about this!
              b: 2
              """,
            """
              a:
                x: 1 # An awesome comment about this!
                y: 2
                z: 3
              b: 2
              """
          )
        );
    }

    @Test
    void keepTrailingCommentWhenMergingIntoLastSequenceEntryAndAppending() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              include:
                - name: a
                  y: 2
                - name: b
              """,
            false,
            "name",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              include:
                - name: a
                  x: 1 # An awesome comment about this!
              """,
            """
              include:
                - name: a
                  x: 1 # An awesome comment about this!
                  y: 2
                - name: b
              """
          )
        );
    }

    @Test
    void keepTrailingCommentWhenMergingIntoLastSequenceEntryAndAppendingFollowedByKey() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              include:
                - name: a
                  y: 2
                - name: b
              """,
            false,
            "name",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              include:
                - name: a
                  x: 1 # An awesome comment about this!
              stages:
                - build
              """,
            """
              include:
                - name: a
                  x: 1 # An awesome comment about this!
                  y: 2
                - name: b
              stages:
                - build
              """
          )
        );
    }

    @Test
    void leaveCommentOfFollowingSequenceEntryWhenAppendingToSequence() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.include[*].tags",
            //language=yaml
            """
              - y
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              include:
                - name: a
                  tags:
                    - x
                - name: b # An awesome comment about this!
              """,
            """
              include:
                - name: a
                  tags:
                    - x
                    - y
                - name: b # An awesome comment about this!
              """
          )
        );
    }

    @Test
    void leaveCommentOfFollowingSequenceEntryWhenAppendingToMapping() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.include[*].cfg",
            //language=yaml
            """
              y: 2
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              include:
                - name: a
                  cfg:
                    x: 1
                - name: b # An awesome comment about this!
              """,
            """
              include:
                - name: a
                  cfg:
                    x: 1
                    y: 2
                - name: b # An awesome comment about this!
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/9511")
    @Test
    void aliasOfBlockMappingAnchor() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml("$.job", "c: 3", false, null, null, null, null, null)),
          yaml(
            """
              base: &base
                a: 1
              job:
                <<: *base
                b: 2
              """,
            """
              base: &base
                a: 1
              job:
                <<: *base
                b: 2
                c: 3
              """
          )
        );
    }

    @Test
    void mergeMultilineScalarIntoExistingKeyOfIdentifiedSequenceItem() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.jobs.build",
            //language=yaml
            """
              steps:
                - name: compile
                  run: |
                    ./gradlew assemble
                    ./gradlew check
              """,
            false,
            "name",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              jobs:
                build:
                  steps:
                    - name: compile
                      run: |
                        ./gradlew build
              """,
            """
              jobs:
                build:
                  steps:
                    - name: compile
                      run: |
                        ./gradlew assemble
                        ./gradlew check
              """
          )
        );
    }

    @Test
    void addMultilineScalarToIdentifiedSequenceItem() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.jobs.build",
            //language=yaml
            """
              steps:
                - name: compile
                  run: |
                    ./gradlew assemble
                    ./gradlew check
              """,
            false,
            "name",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              jobs:
                build:
                  steps:
                    - name: compile
                      uses: gradle
              """,
            """
              jobs:
                build:
                  steps:
                    - name: compile
                      uses: gradle
                      run: |
                        ./gradlew assemble
                        ./gradlew check
              """
          )
        );
    }

    @Test
    void addMultilineScalarInUnmatchedSequenceItem() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.jobs.build",
            //language=yaml
            """
              steps:
                - name: compile
                  run: |
                    ./gradlew assemble
                    ./gradlew check
              """,
            false,
            "name",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              jobs:
                build:
                  steps:
                    - name: test
              """,
            """
              jobs:
                build:
                  steps:
                    - name: test
                    - name: compile
                      run: |
                        ./gradlew assemble
                        ./gradlew check
              """
          )
        );
    }

    @Test
    void addMultilineScalarAsFirstKeyOfUnmatchedSequenceItem() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.jobs.build",
            //language=yaml
            """
              steps:
                - run: |
                    ./gradlew assemble
                    ./gradlew check
                  name: compile
              """,
            false,
            "name",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              jobs:
                build:
                  steps:
                    - name: test
              """,
            """
              jobs:
                build:
                  steps:
                    - name: test
                    - run: |
                        ./gradlew assemble
                        ./gradlew check
                      name: compile
              """
          )
        );
    }

    @Test
    void addNestedMultilineScalarInUnmatchedSequenceItem() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.jobs.build",
            //language=yaml
            """
              steps:
                - name: compile
                  with:
                    script: |
                      ./gradlew assemble
                      ./gradlew check
              """,
            false,
            "name",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              jobs:
                build:
                  steps:
                    - name: test
              """,
            """
              jobs:
                build:
                  steps:
                    - name: test
                    - name: compile
                      with:
                        script: |
                          ./gradlew assemble
                          ./gradlew check
              """
          )
        );
    }

    @Test
    void addMultilineScalarInSequenceOfNewEntry() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.jobs",
            //language=yaml
            """
              notice:
                runs-on: ubuntu-latest
                steps:
                  - name: warn
                    run: |
                      echo "::warning::line one"
                      echo "::warning::line two"
                  - run: |
                      echo done
                      exit 0
                    post: |
                      echo post
                      exit 0
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              on: push
              jobs:
                build:
                  runs-on: ubuntu-latest
                  steps:
                    - uses: actions/checkout@v4
              """,
            """
              on: push
              jobs:
                build:
                  runs-on: ubuntu-latest
                  steps:
                    - uses: actions/checkout@v4
                notice:
                  runs-on: ubuntu-latest
                  steps:
                    - name: warn
                      run: |
                        echo "::warning::line one"
                        echo "::warning::line two"
                    - run: |
                        echo done
                        exit 0
                      post: |
                        echo post
                        exit 0
              """
          )
        );
    }

    @Test
    void addMultilineScalarInNestedSequenceOfUnmatchedSequenceItem() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              jobs:
                - name: compile
                  steps:
                    - name: build
                      run: |
                        ./gradlew assemble
                        ./gradlew check
              """,
            false,
            "name",
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              jobs:
                - name: test
              """,
            """
              jobs:
                - name: test
                - name: compile
                  steps:
                    - name: build
                      run: |
                        ./gradlew assemble
                        ./gradlew check
              """
          )
        );
    }

    @Test
    void addMultilineScalarSequenceItemsOfNewEntry() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.spec",
            //language=yaml
            """
              init:
                command:
                  - |
                    echo one
                    echo two
                  - |
                    echo three
                  - done
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              spec:
                image: busybox
              """,
            """
              spec:
                image: busybox
                init:
                  command:
                    - |
                      echo one
                      echo two
                    - |
                      echo three
                    - done
              """
          )
        );
    }

    @Test
    void appendMultilineScalarToExistingSequence() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$.spec",
            //language=yaml
            """
              command:
                - |
                  echo one
                  echo two
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              spec:
                command:
                  - start
              """,
            """
              spec:
                command:
                  - start
                  - |
                    echo one
                    echo two
              """
          )
        );
    }

    @Test
    void alignAddedKeyWithBlockScalar() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              job:
                run: |
                  one
                  two
                args: x
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              job:
                  a: 1
              other:
                x: 1
                y: 1
                z: 1
              """,
            """
              job:
                  a: 1
                  run: |
                    one
                    two
                  args: x
              other:
                x: 1
                y: 1
                z: 1
              """
          )
        );
    }

    @Nested
    class AlignSequenceEntries {
        @Test
        void levelWithKey() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list:
                    - name: b
                      run: |
                        one
                          two
                      args:
                        - x
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                  - name: a
                  """,
                """
                  list:
                  - name: a
                  - name: b
                    run: |
                      one
                        two
                    args:
                      - x
                  """
              )
            );
        }

        @Test
        void levelWithKeyInFileThatIndentsOthers() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list:
                    - name: b
                      v: 1
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                  - name: a
                  other:
                    x:
                      - 1
                      - 2
                  """,
                """
                  list:
                  - name: a
                  - name: b
                    v: 1
                  other:
                    x:
                      - 1
                      - 2
                  """
              )
            );
        }

        @Test
        void indentedInFileWithOthersLevel() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list:
                    - name: b
                      run: |
                        one
                          two
                      args:
                        - x
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                    - name: a
                  other:
                    x:
                    - 1
                    - 2
                  """,
                """
                  list:
                    - name: a
                    - name: b
                      run: |
                        one
                          two
                      args:
                      - x
                  other:
                    x:
                    - 1
                    - 2
                  """
              )
            );
        }

        @Test
        void mergeIntoMatchingEntry() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list:
                    - name: a
                      v: 2
                      w: 3
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                  - name: a
                    v: 1
                  """,
                """
                  list:
                  - name: a
                    v: 2
                    w: 3
                  """
              )
            );
        }
    }

    @Nested
    class AlignKeysWithKeyOnDashLine {
        @Test
        void indentedDash() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$.list",
                //language=yaml
                """
                  v:
                    w: 1
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                      - name: a
                  other:
                  - 1
                  - 2
                  """,
                """
                  list:
                      - name: a
                        v:
                            w: 1
                  other:
                  - 1
                  - 2
                  """
              )
            );
        }

        @Test
        void extraSpacesAfterDash() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$.list",
                //language=yaml
                """
                  v:
                    w: 1
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                    -   name: a
                    -   name: b
                  """,
                """
                  list:
                    -   name: a
                        v:
                          w: 1
                    -   name: b
                        v:
                          w: 1
                  """
              )
            );
        }

        @Test
        void firstKeyIsBlockScalar() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$.list",
                //language=yaml
                """
                  v:
                    w: 1
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                    -   run: |
                          one
                        name: a
                  """,
                """
                  list:
                    -   run: |
                          one
                        name: a
                        v:
                          w: 1
                  """
              )
            );
        }

        @Test
        void mergeIntoMatchingEntry() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list:
                    - name: a
                      v:
                        w: 1
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                    -   name: a
                  """,
                """
                  list:
                    -   name: a
                        v:
                          w: 1
                  """
              )
            );
        }
    }

    @Test
    void addFlowMappingWithSeveralKeys() {
        rewriteRun(
          spec -> spec.recipe(new MergeYaml(
            "$",
            //language=yaml
            """
              cfg:
                b: { c: 2, d: 3 }
              """,
            false,
            null,
            null,
            null,
            null,
            null
          )),
          yaml(
            """
              cfg:
                a: 1
              """,
            """
              cfg:
                a: 1
                b: { c: 2, d: 3 }
              """
          )
        );
    }

    @Nested
    class InsertFlowSequenceIntoBlockSequence {
        @Test
        void appendScalars() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list: [x, "y"]
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                    - a # A
                    # about b
                    - b # B
                  other: 1
                  """,
                """
                  list:
                    - a # A
                    # about b
                    - b # B
                    - x
                    - "y"
                  other: 1
                  """
              )
            );
        }

        @Test
        void skipExistingScalars() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list: [b, 'a', x]
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                    - a
                    - b
                  """,
                """
                  list:
                    - a
                    - b
                    - x
                  """
              )
            );
        }

        @Test
        void insertScalarsBefore() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list: [x, y]
                  """,
                false,
                null,
                null,
                MergeYaml.InsertMode.Before,
                "b",
                null
              )),
              yaml(
                """
                  list:
                    - a
                    - b
                  """,
                """
                  list:
                    - a
                    - x
                    - y
                    - b
                  """
              )
            );
        }

        @Test
        void scalarsOnSeparateLines() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list: [
                    x,
                    y,
                  ]
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                    - a
                  """,
                """
                  list:
                    - a
                    - x
                    - y
                  """
              )
            );
        }

        @Test
        void scalarSpanningLines() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list: [x
                    y]
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                    - a
                  """,
                """
                  list:
                    - a
                    - x
                      y
                  """
              )
            );
        }

        @Test
        void appendMappings() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include: [{ template: B.yml, inputs: { a: 1, b: 2 } }, c.yml]
                  """,
                false,
                "template",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  include:
                    # about A
                    - template: A.yml # A
                  other: 1
                  """,
                """
                  include:
                    # about A
                    - template: A.yml # A
                    - { template: B.yml, inputs: { a: 1, b: 2 } }
                    - c.yml
                  other: 1
                  """
              )
            );
        }

        @Test
        void appendMappingToUnindentedSequence() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  include: [{ template: B.yml, rules: [] }]
                  """,
                false,
                "template",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  include:
                  - template: A.yml
                  other: 1
                  """,
                """
                  include:
                  - template: A.yml
                  - { template: B.yml, rules: [] }
                  other: 1
                  """
              )
            );
        }

        @Test
        void mergeIntoMatchingMapping() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list: [{ name: a, v: 2,
                    w: 3, x: { y: 4, z: 5 } }]
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                    - name: a
                      v: 1
                  """,
                """
                  list:
                    - name: a
                      v: 2
                      w: 3
                      x: { y: 4, z: 5 }
                  """
              )
            );
        }

        @Test
        void appendSinglePairWithoutBraces() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list: [name: b]
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                    - name: a
                  """,
                """
                  list:
                    - name: a
                    - name: b
                  """
              )
            );
        }

        @Test
        void appendAnchoredAndTaggedCollections() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list: [&x { name: b }, !!map { name: c }, !!map &y { name: d }]
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list:
                    - name: a
                  """,
                """
                  list:
                    - name: a
                    - &x { name: b }
                    - !!map { name: c }
                    - !!map &y { name: d }
                  """
              )
            );
        }

        @Test
        void appendAtDocumentRoot() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  [x, y]
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  - a
                  - b
                  """,
                """
                  - a
                  - b
                  - x
                  - y
                  """
              )
            );
        }

        @Test
        void insertAtStartOfDocument() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  [x, y]
                  """,
                false,
                null,
                null,
                MergeYaml.InsertMode.Before,
                "a",
                null
              )),
              yaml(
                """
                  # header
                  - a # A
                  - b
                  """,
                """
                  # header
                  - x
                  - y
                  - a # A
                  - b
                  """
              )
            );
        }

        @Test
        void keepWindowsLineEndings() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list: [{ name: b }, c]
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                "list:\r\n  - name: a\r\n",
                "list:\r\n  - name: a\r\n  - { name: b }\r\n  - c\r\n"
              )
            );
        }
    }

    @Nested
    class InsertBlockScalarIntoEmptyFlowSequence {
        @Test
        void mappings() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list:
                    - name: a
                      run: |
                        one
                          two
                      v: 1
                    - name: b
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list: []
                  other: 1
                  """,
                """
                  list:
                    - name: a
                      run: |
                        one
                          two
                      v: 1
                    - name: b
                  other: 1
                  """
              )
            );
        }

        @Test
        void scalars() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list:
                    - |
                      one
                        two
                    - x
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list: []
                  other: 1
                  """,
                """
                  list:
                    - |
                      one
                        two
                    - x
                  other: 1
                  """
              )
            );
        }

        @Test
        void keepTrailingComment() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  list:
                    - name: a
                      run: |
                        one
                          two
                      v: 1
                    - name: b
                  """,
                false,
                "name",
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  list: [] # about list
                  other: 1
                  """,
                """
                  list: # about list
                    - name: a
                      run: |
                        one
                          two
                      v: 1
                    - name: b
                  other: 1
                  """
              )
            );
        }

        @Test
        void documentRoot() {
            rewriteRun(
              spec -> spec.recipe(new MergeYaml(
                "$",
                //language=yaml
                """
                  - |
                    one
                  - x
                  """,
                false,
                null,
                null,
                null,
                null,
                null
              )),
              yaml(
                """
                  []
                  """,
                """
                  - |
                    one
                  - x
                  """
              )
            );
        }
    }
}
