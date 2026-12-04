package io.github.korenkrita.simulsub

/**
 * A free, local "is this sentence finished?" rule for the sentence-end candidate at a pause.
 *
 * It is not a language model: it only looks at the tail of the recognized text. A sentence ending
 * punctuation (。！？.!?) means finished; a comma-like mark or a clause-final particle/connector means the
 * speaker is still going. Anything else is treated as finished, so without punctuation this changes
 * nothing.
 */
private val CLOSING = "」』”’）)]】〕》〉\"'"
private val ENDERS = "。！？.!?"
private val CONTINUERS = "，、,;；:：…"

/** Japanese clause endings that almost never finish a sentence. */
private val JA_TAILS = listOf(
    "て", "で", "けど", "けれど", "けれども", "から", "ので", "し", "が", "を", "に", "は", "も", "と",
    "って", "たら", "なら", "ながら", "つつ", "のに", "ば", "へ", "や",
)

/** Chinese connectors that leave the clause open when they end it. Only multi-character ones: single
 *  characters are too often the end of an ordinary word (现在 ends in 在, 总和 ends in 和). */
private val ZH_TAILS = listOf(
    "因为", "所以", "但是", "然后", "如果", "虽然", "而且", "不过", "就是", "的话", "的时候", "还有",
    "以及", "或者", "还是",
)

fun looksUnfinished(text: String): Boolean {
    var t = text.trim()
    // a closing quote/bracket belongs to the sentence, not to its last word
    while (t.isNotEmpty() && t.last() in CLOSING) t = t.dropLast(1).trimEnd()
    if (t.isEmpty()) return false
    if (t.last() in ENDERS) return false
    if (t.last() in CONTINUERS) return true
    if (JA_TAILS.any { t.endsWith(it) }) return true
    if (ZH_TAILS.any { t.endsWith(it) }) return true
    return false
}
