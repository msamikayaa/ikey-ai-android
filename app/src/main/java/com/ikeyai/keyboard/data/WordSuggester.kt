package com.ikeyai.keyboard.data

import android.content.Context
import com.ikeyai.keyboard.ime.KeyboardLanguage
import java.util.Locale
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

/**
 * Local word suggester, fuzzy autocorrector, snippet expander and swipe (glide) decoder.
 *
 * The frequency-ranked dictionaries (40k Turkish / 20k English words from assets) are indexed once:
 *  - a folded-sorted array for O(log n) prefix-range lookup,
 *  - the top [FUZZY_POOL_SIZE] words for the edit-distance pass,
 *  - a (first char, last char) bucket map for the swipe decoder.
 * Scores are log-frequency based, so common short words beat long rare ones.
 *
 * Pure Kotlin/JVM (no Android APIs besides [loadFromAssets]) so it can be unit-tested.
 */
object WordSuggester {

    private class DictEntry(
        val word: String,
        val lower: String,
        val folded: String,
        val rank: Int,
        /** Log-frequency score: higher = more common. Roughly 1.4 (rank 40k) .. 11.3 (rank 0). */
        val freqScore: Double
    )

    data class Suggestion(
        val display: String,
        val replacement: String,
        val isSnippet: Boolean = false,
        val isAiContext: Boolean = false
    )

    private class LangIndex(
        /** Rank order (most frequent first). */
        val entries: List<DictEntry>,
        /** Sorted by folded form (ties: rank) for prefix-range binary search. */
        val sorted: Array<DictEntry>,
        val sortedKeys: Array<String>,
        /** Most frequent words only: candidates for the edit-distance pass. */
        val fuzzyPool: List<DictEntry>,
        /** Swipe buckets keyed by [swipeKey] of (first folded char, last folded char), rank order. */
        val swipeBuckets: Map<Int, List<DictEntry>>,
        /** Lowercase forms, for [isKnownWord]. */
        val known: HashSet<String>
    )

    private class UserIndex(val source: Set<String>, val entries: List<DictEntry>)

    private const val FUZZY_POOL_SIZE = 5000
    private const val SCORE_BASE = 12.0
    private const val SECONDARY_FACTOR = 0.7
    private const val FUZZY_FACTOR = 0.8
    private const val FUZZY_PENALTY = 2.0
    private const val USER_WORD_SCORE = 9.5
    private const val CONTEXT_WORD_SCORE = 11.5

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

    private val trNextWords = mapOf(
        "merhaba" to listOf("nasılsın", "iyi", "yarın"),
        "selam" to listOf("nasılsın", "naber", "iyi"),
        "iyi" to listOf("günler", "akşamlar", "geceler"),
        "teşekkür" to listOf("ederim", "ediyorum", "çok"),
        "görüşmek" to listOf("üzere", "isterim", "dileğiyle"),
        "ne" to listOf("zaman", "kadar", "haber"),
        "yarın" to listOf("saat", "görüşelim", "toplantı"),
        "bugün" to listOf("saat", "nasıl", "çok"),
        "kusura" to listOf("bakma", "bakmayın", "kalma"),
        "özür" to listOf("dilerim", "diliyorum", "çok"),
        "rica" to listOf("ederim", "ediyorum", "etsem"),
        "kolay" to listOf("gelsin", "olsun", "değil"),
        "hayırlı" to listOf("olsun", "işler", "günler"),
        "saat" to listOf("kaçta", "gibi", "civarında"),
        "çok" to listOf("teşekkürler", "güzel", "iyi"),
        "bir" to listOf("şey", "saniye", "dakika"),
        "her" to listOf("şey", "zaman", "gün"),
        "nasıl" to listOf("gidiyor", "olur", "yapalım")
    )

    private val enNextWords = mapOf(
        "hello" to listOf("everyone", "how", "there"),
        "thank" to listOf("you", "you!", "you so much"),
        "how" to listOf("are", "about", "much"),
        "are" to listOf("you", "we", "they"),
        "see" to listOf("you", "you tomorrow", "you soon"),
        "i" to listOf("am", "will", "would"),
        "can" to listOf("you", "we", "I"),
        "let" to listOf("me", "us", "you"),
        "good" to listOf("morning", "evening", "idea")
    )

    init {
        trIndex = buildIndex(fallbackTurkish, trLocale)
        enIndex = buildIndex(fallbackEnglish, Locale.US)
    }

    fun loadFromAssets(context: Context) {
        if (assetsLoaded) return
        runCatching {
            val tr = readAssetWords(context, "dict_tr.txt").ifEmpty { fallbackTurkish }
            val en = readAssetWords(context, "dict_en.txt").ifEmpty { fallbackEnglish }
            rebuildIndex(tr, en)
            assetsLoaded = true
        }
    }

    fun loadFromLists(trList: List<String>, enList: List<String>) {
        rebuildIndex(
            trList.ifEmpty { fallbackTurkish },
            enList.ifEmpty { fallbackEnglish }
        )
    }

    private fun readAssetWords(context: Context, fileName: String): List<String> {
        return context.assets.open(fileName).bufferedReader().useLines { lines ->
            lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
        }
    }

    private fun rebuildIndex(trList: List<String>, enList: List<String>) {
        val tr = buildIndex(trList, trLocale)
        val en = buildIndex(enList, Locale.US)
        trIndex = tr
        enIndex = en
    }

    private fun freqScoreOf(rank: Int): Double = SCORE_BASE - ln(rank + 2.0)

    private fun makeEntry(word: String, rank: Int, locale: Locale): DictEntry {
        val lower = word.lowercase(locale).let { if (it == word) word else it }
        val folded = foldTurkish(word).let { if (it == lower) lower else it }
        return DictEntry(word, lower, folded, rank, freqScoreOf(rank))
    }

    private fun swipeKey(first: Char, last: Char): Int = (first.code shl 16) or last.code

    private fun buildIndex(words: List<String>, locale: Locale): LangIndex {
        val seen = HashSet<String>(words.size * 2)
        val entries = ArrayList<DictEntry>(words.size)
        for (w in words) {
            if (w.isEmpty()) continue
            val e = makeEntry(w, entries.size, locale)
            if (seen.add(e.lower)) entries.add(e)
        }
        val sorted = entries.toTypedArray()
        sorted.sortWith(compareBy<DictEntry> { it.folded }.thenBy { it.rank })
        val keys = Array(sorted.size) { sorted[it].folded }
        val buckets = HashMap<Int, MutableList<DictEntry>>()
        for (e in entries) {
            val f = e.folded
            if (f.length < 2 || f.contains(' ')) continue
            buckets.getOrPut(swipeKey(f.first(), f.last())) { ArrayList(4) }.add(e)
        }
        return LangIndex(
            entries = entries,
            sorted = sorted,
            sortedKeys = keys,
            fuzzyPool = entries.subList(0, min(FUZZY_POOL_SIZE, entries.size)),
            swipeBuckets = buckets,
            known = seen
        )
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

    /**
     * Turkish QWERTY auto-correction of Turkish letters: for a word typed with plain Latin letters
     * that is neither a known (TR/EN) nor a user word, returns the most frequent Turkish dictionary
     * word that differs only in ç ğ ı ö ş ü ("cok" -> "çok", "Isik" -> "Işık"); otherwise null.
     * ALL-CAPS words (acronyms) and words with digits or apostrophes are never touched.
     */
    fun turkishCharFix(word: String, userWords: Set<String> = emptySet()): String? {
        if (word.length < 2 || word.length > 32) return null
        if (!word.all { it in 'a'..'z' || it in 'A'..'Z' || it == 'İ' }) return null
        if (word.drop(1).any { it.isUpperCase() }) return null
        if (isKnownWord(word, KeyboardLanguage.TR)) return null
        val lower = word.lowercase(trLocale)
        if (lower in userWords || word in userWords || word.lowercase(Locale.US) in userWords) return null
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
        return matchCase(fix.lower, word.first().isUpperCase(), trLocale)
    }

    /** True if [word] (case-insensitive) is in the active or the secondary dictionary. */
    fun isKnownWord(word: String, language: KeyboardLanguage): Boolean {
        if (word.isEmpty()) return false
        val p = primary(language)
        val s = secondary(language)
        return word.lowercase(localeOf(language)) in p.known ||
            word.lowercase(trLocale) in s.known || word.lowercase(Locale.US) in s.known
    }

    fun suggestNextWords(
        previousWord: String,
        isFieldEmpty: Boolean,
        language: KeyboardLanguage,
        learnedNext: List<String> = emptyList()
    ): List<Suggestion> {
        val locale = localeOf(language)
        val prev = previousWord.trim().lowercase(locale)
        val combined = mutableListOf<String>()
        learnedNext.forEach { if (it !in combined) combined.add(it) }

        val defaults = if (isFieldEmpty || prev.isEmpty()) {
            if (language == KeyboardLanguage.TR) {
                listOf("Merhaba", "Selam", "Teşekkürler")
            } else {
                listOf("Hello", "Thanks", "Please")
            }
        } else {
            val map = if (language == KeyboardLanguage.TR) trNextWords else enNextWords
            map[prev] ?: if (language == KeyboardLanguage.TR) {
                listOf("ve", "için", "ama")
            } else {
                listOf("and", "for", "the")
            }
        }
        defaults.forEach { if (it !in combined) combined.add(it) }
        return combined.take(3).map { Suggestion(display = it, replacement = it) }
    }

    private class Candidate(val word: String, val score: Double, val fuzzy: Boolean)

    /**
     * Bounded best-N selection (N = 2 * limit + 2, so later de-duplication still leaves enough).
     * Rejects anything not better than the current minimum in O(1), which keeps long prefix ranges
     * (e.g. a single typed letter, ~3k entries) cheap.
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

    /**
     * Completions / corrections for the word being typed.
     * [contextWords] = learned next words for the previous word (bigram memory); they are boosted.
     */
    fun suggest(
        prefix: String,
        language: KeyboardLanguage,
        snippets: List<TextSnippet>,
        userWords: Set<String>,
        limit: Int = 3,
        contextWords: List<String> = emptyList()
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
                results.add(Suggestion(display = "✓ $formatted", replacement = formatted))
            }
        }
        if (results.size >= limit) return results.take(limit)

        val top = TopK(limit)
        val lengthPenalty = 0.04

        // 3. Bigram memory (strongest personal signal)
        for (w in contextWords) {
            val wl = w.lowercase(locale)
            if (wl != lower && foldTurkish(w).startsWith(folded)) {
                top.offer(wl, Candidate(w, CONTEXT_WORD_SCORE, fuzzy = false))
            }
        }

        // 4. Personal words
        for (e in userEntries(userWords)) {
            if (e.lower != lower && e.folded.startsWith(folded)) {
                top.offer(e.lower, Candidate(e.word, USER_WORD_SCORE - lengthPenalty * (e.folded.length - folded.length), false))
            }
        }

        // 5. Primary dictionary prefix range (diacritic-insensitive, exact diacritics get a small bonus)
        val p = primary(language)
        for (i in prefixRange(p, folded)) {
            val e = p.sorted[i]
            if (e.lower == lower) continue
            val exactBonus = if (e.lower.startsWith(lower)) 0.3 else 0.0
            val score = e.freqScore + exactBonus - lengthPenalty * (e.folded.length - folded.length)
            top.offer(e.lower, Candidate(e.word, score, false))
        }

        // 6. Edit-distance-1 corrections among the most frequent words (>= 3 chars typed)
        if (folded.length >= 3) {
            for (e in p.fuzzyPool) {
                val f = e.folded
                if (abs(f.length - folded.length) > 1) continue
                if (f.startsWith(folded) || f == folded) continue
                if (isWithinEditDistanceOne(folded, f)) {
                    // A typed prefix is strong evidence: corrections only win over rare completions.
                    top.offer(e.lower, Candidate(e.word, e.freqScore * FUZZY_FACTOR - FUZZY_PENALTY, fuzzy = true))
                }
            }
        }

        // 7. Secondary language prefix range (bilingual typing), down-weighted
        val s = secondary(language)
        for (i in prefixRange(s, folded)) {
            val e = s.sorted[i]
            if (e.lower == lower) continue
            val score = (e.freqScore - lengthPenalty * (e.folded.length - folded.length)) * SECONDARY_FACTOR
            top.offer(e.lower, Candidate(e.word, score, false))
        }

        for (c in top.sorted()) {
            if (results.size >= limit) break
            val key = c.word.lowercase(locale)
            if (!seen.add(key)) continue
            val formatted = matchCase(c.word, isCapitalized, locale)
            results.add(
                Suggestion(display = if (c.fuzzy) "✓ $formatted" else formatted, replacement = formatted)
            )
        }
        return results
    }

    /** Damerau-Levenshtein distance <= 1 (insertion, deletion, substitution or adjacent swap). */
    private fun isWithinEditDistanceOne(a: String, b: String): Boolean {
        val la = a.length
        val lb = b.length
        if (abs(la - lb) > 1) return false
        if (la == lb) {
            var diffs = 0
            var i = 0
            while (i < la) {
                if (a[i] != b[i]) {
                    if (i + 1 < la && a[i] == b[i + 1] && a[i + 1] == b[i]) {
                        diffs++
                        i += 2
                        if (diffs > 1) return false
                        continue
                    }
                    diffs++
                    if (diffs > 1) return false
                }
                i++
            }
            return diffs == 1
        }
        val shorter = if (la < lb) a else b
        val longer = if (la < lb) b else a
        var i = 0
        var j = 0
        var skipped = false
        while (i < shorter.length && j < longer.length) {
            if (shorter[i] == longer[j]) {
                i++
                j++
            } else {
                if (skipped) return false
                skipped = true
                j++
            }
        }
        return true
    }

    private class Scored(val entry: DictEntry, val score: Double)

    /**
     * Decodes a glide/swipe key sequence. Candidates must start with the first key and end with the
     * last (or second-to-last) key, which is checked through precomputed buckets before any other
     * work. Only the best [limit] candidates are kept (bounded heap).
     * Thread-safe: may be called from a background dispatcher.
     */
    fun decodeSwipe(
        visitedKeys: List<String>,
        language: KeyboardLanguage,
        userWords: Set<String>,
        capitalize: Boolean = false,
        limit: Int = 3
    ): List<Suggestion> {
        if (visitedKeys.size < 2 || limit <= 0) return emptyList()
        val locale = localeOf(language)
        val path = buildString { visitedKeys.forEach { append(foldTurkish(it)) } }
        if (path.length < 2) return emptyList()

        val firstChar = path.first()
        val lastChar = path.last()
        val prevLastChar = path[path.length - 2]

        val heap = PriorityQueue<Scored>(limit + 1, compareBy<Scored> { it.score })
        val seen = HashSet<String>()

        fun consider(entry: DictEntry, adjust: Double) {
            val folded = entry.folded
            if (folded.length < 2 || folded.contains(' ')) return
            val endsExact = folded.last() == lastChar
            if (!endsExact && folded.last() != prevLastChar) return
            if (!seen.add(entry.lower)) return

            // Collapse doubled letters ("tamam" stays, "hello" -> "helo"): a glide passes a key once.
            var collapsedLen = 0
            var matched = 0
            var pIdx = 0
            var prev = '\u0000'
            for (c in folded) {
                if (c == prev) continue
                prev = c
                collapsedLen++
                val found = path.indexOf(c, startIndex = pIdx)
                if (found != -1) {
                    matched++
                    pIdx = found + 1
                }
            }
            val missed = collapsedLen - matched
            if (missed > 1) return
            if (collapsedLen <= 3 && missed > 0) return

            val ratio = matched.toDouble() / collapsedLen
            // How much of the traced path the word explains: longer matching words carry more evidence.
            val coverage = matched.toDouble() / path.length
            val endBonus = if (endsExact) 18.0 else 6.0
            val freqBonus = 2.6 * entry.freqScore // log-frequency: ~29 for top words, ~4 for rare ones
            val score = ratio * 100.0 + coverage * 40.0 + endBonus + freqBonus - missed * 24.0 + adjust

            if (heap.size < limit) {
                heap.add(Scored(entry, score))
            } else if (score > heap.peek()!!.score) {
                heap.poll()
                heap.add(Scored(entry, score))
            }
        }

        val p = primary(language)
        val s = secondary(language)
        val exactKey = swipeKey(firstChar, lastChar)
        val nearKey = swipeKey(firstChar, prevLastChar)

        for (e in userEntries(userWords)) {
            if (e.folded.firstOrNull() == firstChar) consider(e, adjust = 6.0)
        }
        p.swipeBuckets[exactKey]?.forEach { consider(it, 0.0) }
        if (nearKey != exactKey) p.swipeBuckets[nearKey]?.forEach { consider(it, 0.0) }
        s.swipeBuckets[exactKey]?.forEach { consider(it, -12.0) }
        if (nearKey != exactKey) s.swipeBuckets[nearKey]?.forEach { consider(it, -12.0) }

        val ordered = ArrayList<Scored>(heap.size)
        while (heap.isNotEmpty()) ordered.add(heap.poll()!!)
        ordered.reverse()
        return ordered.map { sc ->
            val formatted = matchCase(sc.entry.word, capitalize, locale)
            Suggestion(display = formatted, replacement = formatted)
        }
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
