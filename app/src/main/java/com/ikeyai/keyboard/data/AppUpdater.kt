package com.ikeyai.keyboard.data

import com.ikeyai.keyboard.BuildConfig
import com.ikeyai.keyboard.net.Http
import com.ikeyai.keyboard.net.await
import com.ikeyai.keyboard.update.ReleaseNotes
import com.ikeyai.keyboard.update.Sha256
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * A newer GitHub release. [htmlUrl] and [apkUrl] always point into the configured repository;
 * [apkUrl] is the release's APK asset (null when the release has none). [notes] is plain text
 * (Markdown already stripped). [apkSize] is the asset size from the API (0 = unknown) and
 * [apkSha256] the lowercase hex SHA-256 from the asset's `digest` field, when GitHub provides it.
 */
data class UpdateInfo(
    val tag: String,
    val name: String,
    val htmlUrl: String,
    val notes: String,
    val apkUrl: String? = null,
    val apkName: String? = null,
    val apkSize: Long = 0L,
    val apkSha256: String? = null
) {
    /** "v2.9.0" -> "2.9.0". */
    val version: String get() = tag.trim().removePrefix("v").removePrefix("V")

    /** One-tap in-app update needs an APK asset of known size; otherwise only the release page is offered. */
    val canInstallInApp: Boolean get() = apkUrl != null && apkSize > 0
}

/**
 * Update check against GitHub Releases of [BuildConfig.UPDATE_REPO].
 * Downloading / verifying / installing is done by [com.ikeyai.keyboard.update.UpdateManager];
 * Android only accepts the APK as an update if it is signed with the same key.
 */
class AppUpdater(
    private val client: OkHttpClient = Http.client,
    private val repo: String = BuildConfig.UPDATE_REPO,
    private val currentVersion: String = BuildConfig.VERSION_NAME
) {

    val isEnabled: Boolean get() = splitRepo(repo) != null

    /**
     * Returns the latest release if it is newer than the installed version, null if up to date,
     * there are no releases or the check is disabled (empty UPDATE_REPO).
     * @throws IOException with a Turkish message on network / API errors.
     */
    suspend fun checkLatest(): UpdateInfo? = withContext(Dispatchers.IO) {
        val (owner, name) = splitRepo(repo) ?: return@withContext null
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
            throw IOException("GitHub’a ulaşılamadı; interneti kontrol edin.", e)
        }
        when {
            code == 404 -> return@withContext null // repository has no releases yet
            code == 403 || code == 429 -> throw IOException("GitHub istek sınırı doldu; daha sonra tekrar deneyin.")
            code !in 200..299 -> throw IOException("GitHub yanıt vermedi ($code).")
        }
        parseRelease(body, repo, currentVersion)
    }

    companion object {
        /** Plain-text notes are capped; the card can expand them. */
        private const val MAX_NOTES = 2000

        /** "owner/name" -> (owner, name); null when blank or malformed (update check disabled). */
        fun splitRepo(repo: String): Pair<String, String>? {
            val clean = repo.trim().trim('/')
            if (clean.isEmpty() || clean.count { it == '/' } != 1) return null
            val (owner, name) = clean.split('/')
            if (owner.isBlank() || name.isBlank() || (owner + name).any { it.isWhitespace() }) return null
            return owner to name
        }

        /**
         * Parses a GitHub `releases/latest` response. Returns null when the release is not newer
         * than [currentVersion] (or [repo] is invalid).
         * @throws IOException when [body] is not a JSON object.
         */
        fun parseRelease(body: String, repo: String, currentVersion: String): UpdateInfo? {
            val (owner, name) = splitRepo(repo) ?: return null
            val json = try {
                JSONObject(body)
            } catch (e: Exception) {
                throw IOException("GitHub yanıtı okunamadı.", e)
            }
            val tag = json.str("tag_name")
            if (tag.isEmpty() || !isNewerVersion(tag, currentVersion)) return null

            val repoPrefix = "https://github.com/$owner/$name/"
            val rawHtml = json.str("html_url")
            val htmlUrl = if (rawHtml.startsWith(repoPrefix, ignoreCase = true) && rawHtml.none { it.isWhitespace() }) {
                rawHtml
            } else {
                "${repoPrefix}releases"
            }
            val asset = selectApkAsset(json.optJSONArray("assets"), owner, name, tag)
            val title = json.str("name")
            return UpdateInfo(
                tag = tag,
                name = title.ifEmpty { tag },
                htmlUrl = htmlUrl,
                notes = ReleaseNotes.withoutVersionTitle(ReleaseNotes.toPlainText(json.str("body"), MAX_NOTES), tag),
                apkUrl = asset?.url,
                apkName = asset?.name,
                apkSize = asset?.size ?: 0L,
                apkSha256 = asset?.sha256
            )
        }

        internal data class ApkAsset(val url: String, val name: String, val size: Long, val sha256: String?)

        /**
         * Picks the release APK: only uploaded ".apk" assets whose download URL lies inside this
         * repository's `releases/download/`. Prefers the CI naming `iKeyAI-<tag>.apk`, then any
         * candidate with a known size, then the first one.
         */
        internal fun selectApkAsset(assets: JSONArray?, owner: String, repo: String, tag: String): ApkAsset? {
            if (assets == null) return null
            val candidates = ArrayList<ApkAsset>()
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val url = releaseAssetUrl(asset.str("browser_download_url"), owner, repo) ?: continue
                val assetName = asset.str("name").ifEmpty { url.pathSegments.last() }
                if (!assetName.endsWith(".apk", ignoreCase = true)) continue
                if (!url.pathSegments.last().endsWith(".apk", ignoreCase = true)) continue
                val state = asset.str("state")
                if (state.isNotEmpty() && state != "uploaded") continue
                val size = if (asset.isNull("size")) 0L else asset.optLong("size", 0L).coerceAtLeast(0L)
                candidates += ApkAsset(url.toString(), assetName, size, Sha256.parseDigest(asset.str("digest")))
            }
            return candidates.firstOrNull { it.name.equals("iKeyAI-$tag.apk", ignoreCase = true) }
                ?: candidates.firstOrNull { it.size > 0 }
                ?: candidates.firstOrNull()
        }

        /**
         * Accepts only `https://github.com/<owner>/<repo>/releases/download/<tag>/<file>` (no
         * credentials, query, fragment or dot segments; ".." is resolved before the check).
         */
        fun releaseAssetUrl(raw: String, owner: String, repo: String): HttpUrl? {
            val s = raw.trim()
            if (s.isEmpty() || s.any { it.isWhitespace() }) return null
            if (!s.startsWith("https://github.com/$owner/$repo/releases/download/", ignoreCase = true)) return null
            val url = s.toHttpUrlOrNull() ?: return null
            if (!url.isHttps || url.host != "github.com" || url.port != 443) return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            if (url.query != null || url.fragment != null) return null
            val seg = url.pathSegments
            if (seg.size != 6 || seg.any { it.isEmpty() || it == "." || it == ".." }) return null
            if (!seg[0].equals(owner, ignoreCase = true) || !seg[1].equals(repo, ignoreCase = true)) return null
            if (seg[2] != "releases" || seg[3] != "download") return null
            return url
        }

        /** Persisted form of [UpdateInfo] (the card survives app restarts until the next check). */
        fun toJson(info: UpdateInfo): String = JSONObject()
            .put("tag", info.tag)
            .put("name", info.name)
            .put("htmlUrl", info.htmlUrl)
            .put("notes", info.notes)
            .put("apkUrl", info.apkUrl ?: JSONObject.NULL)
            .put("apkName", info.apkName ?: JSONObject.NULL)
            .put("apkSize", info.apkSize)
            .put("apkSha256", info.apkSha256 ?: JSONObject.NULL)
            .toString()

        /** Inverse of [toJson]; URLs are re-validated against [repo]. Null when unreadable. */
        fun fromJson(raw: String?, repo: String): UpdateInfo? {
            if (raw.isNullOrBlank()) return null
            val (owner, name) = splitRepo(repo) ?: return null
            return try {
                val json = JSONObject(raw)
                val tag = json.str("tag")
                if (tag.isEmpty()) return null
                val apkUrl = releaseAssetUrl(json.str("apkUrl"), owner, name)?.toString()
                val html = json.str("htmlUrl")
                UpdateInfo(
                    tag = tag,
                    name = json.str("name").ifEmpty { tag },
                    htmlUrl = if (html.startsWith("https://github.com/$owner/$name/", ignoreCase = true)) {
                        html
                    } else {
                        "https://github.com/$owner/$name/releases"
                    },
                    notes = json.str("notes"),
                    apkUrl = apkUrl,
                    apkName = if (apkUrl == null) null else json.str("apkName").ifEmpty { null },
                    apkSize = if (apkUrl == null) 0L else json.optLong("apkSize", 0L).coerceAtLeast(0L),
                    apkSha256 = if (apkUrl == null) null else Sha256.parseDigest("sha256:" + json.str("apkSha256"))
                )
            } catch (e: Exception) {
                null
            }
        }

        /** String value or "" for missing / JSON null (optString would return "null"). */
        private fun JSONObject.str(key: String): String =
            if (!has(key) || isNull(key)) "" else optString(key).trim()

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

        /** True when both versions parse and neither is newer ("v2.9.0" == "2.9.0"). */
        fun isSameVersion(a: String, b: String): Boolean =
            parse(a) != null && parse(b) != null && !isNewerVersion(a, b) && !isNewerVersion(b, a)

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
