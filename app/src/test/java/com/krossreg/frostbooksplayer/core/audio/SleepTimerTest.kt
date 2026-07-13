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
}
