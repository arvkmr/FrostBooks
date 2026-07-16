package com.krossreg.frostbooksplayer.ui.fragments

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.SearchView
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.LibraryBuilderSAF
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.CollectionEntity
import com.krossreg.frostbooksplayer.ui.adapters.AudioRecyclerAdapter
import com.krossreg.frostbooksplayer.ui.viewmodels.BookShelfViewModel
import com.krossreg.frostbooksplayer.ui.HomeItem
import com.krossreg.frostbooksplayer.ui.SelectionActionsBottomSheet
import com.krossreg.frostbooksplayer.ui.viewmodels.ViewMode
import com.krossreg.frostbooksplayer.ui.showDeleteWithFilesDialog
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class BookShelfFragment : Fragment(), AudioRecyclerAdapter.OnItemClickListener, AudioRecyclerAdapter.OnCollectionClickListener, AudioRecyclerAdapter.OnDeleteClickListener, AudioRecyclerAdapter.OnItemLongClickListener, SelectionActionsBottomSheet.SelectionActionsListener {

    companion object {
        fun newInstance() = BookShelfFragment()
    }

    private val viewModel: BookShelfViewModel by viewModels()
    @Inject lateinit var repository: AudioRepository
    private lateinit var adapter: AudioRecyclerAdapter

    private var backButton: ImageButton? = null
    private var btnSort: ImageButton? = null
    private var btnSelect: ImageButton? = null
    private var fabSelectionActions: FloatingActionButton? = null
    private var selectionCount: TextView? = null
    private var breadcrumbTrail: TextView? = null
    private var bookshelfTitle: TextView? = null
    private var recyclerView: RecyclerView? = null
    private var searchView: SearchView? = null
    private var btnSearch: ImageButton? = null
    private var swipeRefresh: SwipeRefreshLayout? = null
    private var currentItems: List<HomeItem> = emptyList()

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
        btnSelect = view.findViewById(R.id.btn_select)
        fabSelectionActions = view.findViewById(R.id.fab_selection_actions)
        selectionCount = view.findViewById(R.id.selection_count)
        breadcrumbTrail = view.findViewById(R.id.breadcrumb_trail)
        bookshelfTitle = view.findViewById(R.id.bookshelf_title)
        recyclerView = view.findViewById(R.id.bookshelfrecyclerview)
        searchView = view.findViewById(R.id.search_view)
        btnSearch = view.findViewById(R.id.search)
        swipeRefresh = view.findViewById(R.id.swipe_refresh)
        // Restore saved sort order
            val sortPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val savedSort = sortPref.getString("audiobooks_sort_order", "date_added")
            val initialSort = if (savedSort == "name") BookShelfViewModel.SortOrder.NAME else BookShelfViewModel.SortOrder.DATE_ADDED
            viewModel.setSortOrder(initialSort)

            // Handle system back button
            requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (viewModel.isSelectionMode.value == true) {
                        viewModel.exitSelectionMode()
                    } else if (searchView?.visibility == View.VISIBLE) {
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
            // Disable change animations to prevent image flicker during playback
            // progress updates. The DefaultItemAnimator cross-fades items on every
            // DiffUtil change event, which fires each time elapsed time is persisted
            // (~every 5 s). Add/remove/move animations are preserved.
            recyclerView?.itemAnimator = object : DefaultItemAnimator() {
                override fun animateChange(
                    oldHolder: RecyclerView.ViewHolder,
                    newHolder: RecyclerView.ViewHolder,
                    from: ItemHolderInfo,
                    to: ItemHolderInfo
                ): Boolean {
                    dispatchChangeFinished(oldHolder, true)
                    if (newHolder !== oldHolder) dispatchChangeFinished(newHolder, false)
                    return false
                }
            }
            adapter = AudioRecyclerAdapter(repository)
            adapter.setUseListLayout(true)
            recyclerView?.adapter = adapter
            adapter.addOnClickListener(this)
            adapter.addOnDeleteClickListener(this)
            adapter.addOnCollectionClickListener(this)
            adapter.addOnLongClickListener(this)

            // Stop fling on first touch to allow immediate click
            recyclerView?.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
                override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                    if (e.action == MotionEvent.ACTION_DOWN && rv.scrollState == RecyclerView.SCROLL_STATE_SETTLING) {
                        rv.stopScroll()
                    }
                    return false
                }
            })

            setupSearch()
            setupSort()
            setupSwipeRefresh()

            backButton?.setOnClickListener {
                onBackClicked()
            }

            // Observe view mode changes
            viewModel.currentViewMode.observe(viewLifecycleOwner) { viewMode ->
                updateUIForViewMode(viewMode)
            }

            // Observe breadcrumb trail
            viewModel.breadcrumbTrail.observe(viewLifecycleOwner) { trail ->
                updateBreadcrumbUI(trail)
            }

            // Observe filtered items
            viewModel.filteredItems.observe(viewLifecycleOwner) { items ->
                if (items != null) {
                    currentItems = items
                    applyItemsToAdapter()
                }
            }

            // Observe root collections — trigger refresh when they change
            viewModel.rootCollections.observe(viewLifecycleOwner) {
                if (viewModel.currentViewMode.value == ViewMode.ROOT) {
                    viewModel.refreshData()
                }
            }

            // Observe books from ViewModel
            viewModel.rootLevelBooks.observe(viewLifecycleOwner) {
                viewModel.refreshData()
            }

            viewModel.collectionProgress.observe(viewLifecycleOwner) { progress ->
                adapter.setCollectionProgress(progress)
            }

            // The app-wide scan bar lives in MainActivity; here we just clear
            // the pull-to-refresh spinner once a scan (incl. this tab's pull)
            // finishes.
            viewModel.isScanning.observe(viewLifecycleOwner) { scanning ->
                if (!scanning) swipeRefresh?.isRefreshing = false
                if (scanning) viewModel.exitSelectionMode()
            }

            // ── Selection mode ───────────────────────────────────────────────
            btnSelect?.setOnClickListener {
                viewModel.toggleSelectionMode()
            }

            viewModel.isSelectionMode.observe(viewLifecycleOwner) { enabled ->
                btnSelect?.isSelected = enabled
                btnSort?.visibility = if (enabled) View.GONE else View.VISIBLE
                fabSelectionActions?.visibility = View.GONE
                selectionCount?.visibility = if (enabled) View.VISIBLE else View.GONE
                adapter.setSelectionMode(enabled, viewModel.selectedBookIds.value ?: emptySet())
                applyItemsToAdapter()
                if (!enabled) selectionCount?.text = ""
            }

            viewModel.selectedBookIds.observe(viewLifecycleOwner) { selectedIds ->
                val count = selectedIds.size
                selectionCount?.text = if (count > 0) "$count selected" else getString(R.string.select_books_collection)
                val showFab = count > 0 && (viewModel.isSelectionMode.value ?: false)
                fabSelectionActions?.visibility = if (showFab) View.VISIBLE else View.GONE
                adapter.setSelectionMode(viewModel.isSelectionMode.value ?: false, selectedIds)
            }

            adapter.setOnSelectionToggleListener { item, _ ->
                if (item is HomeItem.AudioBookItem) {
                    viewModel.toggleBookSelection(item.book.audioBookId)
                }
            }

            fabSelectionActions?.setOnClickListener {
                showSelectionActionsSheet()
            }

            applyCoverStyle()
            viewModel.collectionCovers.observe(viewLifecycleOwner) { covers ->
                adapter.setCollectionGridCovers(covers)
            }

            // Handle incoming arguments from HomeFragment
            if (savedInstanceState == null) {
                arguments?.let { args ->
                    val bookId = args.getLong("bookId", -1L)
                    val collectionId = args.getLong("collectionId", -1L)
                    val author = args.getString("author")

                    when {
                        bookId != -1L -> {
                            val bundle = Bundle().apply { putLong("bookId", bookId) }
                            findNavController().navigate(R.id.navigation_tracks, bundle)
                            arguments?.remove("bookId")
                        }
                        author != null -> {
                            val bundle = Bundle().apply { putString("author", author) }
                            findNavController().navigate(R.id.navigation_tracks, bundle)
                            arguments?.remove("author")
                        }
                        collectionId != -1L -> {
                            viewModel.navigateToCollectionById(collectionId)
                            arguments?.remove("collectionId")
                        }
                    }
                }
            }
    }

    override fun onResume() {
        super.onResume()
        // Re-read in case it was changed in Settings while we were away.
        applyCoverStyle()
    }

    /** Apply the user's "single vs grid" cover preference to collection tiles. */
    private fun applyCoverStyle() {
        if (!::adapter.isInitialized) return
        val prefs = requireContext()
            .getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        adapter.setCoverStyle(prefs.getString("cover_style", "grid") != "single")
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
                    1 -> {
                        viewModel.setSortOrder(BookShelfViewModel.SortOrder.NAME)
                        saveSortPreference("name")
                    }
                    2 -> {
                        viewModel.setSortOrder(BookShelfViewModel.SortOrder.DATE_ADDED)
                        saveSortPreference("date_added")
                    }
                }
                true
            }
            popup.show()
        }
    }

    private fun saveSortPreference(value: String) {
        requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            .edit().putString("audiobooks_sort_order", value).apply()
    }

    private fun setupSwipeRefresh() {
        swipeRefresh?.setOnRefreshListener {
            triggerLibrarySync()
        }
    }

    private fun triggerLibrarySync() {
        val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val baseUri = sharedPref.getString(getString(R.string.pref_key_books_directory), "")
        if (!baseUri.isNullOrEmpty()) {
            // The app-wide scan bar (MainActivity) + ScanState handle progress
            // and the completion snackbar; the swipe spinner is cleared by the
            // isScanning observer when the scan ends.
            LibraryBuilderSAF(Uri.parse(baseUri), requireContext().applicationContext, repository).scanAsync()
        } else {
            swipeRefresh?.isRefreshing = false
        }
    }

    private fun updateLayoutManager(isGrid: Boolean) {
        recyclerView?.layoutManager = if (isGrid) {
            GridLayoutManager(context, 3)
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
            }
            is ViewMode.COLLECTION -> {
                adapter.setViewType(AudioRecyclerAdapter.ViewType.MIXED)
                backButton?.visibility = View.VISIBLE
                bookshelfTitle?.visibility = View.VISIBLE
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
        if (viewModel.isSelectionMode.value == true) {
            viewModel.exitSelectionMode()
        } else if (searchView?.visibility == View.VISIBLE) {
            closeSearch()
        } else {
            viewModel.navigateBack()
        }
    }

    override fun onItemClick(item: HomeItem) {
        when (item) {
            is HomeItem.AudioBookItem -> {
                val bundle = Bundle().apply {
                    putLong("bookId", item.book.audioBookId)
                }
                try {
                    findNavController().navigate(R.id.navigation_tracks, bundle)
                } catch (e: Exception) {
                    // Fallback or log if needed
                }
            }
            is HomeItem.EbookItem -> {
                val bundle = Bundle().apply {
                    putInt("ebook_id", item.ebook.id)
                }
                findNavController().navigate(R.id.navigation_ebook_reader, bundle)
            }
            is HomeItem.CollectionItem -> { /* handled by onCollectionClick */ }
        }
    }

    override fun onCollectionClick(collection: CollectionEntity, position: Int) {
        viewModel.navigateToCollection(collection)
    }

    override fun onItemLongClick(item: HomeItem, anchor: View) {
        if (item !is HomeItem.AudioBookItem) return
        showBookContextMenu(item, anchor)
    }

    private fun showBookContextMenu(item: HomeItem.AudioBookItem, anchor: View) {
        val book = item.book
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        labels.add(if (book.isLiked) "Remove from favorites" else "Mark as favorite")
        actions.add { viewModel.toggleFavorite(item) }

        labels.add(if (book.isFinished) "Mark as not completed" else "Mark completed")
        actions.add { viewModel.toggleCompleted(item) }

        val hasProgress = book.isFinished || book.currentIndex > 0 ||
            book.audioFileList.any { it.elapsedSeconds > 0f }
        if (hasProgress) {
            labels.add("Clear progress")
            actions.add { viewModel.clearProgress(item) }
        }

        labels.add("Delete")
        actions.add { onDeleteClick(item) }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(item.name)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    private fun applyItemsToAdapter() {
        val inSelection = viewModel.isSelectionMode.value ?: false
        val items = if (inSelection) {
            currentItems.filter { it !is HomeItem.CollectionItem }
        } else {
            currentItems
        }
        adapter.setAudioBooks(items, sync = true)
    }

    private fun showSelectionActionsSheet() {
        val selectedIds = viewModel.selectedBookIds.value ?: return
        if (selectedIds.isEmpty()) return
        val sheet = SelectionActionsBottomSheet.Companion.newInstance(selectedIds)
        sheet.show(childFragmentManager, "SelectionActionsBottomSheet")
    }

    private fun showCreateCollectionDialog(selectedBookIds: Set<Long>) {
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.create_collection_hint)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.create_collection_title))
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotBlank()) {
                    viewModel.createNewCollection(name, selectedBookIds) {}
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSelectExistingCollectionDialog(selectedBookIds: Set<Long>) {
        val collections = viewModel.allCollectionsForSelection.value ?: return
        if (collections.isEmpty()) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("No Collections")
                .setMessage(getString(R.string.no_collections_message))
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val names = collections.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.add_to_collection_title))
            .setItems(names) { _, which ->
                viewModel.addBooksToCollection(collections[which].id, selectedBookIds) {}
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onCreateNewCollection(selectedBookIds: Set<Long>) {
        showCreateCollectionDialog(selectedBookIds)
    }

    override fun onAddToExistingCollection(selectedBookIds: Set<Long>) {
        showSelectExistingCollectionDialog(selectedBookIds)
    }

    override fun onDeleteClick(item: HomeItem) {
        if (item is HomeItem.CollectionItem) {
            adapter.setSwipedPosition(-1)
            viewModel.deleteUserCollection(item.collection)
            return
        }
        val typeLabel = if (item is HomeItem.AudioBookItem) "Book" else "Ebook"
        val fileUris = when (item) {
            is HomeItem.AudioBookItem -> item.book.audioFileList.map { it.path }
            is HomeItem.EbookItem -> listOf(item.ebook.path)
            is HomeItem.CollectionItem -> emptyList()
        }
        showDeleteWithFilesDialog(
            context = requireContext(),
            itemName = item.name,
            typeLabel = typeLabel,
            fileUris = fileUris,
            onDeleteLibraryOnly = {
                adapter.setSwipedPosition(-1)
                viewModel.deleteItem(item)
            },
            onDeleteWithFiles = {
                adapter.setSwipedPosition(-1)
                viewModel.deleteItemWithFiles(item, fileUris)
            },
            onDismissNoAction = { adapter.setSwipedPosition(-1) }
        )
    }
}