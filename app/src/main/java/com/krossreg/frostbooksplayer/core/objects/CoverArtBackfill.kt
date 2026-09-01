package com.krossreg.frostbooksplayer.core.objects

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.krossreg.frostbooksplayer.core.CoverApi
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.toAudioBookAndFiles
import com.krossreg.frostbooksplayer.utils.SquareCoverArt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.ag2s.epublib.domain.MediaTypes
import me.ag2s.epublib.domain.Resource
import me.ag2s.epublib.epub.EpubReader
import java.io.File

/** Converts imported artwork and provides an explicit debug-only forced rebuild path. */
object CoverArtBackfill {
    private const val TAG = "CoverArtBackfill"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rebuildMutex = Mutex()

    data class Result(
        val regenerated: Int,
        val skipped: Int,
        val clearedCollectionCovers: Int,
    )

    fun start(context: Context, database: AudioDatabase) {
        scope.launch {
            val result = run(context, database, overwrite = false)
            val remaining = runCatching {
                database.getAudioBookDao().getInlineArtworkCount()
            }.getOrElse { error ->
                Log.w(TAG, "Could not verify inline artwork after migration", error)
                -1
            }
            Log.i(
                TAG,
                "Artwork migration finished: processed=${result.regenerated}, " +
                    "skipped=${result.skipped}, inlineRemaining=$remaining, " +
                    "collectionCoversCleared=${result.clearedCollectionCovers}",
            )
        }
    }

    suspend fun run(
        context: Context,
        database: AudioDatabase,
        overwrite: Boolean,
    ): Result = withContext(Dispatchers.IO) {
        rebuildMutex.withLock {
            var regenerated = 0
            var skipped = 0
            var clearedCollectionCovers = 0
            val outputDirectory = File(context.filesDir, "square_covers")
            val sourceDirectory = File(context.filesDir, "cover_sources")

            try {
                val audiobookDao = database.getAudioBookDao()
                clearedCollectionCovers = database.getCollectionDao().clearDerivedCoverArt()
                val inlineArtworkIds = audiobookDao.getBookIdsWithInlineArtwork().toSet()

                // Load legacy BLOBs one book at a time. A single SELECT * over a large library
                // was itself capable of exhausting the heap before the backfill could clear it.
                inlineArtworkIds.forEach { audioBookId ->
                    val joined = audiobookDao.getAudioBookSync(audioBookId)
                    if (joined == null) {
                        skipped++
                        return@forEach
                    }
                    val book = joined.book
                    if (!overwrite && book.imageURL.isGeneratedSquare()) {
                        audiobookDao.updateImage(
                            audioBookId = book.audioBookId,
                            image = ByteArray(0),
                            imageURL = book.imageURL,
                        )
                        regenerated++
                        return@forEach
                    }

                    val archive = File(sourceDirectory, "audiobook_${book.audioBookId}.original")
                    val source = when {
                        archive.isFile -> archive.readBytes()
                        !book.imageURL.isGeneratedSquare() && book.image.isNotEmpty() -> book.image
                        !book.imageURL.isGeneratedSquare() -> book.imageURL.asLocalFile()?.readBytes()
                        else -> recoverAudiobookArtwork(context, joined)
                    }
                    if (source == null) {
                        skipped++
                        return@forEach
                    }

                    val currentGenerated = book.imageURL.asGeneratedFile()
                    val destination = currentGenerated ?: File(
                        outputDirectory,
                        "audiobook_${book.audioBookId}_${SquareCoverArt.FILE_VERSION}.jpg",
                    )
                    val generated = SquareCoverArt.generateIfNeeded(source, destination, archive)
                    if (generated == null) {
                        skipped++
                        return@forEach
                    }

                    audiobookDao.updateImage(
                        audioBookId = book.audioBookId,
                        image = ByteArray(0),
                        imageURL = generated.file.absolutePath,
                    )
                    regenerated++
                }

                // Books that were already path-backed still receive square-cover normalization,
                // but this lightweight projection never reads the image column.
                audiobookDao.getLibraryBooksSync().forEach { lightweight ->
                    val joined = lightweight.toAudioBookAndFiles()
                    val book = joined.book
                    if (book.audioBookId in inlineArtworkIds) return@forEach
                    if (!overwrite && book.imageURL.isGeneratedSquare()) return@forEach

                    val archive = File(sourceDirectory, "audiobook_${book.audioBookId}.original")
                    val source = when {
                        archive.isFile -> archive.readBytes()
                        !book.imageURL.isGeneratedSquare() -> book.imageURL.asLocalFile()?.readBytes()
                        else -> recoverAudiobookArtwork(context, joined)
                    }
                    if (source == null) {
                        skipped++
                        return@forEach
                    }

                    val currentGenerated = book.imageURL.asGeneratedFile()
                    val destination = currentGenerated ?: File(
                        outputDirectory,
                        "audiobook_${book.audioBookId}_${SquareCoverArt.FILE_VERSION}.jpg",
                    )
                    val generated = SquareCoverArt.generateIfNeeded(source, destination, archive)
                    if (generated == null) {
                        skipped++
                        return@forEach
                    }
                    audiobookDao.updateImage(
                        audioBookId = book.audioBookId,
                        image = ByteArray(0),
                        imageURL = generated.file.absolutePath,
                    )
                    regenerated++
                }

                database.getEbookDao().getAllEbooks().first().forEach { ebook ->
                    if (!overwrite && ebook.coverPath.isGeneratedSquare()) return@forEach

                    val stableKey = Integer.toUnsignedString(ebook.path.hashCode(), 16)
                    val archive = File(sourceDirectory, "ebook_$stableKey.original")
                    val source = when {
                        archive.isFile -> archive.readBytes()
                        !ebook.coverPath.isGeneratedSquare() -> ebook.coverPath.asLocalFile()?.readBytes()
                        else -> recoverEbookArtwork(context, ebook)
                    }
                    if (source == null) {
                        skipped++
                        return@forEach
                    }

                    val currentGenerated = ebook.coverPath.asGeneratedFile()
                    val destination = currentGenerated ?: File(
                        outputDirectory,
                        "ebook_${ebook.ebookId}_${SquareCoverArt.FILE_VERSION}.jpg",
                    )
                    val generated = SquareCoverArt.generateIfNeeded(source, destination, archive)
                    if (generated == null) {
                        skipped++
                        return@forEach
                    }
                    database.getEbookDao().updateEbook(
                        ebook.copy(coverPath = generated.file.absolutePath),
                    )
                    regenerated++
                }
            } catch (error: Exception) {
                Log.w(TAG, "Could not finish square-cover backfill", error)
            }

            Result(
                regenerated = regenerated,
                skipped = skipped,
                clearedCollectionCovers = clearedCollectionCovers,
            )
        }
    }

    private fun recoverAudiobookArtwork(
        context: Context,
        joined: AudioBookAndFiles,
    ): ByteArray? {
        joined.bookFiles.forEach { track ->
            val retriever = MediaMetadataRetriever()
            try {
                if (track.path.startsWith("content://") || track.path.startsWith("file://")) {
                    retriever.setDataSource(context, Uri.parse(track.path))
                } else {
                    retriever.setDataSource(track.path)
                }
                retriever.embeddedPicture?.takeIf { it.isNotEmpty() }?.let { return it }
            } catch (_: Exception) {
                // Try the next physical track; artwork is commonly present only in one file.
            } finally {
                retriever.release()
            }
        }
        // Web-derived artwork imported before source archiving can usually be recovered
        // from CoverApi's disk cache; network lookup is its existing fallback.
        return joined.book.name.takeIf { it.isNotBlank() }
            ?.let { CoverApi(context).getBookCoverImageBytes(it, joined.book.author) }
    }

    private fun recoverEbookArtwork(context: Context, ebook: EbookEntity): ByteArray? {
        return try {
            val uri = Uri.parse(ebook.path)
            val book = if (uri.scheme != null) {
                context.contentResolver.openInputStream(uri)?.use { EpubReader().readEpub(it) }
            } else {
                File(ebook.path).inputStream().use { EpubReader().readEpub(it) }
            } ?: return null

            val resources = book.resources.all
            fun Resource.isBitmap() = MediaTypes.isBitmapImage(mediaType)
            val cover = book.coverImage?.takeIf { it.isBitmap() }
                ?: resources.firstOrNull { resource ->
                    resource.isBitmap() && resource.properties.orEmpty()
                        .split(Regex("\\s+"))
                        .any { it.equals("cover-image", ignoreCase = true) }
                }
                ?: resources.firstOrNull { resource ->
                    resource.isBitmap() && listOf(resource.id, resource.href, resource.title)
                        .filterNotNull()
                        .any { it.contains("cover", ignoreCase = true) }
                }
            cover?.data
        } catch (_: Exception) {
            null
        }
    }

    private fun String.isGeneratedSquare(): Boolean =
        contains("_${SquareCoverArt.FILE_VERSION}.") && asLocalFile()?.isFile == true

    private fun String.asGeneratedFile(): File? =
        takeIf { it.isGeneratedSquare() }?.asLocalFile()

    private fun String.asLocalFile(): File? {
        if (isBlank() || startsWith("http://") || startsWith("https://")) return null
        val path = if (startsWith("file://")) Uri.parse(this).path else this
        return path?.let(::File)?.takeIf { it.isFile }
    }
}
