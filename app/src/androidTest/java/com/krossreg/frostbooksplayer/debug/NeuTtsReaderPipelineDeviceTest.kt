package com.krossreg.frostbooksplayer.debug

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.krossreg.emotion.EmotionAssetRepository
import com.krossreg.emotion.EmotionAssetState
import com.krossreg.frostbooksplayer.core.TtsPlayer
import com.krossreg.frostbooksplayer.core.narration.NarrationCoordinator
import com.krossreg.frostbooksplayer.core.narration.NeuTtsReaderNarrationEngine
import com.krossreg.frostbooksplayer.core.narration.ReaderNarrationListener
import com.krossreg.frostbooksplayer.core.narration.ReaderNarrationSegment
import com.krossreg.frostbooksplayer.ui.reader.EbookReaderViewModel
import com.neuphonic.neutts.NeuTtsAssets
import com.neuphonic.neutts.NeuTtsEmotion
import com.neuphonic.neutts.NeuTtsSpeaker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class NeuTtsReaderPipelineDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val coordinator = NarrationCoordinator.getInstance(context)
    private val engine = NeuTtsReaderNarrationEngine.getInstance(context)

    @After
    fun tearDown() = runBlocking {
        engine.unload()
        coordinator.unload()
    }

    @Test
    fun dialogueOnlyPolicyStreamsThroughReaderAudioTrackInOrder() = runBlocking {
        val emotionAssets = EmotionAssetRepository(context).verify()
        val neuAssets = NeuTtsAssets.paths(context)
        assumeTrue("Classifier assets unavailable", emotionAssets is EmotionAssetState.Ready)
        assumeTrue("NeuTTS assets unavailable", neuAssets.gguf.isFile && neuAssets.codec.isFile)

        // Attach the real Media3 bridge. This reproduces the reader configuration and
        // catches any worker-thread call into SimpleBasePlayer.invalidateState().
        lateinit var media3Player: TtsPlayer
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            media3Player = TtsPlayer(context)
        }

        val text = "“Get away from the door!” Mara placed the lamp on the table and watched the rain."
        val segments = coordinator.prepare(
            sentences = listOf(EbookReaderViewModel.SentenceOffset(text, 7, 0, text.length)),
            automaticDialogueEmotion = true,
        )

        assertEquals(1, coordinator.lastDialogueTargetCount)
        assertEquals(1, coordinator.lastNarrationTargetCount)
        assertEquals(2, segments.size)
        assertEquals(NeuTtsEmotion.NEUTRAL, segments.last().emotion)

        val startedIds = Collections.synchronizedList(mutableListOf<String>())
        val callbacksOnMain = AtomicBoolean(true)
        val completed = CompletableDeferred<Unit>()
        val listener = object : ReaderNarrationListener {
            override fun onSegmentStarted(segment: ReaderNarrationSegment) {
                callbacksOnMain.compareAndSet(true, Looper.myLooper() == Looper.getMainLooper())
                startedIds += segment.id
            }

            override fun onNarrationComplete() {
                callbacksOnMain.compareAndSet(true, Looper.myLooper() == Looper.getMainLooper())
                completed.complete(Unit)
            }

            override fun onFailure(message: String) {
                completed.completeExceptionally(AssertionError(message))
            }
        }
        engine.addListener(listener)
        try {
            engine.start(segments, NeuTtsSpeaker.EMILY)
            engine.finishNarration()
            withTimeout(300_000L) { completed.await() }
            assertTrue("Reader AudioTrack emitted no segment callbacks", startedIds.isNotEmpty())
            assertEquals(segments.map { it.id }, startedIds)
            assertTrue("Reader callbacks must be delivered on the main thread", callbacksOnMain.get())
        } finally {
            engine.removeListener(listener)
            InstrumentationRegistry.getInstrumentation().runOnMainSync { media3Player.release() }
        }
    }
}
