package com.example

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.core.content.ContextCompat
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.auth.AuthSessionManager
import com.example.auth.AuthUserSession
import com.example.core.AgentPhase
import com.example.core.ConversationTurn
import com.example.core.PermissionHelper
import com.example.core.PlannerUiState
import com.example.core.TurnRole
import com.example.ui.components.ApiKeySettingsDialog
import com.example.ui.components.AuthRecoveryCard
import com.example.ui.components.NeuralOrb
import com.example.ui.components.PermissionStepCard
import com.example.ui.components.UserProfileMenu
import com.example.ui.components.VoiceInputBar
import com.example.ui.screens.LoginScreen
import com.example.ui.screens.findActivity
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.EmeraldActive
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.VoxPilotTheme
import com.example.viewmodel.AgentViewModel
import com.google.android.gms.auth.api.identity.Identity

class MainActivity : ComponentActivity() {
    private val viewModel: AgentViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Force light status-bar icons (clock, signal, battery) over VoxPilot's dark obsidian UI.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            VoxPilotTheme {
                VoxPilotRoot(viewModel = viewModel)
            }
        }
    }
}

@Composable
private fun VoxPilotRoot(viewModel: AgentViewModel) {
    val authSession by viewModel.authSession.collectAsStateWithLifecycle()
    val hasCustomApiKey by viewModel.hasCustomApiKey.collectAsStateWithLifecycle()
    val currentSession = authSession

    if (currentSession == null) {
        LoginScreen(
            onSignInSuccess = { displayName, email, photoUrl, accessToken, tokenExpiryMs, idToken ->
                viewModel.onGoogleSignInSuccess(
                    displayName = displayName,
                    email = email,
                    photoUrl = photoUrl,
                    accessToken = accessToken,
                    tokenExpiryMs = tokenExpiryMs,
                    idToken = idToken
                )
            },
            onContinueLocally = { displayName, customApiKey ->
                viewModel.onLocalContinue(
                    displayName = displayName,
                    customApiKey = customApiKey
                )
            }
        )
    } else {
        SkydiveControlPanel(
            viewModel = viewModel,
            userSession = currentSession,
            hasCustomApiKey = hasCustomApiKey
        )
    }
}

@Composable
private fun SkydiveControlPanel(
    viewModel: AgentViewModel,
    userSession: AuthUserSession,
    hasCustomApiKey: Boolean
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showApiKeyDialog by remember { mutableStateOf(false) }

    val agentPhase by viewModel.agentPhase.collectAsStateWithLifecycle()
    val permissionStatus by viewModel.permissionStatus.collectAsStateWithLifecycle()
    val isLiveRunning by viewModel.isLiveServiceRunning.collectAsStateWithLifecycle()
    val isLiveConnected by viewModel.isLiveConnected.collectAsStateWithLifecycle()
    val isAgentPaused by viewModel.isAgentPaused.collectAsStateWithLifecycle()
    val isRecognizing by viewModel.isRecognizing.collectAsStateWithLifecycle()
    val isSpeaking by viewModel.isSpeaking.collectAsStateWithLifecycle()
    val plannerState by viewModel.plannerState.collectAsStateWithLifecycle()
    val commandDraft by viewModel.commandDraft.collectAsStateWithLifecycle()
    val partialTranscript by viewModel.partialTranscript.collectAsStateWithLifecycle()
    val liveInputTranscript by viewModel.liveInputTranscript.collectAsStateWithLifecycle()
    val liveOutputTranscript by viewModel.liveOutputTranscript.collectAsStateWithLifecycle()
    val conversation by viewModel.conversation.collectAsStateWithLifecycle()
    val statusBanner by viewModel.statusBanner.collectAsStateWithLifecycle()
    val liveAuthPrompt by viewModel.liveAuthPrompt.collectAsStateWithLifecycle()

    val reauthLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val activityContext = context.findActivity() ?: context
            runCatching {
                val authResult = Identity.getAuthorizationClient(activityContext)
                    .getAuthorizationResultFromIntent(result.data)
                val freshToken = authResult.accessToken?.trim().orEmpty()
                if (freshToken.isNotEmpty()) {
                    viewModel.onOAuthTokenRefreshed(
                        accessToken = freshToken,
                        tokenExpiryMs = System.currentTimeMillis() + AuthSessionManager.DEFAULT_OAUTH_TOKEN_TTL_MS
                    )
                } else {
                    viewModel.showBanner(context.getString(R.string.login_oauth_token_missing))
                }
            }.onFailure {
                viewModel.showBanner(context.getString(R.string.login_oauth_denied))
            }
        } else {
            viewModel.showBanner(context.getString(R.string.login_oauth_denied))
        }
    }

    val launchGoogleReauthorize: () -> Unit = {
        if (userSession.isLocalSession) {
            viewModel.signOut(context)
        } else {
            val activityContext = context.findActivity() ?: context
            val authRequest = AuthSessionManager.buildAuthorizationRequest(userSession.email)
            Identity.getAuthorizationClient(activityContext)
                .authorize(authRequest)
                .addOnSuccessListener { authResult ->
                    if (authResult.hasResolution()) {
                        val sender = authResult.pendingIntent?.intentSender
                        if (sender != null) {
                            reauthLauncher.launch(IntentSenderRequest.Builder(sender).build())
                        } else {
                            viewModel.showBanner(context.getString(R.string.login_oauth_token_missing))
                        }
                    } else {
                        val freshToken = authResult.accessToken?.trim().orEmpty()
                        if (freshToken.isNotEmpty()) {
                            viewModel.onOAuthTokenRefreshed(
                                accessToken = freshToken,
                                tokenExpiryMs = System.currentTimeMillis() + AuthSessionManager.DEFAULT_OAUTH_TOKEN_TTL_MS
                            )
                        } else {
                            viewModel.showBanner(context.getString(R.string.login_oauth_token_missing))
                        }
                    }
                }
                .addOnFailureListener {
                    viewModel.showBanner(context.getString(R.string.login_oauth_denied))
                }
        }
    }

    // Refresh permission badges every time the user returns from System Settings.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            viewModel.startLiveSession(result.resultCode, result.data)
        } else {
            viewModel.showBanner(context.getString(R.string.error_projection_denied))
            if (!isLiveRunning && permissionStatus.microphoneGranted) {
                viewModel.startLiveSession()
            }
        }
    }

    val launchScreenCaptureConsent: () -> Unit = {
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshPermissions()
        if (!granted) {
            viewModel.showBanner(context.getString(R.string.error_mic_denied))
        }
    }

    val startAgentPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshPermissions()
        launchScreenCaptureConsent()
    }

    val onStartOrStopAgent: () -> Unit = {
        if (isLiveRunning) {
            viewModel.stopLiveSession()
        } else {
            val missingRuntime = buildList {
                if (!permissionStatus.microphoneGranted) add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !permissionStatus.notificationsGranted) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.BLUETOOTH_CONNECT
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    add(Manifest.permission.BLUETOOTH_CONNECT)
                }
            }
            if (missingRuntime.isNotEmpty()) {
                startAgentPermissionLauncher.launch(missingRuntime.toTypedArray())
            } else if (!permissionStatus.projectionActive) {
                launchScreenCaptureConsent()
            } else {
                viewModel.startLiveSession()
            }
        }
    }

    val stepStates = listOf(
        permissionStatus.microphoneGranted,
        permissionStatus.overlayGranted,
        permissionStatus.accessibilityEnabled,
        permissionStatus.projectionActive
    )
    val grantedCount = stepStates.count { it }
    val nextMissingIndex = stepStates.indexOfFirst { !it }
    val isBusy = plannerState is PlannerUiState.Analyzing || plannerState is PlannerUiState.Streaming

    val primaryGlow = MaterialTheme.colorScheme.primary
    val secondaryGlow = MaterialTheme.colorScheme.secondary

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(primaryGlow.copy(alpha = 0.14f), Color.Transparent),
                        center = Offset(size.width * 0.18f, size.height * 0.06f),
                        radius = size.width * 0.85f
                    )
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(secondaryGlow.copy(alpha = 0.10f), Color.Transparent),
                        center = Offset(size.width * 0.88f, size.height * 0.18f),
                        radius = size.width * 0.65f
                    )
                )
            },
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { _ ->
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize()
        ) {
            val contentWidthModifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 640.dp)

            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    modifier = contentWidthModifier
                        .weight(1f)
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Top + WindowInsetsSides.Horizontal
                            )
                        )
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Compact branded header with NeuralOrb, live readiness pill, and Google profile menu.
                    PanelHeader(
                        phase = agentPhase,
                        micLevelFlow = viewModel.micLevel,
                        isSpeaking = isSpeaking,
                        isLiveRunning = isLiveRunning,
                        isLiveConnected = isLiveConnected,
                        isPaused = isAgentPaused,
                        grantedCount = grantedCount,
                        userSession = userSession,
                        hasCustomApiKey = hasCustomApiKey,
                        onReauthorizeGoogle = launchGoogleReauthorize,
                        onOpenApiKeySettings = { showApiKeyDialog = true },
                        onSignOut = { viewModel.signOut(context) },
                        onOrbClick = onStartOrStopAgent
                    )

                    // Inline HTTP 401/403 recovery prompt (Re-authorize Google OR Paste API Key).
                    AnimatedVisibility(
                        visible = liveAuthPrompt != null,
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        liveAuthPrompt?.let { prompt ->
                            AuthRecoveryCard(
                                prompt = prompt,
                                onRetryReauthorize = launchGoogleReauthorize,
                                onPasteApiKey = { showApiKeyDialog = true },
                                onDismiss = viewModel::dismissAuthPrompt
                            )
                        }
                    }

                    // Dismissible status / error feedback banner.
                    AnimatedVisibility(
                        visible = !statusBanner.isNullOrBlank(),
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        StatusBannerCard(
                            message = statusBanner.orEmpty(),
                            onDismiss = viewModel::clearBanner
                        )
                    }

                    // Step-by-step onboarding permission cards (1–4).
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        PermissionStepCard(
                            stepNumber = 1,
                            title = stringResource(R.string.step_mic_title),
                            description = stringResource(R.string.step_mic_desc),
                            icon = Icons.Outlined.Mic,
                            granted = permissionStatus.microphoneGranted,
                            isNextStep = nextMissingIndex == 0,
                            actionLabel = stringResource(R.string.action_allow),
                            buttonTestTag = "grant_mic_button",
                            onActionClick = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                        )

                        PermissionStepCard(
                            stepNumber = 2,
                            title = stringResource(R.string.step_overlay_title),
                            description = stringResource(R.string.step_overlay_desc),
                            icon = Icons.Outlined.Layers,
                            granted = permissionStatus.overlayGranted,
                            isNextStep = nextMissingIndex == 1,
                            actionLabel = stringResource(R.string.action_open_settings),
                            buttonTestTag = "grant_overlay_button",
                            onActionClick = {
                                runCatching {
                                    context.startActivity(PermissionHelper.createOverlaySettingsIntent(context))
                                }.onFailure {
                                    viewModel.showBanner(context.getString(R.string.error_overlay_missing))
                                }
                            }
                        )

                        PermissionStepCard(
                            stepNumber = 3,
                            title = stringResource(R.string.step_accessibility_title),
                            description = stringResource(R.string.step_accessibility_desc),
                            icon = Icons.Outlined.AccessibilityNew,
                            granted = permissionStatus.accessibilityEnabled,
                            isNextStep = nextMissingIndex == 2,
                            actionLabel = stringResource(R.string.action_open_settings),
                            buttonTestTag = "grant_accessibility_button",
                            onActionClick = {
                                runCatching {
                                    context.startActivity(PermissionHelper.createAccessibilitySettingsIntent())
                                }.onFailure {
                                    viewModel.showBanner(context.getString(R.string.error_accessibility_off))
                                }
                            }
                        )

                        PermissionStepCard(
                            stepNumber = 4,
                            title = stringResource(R.string.step_projection_title),
                            description = stringResource(R.string.step_projection_desc),
                            icon = Icons.Outlined.Cast,
                            granted = permissionStatus.projectionActive,
                            isNextStep = nextMissingIndex == 3,
                            actionLabel = stringResource(R.string.action_allow),
                            buttonTestTag = "grant_projection_button",
                            onActionClick = launchScreenCaptureConsent
                        )
                    }

                    // Single primary action button activating / stopping LiveAgentService.
                    Button(
                        onClick = onStartOrStopAgent,
                        shape = RoundedCornerShape(18.dp),
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .testTag("start_skydive_agent_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isLiveRunning) {
                                MaterialTheme.colorScheme.errorContainer
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            contentColor = if (isLiveRunning) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimary
                            }
                        )
                    ) {
                        Icon(
                            imageVector = if (isLiveRunning) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(
                                if (isLiveRunning) R.string.action_stop_skydive else R.string.action_start_skydive
                            ),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    }

                    // One-tap lock / turn off screen control powered by GLOBAL_ACTION_LOCK_SCREEN.
                    OutlinedButton(
                        onClick = viewModel::lockScreenNow,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("lock_screen_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Lock,
                            contentDescription = stringResource(R.string.action_lock_screen_cd),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.action_lock_screen),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    // Live transcript card bridging voice and typed turns in one stream.
                    LiveTranscriptCard(
                        conversation = conversation,
                        partialTranscript = partialTranscript,
                        liveInputTranscript = liveInputTranscript,
                        liveOutputTranscript = liveOutputTranscript,
                        isLiveConnected = isLiveConnected,
                        isRecognizing = isRecognizing,
                        isBusy = isBusy
                    )

                    Spacer(modifier = Modifier.height(4.dp))
                }

                // Pinned bottom bar draws background full-bleed while lifting controls above nav bar & IME.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.background.copy(alpha = 0.94f))
                        .windowInsetsPadding(
                            WindowInsets.ime.union(WindowInsets.navigationBars)
                        )
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                        )
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    VoiceInputBar(
                        modifier = contentWidthModifier,
                        value = commandDraft,
                        isListening = isRecognizing,
                        isBusy = isBusy,
                        onValueChange = viewModel::updateCommandDraft,
                        onMicClick = {
                            if (!permissionStatus.microphoneGranted) {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                viewModel.toggleVoiceInput()
                            }
                        },
                        onSendClick = { viewModel.sendSessionMessage() }
                    )
                }
            }
        }
    }

    if (showApiKeyDialog) {
        ApiKeySettingsDialog(
            hasCustomApiKey = hasCustomApiKey,
            onSaveKey = viewModel::saveCustomApiKey,
            onClearKey = viewModel::clearCustomApiKey,
            onDismiss = { showApiKeyDialog = false }
        )
    }
}

@Composable
private fun PanelHeader(
    phase: AgentPhase,
    micLevelFlow: kotlinx.coroutines.flow.StateFlow<Float>,
    isSpeaking: Boolean,
    isLiveRunning: Boolean,
    isLiveConnected: Boolean,
    isPaused: Boolean,
    grantedCount: Int,
    userSession: AuthUserSession,
    hasCustomApiKey: Boolean,
    onReauthorizeGoogle: () -> Unit,
    onOpenApiKeySettings: () -> Unit,
    onSignOut: () -> Unit,
    onOrbClick: () -> Unit
) {
    val micLevel by micLevelFlow.collectAsStateWithLifecycle()
    val pillBg = when {
        isPaused -> AmberContainer
        isLiveConnected -> EmeraldContainer
        isLiveRunning -> MaterialTheme.colorScheme.primaryContainer
        grantedCount == 4 -> EmeraldContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val pillFg = when {
        isPaused -> AmberWarn
        isLiveConnected -> EmeraldActive
        isLiveRunning -> MaterialTheme.colorScheme.primary
        grantedCount == 4 -> EmeraldActive
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val pillLabel = when {
        isPaused -> stringResource(R.string.badge_paused)
        isLiveConnected -> stringResource(R.string.badge_live)
        else -> stringResource(R.string.steps_progress, grantedCount)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 2.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            UserProfileMenu(
                session = userSession,
                hasCustomApiKey = hasCustomApiKey,
                onReauthorizeGoogle = onReauthorizeGoogle,
                onOpenApiKeySettings = onOpenApiKeySettings,
                onSignOut = onSignOut
            )

            Surface(
                shape = RoundedCornerShape(999.dp),
                color = pillBg
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(pillFg)
                    )
                    Text(
                        text = pillLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = pillFg,
                        maxLines = 1
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NeuralOrb(
                phase = phase,
                micLevel = micLevel,
                isSpeaking = isSpeaking,
                onClick = onOrbClick,
                orbDiameter = 54.dp
            )

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(R.string.panel_subtitle),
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
private fun StatusBannerCard(
    message: String,
    onDismiss: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = AmberContainer,
        border = BorderStroke(1.dp, AmberWarn.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = AmberWarn,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.agent_dismiss_plan),
                    tint = AmberWarn,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun LiveTranscriptCard(
    conversation: List<ConversationTurn>,
    partialTranscript: String,
    liveInputTranscript: String,
    liveOutputTranscript: String,
    isLiveConnected: Boolean,
    isRecognizing: Boolean,
    isBusy: Boolean
) {
    val activeUserLive = partialTranscript.ifBlank { liveInputTranscript }
    val hasContent = conversation.isNotEmpty() || activeUserLive.isNotBlank() ||
        liveOutputTranscript.isNotBlank() || isRecognizing

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("live_transcript_card"),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        tonalElevation = 2.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.GraphicEq,
                        contentDescription = null,
                        tint = if (isLiveConnected) EmeraldActive else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.transcript_title),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Text(
                    text = stringResource(
                        if (isLiveConnected) R.string.transcript_mode_live else R.string.transcript_mode_standby
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isLiveConnected) EmeraldActive else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (isBusy) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
                )
            }

            if (!hasContent) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Mic,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.transcript_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                conversation.takeLast(4).forEach { turn ->
                    TranscriptBubble(
                        label = when (turn.role) {
                            TurnRole.USER -> stringResource(R.string.transcript_you)
                            TurnRole.AGENT -> stringResource(R.string.transcript_agent)
                            TurnRole.SYSTEM -> stringResource(R.string.app_name)
                        },
                        text = turn.text,
                        isUser = turn.role == TurnRole.USER
                    )
                }

                if (activeUserLive.isNotBlank() || isRecognizing) {
                    TranscriptBubble(
                        label = stringResource(R.string.transcript_you),
                        text = activeUserLive.ifBlank { stringResource(R.string.transcript_listening) },
                        isUser = true,
                        isStreaming = true
                    )
                }

                if (liveOutputTranscript.isNotBlank()) {
                    TranscriptBubble(
                        label = stringResource(R.string.transcript_agent),
                        text = liveOutputTranscript,
                        isUser = false,
                        isStreaming = true
                    )
                }
            }
        }
    }
}

@Composable
private fun TranscriptBubble(
    label: String,
    text: String,
    isUser: Boolean,
    isStreaming: Boolean = false
) {
    val bgColor = when {
        isUser -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = if (isStreaming) 0.85f else 0.65f)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val labelColor = if (isUser) {
        MaterialTheme.colorScheme.primary
    } else {
        EmeraldActive
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = bgColor,
        border = if (isStreaming) {
            BorderStroke(1.dp, labelColor.copy(alpha = 0.45f))
        } else {
            null
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = labelColor
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
