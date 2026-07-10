package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.goodreads.GoodreadsSyncCoordinator
import com.krossreg.frostbooksplayer.storygraph.StoryGraphSyncCoordinator
import java.time.LocalDate

/** Single fan-out point for local reading activity. Provider queues remain independent. */
class ReadingActivitySyncCoordinator(
    private val storyGraph: StoryGraphSyncCoordinator,
    private val goodreads: GoodreadsSyncCoordinator
) {
    fun recordStarted(book: AudioBook) { storyGraph.recordStarted(book); goodreads.recordStarted(book) }
    fun recordFinished(book: AudioBook, finishedOn: LocalDate = LocalDate.now()) {
        storyGraph.recordFinished(book, finishedOn); goodreads.recordFinished(book, finishedOn)
    }
    fun recordStarted(book: EbookEntity) { storyGraph.recordStarted(book); goodreads.recordStarted(book) }
    fun recordFinished(book: EbookEntity, finishedOn: LocalDate = LocalDate.now()) {
        storyGraph.recordFinished(book, finishedOn); goodreads.recordFinished(book, finishedOn)
    }
}
