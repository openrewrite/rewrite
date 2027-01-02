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
package org.openrewrite.marketplace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.openrewrite.Recipe;
import org.openrewrite.config.ClasspathScanningLoader;
import org.openrewrite.config.Environment;
import org.openrewrite.config.RecipeDescriptor;
import org.openrewrite.internal.StringUtils;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static java.util.Collections.emptyList;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.V1_8;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecipeClassLoaderTest {

    @Test
    void loadRecipeWithIsolatedClassLoader() {
        // Find rewrite-java JAR in the classpath
        String classpath = System.getProperty("java.class.path");
        String[] classpathEntries = classpath.split(File.pathSeparator);

        Path recipeJar = null;
        List<Path> dependencies = new ArrayList<>();

        for (String entry : classpathEntries) {
            Path path = Paths.get(entry);
            String fileName = path.getFileName().toString();

            if (fileName.startsWith("rewrite-java-") && fileName.endsWith(".jar") && !fileName.contains("test")) {
                recipeJar = path;
            }
            if (fileName.startsWith("rewrite-") && fileName.endsWith(".jar")) {
                dependencies.add(path);
            }
        }

        if (recipeJar == null || dependencies.isEmpty()) {
            // Skip test if we can't find the JAR (e.g., running in IDE without built JARs)
            return;
        }

        Environment env = Environment.builder()
          .load(new ClasspathScanningLoader(new Properties(), new RecipeClassLoader(recipeJar, dependencies)))
          .build();

        // Get any recipe descriptor from the environment
        RecipeDescriptor descriptor = env.listRecipeDescriptors().stream()
          .findFirst()
          .orElse(null);

        assertThat(descriptor).isNotNull();

        Recipe recipe = env.activateRecipes(descriptor.getName());
        assertThat(recipe).isNotNull();
        assertThat(recipe.getName()).isEqualTo(descriptor.getName());

        assertThat(recipe.getClass().getClassLoader())
          .as("Recipe should be loaded through RecipeClassLoader for isolation")
          .isInstanceOf(RecipeClassLoader.class);
    }

    @Test
    void resourcesShouldBeChildLoaded(@TempDir Path tempDir) throws Exception {
        Path lib1 = tempDir.resolve("lib1");
        Files.createDirectories(lib1);
        Path file1 = lib1.resolve("rewrite.txt");
        Files.write(file1, "file1".getBytes());
        Path lib2 = tempDir.resolve("lib2");
        Files.createDirectories(lib2);
        Path file2 = lib2.resolve("rewrite.txt");
        Files.write(file2, "file2".getBytes());

        try (URLClassLoader urlClassLoader = new URLClassLoader(new URL[]{lib1.toUri().toURL()})) {
            try (RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{lib2.toUri().toURL()}, urlClassLoader)) {
                String text = StringUtils.readFully(classLoader.getResourceAsStream("rewrite.txt"));
                assertThat(text).isEqualTo("file2");
            }
        }
    }

    @Test
    void resourcesShouldFindFromParentLast(@TempDir Path tempDir) throws Exception {
        Path lib1 = tempDir.resolve("lib1");
        Files.createDirectories(lib1);
        Path file1 = lib1.resolve("rewrite.txt");
        Files.write(file1, "file1".getBytes());
        Path lib2 = tempDir.resolve("lib2");
        Files.createDirectories(lib2);

        try (URLClassLoader urlClassLoader = new URLClassLoader(new URL[]{lib1.toUri().toURL()})) {
            try (RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{lib2.toUri().toURL()}, urlClassLoader)) {
                String text = StringUtils.readFully(classLoader.getResourceAsStream("rewrite.txt"));
                assertThat(text).isEqualTo("file1");
            }
        }
    }

    @Test
    void closingALoaderLeavesAnotherLoaderReadingTheSameJar(@TempDir Path tempDir) throws Exception {
        Path jar = writeJar(tempDir.resolve("recipes.jar"), "text");

        try (RecipeClassLoader reading = new RecipeClassLoader(jar, emptyList());
             InputStream in = reading.getResourceAsStream("rewrite.txt")) {
            try (RecipeClassLoader closing = new RecipeClassLoader(jar, emptyList())) {
                closing.getResourceAsStream("rewrite.txt").close();
            }
            assertThat(StringUtils.readFully(in)).isEqualTo("text");
        }
    }

    @Test
    void closedLoaderLeavesNoCachedJarBehind(@TempDir Path tempDir) throws Exception {
        Path jar = writeJar(tempDir.resolve("recipes.jar"), "text");
        try (RecipeClassLoader classLoader = new RecipeClassLoader(jar, emptyList())) {
            assertThat(StringUtils.readFully(classLoader.getResourceAsStream("rewrite.txt"))).isEqualTo("text");
        }

        writeJar(jar, "rebuilt text");
        try (RecipeClassLoader classLoader = new RecipeClassLoader(jar, emptyList())) {
            assertThat(StringUtils.readFully(classLoader.getResourceAsStream("rewrite.txt"))).isEqualTo("rebuilt text");
        }
    }

    @Test
    void closingALoaderClosesTheStreamsItOpened(@TempDir Path tempDir) throws Exception {
        Path jar = writeJar(tempDir.resolve("recipes.jar"), "text");

        RecipeClassLoader classLoader = new RecipeClassLoader(jar, emptyList());
        InputStream in = classLoader.getResourceAsStream("rewrite.txt");
        classLoader.close();

        assertThatThrownBy(in::read).isInstanceOf(IOException.class);
    }

    private static Path writeJar(Path jar, String text) throws Exception {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("rewrite.txt"));
            out.write(text.getBytes());
        }
        return jar;
    }

    @Test
    void allResourcesShouldFindFromChildFirst(@TempDir Path tempDir) throws Exception {
        Path lib1 = tempDir.resolve("lib1");
        Files.createDirectories(lib1);
        Path file1 = lib1.resolve("rewrite.txt");
        Files.write(file1, "file1".getBytes());
        Path lib2 = tempDir.resolve("lib2");
        Files.createDirectories(lib2);
        Path file2 = lib2.resolve("rewrite.txt");
        Files.write(file2, "file2".getBytes());

        try (URLClassLoader urlClassLoader = new URLClassLoader(new URL[]{lib1.toUri().toURL()})) {
            try (RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{lib2.toUri().toURL()}, urlClassLoader)) {
                Enumeration<URL> resources = classLoader.getResources("rewrite.txt");
                assertThat(resources.hasMoreElements()).isTrue();
                assertThat(resources.nextElement().toString()).contains("lib2/rewrite.txt");
                assertThat(resources.hasMoreElements()).isTrue();
                assertThat(resources.nextElement().toString()).contains("lib1/rewrite.txt");
                assertThat(resources.hasMoreElements()).isFalse();
            }
        }
    }

    @Test
    void kotlinClassesShouldDelegateToParent(@TempDir Path tempDir) throws Exception {
        // Reproduces moderneinc/customer-requests#2372: when both the parent and the
        // recipe classloader can define a kotlin.* class (e.g., kotlin.jvm.functions.Function1),
        // the JVM raises LinkageError on loader-constraint violations once Jackson, loaded
        // from the parent, interacts with jackson-module-kotlin from the recipe jar.
        // The fix is to delegate kotlin.* classes to the parent, mirroring slf4j/jackson.
        Path parentLib = tempDir.resolve("parent");
        Files.createDirectories(parentLib.resolve("kotlin/jvm/functions"));
        Files.write(parentLib.resolve("kotlin/jvm/functions/Function1.class"),
          stubClass("kotlin/jvm/functions/Function1"));

        Path childLib = tempDir.resolve("child");
        Files.createDirectories(childLib.resolve("kotlin/jvm/functions"));
        Files.write(childLib.resolve("kotlin/jvm/functions/Function1.class"),
          stubClass("kotlin/jvm/functions/Function1"));

        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentLib.toUri().toURL()}, null);
             RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{childLib.toUri().toURL()}, parent)) {
            Class<?> loaded = classLoader.loadClass("kotlin.jvm.functions.Function1");
            assertThat(loaded.getClassLoader())
              .as("kotlin.* classes must come from the parent to avoid LinkageError")
              .isSameAs(parent);
        }
    }

    @Test
    void kotlinClassesFallBackToChildWhenParentLacksThem(@TempDir Path tempDir) throws Exception {
        // The parent-first delegation must still fall back to the child if the parent
        // does not provide the kotlin class, so recipes can ship their own kotlin runtime
        // when the host application has none.
        Path childLib = tempDir.resolve("child");
        Files.createDirectories(childLib.resolve("kotlin"));
        Files.write(childLib.resolve("kotlin/Standalone.class"),
          stubClass("kotlin/Standalone"));

        try (URLClassLoader parent = new URLClassLoader(new URL[0], null);
             RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{childLib.toUri().toURL()}, parent)) {
            Class<?> loaded = classLoader.loadClass("kotlin.Standalone");
            assertThat(loaded.getClassLoader()).isSameAs(classLoader);
        }
    }

    private static byte[] stubClass(String internalName) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(V1_8, ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void kotlinRecipeDslClassesShouldBeChildLoaded(@TempDir Path tempDir) throws Exception {
        // Reproduces moderneinc/moderne-cli#3949: `org.openrewrite.RecipeBuilder` collides with
        // the `org.openrewrite.Recipe` allowlist entry under startsWith() matching, which would
        // route it to the parent classloader. That conflicts with the lambda receivers
        // (EditScope, ScanScope) — those don't match any prefix and are child-loaded —
        // producing a ClassCastException on the first getVisitor() call. The Kotlin
        // recipe-DSL builder must come from the recipe jar so all DSL types resolve through
        // one loader.
        Path parentLib = tempDir.resolve("parent");
        Files.createDirectories(parentLib.resolve("org/openrewrite"));
        Files.write(parentLib.resolve("org/openrewrite/RecipeBuilder.class"),
          stubClass("org/openrewrite/RecipeBuilder"));
        Files.write(parentLib.resolve("org/openrewrite/RecipeBuilder$buildSimpleRecipe$1.class"),
          stubClass("org/openrewrite/RecipeBuilder$buildSimpleRecipe$1"));
        Files.write(parentLib.resolve("org/openrewrite/RecipeDslKt.class"),
          stubClass("org/openrewrite/RecipeDslKt"));

        Path childLib = tempDir.resolve("child");
        Files.createDirectories(childLib.resolve("org/openrewrite"));
        Files.write(childLib.resolve("org/openrewrite/RecipeBuilder.class"),
          stubClass("org/openrewrite/RecipeBuilder"));
        Files.write(childLib.resolve("org/openrewrite/RecipeBuilder$buildSimpleRecipe$1.class"),
          stubClass("org/openrewrite/RecipeBuilder$buildSimpleRecipe$1"));
        Files.write(childLib.resolve("org/openrewrite/RecipeDslKt.class"),
          stubClass("org/openrewrite/RecipeDslKt"));

        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentLib.toUri().toURL()}, null);
             RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{childLib.toUri().toURL()}, parent)) {
            assertThat(classLoader.loadClass("org.openrewrite.RecipeBuilder").getClassLoader())
              .as("RecipeBuilder must be child-loaded for DSL receiver/constructor agreement")
              .isSameAs(classLoader);
            assertThat(classLoader.loadClass("org.openrewrite.RecipeBuilder$buildSimpleRecipe$1").getClassLoader())
              .as("RecipeBuilder's synthetic inner classes must share the loader of their host")
              .isSameAs(classLoader);
            assertThat(classLoader.loadClass("org.openrewrite.RecipeDslKt").getClassLoader())
              .as("RecipeDslKt (top-level fn holder) must be child-loaded")
              .isSameAs(classLoader);
        }
    }

    @Test
    void recipeFrameworkClassesStillDelegateToParent(@TempDir Path tempDir) throws Exception {
        // The NON_DELEGATED_CLASSES override is narrow: framework types under the
        // `org.openrewrite.Recipe*` umbrella that aren't DSL internals — RecipeException,
        // RecipeRun, RecipeSerializer, etc. — must remain parent-delegated so exceptions
        // thrown across the loader boundary are catchable and result objects round-trip.
        Path parentLib = tempDir.resolve("parent");
        Files.createDirectories(parentLib.resolve("org/openrewrite"));
        Files.write(parentLib.resolve("org/openrewrite/RecipeException.class"),
          stubClass("org/openrewrite/RecipeException"));

        Path childLib = tempDir.resolve("child");
        Files.createDirectories(childLib.resolve("org/openrewrite"));
        Files.write(childLib.resolve("org/openrewrite/RecipeException.class"),
          stubClass("org/openrewrite/RecipeException"));

        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentLib.toUri().toURL()}, null);
             RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{childLib.toUri().toURL()}, parent)) {
            assertThat(classLoader.loadClass("org.openrewrite.RecipeException").getClassLoader())
              .as("RecipeException stays parent-delegated under the Recipe-prefix entry")
              .isSameAs(parent);
        }
    }

    @Test
    void serviceInterfacesShouldDelegateToParent(@TempDir Path tempDir) throws Exception {
        // Reproduces the ClassCastException a child-loaded ChangeType hits when it casts
        // Py.CompilationUnit's parent-loaded PythonImportService to its own ImportService;
        // see PARENT_DELEGATED_PREFIXES in RecipeClassLoader.
        Path parentLib = tempDir.resolve("parent");
        Files.createDirectories(parentLib.resolve("org/openrewrite/java/service"));
        Files.write(parentLib.resolve("org/openrewrite/java/service/ImportService.class"),
          stubClass("org/openrewrite/java/service/ImportService"));

        Path childLib = tempDir.resolve("child");
        Files.createDirectories(childLib.resolve("org/openrewrite/java/service"));
        Files.write(childLib.resolve("org/openrewrite/java/service/ImportService.class"),
          stubClass("org/openrewrite/java/service/ImportService"));

        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentLib.toUri().toURL()}, null);
             RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{childLib.toUri().toURL()}, parent)) {
            assertThat(classLoader.loadClass("org.openrewrite.java.service.ImportService").getClassLoader())
              .as("service interfaces cross the recipe/parent boundary and must be shared")
              .isSameAs(parent);
        }
    }

    @Test
    void matcherTypesInSharedSignaturesShouldDelegateToParent(@TempDir Path tempDir) throws Exception {
        String[] matchers = {
          "org/openrewrite/java/AnnotationMatcher",
          "org/openrewrite/java/MethodMatcher"
        };

        Path parentLib = tempDir.resolve("parent");
        Path childLib = tempDir.resolve("child");
        for (String matcher : matchers) {
            for (Path lib : Arrays.asList(parentLib, childLib)) {
                Path classFile = lib.resolve(matcher + ".class");
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, stubClass(matcher));
            }
        }

        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentLib.toUri().toURL()}, null);
             RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{childLib.toUri().toURL()}, parent)) {
            for (String matcher : matchers) {
                assertThat(classLoader.loadClass(matcher.replace('/', '.')).getClassLoader())
                  .as("%s is named in shared API descriptors; split loaders raise a LinkageError on the call", matcher)
                  .isSameAs(parent);
            }
        }
    }

    @Test
    void parsersAndTheTypeCacheComeFromTheHostWhenTheRecipeShipsThemToo(@TempDir Path tempDir) throws Exception {
        String[] shared = {
          "org/openrewrite/gradle/GradleParser",
          "org/openrewrite/gradle/GradleParser$Builder",
          "org/openrewrite/java/internal/JavaTypeCache"
        };

        Path parentLib = stubLib(tempDir.resolve("parent"), shared);
        Path childLib = stubLib(tempDir.resolve("child"), shared);

        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentLib.toUri().toURL()}, null);
             RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{childLib.toUri().toURL()}, parent)) {
            for (String type : shared) {
                assertThat(classLoader.loadClass(type.replace('/', '.')).getClassLoader())
                  .as(type)
                  .isSameAs(parent);
            }
        }
    }

    @Test
    void anImplementationPackageNamedLikeAnLstPackageComesFromTheRecipe(@TempDir Path tempDir) throws Exception {
        String[] uvLockEngineAndTheMarkerAlgebraItCalls = {
          "org/openrewrite/python/internal/uvlock/marker/Ranges",
          "org/openrewrite/python/internal/uvlock/UvLockEngine",
          "org/openrewrite/python/internal/pep440/PythonVersion"
        };
        String[] lst = {
          "org/openrewrite/python/marker/PythonResolutionResult",
          "org/openrewrite/python/tree/Py",
          "org/openrewrite/python/style/IntelliJ"
        };

        Path parentLib = stubLib(tempDir.resolve("parent"), uvLockEngineAndTheMarkerAlgebraItCalls);
        stubLib(parentLib, lst);
        Path childLib = stubLib(tempDir.resolve("child"), uvLockEngineAndTheMarkerAlgebraItCalls);
        stubLib(childLib, lst);

        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentLib.toUri().toURL()}, null);
             RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{childLib.toUri().toURL()}, parent)) {
            for (String type : uvLockEngineAndTheMarkerAlgebraItCalls) {
                assertThat(classLoader.loadClass(type.replace('/', '.')).getClassLoader())
                  .as(type)
                  .isSameAs(classLoader);
            }
            for (String type : lst) {
                assertThat(classLoader.loadClass(type.replace('/', '.')).getClassLoader())
                  .as(type)
                  .isSameAs(parent);
            }
        }
    }

    @Test
    void dependencyPlansComeFromTheHostWhenTheRecipeShipsThemToo(@TempDir Path tempDir) throws Exception {
        String[] shared = {
          "org/openrewrite/gradle/internal/DependencyPlan",
          "org/openrewrite/gradle/internal/DependencyPlan$Select",
          "org/openrewrite/maven/internal/DependencyPlan",
          "org/openrewrite/maven/internal/DependencyPlan$Select"
        };

        Path parentLib = stubLib(tempDir.resolve("parent"), shared);
        Path childLib = stubLib(tempDir.resolve("child"), shared);

        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentLib.toUri().toURL()}, null);
             RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{childLib.toUri().toURL()}, parent)) {
            for (String type : shared) {
                assertThat(classLoader.loadClass(type.replace('/', '.')).getClassLoader())
                  .as(type)
                  .isSameAs(parent);
            }
        }
    }

    @Test
    void npmRegistriesComeFromTheHostWhenTheRecipeShipsThemToo(@TempDir Path tempDir) throws Exception {
        String[] shared = {
          "org/openrewrite/javascript/NodeRegistry",
          "org/openrewrite/javascript/NodeRegistryCredentials"
        };

        Path parentLib = stubLib(tempDir.resolve("parent"), shared);
        Path childLib = stubLib(tempDir.resolve("child"), shared);

        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentLib.toUri().toURL()}, null);
             RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{childLib.toUri().toURL()}, parent)) {
            for (String type : shared) {
                assertThat(classLoader.loadClass(type.replace('/', '.')).getClassLoader())
                  .as(type)
                  .isSameAs(parent);
            }
        }
    }

    @Test
    void groovyParserComesFromTheLoaderGradleParserComesFrom(@TempDir Path tempDir) throws Exception {
        String gradleParser = "org/openrewrite/gradle/GradleParser";
        String groovyParser = "org/openrewrite/groovy/GroovyParser";
        Path hostWithGroovy = stubLib(tempDir.resolve("host"), groovyParser);
        Path recipeWithGradle = stubLib(tempDir.resolve("recipeWithGradle"), groovyParser, gradleParser);
        Path recipeWithGroovy = stubLib(tempDir.resolve("recipeWithGroovy"), groovyParser);

        try (URLClassLoader parent = new URLClassLoader(new URL[]{hostWithGroovy.toUri().toURL()}, null);
             RecipeClassLoader classLoader = new RecipeClassLoader(
               new URL[]{recipeWithGradle.toUri().toURL()}, parent)) {
            assertThat(classLoader.loadClass(groovyParser.replace('/', '.')).getClassLoader()).isSameAs(classLoader);
        }

        try (URLClassLoader parent = new URLClassLoader(new URL[]{hostWithGroovy.toUri().toURL()}, null);
             RecipeClassLoader classLoader = new RecipeClassLoader(
               new URL[]{recipeWithGroovy.toUri().toURL()}, parent)) {
            assertThat(classLoader.loadClass(groovyParser.replace('/', '.')).getClassLoader()).isSameAs(parent);
        }
    }

    private static Path stubLib(Path lib, String... internalNames) throws Exception {
        for (String internalName : internalNames) {
            Path classFile = lib.resolve(internalName + ".class");
            Files.createDirectories(classFile.getParent());
            Files.write(classFile, stubClass(internalName));
        }
        return lib;
    }

    @Test
    void allResourcesShouldFindFromParentLast(@TempDir Path tempDir) throws Exception {
        Path lib1 = tempDir.resolve("lib1");
        Files.createDirectories(lib1);
        Path file1 = lib1.resolve("rewrite.txt");
        Files.write(file1, "file1".getBytes());
        Path lib2 = tempDir.resolve("lib2");
        Files.createDirectories(lib2);

        try (URLClassLoader urlClassLoader = new URLClassLoader(new URL[]{lib1.toUri().toURL()})) {
            try (RecipeClassLoader classLoader = new RecipeClassLoader(new URL[]{lib2.toUri().toURL()}, urlClassLoader)) {
                Enumeration<URL> resources = classLoader.getResources("rewrite.txt");
                assertThat(resources.hasMoreElements()).isTrue();
                assertThat(resources.nextElement().toString()).contains("lib1/rewrite.txt");
                assertThat(resources.hasMoreElements()).isFalse();

            }
        }
    }
}
