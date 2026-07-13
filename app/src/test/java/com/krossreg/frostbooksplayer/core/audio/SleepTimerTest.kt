package com.krossreg.frostbooksplayer.core.audio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SleepTimerTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `fade waits at zero volume before expiry`() = runTest {
        val fadeFactors = mutableListOf<Float>()
        var expired = false
        var factorAtExpiry = 1f
        val timer = SleepTimer(
            scope = this,
            onTimerExpired = {
                factorAtExpiry = fadeFactors.lastOrNull() ?: 1f
                expired = true
            },
            onFadeVolume = fadeFactors::add,
        )

        timer.setTimer(minutes = 1, fadeOut = true)
        // A one-minute timer reaches zero volume 500 ms before expiry, leaving
        // the audio thread time to process that final volume command.
        advanceTimeBy(59_500L)
        runCurrent()

        assertEquals(30, fadeFactors.size)
        assertEquals(0f, fadeFactors.last(), 0f)
        assertFalse(expired)

        advanceTimeBy(500L)
        runCurrent()
        assertTrue(expired)
        assertTrue(factorAtExpiry <= 0.1f)
    }

    @Test
    fun `end of chapter fade follows final thirty seconds and reaches zero before pause`() = runTest {
        val fadeFactors = mutableListOf<Float>()
        val timer = SleepTimer(
            scope = this,
            onTimerExpired = {},
            onFadeVolume = fadeFactors::add,
        )

        timer.setEndOfChapter(fadeOut = true)
        timer.onPlaybackProgress(elapsedSeconds = 60f, durationSeconds = 100f)
        assertTrue(fadeFactors.isEmpty())

        timer.onPlaybackProgress(elapsedSeconds = 85f, durationSeconds = 100f)
        timer.onPlaybackProgress(elapsedSeconds = 97f, durationSeconds = 100f)

        assertEquals(0.5f, fadeFactors[0], 0.001f)
        assertEquals(0.1f, fadeFactors[1], 0.001f)

        // Seeking backward out of the fade window restores full volume.
        timer.onPlaybackProgress(elapsedSeconds = 60f, durationSeconds = 100f)
        assertEquals(1f, fadeFactors[2], 0f)

        assertTrue(timer.consumeEndOfChapterFlag())
        assertEquals(0f, fadeFactors.last(), 0f)
    }

    @Test
    fun `plain end of chapter timer does not change volume`() = runTest {
        val fadeFactors = mutableListOf<Float>()
        val timer = SleepTimer(
            scope = this,
            onTimerExpired = {},
            onFadeVolume = fadeFactors::add,
        )

        timer.setEndOfChapter(fadeOut = false)
        timer.onPlaybackProgress(elapsedSeconds = 97f, durationSeconds = 100f)

        assertTrue(timer.consumeEndOfChapterFlag())
        assertTrue(fadeFactors.isEmpty())
    }
}
