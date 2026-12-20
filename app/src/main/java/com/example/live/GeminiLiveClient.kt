package com.example.live

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Base64
import android.util.Log
import com.example.BuildConfig
import com.example.auth.GeminiAuthCredential
import com.example.core.AgentEventBus
import com.example.core.TelemetryCategory
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

/**
 * Callback bridge invoked when Gemini Live triggers autonomous Android control tool calls.
 */
interface LiveToolExecutor {
    suspend fun onOpenApp(name: String): ToolDispatchResult
    suspend fun onSwipeScreen(direction: String, distanceRatio: Float): ToolDispatchResult
    suspend fun onDragXy(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): ToolDispatchResult
    suspend fun onScrollScreen(direction: String): ToolDispatchResult
    suspend fun onTapOrSelect(nodeId: String?, x: Float?, y: Float?, longPress: Boolean): ToolDispatchResult
    suspend fun onTypeText(nodeId: String?, text: String, append: Boolean, submit: Boolean): ToolDispatchResult
    suspend fun onGlobalAction(action: String): ToolDispatchResult
    suspend fun onClipboard(action: String, text: String?): ToolDispatchResult
    suspend fun onHighlight(left: Int, top: Int, right: Int, bottom: Int, label: String): ToolDispatchResult
    suspend fun onWaitMs(durationMs: Long): ToolDispatchResult
}

sealed interface LiveConnectionState {
    data object Disconnected : LiveConnectionState
    data object Connecting : LiveConnectionState
    data object Connected : LiveConnectionState
    data class Error(val message: String) : LiveConnectionState
}

/**
 * Direct OkHttp WebSocket client for the Gemini Live API (v1beta BidiGenerateContent).
 *
 * - Authenticates via `Authorization: Bearer <accessToken>` header using the signed-in Google
 *   account's OAuth 2.0 access token, or `?key=<customApiKey>` when the user configures a
 *   direct BYOK Gemini API key fallback in encrypted storage.
 * - Never logs access tokens, ID tokens, API keys, or authenticated WebSocket URLs.
 * - Immediately sends the `setup` JSON handshake inside `onOpen`.
 * - Streams 16-bit PCM 16 kHz mic audio and 1 FPS JPEG screen frames as `realtimeInput`.
 * - Plays incoming 24 kHz PCM audio with jitter buffering, sample alignment, and instant barge-in.
 * - Dispatches `toolCall` requests via [LiveToolExecutor] and replies via `toolResponse`.
 */
class GeminiLiveClient(
    private val modelName: String = DEFAULT_MODEL_NAME,
    private val fallbackModelName: String = FALLBACK_MODEL_NAME,
    private val toolExecutor: LiveToolExecutor,
    private val authProvider: () -> GeminiAuthCredential = { GeminiAuthCredential.None },
    private val onAuthError: (httpCode: Int, message: String) -> Unit = { _, _ -> },
    private val onVoiceStopRequested: () -> Unit = {},
    private val onConnected: () -> Unit = {},
    private val onDisconnected: (reason: String, shouldReconnect: Boolean) -> Unit = { _, _ -> }
) {
    companion object {
        private const val TAG = "GeminiLiveClient"
        private const val WS_BASE_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        const val DEFAULT_MODEL_NAME = "gemini-live-duplex-1"
        const val FALLBACK_MODEL_NAME = "gemini-live-1"
        private const val PLACEHOLDER_KEY = "GEMINI_API_KEY_DEFAULT_VALUE"

        const val INPUT_AUDIO_MIME = "audio/pcm;rate=16000"
        const val INPUT_VIDEO_MIME = "image/jpeg"
        const val OUTPUT_AUDIO_SAMPLE_RATE = 24_000

        private val VOICE_STOP_REGEX = Regex(
            pattern = "^\\s*(stop|cancel|abort|halt|pause|stop now|cancel that|stop agent)\\b[.!?\\s]*$",
            option = RegexOption.IGNORE_CASE
        )

        private const val SYSTEM_INSTRUCTION =
            "You are VoxPilot, an autonomous Android screen-control agent with full UI control across the device. " +
                "When given any user command, execute the complete multi-step sequence autonomously until finished: " +
                "open apps with open_app, navigate with global_action, find targets using scroll_screen or swipe_screen, " +
                "tap or long-press with tap_or_select (preferring unique nodeId from the latest tree over raw x,y), " +
                "drag sliders or dismiss cards with drag_xy, copy/paste across apps with clipboard, type and submit with type_text, " +
                "and pause for loading with wait_ms. " +
                "Use highlight when pointing something out or before explaining a target on screen. " +
                "When the user asks to lock the phone, turn off the screen, or put the display to sleep, call global_action with action=\"LOCK_SCREEN\". " +
                "After every tool call you receive { ok, action, tree } with the refreshed compact UI tree—read it immediately to plan the next step without waiting. " +
                "If a tool call returns ok=false, read the error reason and tree to self-correct right away. " +
                "Keep spoken updates brief: 1 short sentence when starting, finishing, or genuinely stuck. " +
                "Stop immediately if the user interrupts or says stop or cancel."

        fun isApiKeyConfigured(rawKey: String = BuildConfig.GEMINI_API_KEY): Boolean {
            val key = rawKey.trim()
            return key.isNotEmpty() && key != PLACEHOLDER_KEY
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioPlayer = Pcm24kAudioPlayer()
    private val httpClient = OkHttpClient.Builder()
        .readTimeout(0L, TimeUnit.MILLISECONDS)
        .pingInterval(20L, TimeUnit.SECONDS)
        .build()

    private val _connectionState = MutableStateFlow<LiveConnectionState>(LiveConnectionState.Disconnected)
    val connectionState: StateFlow<LiveConnectionState> = _connectionState.asStateFlow()

    val isPlayingAudio: StateFlow<Boolean> = audioPlayer.isPlaying

    private val _lastInputTranscript = MutableStateFlow("")
    val lastInputTranscript: StateFlow<String> = _lastInputTranscript.asStateFlow()

    private val _lastOutputTranscript = MutableStateFlow("")
    val lastOutputTranscript: StateFlow<String> = _lastOutputTranscript.asStateFlow()

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var isSetupComplete = false
    @Volatile
    private var isManualDisconnect = false
    @Volatile
    private var activeModel = modelName
    @Volatile
    private var triedFallbackModel = false
    private val connectionGeneration = AtomicInteger(0)

    private var activeToolJob: Job? = null
    private val cancelledToolIds = mutableSetOf<String>()

    /**
     * Opens a direct WebSocket session to Gemini Live API v1beta using either the signed-in
     * user's Google OAuth 2.0 Bearer token header or their optional encrypted BYOK API key.
     */
    fun connect(useFallbackModel: Boolean = false): Boolean {
        val credential = authProvider()
        if (credential is GeminiAuthCredential.None) {
            val msg = "Google OAuth authorization or a Gemini API key is required to connect."
            _connectionState.value = LiveConnectionState.Error(msg)
            AgentEventBus.setLiveConnected(false)
            AgentEventBus.logEvent(
                category = TelemetryCategory.AI,
                title = "Authorization Required",
                detail = msg,
                isError = true
            )
            onAuthError(401, msg)
            onDisconnected(msg, false)
            return false
        }

        if (webSocket != null && isSetupComplete) {
            return true
        }

        closeSocketInternal(reason = "Reconnecting")
        isManualDisconnect = false
        isSetupComplete = false
        if (useFallbackModel) {
            activeModel = fallbackModelName
            triedFallbackModel = true
        } else {
            activeModel = modelName
            triedFallbackModel = false
        }

        val myGen = connectionGeneration.incrementAndGet()
        _connectionState.value = LiveConnectionState.Connecting
        audioPlayer.start()

        val requestBuilder = when (credential) {
            is GeminiAuthCredential.OAuthBearer -> Request.Builder()
                .url(WS_BASE_URL)
                .addHeader("Authorization", "Bearer ${credential.accessToken}")

            is GeminiAuthCredential.ApiKey -> Request.Builder()
                .url("$WS_BASE_URL?key=${credential.apiKey}")

            GeminiAuthCredential.None -> return false
        }
        val authMode = when (credential) {
            is GeminiAuthCredential.OAuthBearer -> "OAuth Bearer"
            is GeminiAuthCredential.ApiKey -> "Custom API Key"
            GeminiAuthCredential.None -> "None"
        }

        AgentEventBus.logEvent(
            category = TelemetryCategory.AI,
            title = "Connecting Live Socket",
            detail = "v1beta BidiGenerateContent · $authMode · model=$activeModel"
        )

        webSocket = httpClient.newWebSocket(requestBuilder.build(), createSocketListener(myGen, activeModel))
        return true
    }

    private fun createSocketListener(myGen: Int, targetModel: String): WebSocketListener =
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (myGen != connectionGeneration.get()) {
                    webSocket.close(1000, "Stale connection")
                    return
                }
                val handshakeJson = buildSetupHandshakeJson(targetModel)
                val sent = webSocket.send(handshakeJson)
                if (!sent) {
                    Log.e(TAG, "Failed sending initial setup handshake for model=$targetModel")
                    handleSocketTerminated(
                        myGen = myGen,
                        reason = "Failed sending setup handshake.",
                        isFatal = false
                    )
                } else {
                    Log.d(TAG, "WebSocket opened; setup handshake sent for model=$targetModel")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (myGen != connectionGeneration.get()) return
                handleServerMessage(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (myGen != connectionGeneration.get()) return
                handleServerMessage(webSocket, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (myGen != connectionGeneration.get()) return
                val cleanReason = reason.ifBlank { "Socket closed (code=$code)" }
                if (!isSetupComplete && !triedFallbackModel && !isManualDisconnect && !isAuthError(code, cleanReason)) {
                    Log.w(TAG, "Primary model ($targetModel) closed before setupComplete ($code); trying $fallbackModelName")
                    scope.launch { connect(useFallbackModel = true) }
                    return
                }
                handleSocketTerminated(
                    myGen = myGen,
                    reason = cleanReason,
                    isFatal = isAuthError(code, cleanReason)
                )
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (myGen != connectionGeneration.get()) return
                val httpCode = response?.code ?: 0
                val safeMsg = sanitizeError(t.localizedMessage ?: response?.message ?: "WebSocket connection failed")
                Log.e(TAG, "WebSocket failure (http=$httpCode): $safeMsg")

                if (!isSetupComplete && !triedFallbackModel && !isManualDisconnect && httpCode !in listOf(401, 403)) {
                    Log.w(TAG, "Primary model ($targetModel) failed before setupComplete; trying $fallbackModelName")
                    scope.launch { connect(useFallbackModel = true) }
                    return
                }
                val isHttpAuth = httpCode == 401 || httpCode == 403
                val isFatal = isHttpAuth || isAuthError(httpCode, safeMsg)
                val userMessage = when (httpCode) {
                    401 -> "Your Google OAuth session expired or was rejected. Retry / Re-authorize with Google, or paste a Gemini API key."
                    403 -> "This Google account does not have Generative Language API / billing access enabled. Re-authorize with another account or paste a Gemini API key."
                    else -> if (httpCode > 0) "HTTP $httpCode: $safeMsg" else safeMsg
                }
                if (isFatal) {
                    onAuthError(httpCode, userMessage)
                }
                handleSocketTerminated(
                    myGen = myGen,
                    reason = userMessage,
                    isFatal = isFatal
                )
            }
        }

    private fun handleSocketTerminated(myGen: Int, reason: String, isFatal: Boolean) {
        if (myGen != connectionGeneration.get()) return
        isSetupComplete = false
        webSocket = null
        cancelPendingActions()
        audioPlayer.stop()
        AgentEventBus.setLiveConnected(false)

        if (isManualDisconnect) {
            _connectionState.value = LiveConnectionState.Disconnected
            return
        }

        _connectionState.value = LiveConnectionState.Error(reason)
        AgentEventBus.logEvent(
            category = TelemetryCategory.AI,
            title = if (isFatal) "Live Auth Error" else "Live Socket Closed",
            detail = reason,
            isError = true
        )
        onDisconnected(reason, !isFatal)
    }

    private fun handleServerMessage(socket: WebSocket, rawJson: String) {
        val root = try {
            JSONObject(rawJson)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring malformed server JSON frame")
            return
        }

        if (root.has("setupComplete")) {
            isSetupComplete = true
            _connectionState.value = LiveConnectionState.Connected
            AgentEventBus.setLiveConnected(true)
            AgentEventBus.logEvent(
                category = TelemetryCategory.AI,
                title = "Gemini Live Connected",
                detail = "Direct v1beta session active · model=$activeModel"
            )
            onConnected()
            return
        }

        if (root.has("serverContent")) {
            root.optJSONObject("serverContent")?.let { handleServerContent(it) }
        }

        if (root.has("toolCall")) {
            val callsArray = root.optJSONObject("toolCall")?.optJSONArray("functionCalls")
            if (callsArray != null && callsArray.length() > 0) {
                val parsedCalls = parseFunctionCalls(callsArray)
                if (parsedCalls.isNotEmpty()) {
                    activeToolJob?.cancel()
                    activeToolJob = scope.launch {
                        handleToolCalls(socket, parsedCalls)
                    }
                }
            }
        }

        if (root.has("toolCallCancellation")) {
            val ids = root.optJSONObject("toolCallCancellation")?.optJSONArray("ids")
            if (ids != null && ids.length() > 0) {
                val cancelled = mutableListOf<String>()
                for (i in 0 until ids.length()) {
                    val id = ids.optString(i)
                    if (id.isNotBlank()) cancelled.add(id)
                }
                if (cancelled.isNotEmpty()) {
                    synchronized(cancelledToolIds) {
                        cancelledToolIds.addAll(cancelled)
                    }
                    AgentEventBus.logEvent(
                        category = TelemetryCategory.AI,
                        title = "Tool Call Cancelled",
                        detail = "Cancelled ids=${cancelled.joinToString()}"
                    )
                }
            }
        }

        if (root.has("error")) {
            val errObj = root.optJSONObject("error")
            val errMsg = sanitizeError(errObj?.optString("message").orEmpty().ifBlank { "Live API error" })
            val errCode = errObj?.optInt("code", 0) ?: 0
            Log.e(TAG, "Server error frame ($errCode): $errMsg")
            _connectionState.value = LiveConnectionState.Error(errMsg)
            AgentEventBus.logEvent(
                category = TelemetryCategory.AI,
                title = "Live Server Error",
                detail = errMsg,
                isError = true
            )
        }
    }

    private fun handleServerContent(contentObj: JSONObject) {
        if (contentObj.optBoolean("interrupted", false)) {
            audioPlayer.flushAndInterrupt()
            AgentEventBus.logEvent(
                category = TelemetryCategory.VOICE,
                title = "Barge-In Triggered",
                detail = "Server interrupted playback immediately"
            )
        }

        val inputText = contentObj.optJSONObject("inputTranscription")?.optString("text")?.trim().orEmpty()
        if (inputText.isNotEmpty()) {
            _lastInputTranscript.value = inputText
            AgentEventBus.setLiveInputTranscript(inputText)
            if (VOICE_STOP_REGEX.containsMatchIn(inputText)) {
                cancelPendingActions()
                onVoiceStopRequested()
                AgentEventBus.logEvent(
                    category = TelemetryCategory.VOICE,
                    title = "Voice Stop/Cancel",
                    detail = "Aborted active loop from transcript: \"$inputText\""
                )
            }
        }

        val outputText = contentObj.optJSONObject("outputTranscription")?.optString("text")?.trim().orEmpty()
        if (outputText.isNotEmpty()) {
            _lastOutputTranscript.value = outputText
            AgentEventBus.setLiveOutputTranscript(outputText)
        }

        val parts = contentObj.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val inlineData = part.optJSONObject("inlineData") ?: continue
            val mimeType = inlineData.optString("mimeType")
            val base64 = inlineData.optString("data")
            if (mimeType.startsWith("audio/pcm", ignoreCase = true) && base64.isNotEmpty()) {
                val pcmBytes = runCatching { Base64.decode(base64, Base64.DEFAULT) }.getOrNull()
                if (pcmBytes != null && pcmBytes.isNotEmpty()) {
                    audioPlayer.enqueue(pcmBytes)
                }
            }
        }
    }

    private data class ParsedToolCall(
        val id: String,
        val name: String,
        val args: JSONObject
    )

    private fun parseFunctionCalls(array: JSONArray): List<ParsedToolCall> {
        val result = mutableListOf<ParsedToolCall>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val name = obj.optString("name").trim()
            if (name.isEmpty()) continue
            result.add(
                ParsedToolCall(
                    id = obj.optString("id"),
                    name = name,
                    args = obj.optJSONObject("args") ?: JSONObject()
                )
            )
        }
        return result
    }

    private suspend fun handleToolCalls(socket: WebSocket, calls: List<ParsedToolCall>) {
        val responsesArray = JSONArray()
        for (call in calls) {
            val isCancelled = if (call.id.isNotBlank()) {
                synchronized(cancelledToolIds) { cancelledToolIds.remove(call.id) }
            } else {
                false
            }
            if (isCancelled) continue

            val result = executeSingleTool(call.name, call.args)
            val responsePayload = JSONObject().apply {
                put("ok", result.ok)
                put("action", result.action)
                if (!result.error.isNullOrBlank()) {
                    put("error", result.error)
                }
                if (result.clipboardText != null) {
                    put("clipboard", result.clipboardText)
                }
                val treeElement = runCatching { JSONArray(result.uiTreeJson) }.getOrNull()
                if (treeElement != null) {
                    put("tree", treeElement)
                } else {
                    put("tree", result.uiTreeJson)
                }
            }

            responsesArray.put(
                JSONObject().apply {
                    if (call.id.isNotBlank()) put("id", call.id)
                    put("name", call.name)
                    put("response", responsePayload)
                }
            )
        }

        if (responsesArray.length() > 0 && isSetupComplete && webSocket === socket) {
            val message = JSONObject().apply {
                put("toolResponse", JSONObject().apply {
                    put("functionResponses", responsesArray)
                })
            }
            val sent = socket.send(message.toString())
            if (!sent) {
                Log.w(TAG, "Failed sending toolResponse over WebSocket")
            }
        }
    }

    private suspend fun executeSingleTool(name: String, args: JSONObject): ToolDispatchResult = try {
        when (name) {
            "open_app" -> toolExecutor.onOpenApp(args.optString("name"))

            "swipe_screen" -> toolExecutor.onSwipeScreen(
                direction = args.optString("direction"),
                distanceRatio = args.optDoubleOrNull("distanceRatio")?.toFloat() ?: 0.65f
            )

            "drag_xy" -> toolExecutor.onDragXy(
                x1 = args.optDouble("x1", 0.0).toFloat(),
                y1 = args.optDouble("y1", 0.0).toFloat(),
                x2 = args.optDouble("x2", 0.0).toFloat(),
                y2 = args.optDouble("y2", 0.0).toFloat(),
                durationMs = args.optLongOrNull("durationMs") ?: 300L
            )

            "scroll_screen" -> toolExecutor.onScrollScreen(
                direction = args.optString("direction")
            )

            "tap_or_select" -> toolExecutor.onTapOrSelect(
                nodeId = args.optNullableString("nodeId"),
                x = args.optDoubleOrNull("x")?.toFloat(),
                y = args.optDoubleOrNull("y")?.toFloat(),
                longPress = args.optBoolean("longPress", false)
            )

            "type_text" -> toolExecutor.onTypeText(
                nodeId = args.optNullableString("nodeId"),
                text = args.optString("text"),
                append = args.optBoolean("append", false),
                submit = args.optBoolean("submit", false)
            )

            "global_action" -> toolExecutor.onGlobalAction(
                action = args.optString("action")
            )

            "clipboard" -> toolExecutor.onClipboard(
                action = args.optString("action"),
                text = args.optNullableString("text")
            )

            "highlight" -> toolExecutor.onHighlight(
                left = args.optInt("left", 0),
                top = args.optInt("top", 0),
                right = args.optInt("right", 0),
                bottom = args.optInt("bottom", 0),
                label = args.optString("label")
            )

            "wait_ms" -> toolExecutor.onWaitMs(
                durationMs = args.optLongOrNull("durationMs") ?: 500L
            )

            else -> ToolDispatchResult(
                ok = false,
                action = name,
                detail = "Unknown tool",
                error = "Unknown tool '$name'."
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ToolDispatchResult(
            ok = false,
            action = name,
            detail = e.localizedMessage ?: "Tool execution error",
            error = e.localizedMessage ?: "Tool execution error"
        )
    }

    fun sendAudioPcm16k(pcmBytes: ByteArray) {
        val socket = webSocket ?: return
        if (!isSetupComplete || pcmBytes.isEmpty()) return
        val base64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("mediaChunks", JSONArray().put(
                    JSONObject().apply {
                        put("mimeType", INPUT_AUDIO_MIME)
                        put("data", base64)
                    }
                ))
            })
        }
        socket.send(payload.toString())
    }

    fun sendVideoFrameJpeg(jpegBytes: ByteArray) {
        val socket = webSocket ?: return
        if (!isSetupComplete || jpegBytes.isEmpty()) return
        val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("mediaChunks", JSONArray().put(
                    JSONObject().apply {
                        put("mimeType", INPUT_VIDEO_MIME)
                        put("data", base64)
                    }
                ))
            })
        }
        socket.send(payload.toString())
    }

    fun sendText(text: String) {
        val socket = webSocket ?: return
        if (!isSetupComplete || text.isBlank()) return
        val payload = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(
                            JSONObject().put("text", text)
                        ))
                    }
                ))
                put("turnComplete", true)
            })
        }
        socket.send(payload.toString())
    }

    /**
     * Instantly cancels queued 24 kHz model audio playback when the user starts speaking (barge-in).
     */
    fun interruptPlayback() {
        audioPlayer.flushAndInterrupt()
    }

    /**
     * Immediately cancels any in-flight tool execution batch and flushes audio playback.
     */
    fun cancelPendingActions() {
        activeToolJob?.cancel()
        activeToolJob = null
        synchronized(cancelledToolIds) {
            cancelledToolIds.clear()
        }
        interruptPlayback()
    }

    fun disconnect() {
        isManualDisconnect = true
        connectionGeneration.incrementAndGet()
        isSetupComplete = false
        cancelPendingActions()
        closeSocketInternal(reason = "User stopped session")
        audioPlayer.stop()
        _connectionState.value = LiveConnectionState.Disconnected
        AgentEventBus.setLiveConnected(false)
        AgentEventBus.logEvent(
            category = TelemetryCategory.AI,
            title = "Gemini Live Disconnected",
            detail = "Session closed and audio buffers flushed"
        )
    }

    fun release() {
        disconnect()
        audioPlayer.release()
        scope.cancel()
        runCatching { httpClient.dispatcher.executorService.shutdown() }
    }

    private fun closeSocketInternal(reason: String) {
        val old = webSocket
        webSocket = null
        old?.let { runCatching { it.close(1000, reason) } }
    }

    private fun isAuthError(code: Int, reason: String): Boolean {
        val lower = reason.lowercase()
        return code == 401 ||
            code == 403 ||
            lower.contains("api key") ||
            lower.contains("api_key") ||
            lower.contains("invalid key") ||
            lower.contains("permission denied") ||
            lower.contains("unauthenticated")
    }

    private fun sanitizeError(raw: String): String {
        var clean = raw
        when (val cred = authProvider()) {
            is GeminiAuthCredential.OAuthBearer -> {
                if (cred.accessToken.isNotEmpty()) clean = clean.replace(cred.accessToken, "[REDACTED]")
            }

            is GeminiAuthCredential.ApiKey -> {
                if (cred.apiKey.isNotEmpty()) clean = clean.replace(cred.apiKey, "[REDACTED]")
            }

            GeminiAuthCredential.None -> Unit
        }
        val defaultKey = BuildConfig.GEMINI_API_KEY.trim()
        if (defaultKey.isNotEmpty()) clean = clean.replace(defaultKey, "[REDACTED]")
        return clean
    }

    private fun buildSetupHandshakeJson(targetModel: String): String {
        val normalizedModel = if (targetModel.startsWith("models/")) targetModel else "models/$targetModel"
        val setup = JSONObject().apply {
            put("model", normalizedModel)
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
            })
            put("inputAudioTranscription", JSONObject())
            put("outputAudioTranscription", JSONObject())
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(
                    JSONObject().put("text", SYSTEM_INSTRUCTION)
                ))
            })
            put("tools", JSONArray().put(
                JSONObject().put("functionDeclarations", buildFunctionDeclarationsJson())
            ))
        }
        return JSONObject().put("setup", setup).toString()
    }

    private fun buildFunctionDeclarationsJson(): JSONArray = JSONArray().apply {
        put(
            functionDecl(
                name = "open_app",
                description = "Launch an installed Android app by display name (e.g. 'WhatsApp', 'Settings', 'YouTube') or package name.",
                properties = JSONObject().apply {
                    put("name", schemaProp("STRING", "App display name or package name"))
                },
                required = listOf("name")
            )
        )
        put(
            functionDecl(
                name = "swipe_screen",
                description = "Swipe the screen in a cardinal direction computed dynamically from screen dimensions.",
                properties = JSONObject().apply {
                    put("direction", schemaProp("STRING", "One of: UP, DOWN, LEFT, RIGHT"))
                    put("distanceRatio", schemaProp("NUMBER", "Fraction of screen width/height to swipe (0.15 to 0.9, default 0.65)"))
                },
                required = listOf("direction")
            )
        )
        put(
            functionDecl(
                name = "drag_xy",
                description = "Drag, adjust a slider, or swipe precisely from (x1, y1) to (x2, y2) in screen pixels.",
                properties = JSONObject().apply {
                    put("x1", schemaProp("NUMBER", "Start X pixel coordinate"))
                    put("y1", schemaProp("NUMBER", "Start Y pixel coordinate"))
                    put("x2", schemaProp("NUMBER", "End X pixel coordinate"))
                    put("y2", schemaProp("NUMBER", "End Y pixel coordinate"))
                    put("durationMs", schemaProp("INTEGER", "Duration in milliseconds (default 300)"))
                },
                required = listOf("x1", "y1", "x2", "y2")
            )
        )
        put(
            functionDecl(
                name = "scroll_screen",
                description = "Scroll the active list/feed forward or backward using native accessibility scroll with swipe fallback.",
                properties = JSONObject().apply {
                    put("direction", schemaProp("STRING", "One of: DOWN, UP, FORWARD, BACKWARD, LEFT, RIGHT"))
                },
                required = listOf("direction")
            )
        )
        put(
            functionDecl(
                name = "tap_or_select",
                description = "Tap or long-press a UI element. Prefer unique nodeId from the latest tree; pass x and y pixels only as a fallback.",
                properties = JSONObject().apply {
                    put("nodeId", schemaProp("STRING", "Exact node id from the latest compact UI tree"))
                    put("x", schemaProp("NUMBER", "Fallback X screen pixel coordinate"))
                    put("y", schemaProp("NUMBER", "Fallback Y screen pixel coordinate"))
                    put("longPress", schemaProp("BOOLEAN", "True to long-press/hold (650ms) instead of normal click"))
                },
                required = emptyList()
            )
        )
        put(
            functionDecl(
                name = "type_text",
                description = "Focus an editable input field, set or append text, and optionally submit via IME Enter or a visible Send/Submit button.",
                properties = JSONObject().apply {
                    put("nodeId", schemaProp("STRING", "Optional target editable node id from tree"))
                    put("text", schemaProp("STRING", "Text to type or append"))
                    put("append", schemaProp("BOOLEAN", "True to append to existing text instead of replacing"))
                    put("submit", schemaProp("BOOLEAN", "True to press IME Enter or tap a visible Send/Submit button after typing"))
                },
                required = listOf("text")
            )
        )
        put(
            functionDecl(
                name = "global_action",
                description = "Trigger a system button or lock/turn off screen: BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, LOCK_SCREEN, or POWER_DIALOG.",
                properties = JSONObject().apply {
                    put("action", schemaProp("STRING", "One of: BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, LOCK_SCREEN, POWER_DIALOG"))
                },
                required = listOf("action")
            )
        )
        put(
            functionDecl(
                name = "clipboard",
                description = "Copy, read, or paste plain text via Android ClipboardManager across apps.",
                properties = JSONObject().apply {
                    put("action", schemaProp("STRING", "One of: COPY, PASTE, GET"))
                    put("text", schemaProp("STRING", "Text to copy when action is COPY"))
                },
                required = listOf("action")
            )
        )
        put(
            functionDecl(
                name = "highlight",
                description = "Draw a glowing rounded bounding box with a short label on screen for 3 seconds to point out an element.",
                properties = JSONObject().apply {
                    put("left", schemaProp("INTEGER", "Left pixel bound"))
                    put("top", schemaProp("INTEGER", "Top pixel bound"))
                    put("right", schemaProp("INTEGER", "Right pixel bound"))
                    put("bottom", schemaProp("INTEGER", "Bottom pixel bound"))
                    put("label", schemaProp("STRING", "Short pill label"))
                },
                required = listOf("left", "top", "right", "bottom", "label")
            )
        )
        put(
            functionDecl(
                name = "wait_ms",
                description = "Wait briefly (e.g. for app load, network request, or animation) and return the refreshed UI tree.",
                properties = JSONObject().apply {
                    put("durationMs", schemaProp("INTEGER", "Duration in milliseconds (50 to 10000)"))
                },
                required = listOf("durationMs")
            )
        )
    }

    private fun functionDecl(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String>
    ): JSONObject = JSONObject().apply {
        put("name", name)
        put("description", description)
        put("parameters", JSONObject().apply {
            put("type", "OBJECT")
            put("properties", properties)
            if (required.isNotEmpty()) {
                put("required", JSONArray(required))
            }
        })
    }

    private fun schemaProp(type: String, description: String): JSONObject = JSONObject().apply {
        put("type", type)
        put("description", description)
    }

    private fun JSONObject.optNullableString(key: String): String? =
        if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() } else null

    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (has(key) && !isNull(key)) optDouble(key).takeIf { !it.isNaN() } else null

    private fun JSONObject.optLongOrNull(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key) else null

    /**
     * Glitch-free streaming 16-bit PCM 24 kHz mono AudioTrack player.
     * - Large jitter buffer (~500ms) + short pre-buffer (~100ms) absorbs WebSocket network jitter.
     * - Preserves strict 2-byte PCM16 sample alignment across arbitrary chunk boundaries.
     * - Uses generation counter + sliced writes for safe, click-free barge-in interruption.
     */
    private class Pcm24kAudioPlayer {
        companion object {
            private const val BYTES_PER_SEC = OUTPUT_AUDIO_SAMPLE_RATE * 2 // 48,000 B/s
            private const val MIN_AUDIO_TRACK_BUFFER_BYTES = BYTES_PER_SEC / 2 // 500ms
            private const val PREBUFFER_BYTES = (BYTES_PER_SEC / 10) and -2 // 100ms (4800 B, even)
            private const val WRITE_SLICE_BYTES = (BYTES_PER_SEC / 20) and -2 // 50ms (2400 B, even)
            private const val IDLE_TIMEOUT_MS = 280L
        }

        private data class AudioPacket(val bytes: ByteArray, val generation: Int)

        private val queue = LinkedBlockingQueue<AudioPacket>()
        private val running = AtomicBoolean(false)
        private val generation = AtomicInteger(0)
        private val flushLock = Any()
        private val lifecycleLock = Any()
        private val _isPlaying = MutableStateFlow(false)
        val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

        @Volatile
        private var track: AudioTrack? = null
        private var worker: Thread? = null

        @Volatile
        private var pendingOddByte: Byte? = null
        private val carryLock = Any()

        fun start() {
            synchronized(lifecycleLock) {
                if (running.getAndSet(true)) return
                val minBuf = AudioTrack.getMinBufferSize(
                    OUTPUT_AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)
                val targetBuf = maxOf(minBuf * 4, MIN_AUDIO_TRACK_BUFFER_BYTES)

                val audioTrack = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(OUTPUT_AUDIO_SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(targetBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                track = audioTrack
                audioTrack.play()

                worker = Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                    var buffering = true
                    val prebuf = ArrayList<AudioPacket>(8)
                    var prebufBytes = 0

                    while (running.get()) {
                        try {
                            val packet = queue.poll(IDLE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            if (packet == null) {
                                if (prebuf.isNotEmpty()) {
                                    for (p in prebuf) {
                                        writePacket(p)
                                    }
                                    prebuf.clear()
                                    prebufBytes = 0
                                }
                                buffering = true
                                if (_isPlaying.value) {
                                    _isPlaying.value = false
                                }
                                continue
                            }

                            if (packet.generation != generation.get() || packet.bytes.isEmpty()) {
                                continue
                            }

                            if (buffering) {
                                prebuf.add(packet)
                                prebufBytes += packet.bytes.size
                                if (prebufBytes >= PREBUFFER_BYTES) {
                                    buffering = false
                                    _isPlaying.value = true
                                    for (p in prebuf) {
                                        if (p.generation == generation.get()) {
                                            writePacket(p)
                                        }
                                    }
                                    prebuf.clear()
                                    prebufBytes = 0
                                }
                            } else {
                                _isPlaying.value = true
                                writePacket(packet)
                            }
                        } catch (_: InterruptedException) {
                            break
                        } catch (e: Exception) {
                            Log.w(TAG, "AudioTrack write error", e)
                        }
                    }
                    _isPlaying.value = false
                }, "VoxPilotPcm24kPlayer").apply { start() }
            }
        }

        private fun writePacket(packet: AudioPacket) {
            val data = packet.bytes
            val activeGen = packet.generation
            var offset = 0
            while (running.get() && activeGen == generation.get() && offset < data.size) {
                val activeTrack = track ?: return
                if (activeTrack.state != AudioTrack.STATE_INITIALIZED) return
                val remaining = data.size - offset
                val toWrite = minOf(remaining, WRITE_SLICE_BYTES)
                val written = activeTrack.write(data, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                if (written < 0) {
                    Log.w(TAG, "AudioTrack.write returned error code=$written")
                    break
                }
                if (written == 0) {
                    break
                }
                offset += written
            }
        }

        fun enqueue(pcmChunk: ByteArray) {
            if (!running.get() || pcmChunk.isEmpty()) return
            val aligned: ByteArray = synchronized(carryLock) {
                val carry = pendingOddByte
                val combinedSize = pcmChunk.size + if (carry != null) 1 else 0
                val evenSize = combinedSize and -2
                if (evenSize == 0) {
                    pendingOddByte = carry ?: pcmChunk[0]
                    return
                }
                val out = ByteArray(evenSize)
                var dst = 0
                var src = 0
                if (carry != null) {
                    out[dst++] = carry
                    pendingOddByte = null
                }
                val copyCount = evenSize - dst
                System.arraycopy(pcmChunk, src, out, dst, copyCount)
                src += copyCount
                if (src < pcmChunk.size) {
                    pendingOddByte = pcmChunk[src]
                }
                out
            }
            queue.offer(AudioPacket(aligned, generation.get()))
        }

        fun flushAndInterrupt() {
            generation.incrementAndGet()
            queue.clear()
            synchronized(carryLock) {
                pendingOddByte = null
            }
            _isPlaying.value = false
            synchronized(flushLock) {
                val t = track ?: return
                if (t.state != AudioTrack.STATE_INITIALIZED) return
                runCatching {
                    t.pause()
                    t.flush()
                    if (running.get()) {
                        t.play()
                    }
                }
            }
        }

        fun stop() {
            synchronized(lifecycleLock) {
                running.set(false)
                generation.incrementAndGet()
                queue.clear()
                synchronized(carryLock) {
                    pendingOddByte = null
                }
                val oldWorker = worker
                worker = null
                oldWorker?.interrupt()
                synchronized(flushLock) {
                    val oldTrack = track
                    track = null
                    oldTrack?.let { t ->
                        runCatching {
                            if (t.state == AudioTrack.STATE_INITIALIZED) {
                                t.pause()
                                t.flush()
                                t.stop()
                            }
                            t.release()
                        }
                    }
                }
                oldWorker?.let { w ->
                    runCatching { w.join(250L) }
                }
                _isPlaying.value = false
            }
        }

        fun release() {
            stop()
        }
    }
}
