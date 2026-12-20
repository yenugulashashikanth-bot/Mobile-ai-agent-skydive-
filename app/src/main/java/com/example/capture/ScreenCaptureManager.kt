package com.example.capture

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import com.example.core.AgentEventBus
import com.example.core.TelemetryCategory
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

data class CapturedScreenFrame(
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
    val timestampMs: Long
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CapturedScreenFrame) return false
        return width == other.width &&
            height == other.height &&
            timestampMs == other.timestampMs &&
            jpegBytes.contentEquals(other.jpegBytes)
    }

    override fun hashCode(): Int {
        var result = jpegBytes.contentHashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + timestampMs.hashCode()
        return result
    }
}

/**
 * Captures the device screen using MediaProjectionManager + VirtualDisplay + ImageReader.
 * - Registers MediaProjection.Callback BEFORE creating VirtualDisplay (Android 14+ requirement).
 * - Downscales frames to max width 720px and JPEG-compresses them.
 * - Emits at most 1 frame per second (1 FPS) to match Gemini Live API video input cadence.
 * - Cleans up VirtualDisplay, ImageReader, projection handle, and background thread inside onStop().
 */
class ScreenCaptureManager(
    context: Context,
    private val maxWidthPx: Int = MAX_WIDTH_PX,
    private val jpegQuality: Int = DEFAULT_JPEG_QUALITY,
    private val minFrameIntervalMs: Long = MIN_FRAME_INTERVAL_MS
) {
    companion object {
        private const val TAG = "ScreenCaptureManager"
        const val MAX_WIDTH_PX = 720
        const val DEFAULT_JPEG_QUALITY = 72
        const val MIN_FRAME_INTERVAL_MS = 1_000L // At most 1 FPS
        private const val VIRTUAL_DISPLAY_NAME = "VoxPilotScreenCapture"
    }

    private val appContext = context.applicationContext
    private val projectionManager =
        appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val isCleaningUp = AtomicBoolean(false)
    @Volatile
    private var lastEmitElapsedMs = 0L
    @Volatile
    private var effectiveMinIntervalMs = minFrameIntervalMs.coerceAtLeast(MIN_FRAME_INTERVAL_MS)

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var reusablePaddedBitmap: Bitmap? = null
    private val reusableJpegStream = ByteArrayOutputStream(64 * 1024)

    private val _isCapturing = MutableStateFlow(false)
    val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

    private val _frames = MutableSharedFlow<CapturedScreenFrame>(
        replay = 1,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val frames: SharedFlow<CapturedScreenFrame> = _frames.asSharedFlow()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            super.onStop()
            AgentEventBus.logEvent(
                category = TelemetryCategory.SCREEN,
                title = "MediaProjection Stopped",
                detail = "onStop() triggered — releasing display and reader resources"
            )
            cleanupResources(stopProjectionHandle = false)
        }
    }

    /**
     * Adjusts the frame interval dynamically while never exceeding 1 FPS (1000ms minimum).
     */
    fun updateMinFrameInterval(intervalMs: Long) {
        effectiveMinIntervalMs = intervalMs.coerceAtLeast(MIN_FRAME_INTERVAL_MS)
    }

    /**
     * Begins screen capture from an approved MediaProjection consent result.
     * Registers [MediaProjection.Callback] strictly before creating the [VirtualDisplay].
     */
    @Synchronized
    fun start(
        resultCode: Int,
        resultData: Intent,
        onBitmapPreview: ((Bitmap) -> Unit)? = null
    ): Boolean {
        stop()
        isCleaningUp.set(false)
        lastEmitElapsedMs = 0L

        return try {
            val thread = HandlerThread("VoxPilotCaptureThread").apply { start() }
            val handler = Handler(thread.looper)
            captureThread = thread
            captureHandler = handler

            val projection = projectionManager.getMediaProjection(resultCode, resultData)
                ?: run {
                    cleanupResources(stopProjectionHandle = false)
                    return false
                }
            mediaProjection = projection

            // Android 14+ requires registering a MediaProjection.Callback BEFORE createVirtualDisplay.
            projection.registerCallback(projectionCallback, handler)

            // Use true edge-to-edge physical bounds so screenshots align 1:1 with
            // AccessibilityNodeInfo.getBoundsInScreen() and OverlayController highlights.
            val fullBounds = getFullScreenBounds()
            val srcWidth = fullBounds.width().coerceAtLeast(1)
            val srcHeight = fullBounds.height().coerceAtLeast(1)
            val scale = (maxWidthPx.toFloat() / srcWidth.toFloat()).coerceAtMost(1f)
            val targetWidth = (srcWidth * scale).toInt().coerceIn(2, maxWidthPx)
            val targetHeight = (srcHeight * scale).toInt().coerceAtLeast(2)
            val densityDpi = appContext.resources.displayMetrics.densityDpi

            val reader = ImageReader.newInstance(
                targetWidth,
                targetHeight,
                PixelFormat.RGBA_8888,
                2
            )
            imageReader = reader

            reader.setOnImageAvailableListener({ ir ->
                val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val nowElapsed = SystemClock.elapsedRealtime()
                    if (lastEmitElapsedMs != 0L && nowElapsed - lastEmitElapsedMs < effectiveMinIntervalMs) {
                        return@setOnImageAvailableListener
                    }
                    lastEmitElapsedMs = nowElapsed

                    val bitmap = extractScaledBitmap(image, targetWidth, targetHeight)
                    if (bitmap != null) {
                        val jpegBytes = compressToJpeg(bitmap)
                        val frame = CapturedScreenFrame(
                            jpegBytes = jpegBytes,
                            width = bitmap.width,
                            height = bitmap.height,
                            timestampMs = System.currentTimeMillis()
                        )
                        _frames.tryEmit(frame)
                        AgentEventBus.updateJpegFrame(jpegBytes, bitmap.width, bitmap.height)
                        if (onBitmapPreview != null) {
                            val previewCopy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                            if (previewCopy != null) onBitmapPreview.invoke(previewCopy)
                        }
                        if (bitmap !== reusablePaddedBitmap) {
                            bitmap.recycle()
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed processing screen capture frame", e)
                } finally {
                    image.close()
                }
            }, handler)

            virtualDisplay = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                targetWidth,
                targetHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )

            _isCapturing.value = true
            AgentEventBus.setProjectionActive(true)
            AgentEventBus.logEvent(
                category = TelemetryCategory.SCREEN,
                title = "ScreenCaptureManager Active",
                detail = "${targetWidth}×${targetHeight} JPEG · max 1 FPS (interval=${effectiveMinIntervalMs}ms)"
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "Unable to start MediaProjection capture", e)
            AgentEventBus.logEvent(
                category = TelemetryCategory.SCREEN,
                title = "Projection Error",
                detail = e.localizedMessage ?: "Failed initializing VirtualDisplay",
                isError = true
            )
            cleanupResources(stopProjectionHandle = true)
            false
        }
    }

    /**
     * Stops the active MediaProjection session and releases all capture resources.
     */
    @Synchronized
    fun stop() {
        cleanupResources(stopProjectionHandle = true)
    }

    private fun getFullScreenBounds(): Rect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.maximumWindowMetrics.bounds
    } else {
        val size = Point()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealSize(size)
        Rect(0, 0, size.x.coerceAtLeast(1), size.y.coerceAtLeast(1))
    }

    private fun extractScaledBitmap(
        image: android.media.Image,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0) return null

        val rowPadding = (rowStride - pixelStride * targetWidth).coerceAtLeast(0)
        val fullWidth = targetWidth + rowPadding / pixelStride
        val padded = reusablePaddedBitmap?.takeIf {
            !it.isRecycled && it.width == fullWidth && it.height == targetHeight
        } ?: run {
            reusablePaddedBitmap?.takeIf { !it.isRecycled }?.recycle()
            Bitmap.createBitmap(fullWidth, targetHeight, Bitmap.Config.ARGB_8888).also {
                reusablePaddedBitmap = it
            }
        }
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)

        val cropped = if (padded.width > targetWidth) {
            Bitmap.createBitmap(padded, 0, 0, targetWidth, targetHeight)
        } else {
            padded
        }

        // Enforce strict max width <= 720px invariant.
        return if (cropped.width > maxWidthPx) {
            val ratio = maxWidthPx.toFloat() / cropped.width.toFloat()
            val scaledHeight = (cropped.height * ratio).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(cropped, maxWidthPx, scaledHeight, true)
            if (cropped !== padded && scaled !== cropped) cropped.recycle()
            scaled
        } else {
            cropped
        }
    }

    private fun compressToJpeg(bitmap: Bitmap): ByteArray {
        reusableJpegStream.reset()
        bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(10, 100), reusableJpegStream)
        return reusableJpegStream.toByteArray()
    }

    @Synchronized
    private fun cleanupResources(stopProjectionHandle: Boolean) {
        if (!isCleaningUp.compareAndSet(false, true)) return
        try {
            virtualDisplay?.let { display ->
                runCatching { display.release() }
            }
            virtualDisplay = null

            imageReader?.let { reader ->
                runCatching {
                    reader.setOnImageAvailableListener(null, null)
                    reader.close()
                }
            }
            imageReader = null

            mediaProjection?.let { projection ->
                runCatching { projection.unregisterCallback(projectionCallback) }
                if (stopProjectionHandle) {
                    runCatching { projection.stop() }
                }
            }
            mediaProjection = null

            reusablePaddedBitmap?.takeIf { !it.isRecycled }?.recycle()
            reusablePaddedBitmap = null

            captureThread?.let { thread ->
                runCatching { thread.quitSafely() }
            }
            captureThread = null
            captureHandler = null

            _isCapturing.value = false
            AgentEventBus.setProjectionActive(false)
        } finally {
            isCleaningUp.set(false)
        }
    }
}
