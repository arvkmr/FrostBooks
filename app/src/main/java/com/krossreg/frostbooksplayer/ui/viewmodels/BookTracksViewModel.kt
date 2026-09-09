package com.krossreg.frostbooksplayer.ui.viewmodels

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.BookSequence
import com.krossreg.frostbooksplayer.core.objects.FileDeleter
import com.krossreg.frostbooksplayer.core.objects.NaturalOrder
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.LinkedList
import javax.inject.Inject
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfPlaybackCoordinator
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin

@HiltViewModel
class BookTracksViewModel @Inject constructor(
    private val repository: AudioRepository,
    private val audioBookPlayer: AudioBookPlayer,
    val audiobookshelfPlayback: AudiobookshelfPlaybackCoordinator,
    @param:ApplicationContext private val appContext: Context
) : ViewModel() {

    private val _bookTracks = MutableLiveData<AudioBook?>()
    val bookTracks: LiveData<AudioBook?> = _bookTracks

    private val _books = MutableLiveData<List<AudioBook>>()
    val books: LiveData<List<AudioBook>> = _books

    private val _isLoading = MutableLiveData<Boolean>()
    val isLoading: LiveData<Boolean> = _isLoading

    private val _playbackError = MutableLiveData<String?>()
    val playbackError: LiveData<String?> = _playbackError

    /** Clears the one-shot playback error so rotations and returns do not re-show it. */
    fun clearPlaybackError() {
        _playbackError.value = null
    }

    fun playBook(
        book: AudioBook,
        chapterIndex: Int? = null,
        allowMeteredOnce: Boolean = false,
        onStarted: () -> Unit,
    ) {
        viewModelScope.launch {
            _isLoading.value = true
            val remoteStream = book.origin == MediaOrigin.AUDIOBOOKSHELF &&
                (book.availability != MediaAvailability.ON_DEVICE || book.audioFileList.any { it.path.startsWith("abs://") })
            val result = runCatching {
                if (remoteStream) {
                    audiobookshelfPlayback.play(book, chapterIndex, allowMeteredOnce)
                } else {
                    if (chapterIndex == null) audioBookPlayer.play(book)
                    else {
                        audioBookPlayer.play(book)
                        audioBookPlayer.playTrack(chapterIndex)
                    }
                    true
                }
            }
            _isLoading.value = false
            if (result.getOrDefault(false)) onStarted()
            else _playbackError.value = result.exceptionOrNull()?.message ?: "Unable to start Audiobookshelf playback"
        }
    }

    fun loadBookTracks(bookId: Long) {
        _isLoading.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val bookAndFiles = repository.getAudioBookById(bookId)
            if (bookAndFiles != null) {
                val audioBook = transform(bookAndFiles)
                _bookTracks.postValue(audioBook)
            } else {
                _bookTracks.postValue(null)
            }
            _isLoading.postValue(false)
        }
    }

    fun loadBooksByAuthor(authorName: String) {
        _isLoading.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val allBooks = repository.getAllAudioBooksSync()
            val filtered = allBooks.filter { it.book.author == authorName }
            _books.postValue(filtered.map { transform(it) })
            _isLoading.postValue(false)
        }
    }

    fun loadBooksInCollection(collectionId: Long) {
        _isLoading.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val series = repository.getCollectionById(collectionId)?.name.orEmpty()
            val books = repository.getBooksInCollection(collectionId).map { transform(it) }
            val (numbered, rest) = BookSequence.splitByStatedSequence(books) { book ->
                BookSequence.explicitNumberOf(
                    title = book.name,
                    sourcePaths = book.audioFileList.map { file -> file.path },
                    series = series,
                )
            }
            _books.postValue(
                numbered + rest.sortedWith(compareBy(NaturalOrder.comparator) { it.name }),
            )
            _isLoading.postValue(false)
        }
    }

    fun toggleCompleted(book: AudioBook) {
        viewModelScope.launch {
            repository.updateBookFinishedStatus(book.audioBookId, !book.isFinished)
            reloadBook(book.audioBookId)
        }
    }

    fun clearProgress(book: AudioBook) {
        viewModelScope.launch {
            repository.clearAudiobookProgress(book.audioBookId)
            reloadBook(book.audioBookId)
        }
    }

    fun deleteBook(book: AudioBook, onComplete: () -> Unit) {
        viewModelScope.launch {
            repository.excludeAudioBook(book.audioBookId)
            _bookTracks.value = null
            onComplete()
        }
    }

    fun deleteBookWithFiles(book: AudioBook, fileUris: List<String>, onComplete: () -> Unit) {
        viewModelScope.launch {
            audioBookPlayer.ejectIfCurrent(book.audioBookId)
            withContext(Dispatchers.IO) {
                FileDeleter.deleteDocuments(appContext, fileUris.distinct())
            }
            repository.getAudioBookById(book.audioBookId)?.let { bookAndFiles ->
                repository.deleteAudioFile(bookAndFiles.book.audioBookId.toString())
                repository.deleteAudioBook(bookAndFiles.book)
            }
            _bookTracks.value = null
            onComplete()
        }
    }

    private suspend fun reloadBook(bookId: Long) {
        val bookAndFiles = repository.getAudioBookById(bookId)
        _bookTracks.value = bookAndFiles?.let(::transform)
    }

    private fun transform(entity: AudioBookAndFiles): AudioBook {
        return AudioBook().apply {
            this.audioBookId = entity.book.audioBookId
            this.name = entity.book.name
            this.author = entity.book.author
            this.narrator = entity.book.narrator
            this.year = entity.book.year
            this.source = entity.book.source
            this.genre = entity.book.genre
            this.albumArt = entity.book.image
            this.albumArtURL = entity.book.imageURL
            this.currentIndex = entity.book.currentIndex
            this.addedOn = entity.book.addedOn
            this.isFinished = entity.book.isFinished
            this.collectionId = entity.book.collectionId
            this.lastActivity = entity.book.lastActivity
            this.origin = entity.book.origin
            this.remoteProfileId = entity.book.remoteProfileId
            this.remoteItemId = entity.book.remoteItemId
            this.remoteLibraryId = entity.book.remoteLibraryId
            this.availability = entity.book.availability
            this.downloadState = entity.book.downloadState
            this.size = entity.bookFiles.sumOf { it.size }

            val list = LinkedList<AudioFile>()
            for (a_file in entity.bookFiles) {
                val audioFile = AudioFile(
                    id = a_file.id.toLong(),
                    index = a_file.index ?: 0,
                    path = a_file.path,
                    name = a_file.name,
                    durationinSecs = a_file.durationInSecs,
                    elapsedSeconds = a_file.elapsedSeconds,
                    audioBookId = a_file.audioBookId,
                    startTimeMs = a_file.startTimeMs,
                    size = a_file.size,
                    artist = entity.book.author,
                    album = entity.book.name,
                    cover = entity.book.image
                )
                list.add(audioFile)
            }
            this.audioFileList = list
        }
    }
}
