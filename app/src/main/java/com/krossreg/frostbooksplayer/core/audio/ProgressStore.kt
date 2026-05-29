package com.krossreg.frostbooksplayer.core.audio

import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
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
            scope.launch {
                dao.getAudioBookSync(bookId)?.book?.let {
                    it.currentIndex = index
                    dao.update(it)
                }
            }
        }
    }

    fun persistProgress(file: AudioFile, elapsedTime: Float, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPersistTimeMs < 5000) return
        lastPersistTimeMs = now

        audioFileDao?.let { dao ->
            scope.launch {
                dao.updateProgress(file.audioBookId, file.path, file.startTimeMs, elapsedTime)
                audiobookDao?.updateLastActivity(file.audioBookId, System.currentTimeMillis())
            }
        }
    }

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

    fun updateFinishedStatus(bookId: Long, isFinished: Boolean) {
        audiobookDao?.let { dao ->
            scope.launch { dao.updateFinishedStatus(bookId, isFinished) }
        }
    }
}
