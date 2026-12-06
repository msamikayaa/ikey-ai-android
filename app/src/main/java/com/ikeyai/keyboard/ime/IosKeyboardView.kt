package com.ikeyai.keyboard.ime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.ikeyai.keyboard.R
import com.ikeyai.keyboard.data.GlideGesture
import com.ikeyai.keyboard.data.GlideKeyMap
import com.ikeyai.keyboard.data.KeyboardHeightMode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Canvas keyboard. MODERN style follows Gboard (flat keys, tinted function keys, pill-shaped
 * ?123 / action keys, vector icons); IOS style keeps the classic look (key shadow, text return key).
 *
 * Layout model: one "pitch unit" = one letter key cell. A key's visible rect is its cell minus the
 * horizontal gap; its hit box is the whole cell, extended to the view edges for the first/last key of
 * a row and up/down to the view edges for the first/last row, so taps in gaps and padding always land
 * on the nearest key.
 */
class IosKeyboardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onText(text: String)
        fun onBackspace()
        fun onReturn()
        fun onSpace()
        fun onLanguageSwitch()
        fun onCursorMove(delta: Int)
        /**
         * A finished glide: the full touch path, the letter-key geometry it was drawn on (null if
         * unavailable) and the letter keys passed, in order.
         */
        fun onSwipeWord(gesture: GlideGesture, keyMap: GlideKeyMap?, visitedKeys: List<String>, capitalized: Boolean)

        /** The glide so far, every ~[GLIDE_PROGRESS_MS] while the finger moves (live preview). */
        fun onGlideProgress(gesture: GlideGesture, keyMap: GlideKeyMap?, capitalized: Boolean) {}

        /** [KeyType.EMOJI] tapped, or the emoji item of the comma long-press panel chosen. */
        fun onEmojiKey() {}

        /** Long-press on the language key, or long-press on space without moving. */
        fun onShowInputMethodPicker() {}

        /** Backspace auto-repeat after ~20 repeats, or a swipe to the left that started on backspace. */
        fun onDeleteWord() {}

        /** The view switched page by itself (?123 / ABC / =\< / *#). */
        fun onPageChanged(page: KeyboardPage) {}

        /** Gear item of the comma long-press panel (Gboard). */
        fun onOpenSettings() {}

        /** One-handed item of the comma long-press panel (Gboard). */
        fun onToggleOneHanded() {}
    }

    var listener: Listener? = null

    var language: KeyboardLanguage = KeyboardLanguage.TR
        set(value) {
            if (field != value) {
                field = value
                rebuildLayout()
            }
        }

    var page: KeyboardPage = KeyboardPage.LETTERS
        set(value) {
            if (field != value) {
                field = value
                rebuildLayout()
            }
        }

    var shiftState: ShiftState = ShiftState.OFF
        set(value) {
            if (field != value) {
                field = value
                invalidate()
                accessibilityHelper.invalidateRoot()
            }
        }

    /** Text of the return key in IOS style; also used when no icon is available. */
    var returnLabel: String = "gönder"
        set(value) {
            if (field != value) {
                field = value
                rebuildLayout()
            }
        }

    /** Decides the return key icon (MODERN) and its TalkBack description. */
    var returnAction: ReturnAction = ReturnAction.ENTER
        set(value) {
            if (field != value) {
                field = value
                invalidate()
                accessibilityHelper.invalidateRoot()
            }
        }

    var fieldVariant: FieldVariant = FieldVariant.TEXT
        set(value) {
            if (field != value) {
                field = value
                rebuildLayout()
            }
        }

    var numberHintsEnabled: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                rebuildLayout()
            }
        }

    /** Turkish letter layout: Gboard QWERTY (default) or the 12-column Turkish Q. */
    var turkishLayout: TurkishLayout = TurkishLayout.QWERTY
        set(value) {
            if (field != value) {
                field = value
                rebuildLayout()
            }
        }

    var palette: KeyboardPalette = KeyboardPalette.ModernLight
        set(value) {
            if (field == value) return
            val styleChanged = field.style != value.style
            field = value
            applyPalette()
            if (styleChanged) layoutKeys()
            invalidate()
        }

    /** All key dimensions. The view's height is always [desiredHeightPx]. */
    var geometry: KeyboardGeometry = KeyboardGeometry.of(KeyboardHeightMode.NORMAL, false, KeyboardStyle.MODERN)
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            layoutKeys()
            invalidate()
        }

    var hapticEnabled: Boolean = true

    /** 1 = Hafif, 2 = Orta (system keyboard haptic), 3 = Güçlü. */
    var hapticStrength: Int = 2
    var soundEnabled: Boolean = false
    var keyPopupEnabled: Boolean = true
    var swipeTypingEnabled: Boolean = true
        set(value) {
            field = value
            if (!value && (glideCandidate || isGliding)) {
                clearGlide()
                invalidate()
            }
        }

    private class Key(val spec: KeySpec, val row: Int, val id: Int) {
        /** Visible key shape. */
        val rect = RectF()

        /** Touch target: the whole cell. */
        val hit = RectF()
        var kind = 0
        var pill = false

        /** Letter key that takes part in swipe typing. */
        var glideKey = false
        var lower: String = spec.label
        var upper: String = spec.label
        var outputUpper: String = spec.output
        var labelPxLower = 0f
        var labelPxUpper = 0f
        var previewPxLower = 0f
        var previewPxUpper = 0f
    }

    private var rows: List<List<KeySpec>> = emptyList()
    private val keys = ArrayList<Key>(48)
    private var pageUnits = 10f
    /** Width of one pitch unit in px (one letter cell incl. gap); set by layoutKeys. */
    private var unitPx = 0f

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    // Pixel sizes derived from [geometry] in layoutKeys().
    private var cornerPx = 0f
    private var letterPx = 0f
    private var functionPx = 0f
    private var spacePx = 0f
    private var hintPx = 0f
    private var iconPx = 0f
    private var previewCornerPx = 0f
    private var edgePx = 0f

    private val shadowDy = dp(1.2f)
    private val hintInsetRight = dp(4f)
    private val hintInsetTop = dp(3f)
    private val popupMaxAbove = dp(MAX_POPUP_ABOVE_DP)
    private val trackpadStartPx = dp(12f)
    private val trackpadStepPx = dp(10f)
    private val altPad = dp(4f)
    private val altSelectionRadius = dp(8f)
    private val altSelectionInset = dp(1f)

    // Paints, paths and rects: all preallocated, onDraw never allocates.
    private val regularTypeface: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private val mediumTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val letterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = regularTypeface
    }
    private val functionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = mediumTypeface
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = regularTypeface
    }
    private val smallLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = mediumTypeface
    }
    private val popupPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val popupStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val popupTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = regularTypeface
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(5f)
    }
    private val trailWidthPx = dp(6f)
    private val tmpRect = RectF()
    private val previewRect = RectF()
    private val a11yBounds = Rect()

    // Icons, loaded and tinted once per palette.
    private var icShift: Drawable? = null
    private var icShiftFilled: Drawable? = null
    private var icShiftLock: Drawable? = null
    private var icBackspace: Drawable? = null
    private var icLanguage: Drawable? = null
    private var icEmoji: Drawable? = null
    private var icEmojiPopup: Drawable? = null
    private var icEmojiPopupSelected: Drawable? = null
    private var icSettingsPopup: Drawable? = null
    private var icSettingsPopupSelected: Drawable? = null
    private var icOneHandedPopup: Drawable? = null
    private var icOneHandedPopupSelected: Drawable? = null
    private var icLanguagePopup: Drawable? = null
    private var icLanguagePopupSelected: Drawable? = null
    private val icReturn = arrayOfNulls<Drawable>(ReturnAction.entries.size)
    private var accentPressed = 0

    private val trackpadLabel: String = context.getString(R.string.kb_trackpad_label)

    // Feedback
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
    private val hasVibrator: Boolean by lazy(LazyThreadSafetyMode.NONE) { vibrator?.hasVibrator() == true }
    private val lightEffect: VibrationEffect by lazy(LazyThreadSafetyMode.NONE) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
        } else {
            VibrationEffect.createOneShot(12L, 70)
        }
    }
    private val strongEffect: VibrationEffect by lazy(LazyThreadSafetyMode.NONE) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
        } else {
            VibrationEffect.createOneShot(22L, 180)
        }
    }

    /** VibrationAttributes (API 33+), kept untyped so older runtimes never resolve the class. */
    private var touchVibrationAttributes: Any? = null
    private var soundSettingReadAt = 0L
    private var systemSoundsEnabled = true
    private val handler = Handler(Looper.getMainLooper())

    // Touch state
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    /** Pointer holding Shift while another key is typed (chord). */
    private var shiftPointerId = MotionEvent.INVALID_POINTER_ID
    private var typedWhileShiftHeld = false
    private var pressedKey: Key? = null
    private var downKey: Key? = null
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastShiftTapTime = 0L
    private var backspaceRepeats = 0

    // Space-bar trackpad
    private var isTrackpadActive = false
    private var trackpadLastX = 0f

    // Long-press alternates panel
    private var altKey: Key? = null
    private var altCount = 0
    private var altSelected = -1
    private val altPanel = RectF()
    private val altRects = Array(MAX_ALTERNATES) { RectF() }
    private val altTexts = arrayOfNulls<String>(MAX_ALTERNATES)
    private val altSizes = FloatArray(MAX_ALTERNATES)
    private val altWidths = FloatArray(MAX_ALTERNATES)
    private val altKinds = IntArray(MAX_ALTERNATES)
    private val altValues = arrayOfNulls<String>(MAX_ALTERNATES)

    // Swipe typing. glidePoints is a bounded ring buffer (trail only shows the last GLIDE_TRAIL_MS).
    private var glideCandidate = false
    private var isGliding = false
    private var glideStartedCapitalized = false
    private val glideVisited = ArrayList<String>(32)
    private val glideXs = FloatArray(GLIDE_POINTS)
    private val glideYs = FloatArray(GLIDE_POINTS)
    private val glideTimes = LongArray(GLIDE_POINTS)
    private var glideHead = 0
    private var glideCount = 0

    // Full glide path for the decoder (the ring buffer above only feeds the trail).
    private val glidePathXs = FloatArray(GLIDE_PATH_MAX)
    private val glidePathYs = FloatArray(GLIDE_PATH_MAX)
    private var glidePathCount = 0
    private var lastGlideProgressAt = 0L

    /** Letter-key centres of the current letters page, rebuilt with the layout. */
    private var glideKeyMap: GlideKeyMap? = null

    private val backspaceRepeatRunnable = object : Runnable {
        override fun run() {
            val key = pressedKey ?: return
            if (key.spec.type != KeyType.BACKSPACE) return
            backspaceRepeats++
            if (backspaceRepeats > WORD_DELETE_AFTER_REPEATS) {
                handler.postDelayed(this, WORD_DELETE_INTERVAL_MS)
                performHapticTick()
                listener?.onDeleteWord()
            } else {
                val delay = (BACKSPACE_FIRST_INTERVAL_MS - (backspaceRepeats - 1) * BACKSPACE_ACCEL_STEP_MS)
                    .coerceAtLeast(BACKSPACE_MIN_INTERVAL_MS)
                handler.postDelayed(this, delay)
                if (backspaceRepeats % 2 == 0) performKeyFeedback(KeyType.BACKSPACE)
                listener?.onBackspace()
            }
        }
    }

    private val longPressRunnable = Runnable {
        val key = pressedKey ?: return@Runnable
        if (isGliding || isTrackpadActive || altCount > 0) return@Runnable
        when (key.spec.type) {
            KeyType.CHARACTER -> if (key.spec.alternates.isNotEmpty()) showAlternates(key)
            KeyType.SPACE -> if (page == KeyboardPage.NUMPAD || page == KeyboardPage.PHONE) {
                pressedKey = null
                downKey = null
                performHapticTick()
                invalidate()
                listener?.onShowInputMethodPicker()
            } else {
                // Gboard: long-press on space chooses the language (or another keyboard).
                // The panel grows leftwards from the space bar, so this reads "Türkçe English ⌨".
                // The other language is preselected: long-press + release switches language.
                val other = if (language == KeyboardLanguage.TR) KeyboardLanguage.EN else KeyboardLanguage.TR
                val items = listOf(
                    KeyboardLayouts.ALT_IME_PICKER,
                    KeyboardLayouts.languageAlternate(KeyboardLanguage.EN),
                    KeyboardLayouts.languageAlternate(KeyboardLanguage.TR)
                )
                showAlternates(key, items, initialSelection = items.indexOf(KeyboardLayouts.languageAlternate(other)))
            }
            KeyType.LANGUAGE_SWITCH -> {
                // Consumed: releasing the finger must not type a space / switch language.
                pressedKey = null
                downKey = null
                performHapticTick()
                invalidate()
                listener?.onShowInputMethodPicker()
            }
            else -> Unit
        }
    }

    private val accessibilityHelper = KeyAccessibilityHelper()

    init {
        isClickable = true
        isFocusable = false
        isSoundEffectsEnabled = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // Hardware-accelerated shadows on shapes need API 28; older devices get a 1dp outline.
            popupPaint.setShadowLayer(dp(4f), 0f, dp(1.5f), POPUP_SHADOW_COLOR)
        }
        ViewCompat.setAccessibilityDelegate(this, accessibilityHelper)
        applyPalette()
        rebuildLayout()
    }

    // ---- Public API ---------------------------------------------------------------------------

    /** Height of the keys area for the current geometry and page; equals the measured height. */
    fun desiredHeightPx(): Int {
        val rowCount = if (rows.isEmpty()) 4 else rows.size
        return ceil(dp(geometry.keysAreaHeightDp(rowCount))).toInt()
    }

    /** Stops key repeat, long-press, trackpad, popups and swipe; the current gesture is dropped. */
    fun cancelTouches() {
        resetTouchState()
        invalidate()
    }

    // ---- Layout -------------------------------------------------------------------------------

    private fun rebuildLayout() {
        resetTouchState()
        val oldRowCount = rows.size
        rows = KeyboardLayouts.getRows(language, page, returnLabel, fieldVariant, numberHintsEnabled, turkishLayout)
        keys.clear()
        var id = 0
        for (r in rows.indices) {
            for (spec in rows[r]) {
                keys.add(Key(spec, r, id))
                id++
            }
        }
        var widest = 0f
        for (row in rows) {
            var units = 0f
            for (spec in row) units += spec.weight
            widest = max(widest, units)
        }
        pageUnits = if (widest > 0f) widest else 10f
        if (oldRowCount != rows.size) requestLayout()
        layoutKeys()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val targetWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            resources.displayMetrics.widthPixels
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        setMeasuredDimension(targetWidth, desiredHeightPx())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutKeys()
    }

    /** Recomputes pixel sizes, key rects, hit boxes and cached label sizes. Never runs in onDraw. */
    private fun layoutKeys() {
        val g = geometry
        val scale = KeyboardGeometry.labelScale(context)
        cornerPx = dp(g.cornerRadiusDp)
        letterPx = dp(g.letterLabelDp) * scale
        functionPx = dp(g.functionLabelDp) * scale
        spacePx = dp(g.spaceLabelDp) * scale
        hintPx = dp(g.hintLabelDp) * scale
        iconPx = dp(g.iconSizeDp)
        previewCornerPx = dp(g.previewCornerDp)
        edgePx = dp(g.edgePaddingDp)
        hintPaint.textSize = hintPx
        smallLabelPaint.textSize = hintPx
        refreshKeyLabels()

        val viewWidth = width
        if (viewWidth <= 0 || keys.isEmpty()) {
            accessibilityHelper.invalidateRoot()
            return
        }
        val viewHeight = max(height, desiredHeightPx()).toFloat()
        val keyHeight = dp(g.keyHeightDp)
        val rowGap = dp(g.rowGapDp)
        val topPadding = dp(g.topPaddingDp)
        val pitch = (viewWidth - 2f * edgePx) / pageUnits
        unitPx = pitch
        val lastRow = rows.lastIndex
        var index = 0
        for (r in rows.indices) {
            val row = rows[r]
            val rowTop = topPadding + r * (keyHeight + rowGap)
            val rowBottom = rowTop + keyHeight
            val hitTop = if (r == 0) 0f else rowTop - rowGap / 2f
            val hitBottom = if (r == lastRow) viewHeight else rowBottom + rowGap / 2f
            val gap = dp(if (row.size >= DENSE_ROW_KEYS) g.keyGapDenseDp else g.keyGapDp)
            var rowUnits = 0f
            for (spec in row) rowUnits += spec.weight
            var x = edgePx + (pageUnits - rowUnits) * pitch / 2f
            for (c in row.indices) {
                val key = keys[index++]
                val cellRight = x + key.spec.weight * pitch
                key.rect.set(x + gap / 2f, rowTop, cellRight - gap / 2f, rowBottom)
                key.hit.set(
                    if (c == 0) 0f else x,
                    hitTop,
                    if (c == row.lastIndex) viewWidth.toFloat() else cellRight,
                    hitBottom
                )
                key.pill = key.spec.type == KeyType.RETURN ||
                    (key.spec.type == KeyType.MODE_SWITCH && r == lastRow && c == 0)
                measureKeyLabels(key)
                x = cellRight
            }
        }
        glideKeyMap = buildGlideKeyMap(pitch, keyHeight + rowGap)
        accessibilityHelper.invalidateRoot()
    }

    /** Centres of the swipe-able letter keys; null outside the letters page. */
    private fun buildGlideKeyMap(keyWidth: Float, rowPitch: Float): GlideKeyMap? {
        if (page != KeyboardPage.LETTERS) return null
        val letters = keys.filter { it.glideKey }
        if (letters.size < 2) return null
        val chars = CharArray(letters.size) { letters[it].spec.output[0].lowercaseChar() }
        val xs = FloatArray(letters.size) { letters[it].rect.centerX() }
        val ys = FloatArray(letters.size) { letters[it].rect.centerY() }
        return GlideKeyMap(chars, xs, ys, keyWidth, rowPitch)
    }

    /** Display strings, colour kind and swipe eligibility; independent of the view size. */
    private fun refreshKeyLabels() {
        val lettersPage = page == KeyboardPage.LETTERS
        val numeric = page == KeyboardPage.NUMPAD || page == KeyboardPage.PHONE
        val modern = palette.style == KeyboardStyle.MODERN
        val lastRow = rows.lastIndex
        for (key in keys) {
            val spec = key.spec
            key.kind = when (spec.type) {
                KeyType.RETURN -> KIND_ACTION
                // Gboard draws the "12/34" key of the symbol pages like a letter key.
                KeyType.MODE_SWITCH -> if (isNumpadKey(spec)) KIND_LETTER else KIND_FUNCTION
                KeyType.SHIFT, KeyType.BACKSPACE, KeyType.LANGUAGE_SWITCH -> KIND_FUNCTION
                KeyType.SPACE -> if (numeric) KIND_FUNCTION else KIND_LETTER
                KeyType.EMOJI -> KIND_LETTER
                KeyType.CHARACTER -> when {
                    numeric -> if (isDigits(spec.label)) KIND_LETTER else KIND_FUNCTION
                    key.row == lastRow -> KIND_FUNCTION // , . (or @ /) next to the space bar
                    else -> KIND_LETTER
                }
            }
            key.glideKey = lettersPage && spec.type == KeyType.CHARACTER && isSingleLetter(spec.output)
            when (spec.type) {
                KeyType.CHARACTER -> {
                    key.lower = spec.label
                    key.upper = if (lettersPage && isSingleLetter(spec.label)) language.uppercaseChar(spec.label) else spec.label
                    key.outputUpper = if (lettersPage && isSingleLetter(spec.output)) {
                        language.uppercaseChar(spec.output)
                    } else {
                        spec.output
                    }
                }
                KeyType.SPACE -> {
                    key.lower = when {
                        numeric || modern -> spec.label
                        language == KeyboardLanguage.TR -> IOS_SPACE_LABEL_TR
                        else -> IOS_SPACE_LABEL_EN
                    }
                    key.upper = key.lower
                    key.outputUpper = spec.output
                }
                else -> {
                    key.lower = spec.label
                    key.upper = spec.label
                    key.outputUpper = spec.output
                }
            }
        }
    }

    private fun measureKeyLabels(key: Key) {
        val rect = key.rect
        when (key.spec.type) {
            KeyType.CHARACTER -> {
                val base = if (isSingleCodePoint(key.lower)) letterPx else functionPx
                val avail = rect.width() - dp(4f)
                key.labelPxLower = fitTextSize(letterPaint, key.lower, base, avail)
                key.labelPxUpper = if (key.upper == key.lower) {
                    key.labelPxLower
                } else {
                    fitTextSize(letterPaint, key.upper, base, avail)
                }
                val previewAvail = max(rect.width() + dp(12f), dp(40f)) - dp(8f)
                key.previewPxLower = fitTextSize(popupTextPaint, key.lower, base * 1.3f, previewAvail)
                key.previewPxUpper = if (key.upper == key.lower) {
                    key.previewPxLower
                } else {
                    fitTextSize(popupTextPaint, key.upper, base * 1.3f, previewAvail)
                }
            }
            KeyType.SPACE -> {
                val numeric = page == KeyboardPage.NUMPAD || page == KeyboardPage.PHONE
                val base = when {
                    numeric -> functionPx * 1.2f
                    palette.style == KeyboardStyle.MODERN -> spacePx
                    else -> functionPx
                }
                key.labelPxLower = fitTextSize(letterPaint, key.lower, base, rect.width() - dp(12f))
                key.labelPxUpper = key.labelPxLower
            }
            KeyType.MODE_SWITCH, KeyType.RETURN -> {
                key.labelPxLower = if (key.lower.contains('\n')) {
                    // Two-line "12/34": both lines must fit the key height and width.
                    val longest = key.lower.split('\n').maxByOrNull { it.length }.orEmpty()
                    val base = min(functionPx * 0.82f, rect.height() / 2.7f)
                    fitTextSize(functionPaint, longest, base, rect.width() - dp(8f))
                } else {
                    fitTextSize(functionPaint, key.lower, functionPx, rect.width() - dp(10f))
                }
                key.labelPxUpper = key.labelPxLower
            }
            KeyType.SHIFT, KeyType.BACKSPACE, KeyType.LANGUAGE_SWITCH, KeyType.EMOJI -> {
                key.labelPxLower = 0f
                key.labelPxUpper = 0f
            }
        }
    }

    private fun fitTextSize(paint: Paint, text: String, base: Float, maxWidth: Float): Float {
        if (text.isEmpty() || maxWidth <= 0f) return base
        paint.textSize = base
        val measured = paint.measureText(text)
        return if (measured <= maxWidth) base else base * maxWidth / measured
    }

    // ---- Drawing ------------------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Bounded to the view rect: with clipChildren=false the popups may draw above, the background not.
        fillPaint.color = palette.keyboardBackground
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fillPaint)

        for (i in keys.indices) drawKey(canvas, keys[i])

        when {
            isGliding -> drawGlideTrail(canvas)
            altCount > 0 -> drawAlternates(canvas)
            else -> {
                val active = pressedKey
                if (active != null && keyPopupEnabled && !isTrackpadActive &&
                    active.spec.type == KeyType.CHARACTER
                ) {
                    drawPreview(canvas, active)
                }
            }
        }
    }

    private fun drawKey(canvas: Canvas, key: Key) {
        val p = palette
        val modern = p.style == KeyboardStyle.MODERN
        val type = key.spec.type
        val pressed = (key === pressedKey && !isGliding) ||
            (type == KeyType.SHIFT && shiftPointerId != MotionEvent.INVALID_POINTER_ID)

        val fill: Int
        val labelColor: Int
        if (type == KeyType.SHIFT && shiftState == ShiftState.CAPS_LOCK && modern) {
            fill = if (pressed) accentPressed else p.accent
            labelColor = p.onAccent
        } else if (type == KeyType.SHIFT && shiftState != ShiftState.OFF && !modern) {
            fill = if (pressed) p.letterKeyPressed else p.letterKey
            labelColor = p.letterLabel
        } else {
            when (key.kind) {
                KIND_ACTION -> {
                    fill = if (pressed) p.actionKeyPressed else p.actionKey
                    labelColor = p.actionLabel
                }
                KIND_FUNCTION -> {
                    fill = if (pressed) p.functionKeyPressed else p.functionKey
                    labelColor = p.functionLabel
                }
                else -> {
                    fill = if (pressed) p.letterKeyPressed else p.letterKey
                    labelColor = p.letterLabel
                }
            }
        }

        val rect = key.rect
        val radius = if (modern && key.pill) rect.height() / 2f else cornerPx
        if (p.hasKeyShadow) {
            fillPaint.color = p.keyShadow
            canvas.drawRoundRect(rect.left, rect.top + shadowDy, rect.right, rect.bottom + shadowDy, radius, radius, fillPaint)
        }
        fillPaint.color = fill
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        val cx = rect.centerX()
        val cy = rect.centerY()
        when (type) {
            KeyType.CHARACTER -> {
                val shifted = shiftState != ShiftState.OFF
                letterPaint.color = labelColor
                letterPaint.textSize = if (shifted) key.labelPxUpper else key.labelPxLower
                drawCenteredText(canvas, if (shifted) key.upper else key.lower, letterPaint, cx, cy)
                val hint = key.spec.hint
                if (hint != null) {
                    hintPaint.color = p.hint
                    canvas.drawText(hint, rect.right - hintInsetRight, rect.top + hintInsetTop - hintPaint.ascent(), hintPaint)
                }
            }
            KeyType.SPACE -> {
                letterPaint.color = if (modern && key.kind == KIND_LETTER && !isTrackpadActive) p.hint else labelColor
                letterPaint.textSize = key.labelPxLower
                drawCenteredText(canvas, if (isTrackpadActive) trackpadLabel else key.lower, letterPaint, cx, cy)
            }
            KeyType.SHIFT -> {
                val icon = when (shiftState) {
                    ShiftState.OFF -> icShift
                    ShiftState.ONCE -> icShiftFilled
                    ShiftState.CAPS_LOCK -> icShiftLock
                }
                drawIcon(canvas, icon, cx, cy, iconSizeFor(rect))
            }
            KeyType.BACKSPACE -> drawIcon(canvas, icBackspace, cx, cy, iconSizeFor(rect))
            KeyType.EMOJI -> drawIcon(canvas, icEmoji, cx, cy, iconSizeFor(rect))
            KeyType.LANGUAGE_SWITCH -> {
                if (modern) {
                    drawIcon(canvas, icLanguage, cx, cy, iconSizeFor(rect))
                } else {
                    // IOS: the space bar reads "boşluk", so show the active language under the globe.
                    val size = iconSizeFor(rect) * 0.78f
                    val iconCy = cy - hintPx * 0.5f
                    drawIcon(canvas, icLanguage, cx, iconCy, size)
                    smallLabelPaint.color = labelColor
                    canvas.drawText(language.shortLabel, cx, iconCy + size / 2f + hintPx, smallLabelPaint)
                }
            }
            KeyType.RETURN -> {
                val icon = if (modern) icReturn[returnAction.ordinal] else null
                if (icon != null) {
                    drawIcon(canvas, icon, cx, cy, iconSizeFor(rect))
                } else {
                    functionPaint.color = labelColor
                    functionPaint.textSize = key.labelPxLower
                    drawCenteredText(canvas, key.lower, functionPaint, cx, cy)
                }
            }
            KeyType.MODE_SWITCH -> {
                functionPaint.color = labelColor
                functionPaint.textSize = key.labelPxLower
                val newline = key.lower.indexOf('\n')
                if (newline >= 0) {
                    val lineHeight = functionPaint.descent() - functionPaint.ascent()
                    val half = lineHeight * 0.46f
                    drawCenteredText(canvas, key.lower.substring(0, newline), functionPaint, cx, cy - half)
                    drawCenteredText(canvas, key.lower.substring(newline + 1), functionPaint, cx, cy + half)
                } else {
                    drawCenteredText(canvas, key.lower, functionPaint, cx, cy)
                }
            }
        }
    }

    private fun iconSizeFor(rect: RectF): Float = min(iconPx, min(rect.height() * 0.62f, rect.width() * 0.7f))

    private fun drawIcon(canvas: Canvas, icon: Drawable?, cx: Float, cy: Float, size: Float) {
        if (icon == null) return
        val half = (size / 2f).roundToInt()
        val x = cx.roundToInt()
        val y = cy.roundToInt()
        icon.setBounds(x - half, y - half, x + half, y + half)
        icon.draw(canvas)
    }

    private fun drawCenteredText(canvas: Canvas, text: String, paint: Paint, cx: Float, cy: Float) {
        val baseline = cy - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(text, cx, baseline, paint)
    }

    private fun drawPopupBackground(canvas: Canvas, rect: RectF, radius: Float) {
        popupPaint.color = palette.previewBackground
        canvas.drawRoundRect(rect, radius, radius, popupPaint)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            popupStrokePaint.color = palette.divider
            canvas.drawRoundRect(rect, radius, radius, popupStrokePaint)
        }
    }

    /** Key preview balloon: no stem, never covers the key's own rounded corners. */
    private fun drawPreview(canvas: Canvas, key: Key) {
        val r = key.rect
        val w = max(r.width() + dp(12f), dp(40f))
        val h = r.height() + dp(10f)
        val left = (r.centerX() - w / 2f).coerceIn(edgePx, max(edgePx, width - edgePx - w))
        var bottom = r.top - dp(6f)
        var top = bottom - h
        if (top < -popupMaxAbove) {
            top = -popupMaxAbove
            bottom = top + h
        }
        previewRect.set(left, top, left + w, bottom)
        drawPopupBackground(canvas, previewRect, previewCornerPx)
        val shifted = shiftState != ShiftState.OFF
        popupTextPaint.color = palette.previewLabel
        popupTextPaint.textSize = if (shifted) key.previewPxUpper else key.previewPxLower
        drawCenteredText(canvas, if (shifted) key.upper else key.lower, popupTextPaint, previewRect.centerX(), previewRect.centerY())
    }

    private fun drawAlternates(canvas: Canvas) {
        val p = palette
        drawPopupBackground(canvas, altPanel, previewCornerPx)
        for (i in 0 until altCount) {
            val r = altRects[i]
            val selected = i == altSelected
            if (selected) {
                fillPaint.color = p.accent
                tmpRect.set(r.left + altSelectionInset, r.top + altSelectionInset, r.right - altSelectionInset, r.bottom - altSelectionInset)
                canvas.drawRoundRect(tmpRect, altSelectionRadius, altSelectionRadius, fillPaint)
            }
            val icon = when (altKinds[i]) {
                ALT_KIND_EMOJI -> if (selected) icEmojiPopupSelected else icEmojiPopup
                ALT_KIND_SETTINGS -> if (selected) icSettingsPopupSelected else icSettingsPopup
                ALT_KIND_ONE_HANDED -> if (selected) icOneHandedPopupSelected else icOneHandedPopup
                ALT_KIND_IME_PICKER -> if (selected) icLanguagePopupSelected else icLanguagePopup
                else -> null
            }
            if (icon != null) {
                drawIcon(canvas, icon, r.centerX(), r.centerY(), min(iconPx, r.height() * 0.6f))
            } else {
                val text = altTexts[i] ?: continue
                popupTextPaint.color = if (selected) p.onAccent else p.previewLabel
                popupTextPaint.textSize = altSizes[i]
                drawCenteredText(canvas, text, popupTextPaint, r.centerX(), r.centerY())
            }
        }
    }

    /**
     * Tapered glide trail over the last GLIDE_TRAIL_MS: each segment is drawn with a width and
     * opacity that grow with its age rank, so the tail fades out thin and the head under the
     * finger is full width (Gboard-like comet).
     */
    private fun drawGlideTrail(canvas: Canvas) {
        val count = glideCount
        if (count >= 2) {
            val now = SystemClock.uptimeMillis()
            val oldest = (glideHead - count + GLIDE_POINTS) % GLIDE_POINTS
            var first = -1
            var visible = 0
            for (j in 0 until count) {
                val idx = (oldest + j) % GLIDE_POINTS
                if (now - glideTimes[idx] > GLIDE_TRAIL_MS) continue
                if (first < 0) first = j
                visible++
            }
            if (visible >= 2) {
                val baseAlpha = trailPaint.alpha
                val maxWidth = trailWidthPx
                var prevX = 0f
                var prevY = 0f
                var drawn = 0
                for (j in first until count) {
                    val idx = (oldest + j) % GLIDE_POINTS
                    val x = glideXs[idx]
                    val y = glideYs[idx]
                    if (drawn > 0) {
                        val t = drawn.toFloat() / (visible - 1)
                        trailPaint.strokeWidth = maxWidth * (0.25f + 0.75f * t)
                        trailPaint.alpha = (baseAlpha * (0.15f + 0.85f * t)).roundToInt()
                        canvas.drawLine(prevX, prevY, x, y, trailPaint)
                    }
                    prevX = x
                    prevY = y
                    drawn++
                }
                trailPaint.alpha = baseAlpha
                trailPaint.strokeWidth = maxWidth
            }
        }
        // Keep fading the tail while the finger rests.
        postInvalidateOnAnimation()
    }

    // ---- Palette / icons ----------------------------------------------------------------------

    private fun applyPalette() {
        val p = palette
        val modern = p.style == KeyboardStyle.MODERN
        accentPressed = KeyboardPalette.pressedOf(p.accent, p.onAccent)
        trailPaint.color = ColorUtils.setAlphaComponent(p.accent, TRAIL_ALPHA)
        icShift = loadIcon(R.drawable.ic_key_shift, p.functionLabel)
        icShiftFilled = loadIcon(R.drawable.ic_key_shift_filled, if (modern) p.functionLabel else p.letterLabel)
        icShiftLock = loadIcon(R.drawable.ic_key_shift_lock, if (modern) p.onAccent else p.letterLabel)
        icBackspace = loadIcon(R.drawable.ic_key_backspace, p.functionLabel)
        icLanguage = loadIcon(R.drawable.ic_key_language, p.functionLabel)
        icEmoji = loadIcon(R.drawable.ic_key_emoji, p.letterLabel)
        icEmojiPopup = loadIcon(R.drawable.ic_key_emoji, p.previewLabel)
        icEmojiPopupSelected = loadIcon(R.drawable.ic_key_emoji, p.onAccent)
        icSettingsPopup = loadIcon(R.drawable.ic_tb_settings, p.previewLabel)
        icSettingsPopupSelected = loadIcon(R.drawable.ic_tb_settings, p.onAccent)
        icOneHandedPopup = loadIcon(R.drawable.ic_tb_back_hand, p.previewLabel)
        icOneHandedPopupSelected = loadIcon(R.drawable.ic_tb_back_hand, p.onAccent)
        icLanguagePopup = loadIcon(R.drawable.ic_key_language, p.previewLabel)
        icLanguagePopupSelected = loadIcon(R.drawable.ic_key_language, p.onAccent)
        for (action in ReturnAction.entries) {
            icReturn[action.ordinal] = loadIcon(returnIconRes(action), p.actionLabel)
        }
    }

    @DrawableRes
    private fun returnIconRes(action: ReturnAction): Int = when (action) {
        ReturnAction.ENTER -> R.drawable.ic_key_return
        ReturnAction.SEARCH -> R.drawable.ic_key_search
        ReturnAction.SEND -> R.drawable.ic_key_send
        ReturnAction.GO, ReturnAction.NEXT -> R.drawable.ic_key_arrow_forward
        ReturnAction.PREVIOUS -> R.drawable.ic_key_arrow_back
        ReturnAction.DONE -> R.drawable.ic_key_check
    }

    private fun loadIcon(@DrawableRes res: Int, @ColorInt tint: Int): Drawable? =
        AppCompatResources.getDrawable(context, res)?.mutate()?.apply { setTint(tint) }

    // ---- Hit testing --------------------------------------------------------------------------

    /** Key whose cell contains the point, otherwise the nearest cell. */
    private fun findKeyAt(x: Float, y: Float): Key? {
        var best: Key? = null
        var bestDistance = Float.MAX_VALUE
        for (i in keys.indices) {
            val key = keys[i]
            val h = key.hit
            if (h.contains(x, y)) return key
            val dx = if (x < h.left) h.left - x else if (x > h.right) x - h.right else 0f
            val dy = if (y < h.top) h.top - y else if (y > h.bottom) y - h.bottom else 0f
            val d = dx * dx + dy * dy
            if (d < bestDistance) {
                bestDistance = d
                best = key
            }
        }
        return best
    }

    // ---- Touch --------------------------------------------------------------------------------

    // Keys are exposed to accessibility services through ExploreByTouchHelper (virtual views).
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                resetTouchState()
                activePointerId = event.getPointerId(0)
                handlePointerDown(event.x, event.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val index = event.actionIndex
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    val previous = pressedKey
                    if (previous != null && previous.spec.type == KeyType.SHIFT &&
                        shiftPointerId == MotionEvent.INVALID_POINTER_ID
                    ) {
                        // Shift is a chord modifier: keep it held instead of releasing it.
                        shiftPointerId = activePointerId
                        typedWhileShiftHeld = false
                        cancelPendingCallbacks()
                        pressedKey = null
                        downKey = null
                    } else {
                        // Roll-over: the earlier key (any type) is committed as soon as the next finger lands.
                        handlePointerUp(lastX, lastY)
                    }
                }
                activePointerId = event.getPointerId(index)
                handlePointerDown(event.getX(index), event.getY(index))
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointerId)
                if (index >= 0) {
                    for (h in 0 until event.historySize) {
                        handlePointerMove(event.getHistoricalX(index, h), event.getHistoricalY(index, h))
                    }
                    handlePointerMove(event.getX(index), event.getY(index))
                }
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val index = event.actionIndex
                val pointerId = event.getPointerId(index)
                if (pointerId == activePointerId) {
                    handlePointerUp(event.getX(index), event.getY(index))
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                } else if (pointerId == shiftPointerId) {
                    releaseHeldShift()
                }
                if (event.actionMasked == MotionEvent.ACTION_UP && shiftPointerId != MotionEvent.INVALID_POINTER_ID) {
                    releaseHeldShift()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                resetTouchState()
                invalidate()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun handlePointerDown(x: Float, y: Float) {
        cancelPendingCallbacks()
        clearAlternates()
        clearGlide()
        isTrackpadActive = false
        backspaceRepeats = 0
        downX = x
        downY = y
        lastX = x
        lastY = y

        val key = findKeyAt(x, y)
        pressedKey = key
        downKey = key
        if (key == null) {
            invalidate()
            return
        }

        performKeyFeedback(key.spec.type)
        when (key.spec.type) {
            KeyType.BACKSPACE -> {
                handler.postDelayed(backspaceRepeatRunnable, BACKSPACE_INITIAL_DELAY_MS)
                listener?.onBackspace()
            }
            KeyType.SHIFT -> handleShiftPress()
            KeyType.CHARACTER -> {
                if (swipeTypingEnabled && key.glideKey) {
                    glideCandidate = true
                    glideStartedCapitalized = shiftState != ShiftState.OFF
                    glideVisited.add(key.spec.output)
                    addGlidePoint(x, y)
                }
                if (key.spec.alternates.isNotEmpty()) {
                    handler.postDelayed(longPressRunnable, LONG_PRESS_CHARACTER_MS)
                }
            }
            KeyType.SPACE, KeyType.LANGUAGE_SWITCH -> handler.postDelayed(longPressRunnable, LONG_PRESS_SYSTEM_MS)
            KeyType.MODE_SWITCH, KeyType.RETURN, KeyType.EMOJI -> Unit
        }
        invalidate()
    }

    private fun handlePointerMove(x: Float, y: Float) {
        lastX = x
        lastY = y

        if (isTrackpadActive) {
            val steps = ((x - trackpadLastX) / trackpadStepPx).toInt()
            if (steps != 0) {
                trackpadLastX += steps * trackpadStepPx
                performHapticTick()
                listener?.onCursorMove(steps)
            }
            return
        }
        if (altCount > 0) {
            updateAlternateSelection(x, y)
            return
        }
        if (isGliding) {
            continueGlide(x, y)
            return
        }

        val current = pressedKey ?: return
        when (current.spec.type) {
            KeyType.SPACE -> if (abs(x - downX) > trackpadStartPx) {
                // Trackpad only after a real horizontal drag; a still long-press opens the IME picker.
                handler.removeCallbacks(longPressRunnable)
                isTrackpadActive = true
                trackpadLastX = x
                performHapticTick()
                invalidate()
            }
            KeyType.BACKSPACE -> if (!current.hit.contains(x, y)) {
                handler.removeCallbacks(backspaceRepeatRunnable)
            }
            KeyType.LANGUAGE_SWITCH -> if (!current.hit.contains(x, y)) {
                handler.removeCallbacks(longPressRunnable)
            }
            KeyType.CHARACTER -> moveOnCharacter(current, x, y)
            KeyType.SHIFT, KeyType.MODE_SWITCH, KeyType.RETURN, KeyType.EMOJI -> Unit
        }
    }

    private fun moveOnCharacter(current: Key, x: Float, y: Float) {
        val moved = findKeyAt(x, y)
        if (glideCandidate) {
            addGlidePoint(x, y)
            if (moved != null && moved.glideKey && glideVisited.lastOrNull() != moved.spec.output) {
                glideVisited.add(moved.spec.output)
            }
            // A swipe needs real travel AND a second key; small wobbles across a border stay a tap.
            val start = downKey ?: current
            val threshold = start.rect.width() * GLIDE_START_KEY_FRACTION
            val dx = x - downX
            val dy = y - downY
            if (glideVisited.size >= 2 && dx * dx + dy * dy > threshold * threshold) {
                isGliding = true
                handler.removeCallbacks(longPressRunnable)
                invalidate()
            }
            return
        }
        // Without swipe typing the pressed key follows the finger (slide to correct).
        if (moved != null && moved !== current && moved.spec.type == KeyType.CHARACTER) {
            handler.removeCallbacks(longPressRunnable)
            pressedKey = moved
            if (moved.spec.alternates.isNotEmpty()) {
                handler.postDelayed(longPressRunnable, LONG_PRESS_CHARACTER_MS)
            }
            invalidate()
        }
    }

    private fun continueGlide(x: Float, y: Float) {
        addGlidePoint(x, y)
        val key = findKeyAt(x, y)
        if (key != null && key.glideKey && glideVisited.lastOrNull() != key.spec.output) {
            glideVisited.add(key.spec.output)
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastGlideProgressAt >= GLIDE_PROGRESS_MS && glidePathCount >= 2) {
            lastGlideProgressAt = now
            listener?.onGlideProgress(currentGesture(), glideKeyMap, glideStartedCapitalized)
        }
        invalidate()
    }

    private fun currentGesture(): GlideGesture =
        GlideGesture(glidePathXs.copyOf(glidePathCount), glidePathYs.copyOf(glidePathCount))

    private fun handlePointerUp(x: Float, y: Float) {
        cancelPendingCallbacks()

        if (isGliding) {
            addGlidePoint(x, y)
            val visited = ArrayList(glideVisited)
            val gesture = currentGesture()
            val capitalized = glideStartedCapitalized
            val first = downKey
            clearGlide()
            pressedKey = null
            downKey = null
            invalidate()
            if (visited.size >= 2) {
                lastShiftTapTime = 0L
                consumeOneShotShift()
                listener?.onSwipeWord(gesture, glideKeyMap, visited, capitalized)
            } else if (first != null) {
                commitCharacter(first)
            }
            return
        }
        clearGlide()

        if (isTrackpadActive) {
            isTrackpadActive = false
            pressedKey = null
            downKey = null
            invalidate()
            return
        }

        if (altCount > 0) {
            val selected = altSelected
            val valid = selected in 0 until altCount
            val text = if (valid) altTexts[selected] else null
            val kind = if (valid) altKinds[selected] else ALT_KIND_TEXT
            val value = if (valid) altValues[selected] else null
            clearAlternates()
            pressedKey = null
            downKey = null
            invalidate()
            if (valid) commitAlternate(kind, text, value)
            return
        }

        val key = pressedKey
        pressedKey = null
        downKey = null
        invalidate()
        if (key == null) return
        if (key.spec.type == KeyType.BACKSPACE) {
            // One char went on touch-down; a swipe to the left deletes the rest of the word.
            if (backspaceRepeats == 0 && downX - x > key.rect.width() * 0.8f) listener?.onDeleteWord()
            return
        }
        releaseKey(key)
    }

    /** Commits a key on release (or on roll-over). SHIFT and BACKSPACE act on touch-down. */
    private fun releaseKey(key: Key) {
        when (key.spec.type) {
            KeyType.CHARACTER -> commitCharacter(key)
            KeyType.SPACE -> listener?.onSpace()
            KeyType.RETURN -> listener?.onReturn()
            KeyType.LANGUAGE_SWITCH -> listener?.onLanguageSwitch()
            KeyType.MODE_SWITCH -> switchPage(key.spec.output)
            KeyType.EMOJI -> listener?.onEmojiKey()
            KeyType.SHIFT, KeyType.BACKSPACE -> Unit
        }
    }

    private fun commitAlternate(kind: Int, text: String?, value: String?) {
        when (kind) {
            ALT_KIND_EMOJI -> listener?.onEmojiKey()
            ALT_KIND_SETTINGS -> listener?.onOpenSettings()
            ALT_KIND_ONE_HANDED -> listener?.onToggleOneHanded()
            ALT_KIND_IME_PICKER -> listener?.onShowInputMethodPicker()
            ALT_KIND_LANGUAGE -> {
                val code = value?.removePrefix(KeyboardLayouts.ALT_LANGUAGE_PREFIX)
                if (code != null && code != language.code) listener?.onLanguageSwitch()
            }
            else -> if (text != null) {
                lastShiftTapTime = 0L
                consumeOneShotShift()
                listener?.onText(text)
            }
        }
    }

    private fun commitCharacter(key: Key) {
        val text = if (shiftState != ShiftState.OFF) key.outputUpper else key.spec.output
        lastShiftTapTime = 0L
        // Before onText, so an auto-capitalisation decided by the service is not overwritten.
        consumeOneShotShift()
        listener?.onText(text)
    }

    private fun consumeOneShotShift() {
        if (shiftPointerId != MotionEvent.INVALID_POINTER_ID) {
            typedWhileShiftHeld = true
            return
        }
        if (shiftState == ShiftState.ONCE) shiftState = ShiftState.OFF
    }

    private fun releaseHeldShift() {
        shiftPointerId = MotionEvent.INVALID_POINTER_ID
        if (typedWhileShiftHeld && shiftState == ShiftState.ONCE) shiftState = ShiftState.OFF
        typedWhileShiftHeld = false
        invalidate()
    }

    private fun handleShiftPress() {
        val now = SystemClock.uptimeMillis()
        val current = shiftState
        shiftState = when {
            current == ShiftState.CAPS_LOCK -> ShiftState.OFF
            now - lastShiftTapTime < SHIFT_DOUBLE_TAP_MS -> ShiftState.CAPS_LOCK
            current == ShiftState.OFF -> ShiftState.ONCE
            else -> ShiftState.OFF
        }
        lastShiftTapTime = if (current == ShiftState.CAPS_LOCK) 0L else now
    }

    private fun switchPage(target: String) {
        val newPage = KeyboardPage.entries.firstOrNull { it.name == target } ?: KeyboardPage.LETTERS
        if (newPage == page) return
        page = newPage
        listener?.onPageChanged(newPage)
    }

    // ---- Alternates panel ---------------------------------------------------------------------

    private fun showAlternates(
        key: Key,
        items: List<String> = key.spec.alternates,
        initialSelection: Int = 0
    ) {
        val n = min(items.size, MAX_ALTERNATES)
        if (n == 0 || width <= 0) return
        clearGlide()

        val upper = shiftState != ShiftState.OFF && page == KeyboardPage.LETTERS
        // Wide keys (space) must not make every item as wide as themselves.
        val minItemWidth = if (unitPx > 0f) min(key.rect.width(), unitPx) else key.rect.width()
        val textPadding = dp(16f)
        var totalWidth = 0f
        var widest = 0f
        for (i in 0 until n) {
            val raw = items[i]
            val kind = alternateKindOf(raw)
            val text = when (kind) {
                ALT_KIND_LANGUAGE -> KeyboardLanguage.fromCode(raw.removePrefix(KeyboardLayouts.ALT_LANGUAGE_PREFIX)).spaceLabel
                ALT_KIND_TEXT -> if (upper && isSingleLetter(raw)) language.uppercaseChar(raw) else raw
                else -> raw
            }
            val size = if (kind == ALT_KIND_TEXT && isSingleCodePoint(text)) letterPx * 0.92f else functionPx
            popupTextPaint.textSize = size
            val iconItem = kind == ALT_KIND_EMOJI || kind == ALT_KIND_SETTINGS ||
                kind == ALT_KIND_ONE_HANDED || kind == ALT_KIND_IME_PICKER
            val contentWidth = if (iconItem) iconPx else popupTextPaint.measureText(text)
            val itemWidth = max(minItemWidth, contentWidth + textPadding)
            altTexts[i] = text
            altValues[i] = raw
            altSizes[i] = size
            altKinds[i] = kind
            altWidths[i] = itemWidth
            totalWidth += itemWidth
            widest = max(widest, itemWidth)
        }

        // One row with natural widths if it fits, otherwise a grid of equal cells
        // (or the fixed column count the key asks for, e.g. Gboard's 6x3 period panel).
        val itemHeight = min(key.rect.height(), dp(48f))
        val maxInner = width - 2f * edgePx - 2f * altPad
        val requestedColumns = if (items === key.spec.alternates) key.spec.popupColumns else 0
        val fixedColumns = requestedColumns in 1 until n && requestedColumns * widest <= maxInner
        val grid = fixedColumns || totalWidth > maxInner
        val columns: Int
        val rowCount: Int
        if (!grid) {
            columns = n
            rowCount = 1
        } else if (fixedColumns) {
            columns = requestedColumns
            rowCount = (n + columns - 1) / columns
        } else {
            val perRow = max(1, (maxInner / widest).toInt())
            rowCount = (n + perRow - 1) / perRow
            columns = (n + rowCount - 1) / rowCount
        }
        val panelWidth = (if (grid) columns * widest else totalWidth) + 2f * altPad
        val panelHeight = rowCount * itemHeight + 2f * altPad

        // The first item sits right above the key; items grow away from the nearer screen edge.
        val rightAligned = key.rect.centerX() > width / 2f
        val firstWidth = if (grid) widest else altWidths[0]
        val anchoredLeft = if (rightAligned) {
            key.rect.centerX() + firstWidth / 2f + altPad - panelWidth
        } else {
            key.rect.centerX() - firstWidth / 2f - altPad
        }
        val left = anchoredLeft.coerceIn(edgePx, max(edgePx, width - edgePx - panelWidth))
        var bottom = key.rect.top - dp(4f)
        var top = bottom - panelHeight
        if (top < -popupMaxAbove) {
            top = -popupMaxAbove
            bottom = top + panelHeight
        }
        altPanel.set(left, top, left + panelWidth, bottom)

        var cursor = 0f
        for (i in 0 until n) {
            val rowIndex = i / columns // row 0 is the one nearest to the key
            val itemBottom = bottom - altPad - rowIndex * itemHeight
            val itemTop = itemBottom - itemHeight
            if (grid) {
                val column = i % columns
                val visualColumn = if (rightAligned) columns - 1 - column else column
                val itemLeft = left + altPad + visualColumn * widest
                altRects[i].set(itemLeft, itemTop, itemLeft + widest, itemBottom)
            } else {
                val itemWidth = altWidths[i]
                if (rightAligned) {
                    val itemRight = left + panelWidth - altPad - cursor
                    altRects[i].set(itemRight - itemWidth, itemTop, itemRight, itemBottom)
                } else {
                    val itemLeft = left + altPad + cursor
                    altRects[i].set(itemLeft, itemTop, itemLeft + itemWidth, itemBottom)
                }
                cursor += itemWidth
            }
        }

        altKey = key
        altCount = n
        altSelected = initialSelection.coerceIn(0, n - 1)
        performHapticTick()
        invalidate()
    }

    private fun alternateKindOf(item: String): Int = when {
        item == KeyboardLayouts.EMOJI_ALTERNATE -> ALT_KIND_EMOJI
        !KeyboardLayouts.isActionAlternate(item) -> ALT_KIND_TEXT
        item == KeyboardLayouts.ALT_SETTINGS -> ALT_KIND_SETTINGS
        item == KeyboardLayouts.ALT_ONE_HANDED -> ALT_KIND_ONE_HANDED
        item == KeyboardLayouts.ALT_IME_PICKER -> ALT_KIND_IME_PICKER
        item.startsWith(KeyboardLayouts.ALT_LANGUAGE_PREFIX) -> ALT_KIND_LANGUAGE
        else -> ALT_KIND_TEXT
    }

    private fun updateAlternateSelection(x: Float, y: Float) {
        val key = altKey ?: return
        val selection = if (y > key.rect.bottom + key.rect.height()) {
            -1 // dragged far below the key: release cancels
        } else {
            val cy = y.coerceIn(altPanel.top + altPad + 1f, max(altPanel.top + altPad + 1f, altPanel.bottom - altPad - 1f))
            var best = 0
            var bestDistance = Float.MAX_VALUE
            for (i in 0 until altCount) {
                val r = altRects[i]
                val dx = if (x < r.left) r.left - x else if (x > r.right) x - r.right else 0f
                val dy = if (cy < r.top) r.top - cy else if (cy > r.bottom) cy - r.bottom else 0f
                val d = dx * dx + dy * dy
                if (d < bestDistance) {
                    bestDistance = d
                    best = i
                }
            }
            best
        }
        if (selection != altSelected) {
            altSelected = selection
            invalidate()
        }
    }

    // ---- State helpers ------------------------------------------------------------------------

    private fun addGlidePoint(x: Float, y: Float) {
        glideXs[glideHead] = x
        glideYs[glideHead] = y
        glideTimes[glideHead] = SystemClock.uptimeMillis()
        glideHead = (glideHead + 1) % GLIDE_POINTS
        if (glideCount < GLIDE_POINTS) glideCount++
        val n = glidePathCount
        if (n > 0 && abs(glidePathXs[n - 1] - x) + abs(glidePathYs[n - 1] - y) < 1f) return
        if (n < GLIDE_PATH_MAX) {
            glidePathXs[n] = x
            glidePathYs[n] = y
            glidePathCount = n + 1
        } else {
            // Very long glide: keep the shape by thinning every other point, then append.
            var w = 0
            for (r in 0 until n step 2) {
                glidePathXs[w] = glidePathXs[r]
                glidePathYs[w] = glidePathYs[r]
                w++
            }
            glidePathXs[w] = x
            glidePathYs[w] = y
            glidePathCount = w + 1
        }
    }

    private fun clearGlide() {
        glideCandidate = false
        isGliding = false
        glideStartedCapitalized = false
        glideVisited.clear()
        glideHead = 0
        glideCount = 0
        glidePathCount = 0
        lastGlideProgressAt = 0L
    }

    private fun clearAlternates() {
        altKey = null
        altCount = 0
        altSelected = -1
    }

    private fun cancelPendingCallbacks() {
        handler.removeCallbacks(backspaceRepeatRunnable)
        handler.removeCallbacks(longPressRunnable)
    }

    private fun resetTouchState() {
        cancelPendingCallbacks()
        isTrackpadActive = false
        clearAlternates()
        clearGlide()
        pressedKey = null
        downKey = null
        backspaceRepeats = 0
        activePointerId = MotionEvent.INVALID_POINTER_ID
        shiftPointerId = MotionEvent.INVALID_POINTER_ID
        typedWhileShiftHeld = false
    }

    override fun onDetachedFromWindow() {
        cancelTouches()
        super.onDetachedFromWindow()
    }

    // ---- Feedback -----------------------------------------------------------------------------

    private fun performHapticTick() {
        if (!hapticEnabled) return
        val vib = vibrator
        if (hapticStrength == 2 || vib == null || !hasVibrator) {
            // Respects the system "keyboard vibration" / touch feedback setting.
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            return
        }
        val effect = if (hapticStrength <= 1) lightEffect else strongEffect
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrateForTouch(vib, effect)
        } else {
            vib.vibrate(effect)
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun vibrateForTouch(vib: Vibrator, effect: VibrationEffect) {
        val attributes = touchVibrationAttributes as? VibrationAttributes
            ?: VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH).also { touchVibrationAttributes = it }
        vib.vibrate(effect, attributes)
    }

    private fun performKeyFeedback(type: KeyType) {
        performHapticTick()
        playKeySound(type)
    }

    private fun playKeySound(type: KeyType) {
        if (!soundEnabled) return
        val am = audioManager ?: return
        if (!areSystemSoundEffectsEnabled()) return
        val effect = when (type) {
            KeyType.BACKSPACE -> AudioManager.FX_KEYPRESS_DELETE
            KeyType.SPACE -> AudioManager.FX_KEYPRESS_SPACEBAR
            KeyType.RETURN -> AudioManager.FX_KEYPRESS_RETURN
            else -> AudioManager.FX_KEYPRESS_STANDARD
        }
        am.playSoundEffect(effect, -1f)
    }

    /** System "touch sounds" switch, re-read at most every few seconds. */
    private fun areSystemSoundEffectsEnabled(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (soundSettingReadAt == 0L || now - soundSettingReadAt > SOUND_SETTING_TTL_MS) {
            soundSettingReadAt = now
            systemSoundsEnabled = Settings.System.getInt(context.contentResolver, Settings.System.SOUND_EFFECTS_ENABLED, 1) != 0
        }
        return systemSoundsEnabled
    }

    // ---- Accessibility ------------------------------------------------------------------------

    override fun dispatchHoverEvent(event: MotionEvent): Boolean =
        accessibilityHelper.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    private fun performAccessibilityClick(key: Key) {
        when (key.spec.type) {
            KeyType.SHIFT -> handleShiftPress()
            KeyType.BACKSPACE -> listener?.onBackspace()
            else -> releaseKey(key)
        }
    }

    private fun describeKey(key: Key): String {
        val res = resources
        return when (key.spec.type) {
            KeyType.CHARACTER -> {
                val shifted = shiftState != ShiftState.OFF
                if (shifted && key.glideKey) {
                    res.getString(R.string.kb_desc_capital, key.upper)
                } else {
                    SYMBOL_NAMES[key.spec.output] ?: if (shifted) key.upper else key.lower
                }
            }
            KeyType.SHIFT -> res.getString(
                when (shiftState) {
                    ShiftState.OFF -> R.string.kb_desc_shift
                    ShiftState.ONCE -> R.string.kb_desc_shift_on
                    ShiftState.CAPS_LOCK -> R.string.kb_desc_caps_lock
                }
            )
            KeyType.BACKSPACE -> res.getString(R.string.kb_desc_backspace)
            KeyType.SPACE -> res.getString(R.string.kb_desc_space)
            KeyType.LANGUAGE_SWITCH -> res.getString(R.string.kb_desc_language)
            KeyType.EMOJI -> res.getString(R.string.kb_desc_emoji)
            KeyType.MODE_SWITCH -> res.getString(
                when (key.spec.output) {
                    KeyboardPage.LETTERS.name -> R.string.kb_desc_letters
                    KeyboardPage.SYMBOLS_2.name -> R.string.kb_desc_more_symbols
                    KeyboardPage.NUMPAD.name -> R.string.kb_desc_numpad
                    else -> R.string.kb_desc_symbols
                }
            )
            KeyType.RETURN -> res.getString(
                when (returnAction) {
                    ReturnAction.ENTER -> R.string.kb_action_enter
                    ReturnAction.SEARCH -> R.string.kb_action_search
                    ReturnAction.SEND -> R.string.kb_action_send
                    ReturnAction.GO -> R.string.kb_action_go
                    ReturnAction.NEXT -> R.string.kb_action_next
                    ReturnAction.PREVIOUS -> R.string.kb_action_previous
                    ReturnAction.DONE -> R.string.kb_action_done
                }
            )
        }
    }

    /** One virtual view per key; TalkBack "lift to type" sends ACTION_CLICK. */
    private inner class KeyAccessibilityHelper : ExploreByTouchHelper(this@IosKeyboardView) {

        override fun getVirtualViewAt(x: Float, y: Float): Int =
            findKeyAt(x, y)?.id ?: ExploreByTouchHelper.INVALID_ID

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            for (key in keys) virtualViewIds.add(key.id)
        }

        @Suppress("DEPRECATION")
        override fun onPopulateNodeForVirtualView(virtualViewId: Int, node: AccessibilityNodeInfoCompat) {
            val key = keys.getOrNull(virtualViewId)
            if (key == null) {
                node.contentDescription = ""
                a11yBounds.set(0, 0, 1, 1)
                node.setBoundsInParent(a11yBounds)
                return
            }
            node.contentDescription = describeKey(key)
            key.rect.roundOut(a11yBounds)
            if (a11yBounds.isEmpty) a11yBounds.set(0, 0, 1, 1)
            node.setBoundsInParent(a11yBounds)
            node.className = KEY_CLASS_NAME
            node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
        }

        override fun onPerformActionForVirtualView(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK) return false
            val key = keys.getOrNull(virtualViewId) ?: return false
            sendEventForVirtualView(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED)
            performAccessibilityClick(key)
            return true
        }
    }

    private companion object {
        const val KIND_LETTER = 0
        const val KIND_FUNCTION = 1
        const val KIND_ACTION = 2

        const val ALT_KIND_TEXT = 0
        const val ALT_KIND_EMOJI = 1
        const val ALT_KIND_SETTINGS = 2
        const val ALT_KIND_ONE_HANDED = 3
        const val ALT_KIND_IME_PICKER = 4
        const val ALT_KIND_LANGUAGE = 5

        const val DENSE_ROW_KEYS = 11
        const val MAX_ALTERNATES = 24
        const val MAX_POPUP_ABOVE_DP = 56f
        const val POPUP_SHADOW_COLOR = 0x40000000
        const val TRAIL_ALPHA = 200

        const val GLIDE_POINTS = 64
        const val GLIDE_TRAIL_MS = 280L
        const val GLIDE_PATH_MAX = 1024
        const val GLIDE_PROGRESS_MS = 90L
        const val GLIDE_START_KEY_FRACTION = 0.6f

        const val LONG_PRESS_CHARACTER_MS = 350L
        const val LONG_PRESS_SYSTEM_MS = 500L
        const val SHIFT_DOUBLE_TAP_MS = 350L

        const val BACKSPACE_INITIAL_DELAY_MS = 400L
        const val BACKSPACE_FIRST_INTERVAL_MS = 100L
        const val BACKSPACE_MIN_INTERVAL_MS = 40L
        const val BACKSPACE_ACCEL_STEP_MS = 5L
        const val WORD_DELETE_AFTER_REPEATS = 20
        const val WORD_DELETE_INTERVAL_MS = 120L

        const val SOUND_SETTING_TTL_MS = 5_000L

        const val IOS_SPACE_LABEL_TR = "boşluk"
        const val IOS_SPACE_LABEL_EN = "space"
        const val KEY_CLASS_NAME = "android.widget.Button"

        fun isSingleLetter(text: String): Boolean = text.length == 1 && text[0].isLetter()

        fun isNumpadKey(spec: KeySpec): Boolean =
            spec.type == KeyType.MODE_SWITCH && spec.output == KeyboardPage.NUMPAD.name

        fun isSingleCodePoint(text: String): Boolean = text.codePointCount(0, text.length) <= 1

        fun isDigits(text: String): Boolean = text.isNotEmpty() && text.all { it.isDigit() }

        /** Spoken names for punctuation (TalkBack often skips bare symbols). */
        val SYMBOL_NAMES: Map<String, String> = mapOf(
            "." to "Nokta",
            "," to "Virgül",
            "?" to "Soru işareti",
            "!" to "Ünlem işareti",
            ":" to "İki nokta",
            ";" to "Noktalı virgül",
            "'" to "Kesme işareti",
            "\"" to "Tırnak işareti",
            "-" to "Tire",
            "_" to "Alt çizgi",
            "/" to "Eğik çizgi",
            "\\" to "Ters eğik çizgi",
            "@" to "Et işareti",
            "#" to "Diyez",
            "&" to "Ve işareti",
            "*" to "Yıldız",
            "+" to "Artı",
            "=" to "Eşittir",
            "%" to "Yüzde",
            "(" to "Sol parantez",
            ")" to "Sağ parantez",
            "[" to "Sol köşeli parantez",
            "]" to "Sağ köşeli parantez",
            "{" to "Sol süslü parantez",
            "}" to "Sağ süslü parantez",
            "<" to "Küçüktür",
            ">" to "Büyüktür",
            "₺" to "Türk lirası",
            "$" to "Dolar",
            "€" to "Euro",
            "£" to "Sterlin",
            "~" to "Yaklaşık işareti",
            "|" to "Dikey çizgi",
            "^" to "Şapka işareti",
            "`" to "Ters kesme işareti"
        )
    }
}
