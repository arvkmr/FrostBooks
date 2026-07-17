package com.krossreg.frostbooksplayer.ui.fragments

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.asLiveData
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.PlayListener
import com.krossreg.frostbooksplayer.core.ScanState
import com.krossreg.frostbooksplayer.core.State
import com.krossreg.frostbooksplayer.core.StateListener
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.ui.adapters.AudioRecyclerAdapter
import com.krossreg.frostbooksplayer.ui.HomeItem
import com.krossreg.frostbooksplayer.ui.viewmodels.HomeSections
import com.krossreg.frostbooksplayer.ui.viewmodels.HomeViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

@AndroidEntryPoint
class HomeFragment : Fragment() {

    private val viewModel: HomeViewModel by viewModels()
    private var adapterRecent: AudioRecyclerAdapter? = null
    private var adapterStarted: AudioRecyclerAdapter? = null
    private var adapterCollections: AudioRecyclerAdapter? = null
    private var adapterAuthors: AudioRecyclerAdapter? = null
    private var adapterFinished: AudioRecyclerAdapter? = null
    private var adapterExpandedCollections: AudioRecyclerAdapter? = null
    private var adapterExpandedAuthors: AudioRecyclerAdapter? = null

    private var playerListener: PlayListener? = null
    private var stateListener: StateListener? = null

    private lateinit var currentlyPlayingContainer: View
    private lateinit var currentlyListeningTitle: View
    private lateinit var emptyLibraryPanel: View
    private lateinit var recentTitle: View
    private lateinit var startedTitle: View
    private lateinit var collectionsTitle: View
    private lateinit var authorsTitle: View
    private lateinit var finishedTitle: View
    private lateinit var currentImg: ImageView
    private lateinit var currTitle: TextView
    private lateinit var currAuthor: TextView
    private lateinit var narrLabel: TextView
    private lateinit var narrVal: TextView
    private lateinit var lengthLabel: TextView
    private lateinit var lenVal: TextView
    private lateinit var currentProgress: LinearProgressIndicator
    private lateinit var collectionsExpandedPanel: View
    private lateinit var collectionsExpandedArrow: ImageView
    private lateinit var collectionsExpandedRecycler: RecyclerView
    private lateinit var authorsExpandedPanel: View
    private lateinit var authorsExpandedArrow: ImageView
    private lateinit var authorsExpandedRecycler: RecyclerView

    private var displayedItem: HomeItem? = null

    // "Recently Added" auto-scroll state.
    private var recentlyAddedView: RecyclerView? = null
    private var prevRecentCount = -1

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.home_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val recentlyAddedView = view.findViewById<RecyclerView>(R.id.recently_added_view)
        this.recentlyAddedView = recentlyAddedView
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
                        val bundle = Bundle().apply {
                            putLong("bookId", item.book.audioBookId)
                        }
                        findNavController().navigate(R.id.navigation_tracks, bundle)
                    }
                    is HomeItem.EbookItem -> {
                        val bundle = Bundle().apply {
                            putInt("ebook_id", item.ebook.id)
                        }
                        findNavController().navigate(R.id.navigation_ebook_reader, bundle)
                    }
                    is HomeItem.CollectionItem -> { }
                }
            }
        }

        val collectionListener = object : AudioRecyclerAdapter.OnCollectionClickListener {
            override fun onCollectionClick(collection: CollectionEntity, position: Int) {
                if (collection.path.startsWith("author://")) {
                    viewModel.selectAuthor(collection.name)
                    positionArrow(authorsExpandedArrow, authorsView, position)
                } else {
                    viewModel.selectCollection(collection.id)
                    positionArrow(collectionsExpandedArrow, collectionsView, position)
                }
            }
        }

        recentlyAddedView.apply {
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            configureAsHomeCarousel()
            adapterRecent = AudioRecyclerAdapter()
            adapterRecent!!.addOnClickListener(listener)
            adapter = adapterRecent
        }

        startedView.apply {
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            configureAsHomeCarousel()
            adapterStarted = AudioRecyclerAdapter()
            adapterStarted!!.setShowProgress(show = true)
            adapterStarted!!.addOnClickListener(listener)
            adapter = adapterStarted
        }

        collectionsView.apply {
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            configureAsHomeCarousel()
            adapterCollections = AudioRecyclerAdapter()
            adapterCollections!!.setViewType(AudioRecyclerAdapter.ViewType.COLLECTIONS_ONLY)
            adapterCollections!!.addOnCollectionClickListener(collectionListener)
            adapter = adapterCollections
        }

        authorsView.apply {
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            configureAsHomeCarousel()
            adapterAuthors = AudioRecyclerAdapter()
            adapterAuthors!!.setViewType(AudioRecyclerAdapter.ViewType.COLLECTIONS_ONLY)
            adapterAuthors!!.addOnCollectionClickListener(collectionListener)
            adapter = adapterAuthors
        }

        finishedView.apply {
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            configureAsHomeCarousel()
            adapterFinished = AudioRecyclerAdapter()
            adapterFinished!!.addOnClickListener(listener)
            adapter = adapterFinished
        }

        currentlyPlayingContainer = view.findViewById(R.id.currently_playing_container)
        currentlyListeningTitle = view.findViewById(R.id.currently_listening_title)
        emptyLibraryPanel = view.findViewById(R.id.no_content_text)
        recentTitle = view.findViewById(R.id.recent)
        startedTitle = view.findViewById(R.id.started)
        collectionsTitle = view.findViewById(R.id.collections_title)
        authorsTitle = view.findViewById(R.id.authors_title)
        finishedTitle = view.findViewById(R.id.finished)
        collectionsExpandedPanel = view.findViewById(R.id.collections_expanded_panel)
        collectionsExpandedArrow = view.findViewById(R.id.collections_expanded_arrow)
        collectionsExpandedRecycler = view.findViewById(R.id.collections_expanded_recycler)
        authorsExpandedPanel = view.findViewById(R.id.authors_expanded_panel)
        authorsExpandedArrow = view.findViewById(R.id.authors_expanded_arrow)
        authorsExpandedRecycler = view.findViewById(R.id.authors_expanded_recycler)

        collectionsExpandedRecycler.apply {
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            configureAsHomeCarousel()
            adapterExpandedCollections = AudioRecyclerAdapter()
            adapterExpandedCollections!!.setViewType(AudioRecyclerAdapter.ViewType.BOOKS_ONLY)
            adapterExpandedCollections!!.addOnClickListener(listener)
            adapter = adapterExpandedCollections
        }

        authorsExpandedRecycler.apply {
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            configureAsHomeCarousel()
            adapterExpandedAuthors = AudioRecyclerAdapter()
            adapterExpandedAuthors!!.setViewType(AudioRecyclerAdapter.ViewType.BOOKS_ONLY)
            adapterExpandedAuthors!!.addOnClickListener(listener)
            adapter = adapterExpandedAuthors
        }

        applyCoverStyle()

        viewModel.collectionCovers.observe(viewLifecycleOwner) { covers ->
            adapterCollections?.setCollectionGridCovers(covers)
        }

        viewModel.homeSections.observe(viewLifecycleOwner) { s ->
            adapterRecent?.setAudioBooks(s.recentlyAdded, sync = false)
            val hasRecent = s.recentlyAdded.isNotEmpty()
            recentTitle.visibility = if (hasRecent) View.VISIBLE else View.GONE
            recentlyAddedView.visibility = if (hasRecent) View.VISIBLE else View.GONE

            // New books are prepended to "Recently Added" (sorted by addedOn
            // desc). When the row grows, scroll back to the start so the
            // newly-added book is actually visible instead of landing off the
            // left edge.
            prevRecentCount = s.recentlyAdded.size

            adapterStarted?.setAudioBooks(s.started, sync = false)
            val hasStarted = s.started.isNotEmpty()
            startedTitle.visibility = if (hasStarted) View.VISIBLE else View.GONE
            startedView.visibility = if (hasStarted) View.VISIBLE else View.GONE

            adapterCollections?.setCollections(s.collections)
            val hasCollections = s.collections.isNotEmpty()
            collectionsTitle.visibility = if (hasCollections) View.VISIBLE else View.GONE
            collectionsView.visibility = if (hasCollections) View.VISIBLE else View.GONE

            adapterAuthors?.setCollections(s.authors)
            val hasAuthors = s.authors.isNotEmpty()
            authorsTitle.visibility = if (hasAuthors) View.VISIBLE else View.GONE
            authorsView.visibility = if (hasAuthors) View.VISIBLE else View.GONE

            adapterFinished?.setAudioBooks(s.finished, sync = false)
            val hasFinished = s.finished.isNotEmpty()
            finishedTitle.visibility = if (hasFinished) View.VISIBLE else View.GONE
            finishedView.visibility = if (hasFinished) View.VISIBLE else View.GONE

            checkEmptyState(s)
        }

        // Scroll the recently-added row to the start after a library scan finishes
        // so newly-added books are visible.
        var wasScanning = false
        ScanState.isScanning.asLiveData().observe(viewLifecycleOwner) { scanning ->
            if (wasScanning && !scanning) {
                recentlyAddedView?.scrollToPosition(0)
            }
            wasScanning = scanning
        }

        // The card reflects the most-recently-engaged item (audiobook OR ebook). We do
        // NOT force the actively-playing audiobook here: an audiobook can keep playing
        // in the background while you read an ebook, and in that case the ebook (engaged
        // more recently) should remain shown.
        viewModel.lastPlayed.observe(viewLifecycleOwner) { item ->
            updateUI(item, PlayerInstance.getInstance().state)
        }

        viewModel.expandedItems.observe(viewLifecycleOwner) { items ->
            if (items.isEmpty()) {
                collectionsExpandedPanel.visibility = View.GONE
                authorsExpandedPanel.visibility = View.GONE
            } else {
                val collId = viewModel.expandedCollectionId.value
                if (collId != null) {
                    adapterExpandedCollections?.setAudioBooks(items)
                    collectionsExpandedPanel.visibility = View.VISIBLE
                    authorsExpandedPanel.visibility = View.GONE
                } else {
                    adapterExpandedAuthors?.setAudioBooks(items)
                    authorsExpandedPanel.visibility = View.VISIBLE
                    collectionsExpandedPanel.visibility = View.GONE
                }
            }
        }

        collectionsView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (viewModel.expandedCollectionId.value != null) {
                    viewModel.clearExpanded()
                }
            }
        })

        authorsView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (viewModel.expandedAuthorName.value != null) {
                    viewModel.clearExpanded()
                }
            }
        })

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
                    is HomeItem.CollectionItem -> { }
                }
            }
        }

        view.findViewById<View>(R.id.empty_library_action).setOnClickListener {
            findNavController().navigate(R.id.navigation_bookshelf)
        }
    }

    /**
     * Keep a visible next-card cue while softening the RecyclerView's hard clipping edge.
     * Android only draws the fade when more content exists in that direction, so short
     * rows and the end of a carousel remain crisp.
     */
    private fun RecyclerView.configureAsHomeCarousel() {
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(resources.getDimensionPixelSize(R.dimen.home_book_row_fade_length))
        overScrollMode = View.OVER_SCROLL_NEVER
    }

    private fun checkEmptyState(s: HomeSections) {
        val isEmpty = s.recentlyAdded.isEmpty() && s.started.isEmpty() &&
                      s.collections.isEmpty() && s.authors.isEmpty() && s.finished.isEmpty()
        emptyLibraryPanel.visibility = if (isEmpty) View.VISIBLE else View.GONE
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
        // Re-read in case it was changed in Settings while we were away.
        applyCoverStyle()

        // lastPlayed (most-recently-engaged item) is the single source of truth for
        // the card; it handles both audiobooks and ebooks.
        viewModel.lastPlayed.value?.let { updateUI(it, PlayerInstance.getInstance().state) }
    }

    /** Apply the user's "single vs grid" cover preference to the collection & author tiles. */
    private fun applyCoverStyle() {
        val prefs = requireContext()
            .getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val grid = prefs.getString("cover_style", "grid") != "single"
        adapterCollections?.setCoverStyle(grid)
        adapterAuthors?.setCoverStyle(grid)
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
                    // Compute progress from the book's per-chapter elapsedSeconds
                    // rather than the totalElapsedTime parameter.  The parameter
                    // is derived from calculateTotalElapsed() which sums the FULL
                    // duration of every chapter before the current one — so when a
                    // user jumps back to an earlier chapter (e.g. chapter 51) in a
                    // book whose later chapters (52-78) were previously marked
                    // complete, the parameter briefly reports a position near the
                    // end of the book, causing the progress bar to flicker.
                    // Summing actual elapsedSeconds gives the true, stable position.
                    val actualTotalDuration = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
                    val actualTotalElapsed = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
                    val progress = if (actualTotalDuration > 0) actualTotalElapsed / actualTotalDuration else 0f
                    currentProgress.progress = (progress * 100).toInt()
                    updateRemainingTime(book)
                }
            }

            override fun onBookStarted(file: AudioFile, book: AudioBook) {
                // Only refresh the card if this audiobook is already the displayed item
                // (e.g. a chapter transition) — don't hijack it from a more-recently
                // engaged ebook. Switching to a freshly-started book is driven by
                // lastPlayed (play() bumps its lastActivity).
                val displayed = displayedItem
                if (displayed is HomeItem.AudioBookItem && displayed.book.audioBookId == book.audioBookId) {
                    activity?.runOnUiThread { updateUI(HomeItem.AudioBookItem(book), State.PLAYING) }
                }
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
            displayedItem = null
            currentlyListeningTitle.visibility = View.GONE
            currentlyPlayingContainer.visibility = View.GONE
            return
        }
        currentlyListeningTitle.visibility = View.VISIBLE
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

                if (book.isFinished) {
                    currentProgress.progress = 100
                } else {
                    val totalDuration = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
                    val totalElapsed = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
                    currentProgress.progress = if (totalDuration > 0) ((totalElapsed / totalDuration) * 100).toInt() else 0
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

                currentProgress.progress = (ebook.progressPercent * 100).toInt()
                loadCover(ebook.coverPath, currentImg)
            }
            is HomeItem.CollectionItem -> { }
        }
    }

    private fun updateRemainingTime(book: AudioBook) {
        val totalSecs = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
        val elapsedSecs = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
        val remainingSecs = totalSecs - elapsedSecs

        val hours = TimeUnit.SECONDS.toHours(remainingSecs.toLong())
        val minutes = TimeUnit.SECONDS.toMinutes(remainingSecs.toLong()) % 60

        lenVal.text = if (hours > 0) {
            String.Companion.format(Locale.getDefault(), "%dh %dm left", hours, minutes)
        } else {
            String.Companion.format(Locale.getDefault(), "%dm left", minutes)
        }
    }

    private fun loadCover(coverPath: String, imageView: ImageView) {
        if (coverPath.isEmpty()) {
            imageView.setImageResource(R.drawable.book_default)
            return
        }
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val bitmap = try {
                val file = File(coverPath)
                if (file.exists()) AudioRecyclerAdapter.Companion.decodeSampledBitmapFromFile(file, targetSize = 512) else null
            } catch (e: Exception) { null }
            withContext(Dispatchers.Main) {
                if (bitmap != null) imageView.setImageBitmap(bitmap)
                else imageView.setImageResource(R.drawable.book_default)
            }
        }
    }

    private fun positionArrow(arrow: ImageView, recyclerView: RecyclerView, position: Int) {
        arrow.post {
            val viewHolder = recyclerView.findViewHolderForAdapterPosition(position) ?: return@post
            val itemView = viewHolder.itemView
            val itemCenterX = recyclerView.left + itemView.left + itemView.width / 2
            arrow.translationX = (itemCenterX - arrow.width / 2 - arrow.left).toFloat()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        playerListener?.let { PlayerInstance.getInstance().removePlayListener(it) }
        stateListener?.let { PlayerInstance.getInstance().removeStateListener(it) }
    }

    companion object {
        fun newInstance() : HomeFragment{
            return HomeFragment()
        }
    }
}
