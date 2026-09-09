package com.krossreg.frostbooksplayer.ui.viewmodels

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.asLiveData
import androidx.lifecycle.viewModelScope
import android.content.Context
import androidx.lifecycle.Observer
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.objects.CollectionCovers
import com.krossreg.frostbooksplayer.core.CoverRef
import com.krossreg.frostbooksplayer.core.objects.FileDeleter
import com.krossreg.frostbooksplayer.core.LibraryOrganizerService
import com.krossreg.frostbooksplayer.core.objects.BookSequence
import com.krossreg.frostbooksplayer.core.objects.NaturalOrder
import com.krossreg.frostbooksplayer.core.objects.ScanState
import com.krossreg.frostbooksplayer.core.TtsPlayer
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map as flowMap
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.ui.HomeItem
import com.krossreg.frostbooksplayer.ui.LibrarySourceFilter
import com.krossreg.frostbooksplayer.ui.audiobookshelfGroupingOrNull
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.audiobookshelf.db.AbsGroupingCover
import java.util.Locale

data class AudiobookshelfCollectionUpload(
    val collection: CollectionEntity,
    val books: List<AudioBook>,
    val seriesByBookId: Map<Long, String> = emptyMap(),
    val authorByBookId: Map<Long, String> = emptyMap(),
)

data class AudiobookshelfBookPlacement(
    val author: String,
    val series: String,
)

@HiltViewModel
class BookShelfViewModel @Inject constructor(
    private val repository: AudioRepository,
    private val audioBookPlayer: AudioBookPlayer,
    private val ttsPlayer: TtsPlayer,
    private val audiobookshelfDao: AudiobookshelfDao,
    @ApplicationContext private val appContext: Context
) : ViewModel() {

    val rootLevelBooks: LiveData<List<AudioBookAndFiles>> = repository.rootLevelBooks
    val rootCollections: LiveData<List<CollectionEntity>> = repository.rootCollections
    val audiobookshelfLibraries = audiobookshelfDao.observeEnabledBookLibraries().asLiveData()
    val isAudiobookshelfConnected = audiobookshelfDao.observeActiveProfile()
        .flowMap { profile -> profile != null }
        .asLiveData()

    /** True while a library scan is parsing/writing — drives the sync progress bar. */
    val isScanning: LiveData<Boolean> = ScanState.isScanning.asLiveData()

    /**
     * Per-collection completion percent (0..100), averaged across every item the collection
     * contains — recursing through nested sub-collections. Computation is expensive, so it is
     * throttled (see [PROGRESS_REFRESH_INTERVAL_MS]): an updated value is published immediately on
     * first load, then at most once per interval even while playback hammers the DB every second.
     */
    val collectionProgress: LiveData<Map<Long, Int>> =
        combine(
            repository.books.asFlow(),
            repository.getAllEbooks(),
            repository.allCollections.asFlow()
        ) { books, ebooks, collections -> Triple(books, ebooks, collections) }
            .throttleLatest(PROGRESS_REFRESH_INTERVAL_MS)
            .flowMap { (books, ebooks, collections) ->
                computeCollectionProgress(books, ebooks, collections)
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
            .asLiveData()

    /**
     * collectionId -> up to 4 book covers, for rendering collection tiles as a grid.
     * Recomputed only when the set of books/covers/collections changes (cheap structural
     * signature), not on every playback progress tick.
     */
    val collectionCovers: LiveData<Map<Long, List<CoverRef>>> =
        combine(
            repository.books.asFlow(),
            repository.getAllEbooks(),
            repository.allCollections.asFlow(),
            audiobookshelfDao.observeGroupingAudiobookCovers(),
        ) { books, ebooks, collections, groupingCovers ->
            val inputs = CollectionCoverInputs(books, ebooks, collections, groupingCovers)
            coverSignature(inputs) to inputs
        }
            .distinctUntilChanged { a, b -> a.first == b.first }
            .flowMap { (_, inputs) ->
                val books = inputs.books
                val ebooks = inputs.ebooks
                val collections = inputs.collections
                val audioCovers = books.map {
                    it.book.collectionId to CoverRef.of(it.book.image, it.book.imageURL)
                }
                val ebookCovers = ebooks.map {
                    it.collectionId to (it.coverPath.takeIf { p -> p.isNotEmpty() }
                        ?.let { CoverRef.Path(it) })
                }
                val groupingIds = collections.mapNotNull { collection ->
                    collection.path.audiobookshelfGroupingOrNull()?.let { grouping ->
                        GroupingKey(
                            grouping.profileId,
                            grouping.libraryId,
                            grouping.groupingType,
                            grouping.groupingId,
                        ) to collection.id
                    }
                }.toMap()
                val remoteGroupingCovers = inputs.groupingCovers.mapNotNull { cover ->
                    val collectionId = groupingIds[cover.groupingKey()] ?: return@mapNotNull null
                    collectionId to CoverRef.Path(cover.coverPath)
                }
                CollectionCovers.gather(
                    audioCovers + ebookCovers + remoteGroupingCovers,
                    collections.map { it.id to it.parentCollectionId }
                )
            }
            .flowOn(Dispatchers.Default)
            .asLiveData()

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
    private var sourceFilter: LibrarySourceFilter = LibrarySourceFilter.fromPreference(
        appContext.getSharedPreferences(appContext.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            .getString(LibrarySourceFilter.PREFERENCE_KEY, LibrarySourceFilter.All.preferenceValue),
    )

    // Internal state, merged into filteredItems by emitMergedItems()
    private var currentBooks: List<HomeItem> = emptyList()
    private var currentSubCollections: List<CollectionEntity> = emptyList()

    // ── Selection Mode State ──────────────────────────────────────────────
    private val _isSelectionMode = MutableLiveData(false)
    val isSelectionMode: LiveData<Boolean> = _isSelectionMode

    private val _selectedBookIds = MutableLiveData<Set<Long>>(emptySet())
    val selectedBookIds: LiveData<Set<Long>> = _selectedBookIds

    val allCollectionsForSelection: LiveData<List<CollectionEntity>> = repository.allCollections

    // ── Selection Mode Methods ────────────────────────────────────────────

    fun toggleSelectionMode() {
        val newMode = !(_isSelectionMode.value ?: false)
        _isSelectionMode.value = newMode
        if (!newMode) {
            _selectedBookIds.value = emptySet()
        }
    }

    fun exitSelectionMode() {
        _isSelectionMode.value = false
        _selectedBookIds.value = emptySet()
    }

    fun toggleBookSelection(audioBookId: Long) {
        val current = _selectedBookIds.value?.toMutableSet() ?: mutableSetOf()
        if (current.contains(audioBookId)) current.remove(audioBookId) else current.add(audioBookId)
        _selectedBookIds.value = current
    }

    // ── Collection Management Methods ─────────────────────────────────────

    fun createNewCollection(name: String, selectedBookIds: Set<Long>, onComplete: () -> Unit) {
        viewModelScope.launch {
            val newCollectionId = repository.insertCollection(CollectionEntity(
                name = name,
                path = "user_collection://${System.currentTimeMillis()}",
                isUserCreated = true
            ))
            repository.updateCollection(
                repository.getCollectionById(newCollectionId)?.copy(path = "user_collection://$newCollectionId")
                    ?: return@launch
            )
            repository.batchUpdateBooksCollectionId(selectedBookIds.toList(), newCollectionId)
            repository.getCollectionById(newCollectionId)?.let {
                repository.updateCollection(it.copy(bookCount = selectedBookIds.size))
            }
            exitSelectionMode()
            refreshData()
            organizeFilesIfEnabled()
            onComplete()
        }
    }

    fun addBooksToCollection(collectionId: Long, selectedBookIds: Set<Long>, onComplete: () -> Unit) {
        viewModelScope.launch {
            repository.batchUpdateBooksCollectionId(selectedBookIds.toList(), collectionId)
            repository.getCollectionById(collectionId)?.let {
                repository.updateCollection(it.copy(
                    bookCount = it.bookCount + selectedBookIds.size,
                    isUserCreated = true
                ))
            }
            exitSelectionMode()
            refreshData()
            organizeFilesIfEnabled()
            onComplete()
        }
    }

    fun deleteUserCollection(collection: CollectionEntity) {
        viewModelScope.launch {
            val allIds = repository.getAllSubCollectionIds(collection.id)
            repository.spillBooksFromCollections(allIds)
            allIds.forEach { id ->
                val col = repository.getCollectionById(id)
                if (col != null) {
                    if (!col.isUserCreated && col.path.isSafLibraryPath()) {
                        repository.suppressAutoCollectionPath(col.path)
                    }
                    repository.deleteCollection(col)
                }
            }
            refreshData()
            organizeFilesIfEnabled()
        }
    }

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
                    val books = booksInCollection(currentCollection)
                    currentBooks = getAudioBooksAsDomainModels(books).map { HomeItem.AudioBookItem(it) }
                    emitMergedItems()
                }
            } else {
                // ROOT mode — use sync reads to avoid stale LiveData values.
                val books = repository.getRootLevelBooksSync()
                currentBooks = getAudioBooksAsDomainModels(books).map { HomeItem.AudioBookItem(it) }
                currentSubCollections = repository.getRootCollectionsSync()
                emitMergedItems()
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

    fun setSourceFilter(filter: LibrarySourceFilter) {
        sourceFilter = filter
        appContext.getSharedPreferences(appContext.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            .edit().putString(LibrarySourceFilter.PREFERENCE_KEY, filter.preferenceValue).apply()
        refreshData()
    }

    private fun applyFilterAndSort(items: List<HomeItem>): List<HomeItem> {
        var result = items.filter(sourceFilter::matches)
        if (currentSearchQuery.isNotBlank()) {
            val query = currentSearchQuery.lowercase(Locale.getDefault())
            result = result.filter {
                it.name.lowercase(Locale.getDefault()).contains(query) ||
                it.author.lowercase(Locale.getDefault()).contains(query)
            }
        }

        // Inside a collection, books whose title/filename states an explicit series number
        // always lead in that number's order; the selected sort governs everything else.
        val seriesContext = if (_currentViewMode.value is ViewMode.COLLECTION) {
            _breadcrumbTrail.value?.lastOrNull()?.name.orEmpty()
        } else {
            null
        }
        val sequenceLeading = seriesContext?.let { series ->
            val (numbered, rest) = BookSequence.splitByStatedSequence(result) { it.explicitSequenceNumber(series) }
            result = rest
            numbered
        } ?: emptyList()

        val sorted = when (currentSortOrder) {
            SortOrder.NAME -> {
                val collections = result.filterIsInstance<HomeItem.CollectionItem>()
                    .sortedWith(compareBy(NaturalOrder.comparator) { it.name })
                val books = result.filter { it !is HomeItem.CollectionItem }
                    .sortedWith(compareBy(NaturalOrder.comparator) { it.name })
                collections + books
            }
            SortOrder.DATE_ADDED -> result.sortedByDescending { it.addedOn }
        }

        return sequenceLeading + sorted
    }

    /** Sequence number stated by this book's title or single physical filename, if any. */
    private fun HomeItem.explicitSequenceNumber(series: String): Int? {
        val book = (this as? HomeItem.AudioBookItem)?.book ?: return null
        return BookSequence.explicitNumberOf(
            title = book.name,
            sourcePaths = book.audioFileList.map { file -> file.path },
            series = series,
        )
    }

    private fun applyCollectionFilter(collections: List<CollectionEntity>): List<CollectionEntity> {
        if (currentSearchQuery.isBlank()) return collections
        val query = currentSearchQuery.lowercase(Locale.getDefault())
        return collections.filter { it.name.lowercase(Locale.getDefault()).contains(query) }
    }

    private suspend fun emitMergedItems() {
        val directMaxAddedOn = repository.getMaxAddedOnPerCollection()
        val collections = repository.getAllCollectionsSync()
        val lastAddedOnMap = computeCollectionLastAddedOn(directMaxAddedOn, collections)
        val collectionItems = currentSubCollections.map { col ->
            HomeItem.CollectionItem(col, lastAddedOnMap[col.id] ?: 0L)
        }
        _filteredItems.value = applyFilterAndSort(currentBooks + collectionItems)
    }

    fun deleteItem(item: HomeItem) {
        viewModelScope.launch {
            when (item) {
                is HomeItem.AudioBookItem -> repository.excludeAudioBook(item.book.audioBookId)
                is HomeItem.EbookItem -> repository.updateEbook(item.ebook.copy(isExcluded = true))
                is HomeItem.CollectionItem -> { /* collections are not deletable from this view */ }
            }
            refreshData()
        }
    }

    /**
     * Permanently delete the item's underlying files from the device (via SAF), then remove it
     * from the library. [fileUris] are the distinct document-URI strings to delete — passed in by
     * the fragment, which already gathered them from the item to show in the confirmation dialog.
     */
    fun deleteItemWithFiles(item: HomeItem, fileUris: List<String>) {
        viewModelScope.launch {
            // Detach from the player first so it stops reading files that are about to be deleted.
            when (item) {
                is HomeItem.AudioBookItem -> audioBookPlayer.ejectIfCurrent(item.book.audioBookId)
                is HomeItem.EbookItem -> ttsPlayer.stopIfCurrent(item.ebook.id)
                is HomeItem.CollectionItem -> { /* collections are not deletable from this view */ }
            }
            if (fileUris.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    FileDeleter.deleteDocuments(appContext, fileUris)
                }
            }
            when (item) {
                is HomeItem.AudioBookItem -> {
                    val bookAndFiles = repository.getAudioBookById(item.book.audioBookId)
                    if (bookAndFiles != null) {
                        repository.deleteAudioFile(bookAndFiles.book.audioBookId.toString())
                        repository.deleteAudioBook(bookAndFiles.book)
                    }
                }
                is HomeItem.EbookItem -> {
                    FileDeleter.deleteLocalFile(item.ebook.coverPath)
                    repository.deleteEbook(item.ebook)
                }
                is HomeItem.CollectionItem -> { /* collections are not deletable from this view */ }
            }
            refreshData()
        }
    }

    /** Toggle the completed (isFinished) flag for the given audiobook. */
    fun toggleCompleted(item: HomeItem.AudioBookItem) {
        viewModelScope.launch {
            repository.updateBookFinishedStatus(item.book.audioBookId, !item.book.isFinished)
            refreshData()
        }
    }

    /** Reset all listening progress (elapsed time, resume index, finished status). */
    fun clearProgress(item: HomeItem.AudioBookItem) {
        viewModelScope.launch {
            repository.clearAudiobookProgress(item.book.audioBookId)
            refreshData()
        }
    }

    fun getAudioBooksAsDomainModels(audioBookAndFiles: List<AudioBookAndFiles>): List<AudioBook> {
        return audioBookAndFiles.map { it.toAudioBook() }
    }

    suspend fun uploadableLocalCollection(collectionId: Long): AudiobookshelfCollectionUpload? =
        withContext(Dispatchers.IO) {
            val collections = repository.getAllCollectionsSync()
            val collectionsById = collections.associateBy { it.id }
            val collection = collectionsById[collectionId]
                ?.takeIf { it.path.audiobookshelfGroupingOrNull() == null }
                ?: return@withContext null
            val books = repository.getAllAudioBooksSync()
                .filter { item ->
                    item.book.origin == MediaOrigin.LOCAL &&
                        item.book.availability == MediaAvailability.ON_DEVICE &&
                        item.bookFiles.any { it.path.isNotBlank() } &&
                        item.book.collectionId.belongsToCollection(collectionId, collectionsById)
                }
                .map(AudioBookAndFiles::toAudioBook)
                .distinctBy { it.audioBookId }
                .sortedWith(compareBy(NaturalOrder.comparator) { it.name })
            if (books.isEmpty()) return@withContext null
            val placements = books.associate { book ->
                book.audioBookId to uploadPlacement(book, collectionsById, collection.name)
            }
            AudiobookshelfCollectionUpload(
                collection = collection,
                books = books,
                seriesByBookId = placements.mapValues { it.value.series },
                authorByBookId = placements.mapValues { it.value.author },
            )
        }

    private var subCollectionsLiveData: LiveData<List<CollectionEntity>>? = null
    private var subCollectionsObserver: Observer<List<CollectionEntity>>? = null
    
    fun navigateToCollection(collection: CollectionEntity) {
        exitSelectionMode()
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

            val books = booksInCollection(collection)
            currentBooks = getAudioBooksAsDomainModels(books).map { HomeItem.AudioBookItem(it) }
            emitMergedItems()

            subCollectionsLiveData = repository.getCollectionsInCollection(collection.id)
            subCollectionsObserver = Observer { collections ->
                currentSubCollections = applyCollectionFilter(collections)
                viewModelScope.launch { emitMergedItems() }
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
        exitSelectionMode()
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
                val books = booksInCollection(parentCollection)
                currentBooks = getAudioBooksAsDomainModels(books).map { HomeItem.AudioBookItem(it) }
                emitMergedItems()

                subCollectionsLiveData = repository.getCollectionsInCollection(parentCollection.id)
                subCollectionsObserver = Observer { collections ->
                    currentSubCollections = collections
                    viewModelScope.launch { emitMergedItems() }
                }
                subCollectionsLiveData?.observeForever(subCollectionsObserver!!)
            }
        }
    }
    
    fun navigateToRoot() {
        exitSelectionMode()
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

    private suspend fun booksInCollection(collection: CollectionEntity): List<AudioBookAndFiles> {
        val grouping = collection.path.audiobookshelfGroupingOrNull()
            ?: return repository.getBooksInCollection(collection.id)
        return audiobookshelfDao.groupingAudiobooks(
            grouping.profileId,
            grouping.groupingType,
            grouping.groupingId,
        )
    }
    
    override fun onCleared() {
        super.onCleared()
        subCollectionsLiveData?.let { liveData ->
            subCollectionsObserver?.let { observer ->
                liveData.removeObserver(observer)
            }
        }
    }

    companion object {
        // Collection progress is averaged over every contained item and recursed through
        // nested collections, so we recompute at most this often rather than on every DB tick.
        private const val PROGRESS_REFRESH_INTERVAL_MS = 30_000L
    }

    private fun organizeFilesIfEnabled() {
        val prefs = appContext.getSharedPreferences(
            appContext.getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE
        )
        if (prefs.getBoolean(appContext.getString(R.string.pref_key_organize_files_by_collection), false)) {
            LibraryOrganizerService.start(appContext)
        }
    }
}

/**
 * Cheap structural fingerprint of (book -> collection, cover size) and the collection tree.
 * Unchanged across playback progress ticks (which don't touch covers or membership), so it lets
 * the covers flow skip recomputation until something cover-relevant actually changes.
 */
private data class CollectionCoverInputs(
    val books: List<AudioBookAndFiles>,
    val ebooks: List<EbookEntity>,
    val collections: List<CollectionEntity>,
    val groupingCovers: List<AbsGroupingCover>,
)

private data class GroupingKey(
    val profileId: String,
    val libraryId: String,
    val groupingType: String,
    val groupingId: String,
)

private fun AbsGroupingCover.groupingKey() =
    GroupingKey(profileId, libraryId, groupingType, groupingId)

private fun coverSignature(inputs: CollectionCoverInputs): Int {
    var h = 1
    for (b in inputs.books) {
        h = 31 * h + (b.book.collectionId?.hashCode() ?: 0)
        h = 31 * h + b.book.image.size
        h = 31 * h + b.book.imageURL.hashCode()
        h = 31 * h + b.book.origin.hashCode()
        h = 31 * h + b.book.availability.hashCode()
        h = 31 * h + b.book.downloadState.hashCode()
        h = 31 * h + (b.book.remoteLibraryId?.hashCode() ?: 0)
    }
    for (e in inputs.ebooks) {
        h = 31 * h + (e.collectionId?.hashCode() ?: 0)
        h = 31 * h + e.coverPath.hashCode()
        h = 31 * h + e.origin.hashCode()
        h = 31 * h + e.availability.hashCode()
        h = 31 * h + e.downloadState.hashCode()
        h = 31 * h + (e.remoteLibraryId?.hashCode() ?: 0)
    }
    for (c in inputs.collections) {
        h = 31 * h + c.id.hashCode()
        h = 31 * h + (c.parentCollectionId?.hashCode() ?: 0)
    }
    for (cover in inputs.groupingCovers) {
        h = 31 * h + cover.profileId.hashCode()
        h = 31 * h + cover.libraryId.hashCode()
        h = 31 * h + cover.groupingType.hashCode()
        h = 31 * h + cover.groupingId.hashCode()
        h = 31 * h + cover.coverPath.hashCode()
    }
    return h
}

/**
 * Builds a map of collectionId -> completion percent (0..100). Each audiobook/ebook contributes
 * its own fractional progress, and every collection averages all items it contains, including
 * those nested in descendant collections. Runs off the main thread (called within [flowOn]).
 */
private fun computeCollectionProgress(
    books: List<AudioBookAndFiles>,
    ebooks: List<EbookEntity>,
    collections: List<CollectionEntity>
): Map<Long, Int> {
    // Sum of progress fractions and item counts held *directly* by each collection.
    val directSum = HashMap<Long, Double>()
    val directCount = HashMap<Long, Int>()

    fun addItem(collectionId: Long?, fraction: Double) {
        if (collectionId == null) return
        directSum[collectionId] = (directSum[collectionId] ?: 0.0) + fraction.coerceIn(0.0, 1.0)
        directCount[collectionId] = (directCount[collectionId] ?: 0) + 1
    }

    for (b in books) {
        val totalDuration = b.bookFiles.sumOf { it.durationInSecs.toDouble() }
        val totalElapsed = b.bookFiles.sumOf { it.elapsedSeconds.toDouble() }
        val fraction = when {
            b.book.isFinished -> 1.0
            totalDuration > 0 -> totalElapsed / totalDuration
            else -> 0.0
        }
        addItem(b.book.collectionId, fraction)
    }
    for (e in ebooks) {
        addItem(e.collectionId, if (e.isFinished) 1.0 else e.progressPercent.toDouble())
    }

    val childrenOf = HashMap<Long, MutableList<Long>>()
    for (c in collections) {
        val parent = c.parentCollectionId ?: continue
        childrenOf.getOrPut(parent) { mutableListOf() }.add(c.id)
    }

    // Memoized DFS that rolls each collection's own items together with all descendants'.
    val aggregated = HashMap<Long, Pair<Double, Int>>()
    val visiting = HashSet<Long>()

    fun aggregate(id: Long): Pair<Double, Int> {
        aggregated[id]?.let { return it }
        if (!visiting.add(id)) return 0.0 to 0 // guard against malformed cycles
        var sum = directSum[id] ?: 0.0
        var count = directCount[id] ?: 0
        childrenOf[id]?.forEach { childId ->
            val (childSum, childCount) = aggregate(childId)
            sum += childSum
            count += childCount
        }
        visiting.remove(id)
        return (sum to count).also { aggregated[id] = it }
    }

    val result = HashMap<Long, Int>(collections.size)
    for (c in collections) {
        val (sum, count) = aggregate(c.id)
        result[c.id] = if (count > 0) ((sum / count) * 100).toInt() else 0
    }
    return result
}

/**
 * For every collection, compute the most recent [AudioBookEntity.addedOn] among all audiobooks
 * contained anywhere in that collection (directly or recursively through nested sub-collections).
 *
 * @param directMaxAddedOn pre-computed map of collectionId -> max addedOn for direct membership
 * @param collections the full collection tree
 */
private fun computeCollectionLastAddedOn(
    directMaxAddedOn: Map<Long, Long>,
    collections: List<CollectionEntity>
): Map<Long, Long> {
    val childrenOf = HashMap<Long, MutableList<Long>>()
    for (c in collections) {
        val parent = c.parentCollectionId ?: continue
        childrenOf.getOrPut(parent) { mutableListOf() }.add(c.id)
    }

    val result = HashMap<Long, Long>()
    val visiting = HashSet<Long>()

    fun compute(id: Long): Long {
        result[id]?.let { return it }
        if (!visiting.add(id)) return 0L
        var max = directMaxAddedOn[id] ?: 0L
        childrenOf[id]?.forEach { childId -> max = maxOf(max, compute(childId)) }
        visiting.remove(id)
        result[id] = max
        return max
    }

    for (c in collections) compute(c.id)
    return result
}

/**
 * Emits the first upstream value immediately, then at most one value per [periodMillis] window,
 * always preferring the most recent value seen within that window (leading + trailing edge).
 */
private fun <T> Flow<T>.throttleLatest(periodMillis: Long): Flow<T> = channelFlow {
    var lastEmitTime = 0L
    var latest: T? = null
    var hasLatest = false
    var trailingJob: Job? = null

    collect { value ->
        val now = System.currentTimeMillis()
        val elapsed = now - lastEmitTime
        if (elapsed >= periodMillis) {
            lastEmitTime = now
            hasLatest = false
            send(value)
        } else {
            latest = value
            hasLatest = true
            if (trailingJob?.isActive != true) {
                trailingJob = launch {
                    delay(periodMillis - elapsed)
                    if (hasLatest) {
                        hasLatest = false
                        lastEmitTime = System.currentTimeMillis()
                        @Suppress("UNCHECKED_CAST")
                        send(latest as T)
                    }
                }
            }
        }
    }
}

sealed class ViewMode {
    object ROOT : ViewMode()
    object COLLECTION : ViewMode()
}

private fun uploadPlacement(
    book: AudioBook,
    collectionsById: Map<Long, CollectionEntity>,
    fallbackSeries: String,
): AudiobookshelfBookPlacement {
    val seriesCollection = book.collectionId?.let(collectionsById::get)
    val authorCollection = seriesCollection?.parentCollectionId?.let(collectionsById::get)
    return AudiobookshelfBookPlacement(
        author = book.author.trim().ifBlank { authorCollection?.name.orEmpty().trim() },
        series = seriesCollection?.name.orEmpty().trim().ifBlank { fallbackSeries.trim() },
    )
}

private fun Long?.belongsToCollection(
    targetCollectionId: Long,
    collectionsById: Map<Long, CollectionEntity>,
): Boolean {
    var currentId = this
    val visited = mutableSetOf<Long>()
    while (currentId != null && visited.add(currentId)) {
        if (currentId == targetCollectionId) return true
        currentId = collectionsById[currentId]?.parentCollectionId
    }
    return false
}

private fun String.isSafLibraryPath(): Boolean =
    startsWith("content://")

// Extension function to convert entity to domain model
fun AudioBookAndFiles.toAudioBook(): AudioBook {
    val audioBook = AudioBook()
    audioBook.audioBookId = book.audioBookId
    audioBook.name = book.name
    audioBook.author = book.author
    audioBook.narrator = book.narrator
    audioBook.year = book.year
    audioBook.source = book.source
    audioBook.genre = book.genre
    audioBook.currentIndex = book.currentIndex
    audioBook.addedOn = book.addedOn
    audioBook.isFinished = book.isFinished
    audioBook.albumArt = book.image
    audioBook.albumArtURL = book.imageURL
    audioBook.collectionId = book.collectionId
    audioBook.lastActivity = book.lastActivity
    audioBook.origin = book.origin
    audioBook.remoteProfileId = book.remoteProfileId
    audioBook.remoteItemId = book.remoteItemId
    audioBook.remoteLibraryId = book.remoteLibraryId
    audioBook.availability = book.availability
    audioBook.downloadState = book.downloadState
    
    val sortedFiles = bookFiles.sortedBy { it.index ?: 0 }
    sortedFiles.forEach { fileEntity ->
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
            cover = book.image
        )
        audioBook.audioFileList.add(audioFile)
    }
    
    return audioBook
}
