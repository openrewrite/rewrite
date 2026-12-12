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
package org.openrewrite.scala.search;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Preconditions;
import org.openrewrite.Tree;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.scala.ScalaParser;
import org.openrewrite.scala.marker.ScalaVersion;
import org.openrewrite.scala.tree.S;

import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.Tree.randomId;

class UsesScalaVersionTest {
    private static S.CompilationUnit source;

    @BeforeAll
    static void parseSource() {
        source = (S.CompilationUnit) ScalaParser.builder().build().parse("object A").findFirst().orElseThrow();
    }

    @ParameterizedTest
    @CsvSource({"2.13.14, 2, 2, true", "3.3.4, 2, 2, false", "2.13.14, 3, 3, false",
      "3.3.4, 3, 3, true", "2.13.14, 2, 3, true", "3.3.4, 2, 3, true",
      "unknown, 2, 3, false", "3.3.4, 3, 2, false",
      "2.12.20, 2.12, 2.12, true", "2.13.14, 2.12, 2.12, false", "2.11.12, 2.12, 2.13, false",
      "2.12.20, 2.12, 2.13, true", "2.13.14, 2.12, 2.13, true", "3.3.4, 2.12, 2.13, false",
      "2.13.14, 2.13, 3, true", "3.7.1, 2.13, 3, true", "2.12.20, 2.13, 3, false",
      "3.3.4, 3.3, 3.3, true", "3.4.0, 3.3, 3.3, false", "3.10.0, 3.4, 3.10, true",
      "3, 3.3, 3.4, false", "3, 3, 3, true"})
    void inclusiveVersionRange(String version, String min, String max, boolean matches) {
        // given
        S.CompilationUnit cu = source.withMarkers(source.getMarkers().add(new ScalaVersion(randomId(), version)));
        UsesScalaVersion<ExecutionContext> visitor = new UsesScalaVersion<>(min, max);

        // when
        S.CompilationUnit result = (S.CompilationUnit) visitor.visitNonNull(cu, new InMemoryExecutionContext());

        // then
        assertThat(result.getMarkers().findFirst(SearchResult.class).isPresent()).isEqualTo(matches);
        if (!matches) {
            assertThat(result).isSameAs(cu);
        }
    }

    @ParameterizedTest
    @CsvSource({"2.13.14, 3, false", "3.3.4, 3, true", "4.0.0, 3, true",
      "2.12.20, 2.13, false", "2.13.0, 2.13, true", "3.0.0, 2.13, true",
      "3.3.4, 3.4, false", "3.4.0-RC1, 3.4, true"})
    void singleArgumentIsAMinimum(String version, String min, boolean matches) {
        // given
        S.CompilationUnit cu = source.withMarkers(source.getMarkers().add(new ScalaVersion(randomId(), version)));
        UsesScalaVersion<ExecutionContext> visitor = new UsesScalaVersion<>(min);

        // when
        S.CompilationUnit result = (S.CompilationUnit) visitor.visitNonNull(cu, new InMemoryExecutionContext());

        // then
        assertThat(result.getMarkers().findFirst(SearchResult.class).isPresent()).isEqualTo(matches);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "two", "2.13.14", "-1", "2.x", "99999999999"})
    void rejectsMalformedBounds(String bound) {
        // when
        // then
        assertThatThrownBy(() -> new UsesScalaVersion<>(bound))
          .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unknownVersionDoesNotMatch() {
        // given
        UsesScalaVersion<ExecutionContext> visitor = new UsesScalaVersion<>("2");

        // when
        S.CompilationUnit result = (S.CompilationUnit) visitor.visitNonNull(source, new InMemoryExecutionContext());

        // then
        assertThat(result).isSameAs(source);
    }

    @ParameterizedTest
    @CsvSource({"2.13.14, true", "3.3.4, false"})
    void gatesARecipeVisitor(String version, boolean matches) {
        // given
        S.CompilationUnit cu = source.withMarkers(source.getMarkers().add(new ScalaVersion(randomId(), version, "3")));
        var visitor = Preconditions.check(new UsesScalaVersion<>("2", "2"), new ScalaIsoVisitor<ExecutionContext>() {
            @Override
            public S.CompilationUnit visitCompilationUnit(S.CompilationUnit compilationUnit, ExecutionContext ctx) {
                return compilationUnit.withSourcePath(Paths.get("Matched.scala"));
            }
        });

        // when
        Tree result = visitor.visit(cu, new InMemoryExecutionContext());

        // then
        assertThat(result).isInstanceOfSatisfying(S.CompilationUnit.class, after -> {
            assertThat(after.getSourcePath()).isEqualTo(matches ? Paths.get("Matched.scala") : cu.getSourcePath());
            assertThat(after.getMarkers().findFirst(SearchResult.class)).isEmpty();
        });
    }
}
