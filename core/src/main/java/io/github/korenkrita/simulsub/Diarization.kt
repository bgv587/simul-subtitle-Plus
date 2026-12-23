package io.github.korenkrita.simulsub

/**
 * Speaker diarization results and the caption alignment rules ported from dsh-meeting's
 * pyannote/community-1 pipeline: a caption takes the speaker covering a strict majority of its covered
 * speech; ties, three-way splits and uncovered lines stay unlabelled instead of being guessed.
 */
data class DiarizationTurn(
    val startMs: Long,
    val endMs: Long,
    val speaker: Int,
    val confidence: Float = 0f,
)

data class DiarizationResult(
    val turns: List<DiarizationTurn>,
    val numSpeakers: Int,
    val engine: String = "pyannote-community-1",
)

data class SpeakerAlignment(
    val speakerByLine: Map<Long, Int?>,
    val confidenceByLine: Map<Long, Double>,
    val speakerCount: Int,
    val assigned: Int,
    val ambiguous: Int,
    val mixed: Int,
    val coverage: Double,
    val lowConfidence: Boolean,
)

const val MIN_SPEAKER_SHARE = 0.5
const val MIN_LABEL_CONFIDENCE = 0.25
const val MIN_ACCEPTED_COVERAGE = 0.25

private fun overlap(a0: Long, a1: Long, b0: Long, b1: Long): Long =
    maxOf(0L, minOf(a1, b1) - maxOf(a0, b0))

fun alignLinesToDiarization(lines: List<MeetingLine>, turns: List<DiarizationTurn>): SpeakerAlignment {
    val valid = turns.filter { it.speaker >= 0 && it.endMs > it.startMs }
    var coveredDuration = 0L
    var totalDuration = 0L
    var ambiguous = 0
    var mixed = 0
    data class Raw(val id: Long, val rawSpeaker: Int?, val confidence: Double, val duration: Long)
    val raw = lines.map { line ->
        val t0 = line.startMs.coerceAtLeast(0)
        val t1 = line.endMs.coerceAtLeast(t0)
        val duration = t1 - t0
        totalDuration += duration
        val covered = HashMap<Int, Long>()
        if (duration > 0) {
            for (turn in valid) {
                val o = overlap(t0, t1, turn.startMs, turn.endMs)
                if (o > 0) covered[turn.speaker] = (covered[turn.speaker] ?: 0L) + o
            }
        }
        if (covered.isEmpty()) return@map Raw(line.id, null, 0.0, duration)
        if (covered.size > 1) mixed++
        var coveredTotal = 0L
        var bestSpeaker: Int? = null
        var best = -1L
        for ((speaker, amount) in covered) {
            coveredTotal += amount
            if (amount > best) {
                best = amount
                bestSpeaker = speaker
            }
        }
        coveredDuration += minOf(duration, coveredTotal)
        val share = if (coveredTotal > 0) best.toDouble() / coveredTotal else 0.0
        val coverage = if (duration > 0) minOf(1.0, coveredTotal.toDouble() / duration) else 0.0
        val confidence = round3(share * coverage)
        if (share <= MIN_SPEAKER_SHARE + 1e-9 || confidence < MIN_LABEL_CONFIDENCE) {
            ambiguous++
            return@map Raw(line.id, null, 0.0, duration)
        }
        Raw(line.id, bestSpeaker, confidence, duration)
    }

    // Number speakers by first appearance in caption order so labels stay stable across reloads.
    val numbers = HashMap<Int, Int>()
    for (item in raw) {
        val speaker = item.rawSpeaker ?: continue
        if (!numbers.containsKey(speaker)) numbers[speaker] = numbers.size + 1
    }
    val speakerByLine = LinkedHashMap<Long, Int?>()
    val confidenceByLine = LinkedHashMap<Long, Double>()
    var assigned = 0
    for (item in raw) {
        val number = item.rawSpeaker?.let { numbers[it] }
        speakerByLine[item.id] = number
        confidenceByLine[item.id] = if (number != null) item.confidence else 0.0
        if (number != null) assigned++
    }
    val coverage = if (totalDuration > 0) coveredDuration.toDouble() / totalDuration else 0.0
    return SpeakerAlignment(
        speakerByLine = speakerByLine,
        confidenceByLine = confidenceByLine,
        speakerCount = numbers.size,
        assigned = assigned,
        ambiguous = ambiguous,
        mixed = mixed,
        coverage = round3(coverage),
        lowConfidence = assigned == 0 || coverage < MIN_ACCEPTED_COVERAGE,
    )
}

fun applySpeakerAlignment(lines: List<MeetingLine>, alignment: SpeakerAlignment): List<MeetingLine> =
    lines.map { it.copy(speaker = alignment.speakerByLine[it.id]) }

private fun round3(v: Double): Double = Math.round(v * 1000.0) / 1000.0
