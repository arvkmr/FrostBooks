package com.krossreg.frostbooksplayer.ui.viewmodels

import android.content.Context
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.AuthorGrouping
import com.krossreg.frostbooksplayer.core.objects.BookSequence
import com.krossreg.frostbooksplayer.core.AuthorPortraitResolver
import com.krossreg.frostbooksplayer.core.objects.CollectionCovers
import com.krossreg.frostbooksplayer.core.CoverRef
import com.krossreg.frostbooksplayer.core.objects.HomeSectionsCache
import com.krossreg.frostbooksplayer.core.objects.NaturalOrder
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.objects.CachedHomeState
import com.krossreg.frostbooksplayer.core.objects.toCache
import com.krossreg.frostbooksplayer.core.objects.toHomeState
import com.krossreg.frostbooksplayer.ui.HomeItem
import com.krossreg.frostbooksplayer.ui.selectMostRecentItem
import com.krossreg.frostbooksplayer.ui.LibrarySourceFilter
import com.krossreg.frostbooksplayer.ui.audiobookshelfGroupingOrNull
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import androidx.lifecycle.asLiveData
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import com.krossreg.frostbooksplayer.R

data class HomeSections(
    val recentlyAdded: List<HomeItem>,
    val started: List<HomeItem>,
    val collections: List<CollectionEntity>,
    val authors: List<CollectionEntity>,
    val finished: List<HomeItem>,
    /** Most-recently-engaged non-finished item (audiobook or ebook) — used by the
     *  Home current-book card when no audiobook is actively playing. "Engaged" = lastActivity moved past addedOn,
     *  which is true once a book is played or an ebook is read, but false for items
     *  that were only scanned in (so it can't be gated on progress%, which stays 0
     *  while reading the first chapter of an ebook). */
    val mostRecent: HomeItem? = null
)

@OptIn(FlowPreview::class)
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val repository: AudioRepository,
    private val audiobookshelfDao: AudiobookshelfDao,
    @ApplicationContext private val context: Context
) : ViewModel() {

    private companion object {
        const val TAG = "HomeViewModel"
        const val AUTHOR_PORTRAIT_PREFETCH_LIMIT = 12
        const val AUTHOR_PORTRAIT_RETRY_DELAY_MS = 30 * 60 * 1000L
    }

    private val authorPortraitResolver = AuthorPortraitResolver(context)
    private val authorPortraits = ConcurrentHashMap<String, ByteArray>()
    private val authorPortraitsInFlight = ConcurrentHashMap.newKeySet<String>()
    private val authorPortraitFailures = ConcurrentHashMap<String, Long>()
    private val authorPortraitSemaphore = Semaphore(1)

    // ── Home sections via Flow combine — no staleness flags, no MediatorLiveData ──

    private val sourceFilterState = MutableStateFlow(
        LibrarySourceFilter.fromPreference(
            context.getSharedPreferences(context.getString(com.krossreg.frostbooksplayer.R.string.preferences_open_books), Context.MODE_PRIVATE)
                .getString(LibrarySourceFilter.PREFERENCE_KEY, LibrarySourceFilter.All.preferenceValue),
        ),
    )
    val sourceFilter = sourceFilterState.asStateFlow()
    val audiobookshelfLibraries = audiobookshelfDao.observeEnabledBookLibraries().asLiveData()
    val isAudiobookshelfConnected = audiobookshelfDao.observeActiveProfile()
        .map { profile -> profile != null }
        .asLiveData()

    private val combinedFlow = combine(
        repository.booksFlow,
        repository.getAllEbooks(),
        repository.rootCollectionsFlow,
        sourceFilterState,
    ) { audioBookEntities, ebooks, collections, sourceFilter ->
        val hash = homeStructuralHash(audioBookEntities, ebooks, collections)
        Triple(hash, sourceFilter.preferenceValue, Triple(audioBookEntities, ebooks, collections))
    // Debounce waits for a quiet period. A first-library scan writes continually,
    // which can defer every visible update until the scan is complete. Sampling
    // instead publishes the latest state at a small, bounded interval.
    }.sample(150)
        .distinctUntilChanged { old, new -> old.first == new.first && old.second == new.second }
        .map { (_, filterValue, data) ->
            val (audioBookEntities, ebooks, collections) = data
            val sourceFilter = LibrarySourceFilter.fromPreference(filterValue)
            val audioBooks = audioBookEntities.map { transform(it) }
            val everyItem = buildList {
                addAll(audioBooks.map { HomeItem.AudioBookItem(it) })
                addAll(ebooks.map { HomeItem.EbookItem(it) })
            }.sortedByDescending { it.addedOn }
            val allItems = everyItem.filter(sourceFilter::matches)

            val oneMonthAgo = System.currentTimeMillis() - 2592000000L

            HomeSections(
                recentlyAdded = allItems.filter { it.addedOn > oneMonthAgo }
                    .sortedByDescending { it.addedOn }
                    .take(20),
                started = allItems.filter { item ->
                    when (item) {
                        is HomeItem.AudioBookItem -> !item.book.isFinished &&
                            item.book.audioFileList.any { it.elapsedSeconds > 0 }
                        is HomeItem.EbookItem -> !item.ebook.isFinished &&
                            item.ebook.progressPercent > 0
                        is HomeItem.CollectionItem -> false
                    }
                }.sortedByDescending { it.lastActivity },
                collections = if (sourceFilter is LibrarySourceFilter.All || sourceFilter is LibrarySourceFilter.OnDevice) collections else emptyList(),
                authors = buildAuthors(allItems),
                finished = allItems.filter { it.isFinished },
                // Deliberately unfiltered. The source filter is a *library browsing* choice, but
                // this card answers "what are you listening to", which is state rather than a
                // listing. With the filter on "On device", a streamed Audiobookshelf book
                // (availability REMOTE_ONLY) was excluded here, so the card fell back to the
                // previously played downloaded book the moment playback paused -- while playing,
                // the card reads the live player and ignores the filter anyway, so the two halves
                // disagreed with each other.
                mostRecent = selectMostRecentItem(everyItem)
            )
        }.flowOn(Dispatchers.Default)

    /**
     * collectionId -> up to 4 book covers, for rendering collection tiles as a grid.
     * Recomputed only when the set of books/covers/collections actually changes (not on
     * every playback progress tick), via a cheap structural signature. */
    private val collectionCoversFlow =
        combine(
            repository.booksFlow,
            repository.getAllEbooks(),
            repository.allCollections.asFlow()
        ) { books, ebooks, collections ->
            Pair(coverSignature(books, ebooks, collections), Triple(books, ebooks, collections))
        }
            .sample(150)
            .distinctUntilChanged { a, b -> a.first == b.first }
            .map { (_, data) ->
                val (books, ebooks, collections) = data
                val audioCovers = books.map {
                    it.book.collectionId to CoverRef.of(it.book.image, it.book.imageURL)
                }
                val ebookCovers = ebooks.map {
                    it.collectionId to (it.coverPath.takeIf { p -> p.isNotEmpty() }
                        ?.let { CoverRef.Path(it) })
                }
                CollectionCovers.gather(
                    audioCovers + ebookCovers,
                    collections.map { it.id to it.parentCollectionId }
                )
            }
            .flowOn(Dispatchers.Default)

    private val _homeSections = MutableLiveData<HomeSections>()
    val homeSections: LiveData<HomeSections> = _homeSections

    private val _collectionCovers = MutableLiveData<Map<Long, List<CoverRef>>>()
    val collectionCovers: LiveData<Map<Long, List<CoverRef>>> = _collectionCovers

    private val _lastPlayed = MutableLiveData<HomeItem?>()
    val lastPlayed: LiveData<HomeItem?> = _lastPlayed

    // ── Cache file for instant cold-start display ─────────────────────────

    private val cacheFile = File(context.cacheDir, "home_sections_cache.json")
    private val gson = Gson()

    /** Latest collection covers computed by the Flow — stored so cache writes
     * can include them alongside [HomeSections]. */
    @Volatile
    private var currentCollectionCovers: Map<Long, List<CoverRef>> = emptyMap()

    /** Set once the live Flow has emitted, so the disk cache can no longer overwrite it. */
    private var liveSectionsArrived = false

    init {
        // 1. Read cache on IO and show it immediately for an instant cold start -- but only if
        //    the live Flow has not already answered. postValue() hands the value to the main
        //    thread to apply later, so a slow cache read could otherwise land *after* the first
        //    real emission and replace correct data with a stale snapshot.
        viewModelScope.launch(Dispatchers.IO) {
            val cached = loadFromCache() ?: return@launch
            withContext(Dispatchers.Main) {
                if (liveSectionsArrived) return@withContext
                _homeSections.value = cached.sections
                _collectionCovers.value = cached.collectionCovers
                _lastPlayed.value = cached.sections.mostRecent
            }
        }

        // 2. Collect the real Flow for live updates; also persist to cache.
        viewModelScope.launch {
            combinedFlow.collect { sections ->
                liveSectionsArrived = true
                _homeSections.value = sections
                _lastPlayed.value = sections.mostRecent
                sections.authors.take(AUTHOR_PORTRAIT_PREFETCH_LIMIT)
                    .forEach { requestAuthorPortrait(it.name) }
                launch(Dispatchers.IO) {
                    saveToCache(sections, currentCollectionCovers)
                }
            }
        }

        // 3. Collect collection covers separately (its own Flow pipeline).
        viewModelScope.launch {
            collectionCoversFlow.collect { covers ->
                currentCollectionCovers = covers
                _collectionCovers.value = covers
            }
        }
    }

    private fun loadFromCache(): CachedHomeState? {
        if (!cacheFile.exists()) return null
        return try {
            val cached = gson.fromJson(cacheFile.readText(), HomeSectionsCache::class.java)
            cached.toHomeState()
        } catch (_: Exception) {
            cacheFile.delete()
            null
        }
    }

    private fun saveToCache(sections: HomeSections, covers: Map<Long, List<CoverRef>>) {
        try {
            cacheFile.writeText(gson.toJson(sections.toCache(covers)))
        } catch (_: Exception) {
            // Best-effort: cache failure is non-fatal
        }
    }

    private fun coverSignature(
        books: List<AudioBookAndFiles>,
        ebooks: List<EbookEntity>,
        collections: List<CollectionEntity>
    ): Int {
        var h = 1
        for (b in books) {
            h = 31 * h + (b.book.collectionId?.hashCode() ?: 0)
            h = 31 * h + b.book.image.size
            h = 31 * h + b.book.imageURL.hashCode()
            h = 31 * h + b.book.origin.hashCode()
            h = 31 * h + b.book.availability.hashCode()
            h = 31 * h + b.book.downloadState.hashCode()
            h = 31 * h + (b.book.remoteLibraryId?.hashCode() ?: 0)
        }
        for (e in ebooks) {
            h = 31 * h + (e.collectionId?.hashCode() ?: 0)
            h = 31 * h + e.coverPath.hashCode()
            h = 31 * h + e.origin.hashCode()
            h = 31 * h + e.availability.hashCode()
            h = 31 * h + e.downloadState.hashCode()
            h = 31 * h + (e.remoteLibraryId?.hashCode() ?: 0)
        }
        for (c in collections) {
            h = 31 * h + c.id.hashCode()
            h = 31 * h + (c.parentCollectionId?.hashCode() ?: 0)
            h = 31 * h + c.bookCount
            h = 31 * h + (c.coverArt?.contentHashCode() ?: 0)
        }
        return h
    }

    /**
     * Last author clusters computed by [buildAuthors], keyed by the same display name
     * exposed on the author tiles. Cached so [selectAuthor] can expand to the cluster's
     * full book set (variant spellings included) without re-grouping. */
    @Volatile
    private var authorClusters: List<AuthorGrouping.Cluster<HomeItem>> = emptyList()

    /** Cached result of [buildAuthors] — kept to avoid re-clustering and re-allocating
     * CollectionEntity list on emissions where nothing author-relevant changed. */
    @Volatile
    private var cachedAuthorTiles: List<CollectionEntity> = emptyList()

    /** Structural hash of the last author-relevant inputs, so we skip the expensive
     * Levenshtein-distance clustering when nothing affecting author tiles changed. */
    private var lastAuthorHash: Int = 0

    /** Build author tiles from clustered names and attach any resolved portrait bytes. */
    private fun buildAuthors(allItems: List<HomeItem>): List<CollectionEntity> {
        val itemsWithAuthors = allItems.filter { it.author.isNotBlank() }
        val authorHash = authorStructuralHash(itemsWithAuthors)
        if (authorHash == lastAuthorHash && cachedAuthorTiles.isNotEmpty()) {
            return cachedAuthorTiles
        }
        lastAuthorHash = authorHash
        val clusters = AuthorGrouping.group(itemsWithAuthors) { it.author }
        authorClusters = clusters
        cachedAuthorTiles = clusters.map { cluster ->
            CollectionEntity(
                name = cluster.displayName,
                path = "author://${cluster.displayName}",
                bookCount = cluster.items.size,
                coverArt = authorPortraits[authorPortraitKey(cluster.displayName)],
            )
        }.sortedWith(compareBy(NaturalOrder.comparator) { it.name })
        return cachedAuthorTiles
    }

    /**
     * Called by the initial prefetch and by a visible author tile. Resolution is serialized,
     * deduplicated and performed on IO; only the completed bytes are published to UI state.
     */
    fun requestAuthorPortrait(authorName: String) {
        val key = authorPortraitKey(authorName)
        if (key.isEmpty() || authorPortraits.containsKey(key)) return
        val lastFailure = authorPortraitFailures[key] ?: 0L
        if (System.currentTimeMillis() - lastFailure < AUTHOR_PORTRAIT_RETRY_DELAY_MS) return
        if (!authorPortraitsInFlight.add(key)) return

        val cluster = authorClusters.firstOrNull { authorPortraitKey(it.displayName) == key }
        if (cluster == null) {
            authorPortraitsInFlight.remove(key)
            return
        }
        val knownTitles = cluster.items.map { it.name }
            .filter(String::isNotBlank)
            .distinct()
            .take(20)

        viewModelScope.launch(Dispatchers.IO) {
            val result = try {
                authorPortraitSemaphore.withPermit {
                    authorPortraitResolver.resolve(cluster.displayName, knownTitles)
                }
            } catch (error: Exception) {
                Log.w(TAG, "Could not resolve portrait for ${cluster.displayName}", error)
                null
            } finally {
                authorPortraitsInFlight.remove(key)
            }

            if (result == null) {
                authorPortraitFailures[key] = System.currentTimeMillis()
                return@launch
            }

            authorPortraits[key] = result.bytes
            authorPortraitFailures.remove(key)
            Log.d(
                TAG,
                "Resolved ${cluster.displayName} via ${result.provider} confidence=${result.confidence} source=${result.sourceId}",
            )
            withContext(Dispatchers.Main) {
                publishAuthorPortrait(key, result.bytes)
            }
        }
    }

    private fun publishAuthorPortrait(key: String, bytes: ByteArray) {
        fun update(authors: List<CollectionEntity>): List<CollectionEntity> = authors.map { author ->
            if (authorPortraitKey(author.name) == key) author.copy(coverArt = bytes) else author
        }

        cachedAuthorTiles = update(cachedAuthorTiles)
        val current = _homeSections.value ?: return
        if (current.authors.none { authorPortraitKey(it.name) == key }) return
        _homeSections.value = current.copy(authors = update(current.authors))
    }

    private fun authorPortraitKey(author: String): String =
        AuthorGrouping.normalize(author)

    /** Cheap hash over author-relevant fields so we skip re-clustering when nothing changed. */
    private fun authorStructuralHash(items: List<HomeItem>): Int {
        var h = 1
        for (item in items) {
            h = 31 * h + item.author.hashCode()
            h = 31 * h + item.id.hashCode()
            when (item) {
                is HomeItem.AudioBookItem -> {
                    h = 31 * h + (item.book.albumArt?.size ?: 0)
                    h = 31 * h + item.book.albumArtURL.hashCode()
                }
                is HomeItem.EbookItem -> {
                    h = 31 * h + item.ebook.coverPath.hashCode()
                }
                is HomeItem.CollectionItem -> {}
            }
        }
        return h
    }

    /** Cheap hash over fields that affect home-screen sections. Used with
     * [distinctUntilChanged] to skip re-processing on progress-only updates. */
    private fun homeStructuralHash(
        books: List<AudioBookAndFiles>,
        ebooks: List<EbookEntity>,
        collections: List<CollectionEntity>
    ): Int {
        var h = 1
        for (b in books) {
            h = 31 * h + b.book.audioBookId.hashCode()
            h = 31 * h + b.book.name.hashCode()
            h = 31 * h + b.book.author.hashCode()
            h = 31 * h + b.book.addedOn.hashCode()
            h = 31 * h + b.book.isFinished.hashCode()
            h = 31 * h + b.book.lastActivity.hashCode()
            h = 31 * h + (b.book.collectionId ?: 0).hashCode()
            h = 31 * h + b.book.image.size
            h = 31 * h + b.book.imageURL.hashCode()
            h = 31 * h + b.bookFiles.any { it.elapsedSeconds > 0 }.hashCode()
        }
        for (e in ebooks) {
            h = 31 * h + e.ebookId.hashCode()
            h = 31 * h + e.name.hashCode()
            h = 31 * h + e.author.hashCode()
            h = 31 * h + e.addedOn.hashCode()
            h = 31 * h + e.isFinished.hashCode()
            h = 31 * h + e.lastActivity.hashCode()
            h = 31 * h + (e.progressPercent > 0).hashCode()
        }
        for (c in collections) {
            h = 31 * h + c.id.hashCode()
            h = 31 * h + (c.parentCollectionId ?: 0).hashCode()
            h = 31 * h + c.bookCount
            h = 31 * h + (c.coverArt?.contentHashCode() ?: 0)
        }
        return h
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
            val collection = repository.getCollectionById(collectionId)
            val grouping = collection?.path?.audiobookshelfGroupingOrNull()
            if (grouping != null) {
                val books = audiobookshelfDao.groupingAudiobooks(
                    grouping.profileId,
                    grouping.groupingType,
                    grouping.groupingId,
                ).map(::transform)
                val ebooks = audiobookshelfDao.groupingEbooks(
                    grouping.profileId,
                    grouping.groupingType,
                    grouping.groupingId,
                )
                expandedItems.postValue(
                    (books.map { HomeItem.AudioBookItem(it) } +
                        ebooks.map { HomeItem.EbookItem(it) })
                        .sortedForCollection(collection?.name.orEmpty())
                )
                return@launch
            }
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
                    .sortedForCollection(collection?.name.orEmpty())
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

    fun setSourceFilter(filter: LibrarySourceFilter) {
        sourceFilterState.value = filter
        context.getSharedPreferences(context.getString(com.krossreg.frostbooksplayer.R.string.preferences_open_books), Context.MODE_PRIVATE)
            .edit().putString(LibrarySourceFilter.PREFERENCE_KEY, filter.preferenceValue).apply()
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
        book.addedOn = entity.book.addedOn
        book.isFinished = entity.book.isFinished
        book.lastActivity = entity.book.lastActivity
        book.origin = entity.book.origin
        book.remoteProfileId = entity.book.remoteProfileId
        book.remoteItemId = entity.book.remoteItemId
        book.remoteLibraryId = entity.book.remoteLibraryId
        book.availability = entity.book.availability
        book.downloadState = entity.book.downloadState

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

/**
 * Items that state an explicit series sequence (`Book 3 -`, `03 - ` in title or filename)
 * lead in that order; the rest follow by published year, then name — the year tier keeps
 * unnumbered series roughly in publication order.
 */
private fun List<HomeItem>.sortedForCollection(series: String = ""): List<HomeItem> =
    sortedWith(compareBy(
        { item ->
            (item as? HomeItem.AudioBookItem)?.book?.let { book ->
                BookSequence.explicitNumberOf(
                    title = book.name,
                    sourcePaths = book.audioFileList.map { file -> file.path },
                    series = series,
                )
            } ?: Int.MAX_VALUE
        },
        { item ->
            when (item) {
                is HomeItem.AudioBookItem -> item.book.year.trim().toIntOrNull() ?: Int.MAX_VALUE
                is HomeItem.EbookItem -> Int.MAX_VALUE
                is HomeItem.CollectionItem -> Int.MAX_VALUE
            }
        },
        { it.name.lowercase() }
    ))
