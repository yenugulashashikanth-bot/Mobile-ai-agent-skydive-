package com.example.auth

import android.accounts.Account
import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import com.example.BuildConfig
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Credential resolved for Gemini Live API v1beta & REST planner requests.
 * Custom [toString] implementations always redact secrets so credentials never leak to logs.
 */
sealed interface GeminiAuthCredential {
    data class OAuthBearer(val accessToken: String) : GeminiAuthCredential {
        override fun toString(): String = "OAuthBearer(token=[REDACTED])"
    }

    data class ApiKey(val apiKey: String) : GeminiAuthCredential {
        override fun toString(): String = "ApiKey(key=[REDACTED])"
    }

    data object None : GeminiAuthCredential
}

/**
 * Outcome returned when silently requesting or refreshing a Google OAuth 2.0 access token.
 */
sealed interface TokenRefreshResult {
    data class Refreshed(val accessToken: String, val expiryMs: Long) : TokenRefreshResult {
        override fun toString(): String = "Refreshed(token=[REDACTED], expiryMs=$expiryMs)"
    }

    data class ResolutionRequired(val pendingIntent: PendingIntent) : TokenRefreshResult
    data class Failed(val message: String) : TokenRefreshResult
}

/**
 * Authenticated Google user profile & OAuth session persisted encrypted on-device.
 * Custom [toString] redacts both [accessToken] and [idToken] so secrets never leak into logs.
 */
data class AuthUserSession(
    val displayName: String,
    val email: String,
    val photoUrl: String?,
    val accessToken: String?,
    val tokenExpiryMs: Long,
    val idToken: String? = null,
    val isLocalSession: Boolean = false
) {
    val isAccessTokenExpired: Boolean
        get() = isLocalSession || accessToken.isNullOrBlank() || System.currentTimeMillis() >= (tokenExpiryMs - TOKEN_EXPIRY_BUFFER_MS)

    val hasUsableAccessToken: Boolean
        get() = !isLocalSession && !accessToken.isNullOrBlank() && !isAccessTokenExpired

    override fun toString(): String =
        "AuthUserSession(displayName='$displayName', email='$email', isLocal=$isLocalSession, " +
            "hasPhoto=${photoUrl != null}, hasAccessToken=${!accessToken.isNullOrBlank()}, " +
            "tokenExpired=$isAccessTokenExpired, accessToken=[REDACTED], idToken=[REDACTED])"

    companion object {
        const val TOKEN_EXPIRY_BUFFER_MS = 5L * 60L * 1000L
        const val LOCAL_PROFILE_EMAIL = "local@device"
    }
}

/**
 * Manages persistent Google Sign-In identity, OAuth 2.0 access tokens for the Gemini Live API,
 * token expiry/refresh, local/BYOK fallback profiles, and optional user-provided Gemini API keys
 * encrypted at rest using an Android Keystore AES-256-GCM symmetric key.
 *
 * Cloud Console OAuth Alignment Notes:
 * - Both the Android OAuth 2.0 client (package `com.aistudio.voxpilot.kxrqmt` + current APK SHA-1
 *   signing certificate fingerprint) and the Web OAuth 2.0 client (`GOOGLE_WEB_CLIENT_ID` set in
 *   AI Studio Secrets) MUST belong to the **exact same Google Cloud project**.
 * - A mismatch in project, package name, or SHA-1 can cause Credential Manager to return
 *   `NoCredentialException` or a developer/OAuth error even when a Google account exists on device.
 * - Enable the Generative Language API and add `https://www.googleapis.com/auth/generative-language`
 *   to the OAuth consent screen (and add test users if the consent screen is in Testing mode).
 *
 * Logging Policy:
 * - Log ONLY exception class names or error type codes (never accessToken, idToken, email, or keys).
 * - Compatible natively with minSdk 26+ (no deprecated security-crypto dependency).
 * - Restricts profile avatar URLs to HTTPS only.
 */
class AuthSessionManager private constructor(context: Context) {

    companion object {
        private const val TAG = "AuthSessionManager"
        private const val PREFS_NAME = "voxpilot_auth_vault"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "voxpilot_session_aes256_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val IV_SEPARATOR = ":"

        private const val PREF_DISPLAY_NAME = "enc_display_name"
        private const val PREF_EMAIL = "enc_email"
        private const val PREF_PHOTO_URL = "enc_photo_url"
        private const val PREF_ID_TOKEN = "enc_id_token"
        private const val PREF_ACCESS_TOKEN = "enc_access_token"
        private const val PREF_TOKEN_EXPIRY = "enc_token_expiry_ms"
        private const val PREF_IS_LOCAL_SESSION = "enc_is_local_session"
        private const val PREF_CUSTOM_API_KEY = "enc_custom_gemini_api_key"

        private const val WEB_CLIENT_ID_PLACEHOLDER = "GOOGLE_WEB_CLIENT_ID_DEFAULT_VALUE"
        private const val API_KEY_PLACEHOLDER = "GEMINI_API_KEY_DEFAULT_VALUE"

        const val GEMINI_OAUTH_SCOPE = "https://www.googleapis.com/auth/generative-language"
        const val DEFAULT_OAUTH_TOKEN_TTL_MS = 55L * 60L * 1000L // Conservative 55-minute TTL for 1h tokens

        @Volatile
        private var instance: AuthSessionManager? = null

        fun getInstance(context: Context): AuthSessionManager =
            instance ?: synchronized(this) {
                instance ?: AuthSessionManager(context.applicationContext).also { instance = it }
            }

        fun sanitizePhotoUrl(rawUrl: String?): String? {
            val trimmed = rawUrl?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
            return if (uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) {
                trimmed
            } else {
                null
            }
        }

        fun isWebClientIdConfigured(rawClientId: String = BuildConfig.GOOGLE_WEB_CLIENT_ID): Boolean {
            val cleaned = rawClientId.trim()
            return cleaned.isNotEmpty() && cleaned != WEB_CLIENT_ID_PLACEHOLDER
        }

        fun isRealApiKey(rawKey: String?): Boolean {
            val cleaned = rawKey?.trim().orEmpty()
            return cleaned.isNotEmpty() && cleaned != API_KEY_PLACEHOLDER
        }

        fun buildAuthorizationRequest(email: String? = null): AuthorizationRequest {
            val builder = AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope(GEMINI_OAUTH_SCOPE)))
            val trimmedEmail = email?.trim().orEmpty()
            if (trimmedEmail.isNotEmpty()) {
                builder.setAccount(Account(trimmedEmail, "com.google"))
            }
            return builder.build()
        }
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _session = MutableStateFlow<AuthUserSession?>(null)
    val session: StateFlow<AuthUserSession?> = _session.asStateFlow()

    private val _hasCustomApiKey = MutableStateFlow(false)
    val hasCustomApiKey: StateFlow<Boolean> = _hasCustomApiKey.asStateFlow()

    val isSignedIn: Boolean
        get() = _session.value != null

    init {
        _session.value = loadSessionFromVault()
        _hasCustomApiKey.value = isRealApiKey(decryptValue(prefs.getString(PREF_CUSTOM_API_KEY, null)))
    }

    fun saveSession(
        displayName: String,
        email: String,
        photoUrl: String?,
        accessToken: String?,
        tokenExpiryMs: Long = if (!accessToken.isNullOrBlank()) {
            System.currentTimeMillis() + DEFAULT_OAUTH_TOKEN_TTL_MS
        } else {
            0L
        },
        idToken: String? = null
    ) {
        val safeName = displayName.trim().ifBlank { email.substringBefore('@').ifBlank { "User" } }
        val safeEmail = email.trim()
        val safePhotoUrl = sanitizePhotoUrl(photoUrl)
        val cleanedAccessToken = accessToken?.trim()?.takeIf { it.isNotEmpty() }
        val cleanedIdToken = idToken?.trim()?.takeIf { it.isNotEmpty() }
        if (safeEmail.isEmpty()) {
            Log.w(TAG, "Ignoring incomplete sign-in session payload")
            return
        }

        val encName = encryptValue(safeName)
        val encEmail = encryptValue(safeEmail)
        val encPhoto = safePhotoUrl?.let { encryptValue(it) }
        val encAccess = cleanedAccessToken?.let { encryptValue(it) }
        val encId = cleanedIdToken?.let { encryptValue(it) }
        val safeExpiry = if (cleanedAccessToken != null) tokenExpiryMs else 0L
        val encExpiry = encryptValue(safeExpiry.toString())

        if (encName == null || encEmail == null || encExpiry == null) {
            Log.e(TAG, "Failed encrypting session payload with Android Keystore")
            return
        }

        prefs.edit().apply {
            putString(PREF_DISPLAY_NAME, encName)
            putString(PREF_EMAIL, encEmail)
            putString(PREF_TOKEN_EXPIRY, encExpiry)
            encryptValue("false")?.let { putString(PREF_IS_LOCAL_SESSION, it) }
            if (encPhoto != null) putString(PREF_PHOTO_URL, encPhoto) else remove(PREF_PHOTO_URL)
            if (encAccess != null) putString(PREF_ACCESS_TOKEN, encAccess) else remove(PREF_ACCESS_TOKEN)
            if (encId != null) putString(PREF_ID_TOKEN, encId) else remove(PREF_ID_TOKEN)
            apply()
        }

        _session.value = AuthUserSession(
            displayName = safeName,
            email = safeEmail,
            photoUrl = safePhotoUrl,
            accessToken = cleanedAccessToken,
            tokenExpiryMs = safeExpiry,
            idToken = cleanedIdToken,
            isLocalSession = false
        )
    }

    /**
     * Saves an on-device local profile (for clean/de-Googled devices or pre-OAuth testing)
     * and optionally stores a user-supplied Gemini API key encrypted via Android Keystore.
     */
    fun saveLocalSession(displayName: String, customApiKey: String? = null) {
        val safeName = displayName.trim().ifBlank { "Local User" }
        val encName = encryptValue(safeName)
        val encEmail = encryptValue(AuthUserSession.LOCAL_PROFILE_EMAIL)
        val encExpiry = encryptValue("0")
        val encLocal = encryptValue("true")
        if (encName == null || encEmail == null || encExpiry == null || encLocal == null) {
            Log.e(TAG, "Failed encrypting local profile with Android Keystore")
            return
        }

        prefs.edit().apply {
            putString(PREF_DISPLAY_NAME, encName)
            putString(PREF_EMAIL, encEmail)
            putString(PREF_TOKEN_EXPIRY, encExpiry)
            putString(PREF_IS_LOCAL_SESSION, encLocal)
            remove(PREF_PHOTO_URL)
            remove(PREF_ACCESS_TOKEN)
            remove(PREF_ID_TOKEN)
            apply()
        }

        if (!customApiKey.isNullOrBlank()) {
            saveCustomApiKey(customApiKey)
        }

        _session.value = AuthUserSession(
            displayName = safeName,
            email = AuthUserSession.LOCAL_PROFILE_EMAIL,
            photoUrl = null,
            accessToken = null,
            tokenExpiryMs = 0L,
            idToken = null,
            isLocalSession = true
        )
    }

    fun updateAccessToken(
        accessToken: String,
        tokenExpiryMs: Long = System.currentTimeMillis() + DEFAULT_OAUTH_TOKEN_TTL_MS
    ) {
        val current = _session.value ?: return
        val cleaned = accessToken.trim()
        if (cleaned.isEmpty()) return
        val encAccess = encryptValue(cleaned) ?: return
        val encExpiry = encryptValue(tokenExpiryMs.toString()) ?: return

        prefs.edit()
            .putString(PREF_ACCESS_TOKEN, encAccess)
            .putString(PREF_TOKEN_EXPIRY, encExpiry)
            .apply()

        _session.value = current.copy(
            accessToken = cleaned,
            tokenExpiryMs = tokenExpiryMs
        )
    }

    fun clearSession() {
        prefs.edit().apply {
            remove(PREF_DISPLAY_NAME)
            remove(PREF_EMAIL)
            remove(PREF_PHOTO_URL)
            remove(PREF_ID_TOKEN)
            remove(PREF_ACCESS_TOKEN)
            remove(PREF_TOKEN_EXPIRY)
            remove(PREF_IS_LOCAL_SESSION)
            apply()
        }
        _session.value = null
    }

    /**
     * Revokes the cached OAuth access token via Play Services AuthorizationClient,
     * clears Credential Manager state, and wipes the encrypted local session vault.
     */
    suspend fun revokeAndClear(context: Context) {
        val staleToken = _session.value?.accessToken
        if (!staleToken.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                runCatching {
                    GoogleAuthUtil.clearToken(context.applicationContext, staleToken)
                }
            }
        }
        runCatching {
            CredentialManager.create(context)
                .clearCredentialState(ClearCredentialStateRequest())
        }
        clearSession()
    }

    /**
     * Attempts a silent OAuth 2.0 access token refresh via Google Identity Services
     * AuthorizationClient. If interactive consent is required, returns
     * [TokenRefreshResult.ResolutionRequired] so the UI can launch the consent sheet.
     */
    suspend fun refreshAccessTokenSilently(
        context: Context,
        forceClearToken: Boolean = false
    ): TokenRefreshResult {
        val current = _session.value ?: return TokenRefreshResult.Failed("Not signed in with Google.")
        if (current.isLocalSession) {
            return TokenRefreshResult.Failed("Using local profile — paste a Gemini API key or sign in with Google.")
        }
        val authClient = Identity.getAuthorizationClient(context)

        if (forceClearToken && !current.accessToken.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                runCatching {
                    GoogleAuthUtil.clearToken(context.applicationContext, current.accessToken)
                }
            }
        }

        return try {
            val result = authClient.authorize(buildAuthorizationRequest(current.email)).awaitTask()
            if (result.hasResolution()) {
                val pendingIntent = result.pendingIntent
                if (pendingIntent != null) {
                    TokenRefreshResult.ResolutionRequired(pendingIntent)
                } else {
                    TokenRefreshResult.Failed("Google authorization requires confirmation.")
                }
            } else {
                val freshToken = result.accessToken?.trim().orEmpty()
                if (freshToken.isNotEmpty()) {
                    val expiryMs = System.currentTimeMillis() + DEFAULT_OAUTH_TOKEN_TTL_MS
                    updateAccessToken(freshToken, expiryMs)
                    TokenRefreshResult.Refreshed(freshToken, expiryMs)
                } else {
                    TokenRefreshResult.Failed("Google did not return an OAuth access token.")
                }
            }
        } catch (_: Exception) {
            TokenRefreshResult.Failed("Could not refresh Google OAuth token. Please re-authorize.")
        }
    }

    fun saveCustomApiKey(rawKey: String): Boolean {
        val cleaned = rawKey.trim()
        if (!isRealApiKey(cleaned)) return false
        val encrypted = encryptValue(cleaned) ?: return false
        prefs.edit().putString(PREF_CUSTOM_API_KEY, encrypted).apply()
        _hasCustomApiKey.value = true
        return true
    }

    fun clearCustomApiKey() {
        prefs.edit().remove(PREF_CUSTOM_API_KEY).apply()
        _hasCustomApiKey.value = false
    }

    /**
     * Resolves the active credential for Gemini Live WebSocket & REST requests:
     * 1. Explicit encrypted custom BYOK Gemini API key (if user configured one as fallback).
     * 2. Signed-in user's Google OAuth 2.0 access token (`Authorization: Bearer <token>`).
     * 3. [GeminiAuthCredential.None] when neither is available (prompts user to re-authorize or paste key).
     */
    fun resolveAuthCredential(): GeminiAuthCredential {
        val customKey = decryptValue(prefs.getString(PREF_CUSTOM_API_KEY, null))?.trim().orEmpty()
        if (isRealApiKey(customKey)) {
            return GeminiAuthCredential.ApiKey(customKey)
        }
        val token = _session.value?.accessToken?.trim().orEmpty()
        if (token.isNotEmpty()) {
            return GeminiAuthCredential.OAuthBearer(token)
        }
        return GeminiAuthCredential.None
    }

    private fun loadSessionFromVault(): AuthUserSession? {
        val encEmail = prefs.getString(PREF_EMAIL, null) ?: return null
        val encName = prefs.getString(PREF_DISPLAY_NAME, null)
        val encPhoto = prefs.getString(PREF_PHOTO_URL, null)
        val encAccess = prefs.getString(PREF_ACCESS_TOKEN, null)
        val encExpiry = prefs.getString(PREF_TOKEN_EXPIRY, null)
        val encId = prefs.getString(PREF_ID_TOKEN, null)

        val email = decryptValue(encEmail)?.trim().orEmpty()
        if (email.isEmpty()) {
            // Keystore key invalidated or vault unreadable; reset cleanly.
            clearSession()
            return null
        }

        val name = decryptValue(encName)?.trim().orEmpty()
            .ifBlank { email.substringBefore('@').ifBlank { "User" } }
        val photo = sanitizePhotoUrl(decryptValue(encPhoto))
        val accessToken = decryptValue(encAccess)?.trim()?.takeIf { it.isNotEmpty() }
        val tokenExpiryMs = decryptValue(encExpiry)?.toLongOrNull() ?: 0L
        val idToken = decryptValue(encId)?.trim()?.takeIf { it.isNotEmpty() }
        val isLocal = decryptValue(prefs.getString(PREF_IS_LOCAL_SESSION, null)).equals("true", ignoreCase = true) ||
            email == AuthUserSession.LOCAL_PROFILE_EMAIL

        return AuthUserSession(
            displayName = name,
            email = email,
            photoUrl = photo,
            accessToken = if (isLocal) null else accessToken,
            tokenExpiryMs = if (isLocal) 0L else tokenExpiryMs,
            idToken = if (isLocal) null else idToken,
            isLocalSession = isLocal
        )
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encryptValue(plaintext: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val encryptedBytes = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val payload = Base64.encodeToString(encryptedBytes, Base64.NO_WRAP)
        "$iv$IV_SEPARATOR$payload"
    }.onFailure {
        Log.e(TAG, "Vault encryption failed")
    }.getOrNull()

    private fun decryptValue(stored: String?): String? {
        if (stored.isNullOrBlank()) return null
        val separatorIndex = stored.indexOf(IV_SEPARATOR)
        if (separatorIndex <= 0 || separatorIndex >= stored.lastIndex) return null
        return runCatching {
            val iv = Base64.decode(stored.substring(0, separatorIndex), Base64.NO_WRAP)
            val ciphertext = Base64.decode(stored.substring(separatorIndex + 1), Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        }.onFailure {
            Log.w(TAG, "Vault decryption failed; value may be stale")
        }.getOrNull()
    }
}

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { exception ->
        if (cont.isActive) cont.resumeWithException(exception)
    }
    addOnCanceledListener {
        cont.cancel()
    }
}
