package com.example.live

import android.util.Log
import com.example.core.AgentEventBus
import com.example.core.AgentPhase
import com.example.core.TelemetryCategory
import com.example.core.UiNodeSnapshot
import com.example.overlay.OverlayController
import com.example.service.AgentAccessibilityService
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Structured outcome returned to [GeminiLiveClient] and serialized inside `functionResponse`.
 * Always carries `{ "ok": true/false, "action": "<name>", "tree": [...] }` (plus optional
 * `error` or `clipboard` payload) so Gemini sees the updated screen state immediately and
 * plans or self-corrects the next step without waiting for the next 1 FPS screenshot.
 */
data class ToolDispatchResult(
    val ok: Boolean,
    val action: String,
    val detail: String,
    val uiTreeJson: String = "[]",
    val error: String? = null,
    val clipboardText: String? = null
)

/**
 * Fast autonomous tool dispatcher bridging Gemini Live `toolCall` events directly to
 * [AgentAccessibilityService] and [OverlayController].
 *
 * - Runs every tool call immediately inside a coroutine [Mutex] with no blocking popups.
 * - Tracks the active execution job so the floating Stop/Pause pill or voice "stop"/"cancel"
 *   aborts the running loop instantly and clears overlays.
 * - Waits 300ms after each action for animations to settle, calls `dumpCompactTreeJson()`,
 *   and returns the fresh UI tree (plus any error reason) inside `functionResponse`.
 */
class ToolDispatcher(
    private val overlayProvider: () -> OverlayController?,
    private val accessibilityProvider: () -> AgentAccessibilityService?
) : LiveToolExecutor {

    companion object {
        private const val TAG = "ToolDispatcher"
        const val UI_SETTLE_DELAY_MS = 350L
        const val MAX_WAIT_DURATION_MS = 10_000L
        private const val TAP_HIGHLIGHT_HALF_SIZE_PX = 42
    }

    private val executionMutex = Mutex()
    private val cancelRequested = AtomicBoolean(false)

    @Volatile
    private var activeActionJob: Job? = null

    /**
     * Immediately interrupts the active action coroutine, clears floating highlights, and
     * prevents queued tool calls from running until [resetCancellation] is called.
     */
    fun cancelActiveActions() {
        cancelRequested.set(true)
        activeActionJob?.cancel()
        activeActionJob = null
        overlayProvider()?.clearHighlights()
        AgentEventBus.logEvent(
            category = TelemetryCategory.ACTION,
            title = "Action Loop Cancelled",
            detail = "Cleared highlights and cancelled active tool job"
        )
    }

    fun resetCancellation() {
        cancelRequested.set(false)
    }

    override suspend fun onOpenApp(name: String): ToolDispatchResult =
        runSerialized("open_app") { service ->
            if (name.isBlank()) {
                return@runSerialized fail(
                    action = "open_app",
                    error = "Missing app name or package.",
                    service = service
                )
            }
            val ok = service.launchApp(name)
            // Apps need a slightly longer initial window transition, still bounded + responsive.
            val tree = settleAndDumpTree(service, extraDelayMs = if (ok) 350L else 0L)
            ToolDispatchResult(
                ok = ok,
                action = "open_app",
                detail = if (ok) "Opened $name" else "Could not open $name",
                uiTreeJson = tree,
                error = if (ok) null else "App '$name' not found or failed to launch."
            )
        }

    override suspend fun onSwipeScreen(
        direction: String,
        distanceRatio: Float
    ): ToolDispatchResult = runSerialized("swipe_screen") { service ->
        val norm = direction.trim().uppercase()
        val ok = service.swipeDirectionAwait(norm, distanceRatio = distanceRatio)
        val tree = settleAndDumpTree(service)
        ToolDispatchResult(
            ok = ok,
            action = "swipe_screen",
            detail = "direction=$norm ratio=$distanceRatio",
            uiTreeJson = tree,
            error = if (ok) null else "Invalid direction '$direction' or swipe gesture rejected."
        )
    }

    override suspend fun onDragXy(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long
    ): ToolDispatchResult = runSerialized("drag_xy") { service ->
        val ok = service.swipeCustomAwait(x1, y1, x2, y2, durationMs)
        val tree = settleAndDumpTree(service)
        ToolDispatchResult(
            ok = ok,
            action = "drag_xy",
            detail = "(${x1.toInt()},${y1.toInt()})->(${x2.toInt()},${y2.toInt()}) ${durationMs}ms",
            uiTreeJson = tree,
            error = if (ok) null else "Drag gesture was cancelled or rejected."
        )
    }

    override suspend fun onScrollScreen(direction: String): ToolDispatchResult =
        runSerialized("scroll_screen") { service ->
            val norm = direction.trim().uppercase()
            val ok = service.scrollListAwait(norm)
            val tree = settleAndDumpTree(service)
            ToolDispatchResult(
                ok = ok,
                action = "scroll_screen",
                detail = "direction=$norm",
                uiTreeJson = tree,
                error = if (ok) null else "Could not scroll '$direction' on current screen."
            )
        }

    override suspend fun onTapOrSelect(
        nodeId: String?,
        x: Float?,
        y: Float?,
        longPress: Boolean
    ): ToolDispatchResult = runSerialized("tap_or_select") { service ->
        val overlay = overlayProvider()
        val cleanId = nodeId?.trim()?.takeIf { it.isNotEmpty() }
        val match = cleanId?.let { findNodeSnapshot(it) }

        if (match != null) {
            overlay?.showHighlight(
                match.left,
                match.top,
                match.right,
                match.bottom,
                match.label.ifBlank { if (longPress) "Long press" else "Tap" }
            )
        } else if (x != null && y != null) {
            val (px, py) = service.mapToFullScreenPixels(x, y)
            val ix = px.toInt()
            val iy = py.toInt()
            overlay?.showHighlight(
                ix - TAP_HIGHLIGHT_HALF_SIZE_PX,
                iy - TAP_HIGHLIGHT_HALF_SIZE_PX,
                ix + TAP_HIGHLIGHT_HALF_SIZE_PX,
                iy + TAP_HIGHLIGHT_HALF_SIZE_PX,
                if (longPress) "Long press" else "Tap"
            )
        }

        val ok = service.selectOrClickAwait(cleanId, x, y, longPress = longPress)
        val tree = settleAndDumpTree(service)
        val targetDesc = cleanId ?: if (x != null && y != null) "(${x.toInt()},${y.toInt()})" else "none"
        ToolDispatchResult(
            ok = ok,
            action = "tap_or_select",
            detail = "target=$targetDesc longPress=$longPress",
            uiTreeJson = tree,
            error = if (ok) {
                null
            } else {
                "Target '$targetDesc' not found or gesture failed. Try swipe_screen or tap_or_select with coordinates from tree."
            }
        )
    }

    override suspend fun onTypeText(
        nodeId: String?,
        text: String,
        append: Boolean,
        submit: Boolean
    ): ToolDispatchResult = runSerialized("type_text") { service ->
        val cleanId = nodeId?.trim()?.takeIf { it.isNotEmpty() }
        cleanId?.let { findNodeSnapshot(it) }?.let { node ->
            overlayProvider()?.showHighlight(
                node.left,
                node.top,
                node.right,
                node.bottom,
                "Type"
            )
        }
        val ok = service.inputText(cleanId, text, append = append, submit = submit)
        val tree = settleAndDumpTree(service)
        ToolDispatchResult(
            ok = ok,
            action = "type_text",
            detail = "nodeId=${cleanId ?: "focused"} len=${text.length} append=$append submit=$submit",
            uiTreeJson = tree,
            error = if (ok) {
                null
            } else {
                "No editable input field matched '${cleanId ?: "focused"}'. Tap the input field first or pick an editable nodeId from tree."
            }
        )
    }

    override suspend fun onGlobalAction(action: String): ToolDispatchResult =
        runSerialized("global_action") { service ->
            val norm = action.trim().uppercase()
            val ok = service.pressGlobal(norm)
            val tree = settleAndDumpTree(service)
            ToolDispatchResult(
                ok = ok,
                action = "global_action",
                detail = "action=$norm",
                uiTreeJson = tree,
                error = if (ok) null else "Global action '$action' not supported or rejected."
            )
        }

    override suspend fun onClipboard(action: String, text: String?): ToolDispatchResult =
        runSerialized("clipboard") { service ->
            val norm = action.trim().uppercase()
            val resultText = service.copyPasteClipboard(norm, text)
            val ok = when (norm) {
                "COPY", "SET", "PASTE" -> resultText != null
                "GET", "READ" -> true
                else -> false
            }
            val tree = settleAndDumpTree(service)
            ToolDispatchResult(
                ok = ok,
                action = "clipboard",
                detail = "op=$norm hasText=${!resultText.isNullOrEmpty()}",
                uiTreeJson = tree,
                error = if (ok) null else "Clipboard action '$norm' failed or clipboard is empty.",
                clipboardText = resultText
            )
        }

    override suspend fun onHighlight(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        label: String
    ): ToolDispatchResult = executionMutex.withLock {
        if (isAborted()) {
            return@withLock abortedResult("highlight")
        }
        val overlay = overlayProvider()
        val ok = if (overlay != null) {
            overlay.showHighlight(left, top, right, bottom, label)
            true
        } else {
            false
        }
        val tree = dumpTreeSafe(accessibilityProvider())
        ToolDispatchResult(
            ok = ok,
            action = "highlight",
            detail = "$label [$left,$top,$right,$bottom]",
            uiTreeJson = tree,
            error = if (ok) null else "Overlay unavailable; grant Display over other apps."
        )
    }

    override suspend fun onWaitMs(durationMs: Long): ToolDispatchResult =
        executionMutex.withLock {
            if (isAborted()) {
                return@withLock abortedResult("wait_ms")
            }
            val safeMs = durationMs.coerceIn(50L, MAX_WAIT_DURATION_MS)
            activeActionJob = currentCoroutineContext()[Job]
            try {
                delay(safeMs)
            } finally {
                activeActionJob = null
            }
            val tree = dumpTreeSafe(accessibilityProvider())
            ToolDispatchResult(
                ok = true,
                action = "wait_ms",
                detail = "Waited ${safeMs}ms",
                uiTreeJson = tree
            )
        }

    private suspend fun runSerialized(
        actionName: String,
        block: suspend (AgentAccessibilityService) -> ToolDispatchResult
    ): ToolDispatchResult = executionMutex.withLock {
        if (isAborted()) {
            return@withLock abortedResult(actionName)
        }

        val service = accessibilityProvider()
            ?: return@withLock ToolDispatchResult(
                ok = false,
                action = actionName,
                detail = "Accessibility service unavailable",
                uiTreeJson = "[]",
                error = "AgentAccessibilityService is not enabled or connected."
            )

        val previousPhase = AgentEventBus.agentPhase.value
        AgentEventBus.setAgentPhase(AgentPhase.ACTING)
        activeActionJob = currentCoroutineContext()[Job]
        return@withLock try {
            val result = block(service)
            if (result.ok) {
                AgentEventBus.logEvent(
                    category = TelemetryCategory.ACTION,
                    title = "Tool OK: $actionName",
                    detail = result.detail
                )
            } else {
                AgentEventBus.logEvent(
                    category = TelemetryCategory.ACTION,
                    title = "Tool Failed: $actionName",
                    detail = result.error ?: result.detail,
                    isError = true
                )
            }
            result
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.e(TAG, "Tool $actionName failed", e)
            val tree = dumpTreeSafe(service)
            ToolDispatchResult(
                ok = false,
                action = actionName,
                detail = e.localizedMessage ?: "Unexpected error",
                uiTreeJson = tree,
                error = e.localizedMessage ?: "Execution error in $actionName"
            )
        } finally {
            activeActionJob = null
            if (!isAborted() && AgentEventBus.agentPhase.value == AgentPhase.ACTING) {
                AgentEventBus.setAgentPhase(previousPhase)
            }
        }
    }

    private suspend fun settleAndDumpTree(
        service: AgentAccessibilityService,
        extraDelayMs: Long = 0L
    ): String {
        delay(UI_SETTLE_DELAY_MS + extraDelayMs)
        return dumpTreeSafe(service)
    }

    private fun dumpTreeSafe(service: AgentAccessibilityService?): String {
        if (service == null) return "[]"
        return try {
            service.refreshAndDumpCompactTreeJson()
        } catch (e: Exception) {
            Log.w(TAG, "Failed dumping compact UI tree", e)
            "[]"
        }
    }

    private fun fail(
        action: String,
        error: String,
        service: AgentAccessibilityService
    ): ToolDispatchResult = ToolDispatchResult(
        ok = false,
        action = action,
        detail = error,
        uiTreeJson = dumpTreeSafe(service),
        error = error
    )

    private fun abortedResult(action: String): ToolDispatchResult {
        val tree = dumpTreeSafe(accessibilityProvider())
        return ToolDispatchResult(
            ok = false,
            action = action,
            detail = "Cancelled or paused by user",
            uiTreeJson = tree,
            error = "Agent is paused or stopped by user."
        )
    }

    private fun isAborted(): Boolean =
        cancelRequested.get() || AgentEventBus.isAgentPaused.value

    private fun findNodeSnapshot(nodeId: String): UiNodeSnapshot? {
        val trimmed = nodeId.trim()
        if (trimmed.isEmpty()) return null
        return AgentEventBus.uiNodes.value.firstOrNull { node ->
            node.viewId == trimmed || node.viewId.substringAfterLast('/') == trimmed
        }
    }
}
