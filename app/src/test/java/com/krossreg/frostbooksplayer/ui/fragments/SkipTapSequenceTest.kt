package com.krossreg.frostbooksplayer.ui.fragments

import org.junit.Assert.assertEquals
import org.junit.Test

class SkipTapSequenceTest {

    @Test
    fun repeatedTapsDoubleTheConfiguredDuration() {
        val sequence = SkipTapSequence(repeatWindowMillis = 1_200L)

        val durations = listOf(0L, 200L, 400L, 600L, 800L)
            .map { sequence.next(configuredSeconds = 30, tapTimeMillis = it) }

        assertEquals(listOf(30L, 60L, 120L, 240L, 480L), durations)
        assertEquals(listOf("30", "1m", "2m", "4m", "8m"), durations.map(::formatSkipDuration))
    }

    @Test
    fun tapAfterRepeatWindowRestartsAtConfiguredDuration() {
        val sequence = SkipTapSequence(repeatWindowMillis = 1_200L)

        assertEquals(15L, sequence.next(configuredSeconds = 15, tapTimeMillis = 0L))
        assertEquals(30L, sequence.next(configuredSeconds = 15, tapTimeMillis = 500L))
        assertEquals(15L, sequence.next(configuredSeconds = 15, tapTimeMillis = 2_000L))
    }

    @Test
    fun resetRestartsAtConfiguredDuration() {
        val sequence = SkipTapSequence()

        sequence.next(configuredSeconds = 30, tapTimeMillis = 0L)
        sequence.next(configuredSeconds = 30, tapTimeMillis = 100L)
        sequence.reset()

        assertEquals(30L, sequence.next(configuredSeconds = 30, tapTimeMillis = 200L))
    }
}
