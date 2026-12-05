package com.ikeyai.keyboard.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.ikeyai.keyboard.data.KeyboardPreferences

/**
 * Routes AI requests to the selected provider (Gemini, Groq, or Offline).
 * - No internet: falls back to Offline when enabled in preferences.
 * - Cloud provider rate-limited (429) or overloaded (5xx): optionally retries once with the
 *   other cloud provider, but only if the user configured a key for it.
 */
class AiRouter(
    private val context: Context,
    private val prefs: KeyboardPreferences,
    val geminiProvider: GeminiAiProvider = GeminiAiProvider(prefs),
    val groqProvider: GroqAiProvider = GroqAiProvider(prefs),
    val offlineProvider: OfflineAiProvider = OfflineAiProvider()
) {

    suspend fun execute(request: AiRequest, overrideProvider: AiProviderType? = null): AiResult {
        val target = overrideProvider ?: prefs.activeProvider

        if (target == AiProviderType.OFFLINE) {
            return offlineProvider.process(request)
        }

        if (!isNetworkAvailable()) {
            return if (prefs.autoFallbackOffline && request.action != AiAction.CUSTOM_PROMPT) {
                when (val res = offlineProvider.process(request)) {
                    is AiResult.Success -> res.copy(note = "İnternet yok — çevrimdışı mod kullanıldı.")
                    is AiResult.Error -> res
                }
            } else {
                AiResult.Error("İnternet bağlantısı yok. Çevrimdışı moda geçebilirsiniz.")
            }
        }

        val result = providerFor(target).process(request)
        if (result is AiResult.Error && shouldTryOtherCloud(result)) {
            val other = otherCloud(target) ?: return result
            when (val alt = providerFor(other).process(request)) {
                is AiResult.Success -> {
                    val why = if (result.code == 429) "limit doldu" else "yanıt vermedi"
                    return alt.copy(note = "${target.badge} $why — ${other.badge} kullanıldı.")
                }
                is AiResult.Error -> return result
            }
        }
        return result
    }

    /** Releases ML Kit translators. The keyboard service calls this in onDestroy. */
    fun close() {
        offlineProvider.close()
    }

    private fun providerFor(type: AiProviderType): AiProvider = when (type) {
        AiProviderType.GEMINI -> geminiProvider
        AiProviderType.GROQ -> groqProvider
        AiProviderType.OFFLINE -> offlineProvider
    }

    private fun shouldTryOtherCloud(error: AiResult.Error): Boolean {
        if (!prefs.autoFallbackCloud) return false
        val code = error.code ?: return false
        return code == 429 || code in 500..599
    }

    /** The other cloud provider, only if its key is configured. */
    private fun otherCloud(type: AiProviderType): AiProviderType? = when (type) {
        AiProviderType.GEMINI -> AiProviderType.GROQ.takeIf { prefs.groqApiKey.isNotBlank() }
        AiProviderType.GROQ -> AiProviderType.GEMINI.takeIf { prefs.geminiApiKey.isNotBlank() }
        AiProviderType.OFFLINE -> null
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
