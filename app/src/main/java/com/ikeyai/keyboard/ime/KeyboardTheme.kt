package com.ikeyai.keyboard.ime

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.ikeyai.keyboard.data.KeyboardHeightMode
import com.ikeyai.keyboard.data.ThemeMode

/** Visual family of the keyboard. MODERN = Gboard-like flat keys, IOS = classic iOS look. */
enum class KeyboardStyle { MODERN, IOS }

/**
 * Color tokens for the keyboard and every panel/strip drawn by the IME.
 *
 * Modern palettes follow the Gboard reference measured on a Galaxy S24 Ultra (flat keys,
 * tinted function keys). Material You derives the same tokens from the system dynamic palette.
 */
data class KeyboardPalette(
    val isDark: Boolean,
    val style: KeyboardStyle,
    /** Keys area, top strip and navigation-bar area. */
    @ColorInt val keyboardBackground: Int,
    /** Top strip (toolbar / suggestions). Usually equal to [keyboardBackground]. */
    @ColorInt val stripBackground: Int,
    @ColorInt val divider: Int,
    @ColorInt val letterKey: Int,
    @ColorInt val letterKeyPressed: Int,
    @ColorInt val letterLabel: Int,
    @ColorInt val functionKey: Int,
    @ColorInt val functionKeyPressed: Int,
    @ColorInt val functionLabel: Int,
    @ColorInt val actionKey: Int,
    @ColorInt val actionKeyPressed: Int,
    @ColorInt val actionLabel: Int,
    /** Secondary text: digit hints, space-bar language label, placeholder text. */
    @ColorInt val hint: Int,
    /** Swipe trail, caps-lock fill, selected item, links, AI marks. */
    @ColorInt val accent: Int,
    @ColorInt val onAccent: Int,
    @ColorInt val previewBackground: Int,
    @ColorInt val previewLabel: Int,
    /** Key bottom shadow; [Color.TRANSPARENT] for flat (modern) themes. */
    @ColorInt val keyShadow: Int,
    @ColorInt val chipBackground: Int,
    @ColorInt val chipText: Int,
    /** Toolbar / panel icon tint. */
    @ColorInt val icon: Int
) {
    val hasKeyShadow: Boolean get() = Color.alpha(keyShadow) != 0

    companion object {
        private fun c(hex: String) = Color.parseColor(hex)

        /** Label color at 12 % alpha composited over [fill] — Material pressed-state rule. */
        fun pressedOf(@ColorInt fill: Int, @ColorInt label: Int): Int =
            ColorUtils.compositeColors(ColorUtils.setAlphaComponent(label, 31), fill)

        val ModernLight = KeyboardPalette(
            isDark = false,
            style = KeyboardStyle.MODERN,
            keyboardBackground = c("#E9EEF6"),
            stripBackground = c("#E9EEF6"),
            divider = c("#C4C7C5"),
            letterKey = c("#FFFFFF"),
            letterKeyPressed = c("#E4E4E4"),
            letterLabel = c("#1F1F1F"),
            functionKey = c("#D3E3FD"),
            functionKeyPressed = c("#BACBE7"),
            functionLabel = c("#041E49"),
            actionKey = c("#D3E3FD"),
            actionKeyPressed = c("#BACBE7"),
            actionLabel = c("#041E49"),
            hint = c("#444746"),
            accent = c("#0B57D0"),
            onAccent = c("#FFFFFF"),
            previewBackground = c("#FFFFFF"),
            previewLabel = c("#1F1F1F"),
            keyShadow = Color.TRANSPARENT,
            chipBackground = c("#FFFFFF"),
            chipText = c("#1F1F1F"),
            icon = c("#1F1F1F")
        )

        val ModernDark = KeyboardPalette(
            isDark = true,
            style = KeyboardStyle.MODERN,
            keyboardBackground = c("#2A2A2D"),
            stripBackground = c("#2A2A2D"),
            divider = c("#444746"),
            letterKey = c("#45454A"),
            letterKeyPressed = c("#58585D"),
            letterLabel = c("#E4E4E7"),
            functionKey = c("#3F465F"),
            functionKeyPressed = c("#525970"),
            functionLabel = c("#E0E2EA"),
            actionKey = c("#3F465F"),
            actionKeyPressed = c("#525970"),
            actionLabel = c("#E0E2EA"),
            hint = c("#C4C7C5"),
            accent = c("#A8C7FA"),
            onAccent = c("#062E6F"),
            previewBackground = c("#5E5E63"),
            previewLabel = c("#FFFFFF"),
            keyShadow = Color.TRANSPARENT,
            chipBackground = c("#45454A"),
            chipText = c("#E4E4E7"),
            icon = c("#E4E4E7")
        )

        /** Classic iOS look, kept as an optional theme. Contrast of secondary text fixed. */
        val IosLight = KeyboardPalette(
            isDark = false,
            style = KeyboardStyle.IOS,
            keyboardBackground = c("#D1D4D9"),
            stripBackground = c("#D1D4D9"),
            divider = c("#B4B8C0"),
            letterKey = c("#FFFFFF"),
            letterKeyPressed = c("#E5E7EB"),
            letterLabel = c("#000000"),
            functionKey = c("#ACB3BF"),
            functionKeyPressed = c("#FFFFFF"),
            functionLabel = c("#000000"),
            actionKey = c("#0A6CFF"),
            actionKeyPressed = c("#0056CC"),
            actionLabel = c("#FFFFFF"),
            hint = c("#3C3C43"),
            accent = c("#0A6CFF"),
            onAccent = c("#FFFFFF"),
            previewBackground = c("#FFFFFF"),
            previewLabel = c("#000000"),
            keyShadow = c("#898A8D"),
            chipBackground = c("#FFFFFF"),
            chipText = c("#1C1C1E"),
            icon = c("#1C1C1E")
        )

        val IosDark = KeyboardPalette(
            isDark = true,
            style = KeyboardStyle.IOS,
            keyboardBackground = c("#1C1C1E"),
            stripBackground = c("#1C1C1E"),
            divider = c("#48484A"),
            letterKey = c("#545456"),
            letterKeyPressed = c("#737375"),
            letterLabel = c("#FFFFFF"),
            functionKey = c("#363638"),
            functionKeyPressed = c("#545456"),
            functionLabel = c("#FFFFFF"),
            actionKey = c("#0A6CFF"),
            actionKeyPressed = c("#0056CC"),
            actionLabel = c("#FFFFFF"),
            hint = c("#C7C7CC"),
            accent = c("#64A8FF"),
            onAccent = c("#001A40"),
            previewBackground = c("#636366"),
            previewLabel = c("#FFFFFF"),
            keyShadow = c("#0E0E10"),
            chipBackground = c("#3A3A3C"),
            chipText = c("#FFFFFF"),
            icon = c("#FFFFFF")
        )

        fun isSystemDark(context: Context): Boolean =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

        fun resolve(context: Context, mode: ThemeMode): KeyboardPalette {
            val dark = isSystemDark(context)
            return when (mode) {
                ThemeMode.LIGHT -> ModernLight
                ThemeMode.DARK -> ModernDark
                ThemeMode.SYSTEM -> if (dark) ModernDark else ModernLight
                ThemeMode.DYNAMIC -> resolveDynamic(context, dark)
                ThemeMode.IOS -> if (dark) IosDark else IosLight
            }
        }

        private fun resolveDynamic(context: Context, isDark: Boolean): KeyboardPalette {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                return if (isDark) ModernDark else ModernLight
            }
            return runCatching {
                fun col(id: Int) = ContextCompat.getColor(context, id)
                fun blend(a: Int, b: Int, ratio: Float) = ColorUtils.blendARGB(a, b, ratio)
                if (isDark) {
                    val bg = blend(col(android.R.color.system_neutral1_900), col(android.R.color.system_neutral1_800), 0.7f)
                    val letter = col(android.R.color.system_neutral1_700)
                    val label = col(android.R.color.system_neutral1_100)
                    val fn = col(android.R.color.system_accent2_700)
                    val fnLabel = col(android.R.color.system_accent2_100)
                    KeyboardPalette(
                        isDark = true,
                        style = KeyboardStyle.MODERN,
                        keyboardBackground = bg,
                        stripBackground = bg,
                        divider = col(android.R.color.system_neutral2_700),
                        letterKey = letter,
                        letterKeyPressed = pressedOf(letter, label),
                        letterLabel = label,
                        functionKey = fn,
                        functionKeyPressed = pressedOf(fn, fnLabel),
                        functionLabel = fnLabel,
                        actionKey = fn,
                        actionKeyPressed = pressedOf(fn, fnLabel),
                        actionLabel = fnLabel,
                        hint = col(android.R.color.system_neutral2_200),
                        accent = col(android.R.color.system_accent1_200),
                        onAccent = col(android.R.color.system_accent1_800),
                        previewBackground = col(android.R.color.system_neutral1_600),
                        previewLabel = col(android.R.color.system_neutral1_50),
                        keyShadow = Color.TRANSPARENT,
                        chipBackground = letter,
                        chipText = label,
                        icon = label
                    )
                } else {
                    val bg = blend(col(android.R.color.system_neutral1_50), col(android.R.color.system_neutral1_100), 0.5f)
                    val letter = col(android.R.color.system_neutral1_10)
                    val label = col(android.R.color.system_neutral1_900)
                    val fn = col(android.R.color.system_accent2_100)
                    val fnLabel = col(android.R.color.system_accent2_900)
                    KeyboardPalette(
                        isDark = false,
                        style = KeyboardStyle.MODERN,
                        keyboardBackground = bg,
                        stripBackground = bg,
                        divider = col(android.R.color.system_neutral2_200),
                        letterKey = letter,
                        letterKeyPressed = pressedOf(letter, label),
                        letterLabel = label,
                        functionKey = fn,
                        functionKeyPressed = pressedOf(fn, fnLabel),
                        functionLabel = fnLabel,
                        actionKey = fn,
                        actionKeyPressed = pressedOf(fn, fnLabel),
                        actionLabel = fnLabel,
                        hint = col(android.R.color.system_neutral2_700),
                        accent = col(android.R.color.system_accent1_600),
                        onAccent = col(android.R.color.system_accent1_0),
                        previewBackground = letter,
                        previewLabel = label,
                        keyShadow = Color.TRANSPARENT,
                        chipBackground = letter,
                        chipText = label,
                        icon = label
                    )
                }
            }.getOrElse { if (isDark) ModernDark else ModernLight }
        }
    }
}

/**
 * Keyboard dimensions in dp (labels in "dp-equivalent", multiply by [labelScale]).
 * Normal preset matches Gboard on the reference phone: 47dp keys, 12dp row gap, ~288dp total.
 */
data class KeyboardGeometry(
    val stripHeightDp: Float,
    val topPaddingDp: Float,
    val keyHeightDp: Float,
    val rowGapDp: Float,
    val bottomPaddingDp: Float,
    /** Horizontal gap between keys on rows of up to 10 keys. */
    val keyGapDp: Float,
    /** Horizontal gap on dense rows (11+ keys, e.g. Turkish Q). */
    val keyGapDenseDp: Float,
    val edgePaddingDp: Float,
    val cornerRadiusDp: Float,
    val letterLabelDp: Float,
    val functionLabelDp: Float,
    val spaceLabelDp: Float,
    val hintLabelDp: Float,
    val iconSizeDp: Float,
    val previewCornerDp: Float,
    val micCircleDp: Float
) {
    /** Height of the key area (without the top strip) for [rows] key rows. */
    fun keysAreaHeightDp(rows: Int = 4): Float =
        topPaddingDp + rows * keyHeightDp + (rows - 1).coerceAtLeast(0) * rowGapDp + bottomPaddingDp

    /** Whole IME height (strip + keys) without the navigation-bar inset. */
    fun totalHeightDp(rows: Int = 4): Float = stripHeightDp + keysAreaHeightDp(rows)

    companion object {
        /** Font-scale factor applied to labels: follows the system setting but clamped to avoid overflow. */
        fun labelScale(context: Context): Float =
            context.resources.configuration.fontScale.coerceIn(1f, 1.15f)

        fun of(mode: KeyboardHeightMode, landscape: Boolean, style: KeyboardStyle): KeyboardGeometry {
            val base = when (style) {
                KeyboardStyle.MODERN -> when (mode) {
                    KeyboardHeightMode.COMPACT -> KeyboardGeometry(
                        stripHeightDp = 44f, topPaddingDp = 4f, keyHeightDp = 42f, rowGapDp = 10f,
                        bottomPaddingDp = 8f, keyGapDp = 5.3f, keyGapDenseDp = 4f, edgePaddingDp = 4.6f,
                        cornerRadiusDp = 6f, letterLabelDp = 25f, functionLabelDp = 17f, spaceLabelDp = 13f,
                        hintLabelDp = 11f, iconSizeDp = 24f, previewCornerDp = 10f, micCircleDp = 32f
                    )
                    KeyboardHeightMode.NORMAL -> KeyboardGeometry(
                        stripHeightDp = 48f, topPaddingDp = 4f, keyHeightDp = 47f, rowGapDp = 12f,
                        bottomPaddingDp = 12f, keyGapDp = 5.3f, keyGapDenseDp = 4f, edgePaddingDp = 4.6f,
                        cornerRadiusDp = 7f, letterLabelDp = 28f, functionLabelDp = 19f, spaceLabelDp = 14f,
                        hintLabelDp = 12f, iconSizeDp = 26f, previewCornerDp = 12f, micCircleDp = 34f
                    )
                    KeyboardHeightMode.LARGE -> KeyboardGeometry(
                        stripHeightDp = 52f, topPaddingDp = 4f, keyHeightDp = 52f, rowGapDp = 13f,
                        bottomPaddingDp = 14f, keyGapDp = 5.3f, keyGapDenseDp = 4f, edgePaddingDp = 4.6f,
                        cornerRadiusDp = 7f, letterLabelDp = 30f, functionLabelDp = 20f, spaceLabelDp = 15f,
                        hintLabelDp = 13f, iconSizeDp = 28f, previewCornerDp = 14f, micCircleDp = 36f
                    )
                }
                KeyboardStyle.IOS -> {
                    val s = mode.scale
                    KeyboardGeometry(
                        stripHeightDp = 46f, topPaddingDp = 6f, keyHeightDp = 43f * s, rowGapDp = 11f,
                        bottomPaddingDp = 8f, keyGapDp = 6f, keyGapDenseDp = 4.5f, edgePaddingDp = 3f,
                        cornerRadiusDp = 5.5f, letterLabelDp = 23f, functionLabelDp = 16f, spaceLabelDp = 16f,
                        hintLabelDp = 10f, iconSizeDp = 22f, previewCornerDp = 10f, micCircleDp = 32f
                    )
                }
            }
            if (!landscape) return base
            return base.copy(
                stripHeightDp = 40f,
                topPaddingDp = 2f,
                keyHeightDp = base.keyHeightDp * 0.75f,
                rowGapDp = 6f,
                bottomPaddingDp = 4f,
                letterLabelDp = base.letterLabelDp * 0.85f,
                functionLabelDp = base.functionLabelDp * 0.85f,
                spaceLabelDp = base.spaceLabelDp * 0.85f,
                hintLabelDp = base.hintLabelDp * 0.85f,
                iconSizeDp = base.iconSizeDp * 0.85f
            )
        }
    }
}
