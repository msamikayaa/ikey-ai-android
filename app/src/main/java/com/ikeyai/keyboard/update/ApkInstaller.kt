package com.ikeyai.keyboard.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File

/**
 * Hands a verified APK to Android.
 *
 * Primary path (API 26+): a [PackageInstaller] session. The result (including the
 * STATUS_PENDING_USER_ACTION confirmation intent) arrives in [InstallResultReceiver]. On Android 12+
 * `setRequireUserAction(USER_ACTION_NOT_REQUIRED)` lets a self-update skip the extra
 * confirmation when the system allows it (it falls back to asking otherwise).
 *
 * Fallback ([legacyInstallIntent]): ACTION_VIEW with a FileProvider URI, for OEM builds where the
 * session cannot be created or written.
 */
class ApkInstaller(private val context: Context) {

    private val installer: PackageInstaller get() = context.packageManager.packageInstaller

    /** Streams [apk] into a new session and commits it. Returns the session id. */
    fun commit(apk: File): Int {
        abandonOwnSessions()
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 256 * 1024) }
                    session.fsync(out)
                }
                session.commit(statusReceiver(sessionId).intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            throw e
        }
        return sessionId
    }

    fun sessionExists(sessionId: Int): Boolean =
        sessionId >= 0 && runCatching { installer.getSessionInfo(sessionId) != null }.getOrDefault(false)

    fun abandon(sessionId: Int) {
        if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
    }

    /** Leftovers from a killed process would otherwise hold staged copies of the APK. */
    private fun abandonOwnSessions() {
        runCatching { installer.mySessions }.getOrNull()?.forEach { runCatching { installer.abandonSession(it.sessionId) } }
    }

    /** Explicit broadcast to our non-exported receiver; must be mutable so the system can add the status extras. */
    private fun statusReceiver(sessionId: Int): PendingIntent {
        val intent = Intent(context, InstallResultReceiver::class.java)
            .setAction(InstallResultReceiver.ACTION_INSTALL_STATUS)
            .setPackage(context.packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        return PendingIntent.getBroadcast(context, sessionId, intent, flags)
    }

    /** System installer UI for [apk] (fallback when the session API fails). */
    fun legacyInstallIntent(apk: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
