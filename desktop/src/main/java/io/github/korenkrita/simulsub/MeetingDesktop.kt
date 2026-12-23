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
fun generateMinutesForRecord(record: MeetingRecord, store: MeetingStore, prefs: Prefs = Prefs.prefs,
                             useRecut: Boolean = false): MeetingRecord {
    val service = prefs.minutesService()?.takeIf { it.model.isNotEmpty() }
        ?: error("会议纪要 LLM 还没填完整：请在设置里填「会议纪要 LLM」，或填好「翻译 LLM」让它沿用")
    val variant = ensureByokVariant(prefs, service, prefs.targetLang)
    val src = if (useRecut) record.copy(lines = record.linesFor(true)) else record
    val md = generateMeetingMinutes(src, service, variant, prefs.targetLang, verify = prefs.verifyMinutes).getOrThrow()
    val updated = record.copy(minutes = md, minutesAt = LocalDateTime.now().format(MEETING_TIME))
    store.save(updated)
    return updated
}

/**
 * Run the configured automatic post-processing after an import/recording: diarization first, then Whisper refinement.
 * Each step is skipped when its switch is off, its optional component is not installed, or there is no saved audio.
 */
fun autoProcessMeeting(
    record: MeetingRecord,
    store: MeetingStore,
    prefs: Prefs = Prefs.prefs,
    onProgress: (String, Int) -> Unit = { _, _ -> },
): MeetingRecord {
    var rec = record
    if (prefs.autoDiarize && rec.audioFile != null && rec.lines.isNotEmpty() && OptionalModels.diarizationInstalled()) {
        onProgress("自动区分说话人…", 0)
        rec = runCatching {
            diarizeMeeting(rec, store, useRecut = false, voiceprints = voiceprintStore()) { p, stage ->
                onProgress("自动区分说话人（$stage）…", (p / 10).coerceIn(0, 100))
            }
        }.getOrElse { rec }
    }
    if (prefs.autoRefine && rec.audioFile != null && rec.lines.isNotEmpty() && OptionalModels.whisperInstalled()) {
        onProgress("自动 Whisper 精修…", 0)
        rec = runCatching {
            refineMeetingWithWhisper(rec, store, useRecut = false) { p ->
                onProgress("自动 Whisper 精修…", (p / 10).coerceIn(0, 100))
            }.first
        }.getOrElse { rec }
    }
    return rec
}

private fun translatorFor(prefs: Prefs, source: Lang?, target: Target): Mt? {
    val service = prefs.byokService()?.takeIf { it.model.isNotEmpty() } ?: return null
    val system = byokSystem(prefs.scene, source, target)
    val variant = ensureByokVariant(prefs, service, target)
    return ByokTranslator(service, system, ByokTranslator.variant(variant),
        maxTokens = mtMaxTokens(target), terms = prefs.scene.termsFor(target))
}

/** Decode samples with the shared local models; returns the translated lines and engine label. */
private fun transcribeSamples(
    samples: FloatArray,
    prefs: Prefs,
    onProgress: (String, Int) -> Unit = { _, _ -> },
): Pair<List<TranscriptLine>, String> {
    val source = prefs.sourceLang
    val target = prefs.targetLang
    val totalMs = samples.size * 1000L / 16_000
    val mt = translatorFor(prefs, source, target)
    onProgress("加载识别模型…", 6)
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
        onProgress("识别与翻译中…", 16)
        val cfg = TranscribeConfig(
            source = source, target = target,
            contextSentences = if (prefs.contextOn) prefs.contextSentences else 0,
            endSilenceMs = prefs.endSilenceMs, maxUtteranceMs = prefs.maxUtteranceMs,
        )
        val lines = transcribeAudio(samples, { f -> vad.prob(f) }, asr!!, mt, cfg, onProgress = { doneMs ->
            val pct = 16 + ((doneMs.coerceIn(0, totalMs).toDouble() / maxOf(1, totalMs)) * 78).toInt()
            onProgress("识别与翻译中…", pct.coerceIn(16, 94))
        })
        onProgress("整理转写结果…", 96)
        val engine = "导入 · " + if (prefs.asrBackend == ASR_QWEN3) "Qwen3-ASR" else "SenseVoice"
        return lines to engine
    } finally {
        releaseAsr?.invoke() ?: punct?.release()
        vad.release()
    }
}

/**
 * Import one audio file: decode to 16 kHz mono, transcribe + translate with the local models, write a normalized
 * WAV (when enabled) and save a meeting record. Blocking: call from a background thread.
 */
fun importAudioMeeting(
    file: File,
    store: MeetingStore,
    prefs: Prefs = Prefs.prefs,
    onProgress: (String, Int) -> Unit = { _, _ -> },
): MeetingRecord {
    onProgress("解码录音文件…", 1)
    val samples = AudioFileImport.decode(file)
    require(samples.isNotEmpty()) { "录音是空的" }
    onProgress("解码完成", 5)
    val (lines, engine) = transcribeSamples(samples, prefs, onProgress)
    onProgress("写入会议记录…", 98)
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
    val rec = MeetingRecord(
        id = id, title = file.nameWithoutExtension.ifBlank { "导入录音" },
        startedAt = now.format(MEETING_TIME), durationMs = samples.size * 1000L / 16_000,
        sourceLang = prefs.sourceLang?.zh ?: "自动", targetLang = prefs.targetLang.zh,
        scene = prefs.scene.label, engine = engine,
        lines = lines.map { it.toMeetingLine() }, audioFile = audioName, imported = true,
    )
    store.save(rec)
    onProgress("完成", 100)
    return rec
}

/**
 * Post-processing step 1: rebuild a meeting's transcript from its saved WAV with the current models/settings.
 * The original transcript stays in `lines`; the new one goes to `recutLines` (原版 / 精切 switch in the record page).
 */
fun retranscribeMeeting(
    record: MeetingRecord,
    store: MeetingStore,
    prefs: Prefs = Prefs.prefs,
    onProgress: (String, Int) -> Unit = { _, _ -> },
): MeetingRecord {
    val wav = store.audioFile(record) ?: error("这条会议没有保存录音，无法重新转写")
    onProgress("读取会议录音…", 2)
    val samples = WavReader.read(wav)
    require(samples.isNotEmpty()) { "会议录音是空的" }
    val (lines, engine) = transcribeSamples(samples, prefs, onProgress)
    if (lines.isEmpty()) error("没有识别到语音（检查录音或识别语种）")
    onProgress("写入精切结果…", 98)
    val updated = record.copy(
        recutLines = lines.map { it.toMeetingLine() },
        recutAt = LocalDateTime.now().format(MEETING_TIME),
        recutEngine = engine,
        minutes = null, minutesAt = null,
    )
    store.save(updated)
    return updated
}

/**
 * Post-processing step 2: re-translate the selected version's transcript with the current LLM settings.
 * Source lines and timing are unchanged; the old minutes are cleared because they described the old wording.
 */
fun retranslateMeeting(record: MeetingRecord, store: MeetingStore, prefs: Prefs = Prefs.prefs, useRecut: Boolean = false): MeetingRecord {
    val lines = record.linesFor(useRecut)
    if (lines.isEmpty()) error("会议还没有转写内容")
    val source = prefs.sourceLang
    val target = prefs.targetLang
    val mt = translatorFor(prefs, source, target) ?: error("LLM API 还没填完整（地址、模型 ID），请到设置「翻译」里填好")
    val contextN = if (prefs.contextOn) prefs.contextSentences else 0
    val previous = ArrayDeque<String>()
    val out = lines.map { l ->
        var targetText = l.target
        if (l.source.isNotBlank()) {
            targetText = if (textAlreadyInTarget(source, target, l.source)) l.source else {
                val prompt = byokUser(l.source, emptyList(), previous.toList().takeLast(contextN))
                val r = mt.translate(prompt)
                r?.takeIf { it.usable }?.text?.let { normalizeText(it, target.lang) }.orEmpty()
            }
            if (contextN > 0) {
                previous.addLast(l.source)
                while (previous.size > contextN) previous.removeFirst()
            }
        }
        l.copy(target = targetText)
    }
    val updated = if (useRecut && record.recutLines != null) record.copy(recutLines = out, minutes = null, minutesAt = null)
        else record.copy(lines = out, minutes = null, minutesAt = null)
    store.save(updated)
    return updated
}
