package com.krossreg.frostbooksplayer.ui

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.PlayListener
import com.krossreg.frostbooksplayer.core.State
import com.krossreg.frostbooksplayer.core.StateListener
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.File
import java.util.Locale

class HomeFragment : Fragment() {

    private lateinit var viewModel: HomeViewModel
    private var adapterRecent: AudioRecyclerAdapter? = null
    private var adapterStarted: AudioRecyclerAdapter? = null
    private var adapterCollections: AudioRecyclerAdapter? = null
    private var adapterAuthors: AudioRecyclerAdapter? = null
    private var adapterFinished: AudioRecyclerAdapter? = null

    private var playerListener: PlayListener? = null
    private var stateListener: StateListener? = null

    // Currently playing views
    private lateinit var currentlyListeningContainer: View
    private lateinit var currentlyPlayingSection: View
    private lateinit var noContentText: View
    private lateinit var recentTitle: View
    private lateinit var startedTitle: View
    private lateinit var collectionsTitle: View
    private lateinit var authorsTitle: View
    private lateinit var finishedTitle: View
    private lateinit var recentNothing: View
    private lateinit var startedNothing: View
    private lateinit var collectionsNothing: View
    private lateinit var authorsNothing: View
    private lateinit var finishedNothing: View
    private lateinit var currentImg: ImageView
    private lateinit var currTitle: TextView
    private lateinit var currAuthor: TextView
    private lateinit var narrVal: TextView
    private lateinit var lenVal: TextView
    private lateinit var currentProgress: LinearProgressIndicator


    private var displayedBook: AudioBook? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.home_fragment, container, false)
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
        viewModel = ViewModelProvider(this, HomeViewModelFactory(repository))[HomeViewModel::class.java]

        val recentlyAddedView = view.findViewById<RecyclerView>(R.id.recently_added_view)
        val startedView = view.findViewById<RecyclerView>(R.id.recycler_started)
        val collectionsView = view.findViewById<RecyclerView>(R.id.recycler_collections)
        val authorsView = view.findViewById<RecyclerView>(R.id.recycler_authors)
        val finishedView = view.findViewById<RecyclerView>(R.id.recycler_view3)

        currentImg = view.findViewById(R.id.currentImg)
        currentProgress = view.findViewById(R.id.currentProgress)
        currTitle = view.findViewById(R.id.currTitle)
        currAuthor = view.findViewById(R.id.currAuthor)
        narrVal = view.findViewById(R.id.narrVal)
        lenVal = view.findViewById(R.id.lenVal)

        val listener = object: AudioRecyclerAdapter.OnItemClickListener {
            override fun onItemClick(book: AudioBook) {
                val bundle = Bundle().apply {
                    putLong("bookId", book.audioBookId)
                }
                findNavController().navigate(R.id.navigation_bookshelf, bundle)
            }
        }

        val collectionListener = object : AudioRecyclerAdapter.OnCollectionClickListener {
            override fun onCollectionClick(collection: com.krossreg.frostbooksplayer.core.db.CollectionEntity) {
                val bundle = Bundle().apply {
                    if (collection.path.startsWith("author://")) {
                        putString("author", collection.name)
                    } else {
                        putLong("collectionId", collection.id)
                        putString("collectionName", collection.name)
                    }
                }
                findNavController().navigate(R.id.navigation_bookshelf, bundle)
            }
        }

        recentlyAddedView.apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
            adapterRecent = AudioRecyclerAdapter()
            adapterRecent!!.addOnClickListener(listener)
            adapter = adapterRecent
        }

        startedView.apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
            adapterStarted = AudioRecyclerAdapter()
            adapterStarted!!.setShowProgress(true)
            adapterStarted!!.addOnClickListener(listener)
            adapter = adapterStarted
        }

        collectionsView.apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
            adapterCollections = AudioRecyclerAdapter()
            adapterCollections!!.setViewType(AudioRecyclerAdapter.ViewType.COLLECTIONS_ONLY)
            adapterCollections!!.addOnCollectionClickListener(collectionListener)
            adapter = adapterCollections
        }

        authorsView.apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
            adapterAuthors = AudioRecyclerAdapter()
            adapterAuthors!!.setViewType(AudioRecyclerAdapter.ViewType.COLLECTIONS_ONLY)
            adapterAuthors!!.addOnCollectionClickListener(collectionListener)
            adapter = adapterAuthors
        }

        finishedView.apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
            adapterFinished = AudioRecyclerAdapter()
            adapterFinished!!.addOnClickListener(listener)
            adapter = adapterFinished
        }

        currentlyListeningContainer = view.findViewById(R.id.cc)
        currentlyPlayingSection = view.findViewById(R.id.currently_playing_container)
        currentlyPlayingSection.setOnClickListener {
            val player = PlayerInstance.getInstance()
            val bookToPlay = player.getCurrentBook() ?: displayedBook
            if (bookToPlay != null) {
                player.play(bookToPlay)
                findNavController().navigate(R.id.navigation_player)
            }
        }
        noContentText = view.findViewById(R.id.no_content_text)
        recentTitle = view.findViewById(R.id.recent)
        startedTitle = view.findViewById(R.id.started)
        collectionsTitle = view.findViewById(R.id.collections_title)
        authorsTitle = view.findViewById(R.id.authors_title)
        finishedTitle = view.findViewById(R.id.finished)
        recentNothing = view.findViewById(R.id.recent_nothing)
        startedNothing = view.findViewById(R.id.started_nothing)
        collectionsNothing = view.findViewById(R.id.collections_nothing)
        authorsNothing = view.findViewById(R.id.authors_nothing)
        finishedNothing = view.findViewById(R.id.finished_nothing)
        currentImg = view.findViewById(R.id.currentImg)

        viewModel.allBooks.observe(viewLifecycleOwner) {
            checkEmptyState()
        }

        viewModel.recentlyAdded.observe(viewLifecycleOwner) { books ->
            adapterRecent?.setAudioBooks(books)
            recentlyAddedView.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
            recentNothing.visibility = if (books.isEmpty() && (viewModel.allBooks.value?.isNotEmpty() == true)) View.VISIBLE else View.GONE
        }

        viewModel.started.observe(viewLifecycleOwner) { books ->
            adapterStarted?.setAudioBooks(books)
            startedView.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
            startedNothing.visibility = if (books.isEmpty() && (viewModel.allBooks.value?.isNotEmpty() == true)) View.VISIBLE else View.GONE
        }

        viewModel.collections.observe(viewLifecycleOwner) { collections ->
            adapterCollections?.setCollections(collections)
            collectionsView.visibility = if (collections.isEmpty()) View.GONE else View.VISIBLE
            collectionsNothing.visibility = if (collections.isEmpty() && (viewModel.allBooks.value?.isNotEmpty() == true)) View.VISIBLE else View.GONE
        }

        viewModel.authors.observe(viewLifecycleOwner) { authors ->
            adapterAuthors?.setCollections(authors)
            authorsView.visibility = if (authors.isEmpty()) View.GONE else View.VISIBLE
            authorsNothing.visibility = if (authors.isEmpty() && (viewModel.allBooks.value?.isNotEmpty() == true)) View.VISIBLE else View.GONE
        }

        viewModel.finished.observe(viewLifecycleOwner) { books ->
            adapterFinished?.setAudioBooks(books)
            finishedView.visibility = if (books.isEmpty()) View.GONE else View.VISIBLE
            finishedNothing.visibility = if (books.isEmpty() && (viewModel.allBooks.value?.isNotEmpty() == true)) View.VISIBLE else View.GONE
        }

        viewModel.lastPlayed.observe(viewLifecycleOwner) { book ->
            val player = PlayerInstance.getInstance()
            if (player.getCurrentBook() == null && book != null) {
                updateUI(book, State.READY_TO_PLAY)
            }
        }
        
        setupListeners()
    }

    private fun checkEmptyState() {
        val hasBooks = viewModel.allBooks.value?.isNotEmpty() ?: false
        
        noContentText.visibility = if (hasBooks) View.GONE else View.VISIBLE
        if (noContentText is TextView) {
            (noContentText as TextView).text = "No Audiobooks found, add an audiobooks folder to begin"
        }

        val otherVisibility = if (hasBooks) View.VISIBLE else View.GONE
        
        recentTitle.visibility = otherVisibility
        startedTitle.visibility = otherVisibility
        collectionsTitle.visibility = otherVisibility
        authorsTitle.visibility = otherVisibility
        finishedTitle.visibility = otherVisibility
        
        // Sections that depend on specific lists will still handle their own inner 'nothing' states 
        // if hasBooks is true, but will be hidden entirely if hasBooks is false.
        currentlyPlayingSection.visibility = if (hasBooks && currentlyPlayingSection.isVisible) View.VISIBLE else View.GONE
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
        val player = PlayerInstance.getInstance()
        val currentBook = player.getCurrentBook()
        if (currentBook != null) {
            updateUI(currentBook, player.state)
        } else {
            // If player has no active book, check if ViewModel has one (e.g. from DB on startup)
            viewModel.lastPlayed.observe(viewLifecycleOwner) { book ->
                if (player.getCurrentBook() == null && book != null) {
                    updateUI(book, State.READY_TO_PLAY)
                }
            }
        }
    }

    private fun setupListeners() {
        val player = PlayerInstance.getInstance()

        playerListener = object : PlayListener {
            override fun onProgressUpdate(
                file: AudioFile,
                book: AudioBook,
                elapsedTime: Float,
                duration: Float,
                totalElapsedTime: Float,
                totalDuration: Float
            ) {
                activity?.runOnUiThread {
                    if (displayedBook?.audioBookId == book.audioBookId) {
                        // Update Remaining Time using the new total progress parameters
                        val totalRemaining = totalDuration - totalElapsedTime
                        lenVal.text = formatDuration(totalRemaining)
                        
                        // Update Progress Bar
                        if (totalDuration > 0) {
                            val progress = (totalElapsedTime / totalDuration * 100).toInt()
                            currentProgress.progress = progress
                        } else {
                            currentProgress.progress = 0
                        }
                    }
                }
            }

            override fun onBookStarted(file: AudioFile, book: AudioBook) {
                activity?.runOnUiThread {
                    updateUI(book, player.state)
                }
            }
        }

        stateListener = StateListener { state ->
            activity?.runOnUiThread {
                updateUI(player.getCurrentBook(), state)
            }
        }

        player.addPlayListener(playerListener!!)
        player.addStateListener(stateListener!!)
    }

    private fun updateUI(book: AudioBook?, state: State) {
        displayedBook = book
        if (book == null) {
            currentlyPlayingSection.visibility = View.GONE
            return
        }

        currentlyPlayingSection.visibility = View.VISIBLE
        // Update Currently Playing section
        currTitle.text = book.name
        currAuthor.text = book.author
        narrVal.text = book.narrator
        updateRemainingTime(book)

        loadCover(book.albumArtURL, currentImg)
    }

    private fun updateRemainingTime(book: AudioBook) {
        val player = PlayerInstance.getInstance()
        val activeBook = player.getCurrentBook()
        
        val totalDuration = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
        var totalElapsed = 0f

        if (activeBook?.audioBookId == book.audioBookId) {
            val currentFile = player.getCurrentFile()
            val currentPos = player.getCurrentPosition()
            
            var foundCurrent = false
            for (file in book.audioFileList) {
                if (!foundCurrent) {
                    if (currentFile != null && file.path == currentFile.path && file.startTimeMs == currentFile.startTimeMs) {
                        totalElapsed += currentPos
                        foundCurrent = true
                    } else {
                        totalElapsed += file.durationinSecs
                    }
                }
            }
        } else {
            totalElapsed = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
        }

        val totalRemaining = (totalDuration - totalElapsed).coerceAtLeast(0f)
        lenVal.text = formatDuration(totalRemaining)
        
        // Update Progress Bar
        if (totalDuration > 0) {
            val progress = (totalElapsed / totalDuration * 100).toInt()
            currentProgress.progress = progress
        } else {
            currentProgress.progress = 0
        }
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
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(requireContext().contentResolver, uri))
                } else {
                    @Suppress("DEPRECATION")
                    MediaStore.Images.Media.getBitmap(requireContext().contentResolver, uri)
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

    private fun formatDuration(seconds: Float): String {
        val totalSeconds = seconds.toInt()
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        return if (hours > 0) "${hours}hr ${minutes}min" else "${minutes}min"
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt()
        return String.format(Locale.US, "%.1f %s", bytes / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
    }

    override fun onDestroyView() {
        super.onDestroyView()
        playerListener?.let { PlayerInstance.getInstance().removePlayListener(it) }
        stateListener?.let { PlayerInstance.getInstance().removeStateListener(it) }
    }

    class HomeViewModelFactory(private val repository: AudioRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(HomeViewModel::class.java)) {
                return HomeViewModel(repository) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }

    companion object {
        fun newInstance() : HomeFragment{
            return HomeFragment()
        }
    }
}
