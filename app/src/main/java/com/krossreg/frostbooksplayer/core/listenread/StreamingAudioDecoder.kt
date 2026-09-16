package com.krossreg.frostbooksplayer.core.listenread

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

interface StreamingAudioDecoder {
    /** Decode only this logical window. The returned PCM is 16 kHz mono Float32. */
    suspend fun decodeWindow(
        context: Context,
        source: Uri,
        headers: Map<String, String> = emptyMap(),
        absoluteStartMs: Long,
        durationMs: Long,
    ): FloatArray
}

class MediaCodecStreamingAudioDecoder : StreamingAudioDecoder {
    override suspend fun decodeWindow(
        context: Context,
        source: Uri,
        headers: Map<String, String>,
        absoluteStartMs: Long,
        durationMs: Long,
    ): FloatArray = withContext(Dispatchers.IO) {
        require(durationMs > 0)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, source, headers.takeIf { it.isNotEmpty() })
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("No audio track in $source")
            extractor.selectTrack(trackIndex)
            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalArgumentException("Audio track has no MIME type")
            codec = MediaCodec.createDecoderByType(mime).also {
                it.configure(inputFormat, null, null, 0)
                it.start()
            }

            val startUs = absoluteStartMs * 1_000L
            val endUs = (absoluteStartMs + durationMs) * 1_000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            var outputRate = inputFormat.intOr(MediaFormat.KEY_SAMPLE_RATE, 48_000)
            var outputChannels = inputFormat.intOr(MediaFormat.KEY_CHANNEL_COUNT, 2)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            var inputEnded = false
            var outputEnded = false
            val monoChunks = ArrayList<FloatArray>()
            val info = MediaCodec.BufferInfo()

            while (!outputEnded) {
                coroutineContext.ensureActive()
                if (!inputEnded) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val sampleTime = extractor.sampleTime
                        val input = codec.getInputBuffer(inputIndex)!!
                        input.clear()
                        if (sampleTime < 0 || sampleTime >= endUs) {
                            codec.queueInputBuffer(
                                inputIndex, 0, 0, max(startUs, sampleTime),
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputEnded = true
                        } else {
                            val size = extractor.readSampleData(input, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inputIndex, 0, 0, sampleTime, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEnded = true
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, size, sampleTime, extractor.sampleFlags)
                                extractor.advance()
                            }
                        }
                    }
                }

                when (val outputIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = codec.outputFormat
                        outputRate = format.intOr(MediaFormat.KEY_SAMPLE_RATE, outputRate)
                        outputChannels = format.intOr(MediaFormat.KEY_CHANNEL_COUNT, outputChannels)
                        pcmEncoding = format.intOr(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> if (outputIndex >= 0) {
                        if (info.size > 0) {
                            val output = codec.getOutputBuffer(outputIndex)!!.duplicate().apply {
                                order(ByteOrder.LITTLE_ENDIAN)
                                position(info.offset)
                                limit(info.offset + info.size)
                            }
                            val bytesPerSample = when (pcmEncoding) {
                                AudioFormat.ENCODING_PCM_8BIT -> 1
                                AudioFormat.ENCODING_PCM_16BIT -> 2
                                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                                AudioFormat.ENCODING_PCM_FLOAT,
                                AudioFormat.ENCODING_PCM_32BIT -> 4
                                else -> throw IllegalArgumentException("Unsupported decoded PCM encoding $pcmEncoding")
                            }
                            val frameCount = output.remaining() / bytesPerSample / outputChannels
                            val frameStartUs = info.presentationTimeUs
                            val firstFrame = ceil(
                                ((startUs - frameStartUs).coerceAtLeast(0L) * outputRate) / 1_000_000.0
                            ).toInt().coerceAtMost(frameCount)
                            val lastFrame = ceil(
                                ((endUs - frameStartUs).coerceAtLeast(0L) * outputRate) / 1_000_000.0
                            ).toInt().coerceIn(firstFrame, frameCount)
                            val mono = FloatArray(lastFrame - firstFrame)
                            for (frame in 0 until frameCount) {
                                var sum = 0f
                                repeat(outputChannels) {
                                    sum += when (pcmEncoding) {
                                        AudioFormat.ENCODING_PCM_FLOAT -> output.float
                                        AudioFormat.ENCODING_PCM_8BIT ->
                                            ((output.get().toInt() and 0xff) - 128) / 128f
                                        AudioFormat.ENCODING_PCM_16BIT -> output.short / 32768f
                                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                                            val b0 = output.get().toInt() and 0xff
                                            val b1 = output.get().toInt() and 0xff
                                            val b2 = output.get().toInt()
                                            val signed = b0 or (b1 shl 8) or (b2 shl 16)
                                            signed / 8_388_608f
                                        }
                                        AudioFormat.ENCODING_PCM_32BIT -> output.int / 2_147_483_648f
                                        else -> 0f
                                    }
                                }
                                if (frame in firstFrame until lastFrame) {
                                    mono[frame - firstFrame] = (sum / outputChannels).coerceIn(-1f, 1f)
                                }
                            }
                            if (mono.isNotEmpty()) monoChunks += mono
                        }
                        outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
            resample(monoChunks, outputRate, TARGET_SAMPLE_RATE)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    private fun MediaFormat.intOr(key: String, fallback: Int): Int =
        if (containsKey(key)) getInteger(key) else fallback

    private fun resample(chunks: List<FloatArray>, inputRate: Int, outputRate: Int): FloatArray {
        val inputSize = chunks.sumOf(FloatArray::size)
        if (inputSize == 0) return FloatArray(0)
        val input = FloatArray(inputSize)
        var offset = 0
        chunks.forEach { chunk ->
            chunk.copyInto(input, offset)
            offset += chunk.size
        }
        if (inputRate == outputRate) return input
        val outputSize = (input.size.toLong() * outputRate / inputRate).toInt()
        return FloatArray(outputSize) { index ->
            val position = index.toDouble() * inputRate / outputRate
            val left = position.toInt().coerceIn(0, input.lastIndex)
            val right = (left + 1).coerceAtMost(input.lastIndex)
            val fraction = (position - left).toFloat()
            input[left] + (input[right] - input[left]) * fraction
        }
    }

    private companion object {
        const val TARGET_SAMPLE_RATE = 16_000
    }
}

object SilenceBoundary {
    /** Selects a low-energy cut while remaining close to the target segment duration. */
    fun findCutMs(samples: FloatArray, isFinalWindow: Boolean): Long {
        if (samples.isEmpty()) return 0L
        val availableMs = samples.size * 1_000L / 16_000L
        if (isFinalWindow || availableMs <= ListenReadConfig.MIN_SEGMENT_MS) return availableMs
        val minSample = (ListenReadConfig.MIN_SEGMENT_MS * 16).toInt().coerceAtMost(samples.lastIndex)
        val maxSample = (minOf(ListenReadConfig.MAX_SEGMENT_MS, availableMs) * 16).toInt()
            .coerceAtMost(samples.size)
        val targetSample = (ListenReadConfig.TARGET_SEGMENT_MS * 16).toInt().coerceIn(minSample, maxSample)
        val window = 640 // 40 ms
        var best = targetSample
        var bestCost = Float.MAX_VALUE
        var cursor = minSample
        while (cursor < maxSample) {
            val from = (cursor - window / 2).coerceAtLeast(0)
            val to = (cursor + window / 2).coerceAtMost(samples.size)
            var energy = 0.0
            for (i in from until to) energy += samples[i] * samples[i]
            val rms = sqrt(energy / (to - from).coerceAtLeast(1)).toFloat()
            val distance = abs(cursor - targetSample).toFloat() / (targetSample - minSample).coerceAtLeast(1)
            val cost = rms + 0.015f * distance
            if (cost < bestCost) {
                bestCost = cost
                best = cursor
            }
            cursor += window
        }
        return best / 16L
    }

    /**
     * Sample offset where speech energy first clears the onset threshold within
     * [0, limitExclusive), or 0 when the window already begins with speech (or
     * stays silent within the search limit). Anchoring an ASR segment at the
     * onset rather than the decode cursor keeps sentence highlighting from
     * lagging by the length of each leading pause.
     */
    fun speechOnsetSample(samples: FloatArray, limitExclusive: Int = samples.size): Int {
        if (limitExclusive <= ONSET_WINDOW_SAMPLES) return 0
        val searchEnd = minOf(limitExclusive, samples.size, ONSET_SEARCH_LIMIT_SAMPLES)
        var cursor = ONSET_WINDOW_SAMPLES
        while (cursor <= searchEnd) {
            var energy = 0.0
            for (i in cursor - ONSET_WINDOW_SAMPLES until cursor) energy += samples[i] * samples[i]
            if (sqrt(energy / ONSET_WINDOW_SAMPLES) >= ONSET_RMS) return cursor - ONSET_WINDOW_SAMPLES
            cursor += ONSET_HOP_SAMPLES
        }
        return 0
    }

    private const val ONSET_WINDOW_SAMPLES = 2_560 // 160 ms
    private const val ONSET_HOP_SAMPLES = 640      // 40 ms
    private const val ONSET_RMS = 0.01
    private const val ONSET_SEARCH_LIMIT_SAMPLES = 96_000 // 6 s
}
