package com.krossreg.frostbooksplayer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReadingProgressSyncTest {
    @Test
    fun `progress is coalesced to whole percentages`() {
        assertEquals(42, progressPercentForSync(0.429f))
        assertEquals(42, progressPercentForSync(0.421f))
    }

    @Test
    fun `zero and completion are left to start and read actions`() {
        assertNull(progressPercentForSync(0f))
        assertNull(progressPercentForSync(1f))
    }

    @Test
    fun `out of range values are safely bounded`() {
        assertNull(progressPercentForSync(-2f))
        assertNull(progressPercentForSync(4f))
    }

    @Test
    fun `started sync requires the full cumulative five minutes`() {
        assertEquals(false, qualifiesForStartedSync(5 * 60 * 1000L - 1))
        assertEquals(true, qualifiesForStartedSync(5 * 60 * 1000L))
    }
}
