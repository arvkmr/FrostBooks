package com.krossreg.frostbooksplayer.core.tts

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Canonical 44-byte PCM WAV headers for the Cast TTS stream. Sample rate
 * follows the active [NarrationEngine]: Pocket synthesizes at 24 kHz,
 * Supertonic-3 at 44.1 kHz — a mismatched header plays chipmunk/slow-mo audio.
 */
object WavHeaders {

    const val CHANNEL_COUNT = 1
    const val BYTES_PER_SAMPLE = NarrationEngine.BYTES_PER_SAMPLE

    /** Header for an endless chunked stream: sizes are 0xFFFFFFFF ("unknown"). */
    fun streaming(sampleRateHz: Int): ByteArray {
        val byteRate = sampleRateHz * CHANNEL_COUNT * BYTES_PER_SAMPLE
        val blockAlign = CHANNEL_COUNT * BYTES_PER_SAMPLE
        return buildHeader(
            riffChunkSize = -1, // 0xFFFFFFFF — unknown total size for streaming
            sampleRateHz = sampleRateHz,
            byteRate = byteRate,
            blockAlign = blockAlign,
            dataSize = -1, // 0xFFFFFFFF — unknown data size for streaming
        )
    }

    /** Header for a complete PCM payload of [pcmDataSize] bytes. */
    fun complete(sampleRateHz: Int, pcmDataSize: Int): ByteArray {
        val totalDataLen = pcmDataSize + 36
        return buildHeader(
            riffChunkSize = totalDataLen,
            sampleRateHz = sampleRateHz,
            byteRate = sampleRateHz * CHANNEL_COUNT * BYTES_PER_SAMPLE,
            blockAlign = CHANNEL_COUNT * BYTES_PER_SAMPLE,
            dataSize = pcmDataSize,
        )
    }

    private fun buildHeader(
        riffChunkSize: Int,
        sampleRateHz: Int,
        byteRate: Int,
        blockAlign: Int,
        dataSize: Int,
    ): ByteArray {
        val header = ByteBuffer.allocate(44)
        header.order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(riffChunkSize)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1.toShort()) // PCM
        header.putShort(CHANNEL_COUNT.toShort())
        header.putInt(sampleRateHz)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort((BYTES_PER_SAMPLE * 8).toShort()) // bits per sample
        header.put("data".toByteArray())
        header.putInt(dataSize)
        return header.array()
    }
}
