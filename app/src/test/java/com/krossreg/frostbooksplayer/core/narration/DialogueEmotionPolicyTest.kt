package com.krossreg.frostbooksplayer.core.narration

import com.krossreg.emotion.EmotionPrediction
import com.krossreg.emotion.EmotionTargetKind
import com.krossreg.emotion.LiteraryNarrationSegmenter
import com.krossreg.emotion.NarrationEmotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class DialogueEmotionPolicyTest {
    @Test
    fun narrationIsAlwaysNeutralEvenWhenGivenAnEmotionalPrediction() {
        val angry = prediction(NarrationEmotion.ANGRY)

        val result = emotionPredictionForKind(EmotionTargetKind.NARRATION, angry)

        assertEquals(NarrationEmotion.NEUTRAL, result.emotion)
        assertEquals(1f, result.confidence)
    }

    @Test
    fun dialogueKeepsClassifierPrediction() {
        val fearful = prediction(NarrationEmotion.FEARFUL)

        val result = emotionPredictionForKind(EmotionTargetKind.DIALOGUE, fearful)

        assertSame(fearful, result)
    }

    @Test
    fun missingDialoguePredictionFallsBackToNeutral() {
        val result = emotionPredictionForKind(EmotionTargetKind.DIALOGUE, null)

        assertEquals(NarrationEmotion.NEUTRAL, result.emotion)
    }

    @Test
    fun mixedParagraphTagsOnlyTheCompleteQuotation() {
        val segments = LiteraryNarrationSegmenter.segment(
            3,
            "“Get out before I throw you out!” Mara placed the cup on the table.",
        )
        val predictions = segments.associate { segment ->
            val attempted = if (segment.kind == EmotionTargetKind.DIALOGUE) {
                prediction(NarrationEmotion.ANGRY)
            } else {
                // Even an accidental classifier result on narration must not escape the policy.
                prediction(NarrationEmotion.FEARFUL)
            }
            segment.id to emotionPredictionForKind(segment.kind, attempted)
        }
        val merged = LiteraryNarrationSegmenter.mergeAdjacent(segments, predictions)

        assertEquals(2, merged.size)
        assertEquals(EmotionTargetKind.DIALOGUE, merged[0].kind)
        assertEquals(NarrationEmotion.ANGRY, merged[0].predictedEmotion)
        assertEquals(EmotionTargetKind.NARRATION, merged[1].kind)
        assertEquals(NarrationEmotion.NEUTRAL, merged[1].predictedEmotion)
    }

    private fun prediction(emotion: NarrationEmotion) = EmotionPrediction(
        emotion = emotion,
        confidence = 0.9f,
        margin = 0.8f,
        probabilities = NarrationEmotion.entries.associateWith { if (it == emotion) 1f else 0f },
        tokenizationMs = 1.0,
        inferenceMs = 2.0,
    )
}
