/*
 * Copyright 2024-2026 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package org.jetbrains.compose.reload.gradle.android

import org.gradle.api.Project
import org.gradle.api.logging.Logger
import org.jetbrains.compose.reload.core.BuildSystem
import org.jetbrains.compose.reload.core.HotReloadProperty
import org.jetbrains.compose.reload.core.Os
import org.jetbrains.compose.reload.gradle.composeReloadGradleBuildOptimize
import org.jetbrains.compose.reload.gradle.composeReloadGradleBuildOptimizeUnsafe
import org.jetbrains.compose.reload.gradle.composeReloadGradleWarmupEnabled
import org.jetbrains.compose.reload.gradle.composeReloadLogLevel
import org.jetbrains.compose.reload.gradle.composeReloadLogStdout
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.absolutePathString

/*
 * The devtools of an Android session.
 *
 * On desktop, the application launches the devtools, which hosts the session's orchestration. On Android, the
 * run task ('ComposeHotAndroidRunTask') hosts it, and launches the devtools (headless) as a client once the
 * IDE awaits the session, or always in '--auto' mode. The devtools then answers the IDE's 'RecompileRequest's
 * by building the session's reload task ('GradleRecompiler'), hosts the continuous recompiler in '--auto'
 * mode, and publishes the 'ReloadState'.
 */

internal const val HOT_ANDROID_DEVTOOLS_MAIN_CLASS = "org.jetbrains.compose.devtools.Main"

/**
 * The devtools properties known when configuring the run task: the reload build, configured like the one of
 * the desktop devtools (see 'ComposeHotReloadArguments').
 */
internal fun Project.hotAndroidDevToolsProperties(reloadTaskName: String): Map<String, String> = mapOf(
    HotReloadProperty.DevToolsEnabled.key to "true",
    HotReloadProperty.DevToolsIsHeadless.key to "true",
    HotReloadProperty.BuildSystem.key to BuildSystem.Gradle.name,
    HotReloadProperty.GradleBuildRoot.key to rootDir.absolutePath,
    HotReloadProperty.GradleBuildProject.key to path,
    HotReloadProperty.GradleBuildTask.key to reloadTaskName,
    HotReloadProperty.GradleWarmupEnabled.key to composeReloadGradleWarmupEnabled.toString(),
    HotReloadProperty.GradleBuildOptimize.key to composeReloadGradleBuildOptimize.toString(),
    HotReloadProperty.GradleBuildOptimizeUnsafe.key to composeReloadGradleBuildOptimizeUnsafe.toString(),
    HotReloadProperty.GradleOfflineMode.key to gradle.startParameter.isOffline.toString(),
    HotReloadProperty.LogLevel.key to composeReloadLogLevel.name,
    HotReloadProperty.LogStdout.key to composeReloadLogStdout.toString(),
)

/**
 * The devtools properties only known once the session runs.
 *
 * @param orchestrationPort the session's orchestration server, which the devtools connects to as a client
 * @param pidFile the session's pid file, owned by the Gradle process running the session (the parent of the devtools)
 * @param isContinuous whether the devtools hosts a continuous recompiler watching the sources ('--auto');
 * when `false` it only answers explicit recompile requests.
 */
internal fun hotAndroidDevToolsSessionProperties(
    orchestrationPort: Int,
    pidFile: Path,
    javaHome: Path,
    isContinuous: Boolean,
): Map<String, String> = mapOf(
    HotReloadProperty.OrchestrationPort.key to orchestrationPort.toString(),
    HotReloadProperty.ParentPid.key to ProcessHandle.current().pid().toString(),
    HotReloadProperty.PidFile.key to pidFile.absolutePathString(),
    HotReloadProperty.GradleJavaHome.key to javaHome.absolutePathString(),
    HotReloadProperty.GradleBuildContinuous.key to isContinuous.toString(),
)

/**
 * The command launching the devtools, as the desktop application launches it (see the agent's 'devTools.kt').
 * TODO: extract to common code.
 */
internal fun hotAndroidDevToolsCommand(
    javaExecutable: Path,
    classpath: Collection<File>,
    properties: Map<String, String>,
): List<String> = buildList {
    add(javaExecutable.absolutePathString())
    add("-Xmx256M")
    add("-XX:MaxGCPauseMillis=42")
    /* No dock icon: the devtools is headless */
    if (Os.currentOrNull() == Os.MacOs) add("-Dapple.awt.UIElement=true")
    add("-cp")
    add(classpath.joinToString(File.pathSeparator) { it.absolutePath })
    properties.forEach { (key, value) -> add("-D$key=$value") }
    add(HOT_ANDROID_DEVTOOLS_MAIN_CLASS)
}

/**
 * The running devtools of a session; its output goes to the [logFile].
 */
internal class HotAndroidDevTools private constructor(
    private val process: Process,
    val logFile: File,
) {
    private val isStopping = AtomicBoolean(false)

    /**
     * Stops the devtools: it exits on its own once the session's orchestration server closed.
     * Otherwise, it is destroyed (its shutdown hooks stop a running reload build).
     */
    fun stop() {
        isStopping.set(true)
        if (process.waitFor(5, TimeUnit.SECONDS)) return
        process.destroy()
        if (process.waitFor(5, TimeUnit.SECONDS)) return
        process.destroyForcibly()
    }

    companion object {
        fun start(command: List<String>, logFile: File, logger: Logger): HotAndroidDevTools {
            logFile.parentFile?.mkdirs()
            logger.info("Compose Hot Reload (Android): starting devtools: ${command.joinToString(" ")}")

            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(logFile)
                .start()

            val devTools = HotAndroidDevTools(process, logFile)
            process.onExit().thenAccept { exited ->
                if (devTools.isStopping.get()) return@thenAccept
                logger.warn(
                    "Compose Hot Reload (Android): devtools exited unexpectedly (exit=${exited.exitValue()}): " +
                        "reloading from the IDE is unavailable. See '${logFile.absolutePath}'"
                )
            }

            return devTools
        }
    }
}
