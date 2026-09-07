package com.krossreg.frostbooksplayer.ui.fragments

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.text.InputType
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.asLiveData
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkManager
import audio.soniqo.speech.ModelManager
import audio.soniqo.speech.SttModel
import audio.soniqo.speech.TtsModel
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.example.pocket_tts_engine.PocketTtsManager
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.krossreg.frostbooksplayer.BuildConfig
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.PocketTtsAssetManager
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.cloning.AudiobookVoiceSourceActivity
import com.krossreg.frostbooksplayer.cloning.VoiceCloningConsent
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.AutomaticChapterManager
import com.krossreg.frostbooksplayer.core.objects.CoverArtBackfill
import com.krossreg.frostbooksplayer.core.EbookScanner
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import com.krossreg.frostbooksplayer.core.LibraryOrganizerService
import com.krossreg.frostbooksplayer.core.objects.ReadingSyncLog
import com.krossreg.frostbooksplayer.core.objects.ScanState
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.core.db.ListenReadDao
import com.krossreg.frostbooksplayer.core.listenread.ListenReadConfig
import com.krossreg.frostbooksplayer.core.voice.Voice
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog
import com.krossreg.frostbooksplayer.core.voice.VoiceManager
import com.krossreg.frostbooksplayer.core.voice.VoicePickerDialog
import com.krossreg.frostbooksplayer.goodreads.GoodreadsLoginActivity
import com.krossreg.frostbooksplayer.goodreads.GoodreadsSyncCoordinator
import com.krossreg.frostbooksplayer.premium.PremiumEntitlementManager
import com.krossreg.frostbooksplayer.storygraph.StoryGraphLoginActivity
import com.krossreg.frostbooksplayer.storygraph.StoryGraphSyncCoordinator
import com.krossreg.frostbooksplayer.ui.SettingsViewModel
import com.krossreg.frostbooksplayer.ui.ShelfCoverSize
import com.krossreg.frostbooksplayer.ui.PrivacyPolicyActivity
import com.krossreg.frostbooksplayer.ui.TtsCoreDownloadConfirmation
import com.krossreg.frostbooksplayer.ui.TtsPreparationDialog
import com.krossreg.frostbooksplayer.ui.theme.AppThemeMode
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.math.abs
import javax.inject.Inject
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsConnectionRequest
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfAuthActivity
import com.krossreg.frostbooksplayer.audiobookshelf.auth.AudiobookshelfConnectionRepository
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.AudiobookshelfCatalogRepository
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.audiobookshelf.sync.AudiobookshelfSyncScheduler
import com.krossreg.frostbooksplayer.audiobookshelf.download.DefaultAudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.download.AudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfPlaybackCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.upload.AudiobookshelfUploadCoordinator
import com.krossreg.frostbooksplayer.audiobookshelf.catalog.AudiobookshelfCoverCache
import com.google.gson.Gson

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
    @Inject
    lateinit var audiobookshelfConnection: AudiobookshelfConnectionRepository
    @Inject
    lateinit var audiobookshelfCatalog: AudiobookshelfCatalogRepository
    @Inject
    lateinit var audiobookshelfDao: AudiobookshelfDao
    @Inject
    lateinit var audiobookshelfDownloads: AudiobookshelfDownloadCoordinator
    @Inject
    lateinit var audiobookshelfPlayback: AudiobookshelfPlaybackCoordinator
    @Inject
    lateinit var audiobookshelfUploads: AudiobookshelfUploadCoordinator
    @Inject
    lateinit var audiobookshelfCoverCache: AudiobookshelfCoverCache
    @Inject
    lateinit var gson: Gson
    @Inject
    lateinit var listenReadDao: ListenReadDao
    private lateinit var voiceManager: VoiceManager
    private lateinit var premium: PremiumEntitlementManager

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

    private val audiobookshelfDownloadFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            requireContext().contentResolver.takePersistableUriPermission(it, flags)
            requireContext().getSharedPreferences(DefaultAudiobookshelfDownloadCoordinator.PREFERENCES, Context.MODE_PRIVATE)
                .edit().putString(DefaultAudiobookshelfDownloadCoordinator.DOWNLOAD_TREE_PREFERENCE, it.toString()).apply()
            Toast.makeText(requireContext(), "Audiobookshelf download folder saved", Toast.LENGTH_SHORT).show()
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
        val language = PocketTtsLanguage.fromCode(viewModel.ttsLanguage.value ?: "en")
        TtsCoreDownloadConfirmation.requestIfNeeded(
            context = context,
            language = language,
            onReady = { allowCoreModelDownload ->
                prepareClonedVoiceFromUri(uri, language, allowCoreModelDownload)
            },
        )
    }

    private fun prepareClonedVoiceFromUri(
        uri: Uri,
        language: PocketTtsLanguage,
        allowCoreModelDownload: Boolean,
    ) {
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
                val preparedVoice = voiceManager.resolveSpeedVariant(
                    baseName,
                    "normal",
                    language,
                    preparationDialog.listener,
                    allowCoreModelDownload,
                )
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

        setupCollapsibleSections(view)
        voiceManager = VoiceManager(requireContext())
        premium = PremiumEntitlementManager.Companion.get(requireContext())
        premium.refresh()

        setupPremiumSection(view)
        setupLibrarySection(view)
        setupEbooksSection(view)
        setupAudiobookshelfSection(view)
        setupStoryGraphSection(view)
        setupGoodreadsSection(view)
        setupPlaybackSection(view)
        setupTtsSection(view)
        setupAppearanceSection(view)
        setupDebugSection(view)
        setupPrivacySection(view)
        setupDeleteSpeechDataButton(view)
        setupResetButton(view)

        observeViewModel(view)
    }

    private fun setupCollapsibleSections(view: View) {
        val sections = listOf(
            R.id.header_library to R.id.content_library,
            R.id.header_playback to R.id.content_playback,
            R.id.header_tts to R.id.content_tts,
            R.id.header_appearance to R.id.content_appearance,
            R.id.header_reading_sync to R.id.content_reading_sync,
            R.id.header_premium_products to R.id.content_premium_products,
            R.id.header_data to R.id.content_data,
        )
        sections.forEach { (headerId, contentId) ->
            val header = view.findViewById<Button>(headerId)
            val content = view.findViewById<View>(contentId)
            ViewCompat.setAccessibilityHeading(header, true)

            fun setExpanded(expanded: Boolean) {
                // Change the container only, preserving conditional visibility of its controls.
                content.visibility = if (expanded) View.VISIBLE else View.GONE
                header.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    0, 0,
                    if (expanded) R.drawable.ic_settings_section_up else R.drawable.ic_down,
                    0,
                )
                ViewCompat.setStateDescription(header, getString(
                    if (expanded) R.string.settings_section_expanded
                    else R.string.settings_section_collapsed,
                ))
                val expandAction = AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_EXPAND
                val collapseAction = AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_COLLAPSE
                ViewCompat.removeAccessibilityAction(header, if (expanded) expandAction.id else collapseAction.id)
                ViewCompat.replaceAccessibilityAction(
                    header, if (expanded) collapseAction else expandAction, null,
                ) { _, _ ->
                    header.performClick()
                }
            }

            header.setOnClickListener { setExpanded(content.visibility != View.VISIBLE) }
            // Expansion belongs to this visit, so every newly opened Settings view starts closed.
            setExpanded(false)
        }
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
        view?.let(::updateAudiobookshelfUi)
    }

    private fun setupAudiobookshelfSection(view: View) {
        view.findViewById<Button>(R.id.btn_abs_connect).setOnClickListener { showAudiobookshelfPasswordDialog() }
        view.findViewById<Button>(R.id.btn_abs_openid).setOnClickListener { showAudiobookshelfOpenIdDialog() }
        view.findViewById<Button>(R.id.btn_abs_sync).setOnClickListener {
            it.isEnabled = false
            lifecycleScope.launch {
                val result = runCatching { audiobookshelfCatalog.sync() }
                if (!isAdded) return@launch
                // Room observers update the shelves automatically; refresh the Settings count
                // as well so this screen immediately reflects additions/removals from the server.
                viewModel.updateBookCount()
                it.isEnabled = true
                Toast.makeText(
                    requireContext(),
                    result.fold(
                        onSuccess = { summary -> "Synced ${summary.itemsUpserted} items" },
                        onFailure = { error -> error.message ?: "Audiobookshelf sync failed" },
                    ),
                    Toast.LENGTH_LONG,
                ).show()
                updateAudiobookshelfUi(view)
            }
        }
        view.findViewById<Button>(R.id.btn_abs_libraries).setOnClickListener { showAudiobookshelfLibraries() }
        view.findViewById<Button>(R.id.btn_abs_download_folder).setOnClickListener {
            audiobookshelfDownloadFolderPicker.launch(null)
        }
        val meteredButton = view.findViewById<Button>(R.id.btn_abs_metered)
        updateAudiobookshelfMeteredButton(meteredButton)
        meteredButton.setOnClickListener { showAudiobookshelfMeteredPolicy(meteredButton) }
        view.findViewById<Button>(R.id.btn_abs_disconnect).setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Disconnect Audiobookshelf?")
                .setMessage("Cloud-only entries and credentials will be removed. Completed downloads stay on this device.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Disconnect") { _, _ ->
                    lifecycleScope.launch {
                        audiobookshelfConnection.activeProfile()?.let { profile ->
                            runCatching { audiobookshelfPlayback.syncNow(close = true) }
                            runCatching { PlayerInstance.getInstance() }.getOrNull()
                                ?.takeIf { it.activeBook?.remoteProfileId == profile.id }
                                ?.let { player -> player.activeBook?.audioBookId?.let(player::ejectIfCurrent) }
                            audiobookshelfDownloads.cancelAll(profile.id)
                            audiobookshelfUploads.cancelAll(profile.id)
                        }
                        AudiobookshelfSyncScheduler.cancel(requireContext().applicationContext)
                        audiobookshelfConnection.disconnect()
                        audiobookshelfCoverCache.clear()
                        updateAudiobookshelfUi(view)
                    }
                }
                .show()
        }
        updateAudiobookshelfUi(view)
    }

    private fun showAudiobookshelfMeteredPolicy(button: Button) {
        val values = arrayOf("ASK", "ALWAYS", "NEVER")
        val labels = arrayOf("Ask each time", "Always allow", "Never allow")
        val preferences = requireContext().getSharedPreferences(
            DefaultAudiobookshelfDownloadCoordinator.PREFERENCES,
            Context.MODE_PRIVATE,
        )
        val current = preferences.getString("metered_streaming", "ASK") ?: "ASK"
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Metered streaming and downloads")
            .setSingleChoiceItems(labels, values.indexOf(current).coerceAtLeast(0)) { dialog, which ->
                preferences.edit()
                    .putString("metered_streaming", values[which])
                    .putString("metered_downloads", values[which])
                    .apply()
                updateAudiobookshelfMeteredButton(button)
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateAudiobookshelfMeteredButton(button: Button) {
        val policy = requireContext().getSharedPreferences(
            DefaultAudiobookshelfDownloadCoordinator.PREFERENCES,
            Context.MODE_PRIVATE,
        ).getString("metered_streaming", "ASK") ?: "ASK"
        button.text = "Metered network: ${policy.lowercase().replaceFirstChar(Char::uppercase)}"
    }

    private fun showAudiobookshelfPasswordDialog() {
        val form = audiobookshelfForm(includeCredentials = true)
        val server = form.findViewWithTag<EditText>("server")
        val username = form.findViewWithTag<EditText>("username")
        val password = form.findViewWithTag<EditText>("password")
        val headers = form.findViewWithTag<EditText>("headers")
        val cleartext = form.findViewWithTag<CheckBox>("cleartext")
        val connectPreferences = requireContext().getSharedPreferences("abs_connect", Context.MODE_PRIVATE)
        // Transient overlays (e.g. the system save-password sheet) can dismiss the
        // dialog and discard everything typed; prefilling the last attempt keeps a
        // failed connect one tap away from a retry.
        server.setText(connectPreferences.getString("last_server", ""))
        username.setText(connectPreferences.getString("last_username", ""))
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("Connect Audiobookshelf")
            .setView(form)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Connect", null)
            .create()
        dialog.setOnShowListener {
            val connectButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            connectButton.setOnClickListener {
                if (server.text.toString().startsWith("http://") && !cleartext.isChecked) {
                    server.error = "Enable the HTTP warning for a trusted local server, or use HTTPS"
                    return@setOnClickListener
                }
                it.isEnabled = false
                val originalText = (it as? Button)?.text
                (it as? Button)?.text = "Connecting…"
                connectPreferences.edit()
                    .putString("last_server", server.text.toString())
                    .putString("last_username", username.text.toString())
                    .apply()
                lifecycleScope.launch {
                    val result = runCatching {
                        audiobookshelfConnection.connectWithPassword(
                            AbsConnectionRequest(
                                baseUrl = server.text.toString(),
                                username = username.text.toString(),
                                password = password.text.toString(),
                                allowCleartext = cleartext.isChecked,
                                customHeaders = parseAudiobookshelfHeaders(headers.text.toString()),
                            ),
                        )
                    }
                    result.onSuccess {
                        AudiobookshelfSyncScheduler.schedule(requireContext().applicationContext)
                        AudiobookshelfSyncScheduler.syncNow(requireContext().applicationContext, replace = true)
                        dialog.dismiss()
                        view?.let(::updateAudiobookshelfUi)
                    }.onFailure { error ->
                        it.isEnabled = true
                        (it as? Button)?.text = originalText
                        Log.e("Audiobookshelf", "Connection failed", error)
                        val message = audiobookshelfConnectionError(error)
                        server.error = message
                        Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showAudiobookshelfOpenIdDialog() {
        val form = audiobookshelfForm(includeCredentials = false)
        val server = form.findViewWithTag<EditText>("server")
        val headers = form.findViewWithTag<EditText>("headers")
        form.findViewWithTag<CheckBox>("cleartext").visibility = View.GONE
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Audiobookshelf OpenID")
            .setMessage("OpenID requires HTTPS and will continue in your browser.")
            .setView(form)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Continue") { _, _ ->
                val parsedHeaders = runCatching {
                    parseAudiobookshelfHeaders(headers.text.toString())
                }.getOrElse {
                    Toast.makeText(requireContext(), it.message, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                startActivity(
                    Intent(requireContext(), AudiobookshelfAuthActivity::class.java)
                        .putExtra(AudiobookshelfAuthActivity.EXTRA_SERVER_URL, server.text.toString())
                        .putExtra(
                            AudiobookshelfAuthActivity.EXTRA_CUSTOM_HEADERS,
                            gson.toJson(parsedHeaders),
                        ),
                )
            }
            .show()
    }

    private fun audiobookshelfForm(includeCredentials: Boolean): LinearLayout = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.VERTICAL
        val padding = (24 * resources.displayMetrics.density).toInt()
        setPadding(padding, 0, padding, 0)
        addView(EditText(context).apply {
            tag = "server"
            hint = "Server URL"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        })
        if (includeCredentials) {
            addView(EditText(context).apply { tag = "username"; hint = "Username" })
            addView(EditText(context).apply {
                tag = "password"
                hint = "Password"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            })
        }
        addView(EditText(context).apply {
            tag = "headers"
            hint = "Custom proxy headers (optional, one Name: value per line)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
        })
        addView(CheckBox(context).apply {
            tag = "cleartext"
            text = "Allow insecure HTTP for a trusted local server"
            // HTTPS by default; users must consciously opt in to sending tokens over HTTP.
            isChecked = false
        })
    }

    private fun audiobookshelfConnectionError(error: Throwable): String {
        val causes = generateSequence(error) { it.cause }.toList()
        return when {
            causes.any { it is com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfHttpException && it.statusCode == 400 } ->
                "The server rejected this request"
            causes.any { it is UnknownHostException } -> "Cannot resolve this server address"
            causes.any { it is ConnectException } -> "The server refused the connection"
            causes.any { it is SocketTimeoutException } -> "The connection timed out"
            causes.any { it is SSLException } -> "TLS failed. Enable HTTP for a trusted local/Tailscale server"
            else -> error.message?.takeIf(String::isNotBlank)
                ?: causes.lastOrNull()?.message?.takeIf(String::isNotBlank)
                ?: "Connection failed"
        }
    }

    private fun parseAudiobookshelfHeaders(value: String): Map<String, String> {
        val reserved = setOf("authorization", "x-refresh-token", "x-return-tokens", "host", "cookie")
        return value.lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .associate { line ->
                val name = line.substringBefore(':').trim()
                val headerValue = line.substringAfter(':', "").trim()
                require(name.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) && headerValue.isNotEmpty()) {
                    "Custom headers must use one 'Name: value' pair per line"
                }
                require(name.lowercase() !in reserved) { "$name is managed by FrostBooks" }
                name to headerValue
            }
    }

    private fun showAudiobookshelfLibraries() {
        lifecycleScope.launch {
            val profile = audiobookshelfConnection.activeProfile() ?: return@launch
            val libraries = audiobookshelfDao.libraries(profile.id).filter { it.mediaType == "book" }
            val checked = libraries.map { it.enabled }.toBooleanArray()
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Audiobookshelf libraries")
                .setMultiChoiceItems(libraries.map { it.name }.toTypedArray(), checked) { _, which, enabled -> checked[which] = enabled }
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Save") { _, _ ->
                    lifecycleScope.launch {
                        libraries.forEachIndexed { index, library ->
                            audiobookshelfCatalog.setLibraryEnabled(profile.id, library.libraryId, checked[index])
                        }
                        AudiobookshelfSyncScheduler.syncNow(requireContext().applicationContext, replace = true)
                    }
                }
                .show()
        }
    }

    private fun updateAudiobookshelfUi(view: View) {
        lifecycleScope.launch {
            val profile = audiobookshelfConnection.activeProfile()
            if (!isAdded || !view.isAttachedToWindow) return@launch
            view.findViewById<TextView>(R.id.abs_status).text = profile?.let {
                "Connected to ${it.displayName} · ${it.serverVersion}"
            } ?: "Not connected"
            view.findViewById<View>(R.id.abs_connect_actions).visibility = if (profile == null) View.VISIBLE else View.GONE
            view.findViewById<View>(R.id.abs_connected_actions).visibility = if (profile == null) View.GONE else View.VISIBLE
        }
    }

    private fun observeViewModel(view: View) {
        val folderPathText: TextView = view.findViewById(R.id.folder_path)
        val bookCountText: TextView = view.findViewById(R.id.book_count)

        viewModel.folderPath.observe(viewLifecycleOwner) { path ->
            folderPathText.text = displayFolderPath(path, "Audiobooks")
        }

        viewModel.bookCount.observe(viewLifecycleOwner) { count ->
            bookCountText.text = count.toString()
        }

        val ebookFolderPathText: TextView = view.findViewById(R.id.ebooks_folder_path)
        viewModel.ebooksFolderPath.observe(viewLifecycleOwner) { path ->
            ebookFolderPathText.text = displayFolderPath(path, "Ebooks")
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
    }

    /** Renders a SAF tree URI as "/Download/FrostTest" instead of "primary:Download/FrostTest". */
    private fun displayFolderPath(path: String, fallback: String): String {
        if (!path.startsWith("content://")) return path
        val segment = Uri.parse(path).lastPathSegment ?: return fallback
        val friendly = if (segment.contains(':')) {
            "/" + segment.substringAfter(':')
        } else {
            segment
        }
        return friendly.ifBlank { fallback }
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
        val language = PocketTtsLanguage.Companion.fromCode(viewModel.ttsLanguage.value ?: "en")
        TtsCoreDownloadConfirmation.requestIfNeeded(
            context = requireContext(),
            language = language,
            onReady = { allowCoreModelDownload ->
                prepareAndTestVoice(voice, language, allowCoreModelDownload)
            },
        )
    }

    private fun prepareAndTestVoice(
        voice: Voice,
        language: PocketTtsLanguage,
        allowCoreModelDownload: Boolean,
    ) {
        val preparationDialog = TtsPreparationDialog(requireContext())
        preparationDialog.show()

        lifecycleScope.launch {
            try {
                val ttsManager = PocketTtsManager.Companion.getInstance(requireContext())
                val temp = viewModel.ttsTemperature.value ?: 0.7f

                val sharedPrefs = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                val speed = sharedPrefs.getString("tts_speed", "normal") ?: "normal"
                val fullVoiceName = voiceManager.resolveSpeedVariant(
                    voice.name,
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
                    ttsManager.restart(language, fullVoiceName, null)
                }

                var timeout = 0
                while (!ttsManager.isInitialized() && timeout < 100) {
                    delay(100)
                    timeout++
                }

                if (ttsManager.isInitialized()) {
                    Toast.makeText(requireContext(), "Voice loaded: ${voice.displayName}", Toast.LENGTH_SHORT).show()
                    ttsManager.speak(getString(R.string.tts_test_message), temp, 8)
                } else {
                    Toast.makeText(requireContext(), "Voice loading timed out", Toast.LENGTH_SHORT).show()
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
        // Sliders need a drag, which e-ink touch layers often swallow; tapping the row
        // or the value opens a picker instead so the setting is always adjustable.
        val showSpeedPicker = {
            val speeds = (2..12).map { it * 0.25f }
            val labels = speeds.map { "%.2fx".format(it) }.toTypedArray()
            val current = speeds.indexOfFirst { abs(it - sharedPrefs.getFloat("default_speed", 1.0f)) < 0.01f }
                .takeIf { it >= 0 } ?: 0
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(R.string.label_default_speed))
                .setSingleChoiceItems(labels, current) { dialog, which ->
                    val selected = speeds[which]
                    textSpeed.text = "%.1fx".format(selected)
                    sliderSpeed.value = selected.coerceIn(sliderSpeed.valueFrom, sliderSpeed.valueTo)
                    sharedPrefs.edit { putFloat("default_speed", selected) }
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        view.findViewById<View>(R.id.default_speed_row)?.setOnClickListener { showSpeedPicker() }
        textSpeed.setOnClickListener { showSpeedPicker() }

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

        val coverSizeSlider = view.findViewById<Slider>(R.id.slider_shelf_cover_size)
        val coverSizeValue = view.findViewById<TextView>(R.id.shelf_cover_size_value)
        coverSizeSlider.value = ShelfCoverSize.read(sharedPrefs).toFloat()
        coverSizeValue.text = getString(R.string.shelf_cover_size_percent, coverSizeSlider.value.toInt())
        coverSizeSlider.setLabelFormatter { value -> getString(R.string.shelf_cover_size_percent, value.toInt()) }
        coverSizeSlider.addOnChangeListener { _, value, fromUser ->
            coverSizeValue.text = getString(R.string.shelf_cover_size_percent, value.toInt())
            if (fromUser) sharedPrefs.edit { putInt(ShelfCoverSize.PREFERENCE, value.toInt()) }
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

    private fun setupDeleteSpeechDataButton(view: View) {
        val button: Button = view.findViewById(R.id.btn_delete_speech_data)
        button.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.delete_speech_data_title)
                .setMessage(R.string.delete_speech_data_message)
                .setPositiveButton(R.string.delete_speech_data_action) { _, _ ->
                    button.isEnabled = false
                    PlayerInstance.peekTtsPlayer()?.stop()
                    val appContext = requireContext().applicationContext
                    viewLifecycleOwner.lifecycleScope.launch {
                        val deleted = withContext(Dispatchers.IO) { deleteSpeechData(appContext) }
                        if (!isAdded) return@launch
                        button.isEnabled = true
                        Toast.makeText(
                            requireContext(),
                            if (deleted) R.string.delete_speech_data_success else R.string.delete_speech_data_failed,
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }
    }

    private suspend fun deleteSpeechData(context: Context): Boolean = runCatching {
        WorkManager.getInstance(context)
            .cancelUniqueWork(ListenReadConfig.WORK_NAME)
            .result
            .get()

        PocketTtsAssetManager(context).deleteAssets()
        check(File(
            ModelManager.modelDir(
                context = context,
                sttModel = SttModel.PARAKEET_EOU,
                ttsModel = TtsModel.POCKET,
            ),
        ).let { !it.exists() || it.deleteRecursively() })

        listenReadDao.deleteAllTranscripts()
        listenReadDao.deleteAllChapterStates()
        context.getSharedPreferences(context.getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            .edit { remove(ListenReadConfig.MODEL_DOWNLOAD_CONSENT) }
    }.isSuccess

    private companion object {
        const val PREMIUM_PRODUCTS_AVAILABLE = false
    }
}
