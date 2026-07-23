package com.krossreg.emotion

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.storage.StorageManager
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

data class EmotionAssetSpec(val path: String, val size: Long, val sha256: String) {
    val fileName: String get() = path.substringAfterLast('/')
    val url: String get() = "https://huggingface.co/${EmotionAssets.REPOSITORY}/resolve/${EmotionAssets.REVISION}/$path?download=true"
}

data class EmotionAssetPaths(val model: File, val vocabulary: File, val merges: File)

object EmotionAssets {
    const val REVISION = "f4407dc20b99ae081ab2e4f089595e70c1609f59"
    const val REPOSITORY = "onnx-community/emotion-english-distilroberta-base-ONNX"
    val MODEL = EmotionAssetSpec("onnx/model_int8.onnx", 82_749_526L, "bb7779bc1a2c8019e52446219c00ac183432298578bb240ac241653559be16a4")
    val VOCABULARY = EmotionAssetSpec("vocab.json", 798_293L, "ed19656ea1707df69134c4af35c8ceda2cc9860bf2c3495026153a133670ab5e")
    val MERGES = EmotionAssetSpec("merges.txt", 456_318L, "1ce1664773c50f3e0cc8842619a93edc4624525b728b188a9e0be33b7726adc5")
    val ALL = listOf(MODEL, VOCABULARY, MERGES)
    const val TOTAL_BYTES = 84_004_137L
    const val TOTAL_WITH_NEUTTS_BYTES = 696_990_159L
    const val STORAGE_RESERVE_BYTES = 64L * 1024L * 1024L

    fun root(context: Context) = File(context.filesDir, "emotion_classifier")
    fun paths(context: Context): EmotionAssetPaths {
        val root = root(context)
        return EmotionAssetPaths(File(root, MODEL.fileName), File(root, VOCABULARY.fileName), File(root, MERGES.fileName))
    }
}

sealed interface EmotionAssetState {
    data class Missing(val presentBytes: Long, val totalBytes: Long = EmotionAssets.TOTAL_BYTES) : EmotionAssetState
    data class Downloading(val fileName: String, val downloadedBytes: Long, val totalBytes: Long) : EmotionAssetState
    data class Ready(val paths: EmotionAssetPaths) : EmotionAssetState
    data class Failed(val message: String) : EmotionAssetState
}

class EmotionAssetRepository(context: Context) {
    private val appContext = context.applicationContext
    private val workManager = WorkManager.getInstance(appContext)

    fun observeState(): Flow<EmotionAssetState> =
        workManager.getWorkInfosForUniqueWorkFlow(WORK_NAME).map { infos ->
            val active = infos.firstOrNull { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
            if (active != null) {
                EmotionAssetState.Downloading(
                    active.progress.getString(KEY_FILE).orEmpty(),
                    active.progress.getLong(KEY_DOWNLOADED, 0L),
                    EmotionAssets.TOTAL_BYTES,
                )
            } else {
                val inspected = inspect(checkHashes = true)
                if (inspected is EmotionAssetState.Ready) inspected else {
                    val error = infos.firstOrNull { it.state == WorkInfo.State.FAILED }?.outputData?.getString(KEY_ERROR)
                    if (error.isNullOrBlank()) inspected else EmotionAssetState.Failed(error)
                }
            }
        }

    suspend fun verify(): EmotionAssetState = inspect(checkHashes = true)

    suspend fun enqueueDownload() = withContext(Dispatchers.IO) {
        val root = EmotionAssets.root(appContext)
        val missingBytes = EmotionAssets.ALL.sumOf { spec ->
            val final = File(root, spec.fileName)
            if (valid(final, spec)) 0L else spec.size - validPartialBytes(File(root, "${spec.fileName}.part"), spec)
        }
        if (missingBytes == 0L) return@withContext
        val required = missingBytes + EmotionAssets.STORAGE_RESERVE_BYTES
        val storage = appContext.getSystemService(StorageManager::class.java)
        val available = storage.getAllocatableBytes(StorageManager.UUID_DEFAULT)
        if (available < required) throw EmotionClassifierFailure.InsufficientStorage(required, available)
        val request = OneTimeWorkRequestBuilder<EmotionDownloadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    fun cancelDownload() = workManager.cancelUniqueWork(WORK_NAME)

    suspend fun delete() = withContext(Dispatchers.IO) {
        workManager.cancelUniqueWork(WORK_NAME).result.get()
        EmotionAssets.root(appContext).deleteRecursively()
    }

    private suspend fun inspect(checkHashes: Boolean): EmotionAssetState = withContext(Dispatchers.IO) {
        val root = EmotionAssets.root(appContext)
        val present = EmotionAssets.ALL.sumOf { spec ->
            val file = File(root, spec.fileName)
            if (file.isFile && file.length() == spec.size && (!checkHashes || sha256(file) == spec.sha256)) spec.size else 0L
        }
        if (present == EmotionAssets.TOTAL_BYTES) EmotionAssetState.Ready(EmotionAssets.paths(appContext))
        else EmotionAssetState.Missing(present)
    }

    companion object {
        const val WORK_NAME = "emotion_classifier_asset_download"
        internal const val KEY_FILE = "file"
        internal const val KEY_DOWNLOADED = "downloaded"
        internal const val KEY_ERROR = "error"
    }
}

class EmotionDownloadWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        createChannel()
        setForeground(foregroundInfo(0L, "Preparing emotion classifier download"))
        val root = EmotionAssets.root(applicationContext)
        if (!root.exists() && !root.mkdirs()) return@withContext failure("Could not create classifier asset directory")
        try {
            var completed = 0L
            EmotionAssets.ALL.forEach { spec ->
                currentCoroutineContext().ensureActive()
                val destination = File(root, spec.fileName)
                if (!valid(destination, spec)) {
                    if (destination.exists()) destination.delete()
                    download(spec, destination, completed)
                }
                completed += spec.size
            }
            Result.success()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (io: IOException) {
            if (runAttemptCount < 3) Result.retry() else failure(io.message ?: "Classifier download failed")
        } catch (error: Throwable) {
            failure(error.message ?: "Classifier download failed")
        }
    }

    private suspend fun download(spec: EmotionAssetSpec, destination: File, completed: Long) {
        val partial = File(destination.parentFile, "${destination.name}.part")
        if (partial.length() > spec.size) partial.delete()
        if (partial.length() == spec.size) {
            if (sha256(partial) == spec.sha256) return moveAtomically(partial, destination)
            partial.delete()
        }
        var offset = partial.length()
        val connection = URL(spec.url).openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("User-Agent", "FrostBooks-Emotion-Preview/1")
        if (offset > 0L) connection.setRequestProperty("Range", "bytes=$offset-")
        try {
            val response = connection.responseCode
            when (resumeDecision(offset, response, connection.getHeaderField("Content-Range"))) {
                ResumeDecision.RESTART -> {
                    partial.delete()
                    offset = 0L
                }
                ResumeDecision.REJECT -> throw IOException("Invalid download response $response for ${spec.fileName}")
                ResumeDecision.CONTINUE -> Unit
            }

            RandomAccessFile(partial, "rw").use { output ->
                if (offset == 0L) output.setLength(0L)
                output.seek(offset)
                connection.inputStream.use { input ->
                    val buffer = ByteArray(128 * 1024)
                    var downloaded = offset
                    var reported = offset
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        downloaded += count
                        if (downloaded - reported >= 512 * 1024L) {
                            reported = downloaded
                            report(spec.fileName, completed + downloaded)
                        }
                    }
                }
            }
            if (partial.length() != spec.size) throw IOException("Truncated ${spec.fileName}: ${partial.length()} of ${spec.size}")
            if (sha256(partial) != spec.sha256) {
                partial.delete()
                throw IOException("SHA-256 mismatch for ${spec.fileName}")
            }
            moveAtomically(partial, destination)
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun report(fileName: String, bytes: Long) {
        setProgress(workDataOf(EmotionAssetRepository.KEY_FILE to fileName, EmotionAssetRepository.KEY_DOWNLOADED to bytes))
        setForeground(foregroundInfo(bytes, "Downloading $fileName"))
    }

    private fun failure(message: String) = Result.failure(workDataOf(EmotionAssetRepository.KEY_ERROR to message))

    private fun createChannel() {
        applicationContext.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Emotion classifier downloads", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun foregroundInfo(bytes: Long, title: String): ForegroundInfo {
        val progress = ((bytes * 100L) / EmotionAssets.TOTAL_BYTES).toInt().coerceIn(0, 100)
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setProgress(100, progress, false)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val CHANNEL_ID = "emotion_classifier_download"
        private const val NOTIFICATION_ID = 0x454D4F
    }
}

internal fun valid(file: File, spec: EmotionAssetSpec): Boolean =
    file.isFile && file.length() == spec.size && sha256(file) == spec.sha256

internal fun validPartialBytes(file: File, spec: EmotionAssetSpec): Long {
    if (!file.isFile || file.length() !in 1..spec.size) return 0L
    return if (file.length() == spec.size && sha256(file) != spec.sha256) 0L else file.length()
}

internal fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun validContentRange(header: String?, expectedStart: Long): Boolean {
    val match = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)").matchEntire(header.orEmpty()) ?: return false
    return match.groupValues[1].toLongOrNull() == expectedStart
}

internal enum class ResumeDecision { CONTINUE, RESTART, REJECT }

internal fun resumeDecision(offset: Long, response: Int, contentRange: String?): ResumeDecision = when {
    offset == 0L && response in 200..299 -> ResumeDecision.CONTINUE
    offset == 0L -> ResumeDecision.REJECT
    response == HttpURLConnection.HTTP_OK -> ResumeDecision.RESTART
    response == HttpURLConnection.HTTP_PARTIAL && validContentRange(contentRange, offset) -> ResumeDecision.CONTINUE
    else -> ResumeDecision.REJECT
}

private fun moveAtomically(source: File, destination: File) {
    try {
        Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}
