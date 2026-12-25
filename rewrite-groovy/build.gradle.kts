@file:Suppress("UnstableApiUsage")

plugins {
    id("org.openrewrite.build.language-library")
    id("jvm-test-suite")
}

testing {
    suites {
        val test = getByName<JvmTestSuite>("test") {
            useJUnitJupiter()
        }

        register<JvmTestSuite>("groovy2Test") {
            dependencies {
                implementation(project())
                implementation(project(":rewrite-test"))
                implementation("org.assertj:assertj-core:latest.release")
            }

            // Replace Groovy 4.x (org.apache.groovy) with Groovy 2.x (org.codehaus.groovy)
            configurations.named("groovy2TestRuntimeClasspath") {
                exclude(group = "org.apache.groovy")
            }
            configurations.named("groovy2TestRuntimeOnly") {
                dependencies.add(project.dependencies.create("org.codehaus.groovy:groovy:2.5.22"))
            }

            targets {
                all {
                    testTask.configure {
                        shouldRunAfter(test)
                    }
                }
            }
        }
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

dependencies {
    api(project(":rewrite-java"))

    implementation("org.apache.groovy:groovy:4.+")

    compileOnly(project(":rewrite-test"))
    compileOnly("org.slf4j:slf4j-api:1.7.+")

    api("org.jetbrains:annotations:latest.release")

    api("com.fasterxml.jackson.core:jackson-annotations")

    testImplementation(project(":rewrite-test"))
    testImplementation(project(":rewrite-java-test"))
    testImplementation("org.junit-pioneer:junit-pioneer:latest.release")
    testRuntimeOnly("org.antlr:antlr4-runtime:4.13.2")
    testRuntimeOnly("org.apache.groovy:groovy-all:4.+")
    testRuntimeOnly("org.spockframework:spock-core:2.4-groovy-4.0")
    testRuntimeOnly(project(":rewrite-java-21"))

    constraints {
        testRuntimeOnly("org.apache.ant:ant:1.10.18") {
            because("CVE-2026-78254: groovy-all 4 still brings 1.10.15")
        }
        testRuntimeOnly("org.apache.ivy:ivy:2.6.0") {
            because("CVE-2026-26032: groovy-all 4 still brings 2.5.3")
        }
    }
}

tasks.named("check") {
    dependsOn(testing.suites.named("groovy2Test"))
}
