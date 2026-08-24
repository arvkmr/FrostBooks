package com.krossreg.frostbooksplayer.core.tts

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavHeadersTest {

    private fun parse(header: ByteArray): Map<String, Long> {
        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val values = linkedMapOf<String, Long>()
        values["riff"] = readFourCc(buf, "RIFF")
        values["riffSize"] = buf.int.toLong() and 0xFFFFFFFFL
        readFourCc(buf, "WAVE")
        readFourCc(buf, "fmt ")
        values["fmtSize"] = buf.int.toLong()
        values["audioFormat"] = buf.short.toLong()
        values["channels"] = buf.short.toLong()
        values["sampleRate"] = buf.int.toLong()
        values["byteRate"] = buf.int.toLong()
        values["blockAlign"] = buf.short.toLong()
        values["bitsPerSample"] = buf.short.toLong()
        readFourCc(buf, "data")
        values["dataSize"] = buf.int.toLong() and 0xFFFFFFFFL
        return values
    }

    private fun readFourCc(buf: ByteBuffer, expected: String): Long {
        val bytes = ByteArray(4)
        buf.get(bytes)
        assertArrayEquals(expected.toByteArray(), bytes)
        return 0
    }

    @Test
    fun `complete header describes a 24 kHz pocket payload`() {
        val pcmBytes = 24000 * 2 // one second of mono PCM16 at 24 kHz
        val fields = parse(WavHeaders.complete(24000, pcmBytes))

        assertEquals(1L, fields["audioFormat"])
        assertEquals(1L, fields["channels"])
        assertEquals(24000L, fields["sampleRate"])
        assertEquals(48000L, fields["byteRate"]) // rate × channels × 2 bytes
        assertEquals(2L, fields["blockAlign"])
        assertEquals(16L, fields["bitsPerSample"])
        assertEquals(pcmBytes.toLong(), fields["dataSize"])
        assertEquals((pcmBytes + 36).toLong(), fields["riffSize"])
    }

    @Test
    fun `complete header describes a 44_1 kHz supertonic payload`() {
        val pcmBytes = 44100 * 2
        val fields = parse(WavHeaders.complete(44100, pcmBytes))

        assertEquals(44100L, fields["sampleRate"])
        assertEquals(88200L, fields["byteRate"])
        assertEquals(pcmBytes.toLong(), fields["dataSize"])
    }

    @Test
    fun `streaming header marks sizes as unknown`() {
        val fields = parse(WavHeaders.streaming(44100))

        assertEquals(0xFFFFFFFFL, fields["riffSize"])
        assertEquals(0xFFFFFFFFL, fields["dataSize"])
        assertEquals(44100L, fields["sampleRate"])
        assertEquals(88200L, fields["byteRate"])
    }

    @Test
    fun `header is exactly 44 bytes`() {
        assertEquals(44, WavHeaders.complete(24000, 100).size)
        assertEquals(44, WavHeaders.streaming(24000).size)
    }
}
