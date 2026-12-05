package com.ikeyai.keyboard.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.ikeyai.keyboard.net.Http
import com.ikeyai.keyboard.net.await
import com.ikeyai.keyboard.net.rethrowIfCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder

data class OnlineStickerResult(
    val title: String,
    val previewUrl: String,
    val downloadUrl: String,
    val source: String
)

/**
 * Searches online transparent sticker galleries:
 * 1. GIPHY Stickers API when user provides a free GIPHY API key (developers.giphy.com)
 * 2. Zero-key Wikimedia Commons transparent PNG gallery (works out of the box!)
 *
 * All calls are cancellable ([await]); image downloads are capped at [MAX_IMAGE_BYTES] and decoded
 * with inSampleSize so a hostile or huge file cannot exhaust memory.
 */
class OnlineStickerSearcher(
    private val prefs: KeyboardPreferences,
    private val client: OkHttpClient = Http.mediaClient
) {

    private val trToEnHints = mapOf(
        "kedi" to "cat",
        "köpek" to "dog",
        "kopek" to "dog",
        "kalp" to "heart",
        "aşk" to "love",
        "ask" to "love",
        "kahve" to "coffee",
        "çay" to "tea",
        "cay" to "tea",
        "ateş" to "fire",
        "ates" to "fire",
        "çiçek" to "flower",
        "cicek" to "flower",
        "gül" to "rose",
        "parti" to "party",
        "mutlu" to "happy",
        "komik" to "funny",
        "yıldız" to "star",
        "yildiz" to "star",
        "araba" to "car",
        "güneş" to "sun",
        "gunes" to "sun",
        "ay" to "moon",
        "müzik" to "music",
        "muzik" to "music",
        "oyun" to "game",
        "pizza" to "pizza",
        "pasta" to "cake",
        "bayrak" to "flag",
        "selam" to "hello",
        "teşekkür" to "thanks",
        "tesekkur" to "thanks"
    )

    suspend fun search(rawQuery: String, limit: Int = 16): Result<List<OnlineStickerResult>> =
        withContext(Dispatchers.IO) {
            val query = rawQuery.trim()
            if (query.isEmpty()) return@withContext Result.success(emptyList())

            val giphyKey = prefs.giphyApiKey
            if (giphyKey.isNotBlank()) {
                val giphyRes = searchGiphy(query, giphyKey, limit)
                if (giphyRes.isSuccess && giphyRes.getOrDefault(emptyList()).isNotEmpty()) {
                    return@withContext giphyRes
                }
            }
            searchWikimediaPng(query, limit)
        }

    private fun request(url: String): Request = Request.Builder()
        .url(url)
        .header("User-Agent", Http.USER_AGENT)
        .get()
        .build()

    /** Reads a small JSON body; refuses unexpectedly large responses. */
    private fun readJson(resp: Response): JSONObject {
        val body = resp.body ?: error("Boş yanıt")
        val declared = body.contentLength()
        if (declared > MAX_JSON_BYTES) error("Yanıt çok büyük")
        val bytes = readCapped(body.byteStream(), MAX_JSON_BYTES) ?: error("Yanıt çok büyük")
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    private suspend fun searchGiphy(query: String, apiKey: String, limit: Int): Result<List<OnlineStickerResult>> =
        try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://api.giphy.com/v1/stickers/search?api_key=$apiKey&q=$encoded&limit=$limit&rating=g"
            client.newCall(request(url)).await().use { resp ->
                if (!resp.isSuccessful) error("GIPHY hatası (${resp.code})")
                val data = readJson(resp).optJSONArray("data")
                val list = buildList {
                    if (data != null) {
                        for (i in 0 until data.length()) {
                            val item = data.optJSONObject(i) ?: continue
                            val title = item.optString("title").ifBlank { query }
                            val images = item.optJSONObject("images") ?: continue
                            val still = images.optJSONObject("fixed_height_still")?.optString("url")
                                ?: images.optJSONObject("fixed_height")?.optString("url")
                                ?: continue
                            val full = images.optJSONObject("original_still")?.optString("url") ?: still
                            if (still.startsWith("https://")) add(OnlineStickerResult(title, still, full, "GIPHY"))
                        }
                    }
                }
                Result.success(list)
            }
        } catch (t: Throwable) {
            t.rethrowIfCancellation()
            Result.failure(t)
        }

    private suspend fun searchWikimediaPng(query: String, limit: Int): Result<List<OnlineStickerResult>> =
        try {
            val mapped = trToEnHints[query.lowercase()] ?: query
            val searchExpr = "$mapped icon OR sticker OR emoji filemime:image/png"
            val encoded = URLEncoder.encode(searchExpr, "UTF-8")
            val url =
                "https://commons.wikimedia.org/w/api.php?action=query&generator=search&gsrnamespace=6" +
                    "&gsrsearch=$encoded&gsrlimit=$limit&prop=imageinfo&iiprop=url|mime&iiurlwidth=256&format=json"

            client.newCall(request(url)).await().use { resp ->
                if (!resp.isSuccessful) error("Galeri hatası (${resp.code})")
                val pages = readJson(resp).optJSONObject("query")?.optJSONObject("pages")
                val list = buildList {
                    if (pages != null) {
                        val keys = pages.keys()
                        while (keys.hasNext()) {
                            val page = pages.optJSONObject(keys.next()) ?: continue
                            val title = page.optString("title").removePrefix("File:").substringBeforeLast('.')
                            val ii = page.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
                            val mime = ii.optString("mime")
                            if (!mime.contains("png", ignoreCase = true) && !mime.contains("webp", ignoreCase = true)) {
                                continue
                            }
                            val thumb = ii.optString("thumburl").ifBlank { ii.optString("url") }
                            val full = ii.optString("url").ifBlank { thumb }
                            if (thumb.startsWith("https://")) {
                                add(OnlineStickerResult(title, thumb, full, "Wikimedia PNG"))
                            }
                        }
                    }
                }
                Result.success(list)
            }
        } catch (t: Throwable) {
            t.rethrowIfCancellation()
            Result.failure(t)
        }

    /**
     * Downloads and decodes an image (longest side <= [maxPx]). Returns null on any failure, when
     * the server announces more than 5 MB, or when more than 5 MB arrive. Cancellable.
     */
    suspend fun loadPreviewBitmap(url: String, maxPx: Int = PREVIEW_MAX_PX): Bitmap? = withContext(Dispatchers.IO) {
        try {
            if (!url.startsWith("https://")) return@withContext null
            client.newCall(request(url)).await().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body ?: return@withContext null
                if (body.contentLength() > MAX_IMAGE_BYTES) return@withContext null
                val bytes = readCapped(body.byteStream(), MAX_IMAGE_BYTES) ?: return@withContext null
                decodeSampled(bytes, maxPx)
            }
        } catch (t: Throwable) {
            t.rethrowIfCancellation()
            null
        }
    }

    suspend fun downloadAndSaveToStickers(
        stickerDir: File,
        result: OnlineStickerResult
    ): Result<StickerItem> = withContext(Dispatchers.IO) {
        try {
            if (!stickerDir.exists()) stickerDir.mkdirs()
            val bmp = loadPreviewBitmap(result.previewUrl, StickerManager.STICKER_PX)
                ?: loadPreviewBitmap(result.downloadUrl, StickerManager.STICKER_PX)
                ?: error("Çıkartma indirilemedi")

            val finalBmp = StickerManager.scaleDown(bmp, StickerManager.STICKER_PX)
            val outFile = File(stickerDir, "custom_${System.currentTimeMillis()}.png")
            FileOutputStream(outFile).use { out ->
                finalBmp.compress(Bitmap.CompressFormat.PNG, 95, out)
            }
            finalBmp.recycle()
            Result.success(StickerItem(file = outFile, label = result.title, isCustom = true))
        } catch (t: Throwable) {
            t.rethrowIfCancellation()
            Result.failure(t)
        }
    }

    private fun decodeSampled(bytes: ByteArray, maxPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = StickerManager.sampleSizeFor(bounds.outWidth, bounds.outHeight, maxPx)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    /** Reads at most [limit] bytes; returns null if the stream is longer. */
    private fun readCapped(input: java.io.InputStream, limit: Long): ByteArray? {
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > limit) return null
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    companion object {
        const val MAX_IMAGE_BYTES = 5L * 1024 * 1024
        private const val MAX_JSON_BYTES = 2L * 1024 * 1024
        const val PREVIEW_MAX_PX = 512
    }
}
