/*
 * Copyright 2024-2026 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package org.jetbrains.compose.reload.gradle.android

import org.jetbrains.compose.reload.analysis.ClassInfo
import org.jetbrains.compose.reload.analysis.MutableApplicationInfo
import org.jetbrains.compose.reload.analysis.resolveDirtyScopes
import org.jetbrains.compose.reload.core.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.ZipFile
import kotlin.io.path.createParentDirectories
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile

internal const val SESSION_CLASSES_DIR = "session-classes"

internal fun collectSessionClasses(classpath: Iterable<File>, target: Path) {
    target.toFile().deleteRecursively()
    for (root in classpath) {
        if (root.isDirectory) {
            root.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { file ->
                val destination = target.resolve(file.relativeTo(root).invariantSeparatorsPath)
                destination.createParentDirectories()
                Files.copy(file.toPath(), destination, REPLACE_EXISTING)
            }
        } else if (root.isFile && root.extension == "jar") {
            ZipFile(root).use { zip ->
                zip.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".class") }.forEach { entry ->
                    val destination = target.resolve(entry.name).normalize()
                    if (!destination.startsWith(target)) return@forEach
                    destination.createParentDirectories()
                    zip.getInputStream(entry).use { input -> Files.copy(input, destination, REPLACE_EXISTING) }
                }
            }
        }
    }
}

internal fun updateSessionClasses(target: Path, bytecodeByClassName: Map<String, ByteArray>) {
    if (!Files.isDirectory(target)) return
    bytecodeByClassName.forEach { (className, bytecode) ->
        val destination = target.resolve(className.replace('.', '/') + ".class")
        destination.createParentDirectories()
        Files.write(destination, bytecode)
    }
}

internal fun dirtyComposeGroupKeys(sessionClasses: Path, reloadedClasses: Collection<ByteArray>): Set<Int>? {
    if (!Files.isDirectory(sessionClasses)) return null
    val current = MutableApplicationInfo()
    Files.walk(sessionClasses).use { files ->
        files.filter { it.isRegularFile() && it.extension == "class" }.forEach { file ->
            ClassInfo(Files.readAllBytes(file))?.let(current::add)
        }
    }
    val redefined = MutableApplicationInfo()
    reloadedClasses.forEach { bytecode -> ClassInfo(bytecode)?.let(redefined::add) }
    return Context().resolveDirtyScopes(current, redefined).dirtyScopes
        .mapNotNullTo(LinkedHashSet()) { scope -> scope.group?.key }
}
