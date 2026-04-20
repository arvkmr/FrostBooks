package com.krossreg.krossbooksmanagerplayer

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
import com.krossreg.krossbooksmanagerplayer.core.db.AudioDatabase
import com.krossreg.krossbooksmanagerplayer.core.LibraryBuilderSAF
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import com.krossreg.krossbooksmanagerplayer.core.AudioBook
import com.krossreg.krossbooksmanagerplayer.core.AudioFile
import kotlinx.coroutines.launch
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookAndFiles
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookEntity
import com.krossreg.krossbooksmanagerplayer.core.db.AudioBookFileEntity


import com.krossreg.krossbooksmanagerplayer.core.PlayListener
import com.krossreg.krossbooksmanagerplayer.core.State
import com.krossreg.krossbooksmanagerplayer.core.StateListener
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.provider.MediaStore
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import java.io.File


class MainActivity : AppCompatActivity() {

    lateinit var database: AudioDatabase
        private set

    private var playerListener: PlayListener? = null
    private var stateListener: StateListener? = null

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
        val theme = sharedPref.getString("app_theme", "system")
        when (theme) {
            "light" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
            "dark" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
            "system" -> AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        }

        super.onCreate(savedInstanceState)

        database = AudioDatabase.getDatabase(this)
        val repository = AudioRepository(
            database.getAudioBookDao(),
            database.getAudioFileDao(),
            database.getBookmarkDao(),
            database.getCollectionDao()
        )

        // Clean up duplicates and rescan on startup
        kotlinx.coroutines.MainScope().launch {

                removeDuplicateBooks(repository)

        }

        PlayerInstance.initialize(
            applicationContext,
            database.getBookmarkDao(),
            database.getAudioFileDao(),
            database.getAudioBookDao()
        )

        // Check if there was a last playing book and resume it
        val lastBookId = sharedPref.getLong("last_book_id", -1L)
        if (lastBookId != -1L) {
            val repository = AudioRepository(database.getAudioBookDao(), database.getAudioFileDao(), database.getBookmarkDao(), database.getCollectionDao())
            kotlinx.coroutines.MainScope().launch {
                val bookAndFiles = database.getAudioBookDao().getAudioBookSync(lastBookId)
                if (bookAndFiles != null) {
                    val book = AudioBook()
                    book.audioBookId = bookAndFiles.book.audioBookId
                    book.name = bookAndFiles.book.name
                    book.author = bookAndFiles.book.author
                    book.albumArtURL = bookAndFiles.book.imageURL
                    book.narrator = bookAndFiles.book.narrator
                    
                    for (fileEntity in bookAndFiles.bookFiles) {
                        book.audioFileList.add(AudioFile(
                            fileEntity.id.toLong(),
                            fileEntity.index ?: 0,
                            fileEntity.path,
                            fileEntity.name,
                            fileEntity.durationInSecs,
                            fileEntity.elapsedSeconds,
                            fileEntity.audioBookId,
                            fileEntity.startTimeMs,
                            fileEntity.size
                        ))
                    }
                    
                    val player = PlayerInstance.getInstance()
                    player.activeBook = book
                    
                    // Resume at last file and position
                    val lastFileIndex = bookAndFiles.book.currentIndex
                    if (lastFileIndex >= 0 && lastFileIndex < book.audioFileList.size) {
                        val lastFile = book.audioFileList[lastFileIndex]
                        player.resumeRestored(lastFile, lastFile.elapsedSeconds)
                        
                        // Force UI update for miniplayer
                        runOnUiThread {
                            updateMiniPlayerUI(book, State.PAUSED)
                        }
                    } else if (book.audioFileList.isNotEmpty()) {
                        player.resumeRestored(book.audioFileList[0], book.audioFileList[0].elapsedSeconds)
                        runOnUiThread {
                            updateMiniPlayerUI(book, State.PAUSED)
                        }
                    }
                }
            }
        }

        setContentView(R.layout.activity_main)

        setupGlobalMiniPlayer()

        val navView: BottomNavigationView = findViewById(R.id.nav_view)

        val navHostFragment = supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        val navController = navHostFragment.navController

        // Passing each menu ID as a set of Ids because each
        // menu should be considered as top level destinations.
        val appBarConfiguration = AppBarConfiguration(setOf(
            R.id.navigation_home, R.id.navigation_bookshelf, R.id.navigation_bookmark, R.id.navigation_settings
        ))
      //  setupActionBarWithNavController(navController, appBarConfiguration)
        navView.setupWithNavController(navController)
        //to ask for user permission to access  storage on their phone



        if ( ContextCompat.checkSelfPermission( this, Manifest.permission.WRITE_EXTERNAL_STORAGE ) != PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission( this, Manifest.permission.READ_EXTERNAL_STORAGE ) != PackageManager.PERMISSION_GRANTED ) {

            ActivityCompat.requestPermissions(
                this, arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ), 1001 )
        }
        else {
            val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val baseUri = sharedPref.getString(getString(R.string.books_directory), "")

            val repository = AudioRepository(database.getAudioBookDao(), database.getAudioFileDao(), database.getBookmarkDao(), database.getCollectionDao())
            if (!baseUri.isNullOrEmpty()) {
                val base: Uri = Uri.parse(baseUri)
                // Check if we still have persisted permission to access this URI
                val hasPermission = contentResolver.persistedUriPermissions.any { it.uri == base && (it.isReadPermission || it.isWritePermission) }
                if (hasPermission) {
                    try {
                        LibraryBuilderSAF(base, applicationContext, repository)
                    } catch (e: SecurityException) {
                        selectFolderForResult()
                    }
                } else {
                    selectFolderForResult()
                }
            } else {
                selectFolderForResult()
            }
        }

    }

    private suspend fun removeDuplicateBooks(repository: AudioRepository) {
        val allBooks = repository.getAllAudioBooksSync()
        val seenSources = mutableSetOf<String>()
        val duplicates = mutableListOf<AudioBookAndFiles>()

        for (bookAndFiles in allBooks) {
            val source = bookAndFiles.book.source
            if (seenSources.contains(source)) {
                duplicates.add(bookAndFiles)
            } else {
                seenSources.add(source)
            }
        }

        for (duplicate in duplicates) {
            repository.deleteAudioBook(duplicate.book)
            val files = repository.getAudioFilesFor(duplicate.book.audioBookId.toString())
            for (file in files) {
                repository.deleteAudioFile(file.path)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if(requestCode == 1001) {

            selectFolderForResult()

        }
    }


    private var resultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            // There are no request codes
            result?.data?.also { it1 ->

                val database by lazy { AudioDatabase.getDatabase(this) }
                val repository by lazy { AudioRepository( database.getAudioBookDao() , database.getAudioFileDao(), database.getBookmarkDao(), database.getCollectionDao() ) }
                //dumpDirData(it.data)
                it1.data?.let {

                    val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    contentResolver.takePersistableUriPermission(it, takeFlags)

                    val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                    sharedPref.edit().putString(getString(R.string.books_directory), it.toString()).apply()
                    LibraryBuilderSAF(it, applicationContext, repository) }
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
            override fun onProgressUpdate(file: AudioFile, book: AudioBook, elapsedTime: Float, duration: Float) {}
            override fun onBookStarted(file: AudioFile, book: AudioBook) {
                runOnUiThread { updateMiniPlayerUI(book, player.state) }
            }
        }

        stateListener = StateListener { state ->
            runOnUiThread { updateMiniPlayerUI(player.getCurrentBook(), state) }
        }

        player.addPlayListener(playerListener!!)
        player.addStateListener(stateListener!!)

        val navHostFragment = supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        val navController = navHostFragment.navController

        // Initial state
        updateMiniPlayerVisibility(navController.currentDestination?.id)
        updateMiniPlayerUI(player.getCurrentBook(), player.state)

        navController.addOnDestinationChangedListener { _, destination, _ ->
            updateMiniPlayerVisibility(destination.id)
        }
    }

    private fun updateMiniPlayerVisibility(destinationId: Int?) {
        val player = PlayerInstance.getInstance()
        val isPlayerFragment = destinationId == R.id.navigation_player
        val shouldShow = !isPlayerFragment && player.activeBook != null
        
        miniPlayerContainer.visibility = if (shouldShow) View.VISIBLE else View.GONE
        miniPlayerRoot.visibility = if (shouldShow) View.VISIBLE else View.GONE
    }

    private fun updateMiniPlayerUI(book: AudioBook?, state: State) {
        val navHostFragment = supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
        updateMiniPlayerVisibility(navHostFragment.navController.currentDestination?.id)

        if (book == null) {
            return
        }

        miniPlayerTitle.text = book.name
        miniPlayerAuthor.text = book.author
        miniPlayBtn.setImageResource(
            if (state == State.PLAYING) R.drawable.ic_btn_stop_m else R.drawable.ic_btn_play_m
        )

        loadCover(book.albumArtURL, miniPlayerImg)
    }

    private fun loadCover(url: String, imageView: ImageView) {
        if (url.isEmpty()) {
            imageView.setImageResource(R.drawable.book_default)
            return
        }

        try {
            val bitmap = if (url.startsWith("content://")) {
                val uri = Uri.parse(url)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri))
                } else {
                    @Suppress("DEPRECATION")
                    MediaStore.Images.Media.getBitmap(contentResolver, uri)
                }
            } else {
                val filePath = if (url.startsWith("file://")) url.substring(7) else url
                val file = File(filePath)
                if (file.exists()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file))
                    } else {
                        BitmapFactory.decodeFile(filePath)
                    }
                } else null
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
