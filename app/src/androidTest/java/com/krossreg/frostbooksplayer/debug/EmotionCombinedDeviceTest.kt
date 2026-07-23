package com.krossreg.frostbooksplayer.debug

import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.krossreg.emotion.EmotionAssetState
import com.krossreg.emotion.EmotionAssetRepository
import com.krossreg.emotion.EmotionClassifier
import com.krossreg.emotion.LiteraryNarrationSegmenter
import com.krossreg.emotion.NarrationEmotion
import com.neuphonic.neutts.NeuTtsAssets
import com.neuphonic.neutts.NeuTtsEmotion
import com.neuphonic.neutts.NeuTtsManager
import com.neuphonic.neutts.NeuTtsRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EmotionCombinedDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val classifier = EmotionClassifier(context)
    private val neuTts = NeuTtsManager.getInstance(context)

    @After
    fun tearDown() = runBlocking {
        classifier.unload()
        neuTts.unload()
    }

    @Test
    fun suppliedExampleAndCombinedRtfDiagnostic() = runBlocking {
        val emotionAssets = EmotionAssetRepository(context).verify()
        val neuTtsAssets = NeuTtsAssets.paths(context)
        assumeTrue("Classifier assets unavailable", emotionAssets is EmotionAssetState.Ready)
        assumeTrue("NeuTTS assets unavailable", neuTtsAssets.gguf.isFile && neuTtsAssets.codec.isFile)
        classifier.load((emotionAssets as EmotionAssetState.Ready).paths)
        neuTts.load(neuTtsAssets)

        val suppliedTargets = LiteraryNarrationSegmenter.targets(0, SUPPLIED_EXAMPLE)
        val suppliedPredictions = classifier.classifyBatch(suppliedTargets)
        assertEquals(2, suppliedTargets.size)
        Log.i(TAG, "quality_example labels=${suppliedPredictions.joinToString { it.emotion.name }} " +
            "confidences=${suppliedPredictions.joinToString { it.confidence.toString() }}")

        // Warm-up is excluded from the diagnostic just as model loading is excluded.
        classifier.classifyBatch(LiteraryNarrationSegmenter.targets(90, "The lantern was already lit."))
        neuTts.synthesize(NeuTtsRequest("The lantern was already lit.", seed = 42L, threads = 4)) { true }

        var classificationMs = 0.0
        var synthesisComputeMs = 0L
        var generatedAudioMs = 0L
        TEST_TEXTS.forEachIndexed { index, text ->
            val targets = LiteraryNarrationSegmenter.targets(100 + index, text)
            val predictions = classifier.classifyBatch(targets)
            classificationMs += classifier.lastMetrics.value.tokenizationMs + classifier.lastMetrics.value.inferenceMs
            targets.zip(predictions).forEach { (target, prediction) ->
                val result = neuTts.synthesize(
                    NeuTtsRequest(
                        text = target.targetText,
                        emotion = prediction.emotion.toNeuTts(),
                        seed = 42L,
                        threads = 4,
                    ),
                ) { true }
                synthesisComputeMs += result.computeMs
                generatedAudioMs += result.audioDurationMs
            }
        }
        val classificationRtf = classificationMs / generatedAudioMs
        val synthesisRtf = synthesisComputeMs.toDouble() / generatedAudioMs
        val combinedRtf = (classificationMs + synthesisComputeMs) / generatedAudioMs
        Log.i(
            TAG,
            "targets=${TEST_TEXTS.size} classificationMs=$classificationMs synthesisComputeMs=$synthesisComputeMs " +
                "audioMs=$generatedAudioMs classificationRtf=$classificationRtf synthesisRtf=$synthesisRtf combinedRtf=$combinedRtf",
        )
        assertTrue("Combined RTF must be finite", combinedRtf.isFinite())
    }

    private fun NarrationEmotion.toNeuTts(): NeuTtsEmotion = when (this) {
        NarrationEmotion.ANGRY -> NeuTtsEmotion.ANGRY
        NarrationEmotion.DISGUSTED -> NeuTtsEmotion.DISGUSTED
        NarrationEmotion.FEARFUL -> NeuTtsEmotion.FEARFUL
        NarrationEmotion.HAPPY -> NeuTtsEmotion.HAPPY
        NarrationEmotion.NEUTRAL -> NeuTtsEmotion.NEUTRAL
        NarrationEmotion.SAD -> NeuTtsEmotion.SAD
        NarrationEmotion.SURPRISED -> NeuTtsEmotion.SURPRISED
    }

    companion object {
        private const val TAG = "EmotionCombinedBench"
        private const val SUPPLIED_EXAMPLE =
            "“And apologies in advance. We’ve no idea what it is. Or where we are.” Scorio rose to his feet, turning to face the huge amber slash full on."
        private val TEST_TEXTS = listOf(
            "“Don't open that door,” Mira whispered.",
            "The morning sun poured across the kitchen as Theo laughed and pulled everyone into a hug.",
            "The chamber had gone silent. Beyond the old windows, a train crossed the valley, its whistle fading into the early morning air.",
        )
    }
}
