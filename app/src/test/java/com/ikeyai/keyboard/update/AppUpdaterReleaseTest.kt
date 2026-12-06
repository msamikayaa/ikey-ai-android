package com.ikeyai.keyboard.update

import com.ikeyai.keyboard.data.AppUpdater
import com.ikeyai.keyboard.data.UpdateInfo
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AppUpdaterReleaseTest {

    private val repo = "msamikayaa/ikey-ai-android"
    private val dl = "https://github.com/msamikayaa/ikey-ai-android/releases/download"
    private val hex = "0123456789abcdef".repeat(4)

    private fun asset(
        name: String,
        url: String = "$dl/v2.9.0/$name",
        size: Long? = 51_904_512L,
        digest: String? = "sha256:${hex.uppercase()}",
        state: String? = "uploaded"
    ): JSONObject = JSONObject().apply {
        put("name", name)
        put("browser_download_url", url)
        put("content_type", "application/vnd.android.package-archive")
        if (size != null) put("size", size)
        put("digest", digest ?: JSONObject.NULL)
        if (state != null) put("state", state)
    }

    private fun release(
        tag: String = "v2.9.0",
        assets: List<JSONObject> = listOf(asset("iKeyAI-v2.9.0.apk")),
        body: Any = "## iKey AI 2.9.0\r\n\r\n**Yeni**\r\n- Uygulama içi `tek dokunuş` güncelleme\r\n",
        htmlUrl: String = "https://github.com/msamikayaa/ikey-ai-android/releases/tag/v2.9.0",
        name: Any = "iKey AI v2.9.0"
    ): String = JSONObject()
        .put("tag_name", tag)
        .put("name", name)
        .put("html_url", htmlUrl)
        .put("draft", false)
        .put("prerelease", false)
        .put("body", body)
        .put("assets", JSONArray(assets))
        .toString()

    private fun parse(json: String, current: String = "2.8.0"): UpdateInfo? = AppUpdater.parseRelease(json, repo, current)

    // ------------------------------------------------------------------ release JSON

    @Test
    fun parsesNewerReleaseWithSizeDigestAndPlainNotes() {
        val info = parse(release())!!
        assertEquals("v2.9.0", info.tag)
        assertEquals("2.9.0", info.version)
        assertEquals("iKey AI v2.9.0", info.name)
        assertEquals("$dl/v2.9.0/iKeyAI-v2.9.0.apk", info.apkUrl)
        assertEquals("iKeyAI-v2.9.0.apk", info.apkName)
        assertEquals(51_904_512L, info.apkSize)
        assertEquals(hex, info.apkSha256) // normalised to lowercase
        assertTrue(info.canInstallInApp)
        assertEquals("Yeni\n• Uygulama içi tek dokunuş güncelleme", info.notes) // repeated version title dropped
    }

    @Test
    fun returnsNullWhenNotNewer() {
        assertNull(parse(release(tag = "v2.8.0")))
        assertNull(parse(release(tag = "v2.7.9")))
        assertNull(parse(release(tag = "garbage")))
        assertNull(parse(release(tag = "")))
    }

    @Test
    fun invalidJsonThrowsTurkishError() {
        val e = assertThrows(IOException::class.java) { parse("<html>rate limited</html>") }
        assertEquals("GitHub yanıtı okunamadı.", e.message)
    }

    @Test
    fun foreignHtmlUrlFallsBackToReleasesPage() {
        val info = parse(release(htmlUrl = "https://evil.example/releases"))!!
        assertEquals("https://github.com/msamikayaa/ikey-ai-android/releases", info.htmlUrl)
    }

    @Test
    fun nullNameAndBodyAreHandled() {
        val info = parse(release(name = JSONObject.NULL, body = JSONObject.NULL))!!
        assertEquals("v2.9.0", info.name)
        assertEquals("", info.notes)
    }

    @Test
    fun releaseWithoutApkOffersOnlyTheReleasePage() {
        val info = parse(release(assets = emptyList()))!!
        assertNull(info.apkUrl)
        assertEquals(0L, info.apkSize)
        assertFalse(info.canInstallInApp)
    }

    @Test
    fun missingSizeOrDigestIsTolerated() {
        val info = parse(release(assets = listOf(asset("iKeyAI-v2.9.0.apk", size = null, digest = null))))!!
        assertNotNull(info.apkUrl)
        assertEquals(0L, info.apkSize)
        assertNull(info.apkSha256)
        assertFalse(info.canInstallInApp) // size is required for the in-app path
    }

    // ------------------------------------------------------------------ asset selection

    @Test
    fun prefersCiApkNameAmongSeveralAssets() {
        val info = parse(
            release(
                assets = listOf(
                    asset("notes.txt"),
                    asset("iKeyAI-v2.9.0.apk.sha256"),
                    asset("other-debug.apk", size = 10L),
                    asset("iKeyAI-v2.9.0.apk", size = 42L)
                )
            )
        )!!
        assertEquals("iKeyAI-v2.9.0.apk", info.apkName)
        assertEquals(42L, info.apkSize)
    }

    @Test
    fun skipsAssetsThatAreNotUploadedOrOutsideTheRepository() {
        val info = parse(
            release(
                assets = listOf(
                    asset("iKeyAI-v2.9.0.apk", state = "starter"),
                    asset("iKeyAI-v2.9.0.apk", url = "https://github.com/someone/else/releases/download/v2.9.0/iKeyAI-v2.9.0.apk"),
                    asset("iKeyAI-v2.9.0.apk", url = "https://evil.example/msamikayaa/ikey-ai-android/releases/download/v2.9.0/x.apk"),
                    asset("fallback.apk", size = 7L)
                )
            )
        )!!
        assertEquals("fallback.apk", info.apkName)
        assertEquals(7L, info.apkSize)
    }

    @Test
    fun selectionPrefersAKnownSizeOverAnUnknownOne() {
        val picked = AppUpdater.selectApkAsset(
            JSONArray(listOf(asset("a.apk", size = 0L), asset("b.apk", size = 5L))),
            "msamikayaa", "ikey-ai-android", "v2.9.0"
        )
        assertEquals("b.apk", picked?.name)
        assertNull(AppUpdater.selectApkAsset(null, "msamikayaa", "ikey-ai-android", "v2.9.0"))
    }

    // ------------------------------------------------------------------ download URL validation

    @Test
    fun acceptsOnlyThisRepositorysReleaseDownloads() {
        val ok = AppUpdater.releaseAssetUrl("$dl/v2.9.0/iKeyAI-v2.9.0.apk", "msamikayaa", "ikey-ai-android")
        assertNotNull(ok)
        assertNotNull(
            AppUpdater.releaseAssetUrl(
                "https://github.com/MSamiKayaa/iKey-AI-Android/releases/download/v2.9.0/a.apk",
                "msamikayaa", "ikey-ai-android"
            )
        )
        val rejected = listOf(
            "http://github.com/msamikayaa/ikey-ai-android/releases/download/v2.9.0/a.apk",
            "https://github.com/msamikayaa/ikey-ai-android-evil/releases/download/v2.9.0/a.apk",
            "https://github.com/msamikayaa/ikey-ai-android/releases/download/../../../evil/repo/releases/download/v1/a.apk",
            "https://github.com/msamikayaa/ikey-ai-android/releases/download/%2e%2e/%2e%2e/x/y/z.apk",
            "https://github.com/msamikayaa/ikey-ai-android/releases/download/v2.9.0/a.apk?token=secret",
            "https://github.com/msamikayaa/ikey-ai-android/releases/download/v2.9.0/a.apk#x",
            "https://github.com/msamikayaa/ikey-ai-android/releases/download/v2.9.0/sub/a.apk",
            "https://github.com/msamikayaa/ikey-ai-android/releases/download/v2.9.0/a b.apk",
            "https://github.com/msamikayaa/ikey-ai-android/archive/v2.9.0.zip",
            ""
        )
        rejected.forEach { assertNull(it, AppUpdater.releaseAssetUrl(it, "msamikayaa", "ikey-ai-android")) }
    }

    @Test
    fun repoSplitting() {
        assertEquals("a" to "b", AppUpdater.splitRepo(" /a/b/ "))
        assertNull(AppUpdater.splitRepo(""))
        assertNull(AppUpdater.splitRepo("a"))
        assertNull(AppUpdater.splitRepo("a/b/c"))
        assertNull(AppUpdater.splitRepo("a /b"))
    }

    // ------------------------------------------------------------------ persistence

    @Test
    fun updateInfoRoundTripsThroughJson() {
        val info = parse(release())!!
        assertEquals(info, AppUpdater.fromJson(AppUpdater.toJson(info), repo))
        val noApk = parse(release(assets = emptyList()))!!
        assertEquals(noApk, AppUpdater.fromJson(AppUpdater.toJson(noApk), repo))
    }

    @Test
    fun persistedJsonIsRevalidated() {
        val info = parse(release())!!.copy(apkUrl = "https://evil.example/x.apk")
        val restored = AppUpdater.fromJson(AppUpdater.toJson(info), repo)!!
        assertNull(restored.apkUrl)
        assertFalse(restored.canInstallInApp)
        assertNull(AppUpdater.fromJson("not json", repo))
        assertNull(AppUpdater.fromJson(null, repo))
        assertNull(AppUpdater.fromJson("{}", repo))
    }

    // ------------------------------------------------------------------ version compare

    @Test
    fun versionCompareEdgeCases() {
        assertTrue(AppUpdater.isNewerVersion("v2.10.0", "2.9.9")) // numeric, not lexical
        assertTrue(AppUpdater.isNewerVersion("2.8.1", "2.8"))
        assertFalse(AppUpdater.isNewerVersion("2.8.0", "2.8"))
        assertTrue(AppUpdater.isNewerVersion(" V2.9.0 ", "2.8.0"))
        assertTrue(AppUpdater.isNewerVersion("v2.9.0-beta.1", "2.8.0"))
        assertFalse(AppUpdater.isNewerVersion("v2.9.0-beta.1", "2.9.0"))
        assertTrue(AppUpdater.isNewerVersion("2.9.0", "2.9.0-beta.1"))
        assertTrue(AppUpdater.isNewerVersion("2.9.0-beta.10", "2.9.0-beta.2"))
        assertTrue(AppUpdater.isNewerVersion("2.9.0-rc.1", "2.9.0-beta.9"))
        assertFalse(AppUpdater.isNewerVersion("2.9.0-alpha", "2.9.0-alpha.1"))
        assertFalse(AppUpdater.isNewerVersion("v2.8.0+build.5", "2.8.0")) // build metadata ignored
        assertTrue(AppUpdater.isNewerVersion("2.8.0.1", "2.8.0"))
        assertFalse(AppUpdater.isNewerVersion("", "2.8.0"))
        assertFalse(AppUpdater.isNewerVersion("v99999999999.0.0", "2.8.0")) // overflow -> unparsable
        assertFalse(AppUpdater.isNewerVersion("v3.0.0", "not-a-version"))
    }

    @Test
    fun sameVersionDetection() {
        assertTrue(AppUpdater.isSameVersion("v2.9.0", "2.9.0"))
        assertTrue(AppUpdater.isSameVersion("2.9", "2.9.0"))
        assertFalse(AppUpdater.isSameVersion("2.9.1", "2.9.0"))
        assertFalse(AppUpdater.isSameVersion("garbage", "garbage"))
    }
}
