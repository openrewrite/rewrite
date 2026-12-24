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
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.ASM9
import org.objectweb.asm.Opcodes.INVOKESTATIC

/**
 * Points a class's reads of environment variables and system properties at a class with the same methods, so that
 * Gradle's own code doesn't see the settings of the machine running a recipe.
 */
object HostReads {

    private val reads = setOf(
        "java/lang/System getenv", "java/lang/System getProperty",
        "java/lang/Boolean getBoolean", "java/lang/Integer getInteger", "java/lang/Long getLong"
    )

    fun redirect(bytes: ByteArray, replacement: String): ByteArray {
        var changed = false
        val writer = ClassWriter(0)
        ClassReader(bytes).accept(object : ClassVisitor(ASM9, writer) {
            override fun visitMethod(access: Int, method: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor =
                object : MethodVisitor(ASM9, super.visitMethod(access, method, descriptor, signature, exceptions)) {
                    override fun visitMethodInsn(opcode: Int, owner: String, name: String, desc: String, isInterface: Boolean) {
                        if (opcode == INVOKESTATIC && "$owner $name" in reads) {
                            changed = true
                            super.visitMethodInsn(opcode, replacement, name, desc, false)
                        } else {
                            super.visitMethodInsn(opcode, owner, name, desc, isInterface)
                        }
                    }
                }
        }, 0)
        return if (changed) writer.toByteArray() else bytes
    }
}
