package com.example.ui.components

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.auth.AuthUserSession
import com.example.core.LiveAuthPrompt
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.CoralContainer
import com.example.ui.theme.CoralError
import com.example.ui.theme.EmeraldActive

/**
 * Compact top-bar Google account chip with avatar (HTTPS only), truncated name,
 * and dropdown menu for OAuth re-authorization, optional encrypted BYOK Gemini API key
 * fallback settings, and Sign Out / Switch Account.
 */
@Composable
fun UserProfileMenu(
    session: AuthUserSession,
    hasCustomApiKey: Boolean,
    onReauthorizeGoogle: () -> Unit,
    onOpenApiKeySettings: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val firstName = session.displayName.trim().substringBefore(' ').ifBlank { "Account" }
    val initials = remember(session.displayName, session.email) {
        val parts = session.displayName.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        when {
            parts.size >= 2 -> "${parts[0].first()}${parts[1].first()}".uppercase()
            parts.size == 1 -> parts[0].take(2).uppercase()
            session.email.isNotBlank() -> session.email.take(1).uppercase()
            else -> "U"
        }
    }

    val statusText = when {
        hasCustomApiKey -> stringResource(R.string.auth_mode_custom_key)
        session.isLocalSession -> stringResource(R.string.auth_mode_local_no_key)
        session.hasUsableAccessToken -> stringResource(R.string.auth_mode_oauth)
        else -> stringResource(R.string.auth_mode_oauth_expired)
    }
    val statusColor = when {
        hasCustomApiKey -> EmeraldActive
        session.isLocalSession -> AmberWarn
        session.hasUsableAccessToken -> MaterialTheme.colorScheme.primary
        else -> AmberWarn
    }

    Box(modifier = modifier) {
        Surface(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clip(RoundedCornerShape(999.dp))
                .clickable { menuExpanded = true }
                .testTag("user_profile_menu_button"),
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .padding(start = 6.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = initials,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (!session.photoUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = session.photoUrl,
                            contentDescription = stringResource(R.string.profile_avatar_cd),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
                Text(
                    text = firstName,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 100.dp)
                )
            }
        }

        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(
                modifier = Modifier
                    .widthIn(min = 230.dp, max = 280.dp)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = session.displayName,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (session.isLocalSession) {
                        stringResource(R.string.profile_local_badge)
                    } else {
                        session.email
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline)

            if (!session.isLocalSession) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.profile_reauth_google)) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onReauthorizeGoogle()
                    },
                    modifier = Modifier.testTag("menu_reauth_google")
                )
            }

            DropdownMenuItem(
                text = { Text(stringResource(R.string.profile_api_key_settings)) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Key,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                },
                onClick = {
                    menuExpanded = false
                    onOpenApiKeySettings()
                },
                modifier = Modifier.testTag("menu_api_key_settings")
            )

            DropdownMenuItem(
                text = {
                    Text(
                        text = stringResource(R.string.profile_sign_out),
                        color = CoralError
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.Logout,
                        contentDescription = null,
                        tint = CoralError
                    )
                },
                onClick = {
                    menuExpanded = false
                    onSignOut()
                },
                modifier = Modifier.testTag("menu_sign_out")
            )
        }
    }
}

/**
 * Inline recovery prompt displayed when the Gemini Live WebSocket handshake fails with
 * HTTP 401/403 or OAuth authorization expires, letting the user either retry/re-authorize
 * with Google or paste a Gemini API key as an encrypted fallback.
 */
@Composable
fun AuthRecoveryCard(
    prompt: LiveAuthPrompt,
    onRetryReauthorize: () -> Unit,
    onPasteApiKey: () -> Unit,
    onDismiss: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("auth_recovery_card"),
        shape = RoundedCornerShape(20.dp),
        color = CoralContainer,
        border = BorderStroke(1.dp, CoralError.copy(alpha = 0.5f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Outlined.Security,
                    contentDescription = null,
                    tint = CoralError,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (prompt.httpCode > 0) {
                        stringResource(R.string.auth_recovery_title, prompt.httpCode)
                    } else {
                        stringResource(R.string.auth_recovery_title_generic)
                    },
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = CoralError,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.auth_recovery_dismiss_cd),
                        tint = CoralError,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Text(
                text = prompt.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(end = 8.dp)
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onRetryReauthorize,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CoralError,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("auth_recovery_reauth_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.auth_recovery_reauth),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    onClick = onPasteApiKey,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, CoralError.copy(alpha = 0.55f)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("auth_recovery_api_key_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Key,
                        contentDescription = null,
                        tint = CoralError,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.auth_recovery_paste_key),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = CoralError,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * Optional BYOK dialog allowing the user to store a custom Gemini API key
 * encrypted locally via Android Keystore, or switch back to Google OAuth Bearer auth.
 */
@Composable
fun ApiKeySettingsDialog(
    hasCustomApiKey: Boolean,
    onSaveKey: (String) -> Boolean,
    onClearKey: () -> Unit,
    onDismiss: () -> Unit
) {
    var draftKey by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var inlineError by remember { mutableStateOf<String?>(null) }
    val emptyErrorText = stringResource(R.string.api_key_empty_error)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Key,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.api_key_dialog_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.api_key_dialog_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Text(
                    text = stringResource(
                        if (hasCustomApiKey) R.string.api_key_status_custom else R.string.api_key_status_default
                    ),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = if (hasCustomApiKey) EmeraldActive else MaterialTheme.colorScheme.primary
                )

                OutlinedTextField(
                    value = draftKey,
                    onValueChange = {
                        draftKey = it
                        inlineError = null
                    },
                    label = { Text(stringResource(R.string.api_key_input_label)) },
                    placeholder = { Text(stringResource(R.string.api_key_input_placeholder)) },
                    singleLine = true,
                    isError = inlineError != null,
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
                        .testTag("custom_api_key_input")
                )

                if (inlineError != null) {
                    Text(
                        text = inlineError.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = CoralError
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val saved = onSaveKey(draftKey)
                    if (saved) {
                        onDismiss()
                    } else {
                        inlineError = emptyErrorText
                    }
                },
                modifier = Modifier.testTag("save_api_key_button")
            ) {
                Text(stringResource(R.string.api_key_save))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (hasCustomApiKey) {
                    TextButton(
                        onClick = {
                            onClearKey()
                            onDismiss()
                        },
                        modifier = Modifier.testTag("clear_api_key_button")
                    ) {
                        Text(stringResource(R.string.api_key_clear))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.api_key_cancel))
                }
            }
        }
    )
}
