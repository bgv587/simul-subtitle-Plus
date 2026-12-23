package io.github.korenkrita.simulsub

import org.junit.Assert.assertTrue
import org.junit.Test

class MinutesTest {
    private val record = MeetingRecord(
        id = "m1", title = "周会", startedAt = "2026-12-23 10:00:00", durationMs = 120_000,
        sourceLang = "日语", targetLang = "中文", scene = "通用", engine = "SenseVoice",
        lines = listOf(
            MeetingLine(1, 5_000, 8_000, "来週リリースします", "下周发布"),
            MeetingLine(2, 10_000, 13_000, "担当は田中です", "负责人是田中"),
        ),
    )

    @Test
    fun validClaimsKeepCitationAndInvalidQuoteIsMarkedUnverified() {
        val json = """
        {
          "title": "发布周会",
          "brief": {"paragraph": [{"text":"会议讨论了下周发布","evidence":[{"id":"s0001","quote":"下周发布"}]}]},
          "summary": [{"text":"确定下周发布","evidence":[{"id":"s0001","quote":"下周发布"}]}],
          "decisions": [{"text":"计划下周上线","evidence":[{"id":"s0001","quote":"已经上线"}]}],
          "actions": [{"task":"准备发布","owner":"田中","due":"—","evidence":[{"id":"s0002","quote":"负责人是田中"}]}],
          "openQuestions": []
        }
        """.trimIndent()
        val md = renderMinutes(record, json)
        assertTrue(md.contains("# 发布周会"))
        assertTrue(md.contains("确定下周发布 [s0001 00:00:05]"))
        // quote "已经上线" is not in the transcript: never shown as support
        assertTrue(md.contains("计划下周上线 〔未核实〕"))
        assertTrue(md.contains("- [ ] 准备发布 — 负责人：田中"))
        assertTrue(md.contains("[s0002 00:00:10]"))
        assertTrue(md.contains("## 转写"))
    }

    @Test
    fun transcriptIdsAndTimesAreStable() {
        val t = minutesTranscript(record)
        assertTrue(t.contains("[s0001 00:00:05] 下周发布"))
        assertTrue(t.contains("[s0002 00:00:10] 负责人是田中"))
    }

    @Test
    fun verifierVerdictsParseAndAppendSuffixOnlyToCheckedClaims() {
        val draft = """
        {
          "title": "发布周会",
          "summary": [
            {"text":"确定下周发布","evidence":[{"id":"s0001","quote":"下周发布"}]},
            {"text":"团队已经上线","evidence":[{"id":"s0001","quote":"下周发布"}]}
          ],
          "actions": [{"task":"准备发布","owner":"田中","due":"—","evidence":[{"id":"s0002","quote":"负责人是田中"}]}]
        }
        """.trimIndent()
        val claims = claimsOf(org.json.JSONObject(draft))
        val raw = """
        {"verdicts":[{"i":0,"verdict":"supported"},{"i":1,"verdict":"unsupported"},{"i":2,"verdict":"partial"}]}
        """.trimIndent()
        val verdicts = parseVerdicts(raw, claims)
        val md = renderMinutes(record, draft, verdicts)
        assertTrue(md.contains("确定下周发布 [s0001 00:00:05]\n"))
        assertTrue(md.contains("团队已经上线 [s0001 00:00:05]〔复核：不支持〕"))
        assertTrue(md.contains("准备发布 — 负责人：田中；截止：— [s0002 00:00:10]〔复核：部分支持〕"))
        // invalid JSON and out-of-range indices are ignored, never fail rendering
        assertTrue(parseVerdicts("not json", claims).isEmpty())
        assertTrue(parseVerdicts("""{"verdicts":[{"i":9,"verdict":"unsupported"}]}""", claims).isEmpty())
    }
}
