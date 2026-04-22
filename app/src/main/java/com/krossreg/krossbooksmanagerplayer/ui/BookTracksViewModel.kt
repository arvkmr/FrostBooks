package com.krossreg.krossbooksmanagerplayer.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioFile
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookAndFiles
import com.krossreg.krossbooksmanagerplayer.core.db.AudioDatabase
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.LinkedList

class BookTracksViewModel(application: Application) : AndroidViewModel(application) {

    private val database = AudioDatabase.getDatabase(application)
    private val repository = AudioRepository(
        database.getAudioBookDao(),
        database.getAudioFileDao(),
        database.getBookmarkDao(),
        database.getCollectionDao()
    )

    private val _bookTracks = MutableLiveData<AudioBook?>()
    val bookTracks: LiveData<AudioBook?> = _bookTracks

    private val _books = MutableLiveData<List<AudioBook>>()
    val books: LiveData<List<AudioBook>> = _books

    private val _isLoading = MutableLiveData<Boolean>()
    val isLoading: LiveData<Boolean> = _isLoading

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
            val books = repository.getBooksInCollection(collectionId)
            _books.postValue(books.map { transform(it) })
            _isLoading.postValue(false)
        }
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
            this.isLiked = entity.book.isLiked
            this.addedOn = entity.book.addedOn
            this.isFinished = entity.book.isFinished
            this.collectionId = entity.book.collectionId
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
