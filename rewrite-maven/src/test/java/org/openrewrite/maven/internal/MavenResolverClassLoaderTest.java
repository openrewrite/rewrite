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
package org.openrewrite.maven.internal;

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedPom;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Stream;

import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

class MavenResolverClassLoaderTest {

    private static final List<String> MAVEN_PACKAGES = List.of("org/eclipse/aether/", "org/apache/maven/", "org/codehaus/plexus/");
    private static final String RESOLVER_PACKAGE = "org/openrewrite/maven/internal/resolution/";

    @Test
    void mavenClassesComeFromTheBundleNotTheHost() throws Exception {
        // Like Maven's plugin realm, a host whose own Maven classes would win if they were ever asked for
        List<String> askedOfHost = Collections.synchronizedList(new ArrayList<>());
        ClassLoader host = new ClassLoader(MavenResolverClassLoaderTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (isMaven(name.replace('.', '/'))) {
                    askedOfHost.add(name);
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };

        MavenResolution resolution = MavenResolverClassLoader.load(host);
        assertThat(resolution.getClass().getClassLoader()).isInstanceOf(MavenResolverClassLoader.class);

        byte[] xml = """
          <project>
            <groupId>com.example</groupId>
            <artifactId>app</artifactId>
            <version>1</version>
            <properties>
              <java.version>17</java.version>
            </properties>
          </project>
          """.getBytes(StandardCharsets.UTF_8);
        Pom pom = RawPom.parse(new ByteArrayInputStream(xml), null).toPom(Paths.get("pom.xml"), null);
        ExecutionContext ctx = new InMemoryExecutionContext();
        PomXmlRegistry.put(ctx, pom, xml);

        ResolvedPom resolved = resolution.effectivePom(pom, emptyList(), null, new MavenPomDownloader(ctx), ctx);

        assertThat(resolved.getProperties()).containsEntry("java.version", "17");
        assertThat(askedOfHost).isEmpty();
    }

    @Test
    void onlyTheResolverPackageUsesMavenOrTheResolverPackage() throws Exception {
        Path classes = Paths.get(MavenResolution.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(classes)) {
            for (Path file : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".class"))::iterator) {
                String name = classes.relativize(file).toString().replace('\\', '/');
                if (name.startsWith(RESOLVER_PACKAGE)) {
                    continue;
                }
                for (String reference : referencedTypes(Files.readAllBytes(file))) {
                    if (reference.startsWith(RESOLVER_PACKAGE) || isMaven(reference)) {
                        violations.add(name + " -> " + reference);
                    }
                }
            }
        }
        assertThat(violations).isEmpty();
    }

    @Test
    void bundledClassesRunOnJava8() throws IOException, URISyntaxException {
        URL known = requireNonNull(getClass().getClassLoader()
          .getResource(MavenResolverClassLoader.BUNDLE + "org/eclipse/aether/RepositorySystem.class"));
        // The repository system's class file sits three directories below the bundle
        Path bundle = Paths.get(known.toURI()).getParent().getParent().getParent().getParent();
        List<String> tooNew = new ArrayList<>();
        try (Stream<Path> files = Files.walk(bundle)) {
            for (Path file : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".class"))::iterator) {
                byte[] bytes = Files.readAllBytes(file);
                int major = ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff);
                if (major > 52) {
                    tooNew.add(bundle.relativize(file) + " (class file version " + major + ")");
                }
            }
        }
        assertThat(tooNew).isEmpty();
    }

    private static boolean isMaven(String internalName) {
        for (String mavenPackage : MAVEN_PACKAGES) {
            if (internalName.startsWith(mavenPackage)) {
                return true;
            }
        }
        return false;
    }

    // The internal names of the classes a class file refers to, from its constant pool's class entries and descriptors
    private static Set<String> referencedTypes(byte[] classFile) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(classFile));
        in.skipBytes(8);
        int count = in.readUnsignedShort();
        String[] utf8 = new String[count];
        List<Integer> classNames = new ArrayList<>();
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> utf8[i] = in.readUTF();
                case 7 -> classNames.add(in.readUnsignedShort());
                case 8, 16, 19, 20 -> in.skipBytes(2);
                case 15 -> in.skipBytes(3);
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                case 5, 6 -> {
                    in.skipBytes(8);
                    i++;
                }
                default -> throw new IllegalStateException("Unknown constant pool tag " + tag);
            }
        }
        Set<String> types = new TreeSet<>();
        for (int index : classNames) {
            types.add(utf8[index].replaceAll("^\\[*L?|;$", ""));
        }
        for (String value : utf8) {
            if (value != null) {
                int at = 0;
                while ((at = value.indexOf('L', at)) >= 0) {
                    int end = value.indexOf(';', at);
                    if (end < 0) {
                        break;
                    }
                    types.add(value.substring(at + 1, end));
                    at = end;
                }
            }
        }
        return types;
    }
}
