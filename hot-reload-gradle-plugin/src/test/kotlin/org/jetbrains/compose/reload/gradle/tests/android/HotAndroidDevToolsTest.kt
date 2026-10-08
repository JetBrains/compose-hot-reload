/*
 * Copyright 2024-2026 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package org.jetbrains.compose.reload.gradle.tests.android

import org.gradle.api.Project
import org.gradle.kotlin.dsl.withType
import org.jetbrains.compose.reload.core.HotReloadProperty
import org.jetbrains.compose.reload.gradle.android.ComposeHotAndroidRunTask
import org.jetbrains.compose.reload.gradle.android.HOT_ANDROID_DEVTOOLS_MAIN_CLASS
import org.jetbrains.compose.reload.gradle.android.hotAndroidDevToolsCommand
import org.jetbrains.compose.reload.gradle.android.hotAndroidDevToolsSessionProperties
import org.jetbrains.compose.reload.gradle.utils.AndroidProjectKind
import org.jetbrains.compose.reload.gradle.utils.androidProject
import org.jetbrains.compose.reload.gradle.utils.evaluate
import java.io.File
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HotAndroidDevToolsTest {

    @Test
    fun `test - devtools classpath - ide build`() = withSystemProperty(HotReloadProperty.IdeaComposeHotReload.key, "true") {
        val project = androidProject(AndroidProjectKind.Kmp)
        project.evaluate()

        assertTrue(project.runTask().devToolsClasspath.from.isNotEmpty(), "Expected the devtools classpath in IDE builds")
    }

    @Test
    fun `test - devtools classpath - ide build - devtools disabled`() =
        withSystemProperty(HotReloadProperty.IdeaComposeHotReload.key, "true") {
            withSystemProperty(HotReloadProperty.DevToolsEnabled.key, "false") {
                val project = androidProject(AndroidProjectKind.Kmp)
                project.evaluate()

                assertEquals(emptySet(), project.runTask().devToolsClasspath.from)
            }
        }

    @Test
    fun `test - devtools classpath - command line build`() {
        val project = androidProject(AndroidProjectKind.Kmp)
        project.evaluate()

        /*
         * The classpath is wired in every build so '--auto' is always available: the devtools hosts the
         * continuous recompiler. The classpath is resolved only when the task starts it.
         */
        assertTrue(project.runTask().devToolsClasspath.from.isNotEmpty(), "Expected the devtools classpath")
    }

    @Test
    fun `test - devtools properties`() {
        val project = androidProject(AndroidProjectKind.Kmp)
        project.evaluate()

        val properties = project.runTask().devToolsProperties.get()
        assertEquals("true", properties[HotReloadProperty.DevToolsIsHeadless.key])
        assertEquals("Gradle", properties[HotReloadProperty.BuildSystem.key])
        assertEquals(project.rootDir.absolutePath, properties[HotReloadProperty.GradleBuildRoot.key])
        assertEquals(project.path, properties[HotReloadProperty.GradleBuildProject.key])
        assertEquals("hotReloadAndroid", properties[HotReloadProperty.GradleBuildTask.key])
        /* Continuous mode is only decided when the session runs ('--auto'), not at configuration time */
        assertNull(properties[HotReloadProperty.GradleBuildContinuous.key])
    }

    @Test
    fun `test - devtools properties - kotlin android`() {
        val project = androidProject(AndroidProjectKind.KotlinAndroid)
        project.evaluate()

        assertEquals(
            "hotReload",
            project.runTask().devToolsProperties.get()[HotReloadProperty.GradleBuildTask.key]
        )
    }

    @Test
    fun `test - session properties - explicit mode`() {
        val pidFile = Path("build/run/androidComposeHotReload/androidComposeHotReload.pid")
        val javaHome = Path("/jdk")

        assertEquals(
            mapOf(
                HotReloadProperty.OrchestrationPort.key to "2411",
                HotReloadProperty.ParentPid.key to ProcessHandle.current().pid().toString(),
                HotReloadProperty.PidFile.key to pidFile.absolutePathString(),
                HotReloadProperty.GradleJavaHome.key to javaHome.absolutePathString(),
                HotReloadProperty.GradleBuildContinuous.key to "false",
            ),
            hotAndroidDevToolsSessionProperties(
                orchestrationPort = 2411, pidFile = pidFile, javaHome = javaHome, isContinuous = false
            )
        )
    }

    @Test
    fun `test - session properties - auto mode`() {
        val sessionProperties = hotAndroidDevToolsSessionProperties(
            orchestrationPort = 2411,
            pidFile = Path("build/run/androidComposeHotReload/androidComposeHotReload.pid"),
            javaHome = Path("/jdk"),
            isContinuous = true,
        )

        /* In '--auto' sessions the devtools hosts a continuous recompiler, like on desktop */
        assertEquals("true", sessionProperties[HotReloadProperty.GradleBuildContinuous.key])
    }

    @Test
    fun `test - command`() {
        val command = hotAndroidDevToolsCommand(
            javaExecutable = Path("/jdk/bin/java"),
            classpath = listOf(File("/repo/devtools.jar"), File("/repo/compose.jar")),
            properties = mapOf("compose.reload.a" to "1", "compose.reload.b" to "2"),
        )

        assertEquals(Path("/jdk/bin/java").absolutePathString(), command.first())
        assertEquals(HOT_ANDROID_DEVTOOLS_MAIN_CLASS, command.last())

        val classpath = command[command.indexOf("-cp") + 1]
        assertEquals(
            listOf(File("/repo/devtools.jar").absolutePath, File("/repo/compose.jar").absolutePath),
            classpath.split(File.pathSeparator)
        )

        assertEquals(
            listOf("-Dcompose.reload.a=1", "-Dcompose.reload.b=2"),
            command.filter { it.startsWith("-Dcompose.reload.") }
        )
    }

    private fun Project.runTask(): ComposeHotAndroidRunTask =
        tasks.withType<ComposeHotAndroidRunTask>().single()

    private fun <T> withSystemProperty(key: String, value: String, block: () -> T): T {
        val previous = System.getProperty(key)
        System.setProperty(key, value)
        try {
            return block()
        } finally {
            if (previous == null) System.clearProperty(key) else System.setProperty(key, previous)
        }
    }
}
