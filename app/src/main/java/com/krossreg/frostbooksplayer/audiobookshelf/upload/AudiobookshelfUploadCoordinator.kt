package com.krossreg.frostbooksplayer.audiobookshelf.upload

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.InputMerger
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.krossreg.frostbooksplayer.MainActivity
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsLibraryFolderDto
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsUploadFile
import com.krossreg.frostbooksplayer.audiobookshelf.api.AbsUploadRequest
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.AudiobookshelfCatalogRepository
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.MediaAvailability
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException

data class AbsUploadDestination(
    val profileId: String,
    val libraryId: String,
    val libraryName: String,
    val folderId: String,
    val folderName: String,
)

data class AbsBatchUploadBook(
    val audioBookId: Long,
    val title: String,
    val author: String,
    val series: String = "",
)

data class AbsBatchUploadHandle(
    val batchId: UUID,
    val uniqueWorkName: String,
    val workIds: List<UUID>,
    val bookTitles: List<String>,
)

interface AudiobookshelfUploadCoordinator {
    suspend fun destinations(): List<AbsUploadDestination>

    fun enqueue(
        sourceUri: Uri,
        sourceIsTree: Boolean,
        destination: AbsUploadDestination,
        title: String,
        author: String,
        series: String,
    ): UUID

    fun enqueueBatch(
        books: List<AbsBatchUploadBook>,
        destination: AbsUploadDestination,
    ): AbsBatchUploadHandle

    fun cancelAll(profileId: String)
}

/**
 * Each upload worker is fully described by its own inputData. For chained batch
 * uploads the default OverwritingInputMerger would merge the previous worker's
 * OUTPUT over this worker's INPUT, so any shared key silently relabels the next
 * book; this merger keeps exactly the WorkSpec's own input.
 */
class IsolatedInputMerger : InputMerger() {
    override fun merge(inputs: List<Data>): Data = inputs.firstOrNull() ?: Data.EMPTY
}

class DefaultAudiobookshelfUploadCoordinator(
    private val context: Context,
    private val connection: AudiobookshelfConnectionRepository,
    private val api: AudiobookshelfApi,
) : AudiobookshelfUploadCoordinator {
    override suspend fun destinations(): List<AbsUploadDestination> {
        val profile = connection.activeProfile()
            ?: throw IllegalStateException("Connect Audiobookshelf in Settings first")
        val libraries = connection.authorized { api.libraries(it) }.libraries
            ?: throw IOException("Audiobookshelf returned a malformed library response")
        return libraries
            .filter { it.mediaType.equals("book", ignoreCase = true) }
            .sortedWith(compareBy({ it.displayOrder }, { it.name.lowercase(Locale.getDefault()) }))
            .flatMap { library ->
                library.folders.orEmpty().map { folder ->
                    AbsUploadDestination(
                        profileId = profile.id,
                        libraryId = library.id,
                        libraryName = library.name,
                        folderId = folder.id,
                        folderName = folder.displayLabel(),
                    )
                }
            }
    }

    override fun enqueue(
        sourceUri: Uri,
        sourceIsTree: Boolean,
        destination: AbsUploadDestination,
        title: String,
        author: String,
        series: String,
    ): UUID {
        val input = Data.Builder()
            .putString(PROFILE_ID, destination.profileId)
            .putString(SOURCE_URI, sourceUri.toString())
            .putBoolean(SOURCE_IS_TREE, sourceIsTree)
            .putString(LIBRARY_ID, destination.libraryId)
            .putString(FOLDER_ID, destination.folderId)
            .putString(TITLE, title)
            .putString(AUTHOR, author)
            .putString(SERIES, series)
            .build()
        val request = OneTimeWorkRequestBuilder<AudiobookshelfUploadWorker>()
            .setInputData(input)
            .setInputMerger(IsolatedInputMerger::class.java)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag("abs-upload-profile-${destination.profileId}")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "abs-upload-${request.id}",
            ExistingWorkPolicy.KEEP,
            request,
        )
        return request.id
    }

    override fun enqueueBatch(
        books: List<AbsBatchUploadBook>,
        destination: AbsUploadDestination,
    ): AbsBatchUploadHandle {
        require(books.isNotEmpty()) { "The selected collection contains no local audiobooks" }
        val batchId = UUID.randomUUID()
        val uniqueWorkName = "abs-upload-batch-$batchId"
        val requests = books.mapIndexed { index, book ->
            OneTimeWorkRequestBuilder<AudiobookshelfUploadWorker>()
                .setInputData(
                    baseInput(destination, book.title, book.author, book.series)
                        .putLong(AUDIOBOOK_ID, book.audioBookId)
                        .putBoolean(BATCH_MODE, true)
                        .putInt(BATCH_INDEX, index)
                        .putInt(BATCH_SIZE, books.size)
                        .putBoolean(SYNC_AFTER_UPLOAD, index == books.lastIndex)
                        .build(),
                )
                .setInputMerger(IsolatedInputMerger::class.java)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .addTag("abs-upload-profile-${destination.profileId}")
                .addTag("abs-upload-batch-$batchId")
                .build()
        }
        val manager = WorkManager.getInstance(context)
        var continuation = manager.beginUniqueWork(
            uniqueWorkName,
            ExistingWorkPolicy.KEEP,
            requests.first(),
        )
        requests.drop(1).forEach { request -> continuation = continuation.then(request) }
        continuation.enqueue()
        return AbsBatchUploadHandle(
            batchId = batchId,
            uniqueWorkName = uniqueWorkName,
            workIds = requests.map { it.id },
            bookTitles = books.map { it.title },
        )
    }

    override fun cancelAll(profileId: String) {
        WorkManager.getInstance(context).cancelAllWorkByTag("abs-upload-profile-$profileId")
    }

    companion object {
        const val PROFILE_ID = "profile_id"
        const val SOURCE_URI = "source_uri"
        const val SOURCE_IS_TREE = "source_is_tree"
        const val AUDIOBOOK_ID = "audiobook_id"
        const val LIBRARY_ID = "library_id"
        const val FOLDER_ID = "folder_id"
        const val TITLE = "title"
        const val AUTHOR = "author"
        const val SERIES = "series"
        const val BATCH_MODE = "batch_mode"
        const val BATCH_INDEX = "batch_index"
        const val BATCH_SIZE = "batch_size"
        const val SYNC_AFTER_UPLOAD = "sync_after_upload"
    }

    private fun baseInput(
        destination: AbsUploadDestination,
        title: String,
        author: String,
        series: String,
    ): Data.Builder = Data.Builder()
        .putString(PROFILE_ID, destination.profileId)
        .putString(LIBRARY_ID, destination.libraryId)
        .putString(FOLDER_ID, destination.folderId)
        .putString(TITLE, title)
        .putString(AUTHOR, author)
        .putString(SERIES, series)
}

class AudiobookshelfUploadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    private val dependencies = EntryPointAccessors.fromApplication(
        appContext,
        AudiobookshelfUploadEntryPoint::class.java,
    )
    private var lastPublishedPercent = -1
    private var lastProgressPublishedAt = 0L

    override suspend fun doWork(): Result {
        val profileId = inputData.getString(DefaultAudiobookshelfUploadCoordinator.PROFILE_ID)
            ?: return Result.failure(errorData("Missing Audiobookshelf profile"))
        val title = inputData.getString(DefaultAudiobookshelfUploadCoordinator.TITLE).orEmpty().trim()
        val author = inputData.getString(DefaultAudiobookshelfUploadCoordinator.AUTHOR).orEmpty().trim()
        val series = inputData.getString(DefaultAudiobookshelfUploadCoordinator.SERIES).orEmpty().trim()
        val libraryId = inputData.getString(DefaultAudiobookshelfUploadCoordinator.LIBRARY_ID).orEmpty()
        val folderId = inputData.getString(DefaultAudiobookshelfUploadCoordinator.FOLDER_ID).orEmpty()
        val batchIndex = inputData.getInt(DefaultAudiobookshelfUploadCoordinator.BATCH_INDEX, 0)
        val batchSize = inputData.getInt(DefaultAudiobookshelfUploadCoordinator.BATCH_SIZE, 1).coerceAtLeast(1)
        if (title.isBlank() || libraryId.isBlank() || folderId.isBlank()) {
            return Result.failure(errorData("Upload details are incomplete"))
        }

        setProgress(workDataOf(PROGRESS_TITLE to title, PROGRESS_PERCENT to 0))
        runCatching { setForeground(foregroundInfo(title, "Preparing files", batchIndex, batchSize)) }
        return try {
            val audioBookId = inputData.getLong(
                DefaultAudiobookshelfUploadCoordinator.AUDIOBOOK_ID,
                Long.MIN_VALUE,
            )
            val files: List<AbsUploadFile> = if (audioBookId != Long.MIN_VALUE) {
                collectBookFiles(audioBookId, title, author, series)
            } else {
                val sourceUri = inputData.getString(DefaultAudiobookshelfUploadCoordinator.SOURCE_URI)
                    ?.let(Uri::parse)
                    ?: throw IOException("Missing upload source")
                collectFiles(
                    sourceUri,
                    inputData.getBoolean(DefaultAudiobookshelfUploadCoordinator.SOURCE_IS_TREE, false),
                ).map(::documentUploadFile)
            }
            val active = dependencies.connection().activeProfile()
            if (active?.id != profileId) throw IOException("The Audiobookshelf connection changed before upload")
            val totalBytes = files.map { it.contentLength }
                .takeIf { lengths -> lengths.all { it != null && it >= 0L } }
                ?.sumOf { it!! }
                ?: -1L
            publishUploadProgress(title, 0L, totalBytes, batchIndex, batchSize, true)
            dependencies.connection().authorized { config ->
                dependencies.api().upload(
                    config,
                    AbsUploadRequest(
                        title = title,
                        author = author,
                        series = series,
                        libraryId = libraryId,
                        folderId = folderId,
                        files = files,
                        onProgress = { uploadedBytes, totalBytes ->
                            publishUploadProgress(
                                title,
                                uploadedBytes,
                                totalBytes,
                                batchIndex,
                                batchSize,
                            )
                        },
                    ),
                )
            }
            refreshCatalogIfRequested()
            // Output keys must never collide with the input keys (TITLE, AUTHOR, ...).
            // Chained workers merge the previous worker's OUTPUT over their own INPUT
            // with OverwritingInputMerger, so a colliding key like "title" would
            // relabel every later book in the batch as the first book.
            Result.success(workDataOf(OUT_TITLE to title, "file_count" to files.size))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (inputData.getBoolean(DefaultAudiobookshelfUploadCoordinator.BATCH_MODE, false)) {
                refreshCatalogIfRequested()
                Result.success(
                    workDataOf(
                        OUT_TITLE to title,
                        "error" to (error.message ?: "Audiobookshelf upload failed").take(500),
                    ),
                )
            } else {
                Result.failure(errorData(error.message ?: "Audiobookshelf upload failed"))
            }
        }
    }

    private suspend fun refreshCatalogIfRequested() {
        if (!inputData.getBoolean(DefaultAudiobookshelfUploadCoordinator.SYNC_AFTER_UPLOAD, true)) return
        runCatching { setForeground(foregroundInfo("Audiobookshelf library", "Refreshing library", 0, 1)) }
        runCatching { dependencies.catalog().sync() }
    }

    private suspend fun collectBookFiles(
        audioBookId: Long,
        title: String,
        author: String,
        series: String,
    ): List<AbsUploadFile> {
        val item = dependencies.database().getAudioBookDao().getAudioBookSync(audioBookId)
            ?: throw IOException("The local audiobook is no longer in the library")
        if (item.book.origin != MediaOrigin.LOCAL || item.book.availability != MediaAvailability.ON_DEVICE) {
            throw IOException("The audiobook is no longer available locally")
        }
        val physicalFiles = item.bookFiles.distinctBy { it.path }.mapNotNull { file ->
            val document = DocumentFile.fromSingleUri(applicationContext, Uri.parse(file.path))
                ?.takeIf { it.isFile && it.canRead() }
                ?: return@mapNotNull null
            // Never use AudioBookFileEntity.size here: the scanner stores it in whole
            // megabytes, while the multipart part length must be exact bytes — a
            // mismatched fixed length aborts the request mid-stream. Resolve the
            // document's real length instead (provider SIZE, then stat fallback).
            documentUploadFile(document)
        }
        if (physicalFiles.isEmpty()) throw IOException("The selected book contains no readable files")
        if (physicalFiles.none { it.filename.extension() in AUDIO_EXTENSIONS }) {
            throw IOException("The selected book contains no supported audiobook files")
        }
        val duplicateNames = physicalFiles
            .groupBy { it.filename.lowercase(Locale.ROOT) }
            .filterValues { it.size > 1 }
            .keys
        if (duplicateNames.isNotEmpty()) {
            throw IOException("The audiobook contains duplicate file names: ${duplicateNames.first()}")
        }
        return physicalFiles + metadataFiles(item, title, author, series)
    }

    private fun metadataFiles(
        item: AudioBookAndFiles,
        title: String,
        author: String,
        series: String,
    ): List<AbsUploadFile> = buildList {
        val opf = buildAbsMetadataOpf(
            AbsLocalUploadMetadata(
                audioBookId = item.book.audioBookId,
                title = title,
                author = author,
                narrator = item.book.narrator.trim(),
                publishedYear = item.book.year.trim(),
                genres = item.book.genre.trim(),
                series = series,
            ),
        )
        add(
            AbsUploadFile(
                filename = "metadata.opf",
                contentType = "application/oebps-package+xml",
                contentLength = opf.size.toLong(),
                openStream = { ByteArrayInputStream(opf) },
            ),
        )
        item.book.narrator.trim().takeIf(String::isNotBlank)?.let { narrator ->
            val reader = narrator.toByteArray(Charsets.UTF_8)
            add(
                AbsUploadFile(
                    filename = "reader.txt",
                    contentType = "text/plain; charset=utf-8",
                    contentLength = reader.size.toLong(),
                    openStream = { ByteArrayInputStream(reader) },
                ),
            )
        }
        artworkUploadFile(item)?.let(::add)
    }

    private fun artworkUploadFile(item: AudioBookAndFiles): AbsUploadFile? {
        val inline = item.book.image.takeIf { it.isNotEmpty() }
        if (inline != null) {
            val format = artworkFormat(inline, item.book.imageURL)
            return AbsUploadFile(
                filename = "cover.${format.extension}",
                contentType = format.contentType,
                contentLength = inline.size.toLong(),
                openStream = { ByteArrayInputStream(inline) },
            )
        }

        val location = item.book.imageURL.trim().takeIf(String::isNotBlank) ?: return null
        if (location.startsWith("http://", true) || location.startsWith("https://", true)) return null
        if (location.startsWith("content://", true)) {
            val document = DocumentFile.fromSingleUri(applicationContext, Uri.parse(location))
                ?.takeIf { it.isFile && it.canRead() }
                ?: return null
            val knownLength = documentLength(document)
            if (knownLength == null) {
                val bytes = readBoundedArtwork(document.uri) ?: return null
                val format = artworkFormat(bytes, document.name.orEmpty())
                return AbsUploadFile(
                    filename = "cover.${format.extension}",
                    contentType = format.contentType,
                    contentLength = bytes.size.toLong(),
                    openStream = { ByteArrayInputStream(bytes) },
                )
            }
            val format = artworkFormat(null, document.name.orEmpty())
            return AbsUploadFile(
                filename = "cover.${format.extension}",
                contentType = applicationContext.contentResolver.getType(document.uri) ?: format.contentType,
                contentLength = knownLength,
                openStream = {
                    applicationContext.contentResolver.openInputStream(document.uri)
                        ?: throw IOException("Cannot read audiobook cover")
                },
            )
        }

        val artworkPath = if (location.startsWith("file://", true)) Uri.parse(location).path else location
        val artworkFile = artworkPath?.let(::File)?.takeIf { it.isFile } ?: return null
        val format = artworkFormat(null, artworkFile.name)
        return AbsUploadFile(
            filename = "cover.${format.extension}",
            contentType = format.contentType,
            contentLength = artworkFile.length(),
            openStream = { FileInputStream(artworkFile) },
        )
    }

    private fun readBoundedArtwork(uri: Uri): ByteArray? = runCatching {
        applicationContext.contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (output.size() + read > MAX_ARTWORK_BYTES) return@use null
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        }
    }.getOrNull()

    private fun documentUploadFile(document: DocumentFile, knownLength: Long? = null): AbsUploadFile =
        AbsUploadFile(
            filename = document.name ?: "book-file",
            contentType = applicationContext.contentResolver.getType(document.uri),
            contentLength = knownLength ?: documentLength(document),
            openStream = {
                applicationContext.contentResolver.openInputStream(document.uri)
                    ?: throw IOException("Cannot read ${document.name ?: "selected file"}")
            },
        )

    private fun documentLength(document: DocumentFile): Long? =
        document.length().takeIf { it > 0L }
            ?: runCatching {
                applicationContext.contentResolver.openAssetFileDescriptor(document.uri, "r")
                    ?.use { descriptor -> descriptor.length.takeIf { it > 0L } }
            }.getOrNull()

    @Synchronized
    private fun publishUploadProgress(
        title: String,
        uploadedBytes: Long,
        totalBytes: Long,
        batchIndex: Int,
        batchSize: Int,
        force: Boolean = false,
    ) {
        val reportedBytes = if (totalBytes > 0L) {
            uploadedBytes.coerceIn(0L, totalBytes)
        } else {
            uploadedBytes.coerceAtLeast(0L)
        }
        val percent = if (totalBytes > 0L) {
            ((reportedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val now = System.currentTimeMillis()
        if (!force && percent == lastPublishedPercent && now - lastProgressPublishedAt < 1_000L) return
        lastPublishedPercent = percent
        lastProgressPublishedAt = now
        setProgressAsync(
            workDataOf(
                PROGRESS_TITLE to title,
                PROGRESS_PERCENT to percent,
                PROGRESS_BYTES to reportedBytes,
                PROGRESS_TOTAL_BYTES to totalBytes,
            ),
        )
        val byteProgress = if (totalBytes > 0L) {
            "${Formatter.formatShortFileSize(applicationContext, reportedBytes)} / " +
                Formatter.formatShortFileSize(applicationContext, totalBytes)
        } else {
            "Uploading"
        }
        setForegroundAsync(
            foregroundInfo(
                title = title,
                text = "$percent% · $byteProgress",
                batchIndex = batchIndex,
                batchSize = batchSize,
                progressPercent = percent,
            ),
        )
    }

    private fun collectFiles(sourceUri: Uri, isTree: Boolean): List<DocumentFile> {
        val source = if (isTree) {
            DocumentFile.fromTreeUri(applicationContext, sourceUri)
        } else {
            DocumentFile.fromSingleUri(applicationContext, sourceUri)
        } ?: throw IOException("The selected book is no longer available")

        val files = if (!isTree) {
            listOf(source).filter { it.isFile && it.canRead() }
        } else {
            buildList {
                val pending = ArrayDeque<DocumentFile>()
                pending.add(source)
                while (pending.isNotEmpty()) {
                    pending.removeFirst().listFiles()
                        .sortedBy { it.name.orEmpty().lowercase(Locale.getDefault()) }
                        .forEach { child ->
                            val name = child.name.orEmpty()
                            if (name.startsWith('.') || name == "@eaDir" || name.hasTemporaryExtension()) {
                                return@forEach
                            }
                            when {
                                child.isDirectory -> pending.add(child)
                                child.isFile && child.canRead() -> add(child)
                            }
                        }
                }
            }
        }
        return validateFiles(files)
    }

    private fun validateFiles(files: List<DocumentFile>): List<DocumentFile> {
        if (files.isEmpty()) throw IOException("The selected book contains no readable files")
        if (files.none { it.name.orEmpty().extension() in AUDIO_EXTENSIONS }) {
            throw IOException("The selected book contains no supported audiobook files")
        }
        val duplicates = files.groupBy { it.name.orEmpty().lowercase(Locale.ROOT) }
            .filterValues { it.size > 1 }
            .keys
        if (duplicates.isNotEmpty()) {
            throw IOException("Nested folders contain duplicate file names: ${duplicates.first()}")
        }
        return files
    }

    private fun foregroundInfo(
        title: String,
        text: String,
        batchIndex: Int,
        batchSize: Int,
        progressPercent: Int? = null,
    ): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Audiobookshelf uploads", NotificationManager.IMPORTANCE_LOW),
        )
        val intent = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(
                if (batchSize > 1) "$text · Book ${batchIndex + 1} of $batchSize" else text,
            )
            .setSubText("FrostBooks upload")
            .setProgress(100, progressPercent ?: 0, progressPercent == null)
            .setOngoing(true)
            .setContentIntent(intent)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Fixed id deliberately distinct from the download coordinator's 4412 so a
            // hash collision can never make uploads and downloads fight over one slot.
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun errorData(message: String) = workDataOf("error" to message.take(500))

    private fun String.extension(): String = substringAfterLast('.', "").lowercase(Locale.ROOT)

    private fun String.hasTemporaryExtension(): Boolean = TEMPORARY_EXTENSIONS.any { endsWith(it, true) }

    private fun artworkFormat(bytes: ByteArray?, name: String): ArtworkFormat = when {
        bytes?.startsWith(0x89, 0x50, 0x4E, 0x47) == true || name.endsWith(".png", true) ->
            ArtworkFormat("png", "image/png")
        bytes?.isWebp() == true || name.endsWith(".webp", true) ->
            ArtworkFormat("webp", "image/webp")
        else -> ArtworkFormat("jpg", "image/jpeg")
    }

    private fun ByteArray.startsWith(vararg expected: Int): Boolean =
        size >= expected.size && expected.indices.all { this[it].toInt() and 0xFF == expected[it] }

    private fun ByteArray.isWebp(): Boolean =
        size >= 12 &&
            copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
            copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP"

    companion object {
        const val PROGRESS_TITLE = "upload_title"
        const val PROGRESS_PERCENT = "upload_percent"
        const val PROGRESS_BYTES = "upload_bytes"
        const val PROGRESS_TOTAL_BYTES = "upload_total_bytes"

        /** Output copy of the uploaded book's title (distinct from the TITLE input key). */
        const val OUT_TITLE = "uploaded_title"
        private const val MAX_ARTWORK_BYTES = 20 * 1024 * 1024
        private const val CHANNEL_ID = "audiobookshelf-uploads"
        private const val NOTIFICATION_ID = 4413
        private val AUDIO_EXTENSIONS = setOf(
            "m4b", "mp3", "m4a", "flac", "opus", "ogg", "oga", "mp4", "aac", "wma",
            "aiff", "aif", "wav", "webm", "webma", "mka", "awb", "caf", "mpeg", "mpg",
        )
        private val TEMPORARY_EXTENSIONS = setOf(
            ".part", ".tmp", ".crdownload", ".download", ".bak", ".old", ".temp", ".tempfile",
            ".tempfile~",
        )
    }
}

private data class ArtworkFormat(
    val extension: String,
    val contentType: String,
)

private fun AbsLibraryFolderDto.displayLabel(): String =
    (fullPath ?: path)?.takeIf(String::isNotBlank) ?: displayName

@EntryPoint
@InstallIn(SingletonComponent::class)
interface AudiobookshelfUploadEntryPoint {
    fun api(): AudiobookshelfApi
    fun connection(): AudiobookshelfConnectionRepository
    fun catalog(): AudiobookshelfCatalogRepository
    fun database(): AudioDatabase
}
