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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpUrlConnectionSender;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.openrewrite.maven.internal.RawPom;
import org.openrewrite.maven.tree.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link PomToModelConverter}: a synthetic {@code Pom.builder()} graph carries into the shaded {@link Model} exactly
 * what it holds, and — through {@link ReactorWorkspace}'s null-bytes seam — a synthetic reactor parent is inherited by
 * a real child driven through the whole model-building pipeline.
 */
class PomToModelConverterTest {

    @Test
    void convertCarriesPomFields() {
        Pom pom = Pom.builder()
                .gav(new ResolvedGroupArtifactVersion(null, "com.example", "app", "1.0", null))
                .parent(new Parent(new GroupArtifactVersion("com.example", "parent", "1"), "../pom.xml"))
                .packaging("jar")
                .properties(singletonMap("k", "v"))
                .dependencies(List.of(Dependency("dep", "2.0", "test")))
                .dependencyManagement(List.of(
                        new ManagedDependency.Defined(new GroupArtifactVersion("com.example", "managed", "3.0"), null, null, null, null),
                        new ManagedDependency.Imported(new GroupArtifactVersion("com.example", "bom", "4.0"))))
                .repositories(List.of(MavenRepository.builder().id("r").uri("http://example.invalid").build()))
                .build();

        Model model = new PomToModelConverter().convert(pom);

        assertEquals("com.example", model.getGroupId());
        assertEquals("app", model.getArtifactId());
        assertEquals("1.0", model.getVersion());
        assertEquals("jar", model.getPackaging());
        assertEquals("parent", model.getParent().getArtifactId());
        assertEquals("v", model.getProperties().getProperty("k"));
        assertEquals(1, model.getDependencies().size());
        assertEquals("dep", model.getDependencies().get(0).getArtifactId());
        assertEquals("test", model.getDependencies().get(0).getScope());
        assertEquals(2, model.getDependencyManagement().getDependencies().size());
        Dependency imported = model.getDependencyManagement().getDependencies().stream()
                .filter(d -> "bom".equals(d.getArtifactId())).findFirst().orElseThrow(AssertionError::new);
        assertEquals("pom", imported.getType());
        assertEquals("import", imported.getScope());

        Dependency managed = model.getDependencyManagement().getDependencies().stream()
                .filter(d -> "managed".equals(d.getArtifactId())).findFirst().orElseThrow(AssertionError::new);
        assertEquals("jar", managed.getType(), "an untyped dependency keeps Maven's default type");
        assertEquals("r", model.getRepositories().get(0).getId());
    }

    @Test
    void syntheticParentResolvesThroughReactorSeam(@TempDir Path tmp) throws Exception {
        Path parentPath = Paths.get("parent", "pom.xml");
        Pom syntheticParent = Pom.builder()
                .sourcePath(parentPath)
                .gav(new ResolvedGroupArtifactVersion(null, "com.example", "synthparent", "1", null))
                .packaging("pom")
                .properties(singletonMap("sp.prop", "SP"))
                .dependencyManagement(List.of(new ManagedDependency.Defined(
                        new GroupArtifactVersion("com.example", "synthlib", "1.2.3"), null, null, null, null)))
                .build();
        // null-bytes source: the reactor must fill the parent through PomToModelConverter.
        ReactorWorkspace reactor = new ReactorWorkspace(singletonMap(parentPath, syntheticParent), p -> null);

        String childXml = "<project xmlns='http://maven.apache.org/POM/4.0.0'>" +
                "<modelVersion>4.0.0</modelVersion>" +
                "<parent><groupId>com.example</groupId><artifactId>synthparent</artifactId><version>1</version></parent>" +
                "<artifactId>synthchild</artifactId><packaging>jar</packaging></project>";
        Pom requested = RawPom.parse(new ByteArrayInputStream(childXml.getBytes(StandardCharsets.UTF_8)), null)
                .toPom(Paths.get("pom.xml"), null);

        ExecutionContext ctx = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView.view(ctx).setPomCache(new InMemoryMavenPomCache());
        EffectiveSettings settings = new EffectiveSettings(emptyList(), emptyList(), Map.of(), null);

        try (RepositorySystemSessionFactory factory = new RepositorySystemSessionFactory();
             CloseableSession session = factory.newSession(tmp.resolve("lrm"),
                     TestResolverSettings.of(new HttpUrlConnectionSender(Duration.ofSeconds(10), Duration.ofSeconds(10))))) {
            EffectiveModelBuilder modelBuilder = new EffectiveModelBuilder(
                    factory.getRepositorySystem(), session, emptyList(), null, true);
            ModelBuildingOutcome outcome = modelBuilder.build(
                    childXml.getBytes(StandardCharsets.UTF_8), requested, settings, reactor, ctx);

            assertTrue(outcome.isSuccess(), () -> "expected success, got " + outcome.getFailure());
            Model effective = outcome.getResult().getEffectiveModel();
            assertEquals("SP", effective.getProperties().getProperty("sp.prop"));
            assertEquals("1.2.3", effective.getDependencyManagement().getDependencies().stream()
                    .filter(d -> "synthlib".equals(d.getArtifactId())).findFirst().orElseThrow(AssertionError::new)
                    .getVersion());
        }
    }

    @Test
    void textBesideChildElementsInPluginConfigurationPrintsAsXmlMavenCanRead(@TempDir Path tmp) throws Exception {
        // javax.xml.ws:jaxws-api:2.3.1 has a stray "a" after </apiPackage> in its plugin configuration.
        String xml = "<project xmlns='http://maven.apache.org/POM/4.0.0'>" +
                "<modelVersion>4.0.0</modelVersion>" +
                "<groupId>com.example</groupId><artifactId>app</artifactId><version>1</version>" +
                "<build><plugins><plugin>" +
                "<groupId>org.glassfish.build</groupId><artifactId>spec-version-maven-plugin</artifactId><version>1.2</version>" +
                "<configuration><spec><jarType>api</jarType><apiPackage>javax.xml.ws</apiPackage>a</spec></configuration>" +
                "</plugin></plugins></build></project>";
        Pom pom = RawPom.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), null)
                .toPom(Paths.get("pom.xml"), null);

        byte[] printed = new PomToModelConverter().toXml(pom);

        ExecutionContext ctx = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView.view(ctx).setPomCache(new InMemoryMavenPomCache());
        EffectiveSettings settings = new EffectiveSettings(emptyList(), emptyList(), Map.of(), null);
        try (RepositorySystemSessionFactory factory = new RepositorySystemSessionFactory();
             CloseableSession session = factory.newSession(tmp.resolve("lrm"),
                     TestResolverSettings.of(new HttpUrlConnectionSender(Duration.ofSeconds(10), Duration.ofSeconds(10))))) {
            ModelBuildingOutcome outcome = new EffectiveModelBuilder(factory.getRepositorySystem(), session, emptyList(), null, true)
                    .build(printed, pom, settings, new ReactorWorkspace(Map.of(), p -> null), ctx);

            assertTrue(outcome.isSuccess(), () -> "expected success, got " + outcome.getFailure());
            Xpp3Dom spec = ((Xpp3Dom) outcome.getResult().getEffectiveModel().getBuild().getPlugins().get(0).getConfiguration())
                    .getChild("spec");
            assertEquals("javax.xml.ws", spec.getChild("apiPackage").getValue());
            assertEquals(2, spec.getChildCount());
        }
    }

    private static org.openrewrite.maven.tree.Dependency Dependency(String artifactId, String version, String scope) {
        return org.openrewrite.maven.tree.Dependency.builder()
                .gav(new GroupArtifactVersion("com.example", artifactId, version))
                .scope(scope)
                .build();
    }
}
