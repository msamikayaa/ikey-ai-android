package com.ikeyai.keyboard

import com.ikeyai.keyboard.data.WordSuggester
import com.ikeyai.keyboard.ime.KeyboardLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Completion, auto-correction and next-word prediction on the shipped dictionaries. */
class LanguageEngineTest {

    @Before
    fun loadAssets() {
        val dir = File("src/main/assets")
        val files = listOf("dict_tr.txt", "dict_en.txt", "bigram_tr.txt", "bigram_en.txt").map { File(dir, it) }
        assumeTrue("dictionary assets not found", files.all { it.exists() })
        val (tr, en, trBi, enBi) = files.map { f -> f.readLines().filter { it.isNotBlank() } }
        WordSuggester.loadFromLists(tr, en, trBi, enBi)
    }

    private fun suggest(prefix: String, language: KeyboardLanguage = KeyboardLanguage.TR, prev: String = "") =
        WordSuggester.suggest(prefix, language, emptyList(), emptySet(), prevWord = prev).map { it.replacement }

    @Test
    fun completesInflectedTurkishWords() {
        assertTrue(suggest("gönderiyo").contains("gönderiyorum"))
        assertTrue(suggest("geleceg").any { it.startsWith("geleceğ") })
        assertTrue(suggest("yapabilir").any { it.startsWith("yapabilir") })
    }

    @Test
    fun correctsKeyboardSlipsWhileTyping() {
        assertTrue(suggest("merhabs").contains("merhaba"))
        assertTrue(suggest("gelyor").contains("geliyor"))
        assertTrue(suggest("tesekkur").any { it.startsWith("teşekkür") })
        assertTrue(suggest("thnak", KeyboardLanguage.EN).contains("thank"))
    }

    @Test
    fun previousWordSteersCompletion() {
        assertEquals("ederim", suggest("ed", prev = "teşekkür").first())
        assertEquals("you", suggest("y", KeyboardLanguage.EN, prev = "thank").first())
    }

    @Test
    fun autoCorrectFixesOnlyClearTypos() {
        val tr = KeyboardLanguage.TR
        assertEquals("merhaba", WordSuggester.autoCorrect("merhabs", tr, emptySet()))
        assertEquals("Merhaba", WordSuggester.autoCorrect("Merhabs", tr, emptySet()))
        assertEquals("çok", WordSuggester.autoCorrect("cok", tr, emptySet()))
        assertEquals("the", WordSuggester.autoCorrect("teh", KeyboardLanguage.EN, emptySet()))
        assertNull(WordSuggester.autoCorrect("merhaba", tr, emptySet()))          // already a word
        assertNull(WordSuggester.autoCorrect("NASA", tr, emptySet()))             // acronym
        assertNull(WordSuggester.autoCorrect("merhabs", tr, setOf("merhabs")))    // user's own word
        assertNull(WordSuggester.autoCorrect("cok", tr, emptySet(), turkishLetters = false, typos = true))
        assertNull(WordSuggester.autoCorrect("qzxv", tr, emptySet()))             // nothing close
    }

    @Test
    fun predictsNextWords() {
        val tr = WordSuggester.predictNext("teşekkür", false, KeyboardLanguage.TR).map { it.replacement }
        assertTrue(tr.contains("ederim"))
        val en = WordSuggester.predictNext("thank", false, KeyboardLanguage.EN).map { it.replacement }
        assertEquals("you", en.first())
        val start = WordSuggester.predictNext("", true, KeyboardLanguage.TR, capitalize = true).map { it.replacement }
        assertEquals(3, start.size)
        assertTrue(start.all { it.first().isUpperCase() })
        val learned = WordSuggester.predictNext("iyi", false, KeyboardLanguage.TR, learnedNext = listOf("bayramlar"))
        assertEquals("bayramlar", learned.first().replacement)
    }

    @Test
    fun knowsWordsCaseInsensitively() {
        assertTrue(WordSuggester.isKnownWord("istanbul", KeyboardLanguage.TR))
        assertTrue(WordSuggester.isKnownWord("İSTANBUL".lowercase(java.util.Locale("tr", "TR")), KeyboardLanguage.TR))
        assertTrue(WordSuggester.isKnownWord("don't", KeyboardLanguage.EN))
        assertFalse(WordSuggester.isKnownWord("qzxqzx", KeyboardLanguage.TR))
    }
}
