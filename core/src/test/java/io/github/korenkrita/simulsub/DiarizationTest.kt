package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiarizationTest {
    private fun line(id: Long, start: Long, end: Long) = MeetingLine(id, start, end, "s$id", "t$id")

    @Test
    fun majoritySpeakerIsAssignedAndTieStaysUnknown() {
        val lines = listOf(line(1, 0, 2_000), line(2, 2_000, 4_000), line(3, 4_000, 6_000))
        val turns = listOf(
            DiarizationTurn(0, 1_000, 10, 0.9f),
            DiarizationTurn(1_000, 2_000, 20, 0.9f),
            DiarizationTurn(2_000, 4_000, 10, 0.9f),
            DiarizationTurn(4_000, 5_500, 20, 0.9f),
        )
        val a = alignLinesToDiarization(lines, turns)
        assertNull(a.speakerByLine[1L])
        assertEquals(1, a.speakerByLine[2L])
        assertEquals(2, a.speakerByLine[3L])
        assertEquals(2, a.speakerCount)
        assertEquals(2, a.assigned)
        assertEquals(1, a.ambiguous)
        assertEquals(1, a.mixed)
        assertEquals(1.0, a.confidenceByLine[2L]!!, 0.001)
        assertTrue(a.confidenceByLine[3L]!! < 1.0)
        assertFalse(a.lowConfidence)

        val applied = applySpeakerAlignment(lines, a)
        assertNull(applied[0].speaker)
        assertEquals(1, applied[1].speaker)
        assertEquals(2, applied[2].speaker)
    }

    @Test
    fun speakerNumbersFollowFirstAppearanceAndLowCoverageIsFlagged() {
        val lines = listOf(line(1, 0, 1_000), line(2, 1_000, 2_000))
        val turns = listOf(
            DiarizationTurn(0, 900, 7, 1f),
            DiarizationTurn(1_000, 1_300, 9, 1f),
        )
        val a = alignLinesToDiarization(lines, turns)
        assertEquals(1, a.speakerByLine[1L]) // 7 appears first -> number 1
        assertEquals(2, a.speakerByLine[2L]) // 9 -> 2, only 0.3 coverage but share 1 -> confidence 0.3
        assertEquals(0.3, a.confidenceByLine[2L]!!, 0.001)
        val weak = alignLinesToDiarization(lines, listOf(DiarizationTurn(0, 100, 7, 1f)))
        assertNull(weak.speakerByLine[1L]) // confidence 0.1 < 0.25 -> left unlabelled
        assertEquals(0, weak.assigned)
        assertEquals(1, weak.ambiguous)
        assertTrue(weak.lowConfidence)
    }
}
