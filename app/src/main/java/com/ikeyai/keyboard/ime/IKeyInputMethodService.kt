package com.ikeyai.keyboard.ime

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.icu.text.BreakIterator
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import com.ikeyai.keyboard.R
import com.ikeyai.keyboard.ai.AiAction
import com.ikeyai.keyboard.ai.AiContextPredictor
import com.ikeyai.keyboard.ai.AiProviderType
import com.ikeyai.keyboard.ai.AiRequest
import com.ikeyai.keyboard.ai.AiResult
import com.ikeyai.keyboard.ai.AiRouter
import com.ikeyai.keyboard.ai.VoiceDictationEngine
import com.ikeyai.keyboard.data.ClipboardItem
import com.ikeyai.keyboard.data.EmojiData
import com.ikeyai.keyboard.data.GlideGesture
import com.ikeyai.keyboard.data.GlideKeyMap
import com.ikeyai.keyboard.data.KeyboardHeightMode
import com.ikeyai.keyboard.data.KeyboardPreferences
import com.ikeyai.keyboard.data.OneHandedMode
import com.ikeyai.keyboard.data.OnlineStickerResult
import com.ikeyai.keyboard.data.OnlineStickerSearcher
import com.ikeyai.keyboard.data.StickerItem
import com.ikeyai.keyboard.data.StickerManager
import com.ikeyai.keyboard.data.WordSuggester
import com.ikeyai.keyboard.net.rethrowIfCancellation
import com.ikeyai.keyboard.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/**
 * iKey AI input method service: Gboard-like keyboard with Gemini/Groq/offline AI tools,
 * Groq Whisper dictation, clipboard history, emoji/sticker pickers, local suggestions and swipe.
 *
 * Privacy model (computed once per field in [computeFieldPolicy]):
 *  - [allowSuggest]: suggestion strip, swipe typing (plain text fields only).
 *  - [allowLearn]:   personal dictionary, bigrams, snippets (also respects incognito fields).
 *  - [allowCloud]:   cloud next-word prediction (normal/message/subject text only, opt-in).
 * Password fields never show suggestions, popups, AI tools, or feed the clipboard history.
 *
 * Height model: a fixed-height top strip plus a body that is either the keys or a panel of exactly
 * the keys' height; status messages fade in over the strip. The IME never changes height while typing.
 */
class IKeyInputMethodService : InputMethodService(), IosKeyboardView.Listener {

    private enum class ActivePanel { KEYBOARD, EMOJI, STICKERS, CLIPBOARD, TEXT_EDIT, MORE_TOOLS, AI_MENU }

    private data class UndoSnapshot(
        val originalText: String,
        val insertedText: String,
        val wasSelectionOnly: Boolean,
        /** Start offset of the replaced range (0 for whole-field replacements). */
        val start: Int
    )

    private lateinit var prefs: KeyboardPreferences
    private lateinit var aiRouter: AiRouter
    private lateinit var aiContextPredictor: AiContextPredictor
    private lateinit var voiceEngine: VoiceDictationEngine
    private lateinit var stickerManager: StickerManager
    private lateinit var onlineStickerSearcher: OnlineStickerSearcher
    private var clipboardManager: ClipboardManager? = null

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)
    /** Parent of all sticker search / preview / download work; cancelled on new searches and on hide. */
    private val stickerJob = SupervisorJob(serviceJob)
    private val stickerScope = CoroutineScope(stickerJob + Dispatchers.Main.immediate)
    private var activeAiJob: Job? = null
    private var predictionJob: Job? = null
    private var swipeJob: Job? = null
    private var glidePreviewJob: Job? = null
    private val fallbackGlideMap by lazy { GlideKeyMap.qwerty() }
    private var voiceJob: Job? = null

    // ---- Views: root & strip
    private lateinit var rootView: View
    private lateinit var topStrip: FrameLayout
    private lateinit var toolbarRow: View
    private lateinit var suggestionRow: View
    private lateinit var passwordRow: View
    private lateinit var promptBar: View
    private lateinit var emojiSearchBar: View
    private lateinit var stickerSearchBar: View
    private lateinit var voiceBar: View
    private lateinit var statusOverlay: View
    private lateinit var statusProgress: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var stripContents: List<View>

    private lateinit var btnTbMore: ImageView
    private lateinit var btnTbEmoji: ImageView
    private lateinit var btnTbClipboard: ImageView
    private lateinit var btnTbTranslate: ImageView
    private lateinit var btnTbFix: ImageView
    private lateinit var btnTbAi: ImageView
    private lateinit var btnTbMic: ImageView
    private lateinit var toolbarIcons: List<ImageView>
    private lateinit var btnSugTools: ImageView

    /** Index = suggestion rank: 0 = centre (best), 1 = left, 2 = right. */
    private lateinit var sugSlots: List<View>
    private lateinit var sugTexts: List<TextView>
    private lateinit var sugIcons: List<ImageView>
    private lateinit var sugDividers: List<View>
    private lateinit var passwordIcon: ImageView
    private lateinit var passwordText: TextView

    private lateinit var btnClosePrompt: ImageView
    private lateinit var promptInputDisplay: TextView
    private lateinit var btnRunPrompt: TextView

    private lateinit var btnCloseEmojiSearch: ImageView
    private lateinit var emojiSearchDisplay: TextView
    private lateinit var emojiSearchResultsContainer: LinearLayout

    private lateinit var btnCloseStickerSearch: ImageView
    private lateinit var stickerSearchDisplay: TextView
    private lateinit var btnRunStickerSearch: TextView

    private lateinit var voiceMicIcon: ImageView
    private lateinit var tvVoiceStatus: TextView
    private lateinit var btnVoiceTranscribe: TextView
    private lateinit var btnVoiceTranslate: TextView
    private lateinit var btnVoiceCancel: ImageView

    // ---- Views: body & panels
    private lateinit var keyboardBodyRow: View
    private lateinit var keyboardView: IosKeyboardView
    private lateinit var oneHandedLeftRail: View
    private lateinit var oneHandedRightRail: View
    private lateinit var railButtons: List<ImageView>

    private lateinit var emojiPanel: View
    private lateinit var emojiTabRow: LinearLayout
    private lateinit var emojiScroll: ScrollView
    private lateinit var emojiGrid: GridLayout
    private lateinit var btnEmojiBack: TextView
    private lateinit var btnEmojiSearchInline: TextView
    private lateinit var btnEmojiBackspace: ImageView

    private lateinit var clipboardPanel: View
    private lateinit var tvClipboardHeader: TextView
    private lateinit var btnClipboardClear: TextView
    private lateinit var btnClipboardClearAll: TextView
    private lateinit var btnClipboardBack: TextView
    private lateinit var clipboardListContainer: LinearLayout

    private lateinit var textEditPanel: View
    private lateinit var btnEditSelectToggle: TextView

    private lateinit var stickerPanel: View
    private lateinit var tvStickerHeader: TextView
    private lateinit var btnStickerSearchInline: TextView
    private lateinit var btnStickerLocal: TextView
    private lateinit var btnStickerAdd: TextView
    private lateinit var btnStickerBack: TextView
    private lateinit var stickerGrid: GridLayout
    private lateinit var stickerQuickTagsContainer: LinearLayout

    private lateinit var moreToolsPanel: View
    private lateinit var tvMoreToolsHeader: TextView
    private lateinit var btnMoreToolsBack: TextView
    private lateinit var moreToolsGrid: GridLayout

    private lateinit var aiMenuPanel: View
    private lateinit var tvAiMenuHeader: TextView
    private lateinit var btnAiMenuBack: TextView
    private lateinit var tvAiToneLabel: TextView
    private lateinit var tvAiPromptLabel: TextView
    private lateinit var tvAiEngineLabel: TextView
    private lateinit var aiToneGrid: GridLayout
    private lateinit var aiPromptGrid: GridLayout
    private lateinit var aiEngineRow: LinearLayout

    private lateinit var panelViews: List<View>

    // ---- Theme
    private var palette: KeyboardPalette = KeyboardPalette.ModernLight
    private var geometry: KeyboardGeometry =
        KeyboardGeometry.of(KeyboardHeightMode.NORMAL, false, KeyboardStyle.MODERN)

    // ---- Field policy (see computeFieldPolicy)
    private var currentEditorInfo: EditorInfo? = null
    private var inputViewActive = false
    private var isPasswordField = false
    private var allowSuggest = false
    private var allowLearn = false
    private var allowCloud = false
    private var isTextClass = false
    private var isTypeNull = false
    private var isMultiLine = false
    private var fieldVariant = FieldVariant.TEXT
    private var enterDoesAction = false
    private var enterActionId = EditorInfo.IME_ACTION_UNSPECIFIED

    // ---- Typing state
    private var activePanel = ActivePanel.KEYBOARD
    private var stripShowsSuggestions = false
    private var currentSuggestions: List<WordSuggester.Suggestion> = emptyList()
    /** Word inserted by the last swipe while the cursor still sits right after it. */
    private var lastSwipedWord: String? = null
    /** Last auto-correction ("cok" -> "çok ", "merhabs" -> "merhaba ") while the cursor sits right after it. */
    private var lastAutoFix: AutoFix? = null
    /** Word whose auto-correction the user just undid with backspace; not corrected again right away. */
    private var rejectedAutoFix: String? = null
    /** The user asked for the toolbar (strip button); next-word predictions wait for the next word. */
    private var toolbarRequested = false
    private var lastSpaceTapTime = 0L
    /** Bumped on every user edit / external cursor move; stale async results compare against it. */
    private var keystrokeSerial = 0L

    // ---- Selection tracking: our own edits are recognised in onUpdateSelection and ignored
    private var selStart = -1
    private var selEnd = -1
    private val expectedCursors = ArrayDeque<Int>()
    private var unknownOwnEdits = 0
    private var cursorMaybeInsideWord = false

    // ---- Modes that type into a local buffer instead of the editor
    private var isPromptMode = false
    private val promptBuffer = StringBuilder()
    private var isEmojiSearchMode = false
    private val emojiSearchBuffer = StringBuilder()
    private var isStickerSearchMode = false
    private val stickerSearchBuffer = StringBuilder()
    private var voiceUiActive = false
    private var isSelectionMode = false
    private var selectedEmojiCategoryIdx = 1 // 0 = recent, 1 = faces
    private var clearAllArmedUntil = 0L

    private var lastUndoSnapshot: UndoSnapshot? = null

    private val stickerThumbCache = object : LruCache<String, Bitmap>(THUMB_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private var statusAction: (() -> Unit)? = null
    private val hideStatusRunnable = Runnable { hideStatus() }
    private val deferredUpdateRunnable = Runnable {
        updateSuggestions()
        updateAutoCapitalization()
    }

    private val clipChangedListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (!prefs.clipboardHistoryEnabled) return@OnPrimaryClipChangedListener
        // Never record what was copied from a password / incognito field.
        if (inputViewActive && (isPasswordField || !allowLearn)) return@OnPrimaryClipChangedListener
        val cm = clipboardManager ?: return@OnPrimaryClipChangedListener
        val description = cm.primaryClipDescription ?: return@OnPrimaryClipChangedListener
        if (description.extras?.getBoolean(EXTRA_IS_SENSITIVE, false) == true) return@OnPrimaryClipChangedListener
        if (!description.hasMimeType("text/*")) return@OnPrimaryClipChangedListener
        val clip = cm.primaryClip ?: return@OnPrimaryClipChangedListener
        if (clip.itemCount == 0) return@OnPrimaryClipChangedListener
        val text = clip.getItemAt(0).text?.toString() ?: return@OnPrimaryClipChangedListener
        if (text.isBlank()) return@OnPrimaryClipChangedListener
        prefs.addClipboardItem(text)
        if (activePanel == ActivePanel.CLIPBOARD) refreshClipboardList()
    }

    private val toneOptions = listOf(
        AiAction.TONE_FORMAL to "Resmi",
        AiAction.TONE_CASUAL to "Samimi",
        AiAction.TONE_PROFESSIONAL to "Profesyonel",
        AiAction.TONE_SHORT to "Kısa ve öz",
        AiAction.TONE_FLUENT_EN to "Akıcı İngilizce",
        AiAction.TONE_FLUENT_TR to "Akıcı Türkçe",
        AiAction.TRANSLATE_TR_EN to "TR → EN",
        AiAction.TRANSLATE_EN_TR to "EN → TR"
    )

    private val emojiTabIcons = intArrayOf(
        R.drawable.ic_tb_schedule,
        R.drawable.ic_tb_sentiment_satisfied,
        R.drawable.ic_tb_emoji_people,
        R.drawable.ic_tb_pets,
        R.drawable.ic_tb_emoji_food_beverage,
        R.drawable.ic_tb_sports_soccer,
        R.drawable.ic_tb_emoji_transportation,
        R.drawable.ic_tb_emoji_objects,
        R.drawable.ic_tb_emoji_symbols,
        R.drawable.ic_tb_emoji_flags
    )

    // =============================================================================== lifecycle

    override fun onCreate() {
        super.onCreate()
        val startedAt = System.currentTimeMillis()
        prefs = KeyboardPreferences(this)
        aiRouter = AiRouter(this, prefs)
        aiContextPredictor = AiContextPredictor(prefs, aiRouter)
        voiceEngine = VoiceDictationEngine(this, prefs)
        voiceEngine.onMaxDurationReached = {
            // 2-minute limit: transcribe what was recorded instead of losing it.
            uiHandler.post { if (voiceUiActive) finishVoiceRecording(translateToEnglish = false) }
        }
        stickerManager = StickerManager(this)
        onlineStickerSearcher = OnlineStickerSearcher(prefs)
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboardManager?.addPrimaryClipChangedListener(clipChangedListener)
        serviceScope.launch(Dispatchers.IO) {
            WordSuggester.loadFromAssets(applicationContext)
        }
        serviceScope.launch(Dispatchers.IO) {
            deleteLeftoverRecordings(olderThan = startedAt)
            stickerManager.prepareBuiltins()
        }
    }

    override fun onDestroy() {
        clipboardManager?.removePrimaryClipChangedListener(clipChangedListener)
        runCatching { voiceEngine.stopAndDiscard() }
        uiHandler.removeCallbacksAndMessages(null)
        prefs.flush()
        runCatching { aiRouter.close() }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        val parent = (window?.window?.decorView?.findViewById<View>(android.R.id.inputArea) as? ViewGroup)
            ?: FrameLayout(this)
        rootView = LayoutInflater.from(this).inflate(R.layout.keyboard_root, parent, false)
        bindViews()
        keyboardView.listener = this
        setupStripListeners()
        setupPanelListeners()
        setupInsets()
        applySettingsAndTheme()
        rootView.post { relaxAncestorClipping() }
        return rootView
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::keyboardView.isInitialized) applySettingsAndTheme()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        currentEditorInfo = info
        inputViewActive = true
        computeFieldPolicy(info)
        cancelPrediction()
        swipeJob?.cancel()
        uiHandler.removeCallbacks(deferredUpdateRunnable)
        expectedCursors.clear()
        unknownOwnEdits = 0
        selStart = info?.initialSelStart ?: -1
        selEnd = info?.initialSelEnd ?: -1
        keystrokeSerial++
        lastSwipedWord = null
        lastAutoFix = null
        rejectedAutoFix = null
        toolbarRequested = false
        lastSpaceTapTime = 0L
        cursorMaybeInsideWord = true
        currentSuggestions = emptyList()
        stripShowsSuggestions = false

        if (!restarting) {
            closePromptMode()
            closeEmojiSearchMode()
            closeStickerSearchMode()
            stopVoiceUi(discard = true)
            isSelectionMode = false
            hideStatus(immediate = true)
        }

        applySettingsAndTheme()
        keyboardView.shiftState = ShiftState.OFF
        keyboardView.fieldVariant = fieldVariant
        if (!isPromptMode && !isEmojiSearchMode && !isStickerSearchMode) keyboardView.page = initialPageFor(info)
        updateReturnKey()
        switchPanel(if (restarting) activePanel else ActivePanel.KEYBOARD)
        refreshStrip()
        updateSuggestions()
        updateAutoCapitalization()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        inputViewActive = false
        cancelPrediction()
        swipeJob?.cancel()
        glidePreviewJob?.cancel()
        stickerJob.cancelChildren()
        activeAiJob?.cancel()
        voiceJob?.cancel()
        stopVoiceUi(discard = true)
        uiHandler.removeCallbacks(deferredUpdateRunnable)
        if (::keyboardView.isInitialized) keyboardView.cancelTouches()
        aiContextPredictor.clearCache()
        prefs.flush()
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        selStart = newSelStart
        selEnd = newSelEnd
        if (newSelStart == newSelEnd) {
            val idx = expectedCursors.indexOf(newSelStart)
            if (idx >= 0) {
                repeat(idx + 1) { expectedCursors.removeFirst() }
                return // caused by our own commit
            }
            if (expectedCursors.isEmpty() && unknownOwnEdits > 0) {
                unknownOwnEdits--
                return
            }
        }
        // External change: tap elsewhere, selection, or the app edited the text itself.
        expectedCursors.clear()
        unknownOwnEdits = 0
        if (!inputViewActive || !::keyboardView.isInitialized) return
        if (isPromptMode || isEmojiSearchMode || isStickerSearchMode) return
        keystrokeSerial++
        lastSwipedWord = null
        lastAutoFix = null
        lastSpaceTapTime = 0L
        cursorMaybeInsideWord = true
        cancelPrediction()
        scheduleDeferredUpdate(SELECTION_UPDATE_MS)
    }

    override fun onCurrentInputMethodSubtypeChanged(newSubtype: InputMethodSubtype?) {
        super.onCurrentInputMethodSubtypeChanged(newSubtype)
        val subtype = newSubtype ?: return
        @Suppress("DEPRECATION")
        val tag = subtype.languageTag.ifEmpty { subtype.locale }.lowercase()
        val lang = when {
            tag.startsWith("tr") -> KeyboardLanguage.TR
            tag.startsWith("en") -> KeyboardLanguage.EN
            else -> return
        }
        if (prefs.activeLanguage != lang) prefs.activeLanguage = lang
        if (::keyboardView.isInitialized && keyboardView.language != lang) {
            keyboardView.language = lang
            updateReturnKey()
            updateSuggestions()
        }
    }

    private fun deleteLeftoverRecordings(olderThan: Long) {
        runCatching {
            cacheDir.listFiles { f ->
                f.isFile && f.name.startsWith("ikey_voice_") && f.name.endsWith(".m4a") && f.lastModified() < olderThan
            }?.forEach { it.delete() }
        }
    }

    // =============================================================================== field policy

    private fun computeFieldPolicy(info: EditorInfo?) {
        val type = info?.inputType ?: InputType.TYPE_NULL
        val cls = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        isTypeNull = type == InputType.TYPE_NULL
        isTextClass = cls == InputType.TYPE_CLASS_TEXT
        isPasswordField = when (cls) {
            InputType.TYPE_CLASS_TEXT ->
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
        val isEmail = isTextClass && (variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS)
        val isUri = isTextClass && variation == InputType.TYPE_TEXT_VARIATION_URI
        val isFilter = isTextClass && variation == InputType.TYPE_TEXT_VARIATION_FILTER
        val noSuggestions = (type and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0
        allowSuggest = isTextClass && !isPasswordField && !isEmail && !isUri && !isFilter && !noSuggestions
        val noPersonalizedLearning =
            ((info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        allowLearn = allowSuggest && !noPersonalizedLearning
        allowCloud = allowLearn && variation in CLOUD_VARIATIONS
        isMultiLine = isTextClass && (type and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        fieldVariant = when {
            isEmail -> FieldVariant.EMAIL
            isUri -> FieldVariant.URI
            else -> FieldVariant.TEXT
        }
    }

    private fun initialPageFor(info: EditorInfo?): KeyboardPage =
        when ((info?.inputType ?: 0) and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_DATETIME -> KeyboardPage.NUMPAD
            InputType.TYPE_CLASS_PHONE -> KeyboardPage.PHONE
            else -> KeyboardPage.LETTERS
        }

    /** One predicate drives both the Enter key's look and what it does. */
    private fun updateReturnKey() {
        if (!::keyboardView.isInitialized) return
        val info = currentEditorInfo
        val options = info?.imeOptions ?: 0
        val action = options and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        val customLabel = info?.actionLabel?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        enterDoesAction = !isTypeNull && !noEnterAction &&
            action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED
        val customActionId = info?.actionId ?: 0
        enterActionId = if (enterDoesAction && customLabel != null && customActionId != 0) customActionId else action

        val returnAction = if (!enterDoesAction) ReturnAction.ENTER else when (action) {
            EditorInfo.IME_ACTION_SEARCH -> ReturnAction.SEARCH
            EditorInfo.IME_ACTION_SEND -> ReturnAction.SEND
            EditorInfo.IME_ACTION_GO -> ReturnAction.GO
            EditorInfo.IME_ACTION_NEXT -> ReturnAction.NEXT
            EditorInfo.IME_ACTION_PREVIOUS -> ReturnAction.PREVIOUS
            EditorInfo.IME_ACTION_DONE -> ReturnAction.DONE
            else -> ReturnAction.DONE
        }
        keyboardView.returnAction = returnAction
        keyboardView.returnLabel = if (enterDoesAction && customLabel != null) customLabel else when (returnAction) {
            ReturnAction.SEARCH -> "ara"
            ReturnAction.SEND -> "gönder"
            ReturnAction.GO -> "git"
            ReturnAction.NEXT -> "ileri"
            ReturnAction.PREVIOUS -> "geri"
            ReturnAction.DONE -> "tamam"
            ReturnAction.ENTER -> "satır"
        }
    }

    private fun updateViewGating() {
        if (!::keyboardView.isInitialized) return
        val bufferMode = isPromptMode || isEmojiSearchMode || isStickerSearchMode
        keyboardView.swipeTypingEnabled = prefs.swipeTypingEnabled && !isPasswordField && (allowSuggest || bufferMode)
        keyboardView.keyPopupEnabled = prefs.keyPopupEnabled && !isPasswordField
    }

    private fun editorKey(): String {
        val info = currentEditorInfo
        return "${info?.packageName}:${info?.fieldId}"
    }

    // =============================================================================== views

    private fun bindViews() {
        topStrip = rootView.findViewById(R.id.topStrip)
        toolbarRow = rootView.findViewById(R.id.toolbarRow)
        suggestionRow = rootView.findViewById(R.id.suggestionRow)
        passwordRow = rootView.findViewById(R.id.passwordRow)
        promptBar = rootView.findViewById(R.id.promptBar)
        emojiSearchBar = rootView.findViewById(R.id.emojiSearchBar)
        stickerSearchBar = rootView.findViewById(R.id.stickerSearchBar)
        voiceBar = rootView.findViewById(R.id.voiceBar)
        statusOverlay = rootView.findViewById(R.id.statusOverlay)
        statusProgress = rootView.findViewById(R.id.statusProgress)
        statusText = rootView.findViewById(R.id.statusText)
        stripContents = listOf(toolbarRow, suggestionRow, passwordRow, promptBar, emojiSearchBar, stickerSearchBar, voiceBar)

        btnTbMore = rootView.findViewById(R.id.btnTbMore)
        btnTbEmoji = rootView.findViewById(R.id.btnTbEmoji)
        btnTbClipboard = rootView.findViewById(R.id.btnTbClipboard)
        btnTbTranslate = rootView.findViewById(R.id.btnTbTranslate)
        btnTbFix = rootView.findViewById(R.id.btnTbFix)
        btnTbAi = rootView.findViewById(R.id.btnTbAi)
        btnTbMic = rootView.findViewById(R.id.btnTbMic)
        toolbarIcons = listOf(btnTbMore, btnTbEmoji, btnTbClipboard, btnTbTranslate, btnTbFix, btnTbAi)

        sugSlots = listOf(
            rootView.findViewById(R.id.sugSlot0),
            rootView.findViewById(R.id.sugSlot1),
            rootView.findViewById(R.id.sugSlot2)
        )
        sugTexts = listOf(
            rootView.findViewById(R.id.sugText0),
            rootView.findViewById(R.id.sugText1),
            rootView.findViewById(R.id.sugText2)
        )
        sugIcons = listOf(
            rootView.findViewById(R.id.sugIcon0),
            rootView.findViewById(R.id.sugIcon1),
            rootView.findViewById(R.id.sugIcon2)
        )
        sugDividers = listOf(rootView.findViewById(R.id.sugDivider1), rootView.findViewById(R.id.sugDivider2))
        btnSugTools = rootView.findViewById(R.id.btnSugTools)
        sugTexts[0].typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        passwordIcon = rootView.findViewById(R.id.passwordIcon)
        passwordText = rootView.findViewById(R.id.passwordText)

        btnClosePrompt = rootView.findViewById(R.id.btnClosePrompt)
        promptInputDisplay = rootView.findViewById(R.id.promptInputDisplay)
        btnRunPrompt = rootView.findViewById(R.id.btnRunPrompt)

        btnCloseEmojiSearch = rootView.findViewById(R.id.btnCloseEmojiSearch)
        emojiSearchDisplay = rootView.findViewById(R.id.emojiSearchDisplay)
        emojiSearchResultsContainer = rootView.findViewById(R.id.emojiSearchResultsContainer)

        btnCloseStickerSearch = rootView.findViewById(R.id.btnCloseStickerSearch)
        stickerSearchDisplay = rootView.findViewById(R.id.stickerSearchDisplay)
        btnRunStickerSearch = rootView.findViewById(R.id.btnRunStickerSearch)

        voiceMicIcon = rootView.findViewById(R.id.voiceMicIcon)
        tvVoiceStatus = rootView.findViewById(R.id.tvVoiceStatus)
        btnVoiceTranscribe = rootView.findViewById(R.id.btnVoiceTranscribe)
        btnVoiceTranslate = rootView.findViewById(R.id.btnVoiceTranslate)
        btnVoiceCancel = rootView.findViewById(R.id.btnVoiceCancel)

        keyboardBodyRow = rootView.findViewById(R.id.keyboardBodyRow)
        keyboardView = rootView.findViewById(R.id.iosKeyboardView)
        oneHandedLeftRail = rootView.findViewById(R.id.oneHandedLeftRail)
        oneHandedRightRail = rootView.findViewById(R.id.oneHandedRightRail)
        railButtons = listOf(
            rootView.findViewById(R.id.btnExpandFromRight),
            rootView.findViewById(R.id.btnSwitchToLeft),
            rootView.findViewById(R.id.btnExpandFromLeft),
            rootView.findViewById(R.id.btnSwitchToRight)
        )

        emojiPanel = rootView.findViewById(R.id.emojiPanel)
        emojiTabRow = rootView.findViewById(R.id.emojiTabRow)
        emojiScroll = rootView.findViewById(R.id.emojiScroll)
        emojiGrid = rootView.findViewById(R.id.emojiGrid)
        btnEmojiBack = rootView.findViewById(R.id.btnEmojiBack)
        btnEmojiSearchInline = rootView.findViewById(R.id.btnEmojiSearchInline)
        btnEmojiBackspace = rootView.findViewById(R.id.btnEmojiBackspace)

        clipboardPanel = rootView.findViewById(R.id.clipboardPanel)
        tvClipboardHeader = rootView.findViewById(R.id.tvClipboardHeader)
        btnClipboardClear = rootView.findViewById(R.id.btnClipboardClear)
        btnClipboardClearAll = rootView.findViewById(R.id.btnClipboardClearAll)
        btnClipboardBack = rootView.findViewById(R.id.btnClipboardBack)
        clipboardListContainer = rootView.findViewById(R.id.clipboardListContainer)

        textEditPanel = rootView.findViewById(R.id.textEditPanel)
        btnEditSelectToggle = rootView.findViewById(R.id.btnEditSelectToggle)

        stickerPanel = rootView.findViewById(R.id.stickerPanel)
        tvStickerHeader = rootView.findViewById(R.id.tvStickerHeader)
        btnStickerSearchInline = rootView.findViewById(R.id.btnStickerSearchInline)
        btnStickerLocal = rootView.findViewById(R.id.btnStickerLocal)
        btnStickerAdd = rootView.findViewById(R.id.btnStickerAdd)
        btnStickerBack = rootView.findViewById(R.id.btnStickerBack)
        stickerGrid = rootView.findViewById(R.id.stickerGrid)
        stickerQuickTagsContainer = rootView.findViewById(R.id.stickerQuickTagsContainer)

        moreToolsPanel = rootView.findViewById(R.id.moreToolsPanel)
        tvMoreToolsHeader = rootView.findViewById(R.id.tvMoreToolsHeader)
        btnMoreToolsBack = rootView.findViewById(R.id.btnMoreToolsBack)
        moreToolsGrid = rootView.findViewById(R.id.moreToolsGrid)

        aiMenuPanel = rootView.findViewById(R.id.aiMenuPanel)
        tvAiMenuHeader = rootView.findViewById(R.id.tvAiMenuHeader)
        btnAiMenuBack = rootView.findViewById(R.id.btnAiMenuBack)
        tvAiToneLabel = rootView.findViewById(R.id.tvAiToneLabel)
        tvAiPromptLabel = rootView.findViewById(R.id.tvAiPromptLabel)
        tvAiEngineLabel = rootView.findViewById(R.id.tvAiEngineLabel)
        aiToneGrid = rootView.findViewById(R.id.aiToneGrid)
        aiPromptGrid = rootView.findViewById(R.id.aiPromptGrid)
        aiEngineRow = rootView.findViewById(R.id.aiEngineRow)

        panelViews = listOf(emojiPanel, clipboardPanel, textEditPanel, stickerPanel, moreToolsPanel, aiMenuPanel)
        statusText.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private fun setupStripListeners() {
        btnTbMore.setOnClickListener { togglePanel(ActivePanel.MORE_TOOLS) }
        btnTbEmoji.setOnClickListener { togglePanel(ActivePanel.EMOJI) }
        btnTbClipboard.setOnClickListener { togglePanel(ActivePanel.CLIPBOARD) }
        btnTbTranslate.setOnClickListener { switchPanel(ActivePanel.KEYBOARD); runAiAction(AiAction.TRANSLATE_AUTO) }
        btnTbFix.setOnClickListener { switchPanel(ActivePanel.KEYBOARD); runAiAction(AiAction.FIX_GRAMMAR) }
        btnTbAi.setOnClickListener { togglePanel(ActivePanel.AI_MENU) }
        btnTbMic.setOnClickListener { onMicTapped() }

        sugSlots.forEachIndexed { idx, slot ->
            slot.setOnClickListener { currentSuggestions.getOrNull(idx)?.let { applySuggestion(it) } }
        }
        btnSugTools.setOnClickListener {
            toolbarRequested = true
            cancelPrediction()
            clearSuggestions()
        }

        statusOverlay.setOnClickListener {
            val action = statusAction
            hideStatus()
            action?.invoke()
        }

        btnClosePrompt.setOnClickListener { closePromptMode() }
        btnRunPrompt.setOnClickListener { runPromptFromBuffer() }

        btnCloseEmojiSearch.setOnClickListener {
            closeEmojiSearchMode()
            switchPanel(ActivePanel.EMOJI)
        }

        btnCloseStickerSearch.setOnClickListener {
            closeStickerSearchMode()
            switchPanel(ActivePanel.STICKERS)
        }
        btnRunStickerSearch.setOnClickListener { runStickerSearchFromBuffer() }

        btnVoiceTranscribe.setOnClickListener { finishVoiceRecording(translateToEnglish = false) }
        btnVoiceTranslate.setOnClickListener { finishVoiceRecording(translateToEnglish = true) }
        btnVoiceCancel.setOnClickListener {
            stopVoiceUi(discard = true)
            showStatus("Ses kaydı iptal edildi", autoHideMs = 1200L)
        }
    }

    private fun setupPanelListeners() {
        // One-handed rails: btnExpandFromRight, btnSwitchToLeft, btnExpandFromLeft, btnSwitchToRight
        railButtons[0].setOnClickListener { setOneHanded(OneHandedMode.OFF) }
        railButtons[1].setOnClickListener { setOneHanded(OneHandedMode.LEFT) }
        railButtons[2].setOnClickListener { setOneHanded(OneHandedMode.OFF) }
        railButtons[3].setOnClickListener { setOneHanded(OneHandedMode.RIGHT) }

        // Emoji
        btnEmojiBack.setOnClickListener { switchPanel(ActivePanel.KEYBOARD) }
        btnEmojiSearchInline.setOnClickListener { openEmojiSearchMode() }
        btnEmojiBackspace.setOnClickListener { onBackspace() }

        // Stickers
        btnStickerBack.setOnClickListener { switchPanel(ActivePanel.KEYBOARD) }
        btnStickerSearchInline.setOnClickListener { openStickerSearchMode() }
        btnStickerLocal.setOnClickListener { buildStickerPanel() }
        btnStickerAdd.setOnClickListener { openSettings() }

        // Clipboard
        btnClipboardBack.setOnClickListener { switchPanel(ActivePanel.KEYBOARD) }
        btnClipboardClear.setOnClickListener {
            prefs.clearUnpinnedClipboard()
            refreshClipboardList()
            showStatus("Sabitlenmemiş öğeler temizlendi", autoHideMs = 1500L)
        }
        btnClipboardClearAll.setOnClickListener {
            val now = SystemClock.uptimeMillis()
            if (now < clearAllArmedUntil) {
                clearAllArmedUntil = 0L
                prefs.clearAllClipboard()
                refreshClipboardList()
                showStatus("Pano geçmişinin tamamı silindi", autoHideMs = 1500L)
            } else {
                clearAllArmedUntil = now + 3500L
                showStatus("Sabitlenenler dahil tümü silinsin mi? Onaylamak için tekrar dokunun.", autoHideMs = 3500L)
            }
        }

        // Text editing
        rootView.findViewById<View>(R.id.btnEditBack).setOnClickListener {
            isSelectionMode = false
            switchPanel(ActivePanel.KEYBOARD)
        }
        rootView.findViewById<View>(R.id.btnEditBackspace).setOnClickListener { onBackspace() }
        rootView.findViewById<View>(R.id.btnEditSelectAll).setOnClickListener {
            currentInputConnection?.performContextMenuAction(android.R.id.selectAll)
        }
        rootView.findViewById<View>(R.id.btnEditCut).setOnClickListener {
            currentInputConnection?.performContextMenuAction(android.R.id.cut)
        }
        rootView.findViewById<View>(R.id.btnEditCopy).setOnClickListener {
            currentInputConnection?.performContextMenuAction(android.R.id.copy)
        }
        rootView.findViewById<View>(R.id.btnEditPaste).setOnClickListener {
            currentInputConnection?.performContextMenuAction(android.R.id.paste)
        }
        btnEditSelectToggle.setOnClickListener {
            isSelectionMode = !isSelectionMode
            styleTextEditButtons()
        }
        rootView.findViewById<View>(R.id.btnEditLeft).setOnClickListener { sendDpadKey(KeyEvent.KEYCODE_DPAD_LEFT) }
        rootView.findViewById<View>(R.id.btnEditRight).setOnClickListener { sendDpadKey(KeyEvent.KEYCODE_DPAD_RIGHT) }
        rootView.findViewById<View>(R.id.btnEditUp).setOnClickListener { sendDpadKey(KeyEvent.KEYCODE_DPAD_UP) }
        rootView.findViewById<View>(R.id.btnEditDown).setOnClickListener { sendDpadKey(KeyEvent.KEYCODE_DPAD_DOWN) }

        // More tools / AI menu
        btnMoreToolsBack.setOnClickListener { switchPanel(ActivePanel.KEYBOARD) }
        btnAiMenuBack.setOnClickListener { switchPanel(ActivePanel.KEYBOARD) }
    }

    /** Background behind the navigation bar + bottom padding equal to its inset (edge-to-edge IME). */
    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            if (v.paddingBottom != bottom) v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, bottom)
            insets
        }
    }

    private fun relaxAncestorClipping() {
        var p = rootView.parent
        while (p is ViewGroup) {
            p.clipChildren = false
            p.clipToPadding = false
            p = p.parent
        }
    }

    private fun applyNavigationBarColors() {
        val win = window?.window ?: return
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            win.navigationBarColor = palette.keyboardBackground
        }
        WindowInsetsControllerCompat(win, win.decorView).isAppearanceLightNavigationBars = !palette.isDark
    }

    // =============================================================================== theme & geometry

    private fun applySettingsAndTheme() {
        if (!::keyboardView.isInitialized) return
        palette = KeyboardPalette.resolve(this, prefs.themeMode)
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        geometry = KeyboardGeometry.of(prefs.heightMode, landscape, palette.style)

        keyboardView.palette = palette
        keyboardView.geometry = geometry
        keyboardView.language = prefs.activeLanguage
        keyboardView.hapticEnabled = prefs.hapticEnabled
        keyboardView.hapticStrength = prefs.hapticStrength
        keyboardView.soundEnabled = prefs.soundEnabled
        keyboardView.numberHintsEnabled = prefs.numberHintsEnabled
        keyboardView.turkishLayout = prefs.turkishLayout
        updateViewGating()

        val stripLp = topStrip.layoutParams
        val stripHeight = dp(geometry.stripHeightDp)
        if (stripLp.height != stripHeight) {
            stripLp.height = stripHeight
            topStrip.layoutParams = stripLp
        }
        val micLp = btnTbMic.layoutParams
        val micSize = dp(geometry.micCircleDp)
        if (micLp.width != micSize || micLp.height != micSize) {
            micLp.width = micSize
            micLp.height = micSize
            btnTbMic.layoutParams = micLp
        }

        applyOneHandedLayout()
        applyColors()
        applyNavigationBarColors()
        buildStickerQuickTags()
        syncPanelHeight()
        // NOTE: never re-render or re-show suggestions here (prompt/search modes call this indirectly).
    }

    private fun applyColors() {
        val p = palette
        val iconTint = ColorStateList.valueOf(p.icon)
        rootView.setBackgroundColor(p.keyboardBackground)
        topStrip.setBackgroundColor(p.stripBackground)
        statusOverlay.setBackgroundColor(p.stripBackground)
        toolbarIcons.forEach { it.imageTintList = iconTint }
        btnSugTools.imageTintList = iconTint
        btnTbMic.background = ovalBg(p.chipBackground)
        btnTbMic.imageTintList = iconTint

        sugTexts.forEach { it.setTextColor(p.letterLabel) }
        sugIcons.forEach { it.imageTintList = ColorStateList.valueOf(p.accent) }
        sugDividers.forEach { it.setBackgroundColor(p.divider) }
        passwordIcon.imageTintList = ColorStateList.valueOf(p.hint)
        passwordText.setTextColor(p.hint)
        statusText.setTextColor(p.letterLabel)
        statusProgress.indeterminateTintList = ColorStateList.valueOf(p.accent)

        val pill = dp(18f).toFloat()
        listOf(btnClosePrompt, btnCloseEmojiSearch, btnCloseStickerSearch, btnVoiceCancel).forEach {
            it.imageTintList = iconTint
        }
        listOf(promptInputDisplay, emojiSearchDisplay, stickerSearchDisplay).forEach {
            it.background = roundedBg(p.letterKey, pill)
            it.setTextColor(p.letterLabel)
            it.setHintTextColor(p.hint)
        }
        setStartIcon(emojiSearchDisplay, R.drawable.ic_tb_search, p.hint)
        setStartIcon(stickerSearchDisplay, R.drawable.ic_tb_search, p.hint)
        listOf(btnRunPrompt, btnRunStickerSearch, btnVoiceTranscribe).forEach {
            it.background = roundedBg(p.accent, pill)
            it.setTextColor(p.onAccent)
        }
        setStartIcon(btnVoiceTranscribe, R.drawable.ic_tb_check, p.onAccent)
        btnVoiceTranslate.background = roundedBg(p.functionKey, pill)
        btnVoiceTranslate.setTextColor(p.functionLabel)
        setStartIcon(btnVoiceTranslate, R.drawable.ic_tb_translate, p.functionLabel)
        voiceMicIcon.imageTintList = ColorStateList.valueOf(p.accent)
        tvVoiceStatus.setTextColor(p.letterLabel)

        panelViews.forEach { it.setBackgroundColor(p.keyboardBackground) }
        listOf(tvClipboardHeader, tvStickerHeader, tvMoreToolsHeader, tvAiMenuHeader).forEach {
            it.setTextColor(p.letterLabel)
        }
        listOf(tvAiToneLabel, tvAiPromptLabel, tvAiEngineLabel).forEach { it.setTextColor(p.hint) }
        val radius = dp(10f).toFloat()
        listOf(
            btnEmojiBack, btnEmojiSearchInline, btnClipboardBack, btnClipboardClear, btnClipboardClearAll,
            btnStickerBack, btnStickerSearchInline, btnStickerLocal, btnStickerAdd, btnMoreToolsBack, btnAiMenuBack
        ).forEach {
            it.background = roundedBg(p.functionKey, radius)
            it.setTextColor(p.functionLabel)
        }
        setStartIcon(btnEmojiSearchInline, R.drawable.ic_tb_search, p.functionLabel)
        setStartIcon(btnStickerSearchInline, R.drawable.ic_tb_search, p.functionLabel)
        setStartIcon(btnStickerAdd, R.drawable.ic_tb_add, p.functionLabel)
        btnEmojiBackspace.background = roundedBg(p.functionKey, radius)
        btnEmojiBackspace.imageTintList = ColorStateList.valueOf(p.functionLabel)
        railButtons.forEach {
            it.background = roundedBg(p.functionKey, radius)
            it.imageTintList = ColorStateList.valueOf(p.functionLabel)
        }
        styleTextEditButtons()
    }

    private fun styleTextEditButtons() {
        if (!::textEditPanel.isInitialized) return
        val p = palette
        val radius = dp(10f).toFloat()
        listOf(R.id.btnEditSelectAll, R.id.btnEditCut, R.id.btnEditCopy, R.id.btnEditPaste).forEach { id ->
            val tv = rootView.findViewById<TextView>(id)
            tv.background = roundedBg(p.letterKey, radius)
            tv.setTextColor(p.letterLabel)
        }
        listOf(R.id.btnEditUp, R.id.btnEditDown, R.id.btnEditLeft, R.id.btnEditRight).forEach { id ->
            val iv = rootView.findViewById<ImageView>(id)
            iv.background = roundedBg(p.letterKey, radius)
            iv.imageTintList = ColorStateList.valueOf(p.letterLabel)
        }
        rootView.findViewById<TextView>(R.id.btnEditBack).apply {
            background = roundedBg(p.functionKey, radius)
            setTextColor(p.functionLabel)
        }
        rootView.findViewById<ImageView>(R.id.btnEditBackspace).apply {
            background = roundedBg(p.functionKey, radius)
            imageTintList = ColorStateList.valueOf(p.functionLabel)
        }
        btnEditSelectToggle.background = roundedBg(if (isSelectionMode) p.accent else p.functionKey, radius)
        btnEditSelectToggle.setTextColor(if (isSelectionMode) p.onAccent else p.functionLabel)
    }

    private fun applyOneHandedLayout() {
        val mode = prefs.oneHandedMode
        oneHandedLeftRail.visibility = if (mode == OneHandedMode.RIGHT) View.VISIBLE else View.GONE
        oneHandedRightRail.visibility = if (mode == OneHandedMode.LEFT) View.VISIBLE else View.GONE
    }

    private fun setOneHanded(mode: OneHandedMode) {
        prefs.oneHandedMode = mode
        applyOneHandedLayout()
    }

    private fun cycleOneHanded() {
        val next = when (prefs.oneHandedMode) {
            OneHandedMode.OFF -> OneHandedMode.RIGHT
            OneHandedMode.RIGHT -> OneHandedMode.LEFT
            OneHandedMode.LEFT -> OneHandedMode.OFF
        }
        setOneHanded(next)
        showStatus(oneHandedLabel(next), autoHideMs = 1300L)
    }

    private fun oneHandedLabel(mode: OneHandedMode): String = when (mode) {
        OneHandedMode.OFF -> "Tek el: kapalı"
        OneHandedMode.RIGHT -> "Tek el: sağ"
        OneHandedMode.LEFT -> "Tek el: sol"
    }

    // =============================================================================== top strip

    /** Exactly one strip content is VISIBLE; the others stay INVISIBLE so nothing re-measures. */
    private fun refreshStrip() {
        if (!::topStrip.isInitialized) return
        val target = when {
            voiceUiActive -> voiceBar
            isPromptMode -> promptBar
            isEmojiSearchMode -> emojiSearchBar
            isStickerSearchMode -> stickerSearchBar
            isPasswordField -> passwordRow
            stripShowsSuggestions -> suggestionRow
            else -> toolbarRow
        }
        for (v in stripContents) {
            val visibility = if (v === target) View.VISIBLE else View.INVISIBLE
            if (v.visibility != visibility) v.visibility = visibility
        }
    }

    private fun showStatus(
        message: String,
        isLoading: Boolean = false,
        autoHideMs: Long = 3000L,
        action: (() -> Unit)? = null
    ) {
        if (!::statusOverlay.isInitialized) return
        uiHandler.removeCallbacks(hideStatusRunnable)
        statusAction = action
        statusText.text = message
        statusOverlay.contentDescription = message
        statusProgress.visibility = if (isLoading) View.VISIBLE else View.GONE
        statusOverlay.animate().cancel()
        if (statusOverlay.visibility != View.VISIBLE) {
            statusOverlay.alpha = 0f
            statusOverlay.visibility = View.VISIBLE
        }
        statusOverlay.animate().alpha(1f).setDuration(STATUS_FADE_MS).start()
        if (!isLoading) uiHandler.postDelayed(hideStatusRunnable, autoHideMs)
    }

    private fun hideStatus(immediate: Boolean = false) {
        if (!::statusOverlay.isInitialized) return
        uiHandler.removeCallbacks(hideStatusRunnable)
        statusAction = null
        statusOverlay.animate().cancel()
        if (immediate || statusOverlay.visibility != View.VISIBLE) {
            statusOverlay.visibility = View.INVISIBLE
            statusOverlay.alpha = 1f
            return
        }
        statusOverlay.animate().alpha(0f).setDuration(STATUS_FADE_MS).withEndAction {
            statusOverlay.visibility = View.INVISIBLE
            statusOverlay.alpha = 1f
        }.start()
    }

    private fun setSuggestions(list: List<WordSuggester.Suggestion>) {
        currentSuggestions = list.take(3)
        stripShowsSuggestions = currentSuggestions.isNotEmpty()
        if (stripShowsSuggestions) renderSuggestionSlots()
        refreshStrip()
    }

    private fun clearSuggestions() {
        currentSuggestions = emptyList()
        if (stripShowsSuggestions) {
            stripShowsSuggestions = false
            refreshStrip()
        }
    }

    /** Fills the three fixed slots (views are reused, nothing is inflated per keystroke). */
    private fun renderSuggestionSlots() {
        for (rank in 0 until 3) {
            val s = currentSuggestions.getOrNull(rank)
            val text = sugTexts[rank]
            val icon = sugIcons[rank]
            val slot = sugSlots[rank]
            if (s == null) {
                text.text = ""
                icon.visibility = View.GONE
                slot.isClickable = false
                slot.contentDescription = null
                continue
            }
            val label = if (s.isAiContext || s.isSnippet) s.replacement else s.display
            text.text = label
            text.alpha = if (s.isVerbatim) 0.75f else 1f
            when {
                s.isAiContext -> {
                    icon.setImageResource(R.drawable.ic_tb_auto_awesome)
                    icon.visibility = View.VISIBLE
                }
                s.isSnippet -> {
                    icon.setImageResource(R.drawable.ic_tb_bolt)
                    icon.visibility = View.VISIBLE
                }
                else -> icon.visibility = View.GONE
            }
            slot.isClickable = true
            slot.contentDescription = when {
                s.isAiContext -> "Yapay zekâ önerisi: $label"
                s.isVerbatim -> "Yazdığınız gibi bırak: ${s.replacement}"
                rank == 0 && currentSuggestions.getOrNull(1)?.isVerbatim == true -> "Otomatik düzeltme: $label"
                else -> label
            }
        }
    }

    private fun scheduleDeferredUpdate(delayMs: Long = DEFERRED_UPDATE_MS) {
        uiHandler.removeCallbacks(deferredUpdateRunnable)
        uiHandler.postDelayed(deferredUpdateRunnable, delayMs)
    }

    // =============================================================================== suggestions & learning

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '\''

    /** The word directly before the cursor, derived from the editor text ("merhaba," -> ""). */
    private fun currentWordOf(before: CharSequence): String =
        before.takeLastWhile { isWordChar(it) }.toString().trimStart('\'')

    /** The word before [word] when they are separated by whitespace only (used for bigrams). */
    private fun previousWordOf(before: String, word: String): String {
        val head = before.dropLast(word.length)
        if (head.isEmpty() || !head.last().isWhitespace()) return ""
        return currentWordOf(head.trimEnd())
    }

    private fun isOpeningChar(c: Char): Boolean = c in OPENING_CHARS

    private fun updateSuggestions() {
        uiHandler.removeCallbacks(deferredUpdateRunnable)
        if (!::keyboardView.isInitialized) return
        if (!allowSuggest || !prefs.suggestionsEnabled || isPromptMode || isEmojiSearchMode || isStickerSearchMode ||
            activePanel != ActivePanel.KEYBOARD
        ) {
            clearSuggestions()
            return
        }
        val ic = currentInputConnection
        if (ic == null || (selStart >= 0 && selEnd != selStart)) {
            clearSuggestions()
            return
        }
        val before = ic.getTextBeforeCursor(BEFORE_CONTEXT, 0)?.toString().orEmpty()
        val word = currentWordOf(before)
        if (word.isEmpty()) {
            showNextWordPredictions(before)
            return
        }
        toolbarRequested = false
        val swiped = lastSwipedWord
        if (swiped != null && word == swiped && stripShowsSuggestions) return // keep swipe alternatives
        if (cursorMaybeInsideWord) {
            val after = ic.getTextAfterCursor(1, 0)?.toString().orEmpty()
            if (after.isNotEmpty() && isWordChar(after[0])) {
                clearSuggestions() // cursor inside a word: picking would corrupt it
                return
            }
            cursorMaybeInsideWord = false
        }
        val prevWord = previousWordOf(before, word)
        val context = if (prevWord.isNotEmpty()) prefs.getLearnedNextWords(prevWord) else emptyList()
        val list = WordSuggester.suggest(
            prefix = word,
            language = keyboardView.language,
            snippets = if (allowLearn) prefs.getSnippets() else emptyList(),
            userWords = prefs.getUserWords(),
            limit = 3,
            contextWords = context,
            prevWord = prevWord
        )
        // What space will do: an auto-correction goes in the bold centre slot, the typed word
        // ("as typed") on the left so it stays one tap away.
        val fix = autoFixFor(word, before, ic)
        val shown = if (fix != null) {
            val others = list.filter { !it.replacement.equals(fix, ignoreCase = true) }
            listOfNotNull(
                WordSuggester.Suggestion(display = fix, replacement = fix),
                WordSuggester.Suggestion(display = "“$word”", replacement = word, isVerbatim = true),
                others.firstOrNull()
            )
        } else {
            list
        }
        // While a word is being typed the strip stays on the slots (no toolbar flicker mid-word).
        setSuggestions(shown.ifEmpty { listOf(WordSuggester.Suggestion(display = word, replacement = word)) })
    }

    /**
     * After a finished word: likely next words (personal word pairs first, then the built-in
     * table); at a sentence start the usual first words. Empty field, mid-punctuation or the
     * user asked for the toolbar -> toolbar.
     */
    private fun showNextWordPredictions(before: String) {
        if (!prefs.nextWordPredictionEnabled || toolbarRequested || before.isBlank() || !before.last().isWhitespace()) {
            clearSuggestions()
            return
        }
        val trimmed = before.trimEnd()
        val lastChar = trimmed.last()
        val sentenceStart = lastChar in SENTENCE_END_CHARS || before.last() == '\n'
        val prev = if (!sentenceStart && isWordChar(lastChar)) currentWordOf(trimmed) else ""
        if (!sentenceStart && prev.isEmpty()) {
            clearSuggestions()
            return
        }
        val learned = if (prev.isNotEmpty() && allowLearn) prefs.getLearnedNextWords(prev) else emptyList()
        val list = WordSuggester.predictNext(
            prevWord = prev,
            sentenceStart = sentenceStart,
            language = keyboardView.language,
            learnedNext = learned,
            limit = 3,
            capitalize = keyboardView.shiftState != ShiftState.OFF
        )
        if (list.isEmpty()) clearSuggestions() else setSuggestions(list)
    }

    private fun learnTyped(word: String, before: String) {
        if (!allowLearn || word.isEmpty()) return
        prefs.learnWord(word, confirmed = WordSuggester.isKnownWord(word, keyboardView.language))
        val prev = previousWordOf(before, word)
        if (prev.isNotEmpty()) prefs.learnBigram(prev, word)
    }

    private fun applySuggestion(s: WordSuggester.Suggestion) {
        val ic = currentInputConnection ?: return
        cancelPrediction()
        keystrokeSerial++
        val before = ic.getTextBeforeCursor(BEFORE_CONTEXT, 0)?.toString().orEmpty()
        val word = currentWordOf(before)
        val swiped = lastSwipedWord
        val isSwap = swiped != null && word == swiped && before.endsWith(swiped)
        if (!isSwap) {
            val after = ic.getTextAfterCursor(1, 0)?.toString().orEmpty()
            if (after.isNotEmpty() && isWordChar(after[0])) {
                clearSuggestions() // inside a word: never replace
                return
            }
        }
        val replacement = s.replacement
        ic.beginBatchEdit()
        try {
            if (isSwap) {
                ic.deleteSurroundingText(swiped!!.length, 0)
                ic.commitText(replacement, 1)
                noteOwnEdit(swiped.length, replacement.length)
            } else {
                val needsSpace = word.isEmpty() && before.isNotEmpty() &&
                    !before.last().isWhitespace() && !isOpeningChar(before.last())
                if (word.isNotEmpty()) ic.deleteSurroundingText(word.length, 0)
                val text = (if (needsSpace) " " else "") + replacement + " "
                ic.commitText(text, 1)
                noteOwnEdit(word.length, text.length)
            }
        } finally {
            ic.endBatchEdit()
        }
        if (s.isVerbatim) rejectedAutoFix = replacement
        if (allowLearn && !s.isSnippet) {
            prefs.learnWord(replacement, confirmed = true)
            val prev = previousWordOf(before, word)
            if (prev.isNotEmpty()) prefs.learnBigram(prev, replacement)
        }
        lastSpaceTapTime = 0L
        if (isSwap) {
            lastSwipedWord = replacement.takeIf { !it.contains(' ') }
            if (lastSwipedWord != null) renderSuggestionSlots() else clearSuggestions()
            updateAutoCapitalization()
        } else {
            lastSwipedWord = null
            lastAutoFix = null
            updateAutoCapitalization()
            updateSuggestions() // next-word predictions for the word just added
            schedulePrediction()
        }
    }

    /**
     * Cloud next-word prediction: only after a word was finished (space / punctuation), only in
     * plain text fields, opt-in, debounced, budgeted and cancelled by the next keystroke.
     */
    private fun schedulePrediction() {
        predictionJob?.cancel()
        if (!allowCloud || !prefs.aiContextSuggestionsEnabled || !prefs.suggestionsEnabled) return
        if (System.currentTimeMillis() < prefs.aiPredictionPausedUntil) return
        if (!aiContextPredictor.isAvailable()) return
        val serial = keystrokeSerial
        val language = keyboardView.language
        predictionJob = serviceScope.launch {
            delay(PREDICTION_DEBOUNCE_MS)
            if (serial != keystrokeSerial || !inputViewActive) return@launch
            val ic = currentInputConnection ?: return@launch
            val before = ic.getTextBeforeCursor(PREDICTION_CONTEXT, 0)?.toString().orEmpty()
            if (before.trim().length < 6 || currentWordOf(before).isNotEmpty()) return@launch
            // Budget + 429/401 pauses are handled inside AiContextPredictor (cache hits are free).
            val list = try {
                aiContextPredictor.predict(before, "", language)
            } catch (t: Throwable) {
                t.rethrowIfCancellation()
                emptyList()
            }
            if (serial != keystrokeSerial || list.isEmpty()) return@launch
            if (!allowSuggest || isPromptMode || isEmojiSearchMode || isStickerSearchMode ||
                activePanel != ActivePanel.KEYBOARD
            ) return@launch
            setSuggestions(list.take(3).map { it.copy(isAiContext = true) })
        }
    }

    private fun cancelPrediction() {
        predictionJob?.cancel()
        predictionJob = null
    }

    // =============================================================================== own-edit tracking

    /** Records the cursor position our edit will produce so onUpdateSelection can ignore it. */
    private fun noteOwnEdit(deleted: Int, inserted: Int) {
        val pending = expectedCursors.lastOrNull()
        val expected = when {
            pending != null -> pending - deleted + inserted
            selStart < 0 || selEnd < 0 -> {
                unknownOwnEdits++
                return
            }
            selStart != selEnd -> minOf(selStart, selEnd) + inserted
            else -> selStart - deleted + inserted
        }.coerceAtLeast(0)
        expectedCursors.addLast(expected)
        while (expectedCursors.size > MAX_PENDING_EDITS) expectedCursors.removeFirst()
        selStart = expected
        selEnd = expected
    }

    private fun expectCursorAt(position: Int) {
        expectedCursors.clear()
        expectedCursors.addLast(position)
        selStart = position
        selEnd = position
    }

    private fun commitPlainText(text: String) {
        val ic = currentInputConnection ?: return
        keystrokeSerial++
        lastSwipedWord = null
        lastAutoFix = null
        cancelPrediction()
        ic.commitText(text, 1)
        noteOwnEdit(0, text.length)
    }

    // =============================================================================== keyboard callbacks

    override fun onText(text: String) {
        if (isEmojiSearchMode) {
            emojiSearchBuffer.append(text)
            refreshEmojiSearchResults()
            return
        }
        if (isStickerSearchMode) {
            stickerSearchBuffer.append(text)
            refreshStickerSearchDisplay()
            return
        }
        if (isPromptMode) {
            promptBuffer.append(text)
            refreshPromptDisplay()
            return
        }
        val ic = currentInputConnection ?: return
        cancelPrediction()
        keystrokeSerial++
        lastSpaceTapTime = 0L
        val single = text.length == 1
        val endsWord = single && text[0] in WORD_END_PUNCTUATION
        if (endsWord && !isTypeNull) {
            val before = ic.getTextBeforeCursor(BEFORE_CONTEXT, 0)?.toString().orEmpty()
            val word = currentWordOf(before)
            val fix = autoFixFor(word, before, ic)
            if (fix != null) {
                commitAutoFix(ic, word, fix, text, before)
                lastSwipedWord = null
                updateAutoCapitalization()
                updateSuggestions()
                schedulePrediction()
                return
            }
        }
        if (endsWord && allowLearn) {
            val before = ic.getTextBeforeCursor(BEFORE_CONTEXT, 0)?.toString().orEmpty()
            learnTyped(currentWordOf(before), before)
        }
        if (isTypeNull && single) {
            sendKeyChar(text[0])
        } else {
            ic.commitText(text, 1)
            noteOwnEdit(0, text.length)
        }
        lastSwipedWord = null
        lastAutoFix = null
        updateAutoCapitalization()
        updateSuggestions()
        if (endsWord) schedulePrediction()
    }

    override fun onBackspace() {
        if (isEmojiSearchMode) {
            if (emojiSearchBuffer.isNotEmpty()) {
                emojiSearchBuffer.setLength(emojiSearchBuffer.length - graphemeLengthAtEnd(emojiSearchBuffer))
                refreshEmojiSearchResults()
            }
            return
        }
        if (isStickerSearchMode) {
            if (stickerSearchBuffer.isNotEmpty()) {
                stickerSearchBuffer.setLength(stickerSearchBuffer.length - graphemeLengthAtEnd(stickerSearchBuffer))
                refreshStickerSearchDisplay()
            }
            return
        }
        if (isPromptMode) {
            if (promptBuffer.isNotEmpty()) {
                promptBuffer.setLength(promptBuffer.length - graphemeLengthAtEnd(promptBuffer))
                refreshPromptDisplay()
            }
            return
        }
        cancelPrediction()
        keystrokeSerial++
        lastSpaceTapTime = 0L
        val ic = currentInputConnection
        if (ic == null || isTypeNull) {
            lastSwipedWord = null
            lastAutoFix = null
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            return
        }
        if (selStart >= 0 && selEnd != selStart) {
            lastSwipedWord = null
            lastAutoFix = null
            ic.commitText("", 1)
            noteOwnEdit(0, 0)
            scheduleDeferredUpdate()
            return
        }
        val before = ic.getTextBeforeCursor(BACKSPACE_CONTEXT, 0)
        if (before.isNullOrEmpty()) {
            // Nothing before the cursor: let the app handle DEL (chips, joining fields, ...).
            lastSwipedWord = null
            lastAutoFix = null
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            scheduleDeferredUpdate()
            return
        }
        val autoFix = lastAutoFix
        lastAutoFix = null
        if (autoFix != null) {
            // Backspace right after "çok " (auto-fixed from "cok") restores what was typed.
            val tail = autoFix.fixed + autoFix.suffix
            if (ic.getTextBeforeCursor(tail.length, 0)?.toString() == tail) {
                lastSwipedWord = null
                lastAutoFix = null
                ic.beginBatchEdit()
                try {
                    ic.deleteSurroundingText(tail.length, 0)
                    ic.commitText(autoFix.original, 1)
                } finally {
                    ic.endBatchEdit()
                }
                noteOwnEdit(tail.length, autoFix.original.length)
                rejectedAutoFix = autoFix.original
                if (allowLearn) prefs.learnWord(autoFix.original, confirmed = false)
                scheduleDeferredUpdate()
                return
            }
        }
        val swiped = lastSwipedWord
        lastSwipedWord = null
        lastAutoFix = null
        val count = if (swiped != null && before.endsWith(swiped)) swiped.length else graphemeLengthAtEnd(before)
        ic.deleteSurroundingText(count, 0)
        noteOwnEdit(count, 0)
        scheduleDeferredUpdate() // debounced: auto-repeat must not query suggestions 20x per second
    }

    override fun onDeleteWord() {
        if (isEmojiSearchMode || isStickerSearchMode || isPromptMode) {
            val buffer = when {
                isEmojiSearchMode -> emojiSearchBuffer
                isStickerSearchMode -> stickerSearchBuffer
                else -> promptBuffer
            }
            val keep = buffer.length - lengthOfPreviousWord(buffer.toString())
            buffer.setLength(keep.coerceAtLeast(0))
            when {
                isEmojiSearchMode -> refreshEmojiSearchResults()
                isStickerSearchMode -> refreshStickerSearchDisplay()
                else -> refreshPromptDisplay()
            }
            return
        }
        cancelPrediction()
        keystrokeSerial++
        lastSpaceTapTime = 0L
        lastSwipedWord = null
        lastAutoFix = null
        val ic = currentInputConnection
        if (ic == null || isTypeNull) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            return
        }
        if (selStart >= 0 && selEnd != selStart) {
            ic.commitText("", 1)
            noteOwnEdit(0, 0)
            scheduleDeferredUpdate()
            return
        }
        val before = ic.getTextBeforeCursor(WORD_DELETE_CONTEXT, 0)?.toString().orEmpty()
        if (before.isEmpty()) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            return
        }
        val count = lengthOfPreviousWord(before)
        ic.deleteSurroundingText(count, 0)
        noteOwnEdit(count, 0)
        scheduleDeferredUpdate()
    }

    /** Length of "previous word + the spaces after it" at the end of [before] (at least 1 grapheme). */
    private fun lengthOfPreviousWord(before: String): Int {
        if (before.isEmpty()) return 0
        var i = before.length
        while (i > 0 && before[i - 1].isWhitespace()) i--
        if (i > 0 && isWordChar(before[i - 1])) {
            while (i > 0 && isWordChar(before[i - 1])) i--
        } else if (i > 0) {
            i -= graphemeLengthAtEnd(before.substring(0, i))
        }
        return (before.length - i).coerceAtLeast(1)
    }

    override fun onSpace() {
        if (isEmojiSearchMode) {
            emojiSearchBuffer.append(' ')
            refreshEmojiSearchResults()
            return
        }
        if (isStickerSearchMode) {
            stickerSearchBuffer.append(' ')
            refreshStickerSearchDisplay()
            return
        }
        if (isPromptMode) {
            promptBuffer.append(' ')
            refreshPromptDisplay()
            return
        }
        val ic = currentInputConnection ?: return
        cancelPrediction()
        keystrokeSerial++
        lastSwipedWord = null
        lastAutoFix = null
        if (isTypeNull) {
            sendKeyChar(' ')
            return
        }
        val before = ic.getTextBeforeCursor(BEFORE_CONTEXT, 0)?.toString().orEmpty()
        val word = currentWordOf(before)
        val now = SystemClock.uptimeMillis()

        // 1. Snippet expansion (exact trigger)
        if (allowLearn && word.isNotEmpty()) {
            val snippet = prefs.getSnippets().firstOrNull { it.trigger.equals(word, ignoreCase = true) }
            if (snippet != null) {
                val text = snippet.expansion + " "
                ic.beginBatchEdit()
                try {
                    ic.deleteSurroundingText(word.length, 0)
                    ic.commitText(text, 1)
                } finally {
                    ic.endBatchEdit()
                }
                noteOwnEdit(word.length, text.length)
                lastSpaceTapTime = 0L
                updateAutoCapitalization()
                updateSuggestions()
                return
            }
        }

        // 2. Double space -> ". "
        if (doubleSpacePeriodAllowed() && now - lastSpaceTapTime < DOUBLE_SPACE_WINDOW_MS &&
            before.length >= 2 && before.last() == ' ' && before[before.length - 2].isLetterOrDigit()
        ) {
            ic.beginBatchEdit()
            try {
                ic.deleteSurroundingText(1, 0)
                ic.commitText(". ", 1)
            } finally {
                ic.endBatchEdit()
            }
            noteOwnEdit(1, 2)
            lastSpaceTapTime = 0L
            updateAutoCapitalization()
            updateSuggestions()
            return
        }

        // 3. Auto-correction: "cok" -> "çok", "merhabs" -> "merhaba" (an immediate backspace restores the typed word)
        val autoFix = autoFixFor(word, before, ic)
        if (autoFix != null) {
            commitAutoFix(ic, word, autoFix, " ", before)
            lastSpaceTapTime = now
            updateAutoCapitalization()
            updateSuggestions()
            schedulePrediction()
            return
        }

        // 4. Plain space; the finished word is learned
        learnTyped(word, before)
        ic.commitText(" ", 1)
        noteOwnEdit(0, 1)
        lastSpaceTapTime = now
        updateAutoCapitalization()
        updateSuggestions()
        if (word.isNotEmpty()) schedulePrediction()
    }

    /**
     * The correction space / punctuation would apply to [word], or null. Turkish letters
     * ("cok" -> "çok") only on Turkish QWERTY; typo fixes when auto-correction is on.
     */
    private fun autoFixFor(word: String, before: String, ic: InputConnection): String? {
        if (word.isEmpty() || word == rejectedAutoFix || !allowSuggest) return null
        if (word == lastSwipedWord) return null // a glide result is already a dictionary choice
        val turkishLetters = prefs.autoTurkishCharsEnabled && keyboardView.language == KeyboardLanguage.TR &&
            keyboardView.turkishLayout == TurkishLayout.QWERTY
        val typos = prefs.autoCorrectEnabled
        if (!turkishLetters && !typos) return null
        val after = ic.getTextAfterCursor(1, 0)?.toString().orEmpty()
        if (after.isNotEmpty() && isWordChar(after[0])) return null // cursor inside a word
        val fix = WordSuggester.autoCorrect(
            word = word,
            language = keyboardView.language,
            userWords = prefs.getUserWords(),
            prevWord = previousWordOf(before, word),
            turkishLetters = turkishLetters,
            typos = typos
        )
        return fix?.takeIf { it != word }
    }

    /** Replaces [word] with [fix] + [suffix]; an immediate backspace restores [word]. */
    private fun commitAutoFix(ic: InputConnection, word: String, fix: String, suffix: String, before: String) {
        ic.beginBatchEdit()
        try {
            ic.deleteSurroundingText(word.length, 0)
            ic.commitText(fix + suffix, 1)
        } finally {
            ic.endBatchEdit()
        }
        noteOwnEdit(word.length, fix.length + suffix.length)
        learnTyped(fix, before.dropLast(word.length) + fix)
        lastAutoFix = AutoFix(original = word, fixed = fix, suffix = suffix)
    }

    private data class AutoFix(val original: String, val fixed: String, val suffix: String)

    private fun doubleSpacePeriodAllowed(): Boolean =
        prefs.doubleSpacePeriodEnabled && isTextClass && !isPasswordField && fieldVariant == FieldVariant.TEXT

    override fun onReturn() {
        if (isEmojiSearchMode) {
            val first = EmojiData.search(emojiSearchBuffer.toString()).firstOrNull()
            closeEmojiSearchMode()
            if (first != null) {
                prefs.recordRecentEmoji(first)
                commitPlainText(first)
            }
            return
        }
        if (isStickerSearchMode) {
            runStickerSearchFromBuffer()
            return
        }
        if (isPromptMode) {
            runPromptFromBuffer()
            return
        }
        val ic = currentInputConnection ?: return
        cancelPrediction()
        keystrokeSerial++
        lastSwipedWord = null
        lastAutoFix = null
        lastSpaceTapTime = 0L
        if (isTypeNull) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            return
        }
        if (allowLearn) {
            val before = ic.getTextBeforeCursor(BEFORE_CONTEXT, 0)?.toString().orEmpty()
            learnTyped(currentWordOf(before), before)
        }
        if (enterDoesAction) {
            ic.performEditorAction(enterActionId)
            return
        }
        if (isMultiLine) {
            ic.commitText("\n", 1)
            noteOwnEdit(0, 1)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
        updateAutoCapitalization()
        updateSuggestions()
    }

    override fun onLanguageSwitch() {
        val next = if (keyboardView.language == KeyboardLanguage.TR) KeyboardLanguage.EN else KeyboardLanguage.TR
        prefs.activeLanguage = next
        keyboardView.language = next
        updateReturnKey()
        updateSuggestions()
        keyboardView.announceForAccessibility(if (next == KeyboardLanguage.TR) "Türkçe klavye" else "İngilizce klavye")
    }

    override fun onCursorMove(delta: Int) {
        if (isPromptMode || isEmojiSearchMode || isStickerSearchMode || delta == 0) return
        val keyCode = if (delta > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        repeat(abs(delta).coerceAtMost(6)) { sendKey(keyCode) }
    }

    override fun onGlideProgress(gesture: GlideGesture, keyMap: GlideKeyMap?, capitalized: Boolean) {
        if (!allowSuggest || !prefs.suggestionsEnabled || isPromptMode || isEmojiSearchMode || isStickerSearchMode) return
        if (glidePreviewJob?.isActive == true) return // still decoding the previous frame
        val language = keyboardView.language
        val userWords = prefs.getUserWords()
        val prevWord = previousWordForGlide()
        glidePreviewJob = serviceScope.launch {
            val preview = withContext(Dispatchers.Default) {
                WordSuggester.decodeGlide(gesture, keyMap ?: fallbackGlideMap, language, userWords, prevWord, capitalized, limit = 3)
            }
            if (preview.isNotEmpty()) setSuggestions(preview)
        }
    }

    /** The word a glide will follow: the last word before the cursor (with or without a space). */
    private fun previousWordForGlide(): String {
        val before = currentInputConnection?.getTextBeforeCursor(BEFORE_CONTEXT, 0)?.toString().orEmpty().trimEnd()
        if (before.isEmpty() || !isWordChar(before.last())) return ""
        return currentWordOf(before)
    }

    override fun onSwipeWord(gesture: GlideGesture, keyMap: GlideKeyMap?, visitedKeys: List<String>, capitalized: Boolean) {
        val language = keyboardView.language
        val userWords = prefs.getUserWords()
        val capsLock = keyboardView.shiftState == ShiftState.CAPS_LOCK
        val searchMode = isEmojiSearchMode || isStickerSearchMode
        val bufferMode = searchMode || isPromptMode
        val prevWord = if (bufferMode) "" else previousWordForGlide()
        cancelPrediction()
        glidePreviewJob?.cancel()
        swipeJob?.cancel()
        swipeJob = serviceScope.launch {
            val decoded = withContext(Dispatchers.Default) {
                WordSuggester.decodeGlide(
                    gesture = gesture,
                    keyMap = keyMap ?: fallbackGlideMap,
                    language = language,
                    userWords = userWords,
                    prevWord = prevWord,
                    capitalize = capitalized && !searchMode,
                    limit = if (bufferMode) 1 else 3
                )
            }
            val candidates = if (capsLock && !searchMode) {
                decoded.map {
                    it.copy(display = language.uppercaseChar(it.display), replacement = language.uppercaseChar(it.replacement))
                }
            } else {
                decoded
            }
            val best = candidates.firstOrNull()?.replacement ?: return@launch
            when {
                isEmojiSearchMode -> {
                    emojiSearchBuffer.setLength(0)
                    emojiSearchBuffer.append(best)
                    refreshEmojiSearchResults()
                }
                isStickerSearchMode -> {
                    appendWord(stickerSearchBuffer, best)
                    refreshStickerSearchDisplay()
                }
                isPromptMode -> {
                    appendWord(promptBuffer, best)
                    refreshPromptDisplay()
                }
                else -> commitSwipedWord(best, candidates)
            }
        }
    }

    private fun appendWord(buffer: StringBuilder, word: String) {
        if (buffer.isNotEmpty() && !buffer.last().isWhitespace()) buffer.append(' ')
        buffer.append(word)
    }

    private fun commitSwipedWord(best: String, candidates: List<WordSuggester.Suggestion>) {
        val ic = currentInputConnection ?: return
        keystrokeSerial++
        lastSpaceTapTime = 0L
        val before = ic.getTextBeforeCursor(BEFORE_CONTEXT, 0)?.toString().orEmpty()
        val needsSpace = before.isNotEmpty() && !before.last().isWhitespace() && !isOpeningChar(before.last())
        val text = if (needsSpace) " $best" else best
        ic.commitText(text, 1)
        noteOwnEdit(0, text.length)
        if (allowLearn) {
            // A typed word directly before the swipe was just finished by it (a swiped one is already learned).
            val priorWord = if (needsSpace) currentWordOf(before) else ""
            if (priorWord.isNotEmpty() && priorWord != lastSwipedWord) learnTyped(priorWord, before)
            prefs.learnWord(best, confirmed = true)
            val prev = if (needsSpace) priorWord else previousWordOf(before + best, best)
            if (prev.isNotEmpty()) prefs.learnBigram(prev, best)
        }
        lastSwipedWord = best
        if (allowSuggest && prefs.suggestionsEnabled) setSuggestions(candidates) else clearSuggestions()
        updateAutoCapitalization()
    }

    override fun onEmojiKey() {
        closePromptMode()
        closeEmojiSearchMode()
        closeStickerSearchMode()
        switchPanel(ActivePanel.EMOJI)
    }

    override fun onShowInputMethodPicker() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showInputMethodPicker()
    }

    override fun onOpenSettings() {
        openSettings()
    }

    override fun onToggleOneHanded() {
        cycleOneHanded()
    }

    override fun onPageChanged(page: KeyboardPage) {
        if (page == KeyboardPage.LETTERS) updateAutoCapitalization()
    }

    private fun updateAutoCapitalization() {
        if (!::keyboardView.isInitialized) return
        if (keyboardView.shiftState == ShiftState.CAPS_LOCK) return
        val ic = currentInputConnection
        val info = currentEditorInfo
        val caps = if (isPasswordField || !prefs.autoCapEnabled || isPromptMode || isEmojiSearchMode ||
            isStickerSearchMode || ic == null || info == null
        ) 0 else ic.getCursorCapsMode(info.inputType)
        keyboardView.shiftState = if (caps != 0) ShiftState.ONCE else ShiftState.OFF
    }

    // =============================================================================== key events

    private fun sendKey(keyCode: Int, metaState: Int = 0) {
        sendKeyAction(keyCode, KeyEvent.ACTION_DOWN, metaState)
        sendKeyAction(keyCode, KeyEvent.ACTION_UP, metaState)
    }

    private fun sendKeyAction(keyCode: Int, action: Int, metaState: Int) {
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        ic.sendKeyEvent(
            KeyEvent(
                now, now, action, keyCode, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
            )
        )
    }

    private fun sendDpadKey(keyCode: Int) {
        if (isSelectionMode) {
            val meta = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
            sendKeyAction(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.ACTION_DOWN, meta)
            sendKey(keyCode, meta)
            sendKeyAction(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.ACTION_UP, 0)
        } else {
            sendKey(keyCode)
        }
    }

    /** UTF-16 length of the last user-perceived character (emoji ZWJ sequences, flags, accents). */
    private fun graphemeLengthAtEnd(text: CharSequence): Int {
        val len = text.length
        if (len == 0) return 0
        return try {
            val it = BreakIterator.getCharacterInstance()
            it.setText(text.toString())
            val start = it.preceding(len)
            if (start == BreakIterator.DONE || start < 0 || start >= len) 1 else len - start
        } catch (e: Exception) {
            if (len >= 2 && Character.isSurrogatePair(text[len - 2], text[len - 1])) 2 else 1
        }
    }

    // =============================================================================== panels

    private fun panelViewFor(panel: ActivePanel): View? = when (panel) {
        ActivePanel.KEYBOARD -> null
        ActivePanel.EMOJI -> emojiPanel
        ActivePanel.STICKERS -> stickerPanel
        ActivePanel.CLIPBOARD -> clipboardPanel
        ActivePanel.TEXT_EDIT -> textEditPanel
        ActivePanel.MORE_TOOLS -> moreToolsPanel
        ActivePanel.AI_MENU -> aiMenuPanel
    }

    private fun togglePanel(panel: ActivePanel) {
        switchPanel(if (activePanel == panel) ActivePanel.KEYBOARD else panel)
    }

    private fun panelHeightPx(): Int =
        keyboardView.desiredHeightPx().takeIf { it > 0 }
            ?: keyboardBodyRow.height.takeIf { it > 0 }
            ?: dp(240f)

    /**
     * Panels overlay the (INVISIBLE but still measured) keyboard with exactly its height,
     * so opening/closing them never changes the IME height.
     */
    private fun switchPanel(panel: ActivePanel, build: Boolean = true) {
        if (!::keyboardView.isInitialized) return
        val previous = activePanel
        activePanel = panel
        val showKeys = panel == ActivePanel.KEYBOARD
        if (!showKeys) {
            keyboardView.cancelTouches()
            cancelPrediction()
            clearSuggestions()
        }
        if (previous == ActivePanel.TEXT_EDIT && panel != ActivePanel.TEXT_EDIT) isSelectionMode = false
        keyboardBodyRow.visibility = if (showKeys) View.VISIBLE else View.INVISIBLE
        val target = panelViewFor(panel)
        val height = panelHeightPx()
        for (p in panelViews) {
            if (p === target) {
                val lp = p.layoutParams
                if (lp.height != height) {
                    lp.height = height
                    p.layoutParams = lp
                }
                p.visibility = View.VISIBLE
            } else if (p.visibility != View.GONE) {
                p.visibility = View.GONE
            }
        }
        if (build) {
            when (panel) {
                ActivePanel.KEYBOARD -> Unit
                ActivePanel.EMOJI -> buildEmojiPanel()
                ActivePanel.STICKERS -> buildStickerPanel()
                ActivePanel.CLIPBOARD -> refreshClipboardList()
                ActivePanel.TEXT_EDIT -> styleTextEditButtons()
                ActivePanel.MORE_TOOLS -> buildMoreToolsPanel()
                ActivePanel.AI_MENU -> buildAiMenuPanel()
            }
        }
        if (showKeys && previous != ActivePanel.KEYBOARD) updateSuggestions()
    }

    private fun syncPanelHeight() {
        val target = panelViewFor(activePanel) ?: return
        val height = panelHeightPx()
        val lp = target.layoutParams
        if (lp.height != height) {
            lp.height = height
            target.layoutParams = lp
        }
    }

    // ---- Emoji

    private fun buildEmojiPanel() {
        buildEmojiTabs()
        buildEmojiGrid()
    }

    private fun buildEmojiTabs() {
        emojiTabRow.removeAllViews()
        val count = 1 + EmojiData.categories.size
        for (idx in 0 until count) {
            val selected = idx == selectedEmojiCategoryIdx
            val title = if (idx == 0) "Son kullanılanlar" else EmojiData.categories[idx - 1].title
            val tab = ImageView(this).apply {
                setImageResource(emojiTabIcons.getOrElse(idx) { R.drawable.ic_tb_emoji_symbols })
                scaleType = ImageView.ScaleType.CENTER
                imageTintList = ColorStateList.valueOf(if (selected) palette.accent else palette.icon)
                background = if (selected) roundedBg(palette.chipBackground, dp(10f).toFloat()) else null
                contentDescription = title
                isSelected = selected
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(dp(1f), dp(4f), dp(1f), dp(4f))
                }
                setOnClickListener {
                    selectedEmojiCategoryIdx = idx
                    buildEmojiPanel()
                    emojiScroll.scrollTo(0, 0)
                }
            }
            emojiTabRow.addView(tab)
        }
    }

    private fun buildEmojiGrid() {
        emojiGrid.removeAllViews()
        val list = if (selectedEmojiCategoryIdx == 0) {
            prefs.getRecentEmojis()
        } else {
            EmojiData.categories.getOrNull(selectedEmojiCategoryIdx - 1)?.emojis.orEmpty()
        }
        val cellHeight = dp(44f)
        list.forEach { emoji ->
            val cell = TextView(this).apply {
                text = emoji
                textSize = 24f
                gravity = Gravity.CENTER
                setTextColor(palette.letterLabel)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = cellHeight
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                }
                setOnClickListener {
                    prefs.recordRecentEmoji(emoji)
                    commitPlainText(emoji)
                }
            }
            emojiGrid.addView(cell)
        }
    }

    private fun openEmojiSearchMode() {
        closePromptMode()
        closeStickerSearchMode()
        isEmojiSearchMode = true
        emojiSearchBuffer.setLength(0)
        switchPanel(ActivePanel.KEYBOARD)
        keyboardView.page = KeyboardPage.LETTERS
        updateViewGating()
        refreshEmojiSearchResults()
        refreshStrip()
        updateAutoCapitalization()
    }

    private fun closeEmojiSearchMode() {
        if (!isEmojiSearchMode) return
        isEmojiSearchMode = false
        emojiSearchBuffer.setLength(0)
        restoreFieldPage()
        updateViewGating()
        refreshStrip()
        updateAutoCapitalization()
    }

    private fun refreshEmojiSearchResults() {
        emojiSearchDisplay.text = if (emojiSearchBuffer.isEmpty()) "" else "$emojiSearchBuffer|"
        emojiSearchResultsContainer.removeAllViews()
        val query = emojiSearchBuffer.toString().trim()
        val results = if (query.isEmpty()) prefs.getRecentEmojis() else EmojiData.search(query)
        if (results.isEmpty()) {
            emojiSearchResultsContainer.addView(TextView(this).apply {
                text = "Eşleşen emoji yok"
                textSize = 13f
                setTextColor(palette.hint)
                setPadding(dp(8f), 0, dp(8f), 0)
            })
            return
        }
        val size = dp(40f)
        results.take(40).forEach { emoji ->
            emojiSearchResultsContainer.addView(TextView(this).apply {
                text = emoji
                textSize = 23f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(size, size)
                setOnClickListener {
                    prefs.recordRecentEmoji(emoji)
                    commitPlainText(emoji)
                }
            })
        }
    }

    // ---- Stickers

    private fun buildStickerQuickTags() {
        stickerQuickTagsContainer.removeAllViews()
        listOf("komik", "kedi", "kalp", "kahve", "selam", "teşekkür", "parti", "aşk", "mutlu").forEach { tag ->
            stickerQuickTagsContainer.addView(TextView(this).apply {
                text = tag
                textSize = 13f
                gravity = Gravity.CENTER
                minHeight = dp(32f)
                setPadding(dp(12f), 0, dp(12f), 0)
                background = roundedBg(palette.chipBackground, dp(16f).toFloat())
                setTextColor(palette.chipText)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6f) }
                setOnClickListener { runInlineStickerSearch(tag) }
            })
        }
    }

    private fun buildStickerPanel() {
        stickerJob.cancelChildren()
        btnStickerLocal.visibility = View.GONE
        tvStickerHeader.text = getString(R.string.ime_stickers_title)
        stickerGrid.removeAllViews()
        stickerScope.launch {
            val stickers = withContext(Dispatchers.IO) {
                runCatching { stickerManager.getAllStickers() }.getOrDefault(emptyList())
            }
            if (activePanel != ActivePanel.STICKERS) return@launch
            stickerGrid.removeAllViews()
            if (stickers.isEmpty()) {
                tvStickerHeader.text = "Henüz çıkartma yok"
                return@launch
            }
            stickers.forEach { item ->
                val cell = makeStickerCell(item.label) { sendSticker(item, editorKey()) }
                stickerGrid.addView(cell)
                loadLocalThumbnail(cell, item.file)
            }
        }
    }

    private fun makeStickerCell(label: String, onClick: () -> Unit): ImageView {
        val pad = dp(4f)
        return ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(pad, pad, pad, pad)
            contentDescription = label
            layoutParams = GridLayout.LayoutParams().apply {
                width = 0
                height = dp(80f)
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun loadLocalThumbnail(target: ImageView, file: File) {
        val key = "${file.absolutePath}:${file.lastModified()}"
        stickerThumbCache.get(key)?.let {
            target.setImageBitmap(it)
            return
        }
        stickerScope.launch {
            val bmp = withContext(Dispatchers.IO) { stickerManager.loadThumbnail(file, THUMB_PX) } ?: return@launch
            stickerThumbCache.put(key, bmp)
            target.setImageBitmap(bmp)
        }
    }

    private fun openStickerSearchMode() {
        closePromptMode()
        closeEmojiSearchMode()
        isStickerSearchMode = true
        stickerSearchBuffer.setLength(0)
        switchPanel(ActivePanel.KEYBOARD)
        keyboardView.page = KeyboardPage.LETTERS
        updateViewGating()
        refreshStickerSearchDisplay()
        refreshStrip()
        updateAutoCapitalization()
    }

    private fun closeStickerSearchMode() {
        if (!isStickerSearchMode) return
        isStickerSearchMode = false
        stickerSearchBuffer.setLength(0)
        restoreFieldPage()
        updateViewGating()
        refreshStrip()
        updateAutoCapitalization()
    }

    private fun refreshStickerSearchDisplay() {
        stickerSearchDisplay.text = if (stickerSearchBuffer.isEmpty()) "" else "$stickerSearchBuffer|"
    }

    private fun runStickerSearchFromBuffer() {
        val query = stickerSearchBuffer.toString().trim()
        if (query.isEmpty()) {
            showStatus("Aramak için bir kelime yazın (ör. kedi, komik)")
        } else {
            runInlineStickerSearch(query)
        }
    }

    private fun runInlineStickerSearch(query: String) {
        closeStickerSearchMode()
        switchPanel(ActivePanel.STICKERS, build = false)
        stickerJob.cancelChildren()
        btnStickerLocal.visibility = View.VISIBLE
        tvStickerHeader.text = "\"$query\" aranıyor…"
        stickerGrid.removeAllViews()
        stickerScope.launch {
            val result = onlineStickerSearcher.search(query, limit = 16)
            if (activePanel != ActivePanel.STICKERS) return@launch
            val list = result.getOrNull()
            if (list == null) {
                tvStickerHeader.text = "Arama başarısız"
                showStatus(result.exceptionOrNull()?.localizedMessage ?: "Arama başarısız", autoHideMs = 3500L)
                return@launch
            }
            if (list.isEmpty()) {
                tvStickerHeader.text = "Sonuç yok: \"$query\""
                return@launch
            }
            tvStickerHeader.text = "${list.first().source} · \"$query\" (${list.size})"
            renderOnlineStickerGrid(list)
        }
    }

    private fun renderOnlineStickerGrid(results: List<OnlineStickerResult>) {
        stickerGrid.removeAllViews()
        results.forEach { item ->
            val cell = makeStickerCell(item.title) { downloadAndSendSticker(item) }
            stickerGrid.addView(cell)
            stickerScope.launch {
                val bmp = onlineStickerSearcher.loadPreviewBitmap(item.previewUrl, ONLINE_THUMB_PX)
                if (bmp != null) cell.setImageBitmap(bmp)
            }
        }
    }

    private fun downloadAndSendSticker(item: OnlineStickerResult) {
        val target = editorKey()
        showStatus("Çıkartma indiriliyor…", isLoading = true)
        stickerScope.launch {
            val saved = onlineStickerSearcher.downloadAndSaveToStickers(stickerManager.getStickersDirectory(), item)
            saved.onSuccess { sticker ->
                hideStatus()
                sendSticker(sticker, target)
            }.onFailure { err ->
                showStatus("İndirilemedi: ${err.localizedMessage.orEmpty()}", autoHideMs = 3500L)
            }
        }
    }

    /** Commits a sticker only if the editor that was active when the user tapped is still active. */
    private fun sendSticker(item: StickerItem, expectedEditor: String) {
        val ic = currentInputConnection ?: return
        val info = currentEditorInfo ?: return
        if (!inputViewActive || expectedEditor != editorKey()) {
            showStatus("Alan değişti, çıkartma gönderilmedi", autoHideMs = 2500L)
            return
        }
        val supportsPng = EditorInfoCompat.getContentMimeTypes(info).any {
            ClipDescription.compareMimeTypes("image/png", it)
        }
        if (!supportsPng) {
            showStatus("Bu alan çıkartma desteklemiyor (WhatsApp, Telegram veya Mesajlar'da deneyin)", autoHideMs = 3500L)
            return
        }
        val contentInfo = InputContentInfoCompat(
            stickerManager.getContentUri(item.file),
            ClipDescription(item.label, arrayOf("image/png")),
            null
        )
        val ok = InputConnectionCompat.commitContent(
            ic, info, contentInfo, InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null
        )
        if (ok) switchPanel(ActivePanel.KEYBOARD) else showStatus("Çıkartma gönderilemedi.", autoHideMs = 2500L)
    }

    // ---- Clipboard

    private fun refreshClipboardList() {
        clipboardListContainer.removeAllViews()
        if (!prefs.clipboardHistoryEnabled) {
            addClipboardMessage("Pano geçmişi kapalı. Ayarlardan açabilirsiniz.")
            return
        }
        val items = prefs.getClipboardItems()
        if (items.isEmpty()) {
            addClipboardMessage("Pano boş. Kopyaladığınız metinler 1 saat burada kalır; sabitlenenler silinmez.")
            return
        }
        items.forEach { clipboardListContainer.addView(makeClipboardRow(it)) }
    }

    private fun addClipboardMessage(message: String) {
        clipboardListContainer.addView(TextView(this).apply {
            text = message
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(palette.hint)
            setPadding(dp(12f), dp(20f), dp(12f), dp(12f))
        })
    }

    private fun makeClipboardRow(item: ClipboardItem): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52f)
            background = roundedBg(palette.letterKey, dp(10f).toFloat())
            setPadding(dp(12f), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        val text = TextView(this).apply {
            text = item.text
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            textSize = 14f
            setTextColor(palette.letterLabel)
            setPadding(0, dp(8f), dp(4f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                commitPlainText(item.text)
                switchPanel(ActivePanel.KEYBOARD)
            }
        }
        val pc = clipboardIconButton(R.drawable.ic_tb_computer, getString(R.string.ime_cd_send_pc), palette.icon) {
            sendSpecificTextToPc(item.text, silentClipboardOnly = false)
        }.apply {
            setOnLongClickListener {
                sendSpecificTextToPc(item.text, silentClipboardOnly = true)
                true
            }
        }
        val pin = clipboardIconButton(
            if (item.pinned) R.drawable.ic_tb_push_pin else R.drawable.ic_tb_push_pin_outline,
            getString(if (item.pinned) R.string.ime_cd_unpin else R.string.ime_cd_pin),
            if (item.pinned) palette.accent else palette.icon
        ) {
            prefs.toggleClipboardPin(item.text)
            refreshClipboardList()
        }
        val delete = clipboardIconButton(R.drawable.ic_tb_delete, getString(R.string.ime_cd_delete), palette.icon) {
            prefs.deleteClipboardItem(item.text)
            refreshClipboardList()
        }
        row.addView(text)
        row.addView(pc)
        row.addView(pin)
        row.addView(delete)
        return row
    }

    /** 48dp touch target with a 24dp icon. */
    private fun clipboardIconButton(@DrawableRes icon: Int, description: String, tint: Int, onClick: () -> Unit) =
        ImageView(this).apply {
            setImageResource(icon)
            scaleType = ImageView.ScaleType.CENTER
            imageTintList = ColorStateList.valueOf(tint)
            contentDescription = description
            layoutParams = LinearLayout.LayoutParams(dp(48f), dp(48f))
            setOnClickListener { onClick() }
        }

    // ---- More tools

    private fun buildMoreToolsPanel() {
        moreToolsGrid.removeAllViews()
        val provider = prefs.activeProvider
        addToolTile(R.drawable.ic_tb_add_reaction, "Çıkartmalar") { switchPanel(ActivePanel.STICKERS) }
        addToolTile(R.drawable.ic_tb_text_fields, "Metin düzenle") { switchPanel(ActivePanel.TEXT_EDIT) }
        addToolTile(
            R.drawable.ic_tb_back_hand,
            oneHandedLabel(prefs.oneHandedMode),
            active = prefs.oneHandedMode != OneHandedMode.OFF
        ) {
            cycleOneHanded()
            buildMoreToolsPanel()
        }
        addToolTile(
            R.drawable.ic_tb_computer,
            "Bilgisayara gönder",
            onLongClick = { sendTextToPcViaKdeConnect(silentClipboardOnly = true) }
        ) { sendTextToPcViaKdeConnect(silentClipboardOnly = false) }
        addToolTile(R.drawable.ic_tb_undo, "Geri al", enabled = lastUndoSnapshot != null) {
            switchPanel(ActivePanel.KEYBOARD)
            performUndo()
        }
        addToolTile(
            R.drawable.ic_tb_vibration,
            if (prefs.hapticEnabled) "Titreşim: açık" else "Titreşim: kapalı",
            active = prefs.hapticEnabled
        ) {
            val enabled = !prefs.hapticEnabled
            prefs.hapticEnabled = enabled
            keyboardView.hapticEnabled = enabled
            buildMoreToolsPanel()
        }
        addToolTile(
            R.drawable.ic_tb_lightbulb,
            if (prefs.suggestionsEnabled) "Öneriler: açık" else "Öneriler: kapalı",
            active = prefs.suggestionsEnabled
        ) {
            prefs.suggestionsEnabled = !prefs.suggestionsEnabled
            buildMoreToolsPanel()
        }
        addToolTile(providerIcon(provider), "Motor: ${providerName(provider)}") {
            val next = prefs.cycleProvider()
            showStatus("${providerName(next)} seçildi", autoHideMs = 1500L)
            buildMoreToolsPanel()
        }
        addToolTile(R.drawable.ic_tb_settings, "Ayarlar") { openSettings() }
    }

    private fun addToolTile(
        @DrawableRes icon: Int,
        label: String,
        active: Boolean = false,
        enabled: Boolean = true,
        onLongClick: (() -> Unit)? = null,
        onClick: () -> Unit
    ) {
        val p = palette
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = dp(72f)
            setPadding(dp(4f), dp(8f), dp(4f), dp(8f))
            background = roundedBg(p.chipBackground, dp(12f).toFloat())
            alpha = if (enabled) 1f else 0.45f
            contentDescription = label
            isActivated = active
            layoutParams = GridLayout.LayoutParams().apply {
                width = 0
                height = GridLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(3f), dp(3f), dp(3f), dp(3f))
            }
            setOnClickListener { if (enabled) onClick() }
            if (onLongClick != null) {
                setOnLongClickListener {
                    onLongClick()
                    true
                }
            }
        }
        tile.addView(ImageView(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(if (active) p.accent else p.icon)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(dp(24f), dp(24f))
        })
        tile.addView(TextView(this).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(p.chipText)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f) }
        })
        moreToolsGrid.addView(tile)
    }

    // ---- AI menu

    private fun buildAiMenuPanel() {
        aiToneGrid.removeAllViews()
        toneOptions.forEach { (action, label) ->
            aiToneGrid.addView(makeMenuChip(label) {
                switchPanel(ActivePanel.KEYBOARD)
                runAiAction(action)
            })
        }
        aiPromptGrid.removeAllViews()
        aiPromptGrid.addView(makeMenuChip(getString(R.string.ime_ai_write_prompt), filled = true, icon = R.drawable.ic_tb_edit) {
            openPromptMode()
        })
        prefs.getCustomPrompts().forEach { preset ->
            aiPromptGrid.addView(makeMenuChip(preset) {
                switchPanel(ActivePanel.KEYBOARD)
                runAiAction(AiAction.CUSTOM_PROMPT, customInstruction = preset)
            })
        }
        aiEngineRow.removeAllViews()
        val current = prefs.activeProvider
        AiProviderType.entries.forEach { type ->
            val selected = type == current
            aiEngineRow.addView(TextView(this).apply {
                text = providerName(type)
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                minHeight = dp(40f)
                setPadding(dp(6f), 0, dp(6f), 0)
                background = roundedBg(if (selected) palette.accent else palette.chipBackground, dp(20f).toFloat())
                setTextColor(if (selected) palette.onAccent else palette.chipText)
                setStartIcon(this, providerIcon(type), if (selected) palette.onAccent else palette.chipText)
                compoundDrawablePadding = dp(4f)
                isSelected = selected
                contentDescription = "Motor: ${providerName(type)}"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3f), dp(3f), dp(3f), dp(3f))
                }
                setOnClickListener {
                    prefs.activeProvider = type
                    showStatus("${providerName(type)} seçildi", autoHideMs = 1500L)
                    buildAiMenuPanel()
                }
            })
        }
    }

    private fun makeMenuChip(
        label: String,
        filled: Boolean = false,
        @DrawableRes icon: Int = 0,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        val p = palette
        text = label
        textSize = 13f
        gravity = Gravity.CENTER
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        minHeight = dp(40f)
        setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
        background = roundedBg(if (filled) p.accent else p.chipBackground, dp(20f).toFloat())
        setTextColor(if (filled) p.onAccent else p.chipText)
        if (icon != 0) {
            setStartIcon(this, icon, if (filled) p.onAccent else p.chipText)
            compoundDrawablePadding = dp(4f)
        }
        layoutParams = GridLayout.LayoutParams().apply {
            width = 0
            height = GridLayout.LayoutParams.WRAP_CONTENT
            columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            setMargins(dp(3f), dp(3f), dp(3f), dp(3f))
        }
        setOnClickListener { onClick() }
    }

    private fun providerName(type: AiProviderType): String = when (type) {
        AiProviderType.GEMINI -> "Gemini"
        AiProviderType.GROQ -> "Groq"
        AiProviderType.OFFLINE -> "Çevrimdışı"
    }

    @DrawableRes
    private fun providerIcon(type: AiProviderType): Int = when (type) {
        AiProviderType.GEMINI -> R.drawable.ic_tb_auto_awesome
        AiProviderType.GROQ -> R.drawable.ic_tb_bolt
        AiProviderType.OFFLINE -> R.drawable.ic_tb_cloud_off
    }

    // =============================================================================== prompt mode

    private fun openPromptMode() {
        closeEmojiSearchMode()
        closeStickerSearchMode()
        isPromptMode = true
        promptBuffer.setLength(0)
        switchPanel(ActivePanel.KEYBOARD)
        keyboardView.page = KeyboardPage.LETTERS
        clearSuggestions()
        updateViewGating()
        refreshPromptDisplay()
        refreshStrip()
        updateAutoCapitalization()
    }

    private fun closePromptMode() {
        if (!isPromptMode) return
        isPromptMode = false
        promptBuffer.setLength(0)
        restoreFieldPage()
        updateViewGating()
        refreshStrip()
        updateAutoCapitalization()
    }

    /** Number/phone fields go back to their own page after a buffer mode borrowed the letters. */
    private fun restoreFieldPage() {
        if (!::keyboardView.isInitialized) return
        val page = initialPageFor(currentEditorInfo)
        if (page != KeyboardPage.LETTERS) keyboardView.page = page
    }

    private fun refreshPromptDisplay() {
        promptInputDisplay.text = if (promptBuffer.isEmpty()) "" else "$promptBuffer|"
    }

    private fun runPromptFromBuffer() {
        val instruction = promptBuffer.toString().trim()
        if (instruction.isEmpty()) {
            showStatus("Önce bir komut yazın veya yapay zekâ menüsünden bir şablon seçin.")
            return
        }
        closePromptMode()
        runAiAction(AiAction.CUSTOM_PROMPT, customInstruction = instruction)
    }

    // =============================================================================== AI actions

    /** Returns false (and shows a tappable hint) when the active cloud provider has no API key. */
    private fun ensureProviderReady(): Boolean {
        val provider = prefs.activeProvider
        val missing = when (provider) {
            AiProviderType.GEMINI -> prefs.geminiApiKey.isBlank()
            AiProviderType.GROQ -> prefs.groqApiKey.isBlank()
            else -> false
        }
        if (!missing) return true
        showStatus(
            "✦ ${providerName(provider)} anahtarı yok — ayarlamak için dokunun",
            autoHideMs = 6000L,
            action = { openSettings(MainActivity.SECTION_AI_KEYS, provider.id) }
        )
        return false
    }

    private fun runAiAction(action: AiAction, customInstruction: String = "") {
        if (isPasswordField) return
        val ic = currentInputConnection ?: return
        if (!ensureProviderReady()) return
        val selected = ic.getSelectedText(0)?.toString().orEmpty()
        val isSelection = selected.isNotBlank()
        val selectionStart = if (isSelection && selStart >= 0) minOf(selStart, selEnd) else -1
        val targetText = if (isSelection) selected else extractFullFieldText()

        if (targetText.isBlank() && action != AiAction.CUSTOM_PROMPT) {
            showStatus("Önce bir metin yazın veya seçin.")
            return
        }
        if (targetText.length > MAX_AI_INPUT) {
            showStatus("Lütfen daha kısa bir bölüm seçin (en fazla $MAX_AI_INPUT karakter).", autoHideMs = 4000L)
            return
        }

        cancelPrediction()
        activeAiJob?.cancel()
        val provider = prefs.activeProvider
        showStatus("${providerName(provider)} · ${action.label}…", isLoading = true)
        val editor = editorKey()

        activeAiJob = serviceScope.launch {
            val result = try {
                aiRouter.execute(AiRequest(action = action, inputText = targetText, customInstruction = customInstruction))
            } catch (t: Throwable) {
                t.rethrowIfCancellation()
                AiResult.Error("Beklenmeyen hata: ${t.localizedMessage.orEmpty()}")
            }
            when (result) {
                is AiResult.Success -> {
                    if (editor != editorKey() || !inputViewActive) {
                        hideStatus()
                        return@launch
                    }
                    val applied = replaceFieldText(result.outputText, targetText, isSelection, selectionStart)
                    if (applied) {
                        val note = result.note ?: "${providerName(result.providerUsed)} uygulandı"
                        showStatus("$note · geri almak için dokunun", autoHideMs = 4000L, action = { performUndo() })
                    } else {
                        showStatus("Metin değişti, uygulanmadı", autoHideMs = 3000L)
                    }
                }
                is AiResult.Error -> showAiError(result)
            }
        }
    }

    private fun showAiError(error: AiResult.Error) {
        val code = error.code
        if (code == 401 || code == 403) {
            val provider = prefs.activeProvider
            showStatus(
                "${error.message} — anahtarı kontrol etmek için dokunun",
                autoHideMs = 6000L,
                action = { openSettings(MainActivity.SECTION_AI_KEYS, provider.id) }
            )
        } else {
            showStatus(error.message, autoHideMs = 4500L)
        }
    }

    /** Whole field text (or partial text that is longer than [MAX_AI_INPUT], which callers reject). */
    private fun extractFullFieldText(): String {
        val ic = currentInputConnection ?: return ""
        val extracted = ic.getExtractedText(ExtractedTextRequest(), 0)
        val text = extracted?.text
        if (text != null && extracted.startOffset == 0) return text.toString()
        val before = ic.getTextBeforeCursor(MAX_AI_INPUT + 1, 0)?.toString().orEmpty()
        val after = ic.getTextAfterCursor(MAX_AI_INPUT + 1, 0)?.toString().orEmpty()
        return before + after
    }

    /**
     * Replaces the original text with the AI result, but only if the field still contains exactly
     * what was sent (the user may have kept typing while the request was running).
     */
    private fun replaceFieldText(
        newText: String,
        originalText: String,
        wasSelectionOnly: Boolean,
        selectionStart: Int
    ): Boolean {
        val ic = currentInputConnection ?: return false
        if (wasSelectionOnly) {
            val currentSelection = ic.getSelectedText(0)?.toString()
            if (currentSelection != originalText) return false
            val start = if (selectionStart >= 0) selectionStart else minOf(selStart, selEnd).coerceAtLeast(0)
            ic.beginBatchEdit()
            try {
                ic.commitText(newText, 1)
            } finally {
                ic.endBatchEdit()
            }
            expectCursorAt(start + newText.length)
            lastUndoSnapshot = UndoSnapshot(originalText, newText, wasSelectionOnly = true, start = start)
        } else {
            if (extractFullFieldText() != originalText) return false
            ic.beginBatchEdit()
            try {
                ic.setSelection(0, originalText.length)
                ic.commitText(newText, 1)
            } finally {
                ic.endBatchEdit()
            }
            expectCursorAt(newText.length)
            lastUndoSnapshot = UndoSnapshot(originalText, newText, wasSelectionOnly = false, start = 0)
        }
        keystrokeSerial++
        lastSwipedWord = null
        lastAutoFix = null
        clearSuggestions()
        updateAutoCapitalization()
        return true
    }

    private fun performUndo() {
        val snapshot = lastUndoSnapshot
        if (snapshot == null) {
            showStatus("Geri alınacak bir yapay zekâ değişikliği yok", autoHideMs = 1800L)
            return
        }
        val ic = currentInputConnection ?: return
        val full = extractFullFieldText()
        val stillThere = if (snapshot.wasSelectionOnly) {
            full.regionMatches(snapshot.start, snapshot.insertedText, 0, snapshot.insertedText.length)
        } else {
            full == snapshot.insertedText
        }
        if (!stillThere) {
            lastUndoSnapshot = null
            showStatus("Metin değişti, geri alınamadı", autoHideMs = 2500L)
            return
        }
        ic.beginBatchEdit()
        try {
            ic.setSelection(snapshot.start, snapshot.start + snapshot.insertedText.length)
            ic.commitText(snapshot.originalText, 1)
        } finally {
            ic.endBatchEdit()
        }
        expectCursorAt(snapshot.start + snapshot.originalText.length)
        keystrokeSerial++
        lastUndoSnapshot = null
        clearSuggestions()
        showStatus("Önceki metin geri yüklendi", autoHideMs = 1500L)
    }

    // =============================================================================== KDE Connect

    private fun sendTextToPcViaKdeConnect(silentClipboardOnly: Boolean) {
        if (isPasswordField) return
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)?.toString().orEmpty()
        val text = if (selected.isNotBlank()) selected else extractFullFieldText()
        if (text.isBlank()) {
            showStatus("Bilgisayara göndermek için önce bir metin yazın veya seçin.")
            return
        }
        sendSpecificTextToPc(text, silentClipboardOnly)
    }

    private fun sendSpecificTextToPc(text: String, silentClipboardOnly: Boolean) {
        if (text.isBlank()) return
        if (silentClipboardOnly) {
            // Only the silent mode touches the global clipboard (KDE Connect clipboard sync pushes it).
            clipboardManager?.setPrimaryClip(ClipData.newPlainText("iKey AI", text))
            showStatus("Panoya kopyalandı (KDE Connect eşitler)", autoHideMs = 2000L)
            return
        }
        val kdeIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            setPackage(KDE_CONNECT_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            if (kdeIntent.resolveActivity(packageManager) != null) {
                startActivity(kdeIntent)
                showStatus("KDE Connect ile bilgisayara gönderiliyor…", autoHideMs = 2000L)
            } else {
                val chooser = Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    },
                    "Bilgisayara gönder"
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                startActivity(chooser)
            }
        } catch (e: Exception) {
            showStatus("KDE Connect açılamadı", autoHideMs = 2500L)
        }
    }

    private fun openSettings(section: String? = null, provider: String? = null) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (section != null) putExtra(MainActivity.EXTRA_OPEN_SECTION, section)
            if (provider != null) putExtra(MainActivity.EXTRA_PROVIDER, provider)
        }
        try {
            startActivity(intent)
            requestHideSelf(0)
        } catch (e: Exception) {
            showStatus("Ayarlar açılamadı", autoHideMs = 2000L)
        }
    }

    // =============================================================================== voice

    private fun onMicTapped() {
        if (voiceEngine.isRecording) {
            finishVoiceRecording(translateToEnglish = false)
            return
        }
        if (voiceJob?.isActive == true) {
            showStatus("Ses yazıya çevriliyor, lütfen bekleyin…", isLoading = true)
            return
        }
        startVoiceRecording()
    }

    private fun startVoiceRecording() {
        if (isPasswordField) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            showStatus(
                "Mikrofon izni gerekli — izin vermek için dokunun",
                autoHideMs = 6000L,
                action = { openSettings(MainActivity.SECTION_MIC_PERMISSION) }
            )
            return
        }
        if (prefs.groqApiKey.isBlank()) {
            showStatus(
                "Sesle yazma için Groq anahtarı gerekli — ayarlamak için dokunun",
                autoHideMs = 6000L,
                action = { openSettings(MainActivity.SECTION_AI_KEYS, AiProviderType.GROQ.id) }
            )
            return
        }
        val result = voiceEngine.startRecording()
        if (result.isFailure) {
            showStatus(result.exceptionOrNull()?.message ?: "Mikrofon başlatılamadı.", autoHideMs = 4000L)
            return
        }
        closePromptMode()
        closeEmojiSearchMode()
        closeStickerSearchMode()
        switchPanel(ActivePanel.KEYBOARD)
        hideStatus(immediate = true)
        voiceUiActive = true
        tvVoiceStatus.text = getString(R.string.ime_voice_listening)
        refreshStrip()
    }

    private fun stopVoiceUi(discard: Boolean) {
        if (discard && ::voiceEngine.isInitialized) voiceEngine.stopAndDiscard()
        if (voiceUiActive) {
            voiceUiActive = false
            refreshStrip()
        }
    }

    private fun finishVoiceRecording(translateToEnglish: Boolean) {
        // A second tap after the first one already stopped the recorder must not lose the dictation.
        if (!voiceEngine.isRecording) return
        voiceUiActive = false
        refreshStrip()
        showStatus(
            if (translateToEnglish) "Ses İngilizceye çevriliyor…" else "Ses yazıya çevriliyor…",
            isLoading = true
        )
        val language = keyboardView.language.code
        val editor = editorKey()
        voiceJob = serviceScope.launch {
            val result = try {
                voiceEngine.stopAndTranscribe(translateToEnglish = translateToEnglish, language = language)
            } catch (t: Throwable) {
                t.rethrowIfCancellation()
                AiResult.Error("Ses çevrilemedi: ${t.localizedMessage.orEmpty()}")
            }
            when (result) {
                is AiResult.Success -> {
                    val ic = currentInputConnection
                    if (ic == null || editor != editorKey()) {
                        showStatus("Alan değişti, metin eklenmedi", autoHideMs = 2500L)
                        return@launch
                    }
                    val before = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
                    val prefix = if (before.isNotEmpty() && !before.last().isWhitespace()) " " else ""
                    commitPlainText(prefix + result.outputText)
                    showStatus(
                        if (translateToEnglish) "İngilizce metin eklendi" else "Ses yazıya eklendi",
                        autoHideMs = 1800L
                    )
                    updateAutoCapitalization()
                    updateSuggestions()
                }
                is AiResult.Error -> showAiError(result)
            }
        }
    }

    // =============================================================================== small helpers

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun roundedBg(color: Int, radiusPx: Float): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusPx
    }

    private fun ovalBg(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    /** 18dp tinted start icon for a TextView (icons are white vectors tinted at runtime). */
    private fun setStartIcon(view: TextView, @DrawableRes icon: Int, tint: Int) {
        val drawable = ContextCompat.getDrawable(this, icon)?.mutate() ?: return
        val size = dp(18f)
        drawable.setBounds(0, 0, size, size)
        drawable.setTint(tint)
        view.setCompoundDrawablesRelative(drawable, null, null, null)
    }

    companion object {
        private const val BEFORE_CONTEXT = 64
        private const val BACKSPACE_CONTEXT = 48
        private const val WORD_DELETE_CONTEXT = 64
        private const val PREDICTION_CONTEXT = 140
        private const val PREDICTION_DEBOUNCE_MS = 1500L
        private const val DOUBLE_SPACE_WINDOW_MS = 1100L
        private const val DEFERRED_UPDATE_MS = 90L
        private const val SELECTION_UPDATE_MS = 40L
        private const val STATUS_FADE_MS = 160L
        private const val MAX_PENDING_EDITS = 32
        private const val MAX_AI_INPUT = 4000
        private const val THUMB_PX = 192
        private const val ONLINE_THUMB_PX = 256
        private const val THUMB_CACHE_BYTES = 6 * 1024 * 1024
        private const val KDE_CONNECT_PACKAGE = "org.kde.kdeconnect_tp"
        /** ClipDescription.EXTRA_IS_SENSITIVE (API 33), as a literal so it also works on older APIs. */
        private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

        private val WORD_END_PUNCTUATION = setOf('.', ',', '!', '?', ';', ':')
        private const val SENTENCE_END_CHARS = ".!?…"
        private const val OPENING_CHARS = "([{\"'@#/«“‘¿¡"

        /** Plain-text variations allowed to reach the cloud predictor. */
        private val CLOUD_VARIATIONS = setOf(
            InputType.TYPE_TEXT_VARIATION_NORMAL,
            InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
            InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE,
            InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT
        )
    }
}
