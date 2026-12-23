package io.github.korenkrita.simulsub

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime

/** One finished sentence of a saved meeting, timed from the recording's start. */
data class MeetingLine(
    val id: Long,
    val startMs: Long,
    val endMs: Long,
    val source: String,
    val target: String,
)

/** A saved meeting (live caption session or an imported audio file) and its minutes, if generated. */
data class MeetingRecord(
    val id: String,
    val title: String,
    /** local ISO time "yyyy-MM-dd HH:mm:ss" */
    val startedAt: String,
    val durationMs: Long,
    val sourceLang: String,
    val targetLang: String,
    val scene: String,
    val engine: String,
    val lines: List<MeetingLine>,
    /** file name inside the meeting store, e.g. "<id>.wav" */
    val audioFile: String? = null,
    val imported: Boolean = false,
    val minutes: String? = null,
    val minutesAt: String? = null,
    /** post-processing version rebuilt from the saved WAV; the original [lines] is always kept */
    val recutLines: List<MeetingLine>? = null,
    val recutAt: String? = null,
    val recutEngine: String? = null,
) {
    fun linesFor(recut: Boolean): List<MeetingLine> =
        if (recut && recutLines != null) recutLines else lines

    fun toJson(): String = JSONObject().apply {
        put("version", 1)
        put("id", id); put("title", title); put("startedAt", startedAt); put("durationMs", durationMs)
        put("sourceLang", sourceLang); put("targetLang", targetLang); put("scene", scene); put("engine", engine)
        put("audioFile", audioFile ?: JSONObject.NULL)
        put("imported", imported)
        put("minutes", minutes ?: JSONObject.NULL)
        put("minutesAt", minutesAt ?: JSONObject.NULL)
        put("recutAt", recutAt ?: JSONObject.NULL)
        put("recutEngine", recutEngine ?: JSONObject.NULL)
        fun linesArray(list: List<MeetingLine>) = JSONArray().apply {
            for (l in list) put(JSONObject().apply {
                put("id", l.id); put("startMs", l.startMs); put("endMs", l.endMs)
                put("source", l.source); put("target", l.target)
            })
        }
        put("lines", linesArray(lines))
        put("recutLines", recutLines?.let { linesArray(it) } ?: JSONObject.NULL)
    }.toString(1)

    companion object {
        private fun readLines(arr: JSONArray?): List<MeetingLine>? {
            if (arr == null) return null
            return (0 until arr.length()).mapNotNull { i ->
                val l = arr.optJSONObject(i) ?: return@mapNotNull null
                MeetingLine(l.optLong("id"), l.optLong("startMs"), l.optLong("endMs"),
                    l.optString("source"), l.optString("target"))
            }
        }

        fun fromJson(text: String): MeetingRecord? = runCatching {
            val o = JSONObject(text)
            val lines = readLines(o.optJSONArray("lines")) ?: emptyList()
            val recut = if (o.isNull("recutLines")) null else readLines(o.optJSONArray("recutLines"))
            MeetingRecord(
                id = o.getString("id"), title = o.optString("title"), startedAt = o.optString("startedAt"),
                durationMs = o.optLong("durationMs"), sourceLang = o.optString("sourceLang"),
                targetLang = o.optString("targetLang"), scene = o.optString("scene"), engine = o.optString("engine"),
                lines = lines,
                audioFile = o.optString("audioFile").takeIf { it.isNotEmpty() && !o.isNull("audioFile") },
                imported = o.optBoolean("imported"),
                minutes = o.optString("minutes").takeIf { it.isNotEmpty() && !o.isNull("minutes") },
                minutesAt = o.optString("minutesAt").takeIf { it.isNotEmpty() && !o.isNull("minutesAt") },
                recutLines = recut,
                recutAt = o.optString("recutAt").takeIf { it.isNotEmpty() && !o.isNull("recutAt") },
                recutEngine = o.optString("recutEngine").takeIf { it.isNotEmpty() && !o.isNull("recutEngine") },
            )
        }.getOrNull()
    }
}

/** Meeting files under a directory: one `<id>.json` per meeting plus its optional `<id>.wav`. */
class MeetingStore(val dir: File) {
    init { dir.mkdirs() }

    fun list(): List<MeetingRecord> = (dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray())
        .mapNotNull { f -> runCatching { MeetingRecord.fromJson(f.readText()) }.getOrNull() }
        .sortedWith(compareByDescending<MeetingRecord> { it.startedAt }.thenByDescending { it.id })

    fun load(id: String): MeetingRecord? = fileFor(id, ".json").takeIf { it.isFile }?.let {
        runCatching { MeetingRecord.fromJson(it.readText()) }.getOrNull()
    }

    /** Writes `<id>.json` atomically. */
    fun save(record: MeetingRecord) {
        dir.mkdirs()
        val target = fileFor(record.id, ".json")
        val tmp = File(dir, "${record.id}.json.tmp")
        tmp.writeText(record.toJson(), Charsets.UTF_8)
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    fun delete(id: String) {
        fileFor(id, ".json").delete()
        fileFor(id, ".wav").delete()
        fileFor(id, ".minutes.md").delete()
    }

    fun audioFile(record: MeetingRecord): File? = record.audioFile?.let { File(dir, it) }?.takeIf { it.isFile }
    fun audioPath(id: String): File = fileFor(id, ".wav")

    /** A new local-time id, never colliding with an existing file. */
    fun newId(now: LocalDateTime = LocalDateTime.now()): String {
        val base = now.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        var id = base
        var n = 1
        while (fileFor(id, ".json").exists() || fileFor(id, ".wav").exists()) id = "$base-${n++}"
        return id
    }

    private fun fileFor(id: String, ext: String): File {
        // ids are generated by us (digits, '-'); a corrupt record cannot escape the directory
        require(id.isNotEmpty() && id.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        return File(dir, id + ext)
    }
}

fun MeetingRecord.withMinutes(markdown: String, at: String): MeetingRecord = copy(minutes = markdown, minutesAt = at)

fun TranscriptLine.toMeetingLine() = MeetingLine(id, startMs, endMs, source, target)
