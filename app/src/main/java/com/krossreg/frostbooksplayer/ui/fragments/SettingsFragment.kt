package com.krossreg.frostbooksplayer.ui.fragments

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.asLiveData
import androidx.lifecycle.lifecycleScope
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.krossreg.frostbooksplayer.BuildConfig
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.cloning.AudiobookVoiceSourceActivity
import com.krossreg.frostbooksplayer.cloning.VoiceCloningConsent
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.AutomaticChapterManager
import com.krossreg.frostbooksplayer.core.CoverArtBackfill
import com.krossreg.frostbooksplayer.core.EbookScanner
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import com.krossreg.frostbooksplayer.core.LibraryOrganizerService
import com.krossreg.frostbooksplayer.core.ReadingSyncLog
import com.krossreg.frostbooksplayer.core.ScanState
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.voice.Voice
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import com.krossreg.frostbooksplayer.core.voice.VoiceManager
import com.krossreg.frostbooksplayer.core.voice.VoicePickerDialog
import com.krossreg.frostbooksplayer.core.tts.TtsNarrationManager
import com.krossreg.frostbooksplayer.goodreads.GoodreadsLoginActivity
import com.krossreg.frostbooksplayer.goodreads.GoodreadsSyncCoordinator
import com.krossreg.frostbooksplayer.premium.PremiumEntitlementManager
import com.krossreg.frostbooksplayer.storygraph.StoryGraphLoginActivity
import com.krossreg.frostbooksplayer.storygraph.StoryGraphSyncCoordinator
import com.krossreg.frostbooksplayer.ui.SettingsViewModel
import com.krossreg.frostbooksplayer.ui.PrivacyPolicyActivity
import com.krossreg.frostbooksplayer.ui.TtsPreparationDialog
import com.krossreg.frostbooksplayer.ui.theme.AppThemeMode
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import com.krossreg.tts.api.TtsAccelerator
import com.krossreg.tts.api.TtsEngineId
import com.krossreg.tts.qwen.QwenDebugOptions

@AndroidEntryPoint
class SettingsFragment : Fragment() {

    private val viewModel: SettingsViewModel by viewModels()
    @Inject
    lateinit var repository: AudioRepository
    @Inject
    lateinit var ebookDao: EbookDao
    @Inject
    lateinit var storyGraphSyncCoordinator: StoryGraphSyncCoordinator
    @Inject
    lateinit var goodreadsSyncCoordinator: GoodreadsSyncCoordinator
    @Inject
    lateinit var audioBookPlayer: AudioBookPlayer
    private lateinit var voiceManager: VoiceManager
    private lateinit var premium: PremiumEntitlementManager
    private var suppressEngineToggle = false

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

    private val storyGraphLogin = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            lifecycleScope.launch {
                storyGraphSyncCoordinator.connected()
                updateStoryGraphUi(requireView())
                Toast.makeText(requireContext(), "StoryGraph connected", Toast.LENGTH_SHORT).show()
                // WebView login creates a second activity. Recreate the host once it closes
                // so all fragment resources resolve against the saved FrostBooks theme again.
                restoreThemeAfterStoryGraphLogin()
            }
        }
    }

    private val goodreadsLogin = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            lifecycleScope.launch {
                goodreadsSyncCoordinator.connected()
                updateGoodreadsUi(requireView())
                Toast.makeText(requireContext(), "Goodreads connected", Toast.LENGTH_SHORT).show()
                restoreThemeAfterStoryGraphLogin()
            }
        }
    }

    private fun cloneVoiceFromUri(uri: Uri) {
        if (!VoiceCloningConsent.hasAccepted(requireContext())) {
            VoiceCloningConsent.requestAcceptance(
                context = requireContext(),
                onAccepted = { cloneVoiceFromUri(uri) },
            )
            return
        }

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

        val preparationDialog = TtsPreparationDialog(context)
        preparationDialog.show()
        lifecycleScope.launch {
            try {
                val baseName = destFile.nameWithoutExtension
                val preparedVoice = TtsNarrationManager.getInstance(context).prepareSelectedVoice(
                    baseName,
                    "normal",
                    preparationDialog.listener,
                ).getOrNull()
                if (preparedVoice != null) {
                    viewModel.setTtsVoice(baseName)
                } else {
                    Toast.makeText(context, R.string.tts_generation_failed, Toast.LENGTH_SHORT).show()
                }
            } finally {
                preparationDialog.dismiss()
            }
        }
    }

    private fun getFileName(uri: Uri): String? {
        var name: String? = null
        val cursor = requireContext().contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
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

        voiceManager = VoiceManager(requireContext())
        premium = PremiumEntitlementManager.Companion.get(requireContext())
        premium.refresh()

        setupPremiumSection(view)
        setupLibrarySection(view)
        setupEbooksSection(view)
        setupStoryGraphSection(view)
        setupGoodreadsSection(view)
        setupPlaybackSection(view)
        setupTtsSection(view)
        setupAppearanceSection(view)
        setupDebugSection(view)
        setupPrivacySection(view)
        setupResetButton(view)

        observeViewModel(view)
    }

    private fun setupDebugSection(view: View) {
        val rebuildButton = view.findViewById<Button>(R.id.btn_debug_rebuild_covers)
        rebuildButton.visibility = if (BuildConfig.DEBUG) View.VISIBLE else View.GONE
        rebuildButton.setOnClickListener {
            rebuildButton.isEnabled = false
            rebuildButton.text = getString(R.string.debug_rebuilding_covers)
            lifecycleScope.launch {
                val result = CoverArtBackfill.run(
                    requireContext().applicationContext,
                    AudioDatabase.Companion.getDatabase(requireContext()),
                    overwrite = true,
                )
                if (!isAdded) return@launch
                rebuildButton.isEnabled = true
                rebuildButton.text = getString(R.string.debug_rebuild_covers)
                Toast.makeText(
                    requireContext(),
                    getString(
                        R.string.debug_rebuild_covers_result,
                        result.regenerated,
                        result.skipped,
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }

        val qwenContainer = view.findViewById<View>(R.id.debug_qwen_mtp_container)
        val qwenProfileButton = view.findViewById<Button>(R.id.btn_debug_qwen_mtp_profile)
        qwenContainer.visibility = if (BuildConfig.DEBUG) View.VISIBLE else View.GONE

        fun refreshQwenProfileLabel() {
            val selected = QwenDebugOptions.selectedMtpProfile(requireContext())
            qwenProfileButton.text = getString(
                R.string.debug_qwen_mtp_profile_value,
                selected.displayName,
            )
        }
        refreshQwenProfileLabel()
        qwenProfileButton.setOnClickListener {
            val profiles = QwenDebugOptions.mtpProfiles
            val selected = QwenDebugOptions.selectedMtpProfile(requireContext())
            val labels = profiles.map { profile ->
                val availability = if (QwenDebugOptions.isInstalled(requireContext(), profile)) {
                    profile.detail
                } else {
                    "${profile.detail} · model not installed"
                }
                "${profile.displayName}\n$availability"
            }.toTypedArray()
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.debug_qwen_mtp_profile_title)
                .setSingleChoiceItems(labels, profiles.indexOf(selected)) { dialog, which ->
                    val profile = profiles[which]
                    if (!QwenDebugOptions.isInstalled(requireContext(), profile)) {
                        Toast.makeText(
                            requireContext(),
                            R.string.debug_qwen_model_not_installed,
                            Toast.LENGTH_LONG,
                        ).show()
                        return@setSingleChoiceItems
                    }
                    QwenDebugOptions.setMtpProfile(requireContext(), profile)
                    TtsNarrationManager.getInstance(requireContext()).reloadQwenForDebugProfile()
                    refreshQwenProfileLabel()
                    Toast.makeText(
                        requireContext(),
                        R.string.debug_qwen_profile_applies_next_narration,
                        Toast.LENGTH_LONG,
                    ).show()
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        // Native Code Predictor worker count (j1 sequential vs j2 split) for
        // the native_i8_sdot profile benchmark comparison.
        val nativeThreadsButton = view.findViewById<Button>(R.id.btn_debug_qwen_native_threads)
        fun refreshNativeThreadsLabel() {
            nativeThreadsButton.text = getString(
                R.string.debug_qwen_native_threads_value,
                QwenDebugOptions.selectedNativeMtpThreads(requireContext()),
            )
        }
        refreshNativeThreadsLabel()
        nativeThreadsButton.setOnClickListener {
            val options = arrayOf(
                "j1 · sequential baseline\nOne thread; no worker split",
                "j2 · persistent worker split\nMatvec rows split across the inference thread and one persistent worker",
            )
            val selected = QwenDebugOptions.selectedNativeMtpThreads(requireContext()) - 1
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.debug_qwen_native_threads_title)
                .setSingleChoiceItems(options, selected) { dialog, which ->
                    QwenDebugOptions.setNativeMtpThreads(requireContext(), which + 1)
                    TtsNarrationManager.getInstance(requireContext()).reloadQwenForDebugProfile()
                    refreshNativeThreadsLabel()
                    Toast.makeText(
                        requireContext(),
                        R.string.debug_qwen_profile_applies_next_narration,
                        Toast.LENGTH_LONG,
                    ).show()
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        // Diagnostic CPU pinning for the native Code Predictor threads
        // (j2 split-regression experiment: pin caller and worker to
        // comparable performance cores, then compare the per-thread
        // compute times in the QWEN_RTF log).
        val nativePinButton = view.findViewById<Button>(R.id.btn_debug_qwen_native_pin)
        fun refreshNativePinLabel() {
            val pin = QwenDebugOptions.selectedNativeMtpPin(requireContext())
            val label = if (pin.first < 0 && pin.second < 0) "off" else "${pin.first},${pin.second}"
            nativePinButton.text = getString(R.string.debug_qwen_native_pin_value, label)
        }
        refreshNativePinLabel()
        nativePinButton.setOnClickListener {
            val input = android.widget.EditText(requireContext()).apply {
                hint = "main,worker (e.g. 5,6; empty = off)"
                val pin = QwenDebugOptions.selectedNativeMtpPin(requireContext())
                if (pin.first >= 0 || pin.second >= 0) setText("${pin.first},${pin.second}")
            }
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.debug_qwen_native_pin_title)
                .setMessage(R.string.debug_qwen_native_pin_description)
                .setView(input)
                .setPositiveButton(android.R.string.ok) { dialog, _ ->
                    val parts = input.text.toString()
                        .split(",").mapNotNull { it.trim().toIntOrNull() }
                    if (parts.size == 2) {
                        QwenDebugOptions.setNativeMtpPin(requireContext(), parts[0], parts[1])
                    } else {
                        QwenDebugOptions.setNativeMtpPin(requireContext(), -1, -1)
                    }
                    TtsNarrationManager.getInstance(requireContext()).reloadQwenForDebugProfile()
                    refreshNativePinLabel()
                    Toast.makeText(
                        requireContext(),
                        R.string.debug_qwen_profile_applies_next_narration,
                        Toast.LENGTH_LONG,
                    ).show()
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun setupPremiumSection(view: View) {
        val status = view.findViewById<TextView>(R.id.premium_status)
        val button = view.findViewById<Button>(R.id.btn_premium)
        val debugSwitch = view.findViewById<SwitchMaterial>(R.id.switch_debug_premium)
        button.visibility = if (PREMIUM_PRODUCTS_AVAILABLE) View.VISIBLE else View.GONE
        debugSwitch.visibility = if (PREMIUM_PRODUCTS_AVAILABLE && premium.canOverrideForDebugging) {
            View.VISIBLE
        } else {
            View.GONE
        }
        debugSwitch.isChecked = premium.debugPremiumEnabled
        debugSwitch.setOnCheckedChangeListener { _, enabled ->
            premium.setDebugPremiumEnabled(enabled)
        }
        button.setOnClickListener {
            if (premium.isPremium) premium.refresh()
            else premium.showPaywall(requireActivity(), "all Premium features")
        }
        lifecycleScope.launch {
            premium.state.collectLatest { entitlement ->
                if (!isAdded || !view.isAttachedToWindow) return@collectLatest
                status.text = when (entitlement) {
                    PremiumEntitlementManager.State.PREMIUM -> getString(R.string.premium_products_unlocked_coming_soon)
                    PremiumEntitlementManager.State.UNKNOWN,
                    PremiumEntitlementManager.State.FREE -> getString(R.string.premium_products_coming_soon)
                }
                button.text = if (entitlement == PremiumEntitlementManager.State.PREMIUM) "Restore purchases" else "Get Premium"
            }
        }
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
            currentVoiceText.text = voiceDisplayText(voice)
        }

        val currentLanguageText: TextView = view.findViewById(R.id.text_current_language)
        viewModel.ttsLanguage.observe(viewLifecycleOwner) { code ->
            val language = PocketTtsLanguage.Companion.fromCode(code)
            currentLanguageText.text = language.name.lowercase().replaceFirstChar { it.uppercase() }
        }

        val engineToggle = view.findViewById<MaterialButtonToggleGroup>(R.id.toggle_tts_engine)
        viewModel.ttsEngine.observe(viewLifecycleOwner) { engine ->
            suppressEngineToggle = true
            engineToggle.check(
                if (engine == TtsEngineId.QWEN3_TTS) R.id.btn_tts_engine_qwen
                else R.id.btn_tts_engine_pocket,
            )
            suppressEngineToggle = false
            updateEngineStatus(view, engine)
        }
    }

    private fun voiceDisplayText(name: String): String {
        val voice = VoiceCatalog[name]
        return if (voice != null) "${voice.displayName}  ·  ${voice.region}"
        else Voice.Companion.nameToDisplay(name)
    }

    private fun setupTtsSection(view: View) {
        val sliderTemp: Slider = view.findViewById(R.id.slider_tts_temp)
        val btnChooseVoice: Button = view.findViewById(R.id.btn_choose_voice)
        val btnCloneVoice: Button = view.findViewById(R.id.btn_clone_voice)
        val btnChooseLanguage: Button = view.findViewById(R.id.btn_choose_language)
        val engineToggle = view.findViewById<MaterialButtonToggleGroup>(R.id.toggle_tts_engine)
        val qwenButton = view.findViewById<Button>(R.id.btn_tts_engine_qwen)
        val tts = TtsNarrationManager.getInstance(requireContext())
        val qwenAvailability = tts.availability(TtsEngineId.QWEN3_TTS)
        qwenButton.isEnabled = qwenAvailability.available
        qwenButton.alpha = if (qwenAvailability.available) 1f else 0.5f
        engineToggle.check(
            if (tts.selectedEngineId() == TtsEngineId.QWEN3_TTS) {
                R.id.btn_tts_engine_qwen
            } else {
                R.id.btn_tts_engine_pocket
            },
        )
        updateEngineStatus(view, tts.selectedEngineId())
        engineToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressEngineToggle) return@addOnButtonCheckedListener
            val requested = if (checkedId == R.id.btn_tts_engine_qwen) {
                TtsEngineId.QWEN3_TTS
            } else {
                TtsEngineId.POCKET_TTS
            }
            if (requested != tts.selectedEngineId()) {
                requestEngineChange(view, engineToggle, requested)
            }
        }

        viewModel.ttsTemperature.value?.let { sliderTemp.value = it }
        sliderTemp.addOnChangeListener { _, value, _ ->
            viewModel.setTtsTemperature(value)
        }

        btnChooseVoice.setOnClickListener {
            showVoicePickerDialog()
        }

        btnCloneVoice.setOnClickListener {
            VoiceCloningConsent.requestAcceptance(
                context = requireContext(),
                onAccepted = ::showVoiceCloningSourceDialog,
            )
        }

        btnChooseLanguage.text = getString(R.string.tts_english_only)
        btnChooseLanguage.isEnabled = false
        btnChooseLanguage.alpha = 0.6f

    }

    private fun requestEngineChange(
        view: View,
        toggle: MaterialButtonToggleGroup,
        engine: TtsEngineId,
    ) {
        val manager = TtsNarrationManager.getInstance(requireContext())
        val applyChange = {
            lifecycleScope.launch {
                manager.selectEngine(engine).onSuccess {
                    viewModel.setTtsEngine(engine)
                    updateEngineStatus(view, engine)
                }.onFailure { error ->
                    Toast.makeText(requireContext(), error.message, Toast.LENGTH_LONG).show()
                    suppressEngineToggle = true
                    toggle.check(
                        if (manager.selectedEngineId() == TtsEngineId.QWEN3_TTS) {
                            R.id.btn_tts_engine_qwen
                        } else {
                            R.id.btn_tts_engine_pocket
                        },
                    )
                    suppressEngineToggle = false
                }
            }
        }
        if (manager.isNarrating()) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.tts_engine_change_title)
                .setMessage(R.string.tts_engine_change_message)
                .setPositiveButton(android.R.string.ok) { _, _ -> applyChange() }
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    suppressEngineToggle = true
                    toggle.check(
                        if (manager.selectedEngineId() == TtsEngineId.QWEN3_TTS) {
                            R.id.btn_tts_engine_qwen
                        } else {
                            R.id.btn_tts_engine_pocket
                        },
                    )
                    suppressEngineToggle = false
                }
                .show()
        } else {
            applyChange()
        }
    }

    private fun updateEngineStatus(view: View, engine: TtsEngineId) {
        val status = view.findViewById<TextView>(R.id.text_tts_engine_status)
        val availability = TtsNarrationManager.getInstance(requireContext()).availability(engine)
        status.text = when {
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

    private fun showVoiceCloningSourceDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_voice_cloning_source, null)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.clone_voice_source_title)
            .setView(dialogView)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialogView.findViewById<View>(R.id.clone_from_wav).setOnClickListener {
            dialog.dismiss()
            wavPicker.launch(arrayOf("audio/wav", "audio/x-wav"))
        }
        dialogView.findViewById<View>(R.id.clone_from_audiobook).setOnClickListener {
            dialog.dismiss()
            startActivity(AudiobookVoiceSourceActivity.Companion.createIntent(requireContext()))
        }

        dialog.show()
    }

    private fun showVoicePickerDialog() {
        val languageCode = viewModel.ttsLanguage.value ?: "en"
        val currentVoice = viewModel.ttsVoice.value ?: VoiceCatalog.DEFAULT_VOICE_NAME

        VoicePickerDialog.show(
            context = requireContext(),
            scope = lifecycleScope,
            languageCode = languageCode,
            voiceManager = voiceManager,
            currentVoiceName = currentVoice,
            showDelete = true,
            onVoiceSelected = { voice ->
                viewModel.setTtsVoice(voice.name)
                testVoice(voice)
            }
        )
    }

    private fun testVoice(voice: Voice) {
        val preparationDialog = TtsPreparationDialog(requireContext())
        preparationDialog.show()

        lifecycleScope.launch {
            try {
                val ttsManager = TtsNarrationManager.getInstance(requireContext())
                val temp = viewModel.ttsTemperature.value ?: 0.7f

                val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                val speed = sharedPrefs.getString("tts_speed", "normal") ?: "normal"
                val preparedVoice = ttsManager.prepareSelectedVoice(
                    voice.name,
                    speed,
                    preparationDialog.listener,
                ).getOrNull()
                if (preparedVoice == null) {
                    Toast.makeText(requireContext(), R.string.tts_generation_failed, Toast.LENGTH_SHORT).show()
                    return@launch
                }

                preparationDialog.updateProcessing(getString(R.string.tts_loading_voice))
                val initialized = if (ttsManager.isInitialized()) {
                    ttsManager.switchVoice(preparedVoice)
                } else {
                    ttsManager.initialize(preparedVoice)
                }

                if (initialized.isSuccess && ttsManager.isInitialized()) {
                    Toast.makeText(requireContext(), "Voice loaded: ${voice.displayName}", Toast.LENGTH_SHORT).show()
                    ttsManager.speak(getString(R.string.tts_test_message), temp, 8)
                } else {
                    Toast.makeText(
                        requireContext(),
                        initialized.exceptionOrNull()?.message ?: "Voice loading timed out",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            } finally {
                preparationDialog.dismiss()
            }
        }
    }


    private fun setupLibrarySection(view: View) {
        val btnSync: Button = view.findViewById(R.id.btn_sync)
        val progressSync: View = view.findViewById(R.id.progress_sync)
        val btnChangeFolder: Button = view.findViewById(R.id.btn_change_folder)
        val switchRemoveMissing: SwitchMaterial = view.findViewById(R.id.switch_remove_missing)
        val switchAutomaticChapters: SwitchMaterial = view.findViewById(R.id.switch_automatic_chapters)
        val switchOrganizeFiles: SwitchMaterial = view.findViewById(R.id.switch_organize_files)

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
            switchAutomaticChapters.isEnabled = !scanning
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

        switchAutomaticChapters.isChecked = sharedPrefs.getBoolean(
            AutomaticChapterManager.PREFERENCE_KEY,
            false,
        )
        switchAutomaticChapters.setOnCheckedChangeListener { _, isChecked ->
            sharedPrefs.edit {
                putBoolean(AutomaticChapterManager.PREFERENCE_KEY, isChecked)
            }
            val appContext = requireContext().applicationContext
            if (isChecked) {
                val path = sharedPrefs.getString(getString(R.string.pref_key_books_directory), "")
                if (!path.isNullOrEmpty()) {
                    LibraryBuilderSAF(
                        rootUri = Uri.parse(path),
                        context = appContext,
                        repository = repository,
                        reindexSingleFileBooks = true,
                    ).scanAsync()
                }
            } else {
                LibraryBuilderSAF.collapseAutomaticChaptersAsync(appContext, repository)
            }
        }

        switchOrganizeFiles.isChecked = sharedPrefs.getBoolean(getString(R.string.pref_key_organize_files_by_collection), false)
        switchOrganizeFiles.setOnCheckedChangeListener { _, isChecked ->
            sharedPrefs.edit {
                putBoolean(getString(R.string.pref_key_organize_files_by_collection), isChecked)
            }
            if (isChecked) {
                LibraryOrganizerService.Companion.start(requireContext().applicationContext)
            }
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
                    val added = EbookScanner(
                        Uri.parse(path),
                        requireContext().applicationContext,
                        ebookDao
                    ).scan()
                    withContext(Dispatchers.Main) {
                        btnSyncEbooks.isEnabled = true
                        val msg =
                            if (added > 0) "Ebook sync: $added added" else "Ebook sync complete"
                        Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        btnChangeEbooksFolder.setOnClickListener {
            ebookFolderPicker.launch(null)
        }
    }

    private fun setupStoryGraphSection(view: View) {
        val connect = view.findViewById<Button>(R.id.btn_storygraph_connect)
        val disconnect = view.findViewById<Button>(R.id.btn_storygraph_disconnect)
        val retry = view.findViewById<Button>(R.id.btn_storygraph_retry)
        view.findViewById<Button>(R.id.btn_storygraph_logs).setOnClickListener {
            showSyncLogs(ReadingSyncLog.Provider.STORYGRAPH, R.string.storygraph_logs_title)
        }
        connect.setOnClickListener {
            storyGraphLogin.launch(
                Intent(
                    requireContext(),
                    StoryGraphLoginActivity::class.java
                )
            )
        }
        disconnect.setOnClickListener {
            storyGraphSyncCoordinator.disconnect()
            updateStoryGraphUi(view)
        }
        retry.setOnClickListener {
            storyGraphSyncCoordinator.retry()
            Toast.makeText(requireContext(), "StoryGraph sync queued", Toast.LENGTH_SHORT).show()
        }
        updateStoryGraphUi(view)
    }

    private fun setupGoodreadsSection(view: View) {
        view.findViewById<Button>(R.id.btn_goodreads_logs).setOnClickListener {
            showSyncLogs(ReadingSyncLog.Provider.GOODREADS, R.string.goodreads_logs_title)
        }
        view.findViewById<Button>(R.id.btn_goodreads_connect).setOnClickListener {
            goodreadsLogin.launch(
                Intent(
                    requireContext(),
                    GoodreadsLoginActivity::class.java
                )
            )
        }
        view.findViewById<Button>(R.id.btn_goodreads_disconnect).setOnClickListener {
            goodreadsSyncCoordinator.disconnect()
            updateGoodreadsUi(view)
        }
        view.findViewById<Button>(R.id.btn_goodreads_retry).setOnClickListener {
            goodreadsSyncCoordinator.retry()
            Toast.makeText(requireContext(), "Goodreads sync queued", Toast.LENGTH_SHORT).show()
            view.postDelayed({ if (view.isAttachedToWindow) updateGoodreadsUi(view) }, 1_000)
        }
        updateGoodreadsUi(view)
    }

    private fun showSyncLogs(provider: ReadingSyncLog.Provider, titleRes: Int) {
        val context = requireContext()
        val density = resources.displayMetrics.density
        val console = TextView(context).apply {
            text = ReadingSyncLog.read(context, provider)
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
            minHeight = (320 * density).toInt()
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(console, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(context)
            .setTitle(titleRes)
            .setView(scroll)
            .setNeutralButton(R.string.sync_logs_clear) { _, _ -> ReadingSyncLog.clear(context, provider) }
            .setPositiveButton(R.string.sync_logs_close, null)
            .show()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun updateStoryGraphUi(view: View) {
        val connected = storyGraphSyncCoordinator.isConnected()
        view.findViewById<TextView>(R.id.storygraph_status).setText(
            if (connected) R.string.storygraph_status_connected else R.string.storygraph_status_disconnected
        )
        view.findViewById<Button>(R.id.btn_storygraph_connect).visibility = if (connected) View.GONE else View.VISIBLE
        view.findViewById<Button>(R.id.btn_storygraph_disconnect).visibility = if (connected) View.VISIBLE else View.GONE
        view.findViewById<Button>(R.id.btn_storygraph_retry).visibility = if (connected) View.VISIBLE else View.GONE
        if (connected) {
            lifecycleScope.launch {
                if (storyGraphSyncCoordinator.isAuthenticationRequired() && view.isAttachedToWindow) {
                    view.findViewById<TextView>(R.id.storygraph_status).setText(R.string.storygraph_status_reconnect)
                }
            }
        }
    }

    private fun updateGoodreadsUi(view: View) {
        val connected = goodreadsSyncCoordinator.isConnected()
        view.findViewById<TextView>(R.id.goodreads_status).setText(
            if (connected) R.string.goodreads_status_connected else R.string.goodreads_status_disconnected
        )
        view.findViewById<Button>(R.id.btn_goodreads_connect).visibility = if (connected) View.GONE else View.VISIBLE
        view.findViewById<Button>(R.id.btn_goodreads_disconnect).visibility = if (connected) View.VISIBLE else View.GONE
        view.findViewById<Button>(R.id.btn_goodreads_retry).visibility = if (connected) View.VISIBLE else View.GONE
        if (connected) lifecycleScope.launch {
            if (goodreadsSyncCoordinator.isAuthenticationRequired() && view.isAttachedToWindow) {
                view.findViewById<TextView>(R.id.goodreads_status).setText(R.string.goodreads_status_reconnect)
            }
        }
    }

    private fun restoreThemeAfterStoryGraphLogin() {
        val selectedTheme = requireContext().getSharedPreferences(
            getString(R.string.preferences_open_books), Context.MODE_PRIVATE
        ).getString("app_theme", AppThemeMode.AUTOMATIC_PREFERENCE)
        AppCompatDelegate.setDefaultNightMode(AppThemeMode.nightMode(selectedTheme))
        if (isAdded) requireActivity().recreate()
    }

    private fun setupPlaybackSection(view: View) {
        val sliderForward: Slider = view.findViewById(R.id.slider_skip_forward)
        val textForward: TextView = view.findViewById(R.id.skip_forward_val)
        val sliderBackward: Slider = view.findViewById(R.id.slider_skip_backward)
        val textBackward: TextView = view.findViewById(R.id.skip_backward_val)
        val sliderSpeed: Slider = view.findViewById(R.id.slider_default_speed)
        val textSpeed: TextView = view.findViewById(R.id.default_speed_val)
        val switchSkipSilence: SwitchMaterial = view.findViewById(R.id.switch_skip_silence)
        val sliderSkipSilenceMinimumDuration: Slider = view.findViewById(R.id.slider_skip_silence_minimum_duration)
        val textSkipSilenceMinimumDuration: TextView = view.findViewById(R.id.skip_silence_minimum_duration_val)
        val switchFadeOut: SwitchMaterial = view.findViewById(R.id.switch_fade_out)
        val switchAutoRewind: SwitchMaterial = view.findViewById(R.id.switch_auto_rewind)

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

        val skipSilenceMinimumDuration = audioBookPlayer.getSkipSilenceMinimumDurationSeconds()
        sliderSkipSilenceMinimumDuration.value = skipSilenceMinimumDuration.toFloat()
        textSkipSilenceMinimumDuration.text = "${skipSilenceMinimumDuration}s"
        sliderSkipSilenceMinimumDuration.addOnChangeListener { _, value, _ ->
            val seconds = value.toInt()
            textSkipSilenceMinimumDuration.text = "${seconds}s"
            audioBookPlayer.setSkipSilenceMinimumDurationSeconds(seconds)
        }

        switchSkipSilence.isChecked = audioBookPlayer.isSkipSilenceEnabled()
        sliderSkipSilenceMinimumDuration.isEnabled = switchSkipSilence.isChecked
        switchSkipSilence.setOnCheckedChangeListener { _, isChecked ->
            audioBookPlayer.setSkipSilenceEnabled(isChecked)
            sliderSkipSilenceMinimumDuration.isEnabled = isChecked
        }

        switchFadeOut.isChecked = sharedPrefs.getBoolean("sleep_timer_fade", true)
        switchFadeOut.setOnCheckedChangeListener { _, isChecked ->
            sharedPrefs.edit { putBoolean("sleep_timer_fade", isChecked) }
        }

        switchAutoRewind.isChecked = audioBookPlayer.isAutoRewindEnabled()
        switchAutoRewind.setOnCheckedChangeListener { _, isChecked ->
            audioBookPlayer.setAutoRewindEnabled(isChecked)
        }
    }

    private fun setupAppearanceSection(view: View) {
        val toggleTheme: MaterialButtonToggleGroup = view.findViewById(R.id.toggle_theme)
        val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

        // Cover style: single cover vs. multi-cover grid for collection tiles.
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

        val theme = sharedPrefs.getString("app_theme", AppThemeMode.AUTOMATIC_PREFERENCE)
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

                val currentNightMode = AppCompatDelegate.getDefaultNightMode()
                val newNightMode = AppThemeMode.nightMode(selectedTheme)

                AppCompatDelegate.setDefaultNightMode(newNightMode)

                // AppCompatDelegate recreates the activity automatically when night mode changes.
                // Only manually recreate when the night mode stayed the same (e.g. light→eink)
                // to avoid a double-recreate that can leave stale drawable caches.
                if (currentNightMode == newNightMode) {
                    requireActivity().recreate()
                }
            }
        }
    }

    private fun setupPrivacySection(view: View) {
        view.findViewById<Button>(R.id.btn_privacy_policy).setOnClickListener {
            startActivity(Intent(requireContext(), PrivacyPolicyActivity::class.java))
        }
    }

    private fun setupResetButton(view: View) {
        val btnReset: Button = view.findViewById(R.id.btn_reset_data)
        btnReset.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.reset_data_title)
                .setMessage(R.string.reset_data_message)
                .setPositiveButton(R.string.dialog_reset) { _, _ ->
                    btnReset.isEnabled = false
                    if (!viewModel.resetAllData(requireContext())) {
                        btnReset.isEnabled = true
                        Toast.makeText(
                            requireContext(),
                            R.string.reset_data_failed,
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }
    }

    private companion object {
        const val PREMIUM_PRODUCTS_AVAILABLE = false
    }
}
