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

class BookTracksViewModel(application: Application) : AndroidViewModel(application) {

    /*
    private val database = AudioDatabase.getDatabase(application)
    private val repository = AudioRepository(
        database.getAudioBookDao(),
        database.getAudioFileDao(),
        database.getBookmarkDao(),
        database.getCollectionDao()
    )

    private val _bookTracks = MutableLiveData<AudioBook>()
    val bookTracks: LiveData<AudioBook> = _bookTracks

    private val _isLoading = MutableLiveData<Boolean>()
    val isLoading: LiveData<Boolean> = _isLoading

    fun loadBookTracks(bookId: Long) {
        _isLoading.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val bookAndFiles = repository.getAudioBookById(bookId)
            if (bookAndFiles != null) {
                val audioBook = AudioBook().apply {
                    this.audioBookId = bookId
                    this.name = bookAndFiles.book.name
                    this.author = bookAndFiles.book.author
                    this.narrator = bookAndFiles.book.narrator
                    this.year = bookAndFiles.book.year
                    this.source = bookAndFiles.book.source
                    this.genre = bookAndFiles.book.genre
                    this.albumArt = bookAndFiles.book.image
                    this.albumArtURL = bookAndFiles.book.imageURL
                    this.currentIndex = bookAndFiles.book.currentIndex
                    this.isLiked = bookAndFiles.book.isLiked
                    this.addedOn = bookAndFiles.book.addedOn
                    this.isFinished = bookAndFiles.book.isFinished
                    this.collectionId = bookAndFiles.book.collectionId
                    this.size = bookAndFiles.bookFiles.sumOf { it.size }

                    for (a_file in bookAndFiles.bookFiles) {
                        val audioFile = AudioFile(
                            id = a_file.id.toLong(),
                            index = a_file.index ?: 0,
                            path = a_file.path,
                            name = a_file.name,
                            durationinSecs = a_file.durationInSecs,
                            elapsedSeconds = a_file.elapsedSeconds,
                            audioBookId = a_file.audioBookId,
                            size = a_file.size
                        )
                        audioFileList.add(audioFile)
                    }
                }
                _bookTracks.postValue(audioBook)
            } else {
                _bookTracks.postValue(AudioBook())
            }
            _isLoading.postValue(false)
        }
    }

    fun getAudioFilesForBook(bookId: Long): LiveData<List<AudioBookFileEntity>> {
        return repository.audioFileDao.getAudioFiles(bookId.toString())
    }

    suspend fun getAudioBookById(bookId: Long): AudioBookAndFiles? {
        return repository.getAudioBookById(bookId)
    }
    */

}
