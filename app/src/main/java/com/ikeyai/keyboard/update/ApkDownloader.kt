package com.ikeyai.keyboard.update

import com.ikeyai.keyboard.net.Http
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Streams a release APK into an app-private partial file with HTTP Range resume.
 *
 * Redirects are followed manually (at most [MAX_REDIRECTS]) so every hop is checked against
 * [urlPolicy] *before* a request is sent: github.com answers with a 302 to GitHub's release CDN,
 * anything else (or a downgrade to http) stops the download. URLs are never logged — the CDN URL
 * carries a short-lived signature.
 *
 * Blocking: call from Dispatchers.IO. [cancel] aborts the running request immediately.
 */
class ApkDownloader(
    baseClient: OkHttpClient,
    private val urlPolicy: (HttpUrl) -> Boolean = DownloadPolicy::isAllowedUrl,
    private val userAgent: String = Http.USER_AGENT
) {

    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS) // ~50 MB on slow mobile data can take minutes
        .build()

    @Volatile
    private var activeCall: Call? = null

    fun cancel() {
        activeCall?.cancel()
    }

    /**
     * Returns once [part] holds exactly [expectedSize] bytes (integrity is checked by the caller).
     * A partial file from an earlier attempt is continued with `Range: bytes=<n>-`.
     *
     * @throws UpdateException with a Turkish message, [IOException] on network errors (the partial
     *   file is kept for the next attempt), [CancellationException] when [isActive] turns false.
     */
    fun download(
        url: HttpUrl,
        part: File,
        expectedSize: Long,
        isActive: () -> Boolean = { true },
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }
    ) {
        require(expectedSize > 0) { "expectedSize" }
        part.parentFile?.mkdirs()
        var restarts = 0
        var retries = 0
        while (true) {
            if (!isActive()) throw CancellationException("cancelled")
            val existing = if (part.isFile) part.length() else 0L
            val from = when (val plan = DownloadPlanner.planStart(existing, expectedSize)) {
                StartPlan.AlreadyComplete -> return
                is StartPlan.Resume -> plan.from
                StartPlan.Fresh -> {
                    if (part.exists()) part.delete()
                    0L
                }
            }
            onProgress(from, expectedSize)

            val outcome = try {
                fetch(url, part, from, expectedSize, isActive, onProgress)
            } catch (e: IOException) {
                if (!isActive()) throw CancellationException("cancelled")
                if (e is UpdateException) throw e
                // Brief network drop mid-transfer: continue from what we have (bounded).
                val now = if (part.isFile) part.length() else 0L
                if (now > existing && retries < MAX_RETRIES) {
                    retries++
                    continue
                }
                throw e
            }
            when (outcome) {
                Outcome.RESTART -> {
                    part.delete()
                    if (++restarts > 1) throw UpdateException("Sunucu indirmeye devam edemedi; tekrar deneyin.")
                }
                Outcome.DONE -> {
                    val size = if (part.isFile) part.length() else 0L
                    if (size == expectedSize) return
                    // Connection closed early without an error: resume (bounded).
                    if (++retries > MAX_RETRIES) throw UpdateException("İndirme tamamlanamadı; tekrar deneyin.")
                }
            }
        }
    }

    private enum class Outcome { DONE, RESTART }

    private fun fetch(
        url: HttpUrl,
        part: File,
        from: Long,
        expectedSize: Long,
        isActive: () -> Boolean,
        onProgress: (Long, Long) -> Unit
    ): Outcome {
        open(url, from).use { resp ->
            return when (val plan = DownloadPlanner.planResponse(resp.code, from, resp.header("Content-Range"), expectedSize)) {
                ResponsePlan.WriteFromStart -> {
                    write(resp, part, append = false, start = 0L, expectedSize, isActive, onProgress)
                    Outcome.DONE
                }
                ResponsePlan.Append -> {
                    write(resp, part, append = true, start = from, expectedSize, isActive, onProgress)
                    Outcome.DONE
                }
                ResponsePlan.RestartFresh -> Outcome.RESTART
                is ResponsePlan.Fail -> throw UpdateException(plan.message)
            }
        }
    }

    /** Sends the request, following up to [MAX_REDIRECTS] redirects that pass [urlPolicy]. */
    private fun open(start: HttpUrl, from: Long): Response {
        var url = start
        for (hop in 0..MAX_REDIRECTS) {
            if (!urlPolicy(url)) {
                throw UpdateException("İndirme adresi GitHub dışına yönlendirildi; güvenlik nedeniyle durduruldu.")
            }
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "application/octet-stream")
                // Byte counts must match the asset exactly: no transparent gzip.
                .header("Accept-Encoding", "identity")
                .apply { if (from > 0) header("Range", "bytes=$from-") }
                .get()
                .build()
            val call = client.newCall(request)
            activeCall = call
            val resp = call.execute()
            if (resp.code !in REDIRECT_CODES) return resp
            val location = resp.header("Location")
            resp.close()
            url = location?.let { url.resolve(it) }
                ?: throw UpdateException("GitHub geçersiz bir yönlendirme döndürdü.")
        }
        throw UpdateException("Çok fazla yönlendirme oldu; indirme durduruldu.")
    }

    private fun write(
        resp: Response,
        part: File,
        append: Boolean,
        start: Long,
        expectedSize: Long,
        isActive: () -> Boolean,
        onProgress: (Long, Long) -> Unit
    ) {
        val body = resp.body ?: throw UpdateException("GitHub boş yanıt döndürdü; tekrar deneyin.")
        val length = body.contentLength()
        if (length >= 0 && start + length != expectedSize) {
            part.delete()
            throw UpdateException("Sunucudaki dosyanın boyutu beklenenden farklı; güncellemeleri yeniden denetleyin.")
        }
        var done = start
        try {
            FileOutputStream(part, append).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        if (!isActive()) throw CancellationException("cancelled")
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (done + n > expectedSize) {
                            throw UpdateException("İndirilen dosya beklenenden büyük; tekrar deneyin.")
                        }
                        out.write(buffer, 0, n)
                        done += n
                        onProgress(done, expectedSize)
                    }
                    out.flush()
                    try {
                        out.fd.sync() // durable before the atomic rename
                    } catch (_: IOException) {
                        // Best effort: the SHA-256 / size check still guards the result.
                    }
                }
            }
        } catch (e: UpdateException) {
            part.delete()
            throw e
        }
    }

    companion object {
        const val MAX_REDIRECTS = 5
        private const val MAX_RETRIES = 3
        private const val BUFFER_SIZE = 64 * 1024
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
