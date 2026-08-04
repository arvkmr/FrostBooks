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
)

internal data class QwenArtifactManifest(
    @SerializedName("schema_version") val schemaVersion: Int,
    val engine: String,
    val destination: String,
    val artifacts: List<QwenArtifact>,
) {
    fun validate(modelDir: File, verifyHashes: Boolean): String {
        require(schemaVersion == 1 && engine == "qwen3_tts") {
            "unsupported Qwen artifact manifest"
        }
        require(destination == "files/qwen_tts/models") {
            "unexpected Qwen model destination"
        }
        val destinations = artifacts.map(QwenArtifact::destination)
        require(destinations.size == destinations.toSet().size) {
            "duplicate Qwen artifact destination"
        }
        require(destinations.containsAll(QwenTtsBackend.REQUIRED_FILES)) {
            "Qwen manifest does not contain the complete production set"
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
            require(installed.isFile && installed.length() == artifact.size && artifact.size > 0) {
                "missing or wrong-sized Qwen artifact: ${artifact.destination}"
            }
            if (verifyHashes) {
                require(sha256(installed) == artifact.sha256) {
                    "corrupt Qwen artifact: ${artifact.destination}"
                }
            }
        }
        return destinations.sorted().joinToString("|") { destinationName ->
            val item = artifacts.first { it.destination == destinationName }
            "${item.destination}:${item.size}:${item.sha256}"
        }
    }

    companion object {
        const val FILE_NAME = "frostbooks-qwen-manifest.json"

        fun loadAndValidate(modelDir: File, verifyHashes: Boolean): String {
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
