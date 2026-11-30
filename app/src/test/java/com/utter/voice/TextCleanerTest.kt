package com.utter.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextCleanerTest {

    private fun c(raw: String, before: String? = null, opts: TextCleaner.Options = TextCleaner.Options()) =
        TextCleaner.clean(raw, before, opts)

    @Test fun removesFillers() {
        assertEquals("So I think we should go.", c("um so uh I think we should go period"))
        assertEquals("Hello there", c("hello, um, there"))
        assertEquals("I need milk", c("i need hmm milk"))
    }

    @Test fun fillerInsideWordsIsKept() {
        assertEquals("Umbrella and hummus", c("umbrella and hummus"))
    }

    @Test fun spokenPunctuation() {
        assertEquals("Hi John, how are you?", c("hi John comma how are you question mark"))
        assertEquals("Line one\nLine two", c("line one new line line two"))
        assertEquals("Para one.\n\nPara two", c("para one period new paragraph para two"))
    }

    @Test fun removesStutterRepeats() {
        assertEquals("I want to go home", c("I I want to to go home"))
    }

    @Test fun capitalizesLoneI() {
        assertEquals("Yes I'm sure I did", c("yes i'm sure i did"))
    }

    @Test fun contextAwareSpacingAndCaps() {
        assertEquals(" and then we left", c("and then we left", "We ate dinner"))
        assertEquals(" Then we left", c("then we left", "We ate dinner."))
        assertEquals("then we left", c("then we left", "We ate dinner and "))
    }

    @Test fun punctuationAttachesToPreviousText() {
        assertEquals(", then", c("comma then", "Hello"))
        assertEquals(".", c("period", "Hello"))
    }

    @Test fun noDoublePunctuation() {
        assertEquals("Done.", c("done. period"))
    }

    @Test fun dictionaryReplacements() {
        val opts = TextCleaner.Options(replacements = TextCleaner.parseDictionary(
            """
            # comment
            my email = me@example.com
            gonna = going to
            """.trimIndent()
        ))
        assertEquals("Send it to me@example.com please", c("send it to my email please", opts = opts))
        assertEquals("I'm going to try", c("i'm gonna try", opts = opts))
    }

    @Test fun scratchCommand() {
        assertTrue(TextCleaner.isScratchCommand("Scratch that"))
        assertTrue(TextCleaner.isScratchCommand("delete that."))
        assertFalse(TextCleaner.isScratchCommand("scratch that itch"))
    }

    @Test fun optionsCanBeDisabled() {
        val off = TextCleaner.Options(false, false, false, false)
        assertEquals("um hello period", c("um hello period", opts = off))
    }

    @Test fun emptyInput() {
        assertEquals("", c("   "))
        assertEquals("", c("um uh"))
    }

    @Test fun fitToContext() {
        assertEquals("Hello world.", TextCleaner.fitToContext(" hello world. ", ""))
        assertEquals(" Next one", TextCleaner.fitToContext("next one", "Done."))
        assertEquals(" and more", TextCleaner.fitToContext("and more", "Some text"))
    }

    @Test fun sentenceEnd() {
        assertEquals(".", TextCleaner.sentenceEnd("I went home"))
        assertEquals("?", TextCleaner.sentenceEnd("Done. Can you call me"))
        assertEquals("?", TextCleaner.sentenceEnd("What time is it"))
        assertEquals("?", TextCleaner.sentenceEnd("De ce nu vii"))
        assertEquals(".", TextCleaner.sentenceEnd("Mâine merg la mare"))
        assertEquals(null, TextCleaner.sentenceEnd("Already closed."))
        assertEquals(null, TextCleaner.sentenceEnd("Is it?"))
        assertEquals(null, TextCleaner.sentenceEnd(""))
        assertEquals(".", TextCleaner.sentenceEnd("Whatever you say"))
    }

    @Test fun romanianCommands() {
        assertEquals("Bună, ce faci?", c("bună virgulă ce faci semnul întrebării"))
        assertEquals("Salut.\nVin mâine", c("salut punct rând nou vin mâine"))
        assertEquals("Lista: pâine; lapte", c("lista două puncte pâine punct și virgulă lapte"))
        assertEquals("Din punct de vedere tehnic", c("din punct de vedere tehnic"))
        assertEquals("Fara diacritice, merge.", c("fara diacritice virgula merge punct"))
        assertEquals("Unu.\n\nDoi", c("unu punct paragraf nou doi"))
    }

    @Test fun romanianFillersAndScratch() {
        assertEquals("Cred că vin", c("ăă cred că îî vin"))
        assertEquals("Ăla e bun", c("ăla e bun"))
        assertTrue(TextCleaner.isScratchCommand("Șterge asta"))
        assertTrue(TextCleaner.isScratchCommand("sterge asta"))
        assertTrue(TextCleaner.isScratchCommand("anulează"))
        assertFalse(TextCleaner.isScratchCommand("șterge asta de pe masă"))
    }
}
