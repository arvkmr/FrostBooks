package com.krossreg.frostbooksplayer.ui.viewmodels

import android.content.Context
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfPlaybackCoordinator
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import java.util.LinkedList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BookTracksViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun downloadedAudiobookshelfBookStillFetchesServerProgressBeforePlayback() = runTest(dispatcher) {
        val player = mockk<AudioBookPlayer>(relaxed = true)
        val coordinator = mockk<AudiobookshelfPlaybackCoordinator>(relaxed = true)
        coEvery { coordinator.play(any(), any(), any()) } returns true
        val viewModel = BookTracksViewModel(
            mockk<AudioRepository>(relaxed = true),
            player,
            coordinator,
            mockk<Context>(relaxed = true),
        )
        val book = AudioBook(
            audioBookId = 42L,
            name = "Downloaded book",
            origin = MediaOrigin.AUDIOBOOKSHELF,
            remoteProfileId = "profile",
            remoteItemId = "item",
            availability = MediaAvailability.ON_DEVICE,
            audioFileList = LinkedList(
                listOf(
                    AudioFile(
                        id = 1L,
                        index = 0,
                        path = "content://downloads/book.mp3",
                        name = "Chapter 1",
                        durationinSecs = 100f,
                        elapsedSeconds = 17f,
                        audioBookId = 42L,
                        size = 1L,
                    ),
                ),
            ),
        )
        var started = false

        viewModel.playBook(book) { started = true }
        runCurrent()

        coVerify(exactly = 1) { coordinator.play(book, null, false) }
        verify(exactly = 0) { player.play(any<AudioBook>()) }
        assertTrue(started)
    }
}
