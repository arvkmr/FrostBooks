package com.krossreg.emotion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EmotionCalibrationSearchTest {
    @Test
    fun `literary fixture is balanced and contains required contrasts`() {
        val file = File("src/main/assets/literary_calibration_fixture.tsv")
        val fixture = file.useLines { EmotionCalibrationSearch.parseFixture(it) }
        assertEquals(140, fixture.size)
        NarrationEmotion.entries.forEach { emotion -> assertEquals(20, fixture.count { it.expected == emotion }) }
        assertTrue(fixture.count { it.contextContrast } >= 28)
    }

    @Test
    fun `search applies quality constraints and deterministic tie breakers`() {
        val scores = NarrationEmotion.entries.flatMap { expected ->
            List(20) { index ->
                val target = FloatArray(7) { 0.01f }.also { it[expected.ordinal] = 0.94f }
                CalibrationScores(
                    LiteraryCalibrationCase(expected, index < 4, "before", "target", "after"),
                    target,
                    target.copyOf(),
                )
            }
        }
        val selected = EmotionCalibrationSearch.select(scores)
        assertNotNull(selected)
        assertEquals(0f, selected!!.calibration.contextWeight)
        assertEquals(0.85f, selected.calibration.confidenceThreshold)
        assertTrue(selected.macroF1 >= 0.99)
        assertTrue(selected.neutralPrecision >= 0.85)
        assertTrue(selected.contextContrastAccuracy >= 0.70)
    }
}
