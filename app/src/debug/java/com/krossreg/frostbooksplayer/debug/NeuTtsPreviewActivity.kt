package com.krossreg.frostbooksplayer.debug

import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import com.krossreg.frostbooksplayer.R
import com.neuphonic.neutts.NeuTtsAssetPaths
import com.neuphonic.neutts.NeuTtsAssetRepository
import com.neuphonic.neutts.NeuTtsAssetState
import com.neuphonic.neutts.NeuTtsAssets
import com.neuphonic.neutts.NeuTtsEmotion
import com.neuphonic.neutts.NeuTtsFailure
import com.neuphonic.neutts.NeuTtsManager
import com.neuphonic.neutts.NeuTtsReferenceProfile
import com.neuphonic.neutts.NeuTtsRequest
import com.neuphonic.neutts.NeuTtsSpeaker
import com.neuphonic.neutts.NeuTtsState
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class NeuTtsPreviewActivity : AppCompatActivity() {
    private lateinit var assets: NeuTtsAssetRepository
    private lateinit var manager: NeuTtsManager
    private val player = PreviewPcmPlayer()
    private var readyPaths: NeuTtsAssetPaths? = null

    private lateinit var assetStatus: TextView
    private lateinit var engineStatus: TextView
    private lateinit var metrics: TextView
    private lateinit var benchmarkStatus: TextView
    private lateinit var progress: LinearProgressIndicator
    private lateinit var acknowledgement: CheckBox
    private lateinit var speaker: Spinner
    private lateinit var emotion: Spinner
    private lateinit var referenceProfile: Spinner
    private lateinit var threads: Spinner
    private lateinit var codecFrames: Spinner
    private lateinit var input: EditText
    private lateinit var seed: EditText
    private lateinit var temperature: Slider
    private lateinit var topK: Slider

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_neutts_preview)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        assets = NeuTtsAssetRepository(applicationContext)
        manager = NeuTtsManager.getInstance(applicationContext)
        bindViews()
        configureInputs()
        configureActions()
        observeState()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
        manager.cancel()
        player.stop()
        super.onDestroy()
    }

    private fun bindViews() {
        assetStatus = findViewById(R.id.neutts_asset_status)
        engineStatus = findViewById(R.id.neutts_engine_status)
        metrics = findViewById(R.id.neutts_metrics)
        benchmarkStatus = findViewById(R.id.neutts_benchmark_status)
        progress = findViewById(R.id.neutts_download_progress)
        acknowledgement = findViewById(R.id.neutts_acknowledge)
        speaker = findViewById(R.id.neutts_speaker)
        emotion = findViewById(R.id.neutts_emotion)
        referenceProfile = findViewById(R.id.neutts_reference_profile)
        threads = findViewById(R.id.neutts_threads)
        codecFrames = findViewById(R.id.neutts_codec_frames)
        input = findViewById(R.id.neutts_text)
        seed = findViewById(R.id.neutts_seed)
        temperature = findViewById(R.id.neutts_temperature)
        topK = findViewById(R.id.neutts_top_k)
    }

    private fun configureInputs() {
        spinner(
            speaker,
            NeuTtsSpeaker.entries.map { it.displayName },
            NeuTtsSpeaker.EMILY.ordinal,
        )
        spinner(
            emotion,
            NeuTtsEmotion.entries.map { it.name.lowercase().replaceFirstChar(Char::uppercase) },
            NeuTtsEmotion.NEUTRAL.ordinal,
        )
        spinner(
            referenceProfile,
            NeuTtsReferenceProfile.entries.map { it.displayName },
            NeuTtsReferenceProfile.SHORT.ordinal,
        )
        spinner(threads, listOf("1", "2", "3", "4", "5", "6"), 3)
        spinner(codecFrames, listOf("25", "50"), 0)

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        acknowledgement.isChecked = prefs.getBoolean(KEY_ACKNOWLEDGED, false)
        temperature.addOnChangeListener { _, value, _ ->
            findViewById<TextView>(R.id.neutts_temperature_label).text =
                String.format(Locale.US, "Temperature: %.1f", value)
        }
        topK.addOnChangeListener { _, value, _ ->
            findViewById<TextView>(R.id.neutts_top_k_label).text = "Top-K: ${value.toInt()}"
        }
    }

    private fun configureActions() {
        findViewById<Button>(R.id.neutts_emotion_classifier).setOnClickListener {
            startActivity(Intent(this, EmotionClassifierPreviewActivity::class.java))
        }
        findViewById<Button>(R.id.neutts_model_link).setOnClickListener {
            open("https://huggingface.co/neuphonic/neutts-2e-q4-gguf")
        }
        findViewById<Button>(R.id.neutts_codec_link).setOnClickListener {
            open("https://huggingface.co/neuphonic/neucodec-onnx-decoder-int8")
        }
        findViewById<Button>(R.id.neutts_license_link).setOnClickListener {
            open("https://huggingface.co/neuphonic/neutts-2e-q4-gguf/blob/main/LICENSE")
        }
        findViewById<Button>(R.id.neutts_download).setOnClickListener {
            if (!acknowledgement.isChecked) {
                toast("Acknowledge the download and license notice first")
                return@setOnClickListener
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit {
                putBoolean(KEY_ACKNOWLEDGED, true)
            }
            lifecycleScope.launch {
                runCatching { assets.enqueueDownload() }
                    .onFailure { showFailure(it) }
            }
        }
        findViewById<Button>(R.id.neutts_cancel_download).setOnClickListener {
            assets.cancelDownload()
        }
        findViewById<Button>(R.id.neutts_verify).setOnClickListener {
            lifecycleScope.launch {
                assetStatus.text = "Assets: verifying SHA-256 checksums…"
                renderAssets(assets.verify())
            }
        }
        findViewById<Button>(R.id.neutts_delete).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Delete NeuTTS assets?")
                .setMessage("This unloads NeuTTS and removes its 613 MB model download. Partial downloads are also removed.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Delete") { _, _ ->
                    lifecycleScope.launch {
                        player.stop()
                        manager.unload()
                        assets.delete()
                        renderAssets(NeuTtsAssetState.Missing(0L, NeuTtsAssets.TOTAL_BYTES))
                    }
                }
                .show()
        }
        findViewById<Button>(R.id.neutts_load).setOnClickListener {
            lifecycleScope.launch { loadEngine() }
        }
        findViewById<Button>(R.id.neutts_unload).setOnClickListener {
            lifecycleScope.launch {
                player.stop()
                manager.unload()
            }
        }
        findViewById<Button>(R.id.neutts_synthesize).setOnClickListener {
            lifecycleScope.launch { synthesize() }
        }
        findViewById<Button>(R.id.neutts_stop).setOnClickListener {
            player.stop()
            manager.cancel()
        }
        findViewById<Button>(R.id.neutts_benchmark).setOnClickListener {
            lifecycleScope.launch { runBenchmark() }
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { assets.observeState().collect(::renderAssets) }
                launch {
                    manager.state.collect { state ->
                        engineStatus.text = when (state) {
                            NeuTtsState.Unloaded -> "Engine: unloaded"
                            NeuTtsState.Loading -> "Engine: loading model + codec…"
                            is NeuTtsState.Ready -> "Engine: ready (loaded in ${state.modelLoadMs} ms)"
                            is NeuTtsState.Synthesizing -> buildString {
                                append("Engine: ").append(state.stage.displayName)
                                if (state.generatedTokens > 0) {
                                    append(" (").append(state.generatedTokens).append(" tokens)")
                                }
                                append("… ").append(state.elapsedMs / 1_000L).append('s')
                            }
                            NeuTtsState.Cancelling -> "Engine: cancelling…"
                            is NeuTtsState.Failed -> "Engine error: ${state.failure.message}"
                        }
                    }
                }
            }
        }
    }

    private suspend fun loadEngine(): Boolean {
        val paths = readyPaths ?: when (val verified = assets.verify()) {
            is NeuTtsAssetState.Ready -> verified.paths.also { readyPaths = it }
            else -> {
                renderAssets(verified)
                toast("Download and verify both NeuTTS assets first")
                return false
            }
        }
        return runCatching { manager.load(paths) }
            .onFailure { showFailure(it) }
            .isSuccess
    }

    private suspend fun synthesize() {
        if (!loadEngine()) return
        player.start()
        val request = NeuTtsRequest(
            text = input.text.toString(),
            speaker = NeuTtsSpeaker.entries[speaker.selectedItemPosition],
            emotion = NeuTtsEmotion.entries[emotion.selectedItemPosition],
            temperature = temperature.value,
            topK = topK.value.toInt(),
            seed = seed.text.toString().trim().takeIf(String::isNotEmpty)?.toLongOrNull(),
            threads = threads.selectedItem.toString().toInt(),
            codecFramesPerChunk = codecFrames.selectedItem.toString().toInt(),
            referenceProfile = NeuTtsReferenceProfile.entries[referenceProfile.selectedItemPosition],
        )
        runCatching { manager.synthesize(request, player::enqueue) }
            .onSuccess { result ->
                player.finish()
                metrics.text = String.format(
                    Locale.US,
                    "Tokens: %d\nLoad: %d ms\nStartup / first audio: %d ms\n" +
                        "Wall synthesis: %d ms\nCompute: %d ms\nPrefill: %d ms\n" +
                        "Generation: %d ms\nCodec work: %d ms\nPost-process: %d ms\n" +
                        "Sink wait: %d ms\nAudio: %d ms\nFirst chunk: %d ms\n" +
                        "Wall tokens/s: %.2f\nGeneration tokens/s: %.2f\n" +
                        "Wall delivery RTF: %.3f\nEnd-to-end compute RTF: %.3f\n" +
                        "Generation RTF: %.3f\nSteady-state pipeline RTF: %.3f",
                    result.acousticTokenCount,
                    result.modelLoadMs,
                    result.firstAudioMs,
                    result.synthesisMs,
                    result.computeMs,
                    result.prefillMs,
                    result.generationMs,
                    result.codecMs,
                    result.postprocessMs,
                    result.sinkWaitMs,
                    result.audioDurationMs,
                    result.firstChunkAudioMs,
                    result.tokensPerSecond,
                    result.generationTokensPerSecond,
                    result.realTimeFactor,
                    result.computeRealTimeFactor,
                    result.generationRealTimeFactor,
                    result.steadyStateRealTimeFactor,
                )
            }
            .onFailure {
                player.stop()
                if (it !is NeuTtsFailure.Cancelled) showFailure(it)
            }
    }

    private suspend fun runBenchmark() {
        if (!loadEngine()) return
        player.stop()
        benchmarkStatus.text = "Benchmark starting…"
        runCatching {
            NeuTtsBenchmark(applicationContext, manager).run { message ->
                runOnUiThread { benchmarkStatus.text = message }
            }
        }.onSuccess { report ->
            benchmarkStatus.text = buildString {
                append(report.summary)
                append("\nCSV: ").append(report.file.absolutePath)
            }
        }.onFailure {
            if (it !is NeuTtsFailure.Cancelled) showFailure(it)
            benchmarkStatus.text = "Benchmark stopped: ${it.message}"
        }
    }

    private fun renderAssets(state: NeuTtsAssetState) {
        when (state) {
            NeuTtsAssetState.Checking -> {
                readyPaths = null
                assetStatus.text = "Assets: checking…"
                progress.visibility = View.VISIBLE
                progress.isIndeterminate = true
            }
            is NeuTtsAssetState.Missing -> {
                readyPaths = null
                assetStatus.text = "Assets: ${bytes(state.presentBytes)} of ${bytes(state.totalBytes)} present"
                progress.visibility = View.GONE
            }
            is NeuTtsAssetState.Downloading -> {
                readyPaths = null
                assetStatus.text = "Assets: downloading ${state.fileName} — ${bytes(state.downloadedBytes)} of ${bytes(state.totalBytes)}"
                progress.visibility = View.VISIBLE
                progress.isIndeterminate = state.downloadedBytes <= 0L
                progress.progress = ((state.downloadedBytes * 100L / state.totalBytes).toInt()).coerceIn(0, 100)
            }
            is NeuTtsAssetState.Ready -> {
                readyPaths = state.paths
                assetStatus.text = "Assets: ready and SHA-256 verified (${bytes(NeuTtsAssets.TOTAL_BYTES)})"
                progress.visibility = View.GONE
            }
            is NeuTtsAssetState.Failed -> {
                readyPaths = null
                assetStatus.text = "Asset error: ${state.message}"
                progress.visibility = View.GONE
            }
        }
    }

    private fun spinner(view: Spinner, labels: List<String>, selected: Int) {
        view.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        view.setSelection(selected)
    }

    private fun open(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun showFailure(error: Throwable) {
        toast(error.message ?: error.javaClass.simpleName)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun bytes(value: Long): String = String.format(Locale.US, "%.1f MB", value / 1_000_000.0)

    companion object {
        private const val PREFS = "neutts_preview"
        private const val KEY_ACKNOWLEDGED = "download_acknowledged"
    }
}

internal class PreviewPcmPlayer {
    private val active = AtomicBoolean(false)
    private val endOfStream = AtomicBoolean(false)
    private var queue = ArrayBlockingQueue<ByteArray>(4)
    @Volatile private var track: AudioTrack? = null
    @Volatile private var worker: Thread? = null

    @Synchronized
    fun start() {
        stop()
        queue = ArrayBlockingQueue(4)
        endOfStream.set(false)
        val minimum = AudioTrack.getMinBufferSize(
            NeuTtsManager.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(24_000)
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(NeuTtsManager.SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minimum * 2)
            .setSessionId(AudioManager.AUDIO_SESSION_ID_GENERATE)
            .build()
        track = audioTrack
        active.set(true)
        audioTrack.play()
        worker = Thread({ consume(audioTrack) }, "NeuTtsPreviewAudio").also { it.start() }
    }

    fun enqueue(pcm: ByteArray): Boolean {
        while (active.get()) {
            if (queue.offer(pcm, 250, TimeUnit.MILLISECONDS)) return true
        }
        return false
    }

    fun finish() {
        if (active.get()) endOfStream.set(true)
    }

    internal fun isActiveForTest(): Boolean = active.get()

    @Synchronized
    fun stop() {
        active.set(false)
        endOfStream.set(false)
        queue.clear()
        worker?.interrupt()
        worker = null
        val audioTrack = track
        track = null
        audioTrack?.let {
            runCatching { it.pause() }
            runCatching { it.flush() }
            runCatching { it.stop() }
            runCatching { it.release() }
        }
    }

    private fun consume(audioTrack: AudioTrack) {
        var writtenFrames = 0L
        var gracefulEnd = false
        try {
            while (active.get()) {
                val pcm = queue.poll(100, TimeUnit.MILLISECONDS)
                if (pcm == null) {
                    if (endOfStream.get() && queue.isEmpty()) {
                        gracefulEnd = true
                        break
                    }
                    continue
                }
                var offset = 0
                while (offset < pcm.size && active.get()) {
                    val written = audioTrack.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    offset += written
                    writtenFrames += written / PCM16_BYTES_PER_FRAME
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: IllegalStateException) {
            // stop() can release AudioTrack while a blocking write is finishing.
        } finally {
            if (gracefulEnd && active.get()) {
                awaitPlaybackDrain(audioTrack, writtenFrames)
            }
            active.set(false)
            if (track === audioTrack) {
                track = null
                runCatching { audioTrack.stop() }
                runCatching { audioTrack.release() }
            }
            if (worker === Thread.currentThread()) worker = null
        }
    }

    private fun awaitPlaybackDrain(audioTrack: AudioTrack, writtenFrames: Long) {
        val initialHead = Integer.toUnsignedLong(audioTrack.playbackHeadPosition)
        val remainingFrames = (writtenFrames - initialHead).coerceAtLeast(0L)
        val remainingMs = remainingFrames * 1_000L / NeuTtsManager.SAMPLE_RATE
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(remainingMs + 750L)
        while (active.get() && System.nanoTime() < deadline) {
            val playedFrames = Integer.toUnsignedLong(audioTrack.playbackHeadPosition)
            if (playedFrames >= writtenFrames) return
            Thread.sleep(DRAIN_POLL_MS)
        }
    }

    private companion object {
        const val PCM16_BYTES_PER_FRAME = 2
        const val DRAIN_POLL_MS = 10L
    }
}
