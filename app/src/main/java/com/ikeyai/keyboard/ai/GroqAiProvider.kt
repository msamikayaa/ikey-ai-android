package com.ikeyai.keyboard.ai

import com.ikeyai.keyboard.data.KeyboardPreferences
import com.ikeyai.keyboard.net.Http
import com.ikeyai.keyboard.net.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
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
 * Groq free-tier OpenAI-compatible provider.
 * If the configured model is retired (HTTP 404, or 400 with error.code model_decommissioned /
 * model_not_found) an *active* model from a preferred list is picked, saved and retried once.
 */
class GroqAiProvider(
    private val prefs: KeyboardPreferences,
    private val client: OkHttpClient = Http.textClient
) : AiProvider {

    override val type: AiProviderType = AiProviderType.GROQ

    override suspend fun process(request: AiRequest): AiResult {
        val apiKey = prefs.groqApiKey
        if (apiKey.isBlank()) {
            return AiResult.Error("Groq API anahtarı ayarlı değil. iKey AI uygulamasından ekleyin.")
        }
        return generate(apiKey, PromptBuilder.SYSTEM_PROMPT, PromptBuilder.buildUserPrompt(request))
    }

    /** One chat completion (with retries). Success.outputText is already cleaned. */
    suspend fun generate(
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        model: String = prefs.groqModel,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        temperature: Double = 0.3,
        httpClient: OkHttpClient = client,
        allowDiscovery: Boolean = true,
        retryServerErrors: Boolean = true
    ): AiResult = withContext(Dispatchers.IO) {
        generateInternal(
            apiKey, systemPrompt, userPrompt, model, maxTokens, temperature,
            httpClient, allowDiscovery, retryServerErrors
        )
    }

    private suspend fun generateInternal(
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        model: String,
        maxTokens: Int,
        temperature: Double,
        httpClient: OkHttpClient,
        allowDiscovery: Boolean,
        retryServerErrors: Boolean
    ): AiResult {
        var currentModel = model.trim().ifEmpty { KeyboardPreferences.DEFAULT_GROQ_MODEL }
        val savesToPrefs = currentModel == prefs.groqModel
        var reasoningParams = true
        var serverRetried = false
        var discovered = false
        var note: String? = null

        for (attemptNo in 0 until MAX_ATTEMPTS) {
            val reply = try {
                post(apiKey, currentModel, systemPrompt, userPrompt, maxTokens, temperature, reasoningParams, httpClient)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return AiErrors.fromException(e)
            }

            if (reply.code in 200..299) {
                val parsed = try {
                    parseChatResponse(reply.body)
                } catch (e: JSONException) {
                    AiResult.Error(AiErrors.MSG_BAD_RESPONSE)
                }
                return if (parsed is AiResult.Success && note != null) parsed.copy(note = note) else parsed
            }

            val errorCode = AiErrors.errorCode(reply.body)
            val modelGone = reply.code == 404 || (reply.code == 400 && errorCode in MODEL_GONE_CODES)
            if (modelGone) {
                if (allowDiscovery && !discovered) {
                    discovered = true
                    val found = discoverModel(apiKey, exclude = currentModel, httpClient = httpClient)
                    if (found != null) {
                        if (savesToPrefs) prefs.groqModel = found
                        note = "⚡ Groq modeli güncellendi: $found"
                        currentModel = found
                        reasoningParams = true
                        continue
                    }
                }
                return AiResult.Error(
                    "Groq modeli kullanılamıyor ($currentModel). Ayarlardan güncel model seçin.",
                    reply.code
                )
            }
            val lower = reply.body.lowercase(Locale.ROOT)
            if (reply.code == 400 && reasoningParams && sendsReasoningParams(currentModel) && lower.contains("reasoning")) {
                reasoningParams = false // model rejects reasoning_* fields -> retry once without them
                continue
            }
            if (retryServerErrors && !serverRetried && AiErrors.isRetryableServerError(reply.code)) {
                serverRetried = true
                delay(AiErrors.SERVER_RETRY_DELAY_MS)
                continue
            }
            return AiErrors.fromHttp("Groq", reply.code, reply.body, reply.retryAfter)
        }
        return AiResult.Error(AiErrors.MSG_SERVER_BUSY)
    }

    private data class HttpReply(val code: Int, val body: String, val retryAfter: String?)

    private suspend fun post(
        apiKey: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        temperature: Double,
        reasoningParams: Boolean,
        httpClient: OkHttpClient
    ): HttpReply {
        val payload = JSONObject()
            .put("model", model)
            .put("temperature", temperature)
            .put("max_completion_tokens", maxTokens)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt))
                    .put(JSONObject().put("role", "user").put("content", userPrompt))
            )
        if (reasoningParams) {
            when {
                isGptOss(model) -> payload.put("reasoning_effort", "low").put("include_reasoning", false)
                isHiddenReasoningModel(model) -> payload.put("reasoning_format", "hidden")
            }
        }

        val request = Request.Builder()
            .url(CHAT_ENDPOINT)
            .header("Authorization", "Bearer $apiKey")
            .header("User-Agent", Http.USER_AGENT)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return httpClient.newCall(request).await().use { resp ->
            HttpReply(resp.code, resp.body?.string().orEmpty(), resp.header("retry-after"))
        }
    }

    /** Active chat models of the saved key (preferred ones first); empty on any error. */
    suspend fun fetchAvailableChatModels(): List<String> =
        listActiveChatModels(prefs.groqApiKey).getOrDefault(emptyList())

    /** Active chat models for [apiKey]; failure carries a Turkish message. */
    suspend fun listActiveChatModels(
        apiKey: String,
        httpClient: OkHttpClient = client
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        listInternal(apiKey, httpClient)
    }

    private suspend fun listInternal(apiKey: String, httpClient: OkHttpClient): Result<List<String>> {
        if (apiKey.isBlank()) return Result.failure(IOException("Groq API anahtarı ayarlı değil."))
        return try {
            val request = Request.Builder()
                .url(MODELS_ENDPOINT)
                .header("Authorization", "Bearer $apiKey")
                .header("User-Agent", Http.USER_AGENT)
                .get()
                .build()
            httpClient.newCall(request).await().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Result.failure(IOException(AiErrors.fromHttp("Groq", resp.code, body, resp.header("retry-after")).message))
                } else {
                    Result.success(rankModels(parseActiveChatModels(body)))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(IOException(AiErrors.messageFor(e)))
        }
    }

    private suspend fun discoverModel(apiKey: String, exclude: String, httpClient: OkHttpClient): String? {
        val active = listInternal(apiKey, httpClient).getOrNull() ?: return null
        return pickPreferredModel(active, exclude)
    }

    companion object {
        const val CHAT_ENDPOINT = "https://api.groq.com/openai/v1/chat/completions"
        const val MODELS_ENDPOINT = "https://api.groq.com/openai/v1/models"
        const val DEFAULT_MAX_TOKENS = 2048
        private const val MAX_ATTEMPTS = 4
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val MODEL_GONE_CODES = setOf("model_decommissioned", "model_not_found")
        val PREFERRED_MODELS = listOf("openai/gpt-oss-20b", "openai/gpt-oss-120b")
        private val NON_CHAT_PARTS = listOf(
            "whisper", "guard", "tts", "orpheus", "playai", "distil", "compound", "embed"
        )

        fun isGptOss(model: String) = model.lowercase(Locale.ROOT).contains("gpt-oss")

        fun isHiddenReasoningModel(model: String): Boolean {
            val m = model.lowercase(Locale.ROOT)
            return m.contains("qwen3") || m.contains("qwq") || m.contains("deepseek-r1")
        }

        private fun sendsReasoningParams(model: String) = isGptOss(model) || isHiddenReasoningModel(model)

        /**
         * Preferred replacement among [active] models: gpt-oss-20b, gpt-oss-120b, any gpt-oss,
         * then any llama. Never an arbitrary first entry; null if none matches.
         */
        fun pickPreferredModel(active: Collection<String>, exclude: String? = null): String? {
            val candidates = active.filter { it != exclude }
            PREFERRED_MODELS.firstOrNull { it in candidates }?.let { return it }
            candidates.firstOrNull { it.lowercase(Locale.ROOT).contains("gpt-oss") }?.let { return it }
            return candidates.firstOrNull { it.lowercase(Locale.ROOT).contains("llama") }
        }

        internal fun parseActiveChatModels(body: String): List<String> {
            val data = JSONObject(body).optJSONArray("data") ?: return emptyList()
            val out = ArrayList<String>()
            for (i in 0 until data.length()) {
                val obj = data.optJSONObject(i) ?: continue
                val id = if (obj.isNull("id")) "" else obj.optString("id").trim()
                if (id.isEmpty() || !obj.optBoolean("active", true)) continue
                val lower = id.lowercase(Locale.ROOT)
                if (NON_CHAT_PARTS.any { lower.contains(it) }) continue
                out.add(id)
            }
            return out
        }

        fun rankModels(ids: List<String>): List<String> = ids.distinct().sortedWith(
            compareBy<String>(
                { id ->
                    val idx = PREFERRED_MODELS.indexOf(id)
                    when {
                        idx >= 0 -> idx
                        id.contains("gpt-oss") -> 10
                        id.contains("llama") -> 20
                        else -> 30
                    }
                },
                { it }
            )
        )

        /** Parses a chat completion (H4: JSON null content is an error, finish_reason=length is truncation). */
        internal fun parseChatResponse(body: String): AiResult {
            val json = JSONObject(body)
            val choice = json.optJSONArray("choices")?.optJSONObject(0)
                ?: return AiResult.Error("Groq boş yanıt döndürdü.")
            val finish = if (choice.isNull("finish_reason")) "" else choice.optString("finish_reason")
            val message = choice.optJSONObject("message")
            val content = if (message == null || message.isNull("content")) null else message.optString("content")
            if (finish == "length") return AiResult.Error(AiErrors.MSG_TRUNCATED)
            if (finish == "content_filter") return AiResult.Error("Groq bu metni içerik filtresi nedeniyle işlemedi.")
            val text = content?.let { PromptBuilder.cleanModelOutput(it) }
            if (text.isNullOrBlank()) return AiResult.Error("Groq boş yanıt döndürdü.")
            return AiResult.Success(outputText = text, providerUsed = AiProviderType.GROQ)
        }
    }
}
