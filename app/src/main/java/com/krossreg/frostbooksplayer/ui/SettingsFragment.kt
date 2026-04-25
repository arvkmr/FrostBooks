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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import androidx.appcompat.app.AppCompatDelegate
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import com.krossreg.frostbooksplayer.core.EbookScanner

import com.example.pocket_tts_engine.PocketTtsManager
import java.io.File

class SettingsFragment : Fragment() {

    private lateinit var viewModel: SettingsViewModel
    
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            requireContext().contentResolver.takePersistableUriPermission(it, takeFlags)
            
            viewModel.setFolderPath(it.toString())
            
            // Trigger a rescan
            val database = AudioDatabase.getDatabase(requireContext())
            val repository = AudioRepository(
                database.getAudioBookDao(),
                database.getAudioFileDao(),
                database.getBookmarkDao(),
                database.getCollectionDao()
            )
            LibraryBuilderSAF(it, requireContext().applicationContext, repository)
        }
    }

    private val ebookFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            requireContext().contentResolver.takePersistableUriPermission(it, takeFlags)

            viewModel.setEbooksFolderPath(it.toString())

            // Trigger a rescan
            val database = AudioDatabase.getDatabase(requireContext())
            EbookScanner(it, requireContext().applicationContext, database.getEbookDao())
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
        ttsManager.cloneVoice(fileName)
        
        // Update voice list if needed, or just set it as current
        val voiceName = if (fileName.endsWith(".wav")) fileName.substring(0, fileName.length - 4) + ".safetensors" else fileName + ".safetensors"
        viewModel.setTtsVoice(voiceName)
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

        val database = AudioDatabase.getDatabase(requireContext())
        val repository = AudioRepository(
            database.getAudioBookDao(),
            database.getAudioFileDao(),
            database.getBookmarkDao(),
            database.getCollectionDao()
        )
        val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SettingsViewModel(repository, sharedPrefs) as T
            }
        }
        viewModel = ViewModelProvider(this, factory)[SettingsViewModel::class.java]

        setupLibrarySection(view)
        setupEbooksSection(view)
        setupPlaybackSection(view)
        setupTtsSection(view)
        setupAppearanceSection(view)
        setupResetButton(view)
        
        observeViewModel(view)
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
        }

        val currentVoiceText: TextView = view.findViewById(R.id.text_current_voice)
        viewModel.ttsVoice.observe(viewLifecycleOwner) { voice ->
            currentVoiceText.text = voice
        }
    }

    private fun setupTtsSection(view: View) {
        val sliderTemp: Slider = view.findViewById(R.id.slider_tts_temp)
        val toggleQuality: MaterialButtonToggleGroup = view.findViewById(R.id.toggle_tts_quality)
        val btnChooseVoice: Button = view.findViewById(R.id.btn_choose_voice)
        val btnCloneVoice: Button = view.findViewById(R.id.btn_clone_voice)

        viewModel.ttsTemperature.value?.let { sliderTemp.value = it }
        sliderTemp.addOnChangeListener { _, value, _ ->
            viewModel.setTtsTemperature(value)
        }

        val quality = viewModel.ttsQuality.value
        if (quality == "medium") toggleQuality.check(R.id.btn_quality_medium)
        else toggleQuality.check(R.id.btn_quality_high)

        toggleQuality.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val selectedQuality = if (checkedId == R.id.btn_quality_medium) "medium" else "high"
                viewModel.setTtsQuality(selectedQuality)
            }
        }

        btnChooseVoice.setOnClickListener {
            showVoicePickerDialog()
        }

        btnCloneVoice.setOnClickListener {
            wavPicker.launch(arrayOf("audio/wav", "audio/x-wav"))
        }
    }

    private fun showVoicePickerDialog() {
        val voicesDir = File(requireContext().filesDir, "pocket_tts/voices")
        val voices = voicesDir.listFiles { _, name -> name.endsWith(".safetensors") }
            ?.map { it.name }?.toTypedArray() ?: arrayOf()

        if (voices.isEmpty()) {
            AlertDialog.Builder(requireContext())
                .setTitle("No voices found")
                .setMessage("Please clone a voice first or check the voices directory.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        AlertDialog.Builder(requireContext())
            .setTitle("Choose a voice")
            .setItems(voices) { _, which ->
                val selectedVoice = voices[which]
                viewModel.setTtsVoice(selectedVoice)
                testVoice(selectedVoice)
            }
            .show()
    }

    private fun testVoice(voiceName: String) {
        val ttsManager = PocketTtsManager.getInstance(requireContext())
        val quality = viewModel.ttsQuality.value ?: "medium"
        val temp = viewModel.ttsTemperature.value ?: 0.7f
        
        // Re-start engine with selected voice and quality
        ttsManager.start(voiceName, quality)
        ttsManager.speak("Testing the new voice. How do I sound?", temp)
    }

    private fun setupLibrarySection(view: View) {
        val btnSync: Button = view.findViewById(R.id.btn_sync)
        val btnChangeFolder: Button = view.findViewById(R.id.btn_change_folder)
        val switchRemoveMissing: SwitchMaterial = view.findViewById(R.id.switch_remove_missing)
        val switchCreateCollections: SwitchMaterial = view.findViewById(R.id.switch_create_collections)
        val toggleCollectionArt: MaterialButtonToggleGroup = view.findViewById(R.id.toggle_collection_art)

        val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

        btnSync.setOnClickListener {
            val path = sharedPrefs.getString(getString(R.string.books_directory), "")
            if (!path.isNullOrEmpty()) {
                val database = AudioDatabase.getDatabase(requireContext())
                val repository = AudioRepository(
                    database.getAudioBookDao(),
                    database.getAudioFileDao(),
                    database.getBookmarkDao(),
                    database.getCollectionDao()
                )
                LibraryBuilderSAF(Uri.parse(path), requireContext().applicationContext, repository)
                viewModel.updateBookCount()
            }
        }

        btnChangeFolder.setOnClickListener {
            folderPicker.launch(null)
        }

        switchRemoveMissing.isChecked = sharedPrefs.getBoolean("remove_missing", true)
        switchRemoveMissing.setOnCheckedChangeListener { _, isChecked ->
            sharedPrefs.edit { putBoolean("remove_missing", isChecked) }
        }

        switchCreateCollections.isChecked = sharedPrefs.getBoolean("create_collections", true)
        switchCreateCollections.setOnCheckedChangeListener { _, isChecked ->
            sharedPrefs.edit { putBoolean("create_collections", isChecked) }
        }

        val artMode = sharedPrefs.getString("collection_art_mode", "grid")
        when (artMode) {
            "grid" -> toggleCollectionArt.check(R.id.btn_art_grid)
            "first" -> toggleCollectionArt.check(R.id.btn_art_first)
            "initials" -> toggleCollectionArt.check(R.id.btn_art_initials)
        }
        
        toggleCollectionArt.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val mode = when (checkedId) {
                    R.id.btn_art_grid -> "grid"
                    R.id.btn_art_first -> "first"
                    R.id.btn_art_initials -> "initials"
                    else -> "grid"
                }
                sharedPrefs.edit { putString("collection_art_mode", mode) }
            }
        }
    }

    private fun setupEbooksSection(view: View) {
        val btnSyncEbooks: Button = view.findViewById(R.id.btn_sync_ebooks)
        val btnChangeEbooksFolder: Button = view.findViewById(R.id.btn_change_ebooks_folder)
        
        val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

        btnSyncEbooks.setOnClickListener {
            val path = sharedPrefs.getString("ebooks_directory", "")
            if (!path.isNullOrEmpty()) {
                val database = AudioDatabase.getDatabase(requireContext())
                EbookScanner(Uri.parse(path), requireContext().applicationContext, database.getEbookDao())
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
        
        val switchSkipSilence: SwitchMaterial = view.findViewById(R.id.switch_skip_silence)
        val switchFadeOut: SwitchMaterial = view.findViewById(R.id.switch_fade_out)
        val switchPageSync: SwitchMaterial = view.findViewById(R.id.switch_page_sync)

        val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

        // Forward
        val forwardVal = sharedPrefs.getInt("skip_forward", 30)
        sliderForward.value = forwardVal.toFloat()
        textForward.text = "${forwardVal}s"
        sliderForward.addOnChangeListener { _, value, _ ->
            val v = value.toInt()
            textForward.text = "${v}s"
            sharedPrefs.edit { putInt("skip_forward", v) }
        }

        // Backward
        val backwardVal = sharedPrefs.getInt("skip_backward", 15)
        sliderBackward.value = backwardVal.toFloat()
        textBackward.text = "${backwardVal}s"
        sliderBackward.addOnChangeListener { _, value, _ ->
            val v = value.toInt()
            textBackward.text = "${v}s"
            sharedPrefs.edit { putInt("skip_backward", v) }
        }

        // Speed
        val speedVal = sharedPrefs.getFloat("default_speed", 1.0f)
        sliderSpeed.value = speedVal
        textSpeed.text = "%.1fx".format(speedVal)
        sliderSpeed.addOnChangeListener { _, value, _ ->
            textSpeed.text = "%.1fx".format(value)
            sharedPrefs.edit { putFloat("default_speed", value) }
        }

        switchSkipSilence.isChecked = sharedPrefs.getBoolean("skip_silence", false)
        switchSkipSilence.setOnCheckedChangeListener { _, isChecked ->
            sharedPrefs.edit { putBoolean("skip_silence", isChecked) }
        }

        switchFadeOut.isChecked = sharedPrefs.getBoolean("fade_out", true)
        switchFadeOut.setOnCheckedChangeListener { _, isChecked ->
            sharedPrefs.edit { putBoolean("fade_out", isChecked) }
        }

        switchPageSync.isChecked = sharedPrefs.getBoolean("page_sync", false)
        switchPageSync.setOnCheckedChangeListener { _, isChecked ->
            sharedPrefs.edit { putBoolean("page_sync", isChecked) }
        }
    }

    private fun setupAppearanceSection(view: View) {
        val toggleTheme: MaterialButtonToggleGroup = view.findViewById(R.id.toggle_theme)
        val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

        val theme = sharedPrefs.getString("app_theme", "system")
        when (theme) {
            "system" -> toggleTheme.check(R.id.btn_theme_system)
            "light" -> toggleTheme.check(R.id.btn_theme_light)
            "dark" -> toggleTheme.check(R.id.btn_theme_dark)
        }

        toggleTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val selectedTheme = when (checkedId) {
                    R.id.btn_theme_system -> "system"
                    R.id.btn_theme_light -> "light"
                    R.id.btn_theme_dark -> "dark"
                    else -> "system"
                }
                sharedPrefs.edit { putString("app_theme", selectedTheme) }
                
                when (selectedTheme) {
                    "light" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
                    "dark" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
                    "system" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
                }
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
