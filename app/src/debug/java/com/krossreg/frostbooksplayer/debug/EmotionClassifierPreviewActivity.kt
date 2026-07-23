package com.krossreg.frostbooksplayer.debug

import android.content.Intent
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
import com.google.android.material.switchmaterial.SwitchMaterial
import com.krossreg.emotion.EmotionAssetPaths
import com.krossreg.emotion.EmotionAssetRepository
import com.krossreg.emotion.EmotionAssetState
import com.krossreg.emotion.EmotionAssets
import com.krossreg.emotion.EmotionClassifier
import com.krossreg.emotion.EmotionClassifierState
import com.krossreg.emotion.LiteraryNarrationSegmenter
import com.krossreg.emotion.NarrationEmotion
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.narration.NarrationPreferences
import com.krossreg.frostbooksplayer.core.narration.ReaderNarrationEngineChoice
import android.widget.AdapterView
import kotlinx.coroutines.launch
import java.util.Locale

class EmotionClassifierPreviewActivity : AppCompatActivity() {
    private lateinit var assets: EmotionAssetRepository
    private lateinit var classifier: EmotionClassifier
    private var readyPaths: EmotionAssetPaths? = null
    private lateinit var assetStatus: TextView
    private lateinit var engineStatus: TextView
    private lateinit var results: TextView
    private lateinit var progress: LinearProgressIndicator
    private lateinit var acknowledgement: CheckBox
    private lateinit var paragraph: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_emotion_classifier_preview)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        assets = EmotionAssetRepository(applicationContext)
        classifier = EmotionClassifier.getInstance(applicationContext)
        bindViews()
        configureReaderDefaults()
        configureActions()
        observeState()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    override fun onDestroy() {
        classifier.cancel()
        super.onDestroy()
    }

    private fun bindViews() {
        assetStatus = findViewById(R.id.emotion_asset_status)
        engineStatus = findViewById(R.id.emotion_engine_status)
        results = findViewById(R.id.emotion_results)
        progress = findViewById(R.id.emotion_download_progress)
        acknowledgement = findViewById(R.id.emotion_acknowledge)
        paragraph = findViewById(R.id.emotion_paragraph)
        acknowledgement.isChecked = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_ACK, false)
    }

    private fun configureReaderDefaults() {
        val spinner = findViewById<Spinner>(R.id.emotion_reader_engine)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, listOf("PocketTTS", "NeuTTS experimental")).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinner.setSelection(NarrationPreferences.engine(this).ordinal)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                NarrationPreferences.preferences(this@EmotionClassifierPreviewActivity).edit {
                    putString(NarrationPreferences.KEY_ENGINE, ReaderNarrationEngineChoice.entries[position].name)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        findViewById<SwitchMaterial>(R.id.emotion_automatic_reader).apply {
            isChecked = NarrationPreferences.automaticDialogueEmotion(this@EmotionClassifierPreviewActivity)
            setOnCheckedChangeListener { _, enabled ->
                NarrationPreferences.preferences(this@EmotionClassifierPreviewActivity).edit {
                    putBoolean(NarrationPreferences.KEY_AUTOMATIC_DIALOGUE_EMOTION, enabled)
                }
            }
        }
    }

    private fun configureActions() {
        findViewById<Button>(R.id.emotion_model_link).setOnClickListener { open("https://huggingface.co/onnx-community/emotion-english-distilroberta-base-ONNX") }
        findViewById<Button>(R.id.emotion_license_link).setOnClickListener { open("https://huggingface.co/j-hartmann/emotion-english-distilroberta-base/discussions/10") }
        findViewById<Button>(R.id.emotion_download).setOnClickListener {
            if (!acknowledgement.isChecked) return@setOnClickListener toast("Acknowledge the debug-only license warning first")
            getSharedPreferences(PREFS, MODE_PRIVATE).edit { putBoolean(KEY_ACK, true) }
            lifecycleScope.launch { runCatching { assets.enqueueDownload() }.onFailure(::showFailure) }
        }
        findViewById<Button>(R.id.emotion_cancel_download).setOnClickListener { assets.cancelDownload() }
        findViewById<Button>(R.id.emotion_verify).setOnClickListener {
            lifecycleScope.launch { assetStatus.text = "Assets: verifying SHA-256…"; renderAssets(assets.verify()) }
        }
        findViewById<Button>(R.id.emotion_delete).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Delete classifier assets?")
                .setMessage("This unloads the classifier and removes only its 84.0 MB model and tokenizer download.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Delete") { _, _ -> lifecycleScope.launch { classifier.unload(); assets.delete(); renderAssets(EmotionAssetState.Missing(0)) } }
                .show()
        }
        findViewById<Button>(R.id.emotion_load).setOnClickListener { lifecycleScope.launch { loadClassifier() } }
        findViewById<Button>(R.id.emotion_unload).setOnClickListener { lifecycleScope.launch { classifier.unload() } }
        findViewById<Button>(R.id.emotion_classify).setOnClickListener { lifecycleScope.launch { classifyParagraph() } }
        findViewById<Button>(R.id.emotion_benchmark).setOnClickListener { lifecycleScope.launch { benchmark() } }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { assets.observeState().collect(::renderAssets) }
                launch { classifier.state.collect { state ->
                    engineStatus.text = when (state) {
                        EmotionClassifierState.Unloaded -> "Classifier: unloaded"
                        EmotionClassifierState.Loading -> "Classifier: loading model + tokenizer…"
                        EmotionClassifierState.Ready -> "Classifier: ready in ${classifier.modelLoadMs.value} ms (CPU EP, 1 thread, INT8)"
                        EmotionClassifierState.Classifying -> "Classifier: classifying at background priority…"
                        is EmotionClassifierState.Failed -> "Classifier error: ${state.failure.message}"
                    }
                } }
            }
        }
    }

    private suspend fun loadClassifier(): Boolean {
        val paths = readyPaths ?: when (val verified = assets.verify()) {
            is EmotionAssetState.Ready -> verified.paths.also { readyPaths = it }
            else -> { renderAssets(verified); toast("Download and verify all classifier assets first"); return false }
        }
        return runCatching { classifier.load(paths) }.onFailure(::showFailure).isSuccess
    }

    private suspend fun classifyParagraph() {
        if (!loadClassifier()) return
        val text = paragraph.text.toString()
        val targets = LiteraryNarrationSegmenter.targets(0, text)
        val predictions = classifier.classifyBatch(targets)
        results.text = if (targets.isEmpty()) "No speakable targets." else buildString {
            append("Targets: ").append(targets.size).append("\n")
            targets.zip(predictions).forEachIndexed { index, (target, prediction) ->
                append("\n#").append(index + 1).append(' ').append(target.kind)
                    .append(" → ").append(prediction.emotion)
                    .append(String.format(Locale.US, "  confidence %.3f  margin %.3f", prediction.confidence, prediction.margin))
                prediction.fallbackReason?.let { append("  fallback=").append(it) }
                append(String.format(Locale.US, "\ntokenize %.2f ms  infer %.2f ms\n", prediction.tokenizationMs, prediction.inferenceMs))
                append(target.targetText).append('\n')
                NarrationEmotion.entries.forEach { emotion ->
                    append(emotion.name.lowercase()).append('=')
                        .append(String.format(Locale.US, "%.3f", prediction.probabilities[emotion] ?: 0f)).append(' ')
                }
                append('\n')
            }
        }
    }

    private suspend fun benchmark() {
        if (!loadClassifier()) return
        results.text = "Benchmark: warm-up…"
        runCatching { EmotionClassifierBenchmark(applicationContext, classifier).run() }
            .onSuccess { results.text = it }
            .onFailure(::showFailure)
    }

    private fun renderAssets(state: EmotionAssetState) {
        when (state) {
            is EmotionAssetState.Missing -> {
                readyPaths = null; progress.visibility = View.GONE
                assetStatus.text = "Assets: ${bytes(state.presentBytes)} of ${bytes(state.totalBytes)} present"
            }
            is EmotionAssetState.Downloading -> {
                readyPaths = null; progress.visibility = View.VISIBLE
                progress.isIndeterminate = state.downloadedBytes <= 0
                progress.progress = ((state.downloadedBytes * 100 / state.totalBytes).toInt()).coerceIn(0, 100)
                assetStatus.text = "Assets: downloading ${state.fileName} — ${bytes(state.downloadedBytes)} of ${bytes(state.totalBytes)}"
            }
            is EmotionAssetState.Ready -> {
                readyPaths = state.paths; progress.visibility = View.GONE
                assetStatus.text = "Assets: ready and SHA-256 verified (${bytes(EmotionAssets.TOTAL_BYTES)})"
            }
            is EmotionAssetState.Failed -> {
                readyPaths = null; progress.visibility = View.GONE; assetStatus.text = "Asset error: ${state.message}"
            }
        }
    }

    private fun open(url: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    private fun showFailure(error: Throwable) { toast(error.message ?: error.javaClass.simpleName) }
    private fun toast(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    private fun bytes(value: Long) = String.format(Locale.US, "%.1f MB", value / 1_000_000.0)

    companion object {
        private const val PREFS = "emotion_classifier_preview"
        private const val KEY_ACK = "download_acknowledged"
    }
}
