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
package org.openrewrite.yaml;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.yaml.tree.Yaml;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TemplateActionsTest {

    @Test
    void ingressTemplate() {
        Yaml.Documents file = parse(
          """
            {{- if .Values.ingress.enabled }}
            {{- $fullName := include "chart.fullname" . }}
            apiVersion: networking.k8s.io/v1
            kind: Ingress
            metadata:
              name: {{ $fullName }}
            spec:
              rules:
                - host: {{ .Values.ingress.host | quote }}
            {{- end }}
            """
        );
        assertThat(TemplateActions.contains(file)).isTrue();
        assertThat(TemplateActions.onlyInScalarValues(file)).isTrue();
        assertThat(TemplateActions.onlyInScalarValues(file.getDocuments().get(0))).isTrue();
        assertThat(TemplateActions.inValue(entry(file, "name"))).isTrue();
        assertThat(TemplateActions.inValue(entry(file, "kind"))).isFalse();
        assertThat(TemplateActions.inValue(entry(file, "spec"))).isTrue();
    }

    @Test
    void conditionalEntry() {
        Yaml.Documents file = parse(
          """
            spec:
              rules: []
              {{- if .Values.defaultBackend }}
              backend:
                serviceName: svc
              {{- end }}
            status: ok
            """
        );
        assertThat(TemplateActions.contains(file)).isTrue();
        assertThat(TemplateActions.onlyInScalarValues(file)).isFalse();
        assertThat(TemplateActions.inPrefix(entry(file, "backend"))).isTrue();
        assertThat(TemplateActions.inValue(entry(file, "backend"))).isFalse();
        assertThat(TemplateActions.onlyInScalarValues(entry(file, "backend"))).isTrue();
        assertThat(TemplateActions.inPrefix(entry(file, "status"))).isTrue();
        assertThat(TemplateActions.inPrefix(entry(file, "rules"))).isFalse();
        assertThat(TemplateActions.onlyInScalarValues(entry(file, "spec"))).isFalse();
    }

    @Test
    void templateOutputtingEntries() {
        Yaml.Documents file = parse(
          """
            metadata:
              labels: {{- include "chart.labels" . | nindent 4 }}
                app: web
            """
        );
        assertThat(TemplateActions.onlyInScalarValues(file)).isFalse();
        assertThat(TemplateActions.inPrefix(entry(file, "app"))).isTrue();
    }

    @Test
    void templateOutputtingTheRestOfADocument() {
        Yaml.Documents file = parse(
          """
            metadata:
              name: web
            {{- include "chart.extra" . }}
            """
        );
        assertThat(TemplateActions.onlyInScalarValues(file)).isFalse();
    }

    @Test
    void templatedKey() {
        Yaml.Documents file = parse(
          """
            data:
              {{ .Values.key }}: value
            """
        );
        assertThat(TemplateActions.contains(file)).isTrue();
        assertThat(TemplateActions.onlyInScalarValues(file)).isFalse();
    }

    @Test
    void templatesInsideABlockScalar() {
        Yaml.Documents file = parse(
          """
            data:
              config.yaml: |
                {{- if .Values.debug }}
                level: debug
                {{- end }}
            """
        );
        assertThat(TemplateActions.onlyInScalarValues(file)).isTrue();
        assertThat(TemplateActions.inValue(entry(file, "config.yaml"))).isTrue();
    }

    @Test
    void wrappedSecondDocument() {
        Yaml.Documents file = parse(
          """
            kind: A
            ---
            {{- if .Values.b }}
            kind: B
            image: {{ .Values.image }}
            {{- end }}
            """
        );
        assertThat(TemplateActions.onlyInScalarValues(file)).isTrue();
        assertThat(TemplateActions.contains(file.getDocuments().get(0))).isFalse();
        assertThat(TemplateActions.contains(file.getDocuments().get(1))).isTrue();
    }

    @Test
    void gitHubActionsExpressionsAreNotTemplates() {
        Yaml.Documents file = parse(
          """
            jobs:
              build:
                runs-on: ${{ matrix.os }}
                steps:
                  - run: echo ${{ github.ref }}
            """
        );
        assertThat(TemplateActions.contains(file)).isFalse();
        assertThat(TemplateActions.onlyInScalarValues(file)).isTrue();
    }

    @Test
    void actionsInCommentsAreRenderedToo() {
        Yaml.Documents file = parse(
          """
            # {{ .Values.note }}
            kind: A
            """
        );
        assertThat(TemplateActions.contains(file)).isTrue();
        assertThat(TemplateActions.inValue(file.getDocuments().get(0).getBlock())).isFalse();
        assertThat(TemplateActions.contains(parse("kind: A\n"))).isFalse();
    }

    @Test
    void searchResultMarkersAreNotTemplates() {
        Yaml.Documents file = parse("kind: A\n");
        Yaml.Documents marked = file.withDocuments(List.of(SearchResult.found(file.getDocuments().get(0))));
        assertThat(TemplateActions.contains(marked)).isFalse();
    }

    private static Yaml.Documents parse(@Language("yml") String yaml) {
        return (Yaml.Documents) YamlParser.builder().build()
          .parse(new InMemoryExecutionContext(t -> {
              throw new AssertionError(t);
          }), yaml)
          .findFirst()
          .orElseThrow();
    }

    private static Yaml.Mapping.Entry entry(Yaml.Documents file, String key) {
        List<Yaml.Mapping.Entry> found = new ArrayList<>();
        new YamlIsoVisitor<Integer>() {
            @Override
            public Yaml.Mapping.Entry visitMappingEntry(Yaml.Mapping.Entry entry, Integer p) {
                if (key.equals(entry.getKey().getValue())) {
                    found.add(entry);
                }
                return super.visitMappingEntry(entry, p);
            }
        }.visit(file, 0);
        return found.get(0);
    }
}
