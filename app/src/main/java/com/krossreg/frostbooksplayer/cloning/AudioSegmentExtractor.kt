package com.krossreg.frostbooksplayer.cloning

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Utility that extracts a segment of audio from any supported file and saves it as a
 * 16-bit PCM mono WAV file suitable for PocketTTS voice cloning.
 *
 * Uses MediaExtractor + MediaCodec to decode audio without playing it through speakers.
 */
object AudioSegmentExtractor {

    private const val TAG = "AudioSegmentExtractor"
    private const val OUTPUT_SAMPLE_RATE = 24000
    private const val OUTPUT_CHANNELS = 1
    private const val OUTPUT_BITS_PER_SAMPLE = 16

    interface ProgressListener {
        fun onProgress(percent: Int)
        fun onComplete(wavPath: String)
        fun onError(message: String)
    }

    /**
     * Extract [durationSeconds] seconds of audio starting at [startSeconds] from [uri],
     * and save as a WAV file in [outputDir].
     *
     * Returns the absolute path of the generated WAV file on success, or null on failure.
     */
    fun extractSegment(
        context: Context,
        uri: Uri,
        startSeconds: Float,
        durationSeconds: Float,
        outputDir: File,
        outputFileName: String,
        listener: ProgressListener? = null
    ): String? {
        return try {
            val extractor = MediaExtractor()
            try {
                context.contentResolver.openTypedAssetFileDescriptor(uri, "audio/*", null)?.use { pfd ->
                    extractor.setDataSource(pfd.fileDescriptor, pfd.startOffset, pfd.length)
                } ?: throw IllegalStateException("Could not open audio file")
            } catch (_: Exception) {
                extractor.setDataSource(context, uri, null)
            }

            val audioTrackIndex = findAudioTrack(extractor)
            if (audioTrackIndex < 0) {
                listener?.onError("No audio track found in file")
                extractor.release()
                return null
            }

            extractor.selectTrack(audioTrackIndex)
            val format = extractor.getTrackFormat(audioTrackIndex)
            val mimeType = format.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm"

            val startUs = (startSeconds * 1_000_000).toLong()
            val endUs = startUs + (durationSeconds * 1_000_000).toLong()
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            val codec = MediaCodec.createDecoderByType(mimeType)
            codec.configure(format, null, null, 0)
            codec.start()

            val pcmData = ByteArrayOutputStream()
            val outputBufferInfo = MediaCodec.BufferInfo()
            
            var sawInputEOS = false
            var sawOutputEOS = false
            val decodeStartTime = System.currentTimeMillis()
            val wallTimeout = (durationSeconds * 1000).toLong() + 10000 // 10s safety margin

            while (!sawOutputEOS) {
                // Safety timeout to prevent infinite loops
                if (System.currentTimeMillis() - decodeStartTime > wallTimeout) {
                    Log.w(TAG, "Decoding timed out")
                    break
                }

                if (!sawInputEOS) {
                    val inputIndex = codec.dequeueInputBuffer(10000)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                        if (inputBuffer != null) {
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            val presentationTimeUs = extractor.sampleTime
                            
                            if (sampleSize < 0 || presentationTimeUs > endUs) {
                                codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInputEOS = true
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, sampleSize, presentationTimeUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outputIndex = codec.dequeueOutputBuffer(outputBufferInfo, 10000)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        Log.d(TAG, "Output format changed: ${codec.getOutputFormat()}")
                    }
                    outputIndex >= 0 -> {
                        if ((outputBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEOS = true
                        }

                        val outputBuffer = codec.getOutputBuffer(outputIndex)
                        if (outputBuffer != null && outputBufferInfo.size > 0) {
                            // Only collect data that is within our requested window
                            if (outputBufferInfo.presentationTimeUs >= startUs) {
                                val data = ByteArray(outputBufferInfo.size)
                                outputBuffer.get(data)
                                pcmData.write(data)
                            }
                        }
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                    outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (sawInputEOS) {
                            // If we already sent EOS and get nothing back, assume we're done
                            sawOutputEOS = true
                        }
                    }
                }

                // Update progress based on presentation time
                val currentUs = outputBufferInfo.presentationTimeUs.coerceAtLeast(startUs)
                val progressPercent = if (durationSeconds > 0) {
                    ((currentUs - startUs) * 100 / (durationSeconds * 1_000_000)).toInt().coerceIn(0, 99)
                } else 0
                listener?.onProgress(progressPercent)
            }

            codec.stop()
            codec.release()
            extractor.release()

            val pcmBytes = pcmData.toByteArray()
            if (pcmBytes.isEmpty()) {
                listener?.onError("No audio data extracted")
                return null
            }

            val monoPcm = convertToMono16(pcmBytes, format)
            val outFile = File(outputDir, outputFileName)
            writeWavFile(outFile, monoPcm, OUTPUT_SAMPLE_RATE)

            listener?.onProgress(100)
            listener?.onComplete(outFile.absolutePath)
            Log.i(TAG, "Extracted ${monoPcm.size / 2} samples to ${outFile.absolutePath}")
            outFile.absolutePath

        } catch (e: Exception) {
            Log.e(TAG, "Extraction failed", e)
            listener?.onError("Extraction failed: ${e.message}")
            null
        }
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) return i
        }
        return -1
    }

    private fun getFormatInteger(format: MediaFormat, key: String, default: Int): Int {
        return try {
            format.getInteger(key)
        } catch (_: Exception) {
            default
        }
    }

    private fun convertToMono16(pcmData: ByteArray, sourceFormat: MediaFormat): ByteArray {
        val sourceSampleRate = getFormatInteger(sourceFormat, MediaFormat.KEY_SAMPLE_RATE, 48000)
        val sourceChannels = getFormatInteger(sourceFormat, MediaFormat.KEY_CHANNEL_COUNT, 2)

        val bytesPerSample = 2 // 16-bit
        val totalFrames = pcmData.size / (bytesPerSample * sourceChannels)

        if (totalFrames == 0) return ByteArray(0)

        // Use Long for intermediate calculation to prevent overflow
        val targetFrames = (totalFrames.toLong() * OUTPUT_SAMPLE_RATE / sourceSampleRate).toInt()
        val result = ByteArray(targetFrames * bytesPerSample)

        for (i in 0 until targetFrames) {
            // Map target frame index to source frame index using Long to avoid overflow
            val srcFrameIndex = (i.toLong() * totalFrames / targetFrames).toInt()
            val srcBaseOffset = srcFrameIndex * sourceChannels * bytesPerSample
            
            var sum = 0
            for (ch in 0 until sourceChannels) {
                val offset = srcBaseOffset + ch * bytesPerSample
                if (offset + 1 < pcmData.size) {
                    // Read 16-bit little-endian signed sample
                    val low = pcmData[offset].toInt() and 0xFF
                    val high = pcmData[offset + 1].toInt() // Sign extended
                    val sample = (high shl 8) or low
                    sum += sample
                }
            }
            val monoSample = (sum / sourceChannels).coerceIn(-32768, 32767)
            result[i * 2] = (monoSample and 0xFF).toByte()
            result[i * 2 + 1] = (monoSample shr 8 and 0xFF).toByte()
        }

        return result
    }

    private fun writeWavFile(file: File, pcmData: ByteArray, sampleRate: Int) {
        val dataSize = pcmData.size
        val bufferSize = dataSize + 36

        FileOutputStream(file).use { fos ->
            writeString(fos, "RIFF")
            writeInt(fos, bufferSize)
            writeString(fos, "WAVE")

            writeString(fos, "fmt ")
            writeInt(fos, 16)
            writeShort(fos, 1.toShort())
            writeShort(fos, OUTPUT_CHANNELS.toShort())
            writeInt(fos, sampleRate)
            writeInt(fos, sampleRate * OUTPUT_CHANNELS * (OUTPUT_BITS_PER_SAMPLE / 8))
            writeShort(fos, (OUTPUT_CHANNELS * (OUTPUT_BITS_PER_SAMPLE / 8)).toShort())
            writeShort(fos, OUTPUT_BITS_PER_SAMPLE.toShort())

            writeString(fos, "data")
            writeInt(fos, dataSize)
            fos.write(pcmData)
        }
    }

    /**
     * Change the speed of a WAV file without changing the pitch.
     * Uses a simplified SOLA (Synchronized Overlap-Add) algorithm.
     */
    fun changeSpeed(inputFile: File, outputFile: File, speed: Float) {
        if (speed == 1.0f) {
            inputFile.copyTo(outputFile, overwrite = true)
            return
        }

        val pcmData = readWavPcm(inputFile)
        Log.d(TAG, "changeSpeed: read ${pcmData.size} bytes from ${inputFile.name}")
        if (pcmData.isEmpty()) {
            Log.e(TAG, "changeSpeed: no PCM data found in ${inputFile.name}")
            return
        }
        val processedPcm = SolaProcessor.process(pcmData, speed)
        Log.d(TAG, "changeSpeed: processed to ${processedPcm.size} bytes for ${outputFile.name}")
        writeWavFile(outputFile, processedPcm, OUTPUT_SAMPLE_RATE)
    }

    private fun readWavPcm(file: File): ByteArray {
        val bytes = file.readBytes()
        // Simple WAV parser: find "data" chunk
        var offset = 12 // Skip RIFF header
        while (offset + 8 <= bytes.size) {
            val chunkId = String(bytes, offset, 4)
            val chunkSize = readIntLE(bytes, offset + 4)
            if (chunkId == "data") {
                val dataStart = offset + 8
                val dataEnd = (dataStart + chunkSize).coerceAtMost(bytes.size)
                return bytes.copyOfRange(dataStart, dataEnd)
            }
            // Move to next chunk, ensuring we don't get stuck if chunkSize is 0
            offset += 8 + chunkSize
            if (chunkSize < 0) break // Safety
        }
        return ByteArray(0)
    }

    private fun readIntLE(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    /**
     * A basic Synchronized Overlap-Add (SOLA) implementation for time-stretching.
     * Works by overlapping segments of audio at points of high similarity (cross-correlation).
     */
    private object SolaProcessor {
        private const val FRAME_SIZE = 1024
        private const val OVERLAP_SIZE = 256
        private const val SEARCH_RANGE = 128

        fun process(inputPcm: ByteArray, speed: Float): ByteArray {
            if (inputPcm.isEmpty()) return ByteArray(0)
            
            val inputShorts = ShortArray(inputPcm.size / 2)
            for (i in inputShorts.indices) {
                val low = inputPcm[i * 2].toInt() and 0xFF
                val high = inputPcm[i * 2 + 1].toInt()
                inputShorts[i] = ((high shl 8) or low).toShort()
            }

            val outputShorts = mutableListOf<Short>()
            var inputIdx = 0
            val hopSize = (FRAME_SIZE * speed).toInt().coerceAtLeast(1)

            // Copy first frame
            val firstFrameSize = FRAME_SIZE.coerceAtMost(inputShorts.size)
            for (i in 0 until firstFrameSize) {
                outputShorts.add(inputShorts[i])
            }
            inputIdx = hopSize

            while (inputIdx + FRAME_SIZE + SEARCH_RANGE < inputShorts.size) {
                // Find best overlap position within SEARCH_RANGE
                val lastOutputOverlapStart = outputShorts.size - OVERLAP_SIZE
                if (lastOutputOverlapStart < 0) break
                
                var bestOffset = 0
                var maxCorr = -Double.MAX_VALUE

                for (offset in -SEARCH_RANGE..SEARCH_RANGE) {
                    val corr = calculateCrossCorrelation(
                        outputShorts, lastOutputOverlapStart,
                        inputShorts, inputIdx + offset,
                        OVERLAP_SIZE
                    )
                    if (corr > maxCorr) {
                        maxCorr = corr
                        bestOffset = offset
                    }
                }

                // Overlap-add
                val startIdx = inputIdx + bestOffset
                for (i in 0 until OVERLAP_SIZE) {
                    val weight = i.toFloat() / OVERLAP_SIZE
                    val outIdx = lastOutputOverlapStart + i
                    val combined = (outputShorts[outIdx] * (1.0f - weight) + inputShorts[startIdx + i] * weight).toInt()
                    outputShorts[outIdx] = combined.coerceIn(-32768, 32767).toShort()
                }

                // Add remaining part of the frame
                for (i in OVERLAP_SIZE until FRAME_SIZE) {
                    outputShorts.add(inputShorts[startIdx + i])
                }

                inputIdx += hopSize
            }

            val result = ByteArray(outputShorts.size * 2)
            for (i in outputShorts.indices) {
                val s = outputShorts[i].toInt()
                result[i * 2] = (s and 0xFF).toByte()
                result[i * 2 + 1] = (s shr 8 and 0xFF).toByte()
            }
            return result
        }

        private fun calculateCrossCorrelation(
            out: List<Short>, outStart: Int,
            inp: ShortArray, inpStart: Int,
            len: Int
        ): Double {
            var sum = 0.0
            for (i in 0 until len) {
                sum += out[outStart + i].toDouble() * inp[inpStart + i].toDouble()
            }
            return sum
        }
    }

    private fun writeShort(fos: FileOutputStream, value: Short) {
        fos.write(value.toInt() and 0xFF)
        fos.write((value.toInt() shr 8) and 0xFF)
    }

    private fun writeInt(fos: FileOutputStream, value: Int) {
        fos.write(value and 0xFF)
        fos.write((value shr 8) and 0xFF)
        fos.write((value shr 16) and 0xFF)
        fos.write((value shr 24) and 0xFF)
    }

    private fun writeString(fos: FileOutputStream, value: String) {
        for (c in value) fos.write(c.code)
    }
}