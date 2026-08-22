package com.krossreg.frostbooksplayer.core.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackManifestTest {
    private val manifest = PlaybackManifest(
        assets = listOf(
            PlaybackAsset("track-1", "content://track/1", 0.0, 60.0),
            PlaybackAsset("track-2", "content://track/2", 60.0, 80.0),
        ),
        chapters = listOf(
            PlaybackChapter(0, "One", 0.0, 45.0, "abs://p/i/chapter/0"),
            PlaybackChapter(1, "Crossing", 45.0, 90.0, "abs://p/i/chapter/1"),
            PlaybackChapter(2, "Three", 90.0, 140.0, "abs://p/i/chapter/2"),
        ),
        durationSeconds = 140.0,
    )

    @Test
    fun globalPositionMapsToPhysicalTrackOffset() {
        assertEquals(0 to 59.5, manifest.globalToAsset(59.5))
        assertEquals(1 to 0.0, manifest.globalToAsset(60.0))
        assertEquals(1 to 80.0, manifest.globalToAsset(999.0))
    }

    @Test
    fun logicalChapterMayCrossPhysicalTrackBoundary() {
        assertEquals(1 to 14.0, manifest.globalToChapter(59.0))
        assertEquals(1 to 16.0, manifest.globalToChapter(61.0))
        assertEquals(2 to 0.0, manifest.globalToChapter(90.0))
    }
}
