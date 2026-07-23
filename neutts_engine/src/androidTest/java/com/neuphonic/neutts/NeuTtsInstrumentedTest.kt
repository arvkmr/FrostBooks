package com.neuphonic.neutts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class NeuTtsInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun allFixedReferencesLoadAndMatchManifest() {
        val store = NeuTtsReferenceStore(context)
        NeuTtsSpeaker.entries.forEach { speaker ->
            NeuTtsReferenceProfile.entries.forEach { profile ->
                val reference = store.get(speaker, profile)
                assertTrue(reference.transcript.isNotBlank())
                assertTrue(reference.codes.isNotEmpty())
                assertTrue(reference.codes.all { it >= 0 })
            }
        }
    }

    @Test
    fun nativeLifecycleAndFixedSeedAreDeterministicWhenModelsAreInstalled() = runBlocking {
        val paths = NeuTtsAssets.paths(context)
        assumeTrue(paths.gguf.length() == NeuTtsAssets.GGUF.size)
        assumeTrue(paths.codec.length() == NeuTtsAssets.CODEC.size)
        val manager = NeuTtsManager.getInstance(context)

        repeat(5) {
            manager.load(paths)
            assertTrue(manager.state.value is NeuTtsState.Ready)
            manager.unload()
            assertEquals(NeuTtsState.Unloaded, manager.state.value)
        }

        manager.load(paths)
        val first = digestSynthesis(manager)
        val second = digestSynthesis(manager)
        assertArrayEquals(first, second)
        manager.unload()
    }

    private suspend fun digestSynthesis(manager: NeuTtsManager): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        var byteCount = 0L
        val result = manager.synthesize(
            NeuTtsRequest(text = "The morning light reached the valley.", seed = 42L),
        ) { pcm ->
            digest.update(pcm)
            byteCount += pcm.size
            true
        }
        assertTrue(result.acousticTokenCount > 0)
        assertTrue(result.firstAudioMs >= 0)
        assertTrue(result.audioDurationMs > 0)
        assertTrue(byteCount > 0)
        return digest.digest()
    }
}
