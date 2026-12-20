package com.example.ui.screens

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.ManageAccounts
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import com.example.BuildConfig
import com.example.R
import com.example.auth.AuthSessionManager
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.CoralContainer
import com.example.ui.theme.CoralError
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.EmeraldActive
import com.example.ui.theme.IndigoSecondary
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import kotlinx.coroutines.launch

private const val LOGIN_TAG = "VoxPilotLogin"

private data class PendingGoogleIdentity(
    val displayName: String,
    val email: String,
    val photoUrl: String?,
    val idToken: String
)

private data class LoginErrorState(
    val message: String,
    val showAccountSettingsAction: Boolean = false
)

/**
 * Edge-to-edge Sign in with Google screen combining Credential Manager (`GetGoogleIdOption`
 * with `filterByAuthorizedAccounts = false` + `autoSelectEnabled = false`, falling back to
 * `GetSignInWithGoogleOption` on `NoCredentialException`) and Google Identity Services
 * `AuthorizationClient` for Gemini Live OAuth 2.0 access tokens.
 *
 * Cloud Console Alignment Notes:
 * - The Android OAuth 2.0 client (package `com.aistudio.voxpilot.kxrqmt` + current APK SHA-1)
 *   and the Web OAuth 2.0 client (`GOOGLE_WEB_CLIENT_ID`) MUST be in the same Google Cloud project.
 * - Logs record ONLY exception class names / error type codes — never tokens, emails, or API keys.
 *
 * Includes a secondary "Continue locally / API Key" bottom sheet so testing works even on
 * clean or de-Googled devices.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(
    onSignInSuccess: (
        displayName: String,
        email: String,
        photoUrl: String?,
        accessToken: String?,
        tokenExpiryMs: Long,
        idToken: String
    ) -> Unit,
    onContinueLocally: (displayName: String, customApiKey: String?) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val webClientId = remember { BuildConfig.GOOGLE_WEB_CLIENT_ID.trim() }
    val isWebClientIdReady = remember(webClientId) {
        AuthSessionManager.isWebClientIdConfigured(webClientId)
    }

    var isSigningIn by remember { mutableStateOf(false) }
    var errorState by remember { mutableStateOf<LoginErrorState?>(null) }
    var pendingIdentity by remember { mutableStateOf<PendingGoogleIdentity?>(null) }
    var showLocalSheet by remember { mutableStateOf(false) }

    val pulseTransition = rememberInfiniteTransition(label = "login_orb_pulse")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.05f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_scale"
    )
    val glowAlpha by pulseTransition.animateFloat(
        initialValue = 0.22f,
        targetValue = 0.42f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "glow_alpha"
    )

    val authResolutionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { activityResult ->
        val identity = pendingIdentity
        pendingIdentity = null
        isSigningIn = false

        if (identity == null) return@rememberLauncherForActivityResult

        val activityContext = context.findActivity() ?: context
        if (activityResult.resultCode != Activity.RESULT_OK || activityResult.data == null) {
            onSignInSuccess(
                identity.displayName,
                identity.email,
                identity.photoUrl,
                null,
                0L,
                identity.idToken
            )
            return@rememberLauncherForActivityResult
        }

        runCatching {
            val authResult = Identity.getAuthorizationClient(activityContext)
                .getAuthorizationResultFromIntent(activityResult.data)
            val accessToken = authResult.accessToken?.trim()?.takeIf { it.isNotEmpty() }
            val expiryMs = if (accessToken != null) {
                System.currentTimeMillis() + AuthSessionManager.DEFAULT_OAUTH_TOKEN_TTL_MS
            } else {
                0L
            }
            onSignInSuccess(
                identity.displayName,
                identity.email,
                identity.photoUrl,
                accessToken,
                expiryMs,
                identity.idToken
            )
        }.onFailure { err ->
            Log.w(LOGIN_TAG, "OAuth resolution failed: ${err::class.java.simpleName}")
            errorState = LoginErrorState(context.getString(R.string.login_oauth_denied))
            onSignInSuccess(
                identity.displayName,
                identity.email,
                identity.photoUrl,
                null,
                0L,
                identity.idToken
            )
        }
    }

    val requestOAuthAccessToken: (PendingGoogleIdentity) -> Unit = { identity ->
        val activityContext = context.findActivity() ?: context
        val authRequest = AuthSessionManager.buildAuthorizationRequest(identity.email)
        Identity.getAuthorizationClient(activityContext)
            .authorize(authRequest)
            .addOnSuccessListener { authResult ->
                if (authResult.hasResolution()) {
                    val intentSender = authResult.pendingIntent?.intentSender
                    if (intentSender != null) {
                        pendingIdentity = identity
                        authResolutionLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
                    } else {
                        isSigningIn = false
                        errorState = LoginErrorState(context.getString(R.string.login_oauth_token_missing))
                        onSignInSuccess(
                            identity.displayName,
                            identity.email,
                            identity.photoUrl,
                            null,
                            0L,
                            identity.idToken
                        )
                    }
                } else {
                    val accessToken = authResult.accessToken?.trim()?.takeIf { it.isNotEmpty() }
                    val expiryMs = if (accessToken != null) {
                        System.currentTimeMillis() + AuthSessionManager.DEFAULT_OAUTH_TOKEN_TTL_MS
                    } else {
                        0L
                    }
                    isSigningIn = false
                    onSignInSuccess(
                        identity.displayName,
                        identity.email,
                        identity.photoUrl,
                        accessToken,
                        expiryMs,
                        identity.idToken
                    )
                }
            }
            .addOnFailureListener { err ->
                Log.w(LOGIN_TAG, "AuthorizationClient failed: ${err::class.java.simpleName}")
                isSigningIn = false
                errorState = LoginErrorState(context.getString(R.string.login_oauth_denied))
                onSignInSuccess(
                    identity.displayName,
                    identity.email,
                    identity.photoUrl,
                    null,
                    0L,
                    identity.idToken
                )
            }
    }

    val handleCredentialResponse: (GetCredentialResponse) -> Unit = { result ->
        val credential = result.credential
        if (credential is CustomCredential &&
            credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
            val googleCred = GoogleIdTokenCredential.createFrom(credential.data)
            val email = googleCred.id
            val displayName = googleCred.displayName
                ?.takeIf { it.isNotBlank() }
                ?: googleCred.givenName?.takeIf { it.isNotBlank() }
                ?: email.substringBefore('@')
            val photoUrl = googleCred.profilePictureUri?.toString()
            requestOAuthAccessToken(
                PendingGoogleIdentity(
                    displayName = displayName,
                    email = email,
                    photoUrl = photoUrl,
                    idToken = googleCred.idToken
                )
            )
        } else {
            isSigningIn = false
            Log.w(LOGIN_TAG, "Unexpected credential type=${credential.type}")
            errorState = LoginErrorState(context.getString(R.string.login_error_invalid_token))
        }
    }

    val handleGoogleSignIn: () -> Unit = {
        if (!isSigningIn && isWebClientIdReady) {
            errorState = null
            isSigningIn = true
            scope.launch {
                val activityContext = context.findActivity() ?: context
                try {
                    // Always pass filterByAuthorizedAccounts(false) and autoSelectEnabled(false)
                    // so every Google account on the device appears in the picker on first login.
                    val googleIdOption = GetGoogleIdOption.Builder()
                        .setFilterByAuthorizedAccounts(false)
                        .setServerClientId(webClientId)
                        .setAutoSelectEnabled(false)
                        .build()

                    val primaryRequest = GetCredentialRequest.Builder()
                        .addCredentialOption(googleIdOption)
                        .build()

                    val response = try {
                        credentialManager.getCredential(
                            context = activityContext,
                            request = primaryRequest
                        )
                    } catch (noCredPrimary: NoCredentialException) {
                        Log.w(LOGIN_TAG, "Primary GetGoogleIdOption: ${noCredPrimary::class.java.simpleName}; retrying with SignInWithGoogle button flow")
                        // Retry with explicit Sign-In-with-Google flow (also handles devices that
                        // omit One Tap credentials or allow adding an account inline).
                        val fallbackOption = GetSignInWithGoogleOption.Builder(webClientId).build()
                        val fallbackRequest = GetCredentialRequest.Builder()
                            .addCredentialOption(fallbackOption)
                            .build()
                        credentialManager.getCredential(
                            context = activityContext,
                            request = fallbackRequest
                        )
                    }

                    handleCredentialResponse(response)
                } catch (e: GetCredentialCancellationException) {
                    isSigningIn = false
                    Log.i(LOGIN_TAG, "Sign-in dismissed: ${e::class.java.simpleName}")
                    errorState = LoginErrorState(context.getString(R.string.login_error_cancelled))
                } catch (e: NoCredentialException) {
                    isSigningIn = false
                    Log.w(LOGIN_TAG, "No credential available: ${e::class.java.simpleName} type=${e.type}")
                    errorState = LoginErrorState(
                        message = context.getString(R.string.login_error_no_credential),
                        showAccountSettingsAction = true
                    )
                } catch (e: GetCredentialProviderConfigurationException) {
                    isSigningIn = false
                    Log.w(LOGIN_TAG, "Credential provider unavailable: ${e::class.java.simpleName} type=${e.type}")
                    errorState = LoginErrorState(
                        message = context.getString(R.string.login_error_provider_unavailable),
                        showAccountSettingsAction = true
                    )
                } catch (e: GetCredentialUnsupportedException) {
                    isSigningIn = false
                    Log.w(LOGIN_TAG, "Credential Manager unsupported: ${e::class.java.simpleName} type=${e.type}")
                    errorState = LoginErrorState(
                        message = context.getString(R.string.login_error_provider_unavailable),
                        showAccountSettingsAction = false
                    )
                } catch (e: GoogleIdTokenParsingException) {
                    isSigningIn = false
                    Log.w(LOGIN_TAG, "ID token parse error: ${e::class.java.simpleName}")
                    errorState = LoginErrorState(context.getString(R.string.login_error_invalid_token))
                } catch (e: GetCredentialException) {
                    isSigningIn = false
                    Log.w(LOGIN_TAG, "Credential error: ${e::class.java.simpleName} type=${e.type}")
                    errorState = LoginErrorState(
                        message = context.getString(R.string.login_error_oauth_mismatch),
                        showAccountSettingsAction = false
                    )
                } catch (e: Exception) {
                    isSigningIn = false
                    Log.w(LOGIN_TAG, "Sign-in failed: ${e::class.java.simpleName}")
                    errorState = LoginErrorState(context.getString(R.string.login_error_failed))
                }
            }
        }
    }

    val openAccountSettings: () -> Unit = {
        val candidates = listOf(
            Intent(Settings.ACTION_ADD_ACCOUNT).apply {
                putExtra(Settings.EXTRA_ACCOUNT_TYPES, arrayOf("com.google"))
            },
            Intent(Settings.ACTION_SYNC_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            val launched = runCatching {
                context.startActivity(intent)
            }.isSuccess
            if (launched) break
        }
    }

    val primaryGlow = MaterialTheme.colorScheme.primary
    val secondaryGlow = MaterialTheme.colorScheme.secondary

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(primaryGlow.copy(alpha = 0.18f), Color.Transparent),
                        center = Offset(size.width * 0.5f, size.height * 0.22f),
                        radius = size.width * 0.9f
                    )
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(secondaryGlow.copy(alpha = 0.12f), Color.Transparent),
                        center = Offset(size.width * 0.85f, size.height * 0.78f),
                        radius = size.width * 0.75f
                    )
                )
            },
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { _ ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 460.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Hero neural orb emblem with gentle breathing halo.
                Box(
                    modifier = Modifier.size(136.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(132.dp)
                            .scale(pulseScale)
                            .drawBehind {
                                drawCircle(
                                    brush = Brush.radialGradient(
                                        colors = listOf(
                                            CyanPrimary.copy(alpha = glowAlpha),
                                            IndigoSecondary.copy(alpha = glowAlpha * 0.45f),
                                            Color.Transparent
                                        )
                                    )
                                )
                            }
                    )
                    Box(
                        modifier = Modifier
                            .size(104.dp)
                            .clip(CircleShape)
                            .border(
                                width = 2.dp,
                                brush = Brush.linearGradient(
                                    colors = listOf(CyanPrimary, IndigoSecondary)
                                ),
                                shape = CircleShape
                            )
                            .padding(3.dp)
                            .clip(CircleShape)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.img_agent_orb_1797690508367),
                            contentDescription = stringResource(R.string.login_brand_logo_cd),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))

                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = stringResource(R.string.login_tagline),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = stringResource(R.string.login_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(24.dp))

                if (!isWebClientIdReady) {
                    OAuthSetupInstructionCard(packageName = context.packageName)
                    Spacer(modifier = Modifier.height(18.dp))
                } else {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(22.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            LoginFeatureRow(
                                icon = Icons.Outlined.GraphicEq,
                                tint = CyanPrimary,
                                text = stringResource(R.string.login_feature_voice)
                            )
                            LoginFeatureRow(
                                icon = Icons.Outlined.TouchApp,
                                tint = IndigoSecondary,
                                text = stringResource(R.string.login_feature_control)
                            )
                            LoginFeatureRow(
                                icon = Icons.Outlined.VerifiedUser,
                                tint = EmeraldActive,
                                text = stringResource(R.string.login_feature_privacy)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(24.dp))
                }

                AnimatedVisibility(
                    visible = errorState != null,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    errorState?.let { err ->
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 14.dp)
                                .testTag("login_error_banner"),
                            shape = RoundedCornerShape(16.dp),
                            color = CoralContainer,
                            border = BorderStroke(1.dp, CoralError.copy(alpha = 0.5f))
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.ErrorOutline,
                                        contentDescription = null,
                                        tint = CoralError,
                                        modifier = Modifier
                                            .padding(top = 1.dp)
                                            .size(18.dp)
                                    )
                                    Text(
                                        text = err.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = CoralError
                                    )
                                }

                                if (err.showAccountSettingsAction) {
                                    OutlinedButton(
                                        onClick = openAccountSettings,
                                        shape = RoundedCornerShape(12.dp),
                                        border = BorderStroke(1.dp, CoralError.copy(alpha = 0.55f)),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 48.dp)
                                            .testTag("open_account_settings_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.ManageAccounts,
                                            contentDescription = null,
                                            tint = CoralError,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = stringResource(R.string.login_open_account_settings),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = CoralError
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Primary Google Sign-In button using standard high-contrast surface styling.
                Button(
                    onClick = handleGoogleSignIn,
                    enabled = !isSigningIn && isWebClientIdReady,
                    shape = RoundedCornerShape(999.dp),
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White,
                        contentColor = Color(0xFF0F172A),
                        disabledContainerColor = Color.White.copy(alpha = 0.42f),
                        disabledContentColor = Color(0xFF334155)
                    ),
                    elevation = ButtonDefaults.buttonElevation(
                        defaultElevation = 4.dp,
                        pressedElevation = 1.dp
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .testTag("google_sign_in_button")
                ) {
                    if (isSigningIn) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.4.dp,
                            color = Color(0xFF0F172A)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.login_signing_in),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                        )
                    } else {
                        GoogleGMark(modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.login_continue_google),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Secondary fallback so users on clean/de-Googled devices or pre-OAuth builds
                // can always proceed with a local profile and/or encrypted BYOK Gemini API key.
                OutlinedButton(
                    onClick = { showLocalSheet = true },
                    enabled = !isSigningIn,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .testTag("continue_locally_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Key,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.login_continue_locally),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Spacer(modifier = Modifier.height(18.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(horizontal = 8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = stringResource(R.string.login_footer_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }

    if (showLocalSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showLocalSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            LocalFallbackSheetContent(
                onSubmit = { displayName, apiKey ->
                    showLocalSheet = false
                    onContinueLocally(displayName, apiKey)
                }
            )
        }
    }
}

@Composable
private fun LocalFallbackSheetContent(
    onSubmit: (displayName: String, customApiKey: String?) -> Unit
) {
    val defaultName = stringResource(R.string.login_local_name_default)
    var nameDraft by remember { mutableStateOf(defaultName) }
    var keyDraft by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(CyanPrimary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.Key,
                    contentDescription = null,
                    tint = CyanPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Text(
                text = stringResource(R.string.login_local_sheet_title),
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface
            )
        }

        Text(
            text = stringResource(R.string.login_local_sheet_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedTextField(
            value = nameDraft,
            onValueChange = { nameDraft = it },
            label = { Text(stringResource(R.string.login_local_name_label)) },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Outlined.PersonOutline,
                    contentDescription = null
                )
            },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("local_display_name_input")
        )

        OutlinedTextField(
            value = keyDraft,
            onValueChange = { keyDraft = it },
            label = { Text(stringResource(R.string.login_local_key_label)) },
            placeholder = { Text(stringResource(R.string.api_key_input_placeholder)) },
            supportingText = { Text(stringResource(R.string.login_local_key_helper)) },
            singleLine = true,
            visualTransformation = if (showKey) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                IconButton(onClick = { showKey = !showKey }) {
                    Icon(
                        imageVector = if (showKey) {
                            Icons.Outlined.VisibilityOff
                        } else {
                            Icons.Outlined.Visibility
                        },
                        contentDescription = stringResource(R.string.api_key_toggle_visibility_cd)
                    )
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("local_api_key_input")
        )

        Button(
            onClick = {
                onSubmit(
                    nameDraft.trim().ifBlank { defaultName },
                    keyDraft.trim().takeIf { it.isNotEmpty() }
                )
            },
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .testTag("local_continue_submit_button")
        ) {
            Text(
                text = stringResource(R.string.login_local_submit),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
            )
        }
    }
}

@Composable
private fun OAuthSetupInstructionCard(packageName: String) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("oauth_setup_instruction_card"),
        shape = RoundedCornerShape(22.dp),
        color = AmberContainer,
        border = BorderStroke(1.dp, AmberWarn.copy(alpha = 0.45f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Settings,
                    contentDescription = null,
                    tint = AmberWarn,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.login_setup_title),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = AmberWarn
                )
            }

            Text(
                text = stringResource(R.string.login_setup_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            Text(
                text = stringResource(R.string.login_setup_step_1),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.login_setup_step_2, packageName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.login_setup_step_3),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.login_setup_step_4),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(2.dp))

            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Package Name", packageName))
                    copied = true
                },
                border = BorderStroke(1.dp, AmberWarn.copy(alpha = 0.5f)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("copy_package_name_button")
            ) {
                Icon(
                    imageVector = if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                    contentDescription = null,
                    tint = AmberWarn,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(
                        if (copied) R.string.login_package_copied else R.string.login_copy_package
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    color = AmberWarn
                )
            }
        }
    }
}

@Composable
private fun LoginFeatureRow(
    icon: ImageVector,
    tint: Color,
    text: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(tint.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp)
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

/**
 * Clean vector-drawn Google "G" mark using standard brand colors for the Sign in with Google button.
 */
@Composable
private fun GoogleGMark(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val strokeWidth = size.minDimension * 0.21f
        val inset = strokeWidth / 2f
        val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
        val topLeft = Offset(inset, inset)
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Butt)

        drawArc(
            color = Color(0xFF4285F4),
            startAngle = -10f,
            sweepAngle = 55f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = stroke
        )
        drawArc(
            color = Color(0xFF34A853),
            startAngle = 45f,
            sweepAngle = 95f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = stroke
        )
        drawArc(
            color = Color(0xFFFBBC05),
            startAngle = 140f,
            sweepAngle = 80f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = stroke
        )
        drawArc(
            color = Color(0xFFEA4335),
            startAngle = 220f,
            sweepAngle = 100f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = stroke
        )
        drawLine(
            color = Color(0xFF4285F4),
            start = Offset(size.width * 0.50f, size.height * 0.50f),
            end = Offset(size.width - inset, size.height * 0.50f),
            strokeWidth = strokeWidth * 0.92f
        )
    }
}

tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
