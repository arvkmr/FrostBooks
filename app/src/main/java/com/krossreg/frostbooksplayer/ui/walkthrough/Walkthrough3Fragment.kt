package com.krossreg.frostbooksplayer.ui.walkthrough

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.krossreg.frostbooksplayer.PocketTtsAssetManager
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import com.krossreg.frostbooksplayer.core.voice.TtsSetupWorker
import kotlinx.coroutines.launch

class Walkthrough3Fragment : Fragment() {

    private lateinit var downloadBtn: Button
    private lateinit var statusText: TextView
    private lateinit var finishBtn: Button
    private lateinit var assetManager: PocketTtsAssetManager
    private lateinit var languagesList: LinearLayout
    private lateinit var defaultLanguageContainer: LinearLayout
    private lateinit var defaultLanguageSpinner: Spinner

    private val selectedLanguages = mutableSetOf<PocketTtsLanguage>()
    private val downloadedLanguages = mutableSetOf<PocketTtsLanguage>()
    private val languageCheckboxes = mutableListOf<CheckBox>()
    private var setupInProgress = false

    companion object {
        private const val PREFS_NAME = "walkthrough_prefs"
        private const val KEY_TTS_DEFAULT_LANGUAGE = "tts_default_language"

        fun newInstance(): Walkthrough3Fragment {
            return Walkthrough3Fragment()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = inflater.inflate(R.layout.walkthrough_3, container, false)

        assetManager = PocketTtsAssetManager(requireContext())

        val appPrefs = requireContext().getSharedPreferences(
            getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE,
        )
        if (!appPrefs.contains("tts_voice")) {
            appPrefs.edit { putString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME) }
        }

        downloadBtn = view.findViewById(R.id.download_tts_btn)
        statusText = view.findViewById(R.id.tts_status_text)
        finishBtn = view.findViewById(R.id.add_audiobtn)
        languagesList = view.findViewById(R.id.languages_list)
        defaultLanguageContainer = view.findViewById(R.id.default_language_container)
        defaultLanguageSpinner = view.findViewById(R.id.default_language_spinner)

        setupLanguageList()
        updateDownloadButton()
        updateCompletionUi()

        downloadBtn.setOnClickListener {
            if (selectedLanguages.isEmpty()) {
                Toast.makeText(requireContext(), getString(R.string.tts_select_at_least_one), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startTtsDownload()
        }

        finishBtn.setOnClickListener {
            saveDefaultLanguage()
            TtsSetupWorker.enqueue(requireContext())
            (activity as? WalkthroughActivity)?.finishWalkthrough()
        }

        return view
    }

    private fun setupLanguageList() {
        languageCheckboxes.clear()
        selectedLanguages.clear()
        downloadedLanguages.clear()
        languagesList.removeAllViews()

        val prefs = requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedDefault = prefs.getString(KEY_TTS_DEFAULT_LANGUAGE, null)

        PocketTtsLanguage.entries.forEach { language ->
            val itemView = layoutInflater.inflate(R.layout.language_item, languagesList, false)
            val checkbox = itemView.findViewById<CheckBox>(R.id.lang_checkbox)
            val nameText = itemView.findViewById<TextView>(R.id.lang_name)
            val statusText = itemView.findViewById<TextView>(R.id.lang_status)

            nameText.text = language.name.lowercase().replaceFirstChar { it.uppercase() }

            val isDownloaded = assetManager.areAssetsDownloaded(language)
            if (isDownloaded) {
                downloadedLanguages.add(language)
                statusText.text = getString(R.string.tts_downloaded)
                checkbox.isChecked = true
                checkbox.isEnabled = false
                selectedLanguages.add(language)
            } else {
                statusText.text = getString(R.string.tts_not_downloaded)
                checkbox.setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) {
                        selectedLanguages.add(language)
                    } else {
                        selectedLanguages.remove(language)
                    }
                    updateDownloadButton()
                    updateCompletionUi()
                }

                // English is the fresh-install default because Anna is the default
                // narrator. The user can still deselect it and choose another model.
                if (savedDefault == null && language == PocketTtsLanguage.ENGLISH) {
                    checkbox.isChecked = true
                    selectedLanguages.add(language)
                }
            }

            // Restore previously selected default language
            if (savedDefault == language.code) {
                checkbox.isChecked = true
                selectedLanguages.add(language)
            }

            languageCheckboxes.add(checkbox)
            languagesList.addView(itemView)
        }

        // Show default language selector if at least one language is downloaded
        if (downloadedLanguages.isNotEmpty()) {
            defaultLanguageContainer.visibility = View.VISIBLE
            setupDefaultLanguageSpinner()
        } else {
            defaultLanguageContainer.visibility = View.GONE
        }
    }

    private fun setupDefaultLanguageSpinner() {
        val languageNames = downloadedLanguages.map {
            it.name.lowercase().replaceFirstChar { char -> char.uppercase() }
        }.toTypedArray()

        val adapter = android.widget.ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            languageNames
        )
        defaultLanguageSpinner.adapter = adapter

        // Set current default language
        val prefs = requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val currentDefault = prefs.getString(KEY_TTS_DEFAULT_LANGUAGE, null)
        val currentIndex = downloadedLanguages.indexOfFirst { it.code == currentDefault }
        if (currentIndex >= 0) {
            defaultLanguageSpinner.setSelection(currentIndex)
        }
    }

    private fun updateDownloadButton() {
        val pendingDownloads = selectedLanguages - downloadedLanguages
        if (selectedLanguages.isEmpty()) {
            downloadBtn.text = getString(R.string.download_tts_models)
            downloadBtn.isEnabled = false
            downloadBtn.alpha = 0.6f
        } else if (pendingDownloads.isEmpty()) {
            downloadBtn.text = getString(R.string.tts_models_ready)
            downloadBtn.isEnabled = false
            downloadBtn.alpha = 0.6f
        } else {
            downloadBtn.text = getString(R.string.download_languages_count, pendingDownloads.size)
            downloadBtn.isEnabled = true
            downloadBtn.alpha = 1.0f
        }
    }

    private fun startTtsDownload() {
        if (setupInProgress) return

        val languagesToDownload = (selectedLanguages - downloadedLanguages).toList()
        if (languagesToDownload.isEmpty()) return

        setupInProgress = true
        downloadBtn.isEnabled = false
        downloadBtn.alpha = 0.6f
        updateCompletionUi()
        statusText.visibility = View.VISIBLE
        statusText.text = getString(R.string.tts_starting_download)

        lifecycleScope.launch {
            var setupFailed = false

            for (language in languagesToDownload) {
                val langName = language.name.lowercase().replaceFirstChar { it.uppercase() }

                // Phase 1: Download ONNX model files
                statusText.text = getString(R.string.tts_downloading_lang, langName)
                var modelsFailed = false
                try {
                    assetManager.downloadAssets(language, object : PocketTtsAssetManager.ProgressListener {
                        override fun onProgress(fileName: String, progress: Int, totalFiles: Int, currentFileIndex: Int) {
                            activity?.runOnUiThread {
                                statusText.text = getString(R.string.tts_download_progress_file, langName, fileName, progress)
                            }
                        }
                        override fun onAllCompleted() {}
                        override fun onError(fileName: String, e: Exception) {
                            modelsFailed = true
                            activity?.runOnUiThread {
                                statusText.text = getString(R.string.tts_download_error, language.name, e.message ?: "")
                            }
                        }
                    })
                } catch (e: Exception) {
                    activity?.runOnUiThread {
                        statusText.text = getString(R.string.tts_download_error, language.name, e.message ?: "")
                    }
                    setupFailed = true
                    break
                }

                if (modelsFailed) {
                    setupFailed = true
                    break
                }

                // Phase 2: Download voice WAV files for this language
                statusText.text = getString(R.string.tts_downloading_voices, langName)
                // English has free onboarding voices. Languages whose catalog has no
                // free voice still need their single seed voice downloaded so the
                // selected language can reach a runnable state; entitlement remains
                // enforced when the user selects or generates a premium voice.
                val needsCatalogSeedVoice = VoiceCatalog.byLanguage(language.code).none { !it.isPremium }
                assetManager.downloadVoiceWavs(language, needsCatalogSeedVoice, object : PocketTtsAssetManager.ProgressListener {
                    override fun onProgress(fileName: String, progress: Int, totalFiles: Int, currentFileIndex: Int) {
                        activity?.runOnUiThread {
                            statusText.text = getString(R.string.tts_download_progress_file, langName, fileName, progress)
                        }
                    }
                    override fun onAllCompleted() {
                    }
                    override fun onError(fileName: String, e: Exception) {
                        android.util.Log.w("Walkthrough3", "Voice WAV download failed: $fileName", e)
                    }
                })

                if (assetManager.areAssetsDownloaded(language)) {
                    downloadedLanguages.add(language)
                } else {
                    setupFailed = true
                    statusText.text = getString(R.string.tts_download_incomplete, langName)
                    break
                }
            }

            setupInProgress = false
            refreshDownloadedLanguages()
            statusText.text = if (!setupFailed && isTtsSetupReady()) {
                    getString(R.string.tts_all_downloaded)
                } else {
                    getString(R.string.tts_setup_incomplete)
                }
            if (downloadedLanguages.isNotEmpty()) {
                setupDefaultLanguageSpinner()
                defaultLanguageContainer.visibility = View.VISIBLE
            } else {
                defaultLanguageContainer.visibility = View.GONE
            }
            updateDownloadButton()
            updateLanguageStatuses()
            updateCompletionUi()
        }
    }

    private fun updateLanguageStatuses() {
        languageCheckboxes.forEachIndexed { index, checkbox ->
            val language = PocketTtsLanguage.entries[index]
            val itemView = checkbox.parent as View
            val statusText = itemView.findViewById<TextView>(R.id.lang_status)

            if (assetManager.areAssetsDownloaded(language)) {
                statusText.text = getString(R.string.tts_downloaded)
                checkbox.isChecked = true
                checkbox.isEnabled = false
            }
        }
    }

    private fun refreshDownloadedLanguages() {
        downloadedLanguages.clear()
        downloadedLanguages.addAll(PocketTtsLanguage.entries.filter(assetManager::areAssetsDownloaded))
    }

    private fun isTtsSetupReady(): Boolean {
        if (setupInProgress || selectedLanguages.isEmpty()) return false
        return selectedLanguages.all(assetManager::areAssetsDownloaded)
    }

    private fun updateCompletionUi() {
        finishBtn.visibility = if (isTtsSetupReady()) View.VISIBLE else View.GONE
    }

    private fun saveDefaultLanguage() {
        if (downloadedLanguages.isEmpty()) return

        val selectedPosition = defaultLanguageSpinner.selectedItemPosition
        val selectedLanguage = downloadedLanguages.toList()[selectedPosition]

        val prefs = requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit { putString(KEY_TTS_DEFAULT_LANGUAGE, selectedLanguage.code) }

        val appPrefs = requireContext().getSharedPreferences(
            getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE,
        )
        appPrefs.edit {
            putString("tts_language", selectedLanguage.code)
            if (!appPrefs.contains("tts_voice")) {
                putString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            }
        }
    }
}
