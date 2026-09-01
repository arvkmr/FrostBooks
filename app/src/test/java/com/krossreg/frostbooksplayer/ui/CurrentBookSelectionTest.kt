package com.krossreg.frostbooksplayer.ui

import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CurrentBookSelectionTest {

    private val audiobook = AudioBook(audioBookId = 42L, name = "Playing audiobook")
    private val ebookItem = HomeItem.EbookItem(
        EbookEntity(
            name = "Recently opened ebook",
            author = "Author",
            path = "content://ebook",
            coverPath = "",
        )
    )

    @Test
    fun `playing audiobook overrides a more recent ebook`() {
        val selected = selectCurrentHomeItem(ebookItem, audiobook, State.PLAYING)

        assertEquals(HomeItem.AudioBookItem(audiobook), selected)
        assertTrue(shouldPreferActiveAudiobook(audiobook, State.PLAYING))
    }

    @Test
    fun `buffering audiobook continues to own current selection`() {
        val selected = selectCurrentHomeItem(ebookItem, audiobook, State.STALLED)

        assertEquals(HomeItem.AudioBookItem(audiobook), selected)
        assertTrue(shouldPreferActiveAudiobook(audiobook, State.STALLED))
    }

    @Test
    fun `paused audiobook falls back to recent ebook`() {
        val selected = selectCurrentHomeItem(ebookItem, audiobook, State.PAUSED)

        assertEquals(ebookItem, selected)
        assertFalse(shouldPreferActiveAudiobook(audiobook, State.PAUSED))
    }

    @Test
    fun `playback state without an active audiobook does not override ebook`() {
        val selected = selectCurrentHomeItem(ebookItem, null, State.PLAYING)

        assertEquals(ebookItem, selected)
        assertFalse(shouldPreferActiveAudiobook(null, State.PLAYING))
    }
}
