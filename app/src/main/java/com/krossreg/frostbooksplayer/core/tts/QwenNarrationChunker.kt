package com.krossreg.frostbooksplayer.core.tts

import kotlin.math.roundToLong

/**
 * Adaptive text grouping used only by Qwen3-TTS. Pocket-TTS keeps its existing
 * one-sentence synthesis path and its own text chunking policy.
 *
 * Qwen's codec starts overlapping CPU generation after the first 64 frames.
 * The 256-slot baseline targets roughly 15-18 seconds; larger Talker caches
 * get a proportionally larger bounded chunk. The model's speaking duration
 * varies considerably by text, so the estimator is updated after every
 * completed Qwen chunk instead of relying on a fixed character limit for a
 * whole book.
 */
internal class QwenNarrationChunker(
    sentences: List<Sentence>,
    initialSecondsPerCharacter: Double = DEFAULT_SECONDS_PER_CHARACTER,
    talkerCacheSlots: Int = DEFAULT_TALKER_CACHE_SLOTS,
) {
    data class Sentence(
        val original: String,
        val processed: String,
        /** Continuation pieces must not create duplicate reader callbacks. */
        val emitMarker: Boolean = true,
    ) {
        val characterUnits: Int = processed.count { !it.isWhitespace() }.coerceAtLeast(1)
    }

    data class Chunk(
        val sentences: List<Sentence>,
        val estimatedSentenceSeconds: List<Double>,
        val secondsPerCharacter: Double,
        val maxAudioFrames: Int = ((estimatedSentenceSeconds.sum() * CODEC_FRAMES_PER_SECOND)
            .toInt()
            .coerceAtLeast(1)),
    ) {
        val text: String = sentences.joinToString(" ") { it.processed }
        val estimatedSeconds: Double = estimatedSentenceSeconds.sum()
        val characterUnits: Int = sentences.sumOf(Sentence::characterUnits)

        /** Starts, in source PCM frames, for approximate reader highlighting. */
        fun sentenceStartFrames(sampleRate: Int): LongArray {
            var elapsed = 0.0
            return LongArray(sentences.size) { index ->
                val start = (elapsed * sampleRate).roundToLong()
                elapsed += estimatedSentenceSeconds[index]
                start
            }
        }
    }

    private val maxSecondsPerChunk = chunkLimitSeconds(talkerCacheSlots)
    // The prompt assembled by Qwen3TtsEngine occupies ten Talker slots for a
    // fixed-language request. Keep two extra slots as a shape/version guard,
    // but do not throw away the former 32-slot + 8% reserve: on a 256 graph
    // that incorrectly forced every long chunk to stop at exactly 206 frames.
    private val maxGenerationFrames = maxGenerationFrames(talkerCacheSlots)
    private val targetSecondsPerChunk = targetSeconds(talkerCacheSlots)
    var secondsPerCharacter: Double = initialSecondsPerCharacter
        private set
    private val pending = sentences
        .filter { it.processed.isNotBlank() }
        .flatMap(::splitOversizedSentence)
        .toMutableList()
    private var nextIndex = 0

    fun nextChunk(): Chunk? {
        if (nextIndex >= pending.size) return null
        val selected = ArrayList<Sentence>()
        val estimates = ArrayList<Double>()
        var total = 0.0

        while (nextIndex < pending.size) {
            var sentence = pending[nextIndex]
            // The speech-rate estimate adapts after each chunk. Re-split the
            // current sentence if the new estimate makes it exceed the cache;
            // otherwise maxAudioFrames could truncate it without a continuation.
            if (estimateSeconds(sentence) > maxSecondsPerChunk) {
                val pieces = splitOversizedSentence(sentence)
                if (pieces.size > 1) {
                    pending.removeAt(nextIndex)
                    pending.addAll(nextIndex, pieces)
                    sentence = pending[nextIndex]
                }
            }
            val estimate = estimateSeconds(sentence)
            val wouldExceedMaximum = selected.isNotEmpty() &&
                total + estimate > maxSecondsPerChunk
            if (wouldExceedMaximum) {
                // A soft-target heuristic previously admitted 18-22 second
                // groups across this hard boundary. Those groups reached the
                // frame cap and cut off the final sentence. Never exceed it.
                break
            }

            selected += sentence
            estimates += estimate
            total += estimate
            nextIndex++

            if (total >= targetSecondsPerChunk) break
        }

        return Chunk(
            selected,
            estimates,
            secondsPerCharacter,
            maxAudioFrames = minOf(
                maxGenerationFrames,
                (total * CODEC_FRAMES_PER_SECOND * GENERATION_HEADROOM)
                    .toInt().coerceAtLeast(1),
            ),
        )
    }

    fun observe(
        chunk: Chunk,
        audioSamples: Long,
        sampleRate: Int,
        completedNaturally: Boolean = true,
    ) {
        // Capped audio is not a duration observation for the supplied text.
        // Feeding it back made the estimator progressively more optimistic,
        // which packed still more text into subsequent capped chunks.
        if (!completedNaturally || audioSamples <= 0L || sampleRate <= 0 ||
            chunk.characterUnits < 20
        ) return
        val observed = (audioSamples / sampleRate.toDouble() / chunk.characterUnits)
            .coerceIn(MIN_SECONDS_PER_CHARACTER, MAX_SECONDS_PER_CHARACTER)
        secondsPerCharacter = (
            secondsPerCharacter * (1.0 - ADAPTATION_WEIGHT) +
                observed * ADAPTATION_WEIGHT
            ).coerceIn(MIN_SECONDS_PER_CHARACTER, MAX_SECONDS_PER_CHARACTER)
    }

    private fun estimateSeconds(sentence: Sentence): Double =
        (sentence.characterUnits * secondsPerCharacter)
            .coerceAtLeast(MIN_SENTENCE_SECONDS)

    private fun splitOversizedSentence(sentence: Sentence): List<Sentence> {
        if (estimateSeconds(sentence) <= maxSecondsPerChunk) return listOf(sentence)
        val maxCharacters = (maxSecondsPerChunk / secondsPerCharacter)
            .toInt()
            .coerceAtLeast(1)
        val words = sentence.processed.trim().split(Regex("\\s+")).filter(String::isNotBlank)
        if (words.size <= 1) {
            return sentence.processed.chunked(maxCharacters).mapIndexed { index, piece ->
                Sentence(
                    original = if (index == 0) sentence.original else "",
                    processed = piece,
                    emitMarker = index == 0 && sentence.emitMarker,
                )
            }
        }
        val pieces = ArrayList<Sentence>()
        var current = StringBuilder()
        for (word in words) {
            val nextLength = if (current.isEmpty()) word.length else current.length + 1 + word.length
            if (current.isNotEmpty() && nextLength > maxCharacters) {
                pieces += Sentence(
                    original = if (pieces.isEmpty()) sentence.original else "",
                    processed = current.toString(),
                    emitMarker = pieces.isEmpty() && sentence.emitMarker,
                )
                current = StringBuilder()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(word)
        }
        if (current.isNotEmpty()) {
            pieces += Sentence(
                original = if (pieces.isEmpty()) sentence.original else "",
                processed = current.toString(),
                emitMarker = pieces.isEmpty() && sentence.emitMarker,
            )
        }
        return pieces.ifEmpty { listOf(sentence) }
    }

    companion object {
        const val DEFAULT_TALKER_CACHE_SLOTS = 256
        const val MIN_SECONDS = 15.0
        const val TARGET_SECONDS = 16.5
        const val MAX_SECONDS = 18.0
        private const val TALKER_FRAMES_PER_SECOND = 12.5
        private const val CODEC_FRAMES_PER_SECOND = TALKER_FRAMES_PER_SECOND
        private const val PROMPT_RESERVE_SLOTS = 32
        private const val GENERATION_PROMPT_RESERVE_SLOTS = 12
        private const val GENERATION_HEADROOM = 1.35
        private const val MIN_SENTENCE_SECONDS = 0.8
        const val DEFAULT_SECONDS_PER_CHARACTER = 0.09
        private const val MIN_SECONDS_PER_CHARACTER = 0.055
        private const val MAX_SECONDS_PER_CHARACTER = 0.16
        private const val ADAPTATION_WEIGHT = 0.35

        fun chunkLimitSeconds(talkerCacheSlots: Int): Double =
            (((talkerCacheSlots - PROMPT_RESERVE_SLOTS).coerceAtLeast(1) /
                TALKER_FRAMES_PER_SECOND) * 0.92)

        fun targetSeconds(talkerCacheSlots: Int): Double =
            chunkLimitSeconds(talkerCacheSlots) * (TARGET_SECONDS / MAX_SECONDS)

        fun maxGenerationFrames(talkerCacheSlots: Int): Int =
            (talkerCacheSlots - GENERATION_PROMPT_RESERVE_SLOTS)
                .coerceAtLeast(1)

    }
}
