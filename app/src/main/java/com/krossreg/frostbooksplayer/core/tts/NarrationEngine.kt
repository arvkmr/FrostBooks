package com.krossreg.frostbooksplayer.core.tts

/**
 * Engine-neutral narration events. Mirrors the semantics of the pocket
 * engine's listener so both engines drive highlighting, media-session state,
 * and activity tracking identically. Callbacks arrive on the main thread.
 */
interface NarrationListener {
    /** The sentence at [text] started playing acoustically. [originalText] is the pre-processing source text used for queue matching. */
    fun onSentenceStarted(text: String, originalText: String = text)

    fun onNarrationComplete() {}

    fun onPlaybackStateChanged(isPlaying: Boolean) {}
}

/**
 * The narration surface the app consumes, implemented once per engine
 * ([PocketNarrationEngine], [SupertonicTtsEngine]) and selected through
 * [TtsEngines]. Methods map 1:1 onto the pocket manager's long-standing
 * contract so existing call sites keep their semantics under either engine.
 */
interface NarrationEngine {
    val engineId: TtsEngineId

    /**
     * Output sample rate of PCM produced by this engine (and by
     * [synthesizeBlocking]). Valid before initialization; engines fall back
     * to their model's nominal rate.
     */
    val sampleRateHz: Int

    /** Bytes per millisecond of mono PCM16 output — drives Cast timeline math and WAV headers. */
    fun bytesPerMillisecond(): Long = sampleRateHz.toLong() * BYTES_PER_SAMPLE / 1_000L

    // ── Listeners ────────────────────────────────────────────────────────────

    /** Replaces the single primary listener (reader narration). */
    fun setListener(listener: NarrationListener?)

    /** Multi-listener support for process-wide observers (media session). */
    fun addListener(listener: NarrationListener)

    fun removeListener(listener: NarrationListener)

    /**
     * Manually fire a sentence-start event on the active timeline. Used by
     * Cast playback, where the receiver's position — not local synthesis —
     * drives highlight timing.
     */
    fun fireSentenceStarted(text: String, originalText: String = text)

    fun fireNarrationComplete()

    // ── State ────────────────────────────────────────────────────────────────

    fun isInitialized(): Boolean
    fun isPlaying(): Boolean
    fun isNarrating(): Boolean

    // ── Parameters ───────────────────────────────────────────────────────────

    /**
     * Update engine parameters for an ongoing narration. [temperature] and
     * [lsdSteps] are sampling controls specific to the Pocket flow-LM;
     * other engines accept and ignore them.
     */
    fun updateParameters(temperature: Float, lsdSteps: Int) {}

    // ── Narration ────────────────────────────────────────────────────────────

    /**
     * Narrate pre-split sentences, pipelining synthesis with playback.
     * [keepChannelOpen] keeps the pipeline alive across calls so chapters can
     * stream in via [enqueue] without draining playback between them.
     */
    fun narrate(
        sentences: List<String>,
        temperature: Float = 0.7f,
        lsdSteps: Int = 1,
        keepChannelOpen: Boolean = false,
    )

    /** One-shot speak. Cancels any in-progress narration and starts fresh. */
    fun speak(text: String, temperature: Float = 0.7f, lsdSteps: Int = 1)

    /**
     * Append more sentences to the current narration session without stopping
     * playback (chapter prefetch). No-op when nothing is being narrated.
     */
    fun enqueue(
        sentences: List<String>,
        temperature: Float = 0.7f,
        lsdSteps: Int = 1,
        keepChannelOpen: Boolean = false,
    )

    /**
     * Marks an open-ended reader stream complete. Playback continues until
     * all synthesized audio drains, then [NarrationListener.onNarrationComplete] fires.
     */
    fun finishNarration()

    // ── Seamless voice switch (Pocket voices only; other engines no-op safely) ──

    /** Holds the pipeline open across a voice swap. Pair with [finalizeSeamlessSwitch]. */
    fun prepareForSeamlessSwitch() {}

    /** Cancels pending synthesis and drains queued-but-unplayed audio. */
    fun flushPending() {}

    /** Original texts of sentences synthesized but not yet played to completion. */
    fun getSentencesInHardwareBuffer(): List<String> = emptyList()

    /** Releases the hold taken by [prepareForSeamlessSwitch]. */
    fun finalizeSeamlessSwitch() {}

    // ── Transport control ────────────────────────────────────────────────────

    /** Stops synthesis and playback immediately and resets the session. */
    fun stop()

    fun pause()

    fun resume()

    /**
     * Blocking one-shot synthesis for Cast streaming. Returns mono PCM16 at
     * [sampleRateHz], or null when the engine cannot synthesize (not
     * initialized, empty result). Must not be called from the main thread.
     */
    fun synthesizeBlocking(text: String, temperature: Float, lsdSteps: Int): ByteArray?

    companion object {
        const val BYTES_PER_SAMPLE = 2
    }
}
