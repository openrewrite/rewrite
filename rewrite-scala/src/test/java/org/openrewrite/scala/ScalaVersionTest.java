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
package org.openrewrite.scala;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.ObjectMappers;
import org.openrewrite.java.JavaParser;
import org.openrewrite.scala.marker.ScalaVersion;
import org.openrewrite.scala.tree.S;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.Tree.randomId;

class ScalaVersionTest {
    @ParameterizedTest
    @CsvSource({"2.13.14, 2, 13", "3.3.4, 3, 3", "3.6.0-RC1, 3, 6", "3.6.0-bin-SNAPSHOT, 3, 6",
      "3, 3, -1", "unknown, -1, -1", "999999999999.1, -1, 1", "3.invalid, 3, -1"})
    void versionComponents(String version, int major, int minor) {
        // given
        ScalaVersion marker = new ScalaVersion(randomId(), version);

        // when
        int actualMajor = marker.getMajorVersion();
        int actualMinor = marker.getMinorVersion();

        // then
        assertThat(actualMajor).isEqualTo(major);
        assertThat(actualMinor).isEqualTo(minor);
        assertThat(marker.getVersion()).isEqualTo(version);
    }

    @ParameterizedTest
    @CsvSource({"2.13.14, 2, 13", "3.3.4, 3, 3"})
    void builderVersionIsAttachedToEveryCompilationUnit(String version, int major, int minor) {
        // given
        ScalaParser parser = ScalaParser.builder().scalaVersion(version).build();

        // when
        List<SourceFile> parsed = parser.parse("object A", "object B").toList();

        // then
        assertThat(parsed).hasSize(2).allSatisfy(source -> {
            assertThat(source).isInstanceOf(S.CompilationUnit.class);
            assertThat(source.getMarkers().findFirst(ScalaVersion.class)).hasValueSatisfying(marker -> {
                assertThat(marker.getVersion()).isEqualTo(version);
                assertThat(marker.getMajorVersion()).isEqualTo(major);
                assertThat(marker.getMinorVersion()).isEqualTo(minor);
                assertThat(marker.getSourceDialect()).isNull();
            });
        });
        assertThat(parsed.get(0).printAll()).isEqualTo("object A");
        assertThat(parsed.get(1).printAll()).isEqualTo("object B");
    }

    @Test
    void sourceDialectIsIndependentOfCompilerVersion() {
        // given
        ScalaParser parser = ScalaParser.builder().scalaVersion("2.13.14").sourceDialect("3").build();

        // when
        SourceFile source = parser.parse("object A").findFirst().orElseThrow();

        // then
        assertThat(source.getMarkers().findFirst(ScalaVersion.class)).hasValueSatisfying(marker -> {
            assertThat(marker.getVersion()).isEqualTo("2.13.14");
            assertThat(marker.getSourceDialect()).isEqualTo("3");
        });
    }

    @Test
    void unknownVersionHasNoMarkerEvenWithRuntimeScalaLibraries() {
        // given
        ScalaParser parser = ScalaParser.builder().classpath(JavaParser.runtimeClasspath()).build();

        // when
        SourceFile source = parser.parse("object A").findFirst().orElseThrow();

        // then
        assertThat(source).isInstanceOf(S.CompilationUnit.class);
        assertThat(source.getMarkers().findFirst(ScalaVersion.class)).isEmpty();
    }

    @Test
    void builderTrimsVersionAndDialect() {
        // given
        ScalaParser parser = ScalaParser.builder().scalaVersion(" 2.13.14 ").sourceDialect(" 3 ").build();

        // when
        SourceFile source = parser.parse("object A").findFirst().orElseThrow();

        // then
        assertThat(source.getMarkers().findFirst(ScalaVersion.class)).hasValueSatisfying(marker -> {
            assertThat(marker.getVersion()).isEqualTo("2.13.14");
            assertThat(marker.getMajorVersion()).isEqualTo(2);
            assertThat(marker.getMinorVersion()).isEqualTo(13);
            assertThat(marker.getSourceDialect()).isEqualTo("3");
        });
    }

    @Test
    void blankVersionHasNoMarker() {
        // given
        ScalaParser parser = ScalaParser.builder().scalaVersion("  ").build();

        // when
        SourceFile source = parser.parse("object A").findFirst().orElseThrow();

        // then
        assertThat(source).isInstanceOf(S.CompilationUnit.class);
        assertThat(source.getMarkers().findFirst(ScalaVersion.class)).isEmpty();
    }

    @Test
    void defaultParserHasNoVersionMarker() {
        // given
        ScalaParser parser = ScalaParser.builder().build();

        // when
        SourceFile source = parser.parse("object A").findFirst().orElseThrow();

        // then
        assertThat(source).isInstanceOf(S.CompilationUnit.class);
        assertThat(source.getMarkers().findFirst(ScalaVersion.class)).isEmpty();
    }

    @Test
    void copiedAndClonedBuildersPreserveVersionAndDialect() {
        // given
        ScalaParser.Builder builder = ScalaParser.builder().scalaVersion("2.13.14").sourceDialect("3");
        List<ScalaParser.Builder> copies = List.of(ScalaParser.builder(builder), builder.clone());

        // when
        builder.scalaVersion("3.3.4").sourceDialect(null);
        List<SourceFile> parsed = copies.stream()
          .flatMap(copy -> copy.build().parse("object A"))
          .toList();

        // then
        assertThat(parsed).hasSize(2).allSatisfy(source ->
          assertThat(source.getMarkers().findFirst(ScalaVersion.class)).hasValueSatisfying(marker -> {
              assertThat(marker.getVersion()).isEqualTo("2.13.14");
              assertThat(marker.getSourceDialect()).isEqualTo("3");
          }));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"3", "3-cross", "3.6-migration"})
    void markerSurvivesSerialization(String dialect) throws Exception {
        // given
        ScalaVersion marker = new ScalaVersion(randomId(), "2.13.14", dialect);
        ObjectMapper mapper = ObjectMappers.propertyBasedMapper(null);

        // when
        String json = mapper.writeValueAsString(marker);
        ScalaVersion restored = mapper.readValue(json, ScalaVersion.class);

        // then
        assertThat(restored).isEqualTo(marker);
        assertThat(restored.getId()).isEqualTo(marker.getId());
        assertThat(restored.getSourceDialect()).isEqualTo(dialect);
    }

    @Test
    void dialectRequiresAVersion() {
        // given
        ScalaParser.Builder builder = ScalaParser.builder().sourceDialect("3");

        // when
        // then
        assertThatThrownBy(builder::build)
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("A Scala version is required when a source dialect is configured");
    }
}
