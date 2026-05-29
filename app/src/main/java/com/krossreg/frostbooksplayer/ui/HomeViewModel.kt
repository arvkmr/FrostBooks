package com.krossreg.frostbooksplayer.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asLiveData
import androidx.lifecycle.map
import androidx.lifecycle.switchMap
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import androidx.lifecycle.MediatorLiveData
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

data class HomeSections(
    val recentlyAdded: List<HomeItem>,
    val started: List<HomeItem>,
    val collections: List<CollectionEntity>,
    val authors: List<CollectionEntity>,
    val finished: List<HomeItem>
)

@HiltViewModel
class HomeViewModel @Inject constructor(private val repository: AudioRepository) : ViewModel() {

    private val refreshTrigger = MutableLiveData(Unit)

    // Staleness flags prevent the combined LiveData from emitting a mix of old and new
    // data when the two independent DB chains (audio vs collections) resolve at different times.
    private var audioDataStale = false
    private var collectionsStale = false

    val allAudioBooks: LiveData<List<AudioBook>> = refreshTrigger.switchMap {
        repository.books.map { list ->
            list.map { transform(it) }
        }
    }

    val allEbooks: LiveData<List<EbookEntity>> = refreshTrigger.switchMap {
        repository.getAllEbooks().asLiveData()
    }

    val allItems: LiveData<List<HomeItem>> = MediatorLiveData<List<HomeItem>>().apply {
        fun update() {
            val audioBooks = allAudioBooks.value ?: return
            val ebooks = allEbooks.value ?: return
            value = combine(audioBooks, ebooks).sortedByDescending { it.addedOn }
        }
        addSource(allAudioBooks) { update() }
        addSource(allEbooks) { update() }
    }

    private fun combine(audioBooks: List<AudioBook>, ebooks: List<EbookEntity>): List<HomeItem> {
        val items = mutableListOf<HomeItem>()
        items.addAll(audioBooks.map { HomeItem.AudioBookItem(it) })
        items.addAll(ebooks.map { HomeItem.EbookItem(it) })
        return items
    }

    fun refresh() {
        audioDataStale = true
        collectionsStale = true
        refreshTrigger.value = Unit
    }

    val started: LiveData<List<HomeItem>> = allItems.map { list ->
        list.filter { item ->
            when (item) {
                is HomeItem.AudioBookItem -> {
                    val hasProgress = item.book.audioFileList.any { it.elapsedSeconds > 0 }
                    hasProgress && !item.book.isFinished
                }
                is HomeItem.EbookItem -> {
                    item.ebook.progressPercent > 0 && !item.ebook.isFinished
                }
            }
        }.sortedByDescending { it.lastActivity }
    }

    val finished: LiveData<List<HomeItem>> = allItems.map { list ->
        list.filter { it.isFinished }
    }

    val recentlyAdded: LiveData<List<HomeItem>> = allItems.map { list ->
        // Last 30 days
        val oneMonthAgo = System.currentTimeMillis() - 2592000000L
        list.filter { it.addedOn > oneMonthAgo }.sortedByDescending { it.addedOn }
    }

    val collections: LiveData<List<CollectionEntity>> = refreshTrigger.switchMap {
        repository.rootCollections
    }

    val authors: LiveData<List<CollectionEntity>> = allItems.map { items ->
        items.filter { it.author.isNotBlank() }
            .groupBy { it.author.trim().lowercase() }
            .map { (_, authorItems) ->
                val authorName = authorItems.first().author.trim()
                CollectionEntity(
                    name = authorName,
                    path = "author://$authorName",
                    bookCount = authorItems.size,
                    coverArt = authorItems.firstNotNullOfOrNull { item ->
                        when (item) {
                            is HomeItem.AudioBookItem -> item.book.albumArt.takeIf { it?.isNotEmpty() == true }
                            else -> null
                        }
                    }
                )
            }.sortedBy { it.name }
    }

    val homeSections: LiveData<HomeSections> = MediatorLiveData<HomeSections>().apply {
        fun update() {
            if (audioDataStale || collectionsStale) return
            val recent = recentlyAdded.value ?: return
            val start = started.value ?: return
            val colls = collections.value ?: return
            val auths = authors.value ?: return
            val fin = finished.value ?: return
            value = HomeSections(recent, start, colls, auths, fin)
        }
        // recentlyAdded is the first audio-chain LiveData to fire; clearing the stale flag
        // here covers started/authors/finished which all fire in the same dispatch cycle.
        addSource(recentlyAdded) { audioDataStale = false; update() }
        addSource(started) { update() }
        addSource(authors) { update() }
        addSource(finished) { update() }
        addSource(collections) { collectionsStale = false; update() }
    }

    val lastPlayed: LiveData<HomeItem?> = allItems.map { list ->
        list.filter { !it.isFinished && it.lastActivity > 0 }
            .maxByOrNull { it.lastActivity }
    }

    val expandedCollectionId = MutableLiveData<Long?>(null)
    val expandedAuthorName = MutableLiveData<String?>(null)
    val expandedItems = MutableLiveData<List<HomeItem>>(emptyList())

    fun selectCollection(collectionId: Long) {
        if (expandedCollectionId.value == collectionId) {
            clearExpanded()
            return
        }
        expandedCollectionId.value = collectionId
        expandedAuthorName.value = null
        expandedItems.value = emptyList()
        viewModelScope.launch {
            val subCollectionIds = repository.getAllSubCollectionIds(collectionId)
            val allBooks = mutableListOf<AudioBook>()
            val allEbooks = mutableListOf<EbookEntity>()
            val seenBookIds = mutableSetOf<Long>()
            val seenEbookIds = mutableSetOf<Int>()
            for (subId in subCollectionIds) {
                val books = repository.getBooksInCollection(subId).map { transform(it) }
                for (b in books) {
                    if (seenBookIds.add(b.audioBookId)) {
                        allBooks.add(b)
                    }
                }
                val ebooks = repository.getEbooksByCollectionSync(subId)
                for (e in ebooks) {
                    if (seenEbookIds.add(e.id)) {
                        allEbooks.add(e)
                    }
                }
            }
            expandedItems.postValue(combine(allBooks, allEbooks).sortedForCollection())
        }
    }

    fun selectAuthor(authorName: String) {
        if (expandedAuthorName.value == authorName) {
            clearExpanded()
            return
        }
        expandedCollectionId.value = null
        expandedAuthorName.value = authorName
        val items = allItems.value?.filter {
            it.author.trim().equals(authorName, ignoreCase = true)
        }?.sortedForCollection() ?: emptyList()
        expandedItems.value = items
    }

    fun clearExpanded() {
        expandedCollectionId.value = null
        expandedAuthorName.value = null
        expandedItems.value = emptyList()
    }

    private fun transform(entity: AudioBookAndFiles): AudioBook {
        val book = AudioBook()
        book.audioBookId = entity.book.audioBookId
        book.name = entity.book.name
        book.author = entity.book.author
        book.genre = entity.book.genre
        book.albumArt = entity.book.image
        book.albumArtURL = entity.book.imageURL
        book.narrator = entity.book.narrator
        book.year = entity.book.year
        book.source = entity.book.source
        book.currentIndex = entity.book.currentIndex
        book.collectionId = entity.book.collectionId
        book.isLiked = entity.book.isLiked
        book.addedOn = entity.book.addedOn
        book.isFinished = entity.book.isFinished
        book.lastActivity = entity.book.lastActivity
        
        var totalSize = 0L
        val sortedFiles = entity.bookFiles.sortedBy { it.index ?: 0 }
        for (fileEntity in sortedFiles) {
            val audioFile = AudioFile(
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
                cover = book.albumArt
            )
            book.audioFileList.add(audioFile)
            totalSize += fileEntity.size
        }
        book.size = totalSize
        return book
    }
}

private fun List<HomeItem>.sortedForCollection(): List<HomeItem> =
    sortedWith(compareBy(
        { item ->
            when (item) {
                is HomeItem.AudioBookItem -> item.book.year.trim().toIntOrNull() ?: Int.MAX_VALUE
                is HomeItem.EbookItem -> Int.MAX_VALUE
            }
        },
        { it.name.lowercase() }
    ))
