/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.gradle.trait;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.Assertions.settingsGradle;

class ExtraPropertyTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher()
          .asVisitor(prop -> SearchResult.found(prop.getTree()))));
    }

    @DocumentExample
    @Test
    void findsAllSyntaxForms() {
        rewriteRun(
          buildGradle(
            """
              def varProperty = "value1"

              ext {
                  blockProperty = "value2"
              }

              ext.fieldProperty = "value3"

              ext.set("setProperty", "value4")

              ext.mapProperty = [entry: "value5"]
              """,
            """
              def /*~~>*/varProperty = "value1"

              ext {
                  /*~~>*/blockProperty = "value2"
              }

              /*~~>*/ext.fieldProperty = "value3"

              /*~~>*/ext.set("setProperty", "value4")

              ext.mapProperty = [/*~~>*/entry: "value5"]
              """
          )
        );
    }

    @Test
    void matchesSpecificProperty() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher()
            .propertyName("targetProperty")
            .asVisitor(prop -> SearchResult.found(prop.getTree())))),
          buildGradle(
            """
              ext {
                  targetProperty = "found"
                  otherProperty = "not found"
              }
              """,
            """
              ext {
                  /*~~>*/targetProperty = "found"
                  otherProperty = "not found"
              }
              """
          )
        );
    }

    @Test
    void updatesPropertyValue() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher()
            .propertyName("myVersion")
            .matchVariableDeclarations(false)
            .asVisitor((prop, ctx) -> prop.withValue("2.0.0").getTree()))),
          buildGradle(
            """
              ext {
                  myVersion = "1.0.0"
              }
              """,
            """
              ext {
                  myVersion = "2.0.0"
              }
              """
          )
        );
    }

    @Test
    void updatesSetSyntax() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher()
            .propertyName("myVersion")
            .matchVariableDeclarations(false)
            .asVisitor((prop, ctx) -> prop.withValue("2.0.0").getTree()))),
          buildGradle(
            """
              ext.set("myVersion", "1.0.0")
              """,
            """
              ext.set("myVersion", "2.0.0")
              """
          )
        );
    }

    @Test
    void updatesFieldAccessSyntax() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher()
            .propertyName("myVersion")
            .matchVariableDeclarations(false)
            .asVisitor((prop, ctx) -> prop.withValue("2.0.0").getTree()))),
          buildGradle(
            """
              ext.myVersion = "1.0.0"
              """,
            """
              ext.myVersion = "2.0.0"
              """
          )
        );
    }

    @Test
    void updatesVariableDeclaration() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher()
            .propertyName("myVersion")
            .matchVariableDeclarations(true)
            .asVisitor((prop, ctx) -> prop.withValue("2.0.0").getTree()))),
          buildGradle(
            """
              def myVersion = "1.0.0"
              """,
            """
              def myVersion = "2.0.0"
              """
          )
        );
    }

    @Test
    void findsExtSubscriptAccess() {
        rewriteRun(
          buildGradle(
            """
              ext['jackson.version'] = "2.13.3"
              """,
            """
              /*~~>*/ext['jackson.version'] = "2.13.3"
              """
          )
        );
    }

    @Test
    void updatesExtSubscriptAccess() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher()
            .propertyName("jackson.version")
            .matchVariableDeclarations(false)
            .asVisitor((prop, ctx) -> prop.withValue("2.15.0").getTree()))),
          buildGradle(
            """
              ext['jackson.version'] = "2.13.3"
              """,
            """
              ext['jackson.version'] = "2.15.0"
              """
          )
        );
    }

    @Test
    void findsSetMethodInsideExtBlock() {
        rewriteRun(
          buildGradle(
            """
              ext {
                  set('jackson.version', "2.13.3")
              }
              """,
            """
              ext {
                  /*~~>*/set('jackson.version', "2.13.3")
              }
              """
          )
        );
    }

    @Test
    void updatesSetMethodInsideExtBlock() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher()
            .propertyName("jackson.version")
            .matchVariableDeclarations(false)
            .asVisitor((prop, ctx) -> prop.withValue("2.15.0").getTree()))),
          buildGradle(
            """
              ext {
                  set('jackson.version', "2.13.3")
              }
              """,
            """
              ext {
                  set('jackson.version', "2.15.0")
              }
              """
          )
        );
    }

    @Test
    void matchesSpecificSubscriptProperty() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher()
            .propertyName("jackson.version")
            .asVisitor(prop -> SearchResult.found(prop.getTree())))),
          buildGradle(
            """
              ext['jackson.version'] = "2.13.3"
              ext['guava.version'] = "30.0-jre"
              ext.jackson = [version: "2.13.3"]
              """,
            """
              /*~~>*/ext['jackson.version'] = "2.13.3"
              ext['guava.version'] = "30.0-jre"
              ext.jackson = [version: "2.13.3"]
              """
          )
        );
    }

    @Test
    void updatesKotlinExtraSubscriptAccess() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher()
            .propertyName("jackson.version")
            .asVisitor((prop, ctx) -> prop.withValue("2.15.0").getTree()))),
          buildGradleKts(
            """
              extra["jackson.version"] = "2.13.3"
              extra["guava.version"] = "30.0-jre"
              extra.set("guava.version", "30.0-jre")
              """,
            """
              extra["jackson.version"] = "2.15.0"
              extra["guava.version"] = "30.0-jre"
              extra.set("guava.version", "30.0-jre")
              """
          )
        );
    }

    @Test
    void updatesKotlinExtraDelegate() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher()
            .propertyName("jacksonVersion")
            .matchVariableDeclarations(false)
            .asVisitor((prop, ctx) -> prop.withValue("2.15.0").getTree()))),
          buildGradleKts(
            """
              val jacksonVersion by extra("2.13.3")
              val guavaVersion by extra("30.0-jre")
              val lazyVersion by extra { "1.0" }
              """,
            """
              val jacksonVersion by extra("2.15.0")
              val guavaVersion by extra("30.0-jre")
              val lazyVersion by extra { "1.0" }
              """
          )
        );
    }

    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
      def libVersion = '1.0'                                   | libVersion
      ext.libVersion = '1.0'                                   | libVersion
      `ext {
          libVersion = '1.0'
      }`                                                       | libVersion
      ext['libVersion'] = '1.0'                                | libVersion
      ext.set('libVersion', '1.0')                             | libVersion
      `ext {
          set('libVersion', '1.0')
      }`                                                       | libVersion
      project.ext.libVersion = '1.0'                           | libVersion
      ext.versions = [lib: '1.0']                              | versions / lib
      ext.versions = ['lib': '1.0']                            | versions / lib
      `ext {
          versions = [lib: '1.0']
      }`                                                       | versions / lib
      def versions = [lib: '1.0']                              | versions / lib
      ext['versions'] = [lib: '1.0']                           | versions / lib
      ext.deps = [versions: [lib: '1.0']]                      | deps / versions / lib
      ext['versions.lib'] = '1.0'                              | versions.lib
      subprojects { it.ext.libVersion = '1.0' }                | libVersion
      subprojects { p -> p.ext.libVersion = '1.0' }            | libVersion
      `class Versions {
          static final String lib = '1.0'
      }`                                                       | Versions / lib
      """)
    @ParameterizedTest
    void namesGroovyDeclarationByLookupPath(String declaration, String path) {
        assertThat(declaredProperties(buildGradle(declaration))).containsExactly(path);
    }

    @Test
    void namesExtraPropertyOfGradleAfterGradle() {
        assertThat(declaredProperties(settingsGradle("gradle.ext.libVersion = '1.0'"))).containsExactly("gradle / libVersion");
    }

    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
      val libVersion = "1.0"                                   | libVersion
      val libVersion by extra("1.0")                           | libVersion
      extra["libVersion"] = "1.0"                              | libVersion
      extra.set("libVersion", "1.0")                           | libVersion
      extra["versions.lib"] = "1.0"                            | versions.lib
      `class Versions {
          companion object {
              const val lib = "1.0"
          }
      }`                                                       | Versions / lib
      `object Versions {
          const val lib = "1.0"
      }`                                                       | Versions / lib
      """)
    @ParameterizedTest
    void namesKotlinDeclarationByLookupPath(String declaration, String path) {
        assertThat(declaredProperties(buildGradleKts(declaration))).containsExactly(path);
    }

    @Test
    void doesNotSeeEntriesOfKotlinMapOf() {
        assertThat(declaredProperties(buildGradleKts("val versions = mapOf(\"lib\" to \"1.0\")"))).isEmpty();
    }

    private Set<String> declaredProperties(SourceSpecs script) {
        Set<String> found = ConcurrentHashMap.newKeySet();
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new ExtraProperty.Matcher().asVisitor(property -> {
              found.add(String.join(" / ", property.getPath().getSegments()));
              return property.getTree();
          }))),
          script
        );
        return found;
    }
}
