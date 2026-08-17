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
import com.krossreg.frostbooksplayer.core.tts.TtsNarrationManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.slider.Slider
import com.google.android.material.tabs.TabLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.voice.Voice
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import com.krossreg.frostbooksplayer.core.voice.VoiceManager
import com.krossreg.frostbooksplayer.core.voice.VoicePickerDialog
import com.krossreg.frostbooksplayer.ui.TtsPreparationDialog
import kotlinx.coroutines.launch
import androidx.core.content.edit
import com.krossreg.tts.api.TtsAccelerator
import com.krossreg.tts.api.TtsEngineId

interface ReaderSettingsListener {
    fun onSettingsChanged()
    fun onVoiceChanged()
    /** Called when narration should restart after a full engine restart (e.g. voice generation). */
    fun onRestartNarration() {}
}

class ReaderSettingsBottomSheet : BottomSheetDialogFragment() {

    private var listener: ReaderSettingsListener? = null
    private lateinit var voiceManager: VoiceManager
    private var suppressEngineToggle = false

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
        sliderFontSize.value = readerPrefs.getFloat("font_size", 18f)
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

        setupEngineSelector(view)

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

        // This is deliberately independent from voice selection and generation.
        // It changes only the PCM playback layer used by local narration.
        val narrationManager = TtsNarrationManager.getInstance(requireContext())
        val playbackSpeedValue = view.findViewById<TextView>(R.id.reader_playback_speed_value)
        val playbackSpeed = view.findViewById<Slider>(R.id.reader_playback_speed)
        val savedPlaybackSpeed = narrationManager.getPlaybackSpeed()
        val playbackSteps = Math.round(
            (savedPlaybackSpeed - playbackSpeed.valueFrom) / playbackSpeed.stepSize,
        )
        playbackSpeed.value = (
            playbackSpeed.valueFrom + playbackSteps * playbackSpeed.stepSize
        ).coerceIn(playbackSpeed.valueFrom, playbackSpeed.valueTo)
        playbackSpeedValue.text = "%.2fx".format(playbackSpeed.value)
        playbackSpeed.addOnChangeListener { _, value, fromUser ->
            playbackSpeedValue.text = "%.2fx".format(value)
            if (fromUser) {
                narrationManager.setPlaybackSpeed(value)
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
            // But we can update the manager's cached value
            TtsNarrationManager.getInstance(requireContext()).updateParameters(
                value,
                ttsPrefs.getInt("tts_lsd_steps", 1),
            )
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

    private fun setupEngineSelector(view: View) {
        val manager = TtsNarrationManager.getInstance(requireContext())
        val toggle = view.findViewById<MaterialButtonToggleGroup>(R.id.toggle_reader_tts_engine)
        val qwen = view.findViewById<Button>(R.id.btn_reader_engine_qwen)
        val availability = manager.availability(TtsEngineId.QWEN3_TTS)
        qwen.isEnabled = availability.available
        qwen.alpha = if (availability.available) 1f else 0.5f
        setEngineToggle(toggle, manager.selectedEngineId())
        updateReaderEngineStatus(view, manager.selectedEngineId())
        toggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressEngineToggle) return@addOnButtonCheckedListener
            val requested = if (checkedId == R.id.btn_reader_engine_qwen) {
                TtsEngineId.QWEN3_TTS
            } else {
                TtsEngineId.POCKET_TTS
            }
            if (requested == manager.selectedEngineId()) return@addOnButtonCheckedListener

            val applyChange = {
                lifecycleScope.launch {
                    manager.selectEngine(requested).onSuccess {
                        updateReaderEngineStatus(view, requested)
                    }.onFailure { error ->
                        Toast.makeText(requireContext(), error.message, Toast.LENGTH_LONG).show()
                        setEngineToggle(toggle, manager.selectedEngineId())
                    }
                }
            }
            if (manager.isNarrating()) {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.tts_engine_change_title)
                    .setMessage(R.string.tts_engine_change_message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> applyChange() }
                    .setNegativeButton(android.R.string.cancel) { _, _ ->
                        setEngineToggle(toggle, manager.selectedEngineId())
                    }
                    .show()
            } else {
                applyChange()
            }
        }
    }

    private fun setEngineToggle(
        toggle: MaterialButtonToggleGroup,
        engine: TtsEngineId,
    ) {
        suppressEngineToggle = true
        toggle.check(
            if (engine == TtsEngineId.QWEN3_TTS) R.id.btn_reader_engine_qwen
            else R.id.btn_reader_engine_pocket,
        )
        suppressEngineToggle = false
    }

    private fun updateReaderEngineStatus(view: View, engine: TtsEngineId) {
        val availability = TtsNarrationManager.getInstance(requireContext()).availability(engine)
        view.findViewById<TextView>(R.id.text_reader_tts_engine_status).text = when {
            !availability.available -> availability.reason.orEmpty()
            engine == TtsEngineId.POCKET_TTS -> getString(R.string.tts_engine_pocket)
            availability.accelerator == TtsAccelerator.NPU -> listOfNotNull(
                getString(R.string.tts_engine_qwen),
                availability.npuVendor?.displayName ?: getString(R.string.tts_engine_npu),
                availability.npuTarget,
            ).joinToString(" · ")
            else ->
                "${getString(R.string.tts_engine_qwen)} · ${getString(R.string.tts_engine_cpu)}"
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun updateTtsVoice(baseVoiceName: String, ttsPrefs: SharedPreferences, progress: View?) {
        val speed = ttsPrefs.getString("tts_speed", "normal") ?: "normal"
        val cleanBaseName = baseVoiceName.removeSuffix(".safetensors")
            .removeSuffix("_very_fast").removeSuffix("_brisk")
            .removeSuffix("_fast").removeSuffix("_normal")

        ttsPrefs.edit { putString("tts_voice", cleanBaseName) }

        progress?.visibility = View.VISIBLE
        val preparationDialog = TtsPreparationDialog(requireContext())
        preparationDialog.show()

        lifecycleScope.launch {
            try {
                val tts = TtsNarrationManager.getInstance(requireContext())
                val wasNarrating = tts.isNarrating()
                val prepared = tts.prepareSelectedVoice(
                    cleanBaseName,
                    speed,
                    preparationDialog.listener,
                ).getOrElse {
                    Toast.makeText(
                        requireContext(),
                        it.message ?: getString(R.string.tts_generation_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                    return@launch
                }
                preparationDialog.updateProcessing(getString(R.string.tts_loading_voice))

                if (wasNarrating) {
                    listener?.onVoiceChanged()
                } else {
                    val result = if (tts.isInitialized()) {
                        tts.switchVoice(prepared)
                    } else {
                        tts.initialize(prepared)
                    }
                    result.getOrThrow()
                    val voice = VoiceCatalog[cleanBaseName]
                    val displayName = voice?.displayName ?: Voice.nameToDisplay(cleanBaseName)
                    Toast.makeText(
                        requireContext(),
                        "Voice loaded: $displayName",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            } catch (error: Throwable) {
                Toast.makeText(
                    requireContext(),
                    error.message ?: getString(R.string.tts_generation_failed),
                    Toast.LENGTH_SHORT,
                ).show()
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
