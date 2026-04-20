package com.krossreg.krossbooksmanagerplayer.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookAndFiles
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import com.krossreg.krossbooksmanagerplayer.core.db.CollectionEntity
import kotlinx.coroutines.launch
import androidx.lifecycle.ViewModelProvider
import java.io.File

class BookShelfViewModel(private val repository: AudioRepository) : ViewModel() {

    val rootLevelBooks: LiveData<List<AudioBookAndFiles>> = repository.rootLevelBooks
    val rootCollections: LiveData<List<CollectionEntity>> = repository.rootCollections
    
    private val _currentViewMode = MutableLiveData<ViewMode>(ViewMode.ROOT)
    val currentViewMode: LiveData<ViewMode> = _currentViewMode
    
    private val _breadcrumbTrail = MutableLiveData<List<CollectionEntity>>(emptyList())
    val breadcrumbTrail: LiveData<List<CollectionEntity>> = _breadcrumbTrail
    
    private val _filteredBooks = MutableLiveData<List<AudioBook>>()
    val filteredBooks: LiveData<List<AudioBook>> = _filteredBooks
    
    private val _filteredCollections = MutableLiveData<List<CollectionEntity>>()
    val filteredCollections: LiveData<List<CollectionEntity>> = _filteredCollections

    fun getAudioBooksAsDomainModels(audioBookAndFiles: List<AudioBookAndFiles>): List<AudioBook> {
        return audioBookAndFiles.map { it.toAudioBook() }
    }
    
    private var subCollectionsObserver: androidx.lifecycle.Observer<List<CollectionEntity>>? = null
    
    fun navigateToCollection(collection: CollectionEntity) {
        viewModelScope.launch {
            subCollectionsObserver = null
            
            _currentViewMode.value = ViewMode.COLLECTION
            _breadcrumbTrail.value = _breadcrumbTrail.value?.plus(collection) ?: listOf(collection)
            
            val books = repository.getBooksInCollection(collection.id)
            _filteredBooks.value = getAudioBooksAsDomainModels(books)
            
            // Check if collection needs a cover art update
            if (collection.coverArt == null || collection.coverArt.isEmpty()) {
                if (books.isNotEmpty()) {
                    val firstBook = books[0]
                    if (firstBook.book.image.isNotEmpty()) {
                        val updatedCollection = collection.copy(coverArt = firstBook.book.image, bookCount = books.size)
                        repository.updateCollection(updatedCollection)
                    } else if (firstBook.book.imageURL.isNotEmpty()) {
                        try {
                            val file = File(firstBook.book.imageURL)
                            if (file.exists()) {
                                val bytes = file.readBytes()
                                val updatedCollection = collection.copy(coverArt = bytes, bookCount = books.size)
                                repository.updateCollection(updatedCollection)
                            }
                        } catch (e: Exception) {}
                    }
                }
            } else if (collection.bookCount != books.size) {
                 val updatedCollection = collection.copy(bookCount = books.size)
                 repository.updateCollection(updatedCollection)
            }
            
            val subCollections = repository.getCollectionsInCollection(collection.id)
            subCollectionsObserver = androidx.lifecycle.Observer { collections ->
                _filteredCollections.value = collections
            }
            subCollections.observeForever(subCollectionsObserver!!)
        }
    }
    
    fun navigateBack() {
        viewModelScope.launch {
            val currentTrail = _breadcrumbTrail.value ?: return@launch
            if (currentTrail.isEmpty()) {
                navigateToRoot()
                return@launch
            }
            
            val newTrail = currentTrail.dropLast(1)
            _breadcrumbTrail.value = newTrail
            
            if (newTrail.isEmpty()) {
                navigateToRoot()
            } else {
                val parentCollection = newTrail.last()
                _currentViewMode.value = ViewMode.COLLECTION
                val books = repository.getBooksInCollection(parentCollection.id)
                _filteredBooks.value = getAudioBooksAsDomainModels(books)
                
                subCollectionsObserver = null
                val subCollections = repository.getCollectionsInCollection(parentCollection.id)
                subCollectionsObserver = androidx.lifecycle.Observer { collections ->
                    _filteredCollections.value = collections
                }
                subCollections.observeForever(subCollectionsObserver!!)
            }
        }
    }
    
    fun navigateToRoot() {
        subCollectionsObserver = null
        _currentViewMode.value = ViewMode.ROOT
        _breadcrumbTrail.value = emptyList()
        _filteredBooks.value = null
        _filteredCollections.value = null
    }
    
    override fun onCleared() {
        super.onCleared()
        subCollectionsObserver = null
    }
}

sealed class ViewMode {
    object ROOT : ViewMode()
    object COLLECTION : ViewMode()
}

// Extension function to convert entity to domain model
fun com.krossreg.krossbooksmanagerplayer.core.db.AudioBookAndFiles.toAudioBook(): com.krossreg.krossbooksmanagerplayer.core.AudioBook {
    val audioBook = AudioBook()
    audioBook.audioBookId = book.audioBookId
    audioBook.name = book.name
    audioBook.author = book.author
    audioBook.narrator = book.narrator
    audioBook.year = book.year
    audioBook.source = book.source
    audioBook.genre = book.genre
    audioBook.currentIndex = book.currentIndex
    audioBook.isLiked = book.isLiked
    audioBook.addedOn = book.addedOn
    audioBook.isFinished = book.isFinished
    audioBook.albumArt = book.image
    audioBook.albumArtURL = book.imageURL
    audioBook.collectionId = book.collectionId
    
    // Convert audio files
    bookFiles.forEach { fileEntity ->
        val audioFile = com.krossreg.krossbooksmanagerplayer.core.AudioFile(
            id = fileEntity.id.toLong(),
            index = fileEntity.index ?: 0,
            path = fileEntity.path,
            name = fileEntity.name,
            durationinSecs = fileEntity.durationInSecs,
            elapsedSeconds = fileEntity.elapsedSeconds,
            audioBookId = fileEntity.audioBookId,
            size = fileEntity.size
        )
        audioBook.audioFileList.add(audioFile)
    }
    
    return audioBook
}