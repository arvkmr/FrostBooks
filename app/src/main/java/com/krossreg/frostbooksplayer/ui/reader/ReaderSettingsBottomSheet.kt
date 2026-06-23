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
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.example.pocket_tts_engine.PocketTtsManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.slider.Slider
import com.krossreg.frostbooksplayer.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import androidx.core.content.edit

interface ReaderSettingsListener {
    fun onSettingsChanged()
    fun onVoiceChanged()
}

class ReaderSettingsBottomSheet : BottomSheetDialogFragment() {

    private var listener: ReaderSettingsListener? = null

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
                val currentVoice = ttsPrefs.getString("tts_voice", "alba") ?: "alba"
                updateTtsVoice(currentVoice, ttsPrefs, view.findViewById(R.id.progress_reader_voice_load))
            }
        }

        // TTS Voice
        val currentVoiceText = view.findViewById<TextView>(R.id.reader_current_voice)
        val currentVoice = ttsPrefs.getString("tts_voice", "alba") ?: "alba"
        currentVoiceText.text = formatVoiceName(currentVoice)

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

    private fun formatVoiceName(name: String): String {
        return name.removeSuffix(".safetensors")
            .removeSuffix("_very_fast")
            .removeSuffix("_fast")
            .removeSuffix("_brisk")
            .removeSuffix("_normal")
            .replace("_", " ")
            .split(" ")
            .joinToString(" ") { it.replaceFirstChar { char -> char.uppercase() } }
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

    private fun updateTtsVoice(baseVoiceName: String, ttsPrefs: SharedPreferences, progress: View?) {
        val speed = ttsPrefs.getString("tts_speed", "normal") ?: "normal"
        val fullVoiceName = getFullVoiceName(baseVoiceName, speed)
        val cleanBaseName = baseVoiceName.removeSuffix(".safetensors")
            .removeSuffix("_very_fast")
            .removeSuffix("_brisk")
            .removeSuffix("_fast")
            .removeSuffix("_normal")
        
        ttsPrefs.edit { putString("tts_voice", cleanBaseName) }
        
        progress?.visibility = View.VISIBLE
        
        lifecycleScope.launch {
            val languageCode = ttsPrefs.getString("tts_language", "en") ?: "en"
            val language = PocketTtsLanguage.fromCode(languageCode)
            
            val tts = PocketTtsManager.getInstance(requireContext())
            
            if (tts.isNarrating()) {
                // Trigger seamless takeover managed by fragment
                listener?.onVoiceChanged()
            } else {
                // Full restart if not active
                withContext(Dispatchers.Default) {
                    tts.restart(language, fullVoiceName)
                }
                
                // Wait for ready state - set timeout to 10s
                var timeout = 0
                while (!tts.isInitialized() && timeout < 100) {
                    delay(100)
                    timeout++
                }
            }

            progress?.visibility = View.GONE
            if (tts.isInitialized()) {
                if (!tts.isNarrating())Toast.makeText(requireContext(), "Voice loaded: ${formatVoiceName(fullVoiceName)}", Toast.LENGTH_SHORT).show()
                 else Toast.makeText(requireContext(), "Voice loaded: ${formatVoiceName(fullVoiceName)} \nNext sentence will be in the new voice", Toast.LENGTH_SHORT).show()
            } else if (!tts.isNarrating()) {
                Toast.makeText(requireContext(), "Voice loading timed out", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showVoicePickerDialog(ttsPrefs: SharedPreferences, currentVoiceText: TextView) {
        val voicesDir = File(requireContext().filesDir, "pocket_tts/voices")
        val allVoices = voicesDir.listFiles { _, name -> name.endsWith(".safetensors") }
            ?.map { it.name } ?: listOf()

        // Filter out speed variants and get unique base names
        val baseVoices = allVoices.map { 
            it.removeSuffix(".safetensors")
              .removeSuffix("_very_fast")
              .removeSuffix("_brisk")
              .removeSuffix("_fast")
              .removeSuffix("_normal")
        }.distinct().map { "$it.safetensors" }

        if (baseVoices.isEmpty()) {
            AlertDialog.Builder(requireContext())
                .setTitle("No voices found")
                .setMessage("Add voices in main Settings → Read Aloud → Choose Voice.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        // Filter voices into categories (Matching SettingsFragment)
        val malePrefixes = listOf( "alba", "bill_boerst", "caro_davy", "charles", "george", "jean", "marius", "paul", "stuart_bell")
        val femalePrefixes = listOf("anna", "azelma", "michael", "azelma", "cosette" ,"eponine","eve","jane","mary", "fantine","vera")

        val maleVoices = mutableListOf<String>()
        val femaleVoices = mutableListOf<String>()
        val customVoices = mutableListOf<String>()

        baseVoices.forEach { name ->
            val lower = name.lowercase()
            when {
                malePrefixes.any { lower.startsWith(it) } -> maleVoices.add(name)
                femalePrefixes.any { lower.startsWith(it) } -> femaleVoices.add(name)
                else -> customVoices.add(name)
            }
        }

        val dialogView = LayoutInflater.from(requireContext()).inflate(R.layout.bottom_sheet_chapters, null)
        val recyclerView = dialogView.findViewById<RecyclerView>(R.id.chapters_recycler_view)
        val title = dialogView.findViewById<TextView>(R.id.chapters_title)
        title.text = "Choose a voice"
        recyclerView.layoutManager = LinearLayoutManager(requireContext())
        
        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            private val HEADER = 0
            private val ITEM = 1
            
            private val items = mutableListOf<Pair<Int, String>>()
            
            init {
                if (maleVoices.isNotEmpty()) {
                    items.add(HEADER to "Male Voices")
                    maleVoices.sorted().forEach { items.add(ITEM to it) }
                }
                if (femaleVoices.isNotEmpty()) {
                    items.add(HEADER to "Female Voices")
                    femaleVoices.sorted().forEach { items.add(ITEM to it) }
                }
                if (customVoices.isNotEmpty()) {
                    items.add(HEADER to "Custom / Cloned Voices")
                    customVoices.sorted().forEach { items.add(ITEM to it) }
                }
            }

            override fun getItemViewType(position: Int) = items[position].first
            override fun getItemCount() = items.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                return if (viewType == HEADER) {
                    val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chapter, parent, false)
                    object : RecyclerView.ViewHolder(view) {}
                } else {
                    val view = LayoutInflater.from(parent.context).inflate(R.layout.item_voice, parent, false)
                    object : RecyclerView.ViewHolder(view) {}
                }
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val (type, value) = items[position]
                if (type == HEADER) {
                    val tv = holder.itemView.findViewById<TextView>(R.id.chapter_title)
                    tv.text = value
                    tv.setTypeface(null, android.graphics.Typeface.BOLD)
                    tv.setTextColor(requireContext().getColor(R.color.colorNeutral60))
                } else {
                    val tv = holder.itemView.findViewById<TextView>(R.id.voice_name)
                    // Hide delete button in reader settings to avoid accidental deletion
                    holder.itemView.findViewById<View>(R.id.btn_delete_voice)?.visibility = View.GONE
                    
                    tv.text = formatVoiceName(value)
                    
                    holder.itemView.setOnClickListener {
                        currentVoiceText.text = formatVoiceName(value)
                        
                        // Update voice with current speed
                        updateTtsVoice(value, ttsPrefs, view?.findViewById(R.id.progress_reader_voice_load))
                        
                        dialog.dismiss()
                    }
                }
            }
        }

        recyclerView.adapter = adapter
        dialog.show()
    }
}
