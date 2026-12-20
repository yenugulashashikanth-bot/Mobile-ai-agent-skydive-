package com.example.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.GeminiAgentPlanner
import com.example.auth.AuthSessionManager
import com.example.auth.AuthUserSession
import com.example.core.AgentEventBus
import com.example.core.LiveAuthPrompt
import com.example.core.AgentPhase
import com.example.core.AgentPreferences
import com.example.core.ConversationTurn
import com.example.core.PermissionHelper
import com.example.core.PermissionStatus
import com.example.core.PlannerUiState
import com.example.core.ScreenAction
import com.example.core.TelemetryCategory
import com.example.core.TelemetryEvent
import com.example.core.TurnRole
import com.example.data.PreferencesRepository
import com.example.service.AgentAccessibilityService
import com.example.service.LiveAgentService
import com.example.voice.VoiceIoController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AgentViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "AgentViewModel"
    }

    private val prefsRepo = PreferencesRepository(application)
    private val authManager = AuthSessionManager.getInstance(application)
    private val planner = GeminiAgentPlanner(authProvider = { authManager.resolveAuthCredential() })

    val authSession: StateFlow<AuthUserSession?> = authManager.session
    val hasCustomApiKey: StateFlow<Boolean> = authManager.hasCustomApiKey
    val liveAuthPrompt: StateFlow<LiveAuthPrompt?> = AgentEventBus.liveAuthPrompt

    private val _permissionStatus = MutableStateFlow(PermissionHelper.checkStatus(application))
    val permissionStatus: StateFlow<PermissionStatus> = _permissionStatus.asStateFlow()

    private val _plannerState = MutableStateFlow<PlannerUiState>(PlannerUiState.Idle)
    val plannerState: StateFlow<PlannerUiState> = _plannerState.asStateFlow()

    private val _pendingAction = MutableStateFlow<ScreenAction?>(null)
    val pendingAction: StateFlow<ScreenAction?> = _pendingAction.asStateFlow()

    private val _commandDraft = MutableStateFlow("")
    val commandDraft: StateFlow<String> = _commandDraft.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val _conversation = MutableStateFlow<List<ConversationTurn>>(emptyList())
    val conversation: StateFlow<List<ConversationTurn>> = _conversation.asStateFlow()

    val preferences: StateFlow<AgentPreferences> = prefsRepo.preferencesFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AgentPreferences()
    )

    val isLiveServiceRunning: StateFlow<Boolean> = AgentEventBus.isLiveServiceRunning
    val isLiveConnected: StateFlow<Boolean> = AgentEventBus.isLiveConnected
    val isAgentPaused: StateFlow<Boolean> = AgentEventBus.isAgentPaused
    val liveInputTranscript: StateFlow<String> = AgentEventBus.liveInputTranscript
    val liveOutputTranscript: StateFlow<String> = AgentEventBus.liveOutputTranscript
    val isProjectionActive: StateFlow<Boolean> = AgentEventBus.isProjectionActive
    val isOverlayVisible: StateFlow<Boolean> = AgentEventBus.isOverlayVisible
    val isAccessibilityConnected: StateFlow<Boolean> = AgentEventBus.isAccessibilityConnected
    val micLevel: StateFlow<Float> = AgentEventBus.micLevel
    val agentPhase: StateFlow<AgentPhase> = AgentEventBus.agentPhase
    val latestFrame: StateFlow<Bitmap?> = AgentEventBus.latestFrame
    val lastFrameTimestampMs: StateFlow<Long> = AgentEventBus.lastFrameTimestampMs
    val activePackageName: StateFlow<String> = AgentEventBus.activePackageName
    val uiNodeCount: StateFlow<Int> = MutableStateFlow(0).also { countFlow ->
        viewModelScope.launch {
            AgentEventBus.uiNodes.collect { countFlow.value = it.size }
        }
    }.asStateFlow()
    val telemetry: StateFlow<List<TelemetryEvent>> = AgentEventBus.telemetry

    private val voiceIo = VoiceIoController(
        context = application,
        onFinalTranscript = { spoken ->
            _partialTranscript.value = ""
            _commandDraft.value = spoken
            submitCommand(spoken)
        },
        onPartialTranscript = { partial ->
            _partialTranscript.value = partial
        },
        onSpeechError = { error ->
            _partialTranscript.value = ""
            _statusBanner.value = error
            if (!isLiveServiceRunning.value) {
                AgentEventBus.setAgentPhase(AgentPhase.STANDBY)
            }
        }
    )

    val isRecognizing: StateFlow<Boolean> = voiceIo.isRecognizing
    val isSpeaking: StateFlow<Boolean> = voiceIo.isSpeaking

    init {
        refreshPermissions()
        viewModelScope.launch {
            AgentEventBus.isProjectionActive.collect { refreshPermissions() }
        }
        viewModelScope.launch {
            AgentEventBus.isAccessibilityConnected.collect { refreshPermissions() }
        }
    }

    fun refreshPermissions() {
        _permissionStatus.value = PermissionHelper.checkStatus(getApplication())
    }

    fun updateCommandDraft(value: String) {
        _commandDraft.value = value
    }

    fun clearBanner() {
        _statusBanner.value = null
    }

    fun showBanner(message: String) {
        _statusBanner.value = message
    }

    fun onGoogleSignInSuccess(
        displayName: String,
        email: String,
        photoUrl: String?,
        accessToken: String?,
        tokenExpiryMs: Long,
        idToken: String
    ) {
        authManager.saveSession(
            displayName = displayName,
            email = email,
            photoUrl = photoUrl,
            accessToken = accessToken,
            tokenExpiryMs = tokenExpiryMs,
            idToken = idToken
        )
        AgentEventBus.setLiveAuthPrompt(
            if (accessToken.isNullOrBlank() && !hasCustomApiKey.value) {
                LiveAuthPrompt(
                    httpCode = 401,
                    message = "Google account signed in, but Gemini Live OAuth access was not granted yet. Retry authorization or paste a Gemini API key."
                )
            } else {
                null
            }
        )
        _statusBanner.value = null
    }

    fun onLocalContinue(displayName: String, customApiKey: String?) {
        authManager.saveLocalSession(
            displayName = displayName,
            customApiKey = customApiKey
        )
        val hasKey = authManager.hasCustomApiKey.value
        AgentEventBus.setLiveAuthPrompt(
            if (!hasKey) {
                LiveAuthPrompt(
                    httpCode = 0,
                    message = "Running with a local profile. Paste your own Gemini API key to connect to Gemini Live, or sign out to use Google Sign-In."
                )
            } else {
                null
            }
        )
        _statusBanner.value = if (hasKey) {
            getApplication<Application>().getString(com.example.R.string.api_key_saved_banner)
        } else {
            null
        }
    }

    fun onOAuthTokenRefreshed(accessToken: String, tokenExpiryMs: Long) {
        authManager.updateAccessToken(accessToken, tokenExpiryMs)
        AgentEventBus.setLiveAuthPrompt(null)
        _statusBanner.value = getApplication<Application>().getString(com.example.R.string.auth_recovery_reauthed)
        reconnectLiveIfRunning()
    }

    fun dismissAuthPrompt() {
        AgentEventBus.setLiveAuthPrompt(null)
    }

    fun reconnectLiveIfRunning() {
        if (!isLiveServiceRunning.value) return
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, LiveAgentService::class.java).apply {
            action = LiveAgentService.ACTION_RECONNECT
        }
        runCatching { ctx.startService(intent) }
    }

    fun signOut(context: Context) {
        viewModelScope.launch {
            LiveAgentService.liveClient?.disconnect()
            stopLiveSession()
            authManager.revokeAndClear(context)
            AgentEventBus.setLiveAuthPrompt(null)
            _conversation.value = emptyList()
            _pendingAction.value = null
            _partialTranscript.value = ""
            _commandDraft.value = ""
            _statusBanner.value = null
            AgentEventBus.setLiveInputTranscript("")
            AgentEventBus.setLiveOutputTranscript("")
        }
    }

    fun saveCustomApiKey(rawKey: String): Boolean {
        val saved = authManager.saveCustomApiKey(rawKey)
        if (saved) {
            AgentEventBus.setLiveAuthPrompt(null)
            _statusBanner.value = getApplication<Application>().getString(com.example.R.string.api_key_saved_banner)
            reconnectLiveIfRunning()
        }
        return saved
    }

    fun clearCustomApiKey() {
        authManager.clearCustomApiKey()
        _statusBanner.value = getApplication<Application>().getString(com.example.R.string.api_key_cleared_banner)
        reconnectLiveIfRunning()
    }

    fun startLiveSession(projectionResultCode: Int? = null, projectionData: Intent? = null) {
        if (!authManager.isSignedIn) {
            _statusBanner.value = "Sign in with Google before starting VoxPilot."
            return
        }
        voiceIo.stopListening()
        voiceIo.stopSpeaking()
        val ctx = getApplication<Application>()
        val prefs = preferences.value
        val startIntent = LiveAgentService.buildStartIntent(
            context = ctx,
            projectionResultCode = projectionResultCode,
            projectionData = projectionData,
            showOverlay = prefs.showFloatingOverlay,
            captureIntervalMs = prefs.captureIntervalMs
        )
        runCatching {
            ContextCompat.startForegroundService(ctx, startIntent)
            AgentEventBus.setAgentPhase(AgentPhase.LISTENING)
        }.onFailure { err ->
            Log.e(TAG, "Failed starting LiveAgentService", err)
            _statusBanner.value = err.localizedMessage ?: "Could not start live service."
            AgentEventBus.logEvent(
                TelemetryCategory.SYSTEM,
                "Service Start Failed",
                err.localizedMessage ?: "Unknown error",
                isError = true
            )
        }
        refreshPermissions()
    }

    fun stopLiveSession() {
        val ctx = getApplication<Application>()
        voiceIo.stopListening()
        voiceIo.stopSpeaking()
        runCatching {
            ctx.startService(LiveAgentService.buildStopIntent(ctx))
        }
        AgentEventBus.setAgentPhase(AgentPhase.STANDBY)
        refreshPermissions()
    }

    fun toggleOverlay() {
        val ctx = getApplication<Application>()
        if (!PermissionHelper.checkStatus(ctx).overlayGranted) {
            _statusBanner.value = "Grant overlay permission first to display the floating orb."
            return
        }
        val intent = if (isLiveServiceRunning.value) {
            LiveAgentService.buildToggleOverlayIntent(ctx)
        } else {
            LiveAgentService.buildStartIntent(
                context = ctx,
                showOverlay = true,
                captureIntervalMs = preferences.value.captureIntervalMs
            )
        }
        runCatching { ContextCompat.startForegroundService(ctx, intent) }
            .onFailure { _statusBanner.value = it.localizedMessage }
    }

    fun toggleVoiceInput() {
        if (voiceIo.isRecognizing.value) {
            voiceIo.stopListening()
            _partialTranscript.value = ""
            AgentEventBus.setAgentPhase(
                if (isLiveServiceRunning.value) AgentPhase.LISTENING else AgentPhase.STANDBY
            )
        } else {
            if (isLiveServiceRunning.value) {
                _statusBanner.value = "Live voice is already active — speak directly or pause the agent."
                return
            }
            if (!permissionStatus.value.microphoneGranted) {
                _statusBanner.value = "Microphone permission is required for voice commands."
                return
            }
            AgentEventBus.setAgentPhase(AgentPhase.LISTENING)
            voiceIo.startListening()
        }
    }

    fun captureFrameOnDemand() {
        viewModelScope.launch {
            val service = AgentAccessibilityService.currentInstance
            if (service == null) {
                _statusBanner.value = "Enable Accessibility or start MediaProjection to capture the screen."
                return@launch
            }
            service.refreshUiSnapshot()
            val bitmap = service.captureScreenBitmap()
            if (bitmap == null) {
                _statusBanner.value = "Screen capture requires MediaProjection or Android 11+ Accessibility."
            }
        }
    }

    fun lockScreenNow() {
        val service = AgentAccessibilityService.currentInstance
        if (service == null) {
            _statusBanner.value = "Enable Accessibility Service first to lock or turn off the screen."
            return
        }
        val ok = service.lockScreen()
        if (!ok) {
            _statusBanner.value = "Could not lock screen (requires Android 9+ with Accessibility enabled)."
        } else {
            appendTurn(TurnRole.SYSTEM, "Screen locked")
        }
    }

    fun sendSessionMessage(rawCommand: String = commandDraft.value) {
        val message = rawCommand.trim()
        if (message.isEmpty()) return
        val live = LiveAgentService.liveClient
        if (live != null && AgentEventBus.isLiveConnected.value) {
            _commandDraft.value = ""
            _partialTranscript.value = ""
            _statusBanner.value = null
            appendTurn(TurnRole.USER, message, "Live text turn")
            AgentEventBus.setLiveInputTranscript(message)
            AgentEventBus.logEvent(TelemetryCategory.VOICE, "Live Text Sent", message)
            viewModelScope.launch {
                val contextTree = if (preferences.value.includeUiNodes) {
                    AgentAccessibilityService.currentInstance?.dumpCompactTreeJson()
                } else {
                    null
                }
                val payload = if (!contextTree.isNullOrBlank() && contextTree != "[]") {
                    "$message\n\nUI_TREE=$contextTree"
                } else {
                    message
                }
                live.sendText(payload)
            }
        } else {
            submitCommand(message)
        }
    }

    fun submitCommand(rawCommand: String = commandDraft.value) {
        val command = rawCommand.trim()
        if (command.isEmpty()) return
        _commandDraft.value = ""
        _partialTranscript.value = ""
        _pendingAction.value = null
        _statusBanner.value = null

        appendTurn(TurnRole.USER, command)
        AgentEventBus.logEvent(TelemetryCategory.VOICE, "Command Received", command)

        viewModelScope.launch {
            AgentEventBus.setAgentPhase(AgentPhase.THINKING)
            _plannerState.value = PlannerUiState.Analyzing
            try {
                val accessibility = AgentAccessibilityService.currentInstance
                val currentFrame = AgentEventBus.latestFrame.value
                    ?: AgentEventBus.latestJpegFrame.value?.let { bytes ->
                        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                    }
                    ?: accessibility?.captureScreenBitmap()
                val prefs = preferences.value

                val compactTreeJson = if (prefs.includeUiNodes) {
                    accessibility?.refreshAndDumpCompactTreeJson()
                } else {
                    accessibility?.refreshUiSnapshot()
                    null
                }

                val plan = planner.planNextAction(
                    userCommand = command,
                    screenshot = currentFrame,
                    activePackage = AgentEventBus.activePackageName.value,
                    uiNodes = AgentEventBus.uiNodes.value,
                    includeNodes = prefs.includeUiNodes,
                    compactTreeJson = compactTreeJson,
                    onStreamChunk = { partial ->
                        _plannerState.value = PlannerUiState.Streaming(partial)
                    }
                )

                val actionSummary = plan.action?.let { act ->
                    val target = act.targetLabel.ifBlank { act.reason }.ifBlank { act.type.name }
                    "${act.type.name} · $target"
                }

                appendTurn(TurnRole.AGENT, plan.reply, actionSummary)
                AgentEventBus.logEvent(
                    category = TelemetryCategory.AI,
                    title = "Plan Ready",
                    detail = actionSummary ?: plan.reply
                )
                _plannerState.value = PlannerUiState.Ready(plan.reply, plan.action)

                if (prefs.speakReplies) {
                    voiceIo.speak(plan.reply)
                }

                val proposed = plan.action
                if (proposed != null && proposed.isExecutable) {
                    // Show Skydive-style point-and-explain bounding box highlight when overlay is active.
                    showActionHighlight(proposed)

                    if (AgentEventBus.isAgentPaused.value) {
                        _pendingAction.value = proposed
                        _statusBanner.value = "Agent is paused — tap Resume on the floating pill or Execute manually."
                        AgentEventBus.setAgentPhase(AgentPhase.STANDBY)
                    } else if (proposed.isPotentiallyDestructive && LiveAgentService.overlayController != null) {
                        val promptMsg = buildConfirmationMessage(proposed)
                        val approved = LiveAgentService.overlayController?.requestConfirmation(promptMsg) ?: false
                        if (approved && !AgentEventBus.isAgentPaused.value) {
                            executeAction(proposed)
                        } else {
                            AgentEventBus.logEvent(
                                category = TelemetryCategory.ACTION,
                                title = "Sensitive Action Skipped",
                                detail = "User cancelled confirmation overlay"
                            )
                            AgentEventBus.setAgentPhase(
                                if (isLiveServiceRunning.value) AgentPhase.LISTENING else AgentPhase.STANDBY
                            )
                        }
                    } else if (prefs.autoExecuteSafeActions && !proposed.isPotentiallyDestructive && accessibility != null) {
                        executeAction(proposed)
                    } else {
                        _pendingAction.value = proposed
                        AgentEventBus.setAgentPhase(
                            if (isLiveServiceRunning.value) AgentPhase.LISTENING else AgentPhase.STANDBY
                        )
                    }
                } else {
                    AgentEventBus.setAgentPhase(
                        if (isLiveServiceRunning.value) AgentPhase.LISTENING else AgentPhase.STANDBY
                    )
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Planner request timed out", e)
                val msg = "Planning timed out. Check connection and try again."
                _plannerState.value = PlannerUiState.Error(msg)
                _statusBanner.value = msg
                AgentEventBus.setAgentPhase(AgentPhase.ERROR)
                AgentEventBus.logEvent(TelemetryCategory.AI, "Planner Timeout", msg, isError = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Planner failed", e)
                val msg = e.localizedMessage ?: "Failed to analyze command."
                _plannerState.value = PlannerUiState.Error(msg)
                _statusBanner.value = msg
                AgentEventBus.setAgentPhase(AgentPhase.ERROR)
                AgentEventBus.logEvent(TelemetryCategory.AI, "Planner Error", msg, isError = true)
            }
        }
    }

    fun executePendingAction() {
        val action = _pendingAction.value ?: return
        _pendingAction.value = null
        executeAction(action)
    }

    fun dismissPendingAction() {
        _pendingAction.value = null
        LiveAgentService.overlayController?.clearHighlights()
    }

    private fun showActionHighlight(action: ScreenAction) {
        val controller = LiveAgentService.overlayController ?: return
        val matchingNode = if (action.nodeId.isNotBlank()) {
            AgentEventBus.uiNodes.value.firstOrNull { node ->
                node.viewId == action.nodeId || node.viewId.substringAfterLast('/') == action.nodeId
            }
        } else {
            null
        }
        val label = action.targetLabel.ifBlank { action.type.name }
        if (matchingNode != null) {
            controller.showHighlight(
                left = matchingNode.left,
                top = matchingNode.top,
                right = matchingNode.right,
                bottom = matchingNode.bottom,
                label = label
            )
        } else if (action.type == com.example.core.AgentActionType.TAP ||
            action.type == com.example.core.AgentActionType.SWIPE
        ) {
            val metrics = getApplication<Application>().resources.displayMetrics
            val cx = (action.x.coerceIn(0f, 1f) * metrics.widthPixels).toInt()
            val cy = (action.y.coerceIn(0f, 1f) * metrics.heightPixels).toInt()
            val half = (40 * metrics.density).toInt()
            controller.showHighlight(
                left = cx - half,
                top = cy - half,
                right = cx + half,
                bottom = cy + half,
                label = label
            )
        }
    }

    private fun buildConfirmationMessage(action: ScreenAction): String = when {
        action.type == com.example.core.AgentActionType.TYPE_TEXT ->
            "Type \"${action.text.take(60)}\"${if (action.submit) " and submit" else ""}?"
        action.reason.isNotBlank() ->
            "Allow ${action.type.name}: ${action.reason}?"
        else ->
            "Allow ${action.type.name} on ${action.targetLabel.ifBlank { "this screen item" }}?"
    }

    private fun executeAction(action: ScreenAction) {
        if (AgentEventBus.isAgentPaused.value) {
            _statusBanner.value = "Action blocked while agent is paused."
            return
        }
        viewModelScope.launch {
            val service = AgentAccessibilityService.currentInstance
            if (service == null) {
                val msg = "Enable VoxPilot Screen Control in Accessibility settings to execute actions."
                _statusBanner.value = msg
                AgentEventBus.logEvent(TelemetryCategory.ACTION, "Blocked", msg, isError = true)
                return@launch
            }
            AgentEventBus.setAgentPhase(AgentPhase.ACTING)
            val ok = service.executeAction(action)
            if (!ok) {
                _statusBanner.value = "Action ${action.type.name} could not be dispatched on the current screen."
            } else {
                appendTurn(TurnRole.SYSTEM, "Executed ${action.type.name} ${action.targetLabel}".trim())
            }
            AgentEventBus.setAgentPhase(
                if (isLiveServiceRunning.value) AgentPhase.LISTENING else AgentPhase.STANDBY
            )
        }
    }

    fun clearTelemetry() {
        AgentEventBus.clearTelemetry()
    }

    fun setSpeakReplies(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.setSpeakReplies(enabled) }
    }

    fun setAutoExecuteSafeActions(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.setAutoExecuteSafeActions(enabled) }
    }

    fun setShowFloatingOverlay(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.setShowFloatingOverlay(enabled) }
    }

    fun setIncludeUiNodes(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.setIncludeUiNodes(enabled) }
    }

    fun setCaptureIntervalMs(intervalMs: Long) {
        viewModelScope.launch {
            prefsRepo.setCaptureIntervalMs(intervalMs)
            if (isLiveServiceRunning.value) {
                val ctx = getApplication<Application>()
                val intent = Intent(ctx, LiveAgentService::class.java).apply {
                    action = LiveAgentService.ACTION_UPDATE_INTERVAL
                    putExtra(LiveAgentService.EXTRA_CAPTURE_INTERVAL_MS, intervalMs)
                }
                runCatching { ctx.startService(intent) }
            }
        }
    }

    private fun appendTurn(role: TurnRole, text: String, actionSummary: String? = null) {
        _conversation.update { existing ->
            (existing + ConversationTurn(role = role, text = text, actionSummary = actionSummary))
                .takeLast(40)
        }
    }

    override fun onCleared() {
        voiceIo.release()
        super.onCleared()
    }
}
