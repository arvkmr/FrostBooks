package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.objects.AutoRewind
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoRewindTest {

    @Test
    fun `pauses shorter than ten seconds rewind two seconds`() {
        assertEquals(2f, AutoRewind.secondsForPause(0L), 0f)
        assertEquals(2f, AutoRewind.secondsForPause(9_999L), 0f)
    }

    @Test
    fun `rewind grows proportionally with pause duration`() {
        assertEquals(2f, AutoRewind.secondsForPause(10_000L), 0f)
        assertEquals(6f, AutoRewind.secondsForPause(30_000L), 0f)
        assertEquals(10f, AutoRewind.secondsForPause(50_000L), 0f)
    }

    @Test
    fun `rewind is capped at fifteen seconds`() {
        assertEquals(15f, AutoRewind.secondsForPause(75_000L), 0f)
        assertEquals(15f, AutoRewind.secondsForPause(10 * 60_000L), 0f)
    }
}
