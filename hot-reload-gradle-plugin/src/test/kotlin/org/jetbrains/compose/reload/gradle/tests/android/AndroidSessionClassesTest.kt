/*
 * Copyright 2024-2026 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package org.jetbrains.compose.reload.gradle.tests.android

import org.jetbrains.compose.reload.gradle.android.collectSessionClasses
import org.jetbrains.compose.reload.gradle.android.dirtyComposeGroupKeys
import org.jetbrains.compose.reload.gradle.android.updateSessionClasses
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidSessionClassesTest {

    class Sample {
        fun value(): Int = 1
    }

    private val sampleName = Sample::class.java.name
    private val sampleEntry = sampleName.replace('.', '/') + ".class"
    private val sampleBytecode: ByteArray =
        Path.of(javaClass.protectionDomain.codeSource.location.toURI()).resolve(sampleEntry).readBytes()

    @Test
    fun `test - classes of directories and jars are collected`() {
        val root = Files.createTempDirectory("chr-session-classes")
        val classesDir = root.resolve("classes")
        classesDir.resolve("a/InDirectory.class").createParentDirectories().writeBytes(byteArrayOf(1))
        classesDir.resolve("a/notes.txt").writeBytes(byteArrayOf(2))
        val jar = root.resolve("module.jar")
        ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("b/InJar.class")); zip.write(byteArrayOf(3)); zip.closeEntry()
            zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF")); zip.write(byteArrayOf(4)); zip.closeEntry()
        }
        val target = root.resolve("session")
        target.resolve("stale/Old.class").createParentDirectories().writeBytes(byteArrayOf(5))

        collectSessionClasses(listOf(classesDir.toFile(), jar.toFile(), root.resolve("missing").toFile()), target)

        assertContentEquals(byteArrayOf(1), target.resolve("a/InDirectory.class").readBytes())
        assertContentEquals(byteArrayOf(3), target.resolve("b/InJar.class").readBytes())
        assertFalse(target.resolve("a/notes.txt").exists())
        assertFalse(target.resolve("META-INF/MANIFEST.MF").exists())
        assertFalse(target.resolve("stale/Old.class").exists())
    }

    @Test
    fun `test - reloaded classes replace the session classes`() {
        val target = Files.createTempDirectory("chr-session-classes")
        target.resolve("a/B.class").createParentDirectories().writeBytes(byteArrayOf(1))

        updateSessionClasses(target, mapOf("a.B" to byteArrayOf(2), "a.C\$D" to byteArrayOf(3)))

        assertContentEquals(byteArrayOf(2), target.resolve("a/B.class").readBytes())
        assertContentEquals(byteArrayOf(3), target.resolve("a/C\$D.class").readBytes())
    }

    @Test
    fun `test - no session classes - no dirty resolution`() {
        val missing = Files.createTempDirectory("chr-session-classes").resolve("missing")

        assertNull(dirtyComposeGroupKeys(missing, listOf(sampleBytecode)))
        updateSessionClasses(missing, mapOf(sampleName to sampleBytecode))
        assertFalse(missing.exists())
    }

    @Test
    fun `test - unchanged class without composables - no dirty group`() {
        val target = Files.createTempDirectory("chr-session-classes")
        updateSessionClasses(target, mapOf(sampleName to sampleBytecode))
        assertTrue(target.resolve(sampleEntry).exists())

        assertEquals(emptySet(), dirtyComposeGroupKeys(target, listOf(sampleBytecode)))
    }
}
