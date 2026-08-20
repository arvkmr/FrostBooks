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
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.Random
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.exp
import kotlin.math.min

/**
 * Qwen3-TTS on LiteRT: the host-orchestrated Compiled Model decode loop.
 *
 * Runs three graphs — talker LM (prefill_32/decode signatures), MTP
 * code-predictor transformer step (invoked once per enabled codebook), and the
 * codec decoder (64-frame chunks -> 24 kHz PCM) — plus host-side BPE
 * tokenization, embedding-table lookups, prompt assembly, and sampling. It is
 * a Kotlin port of the Python reference pipeline in the sibling `python/`
 * directory, which reproduces the PyTorch implementation token-for-token
 * under greedy decoding.
 *
 * All model files live in [dir] (pushed by `install_to_device.sh`).
 */
internal class Qwen3TtsEngine(
    private val context: Context,
    private val dir: File,
    val config: Config = Config(),
) {

    companion object {
        private const val TAG = "Qwen3Tts"
        private const val HIDDEN = 1024
        private const val CODEC_VOCAB = 3072
        private const val NEG = -1e9f
        private const val EOS = 2150
        private const val PAD_ID = 2148
        private const val BOS_ID = 2149
        private const val THINK = 2154
        private const val THINK_BOS = 2156
        private const val THINK_EOS = 2157
        private const val NOTHINK = 2155
        private const val TTS_BOS = 151672
        private const val TTS_EOS = 151673
        private const val TTS_PAD = 151671
        private const val MTP_LAYERS = 5
        private const val MTP_VOCAB = 2048
        private const val MTP_NATIVE_CODEBOOKS = 15
        private const val CODEC_CHUNK = 64
        private const val CODEC_CTX = 25
        private const val UPSAMPLE = 1920
        const val SAMPLE_RATE = 24000

        // <|im_start|>assistant\n   and   <|im_end|>\n<|im_start|>assistant\n
        private val PROMPT_PREFIX = intArrayOf(151644, 77091, 198)
        private val PROMPT_SUFFIX = intArrayOf(151645, 198, 151644, 77091, 198)

        val LANGUAGE_IDS = mapOf(
            "chinese" to 2055, "english" to 2050, "german" to 2053,
            "italian" to 2070, "portuguese" to 2071, "spanish" to 2054,
            "japanese" to 2058, "korean" to 2064, "french" to 2061,
            "russian" to 2069,
        )
    }

    enum class Backend(val id: String, internal val accelerator: Accelerator) {
        CPU("cpu", Accelerator.CPU),
        GPU("gpu", Accelerator.GPU),
        NPU("npu", Accelerator.NPU);

        companion object {
            fun fromId(id: String): Backend = entries.firstOrNull {
                it.id == id.lowercase()
            } ?: throw IllegalArgumentException(
                "accelerator must be cpu, gpu, or npu: $id")
        }
    }

    /** Per-model CPU thread configuration and codec accelerator selection. */
    data class Config(
        // Measured optimum on the S24: more Talker threads contend with MTP
        // for the big cores and slow generation down.
        val talkerThreads: Int = 3,
        val mtpThreads: Int = 2,
        val codecThreads: Int = 4,
        val talkerFile: String? = null,
        val expectedTalkerCacheSlots: Int? = null,
        val mtpFile: String? = null,
        /** One-call greedy MTP frame; preferred over the 16-call step graph. */
        val mtpFrameFile: String? = null,
        /** Exact-match AOT companion for [mtpFrameFile], when installed. */
        val mtpFrameNpuFile: String? = null,
        /** Native MTP Code Predictor packed weights (replaces [mtpFrameFile]). */
        val mtpNativeWeightsFile: String? = null,
        /** Native backend id for [mtpNativeWeightsFile] (QwenDebugOptions ids). */
        val mtpNativeBackend: Int = QwenDebugOptions.NATIVE_MTP_BACKEND_I8_SDOT,
        /**
         * Diagnostic CPU pinning for the native Code Predictor threads:
         * caller and persistent-worker cpu ids; negative disables that side.
         */
        val mtpNativePinMain: Int = -1,
        val mtpNativePinWorker: Int = -1,
        val codecFile: String? = null,
        val codecBackend: Backend = Backend.CPU,
        val codecCpuFallback: Boolean = true,
        /** Left-context frames for chunked decode; defaults to reference 25. */
        val codecContext: Int? = null,
        /** Exact vendor/SoC/artifact resolved from the installed manifest. */
        val codecNpuTarget: ResolvedNpuTarget? = null,
    ) {
        init {
            require(talkerThreads > 0 && mtpThreads > 0 && codecThreads > 0) {
                "thread counts must be positive"
            }
        }
    }

    private val tokenizer =
        QwenBpeTokenizer(File(dir, "vocab.json"), File(dir, "merges.txt"))

    /** Exposes plain-text tokenization for the startup self-test. */
    fun encodeText(text: String): IntArray = tokenizer.encode(text)

    // Host tables. Large tables stay memory-mapped fp16. Production releases
    // fold text_embedding + text_projection offline into one 1024-wide table;
    // the raw-table path remains only for legacy/test layouts.
    private val codecEmb = Npy.loadFloats(File(dir, "codec_embedding_fp32.npy"))
    private val mtpEmb: ShortBuffer = Npy.mmapHalf(File(dir, "mtp_embeddings_fp16.npy"))
    private val projectedTextFile = File(dir, "text_embedding_projected_fp16.npy")
    private val projectedTextEmb: ShortBuffer? = projectedTextFile
        .takeIf(File::isFile)?.let(Npy::mmapHalf)
    private val textEmb: ShortBuffer? = if (projectedTextEmb == null) {
        Npy.mmapHalf(File(dir, "text_embedding_fp16.npy"))
    } else null
    private val proj: Map<String, FloatArray>? = if (projectedTextEmb == null) {
        Npy.loadNpz(
            File(dir, "text_projection_fp32.npz"), listOf("w1", "b1", "w2", "b2"))
    } else null
    // Synthesis runs serially on the app's worker, so these hot-path sampling
    // buffers can be reused without synchronization or per-token allocation.
    private val talkerScores = FloatArray(CODEC_VOCAB)
    private val topScores = FloatArray(50)
    private val topIds = IntArray(50)
    private val topWeights = DoubleArray(50)

    private fun load(
        name: String,
        threads: Int,
        backend: Backend = Backend.CPU,
        environment: Environment? = null,
        npuVendor: QwenNpuVendor? = null,
    ): CompiledModel {
        val f = File(dir, name)
        check(f.exists()) { "Model not found: $name — run install_to_device.sh" }
        val options = CompiledModel.Options(backend.accelerator)
        when (backend) {
            Backend.CPU -> {
                options.cpuOptions = CompiledModel.CpuOptions(threads, null, null)
            }
            Backend.GPU -> {
                // Retained only as an experimental path: both OpenCL and
                // OpenGL produced audible codec artifacts on the S24 Ultra.
                options.gpuOptions = CompiledModel.GpuOptions(
                    precision = CompiledModel.GpuOptions.Precision.FP32,
                )
            }
            Backend.NPU -> {
                if (npuVendor == QwenNpuVendor.QUALCOMM) {
                    options.qualcommOptions = CompiledModel.QualcommOptions(
                        htpPerformanceMode =
                            CompiledModel.QualcommOptions.HtpPerformanceMode.HIGH_PERFORMANCE,
                    )
                }
            }
        }
        return CompiledModel.create(f.absolutePath, options, environment)
    }

    val talkerModelFile = config.talkerFile ?: QwenTalkerModelPolicy.CANONICAL_FILE
    private val talker = load(talkerModelFile, config.talkerThreads)
    // Worker count surfaced for the native Code Predictor j1/j2 benchmark
    // comparison (also threads the step-graph fallback interpreter uses).
    val mtpThreads = config.mtpThreads
    // The recursively fed 5-layer predictor is more quantization-sensitive
    // than the Talker. INT8 is the only validated low-bit MTP artifact.
    val mtpModelFile = config.mtpFile ?: listOf(
        "mtp_int8.tflite", "mtp_fp32.tflite")
        .first { File(dir, it).exists() }
    private val mtp = load(mtpModelFile, config.mtpThreads)
    // Current low-bit codec recipes fail their waveform/runtime gates. Keep
    // them available only through an explicit benchmark override.
    val codecSourceModelFile = config.codecFile ?: "codec_decoder_fp32.tflite"
    val codecBackendRequested = config.codecBackend
    private data class CodecLoad(
        val model: CompiledModel,
        val backend: Backend,
        val file: String,
        val environment: Environment? = null,
        val npuTarget: ResolvedNpuTarget? = null,
        val fallbackReason: String? = null,
    )
    private val codecLoad: CodecLoad = try {
        if (codecBackendRequested == Backend.NPU) {
            // Never JIT this graph on the phone. The resolver accepts only a
            // schema-2 AOT artifact whose vendor and canonical SoC exactly
            // match the device and which passed LiteRT's compatibility check.
            val target = checkNotNull(config.codecNpuTarget) {
                "No compatible schema-2 NPU codec was selected"
            }
            val aotFile = File(dir, target.artifact)
            check(aotFile.isFile) { "Precompiled NPU codec not found: ${aotFile.name}" }

            // QNN host libraries and performance options are Qualcomm-only.
            // MediaTek dispatch dynamically binds to the phone's NeuroPilot
            // adapter and must not load or package QNN/proprietary MTK runtime.
            if (target.vendor == QwenNpuVendor.QUALCOMM) {
                System.loadLibrary("QnnSystem")
                System.loadLibrary("QnnHtp")
            }
            val environment = Environment.create(
                BuiltinNpuAcceleratorProvider(context.applicationContext))
            try {
                Log.i(
                    TAG,
                    "Loading precompiled ${target.vendor.apiValue.displayName} " +
                        "codec for ${target.socModel}: ${aotFile.name}",
                )
                CodecLoad(
                    load(
                        aotFile.name,
                        config.codecThreads,
                        codecBackendRequested,
                        environment,
                        target.vendor,
                    ),
                    codecBackendRequested,
                    aotFile.name,
                    environment,
                    target,
                )
            } catch (failure: Throwable) {
                environment.close()
                throw failure
            }
        } else {
            CodecLoad(
                load(
                    codecSourceModelFile,
                    config.codecThreads,
                    codecBackendRequested,
                ),
                codecBackendRequested,
                codecSourceModelFile,
            )
        }
    } catch (acceleratorFailure: Throwable) {
        if (codecBackendRequested == Backend.CPU || !config.codecCpuFallback) {
            throw acceleratorFailure
        }
        Log.w(
            TAG,
            "${codecBackendRequested.id.uppercase()} codec load failed; " +
                "falling back to CPU",
            acceleratorFailure,
        )
        CodecLoad(
            load(codecSourceModelFile, config.codecThreads),
            Backend.CPU,
            codecSourceModelFile,
            npuTarget = config.codecNpuTarget,
            fallbackReason = acceleratorFailure.message
                ?: acceleratorFailure::class.java.simpleName,
        )
    }
    private val codec = codecLoad.model
    private val codecEnvironment = codecLoad.environment
    val codecModelFile = codecLoad.file
    val codecBackend = codecLoad.backend
    val codecNpuTarget = codecLoad.npuTarget
    val codecFallbackReason = codecLoad.fallbackReason

    private data class MtpFrameLoad(
        val model: CompiledModel?,
        val backend: Backend,
        val file: String?,
        val fallbackReason: String? = null,
    )
    private val mtpFrameLoad: MtpFrameLoad = config.mtpFrameFile?.let { source ->
        val npuFile = config.mtpFrameNpuFile
        if (npuFile != null && codecEnvironment != null && codecNpuTarget != null) {
            try {
                MtpFrameLoad(
                    load(
                        npuFile, config.mtpThreads, Backend.NPU,
                        codecEnvironment, codecNpuTarget.vendor),
                    Backend.NPU,
                    npuFile,
                )
            } catch (failure: Throwable) {
                Log.w(TAG, "Fused MTP NPU load failed; using fused CPU graph", failure)
                MtpFrameLoad(
                    load(source, config.mtpThreads), Backend.CPU, source,
                    failure.message ?: failure::class.java.simpleName)
            }
        } else {
            MtpFrameLoad(load(source, config.mtpThreads), Backend.CPU, source)
        }
    } ?: MtpFrameLoad(null, Backend.CPU, null)
    private val fusedMtp = mtpFrameLoad.model
    val mtpFrameModelFile = mtpFrameLoad.file
    val mtpFrameBackend = mtpFrameLoad.backend
    val mtpFrameFallbackReason = mtpFrameLoad.fallbackReason
    val codecCodebooks =
        codec.getInputTensorType("args_0").layout!!.dimensions[1]
    /** Fixed window size (frames) of the installed codec graph. */
    val codecChunk =
        codec.getInputTensorType("args_0").layout!!.dimensions[2]
    // Left-context policy for the golden 64-frame codec graph.
    val codecCtx = config.codecContext ?: CODEC_CTX
    init {
        require(codecCodebooks in 1..16) {
            "codec graph must accept between 1 and 16 codebooks"
        }
        require(codecChunk == CODEC_CHUNK) {
            "only the supported $CODEC_CHUNK-frame codec graph may be loaded, got $codecChunk"
        }
        require(codecCtx in 1 until codecChunk) {
            "codecContext must be in [1, ${codecChunk - 1}] for a " +
                "$codecChunk-frame codec graph"
        }
    }
    // Read cache lengths from the regenerated graphs. This allows 256/512
    // token Talker variants without rebuilding the Kotlin app and keeps the
    // original 17-slot MTP graph backward-compatible with the new 16-slot one.
    private val talkerCache =
        talker.getInputTensorType("mask", "decode").layout!!.dimensions.last()
    private val mtpCache =
        mtp.getInputTensorType("args_2").layout!!.dimensions.last()
    private val mtpKvFloats = MTP_LAYERS * 8 * mtpCache * 128

    /** Actual Talker KV cache; this is intentionally distinct from [mtpCache]. */
    val talkerCacheSlots: Int = talkerCache
    val mtpCacheSlots: Int = mtpCache

    init {
        config.expectedTalkerCacheSlots?.let { expected ->
            require(talkerCache == expected) {
                "Requested $expected-slot Talker model but ${talkerModelFile} exposes " +
                    "$talkerCache slots"
            }
        }
    }

    // New optimized releases externalize the output heads; absence means the
    // old all-head graph is installed and activates the compatibility path.
    private val mtpHeads: FloatBuffer? = File(dir, "mtp_heads_fp32.npy")
        .takeIf { it.exists() }?.let { Npy.mmapFloat(it) }
    private val mtpHeadsInt8 = File(dir, "mtp_heads_int8.bin")
        .takeIf { it.exists() }?.let { Npy.mmapBytes(it) }
    private val mtpHeadScales = File(dir, "mtp_head_scales_fp32.npy")
        .takeIf { it.exists() }?.let { Npy.mmapFloat(it) }
    private val hasInt8Heads = mtpHeadsInt8 != null && mtpHeadScales != null
    private val hasExternalHeads = hasInt8Heads || mtpHeads != null

    // Native MTP Code Predictor (optional). Loaded when a packed weights file
    // is installed and the config requests it; replaces the fused TFLite graph.
    private val nativeMtp: Long? = config.mtpNativeWeightsFile?.let { name ->
        File(dir, name).takeIf { it.exists() }?.let { f ->
            NativeOps.nativeMtpCreate(
                f.absolutePath, config.mtpNativeBackend, config.mtpThreads)
        }?.takeIf { it != 0L }?.also { ctx ->
            if (config.mtpNativePinMain >= 0 || config.mtpNativePinWorker >= 0) {
                NativeOps.nativeMtpSetAffinity(
                    ctx, config.mtpNativePinMain, config.mtpNativePinWorker)
            }
        }
    }
    // Actual pinning state for the ready/log line (null: not requested).
    internal val nativeMtpPin: Pair<Int, Int>? =
        if (config.mtpNativePinMain >= 0 || config.mtpNativePinWorker >= 0) {
            config.mtpNativePinMain to config.mtpNativePinWorker
        } else {
            null
        }
    private val nativeTimingNs = LongArray(46)
    // Last-frame split diagnostics (per-frame states, not run sums).
    private var lastNativeCpuMain = -1L
    private var lastNativeCpuWorker = -1L
    private var lastNativeCpuMovesMain = 0L
    private var lastNativeCpuMovesWorker = 0L
    private var lastNativeOverlaps = 0L
    private var lastNativeSched = LongArray(8)

    private val kvNames = (0 until 28).flatMap {
        listOf("kv_cache_k_$it", "kv_cache_v_$it")
    }
    // Synthesis is serialized by QwenTtsBackend. Keep the very large Talker
    // KV ping-pong buffers for the engine lifetime instead of allocating them
    // for every sentence.
    private val talkerState = TalkerState()
    private val codecInputs = codec.createInputBuffers()
    private val codecOutputs = codec.createOutputBuffers()
    // Keep the codec worker alive across sentence/cache chunks. This avoids
    // thread setup/teardown and lets the NPU queue remain warm for narration.
    // Individual requests still fence before returning so callbacks never
    // escape their synchronous backend contract.
    private val codecExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "qwen-codec-npu")
    }

    data class Result(
        val audio: FloatArray, val frames: Int,
        val promptMs: Long, val prefillMs: Long, val talkerMs: Long, val mtpMs: Long,
        val codecMs: Long, val talkerRunMs: Long, val mtpRunMs: Long,
        val mtpHeadMs: Long, val mtpSampleMs: Long, val wallMs: Long,
        val hitFrameLimit: Boolean,
        // Native MTP Code Predictor breakdown (all totals over the run, ms).
        val mtpMainMs: Long, val mtpNativeMs: Long,
        val nativeQuantizeMs: Long, val nativeMatvecMs: Long,
        val nativeArgmaxMs: Long, val nativeAttentionMs: Long,
        val nativeNormFfnMs: Long, val nativeThreadSyncMs: Long,
        // J2 split diagnostics: run totals for compute/wait/rows/kernel
        // dispatch; CPU placement, migrations, and span overlaps are
        // per-frame states reported from the last frame.
        val nativeSplitRegions: Long,
        val nativeSplitMainMs: Long, val nativeSplitWorkerMs: Long,
        val nativeSplitWaitMs: Long,
        val nativeRowsMain: Long, val nativeRowsWorker: Long,
        val nativeQuantMain: Long, val nativeQuantWorker: Long,
        val nativeSdotRowsMain: Long, val nativeSdotRowsWorker: Long,
        val nativeScalarRows: Long,
        val nativeCpuMain: Long, val nativeCpuWorker: Long,
        val nativeCpuMovesMain: Long, val nativeCpuMovesWorker: Long,
        val nativeOverlaps: Long,
        // Per-thread scheduler state from the last frame: nice, policy,
        // affinity mask (hex), and sampled cpu frequency in kHz.
        val nativeMainNice: Long, val nativeWorkerNice: Long,
        val nativeMainPolicy: Long, val nativeWorkerPolicy: Long,
        val nativeMainAffinity: Long, val nativeWorkerAffinity: Long,
        val nativeMainFreqKhz: Long, val nativeWorkerFreqKhz: Long,
        val cpStepMs: LongArray,
    )

    interface Progress { fun onFrame(frame: Int) }

    /**
     * Synthesizes [text] in the voice of [spk] (1024-d x-vector).
     *
     * With [greedy] the loop matches the Python reference (and hence the
     * PyTorch implementation) token-for-token; otherwise top-k/temperature
     * sampling with the model's default parameters.
     */
    fun synthesize(
        text: String, language: String = "english",
        spk: FloatArray, greedy: Boolean = false,
        temperature: Float = 0.9f,
        seed: Long? = null, maxFrames: Int? = null,
        progress: Progress? = null,
        cancelled: (() -> Boolean)? = null,
        audioSink: ((FloatArray) -> Boolean)? = null,
    ): Result {
        require(text.isNotBlank()) { "text must not be blank" }
        require(spk.size == HIDDEN) { "speaker embedding must contain $HIDDEN floats" }
        require(temperature.isFinite() && temperature > 0f) {
            "temperature must be positive"
        }
        val synthesisStartNs = System.nanoTime()
        val rnd = if (seed != null) Random(seed) else Random()
        fun checkCancelled() {
            if (cancelled?.invoke() == true) throw CancellationException()
        }
        checkCancelled()

        // ---- prompt assembly (host-side, plain lookups + the tiny MLP) ----
        val textIds = tokenizer.encode(text)
        val ttsBos = embedText(intArrayOf(TTS_BOS))[0]
        val ttsEos = embedText(intArrayOf(TTS_EOS))[0]
        val ttsPad = embedText(intArrayOf(TTS_PAD))[0]

        val control = if (language == "auto") {
            intArrayOf(NOTHINK, THINK_BOS, THINK_EOS)
        } else {
            val lang = LANGUAGE_IDS[language.lowercase()]
                ?: throw IllegalArgumentException("language: $language")
            intArrayOf(THINK, THINK_BOS, lang, THINK_EOS)
        }
        // control embeds | speaker | pad,bos  -> [C+3, 1024]
        val codecPre = ArrayList<FloatArray>()
        for (id in control) {
            codecPre.add(codecRow(id))
        }
        codecPre.add(spk.copyOf())
        codecPre.add(codecRow(PAD_ID))
        codecPre.add(codecRow(BOS_ID))

        val role = embedText(PROMPT_PREFIX)                      // [3,1024]
        val body = Array(codecPre.size - 1) { i ->              // pads+bos + codecPre[:-1]
            val cond = if (i < codecPre.size - 2) ttsPad else ttsBos
            add(cond, codecPre[i])
        }
        val firstText = add(embedText(intArrayOf(textIds[0]))[0], codecPre.last())
        val prefill = role + body + arrayOf(firstText)           // [P,1024]
        val trailing = ArrayList<FloatArray>()                   // streamed text cond
        for (i in 1 until textIds.size) {
            trailing.add(embedText(intArrayOf(textIds[i]))[0])
        }
        trailing.add(ttsEos)
        val promptMs = (System.nanoTime() - synthesisStartNs) / 1_000_000

        // ---- talker prefill + first decode ----
        var t0 = System.nanoTime()
        val decodeKv = talkerState
        decodeKv.prefill(prefill, ::checkCancelled)
        var pos = prefill.size - 1
        var step = decodeKv.decode(prefill.last(), pos, ::checkCancelled)
        val prefillMs = (System.nanoTime() - t0) / 1_000_000
        // The first decode is reported with prefill, not steady-state Talker.
        decodeKv.runNs = 0L

        // ---- frame loop ----
        val suppress = FloatArray(CODEC_VOCAB)
        for (i in 2048 until CODEC_VOCAB) {
            suppress[i] = NEG
        }
        suppress[EOS] = 0f

        val frames = ArrayList<IntArray>()
        val history = HashSet<Int>()
        var talkerNs = 0L
        var mtpNs = 0L
        val mtpTiming = LongArray(3) // graph run, active head, sampling
        nativeTimingNs.fill(0)
        var endedOnEos = false
        // QNN runs independently of the CPU Talker/MTP loop. Once a complete
        // codec window is available, decode it in a single worker while the
        // foreground loop generates the next window. CPU codec keeps the old
        // serial path to avoid oversubscribing the big cores.
        val codecPipeline = if (codecBackend == Backend.NPU) {
            CodecPipeline(::checkCancelled, audioSink)
        } else null
        try {
            // Every generated frame is fed through Talker once. Leave room for
            // the prompt so a short-cache graph stops cleanly rather than indexing
            // beyond its mask/KV tensors.
            val frameLimit = min(maxFrames ?: talkerCache, talkerCache - prefill.size)
                .coerceAtLeast(0)
            while (frames.size < frameLimit) {
                checkCancelled()
                for (i in 0 until CODEC_VOCAB) {
                    talkerScores[i] = step.logits[i] + suppress[i]
                }
                if (frames.size < 2) {
                    talkerScores[EOS] = NEG // min_new_tokens = 2
                }
                for (t in history) {
                    talkerScores[t] = if (talkerScores[t] > 0) {
                        talkerScores[t] / 1.05f
                    } else {
                        talkerScores[t] * 1.05f
                    }
                }
                val cb0 = pick(talkerScores, greedy, temperature, rnd)
                history.add(cb0)
                if (cb0 == EOS) {
                    endedOnEos = true
                    break
                }

                t0 = System.nanoTime()
                val residual = mtpFrame(
                    step.hidden, cb0, greedy, temperature, rnd, mtpTiming,
                    ::checkCancelled)
                mtpNs += System.nanoTime() - t0

                val frame = IntArray(codecCodebooks)
                frame[0] = cb0
                for (i in residual.indices) {
                    frame[i + 1] = residual[i]
                }
                frames.add(frame)
                progress?.onFrame(frames.size)
                codecPipeline?.submitAvailable(frames, final = false)

                // Next Talker input uses the same progressive codebook prefix as
                // the selected codec graph.
                val embed = codecRow(cb0)
                for (i in residual.indices) {
                    addMtpRow(embed, i, residual[i])
                }
                val stepIdx = frames.size - 1
                val cond = if (stepIdx < trailing.size) trailing[stepIdx] else ttsPad
                for (i in 0 until HIDDEN) {
                    embed[i] += cond[i]
                }

                pos += 1
                t0 = System.nanoTime()
                step = decodeKv.decode(embed, pos, ::checkCancelled)
                talkerNs += System.nanoTime() - t0
            }

            // Flush the partial tail, then collect codec chunks in generation
            // order. codecMs is total NPU work; wallMs below is the overlapped time.
            val (audio, codecNs) = if (codecPipeline != null) {
                codecPipeline.finish(frames)
            } else {
                t0 = System.nanoTime()
                decodeCodes(frames, ::checkCancelled, audioSink) to
                    (System.nanoTime() - t0)
            }
            val codecMs = codecNs / 1_000_000
            val mtpNativeMs = nativeTimingNs[0] / 1_000_000
            val mtpMainMs = mtpNs / 1_000_000 - mtpNativeMs
            val cpStepMs = LongArray(MTP_NATIVE_CODEBOOKS) {
                nativeTimingNs[7 + it] / 1_000_000
            }

            return Result(audio, frames.size, promptMs, prefillMs,
                talkerNs / 1_000_000, mtpNs / 1_000_000, codecMs,
                decodeKv.runNs / 1_000_000, mtpTiming[0] / 1_000_000,
                mtpTiming[1] / 1_000_000, mtpTiming[2] / 1_000_000,
                (System.nanoTime() - synthesisStartNs) / 1_000_000,
                hitFrameLimit = !endedOnEos && frames.size >= frameLimit,
                mtpMainMs = mtpMainMs, mtpNativeMs = mtpNativeMs,
                nativeQuantizeMs = nativeTimingNs[1] / 1_000_000,
                nativeMatvecMs = nativeTimingNs[2] / 1_000_000,
                nativeArgmaxMs = nativeTimingNs[3] / 1_000_000,
                nativeAttentionMs = nativeTimingNs[4] / 1_000_000,
                nativeNormFfnMs = nativeTimingNs[5] / 1_000_000,
                nativeThreadSyncMs = nativeTimingNs[6] / 1_000_000,
                nativeSplitRegions = nativeTimingNs[22],
                nativeSplitMainMs = nativeTimingNs[23] / 1_000_000,
                nativeSplitWorkerMs = nativeTimingNs[24] / 1_000_000,
                nativeSplitWaitMs = nativeTimingNs[25] / 1_000_000,
                nativeRowsMain = nativeTimingNs[26],
                nativeRowsWorker = nativeTimingNs[27],
                nativeQuantMain = nativeTimingNs[28],
                nativeQuantWorker = nativeTimingNs[29],
                nativeSdotRowsMain = nativeTimingNs[30],
                nativeSdotRowsWorker = nativeTimingNs[31],
                nativeScalarRows = nativeTimingNs[32],
                nativeCpuMain = lastNativeCpuMain,
                nativeCpuWorker = lastNativeCpuWorker,
                nativeCpuMovesMain = lastNativeCpuMovesMain,
                nativeCpuMovesWorker = lastNativeCpuMovesWorker,
                nativeOverlaps = lastNativeOverlaps,
                nativeMainNice = lastNativeSched[0],
                nativeWorkerNice = lastNativeSched[1],
                nativeMainPolicy = lastNativeSched[2],
                nativeWorkerPolicy = lastNativeSched[3],
                nativeMainAffinity = lastNativeSched[4],
                nativeWorkerAffinity = lastNativeSched[5],
                nativeMainFreqKhz = lastNativeSched[6],
                nativeWorkerFreqKhz = lastNativeSched[7],
                cpStepMs = cpStepMs,
            )
        } finally {
            codecPipeline?.close()
        }
    }

    // ------------------------------------------------------------------
    // Talker: prefill_32 + decode signatures with ping-pong KV buffers.
    // ------------------------------------------------------------------
    private inner class TalkerState : AutoCloseable {
        // Two full KV sets; run() alternates them as inputs/outputs to avoid
        // copying ~235 MB of cache per step.
        val setA = kvNames.associateWith { talker.createOutputBuffer(it, "decode") }
        val setB = kvNames.associateWith { talker.createOutputBuffer(it, "decode") }
        var current = setA // holds the cache AFTER the latest step

        val embIn = talker.createInputBuffer("embeddings", "decode")
        val posIn = talker.createInputBuffer("input_pos", "decode")
        val maskIn = talker.createInputBuffer("mask", "decode")
        val logitsOut = talker.createOutputBuffer("logits", "decode")
        val mask = FloatArray(talkerCache) { NEG }
        var runNs = 0L

        // Prebuild both ping-pong directions. Constructing two 59-entry maps
        // for every token is measurable on ART and is entirely avoidable.
        private val inputsFromA = decodeInputs(setA)
        private val inputsFromB = decodeInputs(setB)
        private val outputsToA = decodeOutputs(setA)
        private val outputsToB = decodeOutputs(setB)

        private fun decodeInputs(
            cache: Map<String, TensorBuffer>,
        ): Map<String, TensorBuffer> = HashMap<String, TensorBuffer>(64).apply {
            put("embeddings", embIn)
            put("input_pos", posIn)
            put("mask", maskIn)
            for (name in kvNames) put(name, cache.getValue(name))
        }

        private fun decodeOutputs(
            cache: Map<String, TensorBuffer>,
        ): Map<String, TensorBuffer> = HashMap<String, TensorBuffer>(64).apply {
            put("logits", logitsOut)
            for (name in kvNames) put(name, cache.getValue(name))
        }

        fun prefill(embeds: Array<FloatArray>, checkCancelled: () -> Unit) {
            checkCancelled()
            val p = embeds.size
            check(p <= 32) { "prompt too long for prefill_32: $p" }
            check(p <= talkerCache) {
                "Talker prompt of $p tokens exceeds ${talkerCache}-slot KV cache"
            }
            val flat = FloatArray(32 * HIDDEN)
            for (t in embeds.indices) {
                System.arraycopy(embeds[t], 0, flat, t * HIDDEN, HIDDEN)
            }
            val maskFlat = FloatArray(32 * talkerCache) { NEG }
            for (row in 0 until 32) {
                val allowed = min(row, p - 1) + 1
                for (c in 0 until allowed) {
                    maskFlat[row * talkerCache + c] = 0f
                }
            }
            val inputs = HashMap<String, TensorBuffer>()
            inputs["embeddings"] = talker.createInputBuffer("embeddings", "prefill_32")
                .also { it.writeFloat(flat) }
            inputs["input_pos"] = talker.createInputBuffer("input_pos", "prefill_32")
                .also { it.writeInt(IntArray(32) { i -> i }) }
            inputs["mask"] = talker.createInputBuffer("mask", "prefill_32")
                .also { it.writeFloat(maskFlat) }
            val zero = FloatArray(8 * talkerCache * 128)
            for (name in kvNames) {
                inputs[name] = talker.createInputBuffer(name, "prefill_32")
                    .also { it.writeFloat(zero) }
            }
            try {
                talker.run(inputs, setA.mapValues { it.value }, "prefill_32")
                checkCancelled()
                current = setA
            } finally {
                for (buffer in inputs.values) buffer.close()
            }
        }

        fun decode(embed: FloatArray, pos: Int, checkCancelled: () -> Unit): Step {
            checkCancelled()
            embIn.writeFloat(embed)
            posIn.writeInt(intArrayOf(pos))
            mask.fill(NEG)
            for (c in 0..pos) {
                mask[c] = 0f
            }
            maskIn.writeFloat(mask)
            val next = if (current === setA) setB else setA
            val inputs = if (current === setA) inputsFromA else inputsFromB
            val outputs = if (next === setA) outputsToA else outputsToB
            val t0 = System.nanoTime()
            talker.run(inputs, outputs, "decode")
            checkCancelled()
            runNs += System.nanoTime() - t0
            current = next
            val logits = logitsOut.readFloat() // [4096] = codec logits | hidden
            return Step(
                logits.copyOfRange(0, CODEC_VOCAB),
                logits.copyOfRange(CODEC_VOCAB, CODEC_VOCAB + HIDDEN))
        }

        override fun close() {
            setA.values.forEach(TensorBuffer::close)
            setB.values.forEach(TensorBuffer::close)
            embIn.close()
            posIn.close()
            maskIn.close()
            logitsOut.close()
        }
    }

    class Step(val logits: FloatArray, val hidden: FloatArray)

    // ------------------------------------------------------------------
    // MTP inner loop: one transformer step per enabled codec codebook.
    // Inputs (positional): embed, pos, mask, k_all, v_all.
    // New output: hidden [1024], k_all, v_all; its one active output head is
    // evaluated by NativeOps. The old logits_all graph remains supported when
    // mtp_heads_fp32.npy is absent.
    // ------------------------------------------------------------------
    private val mtpIn = mtp.createInputBuffers()   // embed, pos, mask, k, v
    private val mtpOutPing = mtp.createOutputBuffers() // logits, k, v
    private val mtpOutPong = mtp.createOutputBuffers()
    private val mtpZero = FloatArray(mtpKvFloats)
    private val mtpMask = FloatArray(mtpCache) { NEG }
    private val mtpCodes = IntArray(codecCodebooks - 1)
    private val mtpLogits = FloatArray(MTP_VOCAB)
    private val mtpPos = IntArray(1)
    private val mtpEmbed = FloatArray(HIDDEN)
    private val mtpRunInputs = mtpIn.toMutableList()
    private val mtpRunOutputs = mtpOutPing.toMutableList()
    private val fusedMtpInputs = fusedMtp?.createInputBuffers()
    private val fusedMtpOutputs = fusedMtp?.createOutputBuffers()

    private fun mtpFrame(
        hidden: FloatArray, cb0: Int, greedy: Boolean, temperature: Float,
        rnd: Random,
        timing: LongArray,
        checkCancelled: () -> Unit,
    ): IntArray {
        val native = nativeMtp
        if (native != null) {
            checkCancelled()
            val cb0Embedding = FloatArray(HIDDEN)
            System.arraycopy(codecEmb, cb0 * HIDDEN, cb0Embedding, 0, HIDDEN)
            val nativeCodes = IntArray(MTP_NATIVE_CODEBOOKS)
            val started = System.nanoTime()
            val rc = NativeOps.nativeMtpPredictFrame(
                native, hidden, cb0Embedding, nativeCodes)
            timing[0] += System.nanoTime() - started
            checkCancelled()
            check(rc == 0) { "native MTP predict failed: $rc" }
            val nt = LongArray(46)
            NativeOps.nativeMtpGetTiming(native, nt)
            for (i in 0 until 38) nativeTimingNs[i] += nt[i]
            lastNativeCpuMain = nt[33]
            lastNativeCpuWorker = nt[34]
            lastNativeCpuMovesMain = nt[35]
            lastNativeCpuMovesWorker = nt[36]
            lastNativeOverlaps = nt[37]
            System.arraycopy(nt, 38, lastNativeSched, 0, 8)
            System.arraycopy(nativeCodes, 0, mtpCodes, 0, mtpCodes.size)
            return mtpCodes
        }
        if (fusedMtp != null) {
            checkCancelled()
            val inputs = checkNotNull(fusedMtpInputs)
            val outputs = checkNotNull(fusedMtpOutputs)
            inputs[0].writeFloat(hidden)
            val cb0Embedding = FloatArray(HIDDEN)
            System.arraycopy(codecEmb, cb0 * HIDDEN, cb0Embedding, 0, HIDDEN)
            inputs[1].writeFloat(cb0Embedding)
            val started = System.nanoTime()
            fusedMtp.run(inputs, outputs)
            timing[0] += System.nanoTime() - started
            checkCancelled()
            val codes = outputs[0].readInt()
            check(codes.size == codecCodebooks - 1) {
                "fused MTP returned ${codes.size} codes for $codecCodebooks codebooks"
            }
            System.arraycopy(codes, 0, mtpCodes, 0, codes.size)
            return mtpCodes
        }
        if (codecCodebooks == 1) return mtpCodes
        mtpIn[3].writeFloat(mtpZero)
        mtpIn[4].writeFloat(mtpZero)
        // KV ping-pong: read from kIn, write into ping/pong alternately;
        // the freshly written pair becomes the next step's input. The
        // input-created pair (mtpIn[3/4]) only carries the initial zeros.
        var kIn = Pair(mtpIn[3], mtpIn[4])
        val ping = Pair(mtpOutPing[1], mtpOutPing[2])
        val pong = Pair(mtpOutPong[1], mtpOutPong[2])
        var usePing = true
        val stateOut = mtpOutPing[0]
        mtpCodes.fill(0)
        mtpMask.fill(NEG)
        for (t in 0 until codecCodebooks) {
            checkCancelled()
            val embed = when {
                t == 0 -> hidden
                t == 1 -> mtpEmbed.also {
                    System.arraycopy(codecEmb, cb0 * HIDDEN, it, 0, HIDDEN)
                }
                else -> mtpEmbed.also {
                    copyMtpRow(it, t - 2, mtpCodes[t - 2])
                }
            }
            mtpIn[0].writeFloat(embed)
            mtpPos[0] = t
            mtpIn[1].writeInt(mtpPos)
            mtpMask[t] = 0f
            mtpIn[2].writeFloat(mtpMask)
            val write = if (usePing) ping else pong
            mtpRunInputs[3] = kIn.first
            mtpRunInputs[4] = kIn.second
            mtpRunOutputs[0] = stateOut
            mtpRunOutputs[1] = write.first
            mtpRunOutputs[2] = write.second
            var t0 = System.nanoTime()
            mtp.run(mtpRunInputs, mtpRunOutputs)
            checkCancelled()
            timing[0] += System.nanoTime() - t0
            if (t >= 1) {
                t0 = System.nanoTime()
                val state = stateOut.readFloat()
                val head = t - 1
                if (hasExternalHeads) {
                    check(state.size == HIDDEN) {
                        "external MTP heads require the hidden-output MTP graph"
                    }
                    if (greedy) {
                        if (hasInt8Heads) {
                            NativeOps.mtpHeadLogitsInt8(
                                checkNotNull(mtpHeadsInt8), checkNotNull(mtpHeadScales),
                                head, state, mtpLogits)
                        } else {
                            NativeOps.mtpHeadLogits(
                                checkNotNull(mtpHeads), head, state, mtpLogits)
                        }
                    } else {
                        // Avoid copying 2,048 logits back through JNI and then
                        // rescanning them in Kotlin for every residual head.
                        mtpCodes[head] = if (hasInt8Heads) {
                            NativeOps.mtpHeadSampleInt8(
                                checkNotNull(mtpHeadsInt8),
                                checkNotNull(mtpHeadScales), head, state,
                                temperature, rnd.nextDouble())
                        } else {
                            NativeOps.mtpHeadSample(
                                checkNotNull(mtpHeads), head, state,
                                temperature, rnd.nextDouble())
                        }
                    }
                } else {
                    check(state.size == 15 * MTP_VOCAB) {
                        "hidden-output MTP graph requires mtp_heads_fp32.npy"
                    }
                    System.arraycopy(
                        state, head * MTP_VOCAB, mtpLogits, 0, MTP_VOCAB)
                }
                timing[1] += System.nanoTime() - t0
                if (!hasExternalHeads || greedy) {
                    t0 = System.nanoTime()
                    mtpCodes[head] = pick(mtpLogits, greedy, temperature, rnd)
                    timing[2] += System.nanoTime() - t0
                }
            }
            kIn = write
            usePing = !usePing
        }
        return mtpCodes
    }

    // ------------------------------------------------------------------
    // Codec decode: fixed-size graph windows with configurable left context.
    // ------------------------------------------------------------------
    private data class CodecPiece(val audio: FloatArray, val elapsedNs: Long)

    /** Single-file NPU codec queue. Generated code frames are immutable, so a
     * snapshot can safely cross to the worker while Talker/MTP keep running. */
    private inner class CodecPipeline(
        private val checkCancelled: () -> Unit,
        private val audioSink: ((FloatArray) -> Boolean)?,
    ) : AutoCloseable {
        private val executor = codecExecutor
        private val jobs = ArrayList<Future<CodecPiece>>()
        // Runs are serialized on the single worker, so one buffer set reused
        // across chunks is safe and avoids per-chunk native buffer churn.
        private val codecIn = codecInputs
        private val codecOut = codecOutputs
        private var nextFrame = 0
        private var deliveredJobs = 0
        private var closed = false

        fun submitAvailable(frames: List<IntArray>, final: Boolean) {
            while (nextFrame < frames.size) {
                val left = min(codecCtx, nextFrame)
                val capacity = codecChunk - left
                val newFrames = min(capacity, frames.size - nextFrame)
                if (!final && newFrames < capacity) return

                val start = nextFrame - left
                // Frame contents are immutable once added to `frames`; only
                // the reference snapshot must be captured for the worker.
                val window = Array(left + newFrames) { offset ->
                    frames[start + offset]
                }
                jobs.add(executor.submit<CodecPiece> {
                    checkCancelled()
                    val started = System.nanoTime()
                    val piece = CodecPiece(
                        decodeWindow(window.asList(), left, codecIn, codecOut),
                        System.nanoTime() - started,
                    )
                    checkCancelled()
                    piece
                })
                nextFrame += newFrames
            }
            drainReady(waitForAll = false)
        }

        fun finish(frames: List<IntArray>): Pair<FloatArray, Long> {
            submitAvailable(frames, final = true)
            try {
                return drainReady(waitForAll = true)
            } finally { close() }
        }

        private val deliveredAudio = ArrayList<FloatArray>()
        private var totalElapsedNs = 0L

        private fun drainReady(waitForAll: Boolean): Pair<FloatArray, Long> {
            while (deliveredJobs < jobs.size) {
                val job = jobs[deliveredJobs]
                if (!waitForAll && !job.isDone) break
                checkCancelled()
                val piece = job.get()
                if (audioSink != null && !audioSink.invoke(piece.audio)) {
                    throw CancellationException()
                }
                deliveredAudio.add(piece.audio)
                totalElapsedNs += piece.elapsedNs
                deliveredJobs++
            }
            return joinAudio(deliveredAudio) to totalElapsedNs
        }

        override fun close() {
            if (closed) return
            closed = true
            jobs.forEach { if (!it.isDone) it.cancel(true) }
            // LiteRT graph execution is not interruptible. Do not release the
            // shared codec buffers while a cancelled native invocation still
            // owns them; audible playback has already stopped independently.
            runCatching { executor.submit {}.get() }
                .onFailure { Log.d(TAG, "Codec worker fence was interrupted", it) }
        }
    }

    private fun decodeCodes(
        frames: List<IntArray>,
        checkCancelled: () -> Unit,
        audioSink: ((FloatArray) -> Boolean)?,
    ): FloatArray {
        if (frames.isEmpty()) return FloatArray(0)
        val pieces = ArrayList<FloatArray>()
        var i = 0
        while (i < frames.size) {
            checkCancelled()
            val ctx = min(codecCtx, i)
            // Window = left context + new frames must fit the fixed-T graph, so
            // advance by at most codecChunk - ctx new frames per chunk.
            val j = min(i + codecChunk - ctx, frames.size)
            val piece = decodeWindow(
                frames.subList(i - ctx, j), ctx, codecInputs, codecOutputs)
            if (audioSink != null && !audioSink.invoke(piece)) {
                throw CancellationException()
            }
            pieces.add(piece)
            i = j
        }
        return joinAudio(pieces)
    }

    private fun decodeWindow(
        window: List<IntArray>,
        leftContext: Int,
        codecIn: List<TensorBuffer>? = null,
        codecOut: List<TensorBuffer>? = null,
    ): FloatArray {
        check(window.size <= codecChunk)
        val input = codecIn ?: codec.createInputBuffers()
        val output = codecOut ?: codec.createOutputBuffers()
        try {
            val buf = IntArray(codecCodebooks * codecChunk)
            for (t in window.indices) {
                val frame = window[t]
                for (q in 0 until codecCodebooks) {
                    buf[q * codecChunk + t] = frame[q]
                }
            }
            input[0].writeInt(buf)
            codec.run(input, output)
            val wav = output[0].readFloat()
            return wav.copyOfRange(leftContext * UPSAMPLE, window.size * UPSAMPLE)
        } finally {
            if (codecIn == null) input.forEach(TensorBuffer::close)
            if (codecOut == null) output.forEach(TensorBuffer::close)
        }
    }

    private fun joinAudio(pieces: List<FloatArray>): FloatArray {
        var total = 0
        for (p in pieces) {
            total += p.size
        }
        val out = FloatArray(total)
        var off = 0
        for (p in pieces) {
            System.arraycopy(p, 0, out, off, p.size)
            off += p.size
        }
        return out
    }

    // ------------------------------------------------------------------
    // Host math helpers.
    // ------------------------------------------------------------------
    private fun codecRow(id: Int): FloatArray {
        val out = FloatArray(HIDDEN)
        System.arraycopy(codecEmb, id * HIDDEN, out, 0, HIDDEN)
        return out
    }

    private fun copyMtpRow(out: FloatArray, table: Int, id: Int) {
        val base = (table * MTP_VOCAB + id) * HIDDEN
        for (i in 0 until HIDDEN) out[i] = Npy.halfToFloat(mtpEmb.get(base + i))
    }

    private fun addMtpRow(acc: FloatArray, table: Int, id: Int) {
        val base = (table * MTP_VOCAB + id) * HIDDEN
        for (i in 0 until HIDDEN) {
            acc[i] += Npy.halfToFloat(mtpEmb.get(base + i))
        }
    }

    private fun add(a: FloatArray, b: FloatArray): FloatArray =
        FloatArray(HIDDEN) { a[it] + b[it] }

    /** text_embedding lookup + the 2048->1024 SiLU projection MLP. */
    private fun embedText(ids: IntArray): Array<FloatArray> {
        projectedTextEmb?.let { table ->
            return Array(ids.size) { n ->
                val id = ids[n]
                val base = id * HIDDEN
                require(id >= 0 && base + HIDDEN <= table.capacity()) {
                    "text token $id is outside projected embedding table"
                }
                FloatArray(HIDDEN) { i -> Npy.halfToFloat(table.get(base + i)) }
            }
        }
        val legacyTextEmb = checkNotNull(textEmb)
        val legacyProjection = checkNotNull(proj)
        val w1 = legacyProjection.getValue("w1")
        val b1 = legacyProjection.getValue("b1")
        val w2 = legacyProjection.getValue("w2")
        val b2 = legacyProjection.getValue("b2")
        return Array(ids.size) { n ->
            val x = FloatArray(2048)
            val base = ids[n] * 2048
            for (i in 0 until 2048) {
                x[i] = Npy.halfToFloat(legacyTextEmb.get(base + i))
            }
            val h = FloatArray(2048)
            for (r in 0 until 2048) {
                var acc = b1[r]
                val wBase = r * 2048
                for (c in 0 until 2048) {
                    acc += w1[wBase + c] * x[c]
                }
                h[r] = acc / (1f + exp(-acc)) // SiLU
            }
            val y = FloatArray(HIDDEN)
            for (r in 0 until HIDDEN) {
                var acc = b2[r]
                val wBase = r * 2048
                for (c in 0 until 2048) {
                    acc += w2[wBase + c] * h[c]
                }
                y[r] = acc
            }
            y
        }
    }

    /** Greedy argmax or allocation-free top-50 temperature sampling. */
    private fun pick(
        logits: FloatArray,
        greedy: Boolean,
        temperature: Float,
        rnd: Random,
    ): Int {
        if (greedy) {
            var best = 0
            for (i in logits.indices) {
                if (logits[i] > logits[best]) {
                    best = i
                }
            }
            return best
        }
        val k = min(50, logits.size)
        for (i in 0 until k) {
            topScores[i] = logits[i]
            topIds[i] = i
        }
        // Build a min-heap containing the current top-k scores.
        for (i in k / 2 - 1 downTo 0) {
            siftTopHeap(i, k)
        }
        for (i in k until logits.size) {
            if (logits[i] > topScores[0]) {
                topScores[0] = logits[i]
                topIds[0] = i
                siftTopHeap(0, k)
            }
        }
        var maxLogit = Double.NEGATIVE_INFINITY
        for (i in 0 until k) {
            maxLogit = maxOf(maxLogit, topScores[i] / temperature.toDouble())
        }
        var sum = 0.0
        for (i in 0 until k) {
            topWeights[i] = exp(topScores[i] / temperature.toDouble() - maxLogit)
            sum += topWeights[i]
        }
        var r = rnd.nextDouble() * sum
        for (i in 0 until k) {
            r -= topWeights[i]
            if (r <= 0) return topIds[i]
        }
        return topIds[k - 1]
    }

    private fun siftTopHeap(start: Int, size: Int) {
        var root = start
        while (true) {
            val left = root * 2 + 1
            if (left >= size) return
            var child = left
            val right = left + 1
            if (right < size && topScores[right] < topScores[left]) child = right
            if (topScores[root] <= topScores[child]) return
            val score = topScores[root]
            topScores[root] = topScores[child]
            topScores[child] = score
            val id = topIds[root]
            topIds[root] = topIds[child]
            topIds[child] = id
            root = child
        }
    }

    fun close() {
        codecExecutor.shutdown()
        while (!codecExecutor.awaitTermination(1, TimeUnit.SECONDS)) {
            Log.d(TAG, "Waiting for persistent codec worker")
        }
        talkerState.close()
        codecInputs.forEach(TensorBuffer::close)
        codecOutputs.forEach(TensorBuffer::close)
        mtpIn.forEach(TensorBuffer::close)
        mtpOutPing.forEach(TensorBuffer::close)
        mtpOutPong.forEach(TensorBuffer::close)
        fusedMtpInputs?.forEach(TensorBuffer::close)
        fusedMtpOutputs?.forEach(TensorBuffer::close)
        talker.close()
        mtp.close()
        fusedMtp?.close()
        nativeMtp?.let { NativeOps.nativeMtpDestroy(it) }
        codec.close()
        codecEnvironment?.close()
    }
}
