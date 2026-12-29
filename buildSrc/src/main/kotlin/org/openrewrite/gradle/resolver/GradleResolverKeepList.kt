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
package org.openrewrite.gradle.resolver

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*

/**
 * Writes the keep list of [GradleResolverBundle] from the classes that JVMs running the resolver loaded, as
 * `-Xlog:class+load` and `-verbose:class` record them. The traces should come from the oldest and the newest Java the
 * resolver runs on, since libraries such as Groovy load different classes on each, and from runs that exercise as much
 * of it as rewrite's tests do.
 */
@UntrackedTask(because = "Writes a file that is committed, from traces of test runs")
abstract class GradleResolverKeepList : DefaultTask() {

    @get:InputFiles
    abstract val traces: ConfigurableFileCollection

    /** The prefix the bundle relocated the distribution's classes under. */
    @get:Input
    abstract val prefix: Property<String>

    /** The start of a name that [prefix] replaced, as in [GradleResolverBundle.replaced]. */
    @get:Input
    abstract val replaced: Property<String>

    /** The distribution's jars, to tell which original name a relocated class had. */
    @get:Classpath
    abstract val gradleJars: ConfigurableFileCollection

    @get:OutputFile
    abstract val keepList: RegularFileProperty

    @TaskAction
    fun write() {
        val prefix = prefix.get()
        val replaced = replaced.get()
        val distribution = HashSet<String>()
        for (jar in gradleJars.files.filter { it.name.endsWith(".jar") }) {
            java.util.zip.ZipFile(jar).use { zip ->
                for (entry in zip.entries()) if (entry.name.endsWith(".class")) distribution += entry.name.removeSuffix(".class")
            }
        }
        val loaded = sortedSetOf<String>()
        // Java 9 and later write `-Xlog:class+load` lines, Java 8 writes `-verbose:class` lines
        val line = Regex("""\] (\S+) source: |^\[Loaded (\S+) from """)
        for (trace in traces.files.filter { it.isFile }) {
            trace.forEachLine { l ->
                val match = line.find(l) ?: return@forEachLine
                val name = match.groupValues[1].ifEmpty { match.groupValues[2] }.replace('.', '/')
                if (!name.startsWith(prefix) || name.contains("\$\$Lambda")) return@forEachLine
                val relocated = name.removePrefix(prefix)
                // A Gradle class lost its org/gradle/; another library's kept its whole name. The resolver's own classes
                // are in neither.
                val original = listOf(replaced + relocated, relocated).firstOrNull { it in distribution } ?: return@forEachLine
                loaded += original
            }
        }
        check(loaded.isNotEmpty()) { "No relocated classes in ${traces.files}" }
        keepList.get().asFile.writeText(
            "# Classes of the Gradle distribution that the bundled resolver loads. Written by the\n" +
                    "# recordGradleResolverClasses task from traces of the resolver's checks; do not edit.\n" +
                    loaded.joinToString("\n", postfix = "\n")
        )
        logger.lifecycle("Wrote ${loaded.size} classes to ${keepList.get().asFile}")
    }
}
