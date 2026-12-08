/*
 * Copyright 2024-2026 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

@file:Suppress("DuplicatedCode")

package org.jetbrains.compose.reload.orchestration

import org.jetbrains.compose.reload.ExperimentalHotReloadApi
import org.jetbrains.compose.reload.InternalHotReloadApi
import org.jetbrains.compose.reload.core.Context
import org.jetbrains.compose.reload.core.Environment
import org.jetbrains.compose.reload.core.HotReloadEnvironment
import org.jetbrains.compose.reload.core.Logger
import org.jetbrains.compose.reload.core.Logger.Level
import org.jetbrains.compose.reload.core.WindowId
import org.jetbrains.compose.reload.core.displayString
import org.jetbrains.compose.reload.core.withLinearClosure
import java.io.File
import java.io.Serializable
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.nio.file.Path
import kotlin.uuid.ExperimentalUuidApi

@OptIn(ExperimentalUuidApi::class)
@SubclassOptInRequired(InternalHotReloadApi::class)
public abstract class OrchestrationMessage
internal constructor() : OrchestrationPackage(), Serializable {

    internal companion object {
        internal const val serialVersionUID = -8290608363400259915
    }

    /**
     * Requests that all participants in the orchestration are supposed to shut down.
     * Note: Closing the [OrchestrationServer] is also supposed to close all clients.
     */
    public data class ShutdownRequest @JvmOverloads constructor(
        public val reason: String? = null,

        /**
         * When provided, the ShutdownRequest is only valid for the application associated with the
         * given [pidFile]
         */
        public val pidFile: File? = null,

        /**
         * When provided, the ShutdownRequest is only valid for the application with the given pid
         */
        public val pid: Long? = null,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }


        /**
         * @return true: If the request is applicable to the current application, given
         * the provided constraints ([pidFile], [pid])
         */
        public fun isApplicable(): Boolean = isApplicable(HotReloadEnvironment.pidFile, currentProcessId())

        public fun isApplicable(toPidFile: Path?, toPid: Long = currentProcessId()): Boolean {
            if (pidFile != null) {
                return toPidFile?.toFile()?.absoluteFile == pidFile.absoluteFile
            }

            if (pid != null) {
                return pid == toPid
            }

            return true
        }
    }

    /**
     * Sent once a new connection with a client was established
     * @param clientId: uuid used which identifies the connection
     */
    public data class ClientConnected(
        public val clientId: OrchestrationClientId,
        public val clientRole: OrchestrationClientRole,
        public val clientPid: Long? = null
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun toString(): String {
            return "ClientConnected($clientRole)"
        }
    }

    /**
     * Sent once a connection with a client was closed/disconnected
     * @param clientId: uuid which identifies the connection (same as [ClientConnected.clientId])
     */
    public data class ClientDisconnected(
        public val clientId: OrchestrationClientId,
        public val clientRole: OrchestrationClientRole,
    ) : OrchestrationMessage() {

        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun toString(): String {
            return "ClientDisconnected($clientRole)"
        }
    }

    /**
     * Deprecated
     * This messages was used to indicate that the 'recompiler' is ready.
     * With newer compilation models, the recompiler can be invoked directly after starting the app
     * and therefore is always considered ready.
     *
     * Indicates that the 'recompiler' is ready to receive requests.
     * If the build is continuous, then this is sent by the Gradle daemon which gets alive.
     * If the build is not continuous, then the message will be sent once the agent is ready to
     * handle recompile requests.
     *
     * Note: This message can be sent multiple times!
     */
    @Deprecated("This message is not required anymore")
    public class RecompilerReady : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * If the compilation is not setup 'continuously', then a [RecompileRequest] will signal to
     * start a compile-step potentially leading to a reload (if the classes have changed)
     */
    public class RecompileRequest : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * Response to a given [RecompileRequest].
     * The exitCode is optional, as it may happen that the process gets interrupted.
     */
    public class RecompileResult(
        public val recompileRequestId: OrchestrationMessageId,
        /**
         * The exitCode of the recompilation process, or null if the process failed to launch or
         * was interrupted before finishing.
         */
        public val exitCode: Int?
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun hashCode(): Int {
            var hashCode = recompileRequestId.hashCode()
            hashCode = 31 * hashCode + (exitCode?.hashCode() ?: 0)
            return hashCode
        }

        override fun equals(other: Any?): Boolean {
            if (other === this) return true
            if (!super.equals(other)) return false
            if (other !is RecompileResult) return false
            if (other.recompileRequestId != recompileRequestId) return false
            if (other.exitCode != exitCode) return false
            return true
        }
    }

    public sealed class BuildEvent : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    public class BuildStarted : BuildEvent() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    public class BuildFinished : BuildEvent() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    public data class BuildTaskResult(
        public val taskId: String,
        public val isSuccess: Boolean,
        public val isSkipped: Boolean,
        public val startTime: Long?,
        public val endTime: Long?,
        public val failures: List<BuildTaskFailure>
    ) : BuildEvent() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        public data class BuildTaskFailure(
            val message: String?,
            val description: String?,
        ) : Serializable {
            internal companion object {
                @Suppress("unused")
                internal const val serialVersionUID: Long = 0L
            }
        }
    }

    /**
     * Signals to the application (agent) that it should reload the provided classes.
     *
     * Note: In case of any failure of a reload of classes, the 'pending changes'
     * will be kept by the Agent: This means, that a 'retry' is effectively just a request without
     * additional changed files
     *
     * Note 2: This entity, while being named 'Reload Classes Request' will also carry changed
     * resource files (not just classes). It will be renamed to 'Reload Changes Request' once the protocol
     * is stabilized.
     */
    public data class ReloadClassesRequest(
        val changedClassFiles: Map<File, ChangeType> = emptyMap()
    ) : OrchestrationMessage() {
        public companion object Key : Context.Key.Optional<ReloadClassesRequest>() {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        public enum class ChangeType : Serializable {
            Modified, Added, Removed;

            internal companion object {
                @Suppress("unused")
                internal const val serialVersionUID: Long = 0L
            }
        }
    }

    public data class ReloadClassesResult(
        val reloadRequestId: OrchestrationMessageId,
        val isSuccess: Boolean,
        val errorMessage: String? = null,
        val errorStacktrace: List<StackTraceElement>? = null,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * Android/ART transport for a class reload.
     *
     * Unlike [ReloadClassesRequest] (which ships file *paths* and assumes the recompiler and the
     * application share a filesystem), this request carries the actual **DEX bytes** of the
     * changed class(es). This is required on Android because (a) the device filesystem is separate
     * from the host — the app is reached over the orchestration socket via `adb reverse` — and
     * (b) ART's `RedefineClasses` requires a DEX payload, not a Java `.class`.
     *
     * The response is a [ReloadClassesResult] whose [ReloadClassesResult.reloadRequestId] matches
     * this request's [messageId].
     *
     * @param dexByClassName maps each fully-qualified (dot-separated) class name to the bytes of a
     * DEX file that redefines it. ART's method-body-only limit still applies to each entry.
     */
    public class ReloadDexRequest(
        public val dexByClassName: Map<String, ByteArray>,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun toString(): String {
            return "ReloadDexRequest(${dexByClassName.keys})"
        }

        override fun hashCode(): Int {
            var hashCode = 0
            dexByClassName.forEach { (className, dex) ->
                hashCode = 31 * hashCode + className.hashCode()
                hashCode = 31 * hashCode + dex.contentHashCode()
            }
            return hashCode
        }

        override fun equals(other: Any?): Boolean {
            if (other === this) return true
            if (other !is ReloadDexRequest) return false
            if (other.dexByClassName.keys != dexByClassName.keys) return false
            return dexByClassName.all { (className, dex) ->
                other.dexByClassName[className]?.contentEquals(dex) == true
            }
        }
    }

    /**
     * Requests the client to take (and send) a screenshot:
     * Note, only special clients (e.g. clients under test) do support this.
     */
    @Deprecated("Use ScreenshotRequest instead", ReplaceWith("ScreenshotRequest"))
    public class TakeScreenshotRequest : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * A screenshot was taken (as response to [TakeScreenshotRequest])
     * @param format the image format (for example, 'png')
     * @param data the raw image data)
     */
    @Deprecated("Use ScreenshotResult instead", ReplaceWith("ScreenshotResult"))
    public class Screenshot(
        public val format: String,
        public val data: ByteArray
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun hashCode(): Int {
            var hashCode = format.hashCode()
            hashCode = 31 * hashCode + data.contentHashCode()
            return hashCode
        }

        override fun equals(other: Any?): Boolean {
            if (other === this) return true
            if (other !is Screenshot) return false
            if (other.format != format) return false
            if (!other.data.contentEquals(data)) return false
            return true
        }
    }

    /**
     * Requests a screenshot from the application.
     * The response is [ScreenshotResult] with [ScreenshotResult.screenshotRequestId]
     * matching this request's [messageId].
     *
     * @param windowId the target window (as reported by [ApplicationWindowPositioned]). When `null`,
     * the request is broadcast to every registered window, yielding one [ScreenshotResult] per window
     * (all sharing this request's [messageId]); pass a concrete id to target a single window and
     * receive exactly one response.
     */
    @ExperimentalHotReloadApi
    public class ScreenshotRequest @JvmOverloads constructor(
        public val windowId: WindowId? = null,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * Response to a [ScreenshotRequest], carrying the screenshot image data or an error.
     * @param screenshotRequestId the [OrchestrationMessageId] of the originating [ScreenshotRequest]
     * @param format the image format (for example, 'png'), empty if [isSuccess] is false
     * @param data the raw image data, empty if [isSuccess] is false
     * @param isSuccess whether the screenshot was captured successfully
     * @param errorMessage an error description if [isSuccess] is false
     * @param windowId the window that produced this result, or `null` when produced without a window
     * (for example, in headless mode).
     */
    @ExperimentalHotReloadApi
    public class ScreenshotResult @JvmOverloads constructor(
        public val screenshotRequestId: OrchestrationMessageId,
        public val format: String = "",
        public val data: ByteArray = ByteArray(0),
        public val isSuccess: Boolean = true,
        public val errorMessage: String? = null,
        public val windowId: WindowId? = null,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun hashCode(): Int {
            var hashCode = screenshotRequestId.hashCode()
            hashCode = 31 * hashCode + format.hashCode()
            hashCode = 31 * hashCode + data.contentHashCode()
            hashCode = 31 * hashCode + isSuccess.hashCode()
            hashCode = 31 * hashCode + (errorMessage?.hashCode() ?: 0)
            hashCode = 31 * hashCode + (windowId?.hashCode() ?: 0)
            return hashCode
        }

        override fun equals(other: Any?): Boolean {
            if (other === this) return true
            if (other !is ScreenshotResult) return false
            if (other.screenshotRequestId != screenshotRequestId) return false
            if (other.format != format) return false
            if (!other.data.contentEquals(data)) return false
            if (other.isSuccess != isSuccess) return false
            if (other.errorMessage != errorMessage) return false
            if (other.windowId != windowId) return false
            return true
        }
    }

    /**
     * Simple message that can be passed across the whole orchestration:
     * Can be used for very important log messages or for testing.
     */
    public data class LogMessage(
        public override val environment: Environment?,
        public override val loggerName: String?,
        public override val threadName: String?,
        public override val timestamp: Long,
        public override val level: Level,
        public override val message: String,
        public override val throwableClassName: String?,
        public override val throwableMessage: String?,
        public override val throwableStacktrace: List<StackTraceElement>?
    ) : OrchestrationMessage(), Logger.Log {

        public companion object {

            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun toString(): String {
            return displayString(useEffects = false)
        }
    }

    public data class InvalidatedComposeGroupMessage(
        val groupKey: Int,
        val dirtyScopes: List<DirtyScope>,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        public data class DirtyScope(
            val methodName: String,
            val methodDescriptor: String,
            val classId: String,
            val scopeType: ScopeType,
            val sourceFile: String?,
            val firstLineNumber: Int?,
        ) : Serializable {
            internal companion object {
                @Suppress("unused")
                internal const val serialVersionUID: Long = 0L
            }

            public enum class ScopeType : Serializable {
                Method, RestartGroup, ReplaceGroup, SourceInformationMarker;

                internal companion object {
                    @Suppress("unused")
                    internal const val serialVersionUID: Long = 0L
                }
            }
        }
    }

    /**
     * Noop empty message used to ping, or sync with the application.
     */
    public class Ping() : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * Acknowledgement for a given message.
     * Note: There is no guarantee for acks, this message can be used by tooling or in tests if needed
     */
    public data class Ack(
        val acknowledgedMessageId: OrchestrationMessageId
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * An event sent for testing purposes:
     * For example, integration tests will send such payloads to communicate with
     * the 'application under test'
     */
    public data class TestEvent(val payload: Any?) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    @Deprecated("Use 'WindowState' instead")
    public data class ApplicationWindowPositioned(
        val windowId: WindowId,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val isAlwaysOnTop: Boolean,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    @Deprecated("Use 'WindowState' instead")
    public data class ApplicationWindowGone(
        val windowId: WindowId
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    @Deprecated("Use 'WindowState' instead")
    public data class ApplicationWindowGainedFocus(
        val windowId: WindowId
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * Sent once the UI was rendered
     * @param reloadRequestId: The uuid of the [ReloadClassesRequest] which caused the rendering
     * (or null for the initial renderings)
     *
     * @param iteration How often was the UI already re-rendered
     */
    public data class UIRendered(
        val windowId: WindowId?,
        val reloadRequestId: OrchestrationMessageId?,
        val iteration: Int,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    public class UIException(
        public val windowId: WindowId?,
        public val message: String?,
        public val stacktrace: List<StackTraceElement>
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun hashCode(): Int {
            var hashCode = windowId.hashCode()
            hashCode = 31 * hashCode + message.hashCode()
            hashCode = 31 * hashCode + stacktrace.hashCode()
            return hashCode
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is UIException) return false
            if (windowId != other.windowId) return false
            if (message != other.message) return false
            if (stacktrace != other.stacktrace) return false
            return true
        }
    }


    /**
     * Indicates some critical issue that happened on the application.
     * This differs from the [UIException] as this was not caught in when trying to build the UI
     * A typical scenario for this message is forwarding exceptions from an uncaught exception handler.
     */
    public class CriticalException(
        public val clientRole: OrchestrationClientRole,
        public val message: String?,
        public val exceptionClassName: String?,
        public val stacktrace: List<StackTraceElement>
    ) : OrchestrationMessage() {
        public constructor(
            clientRole: OrchestrationClientRole, throwable: Throwable
        ) : this(
            clientRole = clientRole,
            message = throwable.message,
            exceptionClassName = throwable.javaClass.name,
            stacktrace = throwable.withLinearClosure { it.cause }.flatMap { it.stackTrace.toList() }
        )

        override fun toString(): String {
            return "CriticalException($clientRole, $message)"
        }

        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }


    /**
     * Will try to clean the composition (all remembered values will be discarded)
     */
    public class CleanCompositionRequest : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * Will try to re-run all failed compositions
     */
    public class RetryFailedCompositionRequest() : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * Requests the devtools to restart the underlying application.
     */
    public class RestartRequest : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * Requests the application to capture and send the Compose semantic tree.
     *
     * @param windowId the target window (as reported by [ApplicationWindowPositioned]). When `null`,
     * the request is broadcast to every registered window, yielding one [SemanticTreeResult] per window
     * (all sharing this request's [messageId]); pass a concrete id to target a single window and
     * receive exactly one response.
     */
    @ExperimentalHotReloadApi
    public class SemanticTreeRequest @JvmOverloads constructor(
        public val windowId: WindowId? = null,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }
    }

    /**
     * The Compose semantic tree (as response to [SemanticTreeRequest]).
     * @param semanticTreeRequestId the [OrchestrationMessageId] of the originating [SemanticTreeRequest]
     * @param tree JSON representation of the UI component hierarchy including roles, names,
     * descriptions, states, and bounds of each element.
     * @param windowId the window that produced this result, or `null` when produced without a window
     * (for example, in headless mode).
     */
    @ExperimentalHotReloadApi
    public class SemanticTreeResult @JvmOverloads constructor(
        public val semanticTreeRequestId: OrchestrationMessageId,
        public val tree: String,
        public val windowId: WindowId? = null,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun hashCode(): Int {
            var hashCode = semanticTreeRequestId.hashCode()
            hashCode = 31 * hashCode + tree.hashCode()
            hashCode = 31 * hashCode + (windowId?.hashCode() ?: 0)
            return hashCode
        }

        override fun equals(other: Any?): Boolean {
            if (other === this) return true
            if (other !is SemanticTreeResult) return false
            if (other.semanticTreeRequestId != semanticTreeRequestId) return false
            if (other.tree != tree) return false
            if (other.windowId != windowId) return false
            return true
        }
    }

    /**
     * A UI interaction to be invoked on a semantic node identified by [UIActionRequest.nodeId].
     */
    public sealed class UIAction : Serializable {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        public object Click : UIAction() {
            private fun readResolve(): Any = Click
        }

        public object LongClick : UIAction() {
            private fun readResolve(): Any = LongClick
        }

        public data class SetText(public val text: String) : UIAction() {
            internal companion object {
                @Suppress("unused")
                internal const val serialVersionUID: Long = 0L
            }
        }

        public data class ScrollBy(public val deltaX: Float, public val deltaY: Float) : UIAction() {
            internal companion object {
                @Suppress("unused")
                internal const val serialVersionUID: Long = 0L
            }
        }

        public data class ScrollToIndex(public val index: Int) : UIAction() {
            internal companion object {
                @Suppress("unused")
                internal const val serialVersionUID: Long = 0L
            }
        }
    }

    /**
     * Requests the application to perform a [UIAction] on the semantic node with the given [nodeId].
     * The node ID corresponds to the `id` field returned by [SemanticTreeRequest] / [SemanticTreeResult].
     *
     * @param windowId the target window (as reported by [ApplicationWindowPositioned]). When `null`,
     * the request is broadcast to every registered window, yielding one [UIActionResult] per window
     * (all sharing this request's [messageId]); pass a concrete id to target a single window and
     * receive exactly one response.
     */
    @ExperimentalHotReloadApi
    public class UIActionRequest @JvmOverloads constructor(
        public val nodeId: Int,
        public val action: UIAction,
        public val windowId: WindowId? = null,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun hashCode(): Int {
            var hashCode = nodeId.hashCode()
            hashCode = 31 * hashCode + action.hashCode()
            hashCode = 31 * hashCode + (windowId?.hashCode() ?: 0)
            return hashCode
        }

        override fun equals(other: Any?): Boolean {
            if (other === this) return true
            if (other !is UIActionRequest) return false
            if (other.nodeId != nodeId) return false
            if (other.action != action) return false
            if (other.windowId != windowId) return false
            return true
        }
    }

    /**
     * Response to a [UIActionRequest], carrying success/failure information.
     * @param uiActionRequestId the [OrchestrationMessageId] of the originating [UIActionRequest]
     * @param isSuccess whether the action was dispatched successfully
     * @param errorMessage an error description if [isSuccess] is false
     * @param windowId the window that produced this result, or `null` when produced without a window
     * (for example, in headless mode).
     */
    @ExperimentalHotReloadApi
    public class UIActionResult @JvmOverloads constructor(
        public val uiActionRequestId: OrchestrationMessageId,
        public val isSuccess: Boolean = true,
        public val errorMessage: String? = null,
        public val windowId: WindowId? = null,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun hashCode(): Int {
            var hashCode = uiActionRequestId.hashCode()
            hashCode = 31 * hashCode + isSuccess.hashCode()
            hashCode = 31 * hashCode + (errorMessage?.hashCode() ?: 0)
            hashCode = 31 * hashCode + (windowId?.hashCode() ?: 0)
            return hashCode
        }

        override fun equals(other: Any?): Boolean {
            if (other === this) return true
            if (other !is UIActionResult) return false
            if (other.uiActionRequestId != uiActionRequestId) return false
            if (other.isSuccess != isSuccess) return false
            if (other.errorMessage != errorMessage) return false
            if (other.windowId != windowId) return false
            return true
        }
    }

    /**
     * Requests the application to resize the window identified by [windowId] to [width] x [height]
     * (in pixels). Unlike the other window-targeting requests, [windowId] is required: resizing is
     * always directed at a single, explicit window (there is no broadcast-to-all-windows form).
     *
     * @param windowId the target window (as reported by [ApplicationWindowPositioned]).
     */
    @ExperimentalHotReloadApi
    public class WindowResizeRequest(
        public val width: Int,
        public val height: Int,
        public val windowId: WindowId,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun hashCode(): Int {
            var hashCode = width.hashCode()
            hashCode = 31 * hashCode + height.hashCode()
            hashCode = 31 * hashCode + windowId.hashCode()
            return hashCode
        }

        override fun equals(other: Any?): Boolean {
            if (other === this) return true
            if (other !is WindowResizeRequest) return false
            if (other.width != width) return false
            if (other.height != height) return false
            if (other.windowId != windowId) return false
            return true
        }
    }

    /**
     * Response to a [WindowResizeRequest], carrying success/failure information.
     * @param windowResizeRequestId the [OrchestrationMessageId] of the originating [WindowResizeRequest]
     * @param isSuccess whether the window was resized successfully
     * @param errorMessage an error description if [isSuccess] is false
     */
    @ExperimentalHotReloadApi
    public class WindowResizeResult(
        public val windowResizeRequestId: OrchestrationMessageId,
        public val isSuccess: Boolean = true,
        public val errorMessage: String? = null,
    ) : OrchestrationMessage() {
        internal companion object {
            @Suppress("unused")
            internal const val serialVersionUID: Long = 0L
        }

        override fun hashCode(): Int {
            var hashCode = windowResizeRequestId.hashCode()
            hashCode = 31 * hashCode + isSuccess.hashCode()
            hashCode = 31 * hashCode + (errorMessage?.hashCode() ?: 0)
            return hashCode
        }

        override fun equals(other: Any?): Boolean {
            if (other === this) return true
            if (other !is WindowResizeResult) return false
            if (other.windowResizeRequestId != windowResizeRequestId) return false
            if (other.isSuccess != isSuccess) return false
            if (other.errorMessage != errorMessage) return false
            return true
        }
    }


    /* Base implementation */
    public var messageId: OrchestrationMessageId = OrchestrationMessageId.random()
        internal set

    override fun equals(other: Any?): Boolean {
        if (other !is OrchestrationMessage) return false
        if (other.messageId != this.messageId) return false
        return true
    }

    override fun hashCode(): Int {
        return messageId.hashCode()
    }

    override fun toString(): String {
        return this.javaClass.simpleName
    }
}

/**
 * Whether the message requests the application to reload code changes:
 * a [OrchestrationMessage.ReloadClassesRequest] (JVM classes, desktop)
 * or a [OrchestrationMessage.ReloadDexRequest] (DEX, Android).
 */
@InternalHotReloadApi
public val OrchestrationMessage.isReloadRequest: Boolean
    get() = this is OrchestrationMessage.ReloadClassesRequest || this is OrchestrationMessage.ReloadDexRequest

public data class OrchestrationMessageId(internal val value: String) : Serializable {
    internal companion object {
        const val serialVersionUID: Long = 0L
        private val messagesIndex = AtomicInteger(0)

        fun random(): OrchestrationMessageId = OrchestrationMessageId(
            "${messagesIndex.andIncrement}$${UUID.randomUUID()}"
        )
    }

    override fun toString(): String {
        return value
    }

    public fun encodeToByteArray(): ByteArray = value.encodeToByteArray()
}

public fun OrchestrationMessageId(encoded: ByteArray): OrchestrationMessageId {
    return OrchestrationMessageId(encoded.decodeToString())
}
