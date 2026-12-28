/*
 * Copyright 2024-2026 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package org.jetbrains.compose.reload.gradle.tests.android

import org.jetbrains.compose.reload.gradle.android.AndroidRemovedMembers
import org.jetbrains.compose.reload.gradle.android.LoadedClassMembers
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class AndroidRemovedMembersTest {

    open class Base {
        open fun greet(name: String, times: Long): String = "base $name $times"
    }

    /** The version of a class the application has loaded. */
    class Loaded : Base() {
        val removedField: Int = 1
        override fun greet(name: String, times: Long): String = "loaded $name $times"
        fun removedMethod(): Int = 2
        fun kept(): Int = 3

        companion object {
            @JvmStatic
            fun removedStatic(): Int = 4
        }
    }

    /** The version of [Loaded] after the edit: only 'kept' is left. */
    class Edited : Base() {
        fun kept(): Int = 3

        companion object
    }

    private fun classBytes(clazz: Class<*>): ByteArray {
        val classes = Path.of(URI(javaClass.protectionDomain.codeSource.location.toString()))
        return Files.readAllBytes(classes.resolve(clazz.name.replace('.', '/') + ".class"))
    }

    /** Defines [classBytes], which were compiled as [Edited], as a class of its own. */
    private fun define(classBytes: ByteArray): Class<*> = object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> =
            if (name == Edited::class.java.name) defineClass(name, classBytes, 0, classBytes.size)
            else super.loadClass(name, resolve)
    }.loadClass(Edited::class.java.name)

    private val loadedMembers = AndroidRemovedMembers.membersOf(classBytes(Loaded::class.java))

    @Test
    fun `test - restore - returns the same bytes when no member was removed`() {
        val edited = classBytes(Edited::class.java)

        val restored = AndroidRemovedMembers.restore(edited, AndroidRemovedMembers.membersOf(edited))

        assertSame(edited, restored)
    }

    @Test
    fun `test - restore - puts the removed members back with their access flags`() {
        val edited = classBytes(Edited::class.java)

        val restored = AndroidRemovedMembers.restore(edited, loadedMembers)

        /* The union: the 'Companion' fields of the two versions differ by their type. */
        assertEquals(loadedMembers + AndroidRemovedMembers.membersOf(edited), AndroidRemovedMembers.membersOf(restored))
    }

    @Test
    fun `test - restore - a removed override calls the superclass`() {
        val restored = define(AndroidRemovedMembers.restore(classBytes(Edited::class.java), loadedMembers))
        val instance = restored.getDeclaredConstructor().newInstance() as Base

        val greeting = instance.greet("a", 2)

        assertEquals("base a 2", greeting)
    }

    @Test
    fun `test - restore - a removed method that overrides nothing throws NoSuchMethodError`() {
        val restored = define(AndroidRemovedMembers.restore(classBytes(Edited::class.java), loadedMembers))
        val instance = restored.getDeclaredConstructor().newInstance()

        val instanceFailure = runCatching { restored.getMethod("removedMethod").invoke(instance) }.exceptionOrNull()
        val staticFailure = runCatching { restored.getMethod("removedStatic").invoke(null) }.exceptionOrNull()

        assertFailsWith<NoSuchMethodError> { throw checkNotNull(instanceFailure?.cause) }
        assertFailsWith<NoSuchMethodError> { throw checkNotNull(staticFailure?.cause) }
    }

    @Test
    fun `test - LoadedClassMembers - collects the classes of directories and keeps removed members`() {
        val classes = Path.of(URI(javaClass.protectionDomain.codeSource.location.toString())).toFile()
        val loaded = LoadedClassMembers.of(listOf(classes))
        val editedName = Edited::class.java.name
        val restored = AndroidRemovedMembers.restore(
            classBytes(Edited::class.java), loadedMembers + loaded.membersByClassName.getValue(editedName)
        )

        loaded.record(editedName, restored)

        assertEquals(AndroidRemovedMembers.membersOf(restored), loaded.membersByClassName.getValue(editedName))
        assertEquals(loadedMembers, loaded.membersByClassName.getValue(Loaded::class.java.name))
    }
}
