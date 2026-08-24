package com.krossreg.frostbooksplayer.core.tts

import android.content.Context
import com.example.pocket_tts_engine.PocketTtsListener
import com.example.pocket_tts_engine.PocketTtsManager

/**
 * [NarrationEngine] adapter over the existing [PocketTtsManager] singleton.
 * Delegation only — all synthesis, playback, and highlight-tracking behavior
 * stays exactly as it was before engine selection was introduced.
 */
class PocketNarrationEngine private constructor(context: Context) : NarrationEngine {

    private val appContext = context.applicationContext
    private val manager get() = PocketTtsManager.getInstance(appContext)

    /** The underlying singleton for Pocket-native operations (restart, voice switching, cloning). */
    val pocketManager: PocketTtsManager get() = PocketTtsManager.getInstance(appContext)

    /** Wrapper identity per registered listener so removal unregisters exactly one delegate. */
    private val delegates = java.util.concurrent.ConcurrentHashMap<NarrationListener, PocketTtsListener>()
    @Volatile private var primaryDelegate: PocketTtsListener? = null

    override val engineId: TtsEngineId = TtsEngineId.POCKET_TTS

    override val sampleRateHz: Int = PocketTtsManager.PCM_SAMPLE_RATE_HZ

    override fun bytesPerMillisecond(): Long = PocketTtsManager.PCM_BYTES_PER_MILLISECOND.toLong()

    override fun setListener(listener: NarrationListener?) {
        primaryDelegate = listener?.let { wrap(it) }
        manager.setListener(primaryDelegate)
    }

    override fun addListener(listener: NarrationListener) {
        manager.addListener(delegates.computeIfAbsent(listener) { wrap(listener) })
    }

    override fun removeListener(listener: NarrationListener) {
        delegates.remove(listener)?.let { delegate ->
            manager.removeListener(delegate)
        }
    }

    private fun wrap(listener: NarrationListener) = object : PocketTtsListener {
        override fun onSentenceStarted(text: String, originalText: String) =
            listener.onSentenceStarted(text, originalText)

        override fun onNarrationComplete() = listener.onNarrationComplete()

        override fun onPlaybackStateChanged(isPlaying: Boolean) =
            listener.onPlaybackStateChanged(isPlaying)
    }

    override fun fireSentenceStarted(text: String, originalText: String) =
        manager.fireSentenceStarted(text, originalText)

    override fun fireNarrationComplete() = manager.fireNarrationComplete()

    override fun isInitialized(): Boolean = manager.isInitialized()

    override fun isPlaying(): Boolean = manager.isPlaying()

    override fun isNarrating(): Boolean = manager.isNarrating()

    override fun updateParameters(temperature: Float, lsdSteps: Int) =
        manager.updateParameters(temperature, lsdSteps)

    override fun narrate(
        sentences: List<String>,
        temperature: Float,
        lsdSteps: Int,
        keepChannelOpen: Boolean,
    ) = manager.narrate(sentences, temperature, lsdSteps, keepChannelOpen)

    override fun speak(text: String, temperature: Float, lsdSteps: Int) =
        manager.speak(text, temperature, lsdSteps)

    override fun enqueue(
        sentences: List<String>,
        temperature: Float,
        lsdSteps: Int,
        keepChannelOpen: Boolean,
    ) = manager.enqueue(sentences, temperature, lsdSteps, keepChannelOpen)

    override fun finishNarration() = manager.finishNarration()

    override fun prepareForSeamlessSwitch() = manager.prepareForSeamlessSwitch()

    override fun flushPending() = manager.flushPending()

    override fun getSentencesInHardwareBuffer(): List<String> =
        manager.getSentencesInHardwareBuffer()

    override fun finalizeSeamlessSwitch() = manager.finalizeSeamlessSwitch()

    override fun stop() = manager.stop()

    override fun pause() = manager.pause()

    override fun resume() = manager.resume()

    override fun synthesizeBlocking(text: String, temperature: Float, lsdSteps: Int): ByteArray? {
        // The C++ flow loop runs `for j in 0..<lsdSteps`; 0 leaves the latent
        // as random noise — the historical "garbled audio on cast" bug.
        return manager.synthesizeAudioChunk(text, temperature, lsdSteps.coerceAtLeast(1))
    }

    companion object {
        @Volatile private var instance: PocketNarrationEngine? = null

        fun getInstance(context: Context): PocketNarrationEngine =
            instance ?: synchronized(this) {
                instance ?: PocketNarrationEngine(context.applicationContext).also { instance = it }
            }
    }
}
