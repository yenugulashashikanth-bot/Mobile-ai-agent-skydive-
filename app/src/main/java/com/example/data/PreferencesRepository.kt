package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.AgentPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.agentPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "voxpilot_preferences"
)

class PreferencesRepository(private val context: Context) {
    private object Keys {
        val SPEAK_REPLIES = booleanPreferencesKey("speak_replies")
        val AUTO_EXECUTE_SAFE = booleanPreferencesKey("auto_execute_safe")
        val SHOW_FLOATING_OVERLAY = booleanPreferencesKey("show_floating_overlay")
        val INCLUDE_UI_NODES = booleanPreferencesKey("include_ui_nodes")
        val CAPTURE_INTERVAL_MS = longPreferencesKey("capture_interval_ms")
    }

    val preferencesFlow: Flow<AgentPreferences> = context.agentPreferencesDataStore.data.map { prefs ->
        AgentPreferences(
            speakReplies = prefs[Keys.SPEAK_REPLIES] ?: true,
            autoExecuteSafeActions = prefs[Keys.AUTO_EXECUTE_SAFE] ?: false,
            showFloatingOverlay = prefs[Keys.SHOW_FLOATING_OVERLAY] ?: true,
            includeUiNodes = prefs[Keys.INCLUDE_UI_NODES] ?: true,
            captureIntervalMs = prefs[Keys.CAPTURE_INTERVAL_MS] ?: 1500L
        )
    }

    suspend fun setSpeakReplies(enabled: Boolean) {
        context.agentPreferencesDataStore.edit { it[Keys.SPEAK_REPLIES] = enabled }
    }

    suspend fun setAutoExecuteSafeActions(enabled: Boolean) {
        context.agentPreferencesDataStore.edit { it[Keys.AUTO_EXECUTE_SAFE] = enabled }
    }

    suspend fun setShowFloatingOverlay(enabled: Boolean) {
        context.agentPreferencesDataStore.edit { it[Keys.SHOW_FLOATING_OVERLAY] = enabled }
    }

    suspend fun setIncludeUiNodes(enabled: Boolean) {
        context.agentPreferencesDataStore.edit { it[Keys.INCLUDE_UI_NODES] = enabled }
    }

    suspend fun setCaptureIntervalMs(intervalMs: Long) {
        context.agentPreferencesDataStore.edit {
            it[Keys.CAPTURE_INTERVAL_MS] = intervalMs.coerceIn(1_000L, 4_000L)
        }
    }
}
