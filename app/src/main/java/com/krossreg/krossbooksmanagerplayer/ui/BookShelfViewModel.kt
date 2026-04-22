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

    fun refreshData() {
        viewModelScope.launch {
            val viewMode = _currentViewMode.value
            if (viewMode is ViewMode.COLLECTION) {
                val currentTrail = _breadcrumbTrail.value
                if (currentTrail != null && currentTrail.isNotEmpty()) {
                    val currentCollection = currentTrail.last()
                    val books = repository.getBooksInCollection(currentCollection.id)
                    _filteredBooks.value = getAudioBooksAsDomainModels(books)
                    
                    // The collections observer will automatically pick up changes to sub-collections
                    // because it's observing a LiveData from Room.
                }
            }
            // For ROOT mode, the LiveData in repository (rootLevelBooks and rootCollections)
            // are already being observed by the Fragment, and Room will auto-update them.
        }
    }

    fun getAudioBooksAsDomainModels(audioBookAndFiles: List<AudioBookAndFiles>): List<AudioBook> {
        return audioBookAndFiles.map { it.toAudioBook() }
    }
    
    private var subCollectionsLiveData: LiveData<List<CollectionEntity>>? = null
    private var subCollectionsObserver: androidx.lifecycle.Observer<List<CollectionEntity>>? = null
    
    fun navigateToCollection(collection: CollectionEntity) {
        viewModelScope.launch {
            // Remove old observer if exists
            subCollectionsLiveData?.let { liveData ->
                subCollectionsObserver?.let { observer ->
                    liveData.removeObserver(observer)
                }
            }
            
            _currentViewMode.value = ViewMode.COLLECTION
            val currentTrail = _breadcrumbTrail.value ?: emptyList()
            _breadcrumbTrail.value = currentTrail + collection
            
            val books = repository.getBooksInCollection(collection.id)
            _filteredBooks.value = getAudioBooksAsDomainModels(books)
            
            // Update collection if needed (cover art or count check)
            if (collection.coverArt == null || collection.coverArt.isEmpty()) {
                if (books.isNotEmpty()) {
                    val firstBook = books[0]
                    if (firstBook.book.image?.isNotEmpty() == true) {
                        val updatedCollection = collection.copy(coverArt = firstBook.book.image)
                        repository.updateCollection(updatedCollection)
                    } else if (firstBook.book.imageURL.isNotEmpty()) {
                        try {
                            val file = File(firstBook.book.imageURL)
                            if (file.exists()) {
                                val bytes = file.readBytes()
                                val updatedCollection = collection.copy(coverArt = bytes)
                                repository.updateCollection(updatedCollection)
                            }
                        } catch (e: Exception) {}
                    }
                }
            }
            
            subCollectionsLiveData = repository.getCollectionsInCollection(collection.id)
            subCollectionsObserver = androidx.lifecycle.Observer { collections ->
                _filteredCollections.value = collections
            }
            subCollectionsLiveData?.observeForever(subCollectionsObserver!!)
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
            
            // Remove old observer
            subCollectionsLiveData?.let { liveData ->
                subCollectionsObserver?.let { observer ->
                    liveData.removeObserver(observer)
                }
            }
            subCollectionsLiveData = null
            subCollectionsObserver = null
            
            if (newTrail.isEmpty()) {
                navigateToRoot()
            } else {
                val parentCollection = newTrail.last()
                _currentViewMode.value = ViewMode.COLLECTION
                val books = repository.getBooksInCollection(parentCollection.id)
                _filteredBooks.value = getAudioBooksAsDomainModels(books)
                
                subCollectionsLiveData = repository.getCollectionsInCollection(parentCollection.id)
                subCollectionsObserver = androidx.lifecycle.Observer { collections ->
                    _filteredCollections.value = collections
                }
                subCollectionsLiveData?.observeForever(subCollectionsObserver!!)
            }
        }
    }
    
    fun navigateToRoot() {
        // Remove old observer
        subCollectionsLiveData?.let { liveData ->
            subCollectionsObserver?.let { observer ->
                liveData.removeObserver(observer)
            }
        }
        subCollectionsLiveData = null
        subCollectionsObserver = null
        
        _currentViewMode.value = ViewMode.ROOT
        _breadcrumbTrail.value = emptyList()
        _filteredBooks.value = emptyList()
        _filteredCollections.value = emptyList()
    }
    
    override fun onCleared() {
        super.onCleared()
        subCollectionsLiveData?.let { liveData ->
            subCollectionsObserver?.let { observer ->
                liveData.removeObserver(observer)
            }
        }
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
    
    bookFiles.forEach { fileEntity ->
        val audioFile = com.krossreg.krossbooksmanagerplayer.core.AudioFile(
            id = fileEntity.id.toLong(),
            index = fileEntity.index ?: 0,
            path = fileEntity.path,
            name = fileEntity.name,
            durationinSecs = fileEntity.durationInSecs,
            elapsedSeconds = fileEntity.elapsedSeconds,
            audioBookId = fileEntity.audioBookId,
            startTimeMs = fileEntity.startTimeMs,
            size = fileEntity.size,
            artist = book.author,
            album = book.name,
            cover = book.image
        )
        audioBook.audioFileList.add(audioFile)
    }
    
    return audioBook
}