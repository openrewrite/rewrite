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

import org.objectweb.asm.*
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.signature.SignatureReader
import org.objectweb.asm.signature.SignatureVisitor
import org.objectweb.asm.tree.*

/**
 * Stubs the methods coverage shows never ran, then keeps only the classes that what remains can reach.
 *
 * A stubbed method keeps its signature, so that reflection still finds it, and throws if it is ever called. The classes
 * only its old body referred to are then left out, unless something else reaches them.
 */
object ClassPruner {

    /**
     * @param stubs for each class, the methods to stub, as name plus descriptor, or a name alone for all its overloads.
     * @param handler the class whose static `called(String)` returns what a stub throws.
     */
    fun stub(classes: Map<String, ByteArray>, stubs: Map<String, Set<String>>, handler: String): Map<String, ByteArray> =
        classes.mapValues { (name, bytes) ->
            val toStub = stubs[name]
            if (toStub.isNullOrEmpty()) return@mapValues bytes
            val node = ClassNode().also { ClassReader(bytes).accept(it, 0) }
            for (method in node.methods) {
                if (method.name + method.desc !in toStub && method.name !in toStub || method.access and (ACC_ABSTRACT or ACC_NATIVE) != 0) continue
                method.instructions = InsnList().apply {
                    add(LdcInsnNode("$name ${method.name}${method.desc}"))
                    add(MethodInsnNode(INVOKESTATIC, handler, "called", "(Ljava/lang/String;)Ljava/lang/RuntimeException;", false))
                    add(InsnNode(ATHROW))
                }
                method.tryCatchBlocks = ArrayList()
                method.localVariables = null
                method.visibleLocalVariableAnnotations = null
                method.invisibleLocalVariableAnnotations = null
                method.maxStack = 1
            }
            ClassWriter(ClassWriter.COMPUTE_MAXS).also { node.accept(it) }.toByteArray()
        }

    /** A class whose methods each call [recorder]'s static `entered(String)` first, with their class, name and descriptor. */
    fun recordingEntries(name: String, bytes: ByteArray, recorder: String): ByteArray {
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        ClassReader(bytes).accept(object : ClassVisitor(ASM9, writer) {
            override fun visitMethod(access: Int, method: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor =
                object : MethodVisitor(ASM9, super.visitMethod(access, method, descriptor, signature, exceptions)) {
                    override fun visitCode() {
                        super.visitCode()
                        super.visitLdcInsn("$name $method$descriptor")
                        super.visitMethodInsn(INVOKESTATIC, recorder, "entered", "(Ljava/lang/String;)V", false)
                    }
                }
        }, 0)
        return writer.toByteArray()
    }

    /** The string constants of a class: in its code, its fields' initial values and its annotations. */
    fun strings(bytes: ByteArray): Set<String> {
        val strings = HashSet<String>()
        val annotation = object : AnnotationVisitor(ASM9) {
            override fun visit(name: String?, value: Any?) {
                if (value is String) strings += value
            }

            override fun visitAnnotation(name: String?, descriptor: String?): AnnotationVisitor = this
            override fun visitArray(name: String?): AnnotationVisitor = this
        }
        ClassReader(bytes).accept(object : ClassVisitor(ASM9) {
            override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor = annotation
            override fun visitField(access: Int, name: String?, descriptor: String?, signature: String?, value: Any?): FieldVisitor? {
                if (value is String) strings += value
                return object : FieldVisitor(ASM9) {
                    override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor = annotation
                }
            }

            override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor =
                object : MethodVisitor(ASM9) {
                    override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor = annotation
                    override fun visitLdcInsn(value: Any?) {
                        if (value is String) strings += value
                    }

                    override fun visitInvokeDynamicInsn(name: String?, descriptor: String?, bsm: Handle, vararg args: Any?) {
                        args.forEach { if (it is String) strings += it }
                    }
                }
        }, ClassReader.SKIP_DEBUG)
        return strings
    }

    /**
     * The resources something in [classes] may look up: those whose file name, or whose path, appears in a string
     * constant, and property bundles named after a class or a string constant. A report template only a stubbed
     * method named is then left out.
     */
    fun referencedResources(classes: Collection<ByteArray>, classNames: Set<String>, resources: Set<String>): Set<String> {
        val strings = HashSet<String>()
        classes.forEach { strings += strings(it) }
        val text = strings.joinToString("\u0000")
        val bundleNames = HashSet<String>()
        strings.forEach { bundleNames += it.replace('.', '/') }
        bundleNames += classNames
        val locale = Regex("(_[a-z]{2}(_[A-Z]{2})?)?\\.properties$")
        return resources.filterTo(HashSet()) { path ->
            val fileName = path.substringAfterLast('/')
            text.contains(fileName) || text.contains(path) ||
                    (path.endsWith(".properties") && path.replace(locale, "") in bundleNames)
        }
    }

    /**
     * A class without its local variable tables, which only debuggers read, and without the nested classes it lists that
     * [bundled] says are left out. Java 8 loads each nested class an outer class lists, up to the one it looks for, when
     * asked for a class's enclosing class. Stack traces keep their line numbers.
     */
    fun trimmed(bytes: ByteArray, bundled: (String) -> Boolean): ByteArray {
        val writer = ClassWriter(0)
        ClassReader(bytes).accept(object : ClassVisitor(ASM9, writer) {
            override fun visitInnerClass(name: String, outerName: String?, innerName: String?, access: Int) {
                if (bundled(name)) super.visitInnerClass(name, outerName, innerName, access)
            }

            override fun visitNestMember(nestMember: String) {
                if (bundled(nestMember)) super.visitNestMember(nestMember)
            }

            override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor =
                object : MethodVisitor(ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                    override fun visitLocalVariable(name: String?, descriptor: String?, signature: String?, start: Label?, end: Label?, index: Int) {
                    }

                    override fun visitLocalVariableAnnotation(typeRef: Int, typePath: TypePath?, start: Array<out Label>?, end: Array<out Label>?,
                                                              index: IntArray?, descriptor: String?, visible: Boolean): AnnotationVisitor? = null
                }
        }, 0)
        return writer.toByteArray()
    }

    /**
     * The classes of [classes] that [roots] reach, through supertypes, member signatures, annotations and enclosing
     * classes, and through what the bodies of their methods name, including string constants that name a class.
     */
    fun reachable(classes: Map<String, ByteArray>, roots: Collection<String>): Set<String> {
        val reached = HashSet<String>()
        val pending = ArrayDeque(roots.filter { it in classes })
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            if (!reached.add(name)) continue
            for (referenced in references(classes.getValue(name), classes.keys)) {
                if (referenced in classes && referenced !in reached) pending += referenced
            }
        }
        return reached
    }

    fun references(bytes: ByteArray, known: Set<String>): Set<String> {
        val refs = HashSet<String>()
        fun type(t: Type) {
            when (t.sort) {
                Type.OBJECT -> refs += t.internalName
                Type.ARRAY -> type(t.elementType)
                Type.METHOD -> {
                    type(t.returnType)
                    t.argumentTypes.forEach(::type)
                }
            }
        }
        fun desc(d: String?) {
            if (d != null) type(Type.getType(d))
        }
        fun signature(s: String?) {
            if (s == null) return
            SignatureReader(s).accept(object : SignatureVisitor(ASM9) {
                override fun visitClassType(name: String) {
                    refs += name
                }

                override fun visitInnerClassType(name: String) {
                    // An inner class of a generic outer class; its full name is not spelled out here
                }
            })
        }
        fun value(v: Any?) {
            when (v) {
                is Type -> type(v)
                is Handle -> {
                    refs += v.owner
                    desc(v.desc)
                }
                is ConstantDynamic -> {
                    desc(v.descriptor)
                    value(v.bootstrapMethod)
                }
                is String -> {
                    val internal = v.replace('.', '/')
                    if (internal in known) refs += internal
                }
            }
        }
        val annotation = object : AnnotationVisitor(ASM9) {
            override fun visit(name: String?, value: Any?) = value(value)
            override fun visitEnum(name: String?, descriptor: String?, value: String?) {
                desc(descriptor)
            }
            override fun visitAnnotation(name: String?, descriptor: String?): AnnotationVisitor {
                desc(descriptor)
                return this
            }

            override fun visitArray(name: String?): AnnotationVisitor = this
        }
        val method = object : MethodVisitor(ASM9) {
            override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor {
                desc(descriptor)
                return annotation
            }

            override fun visitParameterAnnotation(parameter: Int, descriptor: String?, visible: Boolean): AnnotationVisitor {
                desc(descriptor)
                return annotation
            }

            override fun visitAnnotationDefault(): AnnotationVisitor = annotation
            override fun visitTypeInsn(opcode: Int, type: String) = type(Type.getObjectType(type))
            override fun visitFieldInsn(opcode: Int, owner: String, name: String?, descriptor: String?) {
                refs += owner
                desc(descriptor)
            }

            override fun visitMethodInsn(opcode: Int, owner: String, name: String?, descriptor: String?, isInterface: Boolean) {
                type(Type.getObjectType(owner))
                desc(descriptor)
            }

            override fun visitInvokeDynamicInsn(name: String?, descriptor: String?, bsm: Handle, vararg args: Any?) {
                desc(descriptor)
                value(bsm)
                args.forEach(::value)
            }

            override fun visitLdcInsn(value: Any?) = value(value)
            override fun visitMultiANewArrayInsn(descriptor: String?, numDimensions: Int) {
                desc(descriptor)
            }
            override fun visitTryCatchBlock(start: Label?, end: Label?, handler: Label?, type: String?) {
                type?.let { refs += it }
            }

            override fun visitFrame(type: Int, numLocal: Int, local: Array<out Any?>?, numStack: Int, stack: Array<out Any?>?) {
                // The verifier loads the classes a frame names to check assignments
                local?.forEach { if (it is String) type(Type.getObjectType(it)) }
                stack?.forEach { if (it is String) type(Type.getObjectType(it)) }
            }
        }
        ClassReader(bytes).accept(object : ClassVisitor(ASM9) {
            var self = ""

            override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<out String>?) {
                self = name
                superName?.let { refs += it }
                interfaces?.forEach { refs += it }
                signature(signature)
            }

            override fun visitOuterClass(owner: String, name: String?, descriptor: String?) {
                refs += owner
            }

            override fun visitInnerClass(name: String, outerName: String?, innerName: String?, access: Int) {
                // Only the class's own enclosing class, which Class.getSimpleName() loads
                if (name == self && outerName != null) refs += outerName
            }

            override fun visitNestHost(nestHost: String) {
                refs += nestHost
            }

            override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor {
                desc(descriptor)
                return annotation
            }

            override fun visitField(access: Int, name: String?, descriptor: String?, signature: String?, value: Any?): FieldVisitor {
                desc(descriptor)
                signature(signature)
                return object : FieldVisitor(ASM9) {
                    override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor {
                        desc(descriptor)
                        return annotation
                    }
                }
            }

            override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                desc(descriptor)
                signature(signature)
                exceptions?.forEach { refs += it }
                return method
            }
        }, ClassReader.SKIP_DEBUG)
        return refs
    }
}
