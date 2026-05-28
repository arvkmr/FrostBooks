package com.krossreg.frostbooksplayer.ui

import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import java.io.File
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.google.android.gms.cast.framework.CastButtonFactory
import androidx.mediarouter.app.MediaRouteButton
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.PlayListener
import com.krossreg.frostbooksplayer.core.State
import com.krossreg.frostbooksplayer.core.StateListener
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.Bookmark
import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.krossreg.frostbooksplayer.ui.toAudioBook

/**
 * A simple [Fragment] subclass.
 * Use the [PlayerFragment.newInstance] factory method to
 * create an instance of this fragment.
 */
class PlayerFragment : Fragment(), PlayListener, StateListener {

    private lateinit var player: com.krossreg.frostbooksplayer.core.AudioBookPlayer
    private lateinit var viewModel: BookmarksViewModel
    private lateinit var adapter: BookmarksRecyclerAdapter
    private var isSeeking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val start = System.currentTimeMillis()
        android.util.Log.d("PERF", "PlayerFragment.onCreate starting")
        super.onCreate(savedInstanceState)
        player = PlayerInstance.getInstance()
        player.addPlayListener(this)
        player.addStateListener(this)
        android.util.Log.d("PERF", "PlayerFragment.onCreate finished in ${System.currentTimeMillis() - start}ms")
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val start = System.currentTimeMillis()
        android.util.Log.d("PERF", "PlayerFragment.onCreateView starting")
        val view = inflater.inflate(R.layout.player_fragment, container, false)
        android.util.Log.d("PERF", "PlayerFragment.onCreateView finished in ${System.currentTimeMillis() - start}ms")
        return view
    }

    private lateinit var stopBtn: ImageButton
    private lateinit var progressBar: SeekBar
    private lateinit var trackStart: TextView
    private lateinit var trackEnd: TextView
    private lateinit var chapterProgressBar: SeekBar
    private lateinit var chapterStart: TextView
    private lateinit var chapterEnd: TextView
    private lateinit var chapterTitle: TextView
    private lateinit var bookTitle: TextView
    private lateinit var author: TextView
    private lateinit var coverImg: ImageView

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val startOverall = System.currentTimeMillis()
        android.util.Log.d("PERF", "PlayerFragment.onViewCreated starting")
        super.onViewCreated(view, savedInstanceState)

        // ... find views ...
        stopBtn = view.findViewById(R.id.stopBtn)
        progressBar = view.findViewById(R.id.progressBar)
        trackStart = view.findViewById(R.id.trackStart)
        trackEnd = view.findViewById(R.id.trackEnd)
        chapterProgressBar = view.findViewById(R.id.chapterProgressBar)
        chapterStart = view.findViewById(R.id.chapterStart)
        chapterEnd = view.findViewById(R.id.chapterEnd)
        chapterTitle = view.findViewById(R.id.chapterTitle)
        bookTitle = view.findViewById(R.id.bookTitle)
        author = view.findViewById(R.id.author)
        coverImg = view.findViewById(R.id.coverImg)

        val backBtn = view.findViewById<ImageButton>(R.id.backBtn)
        val forwardBtn = view.findViewById<ImageButton>(R.id.forwardBtn)
        val leftRotate = view.findViewById<ImageButton>(R.id.leftRotate)
        val rightRotate = view.findViewById<ImageButton>(R.id.rightRotate)
        val bookmarkBtn = view.findViewById<ImageButton>(R.id.bookmark)
        val speedBtn = view.findViewById<ImageButton>(R.id.speedButton)
        val sleepBtn = view.findViewById<ImageButton>(R.id.sleepTimerButton)
        val castBtn = view.findViewById<MediaRouteButton>(R.id.castButton)
        val chaptersBtn = view.findViewById<ImageButton>(R.id.chaptersBtn)
        val downBtn = view.findViewById<ImageButton>(R.id.down)

        val startDb = System.currentTimeMillis()
        val database = AudioDatabase.getDatabase(requireContext())
        val repository = AudioRepository(
            database.getAudioBookDao(),
            database.getAudioFileDao(),
            database.getBookmarkDao(),
            database.getCollectionDao(),
            database.getEbookDao()
        )
        android.util.Log.d("PERF", "Database/Repository init took ${System.currentTimeMillis() - startDb}ms")

        viewModel = ViewModelProvider(this, BookmarksViewModelFactory(repository))[BookmarksViewModel::class.java]

        // Handle bookId argument properly
        val argBookId = arguments?.getLong("bookId", -1L) ?: -1L
        android.util.Log.d("PERF", "argBookId: $argBookId")
        if (argBookId != -1L) {
            if (player.activeBook?.audioBookId != argBookId) {
                lifecycleScope.launch {
                    val startBookLoad = System.currentTimeMillis()
                    val bookAndFiles = withContext(Dispatchers.IO) { 
                        database.getAudioBookDao().getAudioBookSync(argBookId) 
                    }
                    android.util.Log.d("PERF", "DB book sync load took ${System.currentTimeMillis() - startBookLoad}ms")
                    if (bookAndFiles != null) {
                        val book = bookAndFiles.toAudioBook()
                        player.activeBook = book
                        
                        val lastFileIndex = book.currentIndex
                        if (lastFileIndex in book.audioFileList.indices) {
                            val lastFile = book.audioFileList[lastFileIndex]
                            player.resumeRestored(lastFile, lastFile.elapsedSeconds)
                        } else if (book.audioFileList.isNotEmpty()) {
                            player.resumeRestored(book.audioFileList[0], 0f)
                        }
                        updateUI(book, player.state)
                    }
                }
            }
        }
        
        adapter = BookmarksRecyclerAdapter()
        adapter.setOnItemClick { bookmark ->
            seekToBookmark(bookmark)
        }
        adapter.setOnDeleteClick { bookmark ->
            deleteBookmark(bookmark)
        }
        adapter.setOnEditClick { bookmark ->
            editBookmark(bookmark)
        }
        
        // Setup button click listeners
        stopBtn.setOnClickListener {
            if (player.state == State.PLAYING) {
                player.pause()
            } else {
                player.play()
            }
        }

        progressBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    trackStart.text = formatTime(progress.toFloat())
                    trackEnd.text = "-" + formatTime(progressBar.max.toFloat() - progress)
                    updateChapterUIFromTotal(progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeeking = true
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeeking = false
                seekBar?.let {
                    player.seek(it.progress.toFloat())
                }
            }
        })

        chapterProgressBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    chapterStart.text = formatTime(progress.toFloat())
                    chapterEnd.text = "-" + formatTime(chapterProgressBar.max.toFloat() - progress)
                    updateTotalUIFromChapter(progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeeking = true
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeeking = false
                seekBar?.let {
                    player.getCurrentPlayer().seekTo(it.progress.toFloat())
                }
            }
        })
        
        backBtn.setOnClickListener {
            player.previous()
        }
        
        forwardBtn.setOnClickListener {
            player.skip()
        }
        
        leftRotate.setOnClickListener {
            val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val skipBackward = sharedPref.getInt("skip_backward", 15)
            player.seekCurrentBookBy(-skipBackward.toFloat())
        }

        rightRotate.setOnClickListener {
            val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val skipForward = sharedPref.getInt("skip_forward", 30)
            player.seekCurrentBookBy(skipForward.toFloat())
        }

        val dotsBtn = view.findViewById<ImageButton>(R.id.dots)
        dotsBtn.setOnClickListener {
            showExtraOptions()
        }
        
        bookmarkBtn.setOnClickListener {
            showBookmarkOptions()
        }

        speedBtn.setOnClickListener {
            showSpeedDialog()
        }

        sleepBtn.setOnClickListener {
            showSleepTimerDialog()
        }

        lifecycleScope.launch(Dispatchers.Main) {
            val startCast = System.currentTimeMillis()
            withContext(Dispatchers.IO) {
                try {
                    com.google.android.gms.cast.framework.CastContext.getSharedInstance(requireContext())
                } catch (e: Exception) { }
            }
            android.util.Log.d("PERF", "CastContext pre-warm took ${System.currentTimeMillis() - startCast}ms")
            CastButtonFactory.setUpMediaRouteButton(requireContext(), castBtn)
        }

        chaptersBtn.setOnClickListener {
            val navHostFragment = requireActivity().supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? androidx.navigation.fragment.NavHostFragment
            navHostFragment?.navController?.navigate(R.id.navigation_tracks)
        }

        downBtn.setOnClickListener { dismissWithAnimation() }

        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                dismissWithAnimation()
            }
        })
        android.util.Log.d("PERF", "PlayerFragment.onViewCreated overall took ${System.currentTimeMillis() - startOverall}ms")
    }

    override fun onResume() {
        val start = System.currentTimeMillis()
        android.util.Log.d("PERF", "PlayerFragment.onResume starting")
        super.onResume()
        // Refresh UI state on resume
        val currentBook = player.getCurrentBook()
        if (currentBook != null) {
            updateUI(currentBook, player.state)
            val currentFile = player.getCurrentFile()
            if (currentFile != null) {
                val elapsedTime = player.getCurrentPosition()
                val duration = player.getCurrentDuration()
                val totalElapsed = player.currentPlaybackTime
                val totalDuration = player.currentPlayDuration
                onProgressUpdate(currentFile, currentBook, elapsedTime, duration, totalElapsed, totalDuration)
            }
        } else {
            // Handle case where player is opened without a book
            bookTitle.text = getString(R.string.no_book_selected)
            author.text = ""
            coverImg.setImageResource(R.drawable.book_default)
        }
        android.util.Log.d("PERF", "PlayerFragment.onResume finished in ${System.currentTimeMillis() - start}ms")
    }

    private fun updateUI(book: AudioBook?, state: State) {
        if (book == null || !::progressBar.isInitialized || !::chapterProgressBar.isInitialized) return
        
        bookTitle.text = book.name
        author.text = book.author
        
        // Update play/pause button based on state
        stopBtn.setImageResource(
            if (state == State.PLAYING) R.drawable.ic_btn_stop else R.drawable.ic_btn_play
        )

        val isStalled = state == State.STALLED
        progressBar.isIndeterminate = isStalled
        chapterProgressBar.isIndeterminate = isStalled

        // Enable/disable based on state to prevent seeking while loading
        progressBar.isEnabled = !isStalled
        chapterProgressBar.isEnabled = !isStalled

        // Adjust thumb alpha to hide it during indeterminate state
        if (isStalled) {
            progressBar.thumb?.mutate()?.alpha = 0
            chapterProgressBar.thumb?.mutate()?.alpha = 0
        } else {
            progressBar.thumb?.mutate()?.alpha = 255
            chapterProgressBar.thumb?.mutate()?.alpha = 255
        }

        loadCover(book.albumArtURL)
    }

    private fun loadCover(albumArtURL: String) {
        if (albumArtURL.isEmpty()) {
            coverImg.setImageResource(R.drawable.book_default)
            return
        }

        lifecycleScope.launch(Dispatchers.Main) {
            try {
                val bitmap = withContext(Dispatchers.IO) {
                    val uri = Uri.parse(albumArtURL)
                    if (albumArtURL.startsWith("content://") || albumArtURL.startsWith("file://")) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            val source = ImageDecoder.createSource(requireContext().contentResolver, uri)
                            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                                decoder.setTargetSize(800, 800)
                                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                            }
                        } else {
                            @Suppress("DEPRECATION")
                            MediaStore.Images.Media.getBitmap(requireContext().contentResolver, uri)
                        }
                    } else {
                        val imgFile = File(albumArtURL)
                        if (imgFile.exists()) {
                            val options = BitmapFactory.Options().apply {
                                inJustDecodeBounds = true
                            }
                            BitmapFactory.decodeFile(albumArtURL, options)
                            
                            options.inSampleSize = calculateInSampleSize(options, 800, 800)
                            options.inJustDecodeBounds = false
                            
                            BitmapFactory.decodeFile(albumArtURL, options)
                        } else {
                            null
                        }
                    }
                }
                
                if (bitmap != null) {
                    coverImg.setImageBitmap(bitmap)
                } else {
                    coverImg.setImageResource(R.drawable.book_default)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                coverImg.setImageResource(R.drawable.book_default)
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

    private fun showSpeedDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_slider, null)
        val slider = dialogView.findViewById<com.google.android.material.slider.Slider>(R.id.slider)
        val valueText = dialogView.findViewById<TextView>(R.id.sliderValue)

        val currentSpeed = player.getPlaybackSpeed()
        slider.valueFrom = 0.5f
        slider.valueTo = 3.0f
        slider.stepSize = 0.05f
        slider.value = currentSpeed.coerceIn(0.5f, 3.0f)
        valueText.text = String.format("%.2fx", slider.value)

        slider.addOnChangeListener { _, value, _ ->
            valueText.text = String.format("%.2fx", value)
        }

        AlertDialog.Builder(context)
            .setTitle("Playback Speed")
            .setView(dialogView)
            .setPositiveButton("Set") { _, _ ->
                player.setPlaybackSpeed(slider.value)
                val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                sharedPref.edit { putFloat("default_speed", slider.value) }
                Toast.makeText(context, "Speed set to ${String.format("%.2fx", slider.value)}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSleepTimerDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_slider, null)
        val slider = dialogView.findViewById<com.google.android.material.slider.Slider>(R.id.slider)
        val valueText = dialogView.findViewById<TextView>(R.id.sliderValue)

        slider.valueFrom = 0f
        slider.valueTo = 120f
        slider.stepSize = 1f
        slider.value = 30f
        valueText.text = "30 min"

        slider.addOnChangeListener { _, value, _ ->
            if (value == 0f) {
                valueText.text = "Off"
            } else if (value == 120f) {
                valueText.text = "End of Chapter"
            } else {
                valueText.text = "${value.toInt()} min"
            }
        }

        AlertDialog.Builder(context)
            .setTitle("Sleep Timer")
            .setView(dialogView)
            .setPositiveButton("Set") { _, _ ->
                val value = slider.value
                when (value) {
                    0f -> {
                        player.cancelSleepTimer()
                        Toast.makeText(context, "Sleep timer cancelled", Toast.LENGTH_SHORT).show()
                    }
                    120f -> {
                        player.setSleepTimerEndOfChapter()
                        Toast.makeText(context, "Sleep timer set for end of chapter", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        player.setSleepTimer(value.toInt())
                        Toast.makeText(context, "Sleep timer set for ${value.toInt()} minutes", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showExtraOptions() {
        val options = arrayOf("View Chapters", "View All Bookmarks", "Mark as Finished", "Go to Library", "Cancel")
        
        AlertDialog.Builder(context)
            .setTitle("Options")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        findNavController().navigate(R.id.navigation_tracks)
                    }
                    1 -> {
                        val currentBook = player.getCurrentBook()
                        if (currentBook != null) {
                            val bundle = Bundle().apply {
                                putLong("audioBookId", currentBook.audioBookId)
                            }
                            findNavController().navigate(R.id.navigation_bookmark, bundle)
                        } else {
                            findNavController().navigate(R.id.navigation_bookmark)
                        }
                    }
                    2 -> {
                        val book = player.getCurrentBook()
                        if (book != null) {
                            viewModel.markBookAsFinished(book.audioBookId, true)
                            Toast.makeText(context, "Book marked as finished", Toast.LENGTH_SHORT).show()
                        }
                    }
                    3 -> {
                        val navOptions = androidx.navigation.NavOptions.Builder()
                            .setLaunchSingleTop(true)
                            .setRestoreState(true)
                            .setPopUpTo(findNavController().graph.startDestinationId, inclusive = false, saveState = true)
                            .build()
                        findNavController().navigate(R.id.navigation_bookshelf, null, navOptions)
                    }
                }
            }
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        player.removePlayListener(this)
        player.removeStateListener(this)
    }

    private fun showBookmarkOptions() {
        val options = arrayOf("Add Bookmark", "View All Bookmarks", "Cancel")
        AlertDialog.Builder(context)
            .setTitle("Bookmarks")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showAddBookmarkDialog()
                    1 -> showAllBookmarksDialog()
                }
            }
            .show()
    }

    private fun showAddBookmarkDialog() {
        val editText = EditText(context)
        editText.hint = "Add a note (optional)"
        editText.inputType = android.text.InputType.TYPE_CLASS_TEXT

        AlertDialog.Builder(context)
            .setTitle("Add Bookmark")
            .setView(editText)
            .setPositiveButton("Save") { _, _ ->
                val note = editText.text.toString()
                addBookmark(note)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addBookmark(note: String) {
        val currentBook = player.getCurrentBook() ?: return
        val currentFile = player.getCurrentFile() ?: return
        val currentPosition = player.getCurrentPosition()

        val bookmark = Bookmark(
            audioBookId = currentBook.audioBookId,
            audioFileId = currentFile.path,
            timestamp = currentPosition,
            note = note,
            chapterIndex = currentBook.audioFileList.indexOf(currentFile)
        )

        viewModel.insertBookmark(Bookmark.toEntity(bookmark))

        Toast.makeText(
            context,
            "Bookmark saved at ${formatTime(currentPosition)}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showAllBookmarksDialog() {
        val currentBook = player.getCurrentBook() ?: return
        val bookmarksLiveData = viewModel.getBookmarksForBook(currentBook.audioBookId)

        val dialogView = layoutInflater.inflate(R.layout.dialog_bookmark_list, null)
        val recyclerView = dialogView.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.bookmarksRecyclerView)
        recyclerView.layoutManager = LinearLayoutManager(context)
        recyclerView.adapter = adapter

        val dialog = AlertDialog.Builder(context)
            .setTitle("Bookmarks")
            .setView(dialogView)
            .setPositiveButton("Close", null)
            .create()

        dialog.show()

        bookmarksLiveData.observe(viewLifecycleOwner) { bookmarkEntities ->
            adapter.submitList(bookmarkEntities.map { Bookmark.fromEntity(it) })
        }
    }

    private fun seekToBookmark(bookmark: Bookmark) {
        val currentBook = player.getCurrentBook() ?: return
        val targetFile = currentBook.audioFileList.find { it.path == bookmark.audioFileId }
        
        if (targetFile != null) {
            player.resumeFromBookmark(bookmark)
            Toast.makeText(context, "Seeking to bookmark", Toast.LENGTH_SHORT).show()
        }
    }

    private fun deleteBookmark(bookmark: Bookmark) {
        viewModel.deleteBookmark(Bookmark.toEntity(bookmark))
        Toast.makeText(context, "Bookmark deleted", Toast.LENGTH_SHORT).show()
    }

    private fun editBookmark(bookmark: Bookmark) {
        val editText = EditText(context)
        editText.setText(bookmark.note)
        editText.hint = "Edit note"
        editText.inputType = android.text.InputType.TYPE_CLASS_TEXT

        AlertDialog.Builder(context)
            .setTitle("Edit Bookmark")
            .setView(editText)
            .setPositiveButton("Save") { _, _ ->
                val updatedNote = editText.text.toString()
                val updatedBookmark = bookmark.copy(note = updatedNote)
                viewModel.updateBookmark(Bookmark.toEntity(updatedBookmark))
                Toast.makeText(context, "Bookmark updated", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun dismissWithAnimation() {
        val root = view ?: return
        if (isAdded) findNavController().popBackStack()
//        root.animate()
//            .translationY(root.height.toFloat())
//            .setDuration(100)
//            .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f))
//            .withEndAction {
//
//            }
//            .start()

    }

    companion object {
        @JvmStatic
        fun newInstance() = PlayerFragment()
    }

    class BookmarksViewModelFactory(private val repository: AudioRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(BookmarksViewModel::class.java)) {
                return BookmarksViewModel(repository) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }

    override fun onProgressUpdate(
        file: AudioFile,
        book: AudioBook,
        elapsedTime: Float,
        duration: Float,
        totalElapsedTime: Float,
        totalDuration: Float
    ) {
        if (!isAdded) return
        
        activity?.runOnUiThread {
            if (isSeeking) return@runOnUiThread
            
            // Global Progress
            progressBar.max = totalDuration.toInt()
            progressBar.progress = totalElapsedTime.toInt()
            trackStart.text = formatTime(totalElapsedTime)
            trackEnd.text = "-" + formatTime(totalDuration - totalElapsedTime)

            // Chapter Progress
            chapterTitle.text = file.name
            chapterProgressBar.max = duration.toInt()
            chapterProgressBar.progress = elapsedTime.toInt()
            chapterStart.text = formatTime(elapsedTime)
            chapterEnd.text = "-" + formatTime(duration - elapsedTime)
        }
    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
        activity?.runOnUiThread {
            updateUI(book, player.state)
        }
    }

    override fun onStateChanged(state: State) {
        activity?.runOnUiThread {
            updateUI(player.getCurrentBook(), state)
        }
    }

    private fun updateChapterUIFromTotal(totalProgress: Int) {
        val book = player.getCurrentBook() ?: return
        var remaining = totalProgress.toFloat()
        for (file in book.audioFileList) {
            if (remaining < file.durationinSecs) {
                chapterProgressBar.max = file.durationinSecs.toInt()
                chapterProgressBar.progress = remaining.toInt()
                chapterStart.text = formatTime(remaining)
                chapterEnd.text = "-" + formatTime(file.durationinSecs - remaining)
                chapterTitle.text = file.name
                return
            }
            remaining -= file.durationinSecs
        }
        
        // Fallback for end of book
        book.audioFileList.lastOrNull()?.let { lastFile ->
            chapterProgressBar.max = lastFile.durationinSecs.toInt()
            chapterProgressBar.progress = lastFile.durationinSecs.toInt()
            chapterStart.text = formatTime(lastFile.durationinSecs)
            chapterEnd.text = "-0:00"
            chapterTitle.text = lastFile.name
        }
    }

    private fun updateTotalUIFromChapter(chapterProgress: Int) {
        val book = player.getCurrentBook() ?: return
        val currentFile = player.getCurrentFile() ?: return
        val totalElapsed = player.calculateTotalElapsed(book, currentFile, chapterProgress.toFloat())
        progressBar.progress = totalElapsed.toInt()
        trackStart.text = formatTime(totalElapsed)
        trackEnd.text = "-" + formatTime(progressBar.max.toFloat() - totalElapsed)
    }

    private fun formatTime(seconds: Float): String {
        val totalSeconds = seconds.toInt()
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val secs = totalSeconds % 60
        
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format("%d:%02d", minutes, secs)
        }
    }
}
