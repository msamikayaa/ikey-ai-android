package com.ikeyai.keyboard.update

import android.content.pm.PackageInstaller
import com.ikeyai.keyboard.data.UpdateInfo
import okhttp3.HttpUrl
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

/*
 * Pure (JVM-testable) parts of the in-app update: digest parsing, resume / Range decisions,
 * download host policy, archive evaluation, formatting and Turkish messages. The Android-only
 * code (UpdateManager, ApkVerifier, ApkInstaller) stays thin and delegates here.
 */

/** Failure with a user-facing Turkish message. */
class UpdateException(message: String, cause: Throwable? = null) : IOException(message, cause)

object Sha256 {
    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    /** GitHub asset `digest` ("sha256:<hex>") -> lowercase hex; null if absent, another algorithm or malformed. */
    fun parseDigest(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        val colon = s.indexOf(':')
        if (colon <= 0) return null
        if (!s.substring(0, colon).trim().equals("sha256", ignoreCase = true)) return null
        val hex = s.substring(colon + 1).trim()
        return if (HEX64.matches(hex)) hex.lowercase(Locale.ROOT) else null
    }

    fun matches(expectedHex: String, actualHex: String): Boolean =
        expectedHex.isNotEmpty() && expectedHex.equals(actualHex, ignoreCase = true)

    fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    fun of(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun ofFile(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return hex(md.digest())
    }

    private val HEX = "0123456789abcdef".toCharArray()
}

/** How to start a download given what is already on disk. */
sealed interface StartPlan {
    data object Fresh : StartPlan
    data class Resume(val from: Long) : StartPlan
    data object AlreadyComplete : StartPlan
}

/** What to do with an HTTP response to a (possibly ranged) download request. */
sealed interface ResponsePlan {
    /** Body is the whole file: truncate the partial file and write from byte 0. */
    data object WriteFromStart : ResponsePlan
    /** Body continues exactly where the partial file ends. */
    data object Append : ResponsePlan
    /** The partial file cannot be continued: delete it and request the whole file again. */
    data object RestartFresh : ResponsePlan
    data class Fail(val message: String) : ResponsePlan
}

data class ContentRange(val start: Long?, val end: Long?, val total: Long?)

object DownloadPlanner {

    fun planStart(partialBytes: Long, expectedSize: Long): StartPlan = when {
        expectedSize <= 0 || partialBytes <= 0 -> StartPlan.Fresh
        partialBytes < expectedSize -> StartPlan.Resume(partialBytes)
        partialBytes == expectedSize -> StartPlan.AlreadyComplete
        else -> StartPlan.Fresh // larger than the asset: not ours / corrupt
    }

    private val RANGE_RE = Regex("^bytes\\s+(?:(\\d+)-(\\d+)|\\*)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)

    /** "bytes 100-999/1000", "bytes 100-999/x" or "bytes x/1000" (416), where x is an asterisk. */
    fun parseContentRange(header: String?): ContentRange? {
        val m = RANGE_RE.matchEntire(header?.trim().orEmpty()) ?: return null
        val start = m.groupValues[1].takeIf { it.isNotEmpty() }?.toLongOrNull()
        val end = m.groupValues[2].takeIf { it.isNotEmpty() }?.toLongOrNull()
        val total = m.groupValues[3].toLongOrNull()
        if (start != null && end != null && end < start) return null
        return ContentRange(start, end, total)
    }

    /**
     * [requestedFrom] is the Range start that was sent (0 = no Range header).
     * A 200 always carries the whole file (fresh request, or the server ignored Range).
     */
    fun planResponse(code: Int, requestedFrom: Long, contentRange: String?, expectedSize: Long): ResponsePlan = when (code) {
        200 -> ResponsePlan.WriteFromStart
        206 -> {
            val range = parseContentRange(contentRange)
            val totalOk = range?.total == null || expectedSize <= 0 || range.total == expectedSize
            when {
                range?.start == null || !totalOk -> ResponsePlan.RestartFresh
                range.start == requestedFrom && requestedFrom > 0 -> ResponsePlan.Append
                range.start == 0L -> ResponsePlan.WriteFromStart
                else -> ResponsePlan.RestartFresh
            }
        }
        // Range not satisfiable: the partial file does not belong to this asset.
        416 -> ResponsePlan.RestartFresh
        404, 410 -> ResponsePlan.Fail("Güncelleme dosyası GitHub’da bulunamadı. Sürüm sayfasını deneyin.")
        401, 403, 429 -> ResponsePlan.Fail("GitHub şu an indirmeye izin vermiyor; biraz sonra tekrar deneyin.")
        in 500..599 -> ResponsePlan.Fail("GitHub sunucusu yanıt vermedi (HTTP $code); biraz sonra tekrar deneyin.")
        else -> ResponsePlan.Fail("İndirme başarısız oldu (HTTP $code).")
    }
}

/** Download hosts: GitHub itself and its release CDN (redirect targets). HTTPS on 443 only. */
object DownloadPolicy {

    fun isAllowedHost(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT).trimEnd('.')
        return h == "github.com" || h.endsWith(".github.com") || h.endsWith(".githubusercontent.com")
    }

    fun isAllowedUrl(url: HttpUrl): Boolean =
        url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() && isAllowedHost(url.host)
}

object UpdateFormat {
    private val TR: Locale = Locale.forLanguageTag("tr-TR")
    private const val MB = 1024.0 * 1024.0

    /** 51_904_512 -> "49,5 MB". */
    fun megabytes(bytes: Long): String = String.format(TR, "%.1f MB", bytes.coerceAtLeast(0) / MB)

    fun percent(done: Long, total: Long): Int =
        if (total <= 0) 0 else ((done.coerceAtLeast(0) * 100) / total).toInt().coerceIn(0, 100)

    /** "%42 · 20,8 / 49,5 MB" (Turkish puts the percent sign first). */
    fun progress(done: Long, total: Long): String =
        "%" + percent(done, total) + " · " + String.format(TR, "%.1f", done.coerceAtLeast(0) / MB) + " / " + megabytes(total)
}

object InstallMessages {
    /** PackageInstaller failure status -> Turkish message (the system's English text is only logged). */
    fun forStatus(status: Int): String = when (status) {
        PackageInstaller.STATUS_FAILURE_ABORTED -> "Kurulum iptal edildi."
        PackageInstaller.STATUS_FAILURE_BLOCKED ->
            "Kurulum bu cihazda engellendi (yönetici politikası veya güvenlik ayarı)."
        PackageInstaller.STATUS_FAILURE_CONFLICT ->
            "Güncelleme yüklü sürümle çakıştı; imzalar farklı olabilir. Sürüm sayfasından elle kurmayı deneyin."
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Bu güncelleme cihazınızla uyumlu değil."
        PackageInstaller.STATUS_FAILURE_INVALID -> "Güncelleme dosyası geçersiz veya bozuk."
        PackageInstaller.STATUS_FAILURE_STORAGE -> "Kurulum için yeterli depolama alanı yok."
        PackageInstaller.STATUS_FAILURE_TIMEOUT -> "Kurulum zaman aşımına uğradı; tekrar deneyin."
        else -> "Kurulum tamamlanamadı (kod $status)."
    }
}

/**
 * Signing certificates as SHA-256 hex of their DER bytes. [current] signs the APK contents;
 * [history] adds the rotation lineage (APK Signature Scheme v3, Android 9+).
 */
data class SignerInfo(val current: Set<String>, val history: Set<String> = current)

data class ArchiveFacts(val packageName: String, val versionCode: Long, val minSdk: Int, val signers: SignerInfo)

data class InstalledFacts(val packageName: String, val versionCode: Long, val signers: SignerInfo, val sdkInt: Int)

object ArchiveRules {

    /**
     * Same rule Android applies to updates: identical signer set, or (single signer) a new key
     * whose rotation lineage contains the installed key.
     */
    fun signersMatch(installed: SignerInfo, apk: SignerInfo): Boolean {
        if (installed.current.isEmpty() || apk.current.isEmpty()) return false
        if (installed.current == apk.current) return true
        return installed.current.size == 1 && apk.current.size == 1 && apk.history.containsAll(installed.current)
    }

    /** Null when the archive may be installed as an update, otherwise a Turkish reason. */
    fun evaluate(archive: ArchiveFacts?, installed: InstalledFacts, selfBuildHint: String): String? {
        if (archive == null) return "İndirilen dosya geçerli bir Android paketi değil; kurulmadı."
        if (archive.packageName != installed.packageName) return "İndirilen paket iKey AI’a ait değil; kurulmadı."
        if (archive.versionCode <= installed.versionCode) return "İndirilen paket yüklü sürümden yeni değil; kurulmadı."
        if (archive.minSdk > installed.sdkInt) return "Bu sürüm daha yeni bir Android sürümü gerektiriyor (API ${archive.minSdk})."
        if (!signersMatch(installed.signers, archive.signers)) {
            return "Güncelleme, yüklü uygulamadan farklı bir anahtarla imzalanmış; kurulmadı. $selfBuildHint".trim()
        }
        return null
    }
}

object ApkIntegrity {
    /** Size (always) and SHA-256 (when GitHub provides a digest). Null = OK, otherwise a Turkish reason. */
    fun check(file: File, expectedSize: Long, expectedSha256: String?): String? {
        if (!file.isFile) return "İndirilen dosya bulunamadı; tekrar deneyin."
        if (expectedSize <= 0 || file.length() != expectedSize) {
            return "İndirilen dosyanın boyutu beklenenden farklı; tekrar deneyin."
        }
        if (expectedSha256 != null && !Sha256.matches(expectedSha256, Sha256.ofFile(file))) {
            return "İndirilen dosya doğrulanamadı (SHA-256 özeti uyuşmuyor); kurulmadı."
        }
        return null
    }
}

/**
 * App-private download folder (cache: never backed up, no storage permission). One version's
 * files at a time: `<base>.apk.part` while downloading, `<base>.apk` once size + SHA-256 passed.
 */
class UpdateFiles(val dir: File) {

    fun apkFile(info: UpdateInfo): File = File(dir, baseName(info) + ".apk")

    fun partFile(info: UpdateInfo): File = File(dir, baseName(info) + ".apk.part")

    fun partialBytes(info: UpdateInfo): Long = partFile(info).let { if (it.isFile) it.length() else 0L }

    /** Atomically renames the checked partial file to the final APK name (same directory). */
    fun promote(info: UpdateInfo): File {
        val part = partFile(info)
        val apk = apkFile(info)
        try {
            Files.move(part.toPath(), apk.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            if (!part.renameTo(apk)) throw UpdateException("İndirilen dosya kaydedilemedi; tekrar deneyin.", e)
        }
        return apk
    }

    /** Deletes every file except the given version's (null = everything). */
    fun deleteAllExcept(info: UpdateInfo?) {
        val keep = if (info == null) emptySet() else setOf(apkFile(info).name, partFile(info).name)
        dir.listFiles()?.forEach { if (it.name !in keep) it.deleteRecursively() }
    }

    companion object {
        private val UNSAFE = Regex("[^0-9A-Za-z._-]")

        /** Tag + digest prefix (or size), so a re-uploaded asset never resumes into an old partial file. */
        fun baseName(info: UpdateInfo): String {
            val tag = info.tag.replace(UNSAFE, "_").take(40)
            val key = info.apkSha256?.take(12) ?: info.apkSize.toString()
            return "iKeyAI-$tag-$key"
        }
    }
}
