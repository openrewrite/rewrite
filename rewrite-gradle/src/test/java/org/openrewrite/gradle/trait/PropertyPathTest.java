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
package org.openrewrite.gradle.trait;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;

/**
 * Each reference is read as the property Gradle looks it up by, which was checked against Gradle 8.14.4.
 */
class PropertyPathTest implements RewriteTest {

    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
      implementation "com.example:lib:$libVersion"                                      | libVersion
      implementation "com.example:lib:${libVersion}"                                    | libVersion
      implementation "com.example:lib:${project.libVersion}"                            | libVersion
      implementation "com.example:lib:${rootProject.libVersion}"                        | libVersion
      implementation "com.example:lib:${project.ext.libVersion}"                        | libVersion
      implementation "com.example:lib:${rootProject.ext.libVersion}"                    | libVersion
      implementation "com.example:lib:${property('libVersion')}"                        | libVersion
      implementation "com.example:lib:${findProperty('libVersion')}"                    | libVersion
      implementation "com.example:lib:${project.properties['libVersion']}"              | libVersion
      implementation "com.example:lib:${project.ext['libVersion']}"                     | libVersion
      implementation "com.example:lib:${project['libVersion']}"                         | libVersion
      implementation 'com.example:lib:' + libVersion                                    | libVersion
      implementation 'com.example:lib:' + project.libVersion                            | libVersion
      implementation group: 'com.example', name: 'lib', version: libVersion             | libVersion
      implementation group: 'com.example', name: 'lib', version: "${libVersion}"        | libVersion
      implementation('com.example', 'lib', libVersion)                                  | libVersion
      implementation "com.example:lib:${versions.lib}"                                  | versions / lib
      implementation "com.example:lib:${versions['lib']}"                               | versions / lib
      implementation "com.example:lib:${rootProject.ext.versions.lib}"                  | versions / lib
      implementation "com.example:lib:${project.ext['versions'].lib}"                   | versions / lib
      implementation 'com.example:lib:' + versions.lib                                  | versions / lib
      implementation group: 'com.example', name: 'lib', version: versions.lib           | versions / lib
      implementation "com.example:lib:${deps.versions.lib}"                             | deps / versions / lib
      implementation "com.example:lib:${property('versions.lib')}"                      | versions.lib
      implementation "com.example:lib:${project.ext['versions.lib']}"                   | versions.lib
      implementation "com.example:lib:${project.properties['versions.lib']}"            | versions.lib
      implementation "com.example:lib:${gradle.ext.libVersion}"                         | gradle / libVersion
      implementation "com.example:lib:${gradle.libVersion}"                             | gradle / libVersion
      implementation "com.example:lib:${Versions.lib}"                                  | Versions / lib
      implementation "com.example:lib:${project.ext.properties['libVersion']}"          | libVersion
      implementation "com.example:lib:${project.properties.libVersion}"                 | libVersion
      implementation group: 'com.example', name: 'lib', version: project(':lib').ext['libVersion'] | libVersion
      implementation "com.example:lib:${project.version}"                               | project / version
      implementation "com.example:lib:${project(':core').version}"                      | project(':core').version
      implementation "com.example:lib:29.${libVersion}"                                 | "com.example:lib:29.${libVersion}"
      implementation 'com.example:lib:1.' + libVersion                                  | 'com.example:lib:1.' + libVersion
      implementation 'com.example:lib:' + libVersion()                                  | libVersion()
      implementation platform('com.example:bom:' + versions.lib)                        | versions / lib
      implementation "com.example:lib:$version"                                         | version
      implementation "com.example:lib:1.0"                                              | ``
      """)
    @ParameterizedTest
    void readsGroovyReference(String dependency, String path) {
        assertThat(versionProperties(false, dependency)).containsExactlyInAnyOrder(path.isEmpty() ? new String[0] : new String[]{path});
    }

    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
      implementation("com.example:lib:$libVersion")                                     | libVersion
      implementation("com.example:lib:${libVersion}")                                   | libVersion
      implementation("com.example:lib:${Versions.lib}")                                 | Versions / lib
      implementation("com.example:lib:${project.extra["libVersion"]}")                  | libVersion
      implementation("com.example:lib:${rootProject.extra["libVersion"]}")              | libVersion
      implementation("com.example:lib:${property("libVersion")}")                       | libVersion
      implementation("com.example:lib:${findProperty("libVersion")}")                   | libVersion
      implementation("com.example:lib:${project.property("libVersion")}")               | libVersion
      implementation("com.example:lib:${properties["libVersion"]}")                     | libVersion
      implementation("com.example:lib:${property("versions.lib")}")                     | versions.lib
      implementation("com.example", "lib", libVersion)                                  | libVersion
      implementation("com.example:lib:${project.version}")                              | project / version
      implementation("com.example:lib:29.${Versions.lib}")                              | "com.example:lib:29.${Versions.lib}"
      implementation("com.example:lib:${Versions.Companion.lib}")                       | Versions / lib
      """)
    @ParameterizedTest
    void readsKotlinReference(String dependency, String path) {
        assertThat(versionProperties(true, dependency)).containsExactly(path);
    }

    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
      Build_gradle.Versions.lib           | object Versions { const val lib = "1.0" }                     | lib             | Versions / lib
      Build_gradle.Versions.*             | object Versions { const val lib = "1.0" }                     | lib             | Versions / lib
      Build_gradle.Versions.Companion.lib | class Versions { companion object { const val lib = "1.0" } } | lib             | Versions / lib
      Build_gradle.Versions.lib           | object Versions { const val lib = "1.0" }                     | property("lib") | lib
      """)
    @ParameterizedTest
    void readsKotlinReferenceInScriptWithImport(String imported, String declaration, String reference, String path) {
        assertThat(versionProperties(buildGradleKts(
          """
            import %s

            plugins {
                java
            }

            %s

            dependencies {
                implementation("com.example:lib:${%s}")
            }
            """.formatted(imported, declaration, reference)
        ))).containsExactly(path);
    }

    @Test
    void readsEveryConcatenationOfOneCall() {
        assertThat(versionProperties(false, "implementation 'com.example:lib:' + versions.lib, 'com.example:other:' + otherVersion"))
          .containsExactlyInAnyOrder("versions / lib", "otherVersion");
    }

    private Set<String> versionProperties(SourceSpecs script) {
        Set<String> found = ConcurrentHashMap.newKeySet();
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> GradleMultiDependency.matcher().asVisitor((multiDependency, ctx) -> {
              multiDependency.forEach(dep -> {
                  PropertyPath property = dep.getVersionProperty();
                  if (property != null) {
                      found.add(String.join(" / ", property.getSegments()));
                  }
              });
              return multiDependency.getTree();
          }))),
          script
        );
        return found;
    }

    private Set<String> versionProperties(boolean kotlin, String dependency) {
        String script = (kotlin ? "plugins {\n    java\n}\n" : "plugins {\n    id 'java'\n}\n") +
                        "dependencies {\n    " + dependency + "\n}\n";
        return versionProperties(kotlin ? buildGradleKts(script) : buildGradle(script));
    }
}
