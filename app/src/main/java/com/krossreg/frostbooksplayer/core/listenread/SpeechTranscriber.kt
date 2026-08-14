package com.krossreg.frostbooksplayer.core.listenread

import android.content.Context
import android.os.Process
import audio.soniqo.speech.ModelManager
import audio.soniqo.speech.PipelineMode
import audio.soniqo.speech.SpeechConfig
import audio.soniqo.speech.SpeechEvent
import audio.soniqo.speech.SpeechPipeline
import audio.soniqo.speech.SttModel
import audio.soniqo.speech.TtsModel
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.withTimeout

data class SpeechTranscript(val text: String, val confidence: Float)

interface SpeechTranscriber : AutoCloseable {
    suspend fun prepare(onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> })
    suspend fun transcribe(pcm16kMono: FloatArray): SpeechTranscript
}

class SoniqoSpeechTranscriber(private val context: Context) : SpeechTranscriber {
    private var pipeline: SpeechPipeline? = null

    override suspend fun prepare(onProgress: (Long, Long) -> Unit) {
        check(Process.is64Bit()) { "Listen & Read requires a 64-bit device" }
        if (pipeline != null) return
        val modelDir = ModelManager.ensureModels(
            context = context,
            sttModel = SttModel.PARAKEET_EOU,
            ttsModel = TtsModel.POCKET,
            onProgress = { progress ->
                // The SDK callback is synchronous; foreground progress is best effort.
                onProgress(progress.totalBytesDownloaded, progress.totalBytes)
            },
        )
        pipeline = SpeechPipeline(
            SpeechConfig(
                modelDir = modelDir,
                sttModel = SttModel.PARAKEET_EOU,
                ttsModel = TtsModel.POCKET,
                pipelineMode = PipelineMode.TRANSCRIBE_ONLY,
                enableEnhancer = false,
                emitPartialTranscriptions = false,
                endOfSpeechSilenceSec = 0.8f,
            ),
        )
    }

    override suspend fun transcribe(pcm16kMono: FloatArray): SpeechTranscript = coroutineScope {
        val activePipeline = checkNotNull(pipeline) { "prepare must be called first" }
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(90_000L) {
                activePipeline.events.filter {
                    it is SpeechEvent.TranscriptionCompleted || it is SpeechEvent.Error
                }.first()
            }
        }
        activePipeline.start()
        try {
            var offset = 0
            while (offset < pcm16kMono.size) {
                val end = minOf(offset + AUDIO_PUSH_SAMPLES, pcm16kMono.size)
                activePipeline.pushAudio(pcm16kMono.copyOfRange(offset, end))
                offset = end
            }
            activePipeline.pushAudio(FloatArray(FINAL_SILENCE_SAMPLES))
            when (val event = result.await()) {
                is SpeechEvent.TranscriptionCompleted -> SpeechTranscript(event.text.trim(), event.confidence)
                is SpeechEvent.Error -> throw IllegalStateException(event.message)
                else -> error("Unexpected speech event")
            }
        } finally {
            activePipeline.stop()
        }
    }

    override fun close() {
        pipeline?.close()
        pipeline = null
    }

    private companion object {
        const val AUDIO_PUSH_SAMPLES = 1_600
        const val FINAL_SILENCE_SAMPLES = 16_000
    }
}
