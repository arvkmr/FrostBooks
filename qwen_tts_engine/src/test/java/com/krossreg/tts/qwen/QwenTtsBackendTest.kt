package com.krossreg.tts.qwen

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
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
    fun autoTalkerPolicyPrefersSpeedFirstInt8Artifact() {
        val root = Files.createTempDirectory("qwen-talker-int8-").toFile()
        try {
            File(root, QwenTalkerModelPolicy.INT8_FILE).writeText("int8")
            File(root, QwenTalkerModelPolicy.CANONICAL_FILE).writeText("fp32")
            val selection = QwenTalkerModelPolicy.select(
                root,
                QwenTalkerModelPolicy.Preference.AUTO,
            )
            assertEquals(QwenTalkerModelPolicy.INT8_FILE, selection.file)
            assertNull(selection.fallbackReason)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun talkerPolicyPrefersRequestedFp32Artifact() {
        val root = Files.createTempDirectory("qwen-talker-policy-").toFile()
        try {
            File(root, QwenTalkerModelPolicy.INT4_CACHE_512_FILE).writeText("legacy-512")
            File(root, QwenTalkerModelPolicy.FP32_CACHE_512_FILE).writeText("512")
            val selection = QwenTalkerModelPolicy.select(
                root,
                QwenTalkerModelPolicy.Preference.CACHE_512,
            )
            assertEquals(QwenTalkerModelPolicy.FP32_CACHE_512_FILE, selection.file)
            assertEquals(512, selection.requestedSlots)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun autoTalkerPolicyFallsBackToCanonicalArtifact() {
        val root = Files.createTempDirectory("qwen-talker-auto-").toFile()
        try {
            File(root, QwenTalkerModelPolicy.CANONICAL_FILE).writeText("legacy")
            val selection = QwenTalkerModelPolicy.select(
                root,
                QwenTalkerModelPolicy.Preference.AUTO,
            )
            assertEquals(QwenTalkerModelPolicy.CANONICAL_FILE, selection.file)
            assertTrue(selection.fallbackReason.orEmpty().contains("cache size"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun explicit512PolicyAcceptsTheVerifiedFp32Artifact() {
        val root = Files.createTempDirectory("qwen-talker-fp32-512-").toFile()
        try {
            File(root, QwenTalkerModelPolicy.FP32_CACHE_512_FILE).writeText("512")
            val selection = QwenTalkerModelPolicy.select(
                root,
                QwenTalkerModelPolicy.Preference.CACHE_512,
            )
            assertEquals(QwenTalkerModelPolicy.FP32_CACHE_512_FILE, selection.file)
            assertEquals(512, selection.requestedSlots)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun explicit256PolicyAcceptsFp32ProfileAndCanonicalArtifacts() {
        val root = Files.createTempDirectory("qwen-talker-fp32-256-").toFile()
        try {
            File(root, QwenTalkerModelPolicy.FP32_CACHE_256_FILE).writeText("profile")
            File(root, QwenTalkerModelPolicy.CANONICAL_FILE).writeText("canonical")
            val selection = QwenTalkerModelPolicy.select(
                root,
                QwenTalkerModelPolicy.Preference.CACHE_256,
            )
            assertEquals(QwenTalkerModelPolicy.CANONICAL_FILE, selection.file)
            root.resolve(QwenTalkerModelPolicy.CANONICAL_FILE).delete()
            val profileSelection = QwenTalkerModelPolicy.select(
                root,
                QwenTalkerModelPolicy.Preference.CACHE_256,
            )
            assertEquals(QwenTalkerModelPolicy.FP32_CACHE_256_FILE, profileSelection.file)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun autoPolicyUsesFp32_256BeforeFp32_512WhenInt4IsAbsent() {
        val root = Files.createTempDirectory("qwen-talker-auto-fp32-").toFile()
        try {
            File(root, QwenTalkerModelPolicy.CANONICAL_FILE).writeText("256")
            File(root, QwenTalkerModelPolicy.FP32_CACHE_256_FILE).writeText("256-profile")
            File(root, QwenTalkerModelPolicy.FP32_CACHE_512_FILE).writeText("512")
            val selection = QwenTalkerModelPolicy.select(
                root,
                QwenTalkerModelPolicy.Preference.AUTO,
            )
            assertEquals(QwenTalkerModelPolicy.CANONICAL_FILE, selection.file)
            root.resolve(QwenTalkerModelPolicy.CANONICAL_FILE).delete()
            assertEquals(
                QwenTalkerModelPolicy.FP32_CACHE_256_FILE,
                QwenTalkerModelPolicy.select(
                    root,
                    QwenTalkerModelPolicy.Preference.AUTO,
                ).file,
            )
            root.resolve(QwenTalkerModelPolicy.FP32_CACHE_256_FILE).delete()
            assertEquals(
                QwenTalkerModelPolicy.FP32_CACHE_512_FILE,
                QwenTalkerModelPolicy.select(
                    root,
                    QwenTalkerModelPolicy.Preference.AUTO,
                ).file,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun autoPolicyKeepsInt4_256AheadOfFp32_512() {
        val root = Files.createTempDirectory("qwen-talker-auto-order-").toFile()
        try {
            File(root, QwenTalkerModelPolicy.INT4_CACHE_256_FILE).writeText("256")
            File(root, QwenTalkerModelPolicy.FP32_CACHE_512_FILE).writeText("512")
            val selection = QwenTalkerModelPolicy.select(
                root,
                QwenTalkerModelPolicy.Preference.AUTO,
            )
            assertEquals(QwenTalkerModelPolicy.INT4_CACHE_256_FILE, selection.file)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun manifestAcceptsFp32_512AsTheTalkerArtifact() {
        val root = Files.createTempDirectory("qwen-manifest-fp32-512-").toFile()
        try {
            val base = manifestWithUniversalArtifacts(root, schemaVersion = 1)
            File(root, QwenTalkerModelPolicy.CANONICAL_FILE).delete()
            val file = File(root, QwenTalkerModelPolicy.FP32_CACHE_512_FILE)
                .apply { writeText("fp32-512") }
            val artifact = QwenArtifact(
                source = file.name,
                destination = file.name,
                role = "test",
                size = file.length(),
                sha256 = QwenArtifactManifest.sha256(file),
            )
            base.copy(
                artifacts = base.artifacts.filterNot {
                    it.destination == QwenTalkerModelPolicy.CANONICAL_FILE
                } + artifact,
            ).validate(root, verifyHashes = true)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun explicitTalkerPolicyReportsMissingArtifact() {
        val root = Files.createTempDirectory("qwen-talker-missing-").toFile()
        try {
            var error: Throwable? = null
            try {
                QwenTalkerModelPolicy.select(root, QwenTalkerModelPolicy.Preference.CACHE_512)
            } catch (failure: Throwable) {
                error = failure
            }
            assertTrue(error?.message.orEmpty().contains("512"))
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun pcmConversionClampsAndUsesLittleEndian() {
        val pcm = QwenTtsBackend.floatToPcm16(floatArrayOf(-2f, 0f, 2f))
        assertArrayEquals(
            byteArrayOf(1, 0x80.toByte(), 0, 0, 0xff.toByte(), 0x7f),
            pcm,
        )
    }

    @Test
    fun rtfUsesActualPcmDurationAtTwentyFourKhz() {
        val twoSecondsOfAudio = 48_000L
        assertEquals(2_000L, QwenTtsBackend.samplesToMs(twoSecondsOfAudio))
        assertEquals(0.5, QwenTtsBackend.rtf(1_000L, twoSecondsOfAudio), 1e-9)
        assertEquals("0.500", QwenTtsBackend.decimal(0.5))
        assertEquals(1, QwenTtsBackend.codecWindowCount(64, 64, 25))
        assertEquals(2, QwenTtsBackend.codecWindowCount(65, 64, 25))
        assertEquals(5, QwenTtsBackend.codecWindowCount(200, 64, 25))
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
    fun schemaOneInstallRemainsCpuCompatibleOnly() {
        val root = Files.createTempDirectory("qwen-schema1-").toFile()
        try {
            val manifest = manifestWithUniversalArtifacts(root, schemaVersion = 1)
            val install = manifest.validate(root, verifyHashes = true)
            assertFalse(install.npuEligible)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun schemaTwoRejectsMt6990Artifact() {
        val root = Files.createTempDirectory("qwen-mt6990-").toFile()
        try {
            val base = manifestWithUniversalArtifacts(root, schemaVersion = 2)
            val invalid = npuArtifact(QwenNpuVendor.MEDIATEK, "MT6990")
            val file = File(root, invalid.destination).apply { writeText("npu") }
            val artifact = invalid.copy(
                size = file.length(),
                sha256 = QwenArtifactManifest.sha256(file),
            )
            val install = base.copy(artifacts = base.artifacts + artifact)
                .validate(root, verifyHashes = true)
            assertFalse(install.npuEligible)
            assertTrue(install.npuUnavailableReason.orEmpty().contains("MT6990"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun schemaTwoMediaTekArtifactFollowsTheSelectedRuntimeProfile() {
        val root = Files.createTempDirectory("qwen-mt6877-").toFile()
        try {
            val base = manifestWithUniversalArtifacts(root, schemaVersion = 2)
            val candidate = npuArtifact(QwenNpuVendor.MEDIATEK, "MT6877")
            val file = File(root, candidate.destination).apply { writeText("npu") }
            val artifact = candidate.copy(
                size = file.length(),
                sha256 = QwenArtifactManifest.sha256(file),
            )
            val install = base.copy(artifacts = base.artifacts + artifact)
                .validate(root, verifyHashes = true)
            assertEquals(BuildConfig.QWEN_MEDIATEK_NPU_ENABLED, install.npuEligible)
            if (!BuildConfig.QWEN_MEDIATEK_NPU_ENABLED) {
                assertTrue(install.npuUnavailableReason.orEmpty().contains("universal"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingOptionalNpuCompanionKeepsTheCpuEngineValid() {
        val root = Files.createTempDirectory("qwen-missing-npu-").toFile()
        try {
            val base = manifestWithUniversalArtifacts(root, schemaVersion = 2)
            val missing = npuArtifact(QwenNpuVendor.MEDIATEK, "MT6877")
            val install = base.copy(artifacts = base.artifacts + missing)
                .validate(root, verifyHashes = true)
            assertFalse(install.npuEligible)
            assertTrue(install.npuUnavailableReason.orEmpty().contains("Missing"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun mediatekResolutionRequiresExactArtifactAndCompatibility() {
        val resolver = resolver(
            socModel = "Dimensity MT6877",
            supportedVendors = setOf(QwenNpuVendor.MEDIATEK),
        )
        val resolution = resolver.resolve(
            syntheticInstall(npuArtifact(QwenNpuVendor.MEDIATEK, "MT6877")),
        )
        if (BuildConfig.QWEN_MEDIATEK_NPU_ENABLED) {
            assertEquals(QwenNpuVendor.MEDIATEK, resolution.target?.vendor)
            assertEquals("MT6877", resolution.target?.socModel)
            assertNull(resolution.fallbackReason)
        } else {
            assertNull(resolution.target)
            assertTrue(resolution.fallbackReason.orEmpty().contains("universal"))
        }

        val mismatch = resolver.resolve(
            syntheticInstall(npuArtifact(QwenNpuVendor.MEDIATEK, "MT6897")),
        )
        assertNull(mismatch.target)
        assertTrue(
            mismatch.fallbackReason.orEmpty().contains(
                if (BuildConfig.QWEN_MEDIATEK_NPU_ENABLED) "MT6877" else "universal",
            ),
        )
    }

    @Test
    fun mt6990IsNeverAliasedToAnotherMediaTekTarget() {
        val resolver = resolver(
            socModel = "MT6990",
            supportedVendors = setOf(QwenNpuVendor.MEDIATEK),
        )
        val resolution = resolver.resolve(
            syntheticInstall(npuArtifact(QwenNpuVendor.MEDIATEK, "MT6991")),
        )
        assertNull(resolution.target)
        assertTrue(
            resolution.fallbackReason.orEmpty().contains(
                if (BuildConfig.QWEN_MEDIATEK_NPU_ENABLED) "MT6990" else "universal",
            ),
        )
    }

    @Test
    fun sm8475RetainsTheProvenSm8450Alias() {
        val resolver = resolver(
            socModel = "SM8475",
            supportedVendors = setOf(QwenNpuVendor.QUALCOMM),
        )
        val resolution = resolver.resolve(
            syntheticInstall(npuArtifact(QwenNpuVendor.QUALCOMM, "SM8450")),
        )
        assertNotNull(resolution.target)
        assertEquals("SM8450", resolution.target?.socModel)
    }

    @Test
    fun schemaOneResolutionExplainsCpuMigration() {
        val resolver = resolver(
            socModel = "MT6877",
            supportedVendors = setOf(QwenNpuVendor.MEDIATEK),
        )
        val schemaOne = syntheticInstall(
            npuArtifact(QwenNpuVendor.MEDIATEK, "MT6877"),
            npuEligible = false,
        )
        val resolution = resolver.resolve(schemaOne)
        assertNull(resolution.target)
        assertTrue(resolution.fallbackReason.orEmpty().contains("schema-2"))
    }

    @Test
    fun resolverReportsApiCompatibilityAndDispatchFallbacks() {
        val install = syntheticInstall(
            npuArtifact(QwenNpuVendor.QUALCOMM, "SM8650"),
        )
        val oldApi = resolver(
            socModel = "SM8650",
            supportedVendors = setOf(QwenNpuVendor.QUALCOMM),
            apiLevel = 30,
        ).resolve(install)
        assertTrue(oldApi.fallbackReason.orEmpty().contains("API 31"))

        val incompatible = resolver(
            socModel = "SM8650",
            supportedVendors = emptySet(),
        ).resolve(install)
        assertTrue(incompatible.fallbackReason.orEmpty().contains("compatibility"))

        val missingDispatch = resolver(
            socModel = "SM8650",
            supportedVendors = setOf(QwenNpuVendor.QUALCOMM),
            packagedVendors = emptySet(),
        ).resolve(install)
        assertTrue(missingDispatch.fallbackReason.orEmpty().contains("not packaged"))
    }

    @Test
    fun dispatchDetectionSupportsUnextractedLibrariesInsideApk() {
        val root = Files.createTempDirectory("qwen-dispatch-apk-").toFile()
        try {
            val apk = File(root, "base.apk")
            ZipOutputStream(apk.outputStream()).use { output ->
                output.putNextEntry(
                    ZipEntry("lib/arm64-v8a/libLiteRtDispatch_Qualcomm.so"),
                )
                output.write(byteArrayOf(1, 2, 3))
                output.closeEntry()
            }
            assertTrue(
                NpuTargetResolver.isNativeLibraryPackaged(
                    nativeLibraryDir = File(root, "not-extracted").path,
                    apkPaths = listOf(apk.path),
                    library = "libLiteRtDispatch_Qualcomm.so",
                ),
            )
            assertFalse(
                NpuTargetResolver.isNativeLibraryPackaged(
                    nativeLibraryDir = null,
                    apkPaths = listOf(apk.path),
                    library = "libLiteRtDispatch_MediaTek.so",
                ),
            )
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

    private fun manifestWithUniversalArtifacts(
        root: File,
        schemaVersion: Int,
    ): QwenArtifactManifest {
        val artifacts = QwenTtsBackend.REQUIRED_FILES.mapIndexed { index, name ->
            val file = File(root, name).apply { writeText("artifact-$index") }
            QwenArtifact(name, name, "test", file.length(), QwenArtifactManifest.sha256(file))
        }
        return QwenArtifactManifest(
            schemaVersion = schemaVersion,
            manifestKind = if (schemaVersion == 2) "installed" else null,
            engine = "qwen3_tts",
            destination = "files/qwen_tts/models",
            runtime = if (schemaVersion == 2) {
                QwenRuntime(
                    litert = BuildConfig.QWEN_LITERT_VERSION,
                    qairtQnn = BuildConfig.QWEN_QNN_VERSION,
                )
            } else {
                null
            },
            artifacts = artifacts,
        )
    }

    private fun npuArtifact(vendor: QwenNpuVendor, soc: String): QwenArtifact {
        val name = when (vendor) {
            QwenNpuVendor.QUALCOMM -> QwenArtifactManifest.qualcommArtifactName(soc)
            QwenNpuVendor.MEDIATEK ->
                "codec_decoder_fp32_mediatek_${soc.lowercase()}_a15_npu.tflite"
        }
        return QwenArtifact(
            source = name,
            destination = name,
            role = QwenArtifactManifest.NPU_ROLE,
            size = 1,
            sha256 = "0".repeat(64),
            vendor = vendor.manifestValue,
            socModel = soc,
            osTarget = if (vendor == QwenNpuVendor.MEDIATEK) "ANDROID_15" else null,
            litert = BuildConfig.QWEN_LITERT_VERSION,
            vendorSdk = when {
                vendor == QwenNpuVendor.QUALCOMM -> BuildConfig.QWEN_QUALCOMM_SDK
                soc == "MT6993" -> "NeuroPilot_9.0.3"
                else -> "NeuroPilot_8.0.10"
            },
            validationState = "compiled",
        )
    }

    private fun syntheticInstall(
        artifact: QwenArtifact,
        npuEligible: Boolean = true,
    ): ValidatedQwenInstall {
        val manifest = QwenArtifactManifest(
            schemaVersion = if (npuEligible) 2 else 1,
            manifestKind = if (npuEligible) "installed" else null,
            engine = "qwen3_tts",
            destination = "files/qwen_tts/models",
            runtime = QwenRuntime(
                litert = if (npuEligible) BuildConfig.QWEN_LITERT_VERSION else "2.1.5",
                qairtQnn = if (npuEligible) BuildConfig.QWEN_QNN_VERSION else null,
            ),
            artifacts = listOf(artifact),
        )
        return ValidatedQwenInstall("test", manifest, npuEligible)
    }

    private fun resolver(
        socModel: String,
        supportedVendors: Set<QwenNpuVendor>,
        packagedVendors: Set<QwenNpuVendor> = QwenNpuVendor.entries.toSet(),
        apiLevel: Int = 35,
    ): NpuTargetResolver = NpuTargetResolver(
        NpuDeviceInfo(
            apiLevel = apiLevel,
            supportedAbis = listOf("arm64-v8a"),
            socModel = socModel,
            board = null,
            device = null,
            hardware = null,
        ),
        object : NpuRuntimeProbe {
            override fun isDeviceSupported(vendor: QwenNpuVendor): Boolean =
                vendor in supportedVendors

            override fun isDispatchPackaged(vendor: QwenNpuVendor): Boolean =
                vendor in packagedVendors
        },
    )
}
