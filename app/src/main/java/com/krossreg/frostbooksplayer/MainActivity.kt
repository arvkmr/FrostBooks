package com.krossreg.frostbooksplayer

import androidx.appcompat.app.AppCompatDelegate
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.setupWithNavController
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.example.pocket_tts_engine.PocketTtsLanguage
import com.example.pocket_tts_engine.PocketTtsManager
import com.krossreg.frostbooksplayer.ui.toAudioBook
import androidx.lifecycle.lifecycleScope
import com.krossreg.frostbooksplayer.ui.walkthrough.WalkthroughActivity
import com.krossreg.frostbooksplayer.utils.DeviceUtils
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.provider.MediaStore
import android.view.View
import android.view.KeyEvent
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import java.io.File
import com.krossreg.frostbooksplayer.core.PlayListener
import com.krossreg.frostbooksplayer.core.State
import com.krossreg.frostbooksplayer.core.StateListener


class MainActivity : AppCompatActivity() {

    lateinit var database: AudioDatabase
        private set

    private var playerListener: PlayListener? = null
    private var stateListener: StateListener? = null
    private var libraryLoaded = false
    private var lastItemIsEbook: Boolean = false

    // Miniplayer views
    private lateinit var miniPlayerContainer: View
    private lateinit var miniPlayerRoot: View
    private lateinit var miniPlayerImg: ImageView
    private lateinit var miniPlayerTitle: TextView
    private lateinit var miniPlayerAuthor: TextView
    private lateinit var miniPlayBtn: ImageButton
    private lateinit var miniRewindBtn: ImageButton

    override fun onCreate(savedInstanceState: Bundle?) {
        val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        lastItemIsEbook = sharedPref.getBoolean("last_item_is_ebook", false)

        // E-ink Auto-detection on first launch
        if (!sharedPref.contains("app_theme") && DeviceUtils.isEinkDevice()) {
            sharedPref.edit { putString("app_theme", "eink") }
        }

        val theme = sharedPref.getString("app_theme", "system")
        when (theme) {
            "light" -> {
                AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
                setTheme(R.style.AppTheme)
            }
            "dark" -> {
                AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
                setTheme(R.style.AppTheme)
            }
            "eink" -> {
                AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
                setTheme(R.style.AppTheme_Eink)
            }
            "system" -> {
                AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
                setTheme(R.style.AppTheme)
            }
        }

        database = AudioDatabase.getDatabase(this)
        PlayerInstance.initialize(
            applicationContext,
            database.getBookmarkDao(),
            database.getAudioFileDao(),
            database.getAudioBookDao()
        )

        super.onCreate(savedInstanceState)

        // Check if this is the first launch and walkthrough hasn't been completed
        if (WalkthroughActivity.isFirstLaunch(this)) {
            val intent = Intent(this, WalkthroughActivity::class.java)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            startActivity(intent)
            finish()
            return
        }

        setContentView(R.layout.activity_main)

        // Initialize PocketTTS with user preferences
        lifecycleScope.launch {
            val ttsManager = PocketTtsManager.getInstance(applicationContext)

            // Fetch saved preferences (matching SettingsViewModel defaults)
            val ttsPrefs = getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val languageCode = ttsPrefs.getString("tts_language", "en") ?: "en"
            val language = PocketTtsLanguage.fromCode(languageCode)
            val baseVoice = ttsPrefs.getString("tts_voice", "alba") ?: "alba"
            val voice = getSpeedAwareVoiceName(applicationContext, baseVoice)

            ttsManager.start(language, voice)
        }
        
        val repository = AudioRepository(
            database.getAudioBookDao(),
            database.getAudioFileDao(),
            database.getBookmarkDao(),
            database.getCollectionDao(),
            database.getEbookDao()
        )

        // Clean up duplicates and rescan on startup
        lifecycleScope.launch {
            removeDuplicateBooks(repository)
        }

        setupGlobalMiniPlayer()

        // Check if there was a last playing book and resume it
        val lastBookId = sharedPref.getLong("last_book_id", -1L)
        android.util.Log.d("MINI", "Restoring last book ID: $lastBookId")
        
        lifecycleScope.launch {
            val repository = AudioRepository(
                database.getAudioBookDao(),
                database.getAudioFileDao(),
                database.getBookmarkDao(),
                database.getCollectionDao(),
                database.getEbookDao()
            )

            val allBooks = withContext(Dispatchers.IO) { repository.getAllAudioBooksSync() }
            android.util.Log.d("MINI", "Restoration: DB has ${allBooks.size} books")

            val bookAndFiles = if (lastBookId != -1L) {
                withContext(Dispatchers.IO) { database.getAudioBookDao().getAudioBookSync(lastBookId) }
            } else {
                android.util.Log.d("MINI", "No last_book_id found, trying to find most recent book from DB")
                allBooks.filter { !it.book.isFinished && it.book.lastActivity > 0 }
                    .maxByOrNull { it.book.lastActivity }
            }

            val mostRecentEbook = withContext(Dispatchers.IO) {
                database.getEbookDao().getMostRecentlyActiveEbook()
            }
            val ebookLastActivity = mostRecentEbook?.lastActivity ?: 0L
            val audiobookLastActivity = bookAndFiles?.book?.lastActivity ?: 0L

            if (bookAndFiles != null && audiobookLastActivity >= ebookLastActivity) {
                val book = bookAndFiles.toAudioBook()
                val player = PlayerInstance.getInstance()
                player.activeBook = book

                // Resume at last file and position
                val lastFileIndex = book.currentIndex
                if (lastFileIndex in book.audioFileList.indices) {
                    val lastFile = book.audioFileList[lastFileIndex]
                    player.resumeRestored(lastFile, lastFile.elapsedSeconds)
                    android.util.Log.d("MINI", "Restored book: ${book.name} at index $lastFileIndex, pos ${lastFile.elapsedSeconds}")
                    updateMiniPlayerUI(book, State.PAUSED)
                } else if (book.audioFileList.isNotEmpty()) {
                    player.resumeRestored(book.audioFileList[0], book.audioFileList[0].elapsedSeconds)
                    android.util.Log.d("MINI", "Restored book: ${book.name} at start")
                    updateMiniPlayerUI(book, State.PAUSED)
                }
            } else if (bookAndFiles != null) {
                android.util.Log.d("MINI", "Skipping audiobook restore — ebook was more recently active")
            } else {
                android.util.Log.d("MINI", "No book to restore found in DB")
            }
        }

        // SAF (Storage Access Framework) doesn't require READ/WRITE_EXTERNAL_STORAGE permissions
        // So we can directly check and load the library
        checkAndLoadLibrary()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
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
        val repository = AudioRepository(database.getAudioBookDao(), database.getAudioFileDao(), database.getBookmarkDao(), database.getCollectionDao(), database.getEbookDao())
        
        // First check if database already has books - if so, library is already loaded
        lifecycleScope.launch {
            val existingBooks = withContext(Dispatchers.IO) { repository.getAllAudioBooksSync() }
            if (existingBooks.isNotEmpty()) {
                android.util.Log.d("MainActivity", "Database already has ${existingBooks.size} books, library is loaded")
                libraryLoaded = true
                return@launch
            }
            
            // Database is empty, try to load from stored URI
            if (!baseUri.isNullOrEmpty()) {
                val base: Uri = Uri.parse(baseUri)
                android.util.Log.d("MainActivity", "Checking library URI: $baseUri")
                
                // Check if we still have persisted permission to access this URI
                // Compare URI strings for reliable matching
                val hasPermission = contentResolver.persistedUriPermissions.any { 
                    it.uri.toString() == base.toString() && (it.isReadPermission || it.isWritePermission) 
                }
                
                android.util.Log.d("MainActivity", "Has permission: $hasPermission")
                android.util.Log.d("MainActivity", "Persisted permissions count: ${contentResolver.persistedUriPermissions.size}")
                
                if (hasPermission) {
                    try {
                        android.util.Log.d("MainActivity", "Loading library from persisted URI")
                        LibraryBuilderSAF(base, applicationContext, repository)
                        libraryLoaded = true
                    } catch (e: Exception) {
                        // Any exception means we can't load the library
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
                    repository.deleteAudioBook(duplicate.book)
                    val files = repository.getAudioFilesFor(duplicate.book.audioBookId.toString())
                    for (file in files) {
                        repository.deleteAudioFile(file.path)
                    }
                }
            }
        }
    }

    private fun getSpeedAwareVoiceName(context: Context, baseVoiceName: String): String {
        val sharedPrefs = context.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val speed = sharedPrefs.getString("tts_speed", "normal") ?: "normal"
        val suffix = when (speed) {
            "fast" -> "_fast"
            "brisk" -> "_brisk"
            "turbo" -> "_very_fast"
            else -> "_normal"
        }
        val cleanBaseName = baseVoiceName.removeSuffix(".safetensors")
            .removeSuffix("_very_fast")
            .removeSuffix("_fast")
            .removeSuffix("_brisk")
            .removeSuffix("_normal")
            
        val voicesDir = File(context.filesDir, "pocket_tts/voices")
        val suffixedName = "$cleanBaseName$suffix.safetensors"
        
        return if (File(voicesDir, suffixedName).exists()) {
            suffixedName
        } else {
            "$cleanBaseName.safetensors"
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
                val database = AudioDatabase.getDatabase(this)
                val repository = AudioRepository(
                    database.getAudioBookDao(),
                    database.getAudioFileDao(),
                    database.getBookmarkDao(),
                    database.getCollectionDao(),
                    database.getEbookDao()
                )

                val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                contentResolver.takePersistableUriPermission(uri, takeFlags)

                val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                sharedPref.edit { putString(getString(R.string.pref_key_books_directory), uri.toString()) }
                
                android.util.Log.d("MainActivity", "Library selected and persisted: $uri")
                LibraryBuilderSAF(uri, applicationContext, repository)
                libraryLoaded = true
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
        miniRewindBtn = findViewById(R.id.miniRewindBtn)

        val player = PlayerInstance.getInstance()

        miniPlayBtn.setOnClickListener {
            if (player.isPlaying()) {
                player.pause()
            } else {
                player.play()
            }
        }

        miniRewindBtn.setOnClickListener {
            val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val skipBackward = sharedPref.getInt("skip_backward", 15)
            player.seekCurrentBookBy(-skipBackward.toFloat())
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
                lastItemIsEbook = false
                getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                    .edit { putBoolean("last_item_is_ebook", false) }
                runOnUiThread { updateMiniPlayerUI(book, player.state) }
            }
        }

        stateListener = StateListener { state ->
            runOnUiThread { updateMiniPlayerUI(player.getCurrentBook(), state) }
        }

        player.addPlayListener(playerListener!!)
        player.addStateListener(stateListener!!)

        val navView: BottomNavigationView = findViewById(R.id.nav_view)

        val navHostFragment = supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        val navController = navHostFragment.navController
        navView.setupWithNavController(navController)

        // Initial state
        val currentBook = player.getCurrentBook()
        if (currentBook != null) {
            updateMiniPlayerUI(currentBook, player.state)
        } else {
            updateMiniPlayerVisibility(navController.currentDestination?.id)
        }

        navController.addOnDestinationChangedListener { controller, destination, _ ->
            if (destination.id == R.id.navigation_ebook_reader) {
                lastItemIsEbook = true
                getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                    .edit { putBoolean("last_item_is_ebook", true) }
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

            // Manually highlight Bookshelf tab when in Tracks view (only when not reached from player)
            if (destination.id == R.id.navigation_tracks && !playerInBackStack) {
                navView.menu.findItem(R.id.navigation_bookshelf)?.isChecked = true
            }
        }
    }

    private fun updateMiniPlayerVisibility(destinationId: Int? = null) {
        val player = PlayerInstance.getInstance()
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
        val shouldShow = !isPlayerFragment && !isReaderFragment && !playerInBackStack && activeBook != null && !lastItemIsEbook
        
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
        miniPlayBtn.setImageResource(
            if (state == State.PLAYING) R.drawable.ic_btn_stop_m else R.drawable.ic_btn_play_m
        )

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
                        val file = File(filePath)
                        if (file.exists()) {
                            val options = BitmapFactory.Options().apply {
                                inJustDecodeBounds = true
                            }
                            BitmapFactory.decodeFile(filePath, options)
                            
                            options.inSampleSize = calculateInSampleSize(options, 200, 200)
                            options.inJustDecodeBounds = false
                            
                            BitmapFactory.decodeFile(filePath, options)
                        } else null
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

    private fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
        val (height: Int, width: Int) = options.outHeight to options.outWidth
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight: Int = height / 2
            val halfWidth: Int = width / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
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
        val player = PlayerInstance.getInstance()
        updateMiniPlayerUI(player.getCurrentBook(), player.state)
    }

    override fun onDestroy() {
        super.onDestroy()
        playerListener?.let { PlayerInstance.getInstance().removePlayListener(it) }
        stateListener?.let { PlayerInstance.getInstance().removeStateListener(it) }
    }

    private fun selectFolderForResult() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        resultLauncher.launch(intent)
    }


}
