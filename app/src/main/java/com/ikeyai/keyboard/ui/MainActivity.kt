package com.ikeyai.keyboard.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Filter
import android.widget.GridLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.ikeyai.keyboard.BuildConfig
import com.ikeyai.keyboard.R
import com.ikeyai.keyboard.ai.AiProviderType
import com.ikeyai.keyboard.ai.AiRouter
import com.ikeyai.keyboard.ai.ApiKeyKind
import com.ikeyai.keyboard.ai.ApiKeyTools
import com.ikeyai.keyboard.ai.KeyTestResult
import com.ikeyai.keyboard.data.KeyboardHeightMode
import com.ikeyai.keyboard.data.KeyboardPreferences
import com.ikeyai.keyboard.data.OnlineStickerResult
import com.ikeyai.keyboard.data.OnlineStickerSearcher
import com.ikeyai.keyboard.data.StickerItem
import com.ikeyai.keyboard.data.StickerManager
import com.ikeyai.keyboard.data.ThemeMode
import com.ikeyai.keyboard.databinding.ActivityMainBinding
import com.ikeyai.keyboard.ime.KeyboardLanguage
import com.ikeyai.keyboard.ime.TurkishLayout
import com.ikeyai.keyboard.update.UpdateEvent
import com.ikeyai.keyboard.update.UpdateManager
import com.ikeyai.keyboard.update.UpdateState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Settings screen: setup steps, "get a free API key yourself" onboarding for Gemini / Groq /
 * GIPHY, offline package, appearance, typing, privacy, snippets and stickers.
 *
 * The keyboard service can deep-link here with [EXTRA_OPEN_SECTION] (+ [EXTRA_PROVIDER]).
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_SECTION = "open"
        const val SECTION_AI_KEYS = "ai_keys"
        const val SECTION_MIC_PERMISSION = "mic_permission"
        /** Value = [AiProviderType.id] ("gemini" / "groq" / "offline"); "giphy" is accepted too. */
        const val EXTRA_PROVIDER = "provider"
        const val PROVIDER_GIPHY = "giphy"


        private const val MENU_CHECK_UPDATE = 1
        private const val MENU_ABOUT = 2
    }

    private enum class NetKind { NONE, METERED, UNMETERED }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: KeyboardPreferences
    private lateinit var aiRouter: AiRouter
    private lateinit var stickerManager: StickerManager
    private lateinit var onlineStickerSearcher: OnlineStickerSearcher
    private lateinit var updateManager: UpdateManager
    private lateinit var updateCard: UpdateCardController

    /** True while values are pushed into widgets, so change listeners do not write back. */
    private var bindingUi = false
    private var loadedGeminiModel = ""
    private var loadedGroqModel = ""
    private var offlineDownloadJob: Job? = null
    private var stickerThumbJob: Job? = null

    private val stickerPickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri -> if (uri != null) importSticker(uri) }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshSetupState()
        when {
            granted -> snack("Mikrofon izni verildi. Klavyedeki mikrofon tuşunu kullanabilirsiniz.")
            !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO) ->
                Snackbar.make(binding.root, "Mikrofon izni kapalı. Uygulama ayarlarından açabilirsiniz.", Snackbar.LENGTH_LONG)
                    .setAction("Ayarlar") { openAppDetailsSettings() }
                    .show()
            else -> snack("Mikrofon izni verilmedi.")
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = KeyboardPreferences(this)
        aiRouter = AiRouter(this, prefs)
        stickerManager = StickerManager(this)
        onlineStickerSearcher = OnlineStickerSearcher(prefs)
        updateManager = UpdateManager.get(this)

        applyWindowInsets()
        setupToolbar()
        setupModelDropdowns()
        loadSettingsIntoUi()
        bindListeners()
        refreshSnippetsUi()
        refreshPromptsUi()
        refreshCustomStickersUi()
        refreshOfflinePackStatus()
        binding.tvFooterVersion.text = "iKey AI ${BuildConfig.VERSION_NAME} · açık kaynak"

        updateCard = UpdateCardController(binding, updateManager, ::openUrl).also { it.bind() }
        observeUpdates()
        if (savedInstanceState == null) handleOpenSection(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenSection(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshSetupState()
        // The keyboard may have auto-switched a retired model meanwhile: show the saved value
        // so onPause does not overwrite it with a stale one.
        reloadModelFields()
        updateProviderHint()
        // Back from "install unknown apps" settings: the update continues by itself.
        updateManager.onHostResumed()
        updateManager.autoCheckIfDue()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The input-method picker is a dialog: the activity is not paused, only loses focus.
        if (hasFocus && ::binding.isInitialized) refreshSetupState()
    }

    override fun onPause() {
        super.onPause()
        saveKeyFields()
        saveModelFieldsIfEdited()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::aiRouter.isInitialized) aiRouter.close()
    }

    // ------------------------------------------------------------------ window / toolbar

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = ime.bottom > bars.bottom
            binding.appBar.setPadding(bars.left, bars.top, bars.right, 0)
            // Shrinking the whole layout for the IME lets NestedScrollView keep the focused field visible.
            binding.root.setPadding(0, 0, 0, if (imeVisible) ime.bottom else 0)
            binding.scroll.setPadding(bars.left, 0, bars.right, if (imeVisible) 0 else bars.bottom)
            insets
        }
    }

    private fun setupToolbar() {
        val menu = binding.toolbar.menu
        if (updateManager.isEnabled) menu.add(Menu.NONE, MENU_CHECK_UPDATE, 0, "Güncellemeleri denetle")
        menu.add(Menu.NONE, MENU_ABOUT, 1, "Hakkında")
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_CHECK_UPDATE -> {
                    snack("Güncellemeler denetleniyor…")
                    updateManager.check(manual = true)
                    true
                }
                MENU_ABOUT -> {
                    showAbout()
                    true
                }
                else -> false
            }
        }
    }

    private fun showAbout() {
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("iKey AI")
            .setMessage(
                "Sürüm ${BuildConfig.VERSION_NAME}\n\n" +
                    "Açık kaynak Türkçe/İngilizce klavye. Yapay zekâ özellikleri kendi ücretsiz Gemini veya " +
                    "Groq anahtarınızla çalışır. Anahtarlar yalnızca bu cihazda saklanır ve yedeklenmez."
            )
            .setPositiveButton("Tamam", null)
        if (updateManager.isEnabled) {
            builder.setNeutralButton("Kaynak kod") { _, _ -> openUrl("https://github.com/${BuildConfig.UPDATE_REPO}") }
        }
        builder.show()
    }

    // ------------------------------------------------------------------ load values

    private fun setupModelDropdowns() {
        binding.etGeminiModel.setAdapter(NoFilterAdapter(this, KeyboardPreferences.GEMINI_MODEL_OPTIONS))
        binding.etGroqModel.setAdapter(NoFilterAdapter(this, KeyboardPreferences.GROQ_MODEL_OPTIONS))
    }

    private fun loadSettingsIntoUi() {
        bindingUi = true

        binding.toggleProvider.check(
            when (prefs.activeProvider) {
                AiProviderType.GEMINI -> R.id.btnProviderGemini
                AiProviderType.GROQ -> R.id.btnProviderGroq
                AiProviderType.OFFLINE -> R.id.btnProviderOffline
            }
        )

        binding.etGeminiKey.setText(prefs.geminiApiKey)
        binding.etGroqKey.setText(prefs.groqApiKey)
        binding.etGiphyKey.setText(prefs.giphyApiKey)
        ApiKeyKind.entries.forEach { updateKeyWarning(it) }
        reloadModelFields()

        binding.swAutoFallbackOffline.isChecked = prefs.autoFallbackOffline
        binding.swAutoFallbackCloud.isChecked = prefs.autoFallbackCloud
        binding.swAiContextSuggestions.isChecked = prefs.aiContextSuggestionsEnabled
        updateAiContextSummary()

        val dynamicSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        binding.rbThemeDynamic.isEnabled = dynamicSupported
        if (!dynamicSupported) binding.rbThemeDynamic.text = "Material You (Android 12 ve üzeri)"
        val themeId = when (prefs.themeMode) {
            ThemeMode.SYSTEM -> R.id.rbThemeSystem
            ThemeMode.LIGHT -> R.id.rbThemeLight
            ThemeMode.DARK -> R.id.rbThemeDark
            ThemeMode.DYNAMIC -> if (dynamicSupported) R.id.rbThemeDynamic else R.id.rbThemeSystem
            ThemeMode.IOS -> R.id.rbThemeIos
        }
        binding.rgTheme.check(themeId)

        binding.toggleHeight.check(
            when (prefs.heightMode) {
                KeyboardHeightMode.COMPACT -> R.id.btnHeightCompact
                KeyboardHeightMode.NORMAL -> R.id.btnHeightNormal
                KeyboardHeightMode.LARGE -> R.id.btnHeightLarge
            }
        )
        binding.toggleLanguage.check(
            if (prefs.activeLanguage == KeyboardLanguage.EN) R.id.btnLangEn else R.id.btnLangTr
        )
        binding.toggleTurkishLayout.check(
            if (prefs.turkishLayout == TurkishLayout.Q) R.id.btnLayoutQ else R.id.btnLayoutQwerty
        )
        binding.swNumberHints.isChecked = prefs.numberHintsEnabled
        binding.swAutoTurkishChars.isChecked = prefs.autoTurkishCharsEnabled
        binding.swAutoCorrect.isChecked = prefs.autoCorrectEnabled
        binding.swNextWord.isChecked = prefs.nextWordPredictionEnabled

        binding.swAutoCap.isChecked = prefs.autoCapEnabled
        binding.swDoubleSpace.isChecked = prefs.doubleSpacePeriodEnabled
        binding.swSuggestions.isChecked = prefs.suggestionsEnabled
        binding.swSwipeTyping.isChecked = prefs.swipeTypingEnabled
        binding.swKeyPopup.isChecked = prefs.keyPopupEnabled
        binding.swSound.isChecked = prefs.soundEnabled
        binding.swHaptic.isChecked = prefs.hapticEnabled
        binding.toggleHapticStrength.visibility = if (prefs.hapticEnabled) View.VISIBLE else View.GONE
        binding.toggleHapticStrength.check(
            when (prefs.hapticStrength) {
                1 -> R.id.btnHapticLight
                3 -> R.id.btnHapticStrong
                else -> R.id.btnHapticMedium
            }
        )

        binding.swClipboardHistory.isChecked = prefs.clipboardHistoryEnabled
        val updatesVisible = if (updateManager.isEnabled) View.VISIBLE else View.GONE
        binding.dividerUpdateCheck.visibility = updatesVisible
        binding.swUpdateCheck.visibility = updatesVisible
        binding.tvUpdateCheckSummary.visibility = updatesVisible
        binding.swUpdateCheck.isChecked = prefs.updateCheckEnabled

        bindingUi = false
        updateProviderHint()
    }

    private fun reloadModelFields() {
        loadedGeminiModel = prefs.geminiModel
        loadedGroqModel = prefs.groqModel
        if (binding.etGeminiModel.text?.toString() != loadedGeminiModel) binding.etGeminiModel.setText(loadedGeminiModel, false)
        if (binding.etGroqModel.text?.toString() != loadedGroqModel) binding.etGroqModel.setText(loadedGroqModel, false)
    }

    // ------------------------------------------------------------------ listeners

    private fun bindListeners() {
        // --- Setup
        binding.btnEnableKeyboard.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            } catch (e: ActivityNotFoundException) {
                snack("Klavye ayarları açılamadı. Ayarlar › Sistem › Klavye bölümüne gidin.")
            }
        }
        binding.btnSelectKeyboard.setOnClickListener {
            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
        }
        binding.btnMicPermission.setOnClickListener { requestMicPermission() }

        // --- Engine
        binding.toggleProvider.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || bindingUi) return@addOnButtonCheckedListener
            prefs.activeProvider = when (checkedId) {
                R.id.btnProviderGroq -> AiProviderType.GROQ
                R.id.btnProviderOffline -> AiProviderType.OFFLINE
                else -> AiProviderType.GEMINI
            }
            updateProviderHint()
        }

        // --- Keys (saved immediately so nothing is lost)
        bindKeyField(ApiKeyKind.GEMINI)
        bindKeyField(ApiKeyKind.GROQ)
        bindKeyField(ApiKeyKind.GIPHY)

        // --- Models
        binding.etGeminiModel.setOnItemClickListener { parent, _, position, _ ->
            val model = parent.getItemAtPosition(position)?.toString().orEmpty()
            if (model.isNotBlank()) {
                prefs.geminiModel = model
                loadedGeminiModel = prefs.geminiModel
                updateProviderHint()
            }
        }
        binding.etGroqModel.setOnItemClickListener { parent, _, position, _ ->
            val model = parent.getItemAtPosition(position)?.toString().orEmpty()
            if (model.isNotBlank()) {
                prefs.groqModel = model
                loadedGroqModel = prefs.groqModel
                updateProviderHint()
            }
        }
        val saveOnBlur = View.OnFocusChangeListener { _, hasFocus -> if (!hasFocus) saveModelFieldsIfEdited() }
        binding.etGeminiModel.onFocusChangeListener = saveOnBlur
        binding.etGroqModel.onFocusChangeListener = saveOnBlur
        binding.btnGeminiFetchModels.setOnClickListener { fetchModels(ApiKeyKind.GEMINI) }
        binding.btnGroqFetchModels.setOnClickListener { fetchModels(ApiKeyKind.GROQ) }

        setupHelpToggle(binding.rowGeminiHelp, binding.ivGeminiHelpChevron, binding.layoutGeminiSteps)
        setupHelpToggle(binding.rowGroqHelp, binding.ivGroqHelpChevron, binding.layoutGroqSteps)
        setupHelpToggle(binding.rowGiphyHelp, binding.ivGiphyHelpChevron, binding.layoutGiphySteps)

        // --- Offline
        binding.btnDownloadOfflinePack.setOnClickListener { onDownloadOfflineClicked() }
        binding.swAutoFallbackOffline.setOnCheckedChangeListener { _, isChecked ->
            if (!bindingUi) prefs.autoFallbackOffline = isChecked
        }
        binding.swAutoFallbackCloud.setOnCheckedChangeListener { _, isChecked ->
            if (!bindingUi) prefs.autoFallbackCloud = isChecked
        }

        // --- Cloud prediction (opt-in with disclosure)
        binding.swAiContextSuggestions.setOnCheckedChangeListener { _, isChecked ->
            if (bindingUi) return@setOnCheckedChangeListener
            if (isChecked && !prefs.aiContextSuggestionsEnabled) {
                setCheckedSilently(binding.swAiContextSuggestions, false)
                showAiPredictionDisclosure()
            } else if (!isChecked) {
                prefs.aiContextSuggestionsEnabled = false
                updateAiContextSummary()
            }
        }

        // --- Prompts
        binding.btnAddPrompt.setOnClickListener { addPromptFromField() }
        binding.etNewPrompt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                addPromptFromField()
                true
            } else {
                false
            }
        }

        // --- Appearance
        binding.rgTheme.setOnCheckedChangeListener { _, checkedId ->
            if (bindingUi) return@setOnCheckedChangeListener
            prefs.themeMode = when (checkedId) {
                R.id.rbThemeLight -> ThemeMode.LIGHT
                R.id.rbThemeDark -> ThemeMode.DARK
                R.id.rbThemeDynamic -> ThemeMode.DYNAMIC
                R.id.rbThemeIos -> ThemeMode.IOS
                else -> ThemeMode.SYSTEM
            }
        }
        binding.toggleHeight.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || bindingUi) return@addOnButtonCheckedListener
            prefs.heightMode = when (checkedId) {
                R.id.btnHeightCompact -> KeyboardHeightMode.COMPACT
                R.id.btnHeightLarge -> KeyboardHeightMode.LARGE
                else -> KeyboardHeightMode.NORMAL
            }
        }
        binding.toggleLanguage.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || bindingUi) return@addOnButtonCheckedListener
            prefs.activeLanguage = if (checkedId == R.id.btnLangEn) KeyboardLanguage.EN else KeyboardLanguage.TR
        }
        binding.swNumberHints.setOnCheckedChangeListener { _, isChecked ->
            if (!bindingUi) prefs.numberHintsEnabled = isChecked
        }
        binding.toggleTurkishLayout.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || bindingUi) return@addOnButtonCheckedListener
            prefs.turkishLayout = if (checkedId == R.id.btnLayoutQ) TurkishLayout.Q else TurkishLayout.QWERTY
        }
        binding.swAutoTurkishChars.setOnCheckedChangeListener { _, isChecked ->
            if (!bindingUi) prefs.autoTurkishCharsEnabled = isChecked
        }
        binding.swAutoCorrect.setOnCheckedChangeListener { _, isChecked ->
            if (!bindingUi) prefs.autoCorrectEnabled = isChecked
        }
        binding.swNextWord.setOnCheckedChangeListener { _, isChecked ->
            if (!bindingUi) prefs.nextWordPredictionEnabled = isChecked
        }

        // --- Typing
        binding.swAutoCap.setOnCheckedChangeListener { _, isChecked -> if (!bindingUi) prefs.autoCapEnabled = isChecked }
        binding.swDoubleSpace.setOnCheckedChangeListener { _, isChecked -> if (!bindingUi) prefs.doubleSpacePeriodEnabled = isChecked }
        binding.swSuggestions.setOnCheckedChangeListener { _, isChecked -> if (!bindingUi) prefs.suggestionsEnabled = isChecked }
        binding.swSwipeTyping.setOnCheckedChangeListener { _, isChecked -> if (!bindingUi) prefs.swipeTypingEnabled = isChecked }
        binding.swKeyPopup.setOnCheckedChangeListener { _, isChecked -> if (!bindingUi) prefs.keyPopupEnabled = isChecked }
        binding.swSound.setOnCheckedChangeListener { _, isChecked -> if (!bindingUi) prefs.soundEnabled = isChecked }
        binding.swHaptic.setOnCheckedChangeListener { _, isChecked ->
            if (bindingUi) return@setOnCheckedChangeListener
            prefs.hapticEnabled = isChecked
            binding.toggleHapticStrength.visibility = if (isChecked) View.VISIBLE else View.GONE
            if (isChecked) previewHaptic(prefs.hapticStrength)
        }
        binding.toggleHapticStrength.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || bindingUi) return@addOnButtonCheckedListener
            val strength = when (checkedId) {
                R.id.btnHapticLight -> 1
                R.id.btnHapticStrong -> 3
                else -> 2
            }
            prefs.hapticStrength = strength
            if (prefs.hapticEnabled) previewHaptic(strength)
        }

        // --- Privacy
        binding.swClipboardHistory.setOnCheckedChangeListener { _, isChecked ->
            if (bindingUi) return@setOnCheckedChangeListener
            prefs.clipboardHistoryEnabled = isChecked
            if (!isChecked) snack("Pano geçmişi kapatıldı. Eski kayıtları silmek için «Pano geçmişini temizle».")
        }
        binding.btnClearClipboard.setOnClickListener {
            confirm(
                title = "Pano geçmişi temizlensin mi?",
                message = "Sabitlenenler dahil tüm pano kayıtları silinir. Bu işlem geri alınamaz.",
                positive = "Temizle"
            ) {
                prefs.clearAllClipboard()
                snack("Pano geçmişi temizlendi.")
            }
        }
        binding.btnClearLearned.setOnClickListener {
            confirm(
                title = "Öğrenilen kelimeler silinsin mi?",
                message = "Klavyenin sizden öğrendiği kelimeler ve kelime çiftleri silinir. Bu işlem geri alınamaz.",
                positive = "Sil"
            ) {
                prefs.clearLearnedData()
                snack("Öğrenilen kelimeler silindi.")
            }
        }
        binding.swUpdateCheck.setOnCheckedChangeListener { _, isChecked ->
            if (bindingUi) return@setOnCheckedChangeListener
            prefs.updateCheckEnabled = isChecked
            if (isChecked) updateManager.autoCheckIfDue()
        }

        // --- Snippets
        binding.btnAddSnippet.setOnClickListener {
            val trig = binding.etSnippetTrigger.text?.toString().orEmpty().trim()
            val exp = binding.etSnippetExpansion.text?.toString().orEmpty().trim()
            if (trig.isEmpty() || exp.isEmpty()) {
                snack("Kısayol ve açılım metnini doldurun.")
                return@setOnClickListener
            }
            prefs.addOrUpdateSnippet(trig, exp)
            binding.etSnippetTrigger.setText("")
            binding.etSnippetExpansion.setText("")
            refreshSnippetsUi()
        }

        // --- Stickers
        binding.btnImportSticker.setOnClickListener {
            try {
                stickerPickerLauncher.launch("image/*")
            } catch (e: ActivityNotFoundException) {
                snack("Görsel seçici bulunamadı.")
            }
        }
        binding.btnCreateTextSticker.setOnClickListener { createTextSticker() }
        binding.btnSearchOnlineStickers.setOnClickListener { startOnlineStickerSearch() }
        binding.etOnlineStickerQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                startOnlineStickerSearch()
                true
            } else {
                false
            }
        }
    }

    private fun setCheckedSilently(view: android.widget.CompoundButton, checked: Boolean) {
        bindingUi = true
        view.isChecked = checked
        bindingUi = false
    }

    // ------------------------------------------------------------------ setup steps

    private fun isImeEnabled(): Boolean {
        val imm = getSystemService(InputMethodManager::class.java) ?: return false
        return imm.enabledInputMethodList.any { it.packageName == packageName }
    }

    private fun isImeSelected(): Boolean {
        val id = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: return false
        return ComponentName.unflattenFromString(id)?.packageName == packageName
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun refreshSetupState() {
        val enabled = isImeEnabled()
        val selected = enabled && isImeSelected()
        val mic = hasMicPermission()

        styleStepBadge(binding.badgeStep1, binding.ivStep1Done, 1, done = enabled, current = !enabled)
        binding.tvStep1Status.text = if (enabled) "Etkin" else "Etkin değil"
        binding.btnEnableKeyboard.text = if (enabled) "Ayarlar" else "Aç"

        styleStepBadge(binding.badgeStep2, binding.ivStep2Done, 2, done = selected, current = enabled && !selected)
        binding.tvStep2Status.text = when {
            selected -> "Seçili"
            !enabled -> "Önce klavyeyi etkinleştirin"
            else -> "Seçili değil"
        }
        binding.btnSelectKeyboard.isEnabled = enabled
        binding.btnSelectKeyboard.text = if (selected) "Değiştir" else "Seç"

        styleStepBadge(binding.badgeStep3, binding.ivStep3Done, 3, done = mic, current = false)
        binding.tvStep3Status.text = if (mic) "Verildi" else "Sesle yazma için gerekli"
        binding.btnMicPermission.isEnabled = !mic
        binding.btnMicPermission.text = if (mic) "Verildi" else "İzin ver"

        val ready = enabled && selected
        binding.cardSetup.setCardBackgroundColor(
            themeColor(
                if (ready) com.google.android.material.R.attr.colorSurfaceContainerHigh
                else com.google.android.material.R.attr.colorPrimaryContainer
            )
        )
        binding.tvSetupTitle.text = if (ready) "Hazır" else "iKey AI’ı kurun"
        val remaining = listOf(enabled, selected).count { !it }
        binding.tvSetupSummary.text = if (ready) {
            "iKey AI etkin ve seçili. Aşağıdaki alana yazarak deneyin."
        } else {
            "$remaining adım kaldı"
        }
    }

    private fun styleStepBadge(badge: TextView, check: ImageView, number: Int, done: Boolean, current: Boolean) {
        val primary = themeColor(androidx.appcompat.R.attr.colorPrimary)
        val onPrimary = themeColor(com.google.android.material.R.attr.colorOnPrimary)
        val outline = themeColor(com.google.android.material.R.attr.colorOutline)
        val onSurfaceVariant = themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val filled = done || current
        badge.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (filled) {
                setColor(primary)
            } else {
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), outline)
            }
        }
        badge.text = if (done) "" else number.toString()
        badge.setTextColor(if (filled) onPrimary else onSurfaceVariant)
        badge.contentDescription = if (done) "Adım $number tamamlandı" else "Adım $number"
        check.visibility = if (done) View.VISIBLE else View.GONE
        check.imageTintList = ColorStateList.valueOf(onPrimary)
    }

    private fun requestMicPermission() {
        if (hasMicPermission()) {
            snack("Mikrofon izni zaten verilmiş.")
            refreshSetupState()
            return
        }
        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun openAppDetailsSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            )
        } catch (e: ActivityNotFoundException) {
            snack("Uygulama ayarları açılamadı.")
        }
    }

    // ------------------------------------------------------------------ deep links from the keyboard

    private fun handleOpenSection(intent: Intent?) {
        if (intent == null) return
        val section = intent.getStringExtra(EXTRA_OPEN_SECTION) ?: return
        intent.removeExtra(EXTRA_OPEN_SECTION) // handle once (rotation / re-delivery)
        when (section) {
            SECTION_AI_KEYS -> {
                val provider = intent.getStringExtra(EXTRA_PROVIDER)
                val card: View
                val field: View?
                when (provider) {
                    AiProviderType.GROQ.id -> {
                        card = binding.cardGroq
                        field = binding.etGroqKey
                    }
                    PROVIDER_GIPHY -> {
                        card = binding.cardGiphy
                        field = binding.etGiphyKey
                    }
                    AiProviderType.OFFLINE.id -> {
                        card = binding.cardOffline
                        field = null
                    }
                    else -> {
                        card = binding.cardGemini
                        field = binding.etGeminiKey
                    }
                }
                scrollToView(card) { field?.requestFocus() }
            }
            SECTION_MIC_PERMISSION -> scrollToView(binding.cardSetup) { requestMicPermission() }
        }
    }

    private fun scrollToView(target: View, then: (() -> Unit)? = null) {
        binding.scroll.post {
            binding.appBar.setExpanded(false, true)
            var y = 0
            var v: View = target
            while (v !== binding.settingsContent) {
                y += v.top
                v = v.parent as? View ?: break
            }
            binding.scroll.smoothScrollTo(0, (y - dp(8)).coerceAtLeast(0))
            if (then != null) binding.scroll.postDelayed({ then() }, 350L)
        }
    }

    // ------------------------------------------------------------------ AI keys onboarding

    private fun keyField(kind: ApiKeyKind): TextInputEditText = when (kind) {
        ApiKeyKind.GEMINI -> binding.etGeminiKey
        ApiKeyKind.GROQ -> binding.etGroqKey
        ApiKeyKind.GIPHY -> binding.etGiphyKey
    }

    private fun keyLayout(kind: ApiKeyKind): TextInputLayout = when (kind) {
        ApiKeyKind.GEMINI -> binding.tilGeminiKey
        ApiKeyKind.GROQ -> binding.tilGroqKey
        ApiKeyKind.GIPHY -> binding.tilGiphyKey
    }

    private fun testButton(kind: ApiKeyKind): MaterialButton = when (kind) {
        ApiKeyKind.GEMINI -> binding.btnGeminiTest
        ApiKeyKind.GROQ -> binding.btnGroqTest
        ApiKeyKind.GIPHY -> binding.btnGiphyTest
    }

    private fun testResultView(kind: ApiKeyKind): TextView = when (kind) {
        ApiKeyKind.GEMINI -> binding.tvGeminiTestResult
        ApiKeyKind.GROQ -> binding.tvGroqTestResult
        ApiKeyKind.GIPHY -> binding.tvGiphyTestResult
    }

    private fun cardFor(kind: ApiKeyKind): View = when (kind) {
        ApiKeyKind.GEMINI -> binding.cardGemini
        ApiKeyKind.GROQ -> binding.cardGroq
        ApiKeyKind.GIPHY -> binding.cardGiphy
    }

    private fun savedKey(kind: ApiKeyKind): String = when (kind) {
        ApiKeyKind.GEMINI -> prefs.geminiApiKey
        ApiKeyKind.GROQ -> prefs.groqApiKey
        ApiKeyKind.GIPHY -> prefs.giphyApiKey
    }

    private fun storeKey(kind: ApiKeyKind, value: String) {
        when (kind) {
            ApiKeyKind.GEMINI -> prefs.geminiApiKey = value
            ApiKeyKind.GROQ -> prefs.groqApiKey = value
            ApiKeyKind.GIPHY -> prefs.giphyApiKey = value
        }
    }

    private fun bindKeyField(kind: ApiKeyKind) {
        keyField(kind).doAfterTextChanged { text ->
            if (bindingUi) return@doAfterTextChanged
            storeKey(kind, text?.toString().orEmpty())
            updateKeyWarning(kind)
            testResultView(kind).visibility = View.GONE
            updateProviderHint()
        }
        val getKey = when (kind) {
            ApiKeyKind.GEMINI -> binding.btnGeminiGetKey
            ApiKeyKind.GROQ -> binding.btnGroqGetKey
            ApiKeyKind.GIPHY -> binding.btnGiphyGetKey
        }
        val paste = when (kind) {
            ApiKeyKind.GEMINI -> binding.btnGeminiPaste
            ApiKeyKind.GROQ -> binding.btnGroqPaste
            ApiKeyKind.GIPHY -> binding.btnGiphyPaste
        }
        getKey.setOnClickListener { openUrl(ApiKeyTools.keyPageUrl(kind)) }
        paste.setOnClickListener { pasteKeyInto(kind) }
        testButton(kind).setOnClickListener { runKeyTest(kind) }
    }

    private fun updateKeyWarning(kind: ApiKeyKind) {
        val key = ApiKeyTools.clean(keyField(kind).text?.toString().orEmpty())
        keyLayout(kind).helperText = ApiKeyTools.validationWarning(kind, key)
    }

    private fun saveKeyFields() {
        if (!::binding.isInitialized) return
        ApiKeyKind.entries.forEach { kind -> storeKey(kind, keyField(kind).text?.toString().orEmpty()) }
    }

    private fun saveModelFieldsIfEdited() {
        if (!::binding.isInitialized) return
        val gemini = binding.etGeminiModel.text?.toString().orEmpty().trim()
        if (gemini != loadedGeminiModel) {
            prefs.geminiModel = gemini
            loadedGeminiModel = prefs.geminiModel
        }
        val groq = binding.etGroqModel.text?.toString().orEmpty().trim()
        if (groq != loadedGroqModel) {
            prefs.groqModel = groq
            loadedGroqModel = prefs.groqModel
        }
    }

    private fun pasteKeyInto(target: ApiKeyKind) {
        val clipboard = getSystemService(ClipboardManager::class.java)
        val clip = clipboard?.primaryClip
        val raw = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this)?.toString().orEmpty() else ""
        val key = ApiKeyTools.clean(raw)
        if (key.isEmpty()) {
            snack("Panoda anahtar yok. Önce anahtarı kopyalayın.")
            return
        }
        val detected = ApiKeyTools.detect(key)
        if (detected != null && detected != target) {
            MaterialAlertDialogBuilder(this)
                .setTitle("${detected.displayName} anahtarı gibi görünüyor")
                .setMessage(
                    "Yapıştırdığınız anahtar bir ${detected.displayName} anahtarına benziyor. " +
                        "${detected.displayName} alanına taşınsın mı?"
                )
                .setPositiveButton("Taşı") { _, _ ->
                    keyField(detected).setText(key)
                    scrollToView(cardFor(detected))
                    snack("${detected.displayName} anahtarı yapıştırıldı. Şimdi «Bağlantıyı test et».")
                }
                .setNegativeButton("Yine de buraya") { _, _ -> keyField(target).setText(key) }
                .setNeutralButton("Vazgeç", null)
                .show()
            return
        }
        keyField(target).setText(key)
        keyField(target).setSelection(keyField(target).text?.length ?: 0)
        snack("${target.displayName} anahtarı yapıştırıldı. Şimdi «Bağlantıyı test et».")
    }

    private fun runKeyTest(kind: ApiKeyKind) {
        saveKeyFields()
        saveModelFieldsIfEdited()
        val button = testButton(kind)
        val result = testResultView(kind)
        button.isEnabled = false
        button.text = "Test ediliyor…"
        result.visibility = View.VISIBLE
        result.setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
        result.text = "Bağlanılıyor…"

        lifecycleScope.launch {
            val res: KeyTestResult = when (kind) {
                ApiKeyKind.GEMINI -> ApiKeyTools.testGemini(savedKey(kind), prefs.geminiModel)
                ApiKeyKind.GROQ -> ApiKeyTools.testGroq(savedKey(kind), prefs.groqModel)
                ApiKeyKind.GIPHY -> ApiKeyTools.testGiphy(savedKey(kind))
            }
            button.isEnabled = true
            button.text = "Bağlantıyı test et"
            result.text = res.message
            result.setTextColor(
                when (res.status) {
                    KeyTestResult.Status.OK -> ContextCompat.getColor(this@MainActivity, R.color.ikey_success)
                    KeyTestResult.Status.WARNING -> ContextCompat.getColor(this@MainActivity, R.color.ikey_warning)
                    KeyTestResult.Status.ERROR -> themeColor(androidx.appcompat.R.attr.colorError)
                }
            )
            val newModel = res.updatedModel
            if (kind == ApiKeyKind.GROQ && newModel != null) {
                prefs.groqModel = newModel
                loadedGroqModel = prefs.groqModel
                binding.etGroqModel.setText(loadedGroqModel, false)
            }
            if (kind == ApiKeyKind.GEMINI && res.modelMissing) {
                Snackbar.make(binding.root, "Seçili Gemini modeli bulunamadı.", Snackbar.LENGTH_LONG)
                    .setAction("Modelleri getir") { fetchModels(ApiKeyKind.GEMINI) }
                    .show()
            }
            updateProviderHint()
        }
    }

    private fun fetchModels(kind: ApiKeyKind) {
        saveKeyFields()
        val button = if (kind == ApiKeyKind.GEMINI) binding.btnGeminiFetchModels else binding.btnGroqFetchModels
        val field: AutoCompleteTextView = if (kind == ApiKeyKind.GEMINI) binding.etGeminiModel else binding.etGroqModel
        if (savedKey(kind).isBlank()) {
            snack("Önce ${kind.displayName} anahtarını yapıştırın.")
            return
        }
        button.isEnabled = false
        lifecycleScope.launch {
            val res = if (kind == ApiKeyKind.GEMINI) {
                aiRouter.geminiProvider.listModels(prefs.geminiApiKey)
            } else {
                aiRouter.groqProvider.listActiveChatModels(prefs.groqApiKey)
            }
            button.isEnabled = true
            res.onSuccess { models ->
                if (models.isEmpty()) {
                    snack("Uygun model bulunamadı.")
                } else {
                    field.setAdapter(NoFilterAdapter(this@MainActivity, models))
                    field.showDropDown()
                    snack("${models.size} model bulundu; listeden seçin.")
                }
            }.onFailure { err ->
                snack(err.message ?: "Modeller alınamadı.")
            }
        }
    }

    private fun updateProviderHint() {
        if (!::binding.isInitialized) return
        binding.tvProviderHint.text = when (prefs.activeProvider) {
            AiProviderType.GEMINI ->
                if (prefs.geminiApiKey.isBlank()) "Gemini seçili — aşağıdan ücretsiz anahtar alıp yapıştırın."
                else "Gemini seçili · model: ${prefs.geminiModel}"
            AiProviderType.GROQ ->
                if (prefs.groqApiKey.isBlank()) "Groq seçili — aşağıdan ücretsiz anahtar alıp yapıştırın."
                else "Groq seçili · model: ${prefs.groqModel}"
            AiProviderType.OFFLINE ->
                "Çevrimdışı: TR↔EN çeviri ve temel düzeltme cihazda çalışır; özel komutlar desteklenmez."
        }
    }

    private fun setupHelpToggle(row: View, chevron: ImageView, steps: View) {
        row.setOnClickListener {
            val show = steps.visibility != View.VISIBLE
            steps.visibility = if (show) View.VISIBLE else View.GONE
            chevron.animate().rotation(if (show) 180f else 0f).setDuration(150L).start()
        }
    }

    private fun showAiPredictionDisclosure() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Bulut kelime tahmini")
            .setMessage(getString(R.string.set_ai_prediction_disclosure))
            .setPositiveButton("Aç") { _, _ ->
                prefs.aiContextSuggestionsEnabled = true
                setCheckedSilently(binding.swAiContextSuggestions, true)
                updateAiContextSummary()
                if (prefs.activeProvider == AiProviderType.OFFLINE ||
                    (prefs.geminiApiKey.isBlank() && prefs.groqApiKey.isBlank())
                ) {
                    snack("Tahmin için Gemini veya Groq motorunu seçip anahtar ekleyin.")
                }
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun updateAiContextSummary() {
        binding.tvAiContextSummary.text = if (prefs.aiContextSuggestionsEnabled) {
            "Açık · günde en fazla 150 istek. Şifre, e-posta, sayı alanlarında ve gizli sekmelerde çalışmaz."
        } else {
            "Kapalı. Açarsanız yazdığınız son cümle öneri için Gemini/Groq’a gönderilir."
        }
    }

    // ------------------------------------------------------------------ offline package

    private fun refreshOfflinePackStatus() {
        lifecycleScope.launch {
            val ready = aiRouter.offlineProvider.areModelsDownloaded()
            if (offlineDownloadJob?.isActive == true) return@launch
            showOfflineReady(ready)
        }
    }

    private fun showOfflineReady(ready: Boolean) {
        binding.progressOffline.visibility = View.GONE
        binding.tvOfflinePackStatus.text = if (ready) {
            "TR↔EN çeviri paketi cihazda kurulu. İnternetsiz çeviri hazır."
        } else {
            "TR↔EN çeviri paketi indirilmedi (yaklaşık 60 MB). İnternetsiz çeviri için gereklidir."
        }
        binding.btnDownloadOfflinePack.isEnabled = !ready
        binding.btnDownloadOfflinePack.text = if (ready) "Paket hazır" else "Çevrimdışı paketi indir"
    }

    private fun currentNetworkKind(): NetKind {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return NetKind.METERED
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return NetKind.NONE
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return NetKind.NONE
        val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        return if (unmetered) NetKind.UNMETERED else NetKind.METERED
    }

    private fun onDownloadOfflineClicked() {
        when (currentNetworkKind()) {
            NetKind.NONE -> snack("İnternet bağlantısı yok.")
            NetKind.UNMETERED -> startOfflineDownload(allowCellular = false)
            NetKind.METERED -> MaterialAlertDialogBuilder(this)
                .setTitle("Mobil veri kullanılsın mı?")
                .setMessage(
                    "Çevrimdışı TR↔EN paketi yaklaşık 60 MB. Şu an Wi-Fi’a bağlı değilsiniz. " +
                        "«Wi-Fi’ı bekle» seçerseniz indirme Wi-Fi’a bağlanınca başlar."
                )
                .setPositiveButton("Mobil veriyle indir") { _, _ -> startOfflineDownload(allowCellular = true) }
                .setNeutralButton("Wi-Fi’ı bekle") { _, _ -> startOfflineDownload(allowCellular = false) }
                .setNegativeButton("Vazgeç", null)
                .show()
        }
    }

    private fun startOfflineDownload(allowCellular: Boolean) {
        offlineDownloadJob?.cancel()
        binding.btnDownloadOfflinePack.isEnabled = false
        binding.btnDownloadOfflinePack.text = "İndiriliyor…"
        binding.progressOffline.visibility = View.VISIBLE
        binding.tvOfflinePackStatus.text =
            if (allowCellular || currentNetworkKind() == NetKind.UNMETERED) "TR↔EN çeviri paketi indiriliyor…"
            else "Wi-Fi bağlantısı bekleniyor; bağlanınca indirilecek…"
        offlineDownloadJob = lifecycleScope.launch {
            val result = aiRouter.offlineProvider.downloadModels(allowCellular)
            if (result.isSuccess) {
                showOfflineReady(true)
                snack("Çevrimdışı paket hazır.")
            } else {
                binding.progressOffline.visibility = View.GONE
                binding.btnDownloadOfflinePack.isEnabled = true
                binding.btnDownloadOfflinePack.text = "Tekrar dene"
                binding.tvOfflinePackStatus.text = "İndirme başarısız oldu. Bağlantıyı kontrol edip tekrar deneyin."
            }
        }
    }

    // ------------------------------------------------------------------ prompts & snippets

    private fun addPromptFromField() {
        val prompt = binding.etNewPrompt.text?.toString().orEmpty().trim()
        if (prompt.isEmpty()) {
            snack("Şablon metnini yazın.")
            return
        }
        prefs.addCustomPrompt(prompt)
        binding.etNewPrompt.setText("")
        refreshPromptsUi()
    }

    private fun refreshPromptsUi() {
        val container = binding.promptsListContainer
        container.removeAllViews()
        prefs.getCustomPrompts().forEach { prompt ->
            container.addView(
                buildDeletableRow(prompt, "Şablonu sil: $prompt") {
                    prefs.removeCustomPrompt(prompt)
                    refreshPromptsUi()
                    Snackbar.make(binding.root, "Şablon silindi.", Snackbar.LENGTH_LONG)
                        .setAction("Geri al") {
                            prefs.addCustomPrompt(prompt)
                            refreshPromptsUi()
                        }
                        .show()
                }
            )
        }
    }

    private fun refreshSnippetsUi() {
        val container = binding.snippetsListContainer
        container.removeAllViews()
        prefs.getSnippets().forEach { sn ->
            container.addView(
                buildDeletableRow("${sn.trigger}  →  ${sn.expansion}", "Kısayolu sil: ${sn.trigger}") {
                    prefs.removeSnippet(sn.trigger)
                    refreshSnippetsUi()
                    Snackbar.make(binding.root, "Kısayol silindi.", Snackbar.LENGTH_LONG)
                        .setAction("Geri al") {
                            prefs.addOrUpdateSnippet(sn.trigger, sn.expansion)
                            refreshSnippetsUi()
                        }
                        .show()
                }
            )
        }
    }

    /** List row: text + 48dp delete icon button with a content description. */
    private fun buildDeletableRow(text: CharSequence, deleteDescription: String, onDelete: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
        }
        val label = TextView(this).apply {
            this.text = text
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
            setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val delete = ImageButton(this).apply {
            setImageResource(R.drawable.ic_set_delete)
            imageTintList = ColorStateList.valueOf(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            val outValue = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)
            setBackgroundResource(outValue.resourceId)
            contentDescription = deleteDescription
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { onDelete() }
        }
        row.addView(label)
        row.addView(delete)
        return row
    }

    // ------------------------------------------------------------------ stickers

    private fun importSticker(uri: Uri) {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { stickerManager.importStickerFromUri(uri) }
            if (res.isSuccess) {
                refreshCustomStickersUi()
                snack("Çıkartma klavyeye eklendi.")
            } else {
                snack("Çıkartma eklenemedi: ${res.exceptionOrNull()?.localizedMessage.orEmpty()}")
            }
        }
    }

    private fun createTextSticker() {
        val emoji = binding.etStickerEmoji.text?.toString().orEmpty()
        val text = binding.etStickerText.text?.toString().orEmpty().trim()
        if (text.isEmpty()) {
            snack("Çıkartma yazısını girin.")
            return
        }
        val colors = listOf("#0B57D0", "#146C2E", "#B3261E", "#6750A4", "#8A5100", "#1F1F1F")
        val bg = colors[(System.currentTimeMillis() % colors.size).toInt()]
        binding.btnCreateTextSticker.isEnabled = false
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { stickerManager.createCustomTextSticker(emoji, text, bg) }
            binding.btnCreateTextSticker.isEnabled = true
            if (res.isSuccess) {
                binding.etStickerText.setText("")
                refreshCustomStickersUi()
                snack("Yazılı çıkartma oluşturuldu.")
            } else {
                snack("Çıkartma oluşturulamadı.")
            }
        }
    }

    private fun refreshCustomStickersUi() {
        stickerThumbJob?.cancel()
        val size = dp(72)
        stickerThumbJob = lifecycleScope.launch {
            val items: List<Pair<StickerItem, Bitmap?>> = withContext(Dispatchers.IO) {
                stickerManager.getAllStickers().map { it to decodeThumbnail(it.file, size) }
            }
            val row = binding.customStickersRow
            row.removeAllViews()
            items.forEach { (item, bmp) ->
                val img = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    if (bmp != null) setImageBitmap(bmp)
                    contentDescription = item.label
                    layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(8) }
                    setOnClickListener {
                        snack(if (item.isCustom) "Silmek için uzun basın." else "Hazır çıkartma: ${item.label}")
                    }
                    setOnLongClickListener {
                        if (item.isCustom) {
                            confirm("Çıkartma silinsin mi?", "Bu özel çıkartma klavyeden kaldırılır.", "Sil") {
                                if (stickerManager.deleteSticker(item.file)) {
                                    refreshCustomStickersUi()
                                    snack("Özel çıkartma silindi.")
                                }
                            }
                        } else {
                            snack("Hazır çıkartmalar silinemez.")
                        }
                        true
                    }
                }
                row.addView(img)
            }
        }
    }

    /** Decodes a downscaled thumbnail (inSampleSize) — call off the main thread. */
    private fun decodeThumbnail(file: File, reqPx: Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            while (bounds.outWidth / (sample * 2) >= reqPx && bounds.outHeight / (sample * 2) >= reqPx) sample *= 2
        }
        BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (e: Exception) {
        null
    } catch (e: OutOfMemoryError) {
        null
    }

    private fun startOnlineStickerSearch() {
        val query = binding.etOnlineStickerQuery.text?.toString().orEmpty().trim()
        if (query.isEmpty()) {
            snack("Aramak için bir kelime yazın (ör. kedi, kahve).")
            return
        }
        binding.btnSearchOnlineStickers.isEnabled = false
        binding.tvOnlineStickerStatus.visibility = View.VISIBLE
        binding.tvOnlineStickerStatus.text = "«$query» aranıyor…"
        binding.onlineStickerResultsGrid.removeAllViews()

        lifecycleScope.launch {
            val res = onlineStickerSearcher.search(query, limit = 16)
            binding.btnSearchOnlineStickers.isEnabled = true
            val list = res.getOrNull()
            if (list == null) {
                binding.tvOnlineStickerStatus.text = "Arama başarısız oldu. Bağlantıyı kontrol edin."
                return@launch
            }
            if (list.isEmpty()) {
                binding.tvOnlineStickerStatus.text = "Sonuç bulunamadı. Farklı bir kelime deneyin."
                return@launch
            }
            binding.tvOnlineStickerStatus.text =
                "${list.size} çıkartma bulundu (${list.first().source}). Eklemek için birine dokunun."
            renderOnlineStickerResults(list)
        }
    }

    private fun renderOnlineStickerResults(results: List<OnlineStickerResult>) {
        val grid = binding.onlineStickerResultsGrid
        grid.removeAllViews()
        val cellSize = dp(78)
        val pad = dp(6)
        results.forEach { item ->
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(pad, pad, pad, pad)
                contentDescription = item.title
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = cellSize
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                }
                setOnClickListener {
                    lifecycleScope.launch {
                        binding.tvOnlineStickerStatus.text = "İndiriliyor: ${item.title}…"
                        val saved = onlineStickerSearcher.downloadAndSaveToStickers(
                            stickerManager.getStickersDirectory(),
                            item
                        )
                        if (saved.isSuccess) {
                            refreshCustomStickersUi()
                            binding.tvOnlineStickerStatus.text = "Klavyeye eklendi: ${item.title}"
                        } else {
                            binding.tvOnlineStickerStatus.text = "Eklenemedi. Tekrar deneyin."
                        }
                    }
                }
            }
            grid.addView(img)
            lifecycleScope.launch {
                val bmp = onlineStickerSearcher.loadPreviewBitmap(item.previewUrl)
                if (bmp != null) img.setImageBitmap(bmp)
            }
        }
    }

    // ------------------------------------------------------------------ updates (GitHub Releases)

    /** The card renders the app-scoped [UpdateManager] state, so a running download survives rotation. */
    private fun observeUpdates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { updateManager.state.collect { updateCard.render(it) } }
                launch { updateManager.events.collect { handleUpdateEvent(it) } }
            }
        }
    }

    private fun handleUpdateEvent(event: UpdateEvent) {
        when (event) {
            is UpdateEvent.Message -> Snackbar.make(binding.root, event.text, Snackbar.LENGTH_LONG).show()
            is UpdateEvent.OpenUrl -> openUrl(event.url)
            UpdateEvent.ShowCard -> {
                binding.appBar.setExpanded(true, true)
                binding.scroll.smoothScrollTo(0, 0)
            }
            UpdateEvent.OpenInstallPermissionSettings ->
                if (updateManager.state.value is UpdateState.WaitingPermission) openInstallPermissionSettings()
            is UpdateEvent.LaunchInstaller -> {
                if (updateManager.state.value !is UpdateState.Installing) return
                try {
                    startActivity(event.intent)
                } catch (e: ActivityNotFoundException) {
                    updateManager.onInstallerLaunchFailed()
                } catch (e: SecurityException) {
                    updateManager.onInstallerLaunchFailed()
                }
            }
        }
    }

    /** "Install unknown apps" for this app; onResume continues the update once it is granted. */
    private fun openInstallPermissionSettings() {
        Toast.makeText(
            this,
            "«Bu kaynaktan izin ver»i açıp geri dönün; güncelleme kendiliğinden sürecek.",
            Toast.LENGTH_LONG
        ).show()
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        } catch (e: ActivityNotFoundException) {
            openAppDetailsSettings()
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun openUrl(url: String) {
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
            )
        } catch (e: ActivityNotFoundException) {
            snack("Tarayıcı bulunamadı. Adres: $url")
        }
    }

    private fun confirm(title: String, message: String, positive: String, onConfirm: () -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positive) { _, _ -> onConfirm() }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun previewHaptic(strength: Int) {
        val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vib != null && vib.hasVibrator()) {
            val (ms, amp) = when (strength) {
                1 -> 10L to 65
                3 -> 24L to 180
                else -> 15L to 115
            }
            vib.vibrate(VibrationEffect.createOneShot(ms, amp))
        }
    }

    private fun snack(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_SHORT).show()
    }

    private fun themeColor(attr: Int): Int = MaterialColors.getColor(binding.root, attr)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** Shows every item regardless of the typed text (exposed dropdown for model names). */
    private class NoFilterAdapter(context: Context, private val items: List<String>) :
        ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, items) {

        private val noFilter = object : Filter() {
            override fun performFiltering(constraint: CharSequence?): FilterResults =
                FilterResults().apply {
                    values = items
                    count = items.size
                }

            override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                notifyDataSetChanged()
            }
        }

        override fun getFilter(): Filter = noFilter
    }
}
