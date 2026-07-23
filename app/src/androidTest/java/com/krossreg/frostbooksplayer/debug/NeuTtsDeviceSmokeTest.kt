package com.krossreg.frostbooksplayer.debug

import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.neuphonic.neutts.NeuTtsAssets
import com.neuphonic.neutts.NeuTtsFailure
import com.neuphonic.neutts.NeuTtsManager
import com.neuphonic.neutts.NeuTtsReferenceProfile
import com.neuphonic.neutts.NeuTtsRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicLong

@RunWith(AndroidJUnit4::class)
class NeuTtsDeviceSmokeTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val manager = NeuTtsManager.getInstance(context)

    @After
    fun tearDown() = runBlocking {
        manager.unload()
    }

    @Test
    fun previewPlayerDrainsQueuedTail() = runBlocking {
        val player = PreviewPcmPlayer()
        val oneSecondOfSilence = ByteArray(NeuTtsManager.SAMPLE_RATE * 2)
        val started = System.nanoTime()
        try {
            player.start()
            assertTrue(player.enqueue(oneSecondOfSilence))
            player.finish()
            while (player.isActiveForTest() && elapsedMs(started) < AUDIO_DRAIN_TIMEOUT_MS) {
                delay(20)
            }
            assertTrue("AudioTrack did not finish draining", !player.isActiveForTest())
            assertTrue(
                "AudioTrack released before queued PCM was presented",
                elapsedMs(started) >= MINIMUM_ONE_SECOND_DRAIN_MS,
            )
        } finally {
            player.stop()
        }
    }

    @Test
    fun reachesFirstStreamingPcm() = runBlocking {
        val paths = NeuTtsAssets.paths(context)
        assumeTrue(
            "NeuTTS model assets are not installed for this debug app",
            paths.gguf.isFile && paths.codec.isFile,
        )

        manager.load(paths)
        val pcmBytes = AtomicLong()
        val watchdog = launch {
            delay(FIRST_AUDIO_TIMEOUT_MS)
            manager.cancel()
        }

        try {
            manager.synthesize(
                request = NeuTtsRequest(text = "Hello.", seed = 42L, threads = 4),
                sink = { pcm ->
                    pcmBytes.addAndGet(pcm.size.toLong())
                    false
                },
            )
        } catch (cancelled: NeuTtsFailure.Cancelled) {
            // The sink deliberately stops generation after proving that PCM can stream.
        } finally {
            watchdog.cancel()
        }

        assertTrue("NeuTTS did not produce a PCM chunk", pcmBytes.get() > 0L)
    }

    @Test
    fun reportsFixedPhrasePerformance() = runBlocking {
        val paths = NeuTtsAssets.paths(context)
        assumeTrue(
            "NeuTTS model assets are not installed for this debug app",
            paths.gguf.isFile && paths.codec.isFile,
        )

        manager.load(paths)
        val profileThreads = InstrumentationRegistry.getArguments()
            .getString(THREADS_ARGUMENT)
            ?.toIntOrNull()
            ?.takeIf { it in 1..6 }
            ?: 4
        val codecFrames = InstrumentationRegistry.getArguments()
            .getString(CODEC_FRAMES_ARGUMENT)
            ?.toIntOrNull()
            ?.takeIf { it == 25 || it == 50 }
            ?: 25
        val referenceProfile = InstrumentationRegistry.getArguments()
            .getString(REFERENCE_PROFILE_ARGUMENT)
            ?.let { value ->
                NeuTtsReferenceProfile.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
            }
            ?: NeuTtsReferenceProfile.SHORT
        val pcmBytes = AtomicLong()
        val watchdog = launch {
            delay(FULL_SYNTHESIS_TIMEOUT_MS)
            manager.cancel()
        }
        val result = try {
            manager.synthesize(
                request = NeuTtsRequest(
                    text = PERFORMANCE_TEXT,
                    seed = 42L,
                    threads = profileThreads,
                    codecFramesPerChunk = codecFrames,
                    referenceProfile = referenceProfile,
                ),
                sink = { pcm ->
                    pcmBytes.addAndGet(pcm.size.toLong())
                    true
                },
            )
        } finally {
            watchdog.cancel()
        }

        Log.i(
            BENCHMARK_TAG,
            "threads=$profileThreads codecFrames=$codecFrames reference=${referenceProfile.name} " +
                "tokens=${result.acousticTokenCount} " +
                "firstAudioMs=${result.firstAudioMs} " +
                "synthesisMs=${result.synthesisMs} audioMs=${result.audioDurationMs} " +
                "computeMs=${result.computeMs} prefillMs=${result.prefillMs} " +
                "generationMs=${result.generationMs} codecMs=${result.codecMs} " +
                "postprocessMs=${result.postprocessMs} sinkWaitMs=${result.sinkWaitMs} " +
                "tokensPerSecond=${result.tokensPerSecond} rtf=${result.realTimeFactor} " +
                "computeRtf=${result.computeRealTimeFactor} " +
                "generationTokensPerSecond=${result.generationTokensPerSecond} " +
                "generationRtf=${result.generationRealTimeFactor} " +
                "steadyStateRtf=${result.steadyStateRealTimeFactor} " +
                "pcmBytes=${pcmBytes.get()}",
        )
        assertTrue("NeuTTS produced no PCM", pcmBytes.get() > 0L)
        assertTrue("NeuTTS RTF must be finite", result.realTimeFactor.isFinite())
    }

    private companion object {
        const val BENCHMARK_TAG = "NeuTtsBenchmark"
        const val FIRST_AUDIO_TIMEOUT_MS = 180_000L
        const val FULL_SYNTHESIS_TIMEOUT_MS = 300_000L
        const val AUDIO_DRAIN_TIMEOUT_MS = 5_000L
        const val MINIMUM_ONE_SECOND_DRAIN_MS = 750L
        const val THREADS_ARGUMENT = "neuttsThreads"
        const val CODEC_FRAMES_ARGUMENT = "neuttsCodecFrames"
        const val REFERENCE_PROFILE_ARGUMENT = "neuttsReferenceProfile"
        const val PERFORMANCE_TEXT =
            "She closed the book and listened. Somewhere beyond the old windows, a train crossed " +
                "the valley, its whistle fading into the early morning air."
    }

    private fun elapsedMs(started: Long): Long = (System.nanoTime() - started) / 1_000_000L
}
