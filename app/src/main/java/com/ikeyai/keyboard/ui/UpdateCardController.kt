package com.ikeyai.keyboard.ui

import android.view.View
import com.google.android.material.color.MaterialColors
import com.ikeyai.keyboard.BuildConfig
import com.ikeyai.keyboard.R
import com.ikeyai.keyboard.databinding.ActivityMainBinding
import com.ikeyai.keyboard.update.UpdateFormat
import com.ikeyai.keyboard.update.UpdateManager
import com.ikeyai.keyboard.update.UpdateState

/**
 * Renders [UpdateState] into the update card of the settings screen and forwards its buttons to
 * [UpdateManager]. Stateless apart from the notes' expanded flag, so it is rotation-safe: the new
 * activity simply renders the manager's current state again.
 */
class UpdateCardController(
    private val binding: ActivityMainBinding,
    private val manager: UpdateManager,
    private val openUrl: (String) -> Unit
) {

    private enum class Secondary { NONE, LATER, CANCEL, BACK }
    private enum class Progress { NONE, DETERMINATE, INDETERMINATE }

    private var notesExpanded = false
    private var notesShown: String? = null

    fun bind() {
        binding.btnUpdatePrimary.setOnClickListener { onPrimary() }
        binding.btnCancelUpdate.setOnClickListener { manager.cancel() }
        binding.btnDismissUpdate.setOnClickListener { manager.dismiss() }
        binding.btnOpenRelease.setOnClickListener { manager.state.value.info?.let { openUrl(it.htmlUrl) } }
        binding.tvUpdateNotes.setOnClickListener {
            notesExpanded = !notesExpanded
            applyNotesExpansion()
        }
    }

    private fun onPrimary() {
        when (val s = manager.state.value) {
            is UpdateState.Available, is UpdateState.Failed -> manager.startUpdate()
            is UpdateState.WaitingPermission -> manager.requestInstallPermission()
            is UpdateState.Installing -> if (s.needsConfirmation) manager.confirmInstall()
            else -> Unit
        }
    }

    fun render(state: UpdateState) {
        val info = state.info
        if (info == null || state is UpdateState.Dismissed || !manager.isEnabled) {
            binding.cardUpdate.visibility = View.GONE
            return
        }
        binding.cardUpdate.visibility = View.VISIBLE
        binding.tvUpdateTitle.text = "Yeni sürüm: iKey AI ${info.version}"
        binding.tvUpdateVersions.text = buildString {
            append("Yüklü: ").append(BuildConfig.VERSION_NAME).append(" → Yeni: ").append(info.version)
            if (info.apkSize > 0) append(" · ").append(UpdateFormat.megabytes(info.apkSize))
        }
        if (notesShown != info.notes) {
            notesShown = info.notes
            notesExpanded = false
            binding.tvUpdateNotes.text = info.notes
            applyNotesExpansion()
        }
        binding.tvUpdateNotes.visibility = if (info.notes.isBlank()) View.GONE else View.VISIBLE

        when (state) {
            is UpdateState.Available -> {
                if (info.canInstallInApp) {
                    show(
                        progress = Progress.NONE,
                        status = if (state.downloadedBytes > 0) {
                            "${UpdateFormat.megabytes(state.downloadedBytes)} indirilmişti; kaldığı yerden devam eder."
                        } else {
                            null
                        },
                        primary = "Güncelle",
                        primaryIcon = R.drawable.ic_set_download,
                        secondary = Secondary.LATER,
                        releaseLink = true
                    )
                } else {
                    show(
                        progress = Progress.NONE,
                        status = "Bu sürümde uygulama içinden kurulabilecek bir APK yok; sürüm sayfasından indirebilirsiniz.",
                        primary = "Sürüm sayfasını aç",
                        primaryIcon = R.drawable.ic_set_open,
                        secondary = Secondary.LATER,
                        releaseLink = false
                    )
                }
            }
            is UpdateState.Downloading -> show(
                progress = Progress.DETERMINATE,
                percent = UpdateFormat.percent(state.downloadedBytes, state.totalBytes),
                status = "İndiriliyor… " + UpdateFormat.progress(state.downloadedBytes, state.totalBytes),
                liveStatus = false,
                secondary = Secondary.CANCEL
            )
            is UpdateState.Verifying -> show(
                progress = Progress.INDETERMINATE,
                status = "İndirilen dosya doğrulanıyor…"
            )
            is UpdateState.WaitingPermission -> show(
                progress = Progress.NONE,
                status = "Kurulum için iKey AI’a «Bilinmeyen uygulamaları yükle» izni verin; " +
                    "izin verip döndüğünüzde güncelleme kendiliğinden sürer.",
                primary = "İzin ver",
                primaryIcon = R.drawable.ic_set_open,
                secondary = Secondary.BACK
            )
            is UpdateState.Installing -> if (state.needsConfirmation) {
                show(
                    progress = Progress.NONE,
                    status = "Android kurulum onayı bekleniyor. Açılan pencerede «Güncelle»ye dokunun.",
                    primary = "Kurulumu onayla",
                    primaryIcon = R.drawable.ic_set_check,
                    secondary = Secondary.BACK
                )
            } else {
                show(
                    progress = Progress.INDETERMINATE,
                    status = "Kuruluyor… Bitince uygulama kapanır; iKey AI’ı yeniden açın."
                )
            }
            is UpdateState.Failed -> show(
                progress = Progress.NONE,
                status = state.message,
                error = true,
                primary = "Tekrar dene",
                primaryIcon = R.drawable.ic_set_refresh,
                secondary = Secondary.LATER,
                releaseLink = true
            )
            UpdateState.Idle, is UpdateState.Dismissed -> Unit
        }
    }

    private fun show(
        progress: Progress,
        status: String?,
        percent: Int = 0,
        error: Boolean = false,
        liveStatus: Boolean = true,
        primary: String? = null,
        primaryIcon: Int? = null,
        secondary: Secondary = Secondary.NONE,
        releaseLink: Boolean = true
    ) {
        val bar = binding.progressUpdate
        when (progress) {
            Progress.NONE -> bar.visibility = View.GONE
            Progress.DETERMINATE -> {
                if (bar.isIndeterminate) {
                    bar.visibility = View.INVISIBLE
                    bar.isIndeterminate = false
                }
                bar.setProgressCompat(percent, bar.visibility == View.VISIBLE)
                bar.visibility = View.VISIBLE
            }
            Progress.INDETERMINATE -> {
                if (!bar.isIndeterminate) {
                    bar.visibility = View.INVISIBLE
                    bar.isIndeterminate = true
                }
                bar.visibility = View.VISIBLE
            }
        }

        val tv = binding.tvUpdateStatus
        tv.visibility = if (status.isNullOrBlank()) View.GONE else View.VISIBLE
        if (tv.text?.toString() != status) tv.text = status
        tv.setTextColor(
            MaterialColors.getColor(
                tv,
                if (error) androidx.appcompat.R.attr.colorError
                else com.google.android.material.R.attr.colorOnSecondaryContainer
            )
        )
        // Progress ticks would flood TalkBack; announce the other states.
        tv.accessibilityLiveRegion =
            if (liveStatus) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE

        binding.btnUpdatePrimary.visibility = if (primary == null) View.GONE else View.VISIBLE
        if (primary != null) {
            binding.btnUpdatePrimary.text = primary
            if (primaryIcon != null) binding.btnUpdatePrimary.setIconResource(primaryIcon) else binding.btnUpdatePrimary.icon = null
        }
        binding.btnDismissUpdate.visibility = if (secondary == Secondary.LATER) View.VISIBLE else View.GONE
        binding.btnCancelUpdate.visibility =
            if (secondary == Secondary.CANCEL || secondary == Secondary.BACK) View.VISIBLE else View.GONE
        binding.btnCancelUpdate.text = if (secondary == Secondary.BACK) "Vazgeç" else "İptal"
        binding.btnOpenRelease.visibility = if (releaseLink) View.VISIBLE else View.GONE
    }

    private fun applyNotesExpansion() {
        binding.tvUpdateNotes.maxLines = if (notesExpanded) Int.MAX_VALUE else COLLAPSED_NOTE_LINES
    }

    private companion object {
        const val COLLAPSED_NOTE_LINES = 8
    }
}
