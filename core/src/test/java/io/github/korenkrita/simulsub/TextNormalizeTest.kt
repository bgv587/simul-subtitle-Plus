package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Test

class TextNormalizeTest {
    @Test
    fun chineseDropsSpacesBetweenCjkButKeepsThemAroundLatin() {
        assertEquals("我用 Steam 玩游戏", normalizeText("我 用 Steam 玩 游戏", Lang.ZH))
    }

    @Test
    fun japaneseDropsSpacesAroundLatinAsWell() {
        assertEquals("そうSteamを使う", normalizeText("そう Steam を 使う", Lang.JA))
        assertEquals("SNS.を使う", normalizeText("SNS. を使う", Lang.JA))
    }

    @Test
    fun halfWidthPunctuationAfterCjkBecomesFullWidth() {
        assertEquals("你好，世界。", normalizeText("你好 , 世界 .", Lang.ZH))
    }

    @Test
    fun spacesAfterEastAsianPunctuationGo() {
        assertEquals("你好，世界", normalizeText("你好， 世界", Lang.ZH))
    }

    @Test
    fun decimalsAbbreviationsAndEnglishAreUntouched() {
        assertEquals("第3集3.5秒", normalizeText("第 3 集 3.5 秒", Lang.ZH))
        assertEquals("Hello, world.", normalizeText("Hello, world.", Lang.ZH))
        // a period after a Latin word is not a Chinese sentence end
        assertEquals("SNS.です", normalizeText("SNS. です", Lang.JA))
        // the punctuation model may insert a space before an ASCII period
        assertEquals("SNS.を使う", normalizeText("SNS .を使う", Lang.JA))
    }
}
