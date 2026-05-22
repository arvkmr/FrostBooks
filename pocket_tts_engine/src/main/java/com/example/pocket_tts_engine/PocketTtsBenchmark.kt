package com.example.pocket_tts_engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Compares the runtime + energy cost of different ONNX Runtime execution
 * provider configurations on the same workload.
 *
 * What it measures per config:
 *   * synthesis wall time (latency + p50/p95)
 *   * real-time factor — synthesis_ms / audio_ms; <1.0 means faster than
 *     real-time, the most useful single number for streaming TTS
 *   * total energy used over the run (preferred: nWh delta from
 *     BATTERY_PROPERTY_ENERGY_COUNTER; fallback methods in PowerSampler)
 *   * battery temperature delta — proxy for thermal load on the SoC
 *
 * Methodology notes:
 *   * Each config runs a fixed number of iterations across a fixed text set
 *     so the energy delta is large enough to clear counter resolution
 *     (~1 mAh, updated ~1 Hz). 30+ seconds of synthesis per config is the
 *     sweet spot.
 *   * Warmup iterations are discarded — first-run JIT/HTP graph compilation,
 *     CPU cache priming, and ORT memory-pattern planner setup all skew the
 *     first few calls. ORT typically needs 2–3 calls to reach steady state.
 *   * A cooldown delay between configs lets the SoC return to similar
 *     thermal baseline. Without it, the second config inherits whatever
 *     temperature the first one ended at, which biases comparisons.
 *   * Synthesis runs through synthesizeAudioChunk() directly, NOT
 *     speakBlocking(), to skip AudioTrack writes — we don't want to
 *     measure speaker driver power or block on real-time playback.
 *
 * Output:
 *   * Logcat summary table (TAG = "PocketTtsBench")
 *   * CSV file at <externalFilesDir>/benchmarks/run_YYYYMMDD_HHMMSS.csv
 *     pull with `adb pull /sdcard/Android/data/<pkg>/files/benchmarks/`
 */
class PocketTtsBenchmark(private val context: Context) {

    private val tts     = PocketTtsManager.getInstance(context)
    private val sampler = PowerSampler(context)

    data class Config(
        val name: String,
        val providers: Array<String>
    )

    data class Iteration(
        val configName: String,
        val iter: Int,
        val charCount: Int,
        val firstChunkMs: Long,
        val synthesisMs: Long,
        val audioDurationMs: Long,
        val rtf: Double
    )

    data class ConfigSummary(
        val name: String,
        val n: Int,
        val p50FirstChunkMs: Long,
        val p50Ms: Long,
        val p95Ms: Long,
        val meanMs: Double,
        val meanRtf: Double,
        val totalEnergyUj: Long?,
        val energyPerCallUj: Long?,
        val avgCurrentMa: Double?,
        val tempDeltaC: Float?,
        val durationS: Double
    )

    suspend fun run(
        configs: List<Config>,
        texts: List<String> = DEFAULT_TEXTS,
        iterations: Int = 15,
        warmup: Int = 3,
        cooldownMs: Long = 5_000
    ): List<ConfigSummary> = withContext(Dispatchers.Default) {

        // Sanity warnings
        val initialSample = sampler.sample()
        if (initialSample.isCharging) {
            Log.w(TAG, "⚠ Device is charging — energy measurements will be unreliable. " +
                       "Unplug and re-run for accurate battery numbers.")
        }
        Log.i(TAG, "Energy counter supported: ${initialSample.energyCounterNwh != Long.MIN_VALUE}")
        Log.i(TAG, "Charge counter supported: ${initialSample.chargeCounterUah != Long.MIN_VALUE}")

        val allIterations = mutableListOf<Iteration>()
        val summaries = mutableListOf<ConfigSummary>()

        for (config in configs) {
            Log.i(TAG, "")
            Log.i(TAG, "─── Benchmarking: ${config.name} ───")
            Log.i(TAG, "EPs: ${config.providers.joinToString(", ").ifEmpty { "<default CPU>" }}")

            // Restart engine with the target EP set. This destroys all
            // sessions and recreates them with new SessionOptions.
            tts.restart(providersOverride = config.providers)

            // Warmup — discarded
            Log.i(TAG, "Warmup ($warmup iterations × ${texts.size} texts)…")
            repeat(warmup) {
                for (text in texts) {
                    tts.synthesizeAudioChunk(text, 0.7f, 1)
                }
            }

            // Cooldown — let the SoC settle thermally
            Log.i(TAG, "Cooldown ${cooldownMs}ms…")
            delay(cooldownMs)

            // Measure
            val configIters = mutableListOf<Iteration>()
            val startSample = sampler.sample()

            for (iter in 0 until iterations) {
                for (text in texts) {
                    val tStartNs = System.nanoTime()
                    var tFirstChunkNs = -1L
                    var totalAudioMs = 0L

                    val sink = object : PocketTtsStreamSink {
                        override fun onChunk(pcm: ByteArray): Boolean {
                            if (tFirstChunkNs == -1L) {
                                tFirstChunkNs = System.nanoTime()
                            }
                            val numFrames = pcm.size / 2
                            totalAudioMs += numFrames * 1000L / SAMPLE_RATE
                            return true
                        }
                    }

                    tts.synthesizeStreaming(text, 0.7f, 1, sink)
                    val tEndNs = System.nanoTime()

                    val synthesisMs    = (tEndNs - tStartNs) / 1_000_000
                    val firstChunkMs   = if (tFirstChunkNs != -1L) (tFirstChunkNs - tStartNs) / 1_000_000 else -1L
                    val rtf            = if (totalAudioMs > 0) synthesisMs.toDouble() / totalAudioMs else Double.NaN

                    configIters += Iteration(
                        configName      = config.name,
                        iter            = iter,
                        charCount       = text.length,
                        firstChunkMs    = firstChunkMs,
                        synthesisMs     = synthesisMs,
                        audioDurationMs = totalAudioMs,
                        rtf             = rtf
                    )
                }
            }

            val endSample = sampler.sample()
            allIterations += configIters

            // Summarize this config
            val sortedMs       = configIters.map { it.synthesisMs }.sorted()
            val sortedFirstMs  = configIters.map { it.firstChunkMs }.filter { it != -1L }.sorted()
            val durationS      = (endSample.wallTimeNs - startSample.wallTimeNs) / 1_000_000_000.0
            val totalEnergyUj  = PowerSampler.energyUsedUj(startSample, endSample)
            val avgCurrentUa   = if (endSample.currentAvgUa != Long.MIN_VALUE)
                                     -endSample.currentAvgUa.toDouble() else null
            val tempDelta      = if (startSample.temperatureC != null && endSample.temperatureC != null)
                                     endSample.temperatureC - startSample.temperatureC else null

            val summary = ConfigSummary(
                name             = config.name,
                n                = configIters.size,
                p50FirstChunkMs  = if (sortedFirstMs.isNotEmpty()) sortedFirstMs[sortedFirstMs.size / 2] else -1L,
                p50Ms            = sortedMs[sortedMs.size / 2],
                p95Ms            = sortedMs[((sortedMs.size - 1) * 0.95).toInt()],
                meanMs           = sortedMs.average(),
                meanRtf          = configIters.map { it.rtf }.filter { !it.isNaN() }.average(),
                totalEnergyUj    = totalEnergyUj,
                energyPerCallUj  = totalEnergyUj?.let { it / configIters.size },
                avgCurrentMa     = avgCurrentUa?.let { it / 1000.0 },
                tempDeltaC       = tempDelta,
                durationS        = durationS
            )
            summaries += summary
            logConfigResult(summary)
        }

        // Final report + CSV
        logSummaryTable(summaries)
        writeCsv(allIterations, summaries)
        summaries
    }

    private fun logConfigResult(s: ConfigSummary) {
        Log.i(TAG, "  ✓ ${s.name}: " +
                  "p50FB=${s.p50FirstChunkMs}ms p50=${s.p50Ms}ms RTF=${"%.3f".format(s.meanRtf)} " +
                  "energy/call=${s.energyPerCallUj?.let { "${it/1000} mJ" } ?: "n/a"} " +
                  "ΔT=${s.tempDeltaC?.let { "%+.1f°C".format(it) } ?: "n/a"}")
    }

    private fun logSummaryTable(summaries: List<ConfigSummary>) {
        Log.i(TAG, "")
        Log.i(TAG, "═══════════════════════════════════════════════════════════════════")
        Log.i(TAG, "PocketTTS benchmark summary")
        Log.i(TAG, "═══════════════════════════════════════════════════════════════════")
        Log.i(TAG, "%-20s %5s %7s %7s %7s %8s %12s %8s".format(
            "config", "n", "p50FB", "p50ms", "p95ms", "RTF", "mJ/call", "ΔT°C"))
        Log.i(TAG, "───────────────────────────────────────────────────────────────────")
        for (s in summaries) {
            Log.i(TAG, "%-20s %5d %7d %7d %7d %8.3f %12s %8s".format(
                s.name, s.n, s.p50FirstChunkMs, s.p50Ms, s.p95Ms, s.meanRtf,
                s.energyPerCallUj?.let { (it / 1000).toString() } ?: "n/a",
                s.tempDeltaC?.let { "%+.1f".format(it) } ?: "n/a"))
        }
        Log.i(TAG, "═══════════════════════════════════════════════════════════════════")

        // Speedup vs. first config (typically the CPU baseline)
        if (summaries.size >= 2) {
            val baseline = summaries.first()
            for (s in summaries.drop(1)) {
                val speedup = baseline.meanMs / s.meanMs
                val energyRatio = if (baseline.energyPerCallUj != null && s.energyPerCallUj != null)
                                      baseline.energyPerCallUj.toDouble() / s.energyPerCallUj
                                  else null
                val msg = "${s.name} vs ${baseline.name}: " +
                          "%.2fx speed".format(speedup) +
                          (energyRatio?.let { ", %.2fx energy efficiency".format(it) } ?: "")
                Log.i(TAG, msg)
            }
        }
    }

    private fun writeCsv(iters: List<Iteration>, summaries: List<ConfigSummary>) {
        val outDir = (context.getExternalFilesDir(null) ?: context.filesDir)
            .let { File(it, "benchmarks") }
        outDir.mkdirs()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

        val rawFile = File(outDir, "run_${ts}_raw.csv")
        PrintWriter(rawFile).use { w ->
            w.println("config,iter,char_count,first_chunk_ms,synthesis_ms,audio_ms,rtf")
            for (i in iters) {
                w.println("${i.configName},${i.iter},${i.charCount},${i.firstChunkMs}," +
                          "${i.synthesisMs},${i.audioDurationMs},${"%.4f".format(i.rtf)}")
            }
        }

        val sumFile = File(outDir, "run_${ts}_summary.csv")
        PrintWriter(sumFile).use { w ->
            w.println("config,n,p50_fb_ms,p50_ms,p95_ms,mean_ms,mean_rtf,total_energy_uj," +
                      "energy_per_call_uj,avg_current_ma,temp_delta_c,duration_s")
            for (s in summaries) {
                w.println("${s.name},${s.n},${s.p50FirstChunkMs},${s.p50Ms},${s.p95Ms},${"%.2f".format(s.meanMs)}," +
                          "${"%.4f".format(s.meanRtf)},${s.totalEnergyUj ?: ""}," +
                          "${s.energyPerCallUj ?: ""},${s.avgCurrentMa?.let { "%.2f".format(it) } ?: ""}," +
                          "${s.tempDeltaC?.let { "%.2f".format(it) } ?: ""},${"%.2f".format(s.durationS)}")
            }
        }

        Log.i(TAG, "")
        Log.i(TAG, "CSV: ${rawFile.absolutePath}")
        Log.i(TAG, "CSV: ${sumFile.absolutePath}")
        Log.i(TAG, "Pull with: adb pull ${outDir.absolutePath}")
    }

    companion object {
        private const val TAG = "PocketTtsBench"
        private const val SAMPLE_RATE = 24_000L

        // A range of lengths exercises different parts of the pipeline:
        //   short  → encoder + conditioner dominate, latency-bound
        //   medium → balanced
        //   long   → autoregressive LM dominates, throughput-bound
        val DEFAULT_TEXTS = listOf(
            "Hello world.",
            "The quick brown fox jumps over the lazy dog and lands softly in the grass.",
            "On a quiet evening in late autumn, after the leaves had begun to fall and " +
            "the air had taken on the particular crispness that signals the arrival of " +
            "winter, she sat by the window and watched the first snowflakes drift down " +
            "to the empty street below."
        )

        /**
         * Standard three-way comparison. Runs CPU-only first as the baseline,
         * then the hardware-accelerated paths. The ordering matters for the
         * speedup-vs-baseline column in the summary.
         */
        fun standardConfigs() = listOf(
            Config("xnnpack",      arrayOf("xnnpack")),
            Config("cpu",          arrayOf("cpu"))
        )
    }
}
