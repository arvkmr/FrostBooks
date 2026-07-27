package com.krossreg.frostbooksplayer.core

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import org.junit.Assert.assertEquals
import org.junit.Test

class TtsMediaItemDataTest {
    @Test
    fun mediaItemData_exposesNarratedBookMetadata() {
        val item = MediaItem.Builder()
            .setMediaId("tts_ebook_42")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Pride and Prejudice")
                    .setArtist("Jane Austen")
                    .build()
            )
            .build()

        val data = item.toTtsMediaItemData()

        assertEquals("tts_ebook_42", data.mediaItem.mediaId)
        assertEquals("Pride and Prejudice", data.mediaMetadata?.title)
        assertEquals("Jane Austen", data.mediaMetadata?.artist)
    }
}
