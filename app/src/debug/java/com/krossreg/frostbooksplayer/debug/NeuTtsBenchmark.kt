package com.krossreg.frostbooksplayer.debug

import android.content.Context
import android.os.Debug
import com.example.pocket_tts_engine.PowerSampler
import com.neuphonic.neutts.NeuTtsEmotion
import com.neuphonic.neutts.NeuTtsManager
import com.neuphonic.neutts.NeuTtsReferenceProfile
import com.neuphonic.neutts.NeuTtsRequest
import com.neuphonic.neutts.NeuTtsSpeaker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class NeuTtsBenchmarkReport(val file: File, val summary: String)

internal class NeuTtsBenchmark(
    context: Context,
    private val manager: NeuTtsManager,
) {
    private val appContext = context.applicationContext
    private val power = PowerSampler(appContext)

    suspend fun run(onProgress: (String) -> Unit): NeuTtsBenchmarkReport = withContext(Dispatchers.Default) {
        val rows = mutableListOf<Row>()
        val summaries = mutableListOf<Summary>()
        val totalMeasured = PROFILES.size * PASSES * TEXTS.size
        var measured = 0

        for (profile in PROFILES) {
            onProgress("Warming up ${profile.label}…")
            for (text in TEXTS) synthesize(text, profile)
            delay(5_000)

            val start = power.sample()
            var peakPssKb = Debug.getPss()
            for (pass in 0 until PASSES) {
                for ((textIndex, text) in TEXTS.withIndex()) {
                    val javaBefore = javaHeapBytes()
                    val nativeBefore = Debug.getNativeHeapAllocatedSize()
                    val result = synthesize(text, profile)
                    val pssKb = Debug.getPss()
                    peakPssKb = maxOf(peakPssKb, pssKb)
                    rows += Row(
                        threads = profile.threads,
                        codecFrames = profile.codecFrames,
                        referenceProfile = profile.referenceProfile.name.lowercase(),
                        pass = pass,
                        textIndex = textIndex,
                        charCount = text.length,
                        tokenCount = result.acousticTokenCount,
                        loadMs = result.modelLoadMs,
                        firstAudioMs = result.firstAudioMs,
                        synthesisMs = result.synthesisMs,
                        computeMs = result.computeMs,
                        prefillMs = result.prefillMs,
                        generationMs = result.generationMs,
                        codecMs = result.codecMs,
                        postprocessMs = result.postprocessMs,
                        sinkWaitMs = result.sinkWaitMs,
                        audioMs = result.audioDurationMs,
                        firstChunkAudioMs = result.firstChunkAudioMs,
                        steadyStateComputeMs = result.steadyStateComputeMs,
                        steadyStateAudioMs = result.steadyStateAudioMs,
                        tokensPerSecond = result.tokensPerSecond,
                        generationTokensPerSecond = result.generationTokensPerSecond,
                        rtf = result.realTimeFactor,
                        computeRtf = result.computeRealTimeFactor,
                        generationRtf = result.generationRealTimeFactor,
                        steadyStateRtf = result.steadyStateRealTimeFactor,
                        pssKb = pssKb,
                        nativeHeapBefore = nativeBefore,
                        nativeHeapAfter = Debug.getNativeHeapAllocatedSize(),
                        javaHeapBefore = javaBefore,
                        javaHeapAfter = javaHeapBytes(),
                    )
                    measured++
                    onProgress("Benchmarking: $measured / $totalMeasured measured runs")
                }
            }
            val end = power.sample()
            val profileRows = rows.filter {
                it.threads == profile.threads &&
                    it.codecFrames == profile.codecFrames &&
                    it.referenceProfile == profile.referenceProfile.name.lowercase()
            }
            val startTemperature = start.temperatureC
            val endTemperature = end.temperatureC
            summaries += Summary(
                threads = profile.threads,
                codecFrames = profile.codecFrames,
                referenceProfile = profile.referenceProfile.name.lowercase(),
                meanRtf = profileRows.map { it.rtf }.average(),
                meanComputeRtf = profileRows.map { it.computeRtf }.average(),
                meanGenerationRtf = profileRows.map { it.generationRtf }.average(),
                meanSteadyStateRtf = profileRows.map { it.steadyStateRtf }
                    .filter(Double::isFinite)
                    .average(),
                p50FirstAudioMs = profileRows.map { it.firstAudioMs }.sorted()[profileRows.size / 2],
                meanTokensPerSecond = profileRows.map { it.generationTokensPerSecond }.average(),
                peakPssKb = peakPssKb,
                energyUj = PowerSampler.energyUsedUj(start, end),
                averageCurrentMa = end.currentAvgUa.takeIf { it != Long.MIN_VALUE }?.let { -it / 1000.0 },
                temperatureDeltaC = if (startTemperature != null && endTemperature != null) {
                    endTemperature - startTemperature
                } else null,
            )
        }

        val output = writeCsv(rows, summaries)
        val summary = summaries.joinToString("\n") {
            String.format(
                Locale.US,
                "%dt/%df/%s: wall/end/steady/gen RTF %.3f/%.3f/%.3f/%.3f, " +
                    "p50 startup %d ms, %.2f generation tokens/s, peak PSS %.1f MB",
                it.threads,
                it.codecFrames,
                it.referenceProfile,
                it.meanRtf,
                it.meanComputeRtf,
                it.meanSteadyStateRtf,
                it.meanGenerationRtf,
                it.p50FirstAudioMs,
                it.meanTokensPerSecond,
                it.peakPssKb / 1024.0,
            )
        }
        NeuTtsBenchmarkReport(output, summary)
    }

    private suspend fun synthesize(text: String, profile: Profile) = manager.synthesize(
        NeuTtsRequest(
            text = text,
            speaker = NeuTtsSpeaker.EMILY,
            emotion = NeuTtsEmotion.NEUTRAL,
            temperature = 1f,
            topK = 50,
            seed = 42L,
            threads = profile.threads,
            codecFramesPerChunk = profile.codecFrames,
            referenceProfile = profile.referenceProfile,
        ),
    ) { true }

    private fun writeCsv(rows: List<Row>, summaries: List<Summary>): File {
        val directory = File(appContext.getExternalFilesDir(null), "benchmarks/neutts")
        check(directory.exists() || directory.mkdirs()) { "Could not create benchmark directory" }
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val output = File(directory, "run_$timestamp.csv")
        PrintWriter(output).use { writer ->
            writer.println(
                "kind,threads,codec_frames,reference_profile,pass,text_index,char_count,tokens," +
                    "load_ms,first_audio_ms," +
                    "synthesis_ms,audio_ms,tokens_per_second,rtf,pss_kb,native_before_bytes," +
                    "native_after_bytes,java_before_bytes,java_after_bytes,mean_rtf," +
                    "p50_first_audio_ms,mean_tokens_per_second,peak_pss_kb,energy_uj," +
                    "average_current_ma,temperature_delta_c,compute_ms,prefill_ms,generation_ms," +
                    "codec_ms,postprocess_ms,sink_wait_ms,compute_rtf,mean_compute_rtf," +
                    "first_chunk_audio_ms,steady_state_compute_ms,steady_state_audio_ms," +
                    "generation_tokens_per_second,generation_rtf,steady_state_rtf," +
                    "mean_generation_rtf,mean_steady_state_rtf",
            )
            rows.forEach { row ->
                writer.println(
                    listOf(
                        "iteration", row.threads, row.codecFrames, row.referenceProfile,
                        row.pass, row.textIndex, row.charCount,
                        row.tokenCount, row.loadMs, row.firstAudioMs, row.synthesisMs,
                        row.audioMs, format(row.tokensPerSecond), format(row.rtf), row.pssKb,
                        row.nativeHeapBefore, row.nativeHeapAfter, row.javaHeapBefore,
                        row.javaHeapAfter, "", "", "", "", "", "", "",
                        row.computeMs, row.prefillMs, row.generationMs, row.codecMs,
                        row.postprocessMs, row.sinkWaitMs, format(row.computeRtf), "",
                        row.firstChunkAudioMs, row.steadyStateComputeMs, row.steadyStateAudioMs,
                        format(row.generationTokensPerSecond), format(row.generationRtf),
                        format(row.steadyStateRtf), "", "",
                    ).joinToString(","),
                )
            }
            summaries.forEach { summary ->
                val columns = MutableList(CSV_COLUMN_COUNT) { "" }
                columns[0] = "summary"
                columns[1] = summary.threads.toString()
                columns[2] = summary.codecFrames.toString()
                columns[3] = summary.referenceProfile
                columns[19] = format(summary.meanRtf)
                columns[20] = summary.p50FirstAudioMs.toString()
                columns[21] = format(summary.meanTokensPerSecond)
                columns[22] = summary.peakPssKb.toString()
                columns[23] = summary.energyUj?.toString().orEmpty()
                columns[24] = summary.averageCurrentMa?.let(::format).orEmpty()
                columns[25] = summary.temperatureDeltaC?.let { format(it.toDouble()) }.orEmpty()
                columns[33] = format(summary.meanComputeRtf)
                columns[40] = format(summary.meanGenerationRtf)
                columns[41] = format(summary.meanSteadyStateRtf)
                writer.println(columns.joinToString(","))
            }
        }
        return output
    }

    private fun javaHeapBytes(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
    private fun format(value: Double): String = String.format(Locale.US, "%.6f", value)

    private data class Row(
        val threads: Int,
        val codecFrames: Int,
        val referenceProfile: String,
        val pass: Int,
        val textIndex: Int,
        val charCount: Int,
        val tokenCount: Int,
        val loadMs: Long,
        val firstAudioMs: Long,
        val synthesisMs: Long,
        val computeMs: Long,
        val prefillMs: Long,
        val generationMs: Long,
        val codecMs: Long,
        val postprocessMs: Long,
        val sinkWaitMs: Long,
        val audioMs: Long,
        val firstChunkAudioMs: Long,
        val steadyStateComputeMs: Long,
        val steadyStateAudioMs: Long,
        val tokensPerSecond: Double,
        val generationTokensPerSecond: Double,
        val rtf: Double,
        val computeRtf: Double,
        val generationRtf: Double,
        val steadyStateRtf: Double,
        val pssKb: Long,
        val nativeHeapBefore: Long,
        val nativeHeapAfter: Long,
        val javaHeapBefore: Long,
        val javaHeapAfter: Long,
    )

    private data class Summary(
        val threads: Int,
        val codecFrames: Int,
        val referenceProfile: String,
        val meanRtf: Double,
        val meanComputeRtf: Double,
        val meanGenerationRtf: Double,
        val meanSteadyStateRtf: Double,
        val p50FirstAudioMs: Long,
        val meanTokensPerSecond: Double,
        val peakPssKb: Long,
        val energyUj: Long?,
        val averageCurrentMa: Double?,
        val temperatureDeltaC: Float?,
    )

    companion object {
        private val PROFILES = listOf(
            Profile(4, 25, NeuTtsReferenceProfile.FULL),
            Profile(4, 25, NeuTtsReferenceProfile.SHORT),
            Profile(4, 50, NeuTtsReferenceProfile.SHORT),
            Profile(5, 25, NeuTtsReferenceProfile.SHORT),
            Profile(5, 50, NeuTtsReferenceProfile.SHORT),
            Profile(6, 25, NeuTtsReferenceProfile.SHORT),
            Profile(6, 50, NeuTtsReferenceProfile.SHORT),
        )
        private const val PASSES = 5
        private const val CSV_COLUMN_COUNT = 42
        private val TEXTS = listOf(
            "The rain stopped, and the city slowly woke beneath a silver sky.",
            "She closed the book and listened. Somewhere beyond the old windows, a train crossed the valley, its whistle fading into the early morning air.",
            "By the time they reached the ridge, the storm had moved east and left the whole landscape shining. Rivers traced bright lines through the fields below, while distant roofs caught the last orange light of evening. For a few quiet minutes, nobody spoke; the long journey finally felt worthwhile.",
        )
    }

    private data class Profile(
        val threads: Int,
        val codecFrames: Int,
        val referenceProfile: NeuTtsReferenceProfile,
    ) {
        val label: String
            get() = "$threads threads / $codecFrames frames / ${referenceProfile.name.lowercase()} ref"
    }
}
