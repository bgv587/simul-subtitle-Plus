package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AudioTranscribeTest {
    private fun tone(seconds: Double, hz: Double = 440.0) = FloatArray((seconds * 16_000).toInt()) {
        (0.4 * sin(2 * PI * hz * it / 16_000)).toFloat()
    }

    private fun vad(frame: FloatArray): Float {
        var e = 0.0
        for (x in frame) e += x * x
        return if (e / frame.size > 0.001) 0.9f else 0.1f
    }

    private class FixedAsr(private val text: String) : Asr {
        override fun recognize(samples: FloatArray) = text
        override fun punctuate(text: String) = if (text.endsWith("。")) text else "$text。"
    }

    @Test
    fun importedAudioIsSegmentedTranscribedAndTranslatedInOrder() {
        val prompts = ArrayList<String>()
        val mt = object : Mt {
            override fun translate(prompt: String): MtResult {
                prompts += prompt
                return MtResult("译文${prompts.size}", 'e', 1, 1)
            }
            override fun cancel() {}
        }
        val audio = FloatArray(16_000 / 2).also { /* leading silence */ } + tone(1.2) + FloatArray(16_000) + tone(1.2) + FloatArray(16_000)
        val lines = transcribeAudio(audio, ::vad, FixedAsr("こんにちは"), mt,
            TranscribeConfig(source = Lang.JA, target = Target.ZH, contextSentences = 2))
        assertEquals(2, lines.size)
        assertEquals("こんにちは。", lines[0].source)
        assertEquals("译文1", lines[0].target)
        assertEquals("译文2", lines[1].target)
        assertTrue(lines[1].startMs >= lines[0].endMs)
        // the second sentence saw the first as context
        assertTrue(prompts[1].contains("【前文】"))
        assertTrue(prompts[1].contains("こんにちは。"))
    }

    @Test
    fun sameLanguageImportSkipsTranslation() {
        var calls = 0
        val mt = object : Mt {
            override fun translate(prompt: String): MtResult? { calls++; return null }
            override fun cancel() {}
        }
        val audio = FloatArray(8_000) + tone(1.2) + FloatArray(16_000)
        val lines = transcribeAudio(audio, ::vad, FixedAsr("今天天气不错"), mt,
            TranscribeConfig(source = Lang.ZH, target = Target.ZH))
        assertEquals(1, lines.size)
        assertEquals(0, calls)
        assertEquals("今天天气不错。", lines[0].target)
    }
}
