package com.example.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.example.MainActivity
import com.example.core.AgentEventBus
import com.example.core.TelemetryCategory
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Manages TYPE_APPLICATION_OVERLAY UI components:
 * 1. Non-focusable, non-touchable glowing bounding box highlights with pill labels (3s auto-dismiss).
 * 2. A draggable always-on-top Stop / Pause pill button giving users instant override control.
 * 3. A suspendable confirmation overlay dialog (Confirm / Cancel) for sensitive actions.
 */
class OverlayController(
    context: Context,
    private val onStopRequested: () -> Unit = {},
    private val onPauseToggled: (Boolean) -> Unit = {}
) {
    companion object {
        private const val TAG = "OverlayController"
        const val DEFAULT_HIGHLIGHT_DURATION_MS = 3_000L

        private const val COLOR_BG_GLASS = 0xEE0E1524.toInt()
        private const val COLOR_SURFACE_HIGH = 0xFF151F33.toInt()
        private const val COLOR_CYAN = 0xFF22D3EE.toInt()
        private const val COLOR_INDIGO = 0xFF818CF8.toInt()
        private const val COLOR_AMBER = 0xFFFBBF24.toInt()
        private const val COLOR_CORAL = 0xFFFB7185.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFF1F5F9.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFF94A3B8.toInt()
        private const val COLOR_DARK_TEXT = 0xFF070B14.toInt()
        private const val COLOR_DIM = 0x9903060D.toInt()
    }

    private val appContext = context.applicationContext
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = appContext.resources.displayMetrics.density

    private data class HighlightEntry(
        val view: View,
        val dismissRunnable: Runnable
    )

    private val activeHighlights = mutableListOf<HighlightEntry>()
    private var controlPillView: View? = null
    private var pauseLabelView: TextView? = null
    private var pillDotView: View? = null
    private var isPaused = false

    private var confirmationView: View? = null
    private var pendingConfirmation: CancellableContinuation<Boolean>? = null

    val isControlPillVisible: Boolean
        get() = controlPillView != null

    /**
     * Draws a glowing rounded bounding box and short floating pill label over the given
     * screen pixel bounds for [durationMs] (defaults to 3 seconds). Non-focusable and non-touchable.
     */
    fun showHighlight(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        label: String = "",
        durationMs: Long = DEFAULT_HIGHLIGHT_DURATION_MS
    ) {
        if (!canDrawOverlays()) {
            AgentEventBus.logEvent(
                category = TelemetryCategory.SYSTEM,
                title = "Highlight Skipped",
                detail = "SYSTEM_ALERT_WINDOW permission not granted"
            )
            return
        }

        val fullBounds = getFullScreenBounds()
        val screenW = fullBounds.width()
        val screenH = fullBounds.height()
        val clampedLeft = left.coerceIn(0, (screenW - 8).coerceAtLeast(0))
        val clampedTop = top.coerceIn(0, (screenH - 8).coerceAtLeast(0))
        val clampedRight = right.coerceIn(clampedLeft + 8, screenW.coerceAtLeast(clampedLeft + 8))
        val clampedBottom = bottom.coerceIn(clampedTop + 8, screenH.coerceAtLeast(clampedTop + 8))

        runOnMain {
            // Keep at most one active full-screen highlight overlay to avoid stacking translucent
            // GPU compositing layers during rapid autonomous taps/selections.
            if (activeHighlights.isNotEmpty()) {
                val previous = activeHighlights.toList()
                activeHighlights.clear()
                previous.forEach { entry ->
                    mainHandler.removeCallbacks(entry.dismissRunnable)
                    entry.view.animate().cancel()
                    runCatching { windowManager.removeViewImmediate(entry.view) }
                }
            }

            val view = HighlightOverlayView(
                context = appContext,
                boxLeft = clampedLeft.toFloat(),
                boxTop = clampedTop.toFloat(),
                boxRight = clampedRight.toFloat(),
                boxBottom = clampedBottom.toFloat(),
                label = label.trim().take(48)
            )

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                applyCutoutMode()
            }

            try {
                windowManager.addView(view, params)
                view.alpha = 0f
                view.animate().alpha(1f).setDuration(140L).start()

                lateinit var entry: HighlightEntry
                val dismissRunnable = Runnable {
                    view.animate()
                        .alpha(0f)
                        .setDuration(180L)
                        .withEndAction { removeHighlightEntry(entry) }
                        .start()
                }
                entry = HighlightEntry(view = view, dismissRunnable = dismissRunnable)
                activeHighlights.add(entry)
                mainHandler.postDelayed(dismissRunnable, durationMs.coerceIn(500L, 10_000L))

                AgentEventBus.logEvent(
                    category = TelemetryCategory.SCREEN,
                    title = "Overlay Highlight",
                    detail = "${label.ifBlank { "Region" }} [$clampedLeft,$clampedTop,$clampedRight,$clampedBottom]"
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed adding highlight overlay", e)
            }
        }
    }

    /**
     * Immediately removes all active highlight bounding box overlays and cancels pending timers.
     */
    fun clearHighlights() {
        runOnMain {
            val entries = activeHighlights.toList()
            activeHighlights.clear()
            entries.forEach { entry ->
                mainHandler.removeCallbacks(entry.dismissRunnable)
                entry.view.animate().cancel()
                runCatching { windowManager.removeViewImmediate(entry.view) }
            }
        }
    }

    private fun removeHighlightEntry(entry: HighlightEntry) {
        mainHandler.removeCallbacks(entry.dismissRunnable)
        if (activeHighlights.remove(entry)) {
            runCatching { windowManager.removeViewImmediate(entry.view) }
        }
    }

    /**
     * Displays a draggable floating Stop / Pause pill button that always stays on top
     * so the user can pause or abort the agent in one tap.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun showControlPill() {
        if (!canDrawOverlays()) {
            AgentEventBus.logEvent(
                category = TelemetryCategory.SYSTEM,
                title = "Control Pill Skipped",
                detail = "SYSTEM_ALERT_WINDOW permission not granted"
            )
            return
        }

        runOnMain {
            if (controlPillView != null) {
                updateControlPillVisuals()
                return@runOnMain
            }

            val pillBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(28f)
                setColor(COLOR_BG_GLASS)
                setStroke(dp(1.5f).toInt().coerceAtLeast(1), COLOR_CYAN)
            }

            val container = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillBg
                elevation = dp(10f)
                minimumHeight = dp(48f).toInt()
                setPadding(dp(12f).toInt(), dp(6f).toInt(), dp(8f).toInt(), dp(6f).toInt())
            }

            val statusDot = View(appContext).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(COLOR_CYAN)
                }
            }
            pillDotView = statusDot
            container.addView(
                statusDot,
                LinearLayout.LayoutParams(dp(10f).toInt(), dp(10f).toInt()).apply {
                    marginEnd = dp(8f).toInt()
                }
            )

            val pauseButton = TextView(appContext).apply {
                text = "Pause"
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = dp(36f).toInt()
                setPadding(dp(8f).toInt(), dp(4f).toInt(), dp(10f).toInt(), dp(4f).toInt())
                contentDescription = "Pause or resume VoxPilot agent"
            }
            pauseLabelView = pauseButton
            container.addView(pauseButton)

            val divider = View(appContext).apply {
                setBackgroundColor(0x33FFFFFF)
            }
            container.addView(
                divider,
                LinearLayout.LayoutParams(dp(1f).toInt().coerceAtLeast(1), dp(22f).toInt()).apply {
                    marginStart = dp(2f).toInt()
                    marginEnd = dp(6f).toInt()
                }
            )

            val stopButton = TextView(appContext).apply {
                text = "Stop"
                setTextColor(COLOR_DARK_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = dp(32f).toInt()
                setPadding(dp(12f).toInt(), dp(6f).toInt(), dp(12f).toInt(), dp(6f).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(18f)
                    setColor(COLOR_CORAL)
                }
                contentDescription = "Stop VoxPilot agent immediately"
            }
            container.addView(stopButton)

            val fullBounds = getFullScreenBounds()
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (fullBounds.width() - dp(192f).toInt()).coerceAtLeast(16)
                y = (fullBounds.height() * 0.28f).toInt()
                applyCutoutMode()
            }

            // Drag listener attached to container, status dot, and long drag on pill body.
            var initialX = 0
            var initialY = 0
            var touchX = 0f
            var touchY = 0f
            var moved = false
            var dragBounds = fullBounds

            val dragListener = View.OnTouchListener { view, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        dragBounds = getFullScreenBounds()
                        initialX = params.x
                        initialY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (abs(dx) > dp(6f) || abs(dy) > dp(6f)) {
                            moved = true
                        }
                        val maxW = (dragBounds.width() - container.width.coerceAtLeast(1)).coerceAtLeast(0)
                        val maxH = (dragBounds.height() - container.height.coerceAtLeast(1)).coerceAtLeast(0)
                        params.x = (initialX + dx).coerceIn(0, maxW)
                        params.y = (initialY + dy).coerceIn(dp(24f).toInt(), maxH)
                        runCatching { windowManager.updateViewLayout(container, params) }
                        true
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            when (view) {
                                pauseButton -> {
                                    togglePause()
                                }
                                stopButton -> {
                                    abortAgentFromPill()
                                }
                                else -> {
                                    val launchIntent = Intent(appContext, MainActivity::class.java).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                    }
                                    runCatching { appContext.startActivity(launchIntent) }
                                }
                            }
                        }
                        true
                    }

                    else -> false
                }
            }

            container.setOnTouchListener(dragListener)
            pauseButton.setOnTouchListener(dragListener)
            stopButton.setOnTouchListener(dragListener)

            try {
                windowManager.addView(container, params)
                controlPillView = container
                updateControlPillVisuals()
                AgentEventBus.setOverlayVisible(true)
                AgentEventBus.logEvent(
                    category = TelemetryCategory.SYSTEM,
                    title = "Control Pill Active",
                    detail = "Floating Stop / Pause pill attached on top"
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed adding control pill overlay", e)
                AgentEventBus.setOverlayVisible(false)
            }
        }
    }

    fun hideControlPill() {
        runOnMain {
            controlPillView?.let { view ->
                runCatching { windowManager.removeViewImmediate(view) }
            }
            controlPillView = null
            pauseLabelView = null
            pillDotView = null
            AgentEventBus.setOverlayVisible(false)
        }
    }

    fun setPaused(paused: Boolean) {
        isPaused = paused
        AgentEventBus.setAgentPaused(paused)
        runOnMain { updateControlPillVisuals() }
    }

    private fun togglePause() {
        val next = !isPaused
        isPaused = next
        AgentEventBus.setAgentPaused(next)
        if (next) {
            clearHighlights()
            resolveConfirmation(false)
        }
        updateControlPillVisuals()
        onPauseToggled(next)
        AgentEventBus.logEvent(
            category = TelemetryCategory.SYSTEM,
            title = if (next) "Agent Paused by User" else "Agent Resumed",
            detail = "Floating control pill toggled"
        )
    }

    private fun abortAgentFromPill() {
        clearHighlights()
        resolveConfirmation(false)
        setPaused(false)
        AgentEventBus.logEvent(
            category = TelemetryCategory.SYSTEM,
            title = "Agent Aborted",
            detail = "User tapped floating Stop pill"
        )
        onStopRequested()
    }

    private fun updateControlPillVisuals() {
        pauseLabelView?.text = if (isPaused) "Resume" else "Pause"
        (pillDotView?.background as? GradientDrawable)?.setColor(
            if (isPaused) COLOR_AMBER else COLOR_CYAN
        )
        (controlPillView?.background as? GradientDrawable)?.setStroke(
            dp(1.5f).toInt().coerceAtLeast(1),
            if (isPaused) COLOR_AMBER else COLOR_CYAN
        )
    }

    /**
     * Suspends until the user responds to an always-on-top overlay confirmation dialog
     * (Confirm / Cancel). Returns `false` if cancelled, aborted, or overlay permission is missing.
     */
    suspend fun requestConfirmation(message: String): Boolean {
        if (!canDrawOverlays()) {
            AgentEventBus.logEvent(
                category = TelemetryCategory.SYSTEM,
                title = "Confirmation Unavailable",
                detail = "Grant SYSTEM_ALERT_WINDOW to display confirmation overlay",
                isError = true
            )
            return false
        }

        return suspendCancellableCoroutine { cont ->
            runOnMain {
                // Cancel any existing pending prompt before showing the new one.
                resolveConfirmation(false)
                pendingConfirmation = cont

                val backdrop = FrameLayout(appContext).apply {
                    setBackgroundColor(COLOR_DIM)
                    setPadding(dp(24f).toInt(), dp(24f).toInt(), dp(24f).toInt(), dp(24f).toInt())
                    setOnClickListener { resolveConfirmation(false) }
                }

                val card = LinearLayout(appContext).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20f).toInt(), dp(20f).toInt(), dp(20f).toInt(), dp(18f).toInt())
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(24f)
                        setColor(COLOR_BG_GLASS)
                        setStroke(dp(1.5f).toInt().coerceAtLeast(1), COLOR_AMBER)
                    }
                    elevation = dp(18f)
                    isClickable = true
                }

                val badgeView = TextView(appContext).apply {
                    text = "CONFIRM SENSITIVE ACTION"
                    setTextColor(COLOR_AMBER)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    letterSpacing = 0.08f
                }
                card.addView(badgeView)

                val messageView = TextView(appContext).apply {
                    text = message
                    setTextColor(COLOR_TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setLineSpacing(dp(4f), 1f)
                    setPadding(0, dp(10f).toInt(), 0, dp(18f).toInt())
                }
                card.addView(messageView)

                val actionsRow = LinearLayout(appContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }

                val cancelBtn = Button(appContext).apply {
                    text = "Cancel"
                    isAllCaps = false
                    setTextColor(COLOR_TEXT_SECONDARY)
                    minimumHeight = dp(48f).toInt()
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(14f)
                        setColor(COLOR_SURFACE_HIGH)
                        setStroke(dp(1f).toInt().coerceAtLeast(1), 0x26FFFFFF)
                    }
                    setOnClickListener { resolveConfirmation(false) }
                }

                val confirmBtn = Button(appContext).apply {
                    text = "Confirm"
                    isAllCaps = false
                    setTextColor(COLOR_DARK_TEXT)
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    minimumHeight = dp(48f).toInt()
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(14f)
                        setColor(COLOR_AMBER)
                    }
                    setOnClickListener { resolveConfirmation(true) }
                }

                actionsRow.addView(
                    cancelBtn,
                    LinearLayout.LayoutParams(0, dp(48f).toInt(), 1f).apply {
                        marginEnd = dp(10f).toInt()
                    }
                )
                actionsRow.addView(
                    confirmBtn,
                    LinearLayout.LayoutParams(0, dp(48f).toInt(), 1f)
                )
                card.addView(actionsRow)

                backdrop.addView(
                    card,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER
                    )
                )

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_DIM_BEHIND,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    dimAmount = 0.45f
                    gravity = Gravity.CENTER
                    applyCutoutMode()
                }

                try {
                    windowManager.addView(backdrop, params)
                    confirmationView = backdrop
                    AgentEventBus.logEvent(
                        category = TelemetryCategory.ACTION,
                        title = "Awaiting Confirmation",
                        detail = message.take(96)
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed showing confirmation overlay", e)
                    pendingConfirmation = null
                    if (cont.isActive) cont.resume(false)
                }
            }

            cont.invokeOnCancellation {
                runOnMain { dismissConfirmationView() }
            }
        }
    }

    private fun resolveConfirmation(approved: Boolean) {
        val cont = pendingConfirmation
        pendingConfirmation = null
        dismissConfirmationView()
        AgentEventBus.logEvent(
            category = TelemetryCategory.ACTION,
            title = if (approved) "Action Confirmed" else "Action Cancelled",
            detail = "User responded via overlay dialog"
        )
        if (cont != null && cont.isActive) {
            cont.resume(approved)
        }
    }

    private fun dismissConfirmationView() {
        confirmationView?.let { view ->
            runCatching { windowManager.removeViewImmediate(view) }
        }
        confirmationView = null
    }

    fun release() {
        clearHighlights()
        resolveConfirmation(false)
        hideControlPill()
    }

    private fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    private fun getFullScreenBounds(): Rect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.maximumWindowMetrics.bounds
    } else {
        val size = Point()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealSize(size)
        Rect(0, 0, size.x.coerceAtLeast(1), size.y.coerceAtLeast(1))
    }

    private fun WindowManager.LayoutParams.applyCutoutMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun dp(value: Float): Float = value * density

    /**
     * Custom non-interactive view drawing a glowing rounded bounding box and floating pill label
     * inspired by Skydive's point-and-explain visual guidance.
     */
    private class HighlightOverlayView(
        context: Context,
        private val boxLeft: Float,
        private val boxTop: Float,
        private val boxRight: Float,
        private val boxBottom: Float,
        private val label: String
    ) : View(context) {

        private val d = context.resources.displayMetrics.density
        private val cornerRadius = 14f * d
        private val rect = RectF(boxLeft, boxTop, boxRight, boxBottom)

        private val outerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 10f * d
            color = Color.argb(65, 34, 211, 238)
        }

        private val midGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f * d
            color = Color.argb(130, 34, 211, 238)
        }

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * d
            shader = LinearGradient(
                boxLeft,
                boxTop,
                boxRight,
                boxBottom,
                COLOR_CYAN,
                COLOR_INDIGO,
                Shader.TileMode.CLAMP
            )
        }

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(26, 34, 211, 238)
        }

        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xEE0B1220.toInt()
        }

        private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.25f * d
            color = COLOR_CYAN
        }

        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_TEXT_PRIMARY
            textSize = 12f * context.resources.displayMetrics.scaledDensity
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        private val pillRect = RectF()
        private val padH = 12f * d
        private val padV = 6f * d
        private val labelGap = 8f * d
        private val labelTextWidth = if (label.isNotEmpty()) textPaint.measureText(label) else 0f
        private val labelFm = textPaint.fontMetrics
        private val labelTextHeight = labelFm.descent - labelFm.ascent
        private val pillWidth = labelTextWidth + padH * 2f
        private val pillHeight = labelTextHeight + padV * 2f
        private val pillRadius = pillHeight / 2f

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fillPaint)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, outerGlowPaint)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, midGlowPaint)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, strokePaint)

            if (label.isNotEmpty()) {
                val pillLeft = boxLeft.coerceIn(
                    8f * d,
                    (width - pillWidth - 8f * d).coerceAtLeast(8f * d)
                )
                val placeAbove = boxTop - pillHeight - labelGap > 24f * d
                val pillTop = if (placeAbove) {
                    boxTop - pillHeight - labelGap
                } else {
                    (boxBottom + labelGap).coerceAtMost((height - pillHeight - 16f * d).coerceAtLeast(8f * d))
                }

                pillRect.set(pillLeft, pillTop, pillLeft + pillWidth, pillTop + pillHeight)
                canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillPaint)
                canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillStrokePaint)

                val baseline = pillTop + (pillHeight - labelTextHeight) / 2f - labelFm.ascent
                canvas.drawText(label, pillLeft + padH, baseline, textPaint)
            }
        }
    }
}
