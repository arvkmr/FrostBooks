package com.krossreg.frostbooksplayer.audiobookshelf.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.room.withTransaction
import androidx.work.*
import com.google.gson.Gson
import com.krossreg.frostbooksplayer.MainActivity
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfApi
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.AudiobookshelfCatalogRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.*
import com.krossreg.frostbooksplayer.core.db.*
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class AbsDownloadSelection { AUDIO, EPUB, BOTH }

interface AudiobookshelfDownloadCoordinator {
    fun enqueue(profileId: String, itemId: String, selection: AbsDownloadSelection): UUID
    fun cancelAll(profileId: String)
    suspend fun remove(profileId: String, itemId: String, selection: AbsDownloadSelection = AbsDownloadSelection.BOTH)
}

class DefaultAudiobookshelfDownloadCoordinator(
    private val context: Context,
    private val database: AudioDatabase,
    private val dao: AudiobookshelfDao,
    private val player: AudioBookPlayer,
) : AudiobookshelfDownloadCoordinator {
    override fun enqueue(profileId: String, itemId: String, selection: AbsDownloadSelection): UUID {
        val request = OneTimeWorkRequestBuilder<AudiobookshelfDownloadWorker>()
            .setInputData(workDataOf(PROFILE_ID to profileId, ITEM_ID to itemId, SELECTION to selection.name))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag("abs-download-$profileId-$itemId")
            .addTag("abs-download-profile-$profileId")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "abs-download-$profileId-$itemId",
            ExistingWorkPolicy.REPLACE,
            request,
        )
        return request.id
    }

    override fun cancelAll(profileId: String) {
        WorkManager.getInstance(context).cancelAllWorkByTag("abs-download-profile-$profileId")
    }

    override suspend fun remove(profileId: String, itemId: String, selection: AbsDownloadSelection) {
        WorkManager.getInstance(context).cancelUniqueWork("abs-download-$profileId-$itemId")
        if (selection != AbsDownloadSelection.EPUB) {
            dao.item(profileId, itemId)?.audioBookId?.let(player::ejectIfCurrent)
        }
        val parts = dao.downloadParts(profileId, itemId).filter {
            selection == AbsDownloadSelection.BOTH ||
                (selection == AbsDownloadSelection.AUDIO && it.partType == "AUDIO") ||
                (selection == AbsDownloadSelection.EPUB && it.partType == "EPUB")
        }
        withContext(Dispatchers.IO) {
            parts.flatMap { listOfNotNull(it.partDocumentUri, it.completedDocumentUri) }
                .distinct()
                .forEach { uri -> runCatching { DocumentFile.fromSingleUri(context, Uri.parse(uri))?.delete() } }
        }
        database.withTransaction {
            if (selection != AbsDownloadSelection.EPUB) {
                dao.clearTrackLocalUris(profileId, itemId)
                database.getAudioBookDao().updateRemoteAvailability(profileId, itemId, MediaAvailability.REMOTE_ONLY, RemoteDownloadState.NONE)
            }
            if (selection != AbsDownloadSelection.AUDIO) {
                database.getEbookDao().updateRemoteDownload(profileId, itemId, "", MediaAvailability.REMOTE_ONLY, RemoteDownloadState.NONE)
            }
            when (selection) {
                AbsDownloadSelection.AUDIO -> dao.deleteDownloadParts(profileId, itemId, "AUDIO")
                AbsDownloadSelection.EPUB -> dao.deleteDownloadParts(profileId, itemId, "EPUB")
                AbsDownloadSelection.BOTH -> dao.deleteDownloadParts(profileId, itemId)
            }
        }
    }

    companion object {
        const val PROFILE_ID = "profile_id"
        const val ITEM_ID = "item_id"
        const val SELECTION = "selection"
        const val DOWNLOAD_TREE_PREFERENCE = "abs_download_tree"
        const val PREFERENCES = "abs_preferences"
    }
}

class AudiobookshelfDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    private val dependencies = EntryPointAccessors.fromApplication(
        appContext,
        AudiobookshelfDownloadEntryPoint::class.java,
    )
    private val dao get() = dependencies.dao()
    private val database get() = dependencies.database()

    override suspend fun doWork(): Result {
        val profileId = inputData.getString(DefaultAudiobookshelfDownloadCoordinator.PROFILE_ID) ?: return Result.failure()
        val itemId = inputData.getString(DefaultAudiobookshelfDownloadCoordinator.ITEM_ID) ?: return Result.failure()
        val selection = runCatching {
            AbsDownloadSelection.valueOf(inputData.getString(DefaultAudiobookshelfDownloadCoordinator.SELECTION).orEmpty())
        }.getOrDefault(AbsDownloadSelection.BOTH)
        runCatching { setForeground(foregroundInfo("Preparing download")) }
        return try {
            dependencies.catalog().refreshExpandedItem(profileId, itemId)
            val item = dao.item(profileId, itemId) ?: throw IOException("Audiobookshelf item is unavailable")
            val tree = downloadTree() ?: run {
                // No configured folder is a setup problem, not a transient failure:
                // retrying just burns escalating backoff slots silently. Fail now with
                // an actionable message; the UI prompts for a folder before enqueuing.
                markUnavailable(profileId, itemId, selection)
                return Result.failure(
                    workDataOf("error" to "Choose an Audiobookshelf download folder in Settings before downloading"),
                )
            }
            val itemFolder = itemFolder(tree, item)
            if (selection != AbsDownloadSelection.EPUB && item.hasAudio) downloadAudio(itemFolder, item)
            if (selection != AbsDownloadSelection.AUDIO && item.hasEbook) downloadEpub(itemFolder, item)
            downloadCover(itemFolder, item)
            writeProvenance(itemFolder, item)
            linkListenReadWhenReady(item)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (runAttemptCount < 4) Result.retry()
            else {
                markUnavailable(profileId, itemId, selection)
                Result.failure(workDataOf("error" to error.message))
            }
        }
    }

    private fun downloadTree(): DocumentFile? {
        val stored = applicationContext.getSharedPreferences(DefaultAudiobookshelfDownloadCoordinator.PREFERENCES, Context.MODE_PRIVATE)
            .getString(DefaultAudiobookshelfDownloadCoordinator.DOWNLOAD_TREE_PREFERENCE, null) ?: return null
        val uri = Uri.parse(stored)
        val granted = applicationContext.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
        return if (granted) DocumentFile.fromTreeUri(applicationContext, uri)?.takeIf { it.canWrite() } else null
    }

    private fun itemFolder(tree: DocumentFile, item: AbsItemEntity): DocumentFile {
        val author = childDirectory(tree, safeAbsDownloadName(item.authorName.ifBlank { "Unknown author" }))
        return childDirectory(author, safeAbsDownloadName("${item.title}-${item.itemId.take(8)}"))
    }

    private suspend fun downloadAudio(folder: DocumentFile, item: AbsItemEntity) {
        val tracks = dao.tracks(item.profileId, item.itemId)
        require(tracks.isNotEmpty() && tracks.all { it.ino.isNotBlank() }) { "Audiobookshelf did not provide downloadable audio files" }
        database.getAudioBookDao().updateRemoteAvailability(item.profileId, item.itemId, MediaAvailability.REMOTE_ONLY, RemoteDownloadState.DOWNLOADING)
        val completed = mutableListOf<AbsAudioTrackEntity>()
        tracks.forEachIndexed { index, track ->
            // Foreground promotion is best-effort: on Android 12+ a background start
            // throws ForegroundServiceStartNotAllowedException, and losing the whole
            // download over a notification would be worse than downloading without one.
            runCatching { setForeground(foregroundInfo("Downloading ${item.title} · ${index + 1}/${tracks.size}")) }
            val result = downloadPart(
                folder = folder,
                item = item,
                partType = "AUDIO",
                partKey = track.trackIndex.toString(),
                ino = track.ino,
                filename = safeAbsDownloadName("${(track.trackIndex + 1).toString().padStart(3, '0')}-${track.filename.ifBlank { "Track.audio" }}"),
                expectedSize = track.size.takeIf { it > 0L },
                path = "api/items/${item.itemId}/file/${track.ino}/download",
            )
            completed += track.copy(localDocumentUri = result)
        }
        database.withTransaction {
            dao.upsertTracks(completed)
            database.getAudioBookDao().updateRemoteAvailability(item.profileId, item.itemId, MediaAvailability.ON_DEVICE, RemoteDownloadState.DOWNLOADED)
        }
    }

    private suspend fun downloadEpub(folder: DocumentFile, item: AbsItemEntity) {
        val ino = item.ebookFileIno ?: throw IOException("This item has no primary EPUB")
        database.getEbookDao().updateRemoteDownload(item.profileId, item.itemId, "", MediaAvailability.REMOTE_ONLY, RemoteDownloadState.DOWNLOADING)
        val uri = downloadPart(
            folder = folder,
            item = item,
            partType = "EPUB",
            partKey = "primary",
            ino = ino,
            filename = safeAbsDownloadName(item.ebookFilename?.takeIf { it.endsWith(".epub", true) } ?: "${item.title}.epub"),
            expectedSize = item.ebookSize,
            path = "api/items/${item.itemId}/file/$ino/download",
        )
        database.getEbookDao().updateRemoteDownload(item.profileId, item.itemId, uri, MediaAvailability.ON_DEVICE, RemoteDownloadState.DOWNLOADED)
    }

    private suspend fun downloadCover(folder: DocumentFile, item: AbsItemEntity) {
        runCatching {
            downloadPart(
                folder,
                item,
                "COVER",
                "cover",
                null,
                "cover.jpg",
                null,
                "api/items/${item.itemId}/cover?raw=1",
            )
        }
    }

    private suspend fun downloadPart(
        folder: DocumentFile,
        item: AbsItemEntity,
        partType: String,
        partKey: String,
        ino: String?,
        filename: String,
        expectedSize: Long?,
        path: String,
    ): String = withContext(Dispatchers.IO) {
        val completed = dao.downloadParts(item.profileId, item.itemId).firstOrNull {
            it.partType == partType && it.partKey == partKey && it.state == "COMPLETE"
        }?.completedDocumentUri
        if (completed != null) {
            val document = DocumentFile.fromSingleUri(applicationContext, Uri.parse(completed))
            if (document?.exists() == true && (expectedSize == null || document.length() == expectedSize)) {
                return@withContext completed
            }
        }
        var part = folder.findFile("$filename.part") ?: folder.createFile("application/octet-stream", "$filename.part")
            ?: throw IOException("The selected storage provider could not create $filename")
        var existing = part.length().coerceAtLeast(0L)
        if (expectedSize != null && existing > expectedSize) {
            part.delete()
            part = folder.createFile("application/octet-stream", "$filename.part")
                ?: throw IOException("The selected storage provider could not restart $filename")
            existing = 0L
        }
        if (existing > 0L && !canSeek(part, existing)) {
            part.delete()
            part = folder.createFile("application/octet-stream", "$filename.part")
                ?: throw IOException("The selected storage provider could not restart $filename")
            existing = 0L
        }
        if (expectedSize == null || existing != expectedSize) {
            var response = dependencies.connection().authorized { dependencies.api().stream(it, path, existing.takeIf { value -> value > 0L }) }
            val resumedAt = response.contentRange
                ?.substringAfter("bytes ", "")
                ?.substringBefore('-')
                ?.toLongOrNull()
            if (existing > 0L && (response.statusCode != 206 || resumedAt != existing)) {
                response.close()
                part.delete()
                part = folder.createFile("application/octet-stream", "$filename.part")
                    ?: throw IOException("The selected storage provider could not restart $filename")
                existing = 0L
                response = dependencies.connection().authorized { dependencies.api().stream(it, path, null) }
            }
            response.use { download ->
                val resolver = applicationContext.contentResolver
                val pfd = resolver.openFileDescriptor(part.uri, "rw") ?: throw IOException("Cannot open partial download")
                pfd.use {
                    val output = FileOutputStream(it.fileDescriptor)
                    try {
                        output.channel.position(existing)
                    } catch (error: Exception) {
                        throw IOException("The selected storage provider is no longer seekable", error)
                    }
                    output.use { sink ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var total = existing
                        while (true) {
                            if (isStopped) throw CancellationException("Download cancelled")
                            val read = download.input.read(buffer)
                            if (read < 0) break
                            sink.write(buffer, 0, read)
                            total += read
                            if (total % (1024 * 1024) < read) {
                                dao.upsertDownloadPart(
                                    AbsDownloadPartEntity(item.profileId, item.itemId, partType, partKey, ino, expectedSize, total, part.uri.toString(), state = "DOWNLOADING", workId = id.toString()),
                                )
                                setProgress(workDataOf("downloaded" to total, "expected" to (expectedSize ?: -1L)))
                            }
                        }
                        sink.fd.sync()
                        existing = total
                    }
                }
            }
        }
        if (expectedSize != null && existing != expectedSize) throw IOException("Downloaded size did not match the server for $filename")
        val completedUri = if (part.renameTo(filename)) folder.findFile(filename)?.uri?.toString() ?: part.uri.toString() else {
            val completed = folder.createFile(mimeFor(filename), filename) ?: throw IOException("Could not finalize $filename")
            applicationContext.contentResolver.openInputStream(part.uri)!!.use { input ->
                applicationContext.contentResolver.openOutputStream(completed.uri, "wt")!!.use(input::copyTo)
            }
            part.delete()
            completed.uri.toString()
        }
        dao.upsertDownloadPart(
            AbsDownloadPartEntity(item.profileId, item.itemId, partType, partKey, ino, expectedSize, existing, completedDocumentUri = completedUri, state = "COMPLETE", workId = id.toString()),
        )
        completedUri
    }

    private fun canSeek(document: DocumentFile, offset: Long): Boolean = runCatching {
        applicationContext.contentResolver.openFileDescriptor(document.uri, "rw")?.use { descriptor ->
            FileOutputStream(descriptor.fileDescriptor).use { it.channel.position(offset) }
        } ?: return false
        true
    }.getOrDefault(false)

    private fun writeProvenance(folder: DocumentFile, item: AbsItemEntity) {
        val manifest = folder.findFile("frostbooks-provenance.json")
            ?: folder.createFile("application/json", "frostbooks-provenance.json")
            ?: return
        applicationContext.contentResolver.openOutputStream(manifest.uri, "wt")?.bufferedWriter()?.use {
            it.write(dependencies.gson().toJson(mapOf("provider" to "audiobookshelf", "profileId" to item.profileId, "itemId" to item.itemId, "title" to item.title)))
        }
    }

    private suspend fun linkListenReadWhenReady(item: AbsItemEntity) {
        val audio = database.getAudioBookDao().getAudioBookByRemoteItem(item.profileId, item.itemId)?.book
        val ebook = database.getEbookDao().getEbookByRemoteItem(item.profileId, item.itemId)
        if (audio?.availability == MediaAvailability.ON_DEVICE && ebook?.availability == MediaAvailability.ON_DEVICE) {
            database.getListenReadDao().setLink(audio.audioBookId, ebook.id)
        }
    }

    private suspend fun markUnavailable(profileId: String, itemId: String, selection: AbsDownloadSelection) {
        if (selection != AbsDownloadSelection.EPUB) database.getAudioBookDao().updateRemoteAvailability(profileId, itemId, MediaAvailability.UNAVAILABLE, RemoteDownloadState.FAILED)
        if (selection != AbsDownloadSelection.AUDIO) database.getEbookDao().updateRemoteDownload(profileId, itemId, "", MediaAvailability.UNAVAILABLE, RemoteDownloadState.FAILED)
    }

    private fun childDirectory(parent: DocumentFile, name: String): DocumentFile =
        parent.findFile(name)?.takeIf(DocumentFile::isDirectory) ?: parent.createDirectory(name)
        ?: throw IOException("The selected storage provider could not create $name")

    private fun mimeFor(filename: String): String = when {
        filename.endsWith(".epub", true) -> "application/epub+zip"
        filename.endsWith(".m4b", true) || filename.endsWith(".m4a", true) -> "audio/mp4"
        filename.endsWith(".mp3", true) -> "audio/mpeg"
        filename.endsWith(".jpg", true) || filename.endsWith(".jpeg", true) -> "image/jpeg"
        else -> "application/octet-stream"
    }

    private fun foregroundInfo(text: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Audiobookshelf downloads", NotificationManager.IMPORTANCE_LOW))
        val intent = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("FrostBooks download")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(intent)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "audiobookshelf-downloads"
        private const val NOTIFICATION_ID = 4412
    }
}

/** Keep discovery and creation of Audiobookshelf download paths byte-for-byte identical. */
internal fun safeAbsDownloadName(value: String): String = value
    .replace(Regex("[\\/:*?\"<>|\\p{Cc}]"), "_")
    .trim().trim('.').take(120).ifBlank { "Untitled" }

@EntryPoint
@InstallIn(SingletonComponent::class)
interface AudiobookshelfDownloadEntryPoint {
    fun database(): AudioDatabase
    fun dao(): AudiobookshelfDao
    fun api(): AudiobookshelfApi
    fun connection(): AudiobookshelfConnectionRepository
    fun catalog(): AudiobookshelfCatalogRepository
    fun gson(): Gson
}
