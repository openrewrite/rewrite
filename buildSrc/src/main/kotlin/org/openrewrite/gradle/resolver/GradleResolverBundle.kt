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
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile

/**
 * Builds the jar of Gradle's dependency resolver that rewrite-gradle bundles: the classes of a Gradle distribution
 * that the [keepList] names, with the resolver's own classes, relocated under [prefix] and downgraded to Java 8.
 *
 * With [wholeJars], every class of every jar is kept, except the jars [leftOutJars] names. That bundle is the one to
 * record a new keep list from, since it does not fail on a class the list misses.
 */
@CacheableTask
abstract class GradleResolverBundle : DefaultTask() {

    /** The jars of the Gradle distribution, without its API declaration jars. */
    @get:Classpath
    abstract val gradleJars: ConfigurableFileCollection

    /** The internal names of the distribution's classes to keep, one per line. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val keepList: RegularFileProperty

    /**
     * What [GradleResolverCoverage] wrote: the classes that ran code, and the methods to stub. Without it, every kept class
     * is bundled whole.
     */
    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val coverage: RegularFileProperty

    /** Whether each of the distribution's methods records that it ran, for [GradleResolverCoverage]. Only with [wholeJars]. */
    @get:Input
    abstract val recordMethods: Property<Boolean>

    @get:Input
    abstract val wholeJars: Property<Boolean>

    /** Name prefixes of jars that a bundle of [wholeJars] leaves out, such as compilers resolution never runs. */
    @get:Input
    abstract val leftOutJars: ListProperty<String>

    /** Name suffixes of resources never to bundle, such as native libraries when native integration is off. */
    @get:Input
    abstract val leftOutResources: ListProperty<String>

    /** Internal name prefixes of classes never to bundle, such as a transport the resolver replaces. */
    @get:Input
    abstract val excluded: ListProperty<String>

    /** The resolver's own classes and resources, which keep their names and are always bundled. */
    @get:Classpath
    abstract val ownClasses: ConfigurableFileCollection

    /** Jars or directories of other classes that move to a name of their own: their entries in [renamed]. */
    @get:Classpath
    abstract val renamedClasses: ConfigurableFileCollection

    /** For each class of [renamedClasses] to bundle, a prefix of its internal name and the prefix it gets. */
    @get:Input
    abstract val renamed: MapProperty<String, String>

    /** Where the distribution's classes and resources move to, as an internal name prefix ending in a slash. */
    @get:Input
    abstract val prefix: Property<String>

    /** The start of a name that [prefix] replaces rather than goes before, so that `org/gradle/` is not repeated. */
    @get:Input
    abstract val replaced: Property<String>

    /** The internal name of the class with Java 8 versions of the newer JDK methods the downgraded classes call. */
    @get:Input
    abstract val backports: Property<String>

    /** Files to bundle under `META-INF/rewrite/gradle-resolver/`, such as Gradle's license and notice. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val notices: ConfigurableFileCollection

    @get:OutputFile
    abstract val bundle: RegularFileProperty

    @TaskAction
    fun build() {
        val prefix = prefix.get()
        val sources = LinkedHashMap<String, File>()
        for (jar in gradleJars.files.filter { it.name.endsWith(".jar") }) {
            ZipFile(jar).use { zip ->
                for (entry in zip.entries()) {
                    if (entry.name.endsWith(".class") && !entry.name.startsWith("META-INF/") && entry.name != "module-info.class") {
                        sources.putIfAbsent(entry.name.removeSuffix(".class"), jar)
                    }
                }
            }
        }
        val listed = keepList.get().asFile.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet()
        val missing = listed - sources.keys
        if (missing.isNotEmpty()) {
            logger.warn("${missing.size} classes of the keep list are not in the distribution, such as ${missing.take(5)}")
        }
        val excludedPrefixes = excluded.get()
        val kept: Set<String> = if (wholeJars.get()) {
            val leftOut = leftOutJars.get()
            sources.filterValues { jar -> leftOut.none { jar.name.startsWith(it) } }.keys
        } else {
            listed intersect sources.keys
        }.filterTo(LinkedHashSet()) { name -> excludedPrefixes.none { name.startsWith(it) } }

        val resources = LinkedHashMap<String, ByteArray>()
        val services = LinkedHashMap<String, MutableList<String>>()
        val distributionClasses = LinkedHashMap<String, ByteArray>()
        // Every jar's resources, since some jars hold nothing but resources that Gradle looks up by name
        val leftOut = leftOutJars.get()
        for (jar in gradleJars.files.filter { it.name.endsWith(".jar") && leftOut.none { prefix -> it.name.startsWith(prefix) } }) {
            ZipFile(jar).use { zip ->
                for (entry in zip.entries()) {
                    if (entry.isDirectory) continue
                    val name = entry.name
                    when {
                        name.endsWith(".class") -> if (name.removeSuffix(".class") in kept) {
                            distributionClasses.putIfAbsent(name.removeSuffix(".class"), zip.getInputStream(entry).readBytes())
                        }
                        name.startsWith("META-INF/services/") ->
                            services.getOrPut(name.removePrefix("META-INF/services/")) { mutableListOf() } +=
                                zip.getInputStream(entry).bufferedReader().readLines()
                        // Resources move under the prefix too, and lookups by their exact path follow them. Those under
                        // META-INF, such as manifests, signatures and other libraries' descriptors, would only be found
                        // by a host looking up its own.
                        !name.startsWith("META-INF/") && leftOutResources.get().none { name.endsWith(it) } ->
                            resources.putIfAbsent(name, zip.getInputStream(entry).readBytes())
                    }
                }
            }
        }

        val renamedPrefixes = renamed.get()
        val renamedBytes = LinkedHashMap<String, ByteArray>()
        forEachEntry(renamedClasses.files) { name, bytes ->
            if (name.endsWith(".class") && renamedPrefixes.keys.any { name.startsWith(it) }) renamedBytes[name.removeSuffix(".class")] = bytes()
        }
        val renames = renamedBytes.keys.associateWith { name ->
            renamedPrefixes.entries.first { name.startsWith(it.key) }.let { (from, to) -> to + name.removePrefix(from) }
        }
        val distributionResources = resources.keys.toSet()
        val ownClassBytes = LinkedHashMap<String, ByteArray>()
        forEachEntry(ownClasses.files) { name, bytes ->
            when {
                name.endsWith(".class") -> ownClassBytes[name.removeSuffix(".class")] = bytes()
                name.startsWith("META-INF/services/") -> services.getOrPut(name.removePrefix("META-INF/services/")) { mutableListOf() } +=
                    String(bytes()).lines()
                !name.startsWith("META-INF/") -> resources.putIfAbsent(name, bytes())
            }
        }

        // A class of the resolver's own with the name of one of the distribution's replaces it, for Gradle code that can't
        // run on Java 8
        val replacements = ownClassBytes.keys.filter { it in sources }
        for (name in replacements) distributionClasses[name] = ownClassBytes.remove(name)!!
        if (replacements.isNotEmpty()) logger.lifecycle("Replaced ${replacements.size} Gradle classes: $replacements")
        // Every reference to a distribution class is relocated, bundled or not. A class the keep list misses then fails
        // to load under its relocated name, rather than loading a host's copy of Gradle's class.
        if (wholeJars.get() && recordMethods.get()) {
            distributionClasses.replaceAll { name, bytes -> ClassPruner.recordingEntries(name, bytes, "${prefix}MethodRecorder") }
        } else {
            ownClassBytes.remove("${prefix}MethodRecorder")
        }
        // Methods that never ran become stubs, and the classes nothing that remains reaches are left out
        val coverageFile = coverage.orNull?.asFile
        if (!wholeJars.get() && coverageFile != null && coverageFile.isFile) {
            val ran = HashSet<String>()
            val stubs = HashMap<String, MutableSet<String>>()
            coverageFile.forEachLine { line ->
                if (line.startsWith("ran ")) {
                    ran += line.removePrefix("ran ")
                } else if (line.startsWith("stub ")) {
                    val parts = line.removePrefix("stub ").split(' ')
                    stubs.getOrPut(parts[0]) { HashSet() } += parts.drop(1)
                }
            }
            val stubbed = ClassPruner.stub(distributionClasses, stubs, "${prefix}StubbedMethod")
            val serviceImplementations = services.values.flatten().map { it.substringBefore('#').trim().replace('.', '/') }
            val roots = ran + ownClassBytes.keys + renamedBytes.keys + replacements + serviceImplementations
            val reached = ClassPruner.reachable(stubbed + ownClassBytes + renamedBytes, roots)
            val before = distributionClasses.size
            distributionClasses.clear()
            val bundledName = { name: String -> name !in sources || name in reached }
            stubbed.forEach { (name, bytes) -> if (name in reached) distributionClasses[name] = ClassPruner.trimmed(bytes, bundledName) }
            logger.lifecycle("Stubbed ${stubs.values.sumOf { it.size }} methods that never ran, which left ${distributionClasses.size} of " +
                    "$before Gradle classes reachable")
            val referenced = ClassPruner.referencedResources(distributionClasses.values + ownClassBytes.values + renamedBytes.values,
                distributionClasses.keys, resources.keys)
            val unreferenced = resources.keys - referenced
            logger.lifecycle("Left out ${unreferenced.size} resources no remaining class names " +
                    "(${unreferenced.sumOf { resources.getValue(it).size } / 1024} KB)")
            resources.keys.retainAll(referenced)
        }

        val relocator = ClassRelocator(prefix, replaced.get(), sources.keys, distributionResources, renames)
        // Replacing org/gradle/ puts Gradle's classes beside the other libraries', so two must not get one name
        val owners = HashMap<String, String>()
        for (name in distributionClasses.keys + distributionResources + ownClassBytes.keys + renames.values) {
            val target = if (name in distributionClasses || name in distributionResources) relocator.movedName(name) else name
            val other = owners.put(target, name)
            check(other == null || other == name) { "$other and $name would both be bundled as $target" }
        }
        val relocated = LinkedHashMap<String, ByteArray>()
        for ((name, bytes) in distributionClasses) {
            relocated[relocator.className(name)] = relocator.relocate(bytes, true)
        }
        for ((name, bytes) in ownClassBytes + renamedBytes) {
            relocated[relocator.className(name)] = relocator.relocate(bytes, false)
        }
        // A bundle of whole jars holds classes that never load, so one that can't be downgraded is left out of it
        var dropped = 0
        val downgraded = JavaDowngrader(backports.get(), wholeJars.get()) { name, reason ->
            if (dropped++ < 10) logger.warn("Left out $name: $reason")
        }.downgrade(relocated)
        if (dropped > 0) logger.warn("Left out $dropped classes that can't be downgraded")
        val bundled = { internalName: String -> internalName in distributionClasses || internalName in ownClassBytes || internalName in renames }

        val out = bundle.get().asFile
        out.parentFile.mkdirs()
        JarOutputStream(out.outputStream().buffered()).use { jar ->
            fun put(name: String, bytes: ByteArray) {
                jar.putNextEntry(JarEntry(name).apply { time = 0 })
                jar.write(bytes)
                jar.closeEntry()
            }
            for ((name, bytes) in downgraded.toSortedMap()) put("$name.class", bytes)
            for ((name, bytes) in resources.toSortedMap()) put(relocator.resourcePath(name), bytes)
            for ((service, lines) in services.toSortedMap()) {
                if (!bundled(service.replace('.', '/'))) continue
                val implementations = relocator.serviceFile(lines, bundled).distinct()
                if (implementations.isNotEmpty()) {
                    put("META-INF/services/" + relocator.className(service.replace('.', '/')).replace('/', '.'),
                        implementations.joinToString("\n", postfix = "\n").toByteArray())
                }
            }
            for (notice in notices.files.sortedBy { it.name }) put("META-INF/rewrite/gradle-resolver/${notice.name}", notice.readBytes())
            // Groovy's index of its default methods names the classes that hold them, most of which are left out. Groovy
            // gets an empty index instead of none, which it reports with a stack trace. Resolution calls none of them.
            if ("org/codehaus/groovy/reflection/GeneratedMetaMethod\$DgmMethodRecord" in distributionClasses) {
                put(prefix + "META-INF/dgminfo", java.io.ByteArrayOutputStream().also { bytes ->
                    java.io.DataOutputStream(bytes).use { it.writeUTF(""); it.writeInt(0) }
                }.toByteArray())
            }
        }
        logger.lifecycle("Bundled ${distributionClasses.size} Gradle classes, ${ownClassBytes.size + renamedBytes.size} of rewrite's and " +
                "${resources.size} resources in ${out.name} (${out.length() / 1024} KB)")
    }

    private fun forEachEntry(files: Set<File>, action: (String, () -> ByteArray) -> Unit) {
        for (file in files) {
            if (file.isDirectory) {
                file.walkTopDown().filter { it.isFile }.forEach { f -> action(f.relativeTo(file).invariantSeparatorsPath) { f.readBytes() } }
            } else if (file.isFile && file.name.endsWith(".jar")) {
                ZipFile(file).use { zip ->
                    for (entry in zip.entries()) if (!entry.isDirectory) action(entry.name) { zip.getInputStream(entry).readBytes() }
                }
            }
        }
    }
}
