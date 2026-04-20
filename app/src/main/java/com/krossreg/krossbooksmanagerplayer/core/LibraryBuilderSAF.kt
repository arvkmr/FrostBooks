package com.krossreg.krossbooksmanagerplayer.core

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.MetadataRetriever
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookEntity
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookFileEntity
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import com.krossreg.krossbooksmanagerplayer.core.db.CollectionEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.*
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
        
        // Final database dump
        logDatabaseContents()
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
        var hasAudioFilesDirectly = false

        try {
            if (c != null) {
                while (c.moveToNext()) {
                    val childDocId = c.getString(0)
                    val name = c.getString(1)
                    val mime = c.getString(2)
                    if (isDirectory(mime)) {
                        subDirs.add(childDocId to name)
                    } else if (isAudioFile(name)) {
                        hasAudioFilesDirectly = true
                    }
                }
            }
        } finally {
            closeQuietly(c)
        }

        Log.d(TAG, "  - Folder '$dirName': subDirs=${subDirs.size}, hasAudio=$hasAudioFilesDirectly")

        if (hasAudioFilesDirectly) {
            Log.d(TAG, "  - Treating '$dirName' as a BOOK")
            addBook(baseUri, context, docId, dirName, parentCollectionId)
            
            // Scan subdirectories (like 'images' or 'metadata') but don't create new collections for them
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

    private data class FolderSummary(val hasAudioDirectly: Boolean, val hasAudioDeeply: Boolean)

    private fun checkAudioContent(context: Context, baseUri: Uri, docId: String, depth: Int): FolderSummary {
        if (depth > 4) return FolderSummary(false, false)
        
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(baseUri, docId)
        val c = try {
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null, null, null
            )
        } catch (e: Exception) { null }

        var hasDirect = false
        var hasDeep = false
        val subDirs = mutableListOf<String>()

        try {
            if (c != null) {
                while (c.moveToNext()) {
                    val mime = c.getString(0)
                    val name = c.getString(1)
                    if (isDirectory(mime)) {
                        subDirs.add(c.getString(2))
                    } else if (isAudioFile(name)) {
                        hasDirect = true
                        hasDeep = true
                        break
                    }
                }
            }
        } finally {
            closeQuietly(c)
        }

        if (!hasDeep) {
            for (subId in subDirs) {
                val res = checkAudioContent(context, baseUri, subId, depth + 1)
                if (res.hasAudioDeeply) {
                    hasDeep = true
                    break
                }
            }
        }
        return FolderSummary(hasDirect, hasDeep)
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
        
        // Note: getAllCollections is LiveData, we need a sync way or use repo
        // For debugging, let's just log the count and some info if we can.
        // Assuming repository has access to DAO
        val collections = withContext(Dispatchers.IO) {
            // This is a bit hacky but for logging it's fine
            repository.rootCollections.value ?: emptyList() 
        }
        Log.d(TAG, "COLLECTIONS (Root): ${collections.size}")
        collections.forEach { c ->
            Log.d(TAG, "  [COLLECTION] ID: ${c.id}, Name: ${c.name}, Parent: ${c.parentCollectionId}")
        }
        Log.d(TAG, "=== END DUMP ===")
    }

    @OptIn(UnstableApi::class)
    private suspend fun getMediaInfo(context: Context, uri: Uri): MediaInfo {
        val mediaItem = MediaItem.fromUri(uri)
        var durationUs = 0L

        try {
            val retriever = android.media.MediaMetadataRetriever()
            retriever.setDataSource(context, uri)
            val durationStr = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
            durationUs = (durationStr?.toLong() ?: 0L) * 1000L
            retriever.release()
        } catch (e: Exception) {
            Log.e(TAG, "MediaMetadataRetriever failed for $uri", e)
        }

        return try {
            val trackGroups = MetadataRetriever.retrieveMetadata(context, mediaItem).await()
            val metadataBuilder = MediaMetadata.Builder()

            for (i in 0 until trackGroups.length) {
                val group = trackGroups.get(i)
                for (j in 0 until group.length) {
                    val format = group.getFormat(j)
                    format.metadata?.let { metadata ->
                        for (k in 0 until metadata.length()) {
                            metadata.get(k).populateMediaMetadata(metadataBuilder)
                        }
                    }
                }
            }
            val mm = metadataBuilder.build()
            MediaInfo(
                title = mm.title?.toString(),
                artist = mm.artist?.toString() ?: mm.albumArtist?.toString(),
                year = mm.recordingYear?.toString(),
                genre = mm.genre?.toString(),
                composer = mm.composer?.toString(),
                track = mm.trackNumber,
                durationUs = durationUs,
                artwork = mm.artworkData
            )
        } catch (e: Exception) {
            Log.e(TAG, "MetadataRetriever failed for $uri", e)
            MediaInfo(null, null, null, null, null, null, durationUs, null)
        }
    }

    private fun isDirectory(mimeType: String?): Boolean {
        return DocumentsContract.Document.MIME_TYPE_DIR == mimeType
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (e: Exception) {
            // Ignore
        }
    }

    private data class MediaInfo(
        val title: String?,
        val artist: String?,
        val year: String?,
        val genre: String?,
        val composer: String?,
        val track: Int?,
        val durationUs: Long,
        val artwork: ByteArray?
    )

    private suspend fun addBook(dir: Uri, context: Context, path:String, dirName:String, parentCollectionId: Long? = null) {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(dir,path)
        
        val existingBook = repository.getAudioBookBySourceSync(childrenUri.toString())
        if (existingBook != null) {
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

        for ((index, fileData) in filesToProcess.withIndex()) {
            val (docId, fileName, size) = fileData
            val fileUri = DocumentsContract.buildDocumentUriUsingTree(dir, docId)
            val info = getMediaInfo(context, fileUri)

            if (firstTrackInfo == null) {
                firstTrackInfo = info
                bookTitle = if (filesToProcess.size > 1) dirName else (info.title ?: dirName)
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
                name = chapterName, durationInSecs = info.durationUs / 1000000f, elapsedSeconds = 0F, size = size / 1024 / 1024
            ))
        }

        repository.insertAudioBook(AudioBookEntity(
            id = 0, name = bookTitle, author = bookAuthor, narrator = bookNarrator, year = bookYear,
            source = childrenUri.toString(), genre = bookGenre, currentIndex = 0, image = ByteArray(0),
            imageURL = bookImageUrl, audioBookId = audioBookId, collectionId = parentCollectionId,
            isLiked = false, addedOn = System.currentTimeMillis(), isFinished = false
        ))
        Log.d(TAG, "    - Successfully added book: $bookTitle (files: ${filesToProcess.size})")
    }
}
