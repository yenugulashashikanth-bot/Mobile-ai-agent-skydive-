package com.example.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.core.AgentEventBus
import com.example.core.TelemetryCategory
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages exclusive transient speech audio focus, MODE_IN_COMMUNICATION, loud built-in speaker
 * default, and automatic real-time switching to/from Bluetooth headsets during LiveAgentService.
 *
 * - Android 12+ (API 31+): uses [AudioManager.getAvailableCommunicationDevices],
 *   [AudioManager.setCommunicationDevice], and [AudioManager.OnCommunicationDeviceChangedListener].
 *   Prefers Bluetooth LE/SCO headsets; if none is connected or Bluetooth fails to activate within
 *   ~8 seconds, clears communication device and falls back cleanly to TYPE_BUILTIN_SPEAKER.
 * - Android 11 and below (API <= 30): falls back to SCO Bluetooth toggling and `isSpeakerphoneOn`.
 */
class AudioRouter(
    context: Context,
    private val useCommunicationMode: Boolean = true
) {
    companion object {
        private const val TAG = "AudioRouter"
        private const val BLUETOOTH_ROUTE_TIMEOUT_MS = 8_000L
    }

    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command -> mainHandler.post(command) }

    private var focusRequest: AudioFocusRequest? = null
    private var isStarted = false
    private var pendingBluetoothDeviceId: Int? = null
    private var btTimeoutRunnable: Runnable? = null

    private val _activeRouteLabel = MutableStateFlow("Default")
    val activeRouteLabel: StateFlow<String> = _activeRouteLabel.asStateFlow()

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (!isStarted) return
            applyOptimalRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (!isStarted) return
            applyOptimalRoute()
        }
    }

    private val commDeviceChangedListener: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        AudioManager.OnCommunicationDeviceChangedListener { activeDevice ->
            if (!isStarted || activeDevice == null) return@OnCommunicationDeviceChangedListener
            val label = describeDevice(activeDevice)
            if (pendingBluetoothDeviceId == activeDevice.id) {
                cancelBluetoothTimeout()
                pendingBluetoothDeviceId = null
            }
            if (_activeRouteLabel.value != label) {
                _activeRouteLabel.value = label
                AgentEventBus.logEvent(
                    category = TelemetryCategory.VOICE,
                    title = "Audio Route Confirmed",
                    detail = "Active output: $label"
                )
            }
        }
    } else {
        null
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> if (isStarted) applyOptimalRoute()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS -> Log.d(TAG, "Audio focus changed: $change")
            else -> Unit
        }
    }

    fun start() {
        if (isStarted) {
            applyOptimalRoute()
            return
        }
        isStarted = true
        requestTransientFocus()
        audioManager.mode = if (useCommunicationMode) {
            AudioManager.MODE_IN_COMMUNICATION
        } else {
            AudioManager.MODE_NORMAL
        }
        runCatching {
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        }.onFailure { err ->
            Log.w(TAG, "Failed registering AudioDeviceCallback", err)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = commDeviceChangedListener as? AudioManager.OnCommunicationDeviceChangedListener
            if (listener != null) {
                runCatching {
                    audioManager.addOnCommunicationDeviceChangedListener(mainExecutor, listener)
                }.onFailure { err ->
                    Log.w(TAG, "Failed registering communication device listener", err)
                }
            }
        }
        applyOptimalRoute()
    }

    /**
     * Re-evaluates available output devices and routes audio to Bluetooth if connected,
     * wired headset if plugged in, or the loud built-in speaker (never the quiet earpiece).
     */
    fun applyOptimalRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            routeApi31Plus()
        } else {
            routeLegacy()
        }
    }

    private fun routeApi31Plus() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val devices = runCatching { audioManager.availableCommunicationDevices }
            .getOrElse { err ->
                Log.w(TAG, "availableCommunicationDevices unavailable", err)
                emptyList()
            }

        val bluetoothDevice = devices.firstOrNull { device ->
            device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
        }
        val wiredDevice = devices.firstOrNull { device ->
            device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                device.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        val speakerDevice = devices.firstOrNull { device ->
            device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        }

        val currentActive = runCatching { audioManager.communicationDevice }.getOrNull()

        if (bluetoothDevice != null) {
            if (currentActive?.id == bluetoothDevice.id) {
                cancelBluetoothTimeout()
                pendingBluetoothDeviceId = null
                _activeRouteLabel.value = describeDevice(bluetoothDevice)
                return
            }
            val ok = runCatching { audioManager.setCommunicationDevice(bluetoothDevice) }
                .getOrDefault(false)
            if (ok) {
                scheduleBluetoothTimeout(bluetoothDevice.id, speakerDevice)
                val label = describeDevice(bluetoothDevice)
                if (_activeRouteLabel.value != label) {
                    _activeRouteLabel.value = label
                    AgentEventBus.logEvent(
                        category = TelemetryCategory.VOICE,
                        title = "Routing to Bluetooth",
                        detail = "Requested $label (8s fallback watchdog active)"
                    )
                }
                return
            }
            Log.w(TAG, "setCommunicationDevice failed for Bluetooth; falling back to speaker")
            runCatching { audioManager.clearCommunicationDevice() }
        }

        cancelBluetoothTimeout()
        pendingBluetoothDeviceId = null

        val fallback = wiredDevice ?: speakerDevice ?: return
        if (currentActive?.id == fallback.id) {
            _activeRouteLabel.value = describeDevice(fallback)
            return
        }
        val ok = runCatching { audioManager.setCommunicationDevice(fallback) }.getOrDefault(false)
        val label = describeDevice(fallback)
        if (ok && _activeRouteLabel.value != label) {
            _activeRouteLabel.value = label
            AgentEventBus.logEvent(
                category = TelemetryCategory.VOICE,
                title = "Audio Route Changed",
                detail = "Active output: $label"
            )
        }
    }

    private fun scheduleBluetoothTimeout(btDeviceId: Int, speakerFallback: AudioDeviceInfo?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        cancelBluetoothTimeout()
        pendingBluetoothDeviceId = btDeviceId
        val runnable = Runnable {
            if (!isStarted || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return@Runnable
            val active = runCatching { audioManager.communicationDevice }.getOrNull()
            if (active?.id != btDeviceId) {
                Log.w(TAG, "Bluetooth did not activate within ${BLUETOOTH_ROUTE_TIMEOUT_MS}ms; falling back to speaker")
                pendingBluetoothDeviceId = null
                runCatching { audioManager.clearCommunicationDevice() }
                speakerFallback?.let { speaker ->
                    runCatching { audioManager.setCommunicationDevice(speaker) }
                }
                _activeRouteLabel.value = "Phone Speaker"
                AgentEventBus.logEvent(
                    category = TelemetryCategory.VOICE,
                    title = "Bluetooth Fallback",
                    detail = "Routed to Phone Speaker after 8s timeout"
                )
            }
        }
        btTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, BLUETOOTH_ROUTE_TIMEOUT_MS)
    }

    private fun cancelBluetoothTimeout() {
        btTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        btTimeoutRunnable = null
    }

    @Suppress("DEPRECATION")
    private fun routeLegacy() {
        val outputs = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        }.getOrDefault(emptyArray())

        val hasBtSco = outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val hasWired = outputs.any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        }

        val newLabel = when {
            hasBtSco -> {
                if (_activeRouteLabel.value != "Bluetooth SCO") {
                    runCatching {
                        audioManager.isSpeakerphoneOn = false
                        audioManager.startBluetoothSco()
                        audioManager.isBluetoothScoOn = true
                    }.onFailure { Log.w(TAG, "startBluetoothSco failed", it) }
                }
                "Bluetooth SCO"
            }

            hasWired -> {
                if (_activeRouteLabel.value != "Wired Headset") {
                    runCatching {
                        audioManager.stopBluetoothSco()
                        audioManager.isBluetoothScoOn = false
                        audioManager.isSpeakerphoneOn = false
                    }
                }
                "Wired Headset"
            }

            else -> {
                if (_activeRouteLabel.value != "Phone Speaker" || !audioManager.isSpeakerphoneOn) {
                    runCatching {
                        audioManager.stopBluetoothSco()
                        audioManager.isBluetoothScoOn = false
                        audioManager.isSpeakerphoneOn = true
                    }
                }
                "Phone Speaker"
            }
        }

        if (_activeRouteLabel.value != newLabel) {
            _activeRouteLabel.value = newLabel
            AgentEventBus.logEvent(
                category = TelemetryCategory.VOICE,
                title = "Audio Route Changed",
                detail = "Active output: $newLabel"
            )
        }
    }

    private fun requestTransientFocus() {
        val usage = if (useCommunicationMode) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }
        val attributes = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
            .build()

        focusRequest = request
        val result = runCatching { audioManager.requestAudioFocus(request) }.getOrDefault(
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        )
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w(TAG, "Audio focus not granted immediately (code=$result)")
        }
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false
        cancelBluetoothTimeout()
        pendingBluetoothDeviceId = null

        runCatching { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = commDeviceChangedListener as? AudioManager.OnCommunicationDeviceChangedListener
            if (listener != null) {
                runCatching {
                    audioManager.removeOnCommunicationDeviceChangedListener(listener)
                }
            }
            runCatching { audioManager.clearCommunicationDevice() }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
                audioManager.isSpeakerphoneOn = false
            }
        }

        runCatching { audioManager.mode = AudioManager.MODE_NORMAL }

        focusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
        focusRequest = null
        _activeRouteLabel.value = "Default"
    }

    private fun describeDevice(device: AudioDeviceInfo): String = when (device.type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE Headset"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE Speaker"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Headset"
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headset"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone Speaker"
        else -> device.productName?.toString().orEmpty().ifBlank { "Speaker" }
    }
}
