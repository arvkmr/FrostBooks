package com.krossreg.frostbooksplayer.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import kotlinx.coroutines.launch
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.util.Locale

class BookShelfViewModel(private val repository: AudioRepository) : ViewModel() {

    val rootLevelBooks: LiveData<List<AudioBookAndFiles>> = repository.rootLevelBooks
    val rootCollections: LiveData<List<CollectionEntity>> = repository.rootCollections
    
    private val _currentViewMode = MutableLiveData<ViewMode>(ViewMode.ROOT)
    val currentViewMode: LiveData<ViewMode> = _currentViewMode
    
    private val _breadcrumbTrail = MutableLiveData<List<CollectionEntity>>(emptyList())
    val breadcrumbTrail: LiveData<List<CollectionEntity>> = _breadcrumbTrail
    
    private val _filteredItems = MutableLiveData<List<HomeItem>>()
    val filteredItems: LiveData<List<HomeItem>> = _filteredItems
    
    private val _filteredCollections = MutableLiveData<List<CollectionEntity>>()
    val filteredCollections: LiveData<List<CollectionEntity>> = _filteredCollections

    private var currentSearchQuery: String = ""
    private var currentSortOrder: SortOrder = SortOrder.DATE_ADDED

    enum class SortOrder {
        NAME, DATE_ADDED
    }

    fun refreshData() {
        viewModelScope.launch {
            val viewMode = _currentViewMode.value
            if (viewMode is ViewMode.COLLECTION) {
                val currentTrail = _breadcrumbTrail.value
                if (!currentTrail.isNullOrEmpty()) {
                    val currentCollection = currentTrail.last()
                    val books = repository.getBooksInCollection(currentCollection.id)
                    _filteredItems.value = applyFilterAndSort(getAudioBooksAsDomainModels(books).map { HomeItem.AudioBookItem(it) })
                    
                    // Trigger sub-collections filtering if search is active
                    if (currentSearchQuery.isNotBlank()) {
                        subCollectionsLiveData?.value?.let { collections ->
                            _filteredCollections.value = applyCollectionFilter(collections)
                        }
                    }
                }
            } else {
                // In ROOT mode
                rootLevelBooks.value?.let {
                    _filteredItems.value = applyFilterAndSort(getAudioBooksAsDomainModels(it).map { HomeItem.AudioBookItem(it) })
                }
                rootCollections.value?.let {
                    _filteredCollections.value = applyCollectionFilter(it)
                }
            }
        }
    }

    fun setSearchQuery(query: String) {
        currentSearchQuery = query
        refreshData()
    }

    fun setSortOrder(order: SortOrder) {
        currentSortOrder = order
        refreshData()
    }

    private fun applyFilterAndSort(items: List<HomeItem>): List<HomeItem> {
        var result = items
        if (currentSearchQuery.isNotBlank()) {
            val query = currentSearchQuery.lowercase(Locale.getDefault())
            result = result.filter { 
                it.name.lowercase(Locale.getDefault()).contains(query) || 
                it.author.lowercase(Locale.getDefault()).contains(query) 
            }
        }

        result = when (currentSortOrder) {
            SortOrder.NAME -> result.sortedBy { it.name.lowercase(Locale.getDefault()) }
            SortOrder.DATE_ADDED -> result.sortedByDescending { it.addedOn }
        }

        return result
    }

    private fun applyCollectionFilter(collections: List<CollectionEntity>): List<CollectionEntity> {
        if (currentSearchQuery.isBlank()) return collections
        val query = currentSearchQuery.lowercase(Locale.getDefault())
        return collections.filter { it.name.lowercase(Locale.getDefault()).contains(query) }
    }

    fun deleteItem(item: HomeItem) {
        viewModelScope.launch {
            when (item) {
                is HomeItem.AudioBookItem -> repository.excludeAudioBook(item.book.audioBookId)
                is HomeItem.EbookItem -> repository.updateEbook(item.ebook.copy(isExcluded = true))
            }
            refreshData()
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
            _filteredItems.value = applyFilterAndSort(getAudioBooksAsDomainModels(books).map { HomeItem.AudioBookItem(it) })
            
            // Update collection if needed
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
                _filteredCollections.value = applyCollectionFilter(collections)
            }
            subCollectionsLiveData?.observeForever(subCollectionsObserver!!)
        }
    }

    fun navigateToCollectionById(collectionId: Long) {
        viewModelScope.launch {
            val collection = repository.getCollectionById(collectionId)
            if (collection != null) {
                navigateToCollection(collection)
            }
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
                _filteredItems.value = applyFilterAndSort(getAudioBooksAsDomainModels(books).map { HomeItem.AudioBookItem(it) })
                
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
        _filteredItems.value = emptyList()
        _filteredCollections.value = emptyList()
        refreshData()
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
fun com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles.toAudioBook(): com.krossreg.frostbooksplayer.core.AudioBook {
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
    
    val sortedFiles = bookFiles.sortedBy { it.index ?: 0 }
    sortedFiles.forEach { fileEntity ->
        val audioFile = com.krossreg.frostbooksplayer.core.AudioFile(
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
