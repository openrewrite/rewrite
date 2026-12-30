/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 */
plugins {
    // `kotlin-dsl` without java-gradle-plugin, whose jar check warns on every rebuild that buildSrc declares no plugins
    `kotlin-dsl-base`
}

repositories {
    mavenCentral()
    gradlePluginPortal()
}

dependencies {
    // ASM for visitor-class introspection in GenerateLanguageScopesTask.
    implementation("org.ow2.asm:asm:9.7")
    implementation("org.ow2.asm:asm-tree:9.7")
    // Relocating the bundled Gradle resolver
    implementation("org.ow2.asm:asm-commons:9.7")
}
