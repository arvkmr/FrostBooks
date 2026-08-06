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

import android.content.Context
import android.os.Build
import android.util.Log
import com.krossreg.tts.api.PreparedVoice
import com.krossreg.tts.api.TtsAccelerator
import com.krossreg.tts.api.TtsBackend
import com.krossreg.tts.api.TtsEngineAvailability
import com.krossreg.tts.api.TtsEngineId
import com.krossreg.tts.api.TtsPcmSink
import com.krossreg.tts.api.TtsPreparationListener
import com.krossreg.tts.api.TtsSynthesisDiagnostics
import com.krossreg.tts.api.TtsSynthesisOptions
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking

class QwenTtsBackend(
    context: Context,
    private val targetResolver: NpuTargetResolver = NpuTargetResolver.fromAndroid(context),
) : TtsBackend {
    override val id: TtsEngineId = TtsEngineId.QWEN3_TTS

    private val appContext = context.applicationContext
    private val modelDir = File(appContext.filesDir, "qwen_tts/models")
    private val voicesDir = File(appContext.filesDir, "qwen_tts/voices")
    private val engineMutex = Mutex()
    private val generation = AtomicInteger(0)

    @Volatile private var engine: Qwen3TtsEngine? = null
    @Volatile private var speaker: FloatArray? = null
    @Volatile private var verifiedInstallIdentity: String? = null
    @Volatile private var selectionFallbackReason: String? = null
    private val mediaTekDispatchBuildId: String? by lazy {
        runCatching {
            appContext.assets.open(MEDIATEK_PROVENANCE_ASSET).bufferedReader().use {
                val content = it.readText()
                Regex("\"binary_build_id\"\\s*:\\s*\"([^\"]+)\"")
                    .find(content)?.groupValues?.get(1)
            }
        }.getOrNull()
    }

    override fun availability(): TtsEngineAvailability {
        if (Build.SUPPORTED_ABIS.none { it.equals("arm64-v8a", ignoreCase = true) }) {
            return TtsEngineAvailability(false, reason = "Qwen3-TTS requires ARM64")
        }
        val install = try {
            QwenArtifactManifest.loadAndValidate(modelDir, verifyHashes = false)
        } catch (error: Throwable) {
            return TtsEngineAvailability(
                false,
                reason = error.message ?: "Qwen3-TTS model files are invalid",
            )
        }
        val activeEngine = engine
        if (activeEngine != null) {
            val target = activeEngine.codecNpuTarget
            return TtsEngineAvailability(
                available = true,
                accelerator = if (activeEngine.codecBackend == Qwen3TtsEngine.Backend.NPU) {
                    TtsAccelerator.NPU
                } else {
                    TtsAccelerator.CPU
                },
                npuVendor = target?.vendor?.apiValue,
                npuTarget = target?.socModel,
                fallbackReason = activeEngine.codecFallbackReason ?: selectionFallbackReason,
            )
        }
        val resolution = targetResolver.resolve(install)
        return if (resolution.target != null) {
            TtsEngineAvailability(
                available = true,
                accelerator = TtsAccelerator.NPU,
                npuVendor = resolution.target.vendor.apiValue,
                npuTarget = resolution.target.socModel,
            )
        } else {
            TtsEngineAvailability(
                available = true,
                accelerator = TtsAccelerator.CPU,
                fallbackReason = resolution.fallbackReason,
            )
        }
    }

    override suspend fun prepareVoice(
        sourceWav: File,
        voiceId: String,
        effectivePlaybackRate: Float,
        listener: TtsPreparationListener?,
    ): Result<PreparedVoice> = withContext(Dispatchers.Default) {
        runCatching {
            check(availability().available) {
                availability().reason ?: "Qwen3-TTS is unavailable"
            }
            val safeId = voiceId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
            require(safeId.isNotBlank()) { "voice name is empty" }
            voicesDir.mkdirs()
            val artifact = File(voicesDir, "$safeId.npy")
            if (!artifact.isFile || artifact.length() <= 0L) {
                listener?.onProgress("Preparing $safeId for Qwen3-TTS…")
                val embedding = QwenSpeakerEncoder.encode(
                    File(modelDir, SPEAKER_ENCODER),
                    sourceWav,
                )
                Npy.writeFloats(artifact, embedding)
            }
            PreparedVoice(
                engineId = id,
                voiceId = safeId,
                artifact = artifact,
                effectivePlaybackRate = effectivePlaybackRate,
            )
        }
    }

    override suspend fun initialize(voice: PreparedVoice): Result<Unit> {
        val integrity = withContext(Dispatchers.IO) {
            runCatching {
                val fastInstall = QwenArtifactManifest.loadAndValidate(
                    modelDir, verifyHashes = false)
                val verifiedInstall = if (
                    verifiedInstallIdentity != fastInstall.identity
                ) {
                    QwenArtifactManifest.loadAndValidate(modelDir, verifyHashes = true)
                } else {
                    fastInstall
                }
                verifiedInstallIdentity = verifiedInstall.identity
                verifiedInstall
            }
        }
        if (integrity.isFailure) {
            return Result.failure(checkNotNull(integrity.exceptionOrNull()))
        }
        val install = integrity.getOrThrow()
        return engineMutex.withLock {
            runCatching {
                validateVoice(voice)
                if (engine == null) {
                    val npuResolution = targetResolver.resolve(install)
                    val npuTarget = npuResolution.target
                    selectionFallbackReason = npuResolution.fallbackReason
                    engine = Qwen3TtsEngine(
                        appContext,
                        modelDir,
                        Qwen3TtsEngine.Config(
                            talkerThreads = 3,
                            mtpThreads = 2,
                            codecThreads = 4,
                            mtpFile = "mtp_int4.tflite",
                            codecFile = "codec_decoder_fp32.tflite",
                            codecBackend = if (npuTarget != null) {
                                Qwen3TtsEngine.Backend.NPU
                            } else {
                                Qwen3TtsEngine.Backend.CPU
                            },
                            codecCpuFallback = true,
                            codecNpuTarget = npuTarget,
                        ),
                    )
                    val loaded = checkNotNull(engine)
                    Log.i(
                        TAG,
                        "Qwen3-TTS loaded; codec=${loaded.codecBackend.id}; " +
                            "vendor=${loaded.codecNpuTarget?.vendor?.manifestValue}; " +
                            "target=${loaded.codecNpuTarget?.socModel}; " +
                            "dispatchBuildId=${dispatchBuildId(loaded.codecNpuTarget)}; " +
                            "fallback=${loaded.codecFallbackReason ?: selectionFallbackReason}",
                    )
                }
                speaker = Npy.loadFloats(voice.artifact).also {
                    require(it.size == 1024 && it.all(Float::isFinite)) {
                        "invalid Qwen speaker profile"
                    }
                }
            }
        }
    }

    override suspend fun switchVoice(voice: PreparedVoice): Result<Unit> =
        engineMutex.withLock {
            runCatching {
                validateVoice(voice)
                check(engine != null) { "Qwen3-TTS is not initialized" }
                speaker = Npy.loadFloats(voice.artifact).also {
                    require(it.size == 1024 && it.all(Float::isFinite)) {
                        "invalid Qwen speaker profile"
                    }
                }
            }
        }

    override suspend fun synthesize(
        text: String,
        options: TtsSynthesisOptions,
        sink: TtsPcmSink,
    ): Result<TtsSynthesisDiagnostics> = engineMutex.withLock {
        val myGeneration = generation.get()
        runCatching {
            val activeEngine = checkNotNull(engine) { "Qwen3-TTS is not initialized" }
            val activeSpeaker = checkNotNull(speaker) { "Qwen voice is not loaded" }
            val result = activeEngine.synthesize(
                text = text,
                language = options.language,
                spk = activeSpeaker,
                temperature = options.temperature.coerceIn(0.3f, 0.9f),
                progress = object : Qwen3TtsEngine.Progress {
                    override fun onFrame(frame: Int) {
                        if (generation.get() != myGeneration) throw CancellationException()
                    }
                },
                cancelled = { generation.get() != myGeneration },
                audioSink = { audio ->
                    generation.get() == myGeneration &&
                        sink.onPcmChunk(floatToPcm16(audio))
                },
            )
            TtsSynthesisDiagnostics(
                engineId = id,
                accelerator = if (activeEngine.codecBackend == Qwen3TtsEngine.Backend.NPU) {
                    TtsAccelerator.NPU
                } else {
                    TtsAccelerator.CPU
                },
                audioFrames = result.audio.size.toLong(),
                wallMs = result.wallMs,
                details = mapOf(
                    "prefill_ms" to result.prefillMs,
                    "talker_ms" to result.talkerMs,
                    "mtp_ms" to result.mtpMs,
                    "codec_ms" to result.codecMs,
                ),
                metadata = buildMap {
                    put("codec_model", activeEngine.codecModelFile)
                    put("requested_backend", activeEngine.codecBackendRequested.id)
                    put("actual_backend", activeEngine.codecBackend.id)
                    activeEngine.codecNpuTarget?.let { target ->
                        put("npu_vendor", target.vendor.manifestValue)
                        put("npu_target", target.socModel)
                        dispatchBuildId(target)?.let { put("dispatch_build_id", it) }
                    }
                },
                npuVendor = activeEngine.codecNpuTarget?.vendor?.apiValue,
                npuTarget = activeEngine.codecNpuTarget?.socModel,
                fallbackReason = activeEngine.codecFallbackReason
                    ?: selectionFallbackReason,
            )
        }
    }

    override fun cancel() {
        generation.incrementAndGet()
    }

    override fun close() {
        cancel()
        runBlocking {
            engineMutex.withLock {
                engine?.close()
                engine = null
                speaker = null
                selectionFallbackReason = null
            }
        }
    }

    private fun validateVoice(voice: PreparedVoice) {
        require(voice.engineId == id) { "voice was prepared for ${voice.engineId}" }
        require(voice.artifact.isFile && voice.artifact.length() > 0L) {
            "Qwen speaker profile is missing"
        }
    }

    private fun dispatchBuildId(target: ResolvedNpuTarget?): String? =
        if (target?.vendor == QwenNpuVendor.MEDIATEK) mediaTekDispatchBuildId else null

    companion object {
        private const val TAG = "QwenTtsBackend"
        const val READY_MARKER = ".ready"
        const val SPEAKER_ENCODER = "speaker_encoder_fp32.tflite"
        private const val MEDIATEK_PROVENANCE_ASSET =
            "qwen_tts/libLiteRtDispatch_MediaTek.provenance.json"
        val REQUIRED_FILES = listOf(
            "talker_int4.tflite",
            "mtp_int4.tflite",
            "codec_decoder_fp32.tflite",
            "codec_embedding_fp32.npy",
            "mtp_embeddings_fp16.npy",
            "mtp_heads_fp32.npy",
            "text_embedding_fp16.npy",
            "text_projection_fp32.npz",
            "vocab.json",
            "merges.txt",
            SPEAKER_ENCODER,
        )
        internal fun floatToPcm16(audio: FloatArray): ByteArray {
            val output = ByteArray(audio.size * 2)
            for (index in audio.indices) {
                val sample = (audio[index].coerceIn(-1f, 1f) * 32767f).toInt()
                output[index * 2] = (sample and 0xff).toByte()
                output[index * 2 + 1] = ((sample ushr 8) and 0xff).toByte()
            }
            return output
        }
    }
}
