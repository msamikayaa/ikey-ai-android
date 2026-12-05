package com.ikeyai.keyboard.ai

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import javax.net.ssl.SSLException
import kotlin.math.ceil

/**
 * Shared, user-facing (Turkish) error mapping for all cloud calls (Gemini, Groq, Whisper).
 * Never put API keys into these messages.
 */
object AiErrors {

    const val MSG_INVALID_KEY = "API anahtarı geçersiz veya yetkisiz. Yeniden kopyalayıp yapıştırın."
    const val MSG_LEAKED_KEY = "Anahtar sızdırılmış olarak işaretlendi; yenisini oluşturun."
    const val MSG_TOO_LONG = "Metin çok uzun; daha kısa bir bölüm seçin."
    const val MSG_SERVER_BUSY = "Sunucu şu an yoğun, biraz sonra tekrar deneyin."
    const val MSG_TIMEOUT = "Yanıt zaman aşımına uğradı."
    const val MSG_NO_HOST = "Sunucuya ulaşılamadı; interneti kontrol edin."
    const val MSG_SSL = "Güvenli bağlantı kurulamadı (cihaz saatini kontrol edin)."
    const val MSG_BAD_RESPONSE = "Beklenmeyen yanıt (giriş isteyen bir Wi-Fi ağında olabilirsiniz)."
    const val MSG_TRUNCATED = "Yanıt yarıda kesildi; daha kısa metin seçin."

    /** Delay before the single automatic retry after HTTP 500/502/503/504. */
    const val SERVER_RETRY_DELAY_MS = 1500L

    fun rateLimitMessage(retryAfterSec: Int?): String =
        if (retryAfterSec != null && retryAfterSec > 0) {
            "Ücretsiz limit doldu. $retryAfterSec sn sonra deneyin veya diğer motora geçin."
        } else {
            "Ücretsiz limit doldu. Biraz sonra deneyin veya diğer motora geçin."
        }

    fun isRetryableServerError(code: Int): Boolean = code == 500 || code == 502 || code == 503 || code == 504

    /** `error.message` of a Google / OpenAI-style error body, or "". */
    fun errorMessage(body: String): String = try {
        val err = JSONObject(body).optJSONObject("error")
        if (err == null || err.isNull("message")) "" else err.optString("message")
    } catch (_: JSONException) {
        ""
    }

    /** OpenAI-style string `error.code` (e.g. "model_decommissioned"), or "". */
    fun errorCode(body: String): String = try {
        val err = JSONObject(body).optJSONObject("error")
        val code = err?.opt("code")
        if (code is String) code else ""
    } catch (_: JSONException) {
        ""
    }

    /**
     * Seconds to wait after a 429: `retry-after` header (seconds or HTTP date), Google RetryInfo
     * (`error.details[].retryDelay = "26s"`) or Groq's "try again in 7.6s" message.
     */
    fun retryAfterSeconds(headerValue: String?, body: String): Int? {
        val header = headerValue?.trim().orEmpty()
        if (header.isNotEmpty()) {
            header.toDoubleOrNull()?.let { return ceil(it).toInt().coerceAtLeast(1) }
            try {
                val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                val date = fmt.parse(header)
                if (date != null) {
                    val sec = ((date.time - System.currentTimeMillis()) / 1000L).toInt()
                    return sec.coerceAtLeast(1)
                }
            } catch (_: Exception) {
                // fall through
            }
        }
        try {
            val details = JSONObject(body).optJSONObject("error")?.optJSONArray("details")
            if (details != null) {
                for (i in 0 until details.length()) {
                    val delay = details.optJSONObject(i)?.optString("retryDelay").orEmpty()
                    if (delay.endsWith("s")) {
                        delay.removeSuffix("s").toDoubleOrNull()?.let { return ceil(it).toInt().coerceAtLeast(1) }
                    }
                }
            }
        } catch (_: JSONException) {
            // fall through
        }
        val m = TRY_AGAIN_RE.find(errorMessage(body))
        if (m != null) {
            val minutes = m.groupValues[1].toIntOrNull() ?: 0
            val seconds = m.groupValues[2].toDoubleOrNull() ?: 0.0
            val total = minutes * 60 + ceil(seconds).toInt()
            if (total > 0) return total
        }
        return null
    }

    private val TRY_AGAIN_RE = Regex("try again in (?:(\\d+)m)?([\\d.]+)s", RegexOption.IGNORE_CASE)

    /** Maps a non-2xx HTTP response to a Turkish [AiResult.Error]. */
    fun fromHttp(providerName: String, code: Int, body: String, retryAfterHeader: String? = null): AiResult.Error {
        val msg = errorMessage(body)
        val lower = (msg + " " + body.take(4000)).lowercase(Locale.ROOT)
        return when {
            code == 429 -> {
                val sec = retryAfterSeconds(retryAfterHeader, body)
                AiResult.Error(rateLimitMessage(sec), 429, sec)
            }
            (code == 400 || code == 403) && lower.contains("leaked") ->
                AiResult.Error(MSG_LEAKED_KEY, code)
            code == 401 || code == 403 ->
                AiResult.Error(MSG_INVALID_KEY, code)
            code == 400 && isKeyProblem(lower) ->
                AiResult.Error(MSG_INVALID_KEY, code)
            code == 400 && lower.contains("location is not supported") ->
                AiResult.Error("$providerName bu bölgede kullanılamıyor.", code)
            code == 413 || (code == 400 && isTooLong(lower)) ->
                AiResult.Error(MSG_TOO_LONG, code)
            code in 500..599 ->
                AiResult.Error(MSG_SERVER_BUSY, code)
            else -> {
                val detail = msg.trim().take(160)
                AiResult.Error(
                    if (detail.isNotEmpty()) "$providerName hatası ($code): $detail" else "$providerName hatası ($code).",
                    code
                )
            }
        }
    }

    fun isKeyProblem(lowerBody: String): Boolean =
        lowerBody.contains("api_key_invalid") || lowerBody.contains("api key not valid") ||
            lowerBody.contains("api key expired") || lowerBody.contains("invalid api key") ||
            lowerBody.contains("invalid_api_key") || lowerBody.contains("api key not found")

    private fun isTooLong(lowerBody: String): Boolean =
        lowerBody.contains("context_length") || lowerBody.contains("maximum context") ||
            lowerBody.contains("too long") || lowerBody.contains("request too large") ||
            lowerBody.contains("exceeds the maximum")

    /** Maps a network/parse exception. Callers must re-throw CancellationException before calling this. */
    fun fromException(e: Throwable): AiResult.Error = AiResult.Error(messageFor(e))

    fun messageFor(e: Throwable): String = when (e) {
        is SocketTimeoutException -> MSG_TIMEOUT
        is InterruptedIOException -> MSG_TIMEOUT // OkHttp callTimeout
        is UnknownHostException, is ConnectException, is NoRouteToHostException -> MSG_NO_HOST
        is SSLException -> MSG_SSL
        is JSONException -> MSG_BAD_RESPONSE
        is IOException -> "Bağlantı hatası; interneti kontrol edin."
        // OkHttp rejects header values / URLs with illegal characters (e.g. a garbled pasted key).
        is IllegalArgumentException -> "İstek oluşturulamadı: anahtar veya model adı geçersiz karakter içeriyor."
        else -> "Beklenmeyen hata (${e.javaClass.simpleName})."
    }
}
