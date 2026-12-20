package com.example.ai

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.auth.GeminiAuthCredential
import com.example.core.AgentActionType
import com.example.core.ScreenAction
import com.example.core.UiNodeSnapshot
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class AgentPlan(
    val reply: String,
    val action: ScreenAction?
)

/**
 * Direct Gemini REST API planner (v1beta generateContent) using either the signed-in Google
 * OAuth 2.0 Bearer token header or an optional encrypted BYOK Gemini API key fallback.
 * Never logs access tokens, API keys, or authenticated request URLs.
 */
class GeminiAgentPlanner(
    private val authProvider: () -> GeminiAuthCredential = { GeminiAuthCredential.None }
) {

    companion object {
        private const val TAG = "VoxPilotPlanner"
        private const val API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
        private const val PRIMARY_MODEL = "gemini-4-hydrogen"
        private const val BACKUP_MODEL = "gemini-3.5-flash-lite"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private const val AGENT_ROLE =
            "You are VoxPilot, a concise Android voice and screen assistant. " +
                "Inspect any attached screenshot and the compact JSON array of visible accessibility nodes. " +
                "Answer in one or two brief spoken sentences and propose at most one device action. " +
                "Prefer CLICK_BY_ID with the exact node id when clicking a listed element; otherwise use TAP with normalized coordinates (0.0..1.0). " +
                "To scroll down, swipe from y=0.78 to endY=0.25 at x=0.5. " +
                "To scroll up, swipe from y=0.28 to endY=0.78 at x=0.5. " +
                "For TYPE_TEXT, set submit=true only when the user wants to submit/search immediately. " +
                "Use NONE when only answering a question. " +
                "Use BACK, HOME, RECENTS, NOTIFICATIONS, or LOCK_SCREEN for system navigation and locking or turning off the screen. " +
                "Only target elements visible in the supplied screen image or node list."
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15L, TimeUnit.SECONDS)
        .readTimeout(30L, TimeUnit.SECONDS)
        .writeTimeout(20L, TimeUnit.SECONDS)
        .build()

    suspend fun planNextAction(
        userCommand: String,
        screenshot: Bitmap?,
        activePackage: String,
        uiNodes: List<UiNodeSnapshot>,
        includeNodes: Boolean,
        compactTreeJson: String? = null,
        onStreamChunk: (String) -> Unit = {}
    ): AgentPlan = withContext(Dispatchers.IO) {
        val credential = authProvider()
        if (credential is GeminiAuthCredential.None) {
            throw IllegalStateException(
                "Authorize with Google or add a Gemini API key in API Key Settings before sending commands."
            )
        }

        val nodeBlock = when {
            !includeNodes -> "(Accessibility elements disabled)"
            !compactTreeJson.isNullOrBlank() && compactTreeJson != "[]" -> compactTreeJson
            uiNodes.isNotEmpty() -> uiNodes.take(60).joinToString("\n") { it.toPromptLine() }
            else -> "(No accessibility elements supplied)"
        }

        val prompt = buildString {
            appendLine("Command: $userCommand")
            if (activePackage.isNotBlank()) {
                appendLine("App package: $activePackage")
            }
            appendLine("Screen elements (compact JSON):")
            appendLine(nodeBlock)
        }

        val bodyJson = buildRequestBody(prompt, screenshot)
        val rawText = try {
            executeGenerateContent(PRIMARY_MODEL, credential, bodyJson)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (primaryErr: TransientApiException) {
            Log.w(TAG, "Primary planner hit transient error (${primaryErr.code}); trying backup model")
            executeGenerateContent(BACKUP_MODEL, credential, bodyJson)
        }

        if (rawText.isBlank()) {
            throw IllegalStateException("The planner returned an empty result.")
        }
        onStreamChunk(rawText)
        decodePlan(rawText)
    }

    private class TransientApiException(val code: Int, message: String) : IOException(message)

    private fun executeGenerateContent(
        model: String,
        credential: GeminiAuthCredential,
        requestJson: String
    ): String {
        val requestBuilder = when (credential) {
            is GeminiAuthCredential.OAuthBearer -> Request.Builder()
                .url("$API_BASE/$model:generateContent")
                .addHeader("Authorization", "Bearer ${credential.accessToken}")

            is GeminiAuthCredential.ApiKey -> Request.Builder()
                .url("$API_BASE/$model:generateContent?key=${credential.apiKey}")

            GeminiAuthCredential.None -> throw IllegalStateException("No Gemini credential available.")
        }
        val secretToRedact = when (credential) {
            is GeminiAuthCredential.OAuthBearer -> credential.accessToken
            is GeminiAuthCredential.ApiKey -> credential.apiKey
            GeminiAuthCredential.None -> ""
        }
        val request = requestBuilder
            .post(requestJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val errMsg = extractErrorMessage(rawBody, secretToRedact)
                    .ifBlank { "Gemini API error (HTTP ${response.code})" }
                if (response.code in listOf(429, 500, 503, 504)) {
                    throw TransientApiException(response.code, errMsg)
                }
                throw IOException(errMsg)
            }

            val root = JSONObject(rawBody)
            val candidates = root.optJSONArray("candidates") ?: return ""
            val first = candidates.optJSONObject(0) ?: return ""
            val parts = first.optJSONObject("content")?.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val text = parts.optJSONObject(i)?.optString("text").orEmpty()
                if (text.isNotEmpty()) sb.append(text)
            }
            return sb.toString()
        }
    }

    private fun buildRequestBody(prompt: String, screenshot: Bitmap?): String {
        val parts = JSONArray().apply {
            if (screenshot != null && !screenshot.isRecycled) {
                val out = ByteArrayOutputStream()
                screenshot.compress(Bitmap.CompressFormat.JPEG, 76, out)
                val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                put(JSONObject().put("inlineData", JSONObject().apply {
                    put("mimeType", "image/jpeg")
                    put("data", b64)
                }))
            }
            put(JSONObject().put("text", prompt))
        }

        val schema = JSONObject().apply {
            put("type", "OBJECT")
            put("properties", JSONObject().apply {
                put("reply", JSONObject().apply {
                    put("type", "STRING")
                    put("description", "Brief spoken reply to the user")
                })
                put("actionType", JSONObject().apply {
                    put("type", "STRING")
                    put("enum", JSONArray(listOf(
                        "NONE", "CLICK_BY_ID", "TAP", "SWIPE", "TYPE_TEXT",
                        "BACK", "HOME", "RECENTS", "NOTIFICATIONS", "LOCK_SCREEN"
                    )))
                    put("description", "Single Android action to execute")
                })
                put("nodeId", JSONObject().put("type", "STRING"))
                put("x", JSONObject().put("type", "NUMBER"))
                put("y", JSONObject().put("type", "NUMBER"))
                put("endX", JSONObject().put("type", "NUMBER"))
                put("endY", JSONObject().put("type", "NUMBER"))
                put("text", JSONObject().put("type", "STRING"))
                put("submit", JSONObject().put("type", "BOOLEAN"))
                put("targetLabel", JSONObject().put("type", "STRING"))
                put("reason", JSONObject().put("type", "STRING"))
            })
            put("required", JSONArray(listOf("reply", "actionType")))
        }

        return JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", AGENT_ROLE)))
            })
            put("contents", JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", parts)
                }
            ))
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("responseSchema", schema)
                put("maxOutputTokens", 1024)
            })
        }.toString()
    }

    private fun extractErrorMessage(rawBody: String, apiKey: String): String {
        val parsed = runCatching {
            JSONObject(rawBody).optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault("")
        return if (apiKey.isNotEmpty()) parsed.replace(apiKey, "[REDACTED]") else parsed
    }

    private fun decodePlan(rawJson: String): AgentPlan {
        val obj = JSONObject(rawJson)
        val reply = obj.optString("reply", "").ifBlank { "Analysis complete." }
        val type = AgentActionType.fromRaw(obj.optString("actionType", "NONE"))
        val action = if (type == AgentActionType.NONE) {
            null
        } else {
            ScreenAction(
                type = type,
                x = obj.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f),
                y = obj.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f),
                endX = obj.optDouble("endX", 0.5).toFloat().coerceIn(0f, 1f),
                endY = obj.optDouble("endY", 0.25).toFloat().coerceIn(0f, 1f),
                text = obj.optString("text", ""),
                nodeId = obj.optString("nodeId", ""),
                submit = obj.optBoolean("submit", false),
                targetLabel = obj.optString("targetLabel", ""),
                reason = obj.optString("reason", ""),
                normalizedCoordinates = true
            )
        }
        return AgentPlan(reply = reply, action = action)
    }
}
