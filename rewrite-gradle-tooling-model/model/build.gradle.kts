plugins {
    id("org.openrewrite.build.language-library")
    id("org.openrewrite.build.java8-text-blocks")
}

group = "org.openrewrite.gradle.tooling"
description = "A model for extracting semantic information out of Gradle build files necessary for refactoring them."

val pluginLocalTestClasspath = configurations.create("pluginLocalTestClasspath") {
    // Each embedded Gradle version instruments the jars it hasn't seen before compiling the init script. The model
    // builders never load the Groovy or Kotlin parsers, git, JNA or bytecode generation, though production's
    // init.gradle still puts them on the init-script classpath.
    exclude(group = "org.openrewrite", module = "rewrite-groovy")
    exclude(group = "org.openrewrite", module = "rewrite-kotlin")
    exclude(group = "org.apache.groovy")
    exclude(group = "org.jetbrains.kotlin")
    exclude(group = "org.openrewrite.tools", module = "jgit")
    exclude(group = "net.java.dev.jna")
    exclude(group = "io.quarkus.gizmo")
    exclude(group = "org.ow2.asm")
}

dependencies {
    constraints {
        testImplementation("org.assertj:assertj-core:3.27.7!!")
    }
    implementation(gradleApi())

    // NOTE: this is latest.integration because we need to be able to release
    // rewrite-gradle-tooling-model BEFORE rewrite but also need to depend on
    // changes to the ABI of rewrite-maven.
    compileOnly(project(":rewrite-core"))
    compileOnly(project(":rewrite-maven"))

    // These are for org.openrewrite.gradle.toolingapi.Assertions
    compileOnly(project(":rewrite-test"))
    compileOnly(project(":rewrite-gradle"))
    compileOnly(project(":rewrite-groovy"))
    compileOnly(project(":rewrite-kotlin"))
    compileOnly(project(":rewrite-properties"))
    compileOnly(project(":rewrite-toml"))


    testImplementation(project(":rewrite-test"))
    testImplementation(project(":rewrite-gradle")) {
        exclude(group = "org.openrewrite.gradle.tooling")
    }
    testImplementation(project(":rewrite-core"))
    testImplementation(project(":rewrite-maven"))
    testImplementation(project(":rewrite-properties"))
    testImplementation("com.fasterxml.jackson.core:jackson-core")
    testImplementation("com.fasterxml.jackson.core:jackson-databind")
    testImplementation("com.fasterxml.jackson.dataformat:jackson-dataformat-smile")

    "pluginLocalTestClasspath"(project(":rewrite-gradle-tooling-model:plugin"))
}

tasks.named<JavaCompile>("compileJava").configure {
    options.release.set(8)
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("gradle4")
    }
}

val testGradle4 = tasks.register<Test>("testGradle4") {
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("gradle4")
    }
    systemProperty("org.openrewrite.test.gradleVersion", "4.10")
    jvmArgumentProviders.add(object : CommandLineArgumentProvider {
        @get:Nested
        val gradleJavaLauncher: Provider<JavaLauncher> = javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(8))
        }

        override fun asArguments() = listOf(
            "-Dorg.openrewrite.test.gradleJavaHome=${gradleJavaLauncher.get().metadata.installationPath.asFile.absolutePath}"
        )
    })
}

val testManifestFile = layout.buildDirectory.file("test-manifest/test-manifest.txt")
val buildGradleHome = gradle.gradleHomeDir
val testManifestTask = tasks.register("testManifest") {
    inputs.files(pluginLocalTestClasspath)
    outputs.file(testManifestFile)
    doLast {
        testManifestFile.get().asFile.writeText(
            pluginLocalTestClasspath.files
                // Exclude the build's own gradle-api jar (under "generated-gradle-jars") and the rest of its
                // distribution's jars (Groovy, Kotlin, ...). They leak in via `implementation(gradleApi())` on the
                // plugin, but the embedded Gradle build that applies the plugin already provides its own Gradle
                // API to init scripts. Injecting the build-time Gradle's gradle-api into an older embedded Gradle's
                // initscript classpath breaks classpath instrumentation when the two target different Java bytecode
                // versions (e.g. Gradle 9.5's gradle-api has Java 25 / v69 classes the embedded Gradle can't read).
                .filter { !it.absolutePath.contains("generated-gradle-jars") }
                .filter { buildGradleHome == null || !it.startsWith(buildGradleHome) }
                .joinToString(separator = "\n") { it.absolutePath }
        )
    }
}

artifacts {
    // So that rewrite-gradle can retrieve the manifest, too
    add(pluginLocalTestClasspath.name, testManifestTask)
}
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    dependsOn(testManifestTask)
    val manifest = testManifestFile.get().asFile
    val userHomesDir = temporaryDir.resolve("gradle-user-homes")
    jvmArgumentProviders.add(object : CommandLineArgumentProvider {
        // Track the actual classpath JARs for cache key (content-aware, path-insensitive)
        @get:Classpath
        val pluginClasspathFiles: FileCollection = pluginLocalTestClasspath

        // The manifest file contains absolute paths, so exclude it from cache key;
        // the classpath property above already tracks the actual content
        @get:Internal
        val manifestFile: File = manifest

        // Each test JVM builds in a Gradle user home of its own in here (Assertions.withToolingApi)
        @get:Internal
        val userHomes: File = userHomesDir

        override fun asArguments() = listOf(
            "-Dorg.openrewrite.gradle.local.use-embedded-classpath=${manifestFile.absolutePath}",
            "-Dorg.openrewrite.gradle.local.gradle-user-homes=${userHomes.absolutePath}"
        )
    })
    doFirst { userHomesDir.deleteRecursively() }
}

tasks.named("check").configure {
    dependsOn(testGradle4)
}
