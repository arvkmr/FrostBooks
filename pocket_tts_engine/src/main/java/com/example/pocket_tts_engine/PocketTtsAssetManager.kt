package com.example.pocket_tts_engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Utility class to download PocketTTS model and voice assets from HuggingFace at runtime.
 * This allows keeping the APK size small and updating assets without an app update.
 */
class PocketTtsAssetManager(private val context: Context) {

    companion object {
        private const val TAG = "PocketTtsAssetManager"
        private const val MODELS_BASE_URL = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/english_2026-04"
        private const val VOICES_BASE_URL = "https://huggingface.co/akrv/pocket-tts-onnx/resolve/main/onnx/voices"

        private val MODEL_FILES = listOf(
            "bos_before_voice.npy",
            "bundle.json",
            "flow_lm_flow.onnx",
            "flow_lm_flow_int8.onnx",
            "flow_lm_main.onnx",
            "flow_lm_main_int8.onnx",
            "mimi_decoder.onnx",
            "mimi_decoder_int8.onnx",
            "mimi_encoder.onnx",
            "mimi_encoder_int8.onnx",
            "text_conditioner.onnx",
            "text_conditioner_int8.onnx",
            "tokenizer.model"
        )

        private val VOICE_FILES = listOf(
            "alba.safetensors",
            "anna.safetensors",
            "azelma.safetensors",
            "bill_boerst.safetensors",
            "caro_davy.safetensors",
            "charles.safetensors",
            "cosette.safetensors",
            "eponine.safetensors",
            "eve.safetensors",
            "fantine.safetensors",
            "george.safetensors",
            "jane.safetensors",
            "javert.safetensors",
            "jean.safetensors",
            "marius.safetensors",
            "mary.safetensors",
            "michael.safetensors",
            "paul.safetensors",
            "peter_yearsley.safetensors",
            "stuart_bell.safetensors",
            "vera.safetensors"
        )
    }

    interface ProgressListener {
        /**
         * @param fileName Name of the file being downloaded.
         * @param progress Progress percentage of the current file (0-100).
         * @param totalFiles Total number of files to download.
         * @param currentFileIndex 1-based index of the current file.
         */
        fun onProgress(fileName: String, progress: Int, totalFiles: Int, currentFileIndex: Int)
        fun onAllCompleted()
        fun onError(fileName: String, e: Exception)
    }

    /**
     * Downloads missing assets. If a file already exists, it is skipped.
     */
    suspend fun downloadAssets(listener: ProgressListener? = null) = withContext(Dispatchers.IO) {
        val modelsDir = File(context.filesDir, "pocket_tts/models")
        val voicesDir = File(context.filesDir, "pocket_tts/voices")

        if (!modelsDir.exists()) modelsDir.mkdirs()
        if (!voicesDir.exists()) voicesDir.mkdirs()

        val allFiles = MODEL_FILES.map { it to MODELS_BASE_URL } + 
                       VOICE_FILES.map { it to VOICES_BASE_URL }
        
        val totalFiles = allFiles.size

        allFiles.forEachIndexed { index, (fileName, baseUrl) ->
            val destDir = if (baseUrl == MODELS_BASE_URL) modelsDir else voicesDir
            val destFile = File(destDir, fileName)

            if (destFile.exists() && destFile.length() > 0) {
                Log.d(TAG, "Skipping $fileName (already exists)")
                listener?.onProgress(fileName, 100, totalFiles, index + 1)
                return@forEachIndexed
            }

            try {
                Log.d(TAG, "Downloading $fileName from $baseUrl")
                downloadFile("$baseUrl/$fileName", destFile) { progress ->
                    listener?.onProgress(fileName, progress, totalFiles, index + 1)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to download $fileName", e)
                listener?.onError(fileName, e)
                // We might want to stop if it's a critical model file
                if (MODEL_FILES.contains(fileName)) {
                    return@withContext
                }
            }
        }
        listener?.onAllCompleted()
    }

    private fun downloadFile(urlStr: String, destFile: File, progressCallback: (Int) -> Unit) {
        val url = URL(urlStr)
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 15000
        
        try {
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                throw Exception("Server returned code $responseCode")
            }

            val contentLength = connection.contentLength.toLong()
            
            connection.inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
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
        } finally {
            connection.disconnect()
        }
    }
    
    /**
     * Checks if the required model files and at least one voice file are present.
     */
    fun areAssetsDownloaded(): Boolean {
        val modelsDir = File(context.filesDir, "pocket_tts/models")
        val voicesDir = File(context.filesDir, "pocket_tts/voices")
        
        val modelsExist = MODEL_FILES.all { 
            val f = File(modelsDir, it)
            f.exists() && f.length() > 0 
        }
        val voicesExist = VOICE_FILES.any { 
            val f = File(voicesDir, it)
            f.exists() && f.length() > 0 
        }
        
        return modelsExist && voicesExist
    }
}
