package com.example.ui.screens

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Screenshot
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.AgentPhase
import com.example.core.ConversationTurn
import com.example.core.PermissionStatus
import com.example.core.PlannerUiState
import com.example.core.ScreenAction
import com.example.core.TurnRole
import com.example.ui.components.NeuralOrb
import com.example.ui.components.VoiceInputBar
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.CoralContainer
import com.example.ui.theme.CoralError
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.EmeraldActive
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.IndigoSecondary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AgentConsoleScreen(
    agentPhase: AgentPhase,
    permissionStatus: PermissionStatus,
    isLiveRunning: Boolean,
    isRecognizing: Boolean,
    isSpeaking: Boolean,
    micLevel: Float,
    plannerState: PlannerUiState,
    commandDraft: String,
    partialTranscript: String,
    pendingAction: ScreenAction?,
    latestFrame: Bitmap?,
    activePackageName: String,
    uiNodeCount: Int,
    conversation: List<ConversationTurn>,
    statusBanner: String?,
    onToggleLiveSession: () -> Unit,
    onToggleVoiceInput: () -> Unit,
    onCaptureScreen: () -> Unit,
    onCommandDraftChange: (String) -> Unit,
    onSubmitCommand: (String) -> Unit,
    onExecutePending: () -> Unit,
    onDismissPending: () -> Unit,
    onDismissBanner: () -> Unit,
    onOpenSetup: () -> Unit,
    modifier: Modifier = Modifier
) {
    val quickPrompts = listOf(
        stringResource(R.string.agent_quick_prompt_1),
        stringResource(R.string.agent_quick_prompt_2),
        stringResource(R.string.agent_quick_prompt_3),
        stringResource(R.string.agent_quick_prompt_4)
    )

    val isBusy = plannerState is PlannerUiState.Analyzing || plannerState is PlannerUiState.Streaming

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.7f),
                        MaterialTheme.colorScheme.background
                    )
                )
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp)
                .align(Alignment.Center)
        ) {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.app_name),
                                style = MaterialTheme.typography.headlineMedium,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            Text(
                                text = stringResource(R.string.app_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = if (permissionStatus.readyCount == permissionStatus.totalCount) {
                                EmeraldContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                            border = BorderStroke(
                                1.dp,
                                if (permissionStatus.readyCount == permissionStatus.totalCount) {
                                    EmeraldActive.copy(alpha = 0.45f)
                                } else {
                                    MaterialTheme.colorScheme.outline
                                }
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("readiness_badge")
                                .clickable(onClick = onOpenSetup)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = if (permissionStatus.readyCount == permissionStatus.totalCount) {
                                        Icons.Filled.CheckCircle
                                    } else {
                                        Icons.Outlined.Security
                                    },
                                    contentDescription = null,
                                    tint = if (permissionStatus.readyCount == permissionStatus.totalCount) {
                                        EmeraldActive
                                    } else {
                                        AmberWarn
                                    },
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = if (permissionStatus.readyCount == permissionStatus.totalCount) {
                                        stringResource(R.string.agent_ready_badge)
                                    } else {
                                        stringResource(
                                            R.string.agent_partial_badge,
                                            permissionStatus.readyCount,
                                            permissionStatus.totalCount
                                        )
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (permissionStatus.readyCount == permissionStatus.totalCount) {
                                        EmeraldActive
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }
                        }
                    }
                }

                // Inline status/error banner
                item {
                    AnimatedVisibility(visible = !statusBanner.isNullOrBlank(), enter = fadeIn(), exit = fadeOut()) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = CoralContainer,
                            border = BorderStroke(1.dp, CoralError.copy(alpha = 0.4f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Info,
                                    contentDescription = null,
                                    tint = CoralError,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = statusBanner.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = onDismissBanner) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = stringResource(R.string.agent_dismiss_plan),
                                        tint = CoralError,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Neural Orb centerpiece
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        val phaseLabel = when {
                            isSpeaking -> stringResource(R.string.agent_speaking_label)
                            agentPhase == AgentPhase.LISTENING || isRecognizing -> stringResource(R.string.agent_status_listening)
                            agentPhase == AgentPhase.THINKING || isBusy -> stringResource(R.string.agent_status_thinking)
                            agentPhase == AgentPhase.ACTING -> stringResource(R.string.agent_status_acting)
                            agentPhase == AgentPhase.ERROR -> stringResource(R.string.agent_status_error)
                            else -> stringResource(R.string.agent_status_standby)
                        }

                        val pillColor = when {
                            isSpeaking -> EmeraldActive
                            agentPhase == AgentPhase.LISTENING || isRecognizing -> CyanPrimary
                            agentPhase == AgentPhase.THINKING || isBusy -> IndigoSecondary
                            agentPhase == AgentPhase.ACTING -> EmeraldActive
                            agentPhase == AgentPhase.ERROR -> CoralError
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }

                        NeuralOrb(
                            phase = if (isRecognizing) AgentPhase.LISTENING else agentPhase,
                            micLevel = micLevel,
                            isSpeaking = isSpeaking,
                            onClick = onToggleVoiceInput,
                            orbDiameter = 172.dp
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(pillColor)
                            )
                            Text(
                                text = phaseLabel.uppercase(Locale.getDefault()),
                                style = MaterialTheme.typography.labelMedium,
                                color = pillColor
                            )
                        }

                        if (partialTranscript.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "\"$partialTranscript\"",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                // Live controls row
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = onToggleLiveSession,
                            modifier = Modifier
                                .weight(1.3f)
                                .heightIn(min = 52.dp)
                                .testTag("live_session_button"),
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isLiveRunning) CoralError else MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            )
                        ) {
                            Icon(
                                imageVector = if (isLiveRunning) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (isLiveRunning) {
                                    stringResource(R.string.agent_stop_session)
                                } else {
                                    stringResource(R.string.agent_start_session)
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        FilledTonalButton(
                            onClick = onCaptureScreen,
                            modifier = Modifier
                                .weight(0.9f)
                                .heightIn(min = 52.dp)
                                .testTag("capture_screen_button"),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Screenshot,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Frame",
                                maxLines = 1
                            )
                        }
                    }
                }

                // Proposed action confirmation card
                if (pendingAction != null) {
                    item {
                        PendingActionCard(
                            action = pendingAction,
                            onExecute = onExecutePending,
                            onDismiss = onDismissPending
                        )
                    }
                }

                // Screen frame & node context strip
                item {
                    ScreenContextCard(
                        latestFrame = latestFrame,
                        activePackageName = activePackageName,
                        uiNodeCount = uiNodeCount,
                        isProjectionActive = permissionStatus.projectionActive,
                        onOpenSetup = onOpenSetup
                    )
                }

                // Quick prompts
                item {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(quickPrompts) { prompt ->
                            AssistChip(
                                onClick = { onSubmitCommand(prompt) },
                                enabled = !isBusy,
                                modifier = Modifier.heightIn(min = 48.dp),
                                label = {
                                    Text(
                                        text = prompt,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Filled.Bolt,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                    labelColor = MaterialTheme.colorScheme.onSurface
                                ),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                            )
                        }
                    }
                }

                // Conversation turns
                if (conversation.isEmpty()) {
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                        ) {
                            Row(
                                modifier = Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Mic,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                                Text(
                                    text = stringResource(R.string.agent_empty_history),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                } else {
                    items(conversation.reversed(), key = { it.id }) { turn ->
                        ConversationTurnCard(turn = turn)
                    }
                }
            }

            // Bottom pinned VoiceInputBar
            VoiceInputBar(
                value = commandDraft,
                isListening = isRecognizing,
                isBusy = isBusy,
                onValueChange = onCommandDraftChange,
                onMicClick = onToggleVoiceInput,
                onSendClick = { onSubmitCommand(commandDraft) },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
            )
        }
    }
}

@Composable
private fun PendingActionCard(
    action: ScreenAction,
    onExecute: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("pending_action_card"),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = AmberContainer),
        border = BorderStroke(1.dp, AmberWarn.copy(alpha = 0.5f))
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.TouchApp,
                    contentDescription = null,
                    tint = AmberWarn,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.agent_pending_action_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = AmberWarn
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = action.type.name,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = action.reason.ifBlank { action.targetLabel.ifBlank { "Ready to dispatch via Accessibility." } },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (action.type == com.example.core.AgentActionType.TAP ||
                action.type == com.example.core.AgentActionType.SWIPE
            ) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = String.format(Locale.US, "pos (%.2f, %.2f)", action.x, action.y),
                    style = MaterialTheme.typography.labelSmall,
                    color = AmberWarn.copy(alpha = 0.9f)
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onExecute,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("execute_action_button"),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AmberWarn,
                        contentColor = Color(0xFF1A1203)
                    )
                ) {
                    Text(stringResource(R.string.agent_execute_plan))
                }
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(0.8f)
                        .heightIn(min = 48.dp)
                        .testTag("dismiss_action_button"),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, AmberWarn.copy(alpha = 0.45f))
                ) {
                    Text(
                        stringResource(R.string.agent_dismiss_plan),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
private fun ScreenContextCard(
    latestFrame: Bitmap?,
    activePackageName: String,
    uiNodeCount: Int,
    isProjectionActive: Boolean,
    onOpenSetup: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (latestFrame != null && !latestFrame.isRecycled) {
                val imageBitmap = remember(latestFrame) { latestFrame.asImageBitmap() }
                Image(
                    bitmap = imageBitmap,
                    contentDescription = stringResource(R.string.agent_latest_capture_cd),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(width = 62.dp, height = 88.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(width = 62.dp, height = 88.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Screenshot,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = if (isProjectionActive) "LIVE SCREEN STREAM" else "SCREEN CONTEXT",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isProjectionActive) EmeraldActive else MaterialTheme.colorScheme.primary
                )
                Text(
                    text = if (activePackageName.isNotBlank()) activePackageName else "No active app captured",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (latestFrame != null) {
                        "$uiNodeCount accessibility nodes · ${latestFrame.width}×${latestFrame.height}px"
                    } else {
                        stringResource(R.string.agent_no_capture_hint)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ConversationTurnCard(turn: ConversationTurn) {
    val timeText = remember(turn.timestampMs) {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(turn.timestampMs))
    }
    val containerColor = when (turn.role) {
        TurnRole.USER -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        TurnRole.AGENT -> MaterialTheme.colorScheme.surfaceContainer
        TurnRole.SYSTEM -> EmeraldContainer.copy(alpha = 0.7f)
    }
    val accent = when (turn.role) {
        TurnRole.USER -> CyanPrimary
        TurnRole.AGENT -> IndigoSecondary
        TurnRole.SYSTEM -> EmeraldActive
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.25f))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = turn.role.name,
                    style = MaterialTheme.typography.labelMedium,
                    color = accent,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = timeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = turn.text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (!turn.actionSummary.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = turn.actionSummary,
                    style = MaterialTheme.typography.labelSmall,
                    color = EmeraldActive
                )
            }
        }
    }
}
