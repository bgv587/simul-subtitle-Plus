package io.github.korenkrita.simulsub

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceEndsTest {
    @Test
    fun sentenceEndingPunctuationFinishes() {
        assertFalse(looksUnfinished("今天天气不错。"))
        assertFalse(looksUnfinished("真的吗？"))
        assertFalse(looksUnfinished("Hello."))
        // a closing quote belongs to the sentence, not to the word before it
        assertFalse(looksUnfinished("「そうですね。」"))
    }

    @Test
    fun commaAndClauseEndingsStayOpen() {
        assertTrue(looksUnfinished("今天天气不错，"))
        assertTrue(looksUnfinished("まずは、"))
        assertTrue(looksUnfinished("そうだけど"))
        assertTrue(looksUnfinished("行くから"))
        assertTrue(looksUnfinished("因为"))
        assertTrue(looksUnfinished("但是"))
    }

    @Test
    fun shortOrPlainTextFinishes() {
        assertFalse(looksUnfinished("犬"))
        assertFalse(looksUnfinished("今天天气不错"))
        assertFalse(looksUnfinished("现在"))
    }
}
