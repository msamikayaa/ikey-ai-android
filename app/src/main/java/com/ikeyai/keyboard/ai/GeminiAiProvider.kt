package com.ikeyai.keyboard.ai

import com.ikeyai.keyboard.data.KeyboardPreferences
import com.ikeyai.keyboard.net.Http
import com.ikeyai.keyboard.net.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

/**
 * Google Gemini (AI Studio free tier) REST provider.
 * - API key is sent in the `x-goog-api-key` header (never in the URL).
 * - On HTTP 404 (model retired) an available flash/flash-lite model is discovered via
 *   `GET /v1beta/models`, saved to prefs and the request is retried once.
 */
class GeminiAiProvider(
    private val prefs: KeyboardPreferences,
    private val client: OkHttpClient = Http.textClient
) : AiProvider {

    override val type: AiProviderType = AiProviderType.GEMINI

    override suspend fun process(request: AiRequest): AiResult {
        val apiKey = prefs.geminiApiKey
        if (apiKey.isBlank()) {
            return AiResult.Error("Gemini API anahtarı ayarlı değil. iKey AI uygulamasından ekleyin.")
        }
        return generate(apiKey, PromptBuilder.SYSTEM_PROMPT, PromptBuilder.buildUserPrompt(request))
    }

    /**
     * One generateContent round trip (with the retries described in the class doc).
     * Success.outputText is already passed through [PromptBuilder.cleanModelOutput].
     */
    suspend fun generate(
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        model: String = prefs.geminiModel,
        maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
        temperature: Double = 0.3,
        httpClient: OkHttpClient = client,
        allowDiscovery: Boolean = true,
        retryServerErrors: Boolean = true
    ): AiResult = withContext(Dispatchers.IO) {
        generateInternal(
            apiKey, systemPrompt, userPrompt, model, maxOutputTokens, temperature,
            httpClient, allowDiscovery, retryServerErrors
        )
    }

    private suspend fun generateInternal(
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        model: String,
        maxOutputTokens: Int,
        temperature: Double,
        httpClient: OkHttpClient,
        allowDiscovery: Boolean,
        retryServerErrors: Boolean
    ): AiResult {
        var currentModel = model.trim().removePrefix("models/").ifEmpty { KeyboardPreferences.DEFAULT_GEMINI_MODEL }
        val savesToPrefs = currentModel == prefs.geminiModel
        var thinking = true
        var serverRetried = false
        var discovered = false
        var note: String? = null

        for (attemptNo in 0 until MAX_ATTEMPTS) {
            val reply = try {
                post(apiKey, currentModel, systemPrompt, userPrompt, maxOutputTokens, temperature, thinking, httpClient)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return AiErrors.fromException(e)
            }

            if (reply.code in 200..299) {
                val parsed = try {
                    parseGenerateResponse(reply.body)
                } catch (e: JSONException) {
                    AiResult.Error(AiErrors.MSG_BAD_RESPONSE)
                }
                return if (parsed is AiResult.Success && note != null) parsed.copy(note = note) else parsed
            }

            val lower = reply.body.lowercase(Locale.ROOT)
            if (reply.code == 400 && thinking && thinkingLevelFor(currentModel) != null && lower.contains("thinking")) {
                thinking = false // model does not accept thinkingConfig -> retry once without it
                continue
            }
            if (reply.code == 404) {
                if (allowDiscovery && !discovered) {
                    discovered = true
                    val found = discoverModel(apiKey, exclude = currentModel, httpClient = httpClient)
                    if (found != null) {
                        if (savesToPrefs) prefs.geminiModel = found
                        note = "✦ Gemini modeli güncellendi: $found"
                        currentModel = found
                        thinking = true
                        continue
                    }
                }
                return AiResult.Error(
                    "Model bulunamadı veya kaldırıldı ($currentModel). Ayarlardan güncel model seçin.",
                    404
                )
            }
            if (retryServerErrors && !serverRetried && AiErrors.isRetryableServerError(reply.code)) {
                serverRetried = true
                delay(AiErrors.SERVER_RETRY_DELAY_MS)
                continue
            }
            return AiErrors.fromHttp("Gemini", reply.code, reply.body, reply.retryAfter)
        }
        return AiResult.Error(AiErrors.MSG_SERVER_BUSY)
    }

    private data class HttpReply(val code: Int, val body: String, val retryAfter: String?)

    private suspend fun post(
        apiKey: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        maxOutputTokens: Int,
        temperature: Double,
        thinking: Boolean,
        httpClient: OkHttpClient
    ): HttpReply {
        val url = HttpUrl.Builder()
            .scheme("https")
            .host(HOST)
            .addPathSegments("v1beta/models")
            .addPathSegment("$model:generateContent")
            .build()

        val generationConfig = JSONObject()
            .put("temperature", temperature)
            .put("maxOutputTokens", maxOutputTokens)
        if (thinking) {
            thinkingLevelFor(model)?.let { level ->
                generationConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", level))
            }
        }

        val payload = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                )
            )
            .put("generationConfig", generationConfig)

        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .header("User-Agent", Http.USER_AGENT)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return httpClient.newCall(request).await().use { resp ->
            HttpReply(resp.code, resp.body?.string().orEmpty(), resp.header("retry-after"))
        }
    }

    /**
     * Text-capable models (generateContent) available to this key, best keyboard candidates
     * first (flash-lite, then flash; pro/image/tts/embedding/live are skipped).
     */
    suspend fun listModels(
        apiKey: String = prefs.geminiApiKey,
        httpClient: OkHttpClient = client
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        listModelsInternal(apiKey, httpClient)
    }

    private suspend fun listModelsInternal(apiKey: String, httpClient: OkHttpClient): Result<List<String>> {
        if (apiKey.isBlank()) return Result.failure(IOException("Gemini API anahtarı ayarlı değil."))
        return try {
            val url = HttpUrl.Builder()
                .scheme("https")
                .host(HOST)
                .addPathSegments("v1beta/models")
                .addQueryParameter("pageSize", "1000")
                .build()
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .header("User-Agent", Http.USER_AGENT)
                .get()
                .build()
            httpClient.newCall(request).await().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Result.failure(IOException(AiErrors.fromHttp("Gemini", resp.code, body, resp.header("retry-after")).message))
                } else {
                    Result.success(rankModels(parseModelNames(body)))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(IOException(AiErrors.messageFor(e)))
        }
    }

    private suspend fun discoverModel(apiKey: String, exclude: String, httpClient: OkHttpClient): String? {
        val list = listModelsInternal(apiKey, httpClient).getOrNull() ?: return null
        return list.firstOrNull { it != exclude }
    }

    companion object {
        private const val HOST = "generativelanguage.googleapis.com"
        private const val MAX_ATTEMPTS = 4
        const val DEFAULT_MAX_OUTPUT_TOKENS = 2048
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val SAFETY_REASONS = setOf("SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "RECITATION", "IMAGE_SAFETY")
        private val SKIPPED_MODEL_PARTS = listOf(
            "pro", "image", "tts", "embedding", "live", "audio", "robotics", "computer-use", "veo", "imagen", "aqa"
        )
        private val VERSION_RE = Regex("^gemini-(\\d+)(?:\\.(\\d+))?")

        /** Kept for source compatibility (other classes used it before net/Http.kt existed). */
        @Deprecated("Use Http.textClient", ReplaceWith("Http.textClient", "com.ikeyai.keyboard.net.Http"))
        fun defaultClient(): OkHttpClient = Http.textClient

        /**
         * thinkingConfig.thinkingLevel per model: MINIMAL for 3.x flash/flash-lite, LOW for
         * gemini-4-*, gemini-3.8-* and pro models, omitted (null) for 2.x and unknown names.
         */
        fun thinkingLevelFor(model: String): String? {
            val m = model.lowercase(Locale.ROOT).removePrefix("models/")
            val match = VERSION_RE.find(m) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: 0
            return when {
                major < 3 -> null
                major >= 4 -> "LOW"
                minor >= 8 -> "LOW"
                m.contains("pro") -> "LOW"
                else -> "MINIMAL"
            }
        }

        fun isUsableTextModel(name: String): Boolean {
            val n = name.lowercase(Locale.ROOT)
            return n.startsWith("gemini-") && SKIPPED_MODEL_PARTS.none { n.contains(it) }
        }

        internal fun parseModelNames(body: String): List<String> {
            val arr = JSONObject(body).optJSONArray("models") ?: return emptyList()
            val out = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name").removePrefix("models/").trim()
                val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
                var canGenerate = false
                for (j in 0 until methods.length()) {
                    if (methods.optString(j) == "generateContent") canGenerate = true
                }
                if (canGenerate && isUsableTextModel(name)) out.add(name)
            }
            return out
        }

        fun rankModels(names: List<String>): List<String> = names.distinct().sortedWith(
            compareBy<String>(
                { n -> if (n.contains("flash-lite")) 0 else if (n.contains("flash")) 1 else 2 },
                { n -> if (n.contains("preview") || n.contains("exp")) 1 else 0 }
            ).thenByDescending { n -> versionOf(n) }.thenBy { it }
        )

        private fun versionOf(name: String): Double {
            val m = VERSION_RE.find(name.lowercase(Locale.ROOT)) ?: return 0.0
            return "${m.groupValues[1]}.${m.groupValues[2].ifEmpty { "0" }}".toDoubleOrNull() ?: 0.0
        }

        /** Parses a generateContent response (M3: thought parts skipped, safety & truncation surfaced). */
        internal fun parseGenerateResponse(body: String): AiResult {
            val json = JSONObject(body)
            val feedback = json.optJSONObject("promptFeedback")
            val blockReason = if (feedback == null || feedback.isNull("blockReason")) "" else feedback.optString("blockReason")
            val candidate = json.optJSONArray("candidates")?.optJSONObject(0)
            if (candidate == null) {
                return AiResult.Error(
                    if (blockReason.isNotEmpty()) safetyMessage(blockReason) else "Gemini boş yanıt döndürdü."
                )
            }
            val finish = if (candidate.isNull("finishReason")) "" else candidate.optString("finishReason")
            if (finish in SAFETY_REASONS) return AiResult.Error(safetyMessage(finish))

            val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
            val sb = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    if (!part.isNull("text")) sb.append(part.optString("text"))
                }
            }
            if (finish == "MAX_TOKENS") return AiResult.Error(AiErrors.MSG_TRUNCATED)
            val text = PromptBuilder.cleanModelOutput(sb.toString())
            if (text.isBlank()) {
                return AiResult.Error(
                    if (blockReason.isNotEmpty()) safetyMessage(blockReason) else "Gemini boş yanıt döndürdü."
                )
            }
            return AiResult.Success(outputText = text, providerUsed = AiProviderType.GEMINI)
        }

        private fun safetyMessage(reason: String) =
            "Gemini bu metni güvenlik filtresi nedeniyle işlemedi ($reason)."
    }
}
