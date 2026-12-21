import java.util.zip.ZipFile
import nl.javadude.gradle.plugins.license.LicenseExtension

plugins {
    id("org.openrewrite.build.language-library")
}

// Maven Resolver and Maven's model builder are bundled as resources, not dependencies, and MavenResolverClassLoader loads
// them. Maven exports its own versions of these classes to every plugin and drops them from plugin dependencies.
val mavenResolver: Configuration by configurations.creating
configurations.matching { it.name.startsWith("test") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("net.jpountz.lz4:lz4"))
            .using(module("at.yawk.lz4:lz4-java:1.16.0"))
            .because("CVE-2025-12183 and CVE-2025-66566: mapdb still brings the abandoned net.jpountz.lz4:lz4 1.3.0")
    }
}
configurations.named("compileOnly").configure { extendsFrom(mavenResolver) }
configurations.named("testImplementation").configure { extendsFrom(mavenResolver) }

// The model builder of a project built with Maven before 3.10 starts from Maven 3.9's super POM
val maven39ModelBuilder: Configuration by configurations.creating { isTransitive = false }

val bundleMavenResolver by tasks.registering(Sync::class) {
    val jars = mavenResolver
    inputs.files(jars, maven39ModelBuilder)
    into(layout.buildDirectory.dir("generated/mavenResolverBundle"))
    into("META-INF/rewrite/maven-resolver") {
        from({ jars.map { zipTree(it) } })
        // No DI container reads sisu indexes or plexus descriptors, and jar metadata would misidentify rewrite-maven
        exclude("META-INF/**", "**/module-info.class")
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
    from({ maven39ModelBuilder.map { zipTree(it) } }) {
        include("org/apache/maven/model/pom-4.0.0.xml")
        eachFile { path = "META-INF/rewrite/maven-3.9/$name" }
        includeEmptyDirs = false
    }
    // Each bundled jar's license and notice, as its license requires
    doLast {
        val licenses = destinationDir.resolve("META-INF/rewrite/maven-resolver-licenses")
        jars.forEach { jar ->
            ZipFile(jar).use { zip ->
                zip.entries().asSequence()
                    .filter { !it.isDirectory && Regex("META-INF/(LICENSE|NOTICE)[^/]*").matches(it.name) }
                    .forEach { entry ->
                        val target = licenses.resolve(jar.nameWithoutExtension).resolve(entry.name.substringAfter("META-INF/"))
                        target.parentFile.mkdirs()
                        zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
                    }
            }
        }
    }
}

sourceSets.named("main") {
    resources.srcDir(bundleMavenResolver)
}

dependencies {
    api(project(":rewrite-xml"))
    api("org.jetbrains:annotations:latest.release")

    api("com.fasterxml.jackson.core:jackson-annotations")

    implementation(project(":rewrite-core"))
    implementation("io.moderne:jsonrpc:latest.release")
    compileOnly(project(":rewrite-test"))

    // Caffeine 2.x works with Java 8, Caffeine 3.x is Java 11 only.
    implementation("com.github.ben-manes.caffeine:caffeine:2.+")

    implementation("org.antlr:antlr4-runtime:4.13.2")
    implementation("dev.failsafe:failsafe:latest.release")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-xml")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-smile")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jdk8")

    // needed by AddDependency
    implementation(project(":rewrite-java"))

    // Maven Resolver and Maven's model builder, bootstrapped without a DI container. HttpSender is the only transport,
    // so the Apache HTTP transport and its client are left out.
    mavenResolver("org.apache.maven.resolver:maven-resolver-supplier-mvn3:latest.release") {
        exclude(group = "org.apache.maven.resolver", module = "maven-resolver-transport-apache")
        exclude(group = "org.apache.httpcomponents", module = "httpclient")
        exclude(group = "org.apache.httpcomponents", module = "httpcore")
        exclude(group = "commons-codec", module = "commons-codec")
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
        exclude(group = "org.slf4j", module = "slf4j-api")
    }
    maven39ModelBuilder("org.apache.maven:maven-model-builder:3.9.+")
    // The resolver logs through slf4j, bound to whatever the host provides. 2.0.x is what the resolver targets.
    implementation("org.slf4j:slf4j-api:2.0.+")

    compileOnly("org.rocksdb:rocksdbjni:10.2.1")
    compileOnly(project(":rewrite-yaml"))
    implementation(project(":rewrite-properties"))

    implementation("io.micrometer:micrometer-core:latest.release")

    implementation("org.apache.commons:commons-text:latest.release")

    // Align kotlin-stdlib-jdk7/-jdk8/-common with kotlin-stdlib
    // (maven-resolver and friends would otherwise pull mixed 1.8.21/1.9.x stdlibs).
    testImplementation(platform("org.jetbrains.kotlin:kotlin-bom:2.5.0"))

    testImplementation(project(":rewrite-test"))

    testImplementation("com.squareup.okhttp3:okhttp:4.+")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.+")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.+")
    testImplementation("com.squareup.okio:okio-jvm:3.9.1")
    testImplementation("org.mapdb:mapdb:latest.release")

    testRuntimeOnly("org.slf4j:jul-to-slf4j:latest.release")
    testRuntimeOnly("org.mapdb:mapdb:latest.release")
    testRuntimeOnly(project(":rewrite-java-25"))
    testRuntimeOnly("org.rocksdb:rocksdbjni:10.2.1")
}

tasks.register<JavaExec>("generateAntlrSources") {
    mainClass.set("org.antlr.v4.Tool")

    args = listOf(
            "-o", "src/main/java/org/openrewrite/maven/internal/grammar",
            "-package", "org.openrewrite.maven.internal.grammar",
            "-visitor"
    ) + fileTree("src/main/antlr").matching { include("**/*.g4") }.map { it.path }

    classpath = sourceSets["main"].runtimeClasspath

    finalizedBy("licenseFormat")
}

tasks.withType<Test>().configureEach {
    jvmArgs("-Djava.util.logging.config.file=${file("src/test/resources/logging.properties").absolutePath}")
}

tasks.withType<Javadoc>().configureEach {
    // generated ANTLR sources violate doclint
    (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:none", "-quiet")

    // TODO
    // openrewrite/rewrite/rewrite-maven/src/main/java/org/openrewrite/maven/AddDependency.java:29: error: cannot find symbol
    // @AllArgsConstructor(onConstructor_=@JsonCreator)
    //                     ^
    //   symbol:   method onConstructor_()
    //   location: @interface AllArgsConstructor
    // 1 error
    exclude("**/VersionRangeParser**", "**/AddDependency**", "**/MavenResolutionResult**")
}

configure<LicenseExtension> {
    excludePatterns.add("**/unresolvable.txt")
    // Resolution fixtures and serialized-LST payloads are verbatim test data; a header breaks them
    excludePatterns.add("**/resolution-fixtures/**")
    excludePatterns.add("**/serialized-lsts/**")
    // The bundled Maven jars' own files and license texts, and Maven 3.9's super POM, keep their own headers
    excludePatterns.add("**/META-INF/rewrite/maven-resolver/**")
    excludePatterns.add("**/META-INF/rewrite/maven-resolver-licenses/**")
    excludePatterns.add("**/META-INF/rewrite/maven-3.9/**")
}

tasks.register<JavaExec>("generateRecipeMarketplace") {
    group = "build"
    description = "Generate recipe marketplace CSV from the rewrite-maven JAR"

    dependsOn("jar")

    mainClass.set("org.openrewrite.maven.marketplace.MavenRecipeMarketplaceGenerator")

    val jarFile = tasks.jar.get().archiveFile.get().asFile
    val outputCsv = project.file("build/recipes.csv")
    val groupId = project.group.toString()
    val artifactId = project.name

    args = listOf("$groupId:$artifactId", outputCsv.absolutePath, jarFile.absolutePath) +
           configurations.runtimeClasspath.get().files.map { it.absolutePath }

    classpath = configurations.runtimeClasspath.get() + files(jarFile)
}
