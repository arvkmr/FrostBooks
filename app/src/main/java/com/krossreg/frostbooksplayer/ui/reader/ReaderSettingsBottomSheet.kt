package com.krossreg.frostbooksplayer.ui.reader

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.example.pocket_tts_engine.PocketTtsManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.slider.Slider
import com.krossreg.frostbooksplayer.R
import java.io.File

class ReaderSettingsBottomSheet(private val onSettingsChanged: () -> Unit) : BottomSheetDialogFragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.reader_settings_bottom_sheet, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val readerPrefs = requireContext().getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)
        val ttsPrefs = requireContext().getSharedPreferences(
            requireContext().getString(R.string.preferences_open_books), Context.MODE_PRIVATE
        )

        // Font Size
        val sliderFontSize = view.findViewById<Slider>(R.id.slider_font_size)
        sliderFontSize.value = readerPrefs.getFloat("font_size", 18f)
        sliderFontSize.addOnChangeListener { _, value, _ ->
            readerPrefs.edit().putFloat("font_size", value).apply()
            onSettingsChanged()
        }

        // Line Spacing
        val sliderLineSpacing = view.findViewById<Slider>(R.id.slider_line_spacing)
        sliderLineSpacing.value = readerPrefs.getFloat("line_spacing", 1.2f)
        sliderLineSpacing.addOnChangeListener { _, value, _ ->
            readerPrefs.edit().putFloat("line_spacing", value).apply()
            onSettingsChanged()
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
                onSettingsChanged()
            }
        }

        // TTS Voice
        val currentVoiceText = view.findViewById<TextView>(R.id.reader_current_voice)
        currentVoiceText.text = ttsPrefs.getString("tts_voice", "alba.safetensors")

        view.findViewById<Button>(R.id.btn_reader_choose_voice).setOnClickListener {
            showVoicePickerDialog(ttsPrefs, currentVoiceText)
        }

        // TTS Temperature
        val tempVal = view.findViewById<TextView>(R.id.reader_tts_temp_val)
        val sliderTemp = view.findViewById<Slider>(R.id.reader_slider_tts_temp)
        val savedTemp = ttsPrefs.getFloat("tts_temperature", 0.7f).coerceIn(0.3f, 1.5f)
        sliderTemp.value = savedTemp
        tempVal.text = "%.1f".format(savedTemp)
        sliderTemp.addOnChangeListener { _, value, _ ->
            tempVal.text = "%.1f".format(value)
            ttsPrefs.edit().putFloat("tts_temperature", value).apply()
            val lsdSteps = ttsPrefs.getInt("tts_lsd_steps", 1)
            PocketTtsManager.Companion.getInstance(requireContext()).updateParameters(value, lsdSteps)
        }

        // TTS Quality (LSD Steps)
        val qualityVal = view.findViewById<TextView>(R.id.reader_tts_quality_val)
        val sliderQuality = view.findViewById<Slider>(R.id.reader_slider_tts_quality)
        val savedQuality = ttsPrefs.getInt("tts_lsd_steps", 1).coerceIn(1, 10)
        sliderQuality.value = savedQuality.toFloat()
        qualityVal.text = savedQuality.toString()
        sliderQuality.addOnChangeListener { _, value, _ ->
            val intVal = value.toInt()
            qualityVal.text = intVal.toString()
            ttsPrefs.edit().putInt("tts_lsd_steps", intVal).apply()
            val currentTemp = ttsPrefs.getFloat("tts_temperature", 0.7f)
            PocketTtsManager.Companion.getInstance(requireContext()).updateParameters(currentTemp, intVal)
        }

        view.findViewById<Button>(R.id.btn_close_settings).setOnClickListener {
            dismiss()
        }
    }

    private fun showVoicePickerDialog(ttsPrefs: SharedPreferences, currentVoiceText: TextView) {
        val voicesDir = File(requireContext().filesDir, "pocket_tts/voices")
        val voices = voicesDir.listFiles { _, name -> name.endsWith(".safetensors") }
            ?.map { it.name }?.toTypedArray() ?: arrayOf()

        if (voices.isEmpty()) {
            AlertDialog.Builder(requireContext())
                .setTitle("No voices found")
                .setMessage("Add voices in Settings → Read Aloud → Choose Voice.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        AlertDialog.Builder(requireContext())
            .setTitle("Choose a voice")
            .setItems(voices) { _, which ->
                val selected = voices[which]
                ttsPrefs.edit().putString("tts_voice", selected).apply()
                currentVoiceText.text = selected
                val languageCode = ttsPrefs.getString("tts_language", "en") ?: "en"
                val language = PocketTtsLanguage.Companion.fromCode(languageCode)
                val quality = ttsPrefs.getString("tts_quality", "medium") ?: "medium"
                PocketTtsManager.Companion.getInstance(requireContext()).restart(language, selected, quality)
            }
            .show()
    }
}