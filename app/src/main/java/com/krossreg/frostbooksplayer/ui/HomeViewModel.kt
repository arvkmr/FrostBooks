package com.krossreg.frostbooksplayer.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asLiveData
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.asFlow
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.AuthorGrouping
import com.krossreg.frostbooksplayer.core.CollectionCovers
import com.krossreg.frostbooksplayer.core.CoverRef
import com.krossreg.frostbooksplayer.core.NaturalOrder
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
                    is HomeItem.CollectionItem -> false
                }
            }.sortedByDescending { it.lastActivity },
            collections = collections,
            authors = buildAuthors(allItems),
            finished = allItems.filter { it.isFinished },
            mostRecent = allItems
                .filter { !it.isFinished && it.lastActivity > it.addedOn }
                .maxByOrNull { it.lastActivity }
        )
    }.flowOn(Dispatchers.Default)

    val homeSections: LiveData<HomeSections> = combinedFlow.asLiveData()

    val lastPlayed: LiveData<HomeItem?> = combinedFlow.map { it.mostRecent }.asLiveData()

    /**
     * collectionId -> up to 4 book covers, for rendering collection tiles as a grid.
     * Recomputed only when the set of books/covers/collections actually changes (not on
     * every playback progress tick), via a cheap structural signature. */
    val collectionCovers: LiveData<Map<Long, List<CoverRef>>> =
        combine(repository.booksFlow, repository.allCollections.asFlow()) { books, collections ->
            Triple(coverSignature(books, collections), books, collections)
        }
            .distinctUntilChanged { a, b -> a.first == b.first }
            .map { (_, books, collections) ->
                CollectionCovers.gather(
                    books.map { it.book.collectionId to CoverRef.of(it.book.image, it.book.imageURL) },
                    collections.map { it.id to it.parentCollectionId }
                )
            }
            .flowOn(Dispatchers.Default)
            .asLiveData()

    private fun coverSignature(
        books: List<AudioBookAndFiles>,
        collections: List<CollectionEntity>
    ): Int {
        var h = 1
        for (b in books) {
            h = 31 * h + (b.book.collectionId?.hashCode() ?: 0)
            h = 31 * h + b.book.image.size
            h = 31 * h + b.book.imageURL.hashCode()
        }
        for (c in collections) {
            h = 31 * h + c.id.hashCode()
            h = 31 * h + (c.parentCollectionId?.hashCode() ?: 0)
        }
        return h
    }

    /**
     * Last author clusters computed by [buildAuthors], keyed by the same display name
     * exposed on the author tiles. Cached so [selectAuthor] can expand to the cluster's
     * full book set (variant spellings included) without re-grouping. */
    @Volatile
    private var authorClusters: List<AuthorGrouping.Cluster<HomeItem>> = emptyList()

    /** Build the author tiles: merge similar author names, then attach up to 4 distinct
     *  book covers per author for the grid rendered by AudioRecyclerAdapter. */
    private fun buildAuthors(allItems: List<HomeItem>): List<CollectionEntity> {
        val clusters = AuthorGrouping.group(allItems.filter { it.author.isNotBlank() }) { it.author }
        authorClusters = clusters
        return clusters.map { cluster ->
            val covers = cluster.items
                .mapNotNull { item ->
                    (item as? HomeItem.AudioBookItem)?.book
                        ?.let { CoverRef.of(it.albumArt, it.albumArtURL) }
                }
                .distinctBy { it.key }
                .take(4)
            CollectionEntity(
                name = cluster.displayName,
                path = "author://${cluster.displayName}",
                bookCount = cluster.items.size,
                coverArt = (covers.firstOrNull() as? CoverRef.Bytes)?.data
            ).apply { gridCovers = covers }
        }.sortedWith(compareBy(NaturalOrder.comparator) { it.name })
    }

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
        val cluster = authorClusters.firstOrNull { it.displayName == authorName }
            ?: authorClusters.firstOrNull { it.items.any { item -> AuthorGrouping.areSimilar(item.author, authorName) } }
        expandedItems.value = (cluster?.items ?: emptyList()).sortedForCollection()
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
                is HomeItem.CollectionItem -> Int.MAX_VALUE
            }
        },
        { it.name.lowercase() }
    ))
