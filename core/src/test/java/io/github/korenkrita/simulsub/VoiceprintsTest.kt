package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VoiceprintsTest {
    private fun basis(i: Int): FloatArray = FloatArray(VoiceprintMath.DIM).also { it[i] = 1f }
    private fun tempFile() = File(File(System.getProperty("java.io.tmpdir"), "simulsub-vp-${System.nanoTime()}").apply { mkdirs() }, "voiceprints.json")

    @Test
    fun matchRequiresThresholdAndMargin() {
        val a = VoiceprintProfile("a", "A", listOf(VoiceprintTemplate("t1", basis(0).toList())))
        val b = VoiceprintProfile("b", "B", listOf(VoiceprintTemplate("t2", basis(1).toList())))
        val hit = VoiceprintMath.match(listOf(a, b), basis(0).toList())
        assertNotNull(hit)
        assertEquals("a", hit!!.profile.id)
        assertEquals(1.0, hit.score, 0.0001)

        val tied = FloatArray(VoiceprintMath.DIM) { if (it == 0 || it == 1) 1f else 0f }
        assertNull(VoiceprintMath.match(listOf(a, b), tied.toList())) // same score, no 0.08 margin

        val query = FloatArray(VoiceprintMath.DIM) { if (it == 0 || it == 1) 1f else 0f }
        assertNull(VoiceprintMath.match(listOf(a, b), query.toList()))
        assertNotNull(VoiceprintMath.match(listOf(a, b), basis(0).toList(), threshold = 0.5, margin = 0.0))
    }

    @Test
    fun storeMergesCloseTemplatesPersistsAndMatches() {
        val file = tempFile()
        val store = VoiceprintStore(file)
        val first = store.addTemplate(" 张三 ", basis(0), 4.0, meetingId = "m1", now = 1000L)
        assertEquals("张三", first.name)
        assertEquals(1, first.templates.size)

        val merged = store.addTemplate("张三", basis(0), 2.0, meetingId = "m2", now = 2000L)
        assertEquals(1, merged.templates.size)
        assertEquals(6.0, merged.templates[0].seconds, 0.001)
        assertEquals(1, store.list().size)

        val second = store.addTemplate("张三", basis(1), 3.0, meetingId = "m3", now = 3000L)
        assertEquals(2, second.templates.size)

        val reloaded = VoiceprintStore(file)
        assertEquals(1, reloaded.list().size)
        assertEquals(2, reloaded.list()[0].templates.size)
        assertEquals("张三", reloaded.list()[0].name)

        val match = VoiceprintMath.match(reloaded.list(), basis(0).toList())
        assertNotNull(match)
        assertEquals("张三", match!!.profile.name)
        assertTrue(match.score > 0.99)

        reloaded.remove(reloaded.list()[0].id)
        assertEquals(0, VoiceprintStore(file).list().size)
    }

    @Test
    fun centroidIsNormalizedAndWeighted() {
        val clips = listOf(basis(0) to 1.0, basis(1) to 3.0)
        val c = VoiceprintMath.centroid(clips)
        assertEquals(VoiceprintMath.DIM, c.size)
        val norm = kotlin.math.sqrt(c.sumOf { it.toDouble() * it })
        assertEquals(1.0, norm, 0.0001)
        assertEquals(0.25 / kotlin.math.sqrt(0.0625 + 0.5625), c[0].toDouble(), 0.0005)
    }
}
