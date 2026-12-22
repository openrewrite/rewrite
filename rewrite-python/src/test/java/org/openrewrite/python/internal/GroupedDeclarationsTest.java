/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.python.internal;

import org.junit.jupiter.api.Test;
import org.openrewrite.python.internal.GroupedDeclarations.Declaration;
import org.openrewrite.python.internal.pdmlock.PdmProjection;
import org.openrewrite.python.internal.poetrylock.PoetryProjection;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;

class GroupedDeclarationsTest {

    @Test
    void includedGroupsDeclareWhatTheyInclude() {
        String groups = """
          [dependency-groups]
          dev = ["toml"]
          all = [{include-group = "Dev"}, "tabulate"]
          every = [{include-group = "all"}]
          """;
        assertThat(pdm(groups)).isEqualTo("all: tabulate, toml; dev: toml; every: tabulate, toml");
        assertThat(groups(GroupedDeclarations.poetry(PoetryProjection.of(parse(groups)))))
          .isEqualTo("all: tabulate, toml; dev: toml; every: tabulate, toml");
    }

    @Test
    void poetryGroupsIncludeOthers() {
        assertThat(groups(GroupedDeclarations.poetry(PoetryProjection.of(parse("""
          [tool.poetry.group.dev.dependencies]
          toml = "0.10.2"
          [tool.poetry.group.all]
          include-groups = ["dev"]
          [tool.poetry.group.all.dependencies]
          tabulate = "0.9.0"
          """))))).isEqualTo("all: tabulate, toml; dev: toml");
    }

    @Test
    void pdmReadsTheProjectItselfAsItsOwnDeclarations() {
        assertThat(pdm("""
          [project]
          name = "My.Demo"
          dependencies = ["click"]
          [project.optional-dependencies]
          x = ["toml"]
          y = ["my-demo[x]", "tabulate"]
          [dependency-groups]
          fix = ["my-demo>=0.1"]
          """)).isEqualTo("default: click; fix: click; x: toml; y: tabulate, toml");
    }

    @Test
    void aGroupThatIncludesAnUndeclaredOneIsNamed() {
        String own = """
          [project]
          name = "demo"
          [project.optional-dependencies]
          x = ["demo[dev]"]
          [dependency-groups]
          dev = ["toml"]
          all = ["demo[dev,x,tooling]"]
          """;
        assertThat(GroupedDeclarations.pdm(PdmProjection.of(parse(own))).getUndeclaredIncludes().values())
          .containsExactly("group all includes tooling, which is not declared", "group x includes dev, which is not declared");
        assertThat(GroupedDeclarations.poetry(PoetryProjection.of(parse("""
          [dependency-groups]
          all = [{include-group = "tooling"}]
          """))).getUndeclaredIncludes()).containsOnlyKeys("all");
    }

    private static String pdm(String pyproject) {
        return groups(GroupedDeclarations.pdm(PdmProjection.of(parse(pyproject))));
    }

    private static String groups(GroupedDeclarations declarations) {
        return declarations.getDeclarations().stream().map(Declaration::getGroup).distinct().sorted()
          .map(group -> group + ": " + declarations.getDeclarations().stream()
            .filter(declared -> declared.getGroup().equals(group)).map(Declaration::getName).sorted().collect(joining(", ")))
          .collect(joining("; "));
    }

    private static Toml.Document parse(String pyproject) {
        return (Toml.Document) new TomlParser().parse(pyproject).findFirst().orElseThrow();
    }
}
