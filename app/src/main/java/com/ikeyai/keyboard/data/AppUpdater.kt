package com.ikeyai.keyboard.data

import com.ikeyai.keyboard.BuildConfig
import com.ikeyai.keyboard.net.Http
import com.ikeyai.keyboard.net.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/**
 * A newer GitHub release. [htmlUrl] and [apkUrl] always point into the configured repository;
 * [apkUrl] is the release's APK asset (null when the release has none).
 */
data class UpdateInfo(
    val tag: String,
    val name: String,
    val htmlUrl: String,
    val notes: String,
    val apkUrl: String? = null
)

/**
 * Update check against GitHub Releases of [BuildConfig.UPDATE_REPO].
 * The app itself never installs anything: the user downloads the APK in the browser and
 * Android's own installer updates the app (only if it is signed with the same key).
 */
class AppUpdater(
    private val client: OkHttpClient = Http.client,
    private val repo: String = BuildConfig.UPDATE_REPO,
    private val currentVersion: String = BuildConfig.VERSION_NAME
) {

    val isEnabled: Boolean get() = repo.isNotBlank()

    /**
     * Returns the latest release if it is newer than the installed version, null if up to date,
     * there are no releases or the check is disabled (empty UPDATE_REPO).
     * @throws IOException with a Turkish message on network / API errors.
     */
    suspend fun checkLatest(): UpdateInfo? = withContext(Dispatchers.IO) {
        val cleanRepo = repo.trim().trim('/')
        if (cleanRepo.isEmpty() || cleanRepo.count { it == '/' } != 1) return@withContext null
        val (owner, name) = cleanRepo.split('/')
        val url = HttpUrl.Builder()
            .scheme("https")
            .host("api.github.com")
            .addPathSegment("repos")
            .addPathSegment(owner)
            .addPathSegment(name)
            .addPathSegments("releases/latest")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "${Http.USER_AGENT}/$currentVersion")
            .get()
            .build()

        val (code, body) = try {
            client.newCall(request).await().use { resp -> resp.code to resp.body?.string().orEmpty() }
        } catch (e: IOException) {
            throw IOException("GitHub'a ulaşılamadı; interneti kontrol edin.", e)
        }
        when {
            code == 404 -> return@withContext null // repository has no releases yet
            code == 403 || code == 429 -> throw IOException("GitHub istek sınırı doldu; daha sonra tekrar deneyin.")
            code !in 200..299 -> throw IOException("GitHub yanıt vermedi ($code).")
        }

        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw IOException("GitHub yanıtı okunamadı.", e)
        }
        val tag = if (json.isNull("tag_name")) "" else json.optString("tag_name").trim()
        if (tag.isEmpty() || !isNewerVersion(tag, currentVersion)) return@withContext null

        val repoPrefix = "https://github.com/$cleanRepo/"
        val rawHtml = if (json.isNull("html_url")) "" else json.optString("html_url").trim()
        val htmlUrl = if (rawHtml.startsWith(repoPrefix, ignoreCase = true) && rawHtml.none { it.isWhitespace() }) {
            rawHtml
        } else {
            "${repoPrefix}releases"
        }
        val apkUrl = findApkAsset(json, "${repoPrefix}releases/download/")
        val title = if (json.isNull("name")) "" else json.optString("name").trim()
        val notes = if (json.isNull("body")) "" else json.optString("body").trim()
        UpdateInfo(
            tag = tag,
            name = title.ifEmpty { tag },
            htmlUrl = htmlUrl,
            notes = if (notes.length > MAX_NOTES) notes.take(MAX_NOTES).trimEnd() + "…" else notes,
            apkUrl = apkUrl
        )
    }

    /** First ".apk" asset whose download URL lies inside this repository's releases. */
    private fun findApkAsset(json: JSONObject, downloadPrefix: String): String? {
        val assets = json.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val url = if (asset.isNull("browser_download_url")) "" else asset.optString("browser_download_url").trim()
            if (url.startsWith(downloadPrefix, ignoreCase = true) && url.endsWith(".apk", ignoreCase = true) &&
                url.none { it.isWhitespace() }
            ) {
                return url
            }
        }
        return null
    }

    companion object {
        private const val MAX_NOTES = 1200

        private val VERSION_RE =
            Regex("^(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:\\.(\\d+))?(?:-([0-9A-Za-z.\\-]+))?(?:\\+[0-9A-Za-z.\\-]+)?$")

        private data class Version(val numbers: List<Int>, val preRelease: List<String>)

        private fun parse(raw: String): Version? {
            val s = raw.trim().removePrefix("v").removePrefix("V")
            val m = VERSION_RE.matchEntire(s) ?: return null
            val numbers = (1..4).map { i -> m.groupValues[i].ifEmpty { "0" }.toIntOrNull() ?: return null }
            val pre = m.groupValues[5].takeIf { it.isNotEmpty() }?.split('.') ?: emptyList()
            return Version(numbers, pre)
        }

        /**
         * Semantic-version comparison: "v2.6.1-beta" < "2.6.1", "2.6" == "2.6.0", and an
         * unparsable tag is never considered newer.
         */
        fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
            val remote = parse(remoteTag) ?: return false
            val current = parse(currentVersion) ?: return false
            for (i in 0 until 4) {
                val r = remote.numbers[i]
                val c = current.numbers[i]
                if (r != c) return r > c
            }
            return comparePreRelease(remote.preRelease, current.preRelease) > 0
        }

        /** Semver §11: no pre-release > any pre-release; identifiers compared numerically/lexically. */
        private fun comparePreRelease(a: List<String>, b: List<String>): Int {
            if (a.isEmpty() && b.isEmpty()) return 0
            if (a.isEmpty()) return 1
            if (b.isEmpty()) return -1
            for (i in 0 until minOf(a.size, b.size)) {
                val x = a[i]
                val y = b[i]
                val xn = x.toIntOrNull()
                val yn = y.toIntOrNull()
                val cmp = when {
                    xn != null && yn != null -> xn.compareTo(yn)
                    xn != null -> -1
                    yn != null -> 1
                    else -> x.compareTo(y)
                }
                if (cmp != 0) return cmp
            }
            return a.size.compareTo(b.size)
        }
    }
}
