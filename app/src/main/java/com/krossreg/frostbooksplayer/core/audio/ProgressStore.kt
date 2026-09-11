package com.krossreg.frostbooksplayer.core.audio

import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.db.AudioFileDao
import com.krossreg.frostbooksplayer.core.db.AudiobookDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

class ProgressStore(
    private val audioFileDao: AudioFileDao?,
    private val audiobookDao: AudiobookDao?,
    private val scope: CoroutineScope,
) {
    private var lastPersistTimeMs = 0L

    fun persistBookIndex(bookId: Long, index: Int) {
        audiobookDao?.let { dao ->
            scope.launch { dao.updateCurrentIndex(bookId, index) }
        }
    }

    fun persistProgress(file: AudioFile, elapsedTime: Float, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPersistTimeMs < 5000) return
        lastPersistTimeMs = now

        audioFileDao?.let { dao ->
            scope.launch {
                dao.updateProgress(file.audioBookId, file.path, file.startTimeMs, elapsedTime)
            }
        }
    }

    fun persistDuration(file: AudioFile, duration: Float) {
        audioFileDao?.let { dao ->
            scope.launch {
                dao.updateDuration(file.audioBookId, file.path, file.startTimeMs, duration)
            }
        }
    }

    // NOTE: lastActivity is deliberately NOT touched here. "Last opened" is the
    // single signal the widget, Home "currently listening" card, and mini-player
    // all read, and it must move only on a genuine open — AudioBookPlayer.play()/
    // setBook() for audiobooks, EbookReaderViewModel.loadEbook() for ebooks. Bumping
    // it on progress persistence let the *paused* audiobook restored at app startup
    // (which fires onPlayItemBeganPlayback → persistProgress) silently overtake a
    // more-recently-read ebook.

    fun markPreviousChaptersComplete(book: AudioBook, currentIndex: Int) {
        // In-memory update for UI consistency
        for (i in 0 until currentIndex) {
            book.audioFileList.getOrNull(i)?.let { file ->
                file.elapsedSeconds = file.durationinSecs
            }
        }

        audioFileDao?.let { dao ->
            scope.launch {
                val entities = dao.getAudioFilesSync(book.audioBookId.toString()).sortedBy { it.index ?: 0 }
                val updated = entities.filter {
                    val idx = it.index ?: 0
                    idx < currentIndex && it.elapsedSeconds < it.durationInSecs
                }.onEach { it.elapsedSeconds = it.durationInSecs }
                if (updated.isNotEmpty()) dao.updateAll(updated)
            }
        }
    }

    /**
     * Restart a previously-finished book: clear the finished flag and rewind all
     * progress to the start, in memory and in the DB. Called when the user starts
     * a finished book again so it stops being filtered out of "currently listening"
     * and doesn't resume parked at the end.
     */
    fun resetBookProgress(book: AudioBook) {
        // In-memory so the current playback session starts clean immediately.
        book.isFinished = false
        book.currentIndex = 0
        book.audioFileList.forEach { it.elapsedSeconds = 0f }

        audioFileDao?.let { dao ->
            scope.launch { dao.resetAllChapters(book.audioBookId) }
        }
        audiobookDao?.let { dao ->
            scope.launch {
                dao.setBookFinished(book.audioBookId, false)
                dao.updateCurrentIndex(book.audioBookId, 0)
            }
        }
    }

    fun updateFinishedStatus(bookId: Long, isFinished: Boolean) {
        audiobookDao?.let { dao ->
            // setBookFinished, not updateFinishedStatus: finishing a book also discards its
            // Listen & Read transcripts, and that has to happen on this path too -- reaching the
            // end of the audio is how most books get finished.
            scope.launch { dao.setBookFinished(bookId, isFinished) }
        }
    }
}
