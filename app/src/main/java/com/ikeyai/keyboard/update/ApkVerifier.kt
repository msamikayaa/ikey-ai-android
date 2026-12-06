package com.ikeyai.keyboard.update

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.ikeyai.keyboard.R
import java.io.File

/**
 * Reads the downloaded archive with [PackageManager.getPackageArchiveInfo] and compares package
 * name, versionCode, minSdk and signing certificates with the installed app ([ArchiveRules]).
 * Android rejects a mismatching signature anyway; this turns it into a clear Turkish message
 * before the installer is involved.
 */
class ApkVerifier(private val context: Context) {

    /** Null when [apk] may be installed as an update of this app, otherwise a Turkish reason. */
    fun check(apk: File): String? {
        val pm = context.packageManager
        val installed = try {
            installedFacts(pm)
        } catch (e: Exception) {
            return "Yüklü uygulamanın imzası okunamadı; güncelleme kurulmadı."
        }
        val archive = try {
            archiveFacts(pm, apk)
        } catch (e: Exception) {
            null
        }
        return ArchiveRules.evaluate(archive, installed, context.getString(R.string.set_update_self_build_note))
    }

    private fun installedFacts(pm: PackageManager): InstalledFacts {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(signatureFlags().toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, signatureFlags())
        }
        return InstalledFacts(
            packageName = info.packageName,
            versionCode = PackageInfoCompat.getLongVersionCode(info),
            signers = signers(info),
            sdkInt = Build.VERSION.SDK_INT
        )
    }

    private fun archiveFacts(pm: PackageManager, apk: File): ArchiveFacts? {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.PackageInfoFlags.of(signatureFlags().toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apk.absolutePath, signatureFlags())
        } ?: return null
        return ArchiveFacts(
            packageName = info.packageName.orEmpty(),
            versionCode = PackageInfoCompat.getLongVersionCode(info),
            minSdk = info.applicationInfo?.minSdkVersion ?: 0,
            signers = signers(info)
        )
    }

    /**
     * Android 9 only collects an archive's certificates when GET_SIGNATURES is set (fixed in 10),
     * so both flags are requested there; GET_SIGNING_CERTIFICATES adds the rotation lineage.
     */
    @SuppressLint("PackageManagerGetSignatures") // compared against our own installed signer only
    @Suppress("DEPRECATION")
    private fun signatureFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }

    private fun signers(info: PackageInfo): SignerInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signing = info.signingInfo
            if (signing != null) {
                val current = digests(signing.apkContentsSigners)
                val history = if (signing.hasMultipleSigners()) current else current + digests(signing.signingCertificateHistory)
                if (current.isNotEmpty()) return SignerInfo(current, history)
            }
        }
        @Suppress("DEPRECATION")
        val legacy = digests(info.signatures)
        return SignerInfo(legacy, legacy)
    }

    private fun digests(signatures: Array<Signature>?): Set<String> =
        signatures.orEmpty().map { Sha256.of(it.toByteArray()) }.toSet()
}
