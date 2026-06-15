package com.krossreg.frostbooksplayer.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asLiveData
import androidx.lifecycle.viewModelScope
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.NaturalOrder
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

data class HomeSections(
    val recentlyAdded: List<HomeItem>,
    val started: List<HomeItem>,
    val collections: List<CollectionEntity>,
    val authors: List<CollectionEntity>,
    val finished: List<HomeItem>,
    /** Most-recently-engaged non-finished item (audiobook or ebook) — drives the
     *  Home "currently listening" card. "Engaged" = lastActivity moved past addedOn,
     *  which is true once a book is played or an ebook is read, but false for items
     *  that were only scanned in (so it can't be gated on progress%, which stays 0
     *  while reading the first chapter of an ebook). */
    val mostRecent: HomeItem? = null
)

@HiltViewModel
class HomeViewModel @Inject constructor(private val repository: AudioRepository) : ViewModel() {

    // ── Home sections via Flow combine — no staleness flags, no MediatorLiveData ──

    private val combinedFlow = combine(
        repository.booksFlow,
        repository.getAllEbooks(),
        repository.rootCollectionsFlow
    ) { audioBookEntities, ebooks, collections ->
        val audioBooks = audioBookEntities.map { transform(it) }
        val allItems = buildList {
            addAll(audioBooks.map { HomeItem.AudioBookItem(it) })
            addAll(ebooks.map { HomeItem.EbookItem(it) })
        }.sortedByDescending { it.addedOn }

        val oneMonthAgo = System.currentTimeMillis() - 2592000000L

        HomeSections(
            recentlyAdded = allItems.filter { it.addedOn > oneMonthAgo }
                .sortedByDescending { it.addedOn },
            started = allItems.filter { item ->
                when (item) {
                    is HomeItem.AudioBookItem -> !item.book.isFinished &&
                        item.book.audioFileList.any { it.elapsedSeconds > 0 }
                    is HomeItem.EbookItem -> !item.ebook.isFinished &&
                        item.ebook.progressPercent > 0
                }
            }.sortedByDescending { it.lastActivity },
            collections = collections,
            authors = allItems.filter { it.author.isNotBlank() }
                .groupBy { it.author.trim().lowercase() }
                .map { (_, authorItems) ->
                    CollectionEntity(
                        name = authorItems.first().author.trim(),
                        path = "author://${authorItems.first().author.trim()}",
                        bookCount = authorItems.size,
                        coverArt = authorItems.firstNotNullOfOrNull { item ->
                            when (item) {
                                is HomeItem.AudioBookItem -> item.book.albumArt
                                    .takeIf { it?.isNotEmpty() == true }
                                else -> null
                            }
                        }
                    )
                }.sortedWith(compareBy(NaturalOrder.comparator) { it.name }),
            finished = allItems.filter { it.isFinished },
            mostRecent = allItems
                .filter { !it.isFinished && it.lastActivity > it.addedOn }
                .maxByOrNull { it.lastActivity }
        )
    }.flowOn(Dispatchers.Default)

    val homeSections: LiveData<HomeSections> = combinedFlow.asLiveData()

    val lastPlayed: LiveData<HomeItem?> = combinedFlow.map { it.mostRecent }.asLiveData()

    // ── Expanded collections / authors ─────────────────────────────────────

    val expandedCollectionId = MutableLiveData<Long?>(null)
    val expandedAuthorName = MutableLiveData<String?>(null)
    val expandedItems = MutableLiveData<List<HomeItem>>(emptyList())

    fun selectCollection(collectionId: Long) {
        if (expandedCollectionId.value == collectionId) {
            clearExpanded(); return
        }
        expandedCollectionId.value = collectionId
        expandedAuthorName.value = null
        expandedItems.value = emptyList()
        viewModelScope.launch {
            val subIds = repository.getAllSubCollectionIds(collectionId)
            val allBooks = mutableListOf<AudioBook>()
            val allEbooks = mutableListOf<EbookEntity>()
            val seenBookIds = mutableSetOf<Long>()
            val seenEbookIds = mutableSetOf<Int>()
            for (subId in subIds) {
                for (b in repository.getBooksInCollection(subId).map { transform(it) }) {
                    if (seenBookIds.add(b.audioBookId)) allBooks.add(b)
                }
                for (e in repository.getEbooksByCollectionSync(subId)) {
                    if (seenEbookIds.add(e.id)) allEbooks.add(e)
                }
            }
            expandedItems.postValue(
                (allBooks.map { HomeItem.AudioBookItem(it) } +
                 allEbooks.map { HomeItem.EbookItem(it) })
                    .sortedForCollection()
            )
        }
    }

    fun selectAuthor(authorName: String) {
        if (expandedAuthorName.value == authorName) {
            clearExpanded(); return
        }
        expandedCollectionId.value = null
        expandedAuthorName.value = authorName
        expandedItems.value = homeSections.value?.let { sections ->
            sections.recentlyAdded.filter {
                it.author.trim().equals(authorName, ignoreCase = true)
            }.sortedForCollection()
        } ?: emptyList()
    }

    fun clearExpanded() {
        expandedCollectionId.value = null
        expandedAuthorName.value = null
        expandedItems.value = emptyList()
    }

    // ── Helpers ────────────────────────────────────────────────────────────

    /** Retained for call-site compatibility; Flow combine auto-updates from Room. */
    fun refresh() {}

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
