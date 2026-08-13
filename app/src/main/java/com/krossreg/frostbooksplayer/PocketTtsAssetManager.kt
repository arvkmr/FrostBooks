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

/**
 * Downloads PocketTTS model files and the selected voice source from HuggingFace.
 * Both downloads are initiated by an explicit narration, preview, or cloning request.
 */
class PocketTtsAssetManager(private val context: Context) {

    companion object {
        private const val TAG = "PocketTtsAssetManager"
        private const val BASE_URL = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx"

        /** Rounded size of one language's core model bundle (currently about 146 MB). */
        const val APPROXIMATE_MODEL_DOWNLOAD_SIZE_MB = 150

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

        MODEL_FILES.forEachIndexed { index, fileName ->
            val destFile = File(modelsDir, fileName)

            if (destFile.exists() && destFile.length() > 0) {
                Log.d(TAG, "Skipping $fileName (already exists)")
                listener?.onProgress(fileName, 100, totalFiles, index + 1)
                return@forEachIndexed
            }

            try {
                Log.d(TAG, "Downloading $fileName from $languageModelUrl")
                downloadFile("$languageModelUrl/$fileName", destFile) { progress ->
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
        if (destFile.isFile && destFile.length() > 0) return@withContext destFile

        try {
            Log.i(TAG, "Downloading voice source ${voice.wavFileName} on demand")
            downloadFile(voice.wavUrl, destFile) { progress ->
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
            File(modelsDir, fileName).let { it.isFile && it.length() > 0 }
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

    private fun downloadFile(urlStr: String, destFile: File, progressCallback: (Int) -> Unit) {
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

            val contentLength = connection.contentLength.toLong()

            connection.inputStream.use { input ->
                FileOutputStream(partialFile).use { output ->
                    val buffer = ByteArray(8192)
                    var bytesRead: Int
                    var totalBytesRead = 0L
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        totalBytesRead += bytesRead
                        if (contentLength > 0) {
                            val progress = (totalBytesRead * 100 / contentLength).toInt()
                            progressCallback(progress)
                        }
                    }
                }
            }
            if (partialFile.length() <= 0L) {
                throw Exception("Downloaded file was empty")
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
