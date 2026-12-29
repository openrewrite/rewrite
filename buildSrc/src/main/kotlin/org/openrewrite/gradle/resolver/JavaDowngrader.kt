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
import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.*

/**
 * Rewrites class files compiled for Java 9 or later so that they run on Java 8. It covers only what the bundled
 * Gradle resolver uses:
 *
 * - private members that other classes of the same nest use are widened to package access,
 * - private interface methods become public,
 * - string concatenation through `StringConcatFactory` becomes `StringBuilder` calls,
 * - records extend `Object`, with `toString`, `hashCode` and `equals` read reflectively by [backports],
 * - sealed classes lose their permitted subclasses,
 * - `Stream.toList()` calls go to [backports].
 *
 * It fails on any other use of these features it finds, so that a Gradle upgrade cannot slip one past it.
 *
 * @param backports the internal name of the class holding the Java 8 versions of these methods.
 * @param lenient whether to drop a class it can't downgrade instead of failing, with a call to [dropped].
 */
class JavaDowngrader(private val backports: String, private val lenient: Boolean = false, private val dropped: (String, String) -> Unit = { _, _ -> }) {

    fun downgrade(classes: Map<String, ByteArray>): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        // Only classes compiled for Java 9 or later need changes, and only they can be in a nest with other classes
        val nodes = LinkedHashMap<String, ClassNode>()
        for ((name, bytes) in classes) {
            val major = (bytes[6].toInt() and 0xFF shl 8) or (bytes[7].toInt() and 0xFF)
            if (major > V1_8) nodes[name] = ClassNode().also { ClassReader(bytes).accept(it, 0) } else out[name] = bytes
        }
        widenNestAccess(nodes)
        for ((name, node) in nodes) {
            try {
                downgrade(node)
            } catch (e: IllegalStateException) {
                if (!lenient) throw e
                dropped(name, e.message ?: "")
                continue
            }
            node.version = V1_8
            val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
            node.accept(writer)
            out[name] = writer.toByteArray()
        }
        return out
    }

    private fun downgrade(node: ClassNode) {
        node.nestHostClass = null
        node.nestMembers = null
        node.permittedSubclasses = null
        if (node.superName == "java/lang/Record") {
            node.superName = "java/lang/Object"
            node.recordComponents = null
        }
        val isInterface = node.access and ACC_INTERFACE != 0
        for (method in node.methods) {
            if (isInterface && method.access and ACC_PRIVATE != 0) {
                method.access = method.access and ACC_PRIVATE.inv() or ACC_PUBLIC
            }
            for (insn in method.instructions.toArray()) {
                when (insn) {
                    is InvokeDynamicInsnNode -> when (insn.bsm.owner) {
                        "java/lang/invoke/StringConcatFactory" -> concatenate(method, insn)
                        "java/lang/runtime/ObjectMethods" -> recordMethod(node, method, insn)
                        "java/lang/invoke/LambdaMetafactory" -> {}
                        else -> error("${node.name}.${method.name} uses the bootstrap method ${insn.bsm.owner}.${insn.bsm.name}, which Java 8 lacks")
                    }
                    is LdcInsnNode -> check(insn.cst !is org.objectweb.asm.ConstantDynamic) {
                        "${node.name}.${method.name} loads a dynamic constant, which Java 8 lacks"
                    }
                    is MethodInsnNode -> {
                        if (insn.owner == "java/lang/Record" && insn.name == "<init>") {
                            insn.owner = "java/lang/Object"
                        } else if (insn.owner == "java/util/stream/Stream" && insn.name == "toList" && insn.desc == "()Ljava/util/List;") {
                            method.instructions.set(insn, MethodInsnNode(INVOKESTATIC, backports, "toList", "(Ljava/util/stream/Stream;)Ljava/util/List;", false))
                        }
                    }
                }
            }
        }
        check(node.superName != "java/lang/Record") { "${node.name} still extends java.lang.Record" }
    }

    /**
     * Java 11 lets the classes of a nest use each other's private members. Java 8 only lets the declaring class, so
     * each such member gets package access. An instance method that gains package access could be overridden by a
     * subclass in the same package, so that fails the build instead.
     */
    private fun widenNestAccess(nodes: Map<String, ClassNode>) {
        fun host(node: ClassNode) = node.nestHostClass ?: node.name
        val widened = mutableSetOf<Pair<String, String>>()
        fun widen(owner: String, name: String, desc: String, from: ClassNode) {
            val target = nodes[owner] ?: return
            if (target === from || host(target) != host(from)) return
            target.fields.find { it.name == name && it.desc == desc && it.access and ACC_PRIVATE != 0 }?.let {
                it.access = it.access and ACC_PRIVATE.inv()
            }
            target.methods.find { it.name == name && it.desc == desc && it.access and ACC_PRIVATE != 0 }?.let {
                it.access = it.access and ACC_PRIVATE.inv()
                if (target.access and ACC_INTERFACE != 0) it.access = it.access or ACC_PUBLIC
                else if (it.access and ACC_STATIC == 0 && name != "<init>") widened += owner to name + desc
            }
        }
        for (node in nodes.values) {
            if (node.nestHostClass == null && node.nestMembers == null) continue
            for (method in node.methods) {
                for (insn in method.instructions) {
                    when (insn) {
                        is FieldInsnNode -> widen(insn.owner, insn.name, insn.desc, node)
                        is MethodInsnNode -> widen(insn.owner, insn.name, insn.desc, node)
                        is InvokeDynamicInsnNode -> (insn.bsmArgs.toList() + insn.bsm).filterIsInstance<Handle>().forEach {
                            widen(it.owner, it.name, it.desc, node)
                        }
                        is LdcInsnNode -> (insn.cst as? Handle)?.let { widen(it.owner, it.name, it.desc, node) }
                    }
                }
            }
        }
        for ((owner, signature) in widened) {
            val pkg = owner.substringBeforeLast('/')
            for (node in nodes.values) {
                if (node.name.substringBeforeLast('/') != pkg || !extends(node, owner, nodes)) continue
                if (node.methods.any { it.name + it.desc == signature && it.access and ACC_STATIC == 0 }) {
                    val message = "Widening the private method $owner.$signature would let ${node.name} override it"
                    check(lenient) { message }
                    dropped(node.name, message)
                }
            }
        }
    }

    private fun extends(node: ClassNode, ancestor: String, nodes: Map<String, ClassNode>): Boolean {
        var superName = node.superName
        while (superName != null) {
            if (superName == ancestor) return true
            superName = nodes[superName]?.superName
        }
        return false
    }

    /**
     * Replaces `StringConcatFactory.makeConcat(WithConstants)` with a `StringBuilder`. The operands are stored in new
     * local variables first, since the recipe may put constants between them.
     */
    private fun concatenate(method: MethodNode, insn: InvokeDynamicInsnNode) {
        val args = Type.getArgumentTypes(insn.desc)
        val recipe = when (insn.name) {
            "makeConcatWithConstants" -> insn.bsmArgs[0] as String
            "makeConcat" -> "\u0001".repeat(args.size)
            else -> error("Unknown string concatenation bootstrap ${insn.name}")
        }
        val code = InsnList()
        val slots = IntArray(args.size)
        var next = method.maxLocals
        for (i in args.indices) {
            slots[i] = next
            next += args[i].size
        }
        method.maxLocals = next
        for (i in args.indices.reversed()) code.add(VarInsnNode(args[i].getOpcode(ISTORE), slots[i]))
        code.add(TypeInsnNode(NEW, "java/lang/StringBuilder"))
        code.add(InsnNode(DUP))
        code.add(MethodInsnNode(INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false))
        val literal = StringBuilder()
        fun flushLiteral() {
            if (literal.isNotEmpty()) {
                code.add(LdcInsnNode(literal.toString()))
                code.add(append("Ljava/lang/String;"))
                literal.setLength(0)
            }
        }
        var arg = 0
        var constant = 1
        for (c in recipe) {
            when (c) {
                '\u0001' -> {
                    flushLiteral()
                    code.add(VarInsnNode(args[arg].getOpcode(ILOAD), slots[arg]))
                    code.add(append(appendDescriptor(args[arg])))
                    arg++
                }
                '\u0002' -> {
                    flushLiteral()
                    val value = insn.bsmArgs[constant++]
                    code.add(LdcInsnNode(value))
                    code.add(append(if (value is String) "Ljava/lang/String;" else appendDescriptor(Type.getType(value.javaClass))))
                }
                else -> literal.append(c)
            }
        }
        flushLiteral()
        code.add(MethodInsnNode(INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false))
        method.instructions.insertBefore(insn, code)
        method.instructions.remove(insn)
    }

    private fun append(descriptor: String) =
        MethodInsnNode(INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "($descriptor)Ljava/lang/StringBuilder;", false)

    private fun appendDescriptor(type: Type) = when (type.sort) {
        Type.BOOLEAN -> "Z"
        Type.CHAR -> "C"
        Type.BYTE, Type.SHORT, Type.INT -> "I"
        Type.LONG -> "J"
        Type.FLOAT -> "F"
        Type.DOUBLE -> "D"
        // An array, char[] included, concatenates as String.valueOf(Object) does
        else -> if (type.descriptor == "Ljava/lang/String;") "Ljava/lang/String;" else "Ljava/lang/Object;"
    }

    /**
     * Replaces the `ObjectMethods` bootstrap of a record's `toString`, `hashCode` and `equals` with a [backports] call
     * that reads the components named by the bootstrap's arguments.
     */
    private fun recordMethod(node: ClassNode, method: MethodNode, insn: InvokeDynamicInsnNode) {
        val names = insn.bsmArgs[1] as String
        val code = InsnList()
        code.add(LdcInsnNode(names))
        code.add(when (insn.name) {
            "toString" -> MethodInsnNode(INVOKESTATIC, backports, "recordToString", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;", false)
            "hashCode" -> MethodInsnNode(INVOKESTATIC, backports, "recordHashCode", "(Ljava/lang/Object;Ljava/lang/String;)I", false)
            "equals" -> MethodInsnNode(INVOKESTATIC, backports, "recordEquals", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)Z", false)
            else -> error("Unknown record method ${insn.name} in ${node.name}")
        })
        method.instructions.insertBefore(insn, code)
        method.instructions.remove(insn)
    }
}
