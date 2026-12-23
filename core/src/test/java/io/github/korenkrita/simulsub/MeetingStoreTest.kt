package io.github.korenkrita.simulsub

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MeetingStoreTest {
    private fun tempDir() = File(System.getProperty("java.io.tmpdir"), "simulsub-meeting-${System.nanoTime()}").apply { mkdirs() }

    @Test
    fun meetingSurvivesSaveListLoadAndDelete() {
        val store = MeetingStore(tempDir())
        val rec = MeetingRecord(
            id = store.newId(), title = "周会", startedAt = "2026-12-23 10:00:00", durationMs = 3_000,
            sourceLang = "中文", targetLang = "中文", scene = "通用", engine = "SenseVoice",
            lines = listOf(MeetingLine(1, 0, 1_000, "你好", "你好"), MeetingLine(2, 1_000, 3_000, "再见", "再见")),
            audioFile = "x.wav", imported = true,
        )
        store.save(rec)
        assertEquals(listOf(rec.id), store.list().map { it.id })
        val loaded = store.load(rec.id)
        assertNotNull(loaded)
        assertEquals(rec.title, loaded!!.title)
        assertEquals(rec.lines, loaded.lines)
        assertEquals("x.wav", loaded.audioFile)
        assertTrue(loaded.imported)
        store.delete(rec.id)
        assertNull(store.load(rec.id))
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun recutLinesSurviveJsonAndSwitchBetweenOriginalAndRecut() {
        val store = MeetingStore(tempDir())
        val original = listOf(MeetingLine(1, 0, 1_000, "你好", "你好"))
        val recut = listOf(MeetingLine(1, 0, 800, "你", "你"), MeetingLine(2, 800, 1_000, "好", "好"))
        val rec = MeetingRecord(
            id = store.newId(), title = "精切", startedAt = "2026-12-23 10:00:00", durationMs = 1_000,
            sourceLang = "中文", targetLang = "中文", scene = "通用", engine = "SenseVoice",
            lines = original, recutLines = recut, recutAt = "2026-12-23 11:00:00", recutEngine = "导入 · SenseVoice",
        )
        store.save(rec)
        val loaded = store.load(rec.id)!!
        assertEquals(original, loaded.linesFor(false))
        assertEquals(recut, loaded.linesFor(true))
        assertEquals(rec, loaded)
        // records written before recut existed still load as original-only
        val old = MeetingRecord.fromJson("""{"id":"old","title":"t","startedAt":"","durationMs":0,"sourceLang":"","targetLang":"","scene":"","engine":"","lines":[]}""")!!
        assertNull(old.recutLines)
        assertEquals(old.lines, old.linesFor(true))
    }

    @Test
    fun speakersAndRefinementSurviveJsonRoundTrip() {
        val store = MeetingStore(tempDir())
        val rec = MeetingRecord(
            id = store.newId(), title = "说话人", startedAt = "2026-12-23 10:00:00", durationMs = 2_000,
            sourceLang = "中文", targetLang = "英语", scene = "通用", engine = "SenseVoice",
            lines = listOf(
                MeetingLine(1, 0, 2_000, "你好", "Hello", speaker = 2, refined = "你好。"),
                MeetingLine(2, 2_000, 4_000, "再见", "", speaker = null, refined = null),
            ),
            speakerNames = mapOf("2" to "张三"),
            diarizedAt = "2026-12-23 11:00:00", diarizeEngine = "pyannote-community-1",
            refineAt = "2026-12-23 11:05:00", refineEngine = "Whisper large-v3-turbo",
        )
        store.save(rec)
        val loaded = store.load(rec.id)!!
        assertEquals(rec, loaded)
        assertEquals("张三", loaded.speakerLabel(2))
        assertEquals("说话人1", loaded.speakerLabel(1))
        assertEquals(2, loaded.lines[0].speaker)
        assertEquals("你好。", loaded.lines[0].refined)
        assertNull(loaded.lines[1].speaker)
        assertNull(loaded.lines[1].refined)
    }

    @Test
    fun wavWriterAndReaderRoundTripSixteenBitMono() {
        val f = File(tempDir(), "a.wav")
        val samples = floatArrayOf(0f, 0.5f, -0.5f, 0.25f, -0.25f)
        WavWriter(f).apply { write(samples); close() }
        val got = WavReader.read(f)
        assertArrayEquals(samples, got, 0.001f)
        assertTrue(WavReader.isWav(f))
    }

    @Test
    fun wavReaderResamplesAndDownmixesStereo() {
        val f = File(tempDir(), "stereo.wav")
        val rate = 32_000
        val n = rate / 2 // 0.5 s
        val pcm = ByteArray(n * 2 * 2)
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        repeat(n) { i ->
            val v = (Math.sin(2 * Math.PI * 440 * i / rate) * 10_000).toInt().toShort()
            bb.putShort(v); bb.putShort(v)
        }
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + pcm.size); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(2); h.putInt(rate); h.putInt(rate * 4)
        h.putShort(4); h.putShort(16); h.put("data".toByteArray()); h.putInt(pcm.size)
        f.writeBytes(h.array() + pcm)
        val got = WavReader.read(f)
        assertEquals(8_000, got.size) // 0.5 s at 16 kHz
        assertTrue(got.any { kotlin.math.abs(it) > 0.1f })
    }
}
