/*
 * Copyright 2024-2026 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

@file:OptIn(DelicateHotReloadApi::class)

package org.jetbrains.compose.reload.android

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import dalvik.system.BaseDexClassLoader
import org.jetbrains.compose.reload.DelicateHotReloadApi
import org.jetbrains.compose.reload.ExperimentalHotReloadApi
import org.jetbrains.compose.reload.core.HotReloadEnvironment
import org.jetbrains.compose.reload.core.HotReloadProperty
import org.jetbrains.compose.reload.core.Try
import org.jetbrains.compose.reload.core.createLogger
import org.jetbrains.compose.reload.core.error
import org.jetbrains.compose.reload.core.info
import org.jetbrains.compose.reload.core.toLeft
import org.jetbrains.compose.reload.core.toRight
import org.jetbrains.compose.reload.core.warn
import org.jetbrains.compose.reload.orchestration.OrchestrationMessageId
import org.jetbrains.compose.reload.shared.ReloadResult
import org.jetbrains.compose.reload.shared.enableComposeHotReloadMode
import org.jetbrains.compose.reload.shared.executeAfterHotReloadListeners
import org.jetbrains.compose.reload.shared.invalidateGroupsWithKey
import org.jetbrains.compose.reload.shared.reloadCompositionState
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

internal const val LOG_TAG = "ComposeHotReload"

private val logger = createLogger()

/** Name of the native JVMTI agent library (see `cpp/CMakeLists.txt`). */
private const val AGENT_LIB = "composehotreloadagent"
private const val AGENT_SO = "lib$AGENT_LIB.so"

/**
 * Entry point of the Compose Hot Reload runtime on Android.
 *
 * Responsibilities:
 *  - attach the native JVMTI agent so class bodies can be redefined ([org.jetbrains.compose.reload.android.NativeRedefiner.redefine]);
 *  - enable Compose hot-reload mode on the application classloader;
 *  - drive recomposition after a reload ([invalidateGroupsWithKey] / [reloadCompositionState]).
 *
 * Scope: **method-body-only** changes (ART's built-in `RedefineClasses` limit). Added methods
 * and fields are reloaded with ART's structural redefinition (API 30+) when
 * [HotReloadProperty.AndroidStructuralChangesEnabled] is set.
 *
 * Requirements: a **debuggable** app on API 28+ (JVMTI attach preconditions).
 */
object AndroidHotReloadRuntime {

    @Volatile
    private var initialized = false

    /**
     * The application's class loader, set once by [initialize] and alive for the whole process:
     * Android has exactly one app class loader, so unlike the desktop agent — which discovers
     * class loaders dynamically as Compose classes load and therefore keeps them in a lock-guarded
     * `WeakHashMap` — a single volatile reference is the whole bookkeeping.
     */
    @Volatile
    private var composeClassLoader: ClassLoader? = null
    @Volatile
    private var newClassesDir: File? = null
    private val newClassesBatch = AtomicInteger()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** `true` once [initialize] has attached the agent and enabled Compose hot-reload mode. */
    val isHotReloadActive: Boolean get() = initialized

    /**
     * Initializes the runtime: attaches the JVMTI agent and enables Compose hot-reload mode.
     * Called by [HotReloadInitProvider] at app startup; idempotent.
     *
     * @return `true` if the runtime is active afterwards.
     */
    @SuppressLint("ObsoleteSdkInt")
    fun initialize(context: Context): Boolean {
        if (initialized) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            logger.warn("Hot reload requires API 28+ (JVMTI attach); running inactive")
            return false
        }
        val appContext = context.applicationContext
        val loader = appContext.classLoader
        composeClassLoader = loader
        newClassesDir = File(appContext.codeCacheDir, "compose-hot-reload").apply { deleteRecursively() }
        val attached = attachAgent(appContext)
        if (!attached) {
            logger.warn("Agent not attached; hot reload inactive")
            return false
        }
        enableComposeHotReloadMode(loader)
        initialized = true
        System.setProperty(HotReloadProperty.IsHotReloadActive.key, "true")
        logger.info("Compose Hot Reload runtime initialized")
        return true
    }

    /**
     * Applies a reload batch ([dexByClassName]: fully-qualified class name -> DEX bytes of exactly
     * that class): adds the classes the app does not have yet to its class loader and redefines the
     * others as one all-or-nothing JVMTI call, then performs a single composition reload and fires
     * the after-reload hooks on the main thread.
     */
    fun handleReloadRequest(
        reloadRequestId: OrchestrationMessageId, dexByClassName: Map<String, ByteArray>,
    ): Throwable? {
        if (!initialized) return IllegalStateException("handleReloadRequest called before initialize()")
        val error = applyChanges(dexByClassName)
        if (error != null) {
            runOnMain { fireAfterHotReload(reloadRequestId, error.toRight()) }
            return error
        }
        runOnMain {
            reloadCompositionState()
            fireAfterHotReload(reloadRequestId, AndroidReload.toLeft())
        }
        return null
    }

    @OptIn(ExperimentalHotReloadApi::class)
    private fun applyChanges(dexByClassName: Map<String, ByteArray>): Throwable? {
        val loader = composeClassLoader ?: return IllegalStateException("hot reload class loader is not available")

        /* Resolve every target first: a class that cannot be resolved must fail the batch before
           anything is submitted to JVMTI. */
        val targets = ArrayList<Class<*>>(dexByClassName.size)
        val dexes = ArrayList<ByteArray>(dexByClassName.size)
        val newClasses = LinkedHashMap<String, ByteArray>()
        for ((className, dex) in dexByClassName) {
            val target = try {
                Class.forName(className, false, loader)
            } catch (_: ClassNotFoundException) {
                newClasses[className] = dex
                continue
            } catch (t: Throwable) {
                logger.warn("handleReloadRequest: class not found: $className", t)
                return t
            }
            targets.add(target)
            dexes.add(dex)
        }

        if (newClasses.isNotEmpty()) {
            try {
                addNewClassesToAppClassloader(loader, newClasses)
            } catch (t: Throwable) {
                logger.warn("handleReloadRequest: failed to add new classes: ${newClasses.keys}", t)
                return t
            }
        }
        if (targets.isEmpty()) return null

        /* One JVMTI call redefines the whole batch: all classes or none. Structural redefinition
           is the fallback for the changes RedefineClasses rejects, never the first attempt. */
        val classes = targets.toTypedArray()
        val bytes = dexes.toTypedArray()
        var rc = NativeRedefiner.redefine(classes, bytes, structurally = false)
        val canRedefineStructurally = rc in structuralChanges && NativeRedefiner.canRedefineStructurally()
        if (canRedefineStructurally && HotReloadEnvironment.androidStructuralChangesEnabled) {
            rc = NativeRedefiner.redefine(classes, bytes, structurally = true)
        }
        if (rc != 0) {
            val advice = when {
                canRedefineStructurally && !HotReloadEnvironment.androidStructuralChangesEnabled ->
                    "Restart the app to apply this change, or run with " +
                        "-P${HotReloadProperty.AndroidStructuralChangesEnabled.key}=true to hot reload it."
                else -> "Restart the app to apply this change."
            }
            val error = RuntimeException(
                "${redefinitionFailure(rc)} (JVMTI error $rc) in ${targets.map { it.name }}. $advice"
            )
            logger.warn(error.message ?: "redefine failed", error)
            return error
        }
        return null
    }

    private fun addNewClassesToAppClassloader(loader: ClassLoader, dexByClassName: Map<String, ByteArray>) {
        val root = checkNotNull(newClassesDir) { "hot reload dex directory is not available" }
        val dir = File(root, newClassesBatch.incrementAndGet().toString()).apply { mkdirs() }
        val dexFiles = dexByClassName.map { (className, dex) ->
            File(dir, "$className.dex").apply {
                writeBytes(dex)
                /* Android 14 and later refuse to load a writable dex file. */
                setReadOnly()
            }
        }
        BaseDexClassLoader::class.java.getDeclaredMethod("addDexPath", String::class.java)
            .invoke(loader, dexFiles.joinToString(File.pathSeparator) { it.absolutePath })
        logger.info("Added new classes to the app class loader: ${dexByClassName.keys}")
    }

    /** Fires after-reload hooks (see `hot-reload-runtime-api`). */
    private fun fireAfterHotReload(reloadRequestId: OrchestrationMessageId, result: Try<ReloadResult>) {
        try {
            executeAfterHotReloadListeners(reloadRequestId, result)
        } catch (t: Throwable) {
            logger.warn("afterHotReload listener failed", t)
        }
    }

    /** Fine-grained invalidation of the Compose groups matching [key] (compiler group key). */
    fun invalidateGroupsWithKey(key: Int) {
        val loader = composeClassLoader ?: return
        runOnMain { invalidateGroupsWithKey(loader, key) }
    }

    /** Hard composition reload (dispose + recompose from scratch); also resets error states. */
    fun reloadCompositionState() {
        val loader = composeClassLoader ?: return
        reloadCompositionState(loader)
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    /**
     * Attaches the JVMTI agent.
     *
     * The `.so` is materialized to a clean path under `filesDir` because
     * [Debug.attachJvmtiAgent] rejects agent paths containing `=` (the install
     * `nativeLibraryDir` contains base64 `==`). The same file is [System.load]ed so the
     * JNI `redefine` symbol resolves against the same shared object that runs `Agent_OnAttach`.
     */
    @SuppressLint("UnsafeDynamicallyLoadedCode")
    private fun attachAgent(context: Context): Boolean {
        return try {
            val dst = File(context.filesDir, AGENT_SO)
            if (!materializeAgent(context, dst)) return false
            System.load(dst.absolutePath)
            Debug.attachJvmtiAgent(dst.absolutePath, null, javaClass.classLoader)
            logger.info("JVMTI agent attached from ${dst.absolutePath}")
            true
        } catch (t: Throwable) {
            logger.error("attachAgent failed", t)
            false
        }
    }

    /**
     * Copies the agent `.so` into [dst], preferring the extracted `nativeLibraryDir` copy and
     * falling back to extracting it from the APK (covers `extractNativeLibs=false` packaging).
     *
     * The copy is made **read-only**: Android (observed on API 37) refuses `System.load` of
     * writable `.so` files ("Attempt to load writable file"). Any previous read-only copy is
     * deleted first — re-opening it for writing would fail with `EACCES`.
     */
    private fun materializeAgent(context: Context, dst: File): Boolean {
        if (dst.exists() && !dst.delete()) {
            logger.warn("Could not remove previous agent copy: $dst")
            return false
        }

        val copied = copyFromNativeLibraryDir(context, dst) || copyFromApk(context, dst)
        if (!copied) {
            logger.error("$AGENT_SO not found in nativeLibraryDir or APK")
            return false
        }
        dst.setReadOnly()
        return true
    }

    private fun copyFromNativeLibraryDir(context: Context, dst: File): Boolean {
        val fromDir = File(context.applicationInfo.nativeLibraryDir, AGENT_SO)
        if (!fromDir.exists()) return false
        fromDir.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
        return true
    }

    /** Extracts the `.so` from the APK — the only location when `extractNativeLibs=false`. */
    private fun copyFromApk(context: Context, dst: File): Boolean {
        val apkPath = context.applicationInfo.sourceDir
        ZipFile(apkPath).use { zip ->
            for (abi in Build.SUPPORTED_ABIS) {
                val entry = zip.getEntry("lib/$abi/$AGENT_SO") ?: continue
                zip.getInputStream(entry).use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
                return true
            }
        }
        return false
    }
}

/** The [ReloadResult] of a successful (method-body-only) redefinition on ART. */
private object AndroidReload : ReloadResult

private const val JVMTI_ERROR_UNSUPPORTED_REDEFINITION_METHOD_ADDED = 63
private const val JVMTI_ERROR_UNSUPPORTED_REDEFINITION_SCHEMA_CHANGED = 64

/** The changes RedefineClasses rejects and ART's structural redefinition accepts. */
private val structuralChanges = setOf(
    JVMTI_ERROR_UNSUPPORTED_REDEFINITION_METHOD_ADDED,
    JVMTI_ERROR_UNSUPPORTED_REDEFINITION_SCHEMA_CHANGED,
)

/**
 * A readable reason for a JVMTI error code of a class redefinition. The codes are defined in
 * https://android.googlesource.com/platform/art/+/refs/heads/main/openjdkjvmti/include/jvmti.h
 */
internal fun redefinitionFailure(jvmtiError: Int): String = when (jvmtiError) {
    60 -> "The new class file is malformed"
    62 -> "The new class failed verification"
    63 -> "A method was added"
    64 -> "A field was added, removed or changed"
    66 -> "A superclass or an implemented interface changed"
    67 -> "A method was removed"
    69 -> "The class name does not match the loaded class"
    70 -> "The modifiers of a class changed"
    71 -> "The modifiers of a method changed"
    79 -> "The class cannot be modified"
    else -> "RedefineClasses failed"
}
