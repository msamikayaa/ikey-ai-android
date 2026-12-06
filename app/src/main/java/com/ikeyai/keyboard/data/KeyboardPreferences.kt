package com.ikeyai.keyboard.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.ikeyai.keyboard.ai.AiProviderType
import com.ikeyai.keyboard.ime.KeyboardLanguage
import com.ikeyai.keyboard.ime.TurkishLayout
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** IOS = classic iOS look (follows system light/dark). Stored by name, so adding values is migration-safe. */
enum class ThemeMode { SYSTEM, LIGHT, DARK, DYNAMIC, IOS }
enum class KeyboardHeightMode(val scale: Float) { COMPACT(0.88f), NORMAL(1.0f), LARGE(1.14f) }
enum class OneHandedMode { OFF, LEFT, RIGHT }

data class ClipboardItem(
    val text: String,
    val pinned: Boolean = false,
    val timestamp: Long = System.currentTimeMillis()
)

data class TextSnippet(
    val trigger: String,
    val expansion: String
)

/**
 * All persisted settings and personal data.
 *
 * Storage is split into four files so that secrets and typed data never leave the device:
 *  - `ikey_ai_prefs`   : plain UI settings (may be backed up)
 *  - `ikey_private`    : API keys                        (excluded from backup / device transfer)
 *  - `ikey_learning`   : learned words + bigrams         (excluded)
 *  - `ikey_clipboard`  : clipboard history               (excluded)
 * See res/xml/data_extraction_rules.xml and backup_rules.xml.
 *
 * Instances are cheap; parsed JSON is cached per process and invalidated through a
 * SharedPreferences listener, so reads on every keystroke do not re-parse JSON.
 */
class KeyboardPreferences(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val secure: SharedPreferences = appContext.getSharedPreferences(PRIVATE_PREFS_NAME, Context.MODE_PRIVATE)
    private val learning: SharedPreferences = appContext.getSharedPreferences(LEARNING_PREFS_NAME, Context.MODE_PRIVATE)
    private val clipboard: SharedPreferences = appContext.getSharedPreferences(CLIPBOARD_PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateIfNeeded()
    }

    // ------------------------------------------------------------------ AI providers

    var activeProvider: AiProviderType
        get() = AiProviderType.fromId(prefs.getString(KEY_PROVIDER, AiProviderType.GEMINI.id))
        set(value) = prefs.edit().putString(KEY_PROVIDER, value.id).apply()

    var geminiApiKey: String
        get() = secure.getString(KEY_GEMINI_API_KEY, "")?.trim().orEmpty()
        set(value) = secure.edit().putString(KEY_GEMINI_API_KEY, cleanApiKey(value)).apply()

    var geminiModel: String
        get() {
            val saved = prefs.getString(KEY_GEMINI_MODEL, null)?.trim().orEmpty()
            return if (saved.isEmpty() || saved in RETIRED_GEMINI_MODELS || saved.startsWith("gemini-1.") ||
                saved.startsWith("gemini-2.0")
            ) DEFAULT_GEMINI_MODEL else saved.removePrefix("models/")
        }
        set(value) = prefs.edit()
            .putString(KEY_GEMINI_MODEL, value.trim().removePrefix("models/").ifEmpty { DEFAULT_GEMINI_MODEL })
            .apply()

    var groqApiKey: String
        get() = secure.getString(KEY_GROQ_API_KEY, "")?.trim().orEmpty()
        set(value) = secure.edit().putString(KEY_GROQ_API_KEY, cleanApiKey(value)).apply()

    var groqModel: String
        get() {
            val saved = prefs.getString(KEY_GROQ_MODEL, null)?.trim().orEmpty()
            return if (saved.isEmpty() || saved in RETIRED_GROQ_MODELS || saved.startsWith("meta-llama/llama-4"))
                DEFAULT_GROQ_MODEL else saved
        }
        set(value) = prefs.edit().putString(KEY_GROQ_MODEL, value.trim().ifEmpty { DEFAULT_GROQ_MODEL }).apply()

    var giphyApiKey: String
        get() = secure.getString(KEY_GIPHY_API_KEY, "")?.trim().orEmpty()
        set(value) = secure.edit().putString(KEY_GIPHY_API_KEY, cleanApiKey(value)).apply()

    var autoFallbackOffline: Boolean
        get() = prefs.getBoolean(KEY_AUTO_FALLBACK_OFFLINE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_FALLBACK_OFFLINE, value).apply()

    /**
     * Cloud next-word prediction. Sends the text before the cursor to Gemini/Groq, so it is
     * OFF by default and must be enabled explicitly (new key => existing installs opt in again).
     */
    var aiContextSuggestionsEnabled: Boolean
        get() = prefs.getBoolean(KEY_AI_CONTEXT_SUGGESTIONS, false)
        set(value) = prefs.edit().putBoolean(KEY_AI_CONTEXT_SUGGESTIONS, value).apply()

    /** Wall-clock millis until which cloud prediction is paused (set after HTTP 429). */
    var aiPredictionPausedUntil: Long
        get() = prefs.getLong(KEY_AI_PREDICTION_PAUSED_UNTIL, 0L)
        set(value) = prefs.edit().putLong(KEY_AI_PREDICTION_PAUSED_UNTIL, value).apply()

    /**
     * Daily budget for automatic cloud predictions so they never exhaust the free quota needed by
     * explicit actions (Translate / Fix / Tone). Returns true and counts one request if allowed.
     */
    fun tryConsumeAiPredictionBudget(): Boolean {
        if (System.currentTimeMillis() < aiPredictionPausedUntil) return false
        val today = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val day = prefs.getString(KEY_AI_PREDICTION_DAY, null)
        val used = if (day == today) prefs.getInt(KEY_AI_PREDICTION_COUNT, 0) else 0
        if (used >= AI_PREDICTION_DAILY_LIMIT) return false
        prefs.edit().putString(KEY_AI_PREDICTION_DAY, today).putInt(KEY_AI_PREDICTION_COUNT, used + 1).apply()
        return true
    }

    // ------------------------------------------------------------------ Appearance & typing

    var activeLanguage: KeyboardLanguage
        get() = KeyboardLanguage.fromCode(prefs.getString(KEY_LANGUAGE, KeyboardLanguage.TR.code))
        set(value) = prefs.edit().putString(KEY_LANGUAGE, value.code).apply()

    var themeMode: ThemeMode
        get() = runCatching {
            ThemeMode.valueOf(prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name)
        }.getOrDefault(ThemeMode.SYSTEM)
        set(value) = prefs.edit().putString(KEY_THEME_MODE, value.name).apply()

    var heightMode: KeyboardHeightMode
        get() = runCatching {
            KeyboardHeightMode.valueOf(prefs.getString(KEY_HEIGHT_MODE, KeyboardHeightMode.NORMAL.name) ?: KeyboardHeightMode.NORMAL.name)
        }.getOrDefault(KeyboardHeightMode.NORMAL)
        set(value) = prefs.edit().putString(KEY_HEIGHT_MODE, value.name).apply()

    var oneHandedMode: OneHandedMode
        get() = runCatching {
            OneHandedMode.valueOf(prefs.getString(KEY_ONE_HANDED, OneHandedMode.OFF.name) ?: OneHandedMode.OFF.name)
        }.getOrDefault(OneHandedMode.OFF)
        set(value) = prefs.edit().putString(KEY_ONE_HANDED, value.name).apply()

    var hapticEnabled: Boolean
        get() = prefs.getBoolean(KEY_HAPTIC, true)
        set(value) = prefs.edit().putBoolean(KEY_HAPTIC, value).apply()

    /** 1 = Hafif, 2 = Orta (varsayılan), 3 = Güçlü */
    var hapticStrength: Int
        get() = prefs.getInt(KEY_HAPTIC_STRENGTH, 2).coerceIn(1, 3)
        set(value) = prefs.edit().putInt(KEY_HAPTIC_STRENGTH, value.coerceIn(1, 3)).apply()

    /** Key click sound. Off by default (like Gboard); the system touch-sound setting is also respected. */
    var soundEnabled: Boolean
        get() = prefs.getBoolean(KEY_SOUND, false)
        set(value) = prefs.edit().putBoolean(KEY_SOUND, value).apply()

    var keyPopupEnabled: Boolean
        get() = prefs.getBoolean(KEY_POPUP, true)
        set(value) = prefs.edit().putBoolean(KEY_POPUP, value).apply()

    /** Show digit hints (1..0) on the top letter row; long-press types the digit. */
    var numberHintsEnabled: Boolean
        get() = prefs.getBoolean(KEY_NUMBER_HINTS, true)
        set(value) = prefs.edit().putBoolean(KEY_NUMBER_HINTS, value).apply()

    var autoCapEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CAP, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CAP, value).apply()

    var doubleSpacePeriodEnabled: Boolean
        get() = prefs.getBoolean(KEY_DOUBLE_SPACE_PERIOD, true)
        set(value) = prefs.edit().putBoolean(KEY_DOUBLE_SPACE_PERIOD, value).apply()

    var suggestionsEnabled: Boolean
        get() = prefs.getBoolean(KEY_SUGGESTIONS, true)
        set(value) = prefs.edit().putBoolean(KEY_SUGGESTIONS, value).apply()

    var swipeTypingEnabled: Boolean
        get() = prefs.getBoolean(KEY_SWIPE_TYPING, true)
        set(value) = prefs.edit().putBoolean(KEY_SWIPE_TYPING, value).apply()

    /** Store copied text in the keyboard's clipboard history. */
    var clipboardHistoryEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLIPBOARD_HISTORY, true)
        set(value) = prefs.edit().putBoolean(KEY_CLIPBOARD_HISTORY, value).apply()

    // ------------------------------------------------------------------ Update check

    /** Automatic GitHub release check (on by default). Downloads only when the user taps "Güncelle". */
    var updateCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_UPDATE_CHECK, true)
        set(value) = prefs.edit().putBoolean(KEY_UPDATE_CHECK, value).apply()

    var lastUpdateCheck: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_UPDATE_CHECK, value).apply()

    /** Latest newer release found by a check (UpdateInfo JSON); cleared once installed or up to date. */
    var pendingUpdateJson: String?
        get() = prefs.getString(KEY_PENDING_UPDATE, null)
        set(value) = prefs.edit().putString(KEY_PENDING_UPDATE, value).apply()

    /** Release tag hidden with "Sonra" until the next check. */
    var dismissedUpdateTag: String?
        get() = prefs.getString(KEY_DISMISSED_UPDATE, null)
        set(value) = prefs.edit().putString(KEY_DISMISSED_UPDATE, value).apply()

    /** Release tag whose install continues automatically once "install unknown apps" is granted. */
    var installAfterPermissionTag: String?
        get() = prefs.getString(KEY_INSTALL_AFTER_PERMISSION, null)
        set(value) = prefs.edit().putString(KEY_INSTALL_AFTER_PERMISSION, value).apply()

    // ------------------------------------------------------------------ Clipboard history

    /**
     * Pinned items first, then newest. Unpinned items older than [CLIPBOARD_UNPINNED_TTL_MS]
     * (1 hour, like Gboard / Android 13 auto-clear) are dropped.
     */
    fun getClipboardItems(): List<ClipboardItem> {
        val now = System.currentTimeMillis()
        val all = cachedClipboard ?: parseClipboard().also { cachedClipboard = it }
        val fresh = all.filter { it.pinned || now - it.timestamp <= CLIPBOARD_UNPINNED_TTL_MS }
        if (fresh.size != all.size) saveClipboardItems(fresh)
        return fresh
    }

    /** Caller must already have filtered sensitive clips (ClipDescription.EXTRA_IS_SENSITIVE / password fields). */
    fun addClipboardItem(text: String) {
        if (!clipboardHistoryEnabled) return
        val clean = text.trim()
        if (clean.isEmpty() || clean.length > 2000) return
        val current = getClipboardItems().toMutableList()
        val existingIdx = current.indexOfFirst { it.text == clean }
        val wasPinned = if (existingIdx >= 0) current.removeAt(existingIdx).pinned else false
        current.add(0, ClipboardItem(text = clean, pinned = wasPinned, timestamp = System.currentTimeMillis()))
        val pinned = current.filter { it.pinned }.take(CLIPBOARD_MAX_PINNED)
        val unpinned = current.filter { !it.pinned }.take(CLIPBOARD_MAX_UNPINNED)
        saveClipboardItems(sortClipboard(pinned + unpinned))
    }

    fun toggleClipboardPin(text: String) {
        val items = getClipboardItems()
        val pinnedCount = items.count { it.pinned }
        val updated = items.map {
            if (it.text == text) {
                if (!it.pinned && pinnedCount >= CLIPBOARD_MAX_PINNED) it else it.copy(pinned = !it.pinned, timestamp = System.currentTimeMillis())
            } else it
        }
        saveClipboardItems(sortClipboard(updated))
    }

    fun deleteClipboardItem(text: String) {
        saveClipboardItems(getClipboardItems().filterNot { it.text == text })
    }

    fun clearUnpinnedClipboard() {
        saveClipboardItems(getClipboardItems().filter { it.pinned })
    }

    /** Removes everything, including pinned items. */
    fun clearAllClipboard() {
        saveClipboardItems(emptyList())
    }

    private fun sortClipboard(items: List<ClipboardItem>) =
        items.sortedWith(compareByDescending<ClipboardItem> { it.pinned }.thenByDescending { it.timestamp })

    private fun parseClipboard(): List<ClipboardItem> {
        val raw = clipboard.getString(KEY_CLIPBOARD_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val text = obj.optString("text")
                    if (text.isNotBlank()) {
                        add(ClipboardItem(text = text, pinned = obj.optBoolean("pinned", false), timestamp = obj.optLong("ts", 0L)))
                    }
                }
            }.let(::sortClipboard)
        }.getOrDefault(emptyList())
    }

    private fun saveClipboardItems(items: List<ClipboardItem>) {
        cachedClipboard = items
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(JSONObject().put("text", item.text).put("pinned", item.pinned).put("ts", item.timestamp))
        }
        clipboard.edit().putString(KEY_CLIPBOARD_JSON, arr.toString()).apply()
    }

    // ------------------------------------------------------------------ Text snippets

    fun getSnippets(): List<TextSnippet> = cachedSnippets ?: parseSnippets().also { cachedSnippets = it }

    private fun parseSnippets(): List<TextSnippet> {
        val raw = prefs.getString(KEY_SNIPPETS_JSON, null) ?: return DEFAULT_SNIPPETS
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val trig = obj.optString("trigger").trim()
                    val exp = obj.optString("expansion").trim()
                    if (trig.isNotEmpty() && exp.isNotEmpty()) add(TextSnippet(trig, exp))
                }
            }
        }.getOrDefault(DEFAULT_SNIPPETS)
    }

    fun saveSnippets(snippets: List<TextSnippet>) {
        cachedSnippets = snippets
        val arr = JSONArray()
        snippets.forEach { s -> arr.put(JSONObject().put("trigger", s.trigger).put("expansion", s.expansion)) }
        prefs.edit().putString(KEY_SNIPPETS_JSON, arr.toString()).apply()
    }

    fun addOrUpdateSnippet(trigger: String, expansion: String) {
        val trig = trigger.trim().lowercase()
        val exp = expansion.trim()
        if (trig.isEmpty() || exp.isEmpty()) return
        val list = getSnippets().filterNot { it.trigger.equals(trig, ignoreCase = true) }.toMutableList()
        list.add(0, TextSnippet(trig, exp))
        saveSnippets(list)
    }

    fun removeSnippet(trigger: String) {
        saveSnippets(getSnippets().filterNot { it.trigger.equals(trigger, ignoreCase = true) })
    }

    // ------------------------------------------------------------------ Custom AI prompt presets

    fun getCustomPrompts(): List<String> {
        val raw = prefs.getString(KEY_CUSTOM_PROMPTS_JSON, null) ?: return DEFAULT_PROMPTS
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i).trim()
                    if (s.isNotEmpty()) add(s)
                }
            }.ifEmpty { DEFAULT_PROMPTS }
        }.getOrDefault(DEFAULT_PROMPTS)
    }

    fun addCustomPrompt(prompt: String) {
        val clean = prompt.trim()
        if (clean.isEmpty()) return
        val list = getCustomPrompts().filterNot { it.equals(clean, ignoreCase = true) }.toMutableList()
        list.add(0, clean)
        saveCustomPrompts(list.take(15))
    }

    fun removeCustomPrompt(prompt: String) {
        val updated = getCustomPrompts().filterNot { it == prompt }
        saveCustomPrompts(updated.ifEmpty { DEFAULT_PROMPTS })
    }

    private fun saveCustomPrompts(prompts: List<String>) {
        val arr = JSONArray()
        prompts.forEach { arr.put(it) }
        prefs.edit().putString(KEY_CUSTOM_PROMPTS_JSON, arr.toString()).apply()
    }

    // ------------------------------------------------------------------ Recent emojis

    fun getRecentEmojis(): List<String> {
        val raw = prefs.getString(KEY_RECENT_EMOJIS, null) ?: return DEFAULT_RECENT_EMOJIS
        return raw.split(",").filter { it.isNotBlank() }.ifEmpty { DEFAULT_RECENT_EMOJIS }
    }

    fun recordRecentEmoji(emoji: String) {
        val updated = (listOf(emoji) + getRecentEmojis().filterNot { it == emoji }).take(24)
        prefs.edit().putString(KEY_RECENT_EMOJIS, updated.joinToString(",")).apply()
    }

    // ------------------------------------------------------------------ Personal dictionary

    /**
     * Learned words that were typed at least twice or explicitly confirmed (picked from the
     * suggestion strip). Single typos therefore never pollute suggestions.
     */
    fun getUserWords(): Set<String> {
        cachedUserWordSet?.let { return it }
        val set = userWordStats().filterValues { it.count >= PROMOTE_AFTER_USES }.keys.toSet()
        cachedUserWordSet = set
        return set
    }

    /**
     * Records one use of [word]. [confirmed] = the user picked it explicitly or it exists in the
     * dictionary; it is then promoted immediately. Callers must skip password / incognito /
     * no-suggestion fields. Writes are coalesced (see [flush]).
     */
    fun learnWord(word: String, confirmed: Boolean = false) {
        val clean = word.trim()
        if (clean.length < 3 || clean.length > 28 || !clean.all { it.isLetter() }) return
        val stats = userWordStats()
        val old = stats[clean]
        val inc = if (confirmed) PROMOTE_AFTER_USES else 1
        stats[clean] = WordStat((old?.count ?: 0) + inc, System.currentTimeMillis())
        if (stats.size > MAX_USER_WORDS) {
            stats.entries.sortedBy { it.value.lastUsed }.take(stats.size - MAX_USER_WORDS).forEach { stats.remove(it.key) }
        }
        cachedUserWordSet = null
        scheduleLearningWrite()
    }

    // ------------------------------------------------------------------ Personal bigrams (prevWord -> nextWord)

    fun learnBigram(prevWord: String, nextWord: String) {
        val p = prevWord.trim().lowercase()
        val n = nextWord.trim()
        if (p.length < 2 || n.length < 2 || p.length > 20 || n.length > 24) return
        if (!p.all { it.isLetter() } || !n.all { it.isLetter() }) return
        val map = bigrams()
        val list = mutableListOf(n)
        map[p]?.forEach { if (!it.equals(n, ignoreCase = true)) list.add(it) }
        map.remove(p)
        map[p] = list.take(MAX_NEXT_PER_WORD) // re-insert => most recently used at the end (LinkedHashMap order)
        while (map.size > MAX_BIGRAM_KEYS) map.remove(map.keys.first())
        scheduleLearningWrite()
    }

    fun getLearnedNextWords(prevWord: String): List<String> {
        val p = prevWord.trim().lowercase()
        if (p.isEmpty()) return emptyList()
        return bigrams()[p].orEmpty()
    }

    /** Deletes learned words and bigrams. */
    fun clearLearnedData() {
        synchronized(lock) {
            cachedUserWordStats = linkedMapOf()
            cachedUserWordSet = emptySet()
            cachedBigrams = linkedMapOf()
        }
        mainHandler.removeCallbacks(writeLearningRunnable)
        learning.edit().clear().apply()
    }

    /** Persists pending learning data now (call from onFinishInputView / onDestroy). */
    fun flush() {
        mainHandler.removeCallbacks(writeLearningRunnable)
        writeLearning()
    }

    fun cycleProvider(): AiProviderType {
        val next = when (activeProvider) {
            AiProviderType.GEMINI -> AiProviderType.GROQ
            AiProviderType.GROQ -> AiProviderType.OFFLINE
            AiProviderType.OFFLINE -> AiProviderType.GEMINI
        }
        activeProvider = next
        return next
    }

    // ------------------------------------------------------------------ internals

    private data class WordStat(val count: Int, val lastUsed: Long)

    private fun userWordStats(): LinkedHashMap<String, WordStat> = synchronized(lock) {
        cachedUserWordStats ?: run {
            val map = linkedMapOf<String, WordStat>()
            learning.getString(KEY_USER_WORDS_JSON, null)?.let { raw ->
                runCatching {
                    val obj = JSONObject(raw)
                    obj.keys().forEach { w ->
                        val arr = obj.optJSONArray(w)
                        if (arr != null) map[w] = WordStat(arr.optInt(0, 1), arr.optLong(1, 0L))
                    }
                }
            }
            cachedUserWordStats = map
            map
        }
    }

    private fun bigrams(): LinkedHashMap<String, List<String>> = synchronized(lock) {
        cachedBigrams ?: run {
            val map = linkedMapOf<String, List<String>>()
            learning.getString(KEY_BIGRAMS_JSON, null)?.let { raw ->
                runCatching {
                    val obj = JSONObject(raw)
                    obj.keys().forEach { k ->
                        val arr = obj.optJSONArray(k) ?: return@forEach
                        map[k] = (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
                    }
                }
            }
            cachedBigrams = map
            map
        }
    }

    private fun scheduleLearningWrite() {
        mainHandler.removeCallbacks(writeLearningRunnable)
        mainHandler.postDelayed(writeLearningRunnable, LEARNING_WRITE_DELAY_MS)
    }

    private fun writeLearning() {
        val words = synchronized(lock) { cachedUserWordStats?.let { LinkedHashMap(it) } }
        val grams = synchronized(lock) { cachedBigrams?.let { LinkedHashMap(it) } }
        if (words == null && grams == null) return
        val edit = learning.edit()
        if (words != null) {
            val obj = JSONObject()
            words.forEach { (w, s) -> obj.put(w, JSONArray().put(s.count).put(s.lastUsed)) }
            edit.putString(KEY_USER_WORDS_JSON, obj.toString())
        }
        if (grams != null) {
            val obj = JSONObject()
            grams.forEach { (k, v) -> obj.put(k, JSONArray().apply { v.forEach { put(it) } }) }
            edit.putString(KEY_BIGRAMS_JSON, obj.toString())
        }
        edit.apply()
    }

    private val writeLearningRunnable = Runnable { writeLearning() }

    private fun cleanApiKey(value: String): String =
        value.trim()
            .removePrefix("Bearer ").removePrefix("bearer ")
            .removePrefix("key=")
            .trim().trim('"', '\'', '`')
            .filterNot { it.isWhitespace() }

    /** One-time move of secrets and personal data out of the backed-up settings file. */
    private fun migrateIfNeeded() {
        if (prefs.getInt(KEY_SCHEMA_VERSION, 1) >= SCHEMA_VERSION) return
        synchronized(migrationLock) {
            if (prefs.getInt(KEY_SCHEMA_VERSION, 1) >= SCHEMA_VERSION) return
            val oldEdit = prefs.edit()
            val secureEdit = secure.edit()
            listOf(KEY_GEMINI_API_KEY, KEY_GROQ_API_KEY, KEY_GIPHY_API_KEY).forEach { k ->
                prefs.getString(k, null)?.let { if (it.isNotBlank()) secureEdit.putString(k, it.trim()) }
                oldEdit.remove(k)
            }
            prefs.getString(LEGACY_KEY_CLIPBOARD_JSON, null)?.let {
                clipboard.edit().putString(KEY_CLIPBOARD_JSON, it).apply()
            }
            oldEdit.remove(LEGACY_KEY_CLIPBOARD_JSON)
            val legacyWords = prefs.getStringSet(LEGACY_KEY_USER_WORDS, null)
            val legacyBigrams = prefs.getString(LEGACY_KEY_BIGRAMS_JSON, null)
            val learnEdit = learning.edit()
            if (!legacyWords.isNullOrEmpty()) {
                val obj = JSONObject()
                val now = System.currentTimeMillis()
                legacyWords.forEach { obj.put(it, JSONArray().put(PROMOTE_AFTER_USES).put(now)) }
                learnEdit.putString(KEY_USER_WORDS_JSON, obj.toString())
            }
            if (legacyBigrams != null) learnEdit.putString(KEY_BIGRAMS_JSON, legacyBigrams)
            learnEdit.apply()
            oldEdit.remove(LEGACY_KEY_USER_WORDS).remove(LEGACY_KEY_BIGRAMS_JSON)
            oldEdit.remove(LEGACY_KEY_AI_CONTEXT_SUGGESTIONS)
            secureEdit.apply()
            oldEdit.putInt(KEY_SCHEMA_VERSION, SCHEMA_VERSION).apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "ikey_ai_prefs"
        const val PRIVATE_PREFS_NAME = "ikey_private"
        const val LEARNING_PREFS_NAME = "ikey_learning"
        const val CLIPBOARD_PREFS_NAME = "ikey_clipboard"

        private const val SCHEMA_VERSION = 2
        private const val KEY_SCHEMA_VERSION = "schema_version"

        private const val KEY_PROVIDER = "ai_provider"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_GROQ_API_KEY = "groq_api_key"
        private const val KEY_GROQ_MODEL = "groq_model"
        private const val KEY_GIPHY_API_KEY = "giphy_api_key"
        private const val KEY_AUTO_FALLBACK_OFFLINE = "auto_fallback_offline"
        private const val KEY_LANGUAGE = "keyboard_language"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_HEIGHT_MODE = "height_mode"
        private const val KEY_ONE_HANDED = "one_handed_mode"
        private const val KEY_HAPTIC = "haptic_enabled"
        private const val KEY_HAPTIC_STRENGTH = "haptic_strength"
        private const val KEY_SOUND = "sound_enabled_v2"
        private const val KEY_POPUP = "key_popup_enabled"
        private const val KEY_NUMBER_HINTS = "number_hints_enabled"
        private const val KEY_AUTO_CAP = "auto_cap_enabled"
        private const val KEY_DOUBLE_SPACE_PERIOD = "double_space_period"
        private const val KEY_SUGGESTIONS = "suggestions_enabled"
        private const val KEY_SWIPE_TYPING = "swipe_typing_enabled"
        private const val KEY_CLIPBOARD_HISTORY = "clipboard_history_enabled"
        private const val KEY_AI_CONTEXT_SUGGESTIONS = "ai_context_suggestions_v2"
        private const val LEGACY_KEY_AI_CONTEXT_SUGGESTIONS = "ai_context_suggestions"
        private const val KEY_AI_PREDICTION_DAY = "ai_prediction_day"
        private const val KEY_AI_PREDICTION_COUNT = "ai_prediction_count"
        private const val KEY_AI_PREDICTION_PAUSED_UNTIL = "ai_prediction_paused_until"
        private const val KEY_UPDATE_CHECK = "update_check_enabled"
        private const val KEY_LAST_UPDATE_CHECK = "last_update_check"
        private const val KEY_PENDING_UPDATE = "pending_update_json"
        private const val KEY_DISMISSED_UPDATE = "dismissed_update_tag"
        private const val KEY_INSTALL_AFTER_PERMISSION = "install_after_permission_tag"
        private const val KEY_SNIPPETS_JSON = "snippets_json"
        private const val KEY_CUSTOM_PROMPTS_JSON = "custom_prompts_json"
        private const val KEY_RECENT_EMOJIS = "recent_emojis"

        private const val KEY_CLIPBOARD_JSON = "clipboard_items_json"
        private const val KEY_USER_WORDS_JSON = "user_words_v2"
        private const val KEY_BIGRAMS_JSON = "user_bigrams_json"
        private const val LEGACY_KEY_CLIPBOARD_JSON = "clipboard_items_json"
        private const val LEGACY_KEY_USER_WORDS = "user_dictionary_words"
        private const val LEGACY_KEY_BIGRAMS_JSON = "user_bigrams_json"

        const val AI_PREDICTION_DAILY_LIMIT = 150
        const val CLIPBOARD_UNPINNED_TTL_MS = 60L * 60L * 1000L
        const val CLIPBOARD_MAX_UNPINNED = 20
        const val CLIPBOARD_MAX_PINNED = 25
        private const val MAX_USER_WORDS = 1500
        private const val MAX_BIGRAM_KEYS = 1500
        private const val MAX_NEXT_PER_WORD = 5
        private const val PROMOTE_AFTER_USES = 2
        private const val LEARNING_WRITE_DELAY_MS = 4000L

        // Verified 2026-12-05 against Google AI Studio / Groq docs (see AI audit). If a model is
        // retired later, the providers auto-discover an available one on 404 / model_decommissioned.
        const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"
        const val DEFAULT_GROQ_MODEL = "openai/gpt-oss-20b"

        val GEMINI_MODEL_OPTIONS = listOf("gemini-3.5-flash-lite", "gemini-3.6-flash")
        val GROQ_MODEL_OPTIONS = listOf("openai/gpt-oss-20b", "openai/gpt-oss-120b")

        private val RETIRED_GEMINI_MODELS = setOf(
            "gemini-2.0-flash", "gemini-2.0-flash-lite", "gemini-2.5-flash", "gemini-2.5-flash-lite",
            "gemini-2.5-pro", "gemini-1.5-flash", "gemini-1.5-pro"
        )
        private val RETIRED_GROQ_MODELS = setOf(
            "llama-3.3-70b-versatile", "llama-3.1-8b-instant", "qwen/qwen3-32b", "gemma2-9b-it",
            "llama3-70b-8192", "llama3-8b-8192", "mixtral-8x7b-32768", "deepseek-r1-distill-llama-70b"
        )

        val DEFAULT_SNIPPETS = listOf(
            TextSnippet("slm", "Selam, nasılsın?"),
            TextSnippet("tşk", "Teşekkür ederim, iyi çalışmalar!"),
            TextSnippet("grş", "Görüşmek üzere, kendine iyi bak.")
        )

        val DEFAULT_PROMPTS = listOf(
            "İngilizce kibar yanıt yaz",
            "Resmi e-postaya çevir",
            "Kısaca özetle",
            "Daha ikna edici yap",
            "Türkçeye doğal çevir"
        )

        val DEFAULT_RECENT_EMOJIS = listOf(
            "😀", "😂", "❤️", "👍", "🙏", "🔥", "🎉", "😍",
            "😊", "🤔", "👏", "✨", "🙌", "😎", "👌", "🇹🇷"
        )

        // ---- process-wide caches (SharedPreferences objects are process singletons too) ----
        private val lock = Any()
        private val migrationLock = Any()
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
        @Volatile private var cachedClipboard: List<ClipboardItem>? = null
        @Volatile private var cachedSnippets: List<TextSnippet>? = null
        @Volatile private var cachedUserWordSet: Set<String>? = null
        private var cachedUserWordStats: LinkedHashMap<String, WordStat>? = null
        private var cachedBigrams: LinkedHashMap<String, List<String>>? = null
    }

    // ------------------------------------------------------------------ Appended by Agent A (AI / settings)

    /**
     * When the selected cloud engine answers 429 (free limit) or 5xx, retry once with the other
     * cloud engine — only if a key for it is configured. On by default.
     */
    var autoFallbackCloud: Boolean
        get() = prefs.getBoolean("auto_fallback_cloud", true)
        set(value) = prefs.edit().putBoolean("auto_fallback_cloud", value).apply()

    // ------------------------------------------------------------------ Turkish layout (v2.7.1)

    /** Turkish letter layout: Gboard "Türkçe (Türkiye)" QWERTY (default) or the 12-column Turkish Q. */
    var turkishLayout: TurkishLayout
        get() = TurkishLayout.fromName(prefs.getString("turkish_layout", null))
        set(value) = prefs.edit().putString("turkish_layout", value.name).apply()

    /**
     * Turkish QWERTY: on space, an unknown word typed without Turkish letters is replaced by the
     * dictionary word that only differs in ç ğ ı ö ş ü ("cok" -> "çok"). Backspace right after undoes it.
     */
    var autoTurkishCharsEnabled: Boolean
        get() = prefs.getBoolean("auto_turkish_chars", true)
        set(value) = prefs.edit().putBoolean("auto_turkish_chars", value).apply()

    /** Space / punctuation fixes clear typos ("merhabs" -> "merhaba"); backspace undoes it. */
    var autoCorrectEnabled: Boolean
        get() = prefs.getBoolean("auto_correct", true)
        set(value) = prefs.edit().putBoolean("auto_correct", value).apply()

    /** Likely next words in the strip after a finished word. */
    var nextWordPredictionEnabled: Boolean
        get() = prefs.getBoolean("next_word_prediction", true)
        set(value) = prefs.edit().putBoolean("next_word_prediction", value).apply()
}
