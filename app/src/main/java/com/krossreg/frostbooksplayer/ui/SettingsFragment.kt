package com.krossreg.frostbooksplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import androidx.appcompat.app.AppCompatDelegate
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import com.krossreg.frostbooksplayer.core.EbookScanner
import com.krossreg.frostbooksplayer.core.ScanState

import com.example.pocket_tts_engine.PocketTtsManager
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.krossreg.frostbooksplayer.PocketTtsAssetManager
import com.krossreg.frostbooksplayer.cloning.AudiobookVoiceSourceActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.asLiveData
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import android.widget.Toast
import javax.inject.Inject

@AndroidEntryPoint
class SettingsFragment : Fragment() {

    private val viewModel: SettingsViewModel by viewModels()
    @Inject lateinit var repository: AudioRepository
    @Inject lateinit var ebookDao: com.krossreg.frostbooksplayer.core.db.EbookDao
    private lateinit var assetManager: PocketTtsAssetManager
    
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            requireContext().contentResolver.takePersistableUriPermission(it, takeFlags)
            
            viewModel.setFolderPath(it.toString())
            LibraryBuilderSAF(it, requireContext().applicationContext, repository).scanAsync()
        }
    }

    private val ebookFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            requireContext().contentResolver.takePersistableUriPermission(it, takeFlags)

            viewModel.setEbooksFolderPath(it.toString())
            EbookScanner(it, requireContext().applicationContext, ebookDao).scanAsync()
        }
    }

    private val wavPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            cloneVoiceFromUri(it)
        }
    }

    private fun cloneVoiceFromUri(uri: Uri) {
        val context = requireContext()
        val voicesDir = File(context.filesDir, "pocket_tts/voices")
        if (!voicesDir.exists()) voicesDir.mkdirs()
        
        val fileName = getFileName(uri) ?: "cloned_voice.wav"
        val destFile = File(voicesDir, fileName)
        
        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        
        val ttsManager = PocketTtsManager.getInstance(context)
        lifecycleScope.launch {
            ttsManager.cloneVoice(fileName)
            
            // Update voice list if needed, or just set it as current
            val voiceName = if (fileName.endsWith(".wav")) fileName.substring(0, fileName.length - 4) + ".safetensors" else fileName + ".safetensors"
            viewModel.setTtsVoice(voiceName)
        }
    }

    private fun getFileName(uri: Uri): String? {
        var name: String? = null
        val cursor = requireContext().contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val index = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (index != -1) name = it.getString(index)
            }
        }
        return name
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.settings_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        assetManager = PocketTtsAssetManager(requireContext())

        setupLibrarySection(view)
        setupEbooksSection(view)
        setupPlaybackSection(view)
        setupTtsSection(view)
        setupAppearanceSection(view)
        setupResetButton(view)
        
        observeViewModel(view)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshTtsSettings()
    }

    private fun observeViewModel(view: View) {
        val folderPathText: TextView = view.findViewById(R.id.folder_path)
        val bookCountText: TextView = view.findViewById(R.id.book_count)
        
        viewModel.folderPath.observe(viewLifecycleOwner) { path ->
            folderPathText.text = if (path.startsWith("content://")) {
                Uri.parse(path).lastPathSegment ?: "Audiobooks"
            } else {
                path
            }
        }
        
        viewModel.bookCount.observe(viewLifecycleOwner) { count ->
            bookCountText.text = count.toString()
        }

        val ebookFolderPathText: TextView = view.findViewById(R.id.ebooks_folder_path)
        viewModel.ebooksFolderPath.observe(viewLifecycleOwner) { path ->
            ebookFolderPathText.text = if (path.startsWith("content://")) {
                Uri.parse(path).lastPathSegment ?: "Ebooks"
            } else {
                path
            }
        }

        val ttsTempVal: TextView = view.findViewById(R.id.tts_temp_val)
        viewModel.ttsTemperature.observe(viewLifecycleOwner) { temp ->
            ttsTempVal.text = "%.1f".format(temp)
            val sliderTemp: Slider? = view.findViewById(R.id.slider_tts_temp)
            sliderTemp?.let {
                val stepSize = it.stepSize
                if (stepSize > 0) {
                    val steps = Math.round((temp - it.valueFrom) / stepSize)
                    it.value = (it.valueFrom + steps * stepSize).coerceIn(it.valueFrom, it.valueTo)
                } else {
                    it.value = temp.coerceIn(it.valueFrom, it.valueTo)
                }
            }
        }


        val currentVoiceText: TextView = view.findViewById(R.id.text_current_voice)
        viewModel.ttsVoice.observe(viewLifecycleOwner) { voice ->
            currentVoiceText.text = formatVoiceName(voice)
        }

        val currentLanguageText: TextView = view.findViewById(R.id.text_current_language)
        viewModel.ttsLanguage.observe(viewLifecycleOwner) { code ->
            val language = PocketTtsLanguage.fromCode(code)
            currentLanguageText.text = language.name.lowercase().replaceFirstChar { it.uppercase() }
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

    private fun setupTtsSection(view: View) {
        val sliderTemp: Slider = view.findViewById(R.id.slider_tts_temp)
        val btnChooseVoice: Button = view.findViewById(R.id.btn_choose_voice)
        val btnCloneVoice: Button = view.findViewById(R.id.btn_clone_voice)
        val btnChooseLanguage: Button = view.findViewById(R.id.btn_choose_language)

        viewModel.ttsTemperature.value?.let { sliderTemp.value = it }
        sliderTemp.addOnChangeListener { _, value, _ ->
            viewModel.setTtsTemperature(value)
        }

        btnChooseVoice.setOnClickListener {
            showVoicePickerDialog()
        }

        btnCloneVoice.setOnClickListener {
            wavPicker.launch(arrayOf("audio/wav", "audio/x-wav"))
        }

        btnChooseLanguage.setOnClickListener {
            showLanguagePickerDialog()
        }

        val btnCloneVoiceFromAudiobook: Button = view.findViewById(R.id.btn_clone_voice_from_audiobook)
        btnCloneVoiceFromAudiobook.setOnClickListener {
            startActivity(AudiobookVoiceSourceActivity.createIntent(requireContext()))
        }
    }

    private fun showVoicePickerDialog() {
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
                .setTitle(R.string.tts_no_voices_title)
                .setMessage(R.string.tts_no_voices_message)
                .setPositiveButton(R.string.btn_ok, null)
                .show()
            return
        }

        // Filter voices into categories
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
        recyclerView.layoutManager = LinearLayoutManager(requireContext())
        
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.tts_choose_voice_title)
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
                    val btnDelete = holder.itemView.findViewById<View>(R.id.btn_delete_voice)
                    
                    val formattedName = formatVoiceName(value)
                    
                    tv.text = formattedName
                    
                    holder.itemView.setOnClickListener {
                        val cleanBaseName = value.removeSuffix(".safetensors")
                            .removeSuffix("_very_fast")
                            .removeSuffix("_fast")
                            .removeSuffix("_brisk")
                            .removeSuffix("_normal")
                        
                        viewModel.setTtsVoice(cleanBaseName)
                        testVoice(cleanBaseName)
                        dialog.dismiss()
                    }

                    btnDelete.setOnClickListener {
                        AlertDialog.Builder(requireContext())
                            .setTitle("Delete Voice?")
                            .setMessage("Are you sure you want to delete '$formattedName'?")
                            .setPositiveButton("Delete") { _, _ ->
                                val baseName = value.removeSuffix(".safetensors")
                                    .removeSuffix("_very_fast")
                                    .removeSuffix("_fast")
                                    .removeSuffix("_brisk")
                                    .removeSuffix("_normal")
                                val extensionsToDelete = listOf(".safetensors", "_normal.safetensors", "_fast.safetensors", "_brisk.safetensors", "_very_fast.safetensors", ".wav")
                                extensionsToDelete.forEach { ext ->
                                    File(voicesDir, "$baseName$ext").delete()
                                }
                                showVoicePickerDialog() // Refresh
                                dialog.dismiss()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
            }
        }

        recyclerView.adapter = adapter
        dialog.show()
    }

    private fun showLanguagePickerDialog() {
        val languages = PocketTtsLanguage.values()
        val languageNames = languages.map { it.name.lowercase().replaceFirstChar { char -> char.uppercase() } }.toTypedArray()

        AlertDialog.Builder(requireContext())
            .setTitle(R.string.tts_choose_language_title)
            .setItems(languageNames) { _, which ->
                val selectedLanguage = languages[which]
                if (assetManager.areAssetsDownloaded(selectedLanguage)) {
                    viewModel.setTtsLanguage(selectedLanguage.code)
                } else {
                    AlertDialog.Builder(requireContext())
                        .setTitle(R.string.tts_download_assets_title)
                        .setMessage(getString(R.string.tts_download_assets_message, languageNames[which]))
                        .setPositiveButton(R.string.dialog_download) { _, _ ->
                            downloadLanguageAssets(selectedLanguage)
                        }
                        .setNegativeButton(R.string.btn_cancel, null)
                        .show()
                }
            }
            .show()
    }

    private fun downloadLanguageAssets(language: PocketTtsLanguage) {
        val dialogView = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_download_progress, null)
        val progressBar = dialogView.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.download_progress)
        val statusText = dialogView.findViewById<TextView>(R.id.download_status)
        val fileInfoText = dialogView.findViewById<TextView>(R.id.file_info)

        val progressDialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.tts_downloading_assets_title)
            .setView(dialogView)
            .setCancelable(false)
            .create()

        progressDialog.show()

        lifecycleScope.launch {
            assetManager.downloadAssets(language, object : PocketTtsAssetManager.ProgressListener {
                override fun onProgress(fileName: String, progress: Int, totalFiles: Int, currentFileIndex: Int) {
                    requireActivity().runOnUiThread {
                        progressBar.progress = progress
                        statusText.text = getString(R.string.tts_download_progress, currentFileIndex, totalFiles)
                        fileInfoText.text = fileName
                    }
                }

                override fun onAllCompleted() {
                    requireActivity().runOnUiThread {
                        progressDialog.dismiss()
                        viewModel.setTtsLanguage(language.code)
                        AlertDialog.Builder(requireContext())
                            .setTitle(R.string.tts_download_complete_title)
                            .setMessage(getString(R.string.tts_download_complete_message, language.name))
                            .setPositiveButton(R.string.btn_ok, null)
                            .show()
                    }
                }

                override fun onError(fileName: String, e: Exception) {
                    requireActivity().runOnUiThread {
                        progressDialog.dismiss()
                        AlertDialog.Builder(requireContext())
                            .setTitle(R.string.tts_download_failed_title)
                            .setMessage(getString(R.string.tts_download_failed_message, fileName, e.message ?: ""))
                            .setPositiveButton(R.string.dialog_retry) { _, _ ->
                                downloadLanguageAssets(language)
                            }
                            .setNegativeButton(R.string.btn_cancel, null)
                            .show()
                    }
                }
            })
        }
    }

    private fun testVoice(voiceName: String) {
        val language = PocketTtsLanguage.fromCode(viewModel.ttsLanguage.value ?: "en")
        if (!assetManager.areAssetsDownloaded(language)) {
            AlertDialog.Builder(requireContext())
                .setTitle("Assets Missing")
                .setMessage("Assets for ${language.name} are missing. Please download them from the language picker.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        val voiceLoadProgress: View = view?.findViewById(R.id.progress_voice_load) ?: return
        voiceLoadProgress.visibility = View.VISIBLE
        
        lifecycleScope.launch {
            val ttsManager = PocketTtsManager.getInstance(requireContext())
            val temp = viewModel.ttsTemperature.value ?: 0.7f
            
            // In main settings, we use _normal for testing if not specified
            val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val speed = sharedPrefs.getString("tts_speed", "normal") ?: "normal"
            val suffix = when (speed) {
                "fast" -> "_fast"
                "brisk" -> "_brisk"
                "turbo" -> "_very_fast"
                else -> "_normal"
            }
            val cleanBaseName = voiceName.removeSuffix(".safetensors")
                .removeSuffix("_very_fast")
                .removeSuffix("_fast")
                .removeSuffix("_normal")
                .removeSuffix("_brisk")

            val voicesDir = File(requireContext().filesDir, "pocket_tts/voices")
            val suffixedName = "$cleanBaseName$suffix.safetensors"
            val fullVoiceName = if (File(voicesDir, suffixedName).exists()) suffixedName else "$cleanBaseName.safetensors"

            withContext(Dispatchers.Default) {
                ttsManager.restart(language, fullVoiceName, null)
            }
            
            // Wait for engine to be ready
            var timeout = 0
            while (!ttsManager.isInitialized() && timeout < 100) {
                delay(100)
                timeout++
            }

            voiceLoadProgress.visibility = View.GONE
            
            if (ttsManager.isInitialized()) {
                Toast.makeText(requireContext(), "Voice loaded: ${voiceName.removeSuffix(".safetensors")}", Toast.LENGTH_SHORT).show()
                ttsManager.speak("This is a test of the selected voice.", temp, 8)
            } else {
                Toast.makeText(requireContext(), "Voice loading timed out", Toast.LENGTH_SHORT).show()
            }
        }
    }


    private fun setupLibrarySection(view: View) {
        val btnSync: Button = view.findViewById(R.id.btn_sync)
        val progressSync: View = view.findViewById(R.id.progress_sync)
        val btnChangeFolder: Button = view.findViewById(R.id.btn_change_folder)
        val switchRemoveMissing: SwitchMaterial = view.findViewById(R.id.switch_remove_missing)

        val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

        btnSync.setOnClickListener {
            val path = sharedPrefs.getString(getString(R.string.pref_key_books_directory), "")
            if (!path.isNullOrEmpty()) {
                // Scan runs fire-and-forget; the app-wide scan bar (in
                // MainActivity) shows progress and the completion snackbar/toast
                // is posted from there. Here we only disable the button while
                // scanning (driven by the isScanning observer below).
                LibraryBuilderSAF(Uri.parse(path), requireContext().applicationContext, repository).scanAsync()
            }
        }

        // Disable the sync button while a scan is running, and refresh the
        // displayed book count once it finishes. The progress indicator itself
        // is the unified bar in MainActivity; the local progressSync is unused.
        ScanState.isScanning.asLiveData().observe(viewLifecycleOwner) { scanning ->
            btnSync.isEnabled = !scanning
            progressSync.visibility = View.GONE
            if (!scanning) viewModel.updateBookCount()
        }

        btnChangeFolder.setOnClickListener {
            folderPicker.launch(null)
        }

        switchRemoveMissing.isChecked = sharedPrefs.getBoolean("remove_missing", true)
        switchRemoveMissing.setOnCheckedChangeListener { _, isChecked ->
            sharedPrefs.edit { putBoolean("remove_missing", isChecked) }
        }
    }

    private fun setupEbooksSection(view: View) {
        val btnSyncEbooks: Button = view.findViewById(R.id.btn_sync_ebooks)
        val progressEbooks: View = view.findViewById(R.id.progress_sync_ebooks)
        val btnChangeEbooksFolder: Button = view.findViewById(R.id.btn_change_ebooks_folder)
        
        val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

        btnSyncEbooks.setOnClickListener {
            val path = sharedPrefs.getString("ebooks_directory", "")
            if (!path.isNullOrEmpty()) {
                btnSyncEbooks.isEnabled = false

                lifecycleScope.launch(Dispatchers.IO) {
                    val added = EbookScanner(Uri.parse(path), requireContext().applicationContext, ebookDao).scan()
                    withContext(Dispatchers.Main) {
                        btnSyncEbooks.isEnabled = true
                        val msg = if (added > 0) "Ebook sync: $added added" else "Ebook sync complete"
                        Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        btnChangeEbooksFolder.setOnClickListener {
            ebookFolderPicker.launch(null)
        }
    }

    private fun setupPlaybackSection(view: View) {
        val sliderForward: Slider = view.findViewById(R.id.slider_skip_forward)
        val textForward: TextView = view.findViewById(R.id.skip_forward_val)
        val sliderBackward: Slider = view.findViewById(R.id.slider_skip_backward)
        val textBackward: TextView = view.findViewById(R.id.skip_backward_val)
        val sliderSpeed: Slider = view.findViewById(R.id.slider_default_speed)
        val textSpeed: TextView = view.findViewById(R.id.default_speed_val)
        val switchFadeOut: SwitchMaterial = view.findViewById(R.id.switch_fade_out)

        val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

        val forwardVal = sharedPrefs.getInt("skip_forward", 30)
        sliderForward.value = forwardVal.toFloat().coerceIn(sliderForward.valueFrom, sliderForward.valueTo)
        textForward.text = "${forwardVal}s"
        sliderForward.addOnChangeListener { _, value, _ ->
            val v = value.toInt()
            textForward.text = "${v}s"
            sharedPrefs.edit { putInt("skip_forward", v) }
        }

        val backwardVal = sharedPrefs.getInt("skip_backward", 15)
        sliderBackward.value = backwardVal.toFloat().coerceIn(sliderBackward.valueFrom, sliderBackward.valueTo)
        textBackward.text = "${backwardVal}s"
        sliderBackward.addOnChangeListener { _, value, _ ->
            val v = value.toInt()
            textBackward.text = "${v}s"
            sharedPrefs.edit { putInt("skip_backward", v) }
        }

        val speedVal = sharedPrefs.getFloat("default_speed", 1.0f)
        val stepSize = sliderSpeed.stepSize
        if (stepSize > 0) {
            val steps = Math.round((speedVal - sliderSpeed.valueFrom) / stepSize)
            sliderSpeed.value = (sliderSpeed.valueFrom + steps * stepSize).coerceIn(sliderSpeed.valueFrom, sliderSpeed.valueTo)
        } else {
            sliderSpeed.value = speedVal.coerceIn(sliderSpeed.valueFrom, sliderSpeed.valueTo)
        }
        textSpeed.text = "%.1fx".format(speedVal)
        sliderSpeed.addOnChangeListener { _, value, _ ->
            textSpeed.text = "%.1fx".format(value)
            sharedPrefs.edit { putFloat("default_speed", value) }
        }

        switchFadeOut.isChecked = sharedPrefs.getBoolean("sleep_timer_fade", true)
        switchFadeOut.setOnCheckedChangeListener { _, isChecked ->
            sharedPrefs.edit { putBoolean("sleep_timer_fade", isChecked) }
        }
    }

    private fun setupAppearanceSection(view: View) {
        val toggleTheme: MaterialButtonToggleGroup = view.findViewById(R.id.toggle_theme)
        val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

        // Cover style: single cover vs. multi-cover grid for collection & author tiles.
        val toggleCoverStyle: MaterialButtonToggleGroup = view.findViewById(R.id.toggle_cover_style)
        when (sharedPrefs.getString("cover_style", "grid")) {
            "single" -> toggleCoverStyle.check(R.id.btn_cover_single)
            else -> toggleCoverStyle.check(R.id.btn_cover_grid)
        }
        toggleCoverStyle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val style = if (checkedId == R.id.btn_cover_single) "single" else "grid"
                sharedPrefs.edit { putString("cover_style", style) }
            }
        }

        val theme = sharedPrefs.getString("app_theme", "system")
        when (theme) {
            "system" -> toggleTheme.check(R.id.btn_theme_system)
            "light" -> toggleTheme.check(R.id.btn_theme_light)
            "dark" -> toggleTheme.check(R.id.btn_theme_dark)
            "eink" -> toggleTheme.check(R.id.btn_theme_eink)
        }

        toggleTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val selectedTheme = when (checkedId) {
                    R.id.btn_theme_system -> "system"
                    R.id.btn_theme_light -> "light"
                    R.id.btn_theme_dark -> "dark"
                    R.id.btn_theme_eink -> "eink"
                    else -> "system"
                }
                sharedPrefs.edit { putString("app_theme", selectedTheme) }
                
                when (selectedTheme) {
                    "light" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
                    "dark" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
                    "eink" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
                    "system" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
                }
                
                // Theme change might require activity recreate to apply theme-based icons immediately
                requireActivity().recreate()
            }
        }
    }

    private fun setupResetButton(view: View) {
        val btnReset: Button = view.findViewById(R.id.btn_reset_data)
        btnReset.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle("Reset all app data?")
                .setMessage("This will remove all books, collections, statistics, and settings. Your audio files will not be deleted.")
                .setPositiveButton("Reset") { _, _ ->
                    viewModel.resetAllData(requireContext()) {
                        requireActivity().finish()
                        val intent = requireActivity().packageManager.getLaunchIntentForPackage(requireActivity().packageName)
                        intent?.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        intent?.let { startActivity(it) }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }
}
