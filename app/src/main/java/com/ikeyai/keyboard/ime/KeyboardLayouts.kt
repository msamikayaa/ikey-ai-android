package com.ikeyai.keyboard.ime

import java.util.Locale

/** Held once: uppercasing runs for every shifted key label / commit and must not allocate a Locale. */
private val TURKISH_LOCALE: Locale = Locale.forLanguageTag("tr-TR")

enum class KeyboardLanguage(val code: String, val spaceLabel: String, val shortLabel: String) {
    TR("tr", "Türkçe", "TR"),
    EN("en", "English", "EN");

    fun uppercaseChar(text: String): String {
        // "ß".uppercase() is "SS": a single key must keep producing a single character.
        if (text == "ß") return text
        val upper = if (this == TR) text.uppercase(TURKISH_LOCALE) else text.uppercase(Locale.US)
        return if (text.length == 1 && upper.length != 1) text else upper
    }

    companion object {
        fun fromCode(code: String?): KeyboardLanguage =
            entries.firstOrNull { it.code == code } ?: TR
    }
}

enum class KeyboardPage {
    LETTERS,
    SYMBOLS_1,
    SYMBOLS_2,
    /** Number / date-time fields. */
    NUMPAD,
    /** Phone number fields. */
    PHONE
}

enum class ShiftState {
    OFF,
    ONCE,
    CAPS_LOCK
}

/** Editor flavour that changes the punctuation keys of the letters page. */
enum class FieldVariant { TEXT, EMAIL, URI }

/** IME action of the current editor; decides the icon of the return key (MODERN style). */
enum class ReturnAction { ENTER, SEARCH, SEND, GO, NEXT, PREVIOUS, DONE }

enum class KeyType {
    CHARACTER,
    SHIFT,
    BACKSPACE,
    /** ?123 / ABC / =\< / *# — [KeySpec.output] holds the target [KeyboardPage] name. */
    MODE_SWITCH,
    LANGUAGE_SWITCH,
    SPACE,
    RETURN,
    EMOJI
}

/**
 * Letter layout used for Turkish.
 * [QWERTY] is Gboard's "Türkçe (Türkiye)" layout (q…p / a…l / z…m; ç ğ ı ö ş ü by long-press),
 * [Q] is the classic 12-column Turkish Q layout with dedicated ğ ü ş i ö ç keys.
 */
enum class TurkishLayout {
    QWERTY,
    Q;

    companion object {
        fun fromName(name: String?): TurkishLayout = entries.firstOrNull { it.name == name } ?: QWERTY
    }
}

/**
 * One key. [weight] is the key width in "pitch units" (one letter key = 1).
 * [hint] is the small top-right label (digit hints on the top letter row).
 * [popupColumns] > 0 lays the long-press panel out as a grid with that many columns.
 */
data class KeySpec(
    val label: String,
    val output: String = label,
    val type: KeyType = KeyType.CHARACTER,
    val weight: Float = 1f,
    val alternates: List<String> = emptyList(),
    val hint: String? = null,
    val popupColumns: Int = 0
)

/**
 * Gboard-like layouts (measured on a Gboard "Türkçe (Türkiye)" QWERTY keyboard).
 * QWERTY letter rows and symbol rows are 10 units wide, Turkish Q rows 12 units; narrower rows
 * (e.g. the home row) are centred by the view, which yields the half-key inset.
 */
object KeyboardLayouts {

    /** Label of the emoji key; also a long-press item that opens the emoji panel. */
    const val EMOJI_ALTERNATE = "😀"

    /** Long-press items starting with this private-use character run an action instead of typing. */
    const val ACTION_PREFIX = "\uE000"
    const val ALT_SETTINGS = ACTION_PREFIX + "settings"
    const val ALT_ONE_HANDED = ACTION_PREFIX + "one_handed"
    const val ALT_IME_PICKER = ACTION_PREFIX + "ime_picker"
    const val ALT_LANGUAGE_PREFIX = ACTION_PREFIX + "lang:"

    /** Two-line label of the "12/34" key that opens the number pad from the symbol pages. */
    const val NUMPAD_KEY_LABEL = "12\n34"

    fun languageAlternate(language: KeyboardLanguage): String = ALT_LANGUAGE_PREFIX + language.code

    fun isActionAlternate(item: String): Boolean = item.startsWith(ACTION_PREFIX)

    /** Space bar text: active language first, like Gboard's "TR • EN". */
    fun spaceLabel(language: KeyboardLanguage): String =
        if (language == KeyboardLanguage.TR) "TR • EN" else "EN • TR"

    private val DIGITS = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")

    private val QWERTY_TOP = listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p")
    private val QWERTY_HOME = listOf("a", "s", "d", "f", "g", "h", "j", "k", "l")
    private val QWERTY_BOTTOM = listOf("z", "x", "c", "v", "b", "n", "m")

    private val Q_TOP = listOf("q", "w", "e", "r", "t", "y", "u", "ı", "o", "p", "ğ", "ü")
    private val Q_HOME = listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "ş", "i")
    private val Q_BOTTOM = listOf("z", "x", "c", "v", "b", "n", "m", "ö", "ç")

    /** Gboard "Türkçe (Türkiye)" QWERTY long-press sets, in Gboard's order (top row: digit first). */
    private val trQwertyAlternates: Map<String, List<String>> = mapOf(
        "e" to listOf("é", "ə", "ê", "è", "ė", "ë", "ę", "ē"),
        "y" to listOf("ý", "ÿ"),
        "u" to listOf("û", "ü", "ù", "ũ", "ú", "ū"),
        "i" to listOf("ı", "î", "ï", "ì", "í", "ī", "ĩ", "į"),
        "o" to listOf("ö", "ô", "œ", "ò", "ó", "õ", "ø", "ō", "º"),
        "a" to listOf("â", "ä", "á", "à", "æ", "ã", "å", "ā", "ª"),
        "s" to listOf("ş", "ś", "ß", "š"),
        "g" to listOf("ğ"),
        "z" to listOf("ž"),
        "c" to listOf("ç", "č", "ć"),
        "n" to listOf("ň", "ñ")
    )

    private val trQAlternates: Map<String, List<String>> = mapOf(
        "e" to listOf("é", "è", "ê", "ë", "€"),
        "u" to listOf("û", "ú", "ù", "ü"),
        "ı" to listOf("i"),
        "o" to listOf("ö", "ô", "ó", "ò", "õ", "ø", "œ"),
        "a" to listOf("â", "à", "á", "ä", "ã", "å", "æ"),
        "i" to listOf("î", "ı", "ï", "í", "ì"),
        "s" to listOf("ş", "ß", "ś", "š"),
        "g" to listOf("ğ"),
        "l" to listOf("ł"),
        "c" to listOf("ç", "ć", "č"),
        "n" to listOf("ñ", "ń"),
        "z" to listOf("ž", "ź", "ż"),
        "ğ" to listOf("g"),
        "ü" to listOf("u", "û"),
        "ş" to listOf("s"),
        "ö" to listOf("o"),
        "ç" to listOf("c")
    )

    private val enAlternates: Map<String, List<String>> = mapOf(
        "e" to listOf("é", "è", "ê", "ë", "ē", "€"),
        "y" to listOf("ý", "ÿ"),
        "u" to listOf("ú", "ù", "û", "ü", "ū"),
        "i" to listOf("í", "ì", "î", "ï", "ı"),
        "o" to listOf("ó", "ò", "ô", "ö", "õ", "ø", "œ"),
        "a" to listOf("à", "á", "â", "ä", "æ", "ã", "å"),
        "s" to listOf("ß", "ś", "š", "ş"),
        "g" to listOf("ğ"),
        "l" to listOf("ł"),
        "z" to listOf("ž", "ź", "ż"),
        "c" to listOf("ç", "ć", "č"),
        "n" to listOf("ñ", "ń")
    )

    /**
     * Gboard's 6x3 period panel. The view fills a right-hand grid from the bottom-right corner
     * leftwards, so this order reproduces Gboard's rows "( ) # ! ? ," / "- : @ ' / ;" / "· _ & % \" +".
     */
    private val PERIOD_ALTERNATES = listOf(
        ",", "?", "!", "#", ")", "(",
        ";", "/", "'", "@", ":", "-",
        "+", "\"", "%", "&", "_", "·"
    )
    private const val PERIOD_COLUMNS = 6

    /** Gboard: long-press on comma offers settings and one-handed mode. */
    private val COMMA_ALTERNATES = listOf(ALT_SETTINGS, ALT_ONE_HANDED)
    private val DOMAIN_ALTERNATES = listOf(".com", ".com.tr", ".net", ".org")
    private val EMAIL_AT_ALTERNATES = listOf(",", "_", "-", "+")
    private val URI_SLASH_ALTERNATES = listOf(",", ":", "-", "_", "?", "=", "&")

    private val symbolAlternates: Map<String, List<String>> = mapOf(
        "1" to listOf("¹", "½", "⅓", "¼"),
        "2" to listOf("²", "⅔"),
        "3" to listOf("³", "¾"),
        "0" to listOf("ⁿ", "∅"),
        "₺" to listOf("$", "€", "£", "¥", "¢"),
        "$" to listOf("₺", "€", "£", "¥", "¢"),
        "€" to listOf("₺", "$", "£", "¥"),
        "#" to listOf("№"),
        "&" to listOf("§"),
        "-" to listOf("–", "—", "·"),
        "+" to listOf("±"),
        "(" to listOf("<", "[", "{"),
        ")" to listOf(">", "]", "}"),
        "/" to listOf("\\", "÷"),
        "*" to listOf("†", "‡", "★"),
        "\"" to listOf("“", "”", "„", "«", "»"),
        "'" to listOf("‘", "’", "‚", "‹", "›"),
        "!" to listOf("¡"),
        "?" to listOf("¿"),
        "%" to listOf("‰"),
        "=" to listOf("≠", "≈", "∞"),
        "<" to listOf("≤", "«", "‹"),
        ">" to listOf("≥", "»", "›"),
        "." to listOf("…")
    )

    fun getRows(
        language: KeyboardLanguage,
        page: KeyboardPage,
        returnLabel: String,
        variant: FieldVariant = FieldVariant.TEXT,
        numberHints: Boolean = true,
        turkishLayout: TurkishLayout = TurkishLayout.QWERTY
    ): List<List<KeySpec>> = when (page) {
        KeyboardPage.LETTERS -> letterRows(language, returnLabel, variant, numberHints, turkishLayout)
        KeyboardPage.SYMBOLS_1 -> symbols1Rows(language, returnLabel)
        KeyboardPage.SYMBOLS_2 -> symbols2Rows(language, returnLabel)
        KeyboardPage.NUMPAD -> numberPadRows(returnLabel, phone = false)
        KeyboardPage.PHONE -> numberPadRows(returnLabel, phone = true)
    }

    // ---- Letters ----------------------------------------------------------------------------

    private fun letterRows(
        lang: KeyboardLanguage,
        returnLabel: String,
        variant: FieldVariant,
        numberHints: Boolean,
        turkishLayout: TurkishLayout
    ): List<List<KeySpec>> {
        val turkishQ = lang == KeyboardLanguage.TR && turkishLayout == TurkishLayout.Q
        val alternates = when {
            lang == KeyboardLanguage.EN -> enAlternates
            turkishQ -> trQAlternates
            else -> trQwertyAlternates
        }
        val top = if (turkishQ) Q_TOP else QWERTY_TOP
        val home = if (turkishQ) Q_HOME else QWERTY_HOME
        val bottom = if (turkishQ) Q_BOTTOM else QWERTY_BOTTOM

        val r1 = top.mapIndexed { index, c ->
            val digit = if (numberHints && index < DIGITS.size) DIGITS[index] else null
            KeySpec(
                label = c,
                alternates = if (digit != null) listOf(digit) + alternates[c].orEmpty() else alternates[c].orEmpty(),
                hint = digit
            )
        }
        val r2 = home.map { KeySpec(label = it, alternates = alternates[it].orEmpty()) }
        val r3 = buildList {
            add(shiftKey())
            bottom.forEach { add(KeySpec(label = it, alternates = alternates[it].orEmpty())) }
            add(backspaceKey(1.5f))
        }
        val r4 = if (turkishQ) {
            // 1.75 + 1.2 + 1.2 + 4.9 + 1.2 + 1.75 = 12 units
            lettersBottomRow(lang, returnLabel, variant, 1.75f, 1.2f, 4.9f)
        } else {
            // Gboard: 146 / 93 / 93 / 414 / 93 / 146 px = 1.5 + 1 + 1 + 4 + 1 + 1.5 = 10 units
            lettersBottomRow(lang, returnLabel, variant, 1.5f, 1f, 4f)
        }
        return listOf(r1, r2, r3, r4)
    }

    /** ?123 | , | emoji | space | . | return (Gboard). */
    private fun lettersBottomRow(
        lang: KeyboardLanguage,
        returnLabel: String,
        variant: FieldVariant,
        sideWeight: Float,
        keyWeight: Float,
        spaceWeight: Float
    ): List<KeySpec> {
        val comma = when (variant) {
            FieldVariant.EMAIL -> KeySpec(label = "@", weight = keyWeight, alternates = EMAIL_AT_ALTERNATES)
            FieldVariant.URI -> KeySpec(label = "/", weight = keyWeight, alternates = URI_SLASH_ALTERNATES)
            FieldVariant.TEXT -> KeySpec(label = ",", weight = keyWeight, alternates = COMMA_ALTERNATES)
        }
        val period = if (variant == FieldVariant.TEXT) {
            KeySpec(label = ".", weight = keyWeight, alternates = PERIOD_ALTERNATES, popupColumns = PERIOD_COLUMNS)
        } else {
            KeySpec(label = ".", weight = keyWeight, alternates = DOMAIN_ALTERNATES)
        }
        return listOf(
            modeKey("?123", KeyboardPage.SYMBOLS_1, sideWeight),
            comma,
            KeySpec(label = EMOJI_ALTERNATE, output = "", type = KeyType.EMOJI, weight = keyWeight),
            spaceKey(lang, spaceWeight),
            period,
            returnKey(returnLabel, sideWeight)
        )
    }

    // ---- Symbols ----------------------------------------------------------------------------

    private fun symbolKey(c: String): KeySpec = KeySpec(label = c, alternates = symbolAlternates[c].orEmpty())

    private fun symbols1Rows(lang: KeyboardLanguage, returnLabel: String): List<List<KeySpec>> {
        val currency = if (lang == KeyboardLanguage.TR) "₺" else "$"
        val r1 = DIGITS.map { symbolKey(it) }
        val r2 = listOf("@", "#", currency, "_", "&", "-", "+", "(", ")", "/").map { symbolKey(it) }
        val r3 = buildList {
            add(modeKey("=\\<", KeyboardPage.SYMBOLS_2, 1.5f))
            listOf("*", "\"", "'", ":", ";", "!", "?").forEach { add(symbolKey(it)) }
            add(backspaceKey(1.5f))
        }
        return listOf(r1, r2, r3, symbolsBottomRow(lang, returnLabel, ",", "."))
    }

    private fun symbols2Rows(lang: KeyboardLanguage, returnLabel: String): List<List<KeySpec>> {
        val r1 = listOf("~", "`", "|", "•", "√", "π", "÷", "×", "§", "Δ").map { symbolKey(it) }
        val r2 = listOf("£", "€", "$", "¢", "^", "°", "=", "{", "}", "\\").map { symbolKey(it) }
        val r3 = buildList {
            add(modeKey("?123", KeyboardPage.SYMBOLS_1, 1.5f))
            listOf("%", "©", "®", "™", "✓", "[", "]").forEach { add(symbolKey(it)) }
            add(backspaceKey(1.5f))
        }
        return listOf(r1, r2, r3, symbolsBottomRow(lang, returnLabel, "<", ">"))
    }

    /** ABC | , (or <) | 12/34 | space | . (or >) | return (Gboard). */
    private fun symbolsBottomRow(
        lang: KeyboardLanguage,
        returnLabel: String,
        left: String,
        right: String
    ): List<KeySpec> = listOf(
        modeKey("ABC", KeyboardPage.LETTERS, 1.5f),
        symbolKey(left),
        modeKey(NUMPAD_KEY_LABEL, KeyboardPage.NUMPAD, 1f),
        spaceKey(lang, 4f),
        symbolKey(right),
        returnKey(returnLabel, 1.5f)
    )

    // ---- Number / phone pad -----------------------------------------------------------------

    private fun numberPadRows(returnLabel: String, phone: Boolean): List<List<KeySpec>> {
        val r1 = listOf(
            KeySpec("1"), KeySpec("2"), KeySpec("3"),
            KeySpec(label = "−", output = "-", alternates = listOf("+"))
        )
        val r2 = listOf(
            KeySpec("4"), KeySpec("5"), KeySpec("6"),
            KeySpec(label = "␣", output = " ", type = KeyType.SPACE)
        )
        val r3 = listOf(KeySpec("7"), KeySpec("8"), KeySpec("9"), backspaceKey(1f))
        val r4 = listOf(
            if (phone) modeKey("*#", KeyboardPage.SYMBOLS_1, 1f) else modeKey("?123", KeyboardPage.SYMBOLS_1, 1f),
            if (phone) KeySpec(label = "0", alternates = listOf("+"), hint = "+") else KeySpec("0"),
            KeySpec(
                label = ".",
                alternates = if (phone) listOf(",", ";", "(", ")", "/") else listOf(",", ":", "/")
            ),
            returnKey(returnLabel, 1f)
        )
        return listOf(r1, r2, r3, r4)
    }

    // ---- Shared keys ------------------------------------------------------------------------

    private fun shiftKey(): KeySpec = KeySpec(label = "⇧", output = "", type = KeyType.SHIFT, weight = 1.5f)

    private fun backspaceKey(weight: Float): KeySpec =
        KeySpec(label = "⌫", output = "", type = KeyType.BACKSPACE, weight = weight)

    private fun spaceKey(lang: KeyboardLanguage, weight: Float): KeySpec =
        KeySpec(label = spaceLabel(lang), output = " ", type = KeyType.SPACE, weight = weight)

    private fun returnKey(returnLabel: String, weight: Float): KeySpec =
        KeySpec(label = returnLabel, output = "\n", type = KeyType.RETURN, weight = weight)

    private fun modeKey(label: String, target: KeyboardPage, weight: Float): KeySpec =
        KeySpec(label = label, output = target.name, type = KeyType.MODE_SWITCH, weight = weight)
}
