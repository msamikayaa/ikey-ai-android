package com.ikeyai.keyboard.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.content.IntentCompat

/**
 * PackageInstaller session results (not exported: only our own PendingIntent reaches it).
 * After a successful self-update this may run in the *new* version's process.
 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_STATUS) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
        if (status != PackageInstaller.STATUS_SUCCESS && status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Log.w(TAG, "install status=$status: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
        }
        UpdateManager.get(context).onInstallStatus(status, sessionId, confirm)
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.ikeyai.keyboard.action.INSTALL_STATUS"
        private const val TAG = "iKeyUpdate"
    }
}
