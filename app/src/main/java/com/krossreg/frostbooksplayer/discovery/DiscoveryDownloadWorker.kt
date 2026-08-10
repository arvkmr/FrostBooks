package com.krossreg.frostbooksplayer.discovery

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.CoverArtBackfill
import com.krossreg.frostbooksplayer.core.EbookScanner
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.EbookDao
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

class DiscoveryDownloadWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val request = DownloadRequest.from(inputData) ?: return@withContext Result.failure(
            workDataOf(KEY_ERROR to applicationContext.getString(R.string.discover_download_invalid)),
        )
        setForeground(foregroundInfo(request.title, progress = null))

        try {
            val rootUri = request.destinationTreeUri.toUri()
            when (request.type) {
                DiscoverBookType.AUDIOBOOK -> downloadAudiobook(request, rootUri)
                DiscoverBookType.EBOOK -> downloadEbook(request, rootUri)
            }
            updateProgress(request.title, 100)
            importDownload(request.type, rootUri)
            Result.success(workDataOf(KEY_STABLE_ID to request.stableId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val message = error.message?.take(180)
                ?: applicationContext.getString(R.string.discover_download_failed)
            if (runAttemptCount < MAX_RETRIES && error is IOException) {
                Result.retry()
            } else {
                Result.failure(workDataOf(KEY_ERROR to message, KEY_STABLE_ID to request.stableId))
            }
        }
    }

    private suspend fun downloadEbook(request: DownloadRequest, rootTreeUri: Uri): Uri {
        val rootDocument = rootDocument(rootTreeUri)
        var fileName = request.fileName
        var suffix = 0
        while (true) {
            val existing = findChild(rootTreeUri, rootDocument, fileName) ?: break
            if (existing.size > 0L && hasZipHeader(existing.uri)) return existing.uri
            suffix++
            fileName = suffixedFileName(request.fileName, "Project Gutenberg", suffix)
        }
        val document = DocumentsContract.createDocument(
            applicationContext.contentResolver,
            rootDocument,
            EPUB_MIME_TYPE,
            fileName,
        ) ?: throw IOException("Could not create $fileName")

        try {
            val connection = openDownload(request.downloadUrl)
            try {
                val total = connection.contentLengthLong.takeIf { it > 0L }
                connection.inputStream.buffered().use { input ->
                    applicationContext.contentResolver.openOutputStream(document, "w")?.buffered()?.use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var copied = 0L
                        var lastProgress = -1
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            copied += count
                            total?.let { expected ->
                                val currentProgress = ((copied * 100L) / expected).toInt().coerceIn(0, 99)
                                if (currentProgress != lastProgress) {
                                    lastProgress = currentProgress
                                    updateProgress(request.title, currentProgress)
                                }
                            }
                        }
                        if (copied == 0L) throw IOException("The downloaded EPUB was empty")
                    } ?: throw IOException("Could not write $fileName")
                }
            } finally {
                connection.disconnect()
            }
            if (!hasZipHeader(document)) throw IOException("Project Gutenberg did not return a valid EPUB")
            return document
        } catch (error: Exception) {
            deleteDocumentQuietly(document)
            throw error
        }
    }

    private suspend fun downloadAudiobook(request: DownloadRequest, rootTreeUri: Uri): Uri {
        val rootDocument = rootDocument(rootTreeUri)
        val baseFolderName = DiscoveryCatalog.safeFileName(request.fileName)
        var folderName = baseFolderName
        var suffix = 0
        while (true) {
            val existing = findChild(rootTreeUri, rootDocument, folderName) ?: break
            if (existing.mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                when (readDownloadMarker(rootTreeUri, existing.uri)) {
                    MARKER_COMPLETE -> if (containsAudio(rootTreeUri, existing.uri)) return existing.uri
                    MARKER_PARTIAL -> {
                        if (deleteDocument(existing.uri)) break
                    }
                }
            }
            suffix++
            folderName = "$baseFolderName (LibriVox${if (suffix > 1) " $suffix" else ""})"
        }
        val folder = DocumentsContract.createDocument(
            applicationContext.contentResolver,
            rootDocument,
            DocumentsContract.Document.MIME_TYPE_DIR,
            folderName,
        ) ?: throw IOException("Could not create the audiobook folder")

        try {
            val marker = DocumentsContract.createDocument(
                applicationContext.contentResolver,
                folder,
                "text/plain",
                DOWNLOAD_MARKER_FILE,
            ) ?: throw IOException("Could not initialize the audiobook download")
            writeDownloadMarker(marker, MARKER_PARTIAL)
            val connection = openDownload(request.downloadUrl)
            try {
                ZipInputStream(connection.inputStream.buffered()).use { zip ->
                    var entryCount = 0
                    var audioCount = 0
                    var expandedBytes = 0L
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        entryCount++
                        if (entryCount > MAX_ZIP_ENTRIES) throw IOException("Audiobook archive has too many files")
                        val entryName = entry.name.substringAfterLast('/').substringAfterLast('\\')
                        if (!entry.isDirectory && isAudioFile(entryName)) {
                            val safeName = DiscoveryCatalog.safeFileName(entryName)
                            val chapter = DocumentsContract.createDocument(
                                applicationContext.contentResolver,
                                folder,
                                mimeTypeFor(safeName),
                                safeName,
                            ) ?: throw IOException("Could not create $safeName")
                            applicationContext.contentResolver.openOutputStream(chapter, "w")?.buffered()?.use { output ->
                                val buffer = ByteArray(BUFFER_SIZE)
                                while (true) {
                                    val count = zip.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                    expandedBytes += count
                                    if (expandedBytes > MAX_EXPANDED_BYTES) {
                                        throw IOException("Audiobook archive is unexpectedly large")
                                    }
                                }
                            } ?: throw IOException("Could not write $safeName")
                            audioCount++
                            setProgress(workDataOf(KEY_PROGRESS to -1, KEY_CHAPTERS to audioCount))
                            notifyProgress(request.title, progress = null, chapterCount = audioCount)
                        }
                        zip.closeEntry()
                    }
                    if (audioCount == 0) throw IOException("The LibriVox archive contained no audio files")
                }
            } finally {
                connection.disconnect()
            }
            writeDownloadMarker(marker, MARKER_COMPLETE)
            return folder
        } catch (error: Exception) {
            deleteDocumentQuietly(folder)
            throw error
        }
    }

    private suspend fun importDownload(type: DiscoverBookType, rootTreeUri: Uri) {
        importMutex.withLock {
            val entryPoint = EntryPointAccessors.fromApplication(
                applicationContext,
                DiscoveryWorkerEntryPoint::class.java,
            )
            when (type) {
                DiscoverBookType.AUDIOBOOK -> LibraryBuilderSAF(
                    rootTreeUri,
                    applicationContext,
                    entryPoint.repository(),
                ).scan()
                DiscoverBookType.EBOOK -> EbookScanner(
                    rootTreeUri,
                    applicationContext,
                    entryPoint.ebookDao(),
                ).scan()
            }
            CoverArtBackfill.run(applicationContext, entryPoint.database(), overwrite = false)
        }
    }

    private fun rootDocument(treeUri: Uri): Uri {
        val treeId = DocumentsContract.getTreeDocumentId(treeUri)
        return DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
    }

    private fun findChild(treeUri: Uri, parent: Uri, displayName: String): DocumentInfo? {
        val parentId = DocumentsContract.getDocumentId(parent)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        return applicationContext.contentResolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
            ),
            null,
            null,
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == displayName) {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0))
                    return@use DocumentInfo(
                        uri = uri,
                        mimeType = cursor.getString(2).orEmpty(),
                        size = if (cursor.isNull(3)) 0L else cursor.getLong(3),
                    )
                }
            }
            null
        }
    }

    private fun containsAudio(treeUri: Uri, folder: Uri): Boolean {
        val folderId = DocumentsContract.getDocumentId(folder)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, folderId)
        return applicationContext.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                if (isAudioFile(cursor.getString(0).orEmpty()) && !cursor.isNull(1) && cursor.getLong(1) > 0L) {
                    return@use true
                }
            }
            false
        } ?: false
    }

    private fun readDownloadMarker(treeUri: Uri, folder: Uri): String? {
        val marker = findChild(treeUri, folder, DOWNLOAD_MARKER_FILE) ?: return null
        return runCatching {
            applicationContext.contentResolver.openInputStream(marker.uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()?.trim()
    }

    private fun writeDownloadMarker(marker: Uri, value: String) {
        applicationContext.contentResolver.openOutputStream(marker, "w")?.bufferedWriter()?.use { writer ->
            writer.write(value)
        } ?: throw IOException("Could not update the audiobook download state")
    }

    private fun hasZipHeader(uri: Uri): Boolean = runCatching {
        applicationContext.contentResolver.openInputStream(uri)?.use { input ->
            input.read() == 'P'.code && input.read() == 'K'.code
        } == true
    }.getOrDefault(false)

    private fun suffixedFileName(original: String, label: String, suffix: Int): String {
        val dot = original.lastIndexOf('.').takeIf { it > 0 } ?: original.length
        val stem = original.substring(0, dot).take(180).trim()
        val extension = original.substring(dot)
        return "$stem ($label${if (suffix > 1) " $suffix" else ""})$extension"
    }

    private fun openDownload(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = true
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", USER_AGENT)
        val status = connection.responseCode
        if (status !in 200..299) {
            connection.disconnect()
            throw IOException("Download returned HTTP $status")
        }
        return connection
    }

    private fun updateProgress(title: String, progress: Int) {
        setProgressAsync(workDataOf(KEY_PROGRESS to progress))
        notifyProgress(title, progress, chapterCount = null)
    }

    private fun notifyProgress(title: String, progress: Int?, chapterCount: Int?) {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.notify(notificationId, foregroundInfo(title, progress, chapterCount).notification)
    }

    private fun foregroundInfo(
        title: String,
        progress: Int?,
        chapterCount: Int? = null,
    ): ForegroundInfo {
        createNotificationChannel()
        val openIntent = Intent(applicationContext, DiscoverBooksActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val detail = when {
            chapterCount != null -> applicationContext.getString(R.string.discover_extracting_chapters, chapterCount)
            progress != null -> applicationContext.getString(R.string.discover_download_percent, progress)
            else -> applicationContext.getString(R.string.discover_download_preparing)
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(detail)
            .setContentIntent(pendingIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress ?: 0, progress == null)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    private fun createNotificationChannel() {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                applicationContext.getString(R.string.discover_download_channel),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun deleteDocumentQuietly(uri: Uri) {
        deleteDocument(uri)
    }

    private fun deleteDocument(uri: Uri): Boolean = runCatching {
        DocumentsContract.deleteDocument(applicationContext.contentResolver, uri)
    }.getOrDefault(false)

    private fun isAudioFile(name: String): Boolean = AUDIO_EXTENSIONS.any { extension ->
        name.endsWith(extension, ignoreCase = true)
    }

    private fun mimeTypeFor(name: String): String = when {
        name.endsWith(".m4a", true) || name.endsWith(".m4b", true) -> "audio/mp4"
        name.endsWith(".ogg", true) || name.endsWith(".opus", true) -> "audio/ogg"
        name.endsWith(".wav", true) -> "audio/wav"
        else -> "audio/mpeg"
    }

    private val notificationId: Int
        get() = (id.hashCode() and Int.MAX_VALUE).coerceAtLeast(1)

    private data class DocumentInfo(
        val uri: Uri,
        val mimeType: String,
        val size: Long,
    )

    private data class DownloadRequest(
        val stableId: String,
        val title: String,
        val type: DiscoverBookType,
        val downloadUrl: String,
        val fileName: String,
        val destinationTreeUri: String,
    ) {
        companion object {
            fun from(data: Data): DownloadRequest? {
                val stableId = data.getString(KEY_STABLE_ID) ?: return null
                val title = data.getString(KEY_TITLE) ?: return null
                val type = data.getString(KEY_TYPE)?.let { runCatching { DiscoverBookType.valueOf(it) }.getOrNull() }
                    ?: return null
                val downloadUrl = data.getString(KEY_DOWNLOAD_URL) ?: return null
                val fileName = data.getString(KEY_FILE_NAME) ?: return null
                val destinationTreeUri = data.getString(KEY_DESTINATION_URI) ?: return null
                return DownloadRequest(stableId, title, type, downloadUrl, fileName, destinationTreeUri)
            }
        }
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface DiscoveryWorkerEntryPoint {
        fun repository(): AudioRepository
        fun ebookDao(): EbookDao
        fun database(): AudioDatabase
    }

    companion object {
        const val DOWNLOAD_TAG = "discover-book-download"
        const val BOOK_TAG_PREFIX = "discover-book:"
        const val KEY_STABLE_ID = "stable_id"
        const val KEY_TITLE = "title"
        const val KEY_TYPE = "type"
        const val KEY_DOWNLOAD_URL = "download_url"
        const val KEY_FILE_NAME = "file_name"
        const val KEY_DESTINATION_URI = "destination_uri"
        const val KEY_PROGRESS = "progress"
        const val KEY_CHAPTERS = "chapters"
        const val KEY_ERROR = "error"

        private const val CHANNEL_ID = "book_downloads"
        private const val EPUB_MIME_TYPE = "application/epub+zip"
        private const val DOWNLOAD_MARKER_FILE = "frostbooks-download-state.txt"
        private const val MARKER_PARTIAL = "partial"
        private const val MARKER_COMPLETE = "complete"
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_RETRIES = 2
        private const val MAX_ZIP_ENTRIES = 1_000
        private const val MAX_EXPANDED_BYTES = 4L * 1024L * 1024L * 1024L
        private const val USER_AGENT = "FrostBooks/1.0 (Android; public-domain catalog download)"
        private val AUDIO_EXTENSIONS = listOf(".mp3", ".m4a", ".m4b", ".aac", ".flac", ".ogg", ".wav", ".opus")
        private val importMutex = Mutex()
    }
}
