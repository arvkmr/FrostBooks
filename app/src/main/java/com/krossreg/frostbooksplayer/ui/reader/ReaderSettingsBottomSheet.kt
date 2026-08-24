package com.krossreg.frostbooksplayer.ui.reader

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.checkbox.MaterialCheckBox
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.slider.Slider
import com.google.android.material.tabs.TabLayout
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.tts.TtsEngineId
import com.krossreg.frostbooksplayer.core.tts.TtsEngines
import com.krossreg.frostbooksplayer.core.voice.Voice
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import com.krossreg.frostbooksplayer.core.voice.VoiceManager
import com.krossreg.frostbooksplayer.core.voice.VoicePickerDialog
import com.krossreg.frostbooksplayer.ui.TtsCoreDownloadConfirmation
import com.krossreg.frostbooksplayer.ui.TtsPreparationDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.content.edit

interface ReaderSettingsListener {
    fun onSettingsChanged()
    fun onVoiceChanged()
    /** Called when narration should restart after a full engine restart (e.g. voice generation). */
    fun onRestartNarration() {}
}

class ReaderSettingsBottomSheet : BottomSheetDialogFragment() {

    private var listener: ReaderSettingsListener? = null
    private lateinit var voiceManager: VoiceManager

    override fun onAttach(context: Context) {
        super.onAttach(context)
        listener = parentFragment as? ReaderSettingsListener
            ?: context as? ReaderSettingsListener
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.reader_settings_bottom_sheet, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        voiceManager = VoiceManager(requireContext())

        val readerPrefs = requireContext().getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)
        val ttsPrefs = requireContext().getSharedPreferences(
            requireContext().getString(R.string.preferences_open_books), Context.MODE_PRIVATE
        )

        val readerSettingsContent = view.findViewById<View>(R.id.reader_settings_content)
        val readAloudContent = view.findViewById<View>(R.id.read_aloud_content)
        view.findViewById<TabLayout>(R.id.reader_settings_tabs)
            .addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab) {
                    val showReaderSettings = tab.position == READER_SETTINGS_TAB
                    readerSettingsContent.visibility = if (showReaderSettings) View.VISIBLE else View.GONE
                    readAloudContent.visibility = if (showReaderSettings) View.GONE else View.VISIBLE
                }

                override fun onTabUnselected(tab: TabLayout.Tab) = Unit

                override fun onTabReselected(tab: TabLayout.Tab) = Unit
            })

        // Font Size
        val sliderFontSize = view.findViewById<Slider>(R.id.slider_font_size)
        sliderFontSize.value = readerPrefs.getFloat("font_size", 21f)
        sliderFontSize.addOnChangeListener { _, value, _ ->
            readerPrefs.edit().putFloat("font_size", value).apply()
            listener?.onSettingsChanged()
        }

        // Line Spacing
        val sliderLineSpacing = view.findViewById<Slider>(R.id.slider_line_spacing)
        sliderLineSpacing.value = readerPrefs.getFloat("line_spacing", 1.2f)
        sliderLineSpacing.addOnChangeListener { _, value, _ ->
            readerPrefs.edit().putFloat("line_spacing", value).apply()
            listener?.onSettingsChanged()
        }

        // Theme
        val toggleTheme = view.findViewById<MaterialButtonToggleGroup>(R.id.toggle_reader_theme)
        when (readerPrefs.getString("reader_theme", "light")) {
            "light" -> toggleTheme.check(R.id.btn_reader_theme_light)
            "sepia" -> toggleTheme.check(R.id.btn_reader_theme_sepia)
            "dark" -> toggleTheme.check(R.id.btn_reader_theme_dark)
        }
        toggleTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val theme = when (checkedId) {
                    R.id.btn_reader_theme_light -> "light"
                    R.id.btn_reader_theme_sepia -> "sepia"
                    R.id.btn_reader_theme_dark -> "dark"
                    else -> "light"
                }
                readerPrefs.edit().putString("reader_theme", theme).apply()
                listener?.onSettingsChanged()
            }
        }

        // Narration Engine — Pocket voices/speed controls only apply to the
        // Pocket engine, so they hide while Supertonic-3 is selected.
        val toggleEngine = view.findViewById<MaterialButtonToggleGroup>(R.id.toggle_reader_engine)
        if (TtsEngines.availability(requireContext(), TtsEngineId.SUPERTONIC3).available) {
            when (TtsEngines.selectedId(requireContext())) {
                TtsEngineId.POCKET_TTS -> toggleEngine.check(R.id.btn_reader_engine_pocket)
                TtsEngineId.SUPERTONIC3 -> toggleEngine.check(R.id.btn_reader_engine_supertonic)
            }
        } else {
            toggleEngine.check(R.id.btn_reader_engine_pocket)
            view.findViewById<Button>(R.id.btn_reader_engine_supertonic).isEnabled = false
            view.findViewById<Button>(R.id.btn_reader_engine_supertonic).alpha = 0.5f
        }
        applyEngineDependentControls(view)
        toggleEngine.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || !isAdded) return@addOnButtonCheckedListener
            val requested = when (checkedId) {
                R.id.btn_reader_engine_pocket -> TtsEngineId.POCKET_TTS
                R.id.btn_reader_engine_supertonic -> TtsEngineId.SUPERTONIC3
                else -> return@addOnButtonCheckedListener
            }
            if (requested != TtsEngines.selectedId(requireContext())) {
                TtsEngines.select(requireContext(), requested)
                listener?.onSettingsChanged()
            }
            applyEngineDependentControls(view)
        }

        // Voice Speed
        val toggleSpeed = view.findViewById<MaterialButtonToggleGroup>(R.id.toggle_reader_speed)
        when (ttsPrefs.getString("tts_speed", "normal")) {
            "normal" -> toggleSpeed.check(R.id.btn_reader_speed_normal)
            "brisk" -> toggleSpeed.check(R.id.btn_reader_speed_brisk)
            "fast" -> toggleSpeed.check(R.id.btn_reader_speed_fast)
            "turbo" -> toggleSpeed.check(R.id.btn_reader_speed_turbo)
        }
        toggleSpeed.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val speed = when (checkedId) {
                    R.id.btn_reader_speed_normal -> "normal"
                    R.id.btn_reader_speed_brisk -> "brisk"
                    R.id.btn_reader_speed_fast -> "fast"
                    R.id.btn_reader_speed_turbo -> "turbo"
                    else -> "normal"
                }
                ttsPrefs.edit { putString("tts_speed", speed) }
                
                // If a voice is already selected, restart it with the new speed
                val currentVoice = ttsPrefs.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
                    ?: VoiceCatalog.DEFAULT_VOICE_NAME
                updateTtsVoice(currentVoice, ttsPrefs, view.findViewById(R.id.progress_reader_voice_load))
            }
        }

        // TTS Voice
        val currentVoiceText = view.findViewById<TextView>(R.id.reader_current_voice)
        val currentVoice = ttsPrefs.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            ?: VoiceCatalog.DEFAULT_VOICE_NAME
        val currentVoiceObj = VoiceCatalog[currentVoice]
        currentVoiceText.text = if (currentVoiceObj != null) "${currentVoiceObj.displayName}  ·  ${currentVoiceObj.region}"
            else Voice.nameToDisplay(currentVoice)

        view.findViewById<Button>(R.id.btn_reader_choose_voice).setOnClickListener {
            showVoicePickerDialog(ttsPrefs, currentVoiceText)
        }

        // TTS Temperature
        val tempVal = view.findViewById<TextView>(R.id.reader_tts_temp_val)
        val sliderTemp = view.findViewById<Slider>(R.id.reader_slider_tts_temp)
        val savedTemp = ttsPrefs.getFloat("tts_temperature", 0.7f)
        
        val stepSize = sliderTemp.stepSize
        if (stepSize > 0) {
            val steps = Math.round((savedTemp - sliderTemp.valueFrom) / stepSize)
            sliderTemp.value = (sliderTemp.valueFrom + steps * stepSize).coerceIn(sliderTemp.valueFrom, sliderTemp.valueTo)
        } else {
            sliderTemp.value = savedTemp.coerceIn(sliderTemp.valueFrom, sliderTemp.valueTo)
        }
        
        tempVal.text = "%.1f".format(sliderTemp.value)
        sliderTemp.addOnChangeListener { _, value, _ ->
            tempVal.text = "%.1f".format(value)
            ttsPrefs.edit { putFloat("tts_temperature", value) }
            // In reader we don't need to restart engine just to update temp if we pass it to speak()
            // But we can update the active engine's cached value (Supertonic ignores it).
            TtsEngines.active(requireContext()).updateParameters(value, ttsPrefs.getInt("tts_lsd_steps", 1))
        }

        // Volume Page Turn
        val checkVolumePageTurn = view.findViewById<MaterialCheckBox>(R.id.check_volume_page_turn)
        checkVolumePageTurn.isChecked = readerPrefs.getBoolean("use_volume_keys", false)
        checkVolumePageTurn.setOnCheckedChangeListener { _, isChecked ->
            readerPrefs.edit().putBoolean("use_volume_keys", isChecked).apply()
            listener?.onSettingsChanged()
        }

        view.findViewById<Button>(R.id.btn_close_settings).setOnClickListener {
            dismiss()
        }
    }

    /** Shows Pocket-only controls (voices, speed variants, expressiveness) only under the Pocket engine. */
    private fun applyEngineDependentControls(view: View) {
        val pocketSelected =
            TtsEngines.selectedId(requireContext()) == TtsEngineId.POCKET_TTS
        val pocketVisibility = if (pocketSelected) View.VISIBLE else View.GONE
        view.findViewById<View>(R.id.label_reader_speed).visibility = pocketVisibility
        view.findViewById<View>(R.id.toggle_reader_speed).visibility = pocketVisibility
        view.findViewById<View>(R.id.row_reader_voice).visibility = pocketVisibility
        view.findViewById<View>(R.id.progress_reader_voice_load).visibility = View.GONE
        view.findViewById<View>(R.id.row_reader_temp).visibility = pocketVisibility
        view.findViewById<View>(R.id.reader_slider_tts_temp).visibility = pocketVisibility

        val status = view.findViewById<TextView>(R.id.text_reader_engine_status)
        if (pocketSelected) {
            status.visibility = View.VISIBLE
            status.text = getString(R.string.tts_engine_reader_pocket_hint)
        } else {
            status.visibility = View.GONE
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun updateTtsVoice(baseVoiceName: String, ttsPrefs: SharedPreferences, progress: View?) {
        val speed = ttsPrefs.getString("tts_speed", "normal") ?: "normal"
        val cleanBaseName = baseVoiceName.removeSuffix(".safetensors")
            .removeSuffix("_very_fast").removeSuffix("_brisk")
            .removeSuffix("_fast").removeSuffix("_normal")

        ttsPrefs.edit { putString("tts_voice", cleanBaseName) }

        val languageCode = ttsPrefs.getString("tts_language", "en") ?: "en"
        val language = PocketTtsLanguage.fromCode(languageCode)
        TtsCoreDownloadConfirmation.requestIfNeeded(
            context = requireContext(),
            language = language,
            onReady = { allowCoreModelDownload ->
                if (!isAdded) return@requestIfNeeded
                prepareTtsVoice(
                    cleanBaseName,
                    speed,
                    language,
                    progress,
                    allowCoreModelDownload,
                )
            },
        )
    }

    private fun prepareTtsVoice(
        cleanBaseName: String,
        speed: String,
        language: PocketTtsLanguage,
        progress: View?,
        allowCoreModelDownload: Boolean,
    ) {
        progress?.visibility = View.VISIBLE
        val preparationDialog = TtsPreparationDialog(requireContext())
        preparationDialog.show()

        lifecycleScope.launch {
            try {
                val tts = TtsEngines.pocket(requireContext()).pocketManager
                val wasNarrating = tts.isNarrating()

                if (voiceManager.isSpeedVariantAvailable(cleanBaseName, speed)) {
                    // ── Fast path: variant already exists, seamless switch ──
                    val fullVoiceName = voiceManager.resolveSpeedVariant(
                        cleanBaseName,
                        speed,
                        language,
                        preparationDialog.listener,
                        allowCoreModelDownload,
                    ) ?: return@launch
                    preparationDialog.updateProcessing(getString(R.string.tts_loading_voice))
                    if (wasNarrating) {
                        listener?.onVoiceChanged()
                    } else {
                        withContext(Dispatchers.Default) {
                            tts.restart(language, fullVoiceName)
                        }
                        var timeout = 0
                        while (!tts.isInitialized() && timeout < 100) {
                            delay(100)
                            timeout++
                        }
                    }
                    val voice = VoiceCatalog[cleanBaseName]
                    val displayName = voice?.displayName ?: Voice.nameToDisplay(fullVoiceName)
                    if (tts.isInitialized()) {
                        if (!wasNarrating)
                            Toast.makeText(requireContext(), "Voice loaded: $displayName", Toast.LENGTH_SHORT).show()
                        else
                            Toast.makeText(requireContext(), "Voice loaded: $displayName\nNext sentence will be in the new voice", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    // ── Slow path: generate speed variants from WAV first ──
                    if (wasNarrating) {
                        tts.stop()
                        PlayerInstance.peekTtsPlayer()?.stop()
                        var wait = 0
                        while (tts.isNarrating() && wait < 50) { delay(100); wait++ }
                    }

                    val fullVoiceName = voiceManager.resolveSpeedVariant(
                        cleanBaseName,
                        speed,
                        language,
                        preparationDialog.listener,
                        allowCoreModelDownload,
                    )
                    if (fullVoiceName == null) {
                        Toast.makeText(requireContext(), R.string.tts_generation_failed, Toast.LENGTH_SHORT).show()
                        return@launch
                    }

                    preparationDialog.updateProcessing(getString(R.string.tts_loading_voice))
                    withContext(Dispatchers.Default) {
                        tts.restart(language, fullVoiceName)
                    }
                    var timeout = 0
                    while (!tts.isInitialized() && timeout < 100) {
                        delay(100)
                        timeout++
                    }

                    val voice = VoiceCatalog[cleanBaseName]
                    val displayName = voice?.displayName ?: Voice.nameToDisplay(fullVoiceName)
                    if (tts.isInitialized()) {
                        Toast.makeText(requireContext(), "Voice loaded: $displayName", Toast.LENGTH_SHORT).show()
                        if (wasNarrating) {
                            listener?.onRestartNarration()
                        }
                    } else {
                        Toast.makeText(requireContext(), "Voice loading timed out", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                progress?.visibility = View.GONE
                preparationDialog.dismiss()
            }
        }
    }

    private fun showVoicePickerDialog(ttsPrefs: SharedPreferences, currentVoiceText: TextView) {
        val languageCode = ttsPrefs.getString("tts_language", "en") ?: "en"
        val currentVoice = ttsPrefs.getString("tts_voice", VoiceCatalog.DEFAULT_VOICE_NAME)
            ?: VoiceCatalog.DEFAULT_VOICE_NAME

        VoicePickerDialog.show(
            context = requireContext(),
            scope = lifecycleScope,
            languageCode = languageCode,
            voiceManager = voiceManager,
            currentVoiceName = currentVoice,
            showDelete = false,
            onVoiceSelected = { voice ->
                currentVoiceText.text = "${voice.displayName}  ·  ${voice.region}"
                updateTtsVoice(voice.name, ttsPrefs, view?.findViewById(R.id.progress_reader_voice_load))
            }
        )
    }

    private companion object {
        const val READER_SETTINGS_TAB = 0
    }
}
