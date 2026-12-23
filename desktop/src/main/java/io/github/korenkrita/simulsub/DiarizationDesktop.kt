package io.github.korenkrita.simulsub

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Desktop glue for the optional speaker diarization worker and local voiceprints.
 * The heavy lifting runs in Node (diarization-js + onnxruntime-node) under OptionalModels.diarRoot.
 */
private val DIAR_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

fun voiceprintStore(): VoiceprintStore = VoiceprintStore(File(dataDir, "voiceprints.json"))

private fun requireDiarization() {
    check(OptionalModels.diarizationInstalled()) { "说话人分离组件未安装：请在「记录」页下载可选模型（约 180 MB）" }
}

/** Run pyannote community-1 on a 16 kHz mono WAV and return its frame-level turns. */
fun runDiarizationWorker(wav: File, onProgress: (Int, String) -> Unit = { _, _ -> }): DiarizationResult {
    requireDiarization()
    val tmpDir = File(OptionalModels.root, "tmp").also { it.mkdirs() }
    val out = File.createTempFile("diar-", ".json", tmpDir)
    try {
        val cmd = listOf(
            OptionalModels.nodeExe.absolutePath,
            File(OptionalModels.diarRoot, "worker.mjs").absolutePath,
            "diarize",
            "--wav", wav.absolutePath,
            "--root", OptionalModels.diarRoot.absolutePath,
            "--out", out.absolutePath,
        )
        val proc = ProcessBuilder(cmd)
            .directory(OptionalModels.diarRoot)
            .redirectErrorStream(false)
            .start()
        val errText = StringBuilder()
        val errThread = Thread {
            proc.errorStream.bufferedReader(Charsets.UTF_8).use { reader ->
                for (line in reader.lineSequence()) {
                    if (line.startsWith("#progress ")) {
                        val parts = line.split(' ', limit = 3)
                        val value = parts.getOrNull(1)?.toIntOrNull() ?: 0
                        val stage = parts.getOrNull(2)?.trim().orEmpty()
                        runCatching { onProgress(value.coerceIn(0, 1000), stage) }
                    } else {
                        synchronized(errText) { errText.appendLine(line) }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val code = proc.waitFor()
        errThread.join(3_000)
        if (code != 0) {
            val detail = synchronized(errText) { errText.toString() }.trim()
            error("说话人分离失败（进程退出码 $code）：${detail.takeLast(600)}")
        }
        val json = JSONObject(out.readText(Charsets.UTF_8))
        val segments = json.optJSONArray("segments") ?: JSONArray()
        val turns = ArrayList<DiarizationTurn>()
        for (i in 0 until segments.length()) {
            val s = segments.optJSONObject(i) ?: continue
            turns += DiarizationTurn(
                startMs = (s.optDouble("start", 0.0) * 1000).toLong(),
                endMs = (s.optDouble("end", 0.0) * 1000).toLong(),
                speaker = s.optInt("speaker", -1),
                confidence = s.optDouble("confidence", 0.0).toFloat(),
            )
        }
        val engine = json.optString("engine").ifBlank { "pyannote-community-1" }
        val numSpeakers = json.optInt("numSpeakers", turns.map { it.speaker }.distinct().size)
        return DiarizationResult(turns, numSpeakers, engine)
    } finally {
        out.delete()
    }
}

/** Extract embeddings for time clips from a 16 kHz mono WAV; null entries are too-short/silent clips. */
fun embedAudioClips(wav: File, clips: List<Pair<Double, Double>>): List<FloatArray?> {
    if (clips.isEmpty()) return emptyList()
    requireDiarization()
    val tmpDir = File(OptionalModels.root, "tmp").also { it.mkdirs() }
    val clipsFile = File.createTempFile("clips-", ".json", tmpDir)
    val out = File.createTempFile("embed-", ".json", tmpDir)
    try {
        clipsFile.writeText(JSONArray().apply {
            for ((t0, t1) in clips) put(JSONObject().apply { put("t0", t0); put("t1", t1) })
        }.toString(), Charsets.UTF_8)
        val cmd = listOf(
            OptionalModels.nodeExe.absolutePath,
            File(OptionalModels.diarRoot, "worker.mjs").absolutePath,
            "embed",
            "--wav", wav.absolutePath,
            "--root", OptionalModels.diarRoot.absolutePath,
            "--clips", clipsFile.absolutePath,
            "--out", out.absolutePath,
        )
        val proc = ProcessBuilder(cmd).directory(OptionalModels.diarRoot).redirectErrorStream(true).start()
        val text = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val code = proc.waitFor()
        if (code != 0) error("声纹提取失败（退出码 $code）：${text.takeLast(500)}")
        val arr = JSONObject(out.readText(Charsets.UTF_8)).optJSONArray("vectors") ?: JSONArray()
        return (0 until arr.length()).map { i ->
            val v = arr.optJSONArray(i) ?: return@map null
            FloatArray(v.length()) { k -> v.optDouble(k).toFloat() }
        }
    } finally {
        clipsFile.delete(); out.delete()
    }
}

private fun clipsForSpeaker(lines: List<MeetingLine>, speaker: Int): List<Pair<Double, Double>> {
    val out = ArrayList<Pair<Double, Double>>()
    for (line in lines) {
        if (line.speaker != speaker) continue
        val start = line.startMs.coerceAtLeast(0) / 1000.0
        val end = minOf(line.endMs, line.startMs + 10_000L) / 1000.0
        if (end - start >= 0.8) out += start to end
        if (out.size >= 8) break
    }
    return out
}

private fun speakerEmbedding(wav: File, lines: List<MeetingLine>, speaker: Int): Pair<FloatArray, Double>? {
    val clips = clipsForSpeaker(lines, speaker)
    if (clips.isEmpty()) return null
    val vectors = embedAudioClips(wav, clips)
    val weighted = ArrayList<Pair<FloatArray, Double>>()
    for (i in clips.indices) {
        val v = vectors.getOrNull(i) ?: continue
        weighted += v to (clips[i].second - clips[i].first)
    }
    val total = weighted.sumOf { it.second }
    if (weighted.isEmpty() || total < 0.8) return null
    val centroid = VoiceprintMath.centroid(weighted).toFloatArray()
    if (centroid.size != VoiceprintMath.DIM) return null
    return centroid to total
}

/**
 * Run diarization on this meeting's saved WAV, assign speakers to the selected version's lines and
 * auto-match known voiceprints (when installed). Original transcript wording is not changed.
 */
fun diarizeMeeting(
    record: MeetingRecord,
    store: MeetingStore,
    useRecut: Boolean = false,
    voiceprints: VoiceprintStore = voiceprintStore(),
    onProgress: (Int, String) -> Unit = { _, _ -> },
): MeetingRecord {
    val wav = store.audioFile(record) ?: error("这条会议没有保存录音，无法分离说话人")
    val result = runDiarizationWorker(wav, onProgress)
    val lines = record.linesFor(useRecut)
    val alignment = alignLinesToDiarization(lines, result.turns)
    val labelled = applySpeakerAlignment(lines, alignment)
    val names = LinkedHashMap(record.speakerNames)
    if (alignment.speakerCount > 0 && voiceprints.list().isNotEmpty()) {
        for (speaker in 1..alignment.speakerCount) {
            runCatching {
                val embedded = speakerEmbedding(wav, labelled, speaker) ?: return@runCatching
                val match = VoiceprintMath.match(voiceprints.list(), embedded.first.toList()) ?: return@runCatching
                if (names[speaker.toString()].isNullOrBlank()) names[speaker.toString()] = match.profile.name
            }
        }
    }
    val now = LocalDateTime.now().format(DIAR_TIME)
    val updated = if (useRecut) record.copy(
        recutLines = labelled, speakerNames = names, diarizedAt = now, diarizeEngine = result.engine,
    ) else record.copy(
        lines = labelled, speakerNames = names, diarizedAt = now, diarizeEngine = result.engine,
    )
    store.save(updated)
    return updated
}

/** Rename a speaker number in this meeting (stored in speakerNames, so all lines follow). */
fun renameSpeaker(record: MeetingRecord, store: MeetingStore, speaker: Int, name: String): MeetingRecord {
    val clean = name.trim().take(80)
    val names = LinkedHashMap(record.speakerNames)
    if (clean.isEmpty()) names.remove(speaker.toString()) else names[speaker.toString()] = clean
    val updated = record.copy(speakerNames = names)
    store.save(updated)
    return updated
}

/** Enroll the selected speaker's audio from this meeting into local voiceprints under [name]. */
fun enrollSpeakerVoiceprint(
    record: MeetingRecord,
    store: MeetingStore,
    voiceprints: VoiceprintStore,
    speaker: Int,
    name: String,
    useRecut: Boolean = false,
): VoiceprintProfile {
    val wav = store.audioFile(record) ?: error("这条会议没有保存录音")
    val lines = record.linesFor(useRecut)
    val embedded = speakerEmbedding(wav, lines, speaker) ?: error("这个说话人的可用语音不足（至少约 1 秒有效片段）")
    if (embedded.second < 3.0) error("这个说话人的可用语音不足 3 秒，难以登记声纹")
    val clean = name.trim().ifEmpty { record.speakerLabel(speaker) }
    return voiceprints.addTemplate(clean, embedded.first, embedded.second, record.id)
}
