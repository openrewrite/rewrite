@file:Suppress("UnstableApiUsage")

plugins {
    id("org.openrewrite.build.language-library")
}

val compiler = javaToolchains.compilerFor {
    languageVersion.set(JavaLanguageVersion.of(8))
}

val tools = compiler.get().metadata.installationPath.file("lib/tools.jar")

dependencies {
    implementation(project(":rewrite-core"))
    // Not used by the emulation, but kept so that a parser's classpath("lombok") still finds Lombok's jar, as it did
    // when the parsers ran Lombok, and types Lombok's annotations
    runtimeOnly("org.projectlombok:lombok:latest.release")
    // javac's internals, which the emulation works on, as Java 8 has them; it runs on every JDK from 8 to 25
    compileOnly(files(tools))
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(8))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.isFork = true
    options.release.set(null as? Int?) // remove `--release 8` set in `org.openrewrite.java-base`
    // javac 8 warns once per annotation processing round that Java 8 lacks the ElementType.MODULE jspecify's
    // annotations target. The warning has no lint category, so only -nowarn removes it, as in rewrite-java-8.
    options.isWarnings = false
}

tasks.withType<Test>().configureEach {
    jvmArgs = listOf("-XX:+UnlockDiagnosticVMOptions", "-XX:+ShowHiddenFrames")
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(8))
    })
}

tasks.withType<Javadoc>().configureEach {
    executable = javaToolchains.javadocToolFor {
        languageVersion.set(JavaLanguageVersion.of(8))
    }.get().executablePath.toString()
    // Java 8 lacks the ElementType.MODULE that jspecify's annotations target. This silences javac's warning
    // about it while javadoc's own warnings still print.
    (options as CoreJavadocOptions).addBooleanOption("XD-Xlint:none", true)
}
