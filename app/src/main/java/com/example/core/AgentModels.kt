package com.example.core

import java.util.UUID

enum class AgentPhase {
    STANDBY,
    LISTENING,
    THINKING,
    ACTING,
    ERROR
}

enum class AgentActionType {
    NONE,
    TAP,
    CLICK_BY_ID,
    SWIPE,
    TYPE_TEXT,
    BACK,
    HOME,
    RECENTS,
    NOTIFICATIONS,
    LOCK_SCREEN;

    companion object {
        fun fromRaw(raw: String?): AgentActionType = when (raw?.trim()?.uppercase()) {
            "TAP" -> TAP
            "CLICK_BY_ID", "CLICK" -> CLICK_BY_ID
            "SWIPE", "SCROLL_UP", "SCROLL_DOWN", "SCROLL" -> SWIPE
            "TYPE_TEXT", "TYPE", "INPUT_TEXT" -> TYPE_TEXT
            "BACK" -> BACK
            "HOME" -> HOME
            "RECENTS" -> RECENTS
            "NOTIFICATIONS" -> NOTIFICATIONS
            "LOCK_SCREEN", "LOCK", "TURN_OFF_SCREEN", "SCREEN_OFF", "SLEEP" -> LOCK_SCREEN
            else -> NONE
        }
    }
}

data class ScreenAction(
    val id: String = UUID.randomUUID().toString(),
    val type: AgentActionType = AgentActionType.NONE,
    val x: Float = 0.5f,
    val y: Float = 0.5f,
    val endX: Float = 0.5f,
    val endY: Float = 0.25f,
    val text: String = "",
    val nodeId: String = "",
    val submit: Boolean = false,
    val reason: String = "",
    val targetLabel: String = "",
    val normalizedCoordinates: Boolean = true
) {
    val isExecutable: Boolean
        get() = type != AgentActionType.NONE

    val isPotentiallyDestructive: Boolean
        get() = type == AgentActionType.TYPE_TEXT ||
            reason.contains("delete", ignoreCase = true) ||
            reason.contains("send", ignoreCase = true) ||
            reason.contains("purchase", ignoreCase = true) ||
            reason.contains("pay", ignoreCase = true)
}

data class UiNodeSnapshot(
    val index: Int,
    val className: String,
    val label: String,
    val viewId: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val description: String = "",
    val text: String = ""
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun toPromptLine(): String {
        val flags = buildList {
            if (isClickable) add("click")
            if (isEditable) add("edit")
            if (isScrollable) add("scroll")
        }.joinToString(",")
        val shortClass = className.substringAfterLast('.')
        val idPart = if (viewId.isNotBlank()) " id=$viewId" else ""
        return "[$index]$idPart $shortClass \"$label\" bounds=[$left,$top,$right,$bottom] flags=[$flags]"
    }
}

enum class TurnRole {
    USER,
    AGENT,
    SYSTEM
}

data class ConversationTurn(
    val id: String = UUID.randomUUID().toString(),
    val role: TurnRole,
    val text: String,
    val actionSummary: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

enum class TelemetryCategory {
    VOICE,
    SCREEN,
    AI,
    ACTION,
    SYSTEM
}

data class TelemetryEvent(
    val id: String = UUID.randomUUID().toString(),
    val category: TelemetryCategory,
    val title: String,
    val detail: String,
    val isError: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

data class PermissionStatus(
    val microphoneGranted: Boolean = false,
    val notificationsGranted: Boolean = false,
    val overlayGranted: Boolean = false,
    val accessibilityEnabled: Boolean = false,
    val projectionActive: Boolean = false
) {
    val readyCount: Int
        get() = listOf(
            microphoneGranted,
            notificationsGranted,
            overlayGranted,
            accessibilityEnabled,
            projectionActive
        ).count { it }

    val totalCount: Int = 5

    val coreReady: Boolean
        get() = microphoneGranted && accessibilityEnabled
}

data class AgentPreferences(
    val speakReplies: Boolean = true,
    val autoExecuteSafeActions: Boolean = false,
    val showFloatingOverlay: Boolean = true,
    val includeUiNodes: Boolean = true,
    val captureIntervalMs: Long = 1500L
)

sealed interface PlannerUiState {
    data object Idle : PlannerUiState
    data object Analyzing : PlannerUiState
    data class Streaming(val partialText: String) : PlannerUiState
    data class Ready(val reply: String, val action: ScreenAction?) : PlannerUiState
    data class Error(val message: String) : PlannerUiState
}
