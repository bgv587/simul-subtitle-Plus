package io.github.korenkrita.simulsub

/**
 * Optional Whisper refinement: attaches a higher-quality transcription as [MeetingLine.refined],
 * never replacing the original [MeetingLine.source]. Ported from dsh-meeting's whisper.js rules:
 * reject known advert/boilerplate hallucinations and wildly longer/shorter rewrites, then clean CJK spacing.
 */
data class RefinedSegment(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val lang: String = "",
)

data class RefineResult(val lines: List<MeetingLine>, val changed: Int)

private val WHISPER_BOILERPLATE = listOf(
    Regex("优优独播剧场"),
    Regex("独播剧场"),
    Regex("字幕由"),
    Regex("字幕组"),
    Regex("本视频"),
    Regex("请不吝点赞"),
    Regex("点赞.{0,4}订阅"),
    Regex("订阅.{0,4}转发"),
    Regex("打赏"),
    Regex("谢谢观看"),
    Regex("感谢观看"),
    Regex("关注.{0,6}(公众号|频道)"),
    Regex("微信公众号"),
    Regex("哔哩哔哩"),
    Regex("bilibili", RegexOption.IGNORE_CASE),
    Regex("优酷|腾讯视频|爱奇艺|芒果TV"),
    Regex("ご視聴ありがとうございました"),
    Regex("チャンネル登録"),
    Regex("高評価"),
    Regex("^\\s*[\\[(（]?\\s*(音乐|音楽|掌声|applause|music|silence)\\s*[\\])）]?\\s*$", RegexOption.IGNORE_CASE),
    Regex("^https?://", RegexOption.IGNORE_CASE),
)

private val LETTER_OR_DIGIT = Regex("[\\p{L}\\p{N}]")
private val ASCII_SINGLE = Regex("^[A-Za-z][.。,，]?$")
private val WHITESPACE = Regex("\\s+")

fun isWhisperHallucination(text: String): Boolean {
    val value = text.trim()
    if (value.isEmpty()) return true
    if (WHISPER_BOILERPLATE.any { it.containsMatchIn(value) }) return true
    if (!LETTER_OR_DIGIT.containsMatchIn(value)) return true
    return false
}

/** True when the text carries actual words, not punctuation or a lone Latin letter. */
fun isMeaningfulText(text: String): Boolean {
    val value = text.replace(Regex("<\\|[^|>]*\\|>"), "").trim()
    if (value.isEmpty()) return false
    val letters = value.filter { it.isLetterOrDigit() }
    if (letters.isEmpty()) return false
    if (value.any { it in '\u3040'..'\u30ff' || it in '\u3400'..'\u4dbf' || it in '\u4e00'..'\u9fff' || it in '\uac00'..'\ud7af' }) return true
    if (ASCII_SINGLE.matches(value)) return false
    return letters.length >= 2
}

/** Rough script-based language of a line, used to group Whisper runs and pick CJK normalization. */
fun guessLanguage(text: String): String? {
    if (text.any { it in '\u3040'..'\u30ff' }) return "ja"
    if (text.any { it in '\uac00'..'\ud7af' }) return "ko"
    if (text.any { it in '\u4e00'..'\u9fff' || it in '\u3400'..'\u4dbf' }) return "zh"
    if (text.any { it in 'a'..'z' || it in 'A'..'Z' }) return "en"
    return null
}

fun normalizeRefinedText(text: String, lang: String?): String {
    val collapsed = WHITESPACE.replace(text.trim(), " ")
    val l = when (lang) {
        "ja" -> Lang.JA
        else -> null
    }
    return normalizeText(collapsed, l)
}

fun assignRefined(lines: List<MeetingLine>, segments: List<RefinedSegment>): RefineResult {
    val buckets = HashMap<Long, MutableList<String>>()
    for (segment in segments) {
        val text = segment.text.trim()
        if (text.isEmpty() || segment.endMs <= segment.startMs) continue
        var target: MeetingLine? = null
        var best = 0L
        for (line in lines) {
            val overlap = minOf(segment.endMs, line.endMs) - maxOf(segment.startMs, line.startMs)
            if (overlap > best) {
                best = overlap
                target = line
            }
        }
        if (target == null || best <= 0) continue
        buckets.getOrPut(target.id) { ArrayList() }.add(text)
    }
    var changed = 0
    val out = lines.map { line ->
        val texts = buckets[line.id]
        if (texts.isNullOrEmpty()) return@map line
        val merged = normalizeRefinedText(texts.joinToString(""), guessLanguage(line.source))
        if (!isMeaningfulText(merged) || isWhisperHallucination(merged)) return@map line
        val originalLength = maxOf(1, line.source.length)
        val ratio = merged.length.toDouble() / originalLength
        if (ratio > 3.0 || ratio < 0.25) return@map line
        if (merged == line.source) return@map line
        changed++
        line.copy(refined = merged)
    }
    return RefineResult(out, changed)
}
