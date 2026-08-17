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

package com.krossreg.tts.api

import java.io.Closeable
import java.io.File

enum class TtsEngineId(val preferenceValue: String, val displayName: String) {
    POCKET_TTS("pocket_tts", "Pocket-TTS"),
    QWEN3_TTS("qwen3_tts", "Qwen3-TTS");

    companion object {
        fun fromPreference(value: String?): TtsEngineId = entries.firstOrNull {
            it.preferenceValue == value
        } ?: POCKET_TTS
    }
}

enum class TtsAccelerator { CPU, NPU, UNKNOWN }

enum class TtsNpuVendor(val displayName: String) {
    QUALCOMM("Qualcomm NPU"),
    MEDIATEK("MediaTek NPU"),
}

data class TtsEngineAvailability(
    val available: Boolean,
    val accelerator: TtsAccelerator = TtsAccelerator.UNKNOWN,
    val reason: String? = null,
    val npuVendor: TtsNpuVendor? = null,
    val npuTarget: String? = null,
    val fallbackReason: String? = null,
)

data class PreparedVoice(
    val engineId: TtsEngineId,
    val voiceId: String,
    val artifact: File,
    val effectivePlaybackRate: Float = 1f,
)

data class TtsSynthesisOptions(
    val language: String = "english",
    val temperature: Float = 0.7f,
    val diffusionSteps: Int = 1,
    /** Optional Talker frame budget; Qwen derives the final limit from its graph. */
    val maxAudioFrames: Int? = null,
)

data class TtsSynthesisDiagnostics(
    val engineId: TtsEngineId,
    val accelerator: TtsAccelerator,
    val audioFrames: Long,
    val wallMs: Long,
    val details: Map<String, Long> = emptyMap(),
    val metadata: Map<String, String> = emptyMap(),
    val npuVendor: TtsNpuVendor? = null,
    val npuTarget: String? = null,
    val fallbackReason: String? = null,
)

fun interface TtsPcmSink {
    /** Return false to cancel the active synthesis. */
    fun onPcmChunk(pcm16Mono24Khz: ByteArray): Boolean
}

interface TtsPreparationListener {
    fun onProgress(message: String)
}

interface TtsBackend : Closeable {
    val id: TtsEngineId

    fun availability(): TtsEngineAvailability

    suspend fun prepareVoice(
        sourceWav: File,
        voiceId: String,
        effectivePlaybackRate: Float,
        listener: TtsPreparationListener? = null,
    ): Result<PreparedVoice>

    suspend fun initialize(voice: PreparedVoice): Result<Unit>

    suspend fun switchVoice(voice: PreparedVoice): Result<Unit>

    suspend fun synthesize(
        text: String,
        options: TtsSynthesisOptions,
        sink: TtsPcmSink,
    ): Result<TtsSynthesisDiagnostics>

    fun cancel()

    override fun close()
}

interface TtsNarrationListener {
    fun onSentenceStarted(text: String, originalText: String = text)
    fun onNarrationComplete() = Unit
    fun onPlaybackStateChanged(isPlaying: Boolean) = Unit
}
