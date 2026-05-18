package com.krossreg.frostbooksplayer.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.navigation.fragment.findNavController
import com.krossreg.frostbooksplayer.MainActivity
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import androidx.recyclerview.widget.ItemTouchHelper
import android.graphics.Canvas
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.PopupMenu
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import android.net.Uri
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import android.content.Context
import android.view.MotionEvent

class BookShelfFragment : Fragment(), AudioRecyclerAdapter.OnItemClickListener, AudioRecyclerAdapter.OnCollectionClickListener, AudioRecyclerAdapter.OnDeleteClickListener {

    companion object {
        fun newInstance() = BookShelfFragment()
    }

    private lateinit var viewModel: BookShelfViewModel
    private lateinit var adapter: AudioRecyclerAdapter
    
    private var backButton: ImageButton? = null
    private var btnSort: ImageButton? = null
    private var breadcrumbTrail: TextView? = null
    private var bookshelfTitle: TextView? = null
    private var recyclerView: RecyclerView? = null
    private var playlistStart: View? = null
    private var searchView: SearchView? = null
    private var btnSearch: ImageButton? = null
    private var swipeRefresh: SwipeRefreshLayout? = null
    private var syncProgress: LinearProgressIndicator? = null
    
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.book_shelf_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        
        backButton = view.findViewById(R.id.back_button)
        btnSort = view.findViewById(R.id.btn_sort)
        breadcrumbTrail = view.findViewById(R.id.breadcrumb_trail)
        bookshelfTitle = view.findViewById(R.id.bookshelf_title)
        recyclerView = view.findViewById(R.id.bookshelfrecyclerview)
        playlistStart = view.findViewById(R.id.playlistStart)
        searchView = view.findViewById(R.id.search_view)
        btnSearch = view.findViewById(R.id.search)
        swipeRefresh = view.findViewById(R.id.swipe_refresh)
        syncProgress = view.findViewById(R.id.sync_progress)
        
        val database = (activity as? MainActivity)?.database
        if (database != null) {
            val repository = AudioRepository(
                database.getAudioBookDao(), 
                database.getAudioFileDao(),
                database.getBookmarkDao(),
                database.getCollectionDao()
            )
            viewModel = ViewModelProvider(this, BookShelfViewModelFactory(repository))[BookShelfViewModel::class.java]
            
            // Handle system back button
            requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (searchView?.visibility == View.VISIBLE) {
                        closeSearch()
                    } else if (viewModel.currentViewMode.value != ViewMode.ROOT) {
                        viewModel.navigateBack()
                    } else {
                        isEnabled = false
                        requireActivity().onBackPressedDispatcher.onBackPressed()
                    }
                }
            })

            // Setup RecyclerView
            recyclerView?.layoutManager = LinearLayoutManager(context)
            adapter = AudioRecyclerAdapter(repository)
            adapter.setUseListLayout(true)
            recyclerView?.adapter = adapter
            adapter.addOnClickListener(this)
            adapter.addOnDeleteClickListener(this)
            adapter.addOnCollectionClickListener(this)
            
            // Stop fling on first touch to allow immediate click
            recyclerView?.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
                override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                    if (e.action == MotionEvent.ACTION_DOWN && rv.scrollState == RecyclerView.SCROLL_STATE_SETTLING) {
                        rv.stopScroll()
                    }
                    return false
                }
            })

            setupSwipeToDelete()
            setupSearch()
            setupSort()
            setupSwipeRefresh()
            
            // Observe view mode changes
            viewModel.currentViewMode.observe(viewLifecycleOwner) { viewMode ->
                updateUIForViewMode(viewMode)
                if (viewMode == ViewMode.ROOT) {
                    // Update collections
                    viewModel.rootCollections.value?.let {
                        adapter.setCollections(it)
                    }
                    // Update books
                    viewModel.rootLevelBooks.value?.let {
                        viewModel.refreshData()
                    }
                }
            }
            
            // Observe breadcrumb trail
            viewModel.breadcrumbTrail.observe(viewLifecycleOwner) { trail ->
                updateBreadcrumbUI(trail)
            }
            
            // Observe filtered books
            viewModel.filteredBooks.observe(viewLifecycleOwner) { books ->
                if (books != null) {
                    adapter.setAudioBooks(books)
                }
            }
            
            // Observe filtered collections
            viewModel.filteredCollections.observe(viewLifecycleOwner) { collections ->
                if (viewModel.currentViewMode.value == ViewMode.COLLECTION) {
                    if (collections != null) {
                        adapter.setCollections(collections)
                    }
                }
            }
            
            // Observe root collections
            viewModel.rootCollections.observe(viewLifecycleOwner) { collections ->
                if (viewModel.currentViewMode.value == ViewMode.ROOT && collections != null) {
                    adapter.setCollections(collections)
                }
            }
            
            // Observe books from ViewModel
            viewModel.rootLevelBooks.observe(viewLifecycleOwner) {
                viewModel.refreshData()
            }
        }
    }

    private fun setupSearch() {
        btnSearch?.setOnClickListener {
            if (searchView?.visibility == View.GONE) {
                searchView?.visibility = View.VISIBLE
                searchView?.isIconified = false
                searchView?.requestFocus()
                breadcrumbTrail?.visibility = View.GONE
            } else {
                closeSearch()
            }
        }

        searchView?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                return false
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                viewModel.setSearchQuery(newText ?: "")
                return true
            }
        })

        searchView?.setOnCloseListener {
            closeSearch()
            true
        }
    }

    private fun closeSearch() {
        searchView?.setQuery("", false)
        searchView?.visibility = View.GONE
        breadcrumbTrail?.visibility = View.VISIBLE
        viewModel.setSearchQuery("")
    }

    private fun setupSort() {
        btnSort?.setImageResource(R.drawable.ic_grid) // Using existing grid icon for now or a generic sort icon
        btnSort?.setOnClickListener {
            val popup = PopupMenu(requireContext(), it)
            popup.menu.add(0, 1, 0, "Sort by Name")
            popup.menu.add(0, 2, 1, "Sort by Date Added")
            
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> viewModel.setSortOrder(BookShelfViewModel.SortOrder.NAME)
                    2 -> viewModel.setSortOrder(BookShelfViewModel.SortOrder.DATE_ADDED)
                }
                true
            }
            popup.show()
        }
    }

    private fun setupSwipeRefresh() {
        swipeRefresh?.setOnRefreshListener {
            triggerLibrarySync()
        }
    }

    private fun triggerLibrarySync() {
        val database = (activity as? MainActivity)?.database
        if (database != null) {
            val repository = AudioRepository(
                database.getAudioBookDao(),
                database.getAudioFileDao(),
                database.getBookmarkDao(),
                database.getCollectionDao()
            )
            val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val baseUri = sharedPref.getString(getString(R.string.pref_key_books_directory), "")
            if (!baseUri.isNullOrEmpty()) {
                syncProgress?.visibility = View.VISIBLE
                // We'll need a way to know when sync finishes to hide progress and swipe refresh
                // For now, just fire and forget, and hide after a delay or if we implement a listener
                LibraryBuilderSAF(Uri.parse(baseUri), requireContext().applicationContext, repository)
                
                // Hide after 2 seconds as a simple workaround for now
                view?.postDelayed({
                    swipeRefresh?.isRefreshing = false
                    syncProgress?.visibility = View.GONE
                    viewModel.refreshData()
                }, 2000)
            } else {
                swipeRefresh?.isRefreshing = false
            }
        }
    }
    
    private fun updateLayoutManager(isGrid: Boolean) {
        recyclerView?.layoutManager = if (isGrid) {
            androidx.recyclerview.widget.GridLayoutManager(context, 3)
        } else {
            LinearLayoutManager(context)
        }
    }

    private fun updateUIForViewMode(viewMode: ViewMode) {
        when (viewMode) {
            is ViewMode.ROOT -> {
                adapter.setViewType(AudioRecyclerAdapter.ViewType.MIXED)
                backButton?.visibility = View.GONE
                bookshelfTitle?.visibility = View.GONE
                playlistStart?.visibility = View.VISIBLE
            }
            is ViewMode.COLLECTION -> {
                adapter.setViewType(AudioRecyclerAdapter.ViewType.MIXED)
                backButton?.visibility = View.VISIBLE
                bookshelfTitle?.visibility = View.VISIBLE
                playlistStart?.visibility = View.VISIBLE
            }
        }
    }
    
    private fun updateBreadcrumbUI(trail: List<CollectionEntity>) {
        if (trail.isEmpty()) {
            backButton?.visibility = View.GONE
            breadcrumbTrail?.text = getString(R.string.bookshel_title)
            bookshelfTitle?.visibility = View.GONE
        } else {
            backButton?.visibility = View.VISIBLE
            val breadcrumbText = trail.joinToString(" > ") { it.name }
            breadcrumbTrail?.text = breadcrumbText
            bookshelfTitle?.visibility = View.VISIBLE
            bookshelfTitle?.text = "Collection"
        }
    }
    
    fun onBackClicked() {
        if (searchView?.visibility == View.VISIBLE) {
            closeSearch()
        } else {
            viewModel.navigateBack()
        }
    }
    
    override fun onItemClick(book: AudioBook) {
        val player = PlayerInstance.getInstance()
        val currentBook = player.getCurrentBook()
        
        if (currentBook != null && currentBook.audioBookId == book.audioBookId) {
            player.play()
            findNavController().navigate(R.id.navigation_player)
        } else {
            player.setBook(book)
            // Navigate to chapters fragment with bookId
            val bundle = Bundle().apply {
                putLong("bookId", book.audioBookId)
            }
            try {
                findNavController().navigate(R.id.navigation_tracks, bundle)
            } catch (e: Exception) {
                // Fallback or log if needed
            }
        }
    }
    
    override fun onCollectionClick(collection: CollectionEntity) {
        viewModel.navigateToCollection(collection)
    }

    override fun onDeleteClick(book: AudioBook) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle("Delete Book")
            .setMessage("Are you sure you want to delete '${book.name}'? It will be removed from your library but the files will remain on your device.")
            .setPositiveButton("Delete") { _, _ ->
                adapter.setSwipedPosition(-1)
                viewModel.deleteBook(book)
            }
            .setNegativeButton("Cancel") { dialog, _ ->
                dialog.dismiss()
                adapter.setSwipedPosition(-1)
            }
            .show()
    }

    private fun setupSwipeToDelete() {
        val swipeHandler = object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean = false
            
            override fun getSwipeDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                val position = viewHolder.bindingAdapterPosition
                // Disable swiping for collections (VIEW_TYPE_COLLECTION = 1)
                if (viewHolder.itemViewType == 1) {
                    return 0
                }
                return if (adapter.getSwipedPosition() == position) {
                    ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
                } else {
                    ItemTouchHelper.LEFT
                }
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val position = viewHolder.bindingAdapterPosition
                if (direction == ItemTouchHelper.LEFT) {
                    adapter.setSwipedPosition(position)
                } else {
                    adapter.setSwipedPosition(-1)
                }
                
                // Force a focus clear to ensure the next tap is handled correctly
                recyclerView?.requestFocus()
            }

            override fun getSwipeThreshold(viewHolder: RecyclerView.ViewHolder): Float {
                val position = viewHolder.bindingAdapterPosition
                val isSwiped = adapter.getSwipedPosition() == position
                if (isSwiped) {
                    val density = resources.displayMetrics.density
                    val width = viewHolder.itemView.width
                    if (width > 0) {
                        // Very low threshold for unsticking (20dp)
                        return (20 * density) / width
                    }
                    return 0.05f
                }
                return 0.3f
            }

            override fun onChildDraw(
                c: Canvas,
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean
            ) {
                if (viewHolder is AudioRecyclerAdapter.ViewHolder && viewHolder.itemViewType == 0) {
                    val foregroundView = viewHolder.foregroundView
                    val deleteBackground = viewHolder.deleteBackground
                    val position = viewHolder.bindingAdapterPosition
                    val isCurrentlySwiped = adapter.getSwipedPosition() == position
                    val density = resources.displayMetrics.density
                    val limit = -80 * density
                    
                    if (isCurrentlyActive) {
                        android.util.Log.d("SwipeTouch", "Item $position active swipe: dX=$dX, isSwiped=$isCurrentlySwiped")
                    }

                    // If stuck, dX=0 is visually at -80dp.
                    val baseTranslation = if (isCurrentlySwiped) limit else 0f
                    var newDX = dX + baseTranslation
                    
                    // Constrain movement
                    if (newDX < limit) newDX = limit
                    if (newDX > 0f) newDX = 0f
                    
                    // Handle background visibility
                    if (newDX < 0) {
                        deleteBackground?.visibility = View.VISIBLE
                    } else {
                        if (!isCurrentlySwiped && !isCurrentlyActive) {
                            deleteBackground?.visibility = View.INVISIBLE
                        }
                    }

                    getDefaultUIUtil().onDraw(c, recyclerView, foregroundView, newDX, dY, actionState, isCurrentlyActive)
                } else {
                    super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                if (viewHolder is AudioRecyclerAdapter.ViewHolder) {
                    getDefaultUIUtil().clearView(viewHolder.foregroundView)
                    val position = viewHolder.bindingAdapterPosition
                    if (position == adapter.getSwipedPosition() && position != -1) {
                        val density = resources.displayMetrics.density
                        viewHolder.foregroundView.translationX = -80 * density
                        viewHolder.deleteBackground?.visibility = View.VISIBLE
                    } else {
                        viewHolder.deleteBackground?.visibility = View.INVISIBLE
                    }
                }
                super.clearView(recyclerView, viewHolder)
            }
        }
        val itemTouchHelper = ItemTouchHelper(swipeHandler)
        itemTouchHelper.attachToRecyclerView(recyclerView)
    }
}

// ViewModel Factory for BookShelfViewModel
class BookShelfViewModelFactory(private val repository: AudioRepository) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(BookShelfViewModel::class.java)) {
            return BookShelfViewModel(repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
