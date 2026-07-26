package com.krossreg.frostbooksplayer.core.narration

import kotlin.math.abs

internal object NeuTtsReaderText {
    /**
     * NeuTTS tends to add an exaggerated stop when an independently synthesized chunk ends in
     * a period or comma. Internal punctuation remains untouched because it still carries prosody.
     */
    fun withoutTerminalStop(text: String): String {
        val trimmed = text.trimEnd()
        val withoutStop = trimmed.dropLastWhile { it == '.' || it == ',' }.trimEnd()
        return withoutStop.ifEmpty { trimmed }
    }
}

internal object NeuTtsPcmBoundary {
    const val LEADING_SILENCE_SAMPLES = 1_200 // 50 ms at 24 kHz
    private const val SILENCE_AMPLITUDE = 96
    private const val TAIL_MARGIN_SAMPLES = 960 // 40 ms at 24 kHz
    private const val FIXED_END_CUT_SAMPLES = 2_400 // 100 ms at 24 kHz
    private const val FADE_OUT_SAMPLES = 480 // 20 ms click-free final edge

    fun replaceLeadingWithSilence(pcm16Le: ByteArray, samples: Int): ByteArray {
        if (samples <= 0 || pcm16Le.isEmpty()) return pcm16Le
        val result = pcm16Le.copyOf()
        val bytesToClear = (samples.coerceAtMost(result.size / 2) * 2)
        result.fill(0, fromIndex = 0, toIndex = bytesToClear)
        return result
    }

    /**
     * Removes the final 100 ms of generated PCM unconditionally, trims any remaining silence,
     * and fades the new audible endpoint before the reader's explicit boundary silence.
     */
    fun trimTrailingSilence(pcm16Le: ByteArray): ByteArray {
        val sampleCount = pcm16Le.size / 2
        if (sampleCount == 0) return pcm16Le
        val choppedSampleCount = (sampleCount - FIXED_END_CUT_SAMPLES).coerceAtLeast(0)
        if (choppedSampleCount == 0) return ByteArray(0)
        val chopped = pcm16Le.copyOf(choppedSampleCount * 2)

        var lastAudibleSample = -1
        for (sample in choppedSampleCount - 1 downTo 0) {
            if (abs(sampleAt(chopped, sample)) > SILENCE_AMPLITUDE) {
                lastAudibleSample = sample
                break
            }
        }

        val keptSamples = if (lastAudibleSample < 0) {
            TAIL_MARGIN_SAMPLES.coerceAtMost(choppedSampleCount)
        } else {
            (lastAudibleSample + 1 + TAIL_MARGIN_SAMPLES).coerceAtMost(choppedSampleCount)
        }
        val fadeEndSample = when {
            lastAudibleSample >= 0 -> (lastAudibleSample + 1).coerceAtMost(keptSamples)
            else -> keptSamples
        }
        return fadeOut(
            bytes = chopped.copyOf(keptSamples * 2),
            fadeEndSample = fadeEndSample,
        )
    }

    private fun fadeOut(bytes: ByteArray, fadeEndSample: Int): ByteArray {
        val fadeSamples = FADE_OUT_SAMPLES.coerceAtMost(fadeEndSample)
        val fadeStart = fadeEndSample - fadeSamples
        for (sample in fadeStart until fadeEndSample) {
            val remaining = fadeEndSample - sample - 1
            val faded = sampleAt(bytes, sample) * remaining / fadeSamples
            putSample(bytes, sample, faded)
        }
        return bytes
    }

    private fun sampleAt(bytes: ByteArray, sample: Int): Int {
        val byteIndex = sample * 2
        return ((bytes[byteIndex].toInt() and 0xff) or
            (bytes[byteIndex + 1].toInt() shl 8)).toShort().toInt()
    }

    private fun putSample(bytes: ByteArray, sample: Int, value: Int) {
        val byteIndex = sample * 2
        bytes[byteIndex] = (value and 0xff).toByte()
        bytes[byteIndex + 1] = (value shr 8).toByte()
    }
}

internal object ReaderNarrationBatcher {
    const val TARGET_MIN_WORDS = 24
    const val PREFERRED_MAX_WORDS = 30
    const val SHORT_SENTENCE_WORDS = 6
    const val SENTENCE_PAUSE_MS = 260
    const val PARAGRAPH_PAUSE_MS = 600
    private const val MAX_CHARACTERS = 500

    /**
     * With emotion enabled, only a sentence below [SHORT_SENTENCE_WORDS] starts a batch and
     * dialogue remains a hard boundary. With emotion disabled, all same-chapter neutral material
     * is batched. Batches prefer 24-30 words so autoregressive decode does not drift toward the
     * much slower 500-character ceiling.
     */
    fun batch(
        segments: List<ReaderNarrationSegment>,
        batchAll: Boolean = false,
    ): List<ReaderNarrationSegment> {
        if (segments.isEmpty()) return emptyList()
        val result = mutableListOf<ReaderNarrationSegment>()
        val narrationRun = mutableListOf<ReaderNarrationSegment>()

        fun flushNarrationRun() {
            if (narrationRun.isEmpty()) return
            val groups = if (batchAll) batchWholeRun(narrationRun) else batchOnlyShortSentences(narrationRun)
            result += groups.map(::combine)
            narrationRun.clear()
        }

        var runChapter: Int? = null
        var runParagraph: String? = null
        segments.forEach { segment ->
            if (segment.isDialogue && !batchAll) {
                flushNarrationRun()
                result += segment
                runChapter = null
                runParagraph = null
            } else {
                if (runChapter != null &&
                    (runChapter != segment.chapterIndex || runParagraph != segment.paragraphId)
                ) {
                    flushNarrationRun()
                }
                runChapter = segment.chapterIndex
                runParagraph = segment.paragraphId
                narrationRun += segment
            }
        }
        flushNarrationRun()
        return result.mapIndexed { index, segment ->
            val next = result.getOrNull(index + 1)
            val paragraphBoundary = next == null ||
                segment.chapterIndex != next.chapterIndex ||
                segment.paragraphId != next.paragraphId
            segment.copy(
                pauseAfterMs = if (paragraphBoundary) PARAGRAPH_PAUSE_MS else SENTENCE_PAUSE_MS,
            )
        }
    }

    private fun batchWholeRun(run: List<ReaderNarrationSegment>): List<MutableList<ReaderNarrationSegment>> {
        val groups = mutableListOf<MutableList<ReaderNarrationSegment>>()
        var current = mutableListOf<ReaderNarrationSegment>()
        var currentWords = 0
        run.forEach { segment ->
            val segmentWords = wordCount(segment.text)
            if (current.isNotEmpty() && (!fits(current, segment) ||
                    (currentWords >= SHORT_SENTENCE_WORDS && currentWords + segmentWords > PREFERRED_MAX_WORDS))
            ) {
                groups += current
                current = mutableListOf()
                currentWords = 0
            }
            current += segment
            currentWords += segmentWords
            if (currentWords >= TARGET_MIN_WORDS) {
                groups += current
                current = mutableListOf()
                currentWords = 0
            }
        }
        if (current.isNotEmpty()) {
            // Only fold a tiny tail back. Merging every sub-24-word tail was the source of
            // paragraph-sized requests and worsening RTF on later acoustic tokens.
            val previous = groups.lastOrNull()
            if (previous != null && wordCount(current) < SHORT_SENTENCE_WORDS && fits(previous, current)) {
                previous += current
            } else {
                groups += current
            }
        }
        return groups
    }

    private fun batchOnlyShortSentences(
        run: List<ReaderNarrationSegment>,
    ): List<MutableList<ReaderNarrationSegment>> {
        val groups = mutableListOf<MutableList<ReaderNarrationSegment>>()
        var index = 0
        while (index < run.size) {
            val segment = run[index]
            if (wordCount(segment.text) >= SHORT_SENTENCE_WORDS) {
                groups += mutableListOf(segment)
                index++
                continue
            }

            val batch = mutableListOf(segment)
            var words = wordCount(segment.text)
            index++
            while (index < run.size && words < TARGET_MIN_WORDS && fits(batch, run[index])) {
                val nextWords = wordCount(run[index].text)
                if (words >= SHORT_SENTENCE_WORDS && words + nextWords > PREFERRED_MAX_WORDS) break
                batch += run[index]
                words += nextWords
                index++
            }

            // A short tail is better attached to the preceding request than synthesized alone.
            val previous = groups.lastOrNull()
            if (words < SHORT_SENTENCE_WORDS && previous != null && fits(previous, batch)) {
                previous += batch
            } else {
                groups += batch
            }
        }
        return groups
    }

    private fun fits(
        existing: List<ReaderNarrationSegment>,
        additional: ReaderNarrationSegment,
    ): Boolean = combinedCharacters(existing) + 1 + additional.text.length <= MAX_CHARACTERS

    private fun fits(
        existing: List<ReaderNarrationSegment>,
        additional: List<ReaderNarrationSegment>,
    ): Boolean = combinedCharacters(existing) + 1 + combinedCharacters(additional) <= MAX_CHARACTERS

    private fun combinedCharacters(segments: List<ReaderNarrationSegment>): Int =
        segments.sumOf { it.text.length } + (segments.size - 1).coerceAtLeast(0)

    private fun combine(segments: List<ReaderNarrationSegment>): ReaderNarrationSegment {
        if (segments.size == 1 && segments.single().cues.isNotEmpty()) return segments.single()
        val first = segments.first()
        val last = segments.last()
        val cues = segments.flatMap { segment ->
            segment.cues.ifEmpty {
                listOf(
                    ReaderNarrationCue(
                        id = segment.id,
                        chapterIndex = segment.chapterIndex,
                        start = segment.start,
                        end = segment.end,
                        text = segment.text,
                        paragraphId = segment.paragraphId,
                    ),
                )
            }
        }
        return ReaderNarrationSegment(
            id = "batch:${first.chapterIndex}:${first.start}:${last.end}",
            chapterIndex = first.chapterIndex,
            start = first.start,
            end = last.end,
            text = segments.mapIndexed { index, segment ->
                val text = segment.text.trim()
                val terminal = text.lastOrNull()
                if (index < segments.lastIndex && (terminal == null || terminal !in ".!?;:,")) "$text." else text
            }.joinToString(" "),
            emotion = first.emotion,
            isDialogue = false,
            paragraphId = first.paragraphId,
            cues = cues,
        )
    }

    private fun wordCount(text: String): Int = text.splitToSequence(Regex("\\s+"))
        .count { it.isNotBlank() }

    private fun wordCount(segments: List<ReaderNarrationSegment>): Int = segments.sumOf { wordCount(it.text) }
}
