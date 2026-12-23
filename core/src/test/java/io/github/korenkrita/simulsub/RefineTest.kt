package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RefineTest {
    private fun line(id: Long, text: String, start: Long = (id - 1) * 2_000, end: Long = start + 2_000) =
        MeetingLine(id, start, end, text, "")

    @Test
    fun refinedTextIsNormalizedAndAttachedWithoutReplacingSource() {
        val lines = listOf(
            line(1, "你好世界"),
            line(2, "good morning"),
            line(3, "これは試験です"),
        )
        val segments = listOf(
            RefinedSegment(0, 2000, "你好, 世界"),
            RefinedSegment(2000, 4000, "good morning"),
            RefinedSegment(4000, 6000, "これは テスト です"),
        )
        val r = assignRefined(lines, segments)
        assertEquals(2, r.changed)
        assertEquals("你好，世界", r.lines[0].refined)
        assertNull(r.lines[1].refined) // unchanged text is not stored again
        assertEquals("これはテストです", r.lines[2].refined)
        assertEquals("你好世界", r.lines[0].source)
    }

    @Test
    fun hallucinationsAndWildLengthChangesAreRejected() {
        assertTrue(isWhisperHallucination("优优独播剧场 字幕由某某提供"))
        assertTrue(isWhisperHallucination("谢谢观看"))
        assertTrue(isWhisperHallucination("https://example.com"))
        assertTrue(isWhisperHallucination("..."))
        assertFalse(isWhisperHallucination("我们下周发布"))
        assertTrue(isMeaningfulText("好。"))
        assertFalse(isMeaningfulText("A."))
        assertFalse(isMeaningfulText("，。！"))

        val lines = listOf(line(1, "hi"), line(2, "hello world"), line(3, "测试"))
        val segments = listOf(
            RefinedSegment(0, 2000, "谢谢观看"),
            RefinedSegment(2000, 4000, "hello there everyone this is a long rewrite of the sentence"),
            RefinedSegment(4000, 6000, "测试通过"),
        )
        val r = assignRefined(lines, segments)
        assertNull(r.lines[0].refined)
        assertNull(r.lines[1].refined)
        assertEquals("测试通过", r.lines[2].refined)
    }

    @Test
    fun segmentsAttachToMaximumOverlapLine() {
        val lines = listOf(line(1, "第一句话", 0, 2000), line(2, "第二句话", 2000, 4000))
        val segments = listOf(
            RefinedSegment(1200, 2800, "第一句和第二句"),
            RefinedSegment(2900, 4000, "第二句话"),
        )
        val r = assignRefined(lines, segments)
        assertEquals("第一句和第二句", r.lines[0].refined)
        assertNull(r.lines[1].refined)
        assertEquals("zh", guessLanguage("中文"))
        assertEquals("ja", guessLanguage("テスト"))
        assertEquals("en", guessLanguage("hello"))
    }
}
