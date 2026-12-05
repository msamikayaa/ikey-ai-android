package com.ikeyai.keyboard.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

data class StickerItem(
    val file: File,
    val label: String,
    val isCustom: Boolean
)

/**
 * Manages built-in generated stickers and user-imported custom stickers,
 * exposing FileProvider URIs compatible with Android's IME Commit Content API
 * (WhatsApp, Telegram, Instagram, Messages, etc.).
 *
 * Bitmap work (rendering built-ins, decoding imports/thumbnails) must run off the main thread:
 * use [prepareBuiltins], [importSticker] and [loadThumbnail] from Dispatchers.IO.
 */
class StickerManager(private val context: Context) {

    private val stickersDir: File
        get() = File(context.filesDir, "stickers").apply { if (!exists()) mkdirs() }

    fun getStickersDirectory(): File = stickersDir

    private data class BuiltinSpec(
        val id: String,
        val emoji: String,
        val text: String,
        val bgHex: String
    )

    private val builtinSpecs = listOf(
        BuiltinSpec("selam", "👋", "Selam!", "#007AFF"),
        BuiltinSpec("tesekkur", "🙏", "Teşekkürler", "#34C759"),
        BuiltinSpec("tamam", "👍", "Tamamdır", "#5856D6"),
        BuiltinSpec("harika", "🔥", "Harika!", "#FF3B30"),
        BuiltinSpec("gunaydin", "☀️", "Günaydın", "#FF9500"),
        BuiltinSpec("iyigeceler", "🌙", "İyi Geceler", "#1C1C1E"),
        BuiltinSpec("kahve", "☕", "Kahve?", "#8E5A2B"),
        BuiltinSpec("yoldayim", "🚗", "Yoldayım", "#00A8E8"),
        BuiltinSpec("hahaha", "😂", "Hahaha!", "#FFCC00"),
        BuiltinSpec("tebrikler", "🎉", "Tebrikler!", "#AF52DE"),
        BuiltinSpec("kalp", "❤️", "Sevgiler", "#FF2D55"),
        BuiltinSpec("super", "⭐", "Süper!", "#00C7BE")
    )

    /** Renders missing built-in stickers. Blocking: call from a background thread. */
    fun ensureBuiltinsReady() {
        val dir = stickersDir
        for (spec in builtinSpecs) {
            val file = File(dir, "builtin_${spec.id}.png")
            if (!file.exists()) {
                val bmp = renderBadgeSticker(spec.emoji, spec.text, Color.parseColor(spec.bgHex))
                savePng(bmp, file)
                bmp.recycle()
            }
        }
    }

    /** Pre-generates the built-in stickers on Dispatchers.IO (called once from the IME's onCreate). */
    suspend fun prepareBuiltins() = withContext(Dispatchers.IO) {
        runCatching { ensureBuiltinsReady() }
        Unit
    }

    /** Blocking (file I/O and possibly rendering): prefer calling from Dispatchers.IO. */
    fun getAllStickers(): List<StickerItem> {
        ensureBuiltinsReady()
        val files = stickersDir.listFiles { f -> f.isFile && f.name.endsWith(".png") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

        val custom = files.filter { it.name.startsWith("custom_") }.map {
            StickerItem(file = it, label = "Özel Çıkartma", isCustom = true)
        }
        val builtins = builtinSpecs.mapNotNull { spec ->
            val f = File(stickersDir, "builtin_${spec.id}.png")
            if (f.exists()) StickerItem(file = f, label = spec.text, isCustom = false) else null
        }
        return custom + builtins
    }

    /**
     * Imports an image as a custom sticker. The source is decoded with inJustDecodeBounds +
     * inSampleSize (never more than ~[MAX_DECODE_PX] px) so huge photos cannot exhaust memory.
     * Blocking: call from a background thread (see [importSticker]).
     */
    fun importStickerFromUri(uri: Uri): Result<StickerItem> = runCatching {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = resolver.openInputStream(uri) ?: error("Görsel okunamadı")
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) } // returns null by design
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("Geçersiz görsel formatı")

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, MAX_DECODE_PX)
        }
        val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: error("Geçersiz görsel formatı")

        val scaled = scaleDown(raw, STICKER_PX)
        val outFile = File(stickersDir, "custom_${System.currentTimeMillis()}.png")
        savePng(scaled, outFile)
        scaled.recycle()
        StickerItem(file = outFile, label = "Özel Çıkartma", isCustom = true)
    }

    /** Coroutine variant of [importStickerFromUri] that runs on Dispatchers.IO. */
    suspend fun importSticker(uri: Uri): Result<StickerItem> = withContext(Dispatchers.IO) {
        importStickerFromUri(uri)
    }

    fun createCustomTextSticker(emoji: String, text: String, bgHex: String = "#007AFF"): Result<StickerItem> =
        runCatching {
            val cleanText = text.trim().ifEmpty { "iKey AI" }
            val cleanEmoji = emoji.trim().ifEmpty { "✨" }
            val bmp = renderBadgeSticker(cleanEmoji, cleanText, Color.parseColor(bgHex))
            val outFile = File(stickersDir, "custom_${System.currentTimeMillis()}.png")
            savePng(bmp, outFile)
            bmp.recycle()
            StickerItem(file = outFile, label = cleanText, isCustom = true)
        }

    fun deleteSticker(file: File): Boolean {
        return if (file.name.startsWith("custom_")) file.delete() else false
    }

    fun getContentUri(file: File): Uri {
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    /**
     * Decodes a small preview of [file] (longest side roughly [maxPx], power-of-two sampling).
     * Blocking: call from Dispatchers.IO.
     */
    fun loadThumbnail(file: File, maxPx: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, maxPx)
        }
        BitmapFactory.decodeFile(file.absolutePath, opts)
    }.getOrNull()

    private fun renderBadgeSticker(emoji: String, text: String, bgColor: Int): Bitmap {
        val size = STICKER_PX
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            setShadowLayer(14f, 0f, 8f, Color.argb(90, 0, 0, 0))
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = Paint.Style.FILL
        }

        val outerRect = RectF(32f, 52f, size - 32f, size - 52f)
        val innerRect = RectF(50f, 70f, size - 50f, size - 70f)
        canvas.drawRoundRect(outerRect, 88f, 88f, borderPaint)
        canvas.drawRoundRect(innerRect, 72f, 72f, fillPaint)

        val emojiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 165f
        }
        canvas.drawText(emoji, size / 2f, 255f, emojiPaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            textSize = when {
                text.length > 12 -> 50f
                text.length > 8 -> 62f
                else -> 72f
            }
        }
        canvas.drawText(text, size / 2f, 382f, textPaint)
        return bmp
    }

    private fun savePng(bitmap: Bitmap, file: File) {
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
        }
    }

    companion object {
        /** Output size of stickers (built-in, imported, downloaded). */
        const val STICKER_PX = 512

        /** Upper bound for decoding imported images before the final scale to [STICKER_PX]. */
        const val MAX_DECODE_PX = 1024

        /** Smallest power-of-two sample size whose decoded longest side is <= [maxPx]. */
        fun sampleSizeFor(width: Int, height: Int, maxPx: Int): Int {
            var sample = 1
            val longest = max(width, height)
            while (longest / sample > maxPx && sample < 1 shl 12) sample *= 2
            return sample
        }

        /** Scales [src] so its longest side is at most [maxPx]; recycles [src] if a copy was made. */
        fun scaleDown(src: Bitmap, maxPx: Int): Bitmap {
            val scale = min(maxPx.toFloat() / max(src.width, 1), maxPx.toFloat() / max(src.height, 1))
                .coerceAtMost(1f)
            val outW = max(1, (src.width * scale).toInt())
            val outH = max(1, (src.height * scale).toInt())
            return if (outW != src.width || outH != src.height) {
                Bitmap.createScaledBitmap(src, outW, outH, true).also { if (it !== src) src.recycle() }
            } else {
                src
            }
        }
    }
}
