/*
 * Copyright 2026 The Google AI Edge Authors. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.krossreg.tts.qwen

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.io.File
import java.security.MessageDigest

internal data class QwenArtifact(
    val source: String,
    val destination: String,
    val role: String,
    val size: Long,
    val sha256: String,
    val vendor: String? = null,
    @SerializedName("soc_model") val socModel: String? = null,
    @SerializedName("os_target") val osTarget: String? = null,
    val litert: String? = null,
    @SerializedName("vendor_sdk") val vendorSdk: String? = null,
    @SerializedName("validation_state") val validationState: String? = null,
    val precision: String? = null,
)

internal data class QwenRuntime(
    val litert: String? = null,
    @SerializedName("qairt_qnn") val qairtQnn: String? = null,
)

internal data class ValidatedQwenInstall(
    val identity: String,
    val manifest: QwenArtifactManifest,
    /** Schema 1 files remain valid for CPU; NPU always requires an installed schema-2 manifest. */
    val npuEligible: Boolean,
    val npuUnavailableReason: String? = null,
)

internal data class QwenArtifactManifest(
    @SerializedName("schema_version") val schemaVersion: Int,
    @SerializedName("manifest_kind") val manifestKind: String? = null,
    val engine: String,
    val destination: String,
    val runtime: QwenRuntime? = null,
    val artifacts: List<QwenArtifact>,
) {
    fun validate(modelDir: File, verifyHashes: Boolean): ValidatedQwenInstall {
        require(schemaVersion in setOf(1, CURRENT_SCHEMA) && engine == "qwen3_tts") {
            "unsupported Qwen artifact manifest"
        }
        require(destination == "files/qwen_tts/models") {
            "unexpected Qwen model destination"
        }
        val schemaSupportsNpu = schemaVersion == CURRENT_SCHEMA
        if (schemaSupportsNpu) {
            require(manifestKind == "installed") {
                "Qwen release catalog cannot be loaded as an installed manifest"
            }
            require(runtime?.litert == LITERT_VERSION) {
                "Qwen NPU artifacts require LiteRT $LITERT_VERSION"
            }
        }

        val destinations = artifacts.map(QwenArtifact::destination)
        require(destinations.size == destinations.toSet().size) {
            "duplicate Qwen artifact destination"
        }
        val requiredNonTalker = QwenTtsBackend.REQUIRED_FILES
            .filterNot { it in QwenTalkerModelPolicy.KNOWN_ARTIFACTS }
        require(destinations.containsAll(requiredNonTalker)) {
            "Qwen manifest does not contain the complete production set"
        }
        require(destinations.any { destinationName ->
            destinationName in QwenTalkerModelPolicy.KNOWN_ARTIFACTS
        }) {
            "Qwen manifest does not contain a Talker artifact"
        }
        val npuArtifacts = artifacts.filter { it.role == NPU_ROLE }
        var npuUnavailableReason = if (schemaSupportsNpu) {
            null
        } else {
            "Reinstall Qwen models with a schema-2 manifest for NPU use"
        }
        if (npuArtifacts.size > 1) {
            npuUnavailableReason =
                "Installed Qwen manifest contains more than one NPU companion"
        }
        if (schemaSupportsNpu && npuUnavailableReason == null) {
            npuArtifacts.forEach { artifact ->
                runCatching { validateNpuArtifact(artifact) }
                    .onFailure { error ->
                        npuUnavailableReason = error.message
                            ?: "Invalid NPU companion metadata"
                    }
            }
        }

        for (artifact in artifacts) {
            require(File(artifact.destination).name == artifact.destination &&
                artifact.destination !in setOf(".", "..")) {
                "unsafe Qwen artifact destination"
            }
            require(artifact.sha256.matches(Regex("[0-9a-f]{64}"))) {
                "invalid SHA-256 for ${artifact.destination}"
            }
            val installed = File(modelDir, artifact.destination)
            val validSize = installed.isFile && installed.length() == artifact.size &&
                artifact.size > 0
            if (!validSize && artifact.role == NPU_ROLE) {
                npuUnavailableReason =
                    "Missing or wrong-sized NPU companion: ${artifact.destination}"
                continue
            }
            require(validSize) {
                "missing or wrong-sized Qwen artifact: ${artifact.destination}"
            }
            if (verifyHashes) {
                val validHash = sha256(installed) == artifact.sha256
                if (!validHash && artifact.role == NPU_ROLE) {
                    npuUnavailableReason =
                        "Corrupt NPU companion: ${artifact.destination}"
                    continue
                }
                require(validHash) {
                    "corrupt Qwen artifact: ${artifact.destination}"
                }
            }
        }
        val identity = buildString {
            append(schemaVersion)
            append('|')
            destinations.sorted().forEach { destinationName ->
                val item = artifacts.first { it.destination == destinationName }
                append(item.destination)
                append(':')
                append(item.size)
                append(':')
                append(item.sha256)
                append('|')
            }
        }
        return ValidatedQwenInstall(
            identity,
            this,
            schemaSupportsNpu && npuUnavailableReason == null,
            npuUnavailableReason,
        )
    }

    private fun validateNpuArtifact(artifact: QwenArtifact) {
        val vendor = artifact.vendor?.lowercase()
        val soc = artifact.socModel?.uppercase()
        require(vendor in setOf("qualcomm", "mediatek")) {
            "invalid NPU vendor for ${artifact.destination}"
        }
        require(soc?.matches(Regex(if (vendor == "qualcomm") "SM\\d{4}" else "MT\\d{4}")) == true) {
            "invalid NPU SoC for ${artifact.destination}"
        }
        val canonicalSoc = requireNotNull(soc)
        val allowedTargets = if (vendor == "qualcomm") {
            QUALCOMM_TARGETS
        } else {
            MEDIATEK_TARGETS
        }
        require(canonicalSoc in allowedTargets) {
            "unsupported NPU target $canonicalSoc"
        }
        require(vendor != "mediatek" || BuildConfig.QWEN_MEDIATEK_NPU_ENABLED) {
            "MediaTek NPU requires the universal LiteRT 2.1.6 runtime profile"
        }
        val expected = when (vendor) {
            "qualcomm" -> qualcommArtifactName(canonicalSoc)
            else -> {
                require(artifact.osTarget == "ANDROID_15") {
                    "MediaTek AOT artifact must target ANDROID_15"
                }
                "codec_decoder_fp32_mediatek_${canonicalSoc.lowercase()}_a15_npu.tflite"
            }
        }
        require(artifact.destination == expected) {
            "NPU artifact metadata does not match ${artifact.destination}"
        }
        require(artifact.validationState in setOf("compiled", "device_validated")) {
            "invalid NPU validation state for ${artifact.destination}"
        }
        require(artifact.litert == LITERT_VERSION) {
            "stale LiteRT AOT artifact: ${artifact.destination}"
        }
        val expectedSdk = when {
            vendor == "qualcomm" -> QUALCOMM_SDK
            canonicalSoc == "MT6993" -> MEDIATEK_V9_SDK
            else -> MEDIATEK_V8_SDK
        }
        require(artifact.vendorSdk == expectedSdk) {
            "unexpected NPU SDK version for ${artifact.destination}"
        }
        if (vendor == "qualcomm") {
            require(runtime?.qairtQnn == QNN_RUNTIME_VERSION) {
                "Qualcomm AOT requires QNN runtime $QNN_RUNTIME_VERSION"
            }
        }
    }

    companion object {
        const val FILE_NAME = "frostbooks-qwen-manifest.json"
        const val CURRENT_SCHEMA = 2
        val LITERT_VERSION: String = BuildConfig.QWEN_LITERT_VERSION
        val QNN_RUNTIME_VERSION: String = BuildConfig.QWEN_QNN_VERSION
        const val NPU_ROLE = "codec_npu"
        val QUALCOMM_SDK: String = BuildConfig.QWEN_QUALCOMM_SDK
        private const val MEDIATEK_V8_SDK = "NeuroPilot_8.0.10"
        private const val MEDIATEK_V9_SDK = "NeuroPilot_9.0.3"
        private val QUALCOMM_TARGETS = setOf(
            "SM8350", "SM8450", "SM8550", "SM8650", "SM8750", "SM8850",
        )
        private val MEDIATEK_TARGETS = setOf(
            "MT6877", "MT6878", "MT6897", "MT6983", "MT6985", "MT6989",
            "MT6991", "MT6993",
        )

        fun qualcommArtifactName(soc: String): String =
            if (BuildConfig.QWEN_QUALCOMM_VENDOR_QUALIFIED_ARTIFACT) {
                "codec_decoder_fp32_qualcomm_${soc.lowercase()}_npu.tflite"
            } else {
                "codec_decoder_fp32_${soc.lowercase()}_npu.tflite"
            }

        fun loadAndValidate(modelDir: File, verifyHashes: Boolean): ValidatedQwenInstall {
            val manifestFile = File(modelDir, FILE_NAME)
            require(manifestFile.isFile) { "Qwen artifact manifest is missing" }
            val marker = File(modelDir, QwenTtsBackend.READY_MARKER)
            require(marker.isFile) { "Qwen ready marker is missing" }
            require(marker.readText().trim() == sha256(manifestFile)) {
                "Qwen ready marker does not match the manifest"
            }
            val manifest = manifestFile.reader().use { reader ->
                Gson().fromJson(reader, QwenArtifactManifest::class.java)
            }
            return requireNotNull(manifest) { "Qwen artifact manifest is empty" }
                .validate(modelDir, verifyHashes)
        }

        internal fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(1024 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
