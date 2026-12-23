package io.github.korenkrita.simulsub

import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Optional Whisper final-pass refinement using the downloaded whisper.cpp sidecar. */
private val REFINE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

private const val WHISPER_PAD_SEC = 0.2
private const val WHISPER_RUN_GAP_SEC = 3.0
private val WHISPER_LANGS = setOf("zh", "ja", "en", "ko")

fun whisperRefineInstalled(): Boolean = OptionalModels.whisperInstalled()

/**
 * Run Whisper on same-language runs of this meeting, then attach its text to each existing line as
 * `refined` (original source/target and timings stay unchanged). [useRecut] selects which transcript version
 * receives the refined text.
 */
fun refineMeetingWithWhisper(
    record: MeetingRecord,
    store: MeetingStore,
    useRecut: Boolean = false,
    onProgress: (Int) -> Unit = {},
): Pair<MeetingRecord, Int> {
    check(OptionalModels.whisperInstalled()) { "Whisper 精修组件未安装：请在「记录」页下载可选模型（CPU 约 600 MB / NVIDIA CUDA 约 1.3 GB）" }
    val wavFile = store.audioFile(record) ?: error("这条会议没有保存录音，无法 Whisper 精修")
    val lines = record.linesFor(useRecut)
    val samples = WavReader.read(wavFile)
    require(samples.isNotEmpty()) { "会议录音是空的" }
    val durationSec = samples.size / 16_000.0

    data class Interval(val start: Double, val end: Double, val lang: String)
    val byLang = LinkedHashMap<String, MutableList<Pair<Double, Double>>>()
    for (line in lines) {
        if (line.source.isBlank()) continue
        val lang = guessLanguage(line.source) ?: continue
        if (lang !in WHISPER_LANGS) continue
        val start = (line.startMs / 1000.0 - WHISPER_PAD_SEC).coerceAtLeast(0.0)
        val end = (line.endMs / 1000.0 + WHISPER_PAD_SEC).coerceAtMost(durationSec)
        if (end > start) byLang.getOrPut(lang) { ArrayList() }.add(start to end)
    }
    val plan = ArrayList<Interval>()
    for ((lang, raw) in byLang) {
        val sorted = raw.sortedBy { it.first }
        val merged = ArrayList<Pair<Double, Double>>()
        for ((start, end) in sorted) {
            val last = merged.lastOrNull()
            if (last != null && start <= last.second + WHISPER_RUN_GAP_SEC) {
                merged[merged.size - 1] = last.first to maxOf(last.second, end)
            } else merged += start to end
        }
        for ((start, end) in merged) plan += Interval(start, end, lang)
    }
    if (plan.isEmpty()) error("没有可送 Whisper 精修的转写（支持中文/日语/英语/韩语）")
    val totalSeconds = plan.sumOf { maxOf(0.001, it.end - it.start) }
    var doneSeconds = 0.0

    val tmpDir = File(OptionalModels.root, "tmp").also { it.mkdirs() }
    val segments = ArrayList<RefinedSegment>()
    try {
        for (run in plan) {
            val from = (run.start * 16_000).toInt().coerceIn(0, samples.size)
            val to = (run.end * 16_000).toInt().coerceIn(0, samples.size)
            if (to - from < 8_000) continue
            val wavPath = File(tmpDir, "whisper-${run.lang}-${System.nanoTime()}.wav")
            val prefix = File(tmpDir, "whisper-${run.lang}-${System.nanoTime()}")
            val writer = WavWriter(wavPath)
            try {
                writer.write(samples, from, to - from)
            } finally {
                writer.close()
            }
            try {
                val base = run.start
                val runParts = runWhisperCli(wavPath, prefix, run.lang, OptionalModels.whisperActiveExe()) { fraction ->
                    val value = ((doneSeconds + fraction * (run.end - run.start)) / totalSeconds * 1000.0).toInt()
                    runCatching { onProgress(value.coerceIn(0, 1000)) }
                }
                for (seg in runParts) {
                    val startMs = ((base + seg.startMs / 1000.0).coerceAtLeast(0.0) * 1000).toLong()
                    val endMs = ((run.end).coerceAtMost(base + seg.endMs / 1000.0) * 1000).toLong()
                    if (endMs > startMs) segments += RefinedSegment(startMs, endMs, seg.text, run.lang)
                }
            } finally {
                wavPath.delete()
                File(prefix.path + ".json").delete()
            }
            doneSeconds += maxOf(0.001, run.end - run.start)
            runCatching { onProgress(((doneSeconds / totalSeconds) * 1000.0).toInt().coerceIn(0, 1000)) }
        }
    } finally {
        runCatching { tmpDir.listFiles { f -> f.name.startsWith("whisper-") }?.forEach { it.delete() } }
    }

    val result = assignRefined(lines, segments)
    val now = LocalDateTime.now().format(REFINE_TIME)
    val engine = if (OptionalModels.whisperUsesCuda()) "Whisper large-v3-turbo (CUDA)" else "Whisper large-v3-turbo (CPU)"
    val updated = if (useRecut) record.copy(
        recutLines = result.lines, refineAt = now, refineEngine = engine,
    ) else record.copy(
        lines = result.lines, refineAt = now, refineEngine = engine,
    )
    store.save(updated)
    return updated to result.changed
}

private fun runWhisperCli(
    wav: File,
    outPrefix: File,
    language: String,
    exe: File,
    onProgress: (Double) -> Unit,
): List<RefinedSegment> {
    val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 14)
    val cmd = listOf(
        exe.absolutePath,
        "-m", OptionalModels.whisperModel.absolutePath,
        "-f", wav.absolutePath,
        "-oj",
        "-of", outPrefix.absolutePath,
        "-l", language,
        "-t", threads.toString(),
        "-np", "-pp",
    )
    val proc = ProcessBuilder(cmd)
        .directory(exe.parentFile)
        .redirectErrorStream(true)
        .start()
    val output = StringBuilder()
    proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
        for (line in reader.lineSequence()) {
            output.appendLine(line)
            val match = Regex("progress\\s*=\\s*(\\d+)%").find(line)
            if (match != null) {
                val pct = match.groupValues[1].toIntOrNull() ?: 0
                runCatching { onProgress((pct / 100.0).coerceIn(0.0, 1.0)) }
            }
        }
    }
    val code = proc.waitFor()
    if (code != 0) error("whisper-cli 失败（退出码 $code）：${output.toString().takeLast(400)}")
    val jsonFile = File(outPrefix.path + ".json")
    check(jsonFile.isFile) { "whisper-cli 没有生成结果文件" }
    val root = JSONObject(jsonFile.readText(Charsets.UTF_8))
    val arr = root.optJSONArray("transcription") ?: return emptyList()
    val out = ArrayList<RefinedSegment>()
    for (i in 0 until arr.length()) {
        val item = arr.optJSONObject(i) ?: continue
        val text = item.optString("text").trim()
        if (isWhisperHallucination(text)) continue
        val offsets = item.optJSONObject("offsets")
        val fromMs = offsets?.optLong("from", 0L) ?: 0L
        val toMs = offsets?.optLong("to", 0L) ?: 0L
        if (toMs > fromMs) out += RefinedSegment(fromMs, toMs, text, language)
    }
    return out
}
