package com.krossreg.emotion

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class EmotionClassifierInstrumentationTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun finiteProbabilitiesAndDeterministicCpuInference() = runBlocking {
        val paths = verifiedPaths()
        val classifier = EmotionClassifier(context)
        classifier.load(paths)
        val target = EmotionTarget("0:0:5", "I heard something behind the door.", "The house was empty.", "The latch slowly turned.", EmotionTargetKind.DIALOGUE, "0:0")
        val first = classifier.classifyBatch(listOf(target.copy(id = "0:0:5-a"))).single()
        val second = classifier.classifyBatch(listOf(target.copy(id = "0:0:5-b"))).single()
        assertTrue(first.probabilities.values.all(Float::isFinite))
        assertTrue(abs(first.probabilities.values.sum() - 1f) < 0.001f)
        NarrationEmotion.entries.forEach { emotion ->
            assertEquals(first.probabilities.getValue(emotion), second.probabilities.getValue(emotion), 0.00001f)
        }
        classifier.unload()
    }

    @Test
    fun cancellationIsCooperativeAndClassifierRemainsRestartable() = runBlocking {
        val paths = verifiedPaths()
        val classifier = EmotionClassifier(context)
        classifier.load(paths)
        val targets = List(64) { index ->
            EmotionTarget("cancel:$index", "Something moved in the darkness behind us $index.", "", "", EmotionTargetKind.NARRATION, "cancel")
        }
        val operation = async { classifier.classifyBatch(targets) }
        delay(5)
        classifier.cancel()
        val predictions = operation.await()
        assertEquals(64, predictions.size)
        classifier.unload()
        classifier.load(paths)
        assertTrue(classifier.classifyBatch(targets.take(1)).isNotEmpty())
        classifier.unload()
    }

    @Test
    fun fiveLoadUnloadCyclesDoNotInvalidateManager() = runBlocking {
        val paths = verifiedPaths()
        val classifier = EmotionClassifier(context)
        repeat(5) {
            classifier.load(paths)
            assertTrue(classifier.state.value == EmotionClassifierState.Ready)
            classifier.unload()
            assertTrue(classifier.state.value == EmotionClassifierState.Unloaded)
        }
    }

    private suspend fun verifiedPaths(): EmotionAssetPaths {
        val state = EmotionAssetRepository(context).verify()
        assumeTrue("Classifier model assets are absent; instrumentation inference skipped", state is EmotionAssetState.Ready)
        return (state as EmotionAssetState.Ready).paths
    }
}
