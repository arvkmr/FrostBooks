package com.krossreg.frostbooksplayer.core.tts

import android.content.Context
import com.example.pocket_tts_engine.CloneListener
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.example.pocket_tts_engine.PocketTtsManager
import com.example.pocket_tts_engine.PocketTtsStreamSink
import com.example.pocket_tts_engine.TtsTextProcessor
import com.krossreg.frostbooksplayer.core.voice.VoiceManager
import com.krossreg.tts.api.PreparedVoice
import com.krossreg.tts.api.TtsAccelerator
import com.krossreg.tts.api.TtsBackend
import com.krossreg.tts.api.TtsEngineAvailability
import com.krossreg.tts.api.TtsEngineId
import com.krossreg.tts.api.TtsPcmSink
import com.krossreg.tts.api.TtsPreparationListener
import com.krossreg.tts.api.TtsSynthesisDiagnostics
import com.krossreg.tts.api.TtsSynthesisOptions
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking

internal class PocketTtsBackend(context: Context) : TtsBackend {
    override val id: TtsEngineId = TtsEngineId.POCKET_TTS
    private val appContext = context.applicationContext
    private val manager = PocketTtsManager.getInstance(appContext)
    private val mutex = Mutex()

    override fun availability() = TtsEngineAvailability(
        available = true,
        accelerator = TtsAccelerator.CPU,
    )

    override suspend fun prepareVoice(
        sourceWav: File,
        voiceId: String,
        effectivePlaybackRate: Float,
        listener: TtsPreparationListener?,
    ): Result<PreparedVoice> = runCatching {
        val speed = when {
            effectivePlaybackRate >= 1.7f -> "turbo"
            effectivePlaybackRate >= 1.3f -> "fast"
            effectivePlaybackRate >= 1.1f -> "brisk"
            else -> "normal"
        }
        val cloneListener = object : CloneListener {
            override fun onProgress(message: String) {
                listener?.onProgress(message)
            }
        }
        val fileName = VoiceManager(appContext).resolveSpeedVariant(
            voiceName = voiceId,
            speed = speed,
            language = PocketTtsLanguage.ENGLISH,
            listener = cloneListener,
        ) ?: error("Could not prepare $voiceId for Pocket-TTS")
        PreparedVoice(
            engineId = id,
            voiceId = voiceId,
            artifact = File(appContext.filesDir, "pocket_tts/voices/$fileName"),
            effectivePlaybackRate = effectivePlaybackRate,
        )
    }

    override suspend fun initialize(voice: PreparedVoice): Result<Unit> = mutex.withLock {
        runCatching {
            validateVoice(voice)
            if (manager.isEngineReadyFor(PocketTtsLanguage.ENGLISH)) {
                manager.switchVoice(voice.artifact.name)
            } else {
                manager.restart(PocketTtsLanguage.ENGLISH, voice.artifact.name)
            }
            var elapsed = 0
            while (!manager.isInitialized() && elapsed < 1_200) {
                delay(100)
                elapsed++
            }
            check(manager.isInitialized()) { "Pocket-TTS voice loading timed out" }
        }
    }

    override suspend fun switchVoice(voice: PreparedVoice): Result<Unit> = mutex.withLock {
        runCatching {
            validateVoice(voice)
            manager.switchVoice(voice.artifact.name)
            Unit
        }
    }

    override suspend fun synthesize(
        text: String,
        options: TtsSynthesisOptions,
        sink: TtsPcmSink,
    ): Result<TtsSynthesisDiagnostics> = mutex.withLock {
        runCatching {
            check(manager.isInitialized()) { "Pocket-TTS is not initialized" }
            val processed = TtsTextProcessor.stripUnspokenCharacters(
                TtsTextProcessor.preprocessText(text),
            )
            require(processed.isNotBlank()) { "text is empty after preprocessing" }
            var frames = 0L
            val started = System.nanoTime()
            val success = withContext(Dispatchers.Default) {
                manager.synthesizeStreaming(
                    processed,
                    options.temperature,
                    options.diffusionSteps.coerceAtLeast(1),
                    object : PocketTtsStreamSink {
                        override fun onChunk(pcm: ByteArray): Boolean {
                            frames += pcm.size / 2L
                            return sink.onPcmChunk(pcm)
                        }
                    },
                )
            }
            check(success) { "Pocket-TTS synthesis failed or was cancelled" }
            TtsSynthesisDiagnostics(
                engineId = id,
                accelerator = TtsAccelerator.CPU,
                audioFrames = frames,
                wallMs = (System.nanoTime() - started) / 1_000_000,
            )
        }
    }

    override fun cancel() {
        // Native streaming observes a false sink result. The narration manager
        // closes its channel and invalidates the active generation.
    }

    override fun close() {
        runBlocking {
            mutex.withLock { manager.unloadEngine() }
        }
    }

    private fun validateVoice(voice: PreparedVoice) {
        require(voice.engineId == id)
        require(voice.artifact.isFile && voice.artifact.length() > 0L) {
            "Pocket-TTS voice artifact is missing"
        }
    }
}
