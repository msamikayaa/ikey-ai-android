package com.ikeyai.keyboard.ai

import com.ikeyai.keyboard.data.KeyboardPreferences
import com.ikeyai.keyboard.net.Http
import com.ikeyai.keyboard.net.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import java.util.Locale

/** Which key field a pasted / typed key belongs to. */
enum class ApiKeyKind(val displayName: String) {
    GEMINI("Gemini"),
    GROQ("Groq"),
    GIPHY("GIPHY")
}

/**
 * Result of a direct "Bağlantıyı test et" call (no router, no offline fallback).
 * [updatedModel] = the caller should save and show this model (Groq auto-switch).
 * [modelMissing] = key works but the selected model does not exist (offer "Modelleri getir").
 */
data class KeyTestResult(
    val status: Status,
    val message: String,
    val latencyMs: Long,
    val updatedModel: String? = null,
    val modelMissing: Boolean = false
) {
    enum class Status { OK, WARNING, ERROR }
}

/**
 * Helpers for the "get a free API key yourself" onboarding: key-page URLs, clipboard cleanup,
 * provider detection by prefix, soft validation and direct connection tests.
 * Keys are never logged or put into messages.
 */
object ApiKeyTools {

    const val GEMINI_KEY_URL = "https://aistudio.google.com/apikey"
    const val GROQ_KEY_URL = "https://console.groq.com/keys"
    const val GIPHY_KEY_URL = "https://developers.giphy.com/dashboard/"

    private val GEMINI_NEW_RE = Regex("^AQ\\.[\\w.\\-]{20,}$")
    private val GEMINI_OLD_RE = Regex("^AIza[\\w\\-]{30,}$")
    private val GROQ_RE = Regex("^gsk_[A-Za-z0-9]{20,}$")
    private val GIPHY_RE = Regex("^[A-Za-z0-9]{24,48}$")

    fun keyPageUrl(kind: ApiKeyKind): String = when (kind) {
        ApiKeyKind.GEMINI -> GEMINI_KEY_URL
        ApiKeyKind.GROQ -> GROQ_KEY_URL
        ApiKeyKind.GIPHY -> GIPHY_KEY_URL
    }

    /** Removes "Bearer ", "key=", quotes/backticks and all whitespace from a pasted key. */
    fun clean(raw: String): String {
        var s = raw.trim()
        s = s.trim('"', '\'', '`', '“', '”', '‘', '’').trim()
        if (s.startsWith("Bearer ", ignoreCase = true)) s = s.substring(7)
        if (s.startsWith("key=", ignoreCase = true)) s = s.substring(4)
        return s.trim().trim('"', '\'', '`', '“', '”', '‘', '’').filterNot { it.isWhitespace() }
    }

    /** Detects the provider from the key prefix (gsk_ → Groq, AQ./AIza → Gemini); null if unknown. */
    fun detect(key: String): ApiKeyKind? = when {
        key.startsWith("gsk_") -> ApiKeyKind.GROQ
        key.startsWith("AQ.") || key.startsWith("AIza") -> ApiKeyKind.GEMINI
        else -> null
    }

    /** Soft validation: a warning text (never blocks saving), or null when the key looks fine/empty. */
    fun validationWarning(kind: ApiKeyKind, key: String): String? {
        if (key.isBlank()) return null
        return when (kind) {
            ApiKeyKind.GEMINI ->
                if (GEMINI_NEW_RE.matches(key) || GEMINI_OLD_RE.matches(key)) null
                else "Gemini anahtarı genelde «AQ.» (yeni) veya «AIza» ile başlar."
            ApiKeyKind.GROQ ->
                if (GROQ_RE.matches(key)) null else "Groq anahtarları «gsk_» ile başlar."
            ApiKeyKind.GIPHY ->
                if (GIPHY_RE.matches(key)) null else "GIPHY anahtarı genelde 32 harf ve rakamdan oluşur."
        }
    }

    /** "0,4 sn" (Turkish decimal comma). */
    fun formatLatency(ms: Long): String = String.format(Locale.forLanguageTag("tr-TR"), "%.1f sn", ms / 1000.0)

    // ------------------------------------------------------------------ direct tests

    /** GET /v1beta/models/{model} with x-goog-api-key. */
    suspend fun testGemini(apiKey: String, model: String, client: OkHttpClient = Http.textClient): KeyTestResult =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) return@withContext KeyTestResult(KeyTestResult.Status.ERROR, "✗ Önce anahtarı yapıştırın.", 0)
            val cleanModel = model.trim().removePrefix("models/").ifEmpty { KeyboardPreferences.DEFAULT_GEMINI_MODEL }
            val start = System.currentTimeMillis()
            try {
                val url = HttpUrl.Builder()
                    .scheme("https")
                    .host("generativelanguage.googleapis.com")
                    .addPathSegments("v1beta/models")
                    .addPathSegment(cleanModel)
                    .build()
                val request = Request.Builder()
                    .url(url)
                    .header("x-goog-api-key", apiKey)
                    .header("User-Agent", Http.USER_AGENT)
                    .get()
                    .build()
                client.newCall(request).await().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    val ms = System.currentTimeMillis() - start
                    val lat = formatLatency(ms)
                    when {
                        resp.isSuccessful ->
                            KeyTestResult(KeyTestResult.Status.OK, "✓ Anahtar geçerli — $cleanModel ($lat)", ms)
                        resp.code == 404 ->
                            KeyTestResult(KeyTestResult.Status.ERROR, "✗ Model yok — listeden seçin ($cleanModel)", ms, modelMissing = true)
                        resp.code == 429 ->
                            KeyTestResult(KeyTestResult.Status.WARNING, "⚠ Anahtar geçerli, limit dolu ($lat)", ms)
                        (resp.code == 400 || resp.code == 403) && body.contains("leaked", ignoreCase = true) ->
                            KeyTestResult(KeyTestResult.Status.ERROR, "✗ ${AiErrors.MSG_LEAKED_KEY}", ms)
                        resp.code == 400 || resp.code == 401 || resp.code == 403 ->
                            KeyTestResult(KeyTestResult.Status.ERROR, "✗ Anahtar geçersiz/engelli (${resp.code})", ms)
                        else ->
                            KeyTestResult(KeyTestResult.Status.ERROR, "✗ ${AiErrors.fromHttp("Gemini", resp.code, body).message}", ms)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KeyTestResult(KeyTestResult.Status.ERROR, "✗ ${AiErrors.messageFor(e)}", System.currentTimeMillis() - start)
            }
        }

    /**
     * GET /openai/v1/models with Bearer. If [model] is not an active chat model, the result
     * carries [KeyTestResult.updatedModel] (openai/gpt-oss-20b or the best active alternative).
     */
    suspend fun testGroq(apiKey: String, model: String, client: OkHttpClient = Http.textClient): KeyTestResult =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) return@withContext KeyTestResult(KeyTestResult.Status.ERROR, "✗ Önce anahtarı yapıştırın.", 0)
            val start = System.currentTimeMillis()
            try {
                val request = Request.Builder()
                    .url(GroqAiProvider.MODELS_ENDPOINT)
                    .header("Authorization", "Bearer $apiKey")
                    .header("User-Agent", Http.USER_AGENT)
                    .get()
                    .build()
                client.newCall(request).await().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    val ms = System.currentTimeMillis() - start
                    val lat = formatLatency(ms)
                    when {
                        resp.isSuccessful -> {
                            val active = try {
                                GroqAiProvider.parseActiveChatModels(body)
                            } catch (e: JSONException) {
                                emptyList()
                            }
                            val current = model.trim()
                            if (active.isEmpty() || current in active) {
                                KeyTestResult(KeyTestResult.Status.OK, "✓ Bağlandı — ${current.ifEmpty { "?" }} ($lat)", ms)
                            } else {
                                val replacement = if (KeyboardPreferences.DEFAULT_GROQ_MODEL in active) {
                                    KeyboardPreferences.DEFAULT_GROQ_MODEL
                                } else {
                                    GroqAiProvider.pickPreferredModel(active) ?: active.first()
                                }
                                KeyTestResult(
                                    KeyTestResult.Status.OK,
                                    "✓ Bağlandı (model güncellendi: $replacement) ($lat)",
                                    ms,
                                    updatedModel = replacement
                                )
                            }
                        }
                        resp.code == 401 ->
                            KeyTestResult(KeyTestResult.Status.ERROR, "✗ Anahtar geçersiz", ms)
                        resp.code == 403 ->
                            KeyTestResult(KeyTestResult.Status.ERROR, "✗ Anahtar engelli veya yetkisiz (403)", ms)
                        resp.code == 429 ->
                            KeyTestResult(KeyTestResult.Status.WARNING, "⚠ Anahtar geçerli, limit dolu ($lat)", ms)
                        else ->
                            KeyTestResult(KeyTestResult.Status.ERROR, "✗ ${AiErrors.fromHttp("Groq", resp.code, body).message}", ms)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KeyTestResult(KeyTestResult.Status.ERROR, "✗ ${AiErrors.messageFor(e)}", System.currentTimeMillis() - start)
            }
        }

    /** GET /v1/stickers/trending?limit=1 (GIPHY beta keys: 100 calls/hour). */
    suspend fun testGiphy(apiKey: String, client: OkHttpClient = Http.textClient): KeyTestResult =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) return@withContext KeyTestResult(KeyTestResult.Status.ERROR, "✗ Önce anahtarı yapıştırın.", 0)
            val start = System.currentTimeMillis()
            try {
                val url = HttpUrl.Builder()
                    .scheme("https")
                    .host("api.giphy.com")
                    .addPathSegments("v1/stickers/trending")
                    .addQueryParameter("api_key", apiKey)
                    .addQueryParameter("limit", "1")
                    .addQueryParameter("rating", "g")
                    .build()
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", Http.USER_AGENT)
                    .get()
                    .build()
                client.newCall(request).await().use { resp ->
                    val ms = System.currentTimeMillis() - start
                    val lat = formatLatency(ms)
                    when {
                        resp.isSuccessful -> KeyTestResult(KeyTestResult.Status.OK, "✓ Anahtar geçerli ($lat)", ms)
                        resp.code == 401 || resp.code == 403 -> KeyTestResult(KeyTestResult.Status.ERROR, "✗ Anahtar geçersiz", ms)
                        resp.code == 429 -> KeyTestResult(KeyTestResult.Status.WARNING, "⚠ Saatlik 100 limit doldu", ms)
                        else -> KeyTestResult(KeyTestResult.Status.ERROR, "✗ GIPHY hatası (${resp.code})", ms)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KeyTestResult(KeyTestResult.Status.ERROR, "✗ ${AiErrors.messageFor(e)}", System.currentTimeMillis() - start)
            }
        }
}
