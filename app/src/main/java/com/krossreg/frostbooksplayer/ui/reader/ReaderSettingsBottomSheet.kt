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
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.pocket_tts_engine.CloneListener
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.example.pocket_tts_engine.PocketTtsManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.slider.Slider
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.voice.Voice
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import com.krossreg.frostbooksplayer.core.voice.VoiceManager
import com.krossreg.frostbooksplayer.core.voice.VoicePickerDialog
import com.krossreg.frostbooksplayer.premium.PremiumEntitlementManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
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
        val currentVoice = PremiumEntitlementManager.get(requireContext()).sanitizeSavedVoice(ttsPrefs)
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
            PocketTtsManager.getInstance(requireContext()).updateParameters(value, ttsPrefs.getInt("tts_lsd_steps", 1))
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

    private fun getFullVoiceName(baseName: String, speed: String): String {
        val suffix = when (speed) {
            "fast" -> "_fast"
            "brisk" -> "_brisk"
            "turbo" -> "_very_fast"
            else -> "_normal"
        }
        val voicesDir = File(requireContext().filesDir, "pocket_tts/voices")
        val cleanBaseName = baseName.removeSuffix(".safetensors")
            .removeSuffix("_very_fast")
            .removeSuffix("_brisk")
            .removeSuffix("_fast")
            .removeSuffix("_normal")

        val suffixedName = "$cleanBaseName$suffix.safetensors"
        return if (File(voicesDir, suffixedName).exists()) {
            suffixedName
        } else {
            "$cleanBaseName.safetensors"
        }
    }

    /**
     * Returns the best available safetensors filename for [cleanBaseName] at [speed].
     * If the speed variant is missing but the WAV is available, generates all speed
     * variants on-demand (blocking), then returns the suffixed name.
     */
    private suspend fun resolveSpeedVariant(
        cleanBaseName: String,
        suffix: String,
        language: PocketTtsLanguage
    ): String {
        val voicesDir = File(requireContext().filesDir, "pocket_tts/voices")
        val suffixedName = "$cleanBaseName$suffix.safetensors"

        if (File(voicesDir, suffixedName).exists()) {
            return suffixedName
        }

        // Missing speed variant — try to generate all variants from WAV
        val voice = VoiceCatalog[cleanBaseName]
        if (voice != null && voiceManager.isWavDownloaded(voice)) {
            android.util.Log.i("ReaderSettings", "Generating speed variants for ${voice.name}")
            voiceManager.generateSafetensors(voice, language, object : CloneListener {
                override fun onProgress(message: String) {}
            })

            if (File(voicesDir, suffixedName).exists()) {
                return suffixedName
            }
        }

        // Fallback to the base file if generation failed or WAV unavailable
        val baseName = "$cleanBaseName.safetensors"
        return if (File(voicesDir, baseName).exists()) baseName else suffixedName
    }

    private fun speedVariantExists(cleanBaseName: String, suffix: String): Boolean {
        val f = File(requireContext().filesDir, "pocket_tts/voices/$cleanBaseName$suffix.safetensors")
        return f.exists() && f.length() > 0
    }

    private fun updateTtsVoice(baseVoiceName: String, ttsPrefs: SharedPreferences, progress: View?) {
        val premium = PremiumEntitlementManager.get(requireContext())
        if (!premium.isPremium && VoiceCatalog.isPremiumVoice(baseVoiceName)) {
            premium.showPaywall(requireActivity(), "this AI voice")
            return
        }
        val speed = ttsPrefs.getString("tts_speed", "normal") ?: "normal"
        val cleanBaseName = baseVoiceName.removeSuffix(".safetensors")
            .removeSuffix("_very_fast")
            .removeSuffix("_brisk")
            .removeSuffix("_fast")
            .removeSuffix("_normal")
        val suffix = when (speed) {
            "fast" -> "_fast"
            "brisk" -> "_brisk"
            "turbo" -> "_very_fast"
            else -> "_normal"
        }

        ttsPrefs.edit { putString("tts_voice", cleanBaseName) }

        progress?.visibility = View.VISIBLE

        lifecycleScope.launch {
            val languageCode = ttsPrefs.getString("tts_language", "en") ?: "en"
            val language = PocketTtsLanguage.fromCode(languageCode)
            val tts = PocketTtsManager.getInstance(requireContext())
            val wasNarrating = tts.isNarrating()

            if (speedVariantExists(cleanBaseName, suffix)) {
                // ── Fast path: variant already exists, seamless switch ──
                val fullVoiceName = "$cleanBaseName$suffix.safetensors"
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
                progress?.visibility = View.GONE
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

                val fullVoiceName = resolveSpeedVariant(cleanBaseName, suffix, language)

                withContext(Dispatchers.Default) {
                    tts.restart(language, fullVoiceName)
                }
                var timeout = 0
                while (!tts.isInitialized() && timeout < 100) {
                    delay(100)
                    timeout++
                }

                progress?.visibility = View.GONE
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
        }
    }

    private fun showVoicePickerDialog(ttsPrefs: SharedPreferences, currentVoiceText: TextView) {
        val languageCode = ttsPrefs.getString("tts_language", "en") ?: "en"
        val currentVoice = PremiumEntitlementManager.get(requireContext()).sanitizeSavedVoice(ttsPrefs)

        VoicePickerDialog.show(
            context = requireContext(),
            scope = lifecycleScope,
            languageCode = languageCode,
            voiceManager = voiceManager,
            currentVoiceName = currentVoice,
            showDelete = false,
            isPremium = PremiumEntitlementManager.get(requireContext()).isPremium,
            onPremiumRequired = { PremiumEntitlementManager.get(requireContext()).showPaywall(requireActivity(), "this AI voice") },
            onVoiceSelected = { voice ->
                currentVoiceText.text = "${voice.displayName}  ·  ${voice.region}"
                updateTtsVoice(voice.name, ttsPrefs, view?.findViewById(R.id.progress_reader_voice_load))
            }
        )
    }
}
