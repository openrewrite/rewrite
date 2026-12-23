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
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.*
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import java.util.zip.ZipFile

/**
 * Writes which kept classes ran code, and which methods in [stubbable] packages never ran, from what the resolver's
 * `MethodRecorder` logged in runs on a recording bundle. [GradleResolverBundle] stubs those methods, and keeps only the
 * classes that what runs or remains can reach.
 */
@UntrackedTask(because = "Writes a file that is committed, from runs of the checks and tests")
abstract class GradleResolverCoverage : DefaultTask() {

    /** The methods each run entered, one per line as the class's internal name, then the method's name and descriptor. */
    @get:InputFiles
    abstract val methodLogs: ConfigurableFileCollection

    /**
     * What the resolver's `StubbedMethod` logged in runs on a stubbed bundle: methods that ran in a run the recording
     * didn't cover. They are kept whole from then on.
     */
    @get:InputFiles
    abstract val stubLogs: ConfigurableFileCollection

    @get:Classpath
    abstract val gradleJars: ConfigurableFileCollection

    /** The classes the bundle keeps, the only ones listed. */
    @get:InputFile
    abstract val keepList: RegularFileProperty

    /** Name prefixes of the classes whose methods that never ran may be stubbed. */
    @get:Input
    abstract val stubbable: ListProperty<String>

    /** Name prefixes within [stubbable] whose classes stay whole. */
    @get:Input
    abstract val whole: ListProperty<String>

    @get:OutputFile
    abstract val methods: RegularFileProperty

    @TaskAction
    fun write() {
        val entered = HashSet<String>()
        methodLogs.files.filter { it.isFile }.forEach { log -> log.forEachLine { if (it.isNotBlank()) entered += it.trim() } }
        check(entered.isNotEmpty()) { "No methods were recorded in ${methodLogs.files}" }
        val methodsFile = methods.get().asFile
        // Methods a stub showed did run
        val keep = sortedSetOf<String>()
        if (methodsFile.isFile) methodsFile.forEachLine { line ->
            if (line.startsWith("keep ")) line.removePrefix("keep ").split(' ').let { parts -> parts.drop(1).forEach { keep += "${parts[0]} $it" } }
        }
        stubLogs.files.filter { it.isFile }.forEach { log -> log.forEachLine { if (it.isNotBlank()) keep += it.trim() } }
        val ranMethods = entered + keep

        val kept = keepList.get().asFile.readLines().filterTo(HashSet()) { it.isNotBlank() && !it.startsWith("#") }
        val stubbablePrefixes = stubbable.get()
        val wholePrefixes = whole.get()
        val ran = sortedSetOf<String>()
        ranMethods.mapTo(ran) { it.substringBefore(' ') }
        ran.retainAll(kept)
        val stubs = sortedMapOf<String, List<String>>()
        val seen = HashSet<String>()
        for (jar in gradleJars.files.filter { it.name.endsWith(".jar") }) {
            ZipFile(jar).use { zip ->
                for (entry in zip.entries()) {
                    val owner = entry.name.removeSuffix(".class")
                    if (!entry.name.endsWith(".class") || owner !in kept || !seen.add(owner) ||
                        stubbablePrefixes.none { owner.startsWith(it) } || wholePrefixes.any { owner.startsWith(it) }) continue
                    val methods = ArrayList<Pair<String, String>>()
                    ClassReader(zip.getInputStream(entry).readBytes()).accept(object : ClassVisitor(ASM9) {
                        override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor? {
                            if (access and (ACC_ABSTRACT or ACC_NATIVE) == 0) methods += name to descriptor
                            return null
                        }
                    }, ClassReader.SKIP_CODE)
                    val toStub = methods.filter { (name, descriptor) -> "$owner $name$descriptor" !in ranMethods }
                    if (toStub.isEmpty()) continue
                    // A method's name alone when every method of that name is stubbed
                    val stubbedNames = toStub.groupingBy { it.first }.eachCount()
                    val names = methods.groupingBy { it.first }.eachCount()
                    stubs[owner] = toStub.map { (name, descriptor) -> if (stubbedNames[name] == names[name]) name else name + descriptor }.distinct()
                }
            }
        }
        val keepByClass = keep.groupBy({ it.substringBefore(' ') }, { it.substringAfter(' ') })
        methodsFile.writeText(
            "# From the methods the bundled resolver's checks and tests entered: the kept classes that ran code, the methods in\n" +
                    "# stubbable packages that never ran (a name alone stands for all its overloads), and methods a stub showed\n" +
                    "# did run. Written by the recordGradleResolverCoverage task; do not edit.\n" +
                    ran.joinToString("") { "ran $it\n" } +
                    stubs.entries.joinToString("") { (owner, methods) -> "stub $owner ${methods.joinToString(" ")}\n" } +
                    keepByClass.toSortedMap().entries.joinToString("") { (owner, methods) -> "keep $owner ${methods.joinToString(" ")}\n" }
        )
        logger.lifecycle("Wrote ${ran.size} classes that ran and ${stubs.values.sumOf { it.size }} methods to stub to $methodsFile")
    }
}
