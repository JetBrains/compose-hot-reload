/*
 * Copyright 2024-2026 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package org.jetbrains.compose.reload.gradle.android

import org.jetbrains.compose.reload.InternalHotReloadApi
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File
import java.io.Serializable
import java.util.zip.ZipFile

/** The members of the classes loaded by the session, next to the snapshot and request files. */
@InternalHotReloadApi
const val LOADED_CLASS_MEMBERS_FILE = "loaded-class-members.bin"

/**
 * A field or a method of a class, the way ART identifies it when it redefines the class: a member
 * of the loaded class has to be there again, with the same [access] flags.
 */
internal data class ClassMember(
    val isMethod: Boolean,
    val access: Int,
    val name: String,
    val descriptor: String,
) : Serializable {
    companion object {
        @Suppress("unused")
        private const val serialVersionUID: Long = 1L
    }
}

/**
 * The members of the classes the running application has loaded, by class name (e.g. `a.b.C$D`).
 *
 * ART cannot remove a field or a method from a loaded class, so a member stays here for the whole
 * session: [AndroidRemovedMembers.restore] puts it back into every later version of its class.
 */
internal class LoadedClassMembers(
    val membersByClassName: HashMap<String, HashSet<ClassMember>> = HashMap(),
) : Serializable {
    companion object {
        @Suppress("unused")
        private const val serialVersionUID: Long = 1L

        /** The members of every class in [classpath]: class directories and jars. */
        fun of(classpath: Iterable<File>): LoadedClassMembers {
            val loaded = LoadedClassMembers()
            fun record(path: String, classBytes: () -> ByteArray) {
                val className = classNameOf(path) ?: return
                /* The first root wins, like on the classpath itself. */
                if (className !in loaded.membersByClassName) loaded.record(className, classBytes())
            }
            for (root in classpath) {
                if (root.isDirectory) {
                    root.walkTopDown().filter { it.isFile }.forEach { file ->
                        record(file.relativeTo(root).invariantSeparatorsPath, file::readBytes)
                    }
                } else if (root.isFile) {
                    ZipFile(root).use { zip ->
                        zip.entries().asSequence().filterNot { it.isDirectory }.forEach { entry ->
                            record(entry.name) { zip.getInputStream(entry).use { it.readBytes() } }
                        }
                    }
                }
            }
            return loaded
        }
    }

    /** Records [classBytes] as the version of [className] the application has loaded. */
    fun record(className: String, classBytes: ByteArray) {
        membersByClassName[className] = AndroidRemovedMembers.membersOf(classBytes)
    }
}

/**
 * Lets a reload remove fields and methods.
 *
 * ART rejects a new version of a class that lacks a member of the loaded one. A removed member is
 * therefore put back before dexing, as a member nothing refers to anymore: a field keeps its
 * declaration, a method gets a new body:
 * - an instance method that could have been an override calls the method of the superclass, the
 *   behaviour of a class that does not override it. Without such a method in the superclass, the
 *   call throws [NoSuchMethodError] like any call of a removed method does;
 * - any other method throws [NoSuchMethodError];
 * - a static initializer does nothing: it does not run again anyway.
 */
internal object AndroidRemovedMembers {

    fun membersOf(classBytes: ByteArray): HashSet<ClassMember> {
        val members = HashSet<ClassMember>()
        val collector = object : ClassVisitor(Opcodes.ASM9) {
            override fun visitField(
                access: Int, name: String, descriptor: String, signature: String?, value: Any?,
            ): FieldVisitor? {
                members += ClassMember(isMethod = false, access, name, descriptor)
                return null
            }

            override fun visitMethod(
                access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?,
            ): MethodVisitor? {
                members += ClassMember(isMethod = true, access, name, descriptor)
                return null
            }
        }
        ClassReader(classBytes).accept(collector, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return members
    }

    /**
     * [classBytes] with every member of [loadedMembers] it lacks put back, or [classBytes] itself
     * when it lacks none. A member that is still there with other access flags is left as it is:
     * that change cannot be reloaded, and the device reports it.
     */
    fun restore(classBytes: ByteArray, loadedMembers: Set<ClassMember>): ByteArray {
        val present = membersOf(classBytes).mapTo(HashSet()) { Triple(it.isMethod, it.name, it.descriptor) }
        val removed = loadedMembers
            .filter { Triple(it.isMethod, it.name, it.descriptor) !in present }
            .sortedWith(compareBy({ it.isMethod }, { it.name }, { it.descriptor }))
        if (removed.isEmpty()) return classBytes

        val reader = ClassReader(classBytes)
        /* The added bodies have no branches: they need their max stack and locals computed, but no frames. */
        val writer = ClassWriter(reader, ClassWriter.COMPUTE_MAXS)
        reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitEnd() {
                val isInterface = reader.access and Opcodes.ACC_INTERFACE != 0
                removed.forEach { member ->
                    if (!member.isMethod) {
                        /* No constant value: a constant is inlined where it is used, nothing reads the field. */
                        visitField(member.access, member.name, member.descriptor, null, null)?.visitEnd()
                    } else {
                        val superName = reader.superName?.takeUnless { isInterface }
                        visitMethod(member.access, member.name, member.descriptor, null, null)
                            ?.removedMethodBody(reader.className, superName, member)
                    }
                }
                super.visitEnd()
            }
        }, 0)
        return writer.toByteArray()
    }

    private fun MethodVisitor.removedMethodBody(owner: String, superName: String?, method: ClassMember) {
        if (method.access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_NATIVE) != 0) return visitEnd()
        val couldOverride = method.access and (Opcodes.ACC_STATIC or Opcodes.ACC_PRIVATE) == 0 &&
            !method.name.startsWith("<") && superName != null

        visitCode()
        when {
            method.name == "<clinit>" -> visitInsn(Opcodes.RETURN)

            couldOverride -> {
                visitVarInsn(Opcodes.ALOAD, 0)
                var local = 1
                Type.getArgumentTypes(method.descriptor).forEach { type ->
                    visitVarInsn(type.getOpcode(Opcodes.ILOAD), local)
                    local += type.size
                }
                visitMethodInsn(Opcodes.INVOKESPECIAL, superName, method.name, method.descriptor, false)
                visitInsn(Type.getReturnType(method.descriptor).getOpcode(Opcodes.IRETURN))
            }

            else -> {
                val error = Type.getInternalName(NoSuchMethodError::class.java)
                visitTypeInsn(Opcodes.NEW, error)
                visitInsn(Opcodes.DUP)
                visitLdcInsn(
                    "${owner.replace('/', '.')}.${method.name}${method.descriptor} was removed by a hot reload"
                )
                visitMethodInsn(Opcodes.INVOKESPECIAL, error, "<init>", "(Ljava/lang/String;)V", false)
                visitInsn(Opcodes.ATHROW)
            }
        }
        visitMaxs(0, 0)
        visitEnd()
    }
}
