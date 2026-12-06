package com.ikeyai.keyboard.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.SystemClock
import android.util.Log
import com.ikeyai.keyboard.BuildConfig
import com.ikeyai.keyboard.data.AppUpdater
import com.ikeyai.keyboard.data.KeyboardPreferences
import com.ikeyai.keyboard.data.UpdateInfo
import com.ikeyai.keyboard.net.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

/**
 * What the update card shows. Busy states (downloading, verifying, installing) ignore new checks.
 *
 * Available -> Downloading -> Verifying -> [WaitingPermission] -> Installing -> (app replaced)
 * Any step can end in Failed (retry / release page); Available and Failed can be Dismissed.
 */
sealed interface UpdateState {
    val info: UpdateInfo? get() = null
    val isBusy: Boolean get() = this is Downloading || this is Verifying || this is Installing

    data object Idle : UpdateState
    data class Dismissed(override val info: UpdateInfo) : UpdateState
    data class Available(override val info: UpdateInfo, val downloadedBytes: Long = 0L) : UpdateState
    data class Downloading(override val info: UpdateInfo, val downloadedBytes: Long, val totalBytes: Long) : UpdateState
    data class Verifying(override val info: UpdateInfo) : UpdateState
    data class WaitingPermission(override val info: UpdateInfo) : UpdateState
    data class Installing(override val info: UpdateInfo, val needsConfirmation: Boolean) : UpdateState
    data class Failed(override val info: UpdateInfo, val message: String) : UpdateState
}

/** One-shot requests that need an Activity (collected while the settings screen is started). */
sealed interface UpdateEvent {
    data class Message(val text: String) : UpdateEvent
    data class OpenUrl(val url: String) : UpdateEvent
    data object ShowCard : UpdateEvent
    data object OpenInstallPermissionSettings : UpdateEvent
    data class LaunchInstaller(val intent: Intent) : UpdateEvent
}

/**
 * App-scoped (process singleton) so a download survives rotation and the settings screen being
 * recreated; installer results arrive here from [InstallResultReceiver]. The latest found release
 * is persisted, so the card and "install after permission" also survive a process restart
 * (Android 11+ restarts the app when "install unknown apps" is granted).
 */
class UpdateManager private constructor(context: Context) {

    private val app = context.applicationContext
    private val prefs = KeyboardPreferences(app)
    private val updater = AppUpdater()
    private val files = UpdateFiles(File(app.cacheDir, "updates"))
    private val downloader = ApkDownloader(Http.client)
    private val verifier = ApkVerifier(app)
    private val installer = ApkInstaller(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val _events = Channel<UpdateEvent>(Channel.BUFFERED)
    val events: Flow<UpdateEvent> = _events.receiveAsFlow()

    private var flowJob: Job? = null
    private var checkJob: Job? = null

    @Volatile
    private var cancelRequested = false
    private var sessionId = -1
    private var confirmIntent: Intent? = null
    private var confirmIsLegacy = false

    val isEnabled: Boolean get() = updater.isEnabled

    init {
        restore()
    }

    // ------------------------------------------------------------------ checks

    /** App opened / resumed: checks at most every [AUTO_CHECK_INTERVAL_MS] when the user enabled it. */
    fun autoCheckIfDue() {
        if (!isEnabled || !prefs.updateCheckEnabled) return
        val elapsed = System.currentTimeMillis() - prefs.lastUpdateCheck
        if (elapsed in 0 until AUTO_CHECK_INTERVAL_MS) return
        check(manual = false)
    }

    /** Manual checks report "up to date" and errors as [UpdateEvent.Message]. */
    fun check(manual: Boolean) {
        if (!isEnabled || checkJob?.isActive == true) return
        checkJob = scope.launch {
            try {
                val info = updater.checkLatest()
                prefs.lastUpdateCheck = System.currentTimeMillis()
                if (info != null) {
                    onReleaseFound(info)
                    if (manual) _events.trySend(UpdateEvent.ShowCard)
                } else {
                    onUpToDate()
                    if (manual) message("En güncel sürümü kullanıyorsunuz (${BuildConfig.VERSION_NAME}).")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (manual) message(e.message ?: "Güncelleme denetlenemedi.")
            }
        }
    }

    private fun onReleaseFound(info: UpdateInfo) {
        val current = _state.value
        if (current.isBusy) return
        val previous = current.info
        prefs.pendingUpdateJson = AppUpdater.toJson(info)
        prefs.dismissedUpdateTag = null // "Sonra" lasts until the next check
        val sameAsset = previous != null && previous.tag == info.tag &&
            previous.apkSize == info.apkSize && previous.apkSha256 == info.apkSha256
        if (!sameAsset) {
            prefs.installAfterPermissionTag = null
            scope.launch(Dispatchers.IO) { files.deleteAllExcept(info) }
        }
        _state.value = when {
            sameAsset && (current is UpdateState.WaitingPermission || current is UpdateState.Failed) -> current
            else -> UpdateState.Available(info, files.partialBytes(info))
        }
    }

    private fun onUpToDate() {
        if (_state.value.isBusy) return
        clearPending()
        _state.value = UpdateState.Idle
        scope.launch(Dispatchers.IO) { files.deleteAllExcept(null) }
    }

    // ------------------------------------------------------------------ user actions

    /** "Güncelle" / "Tekrar dene": download (or reuse a verified APK), verify, install. */
    fun startUpdate() {
        val s = _state.value
        val info = s.info ?: return
        if (s.isBusy) return
        if (!info.canInstallInApp) {
            _events.trySend(UpdateEvent.OpenUrl(info.htmlUrl))
            return
        }
        prefs.dismissedUpdateTag = null
        launchFlow(info)
    }

    /** "İptal" while downloading, "Vazgeç" while waiting for permission / confirmation. */
    fun cancel() {
        when (val s = _state.value) {
            is UpdateState.Downloading, is UpdateState.Verifying -> {
                cancelRequested = true
                downloader.cancel()
                flowJob?.cancel()
            }
            is UpdateState.WaitingPermission -> {
                prefs.installAfterPermissionTag = null
                _state.value = UpdateState.Available(s.info, files.partialBytes(s.info))
            }
            is UpdateState.Installing -> if (s.needsConfirmation) {
                installer.abandon(sessionId)
                sessionId = -1
                confirmIntent = null
                _state.value = UpdateState.Available(s.info, files.partialBytes(s.info))
            }
            else -> Unit
        }
    }

    /** "Sonra": hides the card for this version until the next check. */
    fun dismiss() {
        val s = _state.value
        if (s !is UpdateState.Available && s !is UpdateState.Failed) return
        val info = s.info ?: return
        prefs.dismissedUpdateTag = info.tag
        _state.value = UpdateState.Dismissed(info)
    }

    fun requestInstallPermission() {
        if (_state.value is UpdateState.WaitingPermission) _events.trySend(UpdateEvent.OpenInstallPermissionSettings)
    }

    /** "Kurulumu onayla": shows Android's confirmation again, or starts a new session if the old one is gone. */
    fun confirmInstall() {
        val s = _state.value as? UpdateState.Installing ?: return
        val intent = confirmIntent
        if (intent != null && (confirmIsLegacy || installer.sessionExists(sessionId))) {
            _events.trySend(UpdateEvent.LaunchInstaller(intent))
            return
        }
        installer.abandon(sessionId)
        sessionId = -1
        confirmIntent = null
        launchFlow(s.info)
    }

    /** Settings screen resumed: continue automatically once "install unknown apps" was granted. */
    fun onHostResumed() {
        val s = _state.value
        if (s is UpdateState.WaitingPermission && app.packageManager.canRequestPackageInstalls()) launchFlow(s.info)
    }

    fun onInstallerLaunchFailed() {
        val s = _state.value as? UpdateState.Installing ?: return
        installer.abandon(sessionId)
        sessionId = -1
        confirmIntent = null
        _state.value = UpdateState.Failed(s.info, "Android kurulum ekranı açılamadı. Sürüm sayfasından indirip kurabilirsiniz.")
    }

    /** From [InstallResultReceiver]. */
    fun onInstallStatus(status: Int, id: Int, confirm: Intent?) {
        if (status == PackageInstaller.STATUS_SUCCESS) {
            // The old process is normally replaced before this arrives; the new one tidies up in restore().
            sessionId = -1
            confirmIntent = null
            if (_state.value is UpdateState.Installing) _state.value = UpdateState.Idle
            return
        }
        val s = _state.value as? UpdateState.Installing ?: return
        if (id >= 0 && sessionId >= 0 && id != sessionId) return // stale session
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            if (confirm == null) {
                _state.value = UpdateState.Failed(s.info, "Android kurulum onayı açılamadı.")
                return
            }
            sessionId = id
            confirmIntent = confirm
            confirmIsLegacy = false
            _state.value = UpdateState.Installing(s.info, needsConfirmation = true)
            _events.trySend(UpdateEvent.LaunchInstaller(confirm))
            return
        }
        sessionId = -1
        confirmIntent = null
        _state.value = UpdateState.Failed(s.info, InstallMessages.forStatus(status))
    }

    // ------------------------------------------------------------------ flow

    private fun launchFlow(info: UpdateInfo) {
        flowJob?.cancel()
        cancelRequested = false
        flowJob = scope.launch { runFlow(info) }
    }

    private suspend fun runFlow(info: UpdateInfo) {
        val myJob = coroutineContext.job
        try {
            val apk = obtainVerifiedApk(info)
            install(info, apk)
        } catch (e: CancellationException) {
            if (flowJob === myJob) _state.value = UpdateState.Available(info, files.partialBytes(info))
            throw e
        } catch (e: Exception) {
            if (flowJob !== myJob) return
            _state.value = if (cancelRequested) {
                UpdateState.Available(info, files.partialBytes(info))
            } else {
                UpdateState.Failed(info, userMessage(e))
            }
        }
    }

    /** Reuses a verified APK of this version, otherwise downloads (resuming) and verifies. */
    private suspend fun obtainVerifiedApk(info: UpdateInfo): File {
        val apk = files.apkFile(info)
        if (withContext(Dispatchers.IO) { apk.isFile }) {
            _state.value = UpdateState.Verifying(info)
            val problem = withContext(Dispatchers.IO) {
                ApkIntegrity.check(apk, info.apkSize, info.apkSha256) ?: verifier.check(apk)
            }
            if (problem == null) return apk
            withContext(Dispatchers.IO) { apk.delete() }
        }

        val url = info.apkUrl?.toHttpUrlOrNull()
            ?: throw UpdateException("Güncelleme dosyasının adresi geçersiz.")
        val part = files.partFile(info)
        withContext(Dispatchers.IO) {
            files.dir.mkdirs()
            files.deleteAllExcept(info) // stale APKs of other versions
            val needed = info.apkSize - files.partialBytes(info) + FREE_SPACE_MARGIN
            val usable = files.dir.usableSpace
            if (usable in 1 until needed) {
                throw UpdateException("Yeterli boş alan yok; yaklaşık ${UpdateFormat.megabytes(needed)} gerekiyor.")
            }
        }

        var resumed = files.partialBytes(info) > 0
        while (true) {
            download(info, url, part)
            _state.value = UpdateState.Verifying(info)
            val integrity = withContext(Dispatchers.IO) { ApkIntegrity.check(part, info.apkSize, info.apkSha256) }
            if (integrity == null) {
                val problem = withContext(Dispatchers.IO) {
                    files.promote(info)
                    verifier.check(apk)?.also { apk.delete() }
                }
                if (problem != null) throw UpdateException(problem)
                return apk
            }
            withContext(Dispatchers.IO) { part.delete() }
            if (!resumed) throw UpdateException(integrity)
            resumed = false // a resumed file may mix two uploads: one clean retry from byte 0
        }
    }

    private suspend fun download(info: UpdateInfo, url: HttpUrl, part: File) {
        _state.value = UpdateState.Downloading(info, files.partialBytes(info), info.apkSize)
        val job = coroutineContext.job
        var lastEmit = 0L
        withContext(Dispatchers.IO) {
            downloader.download(
                url = url,
                part = part,
                expectedSize = info.apkSize,
                isActive = { job.isActive && !cancelRequested },
                onProgress = { done, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (done == total || now - lastEmit >= PROGRESS_INTERVAL_MS) {
                        lastEmit = now
                        if (!cancelRequested) _state.value = UpdateState.Downloading(info, done, total)
                    }
                }
            )
        }
    }

    private suspend fun install(info: UpdateInfo, apk: File) {
        if (!app.packageManager.canRequestPackageInstalls()) {
            prefs.installAfterPermissionTag = info.tag
            _state.value = UpdateState.WaitingPermission(info)
            _events.trySend(UpdateEvent.OpenInstallPermissionSettings)
            return
        }
        prefs.installAfterPermissionTag = null
        confirmIntent = null
        _state.value = UpdateState.Installing(info, needsConfirmation = false)
        try {
            val id = withContext(Dispatchers.IO) { installer.commit(apk) }
            sessionId = id
            watchForStall(info, id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Some OEM builds refuse sessions: hand the file to the system installer UI instead.
            Log.w(TAG, "PackageInstaller session failed; using ACTION_VIEW", e)
            sessionId = -1
            val intent = installer.legacyInstallIntent(apk)
            confirmIntent = intent
            confirmIsLegacy = true
            _state.value = UpdateState.Installing(info, needsConfirmation = true)
            _events.trySend(UpdateEvent.LaunchInstaller(intent))
        }
    }

    /** No status after a while (OEM quirk): offer "Kurulumu onayla" / "Vazgeç" instead of spinning forever. */
    private fun watchForStall(info: UpdateInfo, id: Int) {
        scope.launch {
            delay(STALL_TIMEOUT_MS)
            val s = _state.value
            if (s is UpdateState.Installing && !s.needsConfirmation && s.info.tag == info.tag && sessionId == id) {
                _state.value = UpdateState.Installing(info, needsConfirmation = true)
            }
        }
    }

    // ------------------------------------------------------------------ persistence

    private fun restore() {
        if (!isEnabled) return
        val info = AppUpdater.fromJson(prefs.pendingUpdateJson, BuildConfig.UPDATE_REPO)
        if (info == null || !AppUpdater.isNewerVersion(info.tag, BuildConfig.VERSION_NAME)) {
            if (info != null && AppUpdater.isSameVersion(info.tag, BuildConfig.VERSION_NAME)) {
                message("iKey AI ${BuildConfig.VERSION_NAME} sürümüne güncellendi.")
            }
            clearPending()
            scope.launch(Dispatchers.IO) { files.deleteAllExcept(null) }
            return
        }
        scope.launch(Dispatchers.IO) { files.deleteAllExcept(info) }
        _state.value = when {
            // Only with the verified APK still cached (never true after a backup restore on another device).
            prefs.installAfterPermissionTag == info.tag && files.apkFile(info).isFile -> UpdateState.WaitingPermission(info)
            prefs.dismissedUpdateTag == info.tag -> UpdateState.Dismissed(info)
            else -> UpdateState.Available(info, files.partialBytes(info))
        }
    }

    private fun clearPending() {
        prefs.pendingUpdateJson = null
        prefs.dismissedUpdateTag = null
        prefs.installAfterPermissionTag = null
    }

    private fun message(text: String) {
        _events.trySend(UpdateEvent.Message(text))
    }

    private fun userMessage(e: Throwable): String = when (e) {
        is UpdateException -> e.message ?: GENERIC_ERROR
        is IOException -> "İndirme yarıda kaldı; bağlantınızı kontrol edip «Tekrar dene»ye dokunun. Kaldığı yerden devam eder."
        else -> {
            Log.w(TAG, "update failed", e)
            GENERIC_ERROR
        }
    }

    companion object {
        /** Automatic check interval (only when the user enabled "Yeni sürümleri denetle"). */
        const val AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val PROGRESS_INTERVAL_MS = 150L
        private const val STALL_TIMEOUT_MS = 20_000L
        private const val FREE_SPACE_MARGIN = 8L * 1024L * 1024L
        private const val GENERIC_ERROR = "Güncelleme tamamlanamadı; tekrar deneyin."
        private const val TAG = "iKeyUpdate"

        @Volatile
        private var instance: UpdateManager? = null

        fun get(context: Context): UpdateManager =
            instance ?: synchronized(this) {
                instance ?: UpdateManager(context.applicationContext).also { instance = it }
            }
    }
}
