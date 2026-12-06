package com.ikeyai.keyboard.data

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Letter-key geometry of the visible keyboard, used by the glide (swipe) decoder.
 * Coordinates are in view pixels; [keyWidth] is one key pitch, [keyHeight] one row pitch.
 * Characters without their own key are mapped through [glideFold] ("ş" -> the "s" key on
 * Turkish QWERTY, while Turkish Q has a real "ş" key and keeps it).
 */
class GlideKeyMap(
    val chars: CharArray,
    val xs: FloatArray,
    val ys: FloatArray,
    val keyWidth: Float,
    val keyHeight: Float
) {
    private val exact = HashMap<Char, Int>(chars.size * 2)

    init {
        require(chars.size == xs.size && chars.size == ys.size) { "geometry arrays differ in size" }
        chars.forEachIndexed { i, c -> exact.putIfAbsent(c, i) }
    }

    val size: Int get() = chars.size

    /** Key index for a (lowercase) word character, or -1 if the layout cannot type it. */
    fun keyOf(c: Char): Int {
        exact[c]?.let { return it }
        val f = glideFold(c)
        if (f != c) exact[f]?.let { return it }
        return -1
    }

    /** Keys whose centre lies within [radiusKeys] key widths of (x, y), nearest first; never empty. */
    fun keysNear(x: Float, y: Float, radiusKeys: Float): IntArray {
        val d = FloatArray(chars.size) { i -> distance(x, y, xs[i], ys[i]) / keyWidth }
        val order = d.indices.sortedBy { d[it] }
        val picked = order.filterIndexed { rank, i -> rank == 0 || d[i] <= radiusKeys }
        return picked.toIntArray()
    }

    companion object {
        /** Plain QWERTY with unit keys; used when the real view geometry is not available. */
        fun qwerty(): GlideKeyMap {
            val rows = listOf("qwertyuiop" to 0f, "asdfghjkl" to 0.5f, "zxcvbnm" to 1.5f)
            val chars = ArrayList<Char>()
            val xs = ArrayList<Float>()
            val ys = ArrayList<Float>()
            rows.forEachIndexed { r, (letters, offset) ->
                letters.forEachIndexed { i, c ->
                    chars.add(c)
                    xs.add((offset + i + 0.5f) * 100f)
                    ys.add((r + 0.5f) * 140f)
                }
            }
            return GlideKeyMap(chars.toCharArray(), xs.toFloatArray(), ys.toFloatArray(), 100f, 140f)
        }
    }
}

/** Raw touch points of one glide, in view pixels. */
class GlideGesture(val xs: FloatArray, val ys: FloatArray) {
    init {
        require(xs.size == ys.size) { "x / y size differs" }
    }

    val size: Int get() = xs.size
}

/** Folding used for key lookup: Turkish and Latin accents map onto their base letter key. */
fun glideFold(c: Char): Char = when (c) {
    'ç', 'Ç', 'ć', 'č' -> 'c'
    'ğ', 'Ğ' -> 'g'
    'ı', 'İ', 'I', 'î', 'ï', 'í', 'ì' -> 'i'
    'ö', 'Ö', 'ô', 'ó', 'ò', 'õ', 'ø' -> 'o'
    'ş', 'Ş', 'ś', 'š' -> 's'
    'ü', 'Ü', 'û', 'ú', 'ù' -> 'u'
    'â', 'ä', 'á', 'à', 'ã', 'å' -> 'a'
    'é', 'è', 'ê', 'ë' -> 'e'
    'ñ', 'ň' -> 'n'
    'ý', 'ÿ' -> 'y'
    'ž' -> 'z'
    else -> c.lowercaseChar()
}

internal fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float {
    val dx = x1 - x2
    val dy = y1 - y2
    return sqrt(dx * dx + dy * dy)
}

/** Polyline helpers for the glide decoder (allocation-light, all arrays caller-owned). */
internal object GlideMath {

    fun pathLength(xs: FloatArray, ys: FloatArray, n: Int): Float {
        var len = 0f
        for (i in 1 until n) len += distance(xs[i - 1], ys[i - 1], xs[i], ys[i])
        return len
    }

    /**
     * Resamples the polyline (first [n] points of xs / ys) into [outX].size equidistant points.
     * A zero-length polyline yields copies of its first point.
     */
    fun resample(xs: FloatArray, ys: FloatArray, n: Int, outX: FloatArray, outY: FloatArray) {
        val m = outX.size
        val total = pathLength(xs, ys, n)
        if (n < 2 || total <= 1e-3f) {
            outX.fill(xs[0])
            outY.fill(ys[0])
            return
        }
        val step = total / (m - 1)
        outX[0] = xs[0]
        outY[0] = ys[0]
        var produced = 1
        var seg = 1
        var segStartX = xs[0]
        var segStartY = ys[0]
        var travelled = 0f // distance along the path to segStart
        while (produced < m - 1 && seg < n) {
            val ex = xs[seg]
            val ey = ys[seg]
            val segLen = distance(segStartX, segStartY, ex, ey)
            val target = produced * step
            if (travelled + segLen >= target && segLen > 0f) {
                val t = (target - travelled) / segLen
                val px = segStartX + t * (ex - segStartX)
                val py = segStartY + t * (ey - segStartY)
                outX[produced] = px
                outY[produced] = py
                produced++
                // keep walking the same segment from the new point
                travelled = target
                segStartX = px
                segStartY = py
            } else {
                travelled += segLen
                segStartX = ex
                segStartY = ey
                seg++
            }
        }
        while (produced < m) {
            outX[produced] = xs[n - 1]
            outY[produced] = ys[n - 1]
            produced++
        }
    }

    /** Translates to the centroid and scales the larger bounding-box side to 1. */
    fun normalize(xs: FloatArray, ys: FloatArray, outX: FloatArray, outY: FloatArray) {
        val m = xs.size
        var cx = 0f
        var cy = 0f
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (i in 0 until m) {
            cx += xs[i]
            cy += ys[i]
            if (xs[i] < minX) minX = xs[i]
            if (xs[i] > maxX) maxX = xs[i]
            if (ys[i] < minY) minY = ys[i]
            if (ys[i] > maxY) maxY = ys[i]
        }
        cx /= m
        cy /= m
        val scale = max(max(maxX - minX, maxY - minY), 1e-3f)
        for (i in 0 until m) {
            outX[i] = (xs[i] - cx) / scale
            outY[i] = (ys[i] - cy) / scale
        }
    }

    fun meanDistance(ax: FloatArray, ay: FloatArray, bx: FloatArray, by: FloatArray): Float {
        var sum = 0f
        for (i in ax.indices) sum += distance(ax[i], ay[i], bx[i], by[i])
        return sum / ax.size
    }

    /**
     * Sum of squared distances between each key centre and the gesture point it is aligned to,
     * minimised over alignments that move forward along the gesture (keys are passed in order).
     * Each missed key counts on its own, so one skipped letter is not averaged away. O(keys * points).
     */
    fun orderedKeyDistanceSq(
        gx: FloatArray,
        gy: FloatArray,
        kx: FloatArray,
        ky: FloatArray,
        keys: Int,
        prev: FloatArray,
        cur: FloatArray
    ): Float {
        val n = gx.size
        for (i in 0 until n) prev[i] = squared(gx[i] - kx[0], gy[i] - ky[0])
        for (j in 1 until keys) {
            var runningMin = Float.MAX_VALUE
            for (i in 0 until n) {
                if (prev[i] < runningMin) runningMin = prev[i]
                cur[i] = runningMin + squared(gx[i] - kx[j], gy[i] - ky[j])
            }
            System.arraycopy(cur, 0, prev, 0, n)
        }
        var best = Float.MAX_VALUE
        for (i in 0 until n) if (prev[i] < best) best = prev[i]
        return best
    }

    private fun squared(dx: Float, dy: Float) = dx * dx + dy * dy
}
