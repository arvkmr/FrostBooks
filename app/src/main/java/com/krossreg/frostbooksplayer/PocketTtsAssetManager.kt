package com.krossreg.frostbooksplayer

import android.content.Context
import android.util.Log
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.krossreg.frostbooksplayer.core.voice.Voice
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads PocketTTS model files and per-language voice WAV files from HuggingFace.
 * Safetensors are generated on-device from WAV files on first voice selection,
 * rather than being pre-downloaded.
 */
class PocketTtsAssetManager(private val context: Context) {

    companion object {
        private const val TAG = "PocketTtsAssetManager"
        private const val BASE_URL = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx"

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
     * Downloads missing ONNX model files for [language]. Does NOT download voice files
     * (use [downloadVoiceWavs] for that).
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

    /**
     * Downloads WAV voice files for [language] from HuggingFace.
     * Files are stored in pocket_tts/voices/<languageCode>/.
     */
    suspend fun downloadVoiceWavs(
        language: PocketTtsLanguage,
        includePremium: Boolean = false,
        listener: ProgressListener? = null
    ) = withContext(Dispatchers.IO) {
        val voices = VoiceCatalog.byLanguage(language.code).filter { includePremium || !it.isPremium }
        if (voices.isEmpty()) {
            Log.w(TAG, "No voices defined for language ${language.code}")
            listener?.onAllCompleted()
            return@withContext
        }

        val langDir = File(context.filesDir, "pocket_tts/voices/${language.code}")
        if (!langDir.exists()) langDir.mkdirs()

        val totalFiles = voices.size

        voices.forEachIndexed { index, voice ->
            val destFile = File(langDir, voice.wavFileName)

            if (destFile.exists() && destFile.length() > 0) {
                Log.d(TAG, "Skipping ${voice.wavFileName} (already exists)")
                listener?.onProgress(voice.wavFileName, 100, totalFiles, index + 1)
                return@forEachIndexed
            }

            try {
                Log.d(TAG, "Downloading ${voice.wavFileName} from ${voice.wavUrl}")
                downloadFile(voice.wavUrl, destFile) { progress ->
                    listener?.onProgress(voice.wavFileName, progress, totalFiles, index + 1)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to download ${voice.wavFileName}", e)
                listener?.onError(voice.wavFileName, e)
                // Voice files are non-critical; continue with remaining files
            }
        }
        listener?.onAllCompleted()
    }

    /** Downloads one catalog voice when it is first selected for narration. */
    suspend fun downloadVoiceSource(voice: Voice): File? = withContext(Dispatchers.IO) {
        val langDir = File(context.filesDir, "pocket_tts/voices/${voice.languageCode}")
        if (!langDir.exists() && !langDir.mkdirs()) {
            Log.e(TAG, "Could not create voice directory for ${voice.languageCode}")
            return@withContext null
        }

        val destFile = File(langDir, voice.wavFileName)
        if (destFile.isFile && destFile.length() > 0) return@withContext destFile

        try {
            Log.i(TAG, "Downloading voice source ${voice.wavFileName} on demand")
            downloadFile(voice.wavUrl, destFile) {}
            destFile.takeIf { it.isFile && it.length() > 0 }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Failed to download voice source ${voice.wavFileName}", e)
            null
        }
    }

    /**
     * Checks if model files and at least one voice WAV exist for [language].
     */
    fun areAssetsDownloaded(language: PocketTtsLanguage = PocketTtsLanguage.ENGLISH): Boolean {
        val modelsDir = File(context.filesDir, "pocket_tts/models/${language.modelPath}")

        val modelsExist = MODEL_FILES.all {
            val f = File(modelsDir, it)
            f.exists() && f.length() > 0
        }

        val langVoiceDir = File(context.filesDir, "pocket_tts/voices/${language.code}")
        val voicesExist = langVoiceDir.exists() && langVoiceDir.listFiles()
            ?.any { (it.name.endsWith(".wav") || it.name.endsWith(".mp3")) && it.length() > 0 }
            ?: false

        return modelsExist && voicesExist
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
                throw Exception("Server returned code $responseCode")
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
