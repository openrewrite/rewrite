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
package org.openrewrite.maven.internal.resolution;

import org.apache.maven.model.Dependency;
import org.apache.maven.model.DependencyManagement;
import org.apache.maven.model.Exclusion;
import org.apache.maven.model.InputLocation;
import org.apache.maven.model.Model;
import org.eclipse.aether.util.artifact.DefaultArtifactTypeRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CollectedModelTest {

    @Test
    void keepsWhatCollectionReadsWithoutLocations() {
        // given
        Model effective = new Model();
        effective.setGroupId("org.example");
        effective.setArtifactId("app");
        effective.setVersion("1");
        effective.setPackaging("pom");
        effective.addDependency(dependency("direct"));
        effective.setDependencyManagement(new DependencyManagement());
        effective.getDependencyManagement().addDependency(dependency("managed"));

        // when
        Model collected = DefaultMavenResolution.collectedModel(effective);

        // then
        assertThat(collected.getId()).isEqualTo(effective.getId());
        assertThat(collected.getPackaging()).isEqualTo("pom");
        DefaultArtifactTypeRegistry types = new DefaultArtifactTypeRegistry();
        assertThat(DependencyConversions.toAether(collected.getDependencies(), types))
                .usingRecursiveComparison()
                .isEqualTo(DependencyConversions.toAether(effective.getDependencies(), types));
        assertThat(DependencyConversions.managedOf(collected, types))
                .usingRecursiveComparison()
                .isEqualTo(DependencyConversions.managedOf(effective, types));
        assertThat(collected.getDependencies().get(0).getLocation("version")).isNull();
        assertThat(collected.getDependencyManagement().getDependencies().get(0).getLocation("version")).isNull();
    }

    private static Dependency dependency(String artifactId) {
        Dependency dependency = new Dependency();
        dependency.setGroupId("org.example");
        dependency.setArtifactId(artifactId);
        dependency.setVersion("2");
        dependency.setType("zip");
        dependency.setClassifier("tests");
        dependency.setScope("system");
        dependency.setSystemPath("/lib/" + artifactId + ".zip");
        dependency.setOptional("true");
        Exclusion exclusion = new Exclusion();
        exclusion.setGroupId("org.excluded");
        exclusion.setArtifactId("excluded");
        dependency.addExclusion(exclusion);
        dependency.setLocation("version", new InputLocation(1, 1));
        return dependency;
    }
}
