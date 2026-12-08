package com.example.audio

import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class VoiceRtcTokenResponse(
    val token: String,
    val appId: String,
    val roomId: String,
    val userAccount: String,
    val expiresInSeconds: Long
)

class VoiceTokenClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    suspend fun fetchVoiceToken(
        roomId: String,
        firebaseIdToken: String
    ): Result<VoiceRtcTokenResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val baseUrl = BuildConfig.VOICE_TOKEN_SERVER_URL.trim().trimEnd('/')
            if (baseUrl.isEmpty() || baseUrl == "YOUR_VOICE_TOKEN_SERVER_URL") {
                throw IllegalStateException("VOICE_TOKEN_SERVER_URL is not configured.")
            }
            val bodyJson = JSONObject().put("roomId", roomId).toString()
            val request = Request.Builder()
                .url("$baseUrl/api/voice/token")
                .header("Authorization", "Bearer $firebaseIdToken")
                .header("Content-Type", "application/json")
                .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val serverMsg = runCatching { JSONObject(raw).optString("error") }.getOrNull()
                    throw IllegalStateException(
                        serverMsg?.takeIf { it.isNotBlank() }
                            ?: "Voice token request failed (${response.code})."
                    )
                }
                val json = JSONObject(raw)
                VoiceRtcTokenResponse(
                    token = json.getString("token"),
                    appId = json.optString("appId").ifBlank { BuildConfig.AGORA_APP_ID },
                    roomId = json.optString("roomId", roomId),
                    userAccount = json.getString("userAccount"),
                    expiresInSeconds = json.optLong("expiresInSeconds", 3600L)
                )
            }
        }
    }
}
