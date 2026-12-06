package com.ikeyai.keyboard.data

import android.content.Context
import com.ikeyai.keyboard.ime.KeyboardLanguage
import java.util.Locale
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Local language engine of the keyboard: word completion, keyboard-aware typo correction,
 * auto-correction, next-word prediction, snippet expansion and the glide (swipe) decoder.
 *
 * Data (assets, built by tools/build_dictionaries.py):
 *  - dict_tr.txt / dict_en.txt: frequency-ranked words (150k Turkish, 60k English),
 *  - bigram_tr.txt / bigram_en.txt: most likely next words per previous word ("<s>" = sentence start).
 *
 * Index per language: rank-ordered entries, a folded-sorted array for O(log n) prefix lookups,
 * (first letter, last letter) buckets for the glide decoder and the next-word table.
 * Scores are log-frequency based, so common words beat rare ones unless the input says otherwise.
 *
 * Pure Kotlin/JVM (no Android APIs besides [loadFromAssets]) so it can be unit-tested.
 */
object WordSuggester {

    private class DictEntry(
        /** Display form: lowercase, or capitalised for proper nouns ("İstanbul", "I'm"). */
        val word: String,
        val lower: String,
        val folded: String,
        val rank: Int,
        /** Log-frequency score: ~11.3 for the most common word, ~0.1 at rank 150k. */
        val freq: Float
    )

    data class Suggestion(
        val display: String,
        val replacement: String,
        val isSnippet: Boolean = false,
        val isAiContext: Boolean = false,
        /** The word exactly as typed, offered next to an auto-correction. */
        val isVerbatim: Boolean = false
    )

    private class LangIndex(
        val locale: Locale,
        /** Rank order (most frequent first). */
        val entries: Array<DictEntry>,
        /** Sorted by folded form (ties: rank) for prefix-range binary search. */
        val sorted: Array<DictEntry>,
        val sortedKeys: Array<String>,
        /** Glide buckets: [bucketKey] of (first folded char, last folded char) -> ranks. */
        val glideBuckets: HashMap<Int, IntArray>,
        /** Lowercase previous word (or [SENTENCE_START]) -> ranks of likely next words. */
        val bigrams: HashMap<String, IntArray>
    ) {
        val fuzzyPoolSize: Int = min(FUZZY_POOL_SIZE, entries.size)
    }

    private class UserIndex(val source: Set<String>, val entries: List<DictEntry>)

    const val SENTENCE_START = "<s>"

    private const val FUZZY_POOL_SIZE = 30000
    private const val SCORE_BASE = 12.0
    private const val SECONDARY_FACTOR = 0.7f
    private const val USER_WORD_SCORE = 9.5f
    private const val CONTEXT_WORD_SCORE = 11.5f
    private const val BIGRAM_BONUS = 2.4f
    private const val LENGTH_PENALTY = 0.04f
    private const val FUZZY_COST_WEIGHT = 2.6f
    private const val MAX_WORD_LENGTH = 32

    private val trLocale = Locale("tr", "TR")

    @Volatile
    private var assetsLoaded = false

    @Volatile
    private var trIndex: LangIndex

    @Volatile
    private var enIndex: LangIndex

    @Volatile
    private var userIndex: UserIndex? = null

    private val fallbackTurkish = listOf(
        "merhaba", "selam", "teşekkürler", "teşekkür", "lütfen", "tamam", "görüşürüz", "görüşelim",
        "görüşmek", "nasılsın", "iyiyim", "harika", "güzel", "mükemmel", "toplantı", "yarın", "bugün",
        "şimdi", "akşam", "sabah", "birlikte", "burada", "orada", "nerede", "neredesin", "neden",
        "nasıl", "zaman", "saat", "kaçta", "olabilir", "olur", "olmaz", "evet", "hayır", "belki",
        "tabii", "elbette", "kesinlikle", "maalesef", "üzgünüm", "kusura", "bakma", "bekliyorum",
        "geliyorum", "geleceğim", "gidiyorum", "yapıyorum", "çalışıyorum", "bakıyorum", "yazıyorum",
        "gönderdim", "gönderiyorum", "anladım", "düşünüyorum", "istiyorum", "gerekiyor", "lazım",
        "mümkün", "yardım", "destek", "bilgi", "bilgisayar", "dosya", "mesaj", "telefon", "adres",
        "konum", "proje", "uygulama", "klavye", "yapay", "zeka", "çeviri", "İngilizce", "Türkçe",
        "çünkü", "herkes", "yalnız", "yanlış", "doğru", "önemli", "acil", "kontrol", "tebrikler"
    )

    private val fallbackEnglish = listOf(
        "hello", "thanks", "thank", "please", "sorry", "great", "awesome", "perfect", "meeting",
        "tomorrow", "today", "tonight", "morning", "afternoon", "evening", "together", "where",
        "when", "what", "why", "how", "would", "could", "should", "maybe", "sure", "definitely",
        "absolutely", "unfortunately", "waiting", "coming", "going", "working", "looking", "writing",
        "sending", "understand", "thinking", "possible", "available", "schedule", "confirm", "update",
        "project", "keyboard", "message", "email", "address", "location", "details", "document"
    )

    private val turkishTypos = mapOf(
        "herkez" to "herkes",
        "herkeze" to "herkese",
        "yanlız" to "yalnız",
        "yanliz" to "yalnız",
        "yalnış" to "yanlış",
        "yalnis" to "yanlış",
        "şarz" to "şarj",
        "sarz" to "şarj",
        "birşey" to "bir şey",
        "birsey" to "bir şey",
        "herşey" to "her şey",
        "hersey" to "her şey",
        "hiçbirşey" to "hiçbir şey",
        "tesekkur" to "teşekkür",
        "tesekkurler" to "teşekkürler",
        "degil" to "değil",
        "deyil" to "değil",
        "simdiden" to "şimdiden",
        "gorusuruz" to "görüşürüz",
        "gelicem" to "geleceğim",
        "gidicem" to "gideceğim",
        "yapicam" to "yapacağım",
        "yapiyorum" to "yapıyorum",
        "nasilsin" to "nasılsın",
        "gunaydin" to "günaydın",
        "aksam" to "akşam",
        "cunku" to "çünkü",
        "ozur" to "özür",
        "lutfen" to "lütfen",
        "yarin" to "yarın",
        "bugun" to "bugün",
        "simdi" to "şimdi",
        "toplanti" to "toplantı",
        "mrhaba" to "merhaba",
        "tamm" to "tamam"
    )

    private val englishTypos = mapOf(
        "teh" to "the",
        "dont" to "don't",
        "cant" to "can't",
        "wont" to "won't",
        "im" to "I'm",
        "ive" to "I've",
        "didnt" to "didn't",
        "doesnt" to "doesn't",
        "isnt" to "isn't",
        "arent" to "aren't",
        "thats" to "that's",
        "whats" to "what's",
        "recieve" to "receive",
        "definately" to "definitely",
        "seperate" to "separate",
        "untill" to "until",
        "thx" to "thanks",
        "pls" to "please"
    )

    /**
     * Everyday chat phrases, shown before the corpus table (Tatoeba sentences are textbook-like:
     * after "merhaba" they prefer "demek"). Also the fallback when the bigram assets are missing.
     */
    private val trNextWords = mapOf(
        "merhaba" to listOf("nasılsın", "arkadaşlar", "hocam"),
        "selam" to listOf("nasılsın", "naber", "arkadaşlar"),
        "günaydın" to listOf("nasılsın", "canım", "herkese"),
        "iyi" to listOf("günler", "akşamlar", "geceler"),
        "teşekkür" to listOf("ederim", "ederiz", "ediyorum"),
        "teşekkürler" to listOf("çok", "hocam", "canım"),
        "çok" to listOf("teşekkürler", "güzel", "iyi"),
        "görüşmek" to listOf("üzere", "dileğiyle", "isterim"),
        "kusura" to listOf("bakma", "bakmayın", "kalma"),
        "özür" to listOf("dilerim", "diliyorum", "dilerim"),
        "kolay" to listOf("gelsin", "olsun", "değil"),
        "geçmiş" to listOf("olsun", "olsun", "olsun"),
        "hayırlı" to listOf("olsun", "işler", "günler"),
        "hoş" to listOf("geldin", "geldiniz", "bulduk"),
        "güle" to listOf("güle", "güle", "güle"),
        "seni" to listOf("seviyorum", "özledim", "bekliyorum"),
        "doğum" to listOf("günün", "günü", "günüm"),
        "kutlu" to listOf("olsun", "olsun", "olsun"),
        "ne" to listOf("zaman", "yapıyorsun", "haber"),
        "yarın" to listOf("görüşürüz", "sabah", "akşam"),
        "bir" to listOf("şey", "dakika", "saniye"),
        "her" to listOf("şey", "zaman", "gün"),
        "allah" to listOf("razı", "korusun", "kavuştursun"),
        "razı" to listOf("olsun", "olsun", "olsun"),
        "nasıl" to listOf("gidiyor", "olur", "yani")
    )

    private val enNextWords = mapOf(
        "thank" to listOf("you", "you so much", "goodness"),
        "thanks" to listOf("for", "a lot", "so much"),
        "how" to listOf("are", "about", "much"),
        "see" to listOf("you", "you soon", "you tomorrow"),
        "good" to listOf("morning", "night", "luck"),
        "happy" to listOf("birthday", "new", "to"),
        "let" to listOf("me", "us", "you"),
        "have" to listOf("a", "fun", "you"),
        "talk" to listOf("to", "soon", "later"),
        "i" to listOf("am", "will", "have")
    )

    /** Keyboard neighbours on QWERTY (a..z): a substitution between them is a likely slip. */
    private val adjacent: Array<BooleanArray> = run {
        val map = GlideKeyMap.qwerty()
        Array(26) { a ->
            BooleanArray(26) { b ->
                val ia = map.keyOf('a' + a)
                val ib = map.keyOf('a' + b)
                if (a == b || ia < 0 || ib < 0) {
                    false
                } else {
                    val dx = (map.xs[ia] - map.xs[ib]) / map.keyWidth
                    val dy = (map.ys[ia] - map.ys[ib]) / map.keyHeight
                    dx * dx + dy * dy <= 1.15f * 1.15f
                }
            }
        }
    }

    init {
        trIndex = buildIndex(fallbackTurkish, trLocale, emptyList())
        enIndex = buildIndex(fallbackEnglish, Locale.US, emptyList())
    }

    // =========================================================================================
    // Loading
    // =========================================================================================

    fun loadFromAssets(context: Context) {
        if (assetsLoaded) return
        runCatching {
            val tr = readAssetLines(context, "dict_tr.txt").ifEmpty { fallbackTurkish }
            val en = readAssetLines(context, "dict_en.txt").ifEmpty { fallbackEnglish }
            val trBigrams = runCatching { readAssetLines(context, "bigram_tr.txt") }.getOrDefault(emptyList())
            val enBigrams = runCatching { readAssetLines(context, "bigram_en.txt") }.getOrDefault(emptyList())
            rebuildIndex(tr, en, trBigrams, enBigrams)
            assetsLoaded = true
        }
    }

    fun loadFromLists(
        trList: List<String>,
        enList: List<String>,
        trBigrams: List<String> = emptyList(),
        enBigrams: List<String> = emptyList()
    ) {
        rebuildIndex(trList.ifEmpty { fallbackTurkish }, enList.ifEmpty { fallbackEnglish }, trBigrams, enBigrams)
    }

    private fun readAssetLines(context: Context, fileName: String): List<String> =
        context.assets.open(fileName).bufferedReader().useLines { lines ->
            lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
        }

    private fun rebuildIndex(trList: List<String>, enList: List<String>, trBigrams: List<String>, enBigrams: List<String>) {
        val tr = buildIndex(trList, trLocale, trBigrams)
        val en = buildIndex(enList, Locale.US, enBigrams)
        trIndex = tr
        enIndex = en
    }

    private fun freqScoreOf(rank: Int): Float = (SCORE_BASE - ln(rank + 2.0)).toFloat()

    private fun makeEntry(word: String, rank: Int, locale: Locale): DictEntry {
        val lower = word.lowercase(locale).let { if (it == word) word else it }
        val folded = foldTurkish(word).let { if (it == lower) lower else it }
        return DictEntry(word, lower, folded, rank, freqScoreOf(rank))
    }

    private fun bucketKey(first: Char, last: Char): Int = (first.code shl 16) or last.code

    private fun buildIndex(words: List<String>, locale: Locale, bigramLines: List<String>): LangIndex {
        val byLower = HashMap<String, Int>(words.size * 2)
        val list = ArrayList<DictEntry>(words.size)
        for (w in words) {
            val t = w.trim()
            if (t.isEmpty() || t.length > MAX_WORD_LENGTH) continue
            val e = makeEntry(t, list.size, locale)
            if (byLower.putIfAbsent(e.lower, list.size) == null) list.add(e)
        }
        val entries = list.toTypedArray()
        val sorted = entries.copyOf()
        sorted.sortWith(compareBy<DictEntry> { it.folded }.thenBy { it.rank })
        val keys = Array(sorted.size) { sorted[it].folded }

        val bucketLists = HashMap<Int, ArrayList<Int>>()
        for (e in entries) {
            val f = e.folded
            if (f.length < 2 || f.contains(' ')) continue
            bucketLists.getOrPut(bucketKey(f.first(), lastLetter(f))) { ArrayList(4) }.add(e.rank)
        }
        val buckets = HashMap<Int, IntArray>(bucketLists.size * 2)
        bucketLists.forEach { (k, v) -> buckets[k] = v.toIntArray() }

        val bigrams = HashMap<String, IntArray>(bigramLines.size * 2)
        for (line in bigramLines) {
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            val prev = line.substring(0, tab).lowercase(locale)
            val ids = line.substring(tab + 1).split(' ').mapNotNull { byLower[it.lowercase(locale)] }
            if (ids.isNotEmpty()) bigrams[prev] = ids.toIntArray()
        }
        return LangIndex(locale, entries, sorted, keys, buckets, bigrams)
    }

    /** Last letter of a folded word, skipping a trailing apostrophe part ("don't" -> 't'). */
    private fun lastLetter(folded: String): Char {
        for (i in folded.length - 1 downTo 0) if (folded[i].isLetter()) return folded[i]
        return folded.last()
    }

    /** Folded user words, rebuilt only when the caller passes a different set instance. */
    private fun userEntries(userWords: Set<String>): List<DictEntry> {
        if (userWords.isEmpty()) return emptyList()
        val cached = userIndex
        if (cached != null && cached.source === userWords) return cached.entries
        val built = userWords.mapIndexed { idx, w -> makeEntry(w, idx, trLocale) }
        userIndex = UserIndex(userWords, built)
        return built
    }

    private fun primary(language: KeyboardLanguage) = if (language == KeyboardLanguage.TR) trIndex else enIndex
    private fun secondary(language: KeyboardLanguage) = if (language == KeyboardLanguage.TR) enIndex else trIndex
    private fun localeOf(language: KeyboardLanguage) = if (language == KeyboardLanguage.TR) trLocale else Locale.US

    fun foldTurkish(input: String): String {
        val sb = StringBuilder(input.length)
        for (c in input) {
            sb.append(
                when (c) {
                    'ç', 'Ç' -> 'c'
                    'ğ', 'Ğ' -> 'g'
                    'ı', 'İ', 'I' -> 'i'
                    'ö', 'Ö' -> 'o'
                    'ş', 'Ş' -> 's'
                    'ü', 'Ü' -> 'u'
                    else -> c.lowercaseChar()
                }
            )
        }
        return sb.toString()
    }

    // =========================================================================================
    // Lookups
    // =========================================================================================

    /** Index range [lo, hi) of entries whose folded form starts with [prefix]. */
    private fun prefixRange(index: LangIndex, prefix: String): IntRange {
        val keys = index.sortedKeys
        val lo = lowerBound(keys, prefix)
        val hi = lowerBound(keys, prefix + '￿')
        return lo until hi
    }

    private fun lowerBound(keys: Array<String>, target: String): Int {
        var lo = 0
        var hi = keys.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (keys[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun findExact(index: LangIndex, word: String): DictEntry? {
        val lower = word.lowercase(index.locale)
        val folded = foldTurkish(word)
        var i = lowerBound(index.sortedKeys, folded)
        while (i < index.sorted.size && index.sortedKeys[i] == folded) {
            if (index.sorted[i].lower == lower) return index.sorted[i]
            i++
        }
        return null
    }

    private fun hasFoldedMatch(index: LangIndex, folded: String): Boolean {
        val i = lowerBound(index.sortedKeys, folded)
        return i < index.sortedKeys.size && index.sortedKeys[i] == folded
    }

    /** True if [word] (case-insensitive) is in the active or the secondary dictionary. */
    fun isKnownWord(word: String, language: KeyboardLanguage): Boolean {
        if (word.isEmpty()) return false
        return findExact(primary(language), word) != null || findExact(secondary(language), word) != null
    }

    private fun isUserWord(word: String, lower: String, userWords: Set<String>): Boolean =
        word in userWords || lower in userWords || word.lowercase(Locale.US) in userWords

    private fun bigramRow(index: LangIndex, prevWord: String): IntArray? {
        if (prevWord.isEmpty()) return null
        return index.bigrams[prevWord.lowercase(index.locale)]
    }

    private fun bigramBonus(row: IntArray?, rank: Int): Float {
        if (row == null) return 0f
        for (i in row.indices) if (row[i] == rank) return BIGRAM_BONUS - 0.2f * i
        return 0f
    }

    // =========================================================================================
    // Turkish letters & auto-correction
    // =========================================================================================

    /**
     * Turkish QWERTY auto-correction of Turkish letters: for a word typed with plain Latin letters
     * that is neither a known (TR/EN) nor a user word, returns the most frequent Turkish dictionary
     * word that differs only in ç ğ ı ö ş ü ("cok" -> "çok", "Isik" -> "Işık"); otherwise null.
     * ALL-CAPS words (acronyms) and words with digits or apostrophes are never touched.
     */
    fun turkishCharFix(word: String, userWords: Set<String> = emptySet()): String? {
        if (word.length < 2 || word.length > MAX_WORD_LENGTH) return null
        if (!word.all { it in 'a'..'z' || it in 'A'..'Z' || it == 'İ' }) return null
        if (word.drop(1).any { it.isUpperCase() }) return null
        if (isKnownWord(word, KeyboardLanguage.TR)) return null
        val lower = word.lowercase(trLocale)
        if (isUserWord(word, lower, userWords)) return null
        val folded = foldTurkish(word)
        val index = trIndex
        var best: DictEntry? = null
        // Sorted by folded form: the exact folded matches come first in the prefix range.
        for (i in prefixRange(index, folded)) {
            val e = index.sorted[i]
            if (e.folded != folded) break
            if (e.lower == lower) return null
            if (best == null || e.rank < best.rank) best = e
        }
        val fix = best ?: return null
        return matchCase(fix.word, word.first().isUpperCase(), trLocale)
    }

    /**
     * What the space bar should turn [word] into, or null to keep it. Conservative on purpose:
     * only unknown words, only near-certain fixes (known typo list, a single keyboard slip or a
     * missing / doubled letter with a clear winner). [turkishLetters] additionally restores
     * ç ğ ı ö ş ü (see [turkishCharFix]); [typos] enables the typo part.
     */
    fun autoCorrect(
        word: String,
        language: KeyboardLanguage,
        userWords: Set<String>,
        prevWord: String = "",
        turkishLetters: Boolean = true,
        typos: Boolean = true
    ): String? {
        if (word.length < 2 || word.length > MAX_WORD_LENGTH) return null
        if (!word.all { it.isLetter() || it == '\'' }) return null
        if (word.drop(1).any { it.isUpperCase() }) return null // ALL-CAPS, camelCase: intentional
        val locale = localeOf(language)
        val lower = word.lowercase(locale)
        if (isUserWord(word, lower, userWords)) return null
        val capitalized = word.first().isUpperCase()

        if (typos) {
            val typoMap = if (language == KeyboardLanguage.TR) turkishTypos else englishTypos
            typoMap[lower]?.let { return matchCase(it, capitalized, locale) }
        }
        if (isKnownWord(word, language)) return null
        if (turkishLetters && language == KeyboardLanguage.TR) {
            turkishCharFix(word, userWords)?.let { return it }
        }
        if (!typos || word.length < 3 || word.contains('\'')) return null

        val folded = foldTurkish(word)
        // "cok" spelled without Turkish letters is still "çok": never turn it into another word.
        if (hasFoldedMatch(primary(language), folded) || hasFoldedMatch(secondary(language), folded)) return null
        val len = folded.length
        val maxCost = when {
            len <= 3 -> 0.5f
            len <= 5 -> 1.0f
            else -> 1.5f
        }
        val p = primary(language)
        val row = bigramRow(p, prevWord)
        val scratch = TypoScratch()
        var best: DictEntry? = null
        var bestScore = -Float.MAX_VALUE
        var bestCost = 0f
        var second = -Float.MAX_VALUE
        for (r in 0 until p.fuzzyPoolSize) {
            val e = p.entries[r]
            val f = e.folded
            // Same letters up to ç ğ ı ö ş ü belong to the Turkish-letter step (and its switch).
            if (f == folded || abs(f.length - len) > 1 || !firstLetterPlausible(folded, f)) continue
            val cost = typoCost(folded, f, f.length, maxCost, scratch)
            if (cost > maxCost) continue
            val score = e.freq - 3.0f * cost + bigramBonus(row, e.rank)
            if (score > bestScore) {
                if (best != null && best.folded != f) second = max(second, bestScore)
                best = e
                bestScore = score
                bestCost = cost
            } else if (best != null && best.folded != f && score > second) {
                second = score
            }
        }
        val fix = best ?: return null
        if (bestCost > 0.5f && fix.rank > 20000) return null // rare words need a near-perfect match
        if (bestScore - second < 1.0f) return null            // ambiguous: let the user pick
        return matchCase(fix.word, capitalized, locale)
    }

    // =========================================================================================
    // Next-word prediction
    // =========================================================================================

    /**
     * Next-word predictions after a finished word: the user's own word pairs first, then the
     * built-in table. [prevWord] empty or [sentenceStart] = beginning of a sentence.
     */
    fun predictNext(
        prevWord: String,
        sentenceStart: Boolean,
        language: KeyboardLanguage,
        learnedNext: List<String> = emptyList(),
        limit: Int = 3,
        capitalize: Boolean = false
    ): List<Suggestion> {
        if (limit <= 0) return emptyList()
        val p = primary(language)
        val locale = p.locale
        val prevLower = prevWord.trim().lowercase(locale)
        val out = ArrayList<String>(limit)
        val seen = HashSet<String>()
        fun add(w: String) {
            val key = w.lowercase(locale)
            if (key.isEmpty() || key == prevLower || !seen.add(key)) return
            out.add(w)
        }
        if (!sentenceStart) learnedNext.forEach { if (out.size < limit) add(it) }
        val key = if (sentenceStart || prevLower.isEmpty()) SENTENCE_START else prevLower
        if (key != SENTENCE_START) {
            val chat = if (language == KeyboardLanguage.TR) trNextWords else enNextWords
            chat[prevLower]?.forEach { if (out.size < limit) add(it) }
        }
        p.bigrams[key]?.let { row ->
            for (r in row) {
                if (out.size >= limit) break
                add(p.entries[r].word)
            }
        }
        if (out.size < limit && key != SENTENCE_START) {
            // Unknown previous word: the most common words are the safest guess.
            for (e in p.entries) {
                if (out.size >= limit) break
                if (e.folded.length >= 2 || e.word == "o") add(e.word)
            }
        }
        return out.take(limit).map {
            val text = matchCase(it, capitalize, locale)
            Suggestion(display = text, replacement = text)
        }
    }

    /** Kept for callers of the old API. */
    fun suggestNextWords(
        previousWord: String,
        isFieldEmpty: Boolean,
        language: KeyboardLanguage,
        learnedNext: List<String> = emptyList()
    ): List<Suggestion> = predictNext(previousWord, isFieldEmpty || previousWord.isBlank(), language, learnedNext)

    // =========================================================================================
    // Completion & correction while typing
    // =========================================================================================

    private class Candidate(val word: String, val score: Float)

    /**
     * Bounded best-N selection (N = 2 * limit + 2, so later de-duplication still leaves enough).
     * Rejects anything not better than the current minimum in O(1), which keeps long prefix ranges
     * (e.g. a single typed letter, ~12k entries) cheap.
     */
    private class TopK(limit: Int) {
        private val cap = limit * 2 + 2
        private val keys = arrayOfNulls<String>(cap)
        private val items = arrayOfNulls<Candidate>(cap)
        private var size = 0
        private var minIdx = 0

        fun offer(key: String, c: Candidate) {
            if (size == cap && c.score <= items[minIdx]!!.score) return
            for (i in 0 until size) {
                if (keys[i] == key) {
                    if (c.score > items[i]!!.score) {
                        items[i] = c
                        recomputeMin()
                    }
                    return
                }
            }
            if (size < cap) {
                keys[size] = key
                items[size] = c
                size++
            } else {
                keys[minIdx] = key
                items[minIdx] = c
            }
            recomputeMin()
        }

        private fun recomputeMin() {
            var m = 0
            for (i in 1 until size) if (items[i]!!.score < items[m]!!.score) m = i
            minIdx = m
        }

        fun sorted(): List<Candidate> = (0 until size).map { items[it]!! }.sortedByDescending { it.score }
    }

    /**
     * Completions / corrections for the word being typed.
     * [contextWords] = learned next words for the previous word (personal bigrams, boosted most);
     * [prevWord] = previous word for the built-in next-word table.
     */
    fun suggest(
        prefix: String,
        language: KeyboardLanguage,
        snippets: List<TextSnippet>,
        userWords: Set<String>,
        limit: Int = 3,
        contextWords: List<String> = emptyList(),
        prevWord: String = ""
    ): List<Suggestion> {
        val raw = prefix.trim()
        if (raw.isEmpty() || limit <= 0) return emptyList()

        val locale = localeOf(language)
        val lower = raw.lowercase(locale)
        val folded = foldTurkish(raw)
        if (folded.isEmpty()) return emptyList()
        val isCapitalized = raw.first().isUpperCase()

        val results = mutableListOf<Suggestion>()
        val seen = HashSet<String>()

        // 1. Exact snippet trigger
        snippets.firstOrNull { it.trigger.lowercase(locale) == lower }?.let { sn ->
            results.add(Suggestion(display = sn.expansion, replacement = sn.expansion, isSnippet = true))
        }

        // 2. Known typo -> direct correction
        val typoMap = if (language == KeyboardLanguage.TR) turkishTypos else englishTypos
        typoMap[lower]?.let { fixed ->
            if (seen.add(fixed.lowercase(locale))) {
                val formatted = matchCase(fixed, isCapitalized, locale)
                results.add(Suggestion(display = formatted, replacement = formatted))
            }
        }
        if (results.size >= limit) return results.take(limit)

        val top = TopK(limit)
        val p = primary(language)
        val row = bigramRow(p, prevWord)

        // 3. Personal word pairs (strongest personal signal)
        for (w in contextWords) {
            val wl = w.lowercase(locale)
            if (wl != lower && foldTurkish(w).startsWith(folded)) {
                top.offer(wl, Candidate(w, CONTEXT_WORD_SCORE))
            }
        }

        // 4. Personal words
        for (e in userEntries(userWords)) {
            if (e.lower != lower && e.folded.startsWith(folded)) {
                top.offer(e.lower, Candidate(e.word, USER_WORD_SCORE - LENGTH_PENALTY * (e.folded.length - folded.length)))
            }
        }

        // 5. Dictionary completions (diacritic-insensitive; exact diacritics and context get a bonus)
        for (i in prefixRange(p, folded)) {
            val e = p.sorted[i]
            if (e.lower == lower) continue
            val exactBonus = if (e.lower.startsWith(lower)) 0.3f else 0f
            val score = e.freq + exactBonus + bigramBonus(row, e.rank) - LENGTH_PENALTY * (e.folded.length - folded.length)
            top.offer(e.lower, Candidate(e.word, score))
        }

        // 6. Keyboard-aware corrections of the word or of its beginning ("merhabs" -> "merhaba",
        //    "gelyor" -> "geliyor", "yapıyırum" -> "yapıyorum") among the most frequent words.
        val len = folded.length
        if (len >= 3) {
            val maxCost = when {
                len <= 3 -> 0.5f
                len == 4 -> 1.0f
                len <= 7 -> 1.5f
                else -> 2.0f
            }
            val scratch = TypoScratch()
            for (r in 0 until p.fuzzyPoolSize) {
                val e = p.entries[r]
                val f = e.folded
                if (f.length < 2 || f.length < len - 2 || f.startsWith(folded)) continue
                if (!firstLetterPlausible(folded, f)) continue
                var cost = Float.MAX_VALUE
                if (abs(f.length - len) <= 2) cost = typoCost(folded, f, f.length, maxCost, scratch)
                if (f.length > len) {
                    cost = min(cost, typoCost(folded, f, len, maxCost, scratch))
                    if (f.length > len + 1) cost = min(cost, typoCost(folded, f, len + 1, maxCost, scratch))
                }
                if (cost > maxCost) continue
                val score = e.freq * 0.9f - FUZZY_COST_WEIGHT * cost + bigramBonus(row, e.rank) -
                    LENGTH_PENALTY * max(0, f.length - len)
                top.offer(e.lower, Candidate(e.word, score))
            }
        }

        // 7. Secondary language completions (bilingual typing), down-weighted
        val s = secondary(language)
        for (i in prefixRange(s, folded)) {
            val e = s.sorted[i]
            if (e.lower == lower) continue
            val score = (e.freq - LENGTH_PENALTY * (e.folded.length - folded.length)) * SECONDARY_FACTOR
            top.offer(e.lower, Candidate(e.word, score))
        }

        for (c in top.sorted()) {
            if (results.size >= limit) break
            val key = c.word.lowercase(locale)
            if (!seen.add(key)) continue
            val formatted = matchCase(c.word, isCapitalized, locale)
            results.add(Suggestion(display = formatted, replacement = formatted))
        }
        return results
    }

    private fun isAsciiLetter(c: Char) = c in 'a'..'z'

    private fun isAdjacent(a: Char, b: Char): Boolean =
        isAsciiLetter(a) && isAsciiLetter(b) && adjacent[a - 'a'][b - 'a']

    /** Typo candidates must start with the typed letter or one of its keyboard neighbours. */
    private fun firstLetterPlausible(typed: String, candidate: String): Boolean {
        val a = typed[0]
        val b = candidate[0]
        return a == b || isAdjacent(a, b)
    }

    private class TypoScratch {
        val prev2 = FloatArray(MAX_WORD_LENGTH + 2)
        val prev = FloatArray(MAX_WORD_LENGTH + 2)
        val cur = FloatArray(MAX_WORD_LENGTH + 2)
    }

    /**
     * Weighted Damerau-Levenshtein distance between the typed word [a] and the first [bLen]
     * characters of [b] (both folded). Keyboard-neighbour substitutions cost 0.5, a doubled or
     * missing double letter 0.5, a swap 0.7, anything else 1. Returns > [maxCost] early once the
     * whole DP row exceeds it.
     */
    private fun typoCost(a: String, b: String, bLen: Int, maxCost: Float, s: TypoScratch): Float {
        val la = a.length
        val lb = bLen
        if (la > MAX_WORD_LENGTH || lb > MAX_WORD_LENGTH) return Float.MAX_VALUE
        if (abs(la - lb) > maxCost + 0.001f) return Float.MAX_VALUE
        var prev2 = s.prev2
        var prev = s.prev
        var cur = s.cur
        prev[0] = 0f
        for (j in 1..lb) prev[j] = prev[j - 1] + insertCost(b, j - 1)
        for (i in 1..la) {
            cur[0] = prev[0] + deleteCost(a, i - 1)
            var rowMin = cur[0]
            val ca = a[i - 1]
            for (j in 1..lb) {
                val cb = b[j - 1]
                var v = prev[j - 1] + if (ca == cb) 0f else if (isAdjacent(ca, cb)) 0.5f else 1f
                val del = prev[j] + deleteCost(a, i - 1)
                if (del < v) v = del
                val ins = cur[j - 1] + insertCost(b, j - 1)
                if (ins < v) v = ins
                if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb && ca != cb) {
                    val swap = prev2[j - 2] + 0.7f
                    if (swap < v) v = swap
                }
                cur[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > maxCost) return Float.MAX_VALUE
            val t = prev2
            prev2 = prev
            prev = cur
            cur = t
        }
        return prev[lb]
    }

    /** Cost of a typed letter that is not in the word: cheap if doubled or a neighbour slip. */
    private fun deleteCost(a: String, i: Int): Float {
        val c = a[i]
        if (i > 0 && a[i - 1] == c) return 0.5f
        if ((i > 0 && isAdjacent(a[i - 1], c)) || (i + 1 < a.length && isAdjacent(a[i + 1], c))) return 0.7f
        return 1f
    }

    /** Cost of a letter of the word that was not typed: cheap for the second of a double letter. */
    private fun insertCost(b: String, j: Int): Float = if (j > 0 && b[j - 1] == b[j]) 0.5f else 1f

    // =========================================================================================
    // Glide (swipe) typing
    // =========================================================================================

    /** Tunable weights of the glide decoder (log-likelihood terms, distances in key widths). */
    class GlideParams(
        val points: Int = 48,
        /** Start / end keys considered: key centres within this many key widths. */
        val endRadius: Float = 0.85f,
        val sigmaLocation: Float = 0.26f,
        val sigmaEnds: Float = 0.15f,
        val sigmaShape: Float = 0.105f,
        val sigmaKeys: Float = 1.06f,
        /** Offsets the per-key term so longer words are not penalised just for having more keys. */
        val keyBonus: Float = 1.0f,
        val freqWeight: Float = 1.2f,
        val bigramWeight: Float = 1.0f,
        val userBonus: Float = 1.0f,
        val secondaryPenalty: Float = 2.5f,
        val minLengthRatio: Float = 0.55f,
        val maxLengthRatio: Float = 1.7f,
        val lengthSlackKeys: Float = 1.0f,
        val stageOneKeep: Int = 150
    )

    @Volatile
    var glideParams = GlideParams()

    private class GlideCandidate(val entry: DictEntry, val locale: Locale, val lm: Float) {
        var score = 0f
    }

    private class GlideScratch(points: Int) {
        val wx = FloatArray(points)
        val wy = FloatArray(points)
        val wnx = FloatArray(points)
        val wny = FloatArray(points)
        val kx = FloatArray(MAX_WORD_LENGTH)
        val ky = FloatArray(MAX_WORD_LENGTH)
        val dpPrev = FloatArray(points)
        val dpCur = FloatArray(points)
    }

    /**
     * Decodes a glide gesture with the shape + location model of SHARK2-style gesture keyboards:
     * the gesture and each candidate word's ideal path (polyline through its key centres) are
     * resampled to the same number of points and compared by position, by normalised shape, by
     * start / end point and by how closely the gesture passes each letter in order; the
     * geometric likelihood is combined with word frequency, the previous word and the user's
     * dictionary. Candidates start near the first and end near the last touch point (buckets).
     * Thread-safe: may be called from a background dispatcher.
     */
    fun decodeGlide(
        gesture: GlideGesture,
        keyMap: GlideKeyMap,
        language: KeyboardLanguage,
        userWords: Set<String>,
        prevWord: String = "",
        capitalize: Boolean = false,
        limit: Int = 5
    ): List<Suggestion> {
        if (gesture.size < 2 || keyMap.size == 0 || limit <= 0) return emptyList()
        val params = glideParams
        val n = params.points
        val kw = keyMap.keyWidth
        val gx = FloatArray(n)
        val gy = FloatArray(n)
        GlideMath.resample(gesture.xs, gesture.ys, gesture.size, gx, gy)
        val gestureLength = GlideMath.pathLength(gx, gy, n)
        val gnx = FloatArray(n)
        val gny = FloatArray(n)
        GlideMath.normalize(gx, gy, gnx, gny)

        val startFolds = foldedKeyChars(keyMap, keyMap.keysNear(gx[0], gy[0], params.endRadius))
        val endFolds = foldedKeyChars(keyMap, keyMap.keysNear(gx[n - 1], gy[n - 1], params.endRadius))

        val p = primary(language)
        val s = secondary(language)
        val row = bigramRow(p, prevWord)
        val userList = userEntries(userWords)
        val userLower = if (userList.isEmpty()) emptySet() else userList.mapTo(HashSet()) { it.lower }
        val scratch = GlideScratch(n)

        // Stage 1: cheap location + endpoint score for every bucket candidate.
        val keep = params.stageOneKeep
        val heap = PriorityQueue<GlideCandidate>(keep + 1, compareBy { it.score })

        fun stageOne(c: GlideCandidate) {
            val m = keyPath(c.entry.lower, keyMap, scratch)
            if (m < 2) return
            val wordLength = GlideMath.pathLength(scratch.kx, scratch.ky, m)
            val slack = params.lengthSlackKeys * kw
            if (gestureLength < params.minLengthRatio * wordLength - slack ||
                gestureLength > params.maxLengthRatio * wordLength + slack
            ) return
            GlideMath.resample(scratch.kx, scratch.ky, m, scratch.wx, scratch.wy)
            val dl = GlideMath.meanDistance(gx, gy, scratch.wx, scratch.wy) / kw
            val de = (distance(gx[0], gy[0], scratch.wx[0], scratch.wy[0]) +
                distance(gx[n - 1], gy[n - 1], scratch.wx[n - 1], scratch.wy[n - 1])) / (2f * kw)
            c.score = -(dl * dl) / (2f * params.sigmaLocation * params.sigmaLocation) -
                (de * de) / (2f * params.sigmaEnds * params.sigmaEnds) + c.lm
            if (heap.size < keep) {
                heap.add(c)
            } else if (c.score > heap.peek()!!.score) {
                heap.poll()
                heap.add(c)
            }
        }

        fun lmOf(e: DictEntry, isPrimary: Boolean, isUser: Boolean): Float {
            var lm = params.freqWeight * e.freq
            if (isPrimary) lm += params.bigramWeight * bigramBonus(row, e.rank) else lm -= params.secondaryPenalty
            if (isUser) lm += params.userBonus
            return lm
        }

        for (sf in startFolds) {
            for (ef in endFolds) {
                val key = bucketKey(sf, ef)
                p.glideBuckets[key]?.forEach { r ->
                    val e = p.entries[r]
                    stageOne(GlideCandidate(e, p.locale, lmOf(e, true, e.lower in userLower)))
                }
                s.glideBuckets[key]?.forEach { r ->
                    val e = s.entries[r]
                    stageOne(GlideCandidate(e, s.locale, lmOf(e, false, e.lower in userLower)))
                }
            }
        }
        // Personal words that are not in either dictionary.
        for (u in userList) {
            val f = u.folded
            if (f.length < 2 || f.first() !in startFolds || lastLetter(f) !in endFolds) continue
            if (findExact(p, u.word) != null || findExact(s, u.word) != null) continue
            val userEntry = DictEntry(u.word, u.lower, u.folded, -1, 7.0f)
            stageOne(GlideCandidate(userEntry, p.locale, params.freqWeight * userEntry.freq + params.userBonus))
        }

        // Stage 2: full model (shape + ordered key passes) for the survivors.
        val survivors = ArrayList<GlideCandidate>(heap)
        for (c in survivors) {
            val m = keyPath(c.entry.lower, keyMap, scratch)
            GlideMath.resample(scratch.kx, scratch.ky, m, scratch.wx, scratch.wy)
            val dl = GlideMath.meanDistance(gx, gy, scratch.wx, scratch.wy) / kw
            val de = (distance(gx[0], gy[0], scratch.wx[0], scratch.wy[0]) +
                distance(gx[n - 1], gy[n - 1], scratch.wx[n - 1], scratch.wy[n - 1])) / (2f * kw)
            GlideMath.normalize(scratch.wx, scratch.wy, scratch.wnx, scratch.wny)
            val ds = GlideMath.meanDistance(gnx, gny, scratch.wnx, scratch.wny)
            val dkSq = GlideMath.orderedKeyDistanceSq(gx, gy, scratch.kx, scratch.ky, m, scratch.dpPrev, scratch.dpCur) / (kw * kw)
            c.score = -(dl * dl) / (2f * params.sigmaLocation * params.sigmaLocation) -
                (de * de) / (2f * params.sigmaEnds * params.sigmaEnds) -
                (ds * ds) / (2f * params.sigmaShape * params.sigmaShape) -
                dkSq / (2f * params.sigmaKeys * params.sigmaKeys) + params.keyBonus * m + c.lm
        }
        survivors.sortByDescending { it.score }

        val out = ArrayList<Suggestion>(limit)
        val seen = HashSet<String>()
        for (c in survivors) {
            if (out.size >= limit) break
            if (!seen.add(c.entry.lower)) continue
            val formatted = matchCase(c.entry.word, capitalize, c.locale)
            out.add(Suggestion(display = formatted, replacement = formatted))
        }
        return out
    }

    private fun foldedKeyChars(keyMap: GlideKeyMap, keys: IntArray): CharArray {
        val set = LinkedHashSet<Char>()
        for (k in keys) set.add(foldTurkish(keyMap.chars[k].toString())[0])
        return set.toCharArray()
    }

    /**
     * Key centres of [lower] into scratch.kx / ky with repeated keys collapsed ("tamam" keeps
     * its alternation, "hello" passes "l" once). Returns the number of points, 0 if a letter
     * has no key. Apostrophes are skipped (not on the letters page).
     */
    private fun keyPath(lower: String, keyMap: GlideKeyMap, s: GlideScratch): Int {
        var m = 0
        var last = -1
        for (c in lower) {
            if (c == '\'') continue
            val k = keyMap.keyOf(c)
            if (k < 0) return 0
            if (k == last) continue
            if (m >= MAX_WORD_LENGTH) return 0
            s.kx[m] = keyMap.xs[k]
            s.ky[m] = keyMap.ys[k]
            m++
            last = k
        }
        return m
    }

    /**
     * Glide decoding from the sequence of visited keys only (no touch geometry): the gesture is
     * approximated by the polyline through those keys on a plain QWERTY map.
     */
    fun decodeSwipe(
        visitedKeys: List<String>,
        language: KeyboardLanguage,
        userWords: Set<String>,
        capitalize: Boolean = false,
        limit: Int = 3,
        prevWord: String = ""
    ): List<Suggestion> {
        if (visitedKeys.size < 2 || limit <= 0) return emptyList()
        val map = GlideKeyMap.qwerty()
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        for (k in visitedKeys) {
            val c = k.lowercase(localeOf(language)).firstOrNull() ?: continue
            val idx = map.keyOf(c)
            if (idx < 0) continue
            xs.add(map.xs[idx])
            ys.add(map.ys[idx])
        }
        if (xs.size < 2) return emptyList()
        return decodeGlide(
            GlideGesture(xs.toFloatArray(), ys.toFloatArray()), map, language, userWords, prevWord, capitalize, limit
        )
    }

    /** Capitalizes the first letter of [word] (locale-aware, e.g. Turkish i -> İ) when [isCapitalized]. */
    fun matchCase(word: String, isCapitalized: Boolean, locale: Locale): String {
        return if (isCapitalized && word.isNotEmpty() && word.first().isLowerCase()) {
            word.replaceFirstChar { it.titlecase(locale) }
        } else {
            word
        }
    }
}
