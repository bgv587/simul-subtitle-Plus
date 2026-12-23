package io.github.korenkrita.simulsub

import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Meeting features shared by the record page: on-demand minutes and audio-file import. */

private val MEETING_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

fun meetingStore(): MeetingStore = MeetingStore(File(dataDir, "meetings"))

/**
 * A cached thinking-off variant for a BYOK service, probing on first use (same 7-switch probe as the live session).
 * Returns the variant name, NONE_WORKED, or null when the probe was inconclusive; an invalid service throws later.
 */
fun ensureByokVariant(prefs: Prefs, service: ByokService, target: Target): String? {
    prefs.byokVariant(service.url, service.model)?.let { return it }
    val probe = ByokTranslator(service, minutesSystem(target), null, maxTokens = 64)
    val steps = mutableListOf<ByokTranslator.Step>()
    val v = probe.probe(steps)
    return when {
        v != null -> v.name.also { prefs.setByokVariant(service.url, service.model, it) }
        probe.exhausted(steps) -> ByokTranslator.NONE_WORKED.also { prefs.setByokVariant(service.url, service.model, it) }
        else -> null
    }
}

/** Generate minutes for [record] with the configured BYOK service and save them into its JSON file. */
fun generateMinutesForRecord(record: MeetingRecord, store: MeetingStore, prefs: Prefs = Prefs.prefs): MeetingRecord {
    val service = prefs.byokService()?.takeIf { it.model.isNotEmpty() }
        ?: error("LLM API 还没填完整（地址、模型 ID），请到设置「翻译」里填好")
    val variant = ensureByokVariant(prefs, service, prefs.targetLang)
    val md = generateMeetingMinutes(record, service, variant, prefs.targetLang).getOrThrow()
    val updated = record.copy(minutes = md, minutesAt = LocalDateTime.now().format(MEETING_TIME))
    store.save(updated)
    return updated
}

/**
 * Import one audio file: decode to 16 kHz mono, transcribe + translate with the local models, write a normalized
 * WAV (when enabled) and save a meeting record. Blocking: call from a background thread.
 */
fun importAudioMeeting(file: File, store: MeetingStore, prefs: Prefs = Prefs.prefs): MeetingRecord {
    val samples = AudioFileImport.decode(file)
    require(samples.isNotEmpty()) { "录音是空的" }
    val source = prefs.sourceLang
    val target = prefs.targetLang
    val service = prefs.byokService()?.takeIf { it.model.isNotEmpty() }
    val mt: Mt? = service?.let { s ->
        val system = byokSystem(prefs.scene, source, target)
        val variant = ensureByokVariant(prefs, s, target)
        ByokTranslator(s, system, ByokTranslator.variant(variant),
            maxTokens = mtMaxTokens(target), terms = prefs.scene.termsFor(target))
    }

    val vad = SileroProb(modelsDir)
    val punct = if (prefs.punctuate) punctuationModel(modelsDir) else null
    var asr: Asr? = null
    var releaseAsr: (() -> Unit)? = null
    try {
        if (prefs.asrBackend == ASR_QWEN3) {
            check(Qwen3Asr.available(modelsDir)) { "Qwen3-ASR 模型未安装，请先运行 tools/fetch-qwen3.sh" }
            val a = Qwen3Asr(modelsDir, 4, prefs.asrSvLang, punct)
            asr = a; releaseAsr = a::release
        } else {
            val a = SenseVoiceAsr(modelsDir, 4, prefs.asrSvLang, punct)
            asr = a; releaseAsr = a::release
        }
        val cfg = TranscribeConfig(
            source = source, target = target,
            contextSentences = if (prefs.contextOn) prefs.contextSentences else 0,
            endSilenceMs = prefs.endSilenceMs, maxUtteranceMs = prefs.maxUtteranceMs,
        )
        val lines = transcribeAudio(samples, { f -> vad.prob(f) }, asr!!, mt, cfg)
        val now = LocalDateTime.now()
        val id = store.newId(now)
        var audioName: String? = null
        if (prefs.saveMeetingAudio) {
            val out = WavWriter(store.audioPath(id))
            try {
                var p = 0
                while (p < samples.size) {
                    val n = minOf(16_000, samples.size - p)
                    out.write(samples, p, n)
                    p += n
                }
            } finally { out.close() }
            audioName = "$id.wav"
        }
        if (lines.isEmpty()) {
            audioName?.let { store.audioPath(id).delete() }
            error("没有识别到语音（检查录音是否有声音、识别语种是否选对）")
        }
        val engine = "导入 · " + if (prefs.asrBackend == ASR_QWEN3) "Qwen3-ASR" else "SenseVoice"
        val rec = MeetingRecord(
            id = id, title = file.nameWithoutExtension.ifBlank { "导入录音" },
            startedAt = now.format(MEETING_TIME), durationMs = samples.size * 1000L / 16_000,
            sourceLang = source?.zh ?: "自动", targetLang = target.zh, scene = prefs.scene.label, engine = engine,
            lines = lines.map { it.toMeetingLine() }, audioFile = audioName, imported = true,
        )
        store.save(rec)
        return rec
    } finally {
        releaseAsr?.invoke() ?: punct?.release()
        vad.release()
    }
}
