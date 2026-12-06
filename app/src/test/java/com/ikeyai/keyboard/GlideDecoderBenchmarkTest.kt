package com.ikeyai.keyboard

import com.ikeyai.keyboard.data.GlideGesture
import com.ikeyai.keyboard.data.GlideKeyMap
import com.ikeyai.keyboard.data.WordSuggester
import com.ikeyai.keyboard.ime.KeyType
import com.ikeyai.keyboard.ime.KeyboardLanguage
import com.ikeyai.keyboard.ime.KeyboardLayouts
import com.ikeyai.keyboard.ime.KeyboardPage
import com.ikeyai.keyboard.ime.TurkishLayout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import java.util.Random
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Measures glide-typing accuracy on synthetic gestures: for sampled dictionary words a human-like
 * path is generated on the real key layout (aim error around each key, curved transitions, touch
 * jitter) and decoded. Compares the geometric decoder with the key-sequence decoder of 2.7.1.
 *
 * A decode also counts as correct when the top word has exactly the same key path as the target
 * ("müsünüz" / "musunuz" on Turkish QWERTY): no gesture can tell those apart, only context can.
 *
 * Set GLIDE_TUNE=1 to run a coordinate-descent search over [WordSuggester.GlideParams].
 */
class GlideDecoderBenchmarkTest {

    private val trLocale = Locale("tr", "TR")

    private class Layout(val map: GlideKeyMap, val rowYs: FloatArray)

    /** Same arithmetic as IosKeyboardView.layoutKeys: unit key pitch 100, row pitch 150. */
    private fun layoutOf(language: KeyboardLanguage, turkish: TurkishLayout): Layout {
        val rows = KeyboardLayouts.getRows(language, KeyboardPage.LETTERS, "↵", turkishLayout = turkish)
        val units = rows.maxOf { r -> r.sumOf { it.weight.toDouble() } }.toFloat()
        val chars = ArrayList<Char>()
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        val rowYs = ArrayList<Float>()
        rows.forEachIndexed { r, row ->
            if (r == rows.lastIndex) return@forEachIndexed
            val rowUnits = row.sumOf { it.weight.toDouble() }.toFloat()
            var x = (units - rowUnits) * 100f / 2f
            val y = r * 150f + 75f
            rowYs.add(y)
            for (spec in row) {
                val w = spec.weight * 100f
                if (spec.type == KeyType.CHARACTER && spec.output.length == 1 && spec.output[0].isLetter()) {
                    chars.add(spec.output[0])
                    xs.add(x + w / 2f)
                    ys.add(y)
                }
                x += w
            }
        }
        return Layout(GlideKeyMap(chars.toCharArray(), xs.toFloatArray(), ys.toFloatArray(), 100f, 150f), rowYs.toFloatArray())
    }

    private fun keyPath(word: String, map: GlideKeyMap): List<Int>? {
        val out = ArrayList<Int>()
        for (c in word) {
            if (c == '\'') continue
            val k = map.keyOf(c)
            if (k < 0) return null
            if (out.lastOrNull() != k) out.add(k)
        }
        return out
    }

    /** Human-like gesture: Catmull-Rom curve through noisy aim points, corners slightly cut. */
    private fun synthesize(word: String, layout: Layout, rnd: Random): GlideGesture? {
        val map = layout.map
        val keys = keyPath(word, map) ?: return null
        if (keys.size < 2) return null
        val px = FloatArray(keys.size)
        val py = FloatArray(keys.size)
        keys.forEachIndexed { i, k ->
            val aim = if (i == 0 || i == keys.lastIndex) 0.18f else 0.24f
            px[i] = map.xs[k] + rnd.nextGaussian().toFloat() * aim * 100f
            py[i] = map.ys[k] + rnd.nextGaussian().toFloat() * aim * 120f
        }
        // Interior aim points drift towards the straight line between their neighbours.
        val cx = px.copyOf()
        val cy = py.copyOf()
        for (i in 1 until keys.size - 1) {
            val cut = 0.10f + 0.15f * rnd.nextFloat()
            cx[i] = px[i] + cut * ((px[i - 1] + px[i + 1]) / 2f - px[i])
            cy[i] = py[i] + cut * ((py[i - 1] + py[i + 1]) / 2f - py[i])
        }
        val outX = ArrayList<Float>()
        val outY = ArrayList<Float>()
        for (i in 0 until keys.size - 1) {
            val i0 = maxOf(0, i - 1)
            val i3 = minOf(keys.size - 1, i + 2)
            val seg = sqrt((cx[i + 1] - cx[i]) * (cx[i + 1] - cx[i]) + (cy[i + 1] - cy[i]) * (cy[i + 1] - cy[i]))
            val steps = maxOf(2, (seg / 6f).toInt())
            for (s in 0 until steps) {
                val t = s.toFloat() / steps
                val x = catmull(cx[i0], cx[i], cx[i + 1], cx[i3], t)
                val y = catmull(cy[i0], cy[i], cy[i + 1], cy[i3], t)
                outX.add(x + rnd.nextGaussian().toFloat() * 3f)
                outY.add(y + rnd.nextGaussian().toFloat() * 3f)
            }
        }
        outX.add(cx.last())
        outY.add(cy.last())
        return GlideGesture(outX.toFloatArray(), outY.toFloatArray())
    }

    private fun catmull(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
        val t2 = t * t
        val t3 = t2 * t
        return 0.5f * ((2f * p1) + (-p0 + p2) * t + (2f * p0 - 5f * p1 + 4f * p2 - p3) * t2 + (-p0 + 3f * p1 - 3f * p2 + p3) * t3)
    }

    /** Keys under the gesture, in order (what the old decoder received). */
    private fun visitedKeys(g: GlideGesture, layout: Layout): List<String> {
        val map = layout.map
        val out = ArrayList<String>()
        for (i in 0 until g.size) {
            val x = g.xs[i]
            val y = g.ys[i]
            val rowY = layout.rowYs.minByOrNull { abs(it - y) }!!
            var best = -1
            var bestD = Float.MAX_VALUE
            for (k in 0 until map.size) {
                if (map.ys[k] != rowY) continue
                val d = abs(map.xs[k] - x)
                if (d < bestD) {
                    bestD = d
                    best = k
                }
            }
            val s = map.chars[best].toString()
            if (out.lastOrNull() != s) out.add(s)
        }
        return out
    }

    /** The decoder shipped up to 2.7.1 (key sequence + first/last letter buckets), for comparison. */
    private class OldDecoder(words: List<String>, private val locale: Locale) {
        private class E(val word: String, val folded: String, val freq: Double)

        private val buckets = HashMap<Long, MutableList<E>>()

        init {
            words.forEachIndexed { rank, w ->
                val f = WordSuggester.foldTurkish(w)
                if (f.length >= 2 && !f.contains(' ')) {
                    buckets.getOrPut(key(f.first(), f.last())) { ArrayList() }.add(E(w, f, 12.0 - ln(rank + 2.0)))
                }
            }
        }

        private fun key(a: Char, b: Char) = (a.code.toLong() shl 32) or b.code.toLong()

        fun decode(visited: List<String>, limit: Int = 3): List<String> {
            val path = buildString { visited.forEach { append(WordSuggester.foldTurkish(it)) } }
            if (path.length < 2) return emptyList()
            val scored = ArrayList<Pair<String, Double>>()
            fun consider(e: E) {
                val folded = e.folded
                val endsExact = folded.last() == path.last()
                if (!endsExact && folded.last() != path[path.length - 2]) return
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
                if (missed > 1 || (collapsedLen <= 3 && missed > 0)) return
                val score = matched.toDouble() / collapsedLen * 100.0 + matched.toDouble() / path.length * 40.0 +
                    (if (endsExact) 18.0 else 6.0) + 2.6 * e.freq - missed * 24.0
                scored.add(e.word.lowercase(locale) to score)
            }
            buckets[key(path.first(), path.last())]?.forEach { consider(it) }
            if (path[path.length - 2] != path.last()) buckets[key(path.first(), path[path.length - 2])]?.forEach { consider(it) }
            return scored.sortedByDescending { it.second }.map { it.first }.distinct().take(limit)
        }
    }

    private class Case(val word: String, val gesture: GlideGesture, val visited: List<String>, val path: List<Int>)

    private class Result(val top1: Double, val top3: Double, val oldTop1: Double, val oldTop3: Double, val msPerWord: Double)

    private class Bench(
        val name: String,
        val language: KeyboardLanguage,
        val layout: Layout,
        val locale: Locale,
        val cases: List<Case>,
        val old: OldDecoder
    )

    private fun bench(name: String, language: KeyboardLanguage, turkish: TurkishLayout, words: List<String>, samples: List<String>, seed: Long): Bench {
        val layout = layoutOf(language, turkish)
        val locale = if (language == KeyboardLanguage.TR) trLocale else Locale.US
        val rnd = Random(seed)
        val cases = samples.mapNotNull { w ->
            val lower = w.lowercase(locale)
            val g = synthesize(lower, layout, rnd) ?: return@mapNotNull null
            Case(lower, g, visitedKeys(g, layout), keyPath(lower, layout.map)!!)
        }
        return Bench(name, language, layout, locale, cases, OldDecoder(words, locale))
    }

    private fun evaluate(b: Bench, withOld: Boolean, verbose: Boolean = false): Result {
        var hit1 = 0
        var hit3 = 0
        var oldHit1 = 0
        var oldHit3 = 0
        var nanos = 0L
        var printed = 0
        for (c in b.cases) {
            val t0 = System.nanoTime()
            val got = WordSuggester.decodeGlide(c.gesture, b.layout.map, b.language, emptySet(), limit = 3)
                .map { it.replacement.lowercase(b.locale) }
            nanos += System.nanoTime() - t0
            val ok1 = got.firstOrNull()?.let { it == c.word || keyPath(it, b.layout.map) == c.path } == true
            if (ok1) hit1++ else if (verbose && printed++ < 30) println("  MISS ${c.word} -> $got")
            if (got.any { it == c.word || keyPath(it, b.layout.map) == c.path }) hit3++
            if (withOld) {
                val oldGot = b.old.decode(c.visited)
                if (oldGot.firstOrNull()?.let { it == c.word || keyPath(it, b.layout.map) == c.path } == true) oldHit1++
                if (oldGot.any { it == c.word || keyPath(it, b.layout.map) == c.path }) oldHit3++
            }
        }
        val n = b.cases.size.toDouble()
        return Result(hit1 / n, hit3 / n, oldHit1 / n, oldHit3 / n, nanos / 1e6 / n)
    }

    private fun sample(words: List<String>, rnd: Random, from: Int, to: Int, count: Int): List<String> {
        val pool = words.subList(from, minOf(to, words.size)).filter { w ->
            val f = WordSuggester.foldTurkish(w)
            f.length >= 2 && f.toSet().size >= 2 && f.all { it.isLetter() }
        }
        return List(count) { pool[rnd.nextInt(pool.size)] }
    }

    private class Data(val tr: List<String>, val en: List<String>)

    private fun loadData(): Data? {
        val trFile = File("src/main/assets/dict_tr.txt")
        val enFile = File("src/main/assets/dict_en.txt")
        if (!trFile.exists() || !enFile.exists()) return null
        val tr = trFile.readLines().filter { it.isNotBlank() }
        val en = enFile.readLines().filter { it.isNotBlank() }
        WordSuggester.loadFromLists(tr, en)
        return Data(tr, en)
    }

    @Test
    fun glideDecoderBeatsKeySequenceDecoder() {
        val data = loadData()
        assumeTrue("dictionary assets not found", data != null)
        data!!
        val rnd = Random(7)
        val trSamples = sample(data.tr, rnd, 0, 2000, 300) + sample(data.tr, rnd, 2000, 20000, 200)
        val enSamples = sample(data.en, rnd, 0, 2000, 300) + sample(data.en, rnd, 2000, 20000, 200)
        val benches = listOf(
            bench("TR QWERTY", KeyboardLanguage.TR, TurkishLayout.QWERTY, data.tr, trSamples, 11),
            bench("TR Q", KeyboardLanguage.TR, TurkishLayout.Q, data.tr, trSamples, 12),
            bench("EN", KeyboardLanguage.EN, TurkishLayout.QWERTY, data.en, enSamples, 13)
        )
        val verbose = System.getenv("GLIDE_VERBOSE") == "1"
        val results = benches.map { it to evaluate(it, withOld = true, verbose = verbose && it.name == "TR QWERTY") }
        for ((b, r) in results) {
            println(
                String.format(
                    Locale.US, "%-10s new top1 %.1f%% top3 %.1f%% | old top1 %.1f%% top3 %.1f%% | %.2f ms/word",
                    b.name, r.top1 * 100, r.top3 * 100, r.oldTop1 * 100, r.oldTop3 * 100, r.msPerWord
                )
            )
        }
        for ((b, r) in results) {
            assertTrue("${b.name}: new decoder must beat the old one", r.top1 > r.oldTop1)
            assertTrue("${b.name}: top-1 accuracy too low (${r.top1})", r.top1 > 0.70)
            assertTrue("${b.name}: top-3 accuracy too low (${r.top3})", r.top3 > 0.88)
        }
    }

    @Test
    fun tuneGlideParams() {
        assumeTrue("set GLIDE_TUNE=1 to tune", System.getenv("GLIDE_TUNE") == "1")
        val data = loadData() ?: return
        val rnd = Random(99)
        val trSamples = sample(data.tr, rnd, 0, 2000, 200) + sample(data.tr, rnd, 2000, 20000, 150)
        val enSamples = sample(data.en, rnd, 0, 2000, 200) + sample(data.en, rnd, 2000, 20000, 150)
        val benches = listOf(
            bench("TR QWERTY", KeyboardLanguage.TR, TurkishLayout.QWERTY, data.tr, trSamples, 21),
            bench("EN", KeyboardLanguage.EN, TurkishLayout.QWERTY, data.en, enSamples, 23)
        )
        fun objective(): Double = benches.map { val r = evaluate(it, withOld = false); r.top1 * 0.7 + r.top3 * 0.3 }.average()

        val base = WordSuggester.glideParams
        var best = mapOf(
            "sigmaLocation" to base.sigmaLocation, "sigmaEnds" to base.sigmaEnds, "sigmaShape" to base.sigmaShape,
            "sigmaKeys" to base.sigmaKeys, "keyBonus" to base.keyBonus, "freqWeight" to base.freqWeight,
            "endRadius" to base.endRadius, "maxLengthRatio" to base.maxLengthRatio, "minLengthRatio" to base.minLengthRatio
        )
        fun apply(m: Map<String, Float>) {
            WordSuggester.glideParams = WordSuggester.GlideParams(
                sigmaLocation = m["sigmaLocation"]!!, sigmaEnds = m["sigmaEnds"]!!, sigmaShape = m["sigmaShape"]!!,
                sigmaKeys = m["sigmaKeys"]!!, keyBonus = m["keyBonus"]!!, freqWeight = m["freqWeight"]!!,
                endRadius = m["endRadius"]!!, maxLengthRatio = m["maxLengthRatio"]!!, minLengthRatio = m["minLengthRatio"]!!
            )
        }
        apply(best)
        var bestScore = objective()
        println("start $bestScore $best")
        repeat(3) { pass ->
            for (name in best.keys) {
                for (mult in listOf(0.7f, 0.85f, 1.18f, 1.4f)) {
                    val trial = best.toMutableMap()
                    trial[name] = best[name]!! * mult
                    apply(trial)
                    val s = objective()
                    if (s > bestScore + 0.002) {
                        bestScore = s
                        best = trial
                        println("pass $pass  $name x$mult -> ${"%.4f".format(Locale.US, s)}")
                    }
                }
            }
        }
        println("BEST ${"%.4f".format(Locale.US, bestScore)} $best")
        WordSuggester.glideParams = base
    }
}
