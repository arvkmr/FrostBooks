package com.krossreg.frostbooksplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.PlayListener
import com.krossreg.frostbooksplayer.core.StateListener
import com.krossreg.frostbooksplayer.core.State
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import java.io.File
import java.util.concurrent.TimeUnit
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

    private lateinit var currentlyPlayingContainer: View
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
    private lateinit var narrLabel: TextView
    private lateinit var narrVal: TextView
    private lateinit var lengthLabel: TextView
    private lateinit var lenVal: TextView
    private lateinit var currentProgress: LinearProgressIndicator

    private var displayedItem: HomeItem? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.home_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val database = AudioDatabase.getDatabase(requireContext())
        val repository = AudioRepository(
            database.getAudioBookDao(),
            database.getAudioFileDao(),
            database.getBookmarkDao(),
            database.getCollectionDao(),
            database.getEbookDao()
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
        narrLabel = view.findViewById(R.id.narr)
        narrVal = view.findViewById(R.id.narrVal)
        lengthLabel = view.findViewById(R.id.length)
        lenVal = view.findViewById(R.id.lenVal)

        val listener = object: AudioRecyclerAdapter.OnItemClickListener {
            override fun onItemClick(item: HomeItem) {
                when (item) {
                    is HomeItem.AudioBookItem -> {
                        val player = PlayerInstance.getInstance()
                        // Ensure the player is loaded with this book
                        if (player.activeBook?.audioBookId != item.book.audioBookId) {
                            player.setBook(item.book)
                        }
                        player.play()

                        val bundle = Bundle().apply {
                            putLong("bookId", item.book.audioBookId)
                        }
                        findNavController().navigate(R.id.navigation_player, bundle)
                    }
                    is HomeItem.EbookItem -> {
                        val bundle = Bundle().apply {
                            putInt("ebook_id", item.ebook.id)
                        }
                        findNavController().navigate(R.id.navigation_ebook_reader, bundle)
                    }
                }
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
                
                // Use navOptions to simulate a tab switch, ensuring we don't just push onto the current stack
                val navOptions = androidx.navigation.NavOptions.Builder()
                    .setLaunchSingleTop(true)
                    .setRestoreState(true)
                    .setPopUpTo(findNavController().graph.startDestinationId, inclusive = false, saveState = true)
                    .build()
                    
                findNavController().navigate(R.id.navigation_bookshelf, bundle, navOptions)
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
            adapterStarted!!.setShowProgress(show = true)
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

        currentlyPlayingContainer = view.findViewById(R.id.currently_playing_container)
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

        viewModel.recentlyAdded.observe(viewLifecycleOwner) { items ->
            adapterRecent?.setAudioBooks(items)
            recentNothing.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            recentlyAddedView.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
            checkEmptyState()
        }

        viewModel.started.observe(viewLifecycleOwner) { items ->
            adapterStarted?.setAudioBooks(items)
            startedTitle.visibility = View.VISIBLE
            startedView.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
            startedNothing.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            checkEmptyState()
        }

        viewModel.collections.observe(viewLifecycleOwner) { colls ->
            adapterCollections?.setCollections(colls)
            collectionsTitle.visibility = View.VISIBLE
            collectionsView.visibility = if (colls.isEmpty()) View.GONE else View.VISIBLE
            collectionsNothing.visibility = if (colls.isEmpty()) View.VISIBLE else View.GONE
            checkEmptyState()
        }

        viewModel.authors.observe(viewLifecycleOwner) { auths ->
            adapterAuthors?.setCollections(auths)
            authorsTitle.visibility = View.VISIBLE
            authorsView.visibility = if (auths.isEmpty()) View.GONE else View.VISIBLE
            authorsNothing.visibility = if (auths.isEmpty()) View.VISIBLE else View.GONE
            checkEmptyState()
        }

        viewModel.finished.observe(viewLifecycleOwner) { items ->
            adapterFinished?.setAudioBooks(items)
            finishedTitle.visibility = View.VISIBLE
            finishedView.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
            finishedNothing.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            checkEmptyState()
        }

        viewModel.lastPlayed.observe(viewLifecycleOwner) { item ->
            updateUI(item, PlayerInstance.getInstance().state)
        }

        setupListeners()
        
        currentlyPlayingContainer.setOnClickListener {
            displayedItem?.let { item ->
                when (item) {
                    is HomeItem.AudioBookItem -> {
                        val player = PlayerInstance.getInstance()
                        // Ensure the player is loaded with this book
                        if (player.activeBook?.audioBookId != item.book.audioBookId) {
                            player.setBook(item.book)
                        }
                        player.play()

                        val bundle = Bundle().apply {
                            putLong("bookId", item.book.audioBookId)
                        }
                        findNavController().navigate(R.id.navigation_player, bundle)
                    }
                    is HomeItem.EbookItem -> {
                        val bundle = Bundle().apply {
                            putInt("ebook_id", item.ebook.id)
                        }
                        findNavController().navigate(R.id.navigation_ebook_reader, bundle)
                    }
                }
            }
        }
    }

    private fun checkEmptyState() {
        val hasRecent = (viewModel.recentlyAdded.value?.size ?: 0) > 0
        val hasStarted = (viewModel.started.value?.size ?: 0) > 0
        val hasCollections = (viewModel.collections.value?.size ?: 0) > 0
        val hasAuthors = (viewModel.authors.value?.size ?: 0) > 0
        val hasFinished = (viewModel.finished.value?.size ?: 0) > 0

        val isEmpty = !hasRecent && !hasStarted && !hasCollections && !hasAuthors && !hasFinished
        noContentText.visibility = if (isEmpty) View.VISIBLE else View.GONE
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
        
        // Refresh currently playing if needed
        val currentAudioBook = PlayerInstance.getInstance().getCurrentBook()
        if (currentAudioBook != null) {
            updateUI(HomeItem.AudioBookItem(currentAudioBook), PlayerInstance.getInstance().state)
        } else {
            viewModel.lastPlayed.value?.let {
                updateUI(it, State.COMPLETED)
            }
        }
    }

    private fun setupListeners() {
        playerListener = object : PlayListener {
            override fun onProgressUpdate(
                file: AudioFile,
                book: AudioBook,
                elapsedTime: Float,
                duration: Float,
                totalElapsedTime: Float,
                totalDuration: Float
            ) {
                if (displayedItem is HomeItem.AudioBookItem && (displayedItem as HomeItem.AudioBookItem).book.audioBookId == book.audioBookId) {
                    val progress = if (totalDuration > 0) totalElapsedTime / totalDuration else 0f
                    currentProgress.progress = (progress * 100).toInt()
                    updateRemainingTime(book)
                }
            }

            override fun onBookStarted(file: AudioFile, book: AudioBook) {
                updateUI(HomeItem.AudioBookItem(book), State.PLAYING)
            }
        }

        stateListener = object : StateListener {
            override fun onStateChanged(state: State) {
                // UI updates based on state if needed
            }
        }

        PlayerInstance.getInstance().addPlayListener(playerListener!!)
        PlayerInstance.getInstance().addStateListener(stateListener!!)
    }

    private fun updateUI(item: HomeItem?, state: State) {
        if (item == null) {
            currentlyPlayingContainer.visibility = View.GONE
            return
        }
        currentlyPlayingContainer.visibility = View.VISIBLE
        displayedItem = item
        currTitle.text = item.name
        currAuthor.text = item.author

        when (item) {
            is HomeItem.AudioBookItem -> {
                val book = item.book
                if (book.narrator.isNotEmpty()) {
                    narrLabel.visibility = View.VISIBLE
                    narrVal.visibility = View.VISIBLE
                    narrVal.text = book.narrator
                } else {
                    narrLabel.visibility = View.GONE
                    narrVal.visibility = View.GONE
                }
                
                lengthLabel.visibility = View.VISIBLE
                lenVal.visibility = View.VISIBLE
                
                val totalDuration = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
                val totalElapsed = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
                if (totalDuration > 0) {
                    currentProgress.progress = ((totalElapsed / totalDuration) * 100).toInt()
                } else {
                    currentProgress.progress = 0
                }

                updateRemainingTime(book)
                loadCover(book.albumArtURL, currentImg)
            }
            is HomeItem.EbookItem -> {
                val ebook = item.ebook
                narrLabel.visibility = View.GONE
                narrVal.visibility = View.GONE
                
                lengthLabel.visibility = View.GONE
                lenVal.visibility = View.GONE
                
                currentProgress.progress = ebook.progressPercent.toInt()
                loadCover(ebook.coverPath, currentImg)
            }
        }
    }

    private fun updateRemainingTime(book: AudioBook) {
        val totalSecs = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
        val elapsedSecs = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
        val remainingSecs = totalSecs - elapsedSecs
        
        val hours = TimeUnit.SECONDS.toHours(remainingSecs.toLong())
        val minutes = TimeUnit.SECONDS.toMinutes(remainingSecs.toLong()) % 60
        
        lenVal.text = if (hours > 0) {
            String.format(Locale.getDefault(), "%dh %dm left", hours, minutes)
        } else {
            String.format(Locale.getDefault(), "%dm left", minutes)
        }
    }

    private fun loadCover(coverPath: String, imageView: ImageView) {
        if (coverPath.isEmpty()) {
            imageView.setImageResource(R.drawable.book_default)
            return
        }

        val file = File(coverPath)
        if (file.exists()) {
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    val source = android.graphics.ImageDecoder.createSource(file)
                    val bitmap = android.graphics.ImageDecoder.decodeBitmap(source)
                    imageView.setImageBitmap(bitmap)
                } else {
                    val bitmap = android.graphics.BitmapFactory.decodeFile(coverPath)
                    imageView.setImageBitmap(bitmap)
                }
            } catch (e: Exception) {
                imageView.setImageResource(R.drawable.book_default)
            }
        } else {
            imageView.setImageResource(R.drawable.book_default)
        }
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
