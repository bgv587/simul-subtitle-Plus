package io.github.korenkrita.simulsub

/**
 * Offline transcription of a decoded recording (16 kHz mono float). Same VAD, segmenter, punctuation, normalization
 * and translation rules as a live caption session, but fed as fast as the file reads, not in real time.
 *
 * [mt] null = transcribe only (target stays empty). [vadProb] is the Silero frame model from [SpeechModels].
 */
class TranscribeConfig(
    val source: Lang?,
    val target: Target,
    val contextSentences: Int = Pipeline.PREVIOUS_SENTENCES,
    val endSilenceMs: Int = 350,
    val maxUtteranceMs: Int = 6_000,
)

fun transcribeAudio(
    samples: FloatArray,
    vadProb: (FloatArray) -> Float,
    asr: Asr,
    mt: Mt?,
    cfg: TranscribeConfig,
    onLine: (TranscriptLine) -> Unit = {},
    onProgress: (Long) -> Unit = {},
): List<TranscriptLine> {
    val lines = ArrayList<TranscriptLine>()
    val previous = ArrayDeque<String>()
    var nextId = 0L
    val seg = Segmenter({ job ->
        if (job.isFinal) {
            val raw = asr.recognizeTimed(job.samples)
            val sourceText = normalizeText(asr.punctuate(raw.text), cfg.source)
            if (sourceText.isNotBlank()) {
                val direct = textAlreadyInTarget(cfg.source, cfg.target, sourceText)
                var targetText = if (direct) sourceText else ""
                if (!direct && mt != null) {
                    val prompt = byokUser(sourceText, emptyList(), previous.toList().takeLast(cfg.contextSentences))
                    val r = mt.translate(prompt)
                    targetText = r?.takeIf { it.usable }?.text
                        ?.let { normalizeText(it, cfg.target.lang) }.orEmpty()
                }
                val end = job.audioEndAt.coerceAtLeast(0)
                val start = (end - job.samples.size * 1000L / 16_000).coerceAtLeast(0)
                val line = TranscriptLine(++nextId, start, end.coerceAtLeast(start + 1), sourceText, targetText)
                lines += line
                onLine(line)
                if (cfg.contextSentences > 0) {
                    previous.addLast(sourceText)
                    while (previous.size > cfg.contextSentences) previous.removeFirst()
                }
            }
        }
    }, frameSize = 512, endSilenceMs = cfg.endSilenceMs, maxUtteranceMs = cfg.maxUtteranceMs,
        minFinalMs = 400, maxHoldSilenceMs = 1_500,
        earlyCutAfterMs = 3_000, earlyCutSilenceMs = 192)

    val frame = FloatArray(512)
    var pos = 0
    var lastProgressMs = -1_000L
    while (pos < samples.size) {
        val n = minOf(frame.size, samples.size - pos)
        java.util.Arrays.fill(frame, 0f)
        System.arraycopy(samples, pos, frame, 0, n)
        val endAt = (pos + n).toLong() * 1000 / 16_000
        seg.accept(frame.copyOf(), vadProb(frame), endAt)
        pos += n
        if (endAt - lastProgressMs >= 1_000L) {
            lastProgressMs = endAt
            onProgress(endAt)
        }
    }
    seg.flush()
    onProgress(samples.size * 1000L / 16_000)
    return lines
}

/** Shared same-language test used by live captions, file import and re-translation. */
fun textAlreadyInTarget(source: Lang?, target: Target, text: String): Boolean {
    val lang = target.lang ?: return false
    if (source == lang) return true
    if (!target.alreadyIn(text)) return false
    return lang != Lang.ZH || text.count { it in '一'..'鿿' || it in '㐀'..'䯿' } >= 4
}
