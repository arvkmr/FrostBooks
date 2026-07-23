package com.krossreg.emotion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteraryNarrationSegmenterTest {
    @Test
    fun `provided example is one dialogue target and one narration target`() {
        val paragraph = "“And apologies in advance. We’ve no idea what it is. Or where we are.” Scorio rose to his feet, turning to face the huge amber slash full on."
        val targets = LiteraryNarrationSegmenter.targets(3, paragraph)
        assertEquals(2, targets.size)
        assertEquals(EmotionTargetKind.DIALOGUE, targets[0].kind)
        assertEquals("And apologies in advance. We've no idea what it is. Or where we are.", targets[0].targetText)
        assertEquals(EmotionTargetKind.NARRATION, targets[1].kind)
        assertEquals("Scorio rose to his feet, turning to face the huge amber slash full on.", targets[1].targetText)
    }

    @Test
    fun `apostrophes are not interpreted as dialogue`() {
        val targets = LiteraryNarrationSegmenter.targets(0, "He didn't know what we'd find. It wasn't reassuring.")
        assertTrue(targets.all { it.kind == EmotionTargetKind.NARRATION })
    }

    @Test
    fun `supports straight single and guillemet dialogue`() {
        val targets = LiteraryNarrationSegmenter.targets(0, "'Run now!' he cried.\n«Pourquoi?» she asked.")
        assertEquals(listOf(EmotionTargetKind.DIALOGUE, EmotionTargetKind.NARRATION, EmotionTargetKind.DIALOGUE, EmotionTargetKind.NARRATION), targets.map { it.kind })
    }

    @Test
    fun `paragraph boundaries remain hard boundaries`() {
        val segments = LiteraryNarrationSegmenter.segment(2, "First paragraph.\nSecond paragraph.")
        assertEquals(2, segments.size)
        assertFalse(segments[0].paragraphId == segments[1].paragraphId)
    }

    @Test
    fun `long targets remain under NeuTTS limit and retain stable offsets`() {
        val text = buildString { repeat(140) { append("word$it ") } }.trim()
        val segments = LiteraryNarrationSegmenter.segment(9, text)
        assertTrue(segments.size >= 2)
        assertTrue(segments.all { it.spokenText.length <= 500 })
        assertTrue(segments.all { text.substring(it.start, it.end) == it.originalText })
    }

    @Test
    fun `merge only joins matching paragraph kind and emotion`() {
        val text = "He stood. He waited. “Come here.”"
        val segments = LiteraryNarrationSegmenter.segment(0, text)
        val predictions = segments.associate { it.id to EmotionPrediction(NarrationEmotion.NEUTRAL, 0.9f, 0.8f, emptyMap(), 0.0, 0.0) }
        val merged = LiteraryNarrationSegmenter.mergeAdjacent(segments, predictions)
        assertEquals(2, merged.size)
        assertEquals(EmotionTargetKind.NARRATION, merged[0].kind)
        assertEquals(EmotionTargetKind.DIALOGUE, merged[1].kind)
    }
}
