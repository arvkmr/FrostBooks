package com.krossreg.frostbooksplayer

import android.content.Context
import android.util.Log
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.krossreg.frostbooksplayer.core.voice.Voice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import com.krossreg.frostbooksplayer.core.storage.StorageSpace

/** Raised when the device does not have room for an asset download. */
class InsufficientStorageException(val requiredBytes: Long, val availableBytes: Long) :
    Exception("Needs ${requiredBytes / (1024 * 1024)} MB, ${availableBytes / (1024 * 1024)} MB free")

/** Raised when downloaded bytes do not match the hash pinned in [PocketTtsAssetManifest]. */
class AssetIntegrityException(fileName: String) :
    Exception("$fileName does not match its expected contents")

/**
 * Downloads PocketTTS model files and the selected voice source from HuggingFace.
 * Both downloads are initiated by an explicit narration, preview, or cloning request.
 *
 * Every downloaded file is checked against the SHA-256 pinned in [PocketTtsAssetManifest]
 * before it is accepted: the ONNX graphs go straight into native ONNX Runtime, so bytes that
 * are not the ones this release was built against must never reach it. The manifest also pins
 * the repository revision, so a published build always sees the same assets.
 */
class PocketTtsAssetManager(private val context: Context) {

    companion object {
        private const val TAG = "PocketTtsAssetManager"
        private val BASE_URL =
            "https://huggingface.co/akrv/pocket-tts-onnx/resolve/${PocketTtsAssetManifest.REVISION}/onnx"

        /** Head-room kept free so a download cannot fill the last of the user's storage. */
        private const val STORAGE_HEADROOM_BYTES = 64L * 1024 * 1024

        private val MODEL_FILES = listOf(
            "bos_before_voice.npy",
            "bundle.json",
            "flow_lm_flow_int8.onnx",
            "flow_lm_main_int8.onnx",
            "mimi_decoder_int8.onnx",
            "mimi_encoder_int8.onnx",
            "text_conditioner_int8.onnx",
            "tokenizer.model"
        )
    }

    /** Exact bytes a full model download for [language] writes, from the pinned manifest. */
    fun modelDownloadBytes(language: PocketTtsLanguage = PocketTtsLanguage.ENGLISH): Long =
        PocketTtsAssetManifest.modelDownloadBytes(language.modelPath)

    /** The same figure in whole MB, for user-facing copy. */
    fun modelDownloadSizeMb(language: PocketTtsLanguage = PocketTtsLanguage.ENGLISH): Int =
        (modelDownloadBytes(language) / (1024 * 1024)).toInt()

    interface ProgressListener {
        fun onProgress(fileName: String, progress: Int, totalFiles: Int, currentFileIndex: Int)
        fun onAllCompleted()
        fun onError(fileName: String, e: Exception)
    }

    /**
     * Downloads missing ONNX model files for [language]. Voice sources are fetched
     * individually by [downloadVoiceSource].
     */
    suspend fun downloadAssets(
        language: PocketTtsLanguage = PocketTtsLanguage.ENGLISH,
        listener: ProgressListener? = null
    ) = withContext(Dispatchers.IO) {
        val modelsDir = File(context.filesDir, "pocket_tts/models/${language.modelPath}")

        if (!modelsDir.exists()) modelsDir.mkdirs()

        val languageModelUrl = "$BASE_URL/${language.modelPath}"
        val totalFiles = MODEL_FILES.size

        // Only the files still missing have to fit: a resumed download should not be refused
        // for space its own completed files already occupy.
        val outstandingBytes = MODEL_FILES
            .filterNot { isComplete(File(modelsDir, it), PocketTtsAssetManifest.model(language.modelPath, it)) }
            .sumOf { PocketTtsAssetManifest.model(language.modelPath, it)?.sizeBytes ?: 0L }
        checkStorage(outstandingBytes)?.let { shortfall ->
            Log.e(TAG, "Not enough storage for the ${language.modelPath} models", shortfall)
            listener?.onError(MODEL_FILES.first(), shortfall)
            return@withContext
        }

        MODEL_FILES.forEachIndexed { index, fileName ->
            val destFile = File(modelsDir, fileName)
            val expected = PocketTtsAssetManifest.model(language.modelPath, fileName)

            if (isComplete(destFile, expected)) {
                Log.d(TAG, "Skipping $fileName (already downloaded)")
                listener?.onProgress(fileName, 100, totalFiles, index + 1)
                return@forEachIndexed
            }

            try {
                Log.d(TAG, "Downloading $fileName from $languageModelUrl")
                downloadFile("$languageModelUrl/$fileName", destFile, expected) { progress ->
                    listener?.onProgress(fileName, progress, totalFiles, index + 1)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to download $fileName", e)
                listener?.onError(fileName, e)
                return@withContext
            }
        }
        listener?.onAllCompleted()
    }

    /**
     * A file counts as present only at its pinned size. The previous `length() > 0` check
     * accepted a file truncated by a crash or a full disk and then skipped re-downloading it.
     */
    private fun isComplete(file: File, expected: PocketTtsAssetManifest.RemoteAsset?): Boolean {
        if (!file.isFile) return false
        val size = file.length()
        return if (expected != null) size == expected.sizeBytes else size > 0
    }

    /** Returns the failure to report when [requiredBytes] will not fit, or null when it will. */
    private fun checkStorage(requiredBytes: Long): InsufficientStorageException? {
        if (requiredBytes <= 0L) return null
        val available = StorageSpace.availableBytes(context, context.filesDir)
        return if (available < requiredBytes + STORAGE_HEADROOM_BYTES) {
            InsufficientStorageException(requiredBytes, available)
        } else {
            null
        }
    }

    /** Downloads one catalog voice when it is first selected for narration. */
    suspend fun downloadVoiceSource(
        voice: Voice,
        listener: ProgressListener? = null,
    ): File? = withContext(Dispatchers.IO) {
        if (voice.wavUrl.isBlank()) {
            val error = IllegalStateException("No public source recording for ${voice.name}")
            Log.w(TAG, error.message.orEmpty())
            listener?.onError(voice.wavFileName, error)
            return@withContext null
        }

        val langDir = File(context.filesDir, "pocket_tts/voices/${voice.languageCode}")
        if (!langDir.exists() && !langDir.mkdirs()) {
            Log.e(TAG, "Could not create voice directory for ${voice.languageCode}")
            return@withContext null
        }

        val destFile = File(langDir, voice.wavFileName)
        val expected = PocketTtsAssetManifest.voiceSource(voice.wavUrl.substringAfterLast('/'))
        if (isComplete(destFile, expected)) return@withContext destFile

        checkStorage(expected?.sizeBytes ?: 0L)?.let { shortfall ->
            Log.e(TAG, "Not enough storage for ${voice.wavFileName}", shortfall)
            listener?.onError(voice.wavFileName, shortfall)
            return@withContext null
        }

        try {
            Log.i(TAG, "Downloading voice source ${voice.wavFileName} on demand")
            downloadFile(voice.wavUrl, destFile, expected) { progress ->
                listener?.onProgress(voice.wavFileName, progress, 1, 1)
            }
            destFile.takeIf { it.isFile && it.length() > 0 }?.also {
                listener?.onAllCompleted()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Failed to download voice source ${voice.wavFileName}", e)
            listener?.onError(voice.wavFileName, e)
            null
        }
    }

    /** Returns whether every model file needed for [language] is ready locally. */
    fun areModelsDownloaded(language: PocketTtsLanguage = PocketTtsLanguage.ENGLISH): Boolean {
        val modelsDir = File(context.filesDir, "pocket_tts/models/${language.modelPath}")
        return MODEL_FILES.all { fileName ->
            isComplete(File(modelsDir, fileName), PocketTtsAssetManifest.model(language.modelPath, fileName))
        }
    }

    /**
     * Deletes downloaded assets. If language is null, deletes all languages.
     */
    fun deleteAssets(language: PocketTtsLanguage? = null) {
        if (language == null) {
            File(context.filesDir, "pocket_tts").deleteRecursively()
        } else {
            File(context.filesDir, "pocket_tts/models/${language.modelPath}").deleteRecursively()
            File(context.filesDir, "pocket_tts/voices/${language.code}").deleteRecursively()
        }
    }

    fun getModelPath(language: PocketTtsLanguage = PocketTtsLanguage.ENGLISH): String {
        return File(context.filesDir, "pocket_tts/models/${language.modelPath}").absolutePath
    }

    fun getVoicesPath(): String {
        return File(context.filesDir, "pocket_tts/voices").absolutePath
    }

    /**
     * Streams [urlStr] into a `.part` file, verifies it against [expected], and only then
     * renames it into place, so a partial or substituted download can never be mistaken for a
     * finished one. The hash is computed as the bytes stream past rather than by re-reading the
     * file, which keeps a 300 MB model from being read twice.
     */
    private fun downloadFile(
        urlStr: String,
        destFile: File,
        expected: PocketTtsAssetManifest.RemoteAsset?,
        progressCallback: (Int) -> Unit,
    ) {
        val partialFile = File(destFile.parentFile, "${destFile.name}.part")
        partialFile.delete()
        val url = URL(urlStr)
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 30000

        try {
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                throw Exception("Server returned code $responseCode for $urlStr")
            }

            // The manifest is authoritative: a proxy or error page can report any length.
            val contentLength = expected?.sizeBytes ?: connection.contentLength.toLong()
            val digest = MessageDigest.getInstance("SHA-256")

            connection.inputStream.use { input ->
                FileOutputStream(partialFile).use { output ->
                    val buffer = ByteArray(8192)
                    var bytesRead: Int
                    var totalBytesRead = 0L
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        digest.update(buffer, 0, bytesRead)
                        totalBytesRead += bytesRead
                        if (contentLength > 0) {
                            val progress = (totalBytesRead * 100 / contentLength).toInt().coerceAtMost(100)
                            progressCallback(progress)
                        }
                    }
                }
            }
            if (partialFile.length() <= 0L) {
                throw Exception("Downloaded file was empty")
            }
            if (expected != null) {
                val actual = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
                if (partialFile.length() != expected.sizeBytes || actual != expected.sha256) {
                    Log.e(
                        TAG,
                        "Integrity check failed for ${destFile.name}: " +
                            "expected ${expected.sizeBytes} bytes / ${expected.sha256}, " +
                            "got ${partialFile.length()} bytes / $actual",
                    )
                    throw AssetIntegrityException(destFile.name)
                }
            }
            if (destFile.exists() && !destFile.delete()) {
                throw Exception("Could not replace ${destFile.name}")
            }
            if (!partialFile.renameTo(destFile)) {
                throw Exception("Could not save ${destFile.name}")
            }
        } finally {
            partialFile.delete()
            connection.disconnect()
        }
    }
}
