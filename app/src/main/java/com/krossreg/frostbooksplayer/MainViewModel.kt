package com.krossreg.frostbooksplayer

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import com.krossreg.frostbooksplayer.core.State
import com.krossreg.frostbooksplayer.ui.toAudioBook
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class StartupState(
    val restoredBook: AudioBook? = null,
    val lastEbookActivity: Long = 0L,
    val libraryLoaded: Boolean = false,
    val bookCount: Int = 0,
    val isScanning: Boolean = false,
    val error: String? = null,
)

@HiltViewModel
class MainViewModel @Inject constructor(
    private val application: Application,
    private val repository: AudioRepository,
    private val database: AudioDatabase,
    private val audioBookPlayer: AudioBookPlayer,
) : AndroidViewModel(application) {

    private val _startupState = MutableLiveData(StartupState())
    val startupState: LiveData<StartupState> = _startupState

    private val _miniPlayerBook = MutableLiveData<AudioBook?>()
    val miniPlayerBook: LiveData<AudioBook?> = _miniPlayerBook

    private val _miniPlayerState = MutableLiveData(State.READY_TO_PLAY)
    val miniPlayerState: LiveData<State> = _miniPlayerState

    private var startupComplete = false

    // ── Sequenced startup ─────────────────────────────────────────────────

    /** Single coroutine ensures serial execution — no racing launch blocks. */
    fun performStartup(baseUri: String?) {
        if (startupComplete) return
        viewModelScope.launch {
            try {
                // 1. Remove duplicates
                _startupState.value = _startupState.value!!.copy(isScanning = true)
                removeDuplicateBooks()

                // 2. Restore last book
                val sharedPref = application.getSharedPreferences(
                    application.getString(R.string.preferences_open_books),
                    android.content.Context.MODE_PRIVATE
                )
                val lastBookId = sharedPref.getLong("last_book_id", -1L)

                val allBooks = withContext(Dispatchers.IO) { repository.getAllAudioBooksSync() }
                val bookAndFiles = if (lastBookId != -1L) {
                    withContext(Dispatchers.IO) { database.getAudioBookDao().getAudioBookSync(lastBookId) }
                } else {
                    allBooks.filter { !it.book.isFinished && it.book.lastActivity > 0 }
                        .maxByOrNull { it.book.lastActivity }
                }

                val mostRecentEbook = withContext(Dispatchers.IO) {
                    database.getEbookDao().getMostRecentlyActiveEbook()
                }

                if (bookAndFiles != null) {
                    val book = bookAndFiles.toAudioBook()
                    val ebookLastActivity = mostRecentEbook?.lastActivity ?: 0L
                    val audiobookLastActivity = bookAndFiles.book.lastActivity

                    if (audiobookLastActivity >= ebookLastActivity) {
                        audioBookPlayer.activeBook = book
                        val lastFileIndex = book.currentIndex
                        if (lastFileIndex in book.audioFileList.indices) {
                            audioBookPlayer.resumeRestored(
                                book.audioFileList[lastFileIndex],
                                book.audioFileList[lastFileIndex].elapsedSeconds
                            )
                        }
                        _miniPlayerBook.postValue(book)
                        _miniPlayerState.postValue(State.PAUSED)
                    }

                    _startupState.value = _startupState.value!!.copy(
                        restoredBook = book,
                        lastEbookActivity = ebookLastActivity
                    )
                }

                // 3. Load library
                if (allBooks.isEmpty() && !baseUri.isNullOrEmpty()) {
                    val uri = Uri.parse(baseUri)
                    withContext(Dispatchers.IO) {
                        LibraryBuilderSAF(uri, application, repository).scan()
                    }
                }

                val finalCount = withContext(Dispatchers.IO) { repository.getAllAudioBooksSync().size }
                _startupState.value = _startupState.value!!.copy(
                    libraryLoaded = true,
                    bookCount = finalCount,
                    isScanning = false
                )

                startupComplete = true
            } catch (e: Exception) {
                _startupState.value = _startupState.value!!.copy(
                    error = e.message,
                    isScanning = false
                )
            }
        }
    }

    fun updateMiniPlayer(book: AudioBook?, state: State) {
        _miniPlayerBook.postValue(book)
        _miniPlayerState.postValue(state)
    }

    private suspend fun removeDuplicateBooks() {
        val allBooks = withContext(Dispatchers.IO) { repository.getAllAudioBooksSync() }
        val seenSources = mutableSetOf<String>()
        val duplicates = mutableListOf<AudioBookAndFiles>()

        for (bookAndFiles in allBooks) {
            if (!seenSources.add(bookAndFiles.book.source)) {
                duplicates.add(bookAndFiles)
            }
        }

        if (duplicates.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                for (duplicate in duplicates) {
                    repository.deleteAudioBook(duplicate.book)
                    val files = repository.getAudioFilesFor(duplicate.book.audioBookId.toString())
                    for (file in files) repository.deleteAudioFile(file.path)
                }
            }
        }
    }
}
