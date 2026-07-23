package com.krossreg.frostbooksplayer.debug

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Debug
import com.krossreg.emotion.EmotionClassifier
import com.krossreg.emotion.LiteraryNarrationSegmenter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class EmotionClassifierBenchmark(
    context: Context,
    private val classifier: EmotionClassifier,
) {
    private val appContext = context.applicationContext
    private val paragraphs = listOf(
        "“Don't open that door,” Mira whispered. A soft scrape sounded from the other side.",
        "The morning sun poured across the kitchen. “We actually did it!” Theo laughed, pulling everyone into a hug. Mara set the cups on the table and smiled.",
        "“And apologies in advance. We’ve no idea what it is. Or where we are.” Scorio rose to his feet, turning to face the huge amber slash full on. The chamber had gone silent; even the torches seemed to shrink from it.",
    )

    suspend fun run(): String = withContext(Dispatchers.Default) {
        classifyPass(-1) // warm-up, deliberately separate cache identities
        val rows = mutableListOf<Row>()
        repeat(5) { pass -> rows += classifyPass(pass) }
        val directory = File(appContext.getExternalFilesDir(null), "benchmarks/neutts/emotion").apply { mkdirs() }
        val file = File(directory, "emotion_${DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US).format(java.time.ZonedDateTime.now())}.csv")
        file.bufferedWriter().use { writer ->
            writer.appendLine("timestamp,pass,paragraph,target_count,batch_size,model_load_ms,tokenization_ms,inference_ms,cache_hits,context_weight,confidence_threshold,margin_threshold,mean_confidence,mean_margin,fallback_count,classifier_pss_kb,java_heap_kb,native_heap_kb,energy_start_nwh,energy_end_nwh,current_ua,temperature_start_c,temperature_end_c,temperature_delta_c,estimated_audio_ms,classification_rtf")
            rows.forEach { writer.appendLine(it.csv()) }
        }
        val averageInference = rows.map { it.inferenceMs }.average()
        val averageTokenization = rows.map { it.tokenizationMs }.average()
        val averageRtf = rows.map { it.classificationRtf }.average()
        String.format(
            Locale.US,
            "Classifier benchmark complete\nRows: %d\nAverage/token target: %.2f ms tokenization, %.2f ms inference\nEstimated classification RTF: %.4f\nCSV: %s",
            rows.size,
            averageTokenization,
            averageInference,
            averageRtf,
            file.absolutePath,
        )
    }

    private suspend fun classifyPass(pass: Int): List<Row> = paragraphs.mapIndexed { paragraphIndex, paragraph ->
        val chapterIdentity = (pass + 2) * 100 + paragraphIndex
        val targets = LiteraryNarrationSegmenter.targets(chapterIdentity, paragraph)
        val powerBefore = powerSnapshot()
        val predictions = classifier.classifyBatch(targets)
        val powerAfter = powerSnapshot()
        val runMetrics = classifier.lastMetrics.value
        val memory = (appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
            .getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))
            .firstOrNull() ?: Debug.MemoryInfo()
        val wordCount = targets.sumOf { target -> target.targetText.split(Regex("\\s+")).count(String::isNotBlank) }
        val estimatedAudioMs = wordCount / 2.5 * 1_000.0
        val tokenization = predictions.sumOf { it.tokenizationMs }
        val inference = predictions.sumOf { it.inferenceMs }
        Row(
            timestamp = Instant.now().toString(),
            pass = pass,
            paragraph = paragraphIndex,
            targetCount = targets.size,
            batchSize = runMetrics.batchSize,
            modelLoadMs = classifier.modelLoadMs.value,
            tokenizationMs = tokenization,
            inferenceMs = inference,
            meanConfidence = predictions.map { it.confidence }.average(),
            meanMargin = predictions.map { it.margin }.average(),
            fallbackCount = predictions.count { it.fallbackReason != null },
            cacheHits = runMetrics.cacheHits,
            pssKb = memory.totalPss,
            javaHeapKb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1024,
            nativeHeapKb = Debug.getNativeHeapAllocatedSize() / 1024,
            estimatedAudioMs = estimatedAudioMs,
            classificationRtf = (tokenization + inference) / estimatedAudioMs,
            powerBefore = powerBefore,
            powerAfter = powerAfter,
        )
    }

    private fun powerSnapshot(): PowerSnapshot {
        val battery = appContext.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val status = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        fun valid(value: Long) = value.takeUnless { it == Long.MIN_VALUE || it == Int.MIN_VALUE.toLong() }
        return PowerSnapshot(
            energyNwh = valid(battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)),
            currentUa = valid(battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)),
            temperatureC = status?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?.takeUnless { it == Int.MIN_VALUE }?.div(10.0),
        )
    }

    private data class PowerSnapshot(val energyNwh: Long?, val currentUa: Long?, val temperatureC: Double?)

    private data class Row(
        val timestamp: String,
        val pass: Int,
        val paragraph: Int,
        val targetCount: Int,
        val batchSize: Int,
        val modelLoadMs: Long,
        val tokenizationMs: Double,
        val inferenceMs: Double,
        val meanConfidence: Double,
        val meanMargin: Double,
        val fallbackCount: Int,
        val cacheHits: Int,
        val pssKb: Int,
        val javaHeapKb: Long,
        val nativeHeapKb: Long,
        val estimatedAudioMs: Double,
        val classificationRtf: Double,
        val powerBefore: PowerSnapshot,
        val powerAfter: PowerSnapshot,
    ) {
        fun csv() = String.format(
            Locale.US,
            "%s,%d,%d,%d,%d,%d,%.4f,%.4f,%d,0.20,0.55,0.15,%.6f,%.6f,%d,%d,%d,%d,%s,%s,%s,%s,%s,%s,%.2f,%.6f",
            timestamp,
            pass,
            paragraph,
            targetCount,
            batchSize,
            modelLoadMs,
            tokenizationMs,
            inferenceMs,
            cacheHits,
            meanConfidence,
            meanMargin,
            fallbackCount,
            pssKb,
            javaHeapKb,
            nativeHeapKb,
            powerBefore.energyNwh.orEmpty(),
            powerAfter.energyNwh.orEmpty(),
            powerAfter.currentUa.orEmpty(),
            powerBefore.temperatureC.orEmpty(),
            powerAfter.temperatureC.orEmpty(),
            temperatureDelta().orEmpty(),
            estimatedAudioMs,
            classificationRtf,
        )

        private fun temperatureDelta(): Double? = if (powerBefore.temperatureC != null && powerAfter.temperatureC != null) {
            powerAfter.temperatureC - powerBefore.temperatureC
        } else null

        private fun Any?.orEmpty(): String = this?.toString().orEmpty()
    }
}
