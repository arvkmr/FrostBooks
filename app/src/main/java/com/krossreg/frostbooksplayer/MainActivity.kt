package com.krossreg.frostbooksplayer

import androidx.appcompat.app.AppCompatDelegate
import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.setupWithNavController
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.krossreg.frostbooksplayer.ui.viewmodels.toAudioBook
import com.krossreg.frostbooksplayer.ui.theme.AppThemeMode
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.asLiveData
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.drawerlayout.widget.DrawerLayout
import com.krossreg.frostbooksplayer.core.objects.ScanState
import com.krossreg.frostbooksplayer.ui.walkthrough.WalkthroughActivity
import com.krossreg.frostbooksplayer.ui.fragments.SKIP_REPEAT_WINDOW_MILLIS
import com.krossreg.frostbooksplayer.ui.fragments.SkipTapSequence
import com.krossreg.frostbooksplayer.ui.fragments.formatSkipDuration
import com.krossreg.frostbooksplayer.ui.playback.PlaybackButtonAnimator
import com.krossreg.frostbooksplayer.utils.DeviceUtils
import com.krossreg.frostbooksplayer.utils.ImageUtils
import com.krossreg.frostbooksplayer.widget.PlayerGlanceWidget
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Build
import android.provider.MediaStore
import android.view.View
import android.view.KeyEvent
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.navigation.NavigationView
import com.google.android.material.snackbar.Snackbar
import com.krossreg.frostbooksplayer.core.objects.PlayListener
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.core.objects.StateListener
import com.krossreg.frostbooksplayer.ui.shouldPreferActiveAudiobook
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import com.krossreg.frostbooksplayer.audiobookshelf.sync.AudiobookshelfSyncScheduler
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfPlaybackCoordinator
import com.krossreg.frostbooksplayer.core.db.MediaOrigin


@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject lateinit var database: AudioDatabase
    @Inject lateinit var repository: AudioRepository
    @Inject lateinit var audioBookPlayer: AudioBookPlayer
    @Inject lateinit var audiobookshelfPlayback: AudiobookshelfPlaybackCoordinator

    private var playerListener: PlayListener? = null
    private var stateListener: StateListener? = null
    private var libraryLoaded = false
    private var lastItemIsEbook: Boolean = false
    private lateinit var drawerLayout: DrawerLayout

    // Miniplayer views
    private lateinit var miniPlayerContainer: View
    private lateinit var miniPlayerRoot: View
    private lateinit var miniPlayerImg: ImageView
    private lateinit var miniPlayerTitle: TextView
    private lateinit var miniPlayerAuthor: TextView
    private lateinit var miniPlayBtn: ImageButton
    private lateinit var miniPlayButtonAnimator: PlaybackButtonAnimator
    private lateinit var miniRewindBtn: ImageButton
    private lateinit var miniRewindValue: TextView

    private val miniSkipResetHandler = Handler(Looper.getMainLooper())
    private val miniSkipBackwardSequence = SkipTapSequence()
    private val resetMiniSkipBackwardRunnable = Runnable {
        miniSkipBackwardSequence.reset()
        resetMiniRewindAppearance()
    }
    private val skipPreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "skip_backward" && ::miniRewindValue.isInitialized) {
            miniSkipResetHandler.removeCallbacks(resetMiniSkipBackwardRunnable)
            miniSkipBackwardSequence.reset()
            resetMiniRewindAppearance()
        }
    }

    // App-wide scan progress bar (see ScanState).
    private lateinit var scanProgress: com.google.android.material.progressindicator.LinearProgressIndicator

    override fun onCreate(savedInstanceState: Bundle?) {
        // Opt in explicitly on every supported Android version. Android 15+ enforces
        // this for targetSdk 35+, while the compat call gives older devices the same
        // layout contract used by setupWindowInsets().
        enableEdgeToEdge()
        val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        lastItemIsEbook = sharedPref.getBoolean("last_item_is_ebook", false)

        // E-ink Auto-detection on first launch
        if (!sharedPref.contains("app_theme") && DeviceUtils.isEinkDevice()) {
            sharedPref.edit { putString("app_theme", "eink") }
        }

        val theme = sharedPref.getString("app_theme", AppThemeMode.AUTOMATIC_PREFERENCE)
        // Reassert the preference in case an older auxiliary activity changed
        // the process-wide delegate before returning here. Application startup
        // sets the normal baseline; this keeps a recreated MainActivity aligned.
        AppCompatDelegate.setDefaultNightMode(AppThemeMode.nightMode(theme))
        // AppTheme is already the manifest theme. Re-applying it here snapshots
        // the base (device) configuration before AppCompat finishes applying the
        // user's night override; fragments inflated later can then resolve a
        // different palette from the activity chrome. Only E-ink needs an
        // alternate concrete theme.
        if (theme == "eink") setTheme(R.style.AppTheme_Eink)

        super.onCreate(savedInstanceState)

        // Touch the injected player to trigger eager Hilt initialization (CLAUDE.md constraint).
        // This ensures PlayerInstance is populated before any fragment or service asks for it.
        audioBookPlayer

        // Check if this is the first launch and walkthrough hasn't been completed
        if (WalkthroughActivity.isFirstLaunch(this)) {
            val intent = Intent(this, WalkthroughActivity::class.java)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            startActivity(intent)
            finish()
            return
        }

        setContentView(R.layout.activity_main)

        setupNavigationDrawer()
        setupWindowInsets()
        applySystemBarIconColors()
        setupScanProgress()

        setupGlobalMiniPlayer()

        lifecycleScope.launch {
            // Only restore on a genuine cold start. PlayerInstance is a process-wide
            // singleton that outlives the Activity, so on a recreate — changing the
            // theme (SettingsFragment calls recreate()) or reopening from the widget
            // while the process is still alive — the player is already loaded, possibly
            // mid-playback. Re-running resumeRestored() would pause it and reseek to the
            // stale saved position, which is the bug where playback stops when opening
            // from the widget or switching themes. If a book is already active, just
            // refresh its server checkpoint, sync the mini-player to the live state, and bail.
            if (audioBookPlayer.activeBook != null) {
                if (audioBookPlayer.activeBook?.origin == MediaOrigin.AUDIOBOOKSHELF) {
                    runCatching { audiobookshelfPlayback.refreshActiveProgress() }
                }
                updateMiniPlayerUI(audioBookPlayer.getCurrentBook(), audioBookPlayer.state)
                return@launch
            }

            // Restore the most-recently-active unfinished audiobook using the same
            // DB query the Home card and Widget use — a single source of truth that
            // already filters isFinished=0, isExcluded=0, and lastActivity>addedOn.
            val bookAndFiles = withContext(Dispatchers.IO) {
                database.getAudioBookDao().getMostRecentlyActiveBook()?.let { entity ->
                    database.getAudioBookDao().getAudioBookSync(entity.audioBookId)
                }
            }

            if (bookAndFiles != null) {
                val book = bookAndFiles.toAudioBook()
                if (book.origin == MediaOrigin.AUDIOBOOKSHELF) {
                    // Coordinator failures arrive as `false`; runCatching guards the
                    // coroutine (this launch outlives no UI) against residual throws.
                    if (!runCatching { audiobookshelfPlayback.restore(book) }.getOrDefault(false)) {
                        // Progress is fetched before stream preparation. Even when the
                        // stream is unavailable, restore the checkpoint that read saved.
                        val refreshedBook = withContext(Dispatchers.IO) {
                            database.getAudioBookDao().getAudioBookSync(book.audioBookId)?.toAudioBook()
                        } ?: book
                        audioBookPlayer.restoreActiveBook(refreshedBook)
                    }
                    updateMiniPlayerUI(audioBookPlayer.getCurrentBook() ?: book, State.PAUSED)
                    return@launch
                }
                audioBookPlayer.restoreActiveBook(book)
                val index = book.currentIndex.takeIf { it in book.audioFileList.indices } ?: 0
                book.audioFileList.getOrNull(index)?.let { file ->
                    audioBookPlayer.resumeRestored(file, file.elapsedSeconds)
                    android.util.Log.d("MINI", "Restored book: ${book.name} at index $index, pos ${file.elapsedSeconds}")
                    updateMiniPlayerUI(book, State.PAUSED)
                }
            } else {
                android.util.Log.d("MINI", "No unfinished book to restore")
            }
        }

        // Align the mini-player's fallback selection with lastActivity. Live audiobook
        // playback can temporarily override this value without losing which item was
        // actually opened most recently.
        lifecycleScope.launch {
            val recentBook = withContext(Dispatchers.IO) { database.getAudioBookDao().getMostRecentlyActiveBook() }
            val recentEbook = withContext(Dispatchers.IO) { database.getEbookDao().getMostRecentlyActiveEbook() }
            setLastItemIsEbook(
                when {
                    recentBook != null && recentEbook != null -> recentEbook.lastActivity > recentBook.lastActivity
                    else -> recentEbook != null
                }
            )
        }

        // SAF (Storage Access Framework) doesn't require READ/WRITE_EXTERNAL_STORAGE permissions
        // So we can directly check and load the library
        checkAndLoadLibrary()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        handleWidgetOpenIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWidgetOpenIntent(intent)
    }

    /**
     * Handles the player widget's "open to resume" tap (the cold case, when the
     * player isn't loaded in-process). Audiobooks open the full player screen;
     * ebooks just bring the app to the foreground (the TTS reader is opened from
     * Home, since it needs the specific ebook to resume narration).
     */
    private fun handleWidgetOpenIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(PlayerGlanceWidget.EXTRA_OPEN_PLAYER, false) != true) return
        // Consume the flag so a config-change recreate doesn't re-navigate.
        intent.removeExtra(PlayerGlanceWidget.EXTRA_OPEN_PLAYER)
        if (intent.getBooleanExtra(PlayerGlanceWidget.EXTRA_OPEN_PLAYER_EBOOK, false)) return

        window.decorView.post {
            try {
                val navHostFragment =
                    supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
                navHostFragment?.navController?.navigate(R.id.navigation_player)
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "Widget open-player navigation failed", e)
            }
        }
    }

    /**
     * Checks if a library URI exists and has valid permissions, then loads it.
     * Only shows file picker if no valid library exists.
     */
    private fun checkAndLoadLibrary() {
        if (libraryLoaded) {
            android.util.Log.d("MainActivity", "Library already loaded, skipping")
            return
        }

        val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val baseUri = sharedPref.getString(getString(R.string.pref_key_books_directory), "")

        // First check if database already has books - if so, library is already loaded
        lifecycleScope.launch {
            val storedBooks = withContext(Dispatchers.IO) { repository.getAllAudioBooksSync() }
            val unusableBooks = storedBooks.filter { book ->
                book.bookFiles.isEmpty() || book.bookFiles.any { file ->
                    file.path.isBlank() || !file.durationInSecs.isFinite() || file.durationInSecs <= 0F
                }
            }
            if (unusableBooks.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    unusableBooks.forEach { repository.deleteAudioBookAndFiles(it.book) }
                }
                android.util.Log.w(
                    "MainActivity",
                    "Deleted ${unusableBooks.size} unusable audiobook record(s); starting a clean scan",
                )
            }

            if (storedBooks.isNotEmpty() && unusableBooks.isEmpty()) {
                android.util.Log.d("MainActivity", "Database already has ${storedBooks.size} books, library is loaded")
                libraryLoaded = true
                return@launch
            }

            // The database is empty or contains an incomplete import; load from the stored URI.
            if (!baseUri.isNullOrEmpty()) {
                val base: Uri = Uri.parse(baseUri)
                android.util.Log.d("MainActivity", "Checking library URI: $baseUri")

                // Check if we still have persisted permission to access this URI
                val hasPermission = contentResolver.persistedUriPermissions.any {
                    it.uri.toString() == base.toString() && (it.isReadPermission || it.isWritePermission)
                }

                android.util.Log.d("MainActivity", "Has permission: $hasPermission")
                android.util.Log.d("MainActivity", "Persisted permissions count: ${contentResolver.persistedUriPermissions.size}")

                if (hasPermission) {
                    try {
                        android.util.Log.d("MainActivity", "Loading library from persisted URI")
                        LibraryBuilderSAF(base, applicationContext, repository).scanAsync()
                        libraryLoaded = true
                    } catch (e: Exception) {
                        android.util.Log.e("MainActivity", "Failed to load library from persisted URI", e)
                    }
                } else {
                    android.util.Log.d("MainActivity", "No persisted permissions found for library URI: $baseUri")
                }
            } else {
                android.util.Log.d("MainActivity", "No library URI found in shared preferences")
            }

            // If library still not loaded, show file picker
            if (!libraryLoaded) {
                android.util.Log.d("MainActivity", "Showing file picker for library selection")
                //selectFolderForResult()
            }
        }
    }

    private suspend fun removeDuplicateBooks(repository: AudioRepository) {
        val allBooks = withContext(Dispatchers.IO) { repository.getAllAudioBooksSync() }
        val seenSources = mutableSetOf<String>()
        val duplicates = mutableListOf<com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles>()

        for (bookAndFiles in allBooks) {
            val source = bookAndFiles.book.source
            if (seenSources.contains(source)) {
                duplicates.add(bookAndFiles)
            } else {
                seenSources.add(source)
            }
        }

        if (duplicates.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                for (duplicate in duplicates) {
                    repository.deleteDuplicateAudioBook(duplicate.book)
                }
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Permission result handling removed - SAF doesn't need these permissions
    }


    private var resultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.data
            if (uri != null) {
                val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                contentResolver.takePersistableUriPermission(uri, takeFlags)

                val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                sharedPref.edit { putString(getString(R.string.pref_key_books_directory), uri.toString()) }

                android.util.Log.d("MainActivity", "Library selected and persisted: $uri")
                LibraryBuilderSAF(uri, applicationContext, repository).scanAsync()
                libraryLoaded = true
            }
        }
    }

    /**
     * True while the full-bleed ebook reader is the current destination. The reader
     * hides the status bar and draws its themed background edge-to-edge, so it must
     * not receive the status-bar top inset other destinations get — otherwise a blank
     * strip shows where the status bar was. Toggled from the destination listener.
     */
    private var readerIsActive = false

    fun openNavigationDrawer() {
        if (::drawerLayout.isInitialized) {
            drawerLayout.openDrawer(GravityCompat.START)
        }
    }

    private fun setupNavigationDrawer() {
        drawerLayout = findViewById(R.id.drawer_layout)
        val navigationView = findViewById<NavigationView>(R.id.navigation_drawer)
        navigationView.setNavigationItemSelectedListener { item ->
            val handled = when (item.itemId) {
                R.id.drawer_bookmarks -> navigateToDrawerDestination(R.id.navigation_bookmark)
                R.id.drawer_history -> navigateToDrawerDestination(R.id.navigation_history)
                R.id.drawer_feedback -> {
                    openFeedbackEmail()
                    true
                }
                else -> false
            }
            if (handled) drawerLayout.closeDrawer(GravityCompat.START)
            handled
        }

        val drawerBackCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                drawerLayout.closeDrawer(GravityCompat.START)
            }
        }
        onBackPressedDispatcher.addCallback(this, drawerBackCallback)
        drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                drawerBackCallback.isEnabled = true
            }

            override fun onDrawerClosed(drawerView: View) {
                drawerBackCallback.isEnabled = false
            }
        })
    }

    private fun navigateToDrawerDestination(destinationId: Int): Boolean {
        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
                ?: return false
        val navController = navHostFragment.navController
        if (navController.currentDestination?.id != destinationId) {
            navController.navigate(destinationId)
        }
        return true
    }

    private fun openFeedbackEmail() {
        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "unknown" }
        val body = getString(
            R.string.feedback_body,
            versionName,
            Build.VERSION.RELEASE,
            "${Build.MANUFACTURER} ${Build.MODEL}"
        )
        val recipient = getString(R.string.feedback_email)
        val subject = getString(R.string.feedback_subject)
        val mailUri = buildFeedbackMailtoUri(recipient, subject, body)
        val emailIntent = Intent(Intent.ACTION_SENDTO, mailUri).apply {
            // Some email clients read mailto fields, while others prefer extras.
            // Supplying both keeps the To field populated across clients.
            putExtra(Intent.EXTRA_EMAIL, arrayOf(recipient))
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
        }
        try {
            startActivity(emailIntent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.feedback_no_email_app, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Applies system-bar insets so content isn't drawn under the status bar or the
     * navigation (back/home) bar (the app targets SDK 36, where edge-to-edge is
     * enforced). This replaces the old fixed 32dp top margin on the nav host.
     *
     * Insets are returned unconsumed so child fragments (e.g. the reader) still
     * receive them for their own handling.
     */
    private fun setupWindowInsets() {
        val container = findViewById<View>(R.id.container)
        val navHost = findViewById<View>(R.id.nav_host_fragment)
        val navView = findViewById<View>(R.id.nav_view)
        val navigationDrawer = findViewById<View>(R.id.navigation_drawer)

        // Capture the layout-defined paddings as the base so the listener is idempotent.
        val containerBaseLeft = container.paddingLeft
        val containerBaseRight = container.paddingRight
        val navHostBaseTop = navHost.paddingTop
        val navViewBaseBottom = navView.paddingBottom
        val drawerBaseLeft = navigationDrawer.paddingLeft
        val drawerBaseTop = navigationDrawer.paddingTop
        val drawerBaseRight = navigationDrawer.paddingRight
        val drawerBaseBottom = navigationDrawer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            // Side insets (landscape gesture/nav bars, cutouts) for the whole screen.
            container.updatePadding(
                left = containerBaseLeft + bars.left,
                right = containerBaseRight + bars.right
            )
            // Status bar: push fragment content below it — except the reader, which
            // draws edge-to-edge behind the (hidden) status bar.
            navHost.updatePadding(top = if (readerIsActive) 0 else navHostBaseTop + bars.top)
            // Navigation bar: lift the bottom-nav icons above the back/home buttons
            // while the bar's background keeps drawing edge-to-edge behind them.
            navView.updatePadding(bottom = navViewBaseBottom + bars.bottom)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(navigationDrawer) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(
                left = drawerBaseLeft + bars.left,
                top = drawerBaseTop + bars.top,
                right = drawerBaseRight + bars.right,
                bottom = drawerBaseBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(container)
        ViewCompat.requestApplyInsets(navigationDrawer)
    }

    /**
     * Matches the system-bar icon/text color to the active theme. The bars are
     * transparent (edge-to-edge), so the default light (white) icons disappear
     * against the light theme's pale background. Request dark icons in light/E-ink
     * mode and light icons in dark mode.
     */
    private fun applySystemBarIconColors() {
        val isNight = (resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
    }

    /**
     * Bind the single app-wide scan progress bar to [ScanState]: it shows for
     * the real duration of any scan, and when a scan finishes we post a
     * "N books added" snackbar (or a "Scan complete" toast when nothing was
     * added).
     */
    private fun setupScanProgress() {
        scanProgress = findViewById(R.id.scan_progress)
        ViewCompat.setOnApplyWindowInsetsListener(scanProgress) { view, insets ->
            val topInset = insets.getInsets(WindowInsetsCompat.Type.systemBars()).top
            (view.layoutParams as? android.widget.RelativeLayout.LayoutParams)?.topMargin = topInset
            view.layoutParams = view.layoutParams
            insets
        }
        ScanState.isScanning.asLiveData().observe(this) { scanning ->
            if (scanning) scanProgress.show() else scanProgress.hide()
        }
        ScanState.scanResults.asLiveData().observe(this) { added ->
            if (added == null) return@observe
            if (added > 0) {
                val msg = if (added == 1) "1 book added" else "$added books added"
                Snackbar
                    .make(findViewById(R.id.container), msg, Snackbar.LENGTH_LONG)
                    .show()
                lifecycleScope.launch { removeDuplicateBooks(repository) }
            } else {
                Toast.makeText(this, R.string.msg_scan_complete, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupGlobalMiniPlayer() {
        miniPlayerContainer = findViewById(R.id.mini_player_container)
        miniPlayerRoot = findViewById(R.id.mini_player_root)
        miniPlayerImg = findViewById(R.id.miniplayerImg)
        miniPlayerTitle = findViewById(R.id.mplayerTitle)
        miniPlayerAuthor = findViewById(R.id.textView)
        miniPlayBtn = findViewById(R.id.miniPlayBtn)
        miniPlayButtonAnimator = PlaybackButtonAnimator(
            button = miniPlayBtn,
            playDrawable = R.drawable.ic_btn_play_m,
            pauseDrawable = R.drawable.ic_btn_stop_m,
            loadingBackgroundColor = android.R.color.white,
            loadingForegroundColor = R.color.color_accent,
            loadingSizeDp = 48,
        )
        miniRewindBtn = findViewById(R.id.miniRewindBtn)
        miniRewindValue = findViewById(R.id.miniRewindValue)

        playbackPreferences().registerOnSharedPreferenceChangeListener(skipPreferenceListener)
        resetMiniRewindAppearance()

        val player = audioBookPlayer

        miniPlayBtn.setOnClickListener {
            if (player.isPlaying()) {
                player.pause()
            } else {
                val active = player.activeBook ?: return@setOnClickListener
                miniPlayButtonAnimator.renderLoadingRequest()
                if (active.origin == MediaOrigin.AUDIOBOOKSHELF) {
                    lifecycleScope.launch {
                        if (!runCatching { audiobookshelfPlayback.play(active) }.getOrDefault(false)) {
                            miniPlayButtonAnimator.render(player.state)
                            Toast.makeText(
                                this@MainActivity,
                                R.string.msg_audiobookshelf_playback_is_unavailable_on_this_network,
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                } else {
                    player.play()
                }
            }
        }

        miniRewindBtn.setOnClickListener {
            val configuredSeconds = playbackPreferences().getInt("skip_backward", 15)
            val skipSeconds = miniSkipBackwardSequence.next(
                configuredSeconds,
                SystemClock.elapsedRealtime()
            )
            miniRewindValue.text = formatSkipDuration(skipSeconds)
            setMiniRewindTriggered()
            player.seekCurrentBookBy(-skipSeconds.toFloat())
            miniSkipResetHandler.removeCallbacks(resetMiniSkipBackwardRunnable)
            miniSkipResetHandler.postDelayed(
                resetMiniSkipBackwardRunnable,
                SKIP_REPEAT_WINDOW_MILLIS
            )
        }

        miniPlayerRoot.setOnClickListener {
            val navHostFragment = supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
            navHostFragment.navController.navigate(R.id.navigation_player)
        }

        playerListener = object : PlayListener {
            override fun onProgressUpdate(
                file: AudioFile,
                book: AudioBook,
                elapsedTime: Float,
                duration: Float,
                totalElapsedTime: Float,
                totalDuration: Float
            ) {}
            override fun onBookStarted(file: AudioFile, book: AudioBook) {
                // Don't mark the audiobook as the "last opened" item here: this also
                // fires for the *paused* restore at startup (ExoPlayer reports a book
                // as "began playback" on STATE_READY even while paused). The marking is
                // done from the PLAYING state below, which the restore never reaches.
                runOnUiThread { updateMiniPlayerUI(book, player.state) }
            }
        }

        stateListener = StateListener { state ->
            // Playback genuinely starting makes the audiobook the most-recently-opened
            // item, so the mini-player should win over an ebook. The startup restore
            // stays PAUSED and never triggers this.
            if (state == State.PLAYING) setLastItemIsEbook(false)
            runOnUiThread { updateMiniPlayerUI(player.getCurrentBook(), state) }
        }

        player.addPlayListener(playerListener!!)
        player.addStateListener(stateListener!!)

        val navView: BottomNavigationView = findViewById(R.id.nav_view)

        val navHostFragment = supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        val navController = navHostFragment.navController
        navView.setupWithNavController(navController)
        navView.setOnItemReselectedListener { item ->
            if (
                item.itemId == R.id.navigation_home &&
                navController.currentDestination?.id in setOf(
                    R.id.navigation_statistics,
                    R.id.navigation_bookmark,
                    R.id.navigation_history
                )
            ) {
                navController.popBackStack(R.id.navigation_home, false)
            }
        }

        // Initial state
        val currentBook = player.getCurrentBook()
        if (currentBook != null) {
            updateMiniPlayerUI(currentBook, player.state)
        } else {
            updateMiniPlayerVisibility(navController.currentDestination?.id)
        }

        navController.addOnDestinationChangedListener { controller, destination, _ ->
            if (destination.id == R.id.navigation_ebook_reader) {
                setLastItemIsEbook(true)
            }
            val playerInBackStack = destination.id != R.id.navigation_player && try {
                controller.getBackStackEntry(R.id.navigation_player)
                true
            } catch (e: IllegalArgumentException) {
                false
            }
            updateMiniPlayerVisibility(destination.id)
            navView.visibility = if (destination.id == R.id.navigation_ebook_reader
                || destination.id == R.id.navigation_player
                || playerInBackStack) View.GONE else View.VISIBLE

            // Let the reader draw edge-to-edge behind the status bar; re-apply insets
            // so the nav host's top padding updates for the new destination.
            val readerActiveNow = destination.id == R.id.navigation_ebook_reader
            if (readerActiveNow != readerIsActive) {
                readerIsActive = readerActiveNow
                findViewById<View>(R.id.container)?.let { ViewCompat.requestApplyInsets(it) }
            }

            // Manually highlight Bookshelf tab when in Tracks view (only when not reached from player)
            if (destination.id == R.id.navigation_tracks && !playerInBackStack) {
                navView.menu.findItem(R.id.navigation_bookshelf)?.isChecked = true
            }
            if (destination.id == R.id.navigation_statistics ||
                destination.id == R.id.navigation_bookmark ||
                destination.id == R.id.navigation_history
            ) {
                navView.menu.findItem(R.id.navigation_home)?.isChecked = true
            }
        }
    }

    /**
     * Records whether the most-recently-opened item is an ebook (vs an audiobook) —
     * the fallback signal that hides/shows the audiobook-only mini-player. Active
     * audiobook playback overrides it until playback is paused or completed. Updated
     * only on genuine opens, never by the paused audiobook restore at startup.
     */
    private fun setLastItemIsEbook(value: Boolean) {
        if (lastItemIsEbook == value) return
        lastItemIsEbook = value
        getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            .edit { putBoolean("last_item_is_ebook", value) }
        runOnUiThread { updateMiniPlayerVisibility() }
    }

    private fun updateMiniPlayerVisibility(destinationId: Int? = null) {
        val player = audioBookPlayer
        val navHostFragment = supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
        val navController = navHostFragment?.navController
        val currentId = destinationId ?: navController?.currentDestination?.id

        val playerInBackStack = currentId != R.id.navigation_player && navController != null && try {
            navController.getBackStackEntry(R.id.navigation_player)
            true
        } catch (e: IllegalArgumentException) {
            false
        }

        val isPlayerFragment = currentId == R.id.navigation_player
        val isReaderFragment = currentId == R.id.navigation_ebook_reader
        val activeBook = player.activeBook
        // Opening an ebook still records it as the most-recently-opened item, but it
        // must not take ownership of the mini player while an audiobook continues in
        // the background. STALLED also counts because requested playback may buffer.
        val audiobookOwnsCurrentSelection = shouldPreferActiveAudiobook(activeBook, player.state)
        val shouldShow = !isPlayerFragment &&
            !isReaderFragment &&
            !playerInBackStack &&
            activeBook != null &&
            (!lastItemIsEbook || audiobookOwnsCurrentSelection)

        android.util.Log.d("MINI", "VisibilityCheck: shouldShow=$shouldShow, currentId=$currentId, hasBook=${activeBook != null}, bookName=${activeBook?.name}")

        miniPlayerContainer.visibility = if (shouldShow) View.VISIBLE else View.GONE
        miniPlayerRoot.visibility = if (shouldShow) View.VISIBLE else View.GONE

        if (shouldShow) {
            miniPlayerContainer.requestLayout()
            miniPlayerRoot.requestLayout()
            android.util.Log.d("MINI", "Visibility applied: VISIBLE")
        } else {
            android.util.Log.d("MINI", "Visibility applied: GONE")
        }
    }

    private fun updateMiniPlayerUI(book: AudioBook?, state: State) {
        android.util.Log.d("MINI", "updateUI: book=${book?.name}, state=$state")

        if (book == null) {
            updateMiniPlayerVisibility()
            return
        }

        miniPlayerTitle.text = book.name
        miniPlayerAuthor.text = book.author
        miniPlayButtonAnimator.render(state)

        loadCover(book.albumArtURL, miniPlayerImg)
        updateMiniPlayerVisibility()
    }

    private fun loadCover(url: String, imageView: ImageView) {
        if (url.isEmpty()) {
            imageView.setImageResource(R.drawable.book_default)
            return
        }

        lifecycleScope.launch(Dispatchers.Main) {
            try {
                val bitmap = withContext(Dispatchers.IO) {
                    if (url.startsWith("content://")) {
                        val uri = Uri.parse(url)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, _, _ ->
                                decoder.setTargetSize(200, 200) // Small for mini-player
                                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                            }
                        } else {
                            @Suppress("DEPRECATION")
                            val original = MediaStore.Images.Media.getBitmap(contentResolver, uri)
                            Bitmap.createScaledBitmap(original, 200, 200, true)
                        }
                    } else {
                        val filePath = if (url.startsWith("file://")) url.substring(7) else url
                        ImageUtils.decodeSampledBitmapFromFile(filePath, 200, 200)
                    }
                }

                if (bitmap != null) {
                    imageView.setImageBitmap(bitmap)
                } else {
                    imageView.setImageResource(R.drawable.book_default)
                }
            } catch (e: Exception) {
                imageView.setImageResource(R.drawable.book_default)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            val navHostFragment = supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
            val currentFragment = navHostFragment?.childFragmentManager?.fragments?.firstOrNull { it.isVisible }

            if (currentFragment is com.krossreg.frostbooksplayer.ui.reader.EbookReaderFragment) {
                if (currentFragment.handleVolumeKeys(keyCode)) {
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStart() {
        super.onStart()
        miniSkipResetHandler.removeCallbacks(resetMiniSkipBackwardRunnable)
        miniSkipBackwardSequence.reset()
        if (::miniRewindValue.isInitialized) resetMiniRewindAppearance()
        val player = audioBookPlayer
        updateMiniPlayerUI(player.getCurrentBook(), player.state)
        lifecycleScope.launch {
            if (player.activeBook?.origin == MediaOrigin.AUDIOBOOKSHELF) {
                runCatching { audiobookshelfPlayback.refreshActiveProgress() }
                updateMiniPlayerUI(player.getCurrentBook(), player.state)
            }
            AudiobookshelfSyncScheduler.refreshIfStale(
                applicationContext,
                database.getAudiobookshelfDao(),
            )
        }
    }

    override fun onDestroy() {
        if (::miniPlayButtonAnimator.isInitialized) miniPlayButtonAnimator.dispose()
        super.onDestroy()
        miniSkipResetHandler.removeCallbacks(resetMiniSkipBackwardRunnable)
        playbackPreferences().unregisterOnSharedPreferenceChangeListener(skipPreferenceListener)
        playerListener?.let { audioBookPlayer.removePlayListener(it) }
        stateListener?.let { audioBookPlayer.removeStateListener(it) }
    }

    private fun playbackPreferences(): SharedPreferences =
        getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)

    private fun updateMiniRewindValue() {
        miniRewindValue.text = formatSkipDuration(
            playbackPreferences().getInt("skip_backward", 15).toLong()
        )
    }

    private fun setMiniRewindTriggered() {
        val triggeredColor = getColor(R.color.colorSkipTriggered)
        miniRewindBtn.setColorFilter(triggeredColor)
        miniRewindValue.setTextColor(triggeredColor)
    }

    private fun resetMiniRewindAppearance() {
        miniRewindBtn.clearColorFilter()
        miniRewindValue.setTextColor(getColor(R.color.color_accent))
        updateMiniRewindValue()
    }

    private fun selectFolderForResult() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        resultLauncher.launch(intent)
    }


}

internal fun buildFeedbackMailtoUri(recipient: String, subject: String, body: String): Uri {
    val encodedRecipient = Uri.encode(recipient, "@,")
    return Uri.parse(
        "mailto:$encodedRecipient" +
            "?subject=${Uri.encode(subject)}" +
            "&body=${Uri.encode(body)}"
    )
}
