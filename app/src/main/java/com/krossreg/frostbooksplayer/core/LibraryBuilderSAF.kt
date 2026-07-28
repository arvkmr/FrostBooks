package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.MdtaMetadataEntry
import androidx.media3.exoplayer.MetadataRetriever
 import androidx.media3.extractor.metadata.id3.ChapterFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import com.krossreg.frostbooksplayer.core.db.AudioBookEntity
import com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.utils.SquareCoverArt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest


class LibraryBuilderSAF(
    private val rootUri: Uri,
    private val context: android.content.Context,
    private val repository: AudioRepository
) {
    companion object {
        /** All builder instances share the database, so imports must not overlap. */
        private val scanMutex = Mutex()
    }

    private val TAG = "KROSS_SCAN"
    private val MEDIA_EXTRACTION_ATTEMPTS = 3
    private val MEDIA_EXTRACTION_RETRY_DELAY_MS = 250L
    private var mTotalItemsScanned = 0
    private val mMediaInfoCache = mutableMapOf<String, MediaInfo>()
    private val mediaExtractionState by lazy {
        context.getSharedPreferences("media_extraction_state", Context.MODE_PRIVATE)
    }

    private fun mediaReindexKey(audioBookId: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(audioBookId.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
        return "needs_media_reindex_$digest"
    }

    private fun needsMediaReindex(audioBookId: Long): Boolean =
        mediaExtractionState.getBoolean(mediaReindexKey(audioBookId), false)

    private fun markMediaReindexNeeded(audioBookId: Long) {
        mediaExtractionState.edit().putBoolean(mediaReindexKey(audioBookId), true).apply()
    }

    private fun clearMediaReindexNeeded(audioBookId: Long) {
        mediaExtractionState.edit().remove(mediaReindexKey(audioBookId)).apply()
    }

    /**
     * Fire-and-forget scan on [Dispatchers.IO]. Retained for call-site compatibility
     * where the caller does not need to await the result.
     */
    fun scanAsync() {
        CoroutineScope(Dispatchers.IO).launch { scan() }
    }

    /**
     * Run the library scan synchronously on the calling thread.
     * Call from a background coroutine/dispatcher (e.g. Dispatchers.IO).
     */
    suspend fun scan(): Int {
        mMediaInfoCache.clear()
        ScanState.start()
        var added = 0
        try {
            scanMutex.withLock {
                Log.d(TAG, "Starting library scan for URI: $rootUri")
                added = dumpDirData(rootUri, context)
                Log.d(TAG, "Scan call finished, added $added book(s)")
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Permission denied for URI: $rootUri", e)
        } catch (e: Exception) {
            Log.e(TAG, "Error scanning library", e)
        } finally {
            // Report how many books were added, then release the scan flag so
            // the UI progress bar drops even when the scan ends via an exception.
            ScanState.reportResult(added)
            ScanState.stop()
        }
        return added
    }

    private fun needsMediaRefresh(
        bookAndFiles: com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles,
    ): Boolean = needsMediaReindex(bookAndFiles.book.audioBookId) ||
        bookAndFiles.bookFiles.isEmpty() ||
        bookAndFiles.bookFiles.any { file ->
            file.path.isBlank() || !file.durationInSecs.isFinite() || file.durationInSecs <= 0F
        }

    private suspend fun dumpDirData(uri: Uri?, context: Context): Int {
        if (uri == null) return 0

        val treeId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get tree ID from $uri", e)
            return 0
        }

        Log.d(TAG, "Root Tree ID: $treeId")
        val sharedPrefs = context.getSharedPreferences(
            context.getString(com.krossreg.frostbooksplayer.R.string.preferences_open_books),
            Context.MODE_PRIVATE
        )
        // Reconcile any previous move before scanning. Otherwise a stale source URI
        // would be re-imported as a new book and the old record pruned, losing its
        // listening progress before the organizer gets a chance to repair it.
        if (sharedPrefs.getBoolean(context.getString(com.krossreg.frostbooksplayer.R.string.pref_key_organize_files_by_collection), false)) {
            LibraryOrganizerService.reconcile(context, repository)
        }
        val added = scanDirectory(uri, context, treeId, null, isRoot = true)
        
        // Remove missing books/collections if setting is enabled
        if (sharedPrefs.getBoolean("remove_missing", true)) {
            removeMissingItems(context)
        }
        
        // Reconcile all summaries once more at the end. Counts and first covers are
        // also updated incrementally while books are imported, so the library is
        // usable before this final safety pass completes.
        updateAllCollectionBookCounts()
        
        // Final database dump
        logDatabaseContents()
        if (sharedPrefs.getBoolean(context.getString(com.krossreg.frostbooksplayer.R.string.pref_key_organize_files_by_collection), false)) {
            LibraryOrganizerService.start(context.applicationContext)
        }
        return added
    }

    private suspend fun removeMissingItems(context: Context) {
        Log.d(TAG, "Checking for missing books and collections...")

        // Guard: If the root tree itself is unreachable or nothing was found, 
        // DO NOT prune. This prevents accidental library wipes due to transient SAF loss.
        val rootReachable = try {
            val treeId = DocumentsContract.getTreeDocumentId(rootUri)
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(rootUri, treeId)
            treeId != null && documentExists(context, rootDocUri)
        } catch (e: Exception) {
            false
        }

        if (!rootReachable) {
            Log.w(TAG, "Root URI is unreachable. Skipping prune to prevent accidental data loss.")
            return
        }
        if (mTotalItemsScanned == 0) {
            Log.w(TAG, "No items were scanned (tree reachable but empty). Skipping prune.")
            return
        }

        val rootUriStr = rootUri.toString()
        
        // 1. Remove missing books
        val allBooks = repository.getAllAudioBooksSync()
        for (bookAndFiles in allBooks) {
            val book = bookAndFiles.book
            
            // Only prune if the book belongs to the tree we just scanned
            if (!book.source.startsWith(rootUriStr)) continue

            val sourceUri = Uri.parse(book.source)
            if (!documentExists(context, sourceUri)) {
                Log.d(TAG, "  - Removing missing book: ${book.name} (Source: ${book.source})")
                repository.deleteAudioBook(book)
                repository.deleteAudioFile(book.audioBookId.toString())
            }
        }
        
        // 2. Remove missing collections
        val allCollections = repository.getAllCollectionsSync()
        for (collection in allCollections) {
            // Only prune if the collection belongs to the tree we just scanned
            if (!collection.path.startsWith(rootUriStr)) continue

            val collectionUri = Uri.parse(collection.path)
            if (!documentExists(context, collectionUri)) {
                if (collection.isUserCreated) {
                    Log.d(TAG, "  - Preserving user collection with missing source: ${collection.name} (Path: ${collection.path})")
                } else {
                    Log.d(TAG, "  - Removing missing collection: ${collection.name} (Path: ${collection.path})")
                    repository.deleteCollection(collection)
                }
            }
        }
    }

    private fun documentExists(context: Context, uri: Uri): Boolean {
        return try {
            val c = context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            val exists = c?.use { it.count > 0 } ?: false
            exists
        } catch (e: Exception) {
            false
        }
    }

    /**
     * After scanning completes, update bookCount and coverArt for all collections.
     * For parent collections, the count includes books from all sub-collections,
     * and the cover is set to the first book found in the hierarchy.
     */
    private suspend fun updateAllCollectionBookCounts() {
        Log.d(TAG, "Updating book counts and covers for all collections...")
        
        // Get all collections synchronously from the repository
        val allCollections = withContext(Dispatchers.IO) {
            repository.getAllCollectionsSync()
        }
        
        for (collection in allCollections) {
            // This returns all sub-collection IDs AND the current collection ID
            val allAffectedCollectionIds = repository.getAllSubCollectionIds(collection.id)
            
            var totalBooks = 0
            var firstBookWithCover: AudioBookEntity? = null
            
            for (id in allAffectedCollectionIds) {
                val booksInColl = repository.getBooksInCollection(id)
                totalBooks += booksInColl.size

                // Also count ebooks
                val ebooksInColl = repository.getEbooksByCollectionSync(id)
                totalBooks += ebooksInColl.size
                
                // If we haven't found a cover yet, check the books in this sub-collection
                if (firstBookWithCover == null) {
                    firstBookWithCover = booksInColl.firstOrNull { 
                        it.book.image.isNotEmpty() || it.book.imageURL.isNotEmpty() 
                    }?.book
                }
            }

            if (totalBooks == 0) {
                if (collection.isUserCreated) {
                    Log.d(TAG, "  - Preserving empty user collection: ${collection.name}")
                    repository.updateCollection(collection.copy(bookCount = 0))
                } else {
                    Log.d(TAG, "  - Removing empty collection: ${collection.name} (id: ${collection.id})")
                    repository.deleteCollection(collection)
                }
                continue
            }
            
            var updated = collection.copy(bookCount = totalBooks)
            
            // Automatically set collection cover if it doesn't have one
            if (updated.coverArt == null || updated.coverArt.isEmpty()) {
                firstBookWithCover?.let { book ->
                    if (book.image.isNotEmpty()) {
                        updated = updated.copy(coverArt = book.image)
                    } else if (book.imageURL.isNotEmpty()) {
                        try {
                            val file = File(book.imageURL)
                            if (file.exists()) {
                                updated = updated.copy(coverArt = file.readBytes())
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to read cover art from ${book.imageURL}", e)
                        }
                    }
                }
            }
            
            repository.updateCollection(updated)
            Log.d(TAG, "  - Collection '${collection.name}' (id: ${collection.id}): $totalBooks books, cover set: ${updated.coverArt != null}")
        }
        
        Log.d(TAG, "Book count and cover update complete")
    }

    /**
     * Update the directly containing collection and each of its ancestors as soon
     * as a book is committed. This gives Room observers a truthful count and a
     * single-cover image throughout the scan instead of leaving every collection
     * at its default until [updateAllCollectionBookCounts] runs at the end.
     */
    private suspend fun updateCollectionSummariesForAddedBook(
        collectionId: Long?,
        coverPath: String,
    ) {
        if (collectionId == null) return

        var currentId: Long? = collectionId
        val visited = mutableSetOf<Long>()
        var coverArt: ByteArray? = null
        var triedLoadingCover = false
        while (currentId != null && visited.add(currentId)) {
            val collection = repository.getCollectionById(currentId) ?: break
            repository.adjustCollectionBookCount(collection.id, 1)

            if (!triedLoadingCover &&
                (collection.coverArt == null || collection.coverArt.isEmpty())) {
                triedLoadingCover = true
                coverArt = coverPath.takeIf(String::isNotBlank)?.let { path ->
                    try {
                        File(path).takeIf(File::exists)?.readBytes()
                    } catch (error: Exception) {
                        Log.w(TAG, "Unable to read scanned cover for collection summary", error)
                        null
                    }
                }
            }
            if (coverArt != null) {
                repository.setCollectionCoverArtIfMissing(collection.id, coverArt)
            }
            currentId = collection.parentCollectionId
        }
    }

    private enum class FolderType {
        BOOK,
        COLLECTION,
        EMPTY
    }

    private data class FileData(val docId: String, val name: String, val size: Long)

    // Used only for non-M4B multi-file folders (M4B handling goes through M4bClassifier)
    private val partPattern = Regex("""(?i)(part|pt|cd|disc|track|chapter)[ _.\-]?\d{1,3}""")
    private val yearPattern = Regex("""\b(19|20)\d{2}\b""")

    /**
     * Determines whether a folder should be treated as a single BOOK,
     * a COLLECTION of books, or is EMPTY.
     *
     * For M4B files the logic is:
     *
     *  1. SERIES CHECK (runs first, before individual classification)
     *     If the M4B files in a folder have *different album tags* OR each file is
     *     individually long (average > [SERIESMINDURATION] h), they are
     *     treated as separate books in a series → COLLECTION.
     *     This prevents "The Witcher 1.m4b / The Witcher 2.m4b / The Witcher 3.m4b"
     *     from being collapsed into a single book entry.
     *
     *  2. PART VOTE (runs when series check does not fire)
     *     Each M4B is individually classified by [M4bClassifier]. If a majority
     *     vote as PART, the folder is treated as one multi-file BOOK.
     *
     * Non-M4B files fall back to simpler filename + duration heuristics.
     */
    private suspend fun classifyFolder(
        context: Context,
        files: List<String>,
        uris: List<Uri>,
    ): FolderType {
        if (files.isEmpty()) return FolderType.EMPTY

        val m4bIndexed = files.withIndex().filter { it.value.endsWith(".m4b", ignoreCase = true) }
        val m4bCount   = m4bIndexed.size

        // ── All files are M4B ────────────────────────────────────────────────────
        if (m4bCount > 0 && m4bCount == files.size) {

            // Single M4B: straightforward classification
            if (m4bCount == 1) {
                val (idx, name) = m4bIndexed.first()
                val info = getMediaInfo(context, uris[idx], includeArtwork = false)
                val result = M4bClassifier.classify(
                    context         = context,
                    uri             = uris[idx],
                    fileName        = name,
                    siblingM4bCount = 1,
                    existingMediaInfo = info
                )
                return if (result.isPart) FolderType.COLLECTION else FolderType.BOOK
            }

            // Multiple M4Bs: series check before part-voting
            val m4bUris = m4bIndexed.map { (idx, _) -> uris[idx] }
            if (looksLikeSeries(context, m4bUris)) {
                Log.d(TAG, "  - Folder looks like a SERIES (${m4bCount} distinct books) → COLLECTION")
                return FolderType.COLLECTION
            }

            // Not a series: majority vote on whether files are parts of one book
            val partVotes = m4bIndexed.count { (idx, name) ->
                val info = getMediaInfo(context, uris[idx], includeArtwork = false)
                M4bClassifier.classify(
                    context         = context,
                    uri             = uris[idx],
                    fileName        = name,
                    siblingM4bCount = m4bCount,
                    existingMediaInfo = info
                ).isPart
            }
            Log.d(TAG, "  - Part votes: $partVotes / $m4bCount")
            return if (partVotes > m4bCount / 2) FolderType.BOOK else FolderType.COLLECTION
        }

        // ── Mixed folder: one M4B among other audio formats ─────────────────────
        if (m4bCount == 1) {
            // A lone M4B alongside MP3s/FLACs is likely a sample or bonus file;
            // treat the folder as a collection of tracks (one book).
            return FolderType.COLLECTION
        }

        // ── Single non-M4B audio file ────────────────────────────────────────────
        if (files.size == 1) {
            val name = files.first()
            val uri  = uris.firstOrNull()
            val looksPart = partPattern.containsMatchIn(name.lowercase()) &&
                    !yearPattern.containsMatchIn(name)
            if (looksPart) return FolderType.COLLECTION
            return if (isLongAudio(context, uri)) FolderType.BOOK else FolderType.COLLECTION
        }

        // ── Multiple non-M4B audio files ─────────────────────────────────────────
        val partCount = files.count { name ->
            val lower = name.lowercase()
            partPattern.containsMatchIn(lower) && !yearPattern.containsMatchIn(lower)
        }
        if (partCount >= files.size / 2) return FolderType.BOOK

        // Ambiguous filenames: use metadata to see if it's a series or a single book.
        // If it doesn't look like a series (diverse albums/long files), treat as one book.
        if (uris.isNotEmpty() && !looksLikeSeries(context, uris)) {
            Log.d(TAG, "  - Multi-file folder does not look like a series → BOOK")
            return FolderType.BOOK
        }

        return FolderType.COLLECTION
    }

    /**
     * Returns true when a list of M4B URIs looks like a series of independent books
     * rather than parts of a single audiobook.
     *
     * Two independent heuristics, either of which is sufficient:
     *
     *  A) Album diversity — if the files carry different album tags they are
     *     almost certainly different books (publishers always tag parts with the
     *     same album name).
     *
     *  B) Average duration — if each file is individually long (> [SERIESMINDURATION])
     *     it is statistically unlikely to be a split chapter/disc; it is its own book.
     *     We use the AVERAGE so that one short bonus/sample file doesn't mask a series.
     */
    private suspend fun looksLikeSeries(context: Context, uris: List<Uri>): Boolean {
        val metadata = uris.map { uri ->
            val info = getMediaInfo(context, uri, includeArtwork = false)
            info.album to (info.durationUs / 1000)
        }

        // Heuristic A: distinct album tags
        val albums = metadata.mapNotNull { (album, _) ->
            album?.trim()?.lowercase()?.ifBlank { null }
        }
        if (albums.size >= 2) {
            val distinctAlbums = albums.distinct()
            if (distinctAlbums.size > 1) {
                Log.d(TAG, "  Series check: ${distinctAlbums.size} distinct album tags → series")
                return true
            }
        }

        // Heuristic B: average duration per file
        val avgDurationMs = metadata.map { (_, dur) -> dur }.average()
        val avgDurationH  = avgDurationMs / 3_600_000.0
        Log.d(TAG, "  Series check: avg duration %.1f h (threshold %.1f h)".format(avgDurationH, SERIESMINDURATION))
        if (avgDurationH >= SERIESMINDURATION) return true

        return false
    }

    /**
     * Minimum average duration per file (in hours) for a multi-M4B folder to be
     * classified as a series rather than a multi-disc single book.
     *
     * 3 hours is a reasonable lower bound for a complete standalone audiobook.
     * Typical disc rips are 60–90 min; a three-hour disc would be unusual.
     */
    private val SERIESMINDURATION = 3.0

    /** Returns true if the audio file is long enough to be a standalone audiobook. */
    private suspend fun isLongAudio(context: Context, uri: Uri?): Boolean {
        if (uri == null) return false
        return try {
            val info = getMediaInfo(context, uri, includeArtwork = false)
            (info.durationUs / 1000) > 30 * 60 * 1000L
        } catch (_: Exception) { false }
    }


    private suspend fun scanDirectory(baseUri: Uri, context: Context, docId: String, parentCollectionId: Long?, isRoot: Boolean = false): Int {
        var added = 0
        val dirName = getDirName(context, baseUri, docId)
        Log.d(TAG, "Scanning: $dirName (id: $docId, parent: $parentCollectionId, isRoot: $isRoot)")
        
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(baseUri, docId)
        val c = try {
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                ),
                null, null, null
            )
        } catch (e: Exception) {
            Log.e(TAG, "Query failed for $childrenUri", e)
            null
        }

        val subDirs = mutableListOf<Pair<String, String>>()
        val audioFiles = mutableListOf<FileData>()

        try {
            if (c != null) {
                while (c.moveToNext()) {
                    val childDocId = c.getString(0)
                    val name = c.getString(1) ?: ""
                    val mime = c.getString(2) ?: ""
                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    if (isDirectory(mime)) {
                        subDirs.add(childDocId to name)
                    } else if (isAudioFile(name)) {
                        audioFiles.add(FileData(childDocId, name, size))
                    }
                }
            }
        } finally {
            closeQuietly(c)
        }

        // Sort audio files in natural (human) order by name
        audioFiles.sortWith(compareBy(NaturalOrder.comparator) { it.name })

        val audioNames = audioFiles.map { it.name }
        val audioUris = audioFiles.map { DocumentsContract.buildDocumentUriUsingTree(baseUri, it.docId) }

        // ── Fast path: skip expensive metadata extraction for already-known books ──
        // On re-scan, classifyFolder() would call getMediaInfo() (MediaMetadataRetriever +
        // MetadataRetriever + chapter extraction) for many files, only for addBook() to
        // immediately return false because the book already exists in the DB.  We short-
        // circuit that by checking the DB first — a Room query is ~1 ms vs ~100-500 ms
        // per getMediaInfo() call.

        // Fast path A: folder itself maps to an existing book (previously classified as BOOK)
        val folderSource = DocumentsContract.buildChildDocumentsUriUsingTree(baseUri, docId).toString()
        val existingFolderBook = repository.getAudioBookBySourceSync(folderSource)
        if (existingFolderBook != null) {
            if (needsMediaRefresh(existingFolderBook) && !existingFolderBook.book.isExcluded) {
                Log.d(TAG, "  - Re-indexing incomplete media extraction for '$dirName'")
                refreshExistingBook(
                    context = context,
                    baseUri = baseUri,
                    displayName = dirName,
                    filesToProcess = audioFiles,
                    existingBook = existingFolderBook,
                    parentCollectionId = parentCollectionId,
                )
            } else {
                Log.d(TAG, "  - Book '$dirName' already in database, fast-skipping metadata extraction")
                if (!existingFolderBook.book.isExcluded &&
                    existingFolderBook.book.collectionId == null) {
                    existingFolderBook.book.collectionId = parentCollectionId
                    repository.updateAudioBook(existingFolderBook.book)
                    updateCollectionSummariesForAddedBook(
                        collectionId = parentCollectionId,
                        coverPath = existingFolderBook.book.imageURL,
                    )
                }
            }
            mTotalItemsScanned++
            for ((subDocId, _) in subDirs) {
                added += scanDirectory(baseUri, context, subDocId, parentCollectionId, false)
            }
            return added
        }

        // Fast path B: every audio file is already known as a standalone book (COLLECTION path)
        val allFilesKnown = audioFiles.isNotEmpty() && audioFiles.all { file ->
            val fileSource = DocumentsContract.buildDocumentUriUsingTree(baseUri, file.docId).toString()
            repository.getAudioBookBySourceSync(fileSource) != null
        }
        if (allFilesKnown) {
            Log.d(TAG, "  - All ${audioFiles.size} files already in database, fast-skipping metadata extraction for '$dirName'")
            var collId = parentCollectionId
            if (!isRoot) {
                collId = getOrCreateCollection(context, baseUri, docId, parentCollectionId)
                mTotalItemsScanned++
            }
            for (file in audioFiles) {
                addBook(baseUri, context, file.docId,
                    file.name.substringBeforeLast("."), listOf(file), collId, isSingleFile = true)
                mTotalItemsScanned++
            }
            for ((subDocId, _) in subDirs) {
                added += scanDirectory(baseUri, context, subDocId, collId, false)
            }
            return added
        }

        val folderType = classifyFolder(context, audioNames, audioUris)
        Log.d(TAG, "  - Folder '$dirName': subDirs=${subDirs.size}, audioFiles=${audioFiles.size}, type=$folderType")

        if (folderType == FolderType.BOOK) {
            Log.d(TAG, "  - Treating '$dirName' as a BOOK")
            if (addBook(baseUri, context, docId, dirName, audioFiles, parentCollectionId)) added++
            mTotalItemsScanned++

            // Still scan subdirectories for books inside books or multi-disc folders
            for ((subDocId, subName) in subDirs) {
                Log.d(TAG, "    - Scanning sub-item of book '$dirName': $subName")
                added += scanDirectory(baseUri, context, subDocId, parentCollectionId, false)
            }
            return added
        }

        // It's a COLLECTION or EMPTY.
        var currentCollectionId = parentCollectionId
        val hasAudioInThisFolder = audioFiles.isNotEmpty()
        val hasSubDirs = subDirs.isNotEmpty()

        if ((hasAudioInThisFolder || hasSubDirs) && !isRoot) {
            Log.d(TAG, "  - Creating/Getting collection for folder: $dirName")
            currentCollectionId = getOrCreateCollection(context, baseUri, docId, parentCollectionId)
            mTotalItemsScanned++
        }

        if (folderType == FolderType.COLLECTION && hasAudioInThisFolder) {
            for (file in audioFiles) {
                Log.d(TAG, "    - Adding standalone book from collection: ${file.name}")
                // For standalone books in a collection, we use the file itself as the book source
                if (addBook(baseUri, context, file.docId, file.name.substringBeforeLast("."), listOf(file), currentCollectionId, isSingleFile = true)) added++
                mTotalItemsScanned++
            }
        }

        for ((subDocId, subName) in subDirs) {
            added += scanDirectory(baseUri, context, subDocId, currentCollectionId, false)
        }

        if (!hasAudioInThisFolder && !hasSubDirs) {
            Log.d(TAG, "  - Skipping leaf folder with no content: $dirName")
        }
        return added
    }

    private suspend fun getOrCreateCollection(context: Context, baseUri: Uri, docId: String, parentCollectionId: Long?): Long? {
        val path = DocumentsContract.buildChildDocumentsUriUsingTree(baseUri, docId).toString()
        val dirName = getDirName(context, baseUri, docId)
        
        val existing = repository.getCollectionByPathSync(path)
        if (existing != null) {
            repository.clearAutoCollectionSuppression(path)
            Log.d(TAG, "    - Collection '$dirName' exists (id: ${existing.id})")
            if (!existing.isUserCreated && existing.parentCollectionId != parentCollectionId) {
                Log.d(TAG, "    - Updating parent ID for '$dirName' from ${existing.parentCollectionId} to $parentCollectionId")
                val updated = existing.copy(parentCollectionId = parentCollectionId)
                repository.updateCollection(updated)
            }
            return existing.id
        }

        if (repository.isAutoCollectionPathSuppressed(path)) {
            Log.d(TAG, "    - Auto collection '$dirName' was deleted by the user; scanning contents without recreating it")
            return null
        }
        
        val newId = repository.insertCollection(CollectionEntity(
            name = dirName,
            path = path,
            parentCollectionId = parentCollectionId
        ))
        Log.d(TAG, "    - Created NEW collection '$dirName' with id: $newId")
        return newId
    }

    private fun isAudioFile(name: String?): Boolean {
        if (name == null) return false
        val low = name.lowercase()
        val audioExtensions = listOf(
            ".mp3", ".m4a", ".m4b", ".aac", ".flac", 
            ".ogg", ".wav", ".opus", ".amr", ".wma"
        )
        return audioExtensions.any { low.endsWith(it) }
    }

    private fun getDirName(context: Context, baseUri: Uri, docId: String): String {
        val uri = DocumentsContract.buildDocumentUriUsingTree(baseUri, docId)
        val c = context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
        try {
            if (c != null && c.moveToFirst()) return c.getString(0) ?: "Unknown"
        } finally {
            closeQuietly(c)
        }
        return "Unknown"
    }

    private suspend fun logDatabaseContents() {
        Log.d(TAG, "=== DATABASE DUMP ===")
        val allBooks = repository.getAllAudioBooksSync()
        Log.d(TAG, "BOOKS found: ${allBooks.size}")
        allBooks.forEach { bookAndFiles ->
            val b = bookAndFiles.book
            Log.d(TAG, "  [BOOK] ID: ${b.audioBookId}, Name: ${b.name}, CollectionId: ${b.collectionId}, Files: ${bookAndFiles.bookFiles.size}")
        }
        
        val collections = withContext(Dispatchers.IO) {
            repository.rootCollections.value ?: emptyList() 
        }
        Log.d(TAG, "COLLECTIONS (Root): ${collections.size}")
        collections.forEach { c ->
            Log.d(TAG, "  [COLLECTION] ID: ${c.id}, Name: ${c.name}, Parent: ${c.parentCollectionId}, BookCount: ${c.bookCount}")
        }
        Log.d(TAG, "=== END DUMP ===")
    }

    @OptIn(UnstableApi::class)
    private suspend fun getMediaInfo(context: Context, uri: Uri, includeArtwork: Boolean = true): MediaInfo {
        val uriStr = uri.toString()
        val cached = mMediaInfoCache[uriStr]
        if (cached != null &&
            (cached.hasExtractionFailure || !includeArtwork || cached.hasAttemptedArtwork)) {
            return cached
        }

        var latest: MediaInfo? = null
        repeat(MEDIA_EXTRACTION_ATTEMPTS) { attempt ->
            val info = readMediaInfoOnce(context, uri, includeArtwork)
            latest = info
            if (!info.hasExtractionFailure) {
                mMediaInfoCache[uriStr] = info
                return info
            }

            Log.w(
                TAG,
                "Media extraction attempt ${attempt + 1}/$MEDIA_EXTRACTION_ATTEMPTS failed for $uri; retrying",
            )
            if (attempt < MEDIA_EXTRACTION_ATTEMPTS - 1) {
                delay(MEDIA_EXTRACTION_RETRY_DELAY_MS * (attempt + 1))
            }
        }

        return requireNotNull(latest).also { mMediaInfoCache[uriStr] = it }
    }

    @OptIn(UnstableApi::class)
    private suspend fun readMediaInfoOnce(context: Context, uri: Uri, includeArtwork: Boolean): MediaInfo {
        var durationUs = 0L
        val chapters = mutableListOf<ChapterInfo>()

        var fallbackTitle: String? = null
        var fallbackArtist: String? = null
        var fallbackAlbum: String? = null
        var fallbackGenre: String? = null
        var fallbackYear: String? = null
        var fallbackComposer: String? = null
        var fallbackAuthor: String? = null
        var discNumber: String? = null
        var trackNumber: String? = null
        var artworkBytes: ByteArray? = null
        var hasAttemptedArtwork = false
        var fallbackMetadataFailed = false

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            durationUs = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L) * 1000L
            fallbackTitle = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            fallbackArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            fallbackAlbum = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            fallbackGenre = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)
            fallbackYear = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
            fallbackComposer = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPOSER)
            fallbackAuthor = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_AUTHOR)
            discNumber = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)
            trackNumber = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
            if (fallbackArtist == null) {
                fallbackArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
            }
            if (includeArtwork) {
                artworkBytes = retriever.embeddedPicture
                hasAttemptedArtwork = true
            }
        } catch (e: Exception) {
            fallbackMetadataFailed = true
            Log.e(TAG, "MediaMetadataRetriever fallback failed for $uri", e)
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
                // Best-effort release after a malformed or not-yet-complete media file.
            }
        }

        val metadataBuilder = MediaMetadata.Builder()
        var media3MetadataFailed = false
        val mediaItem = MediaItem.fromUri(uri)
        val media3Retriever = MetadataRetriever.Builder(context, mediaItem).build()
        try {
            // Both requests share one Media3 preparation. Unlike the legacy static
            // retrieveMetadata() helper, the builder API exposes the parsed timeline,
            // which is a reliable duration fallback when the platform retriever cannot
            // parse a large or otherwise unusual M4B through its SAF descriptor.
            val trackGroupsFuture = media3Retriever.retrieveTrackGroups()
            val durationFuture = media3Retriever.retrieveDurationUs()
            val trackGroups = trackGroupsFuture.await()
            val media3DurationUs = try {
                durationFuture.await()
            } catch (e: Exception) {
                Log.w(TAG, "Media3 duration retrieval failed for $uri", e)
                0L
            }
            val resolvedDurationUs = resolveMediaDurationUs(durationUs, media3DurationUs)
            if (durationUs <= 0L && resolvedDurationUs > 0L) {
                Log.d(TAG, "Using Media3 duration fallback (${resolvedDurationUs / 1000} ms) for $uri")
            }
            durationUs = resolvedDurationUs
            Log.d(TAG, "MetadataRetriever returned ${trackGroups.length} track groups for $uri")
            for (i in 0 until trackGroups.length) {
                val group = trackGroups.get(i)
                for (j in 0 until group.length) {
                    val format = group.getFormat(j)
                    format.metadata?.let { metadata ->
                        for (k in 0 until metadata.length()) {
                            val entry = metadata.get(k)
                            entry.populateMediaMetadata(metadataBuilder)
                            when (entry) {
                                is ChapterFrame -> {
                                    var chapterTitle = entry.chapterId
                                    for (idx in 0 until entry.subFrameCount) {
                                        val subFrame = entry.getSubFrame(idx)
                                        if (subFrame is TextInformationFrame &&
                                            (subFrame.id == "TIT2" || subFrame.id == "TIT1")) {
                                            chapterTitle = subFrame.values[0]
                                            break
                                        }
                                    }
                                    chapters.add(
                                        ChapterInfo(
                                            chapterTitle,
                                            entry.startTimeMs.toLong(),
                                            entry.endTimeMs.toLong(),
                                        ),
                                    )
                                }

                                is MdtaMetadataEntry -> {
                                    val valueString = entry.value.decodeToString()
                                    when (entry.key) {
                                        "com.apple.quicktime.author" -> metadataBuilder.setArtist(valueString)
                                        "com.apple.quicktime.narrator" -> metadataBuilder.setComposer(valueString)
                                        "com.apple.quicktime.description" -> metadataBuilder.setDescription(valueString)
                                        "com.apple.quicktime.album" -> metadataBuilder.setAlbumTitle(valueString)
                                        "com.apple.quicktime.title" -> metadataBuilder.setTitle(valueString)
                                        "\u00a9nrt" -> metadataBuilder.setComposer(valueString)
                                        "\u00a9des" -> metadataBuilder.setDescription(valueString)
                                        "\u00a9alb" -> metadataBuilder.setAlbumTitle(valueString)
                                        "\u00a9nam" -> metadataBuilder.setTitle(valueString)
                                        "\u00a9ART" -> metadataBuilder.setArtist(valueString)
                                        "\u00a9day" -> metadataBuilder.setRecordingYear(valueString.take(4).toIntOrNull())
                                        "\u00a9gen" -> metadataBuilder.setGenre(valueString)
                                    }
                                }

                                is TextInformationFrame -> when (entry.id) {
                                    "TPE1" -> metadataBuilder.setArtist(entry.values[0])
                                    "TALB" -> metadataBuilder.setAlbumTitle(entry.values[0])
                                    "TIT2" -> metadataBuilder.setTitle(entry.values[0])
                                    "TCON" -> metadataBuilder.setGenre(entry.values[0])
                                    "TCOM" -> metadataBuilder.setComposer(entry.values[0])
                                    "TYER", "TDRC" -> metadataBuilder.setRecordingYear(entry.values[0].take(4).toIntOrNull())
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            media3MetadataFailed = true
            Log.e(TAG, "MetadataRetriever failed for $uri", e)
        } finally {
            media3Retriever.close()
        }

        var manualChapterExtractionFailed = false
        if (chapters.isEmpty()) {
            Log.d(TAG, "  No chapters found by Media3, trying manual extraction...")
            val manualResult = extractChaptersManually(context, uri, durationUs / 1000)
            chapters.addAll(manualResult.chapters)
            manualChapterExtractionFailed = manualResult.failed
        }

        val metadata = metadataBuilder.build()
        val title = metadata.title?.toString() ?: fallbackTitle
        val album = metadata.albumTitle?.toString() ?: fallbackAlbum
        val artist = metadata.artist?.toString()
            ?: metadata.albumArtist?.toString()
            ?: fallbackArtist
            ?: fallbackAuthor
        val year = metadata.recordingYear?.toString() ?: fallbackYear?.take(4)
        val genre = metadata.genre?.toString() ?: fallbackGenre
        val composer = metadata.composer?.toString() ?: fallbackComposer
        val hasUsableMetadata = listOf(title, album, artist, year, genre, composer)
            .any { !it.isNullOrBlank() }
        val metadataExtractionFailed = fallbackMetadataFailed &&
            (media3MetadataFailed || !hasUsableMetadata)
        val noUsableMediaTimeline = durationUs <= 0L && chapters.isEmpty()

        return MediaInfo(
            title = title,
            album = album,
            artist = artist,
            year = year,
            genre = genre,
            composer = composer,
            track = metadata.trackNumber,
            discNumber = discNumber,
            trackNumber = trackNumber,
            durationUs = durationUs,
            artwork = metadata.artworkData ?: artworkBytes,
            chapters = chapters,
            hasAttemptedArtwork = hasAttemptedArtwork,
            hasExtractionFailure = metadataExtractionFailed ||
                manualChapterExtractionFailed ||
                noUsableMediaTimeline,
        )
    }

    private data class ManualChapterExtraction(
        val chapters: List<ChapterInfo>,
        val failed: Boolean,
    )

    private fun extractChaptersManually(context: Context, uri: Uri, totalDurationMs: Long): ManualChapterExtraction {
        val chapters = mutableListOf<ChapterInfo>()
        val extractor = android.media.MediaExtractor()
        var failed = false
        try {
            extractor.setDataSource(context, uri, null)
            Log.d(TAG, "Manual Extraction: total tracks = ${extractor.trackCount}")
            var chapterTrackIndex = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(android.media.MediaFormat.KEY_MIME)
                Log.d(TAG, "  Track $i: mime=$mime")
                // Chapter tracks can be text/3gpp, text/x-unknown, or application/x-quicktime-tx3g
                if (mime?.startsWith("text/") == true || mime?.contains("quicktime") == true || mime?.contains("tx3g") == true) {
                    chapterTrackIndex = i
                    Log.d(TAG, "  Selected track $i as chapter track")
                    break
                }
            }

            if (chapterTrackIndex >= 0) {
                extractor.selectTrack(chapterTrackIndex)
                val buffer = java.nio.ByteBuffer.allocate(4096)
                while (true) {
                    val sampleTime = extractor.sampleTime
                    if (sampleTime < 0) break
                    
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size > 0) {
                        val bytes = ByteArray(size)
                        buffer.position(0)
                        buffer.get(bytes)
                        
                        var title = ""
                        if (size > 2) {
                            val len = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
                            if (len > 0 && len <= size - 2) {
                                title = String(bytes, 2, len, Charsets.UTF_8)
                            }
                        }
                        
                        if (title.isBlank()) {
                            title = String(bytes, Charsets.UTF_8).filter { it.code in 32..126 }.trim()
                        }
                        
                        val startTimeMs = sampleTime / 1000
                        if (chapters.isNotEmpty()) {
                            val lastIdx = chapters.size - 1
                            if (chapters[lastIdx].startTimeMs == startTimeMs) {
                                if (title.length > chapters[lastIdx].title.length) {
                                    chapters[lastIdx] = chapters[lastIdx].copy(title = title)
                                }
                            } else {
                                chapters[lastIdx] = chapters[lastIdx].copy(endTimeMs = startTimeMs)
                                chapters.add(ChapterInfo(title.ifBlank { "Chapter ${chapters.size + 1}" }, startTimeMs, totalDurationMs))
                            }
                        } else {
                            chapters.add(ChapterInfo(title.ifBlank { "Chapter ${chapters.size + 1}" }, startTimeMs, totalDurationMs))
                        }
                        Log.d(TAG, "    Extracted chapter: $title at $startTimeMs ms")
                    }
                    if (!extractor.advance()) break
                }
            } else {
                Log.d(TAG, "  No chapter track found in $uri")
            }
        } catch (e: Exception) {
            failed = true
            Log.e(TAG, "Manual chapter extraction failed", e)
        } finally {
            try { extractor.release() } catch (e: Exception) {}
        }
        return ManualChapterExtraction(chapters, failed)
    }

    private data class ExtractedBook(
        val title: String,
        val author: String,
        val narrator: String,
        val year: String,
        val genre: String,
        val imageUrl: String,
        val files: List<AudioBookFileEntity>,
        val hasExtractionFailure: Boolean,
    ) {
        val hasUsableTimeline: Boolean
            get() = files.isNotEmpty() && files.all { file ->
                file.path.isNotBlank() && file.durationInSecs.isFinite() && file.durationInSecs > 0F
            }
    }

    private suspend fun extractBook(
        context: Context,
        baseUri: Uri,
        displayName: String,
        filesToProcess: List<FileData>,
        audioBookId: Long,
        titleFallback: String = displayName,
        authorFallback: String = "",
        narratorFallback: String = "",
        yearFallback: String = "",
        genreFallback: String = "",
        imageUrlFallback: String = "",
    ): ExtractedBook {
        var bookTitle = titleFallback
        var bookAuthor = authorFallback
        var bookYear = yearFallback
        var bookGenre = genreFallback
        var bookNarrator = narratorFallback
        var bookImageUrl = imageUrlFallback
        var firstTrackInfo: MediaInfo? = null
        var hasExtractionFailure = false
        var globalChapterIndex = 0
        val extractedFiles = mutableListOf<AudioBookFileEntity>()

        for (fileData in filesToProcess) {
            val fileUri = DocumentsContract.buildDocumentUriUsingTree(baseUri, fileData.docId)
            val fileName = fileData.name
            val size = fileData.size
            val info = getMediaInfo(context, fileUri, includeArtwork = (firstTrackInfo == null))
            hasExtractionFailure = hasExtractionFailure || info.hasExtractionFailure

            if (firstTrackInfo == null) {
                firstTrackInfo = info
                bookTitle = info.album?.takeIf { it.isNotBlank() }
                    ?: info.title?.takeIf { it.isNotBlank() }
                    ?: titleFallback
                bookAuthor = info.artist?.takeIf { it.isNotBlank() } ?: authorFallback
                bookYear = info.year?.takeIf { it.isNotBlank() } ?: yearFallback
                bookGenre = info.genre?.takeIf { it.isNotBlank() } ?: genreFallback
                bookNarrator = info.composer?.takeIf { it.isNotBlank() } ?: narratorFallback
                info.artwork?.let { artwork ->
                    bookImageUrl = saveArtwork(context, audioBookId, artwork, imageUrlFallback)
                }
            }

            if (info.chapters.isNotEmpty()) {
                Log.d(TAG, "    - File '$fileName' has ${info.chapters.size} internal chapters")
                for (chapter in info.chapters) {
                    val rawDurationMs = if (chapter.endTimeMs > chapter.startTimeMs) {
                        chapter.endTimeMs - chapter.startTimeMs
                    } else {
                        (info.durationUs / 1000L) - chapter.startTimeMs
                    }
                    val durationMs = rawDurationMs.coerceAtLeast(0L)
                    val chapterTitle = chapter.title.takeIf { it.isNotBlank() }
                        ?: "Chapter ${globalChapterIndex + 1}"
                    extractedFiles += AudioBookFileEntity(
                        id = 0,
                        audioBookId = audioBookId,
                        index = globalChapterIndex++,
                        path = fileUri.toString(),
                        name = chapterTitle,
                        durationInSecs = durationMs / 1000f,
                        elapsedSeconds = 0F,
                        startTimeMs = chapter.startTimeMs,
                        size = size / 1024 / 1024,
                    )
                }
            } else {
                val chapterName = if (info.title.isNullOrBlank() || info.title.toDoubleOrNull() != null) {
                    fileName.substringBeforeLast(".")
                } else {
                    info.title
                }
                extractedFiles += AudioBookFileEntity(
                    id = 0,
                    audioBookId = audioBookId,
                    index = globalChapterIndex++,
                    path = fileUri.toString(),
                    name = chapterName,
                    durationInSecs = info.durationUs / 1000000f,
                    elapsedSeconds = 0F,
                    startTimeMs = 0,
                    size = size / 1024 / 1024,
                )
            }
            // Keep only metadata in the scan cache; cover art can be several MB per file.
            info.artwork = null
        }

        return ExtractedBook(
            title = bookTitle,
            author = bookAuthor,
            narrator = bookNarrator,
            year = bookYear,
            genre = bookGenre,
            imageUrl = bookImageUrl,
            files = extractedFiles,
            hasExtractionFailure = hasExtractionFailure,
        )
    }

    private fun saveArtwork(
        context: Context,
        audioBookId: Long,
        artwork: ByteArray,
        imageUrlFallback: String,
    ): String {
        val imagesDir = File(context.filesDir, "images")
        imagesDir.mkdirs()
        return try {
            val squareFile = File(imagesDir, "${audioBookId}_${SquareCoverArt.FILE_VERSION}.jpg")
            val sourceArchive = File(
                File(context.filesDir, "cover_sources"),
                "audiobook_$audioBookId.original",
            )
            val generated = SquareCoverArt.generateIfNeeded(artwork, squareFile, sourceArchive)
            generated?.file?.absolutePath ?: File(imagesDir, "$audioBookId.jpg").also {
                it.writeBytes(artwork)
            }.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save artwork", e)
            imageUrlFallback
        }
    }

    private suspend fun refreshExistingBook(
        context: Context,
        baseUri: Uri,
        displayName: String,
        filesToProcess: List<FileData>,
        existingBook: com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles,
        parentCollectionId: Long?,
    ) {
        val oldBook = existingBook.book
        val existingHasUsableTimeline = existingBook.bookFiles.isNotEmpty() &&
            existingBook.bookFiles.all { file ->
                file.path.isNotBlank() && file.durationInSecs.isFinite() && file.durationInSecs > 0F
            }
        if (filesToProcess.isEmpty()) {
            if (existingHasUsableTimeline) {
                markMediaReindexNeeded(oldBook.audioBookId)
                Log.w(TAG, "    - Cannot refresh '$displayName': no audio files were visible")
            } else {
                repository.deleteAudioBookAndFiles(oldBook)
                clearMediaReindexNeeded(oldBook.audioBookId)
                Log.e(TAG, "    - Deleted unusable book '$displayName': no audio files were visible")
            }
            return
        }

        val extracted = extractBook(
            context = context,
            baseUri = baseUri,
            displayName = displayName,
            filesToProcess = filesToProcess,
            audioBookId = oldBook.audioBookId,
            titleFallback = oldBook.name,
            authorFallback = oldBook.author,
            narratorFallback = oldBook.narrator,
            yearFallback = oldBook.year,
            genreFallback = oldBook.genre,
            imageUrlFallback = oldBook.imageURL,
        )
        if (!extracted.hasUsableTimeline) {
            if (existingHasUsableTimeline) {
                markMediaReindexNeeded(oldBook.audioBookId)
                Log.w(TAG, "    - Keeping valid existing chapters after failed re-index for '$displayName'")
            } else {
                repository.deleteAudioBookAndFiles(oldBook)
                clearMediaReindexNeeded(oldBook.audioBookId)
                Log.e(TAG, "    - Deleted unusable book '$displayName' after media extraction failed")
            }
            return
        }
        if (extracted.hasExtractionFailure && existingHasUsableTimeline) {
            markMediaReindexNeeded(oldBook.audioBookId)
            Log.w(TAG, "    - Deferred media re-index for '$displayName' still could not be completed")
            return
        }

        val oldChapters = existingBook.bookFiles
            .sortedBy { it.index ?: Int.MAX_VALUE }
            .map { ChapterProgressRemapper.ChapterProgress(it.durationInSecs, it.elapsedSeconds) }
        val progress = ChapterProgressRemapper.remap(
            oldChapters = oldChapters,
            oldCurrentIndex = oldBook.currentIndex,
            newChapterDurations = extracted.files.map { it.durationInSecs },
            isFinished = oldBook.isFinished,
        )
        val reindexedFiles = extracted.files.mapIndexed { index, file ->
            file.copy(elapsedSeconds = progress.elapsedSeconds.getOrElse(index) { 0F })
        }

        oldBook.name = extracted.title
        oldBook.author = extracted.author
        oldBook.narrator = extracted.narrator
        oldBook.year = extracted.year
        oldBook.genre = extracted.genre
        oldBook.imageURL = extracted.imageUrl
        oldBook.currentIndex = progress.currentIndex
        val wasUnassigned = oldBook.collectionId == null
        if (wasUnassigned) oldBook.collectionId = parentCollectionId
        repository.replaceAudioBookMetadataAndFiles(oldBook, reindexedFiles)
        if (wasUnassigned) {
            updateCollectionSummariesForAddedBook(parentCollectionId, extracted.imageUrl)
        }
        if (extracted.hasExtractionFailure) {
            markMediaReindexNeeded(oldBook.audioBookId)
        } else {
            clearMediaReindexNeeded(oldBook.audioBookId)
        }
        Log.d(TAG, "    - Re-indexed book '$displayName' with ${reindexedFiles.size} chapter(s)")
    }

    private suspend fun addBook(
        baseUri: Uri,
        context: Context,
        docId: String,
        displayName: String,
        filesToProcess: List<FileData>,
        parentCollectionId: Long? = null,
        isSingleFile: Boolean = false,
    ): Boolean {
        val sourceUri = if (isSingleFile) {
            DocumentsContract.buildDocumentUriUsingTree(baseUri, docId)
        } else {
            DocumentsContract.buildChildDocumentsUriUsingTree(baseUri, docId)
        }
        val source = sourceUri.toString()
        val audioBookId = java.util.UUID.nameUUIDFromBytes(source.toByteArray()).mostSignificantBits and Long.MAX_VALUE
        val existingBook = repository.getAudioBookBySourceSync(source)
        if (existingBook != null) {
            if (existingBook.book.isExcluded) {
                Log.d(TAG, "    - Book '$displayName' is excluded, skipping.")
                return false
            }
            if (needsMediaRefresh(existingBook)) {
                refreshExistingBook(
                    context,
                    baseUri,
                    displayName,
                    filesToProcess,
                    existingBook,
                    parentCollectionId,
                )
            } else {
                Log.d(TAG, "    - Book already exists in database, skipping metadata extraction: $displayName")
                if (existingBook.book.collectionId == null) {
                    existingBook.book.collectionId = parentCollectionId
                    repository.updateAudioBook(existingBook.book)
                    updateCollectionSummariesForAddedBook(
                        collectionId = parentCollectionId,
                        coverPath = existingBook.book.imageURL,
                    )
                }
            }
            return false
        }

        if (filesToProcess.isEmpty()) return false
        val extracted = extractBook(
            context = context,
            baseUri = baseUri,
            displayName = displayName,
            filesToProcess = filesToProcess,
            audioBookId = audioBookId,
        )
        if (!extracted.hasUsableTimeline) {
            clearMediaReindexNeeded(audioBookId)
            Log.e(TAG, "    - Skipping unusable book '$displayName': no valid chapter timeline")
            return false
        }
        // Persist the marker before adding the DB row so a process death cannot
        // leave a degraded import that future scans regard as healthy.
        if (extracted.hasExtractionFailure) markMediaReindexNeeded(audioBookId)
        repository.insertAudioBookAndFiles(
            audioBookEntity = AudioBookEntity(
                id = 0,
                name = extracted.title,
                author = extracted.author,
                narrator = extracted.narrator,
                year = extracted.year,
                source = source,
                genre = extracted.genre,
                currentIndex = 0,
                image = ByteArray(0),
                imageURL = extracted.imageUrl,
                audioBookId = audioBookId,
                collectionId = parentCollectionId,
                isLiked = false,
                addedOn = System.currentTimeMillis(),
                isFinished = false,
            ),
            files = extracted.files,
        )
        updateCollectionSummariesForAddedBook(parentCollectionId, extracted.imageUrl)
        if (extracted.hasExtractionFailure) {
            Log.w(TAG, "    - Added '$displayName' with a deferred media re-index marker")
        } else {
            clearMediaReindexNeeded(audioBookId)
        }
        Log.d(TAG, "    - Successfully added book: ${extracted.title} (files: ${filesToProcess.size})")
        return true
    }

    private fun isDirectory(mimeType: String?): Boolean {
        return DocumentsContract.Document.MIME_TYPE_DIR == mimeType
    }

    private fun closeQuietly(closeable: java.io.Closeable?) {
        try {
            closeable?.close()
        } catch (e: Exception) {
            // ignore
        }
    }
}

internal fun resolveMediaDurationUs(platformDurationUs: Long, media3DurationUs: Long): Long =
    when {
        platformDurationUs > 0L -> platformDurationUs
        media3DurationUs > 0L -> media3DurationUs
        else -> 0L
    }

data class ChapterInfo(val title: String, val startTimeMs: Long, val endTimeMs: Long)

data class MediaInfo(
    val title: String?,
    val album: String?,
    val artist: String?,
    val year: String?,
    val genre: String?,
    val composer: String?,
    val track: Int?,
    val discNumber: String? = null,
    val trackNumber: String? = null,
    val durationUs: Long,
    var artwork: ByteArray?,
    val chapters: List<ChapterInfo> = emptyList(),
    val hasAttemptedArtwork: Boolean = true,
    val hasExtractionFailure: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as MediaInfo

        if (track != other.track) return false
        if (durationUs != other.durationUs) return false
        if (hasAttemptedArtwork != other.hasAttemptedArtwork) return false
        if (hasExtractionFailure != other.hasExtractionFailure) return false
        if (title != other.title) return false
        if (album != other.album) return false
        if (artist != other.artist) return false
        if (year != other.year) return false
        if (genre != other.genre) return false
        if (composer != other.composer) return false
        if (discNumber != other.discNumber) return false
        if (trackNumber != other.trackNumber) return false
        if (!artwork.contentEquals(other.artwork)) return false
        if (chapters != other.chapters) return false

        return true
    }

    override fun hashCode(): Int {
        var result = track ?: 0
        result = 31 * result + durationUs.hashCode()
        result = 31 * result + hasAttemptedArtwork.hashCode()
        result = 31 * result + hasExtractionFailure.hashCode()
        result = 31 * result + (title?.hashCode() ?: 0)
        result = 31 * result + (album?.hashCode() ?: 0)
        result = 31 * result + (artist?.hashCode() ?: 0)
        result = 31 * result + (year?.hashCode() ?: 0)
        result = 31 * result + (genre?.hashCode() ?: 0)
        result = 31 * result + (composer?.hashCode() ?: 0)
        result = 31 * result + (discNumber?.hashCode() ?: 0)
        result = 31 * result + (trackNumber?.hashCode() ?: 0)
        result = 31 * result + (artwork?.contentHashCode() ?: 0)
        result = 31 * result + chapters.hashCode()
        return result
    }
}
