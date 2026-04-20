package com.krossreg.krossbooksmanagerplayer.core

import android.content.Context
import android.net.Uri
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
import java.io.File
import kotlin.math.floor


class LibraryBuilder(private val context: Context, relativePath: String, private val repository: AudioRepository) {

    private val ioScope = CoroutineScope(Dispatchers.IO)

    init {
        val dir = File(relativePath)
        ioScope.launch {
            processDirectory(dir)
        }
    }

    private suspend fun processDirectory(dir: File, parentCollectionId: Long? = null) {
        val children = dir.listFiles()?.toList() ?: return
        
        children.forEach { child ->
            if (child.isDirectory) {
                processDirectory(child, parentCollectionId)
            }
        }
        
        detectCollectionsOrBooks(dir, parentCollectionId)
    }

    private suspend fun detectCollectionsOrBooks(dir: File, parentCollectionId: Long?) {
        val children = dir.listFiles()?.toList() ?: return
        val subDirectories = children.filter { it.isDirectory }
        
        if (subDirectories.isEmpty()) return
        
        val leafDirectories = subDirectories.filter { isLeafDirectory(it) }
        
        if (leafDirectories.isNotEmpty()) {
            val collectionId = createCollection(dir, parentCollectionId, leafDirectories)
            leafDirectories.forEach { addBook(it, collectionId) }
        } else {
            processNestedCollections(dir, parentCollectionId)
        }
    }

    private fun isLeafDirectory(dir: File): Boolean {
        val files = dir.listFiles()?.toList() ?: return false
        val hasAudioFiles = files.any { isAudioFile(it) }
        return hasAudioFiles
    }

    private fun isAudioFile(file: File): Boolean {
        return file.extension.lowercase() in listOf("mp3", "m4a", "m4b", "wav", "flac", "ogg", "wma")
    }

    private suspend fun createCollection(dir: File, parentCollectionId: Long?, books: List<File>): Long {
        val coverArt = extractCoverArtFromBooks(books)
        val collection = CollectionEntity(
            name = dir.name,
            path = dir.absolutePath,
            bookCount = books.size,
            parentCollectionId = parentCollectionId,
            coverArt = coverArt
        )
        return repository.insertCollection(collection)
    }

    private suspend fun extractCoverArtFromBooks(books: List<File>): ByteArray? {
        for (bookDir in books) {
            val files = bookDir.listFiles()?.toList()?.filter { isAudioFile(it) } ?: continue
            if (files.isNotEmpty()) {
                for (file in files) {
                    val info = getMediaInfo(context, Uri.fromFile(file))
                    if (info.artwork != null) {
                        return info.artwork
                    }
                }
            }
        }
        return null
    }

    private suspend fun processNestedCollections(dir: File, parentCollectionId: Long?) {
        val children = dir.listFiles()?.toList() ?: return
        val subDirectories = children.filter { it.isDirectory }
        
        subDirectories.forEach { subDir ->
            val subSubDirs = subDir.listFiles()?.filter { it.isDirectory }?.toList() ?: emptyList()
            if (subSubDirs.isNotEmpty()) {
                processDirectory(subDir, parentCollectionId)
            }
        }
    }

    private fun addBook(dir: File, collectionId: Long? = null) {
        ioScope.launch {
            if (dir.exists()) {
                val files = dir.listFiles()?.toList()?.filter { isAudioFile(it) } ?: return@launch
                if (files.isEmpty()) return@launch
                
                val audioBookId = floor(Math.random() * 9000000000L).toLong() + 1000000000L
                var bookTitle = dir.name
                var bookAuthor = ""
                var bookYear = ""
                var bookGenre = ""
                var bookNarrator = ""
                var bookImageUrl = ""
                var firstTrackInfo: MediaInfo? = null

                for (file in files) {
                    val info = getMediaInfo(context, Uri.fromFile(file))

                    if (firstTrackInfo == null) {
                        firstTrackInfo = info
                        bookTitle = info.title ?: dir.name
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
                                Log.e("LibraryBuilder", "Failed to write artwork", e)
                            }
                        }
                    }

                    if (info.chapters.isNotEmpty()) {
                        info.chapters.forEach { chapter ->
                            val audioFile = AudioBookFileEntity(
                                id = 0,
                                audioBookId = audioBookId,
                                index = chapter.index,
                                path = file.absolutePath,
                                name = chapter.title ?: file.name,
                                durationInSecs = chapter.durationMs / 1000f,
                                elapsedSeconds = 0F,
                                startTimeMs = chapter.startTimeMs,
                                size = file.length() / 1024 / 1024
                            )
                            repository.insertAudioFile(audioFile)
                        }
                    } else {
                        val audioFile = AudioBookFileEntity(
                            id = 0,
                            audioBookId = audioBookId,
                            index = info.track ?: 0,
                            path = file.absolutePath,
                            name = info.title ?: file.name,
                            durationInSecs = info.durationUs / 1000000f,
                            elapsedSeconds = 0F,
                            size = file.length() / 1024 / 1024
                        )
                        repository.insertAudioFile(audioFile)
                    }
                }

                if (firstTrackInfo != null) {
                    val audiobookEntity = AudioBookEntity(
                        id = 0,
                        name = bookTitle,
                        author = bookAuthor,
                        narrator = bookNarrator,
                        year = bookYear,
                        source = dir.absolutePath,
                        genre = bookGenre,
                        currentIndex = 0,
                        image = ByteArray(0),
                        imageURL = bookImageUrl,
                        audioBookId = audioBookId,
                        collectionId = collectionId,
                        isLiked = false,
                        addedOn = System.currentTimeMillis(),
                        isFinished = false
                    )
                    repository.insertAudioBook(audiobookEntity)
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    private suspend fun getMediaInfo(context: Context, uri: Uri): MediaInfo {
        val mediaItem = MediaItem.fromUri(uri)
        var durationUs = 0L
        val chapters = mutableListOf<ChapterInfo>()

        try {
            val retriever = android.media.MediaMetadataRetriever()
            retriever.setDataSource(context, uri)
            val durationStr = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
            durationUs = (durationStr?.toLong() ?: 0L) * 1000L
            
            // Try to extract chapters if it's an M4B/M4A
            val path = uri.path
            if (path != null && (path.endsWith(".m4b", true) || path.endsWith(".m4a", true))) {
                try {
                    val extractor = android.media.MediaExtractor()
                    extractor.setDataSource(context, uri, null)
                    for (i in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(i)
                        val mime = format.getString(android.media.MediaFormat.KEY_MIME)
                        if (mime == "text/tx3g") {
                            // This is a chapter track. 
                            // Unfortunately MediaExtractor doesn't give us the text easily without seeking.
                            // But we can get chapter boundaries from MetadataRetriever or by other means.
                        }
                    }
                    extractor.release()
                } catch (e: Exception) {}
            }
            retriever.release()
        } catch (e: Exception) {
            Log.e("LibraryBuilder", "MediaMetadataRetriever failed for $uri", e)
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
                            val entry = metadata.get(k)
                            entry.populateMediaMetadata(metadataBuilder)
                            
                            if (entry is androidx.media3.extractor.metadata.id3.ChapterFrame) {
                                chapters.add(ChapterInfo(
                                    index = chapters.size,
                                    title = "Chapter ${chapters.size + 1}", // Will try to find better title if available
                                    startTimeMs = entry.startTimeMs.toLong(),
                                    durationMs = (entry.endTimeMs - entry.startTimeMs).toLong()
                                ))
                            }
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
                artwork = mm.artworkData,
                chapters = chapters
            )
        } catch (e: Exception) {
            Log.e("LibraryBuilder", "MetadataRetriever failed for $uri", e)
            MediaInfo(null, null, null, null, null, null, durationUs, null, chapters)
        }
    }

    private data class ChapterInfo(
        val index: Int,
        val title: String?,
        val startTimeMs: Long,
        val durationMs: Long
    )

    private data class MediaInfo(
        val title: String?,
        val artist: String?,
        val year: String?,
        val genre: String?,
        val composer: String?,
        val track: Int?,
        val durationUs: Long,
        val artwork: ByteArray?,
        val chapters: List<ChapterInfo> = emptyList()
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
}
