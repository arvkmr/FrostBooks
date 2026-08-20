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
import android.os.PowerManager
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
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
import java.util.Locale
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
    @Volatile private var talkerSelection: QwenTalkerModelPolicy.Selection? = null
    @Volatile private var mtpProfile = QwenDebugOptions.defaultMtpProfile
    // Access is serialized by engineMutex. These counters intentionally span
    // sentences so logcat shows both the expensive short-chunk RTF and the
    // aggregate narration RTF under the same thermal/load conditions.
    private var synthesisCount = 0L
    private var totalAudioSamples = 0L
    private var totalWallMs = 0L
    private var totalComputeMs = 0L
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
        val requestedTalker = runCatching {
            QwenTalkerModelPolicy.select(
                modelDir,
                QwenTalkerModelPolicy.Preference.fromProperty(BuildConfig.QWEN_TALKER_CACHE),
                install.manifest.artifacts.map { it.destination }.toSet(),
            )
        }.getOrElse { error ->
            return TtsEngineAvailability(
                false,
                reason = error.message ?: "Requested Qwen Talker model is missing",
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
                fallbackReason = activeEngine.codecFallbackReason ?: selectionFallbackReason
                    ?: requestedTalker.fallbackReason,
            )
        }
        val resolution = targetResolver.resolve(install)
        return if (resolution.target != null) {
            TtsEngineAvailability(
                available = true,
                accelerator = TtsAccelerator.NPU,
                npuVendor = resolution.target.vendor.apiValue,
                npuTarget = resolution.target.socModel,
                fallbackReason = requestedTalker.fallbackReason,
            )
        } else {
            TtsEngineAvailability(
                available = true,
                accelerator = TtsAccelerator.CPU,
                fallbackReason = listOf(
                    resolution.fallbackReason,
                    requestedTalker.fallbackReason,
                ).filterNotNull().joinToString("; ").ifBlank { null },
            )
        }
    }

    /** Actual Talker cache slots; never confuse this with the MTP KV cache. */
    fun talkerCacheSlots(): Int = engine?.talkerCacheSlots ?: 256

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
                    resetRtfCounters()
                    val npuResolution = targetResolver.resolve(install)
                    val npuTarget = npuResolution.target
                    val selectedTalker = QwenTalkerModelPolicy.select(
                        modelDir,
                        QwenTalkerModelPolicy.Preference.fromProperty(
                            BuildConfig.QWEN_TALKER_CACHE,
                        ),
                        install.manifest.artifacts.map { it.destination }.toSet(),
                    )
                    talkerSelection = selectedTalker
                    val requestedMtpProfile = QwenDebugOptions.selectedMtpProfile(appContext)
                    // Diagnostic thread pinning for the native profiles.
                    val nativePin = QwenDebugOptions.selectedNativeMtpPin(appContext)
                    val mtpSelectionFallback = if (
                        QwenDebugOptions.isInstalled(appContext, requestedMtpProfile)
                    ) {
                        mtpProfile = requestedMtpProfile
                        null
                    } else {
                        mtpProfile = QwenDebugOptions.defaultMtpProfile
                        "Debug MTP profile ${requestedMtpProfile.displayName} is not installed; " +
                            "using ${mtpProfile.displayName}"
                    }
                    val mtpNpuFile = npuTarget?.let { target ->
                        mtpProfile.npuPrecision?.let { precision ->
                            install.manifest.artifacts.singleOrNull { artifact ->
                                artifact.role == "mtp_npu" &&
                                    artifact.precision?.equals(
                                        precision, ignoreCase = true) == true &&
                                    artifact.vendor?.equals(
                                        target.vendor.manifestValue,
                                        ignoreCase = true,
                                    ) == true &&
                                    artifact.socModel?.equals(
                                        target.socModel, ignoreCase = true) == true &&
                                    artifact.litert == BuildConfig.QWEN_LITERT_VERSION
                            }?.destination
                        }
                    }
                    val mtpNpuFallback = if (
                        mtpProfile.npuPrecision != null && mtpNpuFile == null
                    ) {
                        "No ${mtpProfile.npuPrecision?.uppercase()} fused MTP NPU " +
                            "artifact for ${npuTarget?.socModel ?: "this device"}; " +
                            "using verified fused INT8 CPU"
                    } else {
                        null
                    }
                    selectionFallbackReason = listOf(
                        npuResolution.fallbackReason,
                        selectedTalker.fallbackReason,
                        mtpSelectionFallback,
                        mtpNpuFallback,
                    ).filterNotNull().joinToString("; ").ifBlank { null }
                    engine = Qwen3TtsEngine(
                        appContext,
                        modelDir,
                        Qwen3TtsEngine.Config(
                            talkerThreads = 3,
                            // j1/j2 native Code Predictor worker count (debug
                            // A/B knob; the j2 row split is the default).
                            mtpThreads = QwenDebugOptions.selectedNativeMtpThreads(appContext),
                            codecThreads = 4,
                            talkerFile = selectedTalker.file,
                            expectedTalkerCacheSlots = selectedTalker.requestedSlots,
                            mtpFile = "mtp_int8.tflite",
                            mtpFrameFile = mtpProfile.frameFile,
                            mtpFrameNpuFile = mtpNpuFile,
                            mtpNativeWeightsFile = mtpProfile.nativeWeightsFile,
                            mtpNativeBackend = mtpProfile.nativeBackendId,
                            mtpNativePinMain = nativePin.first,
                            mtpNativePinWorker = nativePin.second,
                            codecFile = "codec_decoder_fp32.tflite",
                            codecBackend = if (npuTarget != null) {
                                Qwen3TtsEngine.Backend.NPU
                            } else {
                                Qwen3TtsEngine.Backend.CPU
                            },
                            codecCpuFallback = true,
                            codecContext = BuildConfig.QWEN_CODEC_CONTEXT,
                            codecNpuTarget = npuTarget,
                        ),
                    )
                    val loaded = checkNotNull(engine)
                    Log.i(
                        TAG,
                        "Qwen3-TTS loaded; talker=${loaded.talkerModelFile}; " +
                            "talker_cache=${loaded.talkerCacheSlots}; " +
                            "mtp=${loaded.mtpModelFile}; codec=${loaded.codecBackend.id}; " +
                            "mtp_frame=${loaded.mtpFrameModelFile}; " +
                            "mtp_frame_backend=${loaded.mtpFrameBackend.id}; " +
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
            val effectiveTemperature = options.temperature.coerceIn(0.3f, 0.9f)
            val thermalBefore = thermalStatus()
            val threadPriority = Process.getThreadPriority(Process.myTid())
            var sinkNs = 0L
            val hintSession = createPerformanceHintSession()
            var lastFrameNs = SystemClock.uptimeNanos()
            val result = try {
                activeEngine.synthesize(
                    text = text,
                    language = options.language,
                    spk = activeSpeaker,
                    temperature = effectiveTemperature,
                    maxFrames = options.maxAudioFrames,
                    progress = object : Qwen3TtsEngine.Progress {
                        override fun onFrame(frame: Int) {
                            if (generation.get() != myGeneration) {
                                throw CancellationException()
                            }
                            val now = SystemClock.uptimeNanos()
                            if (frame > 1) {
                                runCatching {
                                    hintSession?.reportActualWorkDuration(now - lastFrameNs)
                                }
                            }
                            lastFrameNs = now
                        }
                    },
                    cancelled = { generation.get() != myGeneration },
                    audioSink = { audio ->
                        val sinkStarted = System.nanoTime()
                        try {
                            generation.get() == myGeneration &&
                                sink.onPcmChunk(floatToPcm16(audio))
                        } finally {
                            // This includes PCM conversion and time blocked on the
                            // narration channel. The proof-of-concept benchmark
                            // has no playback sink, so report it separately.
                            sinkNs += System.nanoTime() - sinkStarted
                        }
                    },
                )
            } finally {
                hintSession?.close()
            }
            val audioSamples = result.audio.size.toLong()
            val audioMs = samplesToMs(audioSamples)
            val sinkMs = sinkNs / 1_000_000L
            val computeMs = (result.wallMs - sinkMs).coerceAtLeast(0L)
            synthesisCount++
            totalAudioSamples += audioSamples
            totalWallMs += result.wallMs
            totalComputeMs += computeMs
            val wallRtf = rtf(result.wallMs, audioSamples)
            val computeRtf = rtf(computeMs, audioSamples)
            val rollingWallRtf = rtf(totalWallMs, totalAudioSamples)
            val rollingComputeRtf = rtf(totalComputeMs, totalAudioSamples)
            val codecWindows = codecWindowCount(
                result.frames,
                activeEngine.codecChunk,
                activeEngine.codecCtx,
            )
            val thermalAfter = thermalStatus()
            val sampler = if (activeEngine.mtpFrameModelFile == null) {
                "native_sequential_mtp"
            } else {
                "native_fused_mtp"
            }

            Log.i(
                TAG,
                "QWEN_RTF count=$synthesisCount text_chars=${text.length} " +
                    "frames=${result.frames} codec_windows=$codecWindows " +
                    "audio_s=${seconds(audioSamples)} " +
                    "wall_ms=${result.wallMs} sink_ms=$sinkMs compute_ms=$computeMs " +
                    "rtf=${decimal(wallRtf)} compute_rtf=${decimal(computeRtf)} " +
                    "rolling_rtf=${decimal(rollingWallRtf)} " +
                    "rolling_compute_rtf=${decimal(rollingComputeRtf)} " +
                    "prompt_ms=${result.promptMs} prefill_ms=${result.prefillMs} " +
                    "talker_ms=${result.talkerMs} " +
                    "talker_run_ms=${result.talkerRunMs} mtp_ms=${result.mtpMs} " +
                    "mtp_run_ms=${result.mtpRunMs} mtp_head_ms=${result.mtpHeadMs} " +
                    "mtp_sample_ms=${result.mtpSampleMs} codec_ms=${result.codecMs} " +
                    "mtp_main_ms=${result.mtpMainMs} " +
                    "native_cp_total_ms=${result.mtpNativeMs} " +
                    "native_cp_threads=${activeEngine.mtpThreads} " +
                    "native_cp_quantize_ms=${result.nativeQuantizeMs} " +
                    "native_cp_matvec_ms=${result.nativeMatvecMs} " +
                    "native_cp_argmax_ms=${result.nativeArgmaxMs} " +
                    "native_cp_attention_ms=${result.nativeAttentionMs} " +
                    "native_cp_norm_ffn_ms=${result.nativeNormFfnMs} " +
                    "native_cp_thread_sync_ms=${result.nativeThreadSyncMs} " +
                    "native_cp_split_regions=${result.nativeSplitRegions} " +
                    "native_cp_split_main_ms=${result.nativeSplitMainMs} " +
                    "native_cp_split_worker_ms=${result.nativeSplitWorkerMs} " +
                    "native_cp_split_wait_ms=${result.nativeSplitWaitMs} " +
                    "native_cp_rows_main=${result.nativeRowsMain} " +
                    "native_cp_rows_worker=${result.nativeRowsWorker} " +
                    "native_cp_quant_main=${result.nativeQuantMain} " +
                    "native_cp_quant_worker=${result.nativeQuantWorker} " +
                    "native_cp_sdot_rows_main=${result.nativeSdotRowsMain} " +
                    "native_cp_sdot_rows_worker=${result.nativeSdotRowsWorker} " +
                    "native_cp_scalar_rows=${result.nativeScalarRows} " +
                    "native_cp_main_cpu=${result.nativeCpuMain} " +
                    "native_cp_worker_cpu=${result.nativeCpuWorker} " +
                    "native_cp_cpu_moves_main=${result.nativeCpuMovesMain} " +
                    "native_cp_cpu_moves_worker=${result.nativeCpuMovesWorker} " +
                    "native_cp_overlaps=${result.nativeOverlaps} " +
                    "native_cp_main_nice=${result.nativeMainNice} " +
                    "native_cp_worker_nice=${result.nativeWorkerNice} " +
                    "native_cp_main_policy=${result.nativeMainPolicy} " +
                    "native_cp_worker_policy=${result.nativeWorkerPolicy} " +
                    "native_cp_main_affinity=0x${result.nativeMainAffinity.toString(16)} " +
                    "native_cp_worker_affinity=0x${result.nativeWorkerAffinity.toString(16)} " +
                    "native_cp_main_freq_khz=${result.nativeMainFreqKhz} " +
                    "native_cp_worker_freq_khz=${result.nativeWorkerFreqKhz} " +
                    "native_cp_pin=${activeEngine.nativeMtpPin?.let { "${it.first},${it.second}" } ?: "off"} " +
                    "mtp_ms_per_frame=${decimal(mtpMsPerFrame(result))} " +
                    "cp_steps_ms=${result.cpStepMs.joinToString(",")} " +
                    "backend=${activeEngine.codecBackend.id} " +
                    "talker_model=${activeEngine.talkerModelFile} " +
                        "mtp_model=${activeEngine.mtpModelFile} " +
                        "mtp_frame_model=${activeEngine.mtpFrameModelFile} " +
                        "mtp_frame_backend=${activeEngine.mtpFrameBackend.id} " +
                    "codec_model=${activeEngine.codecModelFile} sampling=top50 " +
                    "mtp_profile=${mtpProfile.preferenceValue} sampler=$sampler " +
                    "temperature=${decimal(effectiveTemperature.toDouble())} " +
                    "runtime_profile=${BuildConfig.QWEN_RUNTIME_PROFILE} " +
                    "litert=${BuildConfig.QWEN_LITERT_VERSION} " +
                    "qnn=${BuildConfig.QWEN_QNN_VERSION} " +
                    "thread_priority=$threadPriority " +
                    "hit_frame_limit=${result.hitFrameLimit} " +
                    "thermal_before=$thermalBefore thermal_after=$thermalAfter",
            )
            TtsSynthesisDiagnostics(
                engineId = id,
                accelerator = if (activeEngine.codecBackend == Qwen3TtsEngine.Backend.NPU) {
                    TtsAccelerator.NPU
                } else {
                    TtsAccelerator.CPU
                },
                audioFrames = audioSamples,
                wallMs = result.wallMs,
                details = mapOf(
                    "audio_ms" to audioMs,
                    "sink_ms" to sinkMs,
                    "compute_ms" to computeMs,
                    "prompt_ms" to result.promptMs,
                    "prefill_ms" to result.prefillMs,
                    "talker_ms" to result.talkerMs,
                    "mtp_ms" to result.mtpMs,
                    "codec_ms" to result.codecMs,
                    "talker_run_ms" to result.talkerRunMs,
                    "mtp_run_ms" to result.mtpRunMs,
                    "mtp_head_ms" to result.mtpHeadMs,
                    "mtp_sample_ms" to result.mtpSampleMs,
                    "mtp_main_ms" to result.mtpMainMs,
                    "native_cp_total_ms" to result.mtpNativeMs,
                    "native_cp_threads" to activeEngine.mtpThreads.toLong(),
                    "native_cp_quantize_ms" to result.nativeQuantizeMs,
                    "native_cp_matvec_ms" to result.nativeMatvecMs,
                    "native_cp_argmax_ms" to result.nativeArgmaxMs,
                    "native_cp_attention_ms" to result.nativeAttentionMs,
                    "native_cp_norm_ffn_ms" to result.nativeNormFfnMs,
                    "native_cp_thread_sync_ms" to result.nativeThreadSyncMs,
                    // Rounded for the Long-typed diagnostics map; the exact
                    // value is in the QWEN_RTF log line.
                    "mtp_ms_per_frame" to mtpMsPerFrame(result).toLong(),
                    "cp_step_0_ms" to result.cpStepMs[0],
                    "cp_step_1_ms" to result.cpStepMs[1],
                    "cp_step_2_ms" to result.cpStepMs[2],
                    "cp_step_3_ms" to result.cpStepMs[3],
                    "cp_step_4_ms" to result.cpStepMs[4],
                    "cp_step_5_ms" to result.cpStepMs[5],
                    "cp_step_6_ms" to result.cpStepMs[6],
                    "cp_step_7_ms" to result.cpStepMs[7],
                    "cp_step_8_ms" to result.cpStepMs[8],
                    "cp_step_9_ms" to result.cpStepMs[9],
                    "cp_step_10_ms" to result.cpStepMs[10],
                    "cp_step_11_ms" to result.cpStepMs[11],
                    "cp_step_12_ms" to result.cpStepMs[12],
                    "cp_step_13_ms" to result.cpStepMs[13],
                    "cp_step_14_ms" to result.cpStepMs[14],
                    "talker_cache_slots" to activeEngine.talkerCacheSlots.toLong(),
                    "mtp_cache_slots" to activeEngine.mtpCacheSlots.toLong(),
                ),
                metadata = buildMap {
                    put("rtf", decimal(wallRtf))
                    put("compute_rtf", decimal(computeRtf))
                    put("rolling_rtf", decimal(rollingWallRtf))
                    put("rolling_compute_rtf", decimal(rollingComputeRtf))
                    put("codec_windows", codecWindows.toString())
                    put("codec_context", activeEngine.codecCtx.toString())
                    put("sampling", "top50")
                    put("sampler", sampler)
                    put("temperature", decimal(effectiveTemperature.toDouble()))
                    put("runtime_profile", BuildConfig.QWEN_RUNTIME_PROFILE)
                    put("litert", BuildConfig.QWEN_LITERT_VERSION)
                    put("qnn", BuildConfig.QWEN_QNN_VERSION)
                    put("thread_priority", threadPriority.toString())
                    put("hit_frame_limit", result.hitFrameLimit.toString())
                    put("termination", if (result.hitFrameLimit) "frame_limit" else "eos")
                    put("thermal_before", thermalBefore.toString())
                    put("thermal_after", thermalAfter.toString())
                    put("codec_model", activeEngine.codecModelFile)
                    put("talker_model", activeEngine.talkerModelFile)
                    put("talker_cache_slots", activeEngine.talkerCacheSlots.toString())
                    put("mtp_cache_slots", activeEngine.mtpCacheSlots.toString())
                    put("talker_cache_preference", BuildConfig.QWEN_TALKER_CACHE)
                    talkerSelection?.fallbackReason?.let { put("talker_selection_fallback", it) }
                    put("mtp_model", activeEngine.mtpModelFile)
                    put(
                        "mtp_profile",
                        mtpProfile.preferenceValue,
                    )
                    put("mtp_frame_model", activeEngine.mtpFrameModelFile ?: "sequential")
                    put("native_cp_threads", activeEngine.mtpThreads.toString())
                    put("mtp_ms_per_frame", decimal(mtpMsPerFrame(result)))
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
                talkerSelection = null
                mtpProfile = QwenDebugOptions.defaultMtpProfile
                selectionFallbackReason = null
                resetRtfCounters()
            }
        }
    }

    private fun resetRtfCounters() {
        synthesisCount = 0L
        totalAudioSamples = 0L
        totalWallMs = 0L
        totalComputeMs = 0L
    }

    private fun thermalStatus(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        appContext.getSystemService(PowerManager::class.java)?.currentThermalStatus
            ?: PowerManager.THERMAL_STATUS_NONE
    } else {
        -1
    }

    private fun createPerformanceHintSession(): PerformanceHintManager.Session? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return runCatching {
            appContext.getSystemService(PerformanceHintManager::class.java)
                ?.createHintSession(
                    intArrayOf(Process.myTid()),
                    TARGET_FRAME_NS,
                )
        }.onFailure {
            Log.d(TAG, "Performance hint session unavailable", it)
        }.getOrNull()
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
            "talker_fp32.tflite",
            "mtp_int8.tflite",
            "mtp_frame_greedy_int4.tflite",
            "mtp_frame_greedy_skipmlp3_int4.tflite",
            "mtp_frame_greedy_l4_int4.tflite",
            "codec_decoder_fp32.tflite",
            "codec_embedding_fp32.npy",
            "mtp_embeddings_fp16.npy",
            "mtp_heads_int8.bin",
            "mtp_head_scales_fp32.npy",
            "text_embedding_projected_fp16.npy",
            "vocab.json",
            "merges.txt",
            SPEAKER_ENCODER,
        )

        private const val SAMPLE_RATE = 24_000L
        private const val TARGET_FRAME_NS = 70_000_000L

        internal fun rtf(elapsedMs: Long, audioSamples: Long): Double =
            if (audioSamples <= 0L) 0.0 else elapsedMs * SAMPLE_RATE / (audioSamples * 1_000.0)

        internal fun mtpMsPerFrame(result: Qwen3TtsEngine.Result): Double =
            if (result.frames <= 0) 0.0 else result.mtpMs.toDouble() / result.frames

        internal fun samplesToMs(audioSamples: Long): Long =
            if (audioSamples <= 0L) 0L else audioSamples * 1_000L / SAMPLE_RATE

        internal fun codecWindowCount(frames: Int, window: Int, context: Int): Int = when {
            frames <= 0 -> 0
            frames <= window -> 1
            else -> 1 + (frames - window + (window - context) - 1) / (window - context)
        }

        private fun seconds(audioSamples: Long): String =
            decimal(audioSamples / SAMPLE_RATE.toDouble())

        internal fun decimal(value: Double): String =
            String.format(Locale.US, "%.3f", value)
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
