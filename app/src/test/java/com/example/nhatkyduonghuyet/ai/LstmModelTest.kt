package com.example.nhatkyduonghuyet.ai

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LstmModelTest {
    private fun assets(name: String): String =
        listOf("src/main/assets/$name", "app/src/main/assets/$name").map(::File).first { it.exists() }.readText()

    private val model = LstmModel.fromJson(assets("lstm_weights.json"))

    @Test
    fun matchesPythonReferenceOutputs() {
        val probe = assets("lstm_weights_probe.json")
        val inputs = Regex("\\[[-0-9., ]+\\]").findAll(probe.substringAfter("\"inputs\":").substringBefore("\"expected\""))
            .map { m -> m.value.trim('[', ']').split(',').map { it.toFloat() } }.toList()
        val expected = probe.substringAfter("\"expected\":").trim('[', ']', '}', ' ').split(',').map { it.trim(']', '}', ' ').toFloat() }
        assertEquals(3, inputs.size)
        inputs.forEachIndexed { i, raw ->
            val n = Normalizer.normalize(raw.toFloatArray())
            val got = Normalizer.denormalize(model.predictNormalized(n))
            assertEquals("mẫu $i", expected[i], got, 0.01f)
        }
    }

    @Test
    fun predictionsStayFiniteAndPlausibleAcrossRange() {
        for (level in listOf(2.5f, 5f, 8f, 12f, 20f)) {
            val raw = FloatArray(5) { level + (it % 2) * 1.5f }
            val out = Normalizer.denormalize(model.predictNormalized(Normalizer.normalize(raw)))
            assertTrue("level=$level out=$out", out.isFinite() && out in (level - 8f)..(level + 8f))
        }
    }

    @Test
    fun rejectsMalformedWeights() {
        val broken = assets("lstm_weights.json").replace("\"hidden\":8", "\"hidden\":9")
        val r = runCatching { LstmModel.fromJson(broken) }
        assertTrue(r.isFailure)
    }
}
