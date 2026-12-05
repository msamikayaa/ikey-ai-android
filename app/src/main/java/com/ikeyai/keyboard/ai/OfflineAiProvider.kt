package com.ikeyai.keyboard.ai

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Fully offline on-device provider:
 * - TR <-> EN translation via ML Kit on-device Translate. The language package is downloaded
 *   ONLY from the settings screen ([downloadModels]); inside the keyboard a missing package
 *   returns an error instead of silently downloading tens of MB.
 * - Local Turkish & English spelling/punctuation/capitalization cleanup ([OfflineTextFixer]).
 */
class OfflineAiProvider : AiProvider {

    override val type: AiProviderType = AiProviderType.OFFLINE

    private val lock = Any()
    private var trToEnTranslator: Translator? = null
    private var enToTrTranslator: Translator? = null

    @Volatile
    private var modelsKnownReady = false

    private fun translator(trToEn: Boolean): Translator = synchronized(lock) {
        if (trToEn) {
            trToEnTranslator ?: Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(TranslateLanguage.TURKISH)
                    .setTargetLanguage(TranslateLanguage.ENGLISH)
                    .build()
            ).also { trToEnTranslator = it }
        } else {
            enToTrTranslator ?: Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(TranslateLanguage.ENGLISH)
                    .setTargetLanguage(TranslateLanguage.TURKISH)
                    .build()
            ).also { enToTrTranslator = it }
        }
    }

    override suspend fun process(request: AiRequest): AiResult {
        val text = request.inputText.trim()
        return when (request.action) {
            AiAction.TRANSLATE_AUTO -> translateOffline(text, trToEn = LanguageDetector.isLikelyTurkish(text))
            AiAction.TRANSLATE_TR_EN, AiAction.TONE_FLUENT_EN -> translateOffline(text, trToEn = true)
            AiAction.TRANSLATE_EN_TR, AiAction.TONE_FLUENT_TR -> translateOffline(text, trToEn = false)
            AiAction.FIX_GRAMMAR -> AiResult.Success(
                outputText = OfflineTextFixer.fixText(text),
                providerUsed = AiProviderType.OFFLINE,
                note = "Çevrimdışı temel yazım/noktalama düzeltmesi uygulandı."
            )
            AiAction.TONE_FORMAL, AiAction.TONE_PROFESSIONAL -> AiResult.Success(
                outputText = OfflineTextFixer.makePoliteOffline(text),
                providerUsed = AiProviderType.OFFLINE,
                note = "Çevrimdışı temel düzenleme uygulandı. Gelişmiş ton için Gemini/Groq seçin."
            )
            AiAction.TONE_CASUAL, AiAction.TONE_SHORT -> AiResult.Success(
                outputText = OfflineTextFixer.fixText(text),
                providerUsed = AiProviderType.OFFLINE,
                note = "Gelişmiş ton/kısaltma için Gemini veya Groq moduna geçin."
            )
            AiAction.CUSTOM_PROMPT ->
                AiResult.Error("Özel AI komutları çevrimdışı modda desteklenmez. Üst çubuktan Gemini veya Groq'a geçin.")
        }
    }

    private suspend fun translateOffline(text: String, trToEn: Boolean): AiResult = withContext(Dispatchers.IO) {
        if (text.isBlank()) {
            return@withContext AiResult.Error("Çevrilecek metin bulunamadı.")
        }
        if (!areModelsDownloaded()) {
            return@withContext AiResult.Error(MSG_PACKAGE_MISSING)
        }
        try {
            val translated = translator(trToEn).translate(text).await()
            AiResult.Success(outputText = translated.trim(), providerUsed = AiProviderType.OFFLINE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            modelsKnownReady = false
            AiResult.Error("Çevrimdışı çeviri başarısız oldu. Paketi Ayarlar › Yapay zekâ bölümünden yeniden indirin.")
        }
    }

    suspend fun areModelsDownloaded(): Boolean = withContext(Dispatchers.IO) {
        if (modelsKnownReady) return@withContext true
        try {
            val manager = RemoteModelManager.getInstance()
            val tr = manager.isModelDownloaded(TranslateRemoteModel.Builder(TranslateLanguage.TURKISH).build()).await()
            val en = manager.isModelDownloaded(TranslateRemoteModel.Builder(TranslateLanguage.ENGLISH).build()).await()
            (tr && en).also { modelsKnownReady = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Downloads the TR and EN packages. Only call from the settings screen.
     * [allowCellular] = false requires Wi-Fi: on mobile data the ML Kit task then waits until a
     * Wi-Fi connection is available.
     */
    suspend fun downloadModels(allowCellular: Boolean = false): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val conditions = if (allowCellular) {
                DownloadConditions.Builder().build()
            } else {
                DownloadConditions.Builder().requireWifi().build()
            }
            translator(trToEn = true).downloadModelIfNeeded(conditions).await()
            translator(trToEn = false).downloadModelIfNeeded(conditions).await()
            modelsKnownReady = true
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Releases the native translators (call from the service's / activity's onDestroy). */
    fun close() {
        synchronized(lock) {
            runCatching { trToEnTranslator?.close() }
            runCatching { enToTrTranslator?.close() }
            trToEnTranslator = null
            enToTrTranslator = null
        }
    }

    companion object {
        const val MSG_PACKAGE_MISSING = "Çevrimdışı paket yok — Ayarlar › Yapay zekâ › Çevrimdışı paketi indir."
    }
}

/**
 * Pure-Kotlin local rule-based fixer for offline grammar, spacing, punctuation,
 * and common Turkish / English typos. Easily unit-testable.
 *
 * URLs, e-mail addresses, @mentions and domain names are never modified, and each typo map
 * is applied only to text of its own language ("id" is not turned into "I'd" in Turkish).
 */
object OfflineTextFixer {

    private val TURKISH = Locale.forLanguageTag("tr-TR")

    private val turkishReplacements: Map<String, String> = mapOf(
        "herkez" to "herkes",
        "herkeze" to "herkese",
        "yanlız" to "yalnız",
        "yalnış" to "yanlış",
        "şarz" to "şarj",
        "birşey" to "bir şey",
        "herşey" to "her şey",
        "hiçbirşey" to "hiçbir şey",
        "bişey" to "bir şey",
        "tesekkur" to "teşekkür",
        "tesekkurler" to "teşekkürler",
        "tesekurler" to "teşekkürler",
        "mrb" to "merhaba",
        "slm" to "selam",
        "tmm" to "tamam",
        "nbr" to "ne haber",
        "gelicem" to "geleceğim",
        "gidicem" to "gideceğim",
        "yapıcam" to "yapacağım",
        "yapiyorum" to "yapıyorum",
        "degil" to "değil",
        "deyil" to "değil",
        "simdiden" to "şimdiden",
        "gorusuruz" to "görüşürüz"
    )

    private val englishReplacements: Map<String, String> = mapOf(
        "teh" to "the",
        "recieve" to "receive",
        "definately" to "definitely",
        "seperate" to "separate",
        "occured" to "occurred",
        "untill" to "until",
        "dont" to "don't",
        "cant" to "can't",
        "wont" to "won't",
        "im" to "I'm",
        "ive" to "I've",
        "id" to "I'd",
        "didnt" to "didn't",
        "doesnt" to "doesn't",
        "isnt" to "isn't",
        "arent" to "aren't",
        "thats" to "that's",
        "whats" to "what's",
        "thx" to "thanks",
        "pls" to "please",
        "plz" to "please"
    )

    private const val MASK_START = ''
    private const val MASK_END = ''
    private val MASK_RE = Regex("$MASK_START(\\d+)$MASK_END")
    private val TOKEN_RE = Regex("\\S+")
    private val WORD_RE = Regex("(?<![\\p{L}\\d'’_])\\p{L}+(?![\\p{L}\\d'’_])")
    private val DOMAIN_RE = Regex(
        "^[\\p{L}\\d-]+(\\.[\\p{L}\\d-]+)*\\.(com|net|org|edu|gov|mil|int|info|biz|io|ai|app|dev|co|me|tv|xyz|" +
            "online|site|store|tech|blog|news|shop|tr|us|uk|de|fr|nl|ru|eu|ca|au|jp|cn|in|br|es|it|ch|se|no|pl|az|" +
            "gen|bel|web|tel|ly|gg|to|fm)(:\\d+)?(/\\S*)?$"
    )
    private const val LEADING_PUNCT = "([{\"'«“‘"
    private const val TRAILING_PUNCT = ".,!?;:)]}\"'»”’"

    /** True for tokens that must never be altered: URLs, e-mails, @mentions, domains. */
    fun isProtectedToken(core: String): Boolean =
        core.contains("://") || core.contains('@') || core.startsWith("www.", ignoreCase = true) ||
            DOMAIN_RE.matches(core)

    fun fixText(input: String): String {
        if (input.isBlank()) return input
        val isTurkish = LanguageDetector.isLikelyTurkish(input)
        val locale = if (isTurkish) TURKISH else Locale.US
        val replacements = if (isTurkish) turkishReplacements else englishReplacements

        // 0. Mask protected tokens so no rule below can touch them.
        val masked = ArrayList<String>()
        var text = TOKEN_RE.replace(input.trim()) { m ->
            val token = m.value
            val lead = token.takeWhile { it in LEADING_PUNCT }
            val rest = token.substring(lead.length)
            val core = rest.trimEnd { it in TRAILING_PUNCT }
            val trail = rest.substring(core.length)
            if (core.isNotEmpty() && isProtectedToken(core)) {
                masked.add(core)
                "$lead$MASK_START${masked.size - 1}$MASK_END$trail"
            } else {
                token
            }
        }

        // 1. Normalize multiple spaces and space around punctuation
        text = text
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("[ \\t]+([.,!?;:])"), "$1")
            .replace(Regex("([.,!?;:])([^\\s0-9\"').,!?;:$MASK_END])"), "$1 $2")

        // 2. Word-level typo fixes (language-specific map) preserving capitalization
        text = WORD_RE.replace(text) { match ->
            val word = match.value
            val replacement = replacements[word.lowercase(locale)] ?: return@replace word
            if (word.first().isUpperCase() && replacement.first().isLowerCase()) {
                replacement.replaceFirstChar { it.titlecase(locale) }
            } else {
                replacement
            }
        }

        // 3. Capitalize standalone English "i"
        if (!isTurkish) {
            text = WORD_RE.replace(text) { m -> if (m.value == "i") "I" else m.value }
        }

        // 4. Sentence-start capitalization (a masked URL/e-mail at sentence start stays as is)
        val sb = StringBuilder(text.length)
        var capNext = true
        for (ch in text) {
            when {
                ch == MASK_START -> {
                    sb.append(ch)
                    capNext = false
                }
                capNext && ch.isLetter() -> {
                    sb.append(ch.toString().uppercase(locale))
                    capNext = false
                }
                else -> {
                    sb.append(ch)
                    if (ch == '.' || ch == '!' || ch == '?' || ch == '\n') capNext = true
                }
            }
        }

        // 5. Restore protected tokens
        return MASK_RE.replace(sb.toString()) { m ->
            masked.getOrNull(m.groupValues[1].toInt()) ?: m.value
        }
    }

    fun makePoliteOffline(input: String): String {
        val cleaned = fixText(input)
        return if (cleaned.isNotEmpty() && cleaned.last() !in setOf('.', '!', '?')) {
            "$cleaned."
        } else {
            cleaned
        }
    }
}
