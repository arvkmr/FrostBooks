package com.krossreg.frostbooksplayer.ui.fragments

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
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
import com.krossreg.frostbooksplayer.MainActivity
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.CoverRef
import com.krossreg.frostbooksplayer.core.objects.PlayListener
import com.krossreg.frostbooksplayer.core.objects.ScanState
import com.krossreg.frostbooksplayer.core.objects.StateListener
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.ui.adapters.AudioRecyclerAdapter
import com.krossreg.frostbooksplayer.ui.HomeItem
import com.krossreg.frostbooksplayer.ui.LibrarySourceFilter
import androidx.appcompat.widget.PopupMenu
import com.krossreg.frostbooksplayer.ui.selectCurrentHomeItem
import com.krossreg.frostbooksplayer.ui.viewmodels.HomeSections
import com.krossreg.frostbooksplayer.ui.viewmodels.HomeViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import com.krossreg.frostbooksplayer.audiobookshelf.download.AudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.ui.openOrDownloadAudiobookshelfEbook

@AndroidEntryPoint
class HomeFragment : Fragment() {

    private val viewModel: HomeViewModel by viewModels()
    @Inject lateinit var audiobookshelfDownloads: AudiobookshelfDownloadCoordinator
    @Inject lateinit var ebookDao: EbookDao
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
    private lateinit var currentBackdrop: ImageView
    private lateinit var currentImg: ImageView
    private lateinit var currTitle: TextView
    private lateinit var currAuthor: TextView
    private lateinit var heroNarration: TextView
    private lateinit var heroProgressSummary: TextView

    private lateinit var currentProgress: LinearProgressIndicator
    private lateinit var collectionsExpandedPanel: View
    private lateinit var collectionsExpandedArrow: ImageView
    private lateinit var collectionsExpandedRecycler: RecyclerView
    private lateinit var authorsExpandedPanel: View
    private lateinit var authorsExpandedArrow: ImageView
    private lateinit var authorsExpandedRecycler: RecyclerView

    private var displayedItem: HomeItem? = null
    private var heroCoverKey: String? = null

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

        currentBackdrop = view.findViewById(R.id.currentBackdrop)
        currentImg = view.findViewById(R.id.currentImg)
        currentProgress = view.findViewById(R.id.currentProgress)
        currTitle = view.findViewById(R.id.currTitle)
        currAuthor = view.findViewById(R.id.currAuthor)
        heroNarration = view.findViewById(R.id.heroNarration)
        heroProgressSummary = view.findViewById(R.id.heroProgressSummary)
        val sourceFilterButton = view.findViewById<View>(R.id.home_source_filter_button)
        sourceFilterButton.setOnClickListener { anchor ->
            showSourceFilter(anchor)
        }
        viewModel.isAudiobookshelfConnected.observe(viewLifecycleOwner) { connected ->
            sourceFilterButton.visibility = if (connected) View.VISIBLE else View.GONE
            if (!connected) viewModel.setSourceFilter(LibrarySourceFilter.All)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            currentBackdrop.setRenderEffect(
                RenderEffect.createBlurEffect(22f, 22f, Shader.TileMode.CLAMP)
            )
        }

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
                        openOrDownloadAudiobookshelfEbook(item.ebook, audiobookshelfDownloads, ebookDao) { ebook ->
                            val bundle = Bundle().apply {
                                putInt("ebook_id", ebook.id)
                            }
                            findNavController().navigate(R.id.navigation_ebook_reader, bundle)
                        }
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
            adapterAuthors!!.setOnAuthorPortraitNeededListener(viewModel::requestAuthorPortrait)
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

        // A background audiobook that is still playing owns the current-book card.
        // Otherwise the card falls back to the most-recently-engaged audiobook or ebook.
        viewModel.lastPlayed.observe(viewLifecycleOwner) { item ->
            updateUI(preferredCurrentItem(item))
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

        currentlyPlayingContainer.setOnClickListener { openDisplayedItem() }

        view.findViewById<View>(R.id.empty_library_action).setOnClickListener {
            findNavController().navigate(R.id.navigation_settings)
        }
        view.findViewById<View>(R.id.home_menu_button).setOnClickListener {
            (activity as? MainActivity)?.openNavigationDrawer()
        }
        view.findViewById<View>(R.id.home_statistics_button).setOnClickListener {
            findNavController().navigate(R.id.navigation_statistics)
        }
    }

    private fun showSourceFilter(anchor: View) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menu.add(0, 1, 0, "All")
        popup.menu.add(0, 2, 1, "On device")
        popup.menu.add(0, 3, 2, "Audiobookshelf")
        viewModel.audiobookshelfLibraries.value.orEmpty().forEachIndexed { index, library ->
            popup.menu.add(1, 100 + index, 3 + index, library.name)
        }
        popup.setOnMenuItemClickListener { item ->
            viewModel.setSourceFilter(
                when (item.itemId) {
                    1 -> LibrarySourceFilter.All
                    2 -> LibrarySourceFilter.OnDevice
                    3 -> LibrarySourceFilter.Audiobookshelf
                    else -> viewModel.audiobookshelfLibraries.value.orEmpty()
                        .getOrNull(item.itemId - 100)
                        ?.let { LibrarySourceFilter.ServerLibrary(it.libraryId, it.name) }
                        ?: LibrarySourceFilter.All
                },
            )
            true
        }
        popup.show()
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

        updateUI(preferredCurrentItem(viewModel.lastPlayed.value))
    }

    /** Apply the user's "single vs grid" cover preference to collection tiles. */
    private fun applyCoverStyle() {
        val prefs = requireContext()
            .getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val grid = prefs.getString("cover_style", "grid") != "single"
        adapterCollections?.setCoverStyle(grid)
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
                    updateAudiobookProgress(book, animate = true)
                }
            }

            override fun onBookStarted(file: AudioFile, book: AudioBook) {
                // Chapter transitions refresh the player-owned copy immediately. A
                // switch into active playback is handled by the state listener below.
                val displayed = displayedItem
                if (displayed is HomeItem.AudioBookItem && displayed.book.audioBookId == book.audioBookId) {
                    activity?.runOnUiThread { updateUI(HomeItem.AudioBookItem(book)) }
                }
            }
        }


        stateListener = StateListener { state ->
            activity?.runOnUiThread {
                updateUI(
                    selectCurrentHomeItem(
                        mostRecentItem = viewModel.lastPlayed.value,
                        activeBook = player.activeBook,
                        playbackState = state,
                    )
                )
            }
        }

        player.addPlayListener(playerListener!!)
        player.addStateListener(stateListener!!)

    }

    private fun preferredCurrentItem(mostRecentItem: HomeItem?): HomeItem? {
        val player = PlayerInstance.getInstance()
        return selectCurrentHomeItem(
            mostRecentItem = mostRecentItem,
            activeBook = player.activeBook,
            playbackState = player.state,
        )
    }

    private fun updateUI(item: HomeItem?) {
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
        currAuthor.visibility = if (item.author.isBlank()) View.GONE else View.VISIBLE

        when (item) {
            is HomeItem.AudioBookItem -> {
                // Room progress is throttled for battery and I/O health. When
                // this is the loaded book, prefer the player-owned instance so a
                // visit to Home immediately reflects a paused seek or the latest
                // playback position instead of waiting for Play/progress polling.
                val book = PlayerInstance.getInstance().getCurrentBook()
                    ?.takeIf { it.audioBookId == item.book.audioBookId }
                    ?: item.book
                if (book.narrator.isNotEmpty()) {
                    heroNarration.visibility = View.VISIBLE
                    heroNarration.text = getString(R.string.home_narrated_by, book.narrator)
                } else {
                    heroNarration.visibility = View.GONE
                }

                updateAudiobookProgress(book, animate = false)
            }
            is HomeItem.EbookItem -> {
                val ebook = item.ebook
                heroNarration.visibility = View.GONE
                val percent = ((ebook.progressPercent * 100).toInt()).coerceIn(0, 100)
                currentProgress.setProgressCompat(percent, false)
                heroProgressSummary.text = getString(R.string.home_progress_complete, percent)
            }
            is HomeItem.CollectionItem -> { }
        }

        loadHeroCover(item.coverRef)
    }

    private fun updateAudiobookProgress(book: AudioBook, animate: Boolean) {
        val totalSecs = book.audioFileList.sumOf { it.durationinSecs.toDouble() }.toFloat()
        val elapsedSecs = book.audioFileList.sumOf { it.elapsedSeconds.toDouble() }.toFloat()
        val percent = when {
            book.isFinished -> 100
            totalSecs > 0f -> ((elapsedSecs / totalSecs) * 100).toInt().coerceIn(0, 100)
            else -> 0
        }
        currentProgress.setProgressCompat(percent, animate)

        val remainingSecs = (totalSecs - elapsedSecs).coerceAtLeast(0f).toLong()
        if (totalSecs <= 0f || remainingSecs == 0L) {
            heroProgressSummary.text = getString(R.string.home_progress_complete, percent)
            return
        }

        val hours = TimeUnit.SECONDS.toHours(remainingSecs)
        val minutes = TimeUnit.SECONDS.toMinutes(remainingSecs) % 60
        val remainingText = if (hours > 0) {
            getString(R.string.home_time_hours_minutes, hours, minutes)
        } else {
            getString(R.string.home_time_minutes, minutes)
        }
        heroProgressSummary.text = getString(R.string.home_progress_remaining, percent, remainingText)
    }

    private fun loadHeroCover(coverRef: CoverRef?) {
        val coverKey = coverRef?.key ?: "default"
        if (heroCoverKey == coverKey) return
        heroCoverKey = coverKey

        currentImg.setImageResource(R.drawable.book_default)
        currentBackdrop.setImageResource(R.drawable.book_default)
        if (coverRef == null) return

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val bitmap = try {
                AudioRecyclerAdapter.decodeCover(coverRef)
            } catch (e: Exception) {
                null
            }
            val backdrop = if (bitmap != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                createSoftBackdrop(bitmap)
            } else {
                bitmap
            }
            withContext(Dispatchers.Main) {
                if (heroCoverKey != coverKey) return@withContext
                if (bitmap != null) {
                    currentImg.setImageBitmap(bitmap)
                    currentBackdrop.setImageBitmap(backdrop)
                } else {
                    currentImg.setImageResource(R.drawable.book_default)
                    currentBackdrop.setImageResource(R.drawable.book_default)
                }
            }
        }
    }

    /** A low-resolution filtered backdrop approximates blur below Android 12. */
    private fun createSoftBackdrop(source: Bitmap): Bitmap {
        val longestSide = maxOf(source.width, source.height).coerceAtLeast(1)
        val scale = (48f / longestSide).coerceAtMost(1f)
        val width = (source.width * scale).toInt().coerceAtLeast(1)
        val height = (source.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, width, height, true)
    }





    private fun openDisplayedItem() {
        when (val item = displayedItem) {
            is HomeItem.AudioBookItem -> {
                val bundle = Bundle().apply { putLong("bookId", item.book.audioBookId) }
                findNavController().navigate(R.id.navigation_player, bundle)
            }
            is HomeItem.EbookItem -> {
                openOrDownloadAudiobookshelfEbook(item.ebook, audiobookshelfDownloads, ebookDao) { ebook ->
                    val bundle = Bundle().apply { putInt("ebook_id", ebook.id) }
                    findNavController().navigate(R.id.navigation_ebook_reader, bundle)
                }
            }
            else -> Unit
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
        val player = PlayerInstance.getInstance()
        playerListener?.let(player::removePlayListener)
        stateListener?.let(player::removeStateListener)
        playerListener = null
        stateListener = null

        heroCoverKey = null
    }

    companion object {
        fun newInstance() : HomeFragment{
            return HomeFragment()
        }
    }
}
