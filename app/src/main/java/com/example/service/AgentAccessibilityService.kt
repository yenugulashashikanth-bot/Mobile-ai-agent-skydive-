package com.example.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.core.AgentActionType
import com.example.core.AgentEventBus
import com.example.core.ScreenAction
import com.example.core.TelemetryCategory
import com.example.core.UiNodeSnapshot
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

import org.json.JSONArray
import org.json.JSONObject

/**
 * AccessibilityService bound to @xml/accessibility_service_config for reading active UI node
 * hierarchies, dispatching touch gestures, typing text, and capturing screenshots on API 30+.
 */
class AgentAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AgentAccessibilitySvc"
        const val MAX_CAPTURED_NODES = 90
        private const val MAX_TRAVERSAL_DEPTH = 20
        private const val DEFAULT_TAP_DURATION_MS = 90L
        private const val DEFAULT_LONG_PRESS_DURATION_MS = 650L
        private const val DEFAULT_SWIPE_DURATION_MS = 300L
        private const val GESTURE_TIMEOUT_PADDING_MS = 500L
        private const val EVENT_REFRESH_DEBOUNCE_MS = 220L
        private const val MAX_SCREENSHOT_WIDTH = 960
        private val SUBMIT_LABEL_REGEX = Regex(
            pattern = "\\b(send|submit|search|post|reply|done|go|next|confirm)\\b",
            option = RegexOption.IGNORE_CASE
        )

        @Volatile
        private var instanceRef: WeakReference<AgentAccessibilityService>? = null

        val currentInstance: AgentAccessibilityService?
            get() = instanceRef?.get()
    }

    private var snapshotThread: HandlerThread? = null
    private var snapshotHandler: Handler? = null
    private val pendingPackageHint = AtomicReference("")
    private val scheduledRefreshRunnable = Runnable {
        refreshUiSnapshot(pendingPackageHint.getAndSet(""))
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        val worker = HandlerThread("VoxPilotA11yWorker").apply { start() }
        snapshotThread = worker
        snapshotHandler = Handler(worker.looper)
        AgentEventBus.setAccessibilityConnected(true)
        AgentEventBus.logEvent(
            category = TelemetryCategory.SYSTEM,
            title = "Accessibility Connected",
            detail = "Bound to @xml/accessibility_service_config"
        )
        scheduleUiSnapshot(delayMs = 0L)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                scheduleUiSnapshot(
                    hintPackage = event.packageName?.toString().orEmpty(),
                    delayMs = EVENT_REFRESH_DEBOUNCE_MS
                )
            }
            else -> Unit
        }
    }

    private fun scheduleUiSnapshot(hintPackage: String = "", delayMs: Long = EVENT_REFRESH_DEBOUNCE_MS) {
        val handler = snapshotHandler ?: return
        if (hintPackage.isNotBlank()) {
            pendingPackageHint.set(hintPackage)
        }
        handler.removeCallbacks(scheduledRefreshRunnable)
        handler.postDelayed(scheduledRefreshRunnable, delayMs)
    }

    override fun onInterrupt() {
        AgentEventBus.logEvent(
            category = TelemetryCategory.SYSTEM,
            title = "Accessibility Interrupted",
            detail = "System paused feedback stream",
            isError = true
        )
    }

    override fun onDestroy() {
        snapshotHandler?.removeCallbacks(scheduledRefreshRunnable)
        snapshotHandler = null
        snapshotThread?.let { runCatching { it.quitSafely() } }
        snapshotThread = null
        super.onDestroy()
        instanceRef = null
        AgentEventBus.setAccessibilityConnected(false)
        AgentEventBus.logEvent(
            category = TelemetryCategory.SYSTEM,
            title = "Accessibility Disconnected",
            detail = "Service stopped"
        )
    }

    /**
     * Traverses the active window once, updates [AgentEventBus.uiNodes] so overlay highlights and
     * ID lookups stay 1:1 synchronized, and returns the compact JSON array for Gemini.
     */
    fun refreshAndDumpCompactTreeJson(hintPackage: String = ""): String {
        snapshotHandler?.removeCallbacks(scheduledRefreshRunnable)
        val nodes = captureSnapshotNodes(hintPackage)
        return serializeCompactNodes(nodes)
    }

    /**
     * Returns the compact JSON array built from a single live traversal of the active window
     * with keys: id, text, desc, bounds, clickable, editable.
     */
    fun dumpCompactTreeJson(): String = refreshAndDumpCompactTreeJson()

    private fun serializeCompactNodes(nodes: List<UiNodeSnapshot>): String {
        val jsonArray = JSONArray()
        for (node in nodes) {
            val boundsArray = JSONArray().apply {
                put(node.left)
                put(node.top)
                put(node.right)
                put(node.bottom)
            }
            val item = JSONObject().apply {
                put("id", node.viewId)
                put("text", node.text.ifEmpty { node.label })
                put("desc", node.description)
                put("bounds", boundsArray)
                put("clickable", node.isClickable)
                put("editable", node.isEditable)
            }
            jsonArray.put(item)
        }
        return jsonArray.toString()
    }

    private fun getActiveRootNode(): AccessibilityNodeInfo? {
        rootInActiveWindow?.let { return it }
        return try {
            val interactiveWindows = windows.orEmpty()
            val focusedApp = interactiveWindows.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused)
            } ?: interactiveWindows.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION
            }
            focusedApp?.root
        } catch (_: Exception) {
            null
        }
    }

    private fun clampBoundsToScreen(bounds: Rect, fullBounds: Rect): Boolean {
        if (!Rect.intersects(bounds, fullBounds)) return false
        bounds.left = bounds.left.coerceIn(fullBounds.left, fullBounds.right)
        bounds.top = bounds.top.coerceIn(fullBounds.top, fullBounds.bottom)
        bounds.right = bounds.right.coerceIn(fullBounds.left, fullBounds.right)
        bounds.bottom = bounds.bottom.coerceIn(fullBounds.top, fullBounds.bottom)
        return bounds.width() > 4 && bounds.height() > 4
    }

    private fun isInterestingNode(
        node: AccessibilityNodeInfo,
        bounds: Rect,
        fullBounds: Rect,
        text: String,
        desc: String,
        hint: String
    ): Boolean {
        if (!node.isVisibleToUser) return false
        if (!clampBoundsToScreen(bounds, fullBounds)) return false
        return text.isNotEmpty() ||
            desc.isNotEmpty() ||
            hint.isNotEmpty() ||
            node.isClickable ||
            node.isEditable ||
            node.isScrollable
    }

    private fun supportsAction(node: AccessibilityNodeInfo, actionId: Int): Boolean =
        runCatching { node.actionList.any { it.id == actionId } }.getOrDefault(false)

    /**
     * Finds a node matching [nodeId] (full resource ID, short suffix, or synthetic "n<index>")
     * and clicks it using ACTION_CLICK, falling back to dispatchTap(centerX, centerY).
     */
    fun clickById(nodeId: String): Boolean {
        val targetId = nodeId.trim()
        if (targetId.isEmpty()) return false
        val root = getActiveRootNode() ?: return false
        val fullBounds = getFullScreenBounds()
        var matched: AccessibilityNodeInfo? = null
        try {
            matched = findNodeByAnyId(root, targetId, fullBounds)
            val node = matched ?: return false
            val bounds = Rect().also { node.getBoundsInScreen(it) }
            val visibleBounds = clampBoundsToScreen(bounds, fullBounds)

            val clicked = tryClickNodeOrAncestor(node)
            if (clicked) {
                AgentEventBus.logEvent(
                    category = TelemetryCategory.ACTION,
                    title = "clickById (ACTION_CLICK)",
                    detail = "Clicked $targetId"
                )
                return true
            }

            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()
            val fallbackAccepted = visibleBounds && dispatchTap(cx, cy)
            AgentEventBus.logEvent(
                category = TelemetryCategory.ACTION,
                title = if (fallbackAccepted) "clickById (Tap Fallback)" else "clickById Failed",
                detail = "id=$targetId at (${cx.toInt()}, ${cy.toInt()})",
                isError = !fallbackAccepted
            )
            return fallbackAccepted
        } finally {
            matched?.let { if (it !== root) recycleIfNeeded(it) }
            recycleIfNeeded(root)
        }
    }

    private fun tryClickNodeOrAncestor(node: AccessibilityNodeInfo): Boolean {
        if ((node.isClickable || supportsAction(node, AccessibilityNodeInfo.ACTION_CLICK)) &&
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        ) {
            return true
        }
        var parent = node.parent
        var hops = 0
        while (parent != null && hops < 4) {
            val clicked = (parent.isClickable || supportsAction(parent, AccessibilityNodeInfo.ACTION_CLICK)) &&
                parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val next = parent.parent
            recycleIfNeeded(parent)
            if (clicked) {
                next?.let { recycleIfNeeded(it) }
                return true
            }
            parent = next
            hops++
        }
        parent?.let { recycleIfNeeded(it) }
        return false
    }

    private fun findNodeMatchingId(
        node: AccessibilityNodeInfo?,
        targetId: String,
        fullBounds: Rect,
        counter: IntArray,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (node == null || counter[0] >= MAX_CAPTURED_NODES || depth > MAX_TRAVERSAL_DEPTH) return null

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = node.hintText?.toString()?.trim().orEmpty()

        val rawViewId = node.viewIdResourceName?.trim().orEmpty()
        val shortViewId = rawViewId.substringAfterLast('/')
        var assignedIndexId = ""
        if (isInterestingNode(node, bounds, fullBounds, text, desc, hint)) {
            assignedIndexId = "n${counter[0]}"
            counter[0]++
        }

        if (assignedIndexId.isNotEmpty() &&
            (assignedIndexId == targetId || rawViewId == targetId || shortViewId == targetId)
        ) {
            return node
        }

        for (i in 0 until node.childCount) {
            if (counter[0] >= MAX_CAPTURED_NODES) break
            val child = node.getChild(i) ?: continue
            val match = findNodeMatchingId(child, targetId, fullBounds, counter, depth + 1)
            if (match != null) {
                if (match !== child) recycleIfNeeded(child)
                return match
            }
            recycleIfNeeded(child)
        }
        return null
    }

    /**
     * Resolves an installed launchable app by package name or display label via PackageManager
     * and launches it with FLAG_ACTIVITY_NEW_TASK.
     */
    fun launchApp(packageOrName: String): Boolean {
        val query = packageOrName.trim()
        if (query.isEmpty()) return false
        val pm = packageManager

        // 1. Direct package lookup.
        val directIntent = pm.getLaunchIntentForPackage(query)
        if (directIntent != null) {
            return startResolvedIntent(directIntent, query)
        }

        // 2. Search visible launcher activities declared under <queries>.
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val candidates = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
        } catch (e: Exception) {
            Log.e(TAG, "queryIntentActivities failed", e)
            return false
        }

        val lowerQuery = query.lowercase()
        data class ScoredApp(val score: Int, val labelLen: Int, val pkg: String, val label: String)

        val bestMatch = candidates.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault("")
            val lowerLabel = label.lowercase()
            val lowerPkg = pkg.lowercase()
            val pkgShort = lowerPkg.substringAfterLast('.')
            val score = when {
                lowerLabel == lowerQuery || lowerPkg == lowerQuery -> 0
                pkgShort == lowerQuery -> 1
                lowerLabel.startsWith(lowerQuery) -> 2
                lowerLabel.contains(lowerQuery) -> 3
                lowerPkg.contains(lowerQuery) -> 4
                else -> return@mapNotNull null
            }
            ScoredApp(score = score, labelLen = label.length, pkg = pkg, label = label)
        }.minWithOrNull(compareBy<ScoredApp> { it.score }.thenBy { it.labelLen })

        val targetPkg = bestMatch?.pkg ?: return false
        val launchIntent = pm.getLaunchIntentForPackage(targetPkg) ?: return false
        return startResolvedIntent(launchIntent, bestMatch.label.ifBlank { targetPkg })
    }

    private fun startResolvedIntent(intent: Intent, displayLabel: String): Boolean = try {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(intent)
        AgentEventBus.logEvent(
            category = TelemetryCategory.ACTION,
            title = "launchApp OK",
            detail = "Opened $displayLabel"
        )
        true
    } catch (e: Exception) {
        Log.e(TAG, "Failed launching $displayLabel", e)
        AgentEventBus.logEvent(
            category = TelemetryCategory.ACTION,
            title = "launchApp Failed",
            detail = e.localizedMessage ?: displayLabel,
            isError = true
        )
        false
    }

    /**
     * Returns the true full physical screen bounds edge-to-edge (including status bar,
     * navigation bar, and display cutout areas). Uses WindowManager.maximumWindowMetrics.bounds
     * on Android 11+ (API 30+) and Display.getRealSize() on older releases.
     */
    fun getFullScreenBounds(): Rect {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.maximumWindowMetrics.bounds
        } else {
            val size = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(size)
            Rect(0, 0, size.x.coerceAtLeast(1), size.y.coerceAtLeast(1))
        }
    }

    /**
     * Maps coordinates proportionally into true full-screen physical pixels.
     * Supports:
     * - "normalized_1000": Gemini 0..1000 normalized space
     * - "normalized_1": 0..1 float space
     * - "frame": downscaled 720px screenshot frame space
     * - "pixels" or null: keeps exact full-screen pixel values (auto-detecting 0..1 normalized pairs)
     */
    fun mapToFullScreenPixels(
        x: Float,
        y: Float,
        coordSpace: String? = null
    ): Pair<Float, Float> {
        val full = getFullScreenBounds()
        val fullW = full.width().toFloat().coerceAtLeast(1f)
        val fullH = full.height().toFloat().coerceAtLeast(1f)
        val frameW = AgentEventBus.latestFrameWidth.value.toFloat()
        val frameH = AgentEventBus.latestFrameHeight.value.toFloat()

        val (rawX, rawY) = when (coordSpace?.trim()?.lowercase()) {
            "normalized_1000", "1000" -> (x / 1000f) * fullW to (y / 1000f) * fullH
            "normalized_1", "normalized", "unit" -> x * fullW to y * fullH
            "frame", "screenshot" -> {
                if (frameW > 0f && frameH > 0f) {
                    (x / frameW) * fullW to (y / frameH) * fullH
                } else {
                    x to y
                }
            }
            "pixels", "px" -> x to y
            else -> {
                if (x in 0f..1f && y in 0f..1f && (x > 0f || y > 0f)) {
                    x * fullW to y * fullH
                } else {
                    x to y
                }
            }
        }
        return rawX.coerceIn(0f, fullW) to rawY.coerceIn(0f, fullH)
    }

    /**
     * Swipes in a cardinal direction ("UP", "DOWN", "LEFT", "RIGHT") using true full-screen
     * bounds with safe inset margins (9% horizontal edge inset + system gesture inset guard)
     * so list/carousel scrolls avoid accidentally triggering Android's edge Back gesture.
     */
    fun swipeDirection(
        direction: String,
        distanceRatio: Float = 0.65f,
        durationMs: Long = DEFAULT_SWIPE_DURATION_MS
    ): Boolean {
        val fullBounds = getFullScreenBounds()
        val w = fullBounds.width().toFloat().coerceAtLeast(100f)
        val h = fullBounds.height().toFloat().coerceAtLeast(100f)
        val ratio = distanceRatio.coerceIn(0.15f, 0.90f)
        val cx = fullBounds.exactCenterX()
        val cy = fullBounds.exactCenterY()

        // Start 9% inward from horizontal edges (plus system gesture inset) to avoid Back trigger.
        val minSafeEdgeX = (w * 0.09f).coerceAtLeast(36f * resources.displayMetrics.density)
        val minSafeEdgeY = (h * 0.08f).coerceAtLeast(40f * resources.displayMetrics.density)
        var leftEdge = minSafeEdgeX
        var rightEdge = w - minSafeEdgeX
        var topEdge = minSafeEdgeY
        var bottomEdge = h - minSafeEdgeY

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val insets = wm.currentWindowMetrics.windowInsets.getInsets(
                WindowInsets.Type.systemGestures() or WindowInsets.Type.systemBars()
            )
            leftEdge = maxOf(minSafeEdgeX, insets.left.toFloat() + 16f * resources.displayMetrics.density)
            rightEdge = minOf(w - minSafeEdgeX, w - insets.right.toFloat() - 16f * resources.displayMetrics.density)
            topEdge = maxOf(minSafeEdgeY, insets.top.toFloat() + 16f * resources.displayMetrics.density)
            bottomEdge = minOf(h - minSafeEdgeY, h - insets.bottom.toFloat() - 16f * resources.displayMetrics.density)
        }

        val halfY = (h * ratio * 0.5f)
        val halfX = (w * ratio * 0.5f)

        return when (direction.trim().uppercase()) {
            "UP" -> swipeCustom(cx, (cy + halfY).coerceAtMost(bottomEdge), cx, (cy - halfY).coerceAtLeast(topEdge), durationMs)
            "DOWN" -> swipeCustom(cx, (cy - halfY).coerceAtLeast(topEdge), cx, (cy + halfY).coerceAtMost(bottomEdge), durationMs)
            "LEFT" -> swipeCustom((cx + halfX).coerceAtMost(rightEdge), cy, (cx - halfX).coerceAtLeast(leftEdge), cy, durationMs)
            "RIGHT" -> swipeCustom((cx - halfX).coerceAtLeast(leftEdge), cy, (cx + halfX).coerceAtMost(rightEdge), cy, durationMs)
            else -> false
        }
    }

    /**
     * Dispatches a precise drag/swipe/slider gesture between arbitrary screen coordinates
     * mapped proportionally to the true full-screen physical bounds.
     */
    fun swipeCustom(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = DEFAULT_SWIPE_DURATION_MS
    ): Boolean {
        val (px1, py1) = mapToFullScreenPixels(x1, y1)
        val (px2, py2) = mapToFullScreenPixels(x2, y2)
        return dispatchSwipe(px1, py1, px2, py2, durationMs)
    }

    /**
     * Scrolls the largest visible scrollable container forward/backward via AccessibilityNodeInfo,
     * falling back to [swipeDirection] when no scrollable node responds.
     */
    fun scrollList(direction: String): Boolean {
        val norm = direction.trim().uppercase()
        val scrollAction = when (norm) {
            "DOWN", "FORWARD", "NEXT", "RIGHT" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            "UP", "BACKWARD", "PREV", "PREVIOUS", "LEFT" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> return false
        }
        val swipeFallbackDir = when (norm) {
            "FORWARD", "NEXT", "DOWN" -> "UP"
            "BACKWARD", "PREV", "PREVIOUS", "UP" -> "DOWN"
            "RIGHT" -> "LEFT"
            "LEFT" -> "RIGHT"
            else -> "UP"
        }

        val root = rootInActiveWindow
        var target: AccessibilityNodeInfo? = null
        val actionAccepted = if (root != null) {
            try {
                target = findBestScrollableNode(root)
                target?.performAction(scrollAction) == true
            } finally {
                target?.let { if (it !== root) recycleIfNeeded(it) }
                recycleIfNeeded(root)
            }
        } else {
            false
        }

        if (actionAccepted) {
            AgentEventBus.logEvent(
                category = TelemetryCategory.ACTION,
                title = "scrollList ($norm)",
                detail = "Performed native accessibility scroll"
            )
            return true
        }
        return swipeDirection(swipeFallbackDir)
    }

    private fun findBestScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_TRAVERSAL_DEPTH) return
            if (node.isVisibleToUser && node.isScrollable) {
                val rect = Rect().also { node.getBoundsInScreen(it) }
                val area = rect.width().coerceAtLeast(0) * rect.height().coerceAtLeast(0)
                if (area > bestArea) {
                    best?.let { if (it !== root) recycleIfNeeded(it) }
                    best = node
                    bestArea = area
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
                if (child !== best) recycleIfNeeded(child)
            }
        }

        walk(root, 0)
        return best
    }

    /**
     * Clicks or long-presses a UI target identified by [nodeId] or coordinates.
     * Prefers native ACTION_CLICK / ACTION_LONG_CLICK with gesture fallback.
     */
    fun selectOrClick(
        nodeId: String?,
        x: Float?,
        y: Float?,
        longPress: Boolean = false
    ): Boolean {
        val cleanId = nodeId?.trim().orEmpty()
        val fullBounds = getFullScreenBounds()
        if (cleanId.isNotEmpty()) {
            val root = getActiveRootNode()
            if (root != null) {
                var matched: AccessibilityNodeInfo? = null
                try {
                    matched = findNodeByAnyId(root, cleanId, fullBounds)
                    if (matched != null) {
                        val nativeOk = if (longPress) {
                            tryLongClickNodeOrAncestor(matched)
                        } else {
                            tryClickNodeOrAncestor(matched)
                        }
                        if (nativeOk) {
                            AgentEventBus.logEvent(
                                category = TelemetryCategory.ACTION,
                                title = if (longPress) "Long-Click OK" else "Click OK",
                                detail = "nodeId=$cleanId"
                            )
                            return true
                        }
                        val rect = Rect().also { matched.getBoundsInScreen(it) }
                        if (clampBoundsToScreen(rect, fullBounds)) {
                            return if (longPress) {
                                dispatchLongPress(rect.exactCenterX(), rect.exactCenterY())
                            } else {
                                dispatchTap(rect.exactCenterX(), rect.exactCenterY())
                            }
                        }
                    }
                } finally {
                    matched?.let { if (it !== root) recycleIfNeeded(it) }
                    recycleIfNeeded(root)
                }
            }
        }

        if (x != null && y != null) {
            val (px, py) = mapToFullScreenPixels(x, y)
            return if (longPress) {
                dispatchLongPress(px, py)
            } else {
                dispatchTap(px, py)
            }
        }
        return false
    }

    /**
     * Suspending version of [selectOrClick] that waits for fallback tap / long-press gestures
     * to complete on screen before returning so the next UI tree dump captures the post-action state.
     */
    suspend fun selectOrClickAwait(
        nodeId: String?,
        x: Float?,
        y: Float?,
        longPress: Boolean = false
    ): Boolean {
        val cleanId = nodeId?.trim().orEmpty()
        val fullBounds = getFullScreenBounds()
        var fallbackPoint: Pair<Float, Float>? = null

        if (cleanId.isNotEmpty()) {
            val root = getActiveRootNode()
            if (root != null) {
                var matched: AccessibilityNodeInfo? = null
                try {
                    matched = findNodeByAnyId(root, cleanId, fullBounds)
                    if (matched != null) {
                        val nativeOk = if (longPress) {
                            tryLongClickNodeOrAncestor(matched)
                        } else {
                            tryClickNodeOrAncestor(matched)
                        }
                        if (nativeOk) {
                            AgentEventBus.logEvent(
                                category = TelemetryCategory.ACTION,
                                title = if (longPress) "Long-Click OK" else "Click OK",
                                detail = "nodeId=$cleanId"
                            )
                            return true
                        }
                        val rect = Rect().also { matched.getBoundsInScreen(it) }
                        if (clampBoundsToScreen(rect, fullBounds)) {
                            fallbackPoint = rect.exactCenterX() to rect.exactCenterY()
                        }
                    }
                } finally {
                    matched?.let { if (it !== root) recycleIfNeeded(it) }
                    recycleIfNeeded(root)
                }
            }
        }

        if (fallbackPoint == null && x != null && y != null) {
            fallbackPoint = mapToFullScreenPixels(x, y)
        }
        val (px, py) = fallbackPoint ?: return false
        return if (longPress) {
            dispatchLongPressAwait(px, py)
        } else {
            performTapAwait(px, py)
        }
    }

    suspend fun swipeDirectionAwait(
        direction: String,
        distanceRatio: Float = 0.65f,
        durationMs: Long = DEFAULT_SWIPE_DURATION_MS
    ): Boolean {
        val endpoints = computeSwipeEndpoints(direction, distanceRatio) ?: return false
        return swipeCustomAwait(endpoints.x1, endpoints.y1, endpoints.x2, endpoints.y2, durationMs)
    }

    suspend fun swipeCustomAwait(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = DEFAULT_SWIPE_DURATION_MS
    ): Boolean {
        val (px1, py1) = mapToFullScreenPixels(x1, y1)
        val (px2, py2) = mapToFullScreenPixels(x2, y2)
        val safeDuration = durationMs.coerceIn(50L, 5_000L)
        return performSwipeAwait(px1, py1, px2, py2, safeDuration)
    }

    suspend fun scrollListAwait(direction: String): Boolean {
        val norm = direction.trim().uppercase()
        val scrollAction = when (norm) {
            "DOWN", "FORWARD", "NEXT", "RIGHT" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            "UP", "BACKWARD", "PREV", "PREVIOUS", "LEFT" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> return false
        }
        val swipeFallbackDir = when (norm) {
            "FORWARD", "NEXT", "DOWN" -> "UP"
            "BACKWARD", "PREV", "PREVIOUS", "UP" -> "DOWN"
            "RIGHT" -> "LEFT"
            "LEFT" -> "RIGHT"
            else -> "UP"
        }

        val root = getActiveRootNode()
        var target: AccessibilityNodeInfo? = null
        val actionAccepted = if (root != null) {
            try {
                target = findBestScrollableNode(root)
                target?.performAction(scrollAction) == true
            } finally {
                target?.let { if (it !== root) recycleIfNeeded(it) }
                recycleIfNeeded(root)
            }
        } else {
            false
        }

        if (actionAccepted) {
            AgentEventBus.logEvent(
                category = TelemetryCategory.ACTION,
                title = "scrollList ($norm)",
                detail = "Performed native accessibility scroll"
            )
            return true
        }
        return swipeDirectionAwait(swipeFallbackDir)
    }

    private data class SwipeEndpoints(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

    private fun computeSwipeEndpoints(direction: String, distanceRatio: Float): SwipeEndpoints? {
        val fullBounds = getFullScreenBounds()
        val w = fullBounds.width().toFloat().coerceAtLeast(100f)
        val h = fullBounds.height().toFloat().coerceAtLeast(100f)
        val ratio = distanceRatio.coerceIn(0.15f, 0.90f)
        val cx = fullBounds.exactCenterX()
        val cy = fullBounds.exactCenterY()

        val density = resources.displayMetrics.density
        val minSafeEdgeX = (w * 0.09f).coerceAtLeast(36f * density)
        val minSafeEdgeY = (h * 0.08f).coerceAtLeast(40f * density)
        var leftEdge = minSafeEdgeX
        var rightEdge = w - minSafeEdgeX
        var topEdge = minSafeEdgeY
        var bottomEdge = h - minSafeEdgeY

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val insets = wm.currentWindowMetrics.windowInsets.getInsets(
                WindowInsets.Type.systemGestures() or WindowInsets.Type.systemBars()
            )
            leftEdge = maxOf(minSafeEdgeX, insets.left.toFloat() + 16f * density)
            rightEdge = minOf(w - minSafeEdgeX, w - insets.right.toFloat() - 16f * density)
            topEdge = maxOf(minSafeEdgeY, insets.top.toFloat() + 16f * density)
            bottomEdge = minOf(h - minSafeEdgeY, h - insets.bottom.toFloat() - 16f * density)
        }

        val halfY = (h * ratio * 0.5f)
        val halfX = (w * ratio * 0.5f)

        return when (direction.trim().uppercase()) {
            "UP" -> SwipeEndpoints(cx, (cy + halfY).coerceAtMost(bottomEdge), cx, (cy - halfY).coerceAtLeast(topEdge))
            "DOWN" -> SwipeEndpoints(cx, (cy - halfY).coerceAtLeast(topEdge), cx, (cy + halfY).coerceAtMost(bottomEdge))
            "LEFT" -> SwipeEndpoints((cx + halfX).coerceAtMost(rightEdge), cy, (cx - halfX).coerceAtLeast(leftEdge), cy)
            "RIGHT" -> SwipeEndpoints((cx - halfX).coerceAtLeast(leftEdge), cy, (cx + halfX).coerceAtMost(rightEdge), cy)
            else -> null
        }
    }

    private fun tryLongClickNodeOrAncestor(node: AccessibilityNodeInfo): Boolean {
        if ((node.isLongClickable || supportsAction(node, AccessibilityNodeInfo.ACTION_LONG_CLICK)) &&
            node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        ) {
            return true
        }
        var parent = node.parent
        var hops = 0
        while (parent != null && hops < 4) {
            val ok = (parent.isLongClickable || supportsAction(parent, AccessibilityNodeInfo.ACTION_LONG_CLICK)) &&
                parent.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            val next = parent.parent
            recycleIfNeeded(parent)
            if (ok) {
                next?.let { recycleIfNeeded(it) }
                return true
            }
            parent = next
            hops++
        }
        parent?.let { recycleIfNeeded(it) }
        return false
    }

    private fun findNodeByAnyId(
        root: AccessibilityNodeInfo,
        targetId: String,
        fullBounds: Rect = getFullScreenBounds()
    ): AccessibilityNodeInfo? {
        // Synthetic unique index IDs (e.g. "n12") must match by traversal order, never by viewId lookup.
        val isSynthetic = targetId.length >= 2 && targetId[0] == 'n' && targetId.substring(1).all { it.isDigit() }
        if (!isSynthetic && targetId.contains(":id/")) {
            val byViewId = runCatching { root.findAccessibilityNodeInfosByViewId(targetId) }
                .getOrNull()
                .orEmpty()
            if (byViewId.size == 1) {
                return byViewId[0]
            } else if (byViewId.size > 1) {
                val visible = byViewId.filter { it.isVisibleToUser }
                val chosen = visible.singleOrNull()
                if (chosen != null) {
                    byViewId.forEach { if (it !== chosen) recycleIfNeeded(it) }
                    return chosen
                }
                byViewId.forEach { recycleIfNeeded(it) }
            }
        }
        val counter = intArrayOf(0)
        return findNodeMatchingId(root, targetId, fullBounds, counter, 0)
    }

    private fun dispatchLongPress(
        x: Float,
        y: Float,
        holdMs: Long = DEFAULT_LONG_PRESS_DURATION_MS
    ): Boolean {
        val safeX = x.coerceAtLeast(0f)
        val safeY = y.coerceAtLeast(0f)
        val path = Path().apply { moveTo(safeX, safeY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, holdMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    AgentEventBus.logEvent(
                        category = TelemetryCategory.ACTION,
                        title = "Long-Press Completed",
                        detail = "(${safeX.toInt()}, ${safeY.toInt()}) ${holdMs}ms"
                    )
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    AgentEventBus.logEvent(
                        category = TelemetryCategory.ACTION,
                        title = "Long-Press Cancelled",
                        detail = "(${safeX.toInt()}, ${safeY.toInt()})",
                        isError = true
                    )
                }
            },
            null
        )
    }

    /**
     * Dispatches a single tap gesture at absolute screen pixel coordinates (x, y).
     */
    fun dispatchTap(x: Float, y: Float): Boolean {
        val safeX = x.coerceAtLeast(0f)
        val safeY = y.coerceAtLeast(0f)
        val path = Path().apply { moveTo(safeX, safeY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, DEFAULT_TAP_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    AgentEventBus.logEvent(
                        category = TelemetryCategory.ACTION,
                        title = "Tap Completed",
                        detail = "(${safeX.toInt()}, ${safeY.toInt()})"
                    )
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    AgentEventBus.logEvent(
                        category = TelemetryCategory.ACTION,
                        title = "Tap Cancelled",
                        detail = "(${safeX.toInt()}, ${safeY.toInt()})",
                        isError = true
                    )
                }
            },
            null
        )
    }

    /**
     * Dispatches a swipe gesture from (x1, y1) to (x2, y2) over [durationMs] milliseconds.
     */
    fun dispatchSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = DEFAULT_SWIPE_DURATION_MS
    ): Boolean {
        val sx = x1.coerceAtLeast(0f)
        val sy = y1.coerceAtLeast(0f)
        val ex = x2.coerceAtLeast(0f)
        val ey = y2.coerceAtLeast(0f)
        val safeDuration = durationMs.coerceIn(50L, 5_000L)
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    AgentEventBus.logEvent(
                        category = TelemetryCategory.ACTION,
                        title = "Swipe Completed",
                        detail = "(${sx.toInt()},${sy.toInt()})→(${ex.toInt()},${ey.toInt()}) ${safeDuration}ms"
                    )
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    AgentEventBus.logEvent(
                        category = TelemetryCategory.ACTION,
                        title = "Swipe Cancelled",
                        detail = "(${sx.toInt()},${sy.toInt()})→(${ex.toInt()},${ey.toInt()})",
                        isError = true
                    )
                }
            },
            null
        )
    }

    /**
     * Backwards-compatible overload delegating to [inputText] with no specific nodeId.
     */
    fun inputText(text: String, submit: Boolean = false): Boolean =
        inputText(nodeId = null, text = text, append = false, submit = submit)

    /**
     * Focuses [nodeId] (or the active/first editable field), sets or appends [text] via
     * ACTION_SET_TEXT, and optionally presses IME Enter or taps a matching visible Send/Submit button.
     */
    fun inputText(
        nodeId: String?,
        text: String,
        append: Boolean = false,
        submit: Boolean = false
    ): Boolean {
        val root = getActiveRootNode() ?: return false
        var target: AccessibilityNodeInfo? = null
        return try {
            val cleanId = nodeId?.trim().orEmpty()
            if (cleanId.isNotEmpty()) {
                val matched = findNodeByAnyId(root, cleanId)
                target = if (matched != null && matched.isEditable) {
                    matched
                } else {
                    val childEditable = matched?.let { findFirstEditable(it) }
                    matched?.let { if (it !== root && it !== childEditable) recycleIfNeeded(it) }
                    childEditable
                }
            }
            if (target == null) {
                target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                    ?: findFirstEditable(root)
            }
            val editNode = target ?: return false

            if (!editNode.isFocused) {
                editNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                if (editNode.isClickable) editNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }

            val finalValue = if (append) {
                val isHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    editNode.isShowingHintText
                } else {
                    false
                }
                val existing = if (isHint) "" else editNode.text?.toString().orEmpty()
                existing + text
            } else {
                text
            }

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalValue)
            }
            val setOk = editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

            var submitted = false
            if (setOk && submit) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    submitted = editNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
                if (!submitted) {
                    submitted = clickMatchingSubmitButton(root)
                }
            }

            AgentEventBus.logEvent(
                category = TelemetryCategory.ACTION,
                title = if (setOk) "inputText OK" else "inputText Failed",
                detail = "len=${finalValue.length} append=$append submit=$submit submitted=$submitted",
                isError = !setOk
            )
            setOk
        } finally {
            target?.let { if (it !== root) recycleIfNeeded(it) }
            recycleIfNeeded(root)
        }
    }

    private fun clickMatchingSubmitButton(root: AccessibilityNodeInfo): Boolean {
        var found: AccessibilityNodeInfo? = null

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || found != null || depth > MAX_TRAVERSAL_DEPTH) return
            if (node.isVisibleToUser && node.isClickable) {
                val text = node.text?.toString().orEmpty()
                val desc = node.contentDescription?.toString().orEmpty()
                val id = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
                if (SUBMIT_LABEL_REGEX.containsMatchIn(text) ||
                    SUBMIT_LABEL_REGEX.containsMatchIn(desc) ||
                    SUBMIT_LABEL_REGEX.containsMatchIn(id)
                ) {
                    found = node
                    return
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
                if (child !== found) recycleIfNeeded(child)
            }
        }

        walk(root, 0)
        val btn = found ?: return false
        return try {
            tryClickNodeOrAncestor(btn)
        } finally {
            if (btn !== root) recycleIfNeeded(btn)
        }
    }

    /**
     * Locks and turns off the device screen directly using Android 9+ (API 28+)
     * [GLOBAL_ACTION_LOCK_SCREEN] — requires no Device Admin permission.
     */
    fun lockScreen(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            AgentEventBus.logEvent(
                category = TelemetryCategory.ACTION,
                title = "lockScreen Unsupported",
                detail = "GLOBAL_ACTION_LOCK_SCREEN requires Android 9 (API 28) or higher",
                isError = true
            )
            return false
        }
        return pressGlobal("LOCK_SCREEN")
    }

    /**
     * Dispatches Android system navigation & power actions via performGlobalAction.
     * Supports "BACK", "HOME", "RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS",
     * "LOCK_SCREEN" (API 28+), and "POWER_DIALOG".
     */
    fun pressGlobal(action: String): Boolean {
        val norm = action.trim().uppercase()
        val code = when (norm) {
            "BACK" -> GLOBAL_ACTION_BACK
            "HOME" -> GLOBAL_ACTION_HOME
            "RECENTS" -> GLOBAL_ACTION_RECENTS
            "NOTIFICATIONS" -> GLOBAL_ACTION_NOTIFICATIONS
            "QUICK_SETTINGS" -> GLOBAL_ACTION_QUICK_SETTINGS
            "POWER_DIALOG", "POWER_MENU", "POWER" -> GLOBAL_ACTION_POWER_DIALOG
            "LOCK_SCREEN", "LOCK", "TURN_OFF_SCREEN", "SCREEN_OFF", "SLEEP" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    GLOBAL_ACTION_LOCK_SCREEN
                } else {
                    AgentEventBus.logEvent(
                        category = TelemetryCategory.ACTION,
                        title = "pressGlobal ($norm) Unsupported",
                        detail = "Requires Android 9+ (API 28+)",
                        isError = true
                    )
                    return false
                }
            }
            else -> return false
        }
        val ok = performGlobalAction(code)
        AgentEventBus.logEvent(
            category = TelemetryCategory.ACTION,
            title = "pressGlobal ($norm)",
            detail = if (ok) "Dispatched global action" else "Global action rejected",
            isError = !ok
        )
        return ok
    }

    /**
     * Reads, copies, or pastes plain text via [ClipboardManager].
     * Supported actions: "COPY" / "SET", "GET" / "READ", "PASTE".
     */
    fun copyPasteClipboard(action: String, text: String? = null): String? {
        val norm = action.trim().uppercase()
        val resultRef = arrayOfNulls<String>(1)

        val work = Runnable {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard == null) {
                resultRef[0] = null
                return@Runnable
            }
            resultRef[0] = when (norm) {
                "COPY", "SET" -> {
                    val value = text ?: return@Runnable
                    clipboard.setPrimaryClip(ClipData.newPlainText("voxpilot", value))
                    value
                }

                "GET", "READ" -> {
                    clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
                }

                "PASTE" -> {
                    val clip = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
                    if (clip.isNullOrEmpty()) {
                        null
                    } else if (inputText(nodeId = null, text = clip, append = true, submit = false)) {
                        clip
                    } else {
                        null
                    }
                }

                else -> null
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            work.run()
        } else {
            val latch = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                try {
                    work.run()
                } finally {
                    latch.countDown()
                }
            }
            latch.await(2L, TimeUnit.SECONDS)
        }

        return resultRef[0]
    }

    fun refreshUiSnapshot(hintPackage: String = "") {
        captureSnapshotNodes(hintPackage)
    }

    private fun captureSnapshotNodes(hintPackage: String = ""): List<UiNodeSnapshot> {
        val root = getActiveRootNode() ?: run {
            AgentEventBus.updateUiSnapshot(hintPackage, emptyList())
            return emptyList()
        }
        val pkg = hintPackage.ifBlank { root.packageName?.toString().orEmpty() }
        val fullBounds = getFullScreenBounds()
        val rawNodes = mutableListOf<UiNodeSnapshot>()
        val viewIdCounts = HashMap<String, Int>()
        try {
            collectNodes(root, rawNodes, fullBounds, viewIdCounts, 0)
            // Guarantee strictly unique node IDs: if a resource ID repeats (e.g. list rows),
            // emit its synthetic index id ("n<index>") so tapping row #5 never hits row #1.
            val uniqueNodes = rawNodes.map { node ->
                val rawId = node.viewId
                val isDuplicate = rawId.isNotEmpty() && (viewIdCounts[rawId] ?: 0) > 1
                val finalId = if (rawId.isEmpty() || isDuplicate) "n${node.index}" else rawId
                if (finalId == node.viewId) node else node.copy(viewId = finalId)
            }
            AgentEventBus.updateUiSnapshot(pkg, uniqueNodes)
            return uniqueNodes
        } catch (e: Exception) {
            Log.e(TAG, "Failed capturing UI snapshot", e)
            return emptyList()
        } finally {
            recycleIfNeeded(root)
        }
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<UiNodeSnapshot>,
        fullBounds: Rect,
        viewIdCounts: HashMap<String, Int>,
        depth: Int
    ) {
        if (node == null || out.size >= MAX_CAPTURED_NODES || depth > MAX_TRAVERSAL_DEPTH) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = node.hintText?.toString()?.trim().orEmpty()

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val interesting = isInterestingNode(node, bounds, fullBounds, text, desc, hint)

        if (interesting) {
            val label = sequenceOf(text, desc, hint).firstOrNull { it.isNotBlank() }.orEmpty()
            val rawViewId = node.viewIdResourceName?.trim().orEmpty()
            if (rawViewId.isNotEmpty()) {
                viewIdCounts[rawViewId] = (viewIdCounts[rawViewId] ?: 0) + 1
            }
            val clickable = node.isClickable || supportsAction(node, AccessibilityNodeInfo.ACTION_CLICK)
            out.add(
                UiNodeSnapshot(
                    index = out.size,
                    className = node.className?.toString().orEmpty(),
                    label = label.take(80),
                    viewId = rawViewId,
                    left = bounds.left,
                    top = bounds.top,
                    right = bounds.right,
                    bottom = bounds.bottom,
                    isClickable = clickable,
                    isEditable = node.isEditable,
                    isScrollable = node.isScrollable,
                    description = desc.take(120),
                    text = text.take(120)
                )
            )
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= MAX_CAPTURED_NODES) break
            val child = node.getChild(i)
            if (child != null) {
                try {
                    collectNodes(child, out, fullBounds, viewIdCounts, depth + 1)
                } finally {
                    recycleIfNeeded(child)
                }
            }
        }
    }

    suspend fun executeAction(action: ScreenAction): Boolean {
        val fullBounds = getFullScreenBounds()
        val width = fullBounds.width().toFloat().coerceAtLeast(1f)
        val height = fullBounds.height().toFloat().coerceAtLeast(1f)

        val result = when (action.type) {
            AgentActionType.NONE -> true
            AgentActionType.CLICK_BY_ID -> {
                val id = action.nodeId.ifBlank { action.targetLabel }
                if (id.isNotBlank()) clickById(id) else false
            }
            AgentActionType.TAP -> {
                if (action.nodeId.isNotBlank() && clickById(action.nodeId)) {
                    true
                } else {
                    val px = if (action.normalizedCoordinates) action.x.coerceIn(0f, 1f) * width else action.x
                    val py = if (action.normalizedCoordinates) action.y.coerceIn(0f, 1f) * height else action.y
                    performTapAwait(px, py)
                }
            }
            AgentActionType.SWIPE -> {
                val sx = if (action.normalizedCoordinates) action.x.coerceIn(0f, 1f) * width else action.x
                val sy = if (action.normalizedCoordinates) action.y.coerceIn(0f, 1f) * height else action.y
                val ex = if (action.normalizedCoordinates) action.endX.coerceIn(0f, 1f) * width else action.endX
                val ey = if (action.normalizedCoordinates) action.endY.coerceIn(0f, 1f) * height else action.endY
                performSwipeAwait(sx, sy, ex, ey)
            }
            AgentActionType.TYPE_TEXT -> inputText(action.text, submit = action.submit)
            AgentActionType.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            AgentActionType.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            AgentActionType.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            AgentActionType.NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            AgentActionType.LOCK_SCREEN -> lockScreen()
        }

        AgentEventBus.logEvent(
            category = TelemetryCategory.ACTION,
            title = if (result) "Executed ${action.type.name}" else "Failed ${action.type.name}",
            detail = action.reason.ifBlank { action.targetLabel.ifBlank { "Dispatched via Accessibility" } },
            isError = !result
        )
        return result
    }

    private suspend fun dispatchLongPressAwait(
        x: Float,
        y: Float,
        holdMs: Long = DEFAULT_LONG_PRESS_DURATION_MS
    ): Boolean = withTimeoutOrNull(holdMs + GESTURE_TIMEOUT_PADDING_MS) {
        suspendCancellableCoroutine { cont ->
            val safeX = x.coerceAtLeast(0f)
            val safeY = y.coerceAtLeast(0f)
            val path = Path().apply { moveTo(safeX, safeY) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, holdMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!accepted && cont.isActive) {
                cont.resume(false)
            }
        }
    } ?: false

    private suspend fun performTapAwait(x: Float, y: Float): Boolean =
        withTimeoutOrNull(DEFAULT_TAP_DURATION_MS + GESTURE_TIMEOUT_PADDING_MS) {
            suspendCancellableCoroutine { cont ->
                val path = Path().apply { moveTo(x.coerceAtLeast(0f), y.coerceAtLeast(0f)) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, DEFAULT_TAP_DURATION_MS)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val accepted = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null
                )
                if (!accepted && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false

    private suspend fun performSwipeAwait(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = DEFAULT_SWIPE_DURATION_MS
    ): Boolean = withTimeoutOrNull(durationMs + GESTURE_TIMEOUT_PADDING_MS) {
        suspendCancellableCoroutine { cont ->
            val path = Path().apply {
                moveTo(startX.coerceAtLeast(0f), startY.coerceAtLeast(0f))
                lineTo(endX.coerceAtLeast(0f), endY.coerceAtLeast(0f))
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!accepted && cont.isActive) {
                cont.resume(false)
            }
        }
    } ?: false

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isFocusable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findFirstEditable(child)
            if (match != null) {
                if (match !== child) recycleIfNeeded(child)
                return match
            }
            recycleIfNeeded(child)
        }
        return null
    }

    suspend fun captureScreenBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null
        }
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hwBitmap = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                                val swBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                screenshot.hardwareBuffer.close()
                                hwBitmap?.recycle()
                                val scaled = swBitmap?.let { scaleDown(it, MAX_SCREENSHOT_WIDTH) }
                                if (scaled != null) {
                                    AgentEventBus.updateScreenFrame(scaled)
                                    AgentEventBus.logEvent(
                                        category = TelemetryCategory.SCREEN,
                                        title = "Accessibility Screenshot",
                                        detail = "${scaled.width}×${scaled.height} frame captured"
                                    )
                                }
                                if (cont.isActive) cont.resume(scaled)
                            } catch (e: Exception) {
                                Log.e(TAG, "Screenshot conversion failed", e)
                                if (cont.isActive) cont.resume(null)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            AgentEventBus.logEvent(
                                category = TelemetryCategory.SCREEN,
                                title = "Screenshot Failed",
                                detail = "Error code $errorCode",
                                isError = true
                            )
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (e: Exception) {
                Log.e(TAG, "takeScreenshot unavailable", e)
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun scaleDown(source: Bitmap, maxWidth: Int): Bitmap {
        if (source.width <= maxWidth) return source
        val ratio = maxWidth.toFloat() / source.width.toFloat()
        val newHeight = (source.height * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, maxWidth, newHeight, true)
        if (scaled !== source) source.recycle()
        return scaled
    }

    @Suppress("DEPRECATION")
    private fun recycleIfNeeded(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { node.recycle() }
        }
    }
}
