package io.github.korenkrita.simulsub

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Local speaker voiceprints: normalized 256-d WeSpeaker vectors stored per named profile.
 * Matching is conservative (best template per profile must clear an absolute threshold and a margin
 * over the runner-up), the same rule as dsh-meeting's voiceprints.js. Everything stays on this machine.
 */
data class VoiceprintTemplate(
    val id: String,
    val vector: List<Float>,
    val seconds: Double = 1.0,
    val updatedAt: Long = 0L,
)

data class VoiceprintProfile(
    val id: String,
    val name: String,
    val templates: List<VoiceprintTemplate>,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

data class VoiceprintMatch(val profile: VoiceprintProfile, val score: Double, val runnerUp: Double)

object VoiceprintMath {
    const val DIM = 256
    const val MATCH_THRESHOLD = 0.55
    const val MATCH_MARGIN = 0.08
    const val TEMPLATE_MERGE_THRESHOLD = 0.8
    const val MAX_TEMPLATES = 5

    fun normalize(v: FloatArray): FloatArray {
        val out = v.copyOf()
        var norm = 0.0
        for (x in out) norm += x.toDouble() * x
        norm = kotlin.math.sqrt(norm)
        if (norm == 0.0) return out
        for (i in out.indices) out[i] = (out[i] / norm).toFloat()
        return out
    }

    fun cosine(a: List<Float>, b: List<Float>): Double {
        if (a.size != b.size || a.isEmpty()) return -1.0
        var dot = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble(); val y = b[i].toDouble()
            dot += x * y; na += x * x; nb += y * y
        }
        val denom = kotlin.math.sqrt(na) * kotlin.math.sqrt(nb)
        return if (denom == 0.0) 0.0 else dot / denom
    }

    /** Normalized duration-weighted centroid of (embedding, seconds) clips. */
    fun centroid(clips: List<Pair<FloatArray, Double>>): List<Float> {
        if (clips.isEmpty()) return emptyList()
        val dim = clips.first().first.size
        val sum = DoubleArray(dim)
        var total = 0.0
        for ((vector, seconds) in clips) {
            if (vector.size != dim) continue
            val weight = maxOf(0.01, seconds)
            val n = normalize(vector)
            for (i in 0 until dim) sum[i] += n[i] * weight
            total += weight
        }
        if (total == 0.0) return emptyList()
        val out = FloatArray(dim) { i -> (sum[i] / total).toFloat() }
        return normalize(out).toList()
    }

    fun match(
        profiles: List<VoiceprintProfile>,
        query: List<Float>,
        threshold: Double = MATCH_THRESHOLD,
        margin: Double = MATCH_MARGIN,
    ): VoiceprintMatch? {
        if (query.size != DIM) return null
        var best: VoiceprintProfile? = null
        var bestScore = -2.0
        var runnerUp = -2.0
        for (profile in profiles) {
            var score = -2.0
            for (template in profile.templates) {
                val s = cosine(query, template.vector)
                if (s > score) score = s
            }
            if (score > bestScore) {
                runnerUp = bestScore
                bestScore = score
                best = profile
            } else if (score > runnerUp) {
                runnerUp = score
            }
        }
        if (best == null || bestScore < threshold || bestScore - runnerUp < margin) return null
        return VoiceprintMatch(best, bestScore, runnerUp)
    }
}

class VoiceprintStore(val file: File) {
    private var profiles: List<VoiceprintProfile> = load()

    fun list(): List<VoiceprintProfile> = profiles

    fun reload(): List<VoiceprintProfile> {
        profiles = load()
        return profiles
    }

    fun remove(id: String) {
        profiles = profiles.filterNot { it.id == id }
        save()
    }

    fun clear() {
        profiles = emptyList()
        save()
    }

    /** Add a template to the profile with [name] (trimmed), or create a new profile. */
    fun addTemplate(
        name: String,
        vector: FloatArray,
        seconds: Double,
        meetingId: String? = null,
        now: Long = System.currentTimeMillis(),
    ): VoiceprintProfile {
        require(vector.size == VoiceprintMath.DIM) { "声纹向量需要 ${VoiceprintMath.DIM} 维，实际 ${vector.size}" }
        val clean = name.trim().take(80).ifBlank { "未命名说话人" }
        val normalized = VoiceprintMath.normalize(vector)
        val existing = profiles.firstOrNull { it.name == clean }
        val templateId = UUID.randomUUID().toString()
        if (existing == null) {
            val created = VoiceprintProfile(
                id = UUID.randomUUID().toString(), name = clean,
                templates = listOf(VoiceprintTemplate(templateId, normalized.toList(), maxOf(0.1, seconds), now)),
                createdAt = now, updatedAt = now,
            )
            profiles = profiles + created
            save()
            return created
        }
        // Very close samples of the same speaker are folded into one template; otherwise keep a bounded set.
        val templates = existing.templates.toMutableList()
        var bestIdx = -1
        var bestScore = -2.0
        for (i in templates.indices) {
            val s = VoiceprintMath.cosine(normalized.toList(), templates[i].vector)
            if (s > bestScore) { bestScore = s; bestIdx = i }
        }
        if (bestIdx >= 0 && bestScore >= VoiceprintMath.TEMPLATE_MERGE_THRESHOLD) {
            val old = templates[bestIdx]
            val oldWeight = minOf(60.0, maxOf(0.01, old.seconds))
            val newWeight = minOf(60.0, maxOf(0.01, seconds))
            val total = oldWeight + newWeight
            val merged = FloatArray(VoiceprintMath.DIM) { i ->
                ((old.vector[i] * oldWeight + normalized[i] * newWeight) / total).toFloat()
            }
            templates[bestIdx] = old.copy(
                vector = VoiceprintMath.normalize(merged).toList(),
                seconds = minOf(60.0, total),
                updatedAt = now,
            )
        } else {
            templates += VoiceprintTemplate(templateId, normalized.toList(), maxOf(0.1, seconds), now)
            while (templates.size > VoiceprintMath.MAX_TEMPLATES) templates.removeAt(0)
        }
        val updated = existing.copy(templates = templates, updatedAt = now)
        profiles = profiles.map { if (it.id == existing.id) updated else it }
        save()
        return updated
    }

    private fun load(): List<VoiceprintProfile> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (root.optString("model", "wespeaker-resnet34") != "wespeaker-resnet34") return emptyList()
            val arr = root.optJSONArray("profiles") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                val p = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = p.optString("name").trim().take(80)
                if (name.isEmpty()) return@mapNotNull null
                val ts = p.optJSONArray("templates") ?: JSONArray()
                val templates = (0 until ts.length()).mapNotNull { j ->
                    val t = ts.optJSONObject(j) ?: return@mapNotNull null
                    val v = t.optJSONArray("vector") ?: return@mapNotNull null
                    if (v.length() != VoiceprintMath.DIM) return@mapNotNull null
                    VoiceprintTemplate(
                        id = t.optString("id").ifBlank { UUID.randomUUID().toString() },
                        vector = (0 until v.length()).map { k -> v.optDouble(k).toFloat() },
                        seconds = maxOf(0.1, t.optDouble("seconds", 1.0)),
                        updatedAt = t.optLong("updatedAt", 0L),
                    )
                }.filter { it.vector.size == VoiceprintMath.DIM }
                if (templates.isEmpty()) null else VoiceprintProfile(
                    id = p.optString("id").ifBlank { UUID.randomUUID().toString() }, name = name,
                    templates = templates, createdAt = p.optLong("createdAt", 0L), updatedAt = p.optLong("updatedAt", 0L),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun save() {
        file.parentFile?.mkdirs()
        val root = JSONObject().apply {
            put("version", 1)
            put("model", "wespeaker-resnet34")
            put("profiles", JSONArray().apply {
                for (p in profiles) put(JSONObject().apply {
                    put("id", p.id); put("name", p.name)
                    put("createdAt", p.createdAt); put("updatedAt", p.updatedAt)
                    put("templates", JSONArray().apply {
                        for (t in p.templates) put(JSONObject().apply {
                            put("id", t.id); put("seconds", t.seconds); put("updatedAt", t.updatedAt)
                            put("vector", JSONArray().apply { for (x in t.vector) put(x.toDouble()) })
                        })
                    })
                })
            })
        }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(root.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(root.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
