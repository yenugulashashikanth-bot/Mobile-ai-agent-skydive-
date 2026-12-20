package com.example.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.auth.AuthSessionManager
import com.example.auth.GeminiAuthCredential
import com.example.auth.TokenRefreshResult
import com.example.capture.ScreenCaptureManager
import com.example.core.AgentEventBus
import com.example.core.AgentPhase
import com.example.core.LiveAuthPrompt
import com.example.core.TelemetryCategory
import com.example.live.GeminiLiveClient
import com.example.live.ToolDispatcher
import com.example.overlay.OverlayController
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground service declared with foregroundServiceType="mediaProjection|microphone".
 * Coordinates MediaProjection screen frames, live AudioRecord amplitude metering,
 * persistent notification controls, and OverlayController visual guidance.
 */
class LiveAgentService : Service() {

    companion object {
        private const val TAG = "LiveAgentService"
        private const val NOTIFICATION_ID = 4107

        const val ACTION_START = "com.example.action.LIVE_AGENT_START"
        const val ACTION_STOP = "com.example.action.LIVE_AGENT_STOP"
        const val ACTION_TOGGLE_OVERLAY = "com.example.action.TOGGLE_OVERLAY"
        const val ACTION_UPDATE_INTERVAL = "com.example.action.UPDATE_INTERVAL"
        const val ACTION_RECONNECT = "com.example.action.LIVE_AGENT_RECONNECT"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_SHOW_OVERLAY = "extra_show_overlay"
        const val EXTRA_CAPTURE_INTERVAL_MS = "extra_capture_interval_ms"

        private const val SAMPLE_RATE = 16000
        private const val BARGE_IN_MIC_THRESHOLD = 0.50f
        private const val BARGE_IN_REQUIRED_CONSECUTIVE = 4
        private const val BARGE_IN_COOLDOWN_MS = 700L
        private const val MAX_RECONNECT_ATTEMPTS = 6
        private const val INITIAL_RECONNECT_DELAY_MS = 1_000L
        private const val MAX_RECONNECT_DELAY_MS = 15_000L

        @Volatile
        var overlayController: OverlayController? = null
            private set

        @Volatile
        var screenCaptureManager: ScreenCaptureManager? = null
            private set

        @Volatile
        var liveClient: GeminiLiveClient? = null
            private set

        @Volatile
        var toolDispatcher: ToolDispatcher? = null
            private set

        @Volatile
        var audioRouter: AudioRouter? = null
            private set

        fun buildStartIntent(
            context: Context,
            projectionResultCode: Int? = null,
            projectionData: Intent? = null,
            showOverlay: Boolean = true,
            captureIntervalMs: Long = 1500L
        ): Intent = Intent(context, LiveAgentService::class.java).apply {
            action = ACTION_START
            if (projectionResultCode != null && projectionData != null) {
                putExtra(EXTRA_RESULT_CODE, projectionResultCode)
                putExtra(EXTRA_RESULT_DATA, projectionData)
            }
            putExtra(EXTRA_SHOW_OVERLAY, showOverlay)
            putExtra(EXTRA_CAPTURE_INTERVAL_MS, captureIntervalMs)
        }

        fun buildStopIntent(context: Context): Intent =
            Intent(context, LiveAgentService::class.java).apply { action = ACTION_STOP }

        fun buildToggleOverlayIntent(context: Context): Intent =
            Intent(context, LiveAgentService::class.java).apply { action = ACTION_TOGGLE_OVERLAY }
    }

    @Volatile
    private var captureIntervalMs = ScreenCaptureManager.MIN_FRAME_INTERVAL_MS

    private var audioThread: Thread? = null
    private val isAudioRunning = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var frameForwardJob: Job? = null
    private var audioForwardJob: Job? = null
    private var liveConnectJob: Job? = null
    private var reconnectJob: Job? = null
    private val isServiceShuttingDown = AtomicBoolean(false)
    private val triedSilentRefreshForCurrentFailure = AtomicBoolean(false)
    @Volatile
    private var reconnectAttempts = 0
    private val micAudioChannel = Channel<ByteArray>(
        capacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private lateinit var authManager: AuthSessionManager
    private var localOverlay: OverlayController? = null
    private var localCapture: ScreenCaptureManager? = null
    private var localLiveClient: GeminiLiveClient? = null
    private var localDispatcher: ToolDispatcher? = null
    private var localAudioRouter: AudioRouter? = null

    override fun onCreate() {
        super.onCreate()
        authManager = AuthSessionManager.getInstance(this)
        createNotificationChannel()
        val controller = OverlayController(
            context = this,
            onStopRequested = {
                isServiceShuttingDown.set(true)
                cancelReconnectLoop()
                localDispatcher?.cancelActiveActions()
                localLiveClient?.disconnect()
                AgentEventBus.setAgentPhase(AgentPhase.STANDBY)
                stopSelf()
            },
            onPauseToggled = { paused ->
                if (paused) {
                    cancelReconnectLoop()
                    localDispatcher?.cancelActiveActions()
                    localLiveClient?.cancelPendingActions()
                } else {
                    localDispatcher?.resetCancellation()
                    if (authManager.isSignedIn &&
                        localLiveClient?.connectionState?.value !is com.example.live.LiveConnectionState.Connected
                    ) {
                        reconnectAttempts = 0
                        localLiveClient?.connect()
                    }
                }
                AgentEventBus.setAgentPhase(if (paused) AgentPhase.STANDBY else AgentPhase.LISTENING)
            }
        )
        localOverlay = controller
        overlayController = controller

        val capture = ScreenCaptureManager(context = this)
        localCapture = capture
        screenCaptureManager = capture

        val dispatcher = ToolDispatcher(
            overlayProvider = { localOverlay },
            accessibilityProvider = { AgentAccessibilityService.currentInstance }
        )
        localDispatcher = dispatcher
        toolDispatcher = dispatcher

        val client = GeminiLiveClient(
            toolExecutor = dispatcher,
            authProvider = { authManager.resolveAuthCredential() },
            onAuthError = { httpCode, message ->
                handleLiveAuthError(httpCode, message)
            },
            onVoiceStopRequested = {
                cancelReconnectLoop()
                localDispatcher?.cancelActiveActions()
                localOverlay?.setPaused(true)
                AgentEventBus.setAgentPhase(AgentPhase.STANDBY)
            },
            onConnected = {
                reconnectAttempts = 0
                triedSilentRefreshForCurrentFailure.set(false)
                cancelReconnectLoop()
                AgentEventBus.setLiveAuthPrompt(null)
                if (!AgentEventBus.isAgentPaused.value) {
                    AgentEventBus.setAgentPhase(AgentPhase.LISTENING)
                }
            },
            onDisconnected = { reason, shouldReconnect ->
                if (shouldReconnect && !isServiceShuttingDown.get() && !AgentEventBus.isAgentPaused.value) {
                    scheduleReconnect(reason)
                }
            }
        )
        localLiveClient = client
        liveClient = client

        val router = AudioRouter(context = this, useCommunicationMode = true)
        localAudioRouter = router
        audioRouter = router
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_OVERLAY -> {
                val overlay = localOverlay
                if (overlay?.isControlPillVisible == true) {
                    overlay.hideControlPill()
                } else {
                    overlay?.showControlPill()
                }
                return START_STICKY
            }

            ACTION_UPDATE_INTERVAL -> {
                captureIntervalMs = intent.getLongExtra(
                    EXTRA_CAPTURE_INTERVAL_MS,
                    ScreenCaptureManager.MIN_FRAME_INTERVAL_MS
                ).coerceIn(ScreenCaptureManager.MIN_FRAME_INTERVAL_MS, 4000L)
                localCapture?.updateMinFrameInterval(captureIntervalMs)
                return START_STICKY
            }

            ACTION_RECONNECT -> {
                reconnectAttempts = 0
                triedSilentRefreshForCurrentFailure.set(false)
                AgentEventBus.setLiveAuthPrompt(null)
                cancelReconnectLoop()
                liveConnectJob?.cancel()
                liveConnectJob = serviceScope.launch {
                    connectWithFreshCredential()
                }
                return START_STICKY
            }

            ACTION_START, null -> {
                captureIntervalMs = intent?.getLongExtra(
                    EXTRA_CAPTURE_INTERVAL_MS,
                    ScreenCaptureManager.MIN_FRAME_INTERVAL_MS
                )?.coerceIn(ScreenCaptureManager.MIN_FRAME_INTERVAL_MS, 4000L)
                    ?: ScreenCaptureManager.MIN_FRAME_INTERVAL_MS
                localCapture?.updateMinFrameInterval(captureIntervalMs)
                val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    ?: Activity.RESULT_CANCELED
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent?.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val hasProjectionGrant = resultCode == Activity.RESULT_OK && resultData != null
                val hasMicGrant = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED

                localDispatcher?.resetCancellation()
                promoteToForeground(hasProjectionGrant, hasMicGrant)
                AgentEventBus.setLiveServiceRunning(true)
                localAudioRouter?.start()

                if (hasProjectionGrant && resultData != null) {
                    localCapture?.start(resultCode, resultData)
                    startForwardingFrames()
                }

                if (hasMicGrant) {
                    startMicrophoneMetering()
                }

                if (intent?.getBooleanExtra(EXTRA_SHOW_OVERLAY, true) == true) {
                    localOverlay?.showControlPill()
                }

                isServiceShuttingDown.set(false)
                reconnectAttempts = 0
                cancelReconnectLoop()
                liveConnectJob?.cancel()
                if (authManager.isSignedIn) {
                    triedSilentRefreshForCurrentFailure.set(false)
                    liveConnectJob = serviceScope.launch {
                        connectWithFreshCredential()
                    }
                } else {
                    AgentEventBus.logEvent(
                        category = TelemetryCategory.AI,
                        title = "Sign-In Required",
                        detail = "Sign in with Google before starting Gemini Live.",
                        isError = true
                    )
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    private suspend fun connectWithFreshCredential() {
        val currentCred = authManager.resolveAuthCredential()
        val session = authManager.session.value
        val needsOAuthRefresh = currentCred !is GeminiAuthCredential.ApiKey &&
            (currentCred is GeminiAuthCredential.None || session?.isAccessTokenExpired == true)

        if (needsOAuthRefresh && authManager.isSignedIn) {
            when (val refresh = authManager.refreshAccessTokenSilently(this)) {
                is TokenRefreshResult.Refreshed -> {
                    AgentEventBus.setLiveAuthPrompt(null)
                    localLiveClient?.connect()
                }

                is TokenRefreshResult.ResolutionRequired -> {
                    AgentEventBus.setLiveAuthPrompt(
                        LiveAuthPrompt(
                            httpCode = 401,
                            message = "Your Google OAuth session needs authorization. Tap Retry / Re-authorize with Google, or paste a Gemini API key."
                        )
                    )
                }

                is TokenRefreshResult.Failed -> {
                    AgentEventBus.setLiveAuthPrompt(
                        LiveAuthPrompt(
                            httpCode = 401,
                            message = "${refresh.message} You can retry authorization or paste a Gemini API key."
                        )
                    )
                }
            }
        } else {
            localLiveClient?.connect()
        }
    }

    private fun handleLiveAuthError(httpCode: Int, message: String) {
        val usingOAuth = authManager.resolveAuthCredential() is GeminiAuthCredential.OAuthBearer
        if (httpCode == 401 && usingOAuth && triedSilentRefreshForCurrentFailure.compareAndSet(false, true)) {
            serviceScope.launch {
                when (val refreshed = authManager.refreshAccessTokenSilently(this@LiveAgentService, forceClearToken = true)) {
                    is TokenRefreshResult.Refreshed -> {
                        AgentEventBus.logEvent(
                            category = TelemetryCategory.AI,
                            title = "OAuth Token Refreshed",
                            detail = "Retrying Gemini Live connection silently"
                        )
                        AgentEventBus.setLiveAuthPrompt(null)
                        localLiveClient?.connect()
                    }

                    is TokenRefreshResult.ResolutionRequired,
                    is TokenRefreshResult.Failed -> {
                        AgentEventBus.setLiveAuthPrompt(LiveAuthPrompt(httpCode, message))
                    }
                }
            }
        } else {
            AgentEventBus.setLiveAuthPrompt(LiveAuthPrompt(httpCode, message))
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (reconnectJob?.isActive == true || isServiceShuttingDown.get()) return
        val attempt = ++reconnectAttempts
        if (attempt > MAX_RECONNECT_ATTEMPTS) {
            AgentEventBus.logEvent(
                category = TelemetryCategory.AI,
                title = "Reconnect Stopped",
                detail = "Max retries reached after: $reason",
                isError = true
            )
            AgentEventBus.setAgentPhase(AgentPhase.ERROR)
            return
        }
        val backoffMs = (INITIAL_RECONNECT_DELAY_MS shl (attempt - 1).coerceAtMost(4))
            .coerceAtMost(MAX_RECONNECT_DELAY_MS)
        AgentEventBus.logEvent(
            category = TelemetryCategory.AI,
            title = "Reconnecting ($attempt/$MAX_RECONNECT_ATTEMPTS)",
            detail = "Retrying in ${backoffMs / 1000.0}s ($reason)"
        )
        reconnectJob = serviceScope.launch {
            delay(backoffMs)
            if (!isServiceShuttingDown.get() && !AgentEventBus.isAgentPaused.value && authManager.isSignedIn) {
                localLiveClient?.connect()
            }
        }
    }

    private fun cancelReconnectLoop() {
        reconnectJob?.cancel()
        reconnectJob = null
    }

    private fun startForwardingFrames() {
        frameForwardJob?.cancel()
        val capture = localCapture ?: return
        frameForwardJob = serviceScope.launch {
            capture.frames.collect { frame ->
                if (!AgentEventBus.isAgentPaused.value) {
                    localLiveClient?.sendVideoFrameJpeg(frame.jpegBytes)
                }
            }
        }
    }

    private fun promoteToForeground(hasProjection: Boolean, hasMic: Boolean) {
        val notification = buildNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = 0
            if (hasProjection && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            if (hasMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            type
        } else {
            0
        }

        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            AgentEventBus.logEvent(
                category = TelemetryCategory.SYSTEM,
                title = "LiveAgentService Started",
                detail = "Foreground active (projection=$hasProjection, mic=$hasMic)"
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "Foreground service type denied by OS", e)
            AgentEventBus.logEvent(
                category = TelemetryCategory.SYSTEM,
                title = "Foreground Restriction",
                detail = e.localizedMessage ?: "Permission required for requested foreground type",
                isError = true
            )
            stopSelf()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicrophoneMetering() {
        if (isAudioRunning.get()) return
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return

        try {
            val recordBufferSize = maxOf(minBuf * 4, SAMPLE_RATE * 2 / 2) // ~500ms ring buffer
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                recordBufferSize
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return
            }
            // Attach hardware Acoustic Echo Canceler & Noise Suppressor when available so
            // speaker playback never feeds back into the mic or cuts off VoxPilot's voice.
            runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply {
                        enabled = true
                    }
                }
            }
            runCatching {
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply {
                        enabled = true
                    }
                }
            }
            audioRecord = recorder
            recorder.startRecording()
            isAudioRunning.set(true)
            AgentEventBus.setMicrophoneStreaming(true)
            AgentEventBus.logEvent(
                category = TelemetryCategory.VOICE,
                title = "Microphone Stream Live",
                detail = "16kHz PCM VOICE_COMMUNICATION (AEC=${echoCanceler?.enabled == true})"
            )

            audioForwardJob?.cancel()
            audioForwardJob = serviceScope.launch {
                for (chunk in micAudioChannel) {
                    if (!AgentEventBus.isAgentPaused.value) {
                        localLiveClient?.sendAudioPcm16k(chunk)
                    }
                }
            }

            audioThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val readShorts = (minBuf / 2).coerceIn(800, 1600)
                val pcm = ShortArray(readShorts)
                var lastLevelEmitMs = 0L
                var lastEmittedLevel = -1f
                var loudStreak = 0
                var lastBargeInMs = 0L
                while (isAudioRunning.get()) {
                    val read = recorder.read(pcm, 0, pcm.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val norm = pcm[i] / 32768.0
                            sumSq += norm * norm
                        }
                        val rms = sqrt(sumSq / read).toFloat()
                        val scaled = (rms * 5.2f).coerceIn(0f, 1f)
                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (nowElapsed - lastLevelEmitMs >= 70L && abs(scaled - lastEmittedLevel) >= 0.02f) {
                            lastLevelEmitMs = nowElapsed
                            lastEmittedLevel = scaled
                            AgentEventBus.updateMicLevel(scaled)
                        }

                        // Debounced local barge-in: require sustained loud user speech and cooldown
                        // so speaker echo or brief clicks never chop up VoxPilot's own playback.
                        val live = localLiveClient
                        if (live != null && live.isPlayingAudio.value && scaled > BARGE_IN_MIC_THRESHOLD) {
                            loudStreak++
                            if (loudStreak >= BARGE_IN_REQUIRED_CONSECUTIVE &&
                                nowElapsed - lastBargeInMs >= BARGE_IN_COOLDOWN_MS
                            ) {
                                loudStreak = 0
                                lastBargeInMs = nowElapsed
                                live.interruptPlayback()
                            }
                        } else {
                            loudStreak = 0
                        }

                        if (!AgentEventBus.isAgentPaused.value && live != null) {
                            val chunk = ByteArray(read * 2)
                            var offset = 0
                            for (i in 0 until read) {
                                val sample = pcm[i].toInt()
                                chunk[offset++] = (sample and 0xFF).toByte()
                                chunk[offset++] = ((sample ushr 8) and 0xFF).toByte()
                            }
                            micAudioChannel.trySend(chunk)
                        }
                    }
                }
            }, "VoxPilotMicThread").apply { start() }
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord failed", e)
            AgentEventBus.setMicrophoneStreaming(false)
            AgentEventBus.logEvent(
                category = TelemetryCategory.VOICE,
                title = "Microphone Error",
                detail = e.localizedMessage ?: "AudioRecord initialization failed",
                isError = true
            )
        }
    }

    private fun stopMicrophoneMetering() {
        isAudioRunning.set(false)
        audioForwardJob?.cancel()
        audioForwardJob = null
        audioThread?.interrupt()
        audioThread = null
        echoCanceler?.let { runCatching { it.release() } }
        echoCanceler = null
        noiseSuppressor?.let { runCatching { it.release() } }
        noiseSuppressor = null
        audioRecord?.let { rec ->
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        audioRecord = null
        AgentEventBus.setMicrophoneStreaming(false)
    }

    private fun releaseProjection() {
        localCapture?.stop()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            getString(R.string.notification_channel_id),
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            buildStopIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, getString(R.string.notification_channel_id))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text_listening))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.notification_action_stop),
                stopIntent
            )
            .build()
    }

    override fun onDestroy() {
        isServiceShuttingDown.set(true)
        cancelReconnectLoop()
        stopMicrophoneMetering()
        frameForwardJob?.cancel()
        audioForwardJob?.cancel()
        liveConnectJob?.cancel()
        micAudioChannel.close()
        localLiveClient?.release()
        localLiveClient = null
        liveClient = null
        localAudioRouter?.stop()
        localAudioRouter = null
        audioRouter = null
        localDispatcher = null
        toolDispatcher = null
        localOverlay?.release()
        localOverlay = null
        overlayController = null
        releaseProjection()
        localCapture = null
        screenCaptureManager = null
        serviceScope.cancel()
        AgentEventBus.setLiveServiceRunning(false)
        AgentEventBus.logEvent(
            category = TelemetryCategory.SYSTEM,
            title = "LiveAgentService Stopped",
            detail = "All capture handles released"
        )
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
