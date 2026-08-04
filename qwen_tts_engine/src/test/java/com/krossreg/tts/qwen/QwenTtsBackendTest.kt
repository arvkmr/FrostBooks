package com.krossreg.tts.qwen

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.sin

class QwenTtsBackendTest {
    @Test
    fun pcmConversionClampsAndUsesLittleEndian() {
        val pcm = QwenTtsBackend.floatToPcm16(floatArrayOf(-2f, 0f, 2f))
        assertArrayEquals(
            byteArrayOf(1, 0x80.toByte(), 0, 0, 0xff.toByte(), 0x7f),
            pcm,
        )
    }

    @Test
    fun shortValidSpeakerInputIsReflectedToThreeSeconds() {
        val input = FloatArray(QwenSpeakerEncoder.SAMPLE_RATE) { it.toFloat() }
        val fitted = QwenSpeakerEncoder.fitToThreeSeconds(input)
        assertEquals(QwenSpeakerEncoder.REQUIRED_SAMPLES, fitted.size)
        assertEquals(input.first(), fitted.first())
        assertTrue(fitted.all(Float::isFinite))
    }

    @Test
    fun melFrontendMatchesQwenReferenceSamples() {
        val audio = FloatArray(QwenSpeakerEncoder.REQUIRED_SAMPLES) { index ->
            val time = index.toDouble() / QwenSpeakerEncoder.SAMPLE_RATE
            (0.25 * sin(2.0 * PI * 440.0 * time) +
                0.1 * sin(2.0 * PI * 997.0 * time)).toFloat()
        }
        val mel = QwenSpeakerEncoder.melSpectrogram(audio)
        val indices = intArrayOf(0, 1, 10, 64, 127, 128, 17_940, 35_967)
        val expected = floatArrayOf(
            -1.6920271f, -1.6816607f, -1.1684333f, -4.182111f,
            -6.903318f, -3.4649205f, -5.2172217f, -7.129815f,
        )
        for (index in indices.indices) {
            assertEquals(expected[index], mel[indices[index]], 2e-3f)
        }
    }

    @Test
    fun manifestRejectsAChangedArtifact() {
        val root = Files.createTempDirectory("qwen-manifest-").toFile()
        try {
            val artifacts = QwenTtsBackend.REQUIRED_FILES.mapIndexed { index, name ->
                val file = File(root, name).apply { writeText("artifact-$index") }
                QwenArtifact(name, name, "test", file.length(), QwenArtifactManifest.sha256(file))
            }
            val manifest = QwenArtifactManifest(
                schemaVersion = 1,
                engine = "qwen3_tts",
                destination = "files/qwen_tts/models",
                artifacts = artifacts,
            )
            manifest.validate(root, verifyHashes = true)
            File(root, QwenTtsBackend.REQUIRED_FILES.first()).writeText("same-size-X")
            var rejected = false
            try {
                manifest.validate(root, verifyHashes = true)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue(rejected)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun npyAndNpzFloatArraysRoundTrip() {
        val root = Files.createTempDirectory("qwen-npy-").toFile()
        try {
            val expected = floatArrayOf(-1.25f, 0f, 3.5f)
            val npy = File(root, "values.npy")
            Npy.writeFloats(npy, expected)
            assertArrayEquals(expected, Npy.loadFloats(npy), 0f)

            val npz = File(root, "values.npz")
            ZipOutputStream(npz.outputStream()).use { output ->
                output.putNextEntry(ZipEntry("values.npy"))
                npy.inputStream().use { it.copyTo(output) }
                output.closeEntry()
            }
            assertArrayEquals(expected, Npy.loadNpz(npz, listOf("values")).getValue("values"), 0f)
        } finally {
            root.deleteRecursively()
        }
    }
}
