package com.ikeyai.keyboard.update

import android.content.pm.PackageInstaller
import com.ikeyai.keyboard.data.UpdateInfo
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UpdateLogicTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------------------ digest

    @Test
    fun parsesGithubDigestField() {
        val hex = "ab".repeat(32)
        assertEquals(hex, Sha256.parseDigest("sha256:$hex"))
        assertEquals(hex, Sha256.parseDigest(" SHA256:${hex.uppercase()} "))
        assertNull(Sha256.parseDigest("sha512:$hex"))
        assertNull(Sha256.parseDigest("sha256:abc"))
        assertNull(Sha256.parseDigest("sha256:${"zz".repeat(32)}"))
        assertNull(Sha256.parseDigest(hex)) // no algorithm prefix
        assertNull(Sha256.parseDigest(""))
        assertNull(Sha256.parseDigest(null))
    }

    @Test
    fun sha256OfBytesAndFilesAndComparison() {
        val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(abc, Sha256.of("abc".toByteArray()))
        val f = tmp.newFile("abc.bin").apply { writeBytes("abc".toByteArray()) }
        assertEquals(abc, Sha256.ofFile(f))
        assertTrue(Sha256.matches(abc.uppercase(), abc))
        assertFalse(Sha256.matches("", abc))
        assertFalse(Sha256.matches(abc, "00$abc".take(64)))
    }

    @Test
    fun integrityChecksSizeAndDigest() {
        val bytes = ByteArray(5000) { it.toByte() }
        val f = tmp.newFile("x.apk").apply { writeBytes(bytes) }
        val digest = Sha256.of(bytes)
        assertNull(ApkIntegrity.check(f, 5000, digest))
        assertNull(ApkIntegrity.check(f, 5000, null)) // older releases without a digest: size only
        assertTrue(ApkIntegrity.check(f, 4999, digest)!!.contains("boyutu"))
        assertTrue(ApkIntegrity.check(f, 0, null)!!.contains("boyutu"))
        assertTrue(ApkIntegrity.check(f, 5000, "00".repeat(32))!!.contains("SHA-256"))
        assertTrue(ApkIntegrity.check(File(tmp.root, "missing.apk"), 5000, digest)!!.contains("bulunamadı"))
    }

    // ------------------------------------------------------------------ release notes

    @Test
    fun releaseNotesMarkdownBecomesReadablePlainText() {
        val md = """
            ## iKey AI 2.8.0

            **Kaydırarak yazma: yeni çözücü**
            - Parmağın çizdiği yol artık her kelimenin ideal yoluyla şekil ve konum olarak karşılaştırılıyor
              (SHARK2 yaklaşımı). Önceki sürüm yalnızca üzerinden geçilen harflere bakıyordu.
            - İz, Gboard gibi uca doğru incelip soluyor.

            **Öneriler**
            - Klavye yakınlığına göre yazım hatası düzeltme: `merhabs` → `merhaba`, `gelyor` → `geliyor`.
            - **Sonraki kelime tahmini:** kelime bitince öneri çıkar.

            Sözlük verisi: FrequencyWords (CC BY-SA 4.0).
        """.trimIndent()
        val expected = """
            iKey AI 2.8.0

            Kaydırarak yazma: yeni çözücü
            • Parmağın çizdiği yol artık her kelimenin ideal yoluyla şekil ve konum olarak karşılaştırılıyor (SHARK2 yaklaşımı). Önceki sürüm yalnızca üzerinden geçilen harflere bakıyordu.
            • İz, Gboard gibi uca doğru incelip soluyor.

            Öneriler
            • Klavye yakınlığına göre yazım hatası düzeltme: merhabs → merhaba, gelyor → geliyor.
            • Sonraki kelime tahmini: kelime bitince öneri çıkar.

            Sözlük verisi: FrequencyWords (CC BY-SA 4.0).
        """.trimIndent()
        assertEquals(expected, ReleaseNotes.toPlainText(md))
    }

    @Test
    fun releaseNotesHandleGeneratedNotesLinksAndLists() {
        val md = "## What's Changed\r\n* Fix by @user in https://github.com/o/r/pull/1\r\n\r\n" +
            "**Full Changelog**: https://github.com/o/r/compare/v1...v2"
        assertEquals(
            "What's Changed\n• Fix by @user in https://github.com/o/r/pull/1\n\nFull Changelog: https://github.com/o/r/compare/v1...v2",
            ReleaseNotes.toPlainText(md)
        )
        assertEquals(
            "Yenilikler\n• hızlı",
            ReleaseNotes.withoutVersionTitle(ReleaseNotes.toPlainText("## iKey AI 2.8.1\n\n**Yenilikler**\n- hızlı"), "v2.8.1")
        )
        assertEquals("• 2.8.1 düzeltmesi", ReleaseNotes.withoutVersionTitle("• 2.8.1 düzeltmesi", "v2.8.1"))
        assertEquals("Başka başlık\nmetin", ReleaseNotes.withoutVersionTitle("Başka başlık\nmetin", "v2.8.1"))
        assertEquals("Obtainium ile kurun", ReleaseNotes.toPlainText("[Obtainium](https://x.y/z) ile kurun"))
        assertEquals("ekran görüntüsü", ReleaseNotes.toPlainText("![ekran görüntüsü](https://x.y/a.png)"))
        assertEquals("• bir\n  • iki\n1. üç", ReleaseNotes.toPlainText("- bir\n  - iki\n1) üç"))
        assertEquals("• bitti", ReleaseNotes.toPlainText("- [x] bitti"))
        assertEquals("vurgu ve silik", ReleaseNotes.toPlainText("*vurgu* ve ~~silik~~"))
        assertEquals("snake_case_name ve 2 * 3 * 4", ReleaseNotes.toPlainText("snake_case_name ve 2 * 3 * 4"))
        assertEquals("a * b & c", ReleaseNotes.toPlainText("a \\* b &amp; c<br>"))
        assertEquals("alıntı", ReleaseNotes.toPlainText("> alıntı"))
        assertEquals("üst\n\nalt", ReleaseNotes.toPlainText("üst\n\n---\n\nalt"))
        assertEquals("kod:\n\nval x = **1**", ReleaseNotes.toPlainText("kod:\n```kotlin\nval x = **1**\n```"))
        assertEquals("", ReleaseNotes.toPlainText("  \n\n "))
    }

    @Test
    fun releaseNotesAreTruncatedAtAWordBoundary() {
        val text = ReleaseNotes.toPlainText("kelime ".repeat(100), maxChars = 50)
        assertTrue(text.endsWith("…"))
        assertTrue(text.length <= 51)
        assertFalse(text.contains("kelim…"))
    }

    // ------------------------------------------------------------------ resume / Range

    @Test
    fun startPlanUsesThePartialFileOnlyWhenItCanBeContinued() {
        assertEquals(StartPlan.Fresh, DownloadPlanner.planStart(0, 1000))
        assertEquals(StartPlan.Resume(400), DownloadPlanner.planStart(400, 1000))
        assertEquals(StartPlan.AlreadyComplete, DownloadPlanner.planStart(1000, 1000))
        assertEquals(StartPlan.Fresh, DownloadPlanner.planStart(1500, 1000))
        assertEquals(StartPlan.Fresh, DownloadPlanner.planStart(10, 0))
    }

    @Test
    fun parsesContentRange() {
        assertEquals(ContentRange(100, 999, 1000), DownloadPlanner.parseContentRange("bytes 100-999/1000"))
        assertEquals(ContentRange(100, 999, null), DownloadPlanner.parseContentRange("bytes 100-999/*"))
        assertEquals(ContentRange(null, null, 1000), DownloadPlanner.parseContentRange("bytes */1000"))
        assertNull(DownloadPlanner.parseContentRange("bytes 9-1/10"))
        assertNull(DownloadPlanner.parseContentRange("items 0-1/2"))
        assertNull(DownloadPlanner.parseContentRange(null))
    }

    @Test
    fun responsePlanForRangeRequests() {
        val size = 1000L
        assertEquals(ResponsePlan.WriteFromStart, DownloadPlanner.planResponse(200, 0, null, size))
        assertEquals(ResponsePlan.WriteFromStart, DownloadPlanner.planResponse(200, 400, null, size)) // Range ignored
        assertEquals(ResponsePlan.Append, DownloadPlanner.planResponse(206, 400, "bytes 400-999/1000", size))
        assertEquals(ResponsePlan.Append, DownloadPlanner.planResponse(206, 400, "bytes 400-999/*", size))
        assertEquals(ResponsePlan.WriteFromStart, DownloadPlanner.planResponse(206, 400, "bytes 0-999/1000", size))
        assertEquals(ResponsePlan.RestartFresh, DownloadPlanner.planResponse(206, 400, "bytes 500-999/1000", size))
        assertEquals(ResponsePlan.RestartFresh, DownloadPlanner.planResponse(206, 400, "bytes 400-1999/2000", size))
        assertEquals(ResponsePlan.RestartFresh, DownloadPlanner.planResponse(206, 400, null, size))
        assertEquals(ResponsePlan.RestartFresh, DownloadPlanner.planResponse(416, 400, "bytes */1000", size))
        assertTrue((DownloadPlanner.planResponse(404, 0, null, size) as ResponsePlan.Fail).message.contains("bulunamadı"))
        assertTrue((DownloadPlanner.planResponse(403, 0, null, size) as ResponsePlan.Fail).message.contains("GitHub"))
        assertTrue((DownloadPlanner.planResponse(503, 0, null, size) as ResponsePlan.Fail).message.contains("503"))
        assertTrue((DownloadPlanner.planResponse(418, 0, null, size) as ResponsePlan.Fail).message.contains("418"))
    }

    // ------------------------------------------------------------------ host policy

    @Test
    fun downloadHostPolicy() {
        listOf("github.com", "GITHUB.COM", "objects.githubusercontent.com", "release-assets.githubusercontent.com", "codeload.github.com")
            .forEach { assertTrue(it, DownloadPolicy.isAllowedHost(it)) }
        listOf("evilgithub.com", "github.com.evil.com", "githubusercontent.com.evil.io", "github.io", "githubusercontent.com", "")
            .forEach { assertFalse(it, DownloadPolicy.isAllowedHost(it)) }
        assertTrue(DownloadPolicy.isAllowedUrl("https://objects.githubusercontent.com/a?X-Amz-Signature=1".toHttpUrl()))
        assertFalse(DownloadPolicy.isAllowedUrl("http://github.com/a".toHttpUrl()))
        assertFalse(DownloadPolicy.isAllowedUrl("https://github.com:8443/a".toHttpUrl()))
        assertFalse(DownloadPolicy.isAllowedUrl("https://u:p@github.com/a".toHttpUrl()))
    }

    // ------------------------------------------------------------------ formatting / messages

    @Test
    fun turkishSizeAndProgressFormatting() {
        assertEquals("49,5 MB", UpdateFormat.megabytes(51_904_512))
        assertEquals("0,0 MB", UpdateFormat.megabytes(0))
        assertEquals(42, UpdateFormat.percent(21_810_380, 51_904_512))
        assertEquals(0, UpdateFormat.percent(5, 0))
        assertEquals(100, UpdateFormat.percent(200, 100))
        assertEquals("%42 · 20,8 / 49,5 MB", UpdateFormat.progress(21_810_380, 51_904_512))
    }

    @Test
    fun installStatusMessagesAreTurkish() {
        assertEquals("Kurulum iptal edildi.", InstallMessages.forStatus(PackageInstaller.STATUS_FAILURE_ABORTED))
        assertTrue(InstallMessages.forStatus(PackageInstaller.STATUS_FAILURE_CONFLICT).contains("imza"))
        assertTrue(InstallMessages.forStatus(PackageInstaller.STATUS_FAILURE_STORAGE).contains("depolama"))
        assertTrue(InstallMessages.forStatus(PackageInstaller.STATUS_FAILURE_INVALID).contains("bozuk"))
        assertTrue(InstallMessages.forStatus(99).contains("99"))
    }

    // ------------------------------------------------------------------ signatures / archive

    @Test
    fun signerMatching() {
        val a = SignerInfo(setOf("A"))
        assertTrue(ArchiveRules.signersMatch(a, SignerInfo(setOf("A"))))
        assertFalse(ArchiveRules.signersMatch(a, SignerInfo(setOf("B"))))
        // Key rotation: the new key's lineage contains the installed key.
        assertTrue(ArchiveRules.signersMatch(a, SignerInfo(setOf("B"), setOf("A", "B"))))
        assertFalse(ArchiveRules.signersMatch(SignerInfo(setOf("B"), setOf("A", "B")), a)) // no rollback
        assertTrue(ArchiveRules.signersMatch(SignerInfo(setOf("A", "B")), SignerInfo(setOf("B", "A"))))
        assertFalse(ArchiveRules.signersMatch(SignerInfo(setOf("A", "B")), a))
        assertFalse(ArchiveRules.signersMatch(SignerInfo(emptySet()), SignerInfo(emptySet())))
    }

    @Test
    fun archiveEvaluation() {
        val signer = SignerInfo(setOf("cert"))
        val installed = InstalledFacts("com.ikeyai.keyboard", 14, signer, sdkInt = 30)
        val good = ArchiveFacts("com.ikeyai.keyboard", 15, 26, signer)
        val hint = "Kendi derlediğiniz sürüm."
        assertNull(ArchiveRules.evaluate(good, installed, hint))
        assertTrue(ArchiveRules.evaluate(null, installed, hint)!!.contains("geçerli bir Android paketi değil"))
        assertTrue(ArchiveRules.evaluate(good.copy(packageName = "com.evil"), installed, hint)!!.contains("ait değil"))
        assertTrue(ArchiveRules.evaluate(good.copy(versionCode = 14), installed, hint)!!.contains("yeni değil"))
        assertTrue(ArchiveRules.evaluate(good.copy(versionCode = 3), installed, hint)!!.contains("yeni değil"))
        assertTrue(ArchiveRules.evaluate(good.copy(minSdk = 34), installed, hint)!!.contains("API 34"))
        val wrongKey = ArchiveRules.evaluate(good.copy(signers = SignerInfo(setOf("debug"))), installed, hint)!!
        assertTrue(wrongKey.contains("farklı bir anahtarla"))
        assertTrue(wrongKey.endsWith(hint))
    }

    // ------------------------------------------------------------------ files

    private fun info(tag: String = "v2.9.0", sha: String? = "0123456789abcdef".repeat(4), size: Long = 100) = UpdateInfo(
        tag = tag, name = tag, htmlUrl = "https://github.com/o/r/releases", notes = "",
        apkUrl = "https://github.com/o/r/releases/download/$tag/a.apk", apkName = "a.apk", apkSize = size, apkSha256 = sha
    )

    @Test
    fun fileNamesAreSafeAndAssetSpecific() {
        assertEquals("iKeyAI-v2.9.0-0123456789ab", UpdateFiles.baseName(info()))
        assertEquals("iKeyAI-v2.9.0-100", UpdateFiles.baseName(info(sha = null)))
        val weird = UpdateFiles.baseName(info(tag = "v1/../../x y"))
        assertFalse(weird.contains('/'))
        assertFalse(weird.contains(' '))
    }

    @Test
    fun staleFilesAreDeletedAndPartialFilesPromotedAtomically() {
        val files = UpdateFiles(tmp.newFolder("updates"))
        val current = info()
        val old = info(tag = "v2.8.5")
        File(files.dir, UpdateFiles.baseName(old) + ".apk").writeText("old")
        File(files.dir, "garbage.tmp").writeText("x")
        files.partFile(current).writeBytes(ByteArray(40))
        assertEquals(40L, files.partialBytes(current))

        files.deleteAllExcept(current)
        assertEquals(listOf(files.partFile(current).name), files.dir.list()!!.toList())

        val apk = files.promote(current)
        assertTrue(apk.isFile)
        assertFalse(files.partFile(current).exists())
        assertEquals(0L, files.partialBytes(current))
        assertEquals(40L, apk.length())

        files.deleteAllExcept(null)
        assertEquals(0, files.dir.list()!!.size)
    }
}
