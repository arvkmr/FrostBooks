package com.krossreg.emotion

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.exp
import kotlin.system.measureNanoTime

class EmotionClassifier(
    context: Context,
    private val calibration: EmotionCalibration = EmotionCalibration(),
) {
    private val appContext = context.applicationContext
    private val environment = OrtEnvironment.getEnvironment()
    private val dispatcher = Dispatchers.Default.limitedParallelism(1, "emotion-classifier")
    private val cancelled = AtomicBoolean(false)
    private val activeRun = AtomicReference<OrtSession.RunOptions?>(null)
    private val predictionCache = LruCache<String, EmotionPrediction>(4_096)
    private val contextCache = LruCache<String, FloatArray>(4_096)
    private val stateMutable = MutableStateFlow<EmotionClassifierState>(EmotionClassifierState.Unloaded)
    private val metricsMutable = MutableStateFlow(EmotionClassifierRunMetrics())
    private val modelLoadMsMutable = MutableStateFlow(0L)

    @Volatile private var session: OrtSession? = null
    @Volatile private var tokenizer: RobertaTokenizer? = null

    val state: StateFlow<EmotionClassifierState> = stateMutable.asStateFlow()
    val lastMetrics: StateFlow<EmotionClassifierRunMetrics> = metricsMutable.asStateFlow()
    val modelLoadMs: StateFlow<Long> = modelLoadMsMutable.asStateFlow()

    suspend fun load(paths: EmotionAssetPaths = EmotionAssets.paths(appContext)) = withContext(dispatcher) {
        if (session != null && tokenizer != null) return@withContext
        val started = SystemClock.elapsedRealtime()
        stateMutable.value = EmotionClassifierState.Loading
        try {
            validate(paths)
            val loadedTokenizer = RobertaTokenizer.fromFiles(paths.vocabulary, paths.merges)
            val options = OrtSession.SessionOptions().apply {
                setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
                setMemoryPatternOptimization(true)
                setCPUArenaAllocator(true)
            }
            val loadedSession = try {
                environment.createSession(paths.model.absolutePath, options)
            } finally {
                options.close()
            }
            val requiredInputs = setOf(INPUT_IDS, ATTENTION_MASK)
            if (!loadedSession.inputNames.containsAll(requiredInputs)) {
                loadedSession.close()
                throw IllegalStateException("Expected ONNX inputs $requiredInputs, found ${loadedSession.inputNames}")
            }
            tokenizer = loadedTokenizer
            session = loadedSession
            cancelled.set(false)
            modelLoadMsMutable.value = SystemClock.elapsedRealtime() - started
            stateMutable.value = EmotionClassifierState.Ready
        } catch (failure: EmotionClassifierFailure) {
            stateMutable.value = EmotionClassifierState.Failed(failure)
            throw failure
        } catch (error: Throwable) {
            val failure = EmotionClassifierFailure.LoadFailed(error.message ?: "Could not load emotion classifier", error)
            stateMutable.value = EmotionClassifierState.Failed(failure)
            throw failure
        }
    }

    suspend fun classifyBatch(targets: List<EmotionTarget>): List<EmotionPrediction> {
        if (targets.isEmpty()) return emptyList()
        val loadedSession = session ?: return targets.map { neutralFallback(EmotionFallbackReason.NOT_LOADED) }
        val loadedTokenizer = tokenizer ?: return targets.map { neutralFallback(EmotionFallbackReason.NOT_LOADED) }
        return withContext(dispatcher) {
            val originalPriority = Process.getThreadPriority(Process.myTid())
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            cancelled.set(false)
            stateMutable.value = EmotionClassifierState.Classifying
            try {
                val results = MutableList<EmotionPrediction?>(targets.size) { null }
                val uncached = mutableListOf<Pair<Int, EmotionTarget>>()
                var cacheHits = 0
                targets.forEachIndexed { index, target ->
                    predictionCache[predictionKey(target)]?.let {
                        cacheHits++
                        results[index] = it.copy(tokenizationMs = 0.0, inferenceMs = 0.0)
                    } ?: run { uncached += index to target }
                }
                if (uncached.isNotEmpty()) classifyUncached(loadedSession, loadedTokenizer, uncached).forEach { (index, prediction) ->
                    results[index] = prediction
                    predictionCache[predictionKey(targets[index])] = prediction
                }
                results.map { it ?: neutralFallback(EmotionFallbackReason.INFERENCE_FAILED) }.also { predictions ->
                    metricsMutable.value = EmotionClassifierRunMetrics(
                        targetCount = targets.size,
                        batchSize = uncached.size.coerceAtMost(MAX_BATCH_SIZE),
                        cacheHits = cacheHits,
                        tokenizationMs = predictions.sumOf { it.tokenizationMs },
                        inferenceMs = predictions.sumOf { it.inferenceMs },
                        fallbackCount = predictions.count { it.fallbackReason != null },
                    )
                }
            } catch (cancel: CancellationException) {
                targets.map { neutralFallback(EmotionFallbackReason.CANCELLED) }.also { recordFallbackMetrics(it) }
            } catch (error: Throwable) {
                val reason = if (cancelled.get()) EmotionFallbackReason.CANCELLED else EmotionFallbackReason.INFERENCE_FAILED
                targets.map { neutralFallback(reason) }.also { recordFallbackMetrics(it) }
            } finally {
                stateMutable.value = if (session != null) EmotionClassifierState.Ready else EmotionClassifierState.Unloaded
                Process.setThreadPriority(originalPriority)
            }
        }
    }

    fun cancel() {
        cancelled.set(true)
        try {
            activeRun.get()?.setTerminate(true)
        } catch (_: Throwable) {
            // A run can finish and close between get() and setTerminate().
        }
    }

    suspend fun unload() = withContext(dispatcher) {
        cancel()
        session?.close()
        session = null
        tokenizer = null
        activeRun.set(null)
        predictionCache.clear()
        contextCache.clear()
        metricsMutable.value = EmotionClassifierRunMetrics()
        stateMutable.value = EmotionClassifierState.Unloaded
    }

    private suspend fun classifyUncached(
        session: OrtSession,
        tokenizer: RobertaTokenizer,
        indexedTargets: List<Pair<Int, EmotionTarget>>,
    ): Map<Int, EmotionPrediction> {
        currentCoroutineContext().ensureActive()
        check(!cancelled.get())
        val targetEncodings = mutableListOf<RobertaEncoding>()
        val contextEncodings = LinkedHashMap<String, RobertaEncoding>()
        var tokenizationNs = 0L
        tokenizationNs += measureNanoTime {
            indexedTargets.forEach { (_, target) ->
                targetEncodings += tokenizer.encode(target.targetText)
                if (target.contextBefore.isNotBlank() || target.contextAfter.isNotBlank()) {
                    val key = contextKey(target)
                    if (contextCache[key] == null && key !in contextEncodings) {
                        contextEncodings[key] = tokenizer.encodeContext(target.contextBefore, target.contextAfter)
                    }
                }
            }
        }

        val targetInference = inferAll(session, tokenizer, targetEncodings)
        val missingContextEntries = contextEncodings.entries.toList()
        var contextInferenceMs = 0.0
        if (missingContextEntries.isNotEmpty()) {
            val probabilities = inferAll(session, tokenizer, missingContextEntries.map { it.value })
            missingContextEntries.forEachIndexed { index, entry -> contextCache[entry.key] = probabilities.probabilities[index] }
            contextInferenceMs = probabilities.inferenceMs
        }

        val perTargetTokenizationMs = tokenizationNs / 1_000_000.0 / indexedTargets.size
        val perTargetInferenceMs = (targetInference.inferenceMs + contextInferenceMs) / indexedTargets.size
        return indexedTargets.mapIndexed { localIndex, (originalIndex, target) ->
            val targetProbabilities = targetInference.probabilities[localIndex]
            val contextProbabilities = if (target.contextBefore.isBlank() && target.contextAfter.isBlank()) null
            else contextCache[contextKey(target)]
            val blended = blend(targetProbabilities, contextProbabilities)
            originalIndex to calibrate(blended, perTargetTokenizationMs, perTargetInferenceMs)
        }.toMap()
    }

    private data class InferenceResult(val probabilities: List<FloatArray>, val inferenceMs: Double)

    private fun inferAll(
        session: OrtSession,
        tokenizer: RobertaTokenizer,
        encodings: List<RobertaEncoding>,
    ): InferenceResult {
        if (encodings.isEmpty()) return InferenceResult(emptyList(), 0.0)
        val output = mutableListOf<FloatArray>()
        var inferenceNs = 0L
        encodings.chunked(MAX_BATCH_SIZE).forEach { batch ->
            if (cancelled.get()) throw CancellationException("Emotion classification cancelled")
            val (ids, masks) = tokenizer.pad(batch)
            inferenceNs += measureNanoTime {
                OnnxTensor.createTensor(environment, ids).use { idsTensor ->
                    OnnxTensor.createTensor(environment, masks).use { maskTensor ->
                        OrtSession.RunOptions().use { runOptions ->
                            activeRun.set(runOptions)
                            try {
                                session.run(mapOf(INPUT_IDS to idsTensor, ATTENTION_MASK to maskTensor), runOptions).use { result ->
                                    @Suppress("UNCHECKED_CAST")
                                    val logits = result[0].value as Array<FloatArray>
                                    logits.forEach { output += softmax(it) }
                                }
                            } finally {
                                activeRun.compareAndSet(runOptions, null)
                            }
                        }
                    }
                }
            }
        }
        return InferenceResult(output, inferenceNs / 1_000_000.0)
    }

    private fun blend(target: FloatArray, context: FloatArray?): FloatArray {
        if (context == null || calibration.contextWeight <= 0f) return target.copyOf()
        return FloatArray(MODEL_LABELS.size) { index ->
            target[index] * (1f - calibration.contextWeight) + context[index] * calibration.contextWeight
        }
    }

    private fun calibrate(probabilities: FloatArray, tokenizationMs: Double, inferenceMs: Double): EmotionPrediction {
        val sorted = probabilities.indices.sortedByDescending { probabilities[it] }
        val winnerIndex = sorted[0]
        val confidence = probabilities[winnerIndex]
        val margin = confidence - probabilities[sorted[1]]
        val rawEmotion = MODEL_LABELS[winnerIndex]
        val fallback = when {
            rawEmotion == NarrationEmotion.NEUTRAL -> null
            confidence < calibration.confidenceThreshold -> EmotionFallbackReason.LOW_CONFIDENCE
            margin < calibration.marginThreshold -> EmotionFallbackReason.LOW_MARGIN
            else -> null
        }
        return EmotionPrediction(
            emotion = if (fallback == null) rawEmotion else NarrationEmotion.NEUTRAL,
            confidence = confidence,
            margin = margin,
            probabilities = MODEL_LABELS.indices.associate { MODEL_LABELS[it] to probabilities[it] },
            tokenizationMs = tokenizationMs,
            inferenceMs = inferenceMs,
            fallbackReason = fallback,
        )
    }

    private fun validate(paths: EmotionAssetPaths) {
        val assets = listOf(paths.model to EmotionAssets.MODEL, paths.vocabulary to EmotionAssets.VOCABULARY, paths.merges to EmotionAssets.MERGES)
        assets.forEach { (file, spec) ->
            if (!file.isFile) throw EmotionClassifierFailure.MissingAssets
            if (!valid(file, spec)) throw EmotionClassifierFailure.CorruptAsset(file.name)
        }
    }

    private fun predictionKey(target: EmotionTarget) =
        "${EmotionAssets.REVISION}|${target.paragraphId}|${target.id}|${target.targetText.hashCode()}"
    private fun contextKey(target: EmotionTarget) =
        "${EmotionAssets.REVISION}|${target.paragraphId}|${target.contextBefore.hashCode()}|${target.contextAfter.hashCode()}"

    private fun neutralFallback(reason: EmotionFallbackReason): EmotionPrediction = EmotionPrediction(
        emotion = NarrationEmotion.NEUTRAL,
        confidence = 1f,
        margin = 1f,
        probabilities = MODEL_LABELS.associateWith { if (it == NarrationEmotion.NEUTRAL) 1f else 0f },
        tokenizationMs = 0.0,
        inferenceMs = 0.0,
        fallbackReason = reason,
    )

    private fun recordFallbackMetrics(predictions: List<EmotionPrediction>) {
        metricsMutable.value = EmotionClassifierRunMetrics(
            targetCount = predictions.size,
            batchSize = predictions.size.coerceAtMost(MAX_BATCH_SIZE),
            fallbackCount = predictions.size,
        )
    }

    private fun softmax(logits: FloatArray): FloatArray {
        val max = logits.maxOrNull() ?: return FloatArray(logits.size)
        val exponentials = DoubleArray(logits.size) { exp((logits[it] - max).toDouble()) }
        val total = exponentials.sum().coerceAtLeast(java.lang.Double.MIN_NORMAL)
        return FloatArray(logits.size) { (exponentials[it] / total).toFloat() }
    }

    companion object {
        private const val INPUT_IDS = "input_ids"
        private const val ATTENTION_MASK = "attention_mask"
        const val MAX_BATCH_SIZE = 8

        @Volatile private var sharedInstance: EmotionClassifier? = null

        fun getInstance(context: Context): EmotionClassifier = sharedInstance ?: synchronized(this) {
            sharedInstance ?: EmotionClassifier(context.applicationContext).also { sharedInstance = it }
        }
    }
}

private class LruCache<K, V>(private val maximumSize: Int) {
    private val values = object : LinkedHashMap<K, V>(maximumSize, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maximumSize
    }
    @Synchronized operator fun get(key: K): V? = values[key]
    @Synchronized operator fun set(key: K, value: V) { values[key] = value }
    @Synchronized fun clear() = values.clear()
}
