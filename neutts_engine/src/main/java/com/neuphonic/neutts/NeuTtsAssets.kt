package com.neuphonic.neutts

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
import androidx.work.Data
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

data class NeuTtsAssetSpec(
    val fileName: String,
    val size: Long,
    val sha256: String,
    val revision: String,
    val repository: String,
) {
    val url: String
        get() = "https://huggingface.co/$repository/resolve/$revision/$fileName?download=true"
}

data class NeuTtsAssetPaths(val gguf: File, val codec: File)

object NeuTtsAssets {
    val GGUF = NeuTtsAssetSpec(
        fileName = "neutts-2e-Q4_0.gguf",
        size = 300_693_920L,
        sha256 = "ccc2a33941aa3787d232c608e9a60f6cd74a2d2af0e1e35afce0aedccef38b1d",
        revision = "3e605c769425697fd30c5b520bf3f04421d3b080",
        repository = "neuphonic/neutts-2e-q4-gguf",
    )
    val CODEC = NeuTtsAssetSpec(
        fileName = "model.onnx",
        size = 312_292_102L,
        sha256 = "3ddd9e56396e6029e0e948ac0255c89c803f981f23dcf4c154f50820bd74a6b3",
        revision = "706f4bd5fcc39b039c333d5407f58b0075dcee07",
        repository = "neuphonic/neucodec-onnx-decoder-int8",
    )
    val ALL = listOf(GGUF, CODEC)
    val TOTAL_BYTES: Long = ALL.sumOf { it.size }
    const val STORAGE_RESERVE_BYTES = 256L * 1024L * 1024L

    fun root(context: Context) = File(context.filesDir, "neutts_2e")
    fun paths(context: Context): NeuTtsAssetPaths {
        val root = root(context)
        return NeuTtsAssetPaths(File(root, GGUF.fileName), File(root, CODEC.fileName))
    }
}

sealed interface NeuTtsAssetState {
    data object Checking : NeuTtsAssetState
    data class Missing(val presentBytes: Long, val totalBytes: Long) : NeuTtsAssetState
    data class Downloading(
        val fileName: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : NeuTtsAssetState
    data class Ready(val paths: NeuTtsAssetPaths) : NeuTtsAssetState
    data class Failed(val message: String) : NeuTtsAssetState
}

class NeuTtsAssetRepository(context: Context) {
    private val appContext = context.applicationContext
    private val workManager = WorkManager.getInstance(appContext)

    fun observeState(): Flow<NeuTtsAssetState> =
        workManager.getWorkInfosForUniqueWorkFlow(WORK_NAME).map { workInfos ->
            val active = workInfos.firstOrNull {
                it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
            }
            if (active != null) {
                val progress = active.progress
                NeuTtsAssetState.Downloading(
                    fileName = progress.getString(KEY_FILE).orEmpty(),
                    downloadedBytes = progress.getLong(KEY_DOWNLOADED, 0L),
                    totalBytes = NeuTtsAssets.TOTAL_BYTES,
                )
            } else {
                val inspected = inspect(true)
                if (inspected is NeuTtsAssetState.Ready) {
                    inspected
                } else {
                    val failed = workInfos.firstOrNull { it.state == WorkInfo.State.FAILED }
                    val message = failed?.outputData?.getString(KEY_ERROR)
                    if (!message.isNullOrBlank()) NeuTtsAssetState.Failed(message) else inspected
                }
            }
        }

    suspend fun verify(): NeuTtsAssetState = inspect(true)

    suspend fun enqueueDownload() = withContext(Dispatchers.IO) {
        val root = NeuTtsAssets.root(appContext)
        var downloadBytes = 0L
        NeuTtsAssets.ALL.forEach { spec ->
            if (!isValid(File(root, spec.fileName), spec)) {
                val partial = File(root, "${spec.fileName}.part")
                val partialBytes = partial.length().coerceIn(0L, spec.size).let { bytes ->
                    if (bytes == spec.size && sha256(partial) != spec.sha256) 0L else bytes
                }
                downloadBytes += spec.size - partialBytes
            }
        }
        if (downloadBytes == 0L) return@withContext
        val required = downloadBytes + NeuTtsAssets.STORAGE_RESERVE_BYTES
        val storage = appContext.getSystemService(StorageManager::class.java)
        val available = storage.getAllocatableBytes(StorageManager.UUID_DEFAULT)
        if (available < required) throw NeuTtsFailure.InsufficientStorage(required, available)

        val request = OneTimeWorkRequestBuilder<NeuTtsDownloadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    fun cancelDownload() {
        workManager.cancelUniqueWork(WORK_NAME)
    }

    suspend fun delete() = withContext(Dispatchers.IO) {
        workManager.cancelUniqueWork(WORK_NAME).result.get()
        NeuTtsAssets.root(appContext).deleteRecursively()
    }

    private suspend fun inspect(checkHashes: Boolean): NeuTtsAssetState = withContext(Dispatchers.IO) {
        val root = NeuTtsAssets.root(appContext)
        var present = 0L
        for (spec in NeuTtsAssets.ALL) {
            val file = File(root, spec.fileName)
            if (!file.isFile || file.length() != spec.size) continue
            if (checkHashes && sha256(file) != spec.sha256) continue
            present += spec.size
        }
        if (present == NeuTtsAssets.TOTAL_BYTES) {
            NeuTtsAssetState.Ready(NeuTtsAssets.paths(appContext))
        } else {
            NeuTtsAssetState.Missing(present, NeuTtsAssets.TOTAL_BYTES)
        }
    }

    private fun isValid(file: File, spec: NeuTtsAssetSpec): Boolean =
        file.isFile && file.length() == spec.size && sha256(file) == spec.sha256

    companion object {
        const val WORK_NAME = "neutts_2e_asset_download"
        internal const val KEY_FILE = "file"
        internal const val KEY_DOWNLOADED = "downloaded"
        internal const val KEY_ERROR = "error"
    }
}

class NeuTtsDownloadWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        createChannel()
        setForeground(foregroundInfo(0L, "Preparing NeuTTS download"))
        val root = NeuTtsAssets.root(applicationContext)
        if (!root.exists() && !root.mkdirs()) {
            return@withContext failure("Could not create the NeuTTS model directory")
        }

        try {
            var completedBytes = 0L
            for (spec in NeuTtsAssets.ALL) {
                currentCoroutineContext().ensureActive()
                val destination = File(root, spec.fileName)
                if (destination.isFile && destination.length() == spec.size &&
                    sha256(destination) == spec.sha256
                ) {
                    completedBytes += spec.size
                    continue
                }
                if (destination.exists()) destination.delete()
                download(spec, destination, completedBytes)
                completedBytes += spec.size
            }
            Result.success()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            if (runAttemptCount < 3) Result.retry() else failure(error.message ?: "Download failed")
        } catch (error: Throwable) {
            failure(error.message ?: "NeuTTS asset download failed")
        }
    }

    private suspend fun download(spec: NeuTtsAssetSpec, destination: File, completedBytes: Long) {
        val partial = File(destination.parentFile, "${destination.name}.part")
        if (partial.length() > spec.size) partial.delete()
        if (partial.length() == spec.size) {
            if (sha256(partial) == spec.sha256) {
                moveAtomically(partial, destination)
                return
            }
            partial.delete()
        }
        var offset = partial.length()
        val connection = URL(spec.url).openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("User-Agent", "FrostBooks-NeuTTS-Preview/1")
        if (offset > 0L) connection.setRequestProperty("Range", "bytes=$offset-")

        try {
            val response = connection.responseCode
            when (resumeDecision(offset, response, connection.getHeaderField("Content-Range"))) {
                ResumeDecision.RESTART -> {
                    partial.delete()
                    offset = 0L
                }
                ResumeDecision.REJECT -> {
                    throw IOException("HTTP $response or invalid resume range for ${spec.fileName}")
                }
                ResumeDecision.CONTINUE -> Unit
            }

            RandomAccessFile(partial, "rw").use { output ->
                if (offset == 0L) output.setLength(0L)
                output.seek(offset)
                connection.inputStream.use { input ->
                    val buffer = ByteArray(128 * 1024)
                    var downloaded = offset
                    var lastReported = -1L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        downloaded += count
                        if (downloaded - lastReported >= 512 * 1024L || downloaded == spec.size) {
                            lastReported = downloaded
                            val totalDownloaded = completedBytes + downloaded
                            setProgress(workDataOf(
                                NeuTtsAssetRepository.KEY_FILE to spec.fileName,
                                NeuTtsAssetRepository.KEY_DOWNLOADED to totalDownloaded,
                            ))
                            setForeground(foregroundInfo(totalDownloaded, "Downloading ${spec.fileName}"))
                        }
                    }
                    output.fd.sync()
                }
            }
        } finally {
            connection.disconnect()
        }

        if (partial.length() != spec.size) {
            throw IOException("${spec.fileName} is incomplete (${partial.length()} of ${spec.size} bytes)")
        }
        if (sha256(partial) != spec.sha256) {
            partial.delete()
            throw IOException("Checksum failed for ${spec.fileName}; the partial file was discarded")
        }
        moveAtomically(partial, destination)
    }

    private fun moveAtomically(source: File, destination: File) {
        try {
            Files.move(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun foregroundInfo(downloaded: Long, text: String): ForegroundInfo {
        val percent = if (NeuTtsAssets.TOTAL_BYTES > 0) {
            (downloaded * 100L / NeuTtsAssets.TOTAL_BYTES).toInt().coerceIn(0, 100)
        } else 0
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("NeuTTS-2E assets")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent, downloaded <= 0L)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        val manager = applicationContext.getSystemService(Service.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "NeuTTS downloads", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun failure(message: String): Result = Result.failure(
        Data.Builder().putString(NeuTtsAssetRepository.KEY_ERROR, message).build(),
    )

    companion object {
        private const val CHANNEL_ID = "neutts_downloads"
        private const val NOTIFICATION_ID = 0x4E75
    }
}

internal fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal enum class ResumeDecision { CONTINUE, RESTART, REJECT }

internal fun resumeDecision(offset: Long, response: Int, contentRange: String?): ResumeDecision {
    if (offset <= 0L) return if (response in 200..299) ResumeDecision.CONTINUE else ResumeDecision.REJECT
    return when (response) {
        HttpURLConnection.HTTP_OK -> ResumeDecision.RESTART
        HttpURLConnection.HTTP_PARTIAL -> {
            if (contentRange.orEmpty().startsWith("bytes $offset-")) {
                ResumeDecision.CONTINUE
            } else {
                ResumeDecision.REJECT
            }
        }
        else -> ResumeDecision.REJECT
    }
}
