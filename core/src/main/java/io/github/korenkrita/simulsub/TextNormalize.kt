package io.github.korenkrita.simulsub

/**
 * Cleanup for recognized and translated text, learned from realtime-subtitle's CJK handling:
 * - scripts written without spaces (Han, kana, Hangul) do not keep word spaces between them;
 * - a space before/after East Asian punctuation is spurious;
 * - a half-width , . ? ! right after a CJK character is the full-width form ("你好,世界" -> "你好，世界");
 * - digits next to CJK lose the space ("第 3 集" -> "第3集"), decimals are untouched;
 * - Japanese also drops spaces around embedded Latin words ("そう Steam を 使う" -> "そうSteamを使う");
 *   Chinese keeps them ("我用 Steam 玩"), which is the usual style.
 *
 * English text is never changed, and a period after a Latin word ("SNS.") is left alone.
 */
private const val CJK = "\u3000-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff\uff00-\uffef"

private val SPACE_BEFORE_EAST_ASIAN_PUNCT =
    Regex("[ \\t\u3000]+(?=[。、，！？：；．…‥｡､」』）】〕》〉〗〙｣])")
/** A space between CJK and an ASCII , . ? ! ("你好 , 世界") is spurious too. */
private val SPACE_BEFORE_HALF_PUNCT_AFTER_CJK = Regex("(?<=[$CJK])[ \\t\u3000]+(?=[,.?!])")
private val SPACE_AFTER_EAST_ASIAN_PUNCT =
    Regex("(?<=[。、，！？：；．…‥｡､])[ \\t\u3000]+")
/** A space before ASCII punctuation ("SNS ." from the punctuation model) is spurious too. */
private val SPACE_BEFORE_ASCII_PUNCT = Regex("[ \\t\u3000]+(?=[,.?!])")
private val SPACE_BETWEEN_CJK = Regex("(?<=[$CJK])[ \\t\u3000]+(?=[$CJK])")
private val SPACE_BETWEEN_CJK_AND_DIGIT =
    Regex("(?<=[$CJK])[ \\t\u3000]+(?=[0-9])|(?<=[0-9])[ \\t\u3000]+(?=[$CJK])")
private val HALF_PUNCT_AFTER_CJK = Regex("(?<=[$CJK])([,.?!])")
private val SPACE_AROUND_LATIN_JA =
    Regex("(?<=[A-Za-z])[ \\t\u3000]+(?=[$CJK])|(?<=[$CJK])[ \\t\u3000]+(?=[A-Za-z])")
/** Japanese is written without spaces: drop any space that sits just before a CJK character ("SNS. を使う"). */
private val SPACE_BEFORE_CJK_JA = Regex("[ \\t\u3000]+(?=[$CJK])")

/**
 * Normalize [text] for captions and translation. [lang] is the language the text is written in: Japanese
 * additionally drops the spaces around embedded Latin words; Chinese keeps them; null (unknown) leaves them.
 */
fun normalizeText(text: String, lang: Lang?): String {
    if (text.isEmpty()) return text
    var s = text
    // before punctuation first, so "你好 , 世界" becomes "你好,世界"; then the comma can become full-width
    s = SPACE_BEFORE_EAST_ASIAN_PUNCT.replace(s, "")
    s = SPACE_BEFORE_HALF_PUNCT_AFTER_CJK.replace(s, "")
    s = HALF_PUNCT_AFTER_CJK.replace(s) { m ->
        when (m.value) {
            "," -> "，"; "." -> "。"; "?" -> "？"; "!" -> "！"; else -> m.value
        }
    }
    s = SPACE_AFTER_EAST_ASIAN_PUNCT.replace(s, "")
    s = SPACE_BEFORE_ASCII_PUNCT.replace(s, "")
    s = SPACE_BETWEEN_CJK.replace(s, "")
    s = SPACE_BETWEEN_CJK_AND_DIGIT.replace(s, "")
    if (lang == Lang.JA) {
        s = SPACE_AROUND_LATIN_JA.replace(s, "")
        s = SPACE_BEFORE_CJK_JA.replace(s, "")
    }
    return s.trim()
}
