package com.example.core

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Surfaced when Gemini Live returns HTTP 401/403 or OAuth authorization needs user action.
 */
data class LiveAuthPrompt(
    val httpCode: Int,
    val message: String
)

/**
 * Process-wide reactive bridge connecting LiveAgentService, AgentAccessibilityService,
 * and the Compose UI layer without tight coupling.
 */
object AgentEventBus {
    private const val MAX_LOG_EVENTS = 180

    private val _isLiveServiceRunning = MutableStateFlow(false)
    val isLiveServiceRunning: StateFlow<Boolean> = _isLiveServiceRunning.asStateFlow()

    private val _isLiveConnected = MutableStateFlow(false)
    val isLiveConnected: StateFlow<Boolean> = _isLiveConnected.asStateFlow()

    private val _liveAuthPrompt = MutableStateFlow<LiveAuthPrompt?>(null)
    val liveAuthPrompt: StateFlow<LiveAuthPrompt?> = _liveAuthPrompt.asStateFlow()

    private val _liveInputTranscript = MutableStateFlow("")
    val liveInputTranscript: StateFlow<String> = _liveInputTranscript.asStateFlow()

    private val _liveOutputTranscript = MutableStateFlow("")
    val liveOutputTranscript: StateFlow<String> = _liveOutputTranscript.asStateFlow()

    private val _isProjectionActive = MutableStateFlow(false)
    val isProjectionActive: StateFlow<Boolean> = _isProjectionActive.asStateFlow()

    private val _isMicrophoneStreaming = MutableStateFlow(false)
    val isMicrophoneStreaming: StateFlow<Boolean> = _isMicrophoneStreaming.asStateFlow()

    private val _isOverlayVisible = MutableStateFlow(false)
    val isOverlayVisible: StateFlow<Boolean> = _isOverlayVisible.asStateFlow()

    private val _isAgentPaused = MutableStateFlow(false)
    val isAgentPaused: StateFlow<Boolean> = _isAgentPaused.asStateFlow()

    private val _isAccessibilityConnected = MutableStateFlow(false)
    val isAccessibilityConnected: StateFlow<Boolean> = _isAccessibilityConnected.asStateFlow()

    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel.asStateFlow()

    private val _agentPhase = MutableStateFlow(AgentPhase.STANDBY)
    val agentPhase: StateFlow<AgentPhase> = _agentPhase.asStateFlow()

    private val _latestFrame = MutableStateFlow<Bitmap?>(null)
    val latestFrame: StateFlow<Bitmap?> = _latestFrame.asStateFlow()

    private val _latestJpegFrame = MutableStateFlow<ByteArray?>(null)
    val latestJpegFrame: StateFlow<ByteArray?> = _latestJpegFrame.asStateFlow()

    private val _latestFrameWidth = MutableStateFlow(0)
    val latestFrameWidth: StateFlow<Int> = _latestFrameWidth.asStateFlow()

    private val _latestFrameHeight = MutableStateFlow(0)
    val latestFrameHeight: StateFlow<Int> = _latestFrameHeight.asStateFlow()

    private val _lastFrameTimestampMs = MutableStateFlow(0L)
    val lastFrameTimestampMs: StateFlow<Long> = _lastFrameTimestampMs.asStateFlow()

    private val _activePackageName = MutableStateFlow("")
    val activePackageName: StateFlow<String> = _activePackageName.asStateFlow()

    private val _uiNodes = MutableStateFlow<List<UiNodeSnapshot>>(emptyList())
    val uiNodes: StateFlow<List<UiNodeSnapshot>> = _uiNodes.asStateFlow()

    private val _telemetry = MutableStateFlow<List<TelemetryEvent>>(emptyList())
    val telemetry: StateFlow<List<TelemetryEvent>> = _telemetry.asStateFlow()

    fun setLiveServiceRunning(running: Boolean) {
        _isLiveServiceRunning.value = running
        if (!running) {
            _isLiveConnected.value = false
            _liveInputTranscript.value = ""
            _liveOutputTranscript.value = ""
            _isProjectionActive.value = false
            _isMicrophoneStreaming.value = false
            _isOverlayVisible.value = false
            _isAgentPaused.value = false
            _micLevel.value = 0f
            if (_agentPhase.value == AgentPhase.LISTENING || _agentPhase.value == AgentPhase.ACTING) {
                _agentPhase.value = AgentPhase.STANDBY
            }
        }
    }

    fun setLiveConnected(connected: Boolean) {
        _isLiveConnected.value = connected
        if (connected) {
            _liveAuthPrompt.value = null
        }
    }

    fun setLiveAuthPrompt(prompt: LiveAuthPrompt?) {
        _liveAuthPrompt.value = prompt
    }

    fun setLiveInputTranscript(text: String) {
        _liveInputTranscript.value = text
    }

    fun setLiveOutputTranscript(text: String) {
        _liveOutputTranscript.value = text
    }

    fun setAgentPaused(paused: Boolean) {
        _isAgentPaused.value = paused
    }

    fun setProjectionActive(active: Boolean) {
        _isProjectionActive.value = active
    }

    fun setMicrophoneStreaming(streaming: Boolean) {
        _isMicrophoneStreaming.value = streaming
        if (!streaming) _micLevel.value = 0f
    }

    fun setOverlayVisible(visible: Boolean) {
        _isOverlayVisible.value = visible
    }

    fun setAccessibilityConnected(connected: Boolean) {
        _isAccessibilityConnected.value = connected
    }

    fun updateMicLevel(level: Float) {
        _micLevel.value = level.coerceIn(0f, 1f)
    }

    fun setAgentPhase(phase: AgentPhase) {
        _agentPhase.value = phase
    }

    fun updateScreenFrame(bitmap: Bitmap) {
        _latestFrame.value = bitmap
        _lastFrameTimestampMs.value = System.currentTimeMillis()
    }

    fun updateJpegFrame(jpegBytes: ByteArray, width: Int = 0, height: Int = 0) {
        _latestJpegFrame.value = jpegBytes
        if (width > 0 && height > 0) {
            _latestFrameWidth.value = width
            _latestFrameHeight.value = height
        }
    }

    fun updateUiSnapshot(packageName: String, nodes: List<UiNodeSnapshot>) {
        if (packageName.isNotBlank()) {
            _activePackageName.value = packageName
        }
        _uiNodes.value = nodes
    }

    fun logEvent(
        category: TelemetryCategory,
        title: String,
        detail: String,
        isError: Boolean = false
    ) {
        val event = TelemetryEvent(
            category = category,
            title = title,
            detail = detail,
            isError = isError
        )
        _telemetry.update { existing ->
            (listOf(event) + existing).take(MAX_LOG_EVENTS)
        }
    }

    fun clearTelemetry() {
        _telemetry.value = emptyList()
    }
}
