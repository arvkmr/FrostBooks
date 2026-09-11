package com.krossreg.frostbooksplayer.ui

import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Home's "currently listening" card is chosen from every item, not just the ones the library
 * source filter admits.
 *
 * The reported bug: with the filter on "On device", a book being streamed from Audiobookshelf
 * (availability REMOTE_ONLY) was filtered out of the list this is computed from, so the card fell
 * back to the previously played *downloaded* book. It only showed while paused, because during
 * playback the card reads the live player instead and ignores the filter — so the two halves of
 * the same card disagreed.
 */
class MostRecentItemSelectionTest {

    private fun audiobook(
        id: Long,
        name: String,
        lastActivity: Long,
        addedOn: Long = 1_000L,
        availability: String = MediaAvailability.ON_DEVICE,
        isFinished: Boolean = false,
    ) = HomeItem.AudioBookItem(
        AudioBook(
            audioBookId = id,
            name = name,
            addedOn = addedOn,
            lastActivity = lastActivity,
            isFinished = isFinished,
            origin = MediaOrigin.AUDIOBOOKSHELF,
            availability = availability,
        )
    )

    private val streamed = audiobook(
        id = 1L, name = "1% Lifesteal", lastActivity = 5_000L,
        availability = MediaAvailability.REMOTE_ONLY,
    )
    private val downloaded = audiobook(
        id = 2L, name = "Hedge Wizard 2", lastActivity = 4_000L,
        availability = MediaAvailability.ON_DEVICE,
    )

    @Test
    fun aStreamedBookCanBeTheCurrentlyListeningItem() {
        val selected = selectMostRecentItem(listOf(downloaded, streamed))
        assertEquals("1% Lifesteal", selected?.name)
    }

    /**
     * The regression itself: passing only what the "On device" filter admits picks the wrong book.
     * Kept as an explicit demonstration so the unfiltered contract is not quietly undone.
     */
    @Test
    fun filteringToOnDeviceFirstIsWhatProducedTheWrongCard() {
        val onDeviceOnly = listOf(downloaded, streamed).filter(LibrarySourceFilter.OnDevice::matches)
        assertEquals("Hedge Wizard 2", selectMostRecentItem(onDeviceOnly)?.name)
    }

    @Test
    fun finishedBooksAreNeverTheCurrentItem() {
        val finished = audiobook(id = 3L, name = "Finished", lastActivity = 9_000L, isFinished = true)
        assertEquals("1% Lifesteal", selectMostRecentItem(listOf(finished, streamed, downloaded))?.name)
    }

    @Test
    fun anImportedButNeverOpenedBookIsNotTheCurrentItem() {
        // lastActivity never moved past addedOn, so the user has not actually opened it.
        val untouched = audiobook(id = 4L, name = "Just imported", lastActivity = 1_000L, addedOn = 1_000L)
        assertNull(selectMostRecentItem(listOf(untouched)))
    }

    @Test
    fun theHighestLastActivityWins() {
        val older = audiobook(id = 5L, name = "Older", lastActivity = 2_000L)
        assertEquals("1% Lifesteal", selectMostRecentItem(listOf(older, downloaded, streamed))?.name)
    }
}
