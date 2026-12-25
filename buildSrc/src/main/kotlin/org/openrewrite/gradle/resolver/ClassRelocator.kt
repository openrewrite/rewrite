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

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper

/**
 * Moves classes and resources under [prefix], so that a bundled copy of a library never meets the copy a host has on
 * its classpath. A string constant is rewritten only when it is exactly the name of a moved class or the path of a
 * moved resource. Others, such as property names that start with a package name, keep their value.
 *
 * @param replaced the start of a name that [prefix] replaces, rather than goes before, such as `org/gradle/`.
 * @param moved the internal names of the classes to move.
 * @param movedResources the paths of the resources to move, without a leading slash.
 * @param renamed classes that move to a name of their own rather than under [prefix].
 */
class ClassRelocator(
    private val prefix: String,
    private val replaced: String,
    private val moved: Set<String>,
    private val movedResources: Set<String>,
    private val renamed: Map<String, String> = emptyMap()
) {
    /** Where a class or resource that moves goes. */
    fun movedName(name: String): String = prefix + name.removePrefix(replaced)

    private open inner class NameRemapper : Remapper() {
        override fun map(internalName: String): String = renamed[internalName]
            ?: if (internalName in moved) movedName(internalName) else internalName
    }

    private val remapper = NameRemapper()

    private val stringRemapper = object : NameRemapper() {
        override fun mapValue(value: Any?): Any? = if (value is String) mapString(value) else super.mapValue(value)
    }

    fun className(internalName: String): String = remapper.map(internalName)

    fun resourcePath(path: String): String = if (path in movedResources) movedName(path) else path

    /**
     * @param strings whether string constants that name a moved class or resource follow it. They do in the moved
     * library's own code, which looks itself up by name. In other code, such as rewrite's, they are data, such as a
     * marker attribute named after a Gradle class.
     */
    fun relocate(bytes: ByteArray, strings: Boolean): ByteArray {
        val writer = ClassWriter(0)
        ClassReader(bytes).accept(ClassRemapper(writer, if (strings) stringRemapper else remapper), 0)
        return writer.toByteArray()
    }

    /**
     * A service file is named after the service's class and lists implementations, one per line. A line naming a class
     * that is not in the bundle is dropped, since ServiceLoader would fail on it.
     */
    fun serviceFile(lines: List<String>, bundled: (String) -> Boolean): List<String> = lines
        .map { it.substringBefore('#').trim() }
        .filter { it.isNotEmpty() && bundled(it.replace('.', '/')) }
        .map { className(it.replace('.', '/')).replace('/', '.') }

    private fun mapString(value: String): String {
        val internal = value.replace('.', '/')
        if (internal in moved || internal in renamed) {
            val mapped = remapper.map(internal)
            return if (value.contains('/')) mapped else mapped.replace('/', '.')
        }
        val path = value.removePrefix("/")
        if (path in movedResources) {
            return (if (value.startsWith("/")) "/" else "") + movedName(path)
        }
        // Descriptors a library finds by a fixed path, such as Groovy's extension modules and Gradle's plugin ids, must not
        // be the host's copies, which name the host's classes. Service files are named after relocated classes already.
        if (path.startsWith("META-INF/") && !path.startsWith("META-INF/services/")) {
            return (if (value.startsWith("/")) "/" else "") + prefix + path
        }
        return value
    }
}
