package com.krossreg.krossbooksmanagerplayer.core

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
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookEntity
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookFileEntity
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import com.krossreg.krossbooksmanagerplayer.core.db.CollectionEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.floor


class LibraryBuilderSAF(uri: Uri, context:Context, private val repository: AudioRepository) {

    private val ioScope = CoroutineScope(Dispatchers.IO)
    private val TAG = "KROSS_SCAN"

    init {
        ioScope.launch {
            try {
                Log.d(TAG, "Starting library scan for URI: $uri")
                dumpDirData(uri, context)
                Log.d(TAG, "Scan call finished (async operations may continue)")
            } catch (e: SecurityException) {
                Log.e(TAG, "Permission denied for URI: $uri", e)
            } catch (e: Exception) {
                Log.e(TAG, "Error scanning library", e)
            }
        }
    }

    private suspend fun dumpDirData(uri: Uri?, context: Context) {
        if (uri == null) return
        
        val treeId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get tree ID from $uri", e)
            return
        }

        Log.d(TAG, "Root Tree ID: $treeId")
        scanDirectory(uri, context, treeId, null, isRoot = true)
        
        // Update book counts for all collections after scanning completes
        updateAllCollectionBookCounts()
        
        // Final database dump
        logDatabaseContents()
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
                
                // If we haven't found a cover yet, check the books in this sub-collection
                if (firstBookWithCover == null) {
                    firstBookWithCover = booksInColl.firstOrNull { 
                        it.book.image.isNotEmpty() || it.book.imageURL.isNotEmpty() 
                    }?.book
                }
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

    private enum class FolderType {
        BOOK,
        COLLECTION,
        EMPTY
    }

    private val numberPattern = Regex("""(?i)\b\d{1,3}\b""")

    // Patterns used only for non-M4B multi-file folders (M4B is handled by M4bClassifier)
    private val partPattern = Regex("""(?i)(part|pt|cd|disc|track|chapter)[ _.\-]?\d{1,3}""")
    private val yearPattern  = Regex("""\b(19|20)\d{2}\b""")

    /**
     * Determines whether a folder should be treated as a single BOOK,
     * a COLLECTION of books, or is EMPTY.
     *
     * Key improvement over the old approach: M4B files go through M4bClassifier,
     * which uses a weighted multi-signal scoring system instead of a binary
     * filename + duration heuristic.
     *
     * @param files   Display names of audio files in the folder (sorted)
     * @param uris    Corresponding URIs, same order as [files]
     */
    private fun classifyFolder(
        context: Context,
        files: List<String>,
        uris: List<Uri>,
    ): FolderType {
        if (files.isEmpty()) return FolderType.EMPTY

        // Count M4B files for context signal
        val m4bIndices = files.withIndex().filter { it.value.endsWith(".m4b", ignoreCase = true) }
        val m4bCount   = m4bIndices.size

        // ── Case 1: All files are M4B → delegate every one to the classifier ─────
        if (m4bCount > 0 && m4bCount == files.size) {
            if (m4bCount == 1) {
                // Single M4B: classify it
                val idx  = m4bIndices.first().index
                val result = M4bClassifier.classify(
                    context       = context,
                    uri           = uris[idx],
                    fileName      = files[idx],
                    siblingM4bCount = 1,
                )
                return if (result.isPart) FolderType.COLLECTION else FolderType.BOOK
            } else {
                // Multiple M4Bs: check if they're all parts of the same book,
                // or separate standalone books living in the same folder.
                val partVotes = m4bIndices.count { (idx, name) ->
                    M4bClassifier.classify(
                        context         = context,
                        uri             = uris[idx],
                        fileName        = name,
                        siblingM4bCount = m4bCount,
                    ).isPart
                }
                // Majority rules: if most files look like parts, it's one book
                return if (partVotes >= m4bCount / 2 + 1) FolderType.BOOK else FolderType.COLLECTION
            }
        }

        // ── Case 2: Mixed — some M4B, some other audio ───────────────────────────
        if (m4bCount == 1) {
            // One standalone M4B alongside other tracks → the M4B is probably a
            // bonus / sample; the folder is likely a multi-track book (COLLECTION)
            return FolderType.COLLECTION
        }

        // ── Case 3: Single non-M4B audio file ────────────────────────────────────
        if (files.size == 1) {
            val name = files.first()
            val uri  = uris.firstOrNull()
            // If the filename suggests a part AND it's short → COLLECTION so the
            // parent folder can group it with siblings
            val looksPart = partPattern.containsMatchIn(name.lowercase()) &&
                    !yearPattern.containsMatchIn(name)
            if (looksPart) return FolderType.COLLECTION

            // Long single file → treat as a whole book
            val isLong = isLongAudio(context, uri)
            return if (isLong) FolderType.BOOK else FolderType.COLLECTION
        }

        // ── Case 4: Multiple non-M4B files ───────────────────────────────────────
        //   Count how many have explicit part-style names
        val partCount = files.count { name ->
            val lower = name.lowercase()
            partPattern.containsMatchIn(lower) && !yearPattern.containsMatchIn(lower)
        }
        return if (partCount >= files.size / 2) FolderType.BOOK else FolderType.COLLECTION
    }

    /** Checks whether a file is long enough to likely be a complete audiobook. */
    private fun isLongAudio(context: Context, uri: Uri?): Boolean {
        if (uri == null) return false
        return try {
            val mmr = MediaMetadataRetriever()
            mmr.setDataSource(context, uri)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            mmr.release()
            ms > 30 * 60 * 1000L // 30-minute threshold
        } catch (_: Exception) {
            false
        }
    }


    private suspend fun scanDirectory(baseUri: Uri, context: Context, docId: String, parentCollectionId: Long?, isRoot: Boolean = false) {
        val dirName = getDirName(context, baseUri, docId)
        Log.d(TAG, "Scanning: $dirName (id: $docId, parent: $parentCollectionId, isRoot: $isRoot)")
        
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(baseUri, docId)
        val c = try {
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null, null, null
            )
        } catch (e: Exception) {
            Log.e(TAG, "Query failed for $childrenUri", e)
            null
        }

        val subDirs = mutableListOf<Pair<String, String>>()
        val audioFiles = mutableListOf<String>()
        val audioUris = mutableListOf<Uri>()

        try {
            if (c != null) {
                while (c.moveToNext()) {
                    val childDocId = c.getString(0)
                    val name = c.getString(1) ?: ""
                    val mime = c.getString(2) ?: ""
                    if (isDirectory(mime)) {
                        subDirs.add(childDocId to name)
                    } else if (isAudioFile(name)) {
                        audioFiles.add(name)
                        val childUri = DocumentsContract.buildDocumentUriUsingTree(baseUri, childDocId)
                        audioUris.add(childUri)
                    }
                }
            }
        } finally {
            closeQuietly(c)
        }

        val folderType = classifyFolder(context, audioFiles, audioUris)
        Log.d(TAG, "  - Folder '$dirName': subDirs=${subDirs.size}, audioFiles=${audioFiles.size}, type=$folderType")

        if (folderType == FolderType.BOOK) {
            Log.d(TAG, "  - Treating '$dirName' as a BOOK")
            addBook(baseUri, context, docId, dirName, parentCollectionId)
            
            // Still scan sub-directories for books inside books or multi-disc folders
            for ((subDocId, subName) in subDirs) {
                Log.d(TAG, "    - Scanning sub-item of book '$dirName': $subName")
                scanDirectory(baseUri, context, subDocId, parentCollectionId, false)
            }
            return
        }

        // If not a book, but has subdirs, it's a potential collection
        if (subDirs.isNotEmpty()) {
            var currentCollectionId = parentCollectionId
            if (!isRoot) {
                Log.d(TAG, "  - Creating/Getting collection for folder: $dirName")
                currentCollectionId = getOrCreateCollection(context, baseUri, docId, parentCollectionId)
            }
            
            for ((subDocId, subName) in subDirs) {
                scanDirectory(baseUri, context, subDocId, currentCollectionId, false)
            }
        } else {
            Log.d(TAG, "  - Skipping leaf folder with no audio: $dirName")
        }
    }

    private suspend fun getOrCreateCollection(context: Context, baseUri: Uri, docId: String, parentCollectionId: Long?): Long {
        val path = DocumentsContract.buildChildDocumentsUriUsingTree(baseUri, docId).toString()
        val dirName = getDirName(context, baseUri, docId)
        
        val existing = repository.getCollectionByPathSync(path)
        if (existing != null) {
            Log.d(TAG, "    - Collection '$dirName' exists (id: ${existing.id})")
            if (existing.parentCollectionId != parentCollectionId) {
                Log.d(TAG, "    - Updating parent ID for '$dirName' from ${existing.parentCollectionId} to $parentCollectionId")
                val updated = existing.copy(parentCollectionId = parentCollectionId)
                repository.updateCollection(updated)
            }
            return existing.id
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
    private suspend fun getMediaInfo(context: Context, uri: Uri): MediaInfo {
        val mediaItem = MediaItem.fromUri(uri)
        var durationUs = 0L
        val chapters = mutableListOf<ChapterInfo>()
        
        // Use standard MediaMetadataRetriever for basic tags as fallback/augment
        var fallbackTitle: String? = null
        var fallbackArtist: String? = null
        var fallbackAlbum: String? = null
        var fallbackGenre: String? = null
        var fallbackYear: String? = null
        var fallbackComposer: String? = null
        var fallbackAuthor: String? = null
        var fallbackDescription: String? = null
        var artworkBytes: ByteArray? = null

        try {
            val retriever = android.media.MediaMetadataRetriever()
            retriever.setDataSource(context, uri)
            durationUs = (retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L) * 1000L
            fallbackTitle = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE)
            fallbackArtist = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST)
            fallbackAlbum = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM)
            fallbackGenre = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_GENRE)
            fallbackYear = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE)
            fallbackComposer = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_COMPOSER)
            fallbackAuthor = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_AUTHOR)
            fallbackDescription = retriever.extractMetadata(5) // METADATA_KEY_COMMENT
            
            val fallbackAlbumArtist = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
            if (fallbackArtist == null) fallbackArtist = fallbackAlbumArtist
            
            artworkBytes = retriever.embeddedPicture
            retriever.release()
        } catch (e: Exception) {
            Log.e(TAG, "MediaMetadataRetriever fallback failed for $uri", e)
        }

        try {
            val trackGroups = MetadataRetriever.retrieveMetadata(context, mediaItem).await()
            val metadataBuilder = MediaMetadata.Builder()
            
            Log.d(TAG, "MetadataRetriever returned ${trackGroups.length} track groups for $uri")

            for (i in 0 until trackGroups.length) {
                val group = trackGroups.get(i)
                for (j in 0 until group.length) {
                    val format = group.getFormat(j)
                    Log.d(TAG, "  Group $i, Format $j: mime=${format.sampleMimeType}, metadata=${format.metadata?.length() ?: 0}")
                    
                    format.metadata?.let { metadata ->
                        for (k in 0 until metadata.length()) {
                            val entry = metadata.get(k)
                            Log.d(TAG, "    Entry $k: ${entry.javaClass.simpleName} - $entry")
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
                                    chapters.add(ChapterInfo(chapterTitle, entry.startTimeMs.toLong(), entry.endTimeMs.toLong()))
                                }
                                is MdtaMetadataEntry -> {
                                    val valueString = entry.value.decodeToString()
                                    Log.d(TAG, "      Mdta Key: ${entry.key}, Value: $valueString")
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
                                is TextInformationFrame -> {
                                    when (entry.id) {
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
            }
            val mm = metadataBuilder.build()
            
            // If Media3 found no chapters, try the manual extraction fallback for M4B/MP4 chapter tracks
            if (chapters.isEmpty()) {
                Log.d(TAG, "  No chapters found by Media3, trying manual extraction...")
                chapters.addAll(extractChaptersManually(context, uri, durationUs / 1000))
            }

            return MediaInfo(
                title = mm.title?.toString() ?: fallbackTitle,
                album = mm.albumTitle?.toString() ?: fallbackAlbum,
                artist = mm.artist?.toString() ?: mm.albumArtist?.toString() ?: fallbackArtist ?: fallbackAuthor,
                year = mm.recordingYear?.toString() ?: fallbackYear?.take(4),
                genre = mm.genre?.toString() ?: fallbackGenre,
                composer = mm.composer?.toString() ?: fallbackComposer,
                track = mm.trackNumber,
                durationUs = durationUs,
                artwork = mm.artworkData ?: artworkBytes,
                chapters = chapters
            )
        } catch (e: Exception) {
            Log.e(TAG, "MetadataRetriever failed for $uri", e)
            val finalChapters = if (chapters.isEmpty()) extractChaptersManually(context, uri, durationUs / 1000) else chapters
            return MediaInfo(fallbackTitle, fallbackAlbum, fallbackArtist ?: fallbackAuthor, fallbackYear?.take(4), fallbackGenre, fallbackComposer, null, durationUs, artworkBytes, finalChapters)
        }
    }

    private fun extractChaptersManually(context: Context, uri: Uri, totalDurationMs: Long): List<ChapterInfo> {
        val chapters = mutableListOf<ChapterInfo>()
        val extractor = android.media.MediaExtractor()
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
            Log.e(TAG, "Manual chapter extraction failed", e)
        } finally {
            try { extractor.release() } catch (e: Exception) {}
        }
        return chapters
    }

    private data class ChapterInfo(val title: String, val startTimeMs: Long, val endTimeMs: Long)

    private data class MediaInfo(
        val title: String?,
        val album: String?,
        val artist: String?,
        val year: String?,
        val genre: String?,
        val composer: String?,
        val track: Int?,
        val durationUs: Long,
        val artwork: ByteArray?,
        val chapters: List<ChapterInfo> = emptyList()
    )

    private suspend fun addBook(dir: Uri, context: Context, path:String, dirName:String, parentCollectionId: Long? = null) {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(dir,path)
        
        val existingBook = repository.getAudioBookBySourceSync(childrenUri.toString())
        if (existingBook != null) {
            Log.d(TAG, "    - Book already exists in database, skipping metadata extraction: $dirName")
            if (existingBook.book.collectionId != parentCollectionId) {
                Log.d(TAG, "    - Updating book '$dirName' collectionId to $parentCollectionId")
                existingBook.book.collectionId = parentCollectionId
                repository.updateAudioBook(existingBook.book)
            }
            return
        }

        val audioBookId = floor(Math.random() * 9000000000L).toLong() + 1000000000L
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

        val filesToProcess = mutableListOf<Triple<String, String, Long>>()
        try {
            if (c != null) {
                while (c.moveToNext()) {
                    val docId = c.getString(0)
                    val name = c.getString(1) ?: ""
                    val mime = c.getString(2) ?: ""
                    if (!isDirectory(mime) && isAudioFile(name)) {
                        filesToProcess.add(Triple(docId, name, c.getLong(3)))
                    }
                }
            }
        } finally {
            closeQuietly(c)
        }

        filesToProcess.sortBy { it.second.lowercase() }
        if (filesToProcess.isEmpty()) return

        var bookTitle = dirName
        var bookAuthor = ""
        var bookYear = ""
        var bookGenre = ""
        var bookNarrator = ""
        var bookImageUrl = ""
        var firstTrackInfo: MediaInfo? = null

        // If it's a single file (like .m4b), it might have internal chapters
        if (filesToProcess.size == 1) {
            val (docId, fileName, size) = filesToProcess[0]
            val fileUri = DocumentsContract.buildDocumentUriUsingTree(dir, docId)
            val info = getMediaInfo(context, fileUri)
            
            bookTitle = info.album ?: info.title ?: dirName
            bookAuthor = info.artist ?: ""
            bookYear = info.year ?: ""
            bookGenre = info.genre ?: ""
            bookNarrator = info.composer ?: ""
            info.artwork?.let { artwork ->
                val imagesDir = File(context.filesDir, "images")
                imagesDir.mkdirs()
                val imageFile = File(imagesDir, "$audioBookId.jpg")
                try { imageFile.writeBytes(artwork); bookImageUrl = imageFile.absolutePath } catch (e: Exception) {}
            }

            if (info.chapters.isNotEmpty()) {
                Log.d(TAG, "    - Single file book with ${info.chapters.size} internal chapters")
                for ((index, chapter) in info.chapters.withIndex()) {
                    val rawDurationMs = if (chapter.endTimeMs > chapter.startTimeMs) {
                        chapter.endTimeMs - chapter.startTimeMs
                    } else {
                        (info.durationUs / 1000L) - chapter.startTimeMs
                    }
                    val durationMs = Math.max(0L, rawDurationMs)
                    
                    val chapterTitle = if (chapter.title.isNotBlank()) chapter.title else "Chapter ${index + 1}"
                    
                    repository.insertAudioFile(AudioBookFileEntity(
                        id = 0, audioBookId = audioBookId, index = index, path = fileUri.toString(),
                        name = chapterTitle, durationInSecs = durationMs / 1000f,
                        elapsedSeconds = 0F, startTimeMs = chapter.startTimeMs, size = size / 1024 / 1024
                    ))
                }
            } else {
                val fileTitle = info.title ?: fileName.substringBeforeLast(".")
                repository.insertAudioFile(AudioBookFileEntity(
                    id = 0, audioBookId = audioBookId, index = 0, path = fileUri.toString(),
                    name = fileTitle, durationInSecs = info.durationUs / 1000000f,
                    elapsedSeconds = 0F, startTimeMs = 0, size = size / 1024 / 1024
                ))
            }
        } else {
            // Multiple files case
            for ((index, fileData) in filesToProcess.withIndex()) {
                val (docId, fileName, size) = fileData
                val fileUri = DocumentsContract.buildDocumentUriUsingTree(dir, docId)
                val info = getMediaInfo(context, fileUri)

                if (firstTrackInfo == null) {
                    firstTrackInfo = info
                    bookTitle = info.album ?: dirName
                    bookAuthor = info.artist ?: ""
                    bookYear = info.year ?: ""
                    bookGenre = info.genre ?: ""
                    bookNarrator = info.composer ?: ""
                    info.artwork?.let { artwork ->
                        val imagesDir = File(context.filesDir, "images")
                        imagesDir.mkdirs()
                        val imageFile = File(imagesDir, "$audioBookId.jpg")
                        try { imageFile.writeBytes(artwork); bookImageUrl = imageFile.absolutePath } catch (e: Exception) {}
                    }
                }

                val chapterName = if (info.title.isNullOrBlank() || info.title.toDoubleOrNull() != null) fileName.substringBeforeLast(".") else info.title
                repository.insertAudioFile(AudioBookFileEntity(
                    id = 0, audioBookId = audioBookId, index = index, path = fileUri.toString(),
                    name = chapterName, durationInSecs = info.durationUs / 1000000f, elapsedSeconds = 0F, startTimeMs = 0, size = size / 1024 / 1024
                ))
            }
        }

        repository.insertAudioBook(AudioBookEntity(
            id = 0, name = bookTitle, author = bookAuthor, narrator = bookNarrator, year = bookYear,
            source = childrenUri.toString(), genre = bookGenre, currentIndex = 0, image = ByteArray(0),
            imageURL = bookImageUrl, audioBookId = audioBookId, collectionId = parentCollectionId,
            isLiked = false, addedOn = System.currentTimeMillis(), isFinished = false
        ))
        Log.d(TAG, "    - Successfully added book: $bookTitle (files: ${filesToProcess.size})")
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
