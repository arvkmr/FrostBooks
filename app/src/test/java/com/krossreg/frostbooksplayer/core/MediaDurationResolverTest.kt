package com.krossreg.frostbooksplayer.core

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaDurationResolverTest {

    @Test
    fun `uses platform duration when it is valid`() {
        assertEquals(3_600_000_000L, resolveMediaDurationUs(3_600_000_000L, 7_200_000_000L))
    }

    @Test
    fun `falls back to Media3 duration when platform reports zero`() {
        assertEquals(7_200_000_000L, resolveMediaDurationUs(0L, 7_200_000_000L))
    }

    @Test
    fun `falls back to Media3 duration when platform reports an invalid value`() {
        assertEquals(7_200_000_000L, resolveMediaDurationUs(-1L, 7_200_000_000L))
    }

    @Test
    fun `returns zero when neither retriever has a usable duration`() {
        assertEquals(0L, resolveMediaDurationUs(0L, Long.MIN_VALUE + 1L))
    }
}
