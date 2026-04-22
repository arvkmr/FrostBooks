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

    private fun isAudioFile(file: File): Boolean {
        return file.extension.lowercase() in listOf("mp3", "m4a", "m4b", "aac", "flac", "ogg", "wav", "opus", "amr", "wma")
    }

    private enum class FolderType {
        BOOK,
        COLLECTION,
        EMPTY
    }

    private val partPattern = Regex("""(?i)(part|pt|cd|disc|track|chapter)[ _.\-]?\d{1,3}""")
    private val yearPattern = Regex("""\b(19|20)\d{2}\b""")

    private fun classifyFolder(
        context: Context,
        files: List<File>
    ): FolderType {
        if (files.isEmpty()) return FolderType.EMPTY

        val m4bFiles = files.filter { it.extension.equals("m4b", ignoreCase = true) }
        val m4bCount = m4bFiles.size

        if (m4bCount > 0 && m4bCount == files.size) {
            if (m4bCount == 1) {
                val result = M4bClassifier.classify(
                    context = context,
                    uri = Uri.fromFile(m4bFiles[0]),
                    fileName = m4bFiles[0].name,
                    siblingM4bCount = 1
                )
                return if (result.isPart) FolderType.COLLECTION else FolderType.BOOK
            } else {
                val partVotes = m4bFiles.count { file ->
                    M4bClassifier.classify(
                        context = context,
                        uri = Uri.fromFile(file),
                        fileName = file.name,
                        siblingM4bCount = m4bCount
                    ).isPart
                }
                return if (partVotes >= m4bCount / 2 + 1) FolderType.BOOK else FolderType.COLLECTION
            }
        }

        if (m4bCount == 1) return FolderType.COLLECTION

        if (files.size == 1) {
            val file = files.first()
            val looksPart = partPattern.containsMatchIn(file.name.lowercase()) &&
                    !yearPattern.containsMatchIn(file.name)
            if (looksPart) return FolderType.COLLECTION

            return if (isLongAudio(context, Uri.fromFile(file))) FolderType.BOOK else FolderType.COLLECTION
        }

        val partCount = files.count { file ->
            val lower = file.name.lowercase()
            partPattern.containsMatchIn(lower) && !yearPattern.containsMatchIn(lower)
        }
        return if (partCount >= files.size / 2) FolderType.BOOK else FolderType.COLLECTION
    }

    private fun isLongAudio(context: Context, uri: Uri): Boolean {
        return try {
            val mmr = android.media.MediaMetadataRetriever()
            mmr.setDataSource(context, uri)
            val ms = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            mmr.release()
            ms > 30 * 60 * 1000L
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun processDirectory(dir: File, parentCollectionId: Long? = null) {
        val allChildren = dir.listFiles()?.toList() ?: return
        val audioFiles = allChildren.filter { isAudioFile(it) }.sortedBy { it.name.lowercase() }
        val subDirs = allChildren.filter { it.isDirectory }

        val folderType = classifyFolder(context, audioFiles)

        if (folderType == FolderType.BOOK) {
            addBook(dir, audioFiles, parentCollectionId)
            for (subDir in subDirs) {
                processDirectory(subDir, parentCollectionId)
            }
            return
        }

        if (subDirs.isNotEmpty()) {
            val currentCollectionId = if (parentCollectionId == null && dir.absolutePath.endsWith("Audiobooks")) {
                // Don't create a collection for the root scan folder if it's named "Audiobooks"
                null
            } else {
                getOrCreateCollection(dir, parentCollectionId)
            }

            for (subDir in subDirs) {
                processDirectory(subDir, currentCollectionId)
            }
        }
    }

    private suspend fun getOrCreateCollection(dir: File, parentCollectionId: Long?): Long {
        val existing = repository.getCollectionByPathSync(dir.absolutePath)
        if (existing != null) return existing.id
        
        return repository.insertCollection(CollectionEntity(
            name = dir.name,
            path = dir.absolutePath,
            parentCollectionId = parentCollectionId
        ))
    }

    private fun addBook(dir: File, audioFiles: List<File>, collectionId: Long? = null) {
        ioScope.launch {
            val audioBookId = floor(Math.random() * 9000000000L).toLong() + 1000000000L
            var bookTitle = dir.name
            var bookAuthor = ""
            var bookYear = ""
            var bookGenre = ""
            var bookNarrator = ""
            var bookImageUrl = ""
            var firstTrackInfo: MediaInfo? = null

            var globalIndex = 0
            for (file in audioFiles) {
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
                    for (chapter in info.chapters) {
                        repository.insertAudioFile(AudioBookFileEntity(
                            id = 0,
                            audioBookId = audioBookId,
                            index = globalIndex++,
                            path = file.absolutePath,
                            name = chapter.title ?: "Chapter $globalIndex",
                            durationInSecs = chapter.durationMs / 1000f,
                            elapsedSeconds = 0F,
                            startTimeMs = chapter.startTimeMs,
                            size = file.length() / 1024 / 1024
                        ))
                    }
                } else {
                    repository.insertAudioFile(AudioBookFileEntity(
                        id = 0,
                        audioBookId = audioBookId,
                        index = globalIndex++,
                        path = file.absolutePath,
                        name = info.title ?: file.name.substringBeforeLast("."),
                        durationInSecs = info.durationUs / 1000000f,
                        elapsedSeconds = 0F,
                        startTimeMs = 0,
                        size = file.length() / 1024 / 1024
                    ))
                }
            }

            repository.insertAudioBook(AudioBookEntity(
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
            ))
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
