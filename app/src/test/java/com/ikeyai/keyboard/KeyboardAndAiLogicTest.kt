package com.ikeyai.keyboard

import com.ikeyai.keyboard.ai.AiAction
import com.ikeyai.keyboard.ai.AiRequest
import com.ikeyai.keyboard.ai.LanguageDetector
import com.ikeyai.keyboard.ai.OfflineTextFixer
import com.ikeyai.keyboard.ai.PromptBuilder
import com.ikeyai.keyboard.data.AppUpdater
import com.ikeyai.keyboard.data.EmojiData
import com.ikeyai.keyboard.data.TextSnippet
import com.ikeyai.keyboard.data.WordSuggester
import com.ikeyai.keyboard.ime.KeyboardLanguage
import com.ikeyai.keyboard.ime.KeyboardLayouts
import com.ikeyai.keyboard.ime.FieldVariant
import com.ikeyai.keyboard.ime.KeyboardPage
import com.ikeyai.keyboard.ime.KeyType
import com.ikeyai.keyboard.ime.TurkishLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class KeyboardAndAiLogicTest {

    /** Each test starts from the small built-in fallback dictionary (tests must not depend on run order). */
    @Before
    fun resetDictionary() {
        WordSuggester.loadFromLists(emptyList(), emptyList())
    }

    @Test
    fun turkishUppercaseHandlesDottedAndDotlessI() {
        assertEquals("İ", KeyboardLanguage.TR.uppercaseChar("i"))
        assertEquals("I", KeyboardLanguage.TR.uppercaseChar("ı"))
        assertEquals("Ğ", KeyboardLanguage.TR.uppercaseChar("ğ"))
        assertEquals("Ş", KeyboardLanguage.TR.uppercaseChar("ş"))
        assertEquals("I", KeyboardLanguage.EN.uppercaseChar("i"))
    }

    @Test
    fun iosLayoutsHaveExactKeyCounts() {
        // Default Turkish layout = Gboard "Türkçe (Türkiye)" QWERTY
        val trRows = KeyboardLayouts.getRows(KeyboardLanguage.TR, KeyboardPage.LETTERS, "gönder")
        assertEquals(4, trRows.size)
        assertEquals(10, trRows[0].size) // q..p
        assertEquals(9, trRows[1].size) // a..l
        assertEquals(9, trRows[2].size) // Shift + z..m + Backspace
        assertEquals("i", trRows[0][7].label)

        val qRows = KeyboardLayouts.getRows(
            KeyboardLanguage.TR, KeyboardPage.LETTERS, "gönder", turkishLayout = TurkishLayout.Q
        )
        assertEquals(12, qRows[0].size) // q..p + ğ, ü
        assertEquals(11, qRows[1].size) // a..l + ş, i
        assertEquals(11, qRows[2].size) // Shift + z..m, ö, ç + Backspace

        val enRows = KeyboardLayouts.getRows(KeyboardLanguage.EN, KeyboardPage.LETTERS, "send")
        assertEquals(4, enRows.size)
        assertEquals(10, enRows[0].size)
        assertEquals(9, enRows[1].size)
        assertEquals(9, enRows[2].size)
    }

    @Test
    fun languageDetectorIdentifiesTurkishAndEnglish() {
        assertTrue(LanguageDetector.isLikelyTurkish("Merhaba, yarın toplantı var mı?"))
        assertTrue(LanguageDetector.isLikelyTurkish("çok güzel bir gün"))
        assertFalse(LanguageDetector.isLikelyTurkish("Hello, what time is the meeting tomorrow?"))
        assertFalse(LanguageDetector.isLikelyTurkish("Please let me know if you can join."))
    }

    @Test
    fun offlineTextFixerFixesTurkishAndEnglishTypos() {
        assertEquals(
            "Herkes yarın gelecek, teşekkürler.",
            OfflineTextFixer.fixText("herkez yarın gelecek , tesekkurler.")
        )
        assertEquals(
            "I don't think I can join tomorrow.",
            OfflineTextFixer.fixText("i dont think i can join tomorrow.")
        )
    }

    @Test
    fun promptBuilderCleansCodeFencesAndQuotes() {
        assertEquals("Hello world", PromptBuilder.cleanModelOutput("\"Hello world\""))
        assertEquals("Merhaba dünya", PromptBuilder.cleanModelOutput("```text\nMerhaba dünya\n```"))

        val autoTrPrompt = PromptBuilder.buildUserPrompt(
            AiRequest(AiAction.TRANSLATE_AUTO, "Yarın görüşelim")
        )
        assertTrue(autoTrPrompt.contains("Turkish text into natural, idiomatic English"))
    }

    @Test
    fun wordSuggesterExpandsSnippetsAndSuggestsWords() {
        val snippets = listOf(TextSnippet("@@", "hasan@example.com"))
        val sug = WordSuggester.suggest("@@", KeyboardLanguage.TR, snippets, emptySet())
        assertTrue(sug.isNotEmpty())
        assertTrue(sug.first().isSnippet)
        assertEquals("hasan@example.com", sug.first().replacement)

        val trWords = WordSuggester.suggest("merh", KeyboardLanguage.TR, emptyList(), emptySet())
        assertTrue(trWords.any { it.replacement == "merhaba" })

        val folded = WordSuggester.suggest("gorus", KeyboardLanguage.TR, emptyList(), emptySet())
        assertTrue(folded.any { it.replacement == "görüşürüz" })

        val fuzzy = WordSuggester.suggest("güzle", KeyboardLanguage.TR, emptyList(), emptySet())
        assertTrue(fuzzy.any { it.replacement == "güzel" })
    }

    @Test
    fun appUpdaterComparesSemanticVersionsCorrectly() {
        assertTrue(AppUpdater.isNewerVersion("v2.2.0", "2.1.0"))
        assertTrue(AppUpdater.isNewerVersion("v2.1.1", "2.1.0"))
        assertTrue(AppUpdater.isNewerVersion("v3.0.0", "2.9.9"))
        assertFalse(AppUpdater.isNewerVersion("v2.1.0", "2.1.0"))
        assertFalse(AppUpdater.isNewerVersion("v2.0.9", "2.1.0"))
    }

    @Test
    fun swipeDecoderMatchesTurkishAndEnglishWords() {
        val tr = WordSuggester.decodeSwipe(
            visitedKeys = listOf("m", "e", "r", "t", "y", "h", "a", "b", "a"),
            language = KeyboardLanguage.TR,
            userWords = emptySet(),
            capitalize = true
        )
        assertTrue(tr.isNotEmpty())
        assertEquals("Merhaba", tr.first().replacement)

        val en = WordSuggester.decodeSwipe(
            visitedKeys = listOf("h", "e", "r", "t", "l", "o"),
            language = KeyboardLanguage.EN,
            userWords = emptySet(),
            capitalize = false
        )
        assertTrue(en.any { it.replacement == "hello" })
    }

    @Test
    fun fullAssetDictionariesPowerSuggestionsAndSwipe() {
        val trFile = java.io.File("src/main/assets/dict_tr.txt")
        val enFile = java.io.File("src/main/assets/dict_en.txt")
        assumeTrue("dictionary assets not found", trFile.exists() && enFile.exists())

        WordSuggester.loadFromLists(
            trFile.readLines().filter { it.isNotBlank() },
            enFile.readLines().filter { it.isNotBlank() }
        )

        // Real 8K Turkish prefix & diacritic-folded checks
        assertTrue(WordSuggester.suggest("bilg", KeyboardLanguage.TR, emptyList(), emptySet()).isNotEmpty())
        assertTrue(WordSuggester.suggest("gele", KeyboardLanguage.TR, emptyList(), emptySet()).isNotEmpty())
        assertTrue(WordSuggester.suggest("teşek", KeyboardLanguage.TR, emptyList(), emptySet()).isNotEmpty())
        assertTrue(WordSuggester.suggest("yapiy", KeyboardLanguage.TR, emptyList(), emptySet()).isNotEmpty())

        // Real 8K Turkish swipe checks
        val swipeSelam = WordSuggester.decodeSwipe(
            listOf("s", "e", "r", "l", "a", "m"),
            KeyboardLanguage.TR,
            emptySet()
        )
        assertTrue(swipeSelam.any { it.replacement.equals("selam", ignoreCase = true) })

        val swipeTamam = WordSuggester.decodeSwipe(
            listOf("t", "a", "m", "a", "m"),
            KeyboardLanguage.TR,
            emptySet()
        )
        assertTrue(swipeTamam.any { it.replacement.equals("tamam", ignoreCase = true) })

        // Emoji search in Turkish & English
        assertTrue(EmojiData.search("kahve").contains("☕"))
        assertTrue(EmojiData.search("kalp").contains("❤️"))
        assertTrue(EmojiData.search("cicek").contains("🌹"))
    }

    @Test
    fun turkishUppercaseKeepsSharpS() {
        assertEquals("ß", KeyboardLanguage.TR.uppercaseChar("ß"))
        assertEquals("ß", KeyboardLanguage.EN.uppercaseChar("ß"))
    }

    @Test
    fun bottomRowsFillTheKeyGrid() {
        val tr = KeyboardLayouts.getRows(KeyboardLanguage.TR, KeyboardPage.LETTERS, "gönder")
        assertEquals(10f, tr[3].sumOf { it.weight.toDouble() }.toFloat(), 0.01f)
        val q = KeyboardLayouts.getRows(KeyboardLanguage.TR, KeyboardPage.LETTERS, "gönder", turkishLayout = TurkishLayout.Q)
        assertEquals(12f, q[3].sumOf { it.weight.toDouble() }.toFloat(), 0.01f)
        for (page in listOf(KeyboardPage.SYMBOLS_1, KeyboardPage.SYMBOLS_2)) {
            val rows = KeyboardLayouts.getRows(KeyboardLanguage.TR, page, "x")
            rows.forEach { row -> assertEquals(10f, row.sumOf { it.weight.toDouble() }.toFloat(), 0.01f) }
        }
        val en = KeyboardLayouts.getRows(KeyboardLanguage.EN, KeyboardPage.LETTERS, "send")
        assertEquals(10f, en[3].sumOf { it.weight.toDouble() }.toFloat(), 0.01f)
    }

    @Test
    fun emailAndUriFieldsSwapTheCommaKey() {
        val email = KeyboardLayouts.getRows(KeyboardLanguage.TR, KeyboardPage.LETTERS, "x", FieldVariant.EMAIL)
        assertEquals("@", email[3][1].label)
        val uri = KeyboardLayouts.getRows(KeyboardLanguage.EN, KeyboardPage.LETTERS, "x", FieldVariant.URI)
        assertEquals("/", uri[3][1].label)
    }

    @Test
    fun turkishQwertyMatchesGboard() {
        val rows = KeyboardLayouts.getRows(KeyboardLanguage.TR, KeyboardPage.LETTERS, "x")
        fun key(label: String) = rows.flatten().first { it.label == label }
        // Turkish letters by long-press; top row: digit first
        assertEquals(listOf("8", "ı"), key("i").alternates.take(2))
        assertTrue(key("s").alternates.first() == "ş")
        assertTrue(key("g").alternates.first() == "ğ")
        assertTrue(key("c").alternates.first() == "ç")
        assertTrue("ö" in key("o").alternates)
        assertTrue("ü" in key("u").alternates)
        // ?123 | , | emoji | space | . | return
        assertEquals(
            listOf(KeyType.MODE_SWITCH, KeyType.CHARACTER, KeyType.EMOJI, KeyType.SPACE, KeyType.CHARACTER, KeyType.RETURN),
            rows[3].map { it.type }
        )
        assertEquals(listOf(KeyboardLayouts.ALT_SETTINGS, KeyboardLayouts.ALT_ONE_HANDED), rows[3][1].alternates)
        assertEquals(18, rows[3][4].alternates.size)
        assertEquals(6, rows[3][4].popupColumns)
        // Symbol pages: ABC | , | 12/34 | space | . | return  and  ABC | < | 12/34 | space | > | return
        val sym1 = KeyboardLayouts.getRows(KeyboardLanguage.TR, KeyboardPage.SYMBOLS_1, "x")
        assertEquals(KeyboardPage.NUMPAD.name, sym1[3][2].output)
        val sym2 = KeyboardLayouts.getRows(KeyboardLanguage.TR, KeyboardPage.SYMBOLS_2, "x")
        assertEquals(listOf("<", ">"), listOf(sym2[3][1].label, sym2[3][4].label))
        assertEquals("§", sym2[0][8].label)
        assertEquals("Δ", sym2[0][9].label)
    }

    @Test
    fun turkishCharFixRestoresTurkishLetters() {
        WordSuggester.loadFromLists(listOf("çok", "ışık", "şey", "bu", "gün", "güzel"), listOf("ok", "the"))
        assertEquals("çok", WordSuggester.turkishCharFix("cok"))
        assertEquals("Işık", WordSuggester.turkishCharFix("Isik"))
        assertEquals("güzel", WordSuggester.turkishCharFix("guzel"))
        assertEquals(null, WordSuggester.turkishCharFix("bu")) // already a word
        assertEquals(null, WordSuggester.turkishCharFix("ok")) // English word
        assertEquals(null, WordSuggester.turkishCharFix("COK")) // acronym-like
        assertEquals(null, WordSuggester.turkishCharFix("çok")) // typed with Turkish letters
        assertEquals(null, WordSuggester.turkishCharFix("xyz")) // nothing to map to
        assertEquals(null, WordSuggester.turkishCharFix("cok", userWords = setOf("cok"))) // user's own word
    }

    @Test
    fun numpadAndPhonePagesAreFourByFour() {
        for (page in listOf(KeyboardPage.NUMPAD, KeyboardPage.PHONE)) {
            val rows = KeyboardLayouts.getRows(KeyboardLanguage.TR, page, "x")
            assertEquals(4, rows.size)
            rows.forEach { assertEquals(4, it.size) }
        }
    }

    @Test
    fun numberHintsCanBeTurnedOff() {
        val withHints = KeyboardLayouts.getRows(KeyboardLanguage.TR, KeyboardPage.LETTERS, "x", numberHints = true)
        assertEquals("1", withHints[0][0].hint)
        val noHints = KeyboardLayouts.getRows(KeyboardLanguage.TR, KeyboardPage.LETTERS, "x", numberHints = false)
        assertTrue(noHints[0].all { it.hint == null })
    }

    @Test
    fun offlineFixerLeavesUrlsAndEmailsAlone() {
        val out = OfflineTextFixer.fixText("şu adrese bak https://google.com/ara ve test@example.com yaz")
        assertTrue(out, out.contains("https://google.com/ara"))
        assertTrue(out, out.contains("test@example.com"))
        val domain = OfflineTextFixer.fixText("google.com adresini aç")
        assertTrue(domain, domain.contains("google.com"))
    }

    @Test
    fun cleanModelOutputStripsReasoningAndTags() {
        assertEquals("Merhaba", PromptBuilder.cleanModelOutput("<think>düşünüyorum</think>Merhaba"))
        assertEquals("Hello", PromptBuilder.cleanModelOutput("<text>Hello</text>"))
    }

    @Test
    fun appUpdaterRejectsGarbageTags() {
        assertFalse(AppUpdater.isNewerVersion("garbage", "2.6.1"))
        assertFalse(AppUpdater.isNewerVersion("v2.6", "2.6.0"))
        assertTrue(AppUpdater.isNewerVersion("v2.7.0", "2.6.1"))
    }

    @Test
    fun knownWordsAreRecognised() {
        assertTrue(WordSuggester.isKnownWord("merhaba", KeyboardLanguage.TR))
        assertFalse(WordSuggester.isKnownWord("qzxqzx", KeyboardLanguage.TR))
    }
}
