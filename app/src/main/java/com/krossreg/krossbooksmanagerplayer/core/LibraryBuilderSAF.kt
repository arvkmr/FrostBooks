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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.util.*
import kotlin.math.floor


class LibraryBuilderSAF(uri: Uri, context:Context, private val repository: AudioRepository) {

    private val ioScope = CoroutineScope(Dispatchers.IO)

    init {
        ioScope.launch {
            try {
                dumpDirData(uri, context)
            } catch (e: SecurityException) {
                Log.e("LibraryBuilderSAF", "Permission denied for URI: $uri", e)
            } catch (e: Exception) {
                Log.e("LibraryBuilderSAF", "Error scanning library", e)
            }
        }
    }

    private fun dumpDirData(uri: Uri?, context: Context) {
        if (uri == null) return
        
        val treeId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            Log.e("LibraryBuilderSAF", "Failed to get tree ID from $uri", e)
            return
        }

        var childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(uri, treeId)
        // Keep track of our directory hierarchy
        val dirNodes: MutableList<Uri> = LinkedList()
        dirNodes.add(childrenUri)


        while (!dirNodes.isEmpty()) {

            childrenUri = dirNodes.removeAt(0) // get the item from top


            Log.d("LibraryBuilderSAF", "node uri: $childrenUri")
            val c = try {
                context.contentResolver.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE
                    ),
                    null,
                    null,
                    null
                )
            } catch (e: Exception) {
                Log.e("LibraryBuilderSAF", "Query failed for $childrenUri", e)
                null
            }
            try {
                if (c != null) {
                    while (c.moveToNext()) {

                        val docId = c.getString(0)
                        val name = c.getString(1)
                        val mime = c.getString(2)
                        Log.d(
                            "LibraryBuilderSAF",
                            "docId: $docId, name: $name, mime: $mime"
                        )
                        if (isDirectory(mime)) {
                            ioScope.launch {
                                addBook(uri, context, docId, name)
                            }
                        }
                    }
                }
            } finally {
                closeQuietly(c)
            }
        }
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
            Log.e("LibraryBuilderSAF", "MediaMetadataRetriever failed for $uri", e)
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
            Log.e("LibraryBuilderSAF", "MetadataRetriever failed for $uri", e)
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
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as MediaInfo

            if (title != other.title) return false
            if (artist != other.artist) return false
            if (year != other.year) return false
            if (genre != other.genre) return false
            if (composer != other.composer) return false
            if (track != other.track) return false
            if (durationUs != other.durationUs) return false
            if (artwork != null) {
                if (other.artwork == null) return false
                if (!artwork.contentEquals(other.artwork)) return false
            } else if (other.artwork != null) return false

            return true
        }

        override fun hashCode(): Int {
            var result = title?.hashCode() ?: 0
            result = 31 * result + (artist?.hashCode() ?: 0)
            result = 31 * result + (year?.hashCode() ?: 0)
            result = 31 * result + (genre?.hashCode() ?: 0)
            result = 31 * result + (composer?.hashCode() ?: 0)
            result = 31 * result + (track ?: 0)
            result = 31 * result + durationUs.hashCode()
            result = 31 * result + (artwork?.contentHashCode() ?: 0)
            return result
        }
    }


    //function that return a newly created audiobook object
    private suspend fun addBook(dir: Uri, context: Context, path:String, dirName:String) {

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            dir,path)
        
        // Check if book already exists
        val existingBook = repository.getAudioBookBySourceSync(childrenUri.toString())
        if (existingBook != null) {
            Log.d("LibraryBuilderSAF", "Book already exists: $dirName")
            return
        }

        val audioBookId = floor(Math.random() * 9000000000L).toLong() + 1000000000L


        Log.d("LibraryBuilderSAF", "node uri: $childrenUri")
        val c = try {
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                ),
                null,
                null,
                null
            )
        } catch (e: Exception) {
            Log.e("LibraryBuilderSAF", "Query failed for $childrenUri", e)
            null
        }

        val filesToProcess = mutableListOf<Triple<String, String, Long>>()

        try {
            if (c != null) {
                while (c.moveToNext()) {
                    val docId = c.getString(0)
                    val name = c.getString(1) ?: ""
                    val mime = c.getString(2) ?: ""

                    if (!isDirectory(mime) && (name.lowercase().endsWith(".mp3") || name.lowercase().endsWith(".m4a") || name.lowercase().endsWith(".aac"))) {
                        filesToProcess.add(Triple(docId, name, c.getLong(3)))
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("LibraryBuilderSAF", "Error querying children of $dirName", e)
        } finally {
            closeQuietly(c)
        }

        // Sort files by name to ensure correct order
        filesToProcess.sortBy { it.second.lowercase() }

        // If multiple files exist, use directory name as book title
        var bookTitle = if (filesToProcess.size > 1) dirName else dirName
        var bookAuthor = ""
        var bookYear = ""
        var bookGenre = ""
        var bookNarrator = ""
        var bookImageUrl = ""
        var firstTrackInfo: MediaInfo? = null

        try {
            for ((docId, name, size) in filesToProcess) {
                val fileUri = DocumentsContract.buildDocumentUriUsingTree(dir, docId)
                val info = getMediaInfo(context, fileUri)

                if (firstTrackInfo == null) {
                    firstTrackInfo = info
                    // If multiple files, prefer dirName. If single file, prefer metadata title.
                    bookTitle = if (filesToProcess.size > 1) dirName else (info.title ?: dirName)
                    bookAuthor = info.artist ?: ""
                    bookYear = info.year ?: ""
                    bookGenre = info.genre ?: ""
                    bookNarrator = info.composer ?: ""

                    info.artwork?.let { artwork ->
                        val imagesDir = File(context.filesDir, "images")
                        imagesDir.mkdirs()
                        val imageFile = File(imagesDir, "$audioBookId.jpg")
                        try {
                            imageFile.writeBytes(artwork)
                            bookImageUrl = imageFile.absolutePath
                        } catch (e: Exception) {
                            Log.e("LibraryBuilderSAF", "Failed to write artwork", e)
                        }
                    }
                }

                val audioFile = AudioBookFileEntity(
                    id = 0,
                    audioBookId = audioBookId,
                    index = info.track,
                    path = fileUri.toString(),
                    name = info.title ?: name,
                    durationInSecs = info.durationUs / 1000000f,
                    elapsedSeconds = 0F,
                    size = size / 1024 / 1024
                )

                repository.insertAudioFile(audioFile)
            }
        } catch (e: Exception) {
            Log.e("LibraryBuilderSAF", "Error processing children of $dirName", e)
        } finally {
            if (firstTrackInfo != null) {
                val audiobookEntity = AudioBookEntity(
                    id = 0,
                    name = bookTitle,
                    author = bookAuthor,
                    narrator = bookNarrator,
                    year = bookYear,
                    source = childrenUri.toString(),
                    genre = bookGenre,
                    currentIndex = 0,
                    image = ByteArray(0),
                    imageURL = bookImageUrl,
                    audioBookId = audioBookId,
                    collectionId = null,
                    isLiked = false,
                    addedOn = System.currentTimeMillis(),
                    isFinished = false
                )
                repository.insertAudioBook(audiobookEntity)

            }
        }
    }
}
