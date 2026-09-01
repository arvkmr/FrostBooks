package com.krossreg.frostbooksplayer.core

import android.content.Context
import androidx.annotation.OptIn
import androidx.test.core.app.ApplicationProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.SessionCommand
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioBookEntity
import com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import com.krossreg.frostbooksplayer.core.db.toLibraryBook
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AndroidAutoCatalogTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun page_returnsRequestedSlice() {
        assertEquals(listOf(3, 4, 5), AndroidAutoCatalog.page((0..8).toList(), 1, 3))
    }

    @Test
    fun page_handlesBoundsAndOverflow() {
        val items = listOf("a", "b")

        assertEquals(emptyList<String>(), AndroidAutoCatalog.page(items, 4, 10))
        assertEquals(emptyList<String>(), AndroidAutoCatalog.page(items, Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(emptyList<String>(), AndroidAutoCatalog.page(items, -1, 10))
        assertEquals(emptyList<String>(), AndroidAutoCatalog.page(items, 0, 0))
    }

    @Test
    fun bookIds_areStrictlyValidated() {
        assertTrue(AndroidAutoCatalog.isBookId("frostbooks:book:42"))
        assertFalse(AndroidAutoCatalog.isBookId("frostbooks:book:"))
        assertFalse(AndroidAutoCatalog.isBookId("book_42_chapter_0"))
        assertFalse(AndroidAutoCatalog.isBookId(AndroidAutoCatalog.LIBRARY_ID))
    }

    @OptIn(UnstableApi::class)
    @Test
    fun sessionCommands_allowAndroidAutoToBrowseTheLibrary() {
        val commands = androidAutoSessionCommands()

        assertTrue(commands.contains(SessionCommand.COMMAND_CODE_LIBRARY_GET_LIBRARY_ROOT))
        assertTrue(commands.contains(SessionCommand.COMMAND_CODE_LIBRARY_GET_CHILDREN))
        assertTrue(commands.contains(SessionCommand.COMMAND_CODE_LIBRARY_GET_ITEM))
        assertTrue(commands.contains(Media3PlayerService.CMD_PREV_CHAPTER))
        assertTrue(commands.contains(Media3PlayerService.CMD_NEXT_CHAPTER))
    }

    @Test
    fun recentlyAdded_replacesFavoritesAndSortsNewestFirst() = runTest {
        val dao = mockk<AudiobookDao>()
        coEvery { dao.getLibraryBooksSync() } returns listOf(
            audiobook(id = 1L, name = "Old", addedOn = 100L).toLibraryBook(),
            audiobook(id = 2L, name = "Newest", addedOn = 300L).toLibraryBook(),
            audiobook(id = 3L, name = "Middle", addedOn = 200L).toLibraryBook(),
        )
        val catalog = AndroidAutoCatalog(context, dao)

        val rootIds = catalog.children(AndroidAutoCatalog.ROOT_ID).map(MediaItem::mediaId)
        val recentItems = catalog.children(AndroidAutoCatalog.RECENTLY_ADDED_ID)
        val recentTitles = recentItems
            .map { it.mediaMetadata.title.toString() }
        val artworkVersions = recentItems
            .map { it.mediaMetadata.artworkUri?.getQueryParameter("v") }

        assertTrue(rootIds.contains(AndroidAutoCatalog.RECENTLY_ADDED_ID))
        assertFalse(rootIds.contains("frostbooks:favorites"))
        assertEquals(listOf("Newest", "Middle", "Old"), recentTitles)
        assertTrue(artworkVersions.all { !it.isNullOrBlank() })
    }

    private fun audiobook(id: Long, name: String, addedOn: Long) = AudioBookAndFiles(
        book = AudioBookEntity(
            name = name,
            author = "Author",
            narrator = "Narrator",
            year = "",
            source = "content://library/$id",
            genre = "",
            currentIndex = 0,
            image = byteArrayOf(),
            imageURL = "",
            audioBookId = id,
            isLiked = false,
            addedOn = addedOn,
            isFinished = false,
        ),
        bookFiles = listOf(
            AudioBookFileEntity(
                audioBookId = id,
                index = 0,
                path = "content://library/$id/chapter/0",
                name = "Chapter 1",
                durationInSecs = 60f,
                elapsedSeconds = 0f,
                size = 1L,
            ),
        ),
    )
}
